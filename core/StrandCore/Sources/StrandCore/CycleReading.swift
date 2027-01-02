import Foundation
import StrandAnalytics
import WhoopStore

package enum CycleTrackingStore: Sendable {
    package static let sourceId = "noop-cycle"
    package static let periodStartKey = "period_start"
    package static let loggedValue = 1.0
    package static let earliestDay = "0000-01-01"
    package static let latestDay = "9999-12-31"

    package static func periodStarts(store: WhoopStore, from: String = earliestDay, to: String = latestDay) async -> [String] {
        let rows = (try? await store.metricSeries(deviceId: sourceId, key: periodStartKey, from: from, to: to)) ?? []
        return rows.filter { $0.value >= loggedValue }.map(\.day)
    }

    package static func logPeriodStart(store: WhoopStore, day: String) async {
        _ = try? await store.upsertMetricSeries([MetricPoint(day: day, key: periodStartKey, value: loggedValue)],
                                                deviceId: sourceId)
    }
}

package enum CycleLog: Sendable {
    package static let flowKey = "flow"
    package static let symptomPrefix = "symptom."
    package static let moodPrefix = "mood."
    package static let ovulationTestKey = "ovulation_test"

    package enum Flow: Int, CaseIterable, Identifiable, Sendable {
        case spotting = 1, light, medium, heavy
        package var id: Int { rawValue }
    }

    package static let symptomIds = ["cramps", "headache", "bloating", "tender_breasts", "back_pain", "acne", "tired", "cravings"]
    package static let moodIds = ["calm", "happy", "irritable", "low", "anxious", "sensitive"]

    package struct Day: Equatable, Sendable {
        package var flow: Flow?
        package var symptoms: Set<String> = []
        package var moods: Set<String> = []
        package var ovulationTest = false
        package var isEmpty: Bool { flow == nil && symptoms.isEmpty && moods.isEmpty && !ovulationTest }

        package init(flow: Flow? = nil, symptoms: Set<String> = [], moods: Set<String> = [], ovulationTest: Bool = false) {
            self.flow = flow
            self.symptoms = symptoms
            self.moods = moods
            self.ovulationTest = ovulationTest
        }
    }

    package static func read(store: WhoopStore, from: String, to: String) async -> [String: Day] {
        let keys = ((try? await store.metricKeys(deviceId: CycleTrackingStore.sourceId)) ?? [])
            .filter { $0 == flowKey || $0 == ovulationTestKey || $0.hasPrefix(symptomPrefix) || $0.hasPrefix(moodPrefix) }
        var out: [String: Day] = [:]
        for key in keys {
            let rows = (try? await store.metricSeries(deviceId: CycleTrackingStore.sourceId, key: key, from: from, to: to)) ?? []
            for row in rows {
                var day = out[row.day] ?? Day()
                if key == flowKey {
                    day.flow = Flow(rawValue: Int(row.value.rounded()))
                } else if key == ovulationTestKey {
                    day.ovulationTest = row.value >= 1
                } else if key.hasPrefix(symptomPrefix), row.value >= 1 {
                    day.symptoms.insert(String(key.dropFirst(symptomPrefix.count)))
                } else if key.hasPrefix(moodPrefix), row.value >= 1 {
                    day.moods.insert(String(key.dropFirst(moodPrefix.count)))
                }
                out[row.day] = day
            }
        }
        return out
    }

    package static func save(store: WhoopStore, day: String, _ log: Day, previous: Day) async {
        let source = CycleTrackingStore.sourceId
        var upserts: [MetricPoint] = []
        var deletes: [String] = []
        if let flow = log.flow {
            upserts.append(MetricPoint(day: day, key: flowKey, value: Double(flow.rawValue)))
        } else if previous.flow != nil {
            deletes.append(flowKey)
        }
        if log.ovulationTest {
            upserts.append(MetricPoint(day: day, key: ovulationTestKey, value: 1))
        } else if previous.ovulationTest {
            deletes.append(ovulationTestKey)
        }
        for id in log.symptoms { upserts.append(MetricPoint(day: day, key: symptomPrefix + id, value: 1)) }
        for id in previous.symptoms.subtracting(log.symptoms) { deletes.append(symptomPrefix + id) }
        for id in log.moods { upserts.append(MetricPoint(day: day, key: moodPrefix + id, value: 1)) }
        for id in previous.moods.subtracting(log.moods) { deletes.append(moodPrefix + id) }
        if !upserts.isEmpty { _ = try? await store.upsertMetricSeries(upserts, deviceId: source) }
        for key in deletes { _ = try? await store.deleteMetricSeriesPoint(deviceId: source, day: day, key: key) }
    }

    @discardableResult
    package static func saveLoggingStart(store: WhoopStore, day: String, _ log: Day, previous: Day, starts: [String]) async -> Bool {
        await save(store: store, day: day, log, previous: previous)
        guard log.flow != nil, previous.flow == nil else { return false }
        let recent = starts.contains { start in CycleSnapshot.days(from: start, to: day).map { abs($0) < 10 } ?? false }
        if recent { return false }
        await CycleTrackingStore.logPeriodStart(store: store, day: day)
        return true
    }
}

