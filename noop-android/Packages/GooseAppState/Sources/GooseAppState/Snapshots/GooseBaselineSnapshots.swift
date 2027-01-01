import Foundation
import GooseBiohack
import StrandAnalytics
import StrandCore

// The baseline and event-alignment maths both apps used to carry in their own view layers, moved here (Gate 1 P0-1).
// `HealthMonitorScreen`, `TrendsScreen`, `AlignedNightsCard`, `GooseBaselines.kt`, `VitalDeviationSignals.kt` and
// `VitalRangeMath.kt` each had a private copy of "mean, SD, ±1.5σ" or "median nadir and delta"; the four copies
// disagreed about whether a missing night counts. There is one answer here and the screens render it.

/// Mean, spread and quantiles over the nights that actually carried a value. A missing night is dropped, never read as
/// zero, so `count` is the real denominator and an empty window reports `nil` rather than `0`.
public struct GooseBaselineStats: Codable, Equatable, Sendable, ExplicitNullEncoding {
    public var count: Int
    public var mean: Double?
    /// Sample standard deviation (`n - 1`); `nil` below two values, where spread has no meaning.
    public var sd: Double?
    public var median: Double?
    public var p25: Double?
    public var p75: Double?
    public var min: Double?
    public var max: Double?

    public init(count: Int, mean: Double?, sd: Double?, median: Double?, p25: Double?, p75: Double?,
                min: Double?, max: Double?) {
        self.count = count
        self.mean = mean
        self.sd = sd
        self.median = median
        self.p25 = p25
        self.p75 = p75
        self.min = min
        self.max = max
    }

    /// The empty window: nothing was measured, so every number is `nil`.
    public static let empty = GooseBaselineStats(count: 0, mean: nil, sd: nil, median: nil, p25: nil, p75: nil,
                                                 min: nil, max: nil)

    public static func over(_ values: [Double?]) -> GooseBaselineStats {
        let admitted = Baselines.admitSequentialSamples(values, minimumCount: 1)
        guard admitted.missingReason == nil else { return .empty }
        let finite = admitted.values.sorted()
        let mean = finite.reduce(0, +) / Double(finite.count)
        let sd: Double? = finite.count >= 2
            ? (finite.reduce(0) { $0 + ($1 - mean) * ($1 - mean) } / Double(finite.count - 1)).squareRoot()
            : nil
        return GooseBaselineStats(count: finite.count, mean: mean, sd: sd, median: quantile(finite, 0.5),
                                  p25: quantile(finite, 0.25), p75: quantile(finite, 0.75),
                                  min: finite.first, max: finite.last)
    }

    /// Linear-interpolated quantile of a sorted, non-empty array (the `R-7` definition NumPy and Kotlin both default to).
    package static func quantile(_ sorted: [Double], _ q: Double) -> Double? {
        guard !sorted.isEmpty else { return nil }
        if sorted.count == 1 { return sorted[0] }
        let position = Swift.min(Swift.max(q, 0), 1) * Double(sorted.count - 1)
        let lower = Int(position.rounded(.down))
        let upper = Swift.min(lower + 1, sorted.count - 1)
        return sorted[lower] + (sorted[upper] - sorted[lower]) * (position - Double(lower))
    }

    /// The honest band a screen draws around the baseline: `nil` until there is a spread to draw.
    public func band(sigma: Double) -> (low: Double, high: Double)? {
        guard let mean, let sd, sd.isFinite else { return nil }
        return (mean - sigma * sd, mean + sigma * sd)
    }

    /// The nights a usual range rests on: the last 28 with a reading, and never fewer than 4.
    public static let usualRangeNights = 28, usualRangeMinimum = 4

