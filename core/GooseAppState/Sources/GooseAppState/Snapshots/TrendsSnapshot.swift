import Foundation
import GooseBiohack
import enum StrandAnalytics.MeanStretch
import enum StrandAnalytics.VitalBands
import enum StrandCore.CoreRead

public struct TrendsInputs: Codable, Sendable, Hashable, ComparesNights {
    public struct Day: Codable, Sendable, Hashable {
        public var dayIso: String
        public var hrvMs: Double?
        public var restingHrBpm: Double?
        public var sleepMinutes: Double?
        public var recoveryPct: Double?
        public var dayStrain: Double?
        public var spo2Pct: Double?
        /// What only Android's Trends list shows (`GooseTrendMeasure`).
        public var sleepEfficiencyPct: Double?
        public var deepMinutes: Double?
        public var remMinutes: Double?
        public var skinTempC: Double?
        public var respRateBpm: Double?
        /// Strain is what the day has so far, because the day is not over. Set by `mark`.
        public var strainIsOpen = false
        /// The night is still arriving, so nothing measured in it is final. Set by `mark`.
        public var nightIsOpen = false
        /// Where the two scores come from, for the word beside them. nil without a score, or when it is not known.
        public var recoverySource: CoreRead.ScoreSource?
        public var strainSource: CoreRead.ScoreSource?
        public init(dayIso: String, hrvMs: Double? = nil, restingHrBpm: Double? = nil, sleepMinutes: Double? = nil,
                    recoveryPct: Double? = nil, dayStrain: Double? = nil, spo2Pct: Double? = nil,
                    recoverySource: CoreRead.ScoreSource? = nil, strainSource: CoreRead.ScoreSource? = nil) {
            self.dayIso = dayIso
            self.hrvMs = hrvMs
            self.restingHrBpm = restingHrBpm
            self.sleepMinutes = sleepMinutes
            self.recoveryPct = recoveryPct
            self.dayStrain = dayStrain
            self.spo2Pct = spo2Pct
            self.recoverySource = recoverySource
            self.strainSource = strainSource
        }

        /// A day written before it could be open decodes as one that is over.
        public init(from decoder: Decoder) throws {
            let c = try decoder.container(keyedBy: CodingKeys.self)
            self.init(dayIso: try c.decode(String.self, forKey: .dayIso),
                      hrvMs: try c.decodeIfPresent(Double.self, forKey: .hrvMs),
                      restingHrBpm: try c.decodeIfPresent(Double.self, forKey: .restingHrBpm),
                      sleepMinutes: try c.decodeIfPresent(Double.self, forKey: .sleepMinutes),
                      recoveryPct: try c.decodeIfPresent(Double.self, forKey: .recoveryPct),
                      dayStrain: try c.decodeIfPresent(Double.self, forKey: .dayStrain),
                      spo2Pct: try c.decodeIfPresent(Double.self, forKey: .spo2Pct),
                      recoverySource: try c.decodeIfPresent(CoreRead.ScoreSource.self, forKey: .recoverySource),
                      strainSource: try c.decodeIfPresent(CoreRead.ScoreSource.self, forKey: .strainSource))
            sleepEfficiencyPct = try c.decodeIfPresent(Double.self, forKey: .sleepEfficiencyPct)
            deepMinutes = try c.decodeIfPresent(Double.self, forKey: .deepMinutes)
            remMinutes = try c.decodeIfPresent(Double.self, forKey: .remMinutes)
            skinTempC = try c.decodeIfPresent(Double.self, forKey: .skinTempC)
            respRateBpm = try c.decodeIfPresent(Double.self, forKey: .respRateBpm)
            strainIsOpen = try c.decodeIfPresent(Bool.self, forKey: .strainIsOpen) ?? false
            nightIsOpen = try c.decodeIfPresent(Bool.self, forKey: .nightIsOpen) ?? false
        }

        /// Marks what is not over yet, as `CoreRead.series` marks its points. A night that is still arriving has no
        /// Recovery (SHARED-043). An open value is drawn as unfinished and is in no average (TRENDS-009).
        public mutating func mark(_ open: CoreRead.OpenDays) {
            strainIsOpen = dayIso == open.strainDay
            nightIsOpen = dayIso == open.nightDay
            if nightIsOpen { recoveryPct = nil; recoverySource = nil }
        }

