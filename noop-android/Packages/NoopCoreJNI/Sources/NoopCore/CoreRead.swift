import Foundation
import GRDB
import StrandAnalytics
import StrandCore
import WhoopProtocol
import WhoopStore

/// What the Android screens read from the core's store (Android plan E-2), as small JSON documents. The reads go
/// through `StoreReader` and resolve as the Apple screens' `Repository` does: imported values win field by field,
/// the core's computed ("-noop") rows fill the rest, and the active strap wins over the canonical import. Values
/// the store does not have stay null.
public enum CoreRead {
    /// One optional number for a read whose answer may be absent (`read.habitualMidsleep`): `{"value": null}` then.
    public struct OptionalValue: Encodable {
        public var value: Int?
        public func encode(to encoder: Encoder) throws {
            var c = encoder.container(keyedBy: CodingKeys.self)
            try c.encode(value, forKey: .value)
        }
        enum CodingKeys: String, CodingKey { case value }
    }

    /// One day as the Today screen shows it.
    public struct Day: Codable, Equatable, Sendable {
        public var day: String
        public var charge: Double?, effort: Double?, rest: Double?
        public var sleepMinutes: Double?, deepMinutes: Double?, remMinutes: Double?, lightMinutes: Double?
        public var efficiency: Double?, restingHr: Int?, hrv: Double?, respRate: Double?, spo2: Double?
        public var skinTempDev: Double?, steps: Int?
        /// Who supplied the Charge, Effort and Rest inputs, as the hero names them (`ScoreProvenance.heroLabels`):
        /// a name as is, or "#workoutFiles", "#nutrition" or "#cached" for the words each platform translates.
        public var heroSource: [String] = []
        /// Additive Core 6 contract fields (zero ABI break).
        public var editedSleep: Bool = false
        public var chargeConfidence: String? = nil
        public var chargeBaselineNights: Int? = nil
        public var feverFlagged: Bool = false
        public var sleepSettled: Bool = true
        public var wakeTarget: WakeTarget?
    }

    public struct WakeTarget: Codable, Equatable, Sendable {
        public var sessionId: String
        public var endTs: Int
    }

    /// Day-scoped Charge driver breakdown (`charge.drivers` RPC).
    public struct ChargeDriversOutput: Codable, Equatable, Sendable {
        public var inputError: String?
        public var saturationEvidence: ChargeSaturationEvidence.Summary?
        public var confidence: String
        public var baselineNights: Int
        public var feverFlagged: Bool
        public var skinTempDev: Double?
        public var drivers: [ChargeDriver]
    }

    /// One night with its stages: `stages` is the timeline (empty for an imported night that stores totals only),
    /// `minutes` the stage totals the Sleep screen states, summed over the night's blocks as on iOS.
    public struct Night: Codable, Equatable, Sendable {
        public struct Stage: Codable, Equatable, Sendable {
            public var stage: String, start: Int, end: Int
        }
        public struct Minutes: Codable, Equatable, Sendable {
            public var wake: Double, light: Double, deep: Double, rem: Double
        }
        public var startTs: Int, endTs: Int, efficiency: Double?, restingHr: Int?, hrv: Double?, edited: Bool
        public var stages: [Stage]
        public var minutes: Minutes?
    }

    /// A sleep block off a day's main night (`SleepNight.naps`), with its asleep minutes.
    public struct Nap: Codable, Equatable, Sendable {
        public var startTs: Int, endTs: Int, asleepMinutes: Double
    }

    /// One value of a metric on one day.
    public struct Point: Codable, Equatable, Sendable {
        public var day: String, value: Double
        public var stepSource: String?
        public init(day: String, value: Double, stepSource: String? = nil) {
            self.day = day; self.value = value; self.stepSource = stepSource
        }
    }

    /// The mean heart rate of one five-minute stretch; `ts` is its start in unix seconds.
    public struct HeartPoint: Codable, Equatable, Sendable {
        public var ts: Int, bpm: Double
        public init(ts: Int, bpm: Double) { self.ts = ts; self.bpm = bpm }
    }

    /// The metrics a trend screen can chart.
    public enum Metric: String, CaseIterable, Sendable {
        case charge, effort, rest, hrv, restingHr, sleepMinutes, respRate
        /// The day rows' own SpO2, steps and skin-temperature deviation, as Today's detailed tiles draw them
        /// (`LiquidTodayView` `kSparks` "spo2", "steps", "skin_temp").
        case spo2, steps, skinTemp, weight
    }

    public static func day(_ day: String, reader: StoreReader, now: Date = Date()) async -> Day? {
        let dayStart = HostTimeZone.startOfDayEpoch(forDayKey: day)
            ?? Int(WeightSeries.date(forDay: day)?.timeIntervalSince1970 ?? 0)
        let sessions = await reader.allSleepSessions(from: dayStart - 86_400, to: dayStart + 2 * 86_400)
        let rows = StoreReader.applyingEditedSleepSessions(sessions, to: StoreReader.mergeDaily(
            imported: await reader.unionDailyMetrics(from: day, to: day),
            computed: await reader.unionComputedDailyMetrics(from: day, to: day),
            userEditedDays: StoreReader.userEditedDays(sessions)))
        let activityFile = (try? await reader.store.dailyMetrics(deviceId: ScoreProvenance.activityFileSource,
                                                                 from: day, to: day)) ?? []
        let merged = StoreReader.mergeActivityFileSteps(into: rows, activityFile)
        guard let row = merged.first(where: { $0.day == day }) else { return nil }

        let rest = await restSeries(from: day, to: day, reader: reader).last?.value
        let steps = await MetricResolver.resolvedSteps(store: reader.store, actualWhoopSource: reader.activeDeviceId,
                                                       from: day, to: day).points.first { $0.day == day }
            .map { Int($0.value.rounded()) }
        var spo2 = row.spo2Pct
        if spo2 == nil {
            for source in [MetricResolver.appleHealthSource, MetricResolver.healthConnectSource] {
                if let v = ((try? await reader.store.metricSeries(deviceId: source, key: "spo2", from: day, to: day)) ?? [])
                    .last?.value {
                    spo2 = v; break
                }
            }
        }

        let daySessions = sessions.filter { StoreReader.sleepEndDayKey($0.endTs) == day }
        let editedSleep = daySessions.contains { $0.userEdited }
        let sleepSettled = await evaluateSleepSettled(day: day, daySessions: daySessions, reader: reader, now: now)
        let chargeCtx = await evaluateChargeContext(day: day, row: row, rest: rest, reader: reader)

        let mergedNight = SleepNightOverrides.splitIDs(daySessions, store: reader.store).flatMap { ids in
            SleepNight.main(daySessions, offsetSec: HostTimeZone.offsetSec(forEpoch: dayStart),
                            habitualMidsleepSec: nil, splitMergeSessionIds: ids)
        }
        let effort = await effortAsShown(row, reader: reader, now: now)
        return Day(day: row.day, charge: row.recovery, effort: effort, rest: rest,
                   sleepMinutes: mergedNight?.minutes.asleep ?? row.totalSleepMin, deepMinutes: mergedNight?.minutes.deep ?? row.deepMin,
                   remMinutes: mergedNight?.minutes.rem ?? row.remMin,
                   lightMinutes: mergedNight?.minutes.light ?? row.lightMin, efficiency: mergedNight.flatMap { $0.minutes.total > 0 ? $0.minutes.asleep / $0.minutes.total : nil } ?? row.efficiency, restingHr: row.restingHr,
                   hrv: row.avgHrv, respRate: row.respRateBpm, spo2: spo2, skinTempDev: row.skinTempDevC,
                   steps: steps,
                   heroSource: await ScoreProvenance.heroLabels(day: day, reader: reader).map(token),
                   editedSleep: editedSleep,
                   chargeConfidence: chargeCtx.confidence,
                   chargeBaselineNights: chargeCtx.baselineNights,
                   feverFlagged: chargeCtx.feverFlagged,
                   sleepSettled: sleepSettled.settled, wakeTarget: sleepSettled.target)
    }