package enum CyclePhaseReading: Sendable {
    package struct Output: Sendable {
        package let result: CyclePhaseEngine.Result
        package let curve: [Double]
    }

    package static func classify(days: [DailyMetric], loggedPeriodStarts: [String]) -> Output? {
        let tempCfg = Baselines.skinTempDeviationCfg
        guard let rhrCfg = Baselines.metricCfg["resting_hr"], let hrvCfg = Baselines.metricCfg["hrv"] else { return nil }
        let sorted = days.sorted { $0.day < $1.day }
        let skinState = Baselines.foldHistory(sorted.map { $0.skinTempDevC }, cfg: tempCfg)
        let rhrState = Baselines.foldHistory(sorted.map { $0.restingHr.map(Double.init) }, cfg: rhrCfg)
        let hrvState = Baselines.foldHistory(sorted.map { $0.avgHrv }, cfg: hrvCfg)
        var nights: [CyclePhaseEngine.Night] = []
        var curve: [Double] = []
        for d in sorted {
            let tempZ = d.skinTempDevC.map { skinState.usable ? Baselines.deviation($0, state: skinState).z : $0 / 0.3 }
            let rhrZ = rhrState.usable ? d.restingHr.map { Baselines.deviation(Double($0), state: rhrState).z } : nil
            let hrvZ = hrvState.usable ? d.avgHrv.map { Baselines.deviation($0, state: hrvState).z } : nil
            nights.append(CyclePhaseEngine.Night(day: d.day, tempZ: tempZ, rhrZ: rhrZ, hrvZ: hrvZ))
            if let fused = CyclePhaseEngine.fusedIndex(tempZ: tempZ, rhrZ: rhrZ, hrvZ: hrvZ) { curve.append(fused) }
        }
        return Output(result: CyclePhaseEngine.classify(nights, baselineUsable: skinState.usable,
                                                         loggedPeriodStarts: loggedPeriodStarts),
                      curve: curve)
    }
}

package enum CyclePagePhase: String, CaseIterable, Sendable {
    case period, follicular, shift, luteal

    package var patternPhase: CycleTrainingPattern.Phase? {
        switch self {
        case .period: return .period
        case .follicular: return .follicular
        case .luteal: return .luteal
        case .shift: return nil
        }
    }
}