        /// The day with its open values left out: what an average or a comparison may use.
        public var finished: Day {
            var day = self
            if strainIsOpen { day.dayStrain = nil }
            if nightIsOpen {
                day.hrvMs = nil; day.restingHrBpm = nil; day.sleepMinutes = nil; day.recoveryPct = nil; day.spo2Pct = nil
                day.sleepEfficiencyPct = nil; day.deepMinutes = nil; day.remMinutes = nil; day.skinTempC = nil; day.respRateBpm = nil
            }
            return day
        }

        /// Whether the value a lane draws for this day is unfinished.
        public func isOpen(_ metric: GooseTrendMetric) -> Bool { metric == .strain ? strainIsOpen : nightIsOpen }
    }

    public var zone: GooseZoneRecord
    public var endDayIso: String
    public var days: [Day]
    public var doses: [GooseDoseRecord]
    public var mealEpochsSec: [Int64]
    /// Compounds to overlay; nil picks every compound that has a curve, most doses first.
    public var overlayCompoundIds: [String]?
    public var customCompounds: [PkCompoundSpec]
    public var compoundOverrides: [GooseCompoundOverrideRecord]
    public var biomarkerDeltas: [BiomarkerIntervalSummary]
    public var similarDayMatches: [SimilarDayMatchSummary]
    public var programPhaseBandsByCompound: [String: [ProgramPhaseBand]]
    /// The store's place of each compound, as in `TodayInputs.compoundPlaces`.
    public var compoundPlaces: [String: Int]?
    /// See `ComparesNights`: they are in no average here either.
    public var daysLeftOut: [String] = []
    public var daysLeftOutUnread = false

    public init(zone: GooseZoneRecord, endDayIso: String, days: [Day], doses: [GooseDoseRecord] = [], mealEpochsSec: [Int64] = [],
                overlayCompoundIds: [String]? = nil, customCompounds: [PkCompoundSpec] = [],
                compoundOverrides: [GooseCompoundOverrideRecord] = [], biomarkerDeltas: [BiomarkerIntervalSummary] = [],
                similarDayMatches: [SimilarDayMatchSummary] = [], programPhaseBandsByCompound: [String: [ProgramPhaseBand]] = [:],
                compoundPlaces: [String: Int]? = nil) {
        self.zone = zone
        self.endDayIso = endDayIso
        self.days = days
        self.doses = doses
        self.mealEpochsSec = mealEpochsSec
        self.overlayCompoundIds = overlayCompoundIds
        self.customCompounds = customCompounds
        self.compoundOverrides = compoundOverrides
        self.biomarkerDeltas = biomarkerDeltas
        self.similarDayMatches = similarDayMatches
        self.programPhaseBandsByCompound = programPhaseBandsByCompound
        self.compoundPlaces = compoundPlaces
    }

    private enum CodingKeys: String, CodingKey {
        case zone, endDayIso, days, doses, mealEpochsSec, overlayCompoundIds,
             customCompounds, compoundOverrides, biomarkerDeltas, similarDayMatches, programPhaseBandsByCompound, compoundPlaces,
             daysLeftOut, daysLeftOutUnread
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        zone = try c.decode(GooseZoneRecord.self, forKey: .zone)
        endDayIso = try c.decode(String.self, forKey: .endDayIso)
        days = try c.decode([Day].self, forKey: .days)
        doses = try c.decodeIfPresent([GooseDoseRecord].self, forKey: .doses) ?? []
        mealEpochsSec = try c.decodeIfPresent([Int64].self, forKey: .mealEpochsSec) ?? []
        overlayCompoundIds = try c.decodeIfPresent([String].self, forKey: .overlayCompoundIds)
        customCompounds = try c.decodeIfPresent([PkCompoundSpec].self, forKey: .customCompounds) ?? []
        compoundOverrides = try c.decodeIfPresent([GooseCompoundOverrideRecord].self, forKey: .compoundOverrides) ?? []
        biomarkerDeltas = try c.decodeIfPresent([BiomarkerIntervalSummary].self, forKey: .biomarkerDeltas) ?? []
        similarDayMatches = try c.decodeIfPresent([SimilarDayMatchSummary].self, forKey: .similarDayMatches) ?? []
        programPhaseBandsByCompound = try c.decodeIfPresent([String: [ProgramPhaseBand]].self, forKey: .programPhaseBandsByCompound) ?? [:]
        compoundPlaces = try c.decodeIfPresent([String: Int].self, forKey: .compoundPlaces)
        daysLeftOut = try c.decodeIfPresent([String].self, forKey: .daysLeftOut) ?? []
        daysLeftOutUnread = try c.decodeIfPresent(Bool.self, forKey: .daysLeftOutUnread) ?? false
    }