    /// Day-scoped Charge driver breakdown (`charge.drivers` RPC), computed through `RecoveryScorer`
    /// with `ln-RMSSD` baseline converted back to `exp(mu_ln)` ms for human display.
    public static func chargeDrivers(_ day: String, reader: StoreReader) async -> ChargeDriversOutput {
        let rows = await dailyRows(from: day, to: day, reader: reader)
        guard let row = rows.first(where: { $0.day == day }) else {
            return ChargeDriversOutput(confidence: ScoreConfidence.calibrating.rawValue,
                                       baselineNights: 0, feverFlagged: false,
                                       skinTempDev: nil, drivers: [])
        }
        let rest = await restSeries(from: day, to: day, reader: reader).last?.value
        return await evaluateChargeContext(day: day, row: row, rest: rest, reader: reader)
    }

    /// Maximum calendar span served by `read.chargeProvenanceRange` per call.
    public static let chargeProvenanceRangeCapDays = 400

    /// Read-only per-day Charge provenance (`read.chargeProvenance` RPC).
    /// Reads persisted snapshots without recomputing the issued score or mutating host state.
    public static func chargeProvenance(_ day: String, reader: StoreReader, now: Date = Date()) async -> ChargeProvenance {
        let list = await chargeProvenanceBatch(from: day, to: day, includeEmptySingleDay: day, reader: reader, now: now)
        if let first = list.first { return first }
        return ChargeProvenance(
            day: day, state: .none, modelVersion: nil, modelOrdinal: nil, constantsFingerprint: nil,
            scoreRaw: nil, preCapRaw: nil, displayInt: nil, band: nil,
            reason: .noSleep, reasonDetail: nil, confidence: .none,
            lowCausesMask: 0, flagsMask: 0, compositeZ: nil,
            anchorDay: nil, hrvEpochDay: nil, recoveryEpochDay: nil,
            evidence: .empty, terms: [], challengers: nil, recalSnapshot: readRecalSnapshot(reader: reader)
        )
    }

    /// Read-only ascending Charge provenance range (`read.chargeProvenanceRange` RPC), capped at 400 days.
    public static func chargeProvenanceRange(from: String, to: String, reader: StoreReader,
                                             now: Date = Date()) async -> [ChargeProvenance] {
        guard let startNum = ChargeProvenanceKeys.isoEpochDay(from),
              let endNum = ChargeProvenanceKeys.isoEpochDay(to),
              startNum <= endNum else {
            return []
        }
        let cappedEndNum = min(endNum, startNum + chargeProvenanceRangeCapDays - 1)
        let cappedTo = ChargeProvenanceKeys.isoDay(fromEpochDay: cappedEndNum)
        return await chargeProvenanceBatch(from: from, to: cappedTo, includeEmptySingleDay: nil, reader: reader, now: now)
    }

    private static func readRecalSnapshot(reader: StoreReader) -> ChargeRecalSnapshot? {
        guard let raw = reader.store.coreHostStateString(forKey: "charge.baselines.recalSnapshot"),
              let data = raw.data(using: .utf8),
              let snap = try? JSONDecoder().decode(ChargeRecalSnapshot.self, from: data) else {
            return nil
        }
        return snap
    }

    private static func chargeProvenanceBatch(
        from: String,
        to: String,
        includeEmptySingleDay: String?,
        reader: StoreReader,
        now: Date
    ) async -> [ChargeProvenance] {
        // Read all cells in one WAL snapshot and select each day's complete record by
        // namespace. Missing cells in the winner must never borrow a prior lane's values.
        let ids = reader.computedReadIds
        let keys = ChargeProvenanceKeys.all
        let placeholders = Array(repeating: "?", count: keys.count).joined(separator: ",")
        let seriesByDay = (try? await reader.store.registryWriter.read { db -> [String: [String: Double]] in
            var selected: [String: [String: Double]] = [:]
            for id in ids {
                var lane: [String: [String: Double]] = [:]
                var args: [DatabaseValueConvertible?] = [id, from, to]
                args.append(contentsOf: keys)
                let rows = try Row.fetchCursor(db, sql: """
                    SELECT day, key, value FROM metricSeries
                    WHERE deviceId = ? AND day BETWEEN ? AND ? AND key IN (\(placeholders))
                    """, arguments: StatementArguments(args))
                while let row = try rows.next() {
                    let day: String = row["day"]
                    let value: Double = row["value"]
                    guard selected[day] == nil, value.isFinite else { continue }
                    let key: String = row["key"]
                    lane[day, default: [:]][key] = value
                }
                for (day, values) in lane where values["charge_model"] != nil || values["charge_reason"] != nil {
                    selected[day] = values
                }
            }
            return selected
        }) ?? [:]

        // 2. Read imported and computed daily rows to classify legacy / imported / external / none.
        let importedRows = await reader.unionDailyMetrics(from: from, to: to)
        let computedRows = await reader.unionComputedDailyMetrics(from: from, to: to)
        let importedByDay = Dictionary(importedRows.map { ($0.day, $0) }, uniquingKeysWith: { _, b in b })
        let computedByDay = Dictionary(computedRows.map { ($0.day, $0) }, uniquingKeysWith: { _, b in b })
        let appleRows = (try? await reader.store.dailyMetrics(deviceId: MetricResolver.appleHealthSource, from: from, to: to)) ?? []
        let appleByDay = Dictionary(appleRows.map { ($0.day, $0) }, uniquingKeysWith: { _, b in b })

        var allDays = Set(seriesByDay.keys)
            .union(importedByDay.keys)
            .union(computedByDay.keys)
            .union(appleByDay.keys)
        if let single = includeEmptySingleDay { allDays.insert(single) }
        let sortedDays = allDays.sorted()

        let latestRecalSnap = readRecalSnapshot(reader: reader)
        let todayKey = HostTimeZone.dayKey(for: now)
        let wearableExternalSources = Set(MetricResolver.wearableImportSources + [MetricResolver.appleHealthSource])

        var results: [ChargeProvenance] = []
        results.reserveCapacity(sortedDays.count)

        for day in sortedDays {
            let recalSnap = latestRecalSnap.flatMap { $0.epochDay <= day ? $0 : nil }
            let imp = importedByDay[day]
            let comp = computedByDay[day]
            let app = appleByDay[day]

            if let dayMap = seriesByDay[day],
               let decoded = ChargeProvenanceKeys.decode(day: day, valuesByKey: dayMap) {
                // The local snapshot stands alone, even when an import wins read.day.
                results.append(decoded.withRecalSnapshot(recalSnap))
                continue
            }

            if let impRec = imp?.recovery, (0.0...100.0).contains(impRec) {
                results.append(ChargeProvenance(
                    day: day, state: .imported, modelVersion: nil, modelOrdinal: nil, constantsFingerprint: nil,
                    scoreRaw: impRec, preCapRaw: nil, displayInt: ChargeModel.roundHalfAway(impRec),
                    band: ChargeModel.band(impRec), reason: .scored, reasonDetail: nil,
                    confidence: .none, lowCausesMask: 0, flagsMask: 0, compositeZ: nil,
                    anchorDay: nil, hrvEpochDay: nil, recoveryEpochDay: nil,
                    evidence: .empty, terms: [], challengers: nil, recalSnapshot: recalSnap
                ))
                continue
            }

            if let compRec = comp?.recovery, (0.0...100.0).contains(compRec) {
                var recoverySource: String? = nil
                for devId in reader.computedReadIds {
                    if let src = try? await reader.store.scoreInputSource(deviceId: devId, day: day, key: "recovery") {
                        recoverySource = src
                        break
                    }
                }
                let isExternal = recoverySource.map { wearableExternalSources.contains($0) } ?? false
                results.append(ChargeProvenance(
                    day: day, state: isExternal ? .external : .legacy,
                    modelVersion: nil, modelOrdinal: nil, constantsFingerprint: nil,
                    scoreRaw: compRec, preCapRaw: nil, displayInt: ChargeModel.roundHalfAway(compRec),
                    band: ChargeModel.band(compRec), reason: .scored, reasonDetail: nil,
                    confidence: .none, lowCausesMask: 0, flagsMask: 0, compositeZ: nil,
                    anchorDay: nil, hrvEpochDay: nil, recoveryEpochDay: nil,
                    evidence: .empty, terms: [], challengers: nil, recalSnapshot: recalSnap
                ))
                continue
            }

            if let appRec = app?.recovery, (0.0...100.0).contains(appRec) {
                results.append(ChargeProvenance(
                    day: day, state: .external, modelVersion: nil, modelOrdinal: nil, constantsFingerprint: nil,
                    scoreRaw: appRec, preCapRaw: nil, displayInt: ChargeModel.roundHalfAway(appRec),
                    band: ChargeModel.band(appRec), reason: .scored, reasonDetail: nil,
                    confidence: .none, lowCausesMask: 0, flagsMask: 0, compositeZ: nil,
                    anchorDay: nil, hrvEpochDay: nil, recoveryEpochDay: nil,
                    evidence: .empty, terms: [], challengers: nil, recalSnapshot: recalSnap
                ))
                continue
            }

            // No score and no stored W5.4 rows.
            let hasRow = (imp != nil || comp != nil || app != nil)
            let hasSleep = ((comp?.totalSleepMin ?? imp?.totalSleepMin ?? app?.totalSleepMin) ?? 0.0) > 0.0
            var reason: ChargeReason = hasRow && hasSleep ? .refusedOther : .noSleep
            if day == todayKey {
                let dayStart = HostTimeZone.startOfDayEpoch(forDayKey: day)
                    ?? Int(WeightSeries.date(forDay: day)?.timeIntervalSince1970 ?? 0)
                let sessions = await reader.allSleepSessions(from: dayStart - 86_400, to: dayStart + 2 * 86_400)
                let daySessions = sessions.filter { StoreReader.sleepEndDayKey($0.endTs) == day }
                let settled = await evaluateSleepSettled(day: day, daySessions: daySessions, reader: reader, now: now)
                if !settled.settled { reason = .sleepUnsettled }
            }
            results.append(ChargeProvenance(
                day: day, state: .none, modelVersion: nil, modelOrdinal: nil, constantsFingerprint: nil,
                scoreRaw: nil, preCapRaw: nil, displayInt: nil, band: nil,
                reason: reason, reasonDetail: nil, confidence: .none,
                lowCausesMask: 0, flagsMask: 0, compositeZ: nil,
                anchorDay: nil, hrvEpochDay: nil, recoveryEpochDay: nil,
                evidence: .empty, terms: [], challengers: nil, recalSnapshot: recalSnap
            ))
        }
        let saturation = await saturationEvidence(from: from, to: to, reader: reader)
        for index in results.indices { results[index].saturationEvidence = saturation[results[index].day] }
        return results
    }

