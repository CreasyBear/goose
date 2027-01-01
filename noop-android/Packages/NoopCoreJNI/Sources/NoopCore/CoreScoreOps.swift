import Foundation
import GooseAppState
import StrandAnalytics
import StrandCore
import WhoopStore

/// The scores and the body behind them, for Android (lane 1-core-body). Every rule is the core's: an operation here
/// reads its arguments, asks one core function, and writes the answer.
///
/// An answer is one of three things: the value; `null` for nothing stored; `{"error": "<reason>"}` when it could not
/// be read, stored or understood. A caught error is never `null`.
enum CoreScoreOps {
    /// nil for an operation this file does not know.
    static func run(_ op: String, args: [String: Any], reader: StoreReader, store: WhoopStore, snapshot: GooseClock.Snapshot) async -> String? {
        switch op {
        case "read.body": return readBody(store)
        case "write.body": return writeBody(args, store)
        case "read.heartRateZones": return await readZones(args, reader, snapshot)
        case "read.nightOfDay": return await readNight(args, reader, snapshot)
        // `{"day"?}`: `{"nights"}`, how many nights are recorded up to that of the day, for a page that says so.
        case "read.nightsRecorded":
            return await answer { ["nights": try await CoreRead.nightsRecorded(through: dayKey(args, snapshot), reader: reader)] }
        case "read.day":
            return await answer { try await CoreRead.dayChecked(dayKey(args, snapshot), reader: reader, now: snapshot.instant) }
        // `{"from", "to"}`: the scores of each day, each with its source, as the iPhone reads them (`CoreRead.scores`).
        case "read.scores":
            return await answer {
                try await CoreRead.scores(from: text(args, "from"), to: text(args, "to"), reader: reader, now: snapshot.instant)
            }
        case "read.hasAnyDay": return await answer { ["any": try await CoreRead.hasAnyDayChecked(reader: reader)] }
        case "read.dailyRows":
            return await answer {
                try await CoreRead.dailyRowsChecked(from: text(args, "from"), to: text(args, "to"), reader: reader)
            }
        case "read.dayEffort", "read.workoutEffort": return await readEffort(op, args, reader, snapshot)
        case "read.workoutEnergy", "read.runningWorkoutEnergy": return await readWorkoutEnergy(op, args, reader, snapshot)
        // `{"day"?}`: the average heart rate of the day, `CoreRead.DayHeartRate`.
        case "read.dayHeartRate":
            return await answer { try await CoreRead.dayHeartRate(dayKey(args, snapshot), reader: reader, now: snapshot.instant) }
        // `{"day"?}`: `{"low", "high"}`, the strain that suits the day, 0 to 21. `null` on a day without a Recovery.
        case "read.strainTarget":
            return await answer { try await CoreRead.strainTarget(day: dayKey(args, snapshot), reader: reader, now: snapshot.instant) }
        // `{"workout"}`, a row as `read.workouts` gives it: `CoreRead.WorkoutHeartRate`.
        case "read.workoutHeartRate":
            guard let row = CoreMath.decode(WorkoutRow.self, args["workout"]) else { return failure("invalidArguments") }
            return await answer { try await CoreRead.workoutHeartRate(of: row, reader: reader) }
        case "read.usualRange": return await readUsualRanges(args, reader, snapshot)
        case "read.monthChange", "read.weekChange": return await readChanges(op, args, reader, snapshot)
        case "metric.detailInsights": return await readDetailInsights(args, reader)
        // `{"from", "to"}`: the rest and sick days no range or comparison learns from, `["2026-10-02", …]`. An error is
        // not "none": the comparison then has no answer.
        case "read.daysLeftOut":
            let from = text(args, "from"), to = text(args, "to")
            guard let first = ChargeProvenanceKeys.isoEpochDay(from), let last = ChargeProvenanceKeys.isoEpochDay(to),
                  first <= last else { return failure("invalid day range") }
            return await answer { try await CoreRead.daysLeftOut(from: from, to: to, reader: reader).sorted() }
        // `{"state": "none" | "owed" | "running", "daysDone", "daysTotal", "doneFrom"?, "fraction"}`: whether older days
        // wait to be worked out again, so that a page can tell that from "none".
        case "read.historyRebuild": return await answer { try await CoreAnalysis.historyRebuild(in: store) }
        case "sleep.debt":
            // `{"from"?, "day"?}`: the ledger as of now, or as of the end of `day`, with the days back to `from`.
            return await answer {
                try await CoreSleepDebt.readChecked(reader: reader, now: snapshot.instant,
                                                    historyFrom: args["from"] as? String, day: args["day"] as? String)
            }
        case "charge.drivers", "read.chargeProvenance", "read.chargeProvenanceRange", "read.sleepProvenance",
             "read.sleepProvenanceRange", "read.sleepRegularity", "read.sleepNapCandidates":
            return await readReasons(op, args, reader, snapshot)
        default: return nil
        }
    }