    public var stretch: (from: String, to: String) { (min(days.map(\.dayIso).min() ?? endDayIso, endDayIso), endDayIso) }
}

public enum GooseTrendMetric: String, Codable, Sendable, CaseIterable {
    case hrv = "HRV", restingHr = "RESTING_HR", sleep = "SLEEP", recovery = "RECOVERY", strain = "STRAIN"

    func value(_ day: TrendsInputs.Day) -> Double? {
        switch self {
        case .hrv: finiteOrNil(day.hrvMs)
        case .restingHr: finiteOrNil(day.restingHrBpm)
        case .sleep: finiteOrNil(day.sleepMinutes)
        case .recovery: finiteOrNil(day.recoveryPct)
        case .strain: finiteOrNil(day.dayStrain)
        }
    }
}

/// The five lanes of the Trends canvas, top to bottom. Four share a series with a `GooseTrendMetric`; SpO₂ has no
/// metric case, so a payload without it decodes as before and every switch over `GooseTrendMetric` stays exhaustive.
public enum GooseTrendLane: String, Codable, Sendable, CaseIterable {
    case recovery = "RECOVERY", sleep = "SLEEP", hrv = "HRV", restingHr = "RESTING_HR", spo2 = "SPO2"

    /// The metric whose series this lane draws; nil for SpO₂, which `TrendsSnapshot` carries on its own.
    public var metric: GooseTrendMetric? {
        switch self {
        case .recovery: .recovery
        case .sleep: .sleep
        case .hrv: .hrv
        case .restingHr: .restingHr
        case .spo2: nil
        }
    }

    /// Recovery and Sleep are drawn in signal colour; HRV, resting HR and SpO₂ are monochrome numerals.
    public var isMonochrome: Bool { self == .hrv || self == .restingHr || self == .spo2 }
}

/// The measurements that a Trends list shows and the canvas does not. Only Android's has them. Each is one stored value a night.
///
/// Sleep debt, sleep consistency and daytime stress are not here. The list works them out when it is asked for, and no day of
/// them is stored: the store's `stress` and `sleep_consistency` are other figures. A day of the first two also rests on the
/// nights before it, so two weeks of them would share nights.
public enum GooseTrendMeasure: String, Codable, Sendable, CaseIterable {
    case sleepEfficiency = "SLEEP_EFFICIENCY", deepSleep = "DEEP_SLEEP", remSleep = "REM_SLEEP", skinTemp = "SKIN_TEMP"
    case respRate = "RESP_RATE"

    func value(_ day: TrendsInputs.Day) -> Double? {
        switch self {
        case .sleepEfficiency: finiteOrNil(day.sleepEfficiencyPct)
        case .deepSleep: finiteOrNil(day.deepMinutes)
        case .remSleep: finiteOrNil(day.remMinutes)
        case .skinTemp: finiteOrNil(day.skinTempC)
        case .respRate: finiteOrNil(day.respRateBpm)
        }
    }
}

/// Trends as data: 21- and 90-day daily series with a trailing 7-day mean, a last-7 vs prior-7 summary per metric, and the
/// PK biometric overlay per compound. Missing days are NaN in the sample arrays (bit-exact through `Float32Base64`).
/// `values` holds an unfinished day too, for the chart to draw as such (`TrendsInputs.Day.isOpen`), and the rest and sick
/// days. The means, the summaries, their counts and the overlays do not. A week has a mean from four days on
/// (`MeanStretch.week`), on the line as in the summary, and without both weeks there is no change. When the rest and sick days could not be read
/// (`daysLeftOut` is nil), those have no number.
public struct TrendsSnapshot: Codable, Sendable, Hashable {
    public static let windows = [21, 90]

    /// One lane of the five-lane canvas over one window.
    public struct Lane: Codable, Sendable, Hashable {
        public var lane: GooseTrendLane
        public var days: Int
        public var startDayIso: String
        public var values: Float32Samples
        public var rolling7: Float32Samples