    /// Evaluate host-supplied workout streams. Each stream names its source workout and
    /// each observation carries the producer's quality gate. No aggregate pace is expanded.
    static func workoutDecoupling(_ json: String) -> String {
        struct Observation: Decodable { let timestampSec: Int; let value: Double; let qualityAccepted: Bool }
        struct Stream: Decodable { let workoutId: String; let samples: [Observation] }
        struct Request: Decodable {
            let workoutId: String
            let start, end: Int
            let warmupSec: Int?
            let heartRate, paceMetersPerSec, powerWatts: Stream?
        }
        struct Evidence: Encodable {
            let band: String
            let decouplingPct, efFirstHalf, efSecondHalf, firstHalfCoveragePct, secondHalfCoveragePct: Double
        }
        guard json.utf8.count <= 16_777_216,
              let r = try? JSONDecoder().decode(Request.self, from: Data(json.utf8)),
              !r.workoutId.isEmpty, r.workoutId.utf8.count <= 256, r.start >= 0, r.start < r.end,
              r.end - r.start <= 86_400, r.paceMetersPerSec == nil || r.powerWatts == nil,
              [r.heartRate, r.paceMetersPerSec, r.powerWatts].compactMap({ $0 }).allSatisfy({
                  $0.workoutId == r.workoutId && $0.samples.count <= 86_400
              }) else { return #"{"error":"invalidArguments"}"# }
        func accepted(_ stream: Stream) -> [WorkoutDecoupling.Sample] {
            stream.samples.compactMap { $0.qualityAccepted ? .init(timestampSec: $0.timestampSec, value: $0.value) : nil }
        }
        let workload = r.powerWatts.map { WorkoutDecoupling.Workload.powerWatts(accepted($0)) }
            ?? r.paceMetersPerSec.map { .paceMetersPerSec(accepted($0)) }
        switch WorkoutDecoupling.evaluate(heartRate: r.heartRate.map(accepted) ?? [], workload: workload,
                                          window: r.start..<r.end, warmupSec: r.warmupSec ?? 0) {
        case .unavailable(let reason): return Self.json(["unavailable": String(describing: reason)])
        case .available(let e): return Self.json(Evidence(band: String(describing: e.band), decouplingPct: e.decouplingPct,
            efFirstHalf: e.efFirstHalf, efSecondHalf: e.efSecondHalf, firstHalfCoveragePct: e.firstHalfCoveragePct,
            secondHalfCoveragePct: e.secondHalfCoveragePct))
        }
    }

    static func saturationEvidence(from: String, to: String, reader: StoreReader) async -> [String: ChargeSaturationEvidence.Summary] {
        (try? await reader.store.registryWriter.read { db in
            var results: [String: ChargeSaturationEvidence.Summary] = [:]
            for id in reader.computedReadIds {
                let rows = try Row.fetchAll(db, sql: """
                    SELECT a.day, a.value AS rmssd, b.value AS rr FROM metricSeries a
                    JOIN metricSeries b ON b.deviceId = a.deviceId AND b.day = a.day AND b.key = 'hrv_lt_mean_rr'
                    WHERE a.deviceId = ? AND a.key = 'hrv_lt_rmssd' AND a.day <= ?
                    AND (a.day >= ? OR a.day IN (
                        SELECT day FROM metricSeries WHERE deviceId = ? AND key = 'hrv_lt_mean_rr' AND day < ?
                        ORDER BY day DESC LIMIT 60))
                    ORDER BY a.day
                    """, arguments: [id, to, from, id, from])
                var history: [ChargeSaturationEvidence.MatchedNight] = []
                for row in rows {
                    let day: String = row["day"]
                    let pair = ChargeSaturationEvidence.MatchedNight(rmssdMs: row["rmssd"], meanRrMs: row["rr"])
                    if day >= from && results[day] == nil {
                        results[day] = .init(ChargeSaturationEvidence.evaluate(current: pair, history: history))
                    }
                    history.append(pair)
                }
            }
            return results
        }) ?? [:]
    }

    private static func evaluateChargeContext(day: String, row: DailyMetric, rest: Double?,
                                              reader: StoreReader) async -> ChargeDriversOutput {
        let historyFrom = HealthspanWindow.dayKey(day, plus: -ChargeBaselines.windowDays - 7)
        let imported = await reader.unionDailyMetrics(from: historyFrom, to: day)
        let own = await reader.unionComputedDailyMetrics(from: historyFrom, to: day)
        guard let policy = try? await JournalRead.baselinePolicy(reader: reader, from: historyFrom, to: day) else {
            return ChargeDriversOutput(inputError: "baselineInputsUnavailable", confidence: ScoreConfidence.calibrating.rawValue,
                                       baselineNights: 0, feverFlagged: false, skinTempDev: nil, drivers: [])
        }
        let feverDays = policy.feverDays

        let hrvEpoch = reader.store.coreHostStateDouble(forKey: Baselines.hrvBaselineEpochKey)
            ?? Baselines.hrvBaselineEpoch()
        let recoveryEpoch = reader.store.coreHostStateDouble(forKey: Baselines.recoveryBaselineEpochKey)
            ?? Baselines.recoveryBaselineEpoch()
        let resolved = ChargeBaselines.resolve(
            imported: imported, own: own, scoredDay: day,
            hrvEpoch: hrvEpoch,
            recoveryEpoch: recoveryEpoch,
            userLoggedFeverDays: feverDays,
            exclusions: policy.exclusions
        )
        let hrvZ: Double? = row.avgHrv.flatMap { hrv in
            guard resolved.hrv.usable else { return nil }
            return RecoveryScorer.hrvZScore(hrv, baseline: RecoveryScorer.DriverBaseline(resolved.hrv))
        }
        let rhrZ: Double? = row.restingHr.flatMap { rhr in
            guard resolved.restingHR.usable else { return nil }
            return RecoveryScorer.zScore(resolved.restingHR.baseline, mean: Double(rhr),
                                         spread: resolved.restingHR.spread)
        }
        let feverFlagged = RecoveryScorer.isFever(
            skinTempDevC: row.skinTempDevC, rhrZ: rhrZ, hrvZ: hrvZ,
            userLoggedFever: feverDays.contains(day)
        )
        let sleepPerf = rest.map { $0 / 100.0 } ?? row.efficiency
        let drivers: [ChargeDriver] = {
            guard let hrv = row.avgHrv, let rhr = row.restingHr else { return [] }
            return RecoveryScorer.chargeDrivers(
                hrv: hrv, rhr: Double(rhr), resp: row.respRateBpm,
                hrvBaseline: resolved.hrv, rhrBaseline: resolved.restingHR,
                respBaseline: resolved.resp, sleepPerf: sleepPerf,
                skinTempDev: row.skinTempDevC
            )
        }()
        let computedRecovery: Double? = {
            if let existing = row.recovery { return existing }
            guard let hrv = row.avgHrv, let rhr = row.restingHr else { return nil }
            return RecoveryScorer.recovery(
                hrv: hrv, rhr: Double(rhr), resp: row.respRateBpm,
                hrvBaseline: resolved.hrv, rhrBaseline: resolved.restingHR,
                respBaseline: resolved.resp, sleepPerf: sleepPerf,
                skinTempDev: row.skinTempDevC
            )
        }()
        let confidence = ScoreConfidence.charge(recovery: computedRecovery, hrvBaseline: resolved.hrv).rawValue
        return ChargeDriversOutput(saturationEvidence: await saturationEvidence(from: day, to: day, reader: reader)[day],
                                   confidence: confidence,
                                   baselineNights: resolved.hrv.nValid,
                                   feverFlagged: feverFlagged,
                                   skinTempDev: row.skinTempDevC,
                                   drivers: drivers)
    }

    private static func evaluateSleepSettled(day: String, daySessions: [CachedSleepSession],
                                             reader: StoreReader, now: Date) async -> (settled: Bool, target: WakeTarget?) {
        let nowTs = Int(now.timeIntervalSince1970)
        let group = await SleepNightOverrides.wakeGroup(daySessions, reader: reader, now: nowTs)
        guard let latestNight = group.max(by: { $0.endTs < $1.endTs }) else { return (true, nil) }
        let target = SleepNightOverrides.sessionId(latestNight).map { WakeTarget(sessionId: $0, endTs: latestNight.endTs) }
        guard day == HostTimeZone.dayKey(for: now), !group.contains(where: \.userEdited) else { return (true, target) }
        let offsetSec = HostTimeZone.offsetSec(forEpoch: latestNight.endTs)
        let latestHrTs = await reader.unionLatestHRSampleTs()
        let blocks = await reader.sleepHistoryBlocks(from: nowTs - 60 * 86_400, to: nowTs, offsetSec: offsetSec)
        let habitualWake = SleepStageTotals.habitualWakeSec(blocks, offsetSec: offsetSec)
        let verdict = SleepWindowSettledness.verdict(
            sessionEndTs: latestNight.endTs,
            lastHrSampleTs: latestHrTs,
            nowTs: nowTs,
            habitualWakeSec: habitualWake,
            offsetSec: offsetSec, wakeConfirmed: SleepNightOverrides.confirmed(latestNight, store: reader.store)
        )
        return (verdict == .settled, target)
    }

    /// Rolling window for habitual midsleep estimation (90 days matches circadian physiology and
    /// stays O(1) at multi-year scale instead of scanning 11 years of sleep sessions).
    public static let habitualMidsleepWindowDays = 90

    /// Returns true if `rawId` has any valid HR (`25...240` bpm, measured or PPG fallback) or any
    /// finite non-zero gravity reading in `[lo, hi)`, stopping at the first matching row in SQLite
    /// instead of materialising the whole gap with `limit: Int.max`.
    private static func hasBiometricSignalInGap(
        store: WhoopStore,
        deviceId: String,
        from lo: Int,
        to hi: Int
    ) async -> Bool? {
        try? await store.registryWriter.read { db in
            if let hydrated = try WhoopStore.hasBiometricSignalInGapHydrated(
                db, deviceId: deviceId, from: lo, to: hi
            ) {
                return hydrated
            }
            return try Bool.fetchOne(db, sql: """
                SELECT EXISTS(
                    SELECT 1 FROM hrSample
                    WHERE deviceId = ? AND ts >= ? AND ts < ? AND bpm >= 25 AND bpm <= 240
                ) OR EXISTS(
                    SELECT 1 FROM ppgHrSample p
                    WHERE p.deviceId = ? AND p.ts >= ? AND p.ts < ?
                      AND CAST(ROUND(p.bpm) AS INTEGER) >= 25 AND CAST(ROUND(p.bpm) AS INTEGER) <= 240
                      AND NOT EXISTS (
                        SELECT 1 FROM hrSample h
                        WHERE h.deviceId = p.deviceId AND h.ts = p.ts)
                ) OR EXISTS(
                    SELECT 1 FROM gravitySample
                    WHERE deviceId = ? AND ts >= ? AND ts < ?
                      AND x IS NOT NULL AND y IS NOT NULL AND z IS NOT NULL
                      AND abs(x) < 1e308 AND abs(y) < 1e308 AND abs(z) < 1e308
                      AND (x <> 0 OR y <> 0 OR z <> 0)
                )
                """, arguments: [deviceId, lo, hi, deviceId, lo, hi, deviceId, lo, hi]) ?? false
        }
    }

    public static func nights(from: Int, to: Int, reader: StoreReader,
                              offsetSec: Int? = nil) async -> [Night] {
        let sessions = await reader.allSleepSessions(from: from, to: to)
        let now = Int(Date().timeIntervalSince1970)
        let anchor = min(now, to)
        let baseOffset = offsetSec ?? HostTimeZone.offsetSec(forEpoch: anchor)
        let habitual = await reader.habitualMidsleepSec(
            from: anchor - Self.habitualMidsleepWindowDays * 86_400,
            to: anchor + 86_400,
            offsetSec: baseOffset
        )
        var nights: [Night] = []
        for day in SleepNight.days(sessions) {
            let dayOffset = offsetSec ?? day.first.map { HostTimeZone.offsetSec(forEpoch: $0.endTs) } ?? baseOffset
            let split = SleepNightOverrides.splitIDs(day, store: reader.store)
            let group = SleepNight.mainGroup(day, offsetSec: dayOffset, habitualMidsleepSec: habitual, splitMergeSessionIds: split)
            var unknownGapStarts = Set<Int>()
            for (prev, next) in zip(group, group.dropFirst()) {
                let lo = prev.endTs, hi = next.effectiveStartTs
                guard hi - lo >= 30 * SleepEpochConfidence.unscoredMinEpochs,
                      let id = prev.deviceId, id == next.deviceId, id.hasSuffix("-noop") else { continue }
                let rawId = String(id.dropLast(5))
                guard let hasSignal = await hasBiometricSignalInGap(
                    store: reader.store, deviceId: rawId, from: lo, to: hi
                ) else { continue }
                if !hasSignal {
                    unknownGapStarts.insert(lo)
                }
            }
            guard let main = SleepNight.main(day, offsetSec: dayOffset, habitualMidsleepSec: habitual,
                                             unscoredGapStarts: unknownGapStarts, splitMergeSessionIds: split) else { continue }
            let longest = main.group.max { ($0.endTs - $0.effectiveStartTs) < ($1.endTs - $1.effectiveStartTs) }
            let stages = main.intervals.map {
                Night.Stage(stage: $0.stage == "awake" ? "wake" : $0.stage,
                            start: main.onset + Int($0.start), end: main.onset + Int($0.end))
            }
            nights.append(Night(startTs: main.onset, endTs: main.wake,
                         efficiency: main.minutes.total > 0 ? main.minutes.asleep / main.minutes.total : nil,
                         restingHr: longest?.restingHr, hrv: longest?.avgHrv,
                         edited: main.group.contains { $0.userEdited }, stages: stages,
                         minutes: Night.Minutes(wake: main.minutes.awake, light: main.minutes.light,
                                                deep: main.minutes.deep, rem: main.minutes.rem)))
        }
        return nights.sorted { $0.startTs < $1.startTs }
    }

    public static func naps(from: Int, to: Int, reader: StoreReader,
                            offsetSec: Int? = nil) async -> [Nap] {
        let sessions = await reader.allSleepSessions(from: from, to: to)
        let now = Int(Date().timeIntervalSince1970)
        let anchor = min(now, to)
        let baseOffset = offsetSec ?? HostTimeZone.offsetSec(forEpoch: anchor)
        let habitual = await reader.habitualMidsleepSec(
            from: anchor - Self.habitualMidsleepWindowDays * 86_400,
            to: anchor + 86_400,
            offsetSec: baseOffset
        )
        return SleepNight.days(sessions).flatMap { day -> [Nap] in
            let dayOffset = offsetSec ?? day.first.map { HostTimeZone.offsetSec(forEpoch: $0.endTs) } ?? baseOffset
            let split = SleepNightOverrides.splitIDs(day, store: reader.store)
            let group = SleepNight.mainGroup(day, offsetSec: dayOffset, habitualMidsleepSec: habitual, splitMergeSessionIds: split)
            return SleepNight.naps(day, mainGroup: group).map {
                Nap(startTs: $0.effectiveStartTs, endTs: $0.endTs,
                    asleepMinutes: SleepNight.asleepMinutes($0.stagesJSON, effectiveStartTs: $0.effectiveStartTs))
            }
        }.sorted { $0.startTs < $1.startTs }
    }

    public static func series(_ metric: Metric, from: String, to: String, reader: StoreReader,
                              now: Date = Date()) async -> [Point] {
        if metric == .rest { return await restSeries(from: from, to: to, reader: reader) }
        if metric == .steps {
            // The one steps resolver, from the source the wearer chose (`StepsSource`), as the iPhone's tile reads.
            return await MetricResolver.resolvedSteps(store: reader.store, actualWhoopSource: reader.activeDeviceId,
                                                      from: from, to: to).points.map { point in
                let phone = point.source == MetricResolver.healthConnectSource || point.source == MetricResolver.appleHealthSource
                let source = point.sourceKey == "steps_est" ? "Estimate" : (phone ? "Phone" : "Strap")
                return Point(day: point.day, value: point.value, stepSource: source)
            }
        }
        if metric == .weight {
            return await WeightSeries.series(reader: reader, from: from, to: to).map { Point(day: $0.day, value: $0.value) }
        }
        let own = await strapSeries(metric, from: from, to: to, reader: reader, now: now)
        guard metric == .spo2 else { return own }
        // SpO2 a day's row lacks comes from the phone's health store: Apple Health first, then Health Connect.
        var byDay = Dictionary(own.map { ($0.day, $0) }, uniquingKeysWith: { a, _ in a })
        for source in [MetricResolver.appleHealthSource, MetricResolver.healthConnectSource] {
            for p in (try? await reader.store.metricSeries(deviceId: source, key: "spo2", from: from, to: to)) ?? []
            where byDay[p.day] == nil {
                byDay[p.day] = Point(day: p.day, value: p.value)
            }
        }
        return byDay.values.sorted { $0.day < $1.day }
    }

    private static func strapSeries(_ metric: Metric, from: String, to: String, reader: StoreReader,
                                    now: Date) async -> [Point] {
        let rows = await merged(from: from, to: to, reader: reader)
        let today = LogicalDay.key(now)
        var todayEffort: Double?
        if metric == .effort, let row = rows.first(where: { $0.day == today }) {
            todayEffort = await effortAsShown(row, reader: reader, now: now)
        }
        return rows.compactMap { row in
            let value: Double? = switch metric {
            case .charge: row.recovery
            case .effort: row.day == today ? todayEffort : row.strain
            case .hrv: row.avgHrv
            case .restingHr: row.restingHr.map(Double.init)
            case .sleepMinutes: row.totalSleepMin
            case .respRate: row.respRateBpm
            case .spo2: row.spo2Pct
            case .steps: row.steps.map(Double.init)
            case .skinTemp: row.skinTempDevC
            case .rest, .weight: nil
            }
            return value.map { Point(day: row.day, value: $0) }
        }.sorted { $0.day < $1.day }
    }

    /// The heart rate between `from` and `to` (unix seconds) in five-minute means, across every strap the wearer
    /// has, as the Apple Today screen's banked trace reads it (`StoreReader.hrBuckets`).
    public static func heartRate(from: Int, to: Int, reader: StoreReader) async -> [HeartPoint] {
        await reader.hrBuckets(from: from, to: to, bucketSeconds: 300).map { HeartPoint(ts: $0.ts, bpm: $0.bpm) }
    }

    /// A resolved metric series in Android's shape (`WhoopRepository.MetricSeriesResolution`).
    public struct ResolvedSeries: Encodable {
        struct Candidate: Encodable { var source: String, key: String }
        struct Point: Encodable { var day: String, value: Double, source: String, sourceKey: String }
        var requestedSource: String
        var candidates: [Candidate]
        var points: [Point]

        init(_ r: MetricSeriesResolution) {
            requestedSource = r.requestedSource
            candidates = r.candidates.map { Candidate(source: $0.source, key: $0.key) }
            points = r.points.map { Point(day: $0.day, value: $0.value, source: $0.source, sourceKey: $0.sourceKey) }
        }
    }

    /// The workout list as the iPhone's `Repository.workoutRows` builds it, without its display-only heart-rate
    /// reconcile: every source's rows with native sessions and dismissed detections applied, cross-source twins
    /// collapsed, recorded heart-rate fills laid over, newest first. What Android's Workouts screen reads instead of
    /// Room's own assembly (parity plan 1.3).
    public static func workouts(days: Int, dismissed: [String], reader: StoreReader) async -> [WorkoutRow] {
        let now = Int(Date().timeIntervalSince1970)
        let raw = await reader.rawWorkoutRows(from: now - days * 86_400, to: now + 86_400, dismissedDetectedSpans: dismissed)
        let deduped = WorkoutSource.dedupCrossSource(raw)
        return await WorkoutHeartRateFills.overlay(deduped.sorted { $0.startTs > $1.startTs }, store: reader.store)
    }

    /// Today's Effort as a Today screen must show it: the live score where there is enough heart rate to
    /// take one, floored at the stored row so the figure can never visibly drop (`effectiveEffort`).
    ///
    /// The Apple screens have read Effort this way since #402; the Android Forge screen showed the stored
    /// row raw, which only moves when the nightly pass runs. The same wearer therefore saw two different
    /// Efforts depending only on which Today they had open, and the lower one lagged by hours (#41). The
    /// rules are `LiveEffortScore`'s, so neither platform can drift from the other.
    ///
    /// [restingHr] is the shown day's own resting rate and [storedEffort] its stored Effort; both come
    /// from the day the caller is showing, so this never reads a different day than the screen does.
    public static func liveEffort(reader: StoreReader, hrMaxOverride: Int, age: Int,
                                  restingHr: Int?, storedEffort: Double?,
                                  now: Date = Date()) async -> Double? {
        let (from, to) = LiveEffortScore.window(now: now)
        let workout = LiveEffortScore.workoutWindow(now: now)
        // The override, then the level the last pass measured, then the formula — resolved by the pass's
        // own resolver (`CoreAnalysis.passHRmax`), so the live score is taken against the same yardstick
        // as the stored day. Resolving it here instead read the measured level out of `UserDefaults`,
        // which on this platform nothing writes: a wearer whose measured maximum sits above the age
        // formula had today scored against the formula while the stored row was scored against the
        // measurement, and `effectiveEffort` takes the larger of the two.
        let maxHR = CoreAnalysis.passHRmax(
            overrideBpm: hrMaxOverride, age: age,
            storedLevel: reader.store.coreHostStateString(forKey: MaxHeartRate.measuredLevelKey)).bpm
        let hr = await reader.hrSamples(from: from, to: to, limit: LiveEffortScore.hrLimit)
        let rows = await reader.rawWorkoutRows(from: workout.from, to: workout.to, dismissedDetectedSpans: [])
        let live = LiveEffortScore.score(hr: hr, workoutRows: rows, maxHR: maxHR, restingHr: restingHr)
        return StrainScorer.effectiveEffort(live: live, stored: storedEffort)
    }

    /// The Effort a screen prints for a daily row: today's is the live score floored at the stored row
    /// (`liveEffort`), every other day's is the stored row. "Today" is the logical day (`LogicalDay`, rolling at
    /// 04:00), the same day `LiveEffortScore.window` scores and Today shows; one `now` is threaded through
    /// both `day(_:)` and `series(.effort)`, which both return this, so Today, Strain day, Trends, history and
    /// the sibling rows read one number.
    ///
    /// The yardstick (age and HRmax setting) is the profile the last pass persisted, so the live score is
    /// taken against the same one as the stored row. Held 30 s (below).
    private static func effortAsShown(_ row: DailyMetric, reader: StoreReader, now: Date) async -> Double? {
        guard row.day == LogicalDay.key(now) else { return row.strain }
        let key = "\(ObjectIdentifier(reader.store).hashValue)|\(row.day)|\(row.restingHr ?? -1)|\(row.strain ?? -1)"
        if let hit = shownEffortCache.value(key, now: now) { return hit.effort }
        let profile = CoreAnalysis.loadLastProfile(from: reader.store)
        let shown = await liveEffort(reader: reader, hrMaxOverride: profile.hrMaxOverride, age: profile.age,
                                     restingHr: row.restingHr, storedEffort: row.strain, now: now)
        shownEffortCache.set(key, shown, now: now)
        return shown
    }

    /// The last value computed for today, held 30 s so `day(_:)` and `series(.effort)` (and every other screen
    /// that reads today's row) share one heart-rate scan. Shorter than the host's 60 s read caches, so it adds
    /// no visible lag on top of them.
    private static let shownEffortCache = ShownEffortCache()

    private final class ShownEffortCache: @unchecked Sendable {
        struct Hit { let effort: Double? }
        private let lock = NSLock()
        private var entries: [String: (value: Double?, at: Date)] = [:]
        func value(_ key: String, now: Date) -> Hit? {
            lock.lock(); defer { lock.unlock() }
            guard let e = entries[key], abs(now.timeIntervalSince(e.at)) < 30 else { return nil }
            return Hit(effort: e.value)
        }
        func set(_ key: String, _ value: Double?, now: Date) {
            lock.lock(); defer { lock.unlock() }
            if entries.count > 16 { entries.removeAll() }
            entries[key] = (value, now)
        }
    }

    /// Read-only workout Effort summary: provenance-rich EffortResult, spike-suppressed peak,
    /// strict post-workout HRR-60s, and analytics-only onset/end trim.
    public struct WorkoutEffortOutput: Encodable, Equatable, Sendable {
        public var effort: StrainScorer.EffortResult
        public var analysisRecipe: Int
        public var peakHeld: Int?
        public var hrr60: Double?
        public var hrrEndHr: Double?
        public var hrrRefusalReason: String?
        public var trim: WorkoutTrim.Result
    }

    /// Read-only day Effort summary over explicit half-open IANA local-day bounds `[S, E)`.
    public struct DayEffortOutput: Encodable, Equatable, Sendable {
        public var day: String
        public var windowStart: Int
        public var windowEnd: Int
        public var effort: StrainScorer.EffortResult
        public var analysisRecipe: Int
        /// The Strain chronograph when asked for: `[end, Effort 0–100]` of `effort`'s own score over `[S, end)` every
        /// `curveStepSeconds`, ending at `[E, effort.value]`. A refused prefix reads 0.
        public var curve: [[Double]]? = nil
    }

    /// The chronograph's spacing: one point per five minutes, the chart's resolution.
    public static let curveStepSeconds = 300

    /// `[t, Effort 0–100]` for each `t` every `curveStepSeconds` after `start` and at `end`: the day's score over the
    /// trace's `[start, t)`, so the last point is the day's Effort exactly. A refused prefix reads 0. One forward pass
    /// (`StrainScorer.effortCurve`), not one score per point.
    public static func effortCurve(_ hr: [HRSample], from start: Int, to end: Int, maxHR: Double?, restingHR: Double,
                                   lowIntensity: StrainScorer.LowIntensity,
                                   validityEvidence: [Int: StrainScorer.HrValidityEvidence]? = nil) -> [[Double]] {
        let cuts = Array(stride(from: start + curveStepSeconds, to: end, by: curveStepSeconds)) + [end]
        let values = StrainScorer.effortCurve(hr, start: start, cuts: cuts, maxHR: maxHR, restingHR: restingHR,
                                              lowIntensity: lowIntensity, validityEvidence: validityEvidence)
        return zip(cuts, values).map { [Double($0), $1] }
    }

    private struct EffortTrace: Sendable {
        var hr: [HRSample] = []
        var evidence: [Int: StrainScorer.HrValidityEvidence] = [:]
    }

    /// Keep the measurement and its evidence in the same device lane and database snapshot.
    /// The general chart read can synthesize HR from PPG, so it is not a source for these kernels.
    private static func effortTrace(reader: StoreReader, deviceIds: [String], from: Int, to: Int) async -> EffortTrace {
        guard to >= from else { return EffortTrace() }
        let deduplicate = deviceIds.count > 1
        return (try? await reader.store.registryWriter.read { db in
            var seen: Set<Int> = []
            var trace = EffortTrace()
            func appendEvidence(
                ts: Int, bpm: Int, source: String?, blob: Data?, wrist: Int?, alternate: Bool
            ) {
                guard !deduplicate || seen.insert(ts).inserted else { return }
                trace.hr.append(HRSample(ts: ts, bpm: bpm))
                guard blob != nil || wrist != nil else { return }
                if source == TimestampSource.phoneReceipt.rawValue || source == TimestampSource.imported.rawValue {
                    return
                }
                guard !alternate, source == TimestampSource.strapClockRaw.rawValue
                    || source == TimestampSource.strapClockCorrected.rawValue else {
                    trace.evidence[ts] = .init(corruptOrAmbiguous: true)
                    return
                }
                // Validate v2 blob in a single pass without re-packing per strap-second;
                // malformed or truncated payloads remain ambiguous rather than becoming a veto.
                let aux: V18AuxSample?
                if let blob {
                    guard let decoded = V18AuxCodec.unpackStrict(blob, ts: ts) else {
                        trace.evidence[ts] = .init(corruptOrAmbiguous: true)
                        return
                    }
                    aux = decoded
                } else {
                    aux = nil
                }
                trace.evidence[ts] = .init(hrQualityFlags: aux?.hrQualityFlags,
                    opticalBaselineA: aux?.opticalBaselineA, opticalBaselineB: aux?.opticalBaselineB,
                    sleepStateRawByte: wrist)
            }
            for id in deviceIds {
                if let hydrated = try WhoopStore.hydrateEffortTraceRows(db, deviceId: id, from: from, to: to) {
                    for row in hydrated {
                        appendEvidence(ts: row.ts, bpm: row.bpm, source: row.tsSource,
                                       blob: row.auxFields, wrist: row.sleepRawByte, alternate: row.hasAlt)
                    }
                    continue
                }
                let rows = try Row.fetchCursor(db, sql: """
                    SELECT h.ts, h.bpm, h.ts_source, a.fields, s.rawByte,
                        EXISTS(SELECT 1 FROM hrSampleAlt x WHERE x.deviceId = h.deviceId AND x.ts = h.ts) AS hasAlt
                    FROM hrSample h
                    LEFT JOIN v18AuxSample a ON a.deviceId = h.deviceId AND a.ts = h.ts
                    LEFT JOIN sleepStateSample s ON s.deviceId = h.deviceId AND s.ts = h.ts
                    WHERE h.deviceId = ? AND h.ts BETWEEN ? AND ?
                    ORDER BY h.ts
                    """, arguments: [id, from, to])
                while let row = try rows.next() {
                    appendEvidence(ts: row["ts"], bpm: row["bpm"], source: row["ts_source"],
                                   blob: row["fields"], wrist: row["rawByte"], alternate: row["hasAlt"])
                }
            }
            return trace
        }) ?? EffortTrace()
    }

    private static func recoveryTrace(reader: StoreReader, deviceId: String, workoutStart: Int, stop: Int,
                                      measurementEnd: Int) async -> (hr: [HRSample], contact: Bool)? {
        try? await reader.store.registryWriter.read { db -> (hr: [HRSample], contact: Bool)? in
            let hrFrom = max(workoutStart, stop - HeartRateRecovery.eligibilityLookbackSeconds)
            let hrTo = stop + HeartRateRecovery.strict60ChainMaxEndpointSeconds
            var hr: [HRSample] = []
            if let hydrated = try WhoopStore.hydrateRecoveryTraceHr(db, deviceId: deviceId, from: hrFrom, to: hrTo) {
                hr = hydrated
            } else {
                let raw = try Row.fetchCursor(db, sql: """
                    SELECT ts, bpm FROM hrSample
                    WHERE deviceId = ? AND ts BETWEEN ? AND ? AND ts_source = 'phone-receipt' AND recv_ms / 1000 = ts
                    ORDER BY ts
                    """, arguments: [deviceId, hrFrom, hrTo])
                while let row = try raw.next() { hr.append(HRSample(ts: row["ts"], bpm: row["bpm"])) }
            }
            guard let endpoint = hr.first(where: { $0.ts >= measurementEnd }) else { return nil }
            let from = hr.first {
                $0.ts >= stop - HeartRateRecovery.maximumContinuousGapSeconds && $0.ts < stop
                    && (30...250).contains($0.bpm)
            }?.ts ?? stop
            let interrupted = try Bool.fetchOne(db, sql: """
                SELECT EXISTS (
                    SELECT 1 FROM event WHERE deviceId = ? AND ts BETWEEN ? AND ?
                      AND kind IN ('WRIST_OFF', 'WRIST_OFF(10)', 'BLE_CONNECTION_UP', 'BLE_CONNECTION_UP(11)',
                                   'BLE_CONNECTION_DOWN', 'BLE_CONNECTION_DOWN(12)')
                )
                """, arguments: [deviceId, from, endpoint.ts])
            if interrupted == true { return (hr, false) }
            let rows = try Row.fetchCursor(db, sql: """
                SELECT ts, payloadJSON FROM event
                WHERE deviceId = ? AND kind = ? AND ts <= ? AND ts >= COALESCE((
                    SELECT MAX(ts) FROM event WHERE deviceId = ? AND kind = ? AND ts <= ?
                ), ?)
                ORDER BY ts
                """, arguments: [deviceId, StandardHRMapping.contactEventKind, endpoint.ts,
                                  deviceId, StandardHRMapping.contactEventKind, from, from])
            var hasAnchor = false
            while let row = try rows.next() {
                let sample = try StandardHRMapping.contactSample(ts: row["ts"], payloadJSON: row["payloadJSON"])
                guard sample.contact == .supportedDetected else { return (hr, false) }
                if sample.ts <= from { hasAnchor = true }
            }
            return (hr, hasAnchor)
        }
    }

    public static func workoutEffort(
        start: Int,
        end: Int,
        source: String = "",
        deviceId: String = "",
        sport: String = "",
        hrMaxOverride: Int,
        age: Int,
        restingHr: Int? = nil,
        isAuthoritativeCessation: Bool = false,
        resumedAtTs: Int? = nil,
        hasContinuousContact: Bool = true,
        reader: StoreReader
    ) async -> WorkoutEffortOutput? {
        // Reject malformed/absurd wire epochs before doing date or endpoint arithmetic.
        guard start > 0, start < end, end <= 253_402_300_799 else { return nil }
        let resolvedMax = await CoreAnalysis.passHRmax(overrideBpm: hrMaxOverride, age: age, store: reader.store)
        let rhrVal: Double
        let rhrSource: String
        if let explicit = restingHr, explicit > 0 {
            rhrVal = Double(explicit)
            rhrSource = "daily"
        } else {
            let dayKey = HostTimeZone.dayKey(forEpoch: start)
            if let rowRhr = await dailyRows(from: dayKey, to: dayKey, reader: reader).first?.restingHr, rowRhr > 0 {
                rhrVal = Double(rowRhr)
                rhrSource = "daily"
            } else {
                rhrVal = StrainScorer.defaultRestingHR
                rhrSource = "default"
            }
        }

        let ids = source == "manual" && !deviceId.isEmpty
            ? [deviceId]
            : WorkoutPhysiology.deviceIds(source: source, activeStrapId: reader.activeDeviceId,
                                          importedIds: reader.importedReadIds)
        let window = start..<end
        let trace = await effortTrace(reader: reader, deviceIds: ids, from: start, to: end - 1)
        let workoutHr = trace.hr
        let evidence = trace.evidence

        let effort = StrainScorer.score(
            workoutHr,
            window: window,
            maxHR: resolvedMax.bpm,
            maxHRSource: resolvedMax.source.rawValue,
            restingHR: rhrVal,
            restingHRSource: rhrSource,
            lowIntensity: .counted,
            strengthLoad: 0,
            validity: .report,
            zoneScheme: .hrr50,
            validityEvidence: evidence
        )
        // Held peak and trim need one sensor; a display/aggregate union cannot support them.
        let peakHeld = ids.count == 1
            ? StrainScorer.sustainedPeakDetail(workoutHr, validityEvidence: evidence).map { Int($0.bpm) } : nil
        let trim = ids.count == 1
            ? WorkoutTrim.trim(hr: workoutHr, window: window, restingHR: rhrVal, validityEvidence: evidence)
            : WorkoutTrim.Result(start: start, end: end, trimmed: false)
        var recoveryOutcome: Result<HeartRateRecovery.Strict60Result, HeartRateRecovery.Strict60Refusal> =
            .failure(.nonAuthoritativeCessation)
        if isAuthoritativeCessation, source == "manual", let id = ids.first,
           !deviceId.isEmpty, !sport.isEmpty,
           (try? await reader.store.workouts(deviceId: id, from: start, to: start, limit: Int.max))?
               .contains(where: { $0.source == source && $0.sport == sport && $0.endTs == end }) == true {
            let blockedUntil = end + HeartRateRecovery.strict60TargetSeconds + HeartRateRecovery.strict60ToleranceSeconds
            let resumed = await reader.rawWorkoutRows(from: end, to: blockedUntil, dismissedDetectedSpans: [])
                .contains(where: { $0.startTs >= end && $0.startTs <= blockedUntil })
            if resumed {
                recoveryOutcome = .failure(.resumedActivity)
            } else if !hasContinuousContact {
                recoveryOutcome = .failure(.unverifiedContact)
            } else {
                if let recovery = await recoveryTrace(reader: reader, deviceId: id, workoutStart: start,
                                                      stop: end, measurementEnd: blockedUntil) {
                    recoveryOutcome = HeartRateRecovery.assessStrict60(
                        samples: recovery.hr, workoutStart: start, cessationTs: end,
                        maxHR: resolvedMax.bpm ?? Double(StrainScorer.defaultMaxHR()),
                        isAuthoritativeCessation: true, resumedAtTs: resumedAtTs, hasContinuousContact: recovery.contact)
                } else {
                    recoveryOutcome = .failure(.discontinuousTrace)
                }
            }
        }
        let strictHrr = try? recoveryOutcome.get()
        let refusal: String?
        if case .failure(let reason) = recoveryOutcome { refusal = reason.rawValue } else { refusal = nil }
        return WorkoutEffortOutput(
            effort: effort,
            analysisRecipe: AnalysisRecipe.currentVersion,
            peakHeld: peakHeld,
            hrr60: strictHrr?.hrr60Bpm,
            hrrEndHr: strictHrr?.endHR,
            hrrRefusalReason: refusal,
            trim: trim
        )
    }

    /// The canonical workout reader filters on start time. Include older rows that overlap this day.
    private static func effortWorkoutReadStart(reader: StoreReader, windowStart: Int) async -> Int {
        let recentStart = windowStart - WorkoutSource.maxManualSpanSeconds
        let ids = StoreReader.workoutNamespaces(rawIds: reader.rawPhysiologyReadIds)
        return (try? await reader.store.registryWriter.read { db in
            var start = recentStart
            for id in ids {
                if let older = try Int.fetchOne(db, sql: """
                    SELECT MIN(startTs) FROM workout
                    WHERE deviceId = ? AND startTs < ? AND endTs > ?
                    """, arguments: [id, start, windowStart]) {
                    start = older
                }
            }
            if let older = try Int.fetchOne(db, sql: """
                SELECT MIN(startedAtTs) FROM trainingWorkoutNative
                WHERE startedAtTs < ? AND endedAtTs > ?
                """, arguments: [start, windowStart]) {
                start = older
            }
            return start
        }) ?? recentStart
    }

    public static func dayEffort(
        day: String,
        hrMaxOverride: Int,
        age: Int,
        restingHr: Int? = nil,
        dismissedWorkouts: [String] = [],
        curve: Bool = false,
        reader: StoreReader,
        now: Date = Date()
    ) async -> DayEffortOutput? {
        guard day.utf8.count == 10, let bounds = HostTimeZone.dayBoundsEpoch(forDayKey: day),
              HostTimeZone.dayKey(forEpoch: bounds.start) == day else { return nil }
        let todayKey = HostTimeZone.dayKey(for: now)
        let windowStart = bounds.start
        let windowEnd = day == todayKey
            ? max(windowStart, min(bounds.end, Int(now.timeIntervalSince1970) + 1))
            : bounds.end

        let resolvedMax = await CoreAnalysis.passHRmax(overrideBpm: hrMaxOverride, age: age, store: reader.store)
        let rhrVal: Double
        let rhrSource: String
        if let explicit = restingHr, explicit > 0 {
            rhrVal = Double(explicit)
            rhrSource = "daily"
        } else if let rowRhr = await dailyRows(from: day, to: day, reader: reader).first?.restingHr, rowRhr > 0 {
            rhrVal = Double(rowRhr)
            rhrSource = "daily"
        } else {
            rhrVal = StrainScorer.defaultRestingHR
            rhrSource = "default"
        }

        let trace = await effortTrace(reader: reader, deviceIds: reader.rawPhysiologyReadIds,
                                      from: windowStart, to: windowEnd - 1)
        let workoutReadStart = await effortWorkoutReadStart(reader: reader, windowStart: windowStart)
        let rawWorkouts = await reader.rawWorkoutRows(from: workoutReadStart, to: windowEnd - 1,
                                                      dismissedDetectedSpans: dismissedWorkouts)
        let spans: [Range<Int>] = rawWorkouts.compactMap { w in
            let s = max(windowStart, w.startTs)
            let e = min(windowEnd, w.endTs)
            return s < e ? (s..<e) : nil
        }

        let effort = StrainScorer.score(
            trace.hr,
            window: windowStart..<windowEnd,
            maxHR: resolvedMax.bpm,
            maxHRSource: resolvedMax.source.rawValue,
            restingHR: rhrVal,
            restingHRSource: rhrSource,
            lowIntensity: .countedIn(spans),
            strengthLoad: 0,
            validity: .report,
            zoneScheme: .hrr50,
            validityEvidence: trace.evidence
        )
        return DayEffortOutput(
            day: day,
            windowStart: windowStart,
            windowEnd: windowEnd,
            effort: effort,
            analysisRecipe: AnalysisRecipe.currentVersion,
            curve: curve ? effortCurve(trace.hr, from: windowStart, to: windowEnd, maxHR: resolvedMax.bpm,
                                       restingHR: rhrVal, lowIntensity: .countedIn(spans),
                                       validityEvidence: trace.evidence) : nil
        )
    }

    /// Whether this install holds ANY day at all: the first-run question both Today screens ask before they
    /// offer to connect a wearable. Uses O(1) `EXISTS` probes on the `(deviceId, day)` primary key scoped
    /// strictly to `reader` (`importedReadIds`, `computedReadIds`, plus `activityFileSource` with `steps > 0`),
    /// matching `dailyRows` semantics without scanning 10 years of rows.
    public static func hasAnyDay(reader: StoreReader) async -> Bool {
        let scopedIds = Array(Set(reader.importedReadIds + reader.computedReadIds))
        let activitySource = ScoreProvenance.activityFileSource
        return (try? await reader.store.registryWriter.read { db in
            for id in scopedIds {
                if try Bool.fetchOne(
                    db,
                    sql: "SELECT EXISTS(SELECT 1 FROM dailyMetric WHERE deviceId = ? LIMIT 1)",
                    arguments: [id]
                ) == true {
                    return true
                }
            }
            return try Bool.fetchOne(
                db,
                sql: "SELECT EXISTS(SELECT 1 FROM dailyMetric WHERE deviceId = ? AND steps > 0 LIMIT 1)",
                arguments: [activitySource]
            ) ?? false
        }) ?? false
    }

    /// The daily rows as the iPhone's `Repository.days` holds them: imports win a day, the core's own rows fill it, a
    /// hand-edited night's sleep comes from the edit, and an activity file supplies steps a day lacks. What
    /// Android's classic screens read instead of Room's merge (parity plan 1.3).
    public static func dailyRows(from: String, to: String, reader: StoreReader) async -> [DailyMetric] {
        let start = Int(WeightSeries.date(forDay: from)?.timeIntervalSince1970 ?? 0) - 86_400
        let end = Int(WeightSeries.date(forDay: to)?.timeIntervalSince1970 ?? Date().timeIntervalSince1970) + 2 * 86_400
        let sessions = await reader.allSleepSessions(from: start, to: end)
        let merged = StoreReader.applyingEditedSleepSessions(sessions, to: StoreReader.mergeDaily(
            imported: await reader.unionDailyMetrics(from: from, to: to),
            computed: await reader.unionComputedDailyMetrics(from: from, to: to),
            userEditedDays: StoreReader.userEditedDays(sessions)))
        let activityFile = (try? await reader.store.dailyMetrics(deviceId: ScoreProvenance.activityFileSource,
                                                                 from: from, to: to)) ?? []
        return StoreReader.mergeActivityFileSteps(into: merged, activityFile)
    }

    /// Imported days with the computed rows filling their gaps, one row per day (`Repository`'s daily cache).
    private static func merged(from: String, to: String, reader: StoreReader) async -> [DailyMetric] {
        StoreReader.mergeDaily(imported: await reader.unionDailyMetrics(from: from, to: to),
                               computed: await reader.unionComputedDailyMetrics(from: from, to: to))
    }

    /// Rest has no daily column: the imported series wins a day, the computed one fills it, the active strap
    /// wins within each layer (`Repository.exploreSeries`' order).
    ///
    /// A day whose night the wearer edited reads the computed score only: the imported one was measured on the
    /// night as it was, so beside the edited window it is stale. With no computed score the day has no Rest.
    private static func restSeries(from: String, to: String, reader: StoreReader) async -> [Point] {
        var imported: [String: Double] = [:], computed: [String: Double] = [:]
        for id in reader.importedReadIds.reversed() {
            for p in (try? await reader.store.metricSeries(deviceId: id, key: "sleep_performance", from: from,
                                                           to: to)) ?? [] { imported[p.day] = p.value }
        }
        for id in reader.computedReadIds.reversed() {
            for p in (try? await reader.store.metricSeries(deviceId: id, key: "sleep_performance", from: from,
                                                           to: to)) ?? [] { computed[p.day] = p.value }
        }
        let lo = (HostTimeZone.startOfDayEpoch(forDayKey: from) ?? 0) - 86_400
        let hi = (HostTimeZone.startOfDayEpoch(forDayKey: to) ?? Int(Date().timeIntervalSince1970)) + 2 * 86_400
        let edited = StoreReader.userEditedDays(await reader.allSleepSessions(from: lo, to: hi))
        var byDay = computed.merging(imported) { _, i in i }
        for day in edited { byDay[day] = computed[day] }
        return byDay.sorted { $0.key < $1.key }.map { Point(day: $0.key, value: $0.value) }
    }

    /// A provider label as the Android parser reads it.
    static func token(_ label: ScoreProvenance.Label) -> String {
        switch label {
        case .name(let name): return name
        case .workoutFiles: return "#workoutFiles"
        case .nutrition: return "#nutrition"
        case .cached: return "#cached"
        }
    }

    /// Compact JSON with sorted keys, so the same answer is the same text.
    public static func json<T: Encodable>(_ value: T) -> String {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        return (try? encoder.encode(value)).flatMap { String(data: $0, encoding: .utf8) } ?? "null"
    }
}