    /// The wearer's usual range for the night of `day`: the average of the last 28 nights with a reading before it,
    /// give or take 1.5 standard deviations (population σ). σ is at least 3 % of the average, so that a measurement that
    /// barely moves does not flag every night. The night itself is not in it, and neither are the nights of rest and
    /// sick days in `leavingOut`. Below 4 nights there is no range, only how many there are.
    ///
    /// The one rule for "usual" of every page. Blood oxygen has none: it is compared with `bloodOxygenRange`.
    public static func usualRange(_ nights: [(day: String, value: Double?)], before day: String,
                                  leavingOut: Set<String> = []) -> UsualRange {
        let admitted: [Double]
        if Baselines.parseStrictCivilDay(day) != nil,
           nights.allSatisfy({ Baselines.parseStrictCivilDay($0.day) != nil }) {
            let folded = Baselines.admitDatedSamples(
                nights, through: day, leavingOut: leavingOut, minimumCount: usualRangeMinimum
            )
            admitted = Array(folded.samples.map(\.value).suffix(usualRangeNights))
        } else {
            admitted = Array(nights.filter { $0.day < day && !leavingOut.contains($0.day) }
                .sorted { $0.day < $1.day }
                .compactMap { $0.value }.filter(\.isFinite).suffix(usualRangeNights))
        }
        guard admitted.count >= usualRangeMinimum else {
            return .tooFew(nights: admitted.count, needed: usualRangeMinimum)
        }
        let mean = admitted.reduce(0, +) / Double(admitted.count)
        let variance = admitted.reduce(0) { $0 + ($1 - mean) * ($1 - mean) } / Double(admitted.count)
        let spread = BaselineComparisonSnapshot.defaultSigma * Swift.max(variance.squareRoot(), abs(mean) * 0.03)
        return .range(low: mean - spread, high: mean + spread, nights: admitted.count)
    }

    /// Blood oxygen, in percent: the same for everyone, and never called the wearer's own.
    public static let bloodOxygenRange: ClosedRange<Double> = 95...100

    /// `usualRange` for a caller that has no days: `values` are the nights before, oldest first, already without rest and
    /// sick days. It goes when the Health Monitor asks `UsualRange.read`.
    package static func monitorBand(_ values: [Double], minimumCount: Int = usualRangeMinimum, sigma: Double = 1.5)
        -> (lo: Double, hi: Double)? {
        let nights = values.enumerated().map { (day: String(format: "%09d", $0.offset), value: Optional($0.element)) }
        guard case let .range(low, high, count) = usualRange(nights, before: "~"), count >= minimumCount else { return nil }
        let middle = (low + high) / 2, half = (high - low) / 2 * sigma / BaselineComparisonSnapshot.defaultSigma
        return (middle - half, middle + half)
    }

    /// The Trends canvas's personal band: the interquartile range once four days are scored, falling back to
    /// `mean ± 1 σ` (population σ) below that. The canvas used to compute both here.
    public static func personalBand(_ values: [Double]) -> (low: Double, high: Double) {
        let admitted = Baselines.admitSequentialSamples(values.map(Optional.init), minimumCount: 1)
        guard admitted.missingReason == nil else { return (0, 0) }
        let finite = admitted.values
        if finite.count >= 4 {
            let sorted = finite.sorted()
            return (quantile(sorted, 0.25) ?? 0, quantile(sorted, 0.75) ?? 0)
        }
        let mean = finite.reduce(0, +) / Double(finite.count)
        let sd = (finite.reduce(0) { $0 + ($1 - mean) * ($1 - mean) } / Double(finite.count)).squareRoot()
        return (mean - sd, mean + sd)
    }

    /// The mean of the last `count` scored values before the newest one, which is what "vs 7d" on a Today tile and
    /// the HRV delta gauge both read. `nil` below `minimumCount` scored values, which is what a mean over `count` days needs
    /// (`MeanStretch`): there is no baseline to compare to.
    public static func trailingMean(_ values: [Double?], count: Int = 7,
                                    minimumCount: Int? = nil,
                                    excludingNewest: Bool = true) -> Double? {
        var scored = values.compactMap { $0 }.filter(\.isFinite)
        if excludingNewest, !scored.isEmpty { scored.removeLast() }
        let window = scored.suffix(count)
        guard window.count >= minimumCount ?? MeanStretch(days: count).daysNeeded else { return nil }
        return window.reduce(0, +) / Double(window.count)
    }

    /// The quartiles a ribbon draws at one bin: `nil` below `minimumCount` values, where a spread is not a spread.
    public static func quartiles(_ values: [Double], minimumCount: Int = 2)
        -> (p25: Double, median: Double, p75: Double)? {
        let sorted = values.filter(\.isFinite).sorted()
        guard sorted.count >= Swift.max(minimumCount, 1), let p25 = quantile(sorted, 0.25), let median = quantile(sorted, 0.5),
              let p75 = quantile(sorted, 0.75) else { return nil }
        return (p25, median, p75)
    }