        public var scoredDays: Int { values.values.filter(\.isFinite).count }
        public var hasAnyData: Bool { scoredDays > 0 }
    }

    /// The last 7 days against the 7 before them. The two counts are the days each mean rests on.
    public struct LaneSummary: Codable, Sendable, Hashable, ExplicitNullEncoding {
        public var lane: GooseTrendLane
        public var last7Mean: Double?
        public var prior7Mean: Double?
        public var delta: Double?
        public var last7Count: Int
        public var prior7Count: Int = 0
    }

    public struct Series: Codable, Sendable, Hashable {
        public var metric: GooseTrendMetric
        public var days: Int
        public var startDayIso: String
        public var values: Float32Samples
        public var rolling7: Float32Samples
    }

    /// The last 7 days against the 7 before them. The two counts are the days each mean rests on.
    public struct Summary: Codable, Sendable, Hashable, ExplicitNullEncoding {
        public var metric: GooseTrendMetric
        public var last7Mean: Double?
        public var prior7Mean: Double?
        public var delta: Double?
        public var last7Count: Int
        public var prior7Count: Int = 0
    }

    /// One of `GooseTrendMeasure`, by the rule and with the fields of `Series` and `Summary`.
    public struct Measure: Codable, Sendable, Hashable, ExplicitNullEncoding {
        public struct Window: Codable, Sendable, Hashable {
            public var days: Int
            public var startDayIso: String
            public var values: Float32Samples
            public var rolling7: Float32Samples
        }

        public var metric: GooseTrendMeasure
        public var series: [Window]
        public var last7Mean: Double?
        public var prior7Mean: Double?
        public var delta: Double?
        public var last7Count: Int
        public var prior7Count: Int
    }

    public struct Overlay: Codable, Sendable, Hashable, ExplicitNullEncoding {
        public var compoundId: String
        public var slot: Int
        public var days: Int
        public var pkMeanCanonical: Float32Samples
        public var preStartBaselineRhrBpm: Double?
        public var recent14dMeanRhrBpm: Double?
        public var deltaRhrBpm: Double?
        public var preStartBaselineHrvMs: Double?
        public var recent14dMeanHrvMs: Double?
        public var deltaHrvMs: Double?
        public var pkPeakCanonical: Float32Samples?
        public var pkTroughCanonical: Float32Samples?
        /// Days of the window with a dose, by the 04:00 day: where the chart marks it. The night that answers a dose is the
        /// day after, so a comparison of nights reads `DoseNightSplit` and not this.
        public var doseDays: [Int]?
        public var programPhaseBands: [ProgramPhaseBand]?

        public init(compoundId: String, slot: Int, days: Int, pkMeanCanonical: Float32Samples,
                    preStartBaselineRhrBpm: Double? = nil, recent14dMeanRhrBpm: Double? = nil,
                    deltaRhrBpm: Double? = nil, preStartBaselineHrvMs: Double? = nil,
                    recent14dMeanHrvMs: Double? = nil, deltaHrvMs: Double? = nil,
                    pkPeakCanonical: Float32Samples? = nil, pkTroughCanonical: Float32Samples? = nil,
                    doseDays: [Int]? = nil, programPhaseBands: [ProgramPhaseBand]? = nil) {
            self.compoundId = compoundId
            self.slot = slot
            self.days = days
            self.pkMeanCanonical = pkMeanCanonical
            self.preStartBaselineRhrBpm = preStartBaselineRhrBpm
            self.recent14dMeanRhrBpm = recent14dMeanRhrBpm
            self.deltaRhrBpm = deltaRhrBpm
            self.preStartBaselineHrvMs = preStartBaselineHrvMs
            self.recent14dMeanHrvMs = recent14dMeanHrvMs
            self.deltaHrvMs = deltaHrvMs
            self.pkPeakCanonical = pkPeakCanonical
            self.pkTroughCanonical = pkTroughCanonical
            self.doseDays = doseDays
            self.programPhaseBands = programPhaseBands
        }
    }

    public var endDayIso: String
    public var series: [Series]
    public var summaries: [Summary]
    public var overlays: [Overlay]
    /// The SpO₂ lane, one per window; nil when no input day carries an SpO₂ value (and in a payload from before the lane).
    public var spo2Lanes: [Lane]?
    public var spo2Summary: LaneSummary?
    public var biomarkerDeltas: [BiomarkerIntervalSummary]
    public var similarDayMatches: [SimilarDayMatchSummary]
    /// The rest and sick days left out of every average and comparison here. nil when they could not be read: then there is
    /// none, and the page says "Not loaded" in its place.
    public var daysLeftOut: [String]?