package struct CycleSnapshot: Sendable {
    package var cycleDay: Int?
    package var dayRange: ClosedRange<Int>?
    package var length: Int
    package var phase: CyclePagePhase?
    package var shiftDay: Int?
    package var periodLength: Int
    package var nextWindow: ClosedRange<Int>?
    package var temps: [(day: Int, value: Double)] = []
    package var startDay: String?
    package var periodDays: Set<String> = []
    package var compare: Compare?
    package var cyclesSeen: Int
    package var engineConfidence: CyclePhaseEngine.Confidence?
    package var moodsThisPhase: [String: Int] = [:]
    package var fertile: FertileWindow.Estimate?
    package var fertileDays: Set<String> = []

    package struct Compare: Sendable {
        package var tempDelta: Double?
        package var rhrDelta: Double?
        package var hrvDelta: Double?
        package var chargeNow: Double?
        package var chargeBefore: Double?
        package var wakeNow: Double?
        package var wakeBefore: Double?
        /// The nights of the two parts of the cycle. A mean rests on those of them with a value.
        package var nightsNow = 0, nightsBefore = 0
    }

    package var fertileStatus: FertileWindow.Status? {
        guard let fertile, let cycleDay else { return nil }
        return FertileWindow.status(fertile, cycleDay: cycleDay)
    }

    package var fertileStartDayAhead: String? {
        guard case .before? = fertileStatus, let fertile, let startDay else { return nil }
        return Self.add(fertile.firstDay - 1, to: startDay)
    }

    package func isFertile(day d: Int) -> Bool {
        guard let fertile else { return false }
        return (fertile.firstDay...fertile.lastDay).contains(d)
    }

    package var wheelDays: Int { min(45, max(length, cycleDay ?? 0, (cycleDay ?? 0) + (nextWindow?.upperBound ?? 0))) }
    package var todayOnWheel: Int? { cycleDay ?? dayRange.map { ($0.lowerBound + $0.upperBound) / 2 } }
    package var tempFloor: Double { min(-0.4, (temps.map(\.value).min() ?? 0) - 0.1) }
    package var tempCeiling: Double { max(0.5, (temps.map(\.value).max() ?? 0) + 0.1) }

    package func phase(onDay d: Int) -> CyclePagePhase? {
        if d <= periodLength, cycleDay != nil { return .period }
        guard let shift = shiftDay else { return (todayOnWheel.map { d <= $0 } ?? false) ? .follicular : nil }
        if d < shift - 1 { return .follicular }
        if d <= shift + 1 { return .shift }
        return .luteal
    }

    package static func make(result: CyclePhaseEngine.Result?, starts: [String], log: [String: CycleLog.Day],
                            days: [DailyMetric], today: String, showFertile: Bool = false) -> CycleSnapshot {
        let lastStart = starts.filter { $0 <= today }.max()
        let current = lastStart.flatMap { s in (diff(s, today) ?? 99) <= 45 ? s : nil }
        let cycleDay = current.flatMap { diff($0, today).map { $0 + 1 } }

        let sortedStarts = starts.sorted()
        let gaps = zip(sortedStarts, sortedStarts.dropFirst()).compactMap { diff($0, $1) }.filter { (21...40).contains($0) }.sorted()
        let length = result?.cycleLengthDays ?? (gaps.isEmpty ? CyclePhaseEngine.defaultCycleDays : gaps[gaps.count / 2])

        func window(_ s: String) -> [String] { (0..<10).compactMap { add($0, to: s) } }
        var periodDays = Set<String>()
        for s in sortedStarts {
            let w = window(s)
            let flowed = w.enumerated().filter { log[$0.element]?.flow != nil }.map(\.offset)
            let n = max(flowed.max().map { $0 + 1 } ?? 5, 1)
            w.prefix(n).forEach { periodDays.insert($0) }
        }
        for (k, d) in log where d.flow != nil { periodDays.insert(k) }
        var periodLength = 5
        if let current, let last = window(current).enumerated().filter({ log[$0.element]?.flow != nil }).map(\.offset).max() {
            periodLength = last + 1
        }

        let shiftDay: Int? = current.flatMap { start in
            result?.shiftMarkers.map(\.day).filter { $0 > start && $0 <= today }.max().flatMap { diff(start, $0).map { $0 + 1 } }
        }

        var phase: CyclePagePhase?
        if let cycleDay, cycleDay <= periodLength {
            phase = .period
        } else if let cycleDay, let shiftDay {
            phase = cycleDay < shiftDay - 1 ? .follicular : (cycleDay <= shiftDay + 1 ? .shift : .luteal)
        } else if let result {
            switch result.phase {
            case .follicular: phase = .follicular
            case .periOvulatory: phase = .shift
            case .luteal: phase = .luteal
            case .unknown, .learning: phase = nil
            }
        }

        let nextWindow: ClosedRange<Int>? = result?.nextPeriodWindow.flatMap { w in
            guard let lo = diff(today, w.earliestDay), let hi = diff(today, w.latestDay), hi >= lo else { return nil }
            return lo...hi
        }

        var snap = CycleSnapshot(cycleDay: cycleDay,
                                 dayRange: (result?.cycleDayLow).flatMap { lo in result?.cycleDayHigh.map { lo...max(lo, $0) } },
                                 length: length, phase: phase, shiftDay: shiftDay, periodLength: periodLength,
                                 nextWindow: nextWindow, startDay: current, periodDays: periodDays,
                                 cyclesSeen: starts.count, engineConfidence: result?.confidence)

        if let current {
            let byDay = Dictionary(days.map { ($0.day, $0) }, uniquingKeysWith: { a, _ in a })
            var nights: [(day: Int, metric: DailyMetric)] = []
            for offset in 0..<(cycleDay ?? 0) {
                guard let key = add(offset, to: current), let m = byDay[key] else { continue }
                nights.append((offset + 1, m))
            }
            snap.temps = nights.compactMap { n in n.metric.skinTempDevC.map { (n.day, $0) } }
            if let shiftDay, phase == .luteal {
                let before = nights.filter { $0.day > periodLength && $0.day < shiftDay - 1 }.map(\.metric)
                let after = nights.filter { $0.day > shiftDay + 1 }.map(\.metric)
                // The days that the two filters above take of the cycle, with a reading or without.
                let daysNow = MeanStretch(days: max(0, (cycleDay ?? 0) - shiftDay - 1))
                let daysBefore = MeanStretch(days: max(0, shiftDay - 2 - periodLength))
                func now(_ f: (DailyMetric) -> Double?) -> Double? { daysNow.mean(after.compactMap(f)) }
                func earlier(_ f: (DailyMetric) -> Double?) -> Double? { daysBefore.mean(before.compactMap(f)) }
                func delta(_ f: (DailyMetric) -> Double?) -> Double? { now(f).flatMap { a in earlier(f).map { a - $0 } } }
                snap.compare = Compare(tempDelta: delta { $0.skinTempDevC },
                                       rhrDelta: delta { $0.restingHr.map(Double.init) },
                                       hrvDelta: delta { $0.avgHrv },
                                       chargeNow: now(\.recovery),
                                       chargeBefore: earlier(\.recovery),
                                       wakeNow: now { $0.disturbances.map(Double.init) },
                                       wakeBefore: earlier { $0.disturbances.map(Double.init) },
                                       nightsNow: after.count, nightsBefore: before.count)
                for n in nights where n.day > shiftDay + 1 {
                    for m in log[n.metric.day]?.moods ?? [] { snap.moodsThisPhase[m, default: 0] += 1 }
                }
            }
        }
        if showFertile, let current, let cycleDay {
            let all = cycles(starts: starts, log: log, result: result).sorted { $0.start > $1.start }
            let pastRises: [Int] = all.dropFirst().compactMap { c in
                guard let shift = c.shift else { return nil }
                return diff(c.start, shift).map { $0 + 1 }
            }
            let testDay = (0..<cycleDay).first { offset in
                add(offset, to: current).map { log[$0]?.ovulationTest == true } ?? false
            }.map { $0 + 1 }
            if let estimate = FertileWindow.estimate(pastRiseDays: pastRises, currentRiseDay: shiftDay, positiveTestDay: testDay) {
                snap.fertile = estimate
                for d in estimate.firstDay...estimate.lastDay {
                    if let key = add(d - 1, to: current) { snap.fertileDays.insert(key) }
                }
            }
        }
        return snap
    }

    package static func cycles(starts: [String], log: [String: CycleLog.Day], result: CyclePhaseEngine.Result?) -> [CycleTrainingPattern.Cycle] {
        let sorted = starts.sorted()
        let shifts = (result?.shiftMarkers ?? []).map(\.day).sorted()
        return sorted.enumerated().map { i, start in
            let end = i + 1 < sorted.count ? sorted[i + 1] : CycleTrackingStore.latestDay
            let shift = shifts.first { $0 > start && $0 < end }
            let flowed = (0..<10).filter { offset in add(offset, to: start).map { log[$0]?.flow != nil } ?? false }.max()
            return CycleTrainingPattern.Cycle(start: start, shift: shift, periodDays: flowed.map { $0 + 1 } ?? 5)
        }
    }

    package static func days(from a: String, to b: String) -> Int? {
        guard let x = CivilDate(iso: a), let y = CivilDate(iso: b) else { return nil }
        return x.days(to: y)
    }

    private static func diff(_ a: String, _ b: String) -> Int? { days(from: a, to: b) }

    package static func add(_ n: Int, to key: String) -> String? {
        CivilDate(iso: key)?.addingDays(n)?.iso
    }
}