    /// The mean of the finite values, or `nil` when there is none.
    public static func mean(_ values: [Double]) -> Double? {
        let admitted = Baselines.admitSequentialSamples(values.map(Optional.init), minimumCount: 1)
        guard admitted.missingReason == nil else { return nil }
        return admitted.values.reduce(0, +) / Double(admitted.values.count)
    }

    /// The lower median of a set, the one the Phase Lock nadir comparison uses (`sorted[n / 2]`).
    public static func lowerMedian(_ values: [Double]) -> Double? {
        let admitted = Baselines.admitSequentialSamples(values.map(Optional.init), minimumCount: 1)
        guard admitted.missingReason == nil else { return nil }
        let sorted = admitted.values.sorted()
        return sorted[sorted.count / 2]
    }
}

/// The wearer's usual range of one measurement for one night, or how far it is from having one.
public enum UsualRange: Equatable, Sendable {
    case range(low: Double, high: Double, nights: Int)
    case tooFew(nights: Int, needed: Int)

    /// A lower bound for stored readings only. Ask for exclusions from the first actual reading.
    static let historyStart = "0001-01-01"

    /// The usual range of `metric` for the night of `day`, from every night the store has before it. Rest and sick days
    /// are the ones Recovery leaves out of its baseline too. Throws when the nights could not be read.
    public static func read(_ metric: CoreRead.Metric, before day: String, reader: StoreReader) async throws -> UsualRange {
        let points = try await CoreRead.seriesChecked(metric, from: historyStart, to: day, reader: reader)
        guard let first = points.first?.day else { return .tooFew(nights: 0, needed: GooseBaselineStats.usualRangeMinimum) }
        let leftOut = try await CoreRead.daysLeftOut(from: first, to: day, reader: reader)
        return GooseBaselineStats.usualRange(metric.comparable(points), before: day, leavingOut: leftOut)
    }
}

/// What a snapshot that sets days or nights against each other is built from.
public protocol ComparesNights: Sendable {
    /// The rest and sick days, on no side of a comparison (`CoreRead.daysLeftOut`). Filled by `askDaysLeftOut`. Sample data has
    /// none and nobody to ask.
    var daysLeftOut: [String] { get set }
    /// Those days could not be read, so nothing can be compared.
    var daysLeftOutUnread: Bool { get set }
    /// The first and the last day here, which is the stretch to ask about.
    var stretch: (from: String, to: String) { get }
}

extension ComparesNights {
    /// The rest and sick days for a comparison that takes them as `leavingOut`: nil when they could not be read.
    public var leavingOut: Set<String>? { daysLeftOutUnread ? nil : Set(daysLeftOut) }

    /// Takes the answer of `CoreRead.daysLeftOut` for the days here, nil when it could not be read.
    mutating func leaveOut(_ days: Set<String>?) {
        daysLeftOut = (days ?? []).sorted()
        daysLeftOutUnread = days == nil
    }

    /// Asks for the rest and sick days of these days. An app that builds the snapshot in its own process calls this before it
    /// builds; the doors of Android do it by themselves.
    public mutating func askDaysLeftOut(reader: StoreReader) async {
        let (from, to) = stretch
        leaveOut(try? await CoreRead.daysLeftOut(from: from, to: to, reader: reader))
    }

    /// The same for a door that cannot wait.
    public mutating func askDaysLeftOutNow(reader: StoreReader) {
        let (from, to) = stretch
        leaveOut(try? CoreRead.daysLeftOutNow(from: from, to: to, reader: reader))
    }
}

/// One metric against the wearer's own baseline. Every number here is `nil` until the baseline is calibrated: a
/// z-score computed from two nights is a fabrication, so the engine abstains and the screen prints `—`.
public struct BaselineComparisonSnapshot: Codable, Equatable, Sendable, ExplicitNullEncoding {
    public var key: String
    public var latest: Double?
    public var baseline: GooseBaselineStats
    public var deltaFromBaseline: Double?
    public var zScore: Double?
    public var bandLow: Double?
    public var bandHigh: Double?
    public var isCalibrated: Bool

    /// `sigma` is the band the Health Monitor draws (`±1.5 σ`, the figure the iOS screen used to carry inline).
    public static let defaultSigma = 1.5