    public init(endDayIso: String, series: [Series], summaries: [Summary], overlays: [Overlay],
                spo2Lanes: [Lane]?, spo2Summary: LaneSummary?,
                biomarkerDeltas: [BiomarkerIntervalSummary] = [],
                similarDayMatches: [SimilarDayMatchSummary] = [], daysLeftOut: [String]? = []) {
        self.endDayIso = endDayIso
        self.series = series
        self.summaries = summaries
        self.overlays = overlays
        self.spo2Lanes = spo2Lanes
        self.spo2Summary = spo2Summary
        self.biomarkerDeltas = biomarkerDeltas
        self.similarDayMatches = similarDayMatches
        self.daysLeftOut = daysLeftOut
    }

    private enum CodingKeys: String, CodingKey {
        case endDayIso, series, summaries, overlays, spo2Lanes, spo2Summary, biomarkerDeltas, similarDayMatches, daysLeftOut
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        endDayIso = try c.decode(String.self, forKey: .endDayIso)
        series = try c.decode([Series].self, forKey: .series)
        summaries = try c.decode([Summary].self, forKey: .summaries)
        overlays = try c.decode([Overlay].self, forKey: .overlays)
        spo2Lanes = try c.decodeIfPresent([Lane].self, forKey: .spo2Lanes)
        spo2Summary = try c.decodeIfPresent(LaneSummary.self, forKey: .spo2Summary)
        biomarkerDeltas = try c.decodeIfPresent([BiomarkerIntervalSummary].self, forKey: .biomarkerDeltas) ?? []
        similarDayMatches = try c.decodeIfPresent([SimilarDayMatchSummary].self, forKey: .similarDayMatches) ?? []
        // No key is a payload from before it was asked, `null` is one that could not be read.
        daysLeftOut = c.contains(.daysLeftOut) ? try c.decodeIfPresent([String].self, forKey: .daysLeftOut) : []
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(endDayIso, forKey: .endDayIso)
        try c.encode(series, forKey: .series)
        try c.encode(summaries, forKey: .summaries)
        try c.encode(overlays, forKey: .overlays)
        // Golden-contract rule 2: an unmeasured lane is an explicit `null` and an empty list is an explicit `[]`.
        // Dropping either key would make "SpO₂ was never worn" indistinguishable from "the field was renamed".
        try c.encode(spo2Lanes, forKey: .spo2Lanes)
        try c.encode(spo2Summary, forKey: .spo2Summary)
        try c.encode(biomarkerDeltas, forKey: .biomarkerDeltas)
        try c.encode(similarDayMatches, forKey: .similarDayMatches)
        try c.encode(daysLeftOut, forKey: .daysLeftOut)
    }

    /// The daily values that an average or a comparison may learn from, `values` starting on `startDayIso`: NaN on a rest or
    /// sick day, and on every day when those could not be read. For whatever sets a stretch of a series against another.
    public func compared(_ values: [Float], from startDayIso: String) -> [Float] {
        guard let daysLeftOut else { return values.map { _ in .nan } }
        guard !daysLeftOut.isEmpty, let start = PkLocalDate(iso: startDayIso) else { return values }
        let out = Set(daysLeftOut)
        return values.enumerated().map { out.contains(start.plusDays(Int64($0.offset)).description) ? .nan : $0.element }
    }

    /// Only lanes containing at least one scored finite day in `days`, auto-collapsing empty lanes like unmeasured SpO₂.
    func scoredLanes(days: Int) -> [Lane] {
        lanes(days: days).filter(\.hasAnyData)
    }

    /// The five lanes for one window, in canvas order. A lane with no data is all NaN, never absent.
    public func lanes(days: Int) -> [Lane] {
        GooseTrendLane.allCases.map { lane in
            if let metric = lane.metric {
                if let s = series.first(where: { $0.metric == metric && $0.days == days }) {
                    return Lane(lane: lane, days: s.days, startDayIso: s.startDayIso, values: s.values, rolling7: s.rolling7)
                }
            } else if let stored = spo2Lanes?.first(where: { $0.days == days }) {
                return stored
            }
            let empty = Float32Samples([Float](repeating: .nan, count: max(0, days)))
            let start = PkLocalDate(iso: endDayIso)?.plusDays(Int64(1 - days)).description ?? endDayIso
            return Lane(lane: lane, days: days, startDayIso: start, values: empty, rolling7: empty)
        }
    }

