import Foundation
import WhoopStore
import StrandImport
import StrandAnalytics

/// Maps a parsed Whoop CSV export into the on-device WhoopStore tables the UI reads
/// (dailyMetric + sleepSession + metricSeries + journal + workouts), preserving naps and
/// parsing boolean journal answers flexibly.
public enum WhoopImporter {
    static let skinTempRepairFlagKey = "noop.whoopImport.skinTempDeviationRepair.v1.done"

    /// Flexible boolean parser for WHOOP journal exports (`"true"`, `"yes"`, `"1"`, `"y"`, case-insensitive).
    public static func parseBooleanAnswer(_ raw: String?) -> Bool {
        guard let raw else { return false }
        switch raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
        case "true", "yes", "1", "y": return true
        default: return false
        }
    }

    static func withSkinTempDeviations(_ rows: [DailyMetric]) -> [DailyMetric] {
        guard let cfg = Baselines.metricCfg["skin_temp"] else { return rows }
        var state: BaselineState?
        return rows.sorted { $0.day < $1.day }.map { row in
            guard let celsius = row.skinTempC else { return row }
            let deviation = state.flatMap { $0.usable ? $0 : nil }.map { Baselines.roundedDelta2dp(celsius, state: $0) }
            state = Baselines.update(state, value: celsius, cfg: cfg)
            return row.with(recovery: row.recovery, skinTempDevC: deviation, skinTempC: celsius)
        }
    }

    @discardableResult
    static func repairAbsoluteSkinTempIfNeeded(store: WhoopStore, deviceId: String,
                                               defaults: UserDefaults = .standard) async -> Bool {
        guard !defaults.bool(forKey: skinTempRepairFlagKey) else { return false }
        guard let rows = try? await store.dailyMetrics(deviceId: deviceId, from: "0000-01-01", to: "9999-12-31")
        else { return false }
        let moved = rows.map { row -> DailyMetric in
            guard row.skinTempC == nil, let dev = row.skinTempDevC, VitalBands.isAbsoluteSkinTemp(dev) else { return row }
            return row.with(recovery: row.recovery, skinTempDevC: nil, skinTempC: dev)
        }
        let original = Dictionary(rows.map { ($0.day, $0) }, uniquingKeysWith: { a, _ in a })
        let changed = withSkinTempDeviations(moved).filter {
            original[$0.day]?.skinTempC != $0.skinTempC || original[$0.day]?.skinTempDevC != $0.skinTempDevC
        }
        if !changed.isEmpty {
            guard (try? await store.upsertDailyMetrics(changed, deviceId: deviceId)) != nil else { return false }
        }
        defaults.set(true, forKey: skinTempRepairFlagKey)
        return !changed.isEmpty
    }

    static let importerVersion = 2

    @discardableResult
    public static func importExport(url: URL, into store: WhoopStore, deviceId: String,
                                    trace: (@Sendable ([String]) -> Void)? = nil) async throws -> ImportSummary {
        let result = try ImportCoordinator().importWhoopExport(from: url)

        var metrics: [DailyMetric] = []
        for c in result.cycles {
            guard let day = cycleDay(wake: c.wakeOnset, end: c.cycleEnd, start: c.cycleStart,
                                     tzOffsetMin: c.tzOffsetMin) else { continue }
            metrics.append(DailyMetric(
                day: day,
                totalSleepMin: c.asleepDurationMin,
                efficiency: WhoopExportImporter.fractionFromImportedEfficiencyPct(c.sleepEfficiencyPct),
                deepMin: c.deepSleepDurationMin,
                remMin: c.remDurationMin,
                lightMin: c.lightSleepDurationMin,
                disturbances: nil,
                restingHr: c.restingHeartRate.map { Int($0.rounded()) },
                avgHrv: c.hrvMs,
                recovery: c.recoveryScore,
                strain: WhoopExportImporter.effortFromImportedDayStrain(c.dayStrain),
                exerciseCount: nil,
                spo2Pct: c.bloodOxygenPct,
                respRateBpm: c.respiratoryRate,
                skinTempC: c.skinTempCelsius))
        }
        metrics = withSkinTempDeviations(metrics)

        // Preserve all imported sleep sessions including naps.
        var sessions: [CachedSleepSession] = []
        for s in result.sleeps {
            guard let onset = s.sleepOnset, let wake = s.wakeOnset else { continue }
            let stages: [String: Double] = [
                "light": s.lightSleepDurationMin ?? 0,
                "deep": s.deepSleepDurationMin ?? 0,
                "rem": s.remDurationMin ?? 0,
                "awake": s.awakeDurationMin ?? 0,
            ]
            let json = (try? JSONSerialization.data(withJSONObject: stages))
                .flatMap { String(data: $0, encoding: .utf8) }
            sessions.append(CachedSleepSession(
                startTs: Int(onset.timeIntervalSince1970),
                endTs: Int(wake.timeIntervalSince1970),
                efficiency: WhoopExportImporter.fractionFromImportedEfficiencyPct(s.sleepEfficiencyPct),
                restingHr: nil, avgHrv: nil, stagesJSON: json))
        }

        let metricsWritten = try await store.upsertDailyMetrics(metrics, deviceId: deviceId)
        let sessionsWritten = try await store.upsertSleepSessions(sessions, deviceId: deviceId)

        var points: [MetricPoint] = []
        func add(_ day: String, _ key: String, _ v: Double?) {
            if let v { points.append(MetricPoint(day: day, key: key, value: v)) }
        }
        for c in result.cycles {
            guard let day = cycleDay(wake: c.wakeOnset, end: c.cycleEnd, start: c.cycleStart,
                                     tzOffsetMin: c.tzOffsetMin) else { continue }
            add(day, "recovery", c.recoveryScore)
            add(day, "strain", WhoopExportImporter.effortFromImportedDayStrain(c.dayStrain))
            add(day, "rhr", c.restingHeartRate)
            add(day, "hrv", c.hrvMs)
            add(day, "spo2", c.bloodOxygenPct)
            add(day, "skin_temp", c.skinTempCelsius)
            add(day, "resp_rate", c.respiratoryRate)
            add(day, "energy_kcal", c.energyKcal)
            add(day, "avg_hr", c.avgHeartRate)
            add(day, "max_hr", c.maxHeartRate)
            add(day, "sleep_total_min", c.asleepDurationMin)
            add(day, "in_bed_min", c.inBedDurationMin)
            add(day, "sleep_deep_min", c.deepSleepDurationMin)
            add(day, "sleep_rem_min", c.remDurationMin)
            add(day, "sleep_light_min", c.lightSleepDurationMin)
            add(day, "awake_min", c.awakeDurationMin)
            add(day, "sleep_efficiency", c.sleepEfficiencyPct)
            add(day, "sleep_performance", c.sleepPerformancePct)
            add(day, "sleep_consistency", c.sleepConsistencyPct)
            add(day, "sleep_need_min", c.sleepNeedMin)
            add(day, "sleep_debt_min", c.sleepDebtMin)
            if let deep = c.deepSleepDurationMin, let rem = c.remDurationMin {
                add(day, "restorative_min", deep + rem)
                if let asleep = c.asleepDurationMin, asleep > 0 {
                    add(day, "restorative_pct", (deep + rem) / asleep * 100)
                }
            }
            if let asleep = c.asleepDurationMin, let need = c.sleepNeedMin, need > 0 {
                add(day, "hours_vs_needed_pct", asleep / need * 100)
            }
        }
        func meanStd(_ a: [Double]) -> (Double, Double) {
            guard !a.isEmpty else { return (0, 1) }
            let m = a.reduce(0, +) / Double(a.count)
            let v = a.map { ($0 - m) * ($0 - m) }.reduce(0, +) / Double(a.count)
            return (m, max(v.squareRoot(), 0.0001))
        }
        let (rm, rs) = meanStd(result.cycles.compactMap(\.restingHeartRate))
        let (hm, hs) = meanStd(result.cycles.compactMap(\.hrvMs))
        for c in result.cycles {
            guard let rhr = c.restingHeartRate, let hrv = c.hrvMs,
                  let day = cycleDay(wake: c.wakeOnset, end: c.cycleEnd, start: c.cycleStart,
                                     tzOffsetMin: c.tzOffsetMin) else { continue }
            let z = 0.6 * ((rhr - rm) / rs) - 0.6 * ((hrv - hm) / hs)
            add(day, "stress", max(0, min(3, 1.5 + z)))
        }
        var zoneByDay: [String: [Double]] = [:]
        var strengthByDay: [String: Double] = [:]
        for w in result.workouts {
            guard let s = w.workoutStart, let e = w.workoutEnd else { continue }
            let day = dayString(s, tzOffsetMin: w.tzOffsetMin)
            let dur = e.timeIntervalSince(s) / 60.0
            let zp = [w.hrZone1Pct, w.hrZone2Pct, w.hrZone3Pct, w.hrZone4Pct, w.hrZone5Pct]
            var arr = zoneByDay[day] ?? [0, 0, 0, 0, 0]
            for i in 0..<5 { if let p = zp[i] { arr[i] += dur * p / 100.0 } }
            zoneByDay[day] = arr
            if let n = w.activityName?.lowercased(), n.contains("strength") || n.contains("weight") {
                strengthByDay[day, default: 0] += dur
            }
        }
        for (day, a) in zoneByDay {
            add(day, "hr_zone1_min", a[0]); add(day, "hr_zone2_min", a[1]); add(day, "hr_zone3_min", a[2])
            add(day, "hr_zone4_min", a[3]); add(day, "hr_zone5_min", a[4])
            add(day, "hr_zones13_min", a[0] + a[1] + a[2]); add(day, "hr_zones45_min", a[3] + a[4])
            add(day, "hr_zones_all_min", a.reduce(0, +))
        }
        for (day, m) in strengthByDay { add(day, "strength_min", m) }
        try await store.upsertMetricSeries(points, deviceId: deviceId)

        var wakeDayByStart: [Int: String] = [:]
        for c in result.cycles {
            guard let start = c.cycleStart,
                  let wake = cycleDay(wake: c.wakeOnset, end: c.cycleEnd, start: c.cycleStart,
                                      tzOffsetMin: c.tzOffsetMin) else { continue }
            wakeDayByStart[Int(start.timeIntervalSince1970)] = wake
        }
        let journal: [JournalEntry] = result.journal.compactMap { j in
            guard let start = j.cycleStart, let q = j.question else { return nil }
            let day = wakeDayByStart[Int(start.timeIntervalSince1970)]
                ?? dayString(start, tzOffsetMin: j.tzOffsetMin)
            return JournalEntry(day: day,
                                question: q,
                                answeredYes: parseBooleanAnswer(j.answer),
                                notes: j.notes)
        }
        if let lo = journal.map(\.day).min(), let hi = journal.map(\.day).max() {
            _ = try await store.replaceJournalRange(journal, deviceId: deviceId, from: lo, to: hi)
        }

        let workouts: [WorkoutRow] = result.workouts.compactMap { w in
            guard let s = w.workoutStart, let e = w.workoutEnd else { return nil }
            let zones = ["z1": w.hrZone1Pct, "z2": w.hrZone2Pct, "z3": w.hrZone3Pct,
                         "z4": w.hrZone4Pct, "z5": w.hrZone5Pct].compactMapValues { $0 }
            let zjson = (try? JSONSerialization.data(withJSONObject: zones))
                .flatMap { String(data: $0, encoding: .utf8) }
            return WorkoutRow(startTs: Int(s.timeIntervalSince1970), endTs: Int(e.timeIntervalSince1970),
                              sport: w.activityName ?? "Workout", source: "whoop",
                              durationS: e.timeIntervalSince(s), energyKcal: w.energyKcal,
                              avgHr: w.avgHeartRate.map { Int($0.rounded()) },
                              maxHr: w.maxHeartRate.map { Int($0.rounded()) },
                              strain: WhoopExportImporter.effortFromImportedDayStrain(w.activityStrain),
                              distanceM: w.distanceMeters,
                              zonesJSON: zjson, notes: nil, steps: nil)
        }
        let workoutsWritten = try await store.upsertWorkouts(workouts, deviceId: deviceId)

        if let trace {
            let c = result.summary.countsByCategory
            let daysMapped = Set(metrics.map { $0.day }).count
            let parsedCycles = c["cycles"] ?? 0
            let parsedSleeps = c["sleeps"] ?? 0
            let parsedWorkouts = c["workouts"] ?? 0
            let droppedInMap = max(0, parsedCycles - metrics.count)
                + max(0, parsedSleeps - sessions.count)
                + max(0, parsedWorkouts - workouts.count)
            let lines: [String] = [
                ImportTrace.parserVersionLine(sourceKind: .whoopExport, importerVersion: importerVersion),
                ImportTrace.stageLine(category: "cycles", rowsIn: metrics.count, rowsOut: metricsWritten),
                ImportTrace.stageLine(category: "sleeps", rowsIn: sessions.count, rowsOut: sessionsWritten),
                ImportTrace.stageLine(category: "workouts", rowsIn: workouts.count, rowsOut: workoutsWritten),
                ImportTrace.columnCoverageLine(stage: "cycles",
                                               rows: metrics.count,
                                               counts: importColumnCoverage(metrics)),
                ImportTrace.rejectLine(droppedRows: droppedInMap, skippedSpans: result.summary.skippedSpans),
                ImportTrace.dayDeltaLine(category: "cycles", daysMapped: daysMapped, daysPersisted: metricsWritten),
            ]
            trace(lines)
        }

        return result.summary
    }

    private static func cycleDay(wake: Date?, end: Date?, start: Date?, tzOffsetMin: Int) -> String? {
        WhoopDayKeying.wakeDayKey(wake: wake, end: end, start: start, tzOffsetMin: tzOffsetMin)
    }

    private static func dayString(_ d: Date, tzOffsetMin: Int) -> String {
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = TimeZone(secondsFromGMT: tzOffsetMin * 60) ?? TimeZone(identifier: "UTC")!
        let c = cal.dateComponents([.year, .month, .day], from: d)
        return String(format: "%04d-%02d-%02d", c.year ?? 0, c.month ?? 0, c.day ?? 0)
    }
}