    public init(key: String, latest: Double?, baseline: GooseBaselineStats, calibration: CalibrationSnapshot,
                sigma: Double = defaultSigma) {
        self.key = key
        self.baseline = baseline
        // The wearer can be calibrated while one lane is not: a strap that never reported SpO₂ has no SpO₂ baseline,
        // however many nights of HRV it has. A lane needs its own seed nights before it compares anything.
        let usable = calibration.isCalibrated && baseline.count >= calibration.requiredNights
        isCalibrated = usable
        self.latest = usable ? latest.flatMap { $0.isFinite ? $0 : nil } : nil
        let band = usable ? baseline.band(sigma: sigma) : nil
        bandLow = band?.low
        bandHigh = band?.high
        guard usable, let latest, latest.isFinite, let mean = baseline.mean else {
            deltaFromBaseline = nil
            zScore = nil
            return
        }
        deltaFromBaseline = latest - mean
        if let sd = baseline.sd, sd > 0 { zScore = (latest - mean) / sd } else { zScore = nil }
    }

    /// Every Trends lane against its own 90-day baseline, in canvas order. Rest and sick days are in no baseline, and when
    /// those could not be read there is none.
    public static func lanes(of trends: TrendsSnapshot, days: Int, calibration: CalibrationSnapshot)
        -> [BaselineComparisonSnapshot] {
        trends.lanes(days: days).map { lane in
            func finite(_ values: [Float]) -> [Double?] { values.map { $0.isFinite ? Double($0) : nil } }
            let all = lane.values.values
            return BaselineComparisonSnapshot(key: lane.lane.rawValue, latest: finite(all).compactMap { $0 }.last,
                                              baseline: .over(finite(trends.compared(all, from: lane.startDayIso))), calibration: calibration)
        }
    }
}

/// Physiology aligned to the biological nights a compound was taken: `Night -k … 0 … +k` under the `04:00` rule, so a
/// `02:15` dose aligns to the night that opened at `04:00` the previous morning.
///
/// Below `requiredEvents` the engine abstains: `nights` is empty, every delta is `null`, and `isAbstained` says why.
/// It never draws a ribbon through a single night.
public struct AlignedNightsSnapshot: Codable, Equatable, Sendable, ExplicitNullEncoding {
    /// How many dose nights the engine needs before it will report an alignment at all.
    public static let requiredEvents = MeanStretch.doseNights.daysNeeded
    /// Nights either side of the dose night.
    public static let radius = 2

    public struct Night: Codable, Equatable, Sendable, ExplicitNullEncoding {
        /// `-2 … 0 … +2`, where `0` is the night of the dose.
        public var offset: Int
        /// Dose nights with any reading at this offset. No mean rests on this number: each has its own below.
        public var scoredEvents: Int
        /// Each `nil` with fewer nights than it needs (`MeanStretch.nightAroundDoses`).
        public var hrvMs: Double?
        public var restingHrBpm: Double?
        public var sleepMinutes: Double?
        public var recoveryPct: Double?
        /// The dose nights that each mean rests on, for the page to print beside it (TRENDS-026).
        public var hrvNights: Int
        public var restingHrNights: Int
        public var sleepNights: Int
        public var recoveryNights: Int

        /// `rows` are the nights at `offset` from each dose night, those of them that are known.
        init(offset: Int, rows: [TrendsInputs.Day]) {
            func readings(_ value: (TrendsInputs.Day) -> Double?) -> [Double] { rows.compactMap(value).filter(\.isFinite) }
            let hrv = readings(\.hrvMs), restingHr = readings(\.restingHrBpm)
            let sleep = readings(\.sleepMinutes), recovery = readings(\.recoveryPct)
            self.offset = offset
            scoredEvents = rows.filter { $0.hrvMs != nil || $0.restingHrBpm != nil || $0.sleepMinutes != nil }.count
            hrvMs = MeanStretch.nightAroundDoses.mean(hrv)
            restingHrBpm = MeanStretch.nightAroundDoses.mean(restingHr)
            sleepMinutes = MeanStretch.nightAroundDoses.mean(sleep)
            recoveryPct = MeanStretch.nightAroundDoses.mean(recovery)
            hrvNights = hrv.count
            restingHrNights = restingHr.count
            sleepNights = sleep.count
            recoveryNights = recovery.count
        }
    }

