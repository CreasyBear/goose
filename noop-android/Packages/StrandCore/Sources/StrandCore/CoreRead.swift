import Foundation
import StrandAnalytics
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
        public init(value: Int?) { self.value = value }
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
        public var spo2Source: String? = nil
        public var skinTempDev: Double?, steps: Int?
        /// Who supplied the Charge, Effort and Rest inputs, as the hero names them (`ScoreProvenance.label`):
        /// a name as is, or "#workoutFiles", "#nutrition" or "#cached" for the words each platform translates.
        public var heroSource: [String] = []
        /// Additive Core 6 contract fields (zero ABI break).
        public var editedSleep: Bool = false
        public var chargeConfidence: String? = nil
        public var chargeBaselineNights: Int? = nil
        public var feverFlagged: Bool = false
        /// False only while last night is provably cut short by an unfinished sync: its data ends at the recorded wake, and
        /// that was 45 minutes ago or more. A strap that stays on after the wake does not unsettle a night.
        public var sleepSettled: Bool = true
        public var wakeTarget: WakeTarget?
        public var nightRef: NightRef? = nil
        /// The full judgement behind `sleepSettled`, for today's night. Nil when it was not judged: a past day, a night the
        /// wearer edited, or no night.
        public var sleepVerdict: SleepWindowSettledness.Verdict? = nil
        /// True when today's wake sits well before the wearer's habit, for an optional note beside the score. Nil otherwise.
        public var wakeMayBeEarly: Bool? = nil
        /// Set when the day has no resting heart rate of its own and its strain was scored with the nights around it:
        /// the rate, how many nights, the first and the last. A page says so beside the strain.
        public var effortRestingHeartRate: RestingHeartRate? = nil
        /// Why there is no strain, when `effort` is nil and the reason is known: nothing worn, or no maximum or no
        /// resting heart rate. For the rest ask `dayEffort`.
        public var effortRefusal: StrainScorer.Refusal? = nil
        /// Set when the days Recovery is compared with could not be told, so `chargeConfidence` and
        /// `chargeBaselineNights` say nothing about the wearer (`ChargeDriversOutput.inputError`).
        public var chargeInputError: String? = nil
        /// Where each score comes from, nil when there is no such score. On a day with both, the strap's.
        public var chargeSource: ScoreSource? = nil, effortSource: ScoreSource? = nil, restSource: ScoreSource? = nil
        /// Set when the day also holds this score from another source, which is not shown (`DayScore.alsoFrom`).
        public var chargeAlsoFrom: ScoreSource? = nil, effortAlsoFrom: ScoreSource? = nil, restAlsoFrom: ScoreSource? = nil
        /// "red", "yellow" or "green" for `charge` (`RecoveryScorer.band`), nil without one. No page works it out again.
        public var recoveryBand: String? = nil
        /// True while Goose's own scores of this day are still to come (`DayScores.isBeingWorkedOut`), else nil.
        public var scoresBeingWorkedOut: Bool? = nil
        /// Where `hrv` and `restingHr` are from and what they rest on, or why they are missing. Nil on a day without a night.
        public var hrvReading: NightReading? = nil, restingHrReading: NightReading? = nil
    }

    /// How a figure of the night stands.
    public struct NightReading: Codable, Equatable, Sendable {
        /// Nil when there is no figure.
        public var source: ScoreSource?
        /// The minutes of the night with enough readings in them: clean beats for HRV, heart rate for the resting rate. Nil
        /// when nobody counted: the figure was imported, another device measured it, or Goose worked it out before it
        /// counted. That is not zero, and such a figure stands. So a figure of the strap without minutes is one of the old
        /// rule.
        public var minutes: Int?
        /// How many a night needs before Goose gives it a figure.
        public var minutesNeeded: Int
        public var missing: MissingFigure?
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

    /// The main night of one day: the one the wearer woke from on `dayIso`. `stages` is the timeline (empty for an
    /// imported night that stores totals only), `minutes` the stage totals, summed over the night's blocks.
    ///
    /// Invariant: deep, REM, light, `minutes.wake` and `unstagedMinutes` add up to the time in bed, `startTs` to
    /// `endTs`. (An import whose own totals are longer than its night keeps them, and nothing is unstaged.)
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
        public var nightRef: NightRef? = nil
        public var actionBlocks: [SleepBlock]? = nil
        /// The day the wearer woke on ("yyyy-MM-dd").
        public var dayIso: String = ""
        /// Where the night came from, `nightRef.originKind`: `physicalStrap` and `computedFromStrap` are the strap,
        /// `healthImport` an import, `manual` one the wearer added. `edited` says beside it that they changed it.
        public var source: String? = nil
        /// Minutes in bed without a stage: not read by the strap, or slept in a block that has no stages.
        public var unstagedMinutes: Double = 0
        /// The part of `unstagedMinutes` that was sleep. Time asleep is deep, REM, light and this.
        public var unstagedAsleepMinutes: Double = 0
        /// False while last night is still arriving (SHARED-043). Its figures are not final and no score goes with them.
        public var settled: Bool = true
    }

    /// What a night comes to, for a page that sets two nights side by side. An import can hold what a night came to and
    /// not when it was. Such a night has no `Night`, and it has figures all the same.
    public struct NightFigures: Codable, Equatable, Sendable {
        /// The day the wearer woke on ("yyyy-MM-dd").
        public var dayIso: String
        public var asleepMinutes: Double?
        /// The stages. nil where it is not known, and never 0 for that.
        public var deepMinutes: Double?, remMinutes: Double?, lightMinutes: Double?, awakeMinutes: Double?
        public var restingHr: Int?, hrv: Double?
        /// nil without the hours: there is no telling which readings were of that night.
        public var lowestHeartRate: LowestHeartRate?
        /// False when only the totals are stored. There is then no bed time, no wake time and no chart.
        public var hasHours: Bool
        /// Where the night came from, in the words of `Night.source`.
        public var source: String?
        /// For sample data, which has no store to ask. A read answers with `nightFigures`.
        public init(dayIso: String, asleepMinutes: Double? = nil, deepMinutes: Double? = nil, remMinutes: Double? = nil,
                    lightMinutes: Double? = nil, awakeMinutes: Double? = nil, restingHr: Int? = nil, hrv: Double? = nil,
                    lowestHeartRate: LowestHeartRate? = nil, hasHours: Bool, source: String? = nil) {
            self.dayIso = dayIso; self.asleepMinutes = asleepMinutes; self.deepMinutes = deepMinutes
            self.remMinutes = remMinutes; self.lightMinutes = lightMinutes; self.awakeMinutes = awakeMinutes
            self.restingHr = restingHr; self.hrv = hrv; self.lowestHeartRate = lowestHeartRate
            self.hasHours = hasHours; self.source = source
        }
    }

    public struct SleepBlock: Codable, Equatable, Sendable {
        public let detectedStartTs: Int
        public let startTs: Int
        public let endTs: Int
    }

    /// A sleep block off a day's main night (`SleepNight.naps`), with its asleep minutes.
    public struct Nap: Codable, Equatable, Sendable {
        public var startTs: Int, endTs: Int, asleepMinutes: Double
        public var nightRef: NightRef? = nil
        /// False when the strap read nothing during the nap: `asleepMinutes` is 0 and means "not measured".
        public var measured: Bool = true
        /// What the nap adds to a sum of the day's sleep. Less than `asleepMinutes` when a part of it lies in the night,
        /// which has those minutes already.
        public var countedMinutes: Double = 0
        /// What the strap found in the hours of a nap the wearer set.
        public var strapFound: SleepBlock? = nil
    }

    /// Who a score comes from. `strap`: Goose worked it out from the strap's own readings. `imported`: WHOOP did, and the
    /// wearer imported it. `otherDevice`: Goose worked it out from what another watch or ring measured.
    public enum ScoreSource: String, Codable, Sendable { case strap, imported, otherDevice }

    /// One score of a day, as every page shows it.
    public struct DayScore: Codable, Equatable, Sendable {
        public var value: Double
        public var source: ScoreSource
        /// The name of the `otherDevice` ("Apple Watch", "Oura"), nil for the other two.
        public var device: String?
        /// Set when the day also holds this score from another source, which is not shown. The page then names `source`,
        /// also when it is the strap.
        public var alsoFrom: ScoreSource?
        /// Strain so far: the day is not over.
        public var isOpen: Bool
        public init(value: Double, source: ScoreSource, device: String? = nil, alsoFrom: ScoreSource? = nil,
                    isOpen: Bool = false) {
            self.value = value; self.source = source; self.device = device; self.alsoFrom = alsoFrom; self.isOpen = isOpen
        }
    }

    /// The three scores of a day, nil where it has none.
    public struct DayScores: Codable, Equatable, Sendable {
        public var day: String
        public var charge: DayScore?, effort: DayScore?, rest: DayScore?
        /// The strap has this day's heart rate and no pass has been over it (`CoreAnalysis.daysToWorkOut`). An imported
        /// score here is not the last word, because Goose's own takes its place, and a missing one is not "none". The
        /// page says "being worked out" beside the source, or in place of the score.
        public var isBeingWorkedOut: Bool
        public init(day: String, charge: DayScore? = nil, effort: DayScore? = nil, rest: DayScore? = nil,
                    isBeingWorkedOut: Bool = false) {
            self.day = day; self.charge = charge; self.effort = effort; self.rest = rest
            self.isBeingWorkedOut = isBeingWorkedOut
        }
    }

    /// One value of a metric on one day.
    public struct Point: Codable, Equatable, Sendable {
        public var day: String, value: Double
        public var stepSource: String?
        public var spo2Source: String?
        /// The day, or the night it is measured in, is not over: today's strain and steps so far, and what a settling
        /// night has shown yet. Drawn as unfinished, and left out of an average (TRENDS-009, SHARED-043).
        public var isOpen: Bool
        /// Where a Recovery, Strain or Rest comes from, and an HRV, a resting heart rate or a time asleep. A list of nights
        /// counts the two kinds with it. Nil for any other measurement.
        public var source: ScoreSource?
        /// Of a score: `DayScore.alsoFrom` and `DayScore.device`.
        public var alsoFrom: ScoreSource?, device: String?
        /// Of a score: true while Goose's own of this day is still to come (`DayScores.isBeingWorkedOut`), else nil.
        public var isBeingWorkedOut: Bool?
        public init(day: String, value: Double, stepSource: String? = nil, spo2Source: String? = nil,
                    isOpen: Bool = false, source: ScoreSource? = nil, alsoFrom: ScoreSource? = nil, device: String? = nil,
                    isBeingWorkedOut: Bool? = nil) {
            self.day = day; self.value = value; self.stepSource = stepSource; self.spo2Source = spo2Source
            self.isOpen = isOpen; self.source = source; self.alsoFrom = alsoFrom; self.device = device
            self.isBeingWorkedOut = isBeingWorkedOut
        }
    }

    /// The mean heart rate of one five-minute stretch; `ts` is its start in unix seconds.
    public struct HeartPoint: Codable, Equatable, Sendable {
        public var ts: Int, bpm: Double
        public init(ts: Int, bpm: Double) { self.ts = ts; self.bpm = bpm }
    }

    /// The lowest heart rate of a night, and the start of the five minutes it is the mean of, in unix seconds.
    public struct LowestHeartRate: Codable, Equatable, Sendable {
        public var bpm: Double, at: Int
        public init(bpm: Double, at: Int) { self.bpm = bpm; self.at = at }
    }

    /// The metrics a trend screen can chart.
    public enum Metric: String, CaseIterable, Sendable {
        case charge, effort, rest, hrv, restingHr, sleepMinutes, respRate
        /// Calibrated SpO2, resolved steps and the day rows' skin-temperature deviation, as Today's tiles draw them
        /// (`LiquidTodayView` `kSparks` "spo2", "steps", "skin_temp").
        case spo2, steps, skinTemp, weight

        /// The three scores. The rest are measurements.
        static let scores: [Metric] = [.charge, .effort, .rest]
        /// The name a score is stored under, nil for a measurement.
        var scoreKey: String? {
            switch self {
            case .charge: return "recovery"
            case .effort: return "strain"
            case .rest: return "sleep_performance"
            default: return nil
            }
        }
        /// The score stored under `key`, nil when `key` is a measurement.
        static func score(storedAs key: String) -> Metric? { scores.first { $0.scoreKey == key } }
    }

    // MARK: Nothing stored, and not read
    //
    // Every read here has a version that throws when the store could not be read (`…Checked`). The one without throws
    // it away and answers "nothing", for the callers that cannot say more. A page asks the checked one.

    /// The two series other files resolve (`MetricResolver`, `WeightSeries`) answer a failed read with no days. So no
    /// days is believed only when their tables can be read.
    private static func requireReadable(_ tables: [WhoopStore.CoreReadableTable], reader: StoreReader) async throws {
        try await reader.store.verifyCoreTablesReadable(tables)
    }

    public static func day(_ day: String, reader: StoreReader, now: Date = Date()) async -> Day? {
        try? await dayChecked(day, reader: reader, now: now)
    }

    /// The day, or nil when nothing is stored for it. Throws when it could not be read.
    public static func dayChecked(_ day: String, reader: StoreReader, now: Date = Date()) async throws -> Day? {
        let sleep = try await projectedSleep(from: day, to: day, reader: reader)[day]
        let group = sleep?.group ?? []
        let imported = try await reader.unionDailyMetricsChecked(from: day, to: day)
        let computed = try await reader.unionComputedDailyMetricsChecked(from: day, to: day)
        let rows = StoreReader.applyingEditedSleepSessions(group, to: StoreReader.mergeDaily(
            imported: imported, computed: computed, userEditedDays: StoreReader.userEditedDays(group)),
            unread: try await reader.unreadPartsOfEditedNights(group))
        let activityFile = try await reader.store.dailyMetrics(deviceId: ScoreProvenance.activityFileSource,
                                                               from: day, to: day)
        let merged = StoreReader.mergeActivityFileSteps(into: rows, activityFile)
        let charge = try await shownScores(.charge, from: day, to: day, reader: reader, now: now)[day]
        // A day with an Apple Watch's Recovery alone has neither a row nor a night here.
        let hasNight = !merged.isEmpty || sleep?.main != nil
        guard hasNight || charge != nil else { return nil }
        let row = merged.first ?? DailyMetric(day: day, totalSleepMin: nil, efficiency: nil, deepMin: nil,
            remMin: nil, lightMin: nil, disturbances: nil, restingHr: nil, avgHrv: nil,
            recovery: nil, strain: nil, exerciseCount: nil)

        let rest = try await shownScores(.rest, from: day, to: day, reader: reader, now: now)[day]
        let effort = try await shownScores(.effort, from: day, to: day, row: row, reader: reader, now: now)[day]
        let steps = await MetricResolver.resolvedSteps(store: reader.store, actualWhoopSource: reader.activeDeviceId,
                                                       from: day, to: day).points.first { $0.day == day }
            .map { Int($0.value.rounded()) }
        if steps == nil { try await requireReadable([.metricSeries, .dailyMetric, .appleDaily], reader: reader) }
        let spo2 = try await spo2Points(from: day, to: day, rows: merged, reader: reader)[day]

        let editedSleep = group.contains(where: \.userEdited)
        let (settlement, wakeTarget) = try await judgeNight(day: day, group: group, reader: reader, now: now)
        var chargeCtx: ChargeDriversOutput?
        if hasNight { chargeCtx = try await evaluateChargeContext(day: day, row: row, rest: rest?.score.value, reader: reader) }
        let mergedNight = sleep?.main
        let resting = try await restingHeartRateReading(for: day, reader: reader)
        var refusal: StrainScorer.Refusal?
        if effort == nil { refusal = try await effortRefusal(day: day, resting: resting, reader: reader) }
        let waiting = try await CoreAnalysis.daysToWorkOut(from: day, to: day, reader: reader, now: now)
        var readings: (hrv: NightReading, restingHr: NightReading)?
        if hasNight { readings = try await nightReadings(day: day, row: row, imported: imported.first, reader: reader) }
        return Day(day: row.day, charge: charge?.score.value, effort: effort?.score.value, rest: rest?.score.value,
                   sleepMinutes: mergedNight?.minutes.asleep ?? row.totalSleepMin, deepMinutes: mergedNight?.minutes.deep ?? row.deepMin,
                   remMinutes: mergedNight?.minutes.rem ?? row.remMin,
                   lightMinutes: mergedNight?.minutes.light ?? row.lightMin, efficiency: mergedNight.flatMap { $0.minutes.total > 0 ? $0.minutes.asleep / $0.minutes.total : nil } ?? row.efficiency, restingHr: row.restingHr,
                   hrv: row.avgHrv, respRate: row.respRateBpm, spo2: spo2?.value, spo2Source: spo2?.spo2Source,
                   skinTempDev: row.skinTempDevC,
                   steps: steps,
                   heroSource: heroLabels([charge, effort, rest], reader: reader).map(token),
                   editedSleep: editedSleep,
                   chargeConfidence: chargeCtx?.confidence,
                   chargeBaselineNights: chargeCtx?.baselineNights,
                   feverFlagged: chargeCtx?.feverFlagged ?? false,
                   sleepSettled: settlement?.isSettled ?? true, wakeTarget: wakeTarget, nightRef: sleep?.nightRef,
                   sleepVerdict: settlement?.verdict, wakeMayBeEarly: settlement?.wakeMayBeEarly == true ? true : nil,
                   effortRestingHeartRate: effort != nil && resting?.source == .nightsAround ? resting : nil,
                   effortRefusal: refusal, chargeInputError: chargeCtx?.inputError,
                   chargeSource: charge?.score.source, effortSource: effort?.score.source, restSource: rest?.score.source,
                   chargeAlsoFrom: charge?.score.alsoFrom, effortAlsoFrom: effort?.score.alsoFrom,
                   restAlsoFrom: rest?.score.alsoFrom,
                   recoveryBand: charge.flatMap { RecoveryScorer.band(Optional($0.score.value))?.rawValue },
                   scoresBeingWorkedOut: waiting.contains(day) ? true : nil,
                   hrvReading: readings?.hrv, restingHrReading: readings?.restingHr)
    }

    /// `row` is the day as it shows: an imported value goes before a worked out one (`StoreReader.mergeDaily`).
    private static func nightReadings(day: String, row: DailyMetric, imported: DailyMetric?,
                                      reader: StoreReader) async throws -> (hrv: NightReading, restingHr: NightReading) {
        var counted = NightReadings.notCounted
        for id in reader.sourceIDs(for: .computed) {
            guard let found = try await NightReadings.stored(store: reader.store, deviceId: id.value, from: day, to: day)[day] else { continue }
            counted = found
            break
        }
        let provider = try await scoreProviders("recovery", from: day, to: day, reader: reader)[day]
        func reading(shown: Bool, imported: Bool, windows: Int?, why: MissingFigure) -> NightReading {
            let source = shown ? nightSource(imported: imported, provider: provider) : nil
            return NightReading(source: source,
                                minutes: source == .strap || !shown ? windows.map { $0 * MeasuredEnough.windowMinutes } : nil,
                                minutesNeeded: MeasuredEnough.nightWindows * MeasuredEnough.windowMinutes, missing: shown ? nil : why)
        }
        return (hrv: reading(shown: row.avgHrv != nil, imported: imported?.avgHrv != nil, windows: counted.hrvWindows,
                             why: MeasuredEnough.whyNoHRV(windows: counted.hrvWindows)),
                restingHr: reading(shown: row.restingHr != nil, imported: imported?.restingHr != nil,
                                   windows: counted.heartRateWindows,
                                   why: MeasuredEnough.whyNoRestingHeartRate(windows: counted.heartRateWindows)))
    }

    // MARK: The scores of a day

    /// Whose score a day has, in the order they are shown.
    enum ScoreLane { case own, imported }

    /// THE choice between two scores of one day (SHARED-037; the owner, 23 Dec 2026: "The score Goose worked out from the
    /// strap, with its source shown"). The one Goose worked out for the wearer's strap goes first. An imported one stands
    /// where there is none. Apple Health has none to give (`AppleHealthDay`).
    static func shownLane(own: Double?, imported: Double?) -> (lane: ScoreLane, value: Double)? {
        if let own { return (.own, own) }
        return imported.map { (.imported, $0) }
    }

    private struct ShownScore {
        var score: DayScore
        var lane: ScoreLane
        /// The id of what it was worked out from, for the name beside the day. nil when it was not written down.
        var provider: String?
    }

    /// The score that each day between `from` and `to` shows, of one kind (`Metric.scores`). `day`, `series`, `scores` and the
    /// reasons behind a Recovery all ask this. `row` is the merged row of a day when the caller has it.
    private static func shownScores(_ metric: Metric, from: String, to: String, row: DailyMetric? = nil, reader: StoreReader,
                                    now: Date) async throws -> [String: ShownScore] {
        guard let key = metric.scoreKey else { return [:] }
        var own: [String: Double] = [:], imported: [String: Double] = [:]
        let today = LogicalDay.key(now)
        var countedNow = false
        if metric == .rest {
            for point in try await reader.computedSeriesChecked(key: key, from: from, to: to) { own[point.day] = point.value }
            for id in reader.sourceIDs(for: .imported).reversed() {
                for point in try await reader.store.metricSeries(deviceId: id.value, key: key, from: from, to: to) {
                    imported[point.day] = point.value
                }
            }
            for day in try await reader.supersededHrOnlySleepDays(from: from, to: to) {
                own[day] = nil
            }
            // An imported Rest was measured on the night as it was, so it does not describe one the wearer has edited.
            // Without a score of its own such a day has none.
            let fromBounds = HostTimeZone.dayBoundsEpoch(forDayKey: from)
            let toBounds = HostTimeZone.dayBoundsEpoch(forDayKey: to)
            let nowSec = Int(floor(now.timeIntervalSince1970))
            let wakeBounds = ((fromBounds?.start ?? 0) - 86_400)..<((toBounds?.end ?? (nowSec + 86_400)) + 86_400)
            for day in StoreReader.userEditedDays(
                try await reader.allSleepSessionsChecked(from: wakeBounds.lowerBound, to: wakeBounds.upperBound - 1)
            )
            where own[day] == nil { imported[day] = nil }
        } else {
            func values(_ rows: [DailyMetric]) -> [String: Double] {
                rows.reduce(into: [:]) { $0[$1.day] = metric == .charge ? $1.recovery : $1.strain }
            }
            let computedRows = try await reader.unionComputedDailyMetricsChecked(from: from, to: to)
            let importedRows = try await reader.unionDailyMetricsChecked(from: from, to: to)
            own = values(computedRows)
            imported = values(importedRows)
            if metric == .effort, from <= today, today <= to,
               let stored = row ?? StoreReader.mergeDaily(imported: importedRows.filter { $0.day == today },
                                                          computed: computedRows.filter { $0.day == today }).first,
               let counted = try await effortAsShown(stored, reader: reader, now: now), counted != stored.strain {
                // A figure above the stored one was counted from the strap just now.
                own[today] = counted
                countedNow = true
            }
        }
        let providers = try await scoreProviders(key, from: from, to: to, reader: reader)
        var shown: [String: ShownScore] = [:]
        for day in Set(own.keys).union(imported.keys) {
            guard let first = shownLane(own: own[day], imported: imported[day]) else { continue }
            func provider(_ lane: ScoreLane) -> String? {
                switch lane {
                case .own: return providers[day]
                case .imported: return MetricResolver.whoopSource
                }
            }
            func source(_ lane: ScoreLane) -> ScoreSource {
                if lane == .imported { return .imported }
                if lane == .own, countedNow, day == today { return .strap }
                guard let id = provider(lane) else { return .strap }
                return otherDeviceSources.contains(id) ? .otherDevice : .strap
            }
            let named = source(first.lane)
            let held: [(ScoreLane, Double?)] = [(.own, own[day]), (.imported, imported[day])]
            shown[day] = ShownScore(
                score: DayScore(value: first.value, source: named,
                                device: named != .otherDevice ? nil : provider(first.lane).map {
                                    token(ScoreProvenance.label(sourceId: $0, brand: nil))
                                },
                                alsoFrom: held.filter { $0.1 != nil }.map { source($0.0) }.first { $0 != named },
                                isOpen: metric == .effort && day == today),
                lane: first.lane, provider: provider(first.lane))
        }
        return shown
    }

    /// Whose a measurement of a night is. An imported one goes before the strap's (`StoreReader.mergeDaily`). A day that Goose
    /// scored from another device's daily figures is stored among its own, with that device as `provider`.
    private static func nightSource(imported: Bool, provider: String?) -> ScoreSource {
        if imported { return .imported }
        return provider.map { otherDeviceSources.contains($0) } ?? false ? .otherDevice : .strap
    }

    /// The ids of data that Goose works a score out from and that does not come from the wearer's strap.
    private static let otherDeviceSources = Set(MetricResolver.wearableImportSources + [MetricResolver.appleHealthSource])

    /// What each of Goose's own scores was worked out from, by day, as the pass wrote it down.
    private static func scoreProviders(_ key: String, from: String, to: String, reader: StoreReader) async throws -> [String: String] {
        let ids = reader.sourceIDs(for: .computed).map(\.value)
        return try await reader.store.scoreProvidersByDay(deviceIds: ids, key: key, from: from, to: to)
    }

    /// The scores of every day between `from` and `to`, each with its source and whether another source has one too. A page
    /// that shows a score takes it from here (or from `day` or `series`, which give the same) and never picks one itself.
    /// The Recovery and Rest of a night that is still arriving are left out, and today's strain is open. A day that waits
    /// for its first pass is in the answer too, also when it has no score yet (`DayScores.isBeingWorkedOut`).
    public static func scores(from: String, to: String, reader: StoreReader, now: Date = Date()) async throws -> [DayScores] {
        var byDay: [String: DayScores] = [:]
        for metric in Metric.scores {
            for (day, score) in try await settledScores(metric, from: from, to: to, reader: reader, now: now) {
                var scores = byDay[day] ?? DayScores(day: day)
                switch metric {
                case .charge: scores.charge = score
                case .effort: scores.effort = score
                default: scores.rest = score
                }
                byDay[day] = scores
            }
        }
        for day in try await CoreAnalysis.daysToWorkOut(from: from, to: to, reader: reader, now: now) {
            byDay[day, default: DayScores(day: day)].isBeingWorkedOut = true
        }
        return byDay.values.sorted { $0.day < $1.day }
    }

    /// `shownScores` without the Recovery and the Rest of a night that is still arriving (SHARED-043).
    private static func settledScores(_ metric: Metric, from: String, to: String, reader: StoreReader,
                                      now: Date) async throws -> [String: DayScore] {
        var shown = try await shownScores(metric, from: from, to: to, reader: reader, now: now)
        if metric != .effort, let settling = try await settlingDay(from: from, to: to, reader: reader, now: now) {
            shown[settling] = nil
        }
        return shown.mapValues(\.score)
    }

    /// The strain that suits `day`, 0 to 21 (`StrainTarget`), from the Recovery that the day shows. nil on a day without one, also while
    /// its night is still arriving. Throws when the score could not be read, which is not a day without a score.
    public static func strainTarget(day: String, reader: StoreReader, now: Date = Date()) async throws -> StrainTarget? {
        try await settledScores(.charge, from: day, to: day, reader: reader, now: now)[day].map { StrainTarget(recovery: $0.value) }
    }

    /// The names of the providers behind the day's scores, Recovery first, at most two (`ScoreProvenance.label`).
    private static func heroLabels(_ shown: [ShownScore?], reader: StoreReader) -> [ScoreProvenance.Label] {
        let devices = (try? reader.store.deviceRegistry.all()) ?? []
        var labels: [ScoreProvenance.Label] = []
        for provider in shown.compactMap({ $0?.provider }) where labels.count < 2 {
            let label = ScoreProvenance.label(sourceId: provider, brand: devices.first { $0.id == provider }?.brand)
            if !labels.contains(label) { labels.append(label) }
        }
        return labels
    }

    // MARK: The resting heart rate of a day

    /// The resting heart rate every score of `day` is taken against, in whole beats: the day's own night, else the
    /// wearer's nights around it. nil when no night was ever measured. Throws when the nights could not be read.
    public static func restingHeartRate(for day: String, reader: StoreReader) async throws -> Int? {
        try await restingHeartRateReading(for: day, reader: reader).map { Int($0.bpm.rounded()) }
    }

    /// `restingHeartRate` with the nights it came from, for a page that has to say so. The rule is
    /// `RestingHeartRate.forDay`; this only reads the nights for it, the month around the day first.
    public static func restingHeartRateReading(for day: String, reader: StoreReader) async throws -> RestingHeartRate? {
        let from = WeeklyDigestEngine.addDays(day, -RestingHeartRate.monthRadius)
        let to = WeeklyDigestEngine.addDays(day, RestingHeartRate.monthRadius)
        let near = try await reader.restingHrByDayChecked(fromDay: from, toDay: to)
        var watch: [String: Double] = [:]
        for row in try await reader.store.dailyMetrics(deviceId: MetricResolver.appleHealthSource, from: from, to: to) {
            if let rate = row.restingHr, rate > 0 { watch[row.day] = Double(rate) }
        }
        if let found = RestingHeartRate.forDay(day, nights: near, appleWatch: watch) { return found }
        let all = try await reader.restingHrByDayChecked(fromDay: "0000-01-01", toDay: "9999-12-31")
        return RestingHeartRate.forDay(day, nights: all)
    }

    // MARK: The days nothing is compared with

    /// The days between `from` and `to` that no usual range, average or comparison learns from: those under Rest mode and
    /// those with "sick" or "fever" answered yes, the same that Recovery leaves out (`JournalRead.baselinePolicy`).
    ///
    /// Throws when they could not be read, and that is not "none": a comparison that needs them then has no answer, and
    /// the page says "Not loaded" there. It does not go on with every day in it.
    ///
    /// Every answer that sets a day or a stretch of days against another stretch asks this. Those that add days up do not:
    /// training load, energy burned and the healthy-habit averages of Healthspan are about what was done, rest included.
    public static func daysLeftOut(from: String, to: String, reader: StoreReader) async throws -> Set<String> {
        days(from: from, to: to, leftOutBy: try await JournalRead.baselinePolicy(reader: reader, from: from, to: to).exclusions)
    }

    /// `daysLeftOut` for a door that cannot wait (`goose.trends`).
    public static func daysLeftOutNow(from: String, to: String, reader: StoreReader) throws -> Set<String> {
        days(from: from, to: to, leftOutBy: try JournalRead.currentBaselinePolicy(reader: reader, from: from, to: to).1)
    }

    private static func days(from: String, to: String, leftOutBy exclusions: BaselineExclusionSet) -> Set<String> {
        guard let first = ChargeProvenanceKeys.isoEpochDay(from), let last = ChargeProvenanceKeys.isoEpochDay(to),
              first <= last else { return [] }
        return Set((first...last).map { ChargeProvenanceKeys.isoDay(fromEpochDay: $0) }.filter { exclusions.isExcluded(day: $0) })
    }

    // MARK: The zones of a day

    /// The five heart-rate zones of `day`, between the resting and the maximum heart rate its strain is scored with, so
    /// a rate has one zone whether it shows live, in a session, in the day's minutes, in a cue or in a buzz. nil when
    /// either rate is missing: `effortRefusal` or `dayEffort` says which. Throws when the nights could not be read.
    public static func heartRateZones(for day: String, reader: StoreReader) async throws -> HRZoneSet? {
        let resting = try await restingHeartRateReading(for: day, reader: reader)
        guard let profile = ValidatedHRProfile(
            validatingRestingHR: resting?.bpm,
            maxHR: try maximumHeartRate(reader: reader).bpm
        ) else {
            return nil
        }
        return HRZones.scheme(.reserve, profile: profile)
    }

    /// The five zones of a workout that began at `start`, also while it runs: those of the day it began on, which is
    /// what its strain is taken against (`workoutEffortChecked`). So they stay the same when it runs past 04:00. A
    /// recording takes them when it begins, `WorkoutRecordingTimeline(zones:)`, and counts the time in each.
    public static func heartRateZones(forWorkoutFrom start: Int, reader: StoreReader) async throws -> HRZoneSet? {
        try await heartRateZones(for: GooseDay(of: start).iso, reader: reader)
    }

    /// The maximum heart rate every read takes a score against: `CoreAnalysis.passHRmax` on the wearer's stored body.
    /// `given` is what a phone hands in with a read. It counts only until the wearer's details have been saved in the
    /// core (`saveBodyDetails`); from then on the core's record is the one. A measured level that could not be read is thrown: the formula
    /// would take its place, and the figure would be against another maximum than the scores beside it.
    static func maximumHeartRate(reader: StoreReader,
                                 given: (overrideBpm: Int, age: Int)? = nil) throws -> MaxHeartRate.Resolved {
        let stored = CoreAnalysis.loadLastProfile(from: reader.store)
        var body: (overrideBpm: Int, age: Int) = (stored.hrMaxOverride, stored.age)
        if stored.bodyRevision == nil, let given { body = given }
        return try CoreAnalysis.passHRmax(overrideBpm: body.overrideBpm, age: body.age,
                                          storedLevel: reader.store.getThrowing(MaxHeartRate.measuredLevelKey))
    }

    /// What is missing for a day's strain, as far as it can be told without scoring it.
    private static func effortRefusal(day: String, resting: RestingHeartRate?,
                                      reader: StoreReader) async throws -> StrainScorer.Refusal? {
        guard let span = GooseDay(iso: day)?.span else { return nil }
        guard try await reader.hasHeartRate(from: span.lowerBound, to: span.upperBound - 1) else { return .noHeartRate }
        if try maximumHeartRate(reader: reader).bpm == nil { return .noMaximumHeartRate }
        return resting == nil ? .noRestingHeartRate : nil
    }

    /// Day-scoped Charge driver breakdown (`charge.drivers` RPC), computed through `RecoveryScorer`
    /// with `ln-RMSSD` baseline converted back to `exp(mu_ln)` ms for human display.
    public static func chargeDrivers(_ day: String, reader: StoreReader) async -> ChargeDriversOutput {
        (try? await chargeDriversChecked(day, reader: reader))
            ?? ChargeDriversOutput(inputError: "readFailed", confidence: ScoreConfidence.calibrating.rawValue,
                                   baselineNights: 0, feverFlagged: false, skinTempDev: nil, drivers: [])
    }

    /// `chargeDrivers`, throwing when the day could not be read.
    public static func chargeDriversChecked(_ day: String, reader: StoreReader) async throws -> ChargeDriversOutput {
        let rows = try await dailyRowsChecked(from: day, to: day, reader: reader)
        guard let row = rows.first(where: { $0.day == day }) else {
            return ChargeDriversOutput(confidence: ScoreConfidence.calibrating.rawValue,
                                       baselineNights: 0, feverFlagged: false,
                                       skinTempDev: nil, drivers: [])
        }
        let rest = try await shownScores(.rest, from: day, to: day, reader: reader, now: Date())[day]?.score.value
        return try await evaluateChargeContext(day: day, row: row, rest: rest, reader: reader)
    }

    /// Maximum calendar span served by `read.chargeProvenanceRange` per call.
    public static let chargeProvenanceRangeCapDays = 400

    /// Read-only per-day Charge provenance (`read.chargeProvenance` RPC).
    /// Reads persisted snapshots without recomputing the issued score or mutating host state.
    /// A day that could not be read answers `refused_other`, never "no sleep": ask `chargeProvenanceChecked`.
    public static func chargeProvenance(_ day: String, reader: StoreReader, now: Date = Date()) async -> ChargeProvenance {
        (try? await chargeProvenanceChecked(day, reader: reader, now: now)) ?? noCharge(day, .refusedOther, reader: reader)
    }

    /// `chargeProvenance`, throwing when the day could not be read.
    public static func chargeProvenanceChecked(_ day: String, reader: StoreReader,
                                               now: Date = Date()) async throws -> ChargeProvenance {
        try await chargeProvenanceBatch(from: day, to: day, includeEmptySingleDay: day, reader: reader, now: now).first
            ?? noCharge(day, .noSleep, reader: reader)
    }

    private static func noCharge(_ day: String, _ reason: ChargeReason, reader: StoreReader) -> ChargeProvenance {
        ChargeProvenance(
            day: day, state: .none, modelVersion: nil, modelOrdinal: nil, constantsFingerprint: nil,
            scoreRaw: nil, preCapRaw: nil, displayInt: nil, band: nil,
            reason: reason, reasonDetail: nil, confidence: .none,
            lowCausesMask: 0, flagsMask: 0, compositeZ: nil,
            anchorDay: nil, hrvEpochDay: nil, recoveryEpochDay: nil,
            evidence: .empty, terms: [], challengers: nil, recalSnapshot: readRecalSnapshot(reader: reader)
        )
    }

    /// Read-only ascending Charge provenance range (`read.chargeProvenanceRange` RPC), capped at 400 days.
    public static func chargeProvenanceRange(from: String, to: String, reader: StoreReader,
                                             now: Date = Date()) async -> [ChargeProvenance] {
        (try? await chargeProvenanceRangeChecked(from: from, to: to, reader: reader, now: now)) ?? []
    }

    /// `chargeProvenanceRange`, throwing when the days could not be read.
    public static func chargeProvenanceRangeChecked(from: String, to: String, reader: StoreReader,
                                                    now: Date = Date()) async throws -> [ChargeProvenance] {
        guard let startNum = ChargeProvenanceKeys.isoEpochDay(from),
              let endNum = ChargeProvenanceKeys.isoEpochDay(to),
              startNum <= endNum else {
            return []
        }
        let cappedEndNum = min(endNum, startNum + chargeProvenanceRangeCapDays - 1)
        let cappedTo = ChargeProvenanceKeys.isoDay(fromEpochDay: cappedEndNum)
        return try await chargeProvenanceBatch(from: from, to: cappedTo, includeEmptySingleDay: nil, reader: reader, now: now)
    }

    private static func readRecalSnapshot(reader: StoreReader) -> ChargeRecalSnapshot? {
        guard let raw = reader.store.coreHostStateString(forKey: "charge.baselines.recalSnapshot"),
              let data = raw.data(using: .utf8),
              let snap = try? JSONDecoder().decode(ChargeRecalSnapshot.self, from: data) else {
            return nil
        }
        return snap
    }

    /// Why a day has no Recovery when no pass left a reason for it. `slept` is the sleep of the strap or of an export of it, in
    /// minutes, and `watch` the day of Apple Health. A night that only a watch measured has no HRV of the kind Goose scores with
    /// (`AppleHealthDay`), and says so. When a ring measured the night too, that is not the reason.
    static func whyNoCharge(slept: Double?, watch: DailyMetric?, otherDeviceHasHRV: Bool) -> ChargeReason {
        if (slept ?? 0) > 0 { return .refusedOther }
        guard let watch else { return .noSleep }
        if !otherDeviceHasHRV, watch.avgSdnn != nil || watch.restingHr != nil { return .watchOnly }
        return (watch.totalSleepMin ?? 0) > 0 ? .refusedOther : .noSleep
    }

    private static func chargeProvenanceBatch(
        from: String,
        to: String,
        includeEmptySingleDay: String?,
        reader: StoreReader,
        now: Date
    ) async throws -> [ChargeProvenance] {
        // Read all cells in one WAL snapshot and select each day's complete record by
        // namespace. Missing cells in the winner must never borrow a prior lane's values.
        let ids = reader.sourceIDs(for: .computed).map(\.value)
        let seriesByDay = try await reader.store.firstWinningMetricSeriesByDay(
            deviceIds: ids,
            keys: ChargeProvenanceKeys.all,
            requiredAnyKeys: ["charge_model", "charge_reason"],
            from: from,
            to: to
        )

        // 2. Read imported and computed daily rows to classify legacy / imported / external / none.
        let importedRows = try await reader.unionDailyMetricsChecked(from: from, to: to)
        let computedRows = try await reader.unionComputedDailyMetricsChecked(from: from, to: to)
        let importedByDay = Dictionary(importedRows.map { ($0.day, $0) }, uniquingKeysWith: { _, b in b })
        let computedByDay = Dictionary(computedRows.map { ($0.day, $0) }, uniquingKeysWith: { _, b in b })
        let appleRows = try await reader.store.dailyMetrics(deviceId: MetricResolver.appleHealthSource, from: from, to: to)
        let appleByDay = Dictionary(appleRows.map { ($0.day, $0) }, uniquingKeysWith: { _, b in b })
        let daysWithImportedHRV = try await reader.store.daysWithNonNullAvgHrv(
            deviceIds: MetricResolver.wearableImportSources,
            from: from,
            to: to
        )

        var allDays = Set(seriesByDay.keys)
            .union(importedByDay.keys)
            .union(computedByDay.keys)
            .union(appleByDay.keys)
        if let single = includeEmptySingleDay { allDays.insert(single) }
        let sortedDays = allDays.sorted()

        let latestRecalSnap = readRecalSnapshot(reader: reader)
        let todayKey = HostTimeZone.dayKey(for: now)
        let shown = try await shownScores(.charge, from: from, to: to, reader: reader, now: now)

        var results: [ChargeProvenance] = []
        results.reserveCapacity(sortedDays.count)

        for day in sortedDays {
            let recalSnap = latestRecalSnap.flatMap { $0.epochDay <= day ? $0 : nil }
            let imp = importedByDay[day]
            let comp = computedByDay[day]

            // The reasons are those of the score the day shows, or of why it has none.
            if (shown[day]?.lane ?? .own) == .own, let dayMap = seriesByDay[day],
               let decoded = ChargeProvenanceKeys.decode(day: day, valuesByKey: dayMap) {
                results.append(decoded.withRecalSnapshot(recalSnap))
                continue
            }

            if let compRec = comp?.recovery, (0.0...100.0).contains(compRec) {
                let isExternal = shown[day]?.score.source == .otherDevice
                results.append(ChargeProvenance(
                    day: day, state: isExternal ? .external : .legacy,
                    modelVersion: nil, modelOrdinal: nil, constantsFingerprint: nil,
                    scoreRaw: compRec, preCapRaw: nil, displayInt: ChargeModel.roundHalfAway(compRec),
                    band: RecoveryScorer.band(Optional(compRec))?.rawValue, reason: .scored, reasonDetail: nil,
                    confidence: .none, lowCausesMask: 0, flagsMask: 0, compositeZ: nil,
                    anchorDay: nil, hrvEpochDay: nil, recoveryEpochDay: nil,
                    evidence: .empty, terms: [], challengers: nil, recalSnapshot: recalSnap
                ))
                continue
            }

            if let impRec = imp?.recovery, (0.0...100.0).contains(impRec) {
                results.append(ChargeProvenance(
                    day: day, state: .imported, modelVersion: nil, modelOrdinal: nil, constantsFingerprint: nil,
                    scoreRaw: impRec, preCapRaw: nil, displayInt: ChargeModel.roundHalfAway(impRec),
                    band: RecoveryScorer.band(Optional(impRec))?.rawValue, reason: .scored, reasonDetail: nil,
                    confidence: .none, lowCausesMask: 0, flagsMask: 0, compositeZ: nil,
                    anchorDay: nil, hrvEpochDay: nil, recoveryEpochDay: nil,
                    evidence: .empty, terms: [], challengers: nil, recalSnapshot: recalSnap
                ))
                continue
            }

            // No score and no stored W5.4 rows.
            var reason = whyNoCharge(slept: comp?.totalSleepMin ?? imp?.totalSleepMin, watch: appleByDay[day],
                                     otherDeviceHasHRV: daysWithImportedHRV.contains(day))
            if day == todayKey {
                let sleep = try await projectedSleep(from: day, to: day, reader: reader)[day]
                let night = try await judgeNight(day: day, group: sleep?.group ?? [], reader: reader, now: now)
                if night.settlement?.isSettled == false { reason = .sleepUnsettled }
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
        let saturation = try await saturationEvidenceChecked(from: from, to: to, reader: reader)
        for index in results.indices { results[index].saturationEvidence = saturation[results[index].day] }
        return results
    }

    /// Evaluate host-supplied workout streams. Each stream names its source workout and
    /// each observation carries the producer's quality gate. No aggregate pace is expanded.
    public static func workoutDecoupling(_ json: String) -> String {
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

    public static func saturationEvidence(from: String, to: String, reader: StoreReader) async -> [String: ChargeSaturationEvidence.Summary] {
        (try? await saturationEvidenceChecked(from: from, to: to, reader: reader)) ?? [:]
    }

    /// `saturationEvidence`, throwing when the nights could not be read.
    public static func saturationEvidenceChecked(from: String, to: String,
                                                 reader: StoreReader) async throws -> [String: ChargeSaturationEvidence.Summary] {
        let computedIds = reader.sourceIDs(for: .computed).map(\.value)
        let batches = try await reader.store.matchedNightHrvAndMeanRr(
            deviceIds: computedIds, from: from, to: to, trailingLimit: 60
        )
        var results: [String: ChargeSaturationEvidence.Summary] = [:]
        for batch in batches {
            var history: [ChargeSaturationEvidence.MatchedNight] = []
            for row in batch.rows {
                let pair = ChargeSaturationEvidence.MatchedNight(rmssdMs: row.rmssd, meanRrMs: row.rr)
                if row.day >= from && results[row.day] == nil {
                    results[row.day] = .init(ChargeSaturationEvidence.evaluate(current: pair, history: history))
                }
                history.append(pair)
            }
        }
        return results
    }

    private static func evaluateChargeContext(day: String, row: DailyMetric, rest: Double?,
                                              reader: StoreReader) async throws -> ChargeDriversOutput {
        let historyFrom = HealthspanWindow.dayKey(day, plus: -ChargeBaselines.windowDays - 7)
        let imported = try await reader.unionDailyMetricsChecked(from: historyFrom, to: day)
        let own = try await reader.unionComputedDailyMetricsChecked(from: historyFrom, to: day)
        let unusual = try await NightReadings.unusualDays(store: reader.store,
                                                          deviceIds: reader.sourceIDs(for: .computed).map(\.value),
                                                          from: historyFrom, to: day)
        guard let policy = try? await JournalRead.baselinePolicy(reader: reader, from: historyFrom, to: day) else {
            return ChargeDriversOutput(inputError: "baselineInputsUnavailable", confidence: ScoreConfidence.calibrating.rawValue,
                                       baselineNights: 0, feverFlagged: false, skinTempDev: nil, drivers: [])
        }
        let feverDays = policy.feverDays
        // The strap's score is explained by the strap's measurements, also where a page shows an import's beside it.
        let row = own.last { $0.day == day && $0.recovery != nil } ?? row

        let hrvEpoch = reader.store.coreHostStateDouble(forKey: Baselines.hrvBaselineEpochKey)
            ?? Baselines.hrvBaselineEpoch()
        let recoveryEpoch = reader.store.coreHostStateDouble(forKey: Baselines.recoveryBaselineEpochKey)
            ?? Baselines.recoveryBaselineEpoch()
        let resolved = ChargeBaselines.resolve(
            imported: imported, own: own.filter { !unusual.contains($0.day) }, scoredDay: day,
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
        return ChargeDriversOutput(saturationEvidence: try await saturationEvidenceChecked(from: day, to: day, reader: reader)[day],
                                   confidence: confidence,
                                   baselineNights: resolved.hrv.nValid,
                                   feverFlagged: feverFlagged,
                                   skinTempDev: row.skinTempDevC,
                                   drivers: drivers)
    }

    /// Today's night judged, and the wake a confirmation would act on. A past day, a night the wearer edited and a day with no
    /// night are not judged: there is nothing left to wait for.
    private static func judgeNight(day: String, group: [CachedSleepSession], reader: StoreReader,
                                   now: Date) async throws -> (settlement: NightSettlement?, target: WakeTarget?) {
        guard let latestNight = group.max(by: { $0.endTs < $1.endTs }) else { return (nil, nil) }
        let target = SleepNightOverrides.sessionId(latestNight).map { WakeTarget(sessionId: $0, endTs: latestNight.endTs) }
        guard day == HostTimeZone.dayKey(for: now), !group.contains(where: \.userEdited) else { return (nil, target) }
        return (try await NightSettlement.judge(latestNight, reader: reader, store: reader.store,
                                                nowTs: Int(now.timeIntervalSince1970)), target)
    }

    /// Rolling window for habitual midsleep estimation (90 days matches circadian physiology and
    /// stays O(1) at multi-year scale instead of scanning 11 years of sleep sessions).
    public static let habitualMidsleepWindowDays = 90

    public struct SleepProjection: Sendable {
        public let group: [CachedSleepSession]
        public let main: SleepNight.Main?
        public let nightRef: NightRef?
        public let rows: [CachedSleepSession]
        public let split: Set<String>?
    }

    private static func ref(for group: [CachedSleepSession], start: Int, end: Int, day: String) -> NightRef? {
        guard let first = group.first, let owner = first.deviceId, !owner.isEmpty, end > start,
              group.allSatisfy({ $0.deviceId == owner }),
              let groupStart = group.map(\.effectiveStartTs).min(), let groupEnd = group.map(\.endTs).max()
        else { return nil }
        let origin = first.userEdited && first.startTsAdjusted == nil && SleepNight.isBinaryNap(first) ? "manual"
            : Self.origin(of: owner)
        return NightRef(ownerId: owner, startTs: start, endTs: end, originKind: origin,
                        logicalDay: day, groupStartTs: groupStart, groupEndTs: groupEnd)
    }

    /// Where the sleep stored under an id came from (`NightRef.originKind`).
    private static func origin(of owner: String) -> String {
        owner.hasSuffix("-noop") ? "computedFromStrap" : owner == MetricResolver.whoopSource ? "healthImport" : "physicalStrap"
    }

    private static func visibleSleepRows(_ ctx: WhoopStore.SleepUndoReadContext, owner: String, from: Int, to: Int,
                                         includeCanonicalDismissals: Bool = false) throws -> [CachedSleepSession] {
        let rows = try ctx.sleepSessionsInEndHalfOpenRange(owner: owner, endFrom: from, endToExclusive: to)
        // Only deletions of this lane itself (plus legacy canonical tombstones on strap lanes) hide its rows;
        // deleting a strap night never hides a surviving healthImport fallback night under "my-whoop".
        let dismissals = try SleepAnalysisInputs.laneSleepDismissals(
            ctx: ctx, owner: owner, includeCanonicalDismissals: includeCanonicalDismissals)
            .map { (start: $0.start, end: $0.end) }
        return rows.filter { session in
            session.effectiveStartTs >= 0
                && session.endTs > session.effectiveStartTs
                && !DismissedSleepSpans.isSuppressed(
                    sessionStart: session.effectiveStartTs,
                    sessionEnd: session.endTs,
                    windows: dismissals
                )
        }
    }

    private static func splitIDs(_ ctx: WhoopStore.SleepUndoReadContext, owner: String, day: String) throws -> Set<String>? {
        guard let device = SleepOverrideDevice(owner),
              let raw = try ctx.hostStateValue(forKey: device.prefix(.splitMerge) + day),
              let split = try? device.decodeSplit(Data(raw.utf8), nightDate: day) else { return nil }
        return Set(split.starts.map { "\(owner):\($0)" })
    }

    // Resolve within the exact owner and envelope, never the day winner. Called in the same
    // transaction as a write so a stale window cannot delete or edit a replacement row.
    static func sleepRows(_ ctx: WhoopStore.SleepUndoReadContext, for ref: NightRef) throws -> [CachedSleepSession] {
        guard !ref.ownerId.isEmpty, ref.groupStartTs >= 0, ref.groupEndTs < 253_402_300_799,
              ref.groupStartTs <= ref.startTs, ref.startTs < ref.endTs, ref.endTs <= ref.groupEndTs,
              StoreReader.sleepEndDayKey(ref.groupEndTs) == ref.logicalDay else { return [] }
        let rows = try visibleSleepRows(ctx, owner: ref.ownerId, from: ref.groupStartTs, to: ref.groupEndTs + 1)
            .filter { $0.effectiveStartTs >= ref.groupStartTs && StoreReader.sleepEndDayKey($0.endTs) == ref.logicalDay }
        let singles = rows.filter { Self.ref(for: [$0], start: $0.effectiveStartTs, end: $0.endTs, day: ref.logicalDay) == ref }
        if !singles.isEmpty { return singles.count == 1 ? singles : [] }
        let split = try splitIDs(ctx, owner: ref.ownerId, day: ref.logicalDay)
        let group = SleepNightOverrides.applySplitMerge(groups: rows, override: split) ?? rows.filter { !SleepNight.isBinaryNap($0) }
        guard let main = SleepNight.main(group, offsetSec: HostTimeZone.offsetSec(forEpoch: ref.endTs),
                                         habitualMidsleepSec: nil, splitMergeSessionIds: split),
              Self.ref(for: main.group, start: main.onset, end: main.wake, day: ref.logicalDay) == ref else { return [] }
        return main.group
    }

    public static func projectedSleep(from: String, to: String, reader: StoreReader,
                                      offsetSec: Int? = nil) async throws -> [String: SleepProjection] {
        let next = HealthspanWindow.dayKey(to, plus: 1)
        guard let lo = HostTimeZone.startOfDayEpoch(forDayKey: from),
              let hi = HostTimeZone.startOfDayEpoch(forDayKey: next), lo < hi else { return [:] }
        let rawOwners = reader.sourceIDs(for: .raw).map(\.value)
        let computedOwners = reader.sourceIDs(for: .computed).map(\.value)
        let computedOwnerSet = Set(computedOwners)
        var seen = Set<String>()
        let owners = (rawOwners + computedOwners).filter { seen.insert($0).inserted }
        let rows = try await reader.store.withSleepUndoRead { ctx in
            // Legacy canonical tombstones also hide the strap twin (both physical and computed lanes).
            // Addressed reads and writes use only their exact owner; a strap tombstone never hides an import.
            try owners.flatMap {
                try visibleSleepRows(ctx, owner: $0, from: lo, to: hi,
                                     includeCanonicalDismissals: $0 != MetricResolver.whoopSource)
            }
        }
        let supersededHrOnly = rows.isEmpty ? Set<String>() : try await reader.supersededHrOnlySleepDays(from: from, to: to)
        var result: [String: SleepProjection] = [:]
        for (day, dayRows) in Dictionary(grouping: rows, by: { StoreReader.sleepEndDayKey($0.endTs) }) {
            guard from <= day, day <= to else { continue }
            let offset = offsetSec ?? HostTimeZone.offsetSec(forEpoch: dayRows[0].endTs)
            let byOwner = Dictionary(grouping: dayRows, by: \.deviceId)
            let hasFragments = byOwner.values.contains { $0.count > 1 }
            let split = hasFragments ? try SleepNightOverrides.splitIDs(dayRows, store: reader.store) : nil
            let explicit = SleepNightOverrides.applySplitMerge(groups: dayRows, override: split)
            let habitual: Int?
            if explicit == nil && hasFragments,
               let anchor = HostTimeZone.startOfDayEpoch(forDayKey: day) {
                habitual = try await reader.habitualMidsleepSecChecked(
                    from: anchor - habitualMidsleepWindowDays * 86_400, to: anchor + 86_400, offsetSec: offset)
            } else {
                habitual = nil
            }

            let imported = StoreReader.dedupBlocks(rawOwners.flatMap { byOwner[$0] ?? [] })
            let rawComputed = StoreReader.dedupBlocks(computedOwners.flatMap { byOwner[$0] ?? [] })
            let computed = supersededHrOnly.contains(day)
                ? rawComputed.filter { $0.userEdited || SleepNight.isBinaryNap($0) }
                : rawComputed
            func pick(_ rows: [CachedSleepSession]) -> [CachedSleepSession] {
                let grouped = Dictionary(grouping: rows, by: \.deviceId)
                let candidates = owners.compactMap { owner -> [CachedSleepSession]? in
                    guard let lane = grouped[owner] else { return nil }
                    let group = SleepNight.mainGroup(lane, offsetSec: offset, habitualMidsleepSec: habitual)
                    return group.isEmpty ? nil : group
                }
                let spans = candidates.map {
                    SleepStageTotals.NightBlock(start: $0[0].effectiveStartTs, end: $0.map(\.endTs).max()!)
                }
                return SleepStageTotals.mainNightIndex(spans, offsetSec: offset, habitualMidsleepSec: habitual)
                    .map { candidates[$0] } ?? []
            }
            // A nap the wearer added is no import of the day, also when it is stored under the import's id
            // (`StoreReader.mergedSleepSessions`): it does not stand before the night the strap found.
            let hasImportedNight = imported.contains { !SleepNight.isBinaryNap($0) }
            var group = explicit ?? pick(hasImportedNight ? imported : computed)
            var main = SleepNight.main(group, offsetSec: offset, habitualMidsleepSec: habitual, splitMergeSessionIds: split)
            if explicit == nil, hasImportedNight,
               group.isEmpty || group.first?.deviceId == MetricResolver.whoopSource &&
                   (main.map { $0.minutes.light + $0.minutes.deep + $0.minutes.rem } ?? 0) == 0 {
                let stagedGroup = pick(computed)
                if let staged = SleepNight.main(stagedGroup, offsetSec: offset, habitualMidsleepSec: habitual),
                   staged.minutes.light + staged.minutes.deep + staged.minutes.rem > 0 {
                    group = stagedGroup
                    main = staged
                }
            }
            let winner = group.first?.deviceId
            let competingImport = winner.map { computedOwnerSet.contains($0) || $0.hasSuffix("-noop") } ?? false
            let retained = imported.filter { row in
                // The short import is a competing record, not a nap inside the selected strap night.
                !competingImport || !group.contains { row.effectiveStartTs < $0.endTs && $0.effectiveStartTs < row.endTs }
            } + computed.filter { !hasImportedNight || $0.deviceId == winner || SleepNight.isBinaryNap($0) }
            guard !retained.isEmpty || main != nil else { continue }
            let ref = main.flatMap { Self.ref(for: $0.group, start: $0.onset, end: $0.wake, day: day) }
            result[day] = SleepProjection(group: group, main: main, nightRef: ref,
                                          rows: retained, split: split)
        }
        return result
    }

    /// `projectedSleep` for the days a span of time touches.
    private static func projectedSleep(from: Int, to: Int, reader: StoreReader,
                                       offsetSec: Int?) async throws -> [String: SleepProjection] {
        guard from <= to else { return [:] }
        return try await projectedSleep(from: StoreReader.sleepEndDayKey(from),
            to: HealthspanWindow.dayKey(StoreReader.sleepEndDayKey(to), plus: 1),
            reader: reader, offsetSec: offsetSec)
    }

    // MARK: The night of a day
    //
    // `projectedSleep` alone chooses which night belongs to a day. Everything here asks it.

    /// The night the wearer woke from on `day`, nil when there is none. Throws when it could not be read, so a page
    /// can tell "no sleep recorded" from "not loaded".
    public static func night(of day: String, reader: StoreReader) async throws -> Night? {
        guard let sleep = try await projectedSleep(from: day, to: day, reader: reader)[day] else { return nil }
        return try await night(day, sleep, reader: reader, now: Date())
    }

    /// The night of the day before `day`, or none. Never an older one: a page that compares says that the night
    /// before is missing. A night stored as totals alone is not here either, so nil does not say that nobody slept:
    /// `nightFiguresBefore` does.
    public static func nightBefore(_ day: String, reader: StoreReader) async throws -> Night? {
        try await night(of: HealthspanWindow.dayKey(day, plus: -1), reader: reader)
    }

    /// The figures of the night the wearer woke from on `day`: those of `night(of:)`, or of the day's totals where there
    /// is no such night. nil only when no sleep is stored for the day, so the time asleep here is the one `day` gives.
    /// `night` is what `night(of:)` answered, when the caller has it. Throws when it could not be read.
    public static func nightFigures(of day: String, night: Night? = nil, reader: StoreReader) async throws -> NightFigures? {
        var known = night
        if known == nil { known = try await self.night(of: day, reader: reader) }
        if let known {
            let m = known.minutes
            return NightFigures(dayIso: day, asleepMinutes: m.map { $0.deep + $0.rem + $0.light + known.unstagedAsleepMinutes },
                                deepMinutes: m?.deep, remMinutes: m?.rem, lightMinutes: m?.light, awakeMinutes: m?.wake,
                                restingHr: known.restingHr, hrv: known.hrv,
                                lowestHeartRate: try await lowestHeartRate(of: known, reader: reader), hasHours: true,
                                source: known.source)
        }
        guard let row = try await dailyRowsChecked(from: day, to: day, reader: reader).first,
              let asleep = row.totalSleepMin, asleep > 0 else { return nil }
        // The first id with a total is the one the row has it from (`StoreReader.mergeDaily`).
        var source: String?
        for id in (reader.sourceIDs(for: .imported) + reader.sourceIDs(for: .computed)) where source == nil {
            let held = try await reader.store.dailyMetrics(deviceId: id.value, from: day, to: day).first?.totalSleepMin
            if held != nil { source = origin(of: id.value) }
        }
        return NightFigures(dayIso: day, asleepMinutes: asleep, deepMinutes: row.deepMin, remMinutes: row.remMin,
                            lightMinutes: row.lightMin, awakeMinutes: nil, restingHr: row.restingHr, hrv: row.avgHrv,
                            lowestHeartRate: nil, hasHours: false, source: source)
    }

    /// `nightFigures` of the calendar day before `day`. THE answer to "is there a night before this one to compare with".
    public static func nightFiguresBefore(_ day: String, night: Night? = nil, reader: StoreReader) async throws -> NightFigures? {
        try await nightFigures(of: HealthspanWindow.dayKey(day, plus: -1), night: night, reader: reader)
    }

    /// How many nights are recorded up to the one the wearer woke from on `day`, that one included: every day that
    /// `nightFigures` answers for, so with its hours or as totals alone. A page that says "1 night recorded" asks this and
    /// counts nothing itself. A nap is no night. Throws when they could not be read.
    public static func nightsRecorded(through day: String, reader: StoreReader) async throws -> Int {
        let rowIds = (reader.sourceIDs(for: .imported) + reader.sourceIDs(for: .computed)).map(\.value)
        let sleepIds = (reader.sourceIDs(for: .raw) + reader.sourceIDs(for: .computed)).map(\.value)
        let snapshot = try await reader.store.positiveSleepDaysAndSessionEnds(
            dailyDeviceIds: rowIds,
            sleepDeviceIds: sleepIds,
            throughDay: day
        )
        let totals = snapshot.daysWithPositiveSleep
        let ends = snapshot.sessionEndTimestamps
        // A night that no pass has been over yet has its hours and no totals. Which sleep of a day is its night, and
        // whether the wearer took it away, is `projectedSleep`'s to say.
        let others = Set(ends.map(StoreReader.sleepEndDayKey)).filter { $0 <= day }.subtracting(totals)
        guard let first = others.min(), let last = others.max() else { return totals.count }
        let nights = try await projectedSleep(from: first, to: last, reader: reader).filter { $0.value.main != nil }
        return totals.union(nights.keys).count
    }

    public static func nights(from: Int, to: Int, reader: StoreReader,
                              offsetSec: Int? = nil) async -> [Night] {
        (try? await nightsChecked(from: from, to: to, reader: reader, offsetSec: offsetSec)) ?? []
    }

    /// `nights`, throwing when one could not be read.
    public static func nightsChecked(from: Int, to: Int, reader: StoreReader, offsetSec: Int? = nil,
                                     now: Date = Date()) async throws -> [Night] {
        var nights: [Night] = []
        for (day, sleep) in try await projectedSleep(from: from, to: to, reader: reader, offsetSec: offsetSec) {
            guard sleep.main?.group.contains(where: { from <= $0.startTs && $0.startTs <= to }) == true,
                  let night = try await night(day, sleep, reader: reader, now: now) else { continue }
            nights.append(night)
        }
        return nights.sorted { $0.startTs < $1.startTs }
    }

    private static func night(_ day: String, _ sleep: SleepProjection, reader: StoreReader,
                              now: Date) async throws -> Night? {
        guard var main = sleep.main else { return nil }
        let longest = main.group.max { $0.endTs - $0.effectiveStartTs < $1.endTs - $1.effectiveStartTs }
        // The time between two blocks of the night was spent awake, but for the parts in which the strap read nothing: they are not
        // known.
        var gapAwake = 0.0
        for gap in SleepNightOverrides.wakeGaps(in: main.shown) {
            let unread = try await reader.unreadParts(of: gap, owner: sleep.nightRef?.ownerId)
            let unknown = Double(unread.reduce(0) { $0 + $1.count }) / 60
            // Blocks the wearer joined by hand already count the time between them as awake.
            if sleep.split != nil { main.minutes.awake = max(0, main.minutes.awake - unknown) }
            else { gapAwake += Double(gap.count) / 60 - unknown }
            guard !unread.isEmpty, let i = main.intervals.firstIndex(where: {
                $0.start == Double(gap.lowerBound - main.onset) && $0.end == Double(gap.upperBound - main.onset)
            }) else { continue }
            var parts: [SleepNight.Interval] = [], at = gap.lowerBound
            func add(_ stage: String, _ from: Int, _ to: Int) {
                guard to > from else { return }
                parts.append(.init(stage: stage, start: Double(from - main.onset), end: Double(to - main.onset)))
            }
            for hole in unread {
                add("awake", at, hole.lowerBound); add("unscored", hole.lowerBound, hole.upperBound)
                at = hole.upperBound
            }
            add("awake", at, gap.upperBound)
            main.intervals.replaceSubrange(i...i, with: parts)
        }
        let stages = main.intervals.map {
            Night.Stage(stage: $0.stage == "awake" ? "wake" : $0.stage,
                        start: main.onset + Int($0.start), end: main.onset + Int($0.end))
        }
        let blocks = sleep.nightRef.map { ref in
            sleep.rows.filter { $0.deviceId == ref.ownerId }.map {
                SleepBlock(detectedStartTs: $0.startTs, startTs: $0.effectiveStartTs, endTs: $0.endTs)
            }
        }
        // The figures of a night that Goose scored are the day's: made from all its blocks together, and the ones Recovery rests on.
        var scored: DailyMetric?
        if let owner = sleep.nightRef?.ownerId, owner.hasSuffix("-noop") {
            scored = try await reader.store.dailyMetrics(deviceId: owner, from: day, to: day).first
        }
        let inBed = Double(main.wake - main.onset) / 60
        let staged = main.minutes.light + main.minutes.deep + main.minutes.rem
        let wake = main.minutes.awake + gapAwake
        return Night(startTs: main.onset, endTs: main.wake,
                     efficiency: main.minutes.total > 0 ? main.minutes.asleep / main.minutes.total : nil,
                     restingHr: scored != nil ? scored?.restingHr : longest?.restingHr,
                     hrv: scored != nil ? scored?.avgHrv : longest?.avgHrv,
                     edited: main.group.contains { $0.userEdited }, stages: stages,
                     minutes: Night.Minutes(wake: wake, light: main.minutes.light,
                                            deep: main.minutes.deep, rem: main.minutes.rem),
                     nightRef: sleep.nightRef, actionBlocks: blocks, dayIso: day,
                     source: sleep.nightRef?.originKind, unstagedMinutes: max(0, inBed - staged - wake),
                     unstagedAsleepMinutes: min(main.minutes.unstagedAsleep, max(0, inBed - staged - wake)),
                     settled: try await judgeNight(day: day, group: sleep.group, reader: reader, now: now)
                         .settlement?.isSettled ?? true)
    }

    public static func naps(from: Int, to: Int, reader: StoreReader,
                            offsetSec: Int? = nil) async -> [Nap] {
        (try? await napsChecked(from: from, to: to, reader: reader, offsetSec: offsetSec)) ?? []
    }

    /// `naps`, throwing when they could not be read.
    public static func napsChecked(from: Int, to: Int, reader: StoreReader,
                                   offsetSec: Int? = nil) async throws -> [Nap] {
        let days = try await projectedSleep(from: from, to: to, reader: reader, offsetSec: offsetSec)
        let nights = days.values.flatMap(\.group)
        return days.flatMap { day, sleep in
            SleepNight.naps(sleep.rows, mainGroup: sleep.group, nights: nights).compactMap { nap -> Nap? in
                let row = nap.row
                guard from <= row.startTs, row.startTs <= to else { return nil }
                return Nap(startTs: row.effectiveStartTs, endTs: row.endTs, asleepMinutes: nap.asleepMinutes,
                           nightRef: ref(for: [row], start: row.effectiveStartTs, end: row.endTs, day: day),
                           measured: nap.measured, countedMinutes: nap.countedMinutes,
                           strapFound: nap.found.map {
                               SleepBlock(detectedStartTs: $0.startTs, startTs: $0.effectiveStartTs, endTs: $0.endTs)
                           })
            }
        }.sorted { $0.startTs < $1.startTs }
    }

    public static func series(_ metric: Metric, from: String, to: String, reader: StoreReader,
                              now: Date = Date()) async -> [Point] {
        (try? await seriesChecked(metric, from: from, to: to, reader: reader, now: now)) ?? []
    }

    /// `series`, throwing when a source could not be read, so a page can tell a gap in the record from a failed read.
    public static func seriesChecked(_ metric: Metric, from: String, to: String, reader: StoreReader,
                                     now: Date = Date()) async throws -> [Point] {
        if metric.scoreKey != nil {
            let owed = try await CoreAnalysis.daysToWorkOut(from: from, to: to, reader: reader, now: now)
            return try await settledScores(metric, from: from, to: to, reader: reader, now: now).map { day, score in
                Point(day: day, value: score.value, isOpen: score.isOpen, source: score.source, alsoFrom: score.alsoFrom,
                      device: score.device, isBeingWorkedOut: owed.contains(day) ? true : nil)
            }.sorted { $0.day < $1.day }
        }
        if metric == .steps {
            let owed = try await CoreAnalysis.daysToWorkOut(from: from, to: to, reader: reader, now: now)
            // The one steps resolver, from the source the wearer chose (`StepsSource`), as the iPhone's tile reads.
            let points = await MetricResolver.resolvedSteps(store: reader.store, actualWhoopSource: reader.activeDeviceId,
                                                            from: from, to: to).points
            if points.isEmpty { try await requireReadable([.metricSeries, .dailyMetric, .appleDaily], reader: reader) }
            return points.map { point in
                let phone = point.source == MetricResolver.healthConnectSource || point.source == MetricResolver.appleHealthSource
                let source = point.sourceKey == "steps_est" ? "Estimate" : (phone ? "Phone" : "Strap")
                return Point(day: point.day, value: point.value, stepSource: source, isOpen: point.day == LogicalDay.key(now),
                             isBeingWorkedOut: owed.contains(point.day) ? true : nil)
            }
        }
        if metric == .weight {
            let points = await WeightSeries.series(reader: reader, from: from, to: to)
            if points.isEmpty { try await requireReadable([.metricSeries], reader: reader) }
            return points.map { Point(day: $0.day, value: $0.value) }
        }
        if metric == .spo2 {
            let owed = try await CoreAnalysis.daysToWorkOut(from: from, to: to, reader: reader, now: now)
            let rows = StoreReader.mergeDaily(imported: try await reader.unionDailyMetricsChecked(from: from, to: to),
                                              computed: try await reader.unionComputedDailyMetricsChecked(from: from, to: to))
            return try await spo2Points(from: from, to: to, rows: rows, owed: owed, reader: reader).values.sorted { $0.day < $1.day }
        }
        return try await strapSeries(metric, from: from, to: to, reader: reader, now: now)
    }

    private static func spo2Points(from: String, to: String, rows: [DailyMetric],
                                   owed: Set<String> = [],
                                   reader: StoreReader) async throws -> [String: Point] {
        let hcSource = MetricResolver.healthConnectSource
        let appleSource = MetricResolver.appleHealthSource
        func valid(_ pct: Double) -> Bool { (50.0...100.0).contains(pct) }

        var byDay: [String: Point] = [:]
        var dailyOxygenDays = Set<String>()
        for row in rows {
            guard let pct = row.spo2Pct, valid(pct) else { continue }
            dailyOxygenDays.insert(row.day)
            byDay[row.day] = Point(day: row.day, value: pct, spo2Source: MetricResolver.whoopSource,
                                   isBeingWorkedOut: owed.contains(row.day) ? true : nil)
        }
        // Health Connect also mirrors some readings into the canonical daily row. Label matching
        // values Health Connect without replacing the daily percentage.
        for p in try await reader.store.metricSeries(deviceId: hcSource, key: "spo2", from: from, to: to)
        where valid(p.value) && (byDay[p.day] == nil || byDay[p.day]?.value == p.value) {
            byDay[p.day] = Point(day: p.day, value: p.value, spo2Source: hcSource,
                                 isBeingWorkedOut: owed.contains(p.day) ? true : nil)
        }
        for p in try await reader.store.metricSeries(deviceId: appleSource, key: "spo2", from: from, to: to)
        where valid(p.value) && !dailyOxygenDays.contains(p.day) {
            byDay[p.day] = Point(day: p.day, value: p.value, spo2Source: appleSource,
                                 isBeingWorkedOut: owed.contains(p.day) ? true : nil)
        }
        return byDay
    }

    /// The stored measurement of each day, with what is not final marked here, so that no page has to remember it
    /// (SHARED-043, TRENDS-009): the measurements of a settling night are open, and so are today's steps so far.
    private static func strapSeries(_ metric: Metric, from: String, to: String, reader: StoreReader,
                                    now: Date) async throws -> [Point] {
        let importedRows = try await reader.unionDailyMetricsChecked(from: from, to: to)
        let rows = StoreReader.mergeDaily(imported: importedRows,
                                          computed: try await reader.unionComputedDailyMetricsChecked(from: from, to: to))
        let imported = Dictionary(importedRows.map { ($0.day, $0) }, uniquingKeysWith: { first, _ in first })
        let providers = try await scoreProviders("recovery", from: from, to: to, reader: reader)
        let owed = try await CoreAnalysis.daysToWorkOut(from: from, to: to, reader: reader, now: now)
        let today = LogicalDay.key(now)
        let settling = try await settlingDay(from: from, to: to, reader: reader, now: now)
        func night(_ value: Double?, _ day: String, _ given: (DailyMetric) -> Double?) -> Point? {
            value.map {
                Point(day: day, value: $0, isOpen: day == settling,
                      source: nightSource(imported: imported[day].flatMap(given) != nil, provider: providers[day]),
                      isBeingWorkedOut: owed.contains(day) ? true : nil)
            }
        }
        return rows.compactMap { row -> Point? in
            let day = row.day
            switch metric {
            case .hrv: return night(row.avgHrv, day) { $0.avgHrv }
            case .restingHr: return night(row.restingHr.map(Double.init), day) { $0.restingHr.map(Double.init) }
            case .sleepMinutes: return night(row.totalSleepMin, day) { $0.totalSleepMin }
            case .respRate: return night(row.respRateBpm, day) { $0.respRateBpm }
            case .skinTemp: return night(row.skinTempDevC, day) { $0.skinTempDevC }
            case .steps: return row.steps.map {
                Point(day: day, value: Double($0), isOpen: day == today,
                      isBeingWorkedOut: owed.contains(day) ? true : nil)
            }
            case .charge, .effort, .rest, .weight, .spo2: return nil
            }
        }.sorted { $0.day < $1.day }
    }

    /// The days that are not over, for a page that has its values from elsewhere than `series`.
    public struct OpenDays: Codable, Equatable, Sendable {
        /// Today, which begins at 04:00. Its strain and steps are those so far.
        public var strainDay: String
        /// The day whose night is still arriving, nil when no night is. Its measurements can still change, and it has no
        /// Recovery and no Rest yet.
        public var nightDay: String?
        public init(strainDay: String, nightDay: String?) { self.strainDay = strainDay; self.nightDay = nightDay }
    }

    /// What `series` marks as open at `now`. Throws when the night could not be read.
    public static func openDays(reader: StoreReader, now: Date = Date()) async throws -> OpenDays {
        let day = HostTimeZone.dayKey(for: now)
        return OpenDays(strainDay: LogicalDay.key(now),
                        nightDay: try await settlingDay(from: day, to: day, reader: reader, now: now))
    }

    /// The day whose night is still arriving (`NightSettlement`), when it lies between `from` and `to`: only ever today.
    private static func settlingDay(from: String, to: String, reader: StoreReader, now: Date) async throws -> String? {
        let day = HostTimeZone.dayKey(for: now)
        guard from <= day, day <= to,
              let group = try await projectedSleep(from: day, to: day, reader: reader)[day]?.group else { return nil }
        let night = try await judgeNight(day: day, group: group, reader: reader, now: now)
        return night.settlement?.isSettled == false ? day : nil
    }

    /// The heart rate between `from` and `to` (unix seconds) in five-minute means, across every strap the wearer
    /// has, as the Apple Today screen's banked trace reads it (`StoreReader.hrBuckets`).
    public static func heartRate(from: Int, to: Int, reader: StoreReader) async -> [HeartPoint] {
        (try? await heartRateChecked(from: from, to: to, reader: reader)) ?? []
    }

    /// `heartRate`, throwing when a strap could not be read.
    public static func heartRateChecked(from: Int, to: Int, reader: StoreReader) async throws -> [HeartPoint] {
        try await reader.hrBucketsChecked(from: from, to: to, bucketSeconds: heartPointSeconds)
            .map { HeartPoint(ts: $0.ts, bpm: $0.bpm) }
    }
    static let heartPointSeconds = 300

    /// The average heart rate of a day, and how much of the day it rests on.
    public struct DayHeartRate: Codable, Equatable, Sendable {
        /// The mean of the minutes with a reading in those hours. Nil in a day with too few hours: the hours themselves still show.
        public var averageBpm: Double?
        /// The clock hours with readings in enough of their minutes (`MeasuredEnough.hourMinutes`).
        public var hours: Int
        public var hoursNeeded: Int
        /// The day is not over, so more can come.
        public var isToday: Bool
        public var missing: MissingFigure?
    }

    /// THE average heart rate of a day, for every page that says one. It says nothing about the strain or the energy of the
    /// day, which have rules of their own. Throws when a strap could not be read.
    public static func dayHeartRate(_ day: String, reader: StoreReader, now: Date = Date()) async throws -> DayHeartRate? {
        guard let date = GooseDay(iso: day), let span = date.span else { return nil }
        let minutes = date.only(try await reader.hrBucketsChecked(from: span.lowerBound, to: span.upperBound - 1, bucketSeconds: 60)) { $0.ts }
        // An hour with too few minutes is no hour of the day, for the count and for the mean alike.
        let hours = Dictionary(grouping: minutes, by: { ($0.ts - span.lowerBound) / 3_600 }).values
            .filter { MeasuredEnough.ofHour(minutes: $0.count) }
        let counted = hours.flatMap { $0 }, enough = hours.count >= MeasuredEnough.dayHours
        return DayHeartRate(averageBpm: enough ? counted.reduce(0) { $0 + $1.bpm } / Double(counted.count) : nil,
                            hours: hours.count, hoursNeeded: MeasuredEnough.dayHours, isToday: day == LogicalDay.key(now),
                            missing: enough ? nil : minutes.isEmpty ? .noReadings : .tooFewHours)
    }

    /// The lowest heart rate of a night: of the five-minute means that its chart draws (`heartRate`), the lowest that lies
    /// wholly in sleep. So the value and the time are those of a point on the chart (SLEEP-010), and lying awake does not
    /// count. nil when the night has no stages or no such five minutes. It is not the resting heart rate, which the
    /// scores use and which is measured when the night is scored.
    public static func lowestHeartRate(of night: Night, in points: [HeartPoint]) -> LowestHeartRate? {
        var asleep: [Range<Int>] = [], other: [Range<Int>] = []
        for stage in night.stages.sorted(by: { $0.start < $1.start }) {
            let from = max(stage.start, night.startTs), to = min(stage.end, night.endTs)
            guard from < to else { continue }
            guard ["light", "deep", "rem", "asleep"].contains(stage.stage) else { other.append(from..<to); continue }
            // One stretch of sleep is often several stages.
            if let last = asleep.last, from <= last.upperBound {
                asleep[asleep.count - 1] = last.lowerBound..<max(last.upperBound, to)
            } else {
                asleep.append(from..<to)
            }
        }
        var lowest: LowestHeartRate?
        for point in points where (25...220).contains(point.bpm) && point.bpm < lowest?.bpm ?? .infinity {
            let minutes = point.ts..<(point.ts + heartPointSeconds)
            guard asleep.contains(where: { $0.lowerBound <= minutes.lowerBound && minutes.upperBound <= $0.upperBound }),
                  !other.contains(where: { $0.overlaps(minutes) }) else { continue }
            lowest = LowestHeartRate(bpm: point.bpm, at: point.ts)
        }
        return lowest
    }

    /// The same, read for one night. Throws when the heart rate could not be read. A page that has the points already, or
    /// asks for many nights, gives them itself.
    public static func lowestHeartRate(of night: Night, reader: StoreReader) async throws -> LowestHeartRate? {
        lowestHeartRate(of: night, in: try await heartRateChecked(from: night.startTs, to: night.endTs, reader: reader))
    }

    /// A resolved metric series in Android's shape (`WhoopRepository.MetricSeriesResolution`).
    public struct ResolvedSeries: Encodable, Sendable {
        public struct Candidate: Encodable, Sendable { public var source: String, key: String }
        public struct Point: Encodable, Sendable { public var day: String, value: Double, source: String, sourceKey: String }
        public var requestedSource: String
        public var candidates: [Candidate]
        public var points: [Point]

        public init(_ r: MetricSeriesResolution) {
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
    /// [restingHr] is the rate the shown day is scored with (`restingHeartRateReading`) and [storedEffort] its
    /// stored Effort; both come from the day the caller is showing, so this never reads a different day than the
    /// screen does.
    public static func liveEffort(reader: StoreReader, hrMaxOverride: Int, age: Int,
                                  restingHr: Double?, storedEffort: Double?,
                                  now: Date = Date()) async -> Double? {
        (try? await liveEffortChecked(reader: reader, hrMaxOverride: hrMaxOverride, age: age, restingHr: restingHr,
                                      storedEffort: storedEffort, now: now)) ?? storedEffort
    }

    /// `liveEffort`, throwing when today's heart rate could not be read.
    private static func liveEffortChecked(reader: StoreReader, hrMaxOverride: Int, age: Int,
                                          restingHr: Double?, storedEffort: Double?, now: Date) async throws -> Double? {
        let (from, to) = LiveEffortScore.window(now: now)
        // The override, then the level the last pass measured, then the formula — resolved by the pass's
        // own resolver (`CoreAnalysis.passHRmax`), so the live score is taken against the same yardstick
        // as the stored day. Resolving it here instead read the measured level out of `UserDefaults`,
        // which on this platform nothing writes: a wearer whose measured maximum sits above the age
        // formula had today scored against the formula while the stored row was scored against the
        // measurement, and `effectiveEffort` takes the larger of the two.
        let maxHR = try maximumHeartRate(reader: reader, given: (hrMaxOverride, age)).bpm
        let hr = GooseDay(of: to).only(try await reader.hrSamplesChecked(from: from, to: to, limit: LiveEffortScore.hrLimit)) { $0.ts }
        // A session that began before 04:00 still counts with the part of it that lies in today.
        let rows = try await reader.rawWorkoutRowsChecked(from: from - 86_400, to: to + 1, dismissedDetectedSpans: [])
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
    private static func effortAsShown(_ row: DailyMetric, reader: StoreReader, now: Date) async throws -> Double? {
        guard row.day == LogicalDay.key(now) else { return row.strain }
        let key = ShownEffortKey(activeDeviceId: reader.activeDeviceId, day: row.day, restingHr: row.restingHr, strain: row.strain)
        if let hit = shownEffortMemo.value(for: key, in: reader.store), abs(now.timeIntervalSince(hit.at)) < 30 { return hit.effort }
        let profile = CoreAnalysis.loadLastProfile(from: reader.store)
        let resting = try await restingHeartRateReading(for: row.day, reader: reader)
        let shown = try await liveEffortChecked(reader: reader, hrMaxOverride: profile.hrMaxOverride, age: profile.age,
                                     restingHr: resting?.bpm, storedEffort: row.strain, now: now)
        shownEffortMemo.keep((shown, now), for: key, in: reader.store)
        return shown
    }

    /// The last value computed for today, held 30 s so `day(_:)` and `series(.effort)` (and every other screen
    /// that reads today's row) share one heart-rate scan. Shorter than the host's 60 s read caches, so it adds
    /// no visible lag on top of them.
    private static let shownEffortMemo = StoreMemo<ShownEffortKey, (effort: Double?, at: Date)>()

    private struct ShownEffortKey: Equatable, Sendable {
        let activeDeviceId: String, day: String, restingHr: Int?, strain: Double?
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
        /// The resting heart rate the workout was scored with and the nights it came from; nil without one.
        public var restingHeartRate: RestingHeartRate? = nil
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
        /// The resting heart rate the day was scored with and the nights it came from; nil without one.
        public var restingHeartRate: RestingHeartRate? = nil
    }

    /// The chronograph's spacing: one point per five minutes, the chart's resolution.
    public static let curveStepSeconds = 300

    /// `[t, Effort 0–100]` for each `t` every `curveStepSeconds` after `start` and at `end`: the day's score over the
    /// trace's `[start, t)`, so the last point is the day's Effort exactly. A refused prefix reads 0. One forward pass
    /// (`StrainScorer.effortCurve`), not one score per point. Empty when the day cannot be scored at all.
    public static func effortCurve(_ hr: [HRSample], from start: Int, to end: Int, maxHR: Double?, restingHR: Double?,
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

    private struct EffortTraceAccumulator: Sendable {
        var trace = EffortTrace()
        var seen: Set<Int> = []
    }

    /// Keep the measurement and its evidence in the same device lane and database snapshot.
    /// The general chart read can synthesize HR from PPG, so it is not a source for these kernels.
    private static func effortTrace(reader: StoreReader, deviceIds: [String], from: Int, to: Int) async throws -> EffortTrace {
        guard to >= from else { return EffortTrace() }
        let deduplicate = deviceIds.count > 1
        let accumulated = try await reader.store.scanEffortTraceSnapshot(
            deviceIds: deviceIds,
            from: from,
            to: to,
            initial: EffortTraceAccumulator(),
            resolveOffWrist: { events, fetchStrapHeartRates in
                var spans = OffWristSpan.all(events, windowEnd: to + 1)
                guard !spans.isEmpty else { return [] }
                let look = 6 * 3_600
                let run = WristWearRecovery.confirmationSeconds + WristWearRecovery.maximumGapSeconds
                for i in spans.indices {
                    guard let after = spans[i].endsWithHeartAfter else { continue }
                    let end = spans[i].end
                    guard end - after > WristWearRecovery.confirmationSeconds else { continue }
                    for chunkFrom in stride(from: after, to: end - WristWearRecovery.confirmationSeconds, by: look) {
                        let chunkTo = min(chunkFrom + look + run, end)
                        let strapHr = try fetchStrapHeartRates(chunkFrom, chunkTo)
                        guard let worn = WristWearRecovery.firstSustainedHR(strapHr, after: after, before: end) else { continue }
                        spans[i].end = worn
                        break
                    }
                }
                return OffWristSpan.merged(spans)
            },
            appendRow: { acc, ts, bpm, source, blob, wrist, alternate, offWrist in
                if offWrist.contains(where: { $0.start <= ts && ts < $0.end }) { return }
                guard !deduplicate || acc.seen.insert(ts).inserted else { return }
                acc.trace.hr.append(HRSample(ts: ts, bpm: bpm))
                guard blob != nil || wrist != nil else { return }
                if source == TimestampSource.phoneReceipt.rawValue || source == TimestampSource.imported.rawValue {
                    return
                }
                guard !alternate, source == TimestampSource.strapClockRaw.rawValue
                    || source == TimestampSource.strapClockCorrected.rawValue else {
                    acc.trace.evidence[ts] = .init(corruptOrAmbiguous: true)
                    return
                }
                // Validate v2 blob in a single pass without re-packing per strap-second;
                // malformed or truncated payloads remain ambiguous rather than becoming a veto.
                let aux: V18AuxSample?
                if let blob {
                    guard let decoded = V18AuxCodec.unpackStrict(blob, ts: ts) else {
                        acc.trace.evidence[ts] = .init(corruptOrAmbiguous: true)
                        return
                    }
                    aux = decoded
                } else {
                    aux = nil
                }
                acc.trace.evidence[ts] = .init(
                    hrQualityFlags: aux?.hrQualityFlags,
                    opticalBaselineA: aux?.opticalBaselineA,
                    opticalBaselineB: aux?.opticalBaselineB,
                    sleepStateRawByte: wrist
                )
            }
        )
        return accumulated.trace
    }

    private static func recoveryTrace(reader: StoreReader, deviceId: String, workoutStart: Int, stop: Int,
                                      measurementEnd: Int) async throws -> (hr: [HRSample], contact: Bool)? {
        let hrFrom = max(workoutStart, stop - HeartRateRecovery.eligibilityLookbackSeconds)
        let hrTo = stop + HeartRateRecovery.strict60ChainMaxEndpointSeconds
        return try await reader.store.recoveryTraceSnapshot(
            deviceId: deviceId,
            hrFrom: hrFrom,
            hrTo: hrTo,
            stop: stop,
            maximumContinuousGapSeconds: HeartRateRecovery.maximumContinuousGapSeconds,
            measurementEnd: measurementEnd
        )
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
        try? await workoutEffortChecked(
            start: start, end: end, source: source, deviceId: deviceId, sport: sport, hrMaxOverride: hrMaxOverride, age: age,
            restingHr: restingHr, isAuthoritativeCessation: isAuthoritativeCessation, resumedAtTs: resumedAtTs,
            hasContinuousContact: hasContinuousContact, reader: reader)
    }

    /// `workoutEffort`, throwing when the workout could not be read, so that a failed read is never "no heart rate".
    public static func workoutEffortChecked(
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
    ) async throws -> WorkoutEffortOutput? {
        // Reject malformed/absurd wire epochs before doing date or endpoint arithmetic.
        guard start > 0, start < end, end <= 253_402_300_799 else { return nil }
        let resolvedMax = try maximumHeartRate(reader: reader, given: (hrMaxOverride, age))
        let resting = try await restingHeartRateReading(for: GooseDay(of: start).iso, reader: reader)
        let (rhrVal, rhrSource) = scoringRate(resting, handedIn: restingHr)

        let ids = source == "manual" && !deviceId.isEmpty
            ? [deviceId]
            : WorkoutPhysiology.deviceIds(source: source, activeStrapId: reader.activeDeviceId,
                                          importedIds: reader.sourceIDs(for: .imported).map(\.value))
        let window = start..<end
        let trace = try await effortTrace(reader: reader, deviceIds: ids, from: start, to: end - 1)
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
        // The same rule as for the stored workout: under it there are no zones and no peak, and the strain keeps its own.
        var covers = WorkoutHeartRateFill.hasUsableCoverage(workoutHr, start: start, end: end)
        let key = WorkoutKey(deviceId: deviceId, startTs: start, sport: sport)
        if !covers, let stored = try await reader.store.workoutAndEnergyMark(for: key)?.row, stored.endTs == end {
            covers = try await WorkoutTrace.read(of: stored, key: key, reader: reader).isEnough
        }
        // Held peak and trim need one sensor; a display/aggregate union cannot support them.
        let peakHeld = covers && ids.count == 1
            ? StrainScorer.sustainedPeakDetail(workoutHr, validityEvidence: evidence).map { Int($0.bpm) } : nil
        let trim = ids.count == 1
            ? rhrVal.map { WorkoutTrim.trim(hr: workoutHr, window: window, restingHR: $0, validityEvidence: evidence) }
            : nil
        var recoveryOutcome: Result<HeartRateRecovery.Strict60Result, HeartRateRecovery.Strict60Refusal> =
            .failure(.nonAuthoritativeCessation)
        if isAuthoritativeCessation, source == "manual", let id = ids.first,
           !deviceId.isEmpty, !sport.isEmpty,
           try await reader.store.workouts(deviceId: id, from: start, to: start, limit: Int.max)
               .contains(where: { $0.source == source && $0.sport == sport && $0.endTs == end }) {
            let blockedUntil = end + HeartRateRecovery.strict60TargetSeconds + HeartRateRecovery.strict60ToleranceSeconds
            let resumed = try await reader.rawWorkoutRowsChecked(from: end, to: blockedUntil, dismissedDetectedSpans: [])
                .contains(where: { $0.startTs >= end && $0.startTs <= blockedUntil })
            if resumed {
                recoveryOutcome = .failure(.resumedActivity)
            } else if !hasContinuousContact {
                recoveryOutcome = .failure(.unverifiedContact)
            } else {
                if let recovery = try await recoveryTrace(reader: reader, deviceId: id, workoutStart: start,
                                                      stop: end, measurementEnd: blockedUntil) {
                    recoveryOutcome = HeartRateRecovery.assessStrict60(
                        samples: recovery.hr, workoutStart: start, cessationTs: end,
                        // 0 is no maximum: refused as `invalidInputs`, never taken against a made-up one.
                        maxHR: resolvedMax.bpm ?? 0,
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
            effort: covers ? effort : effort.withoutZones(),
            analysisRecipe: AnalysisRecipe.currentVersion,
            peakHeld: peakHeld,
            hrr60: strictHrr?.hrr60Bpm,
            hrrEndHr: strictHrr?.endHR,
            hrrRefusalReason: refusal,
            trim: trim ?? WorkoutTrim.Result(start: start, end: end, trimmed: false),
            restingHeartRate: resting
        )
    }

    /// The canonical workout reader filters on start time. Include older rows that overlap this day.
    private static func effortWorkoutReadStart(reader: StoreReader, windowStart: Int) async throws -> Int {
        let recentStart = windowStart - WorkoutSource.maxManualSpanSeconds
        let ids = StoreReader.workoutNamespaces(rawIds: reader.sourceIDs(for: .raw).map(\.value))
        return try await reader.store.earliestOverlappingWorkoutStart(
            deviceIds: ids,
            initialStart: recentStart,
            windowStart: windowStart
        )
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
        try? await dayEffortChecked(day: day, hrMaxOverride: hrMaxOverride, age: age, restingHr: restingHr,
                                    dismissedWorkouts: dismissedWorkouts, curve: curve, reader: reader, now: now)
    }

    /// `dayEffort`, throwing when the day could not be read, so that a failed read is never "no heart rate".
    public static func dayEffortChecked(
        day: String,
        hrMaxOverride: Int,
        age: Int,
        restingHr: Int? = nil,
        dismissedWorkouts: [String] = [],
        curve: Bool = false,
        reader: StoreReader,
        now: Date
    ) async throws -> DayEffortOutput? {
        guard let date = GooseDay(iso: day), let span = date.span else { return nil }
        let nowTs = Int(now.timeIntervalSince1970)
        let windowStart = span.lowerBound
        let windowEnd = span.contains(nowTs) ? nowTs + 1 : span.upperBound

        let resolvedMax = try maximumHeartRate(reader: reader, given: (hrMaxOverride, age))
        let resting = try await restingHeartRateReading(for: day, reader: reader)
        let (rhrVal, rhrSource) = scoringRate(resting, handedIn: restingHr)

        let trace = try await effortTrace(reader: reader, deviceIds: reader.sourceIDs(for: .raw).map(\.value),
                                          from: windowStart, to: windowEnd - 1)
        let hr = date.only(trace.hr) { $0.ts }
        let workoutReadStart = try await effortWorkoutReadStart(reader: reader, windowStart: windowStart)
        let rawWorkouts = try await reader.rawWorkoutRowsChecked(from: workoutReadStart, to: windowEnd - 1,
                                                                 dismissedDetectedSpans: dismissedWorkouts)
        let spans: [Range<Int>] = rawWorkouts.compactMap { w in
            let s = max(windowStart, w.startTs)
            let e = min(windowEnd, w.endTs)
            return s < e ? (s..<e) : nil
        }

        let effort = StrainScorer.score(
            hr,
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
            curve: curve ? effortCurve(hr, from: windowStart, to: windowEnd, maxHR: resolvedMax.bpm,
                                       restingHR: rhrVal, lowIntensity: .countedIn(spans),
                                       validityEvidence: trace.evidence) : nil,
            restingHeartRate: resting
        )
    }

    /// The rate a day or a workout is scored with, and its source on the wire. The core's own nights decide. A rate a
    /// phone hands in is used only when the store holds no measured night at all.
    private static func scoringRate(_ resting: RestingHeartRate?, handedIn: Int?) -> (bpm: Double?, source: String) {
        if let resting { return (resting.bpm, resting.source.rawValue) }
        if let handedIn, handedIn > 0 { return (Double(handedIn), "provided") }
        return (nil, "missing")
    }

    /// Whether this install holds ANY day at all: the first-run question both Today screens ask before they
    /// offer to connect a wearable. Uses O(1) `EXISTS` probes on the `(deviceId, day)` primary key scoped
    /// strictly to `reader` (`importedReadIds`, `computedReadIds`, plus `activityFileSource` with `steps > 0`),
    /// matching `dailyRows` semantics without scanning 10 years of rows.
    public static func hasAnyDay(reader: StoreReader) async -> Bool {
        (try? await hasAnyDayChecked(reader: reader)) ?? false
    }

    /// `hasAnyDay`, throwing when the store could not be read: a failed read must not send a wearer back to the start.
    public static func hasAnyDayChecked(reader: StoreReader) async throws -> Bool {
        let scopedIds = Array(Set((reader.sourceIDs(for: .imported) + reader.sourceIDs(for: .computed)).map(\.value)))
        return try await reader.store.hasAnyDailyMetricRow(
            scopedDeviceIds: scopedIds,
            positiveStepsDeviceId: ScoreProvenance.activityFileSource
        )
    }

    /// The daily rows as the iPhone's `Repository.days` holds them: imports win a day but for its scores
    /// (`StoreReader.mergeDaily`), the core's own rows fill it, a
    /// hand-edited night's sleep comes from the edit, and an activity file supplies steps a day lacks. What
    /// Android's classic screens read instead of Room's merge (parity plan 1.3).
    public static func dailyRows(from: String, to: String, reader: StoreReader) async -> [DailyMetric] {
        (try? await dailyRowsChecked(from: from, to: to, reader: reader)) ?? []
    }

    /// `dailyRows`, throwing when a source could not be read.
    public static func dailyRowsChecked(from: String, to: String, reader: StoreReader) async throws -> [DailyMetric] {
        let start = Int(WeightSeries.date(forDay: from)?.timeIntervalSince1970 ?? 0) - 86_400
        let end = Int(WeightSeries.date(forDay: to)?.timeIntervalSince1970 ?? Date().timeIntervalSince1970) + 2 * 86_400
        let sessions = try await reader.allSleepSessionsChecked(from: start, to: end)
        let merged = StoreReader.applyingEditedSleepSessions(sessions, to: StoreReader.mergeDaily(
            imported: try await reader.unionDailyMetricsChecked(from: from, to: to),
            computed: try await reader.unionComputedDailyMetricsChecked(from: from, to: to),
            userEditedDays: StoreReader.userEditedDays(sessions)), unread: try await reader.unreadPartsOfEditedNights(sessions))
        let activityFile = try await reader.store.dailyMetrics(deviceId: ScoreProvenance.activityFileSource,
                                                               from: from, to: to)
        return StoreReader.mergeActivityFileSteps(into: merged, activityFile)
    }

    /// A provider label as the Android parser reads it.
    public static func token(_ label: ScoreProvenance.Label) -> String {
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