    /// The last-7 vs prior-7 summary of each lane, in canvas order.
    public var laneSummaries: [LaneSummary] {
        GooseTrendLane.allCases.map { lane in
            if let metric = lane.metric {
                if let s = summaries.first(where: { $0.metric == metric }) {
                    return LaneSummary(lane: lane, last7Mean: s.last7Mean, prior7Mean: s.prior7Mean, delta: s.delta,
                                       last7Count: s.last7Count, prior7Count: s.prior7Count)
                }
            } else if let spo2Summary {
                return spo2Summary
            }
            return LaneSummary(lane: lane, last7Mean: nil, prior7Mean: nil, delta: nil, last7Count: 0)
        }
    }

    /// A measured oxygen saturation is a percentage above zero; anything else is a missing day.
    static func spo2(_ day: TrendsInputs.Day) -> Double? {
        guard let v = finiteOrNil(day.spo2Pct), v > 0, v <= 100 else { return nil }
        return v
    }

    private struct Fold {
        var windows: [Measure.Window]
        var last7Mean: Double?
        var prior7Mean: Double?
        var last7Count: Int
        var prior7Count: Int
        var delta: Double? { last7Mean.flatMap { l in prior7Mean.map { l - $0 } } }
    }

    /// One daily value folded into both windows and the two-week summary; `day` takes a day offset from `end`. `counted` is
    /// what an average may use of a day, nil for a day that is in none.
    private static func fold(end: PkLocalDate, day: (Int64) -> TrendsInputs.Day?, counted: (TrendsInputs.Day) -> TrendsInputs.Day?,
                             value: (TrendsInputs.Day) -> Double?) -> Fold {
        func finished(_ offset: Int64) -> Double? { day(offset).flatMap(counted).flatMap(value) }
        let folded = windows.map { days -> Measure.Window in
            let values = (0..<days).map { day(Int64($0 - days + 1)).flatMap(value) }
            // From six days before the window, so that its first days have their whole week too.
            let averaged = (-6..<days).map { finished(Int64($0 - days + 1)) }
            let rolling = values.indices.map { i in MeanStretch.week.mean(averaged[i...i + 6].compactMap { $0 }) }
            return Measure.Window(days: days, startDayIso: end.plusDays(Int64(1 - days)).description,
                                  values: Float32Samples(values.map { Float($0 ?? .nan) }),
                                  rolling7: Float32Samples(rolling.map { Float($0 ?? .nan) }))
        }
        let last = (0..<7).compactMap { finished(-Int64($0)) }
        let prior = (7..<14).compactMap { finished(-Int64($0)) }
        return Fold(windows: folded, last7Mean: MeanStretch.week.mean(last), prior7Mean: MeanStretch.week.mean(prior), last7Count: last.count,
                    prior7Count: prior.count)
    }

    /// The days of an input, as an average sees them.
    private struct Days {
        let end: PkLocalDate
        private let byDay: [Int64: TrendsInputs.Day]
        private let leftOut: Set<String>?

        init(_ input: TrendsInputs) throws {
            guard let end = PkLocalDate(iso: input.endDayIso) else { throw GooseSnapshotError.invalid("endDayIso") }
            self.end = end
            byDay = Dictionary(input.days.compactMap { day in PkLocalDate(iso: day.dayIso).map { ($0.epochDay, day) } },
                               uniquingKeysWith: { _, later in later })
            leftOut = input.leavingOut
        }

        /// What an average or a comparison may use of a day: not an open value, and nothing of a rest or sick day.
        func counted(_ day: TrendsInputs.Day) -> TrendsInputs.Day? {
            guard let leftOut, !leftOut.contains(day.dayIso) else { return nil }
            return day.finished
        }

        func fold(_ value: (TrendsInputs.Day) -> Double?) -> Fold {
            TrendsSnapshot.fold(end: end, day: { byDay[end.plusDays($0).epochDay] }, counted: counted, value: value)
        }
    }