    public var compoundId: String
    /// `n = …`, the number of biological nights the compound was logged on inside the window, without rest and sick days.
    public var eventCount: Int
    public var requiredEvents: Int
    public var isAbstained: Bool
    public var nights: [Night]
    /// Night 0, the first night after the dose, against the mean of the nights before it; `null` while abstaining or where either side was unmeasured.
    public var hrvDeltaMs: Double?
    public var rhrDeltaBpm: Double?
    public var sleepDeltaMinutes: Double?
    /// How many of the nights within `radius` of a dose night are rest or sick days (`CoreRead.daysLeftOut`), so that they are in
    /// no mean and make no dose night. nil when those days could not be read: it abstains then, however many doses there are.
    public var leftOut: Int?

    public init(compoundId: String, eventCount: Int, nights: [Night], hrvDeltaMs: Double?, rhrDeltaBpm: Double?,
                sleepDeltaMinutes: Double?, leftOut: Int? = 0) {
        self.compoundId = compoundId
        self.eventCount = eventCount
        requiredEvents = Self.requiredEvents
        isAbstained = eventCount < Self.requiredEvents
        self.nights = isAbstained ? [] : nights
        self.hrvDeltaMs = isAbstained ? nil : hrvDeltaMs
        self.rhrDeltaBpm = isAbstained ? nil : rhrDeltaBpm
        self.sleepDeltaMinutes = isAbstained ? nil : sleepDeltaMinutes
        self.leftOut = leftOut
    }

    /// The abstaining alignment: the compound is in the wearer's history but there are not enough dose nights yet, or nobody
    /// can say which of them count (`leftOut` is nil).
    public static func abstained(compoundId: String, eventCount: Int, leftOut: Int? = 0) -> AlignedNightsSnapshot {
        var none = AlignedNightsSnapshot(compoundId: compoundId, eventCount: eventCount, nights: [], hrvDeltaMs: nil,
                                         rhrDeltaBpm: nil, sleepDeltaMinutes: nil, leftOut: leftOut)
        none.isAbstained = true
        return none
    }

    /// Aligns `days` to the nights that answer the `doses` of `compoundId` (`DoseDueSlots.nightDay`): night 0 is the first
    /// sleep that ended after the dose. Any compound id from the wearer's own history is accepted; there is no whitelist.
    ///
    /// `leavingOut` are the rest and sick days (`CoreRead.daysLeftOut`): no night of theirs is in here, and a dose whose night is
    /// one of them does not count. nil when they could not be read, and then it abstains however many doses there are.
    public static func build(compoundId: String, doses: [GooseDoseRecord], days: [TrendsInputs.Day], zone: PkZone,
                             leavingOut: Set<String>? = []) -> AlignedNightsSnapshot {
        let resolved = DoseDueSlots.canonicalCompoundId(compoundId)
        var eventNights = Set(doses.filter { DoseDueSlots.canonicalCompoundId($0.compoundId) == resolved }
            .map { DoseDueSlots.nightDay(afterDoseOn: $0.logicalDay(or: zone)).epochDay })
        guard let leavingOut else { return abstained(compoundId: resolved, eventCount: eventNights.count, leftOut: nil) }
        let out = Set(leavingOut.compactMap { PkLocalDate(iso: $0)?.epochDay })
        let leftOut = out.filter { day in (-radius...radius).contains { eventNights.contains(day - Int64($0)) } }.count
        eventNights.subtract(out)
        guard !eventNights.isEmpty else { return abstained(compoundId: resolved, eventCount: 0, leftOut: leftOut) }
        // Admit eligible non-excluded days through `Baselines.foldHistory` before building night alignment offsets.
        let latestDayEpoch = days.compactMap { PkLocalDate(iso: $0.dayIso)?.epochDay }.max() ?? 0
        let throughIso = PkLocalDate(epochDay: latestDayEpoch + 1).description
        let presenceEntries = days.map { (day: $0.dayIso, value: Optional(1.0)) }
        let admittedDays = Set(
            Baselines.admitDatedSamples(
                presenceEntries, through: throughIso, leavingOut: leavingOut, minimumCount: 1
            ).fold.included
        )
        // A night that is still arriving is in no mean.
        let byDay = Dictionary(uniqueKeysWithValues: days.filter { admittedDays.contains($0.dayIso) }.compactMap { day in
            PkLocalDate(iso: day.dayIso).map { ($0.epochDay, day.finished) }
        })
        guard eventNights.count >= requiredEvents else {
            return abstained(compoundId: resolved, eventCount: eventNights.count, leftOut: leftOut)
        }
        let nights = (-radius...radius).map { offset -> Night in
            Night(offset: offset, rows: eventNights.sorted().compactMap { byDay[$0 + Int64(offset)] })
        }
        let zeroNight = nights.first { $0.offset == 0 }
        let before = nights.filter { $0.offset < 0 }
        func delta(_ value: KeyPath<Night, Double?>) -> Double? {
            guard let now = zeroNight?[keyPath: value],
                  let prior = GooseBaselineStats.over(before.map { $0[keyPath: value] }).mean else { return nil }
            return now - prior
        }
        return AlignedNightsSnapshot(compoundId: resolved, eventCount: eventNights.count, nights: nights,
                                     hrvDeltaMs: delta(\.hrvMs), rhrDeltaBpm: delta(\.restingHrBpm),
                                     sleepDeltaMinutes: delta(\.sleepMinutes), leftOut: leftOut)
    }
}