    private static func text(_ args: [String: Any], _ key: String) -> String { args[key] as? String ?? "" }
    private static func number(_ args: [String: Any], _ key: String) -> Int? { (args[key] as? NSNumber)?.intValue }

    /// What a read answers: its value, `null` for nothing stored, an error when the store could not be read.
    private static func answer<T: Encodable>(_ read: () async throws -> T?) async -> String {
        do { return try await read().map { CoreRead.json($0) } ?? "null" } catch { return failure("readFailed") }
    }

    /// The day an operation is about: the one given, else today's (04:00 to 04:00) in the captured session snapshot.
    private static func dayKey(_ args: [String: Any], _ snapshot: GooseClock.Snapshot) -> String {
        (args["day"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? snapshot.logicalDayKey
    }

    static func failure(_ reason: String) -> String { CoreRead.json(["error": reason]) }

    // MARK: The body

    /// What the wearer has entered. A detail that is absent is missing, and `missing` lists them in the order a page
    /// names them. `assumed` is the one body energy burned may stand on; it is never the wearer's.
    private struct Body: Encodable {
        struct Assumed: Encodable {
            let weightKg = BodyDetails.assumedWeightKg, heightCm = BodyDetails.assumedHeightCm
            let ageYears = BodyDetails.assumedAgeYears
        }
        let weightKg: Double?, heightCm: Double?, ageYears: Int?, sex: String?, maxHeartRate: Int?
        let missing: [BodyDetail]
        let assumed = Assumed()

        init(_ details: BodyDetails) {
            weightKg = details.weightKg; heightCm = details.heightCm; ageYears = details.ageYears
            sex = details.sex; maxHeartRate = details.maxHeartRate; missing = details.missing
        }
    }

    /// `read.body {}`.
    private static func readBody(_ store: WhoopStore) -> String {
        do { return CoreRead.json(Body(try CoreAnalysis.bodyDetailsChecked(from: store))) }
        catch { return failure("readFailed") }
    }

    /// `write.body {"weightKg", "heightCm", "ageYears", "sex", "maxHeartRate"}`: the whole body as the page shows it.
    /// One that is left out, `null`, 0 or "" is cleared. Answers the body as it is stored now.
    private static func writeBody(_ args: [String: Any], _ store: WhoopStore) -> String {
        for (key, isText) in [("weightKg", false), ("heightCm", false), ("ageYears", false), ("sex", true),
                              ("maxHeartRate", false)] {
            guard let value = args[key], !(value is NSNull) else { continue }
            guard isText ? (value is String) : (value is NSNumber) else { return failure("invalid") }
        }
        func number(_ key: String) -> NSNumber? { args[key] as? NSNumber }
        let details = BodyDetails(weightKg: number("weightKg")?.doubleValue, heightCm: number("heightCm")?.doubleValue,
                                  ageYears: number("ageYears")?.intValue, sex: args["sex"] as? String,
                                  maxHeartRate: number("maxHeartRate")?.intValue)
        do { try CoreAnalysis.saveBodyDetailsChecked(details, to: store) } catch { return failure("writeFailed") }
        return readBody(store)
    }

    // MARK: The scores and their reasons

    /// `read.dayEffort {"day"?, "hrMaxOverride", "age", "restingHr"?, "dismissedWorkouts"?, "curve"?}` and
    /// `read.workoutEffort {"start", "end", "source", "deviceId", "sport", …}`. The body and the resting rate a phone
    /// hands in count only while the core has none (`CoreRead.maximumHeartRate`, `scoringRate`).
    private static func readEffort(_ op: String, _ args: [String: Any], _ reader: StoreReader,
                                   _ snapshot: GooseClock.Snapshot) async -> String {
        let hrMax = number(args, "hrMaxOverride") ?? 0, age = number(args, "age") ?? 0, resting = number(args, "restingHr")
        guard op == "read.workoutEffort" else {
            return await answer {
                try await CoreRead.dayEffortChecked(
                    day: dayKey(args, snapshot), hrMaxOverride: hrMax, age: age, restingHr: resting,
                    dismissedWorkouts: args["dismissedWorkouts"] as? [String] ?? [],
                    curve: (args["curve"] as? Bool) ?? false, reader: reader, now: snapshot.instant)
            }
        }
        return await answer {
            try await CoreRead.workoutEffortChecked(
                start: number(args, "start") ?? 0, end: number(args, "end") ?? 0, source: text(args, "source"),
                deviceId: text(args, "deviceId"), sport: text(args, "sport"), hrMaxOverride: hrMax, age: age,
                restingHr: resting, isAuthoritativeCessation: (args["isAuthoritativeCessation"] as? Bool) ?? false,
                resumedAtTs: number(args, "resumedAtTs"),
                hasContinuousContact: (args["hasContinuousContact"] as? Bool) ?? true, reader: reader)
        }
    }

    /// Why a day has the Recovery or the sleep it has: one day (`charge.drivers`, `read.chargeProvenance`,
    /// `read.sleepProvenance`, `read.sleepRegularity`, `read.sleepNapCandidates`) or `"from"` to `"to"`.
    private static func readReasons(_ op: String, _ args: [String: Any], _ reader: StoreReader,
                                    _ snapshot: GooseClock.Snapshot) async -> String {
        if op == "charge.drivers" {
            return await answer { try await CoreRead.chargeDriversChecked(dayKey(args, snapshot), reader: reader) }
        }
        if op.hasSuffix("Range") {
            let ofSleep = op == "read.sleepProvenanceRange"
            let from = ofSleep || !text(args, "from").isEmpty ? text(args, "from") : snapshot.logicalDayKey
            let to = ofSleep || !text(args, "to").isEmpty ? text(args, "to") : from
            guard let first = ChargeProvenanceKeys.isoEpochDay(from), let last = ChargeProvenanceKeys.isoEpochDay(to),
                  first <= last else { return failure("invalid day range") }
            if ofSleep {
                return await answer { try await CoreRead.sleepProvenanceRangeChecked(from: from, to: to, reader: reader) }
            }
            return await answer {
                try await CoreRead.chargeProvenanceRangeChecked(from: from, to: to, reader: reader, now: snapshot.instant)
            }
        }
        let day = op == "read.chargeProvenance" ? dayKey(args, snapshot) : text(args, "day")
        guard ChargeProvenanceKeys.isoEpochDay(day) != nil else { return failure("invalid day") }
        switch op {
        case "read.chargeProvenance":
            return await answer { try await CoreRead.chargeProvenanceChecked(day, reader: reader, now: snapshot.instant) }
        case "read.sleepRegularity":
            return await answer {
                try await CoreRead.sleepRegularityChecked(day: day, windowDays: number(args, "window") ?? 7, reader: reader)
            }
        case "read.sleepNapCandidates":
            let config = NapDetector.Config(
                enabled: true, minNapMinutes: number(args, "minNapMinutes") ?? 20,
                maxNapMinutes: number(args, "maxNapMinutes") ?? 90,
                stillThresholdG: (args["stillThresholdG"] as? NSNumber)?.doubleValue ?? 0.08,
                hrSettleMarginBpm: number(args, "hrSettleMarginBpm") ?? 8,
                smoothWindowSeconds: (args["smoothWindowSeconds"] as? NSNumber)?.doubleValue ?? 120)
            return await answer {
                try await CoreRead.sleepNapCandidatesChecked(day: day, dismissedIds: args["dismissed"] as? [String] ?? [],
                                                             config: config, reader: reader)
            }
        default:
            var ref: NightRef?
            if let given = args["nightRef"], !(given is NSNull) {
                guard let object = given as? [String: Any],
                      let data = try? JSONSerialization.data(withJSONObject: object),
                      let decoded = try? JSONDecoder().decode(NightRef.self, from: data) else { return failure("invalid nightRef") }
                ref = decoded
            }
            let target = ref
            return await answer { try await CoreRead.sleepProvenanceChecked(day, nightRef: target, reader: reader) }
        }
    }

    // MARK: The heart-rate zones

    /// `read.heartRateZones {"day"?, "workoutStart"?}`: the five zones of the day with their limits in beats (`firstBpm`
    /// to `lastBpm`, and `lower`, inclusive, for placing a rate), the two rates they stand between, and where the resting
    /// one came from. `null` when a rate is missing. With `workoutStart` (unix seconds) the zones of a workout that began
    /// then, running or not: the five `lower` and `upper` are the `zoneLowerBPM` and `zoneUpperBPM` that
    /// `workout.saveRunning` takes, and it counts the time in each.
    private static func readZones(_ args: [String: Any], _ reader: StoreReader,
                                  _ snapshot: GooseClock.Snapshot) async -> String {
        struct Wire: Encodable { let zones: HRZoneSet; let restingHeartRate: RestingHeartRate? }
        do {
            let day = number(args, "workoutStart").map { HostTimeZone.dayKey(forEpoch: $0) } ?? dayKey(args, snapshot)
            guard let zones = try await CoreRead.heartRateZones(for: day, reader: reader) else { return "null" }
            return CoreRead.json(Wire(zones: zones,
                                      restingHeartRate: try await CoreRead.restingHeartRateReading(for: day, reader: reader)))
        } catch { return failure("readFailed") }
    }

    // MARK: The usual range

    /// `read.usualRange {"day"?}`: for the night of the day, `hrv`, `restingHr`, `respRate` `skinTemp`, sleep stages and performance, each
    /// `{"kind": "own", "low", "high", "nights"}` or `{"kind": "tooFew", "nights", "needed"}`, and `spo2` as
    /// `{"kind": "general", "low", "high"}`: the same for everyone, and to be worded so.
    private static func readUsualRanges(_ args: [String: Any], _ reader: StoreReader,
                                        _ snapshot: GooseClock.Snapshot) async -> String {
        struct Wire: Encodable {
            let kind: String
            var low: Double?, high: Double?, nights: Int?, needed: Int?
        }
        return await answer {
            let oxygen = GooseBaselineStats.bloodOxygenRange
            var ranges = ["spo2": Wire(kind: "general", low: oxygen.lowerBound, high: oxygen.upperBound)]
            let day = dayKey(args, snapshot)
            func wire(_ value: UsualRange) -> Wire {
                switch value {
                case let .range(low, high, nights): return Wire(kind: "own", low: low, high: high, nights: nights)
                case let .tooFew(nights, needed): return Wire(kind: "tooFew", nights: nights, needed: needed)
                }
            }
            for metric in [CoreRead.Metric.hrv, .restingHr, .respRate, .skinTemp] {
                ranges[metric.rawValue] = wire(try await UsualRange.read(metric, before: day, reader: reader))
            }
            // An absent sleep series must not hide the independent vitals.
            let rest = try? await UsualRange.read(.rest, before: day, reader: reader)
            if let rest { ranges["rest"] = wire(rest) }
            let first = HealthspanWindow.dayKey(day, plus: -180)
            if let to = HostTimeZone.startOfDayEpoch(forDayKey: day),
               let from = HostTimeZone.startOfDayEpoch(forDayKey: HealthspanWindow.dayKey(day, plus: -93)) {
                do {
                    let excluded = try await CoreRead.daysLeftOut(from: first, to: day, reader: reader)
                    let series = try await CoreSleepActions.stageSeries(first: first, last: HealthspanWindow.dayKey(day, plus: -1),
                                                                         from: from, to: to, reader: reader)
                    for (key, values) in series {
                        ranges[key] = wire(GooseBaselineStats.usualRange(values, before: day, leavingOut: excluded))
                    }
                } catch is CancellationError { throw CancellationError() }
                catch { /* A failed history read has no range to display. */ }
            }
            try Task.checkCancellation()
            return ranges
        }
    }

    /// `read.monthChange {"day"?}`: the last 30 days up to the day against the 90 before them (`MonthChange`), as
    /// `{"needed", "metrics": {"hrv": {"recent": {"mean"?, "days", "needed", "leftOut"}, "earlier": {…}, "change"?}, …}}` for
    /// `charge`, `sleepMinutes`, `hrv`, `restingHr`, `spo2`, `respRate` and `skinTemp`. No `mean` on fewer than `needed` days, and
    /// no `change` without both.
    ///
    /// `read.weekChange {"day"?}`: the last 7 days against the 30 before them, for the first five. The two sides need different
    /// numbers of days, so only each side has `needed`.
    private static func readChanges(_ op: String, _ args: [String: Any], _ reader: StoreReader,
                                    _ snapshot: GooseClock.Snapshot) async -> String {
        struct Wire: Encodable { let needed: Int?; let metrics: [String: MonthChange] }
        let day = dayKey(args, snapshot)
        guard ChargeProvenanceKeys.isoEpochDay(day) != nil else { return failure("invalid day") }
        return await answer {
            let week = op == "read.weekChange"
            let changes = if week {
                try await MonthChange.read(MonthChange.weekMetrics, through: day, recent: .week, earlier: .month, reader: reader)
            } else {
                try await MonthChange.read(through: day, reader: reader)
            }
            return Wire(needed: week ? nil : MonthChange.needed,
                        metrics: Dictionary(uniqueKeysWithValues: changes.map { ($0.key.rawValue, $0.value) }))
        }
    }

    /// `metric.detailInsights {"key", "source", "series", "windowed", "isAll"?, "windowDays"?, "revision"?}`, a metric's page: the
    /// statistics, the change and the correlations over the window it shows. Series come as `[["2026-10-02", 61.5], …]`.
    /// `windowDays` is the length of that window, so that its mean asks the rule for it (`MeanStretch`).
    private static func readDetailInsights(_ args: [String: Any], _ reader: StoreReader) async -> String {
        func points(_ key: String) -> [(day: String, value: Double)] {
            (args[key] as? [[Any]] ?? []).compactMap { pair in
                guard pair.count == 2, let day = pair[0] as? String, let value = (pair[1] as? NSNumber)?.doubleValue else { return nil }
                return (day, value)
            }
        }
        return CoreRead.json(await CoreMetricDetail.insights(
            reader: reader, catalogKey: text(args, "key"), catalogSource: text(args, "source"), series: points("series"),
            windowed: points("windowed"), isAll: args["isAll"] as? Bool ?? false, windowDays: number(args, "windowDays"),
            revision: number(args, "revision")))
    }

    // MARK: The night of a day

    /// `read.workoutEnergy {"workout": <a row of read.workouts>}` and `read.runningWorkoutEnergy {}`: `{"kcal", "basis",
    /// "withoutHeartRate"}`, or `null` when no workout runs or nothing can price it. `basis` is `recorded`, `heartRate`,
    /// `pace` or `metTable`. With `withoutHeartRate` the page says that the figure is an estimate.
    private static func readWorkoutEnergy(_ op: String, _ args: [String: Any], _ reader: StoreReader,
                                          _ snapshot: GooseClock.Snapshot) async -> String {
        struct Wire: Encodable { let kcal: Double, basis: String, withoutHeartRate: Bool }
        func wire(_ found: WorkoutEnergyEstimate.Resolved?) -> Wire? {
            found.map { Wire(kcal: $0.kcal, basis: $0.provenance.rawValue, withoutHeartRate: $0.withoutHeartRate) }
        }
        if op == "read.runningWorkoutEnergy" {
            return await answer { wire(try await CoreRead.runningWorkoutEnergy(reader: reader, now: snapshot.instant)) }
        }
        guard let row = CoreMath.decode(WorkoutRow.self, args["workout"]) else { return failure("invalidArguments") }
        return await answer { wire(try await CoreRead.workoutEnergy(of: row, reader: reader)) }
    }

    /// `read.nightOfDay {"day"?}`: the night the wearer woke from on the day and the one of the day before, each `null`
    /// when there is none. `lowestHeartRate` and `lowestHeartRateBefore` are `{"bpm", "at"}`: the lowest five minutes
    /// asleep of each, a point of `read.heartRate`. `figures` and `figuresBefore` are what the two nights come to, for a
    /// comparison (`CoreRead.NightFigures`): also of a night that is stored as totals alone, where `nightBefore` is
    /// `null`. `figuresBefore` is `null` only when there was no sleep. A failed read is an error for all, never a missing
    /// night.
    private static func readNight(_ args: [String: Any], _ reader: StoreReader,
                                  _ snapshot: GooseClock.Snapshot) async -> String {
        struct Wire: Encodable {
            let day: String; let night: CoreRead.Night?; let nightBefore: CoreRead.Night?
            let figures: CoreRead.NightFigures?; let figuresBefore: CoreRead.NightFigures?
            enum CodingKeys: String, CodingKey {
                case day, night, nightBefore, lowest = "lowestHeartRate", lowestBefore = "lowestHeartRateBefore"
                case figures, figuresBefore
            }
            func encode(to encoder: Encoder) throws {
                var c = encoder.container(keyedBy: CodingKeys.self)
                try c.encode(day, forKey: .day)
                try c.encode(night, forKey: .night)
                try c.encode(nightBefore, forKey: .nightBefore)
                try c.encode(figures?.lowestHeartRate, forKey: .lowest)
                try c.encode(figuresBefore?.lowestHeartRate, forKey: .lowestBefore)
                try c.encode(figures, forKey: .figures)
                try c.encode(figuresBefore, forKey: .figuresBefore)
            }
        }
        do {
            let day = dayKey(args, snapshot)
            let night = try await CoreRead.night(of: day, reader: reader)
            let before = try await CoreRead.nightBefore(day, reader: reader)
            let figures = try await CoreRead.nightFigures(of: day, night: night, reader: reader)
            let figuresBefore = try await CoreRead.nightFiguresBefore(day, night: before, reader: reader)
            return CoreRead.json(Wire(day: day, night: night, nightBefore: before, figures: figures, figuresBefore: figuresBefore))
        } catch { return failure("readFailed") }
    }
}