    /// Those of `GooseTrendMeasure` that a day of `input` has, last week against the week before as in `summaries`. Skin
    /// temperature keeps the kind of its newest value: an import holds the temperature, the strap how far it is from usual.
    public static func measures(_ input: TrendsInputs) throws -> [Measure] {
        let kept = try Days(input)
        let newest = input.days.filter { $0.dayIso <= input.endDayIso && finiteOrNil($0.skinTempC) != nil }
            .max { $0.dayIso < $1.dayIso }?.skinTempC
        return GooseTrendMeasure.allCases.compactMap { measure in
            func value(_ day: TrendsInputs.Day) -> Double? {
                guard measure == .skinTemp, let newest else { return measure.value(day) }
                return VitalBands.skinTempHistory(matching: newest, in: [measure.value(day)]).first ?? nil
            }
            guard input.days.contains(where: { value($0) != nil }) else { return nil }
            let f = kept.fold(value)
            return Measure(metric: measure, series: f.windows, last7Mean: f.last7Mean, prior7Mean: f.prior7Mean, delta: f.delta,
                           last7Count: f.last7Count, prior7Count: f.prior7Count)
        }
    }

    private static func biometricReadings(_ input: TrendsInputs, kept: Days) -> (rhr: [String: Double], hrv: [String: Double]) {
        var rhr: [String: Double] = [:], hrv: [String: Double] = [:]
        for d in input.days.compactMap(kept.counted) {
            if let v = finiteOrNil(d.restingHrBpm) { rhr[d.dayIso] = v }
            if let v = finiteOrNil(d.hrvMs) { hrv[d.dayIso] = v }
        }
        return (rhr, hrv)
    }

    static func biometricOverlay(_ input: TrendsInputs, spec: PkCompoundSpec, doses: [PkDoseInput],
                                 from first: PkLocalDate, through end: PkLocalDate,
                                 readings: (rhr: [String: Double], hrv: [String: Double])? = nil) throws -> PkBiometricOverlaySummary {
        let series = try readings ?? biometricReadings(input, kept: Days(input))
        return try PkEngine.evaluateBiometricOverlay(
            compound: spec, confirmedDoses: doses, dailyRhrBpm: series.rhr, dailyHrvMs: series.hrv,
            windowStartDayIso: first.description, windowEndDayIso: end.description,
            mealEpochsSec: input.mealEpochsSec, zone: input.zone.pkZone, daysNeeded: { MeanStretch(days: $0).daysNeeded })
    }