/// The nights of a window split by whether a dose came before them, for Matched Nights.
public struct DoseNightSplit: Codable, Sendable, Hashable {
    /// Nights that answer a dose, as indexes into the window.
    public let exposed: [Int]
    /// Nights with no dose before them and none before the night before, so what is left of a dose does not count as none.
    public let unexposed: [Int]
    /// The nights of rest and sick days, in neither list. nil when those could not be read: then both lists are empty.
    public let leftOut: [Int]?

    /// Splits the `days` nights that start on `startDayIso`. A dose of unknown amount is a dose. Nil for a bad day. `leavingOut`
    /// are the rest and sick days (`CoreRead.daysLeftOut`), nil when they could not be read. A dose before one of them still
    /// reaches into the night after it.
    public static func build(compoundId: String, doses: [GooseDoseRecord], startDayIso: String, days: Int, zone: PkZone,
                             leavingOut: Set<String>? = []) -> DoseNightSplit? {
        guard let start = PkLocalDate(iso: startDayIso), days >= 0 else { return nil }
        guard let leavingOut else { return DoseNightSplit(exposed: [], unexposed: [], leftOut: nil) }
        let out = Set(leavingOut.compactMap { iso in PkLocalDate(iso: iso).map { Int($0.epochDay - start.epochDay) } })
        let nights = (0..<days).filter { !out.contains($0) }
        let resolved = DoseDueSlots.canonicalCompoundId(compoundId)
        let answered = Set(doses.filter { DoseDueSlots.canonicalCompoundId($0.compoundId) == resolved }
            .map { Int(DoseDueSlots.nightDay(afterDoseOn: $0.logicalDay(or: zone)).epochDay - start.epochDay) })
        return DoseNightSplit(exposed: nights.filter(answered.contains),
                              unexposed: nights.filter { !answered.contains($0) && !answered.contains($0 - 1) },
                              leftOut: (0..<days).filter(out.contains))
    }
}

public extension GooseCalibrationStatus {
    /// Whether a night can seed a baseline: HRV, resting HR and sleep all measured. The same rule the live read uses
    /// (`GooseLiveInputs.validNight`), so a fixture can never claim a calibration count the product would not reach.
    static func isValidNight(_ day: TrendsInputs.Day) -> Bool {
        (day.hrvMs ?? 0) > 0 && (day.restingHrBpm ?? 0) > 0 && (day.sleepMinutes ?? 0) > 0
    }

    /// The calibration state `days` really produce through `endDayIso`, counting valid nights and the gap since the
    /// last one. Nothing here is typed in by hand (Gate 1 P1-1).
    static func seeded(from days: [TrendsInputs.Day], through endDayIso: String) -> GooseCalibrationStatus {
        guard let end = PkLocalDate(iso: endDayIso) else { return GooseCalibrationStatus(validNights: 0) }
        var count = 0
        var last: Int64?
        for day in days.sorted(by: { $0.dayIso < $1.dayIso }) {
            guard let date = PkLocalDate(iso: day.dayIso), date <= end else { continue }
            if isValidNight(day.finished) {
                count += 1
                last = date.epochDay
            }
        }
        return GooseCalibrationStatus(validNights: count, nightsSinceUpdate: Int(end.epochDay - (last ?? end.epochDay)))
    }
}