package enum CyclePatternReading: Sendable {
    package static func learn(reader: StoreReader, cycles: [CycleTrainingPattern.Cycle], dismissedWorkouts: [String],
                             now: Int = Int(Date().timeIntervalSince1970)) async -> CycleTrainingPattern.Result {
        let days = 365
        let fusion = await TrainingSessionResolver.read(reader: reader, from: now - days * 86_400, to: now + 86_400,
                                                        dismissedDetectedSpans: dismissedWorkouts)
        let history = await StrengthHistoryReader.read(store: reader.store, days: days, now: now) { fusion }
        let summaries = history.workouts.map { StrengthSession.summarize($0, templates: history.templates) }
        let rated = (try? await reader.store.trainingSessionRatings(from: now - 400 * 86_400, to: now)) ?? []
        func day(_ ts: Int) -> String { GooseDay(of: ts).iso }
        let ratings = SessionRatings(sessions: fusion.sessions, ratings: rated)
        var used = Set<String>()
        var sessions: [CycleTrainingPattern.Session] = []
        for s in summaries {
            // The strength session that holds these sets. They can begin a while after the strap's workout did.
            let session = fusion.sessions.filter {
                $0.kind == .strength && $0.row.startTs - 1_800 <= s.startTs && s.startTs <= max($0.row.endTs, $0.row.startTs + 1_800)
            }.min { abs($0.row.startTs - s.startTs) < abs($1.row.startTs - s.startTs) }
            if let session { used.insert(session.id) }
            sessions.append(.init(day: day(s.startTs), rpe: session.flatMap { ratings.rating(of: $0) }?.rpe ?? s.meanRpe,
                                  volumeKg: s.volumeLoadKg > 0 ? s.volumeLoadKg : nil, kind: s.title))
        }
        for session in fusion.sessions where !used.contains(session.id) {
            if let rating = ratings.rating(of: session) { sessions.append(.init(day: day(session.row.startTs), rpe: rating.rpe)) }
        }
        for r in ratings.others { sessions.append(.init(day: day(r.workoutStartTs), rpe: r.rpe)) }
        return CycleTrainingPattern.analyse(sessions: sessions, cycles: cycles)
    }
}