    public static func build(_ input: TrendsInputs) throws -> TrendsSnapshot {
        let kept = try Days(input), end = kept.end
        var series: [Series] = []
        var summaries: [Summary] = []
        for metric in GooseTrendMetric.allCases {
            let f = kept.fold(metric.value)
            series += f.windows.map {
                Series(metric: metric, days: $0.days, startDayIso: $0.startDayIso, values: $0.values, rolling7: $0.rolling7)
            }
            summaries.append(Summary(metric: metric, last7Mean: f.last7Mean, prior7Mean: f.prior7Mean, delta: f.delta,
                                     last7Count: f.last7Count, prior7Count: f.prior7Count))
        }
        var spo2Lanes: [Lane]?
        var spo2Summary: LaneSummary?
        if input.days.contains(where: { spo2($0) != nil }) {
            let f = kept.fold(spo2)
            spo2Lanes = f.windows.map {
                Lane(lane: .spo2, days: $0.days, startDayIso: $0.startDayIso, values: $0.values, rolling7: $0.rolling7)
            }
            spo2Summary = LaneSummary(lane: .spo2, last7Mean: f.last7Mean, prior7Mean: f.prior7Mean, delta: f.delta,
                                      last7Count: f.last7Count, prior7Count: f.prior7Count)
        }

        let doses = try input.doses.map { try $0.pkInput() }
        let overrides = try input.compoundOverrides.map {
            try PkCompoundOverride(compoundId: $0.compoundId, overrideHalfLifeHours: $0.overrideHalfLifeHours, note: $0.note)
        }
        let groups = GoosePkSampling.groupByCompound(doses, customCompounds: input.customCompounds, compoundOverrides: overrides)
            .filter { GoosePkSampling.isDrawn($0.spec) }
        let slots = GooseCompoundPlaces.slots(input.compoundPlaces, drawing: groups, customCompounds: input.customCompounds)
        let chosen: [(spec: PkCompoundSpec, doses: [PkDoseInput])]
        if let ids = input.overlayCompoundIds {
            chosen = ids.compactMap { id in
                let targetId = GoosePkSampling.resolveSpec(id, customCompounds: input.customCompounds, compoundOverrides: overrides)?.id ?? id
                return groups.first { $0.spec.id == targetId }
            }
        } else {
            chosen = groups.enumerated().sorted { a, b in
                a.element.doses.count != b.element.doses.count ? a.element.doses.count > b.element.doses.count : a.offset < b.offset
            }.map(\.element)
        }
        let readings = biometricReadings(input, kept: kept)
        let zone = input.zone.pkZone
        var overlays: [Overlay] = []
        for (spec, list) in chosen {
            for days in windows {
                let winStart = end.plusDays(Int64(1 - days))
                let o = try biometricOverlay(input, spec: spec, doses: list, from: winStart, through: end, readings: readings)
                let doseDayIndices: [Int] = list.compactMap { d in
                    let off = Int(DoseDueSlots.logicalDay(nowSec: d.takenAtEpochSec, zone: d.captureZoneOr(zone)).epochDay - winStart.epochDay)
                    return (0..<days).contains(off) ? off : nil
                }
                let uniqueDoseDays = Array(Set(doseDayIndices)).sorted()
                overlays.append(Overlay(compoundId: spec.id, slot: slots[spec.id] ?? 0, days: days,
                                        pkMeanCanonical: o.days.map(\.pkMeanCanonical).floats,
                                        preStartBaselineRhrBpm: finiteOrNil(o.preStartBaselineRhrBpm),
                                        recent14dMeanRhrBpm: finiteOrNil(o.recent14dMeanRhrBpm), deltaRhrBpm: finiteOrNil(o.deltaRhrBpm),
                                        preStartBaselineHrvMs: finiteOrNil(o.preStartBaselineHrvMs),
                                        recent14dMeanHrvMs: finiteOrNil(o.recent14dMeanHrvMs), deltaHrvMs: finiteOrNil(o.deltaHrvMs),
                                        pkPeakCanonical: o.days.map(\.pkPeakCanonical).floats,
                                        pkTroughCanonical: o.days.map(\.pkTroughCanonical).floats,
                                        doseDays: uniqueDoseDays.isEmpty ? nil : uniqueDoseDays,
                                        programPhaseBands: input.programPhaseBandsByCompound[spec.id]))
            }
        }
        return TrendsSnapshot(endDayIso: end.description, series: series, summaries: summaries, overlays: overlays,
                              spo2Lanes: spo2Lanes, spo2Summary: spo2Summary,
                              biomarkerDeltas: input.biomarkerDeltas, similarDayMatches: input.similarDayMatches,
                              daysLeftOut: input.daysLeftOutUnread ? nil : input.daysLeftOut)
    }
}

// A payload from before a count was written decodes with 0 for it.
extension TrendsSnapshot.LaneSummary {
    private enum Keys: String, CodingKey { case lane, last7Mean, prior7Mean, delta, last7Count, prior7Count }
    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: Keys.self)
        self.init(lane: try c.decode(GooseTrendLane.self, forKey: .lane), last7Mean: try c.decodeIfPresent(Double.self, forKey: .last7Mean),
                  prior7Mean: try c.decodeIfPresent(Double.self, forKey: .prior7Mean), delta: try c.decodeIfPresent(Double.self, forKey: .delta),
                  last7Count: try c.decode(Int.self, forKey: .last7Count), prior7Count: try c.decodeIfPresent(Int.self, forKey: .prior7Count) ?? 0)
    }
}

extension TrendsSnapshot.Summary {
    private enum Keys: String, CodingKey { case metric, last7Mean, prior7Mean, delta, last7Count, prior7Count }
    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: Keys.self)
        self.init(metric: try c.decode(GooseTrendMetric.self, forKey: .metric), last7Mean: try c.decodeIfPresent(Double.self, forKey: .last7Mean),
                  prior7Mean: try c.decodeIfPresent(Double.self, forKey: .prior7Mean), delta: try c.decodeIfPresent(Double.self, forKey: .delta),
                  last7Count: try c.decode(Int.self, forKey: .last7Count), prior7Count: try c.decodeIfPresent(Int.self, forKey: .prior7Count) ?? 0)
    }
}
