import Foundation
import GooseBiohack

public struct DoseDetailInputs: Codable, Sendable, Hashable, ComparesNights {
    /// One outcome metric over the journal days (`values[k]` is day `startDayIso + k`; nil = not measured).
    public struct Outcome: Codable, Sendable, Hashable {
        public var key: String
        public var polarity: MetricPolarity
        public var values: [Double?]
        public init(key: String, polarity: MetricPolarity, values: [Double?]) {
            (self.key, self.polarity, self.values) = (key, polarity, values)
        }
    }

    /// One journal behaviour's daily answers (nil = not answered).
    public struct Behaviour: Codable, Sendable, Hashable {
        public var canonical: String
        public var displayName: String?
        public var answers: [Bool?]
        public init(canonical: String, displayName: String? = nil, answers: [Bool?]) {
            (self.canonical, self.displayName, self.answers) = (canonical, displayName, answers)
        }
    }

    public var compoundId: String
    public var startDayIso: String
    /// Whether the compound was taken before the night filed under each day (`DoseDueSlots.nightDay`), so an outcome is
    /// compared with the dose that came before it. Nil = unknown, left out of both arms. `DoseNights.taken` says which.
    public var doseTaken: [Bool?]
    /// The interferometer tabs, in the order the screen shows them.
    public var outcomes: [Outcome]
    public var behaviours: [Behaviour]
    /// Outcome used as the sleep-duration covariate of the impact table, if any.
    public var sleepCovariateKey: String?
    public var kdePoints: Int
    public var bootstrapIterations: Int
    public var fdrQ: Double
    public var customCompounds: [PkCompoundSpec]
    public var dailyExposure: [DailyPkExposurePoint]
    public var similarDays: [SimilarDayMatchSummary]
    public var biomarkerDeltas: [BiomarkerIntervalSummary]
    public var activeLot: InventoryLotStatus?
    public var siteHistory: [InjectionSite]
    /// See `ComparesNights`. A behaviour of such a day, or with its night on one, is in no impact either.
    public var daysLeftOut: [String] = []
    public var daysLeftOutUnread = false

    public init(compoundId: String, startDayIso: String, doseTaken: [Bool?], outcomes: [Outcome], behaviours: [Behaviour] = [],
                sleepCovariateKey: String? = nil, kdePoints: Int = 128, bootstrapIterations: Int = 2_000, fdrQ: Double = 0.10,
                customCompounds: [PkCompoundSpec] = [], dailyExposure: [DailyPkExposurePoint] = [],
                similarDays: [SimilarDayMatchSummary] = [], biomarkerDeltas: [BiomarkerIntervalSummary] = [],
                activeLot: InventoryLotStatus? = nil, siteHistory: [InjectionSite] = []) {
        self.compoundId = compoundId
        self.startDayIso = startDayIso
        self.doseTaken = doseTaken
        self.outcomes = outcomes
        self.behaviours = behaviours
        self.sleepCovariateKey = sleepCovariateKey
        self.kdePoints = kdePoints
        self.bootstrapIterations = bootstrapIterations
        self.fdrQ = fdrQ
        self.customCompounds = customCompounds
        self.dailyExposure = dailyExposure
        self.similarDays = similarDays
        self.biomarkerDeltas = biomarkerDeltas
        self.activeLot = activeLot
        self.siteHistory = siteHistory
    }

    private enum CodingKeys: String, CodingKey {
        case compoundId, startDayIso, doseTaken, outcomes, behaviours, sleepCovariateKey, kdePoints,
             bootstrapIterations, fdrQ, customCompounds, dailyExposure, similarDays, biomarkerDeltas,
             activeLot, siteHistory, daysLeftOut, daysLeftOutUnread
    }

    public var stretch: (from: String, to: String) {
        let days = ([doseTaken.count] + outcomes.map(\.values.count) + behaviours.map(\.answers.count)).max() ?? 0
        return (startDayIso, PkLocalDate(iso: startDayIso)?.plusDays(Int64(max(days, 1) - 1)).description ?? startDayIso)
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        compoundId = try c.decode(String.self, forKey: .compoundId)
        startDayIso = try c.decode(String.self, forKey: .startDayIso)
        doseTaken = try c.decode([Bool?].self, forKey: .doseTaken)
        outcomes = try c.decode([Outcome].self, forKey: .outcomes)
        behaviours = try c.decodeIfPresent([Behaviour].self, forKey: .behaviours) ?? []
        sleepCovariateKey = try c.decodeIfPresent(String.self, forKey: .sleepCovariateKey)
        kdePoints = try c.decodeIfPresent(Int.self, forKey: .kdePoints) ?? 128
        bootstrapIterations = try c.decodeIfPresent(Int.self, forKey: .bootstrapIterations) ?? 2_000
        fdrQ = try c.decodeIfPresent(Double.self, forKey: .fdrQ) ?? 0.10
        customCompounds = try c.decodeIfPresent([PkCompoundSpec].self, forKey: .customCompounds) ?? []
        dailyExposure = try c.decodeIfPresent([DailyPkExposurePoint].self, forKey: .dailyExposure) ?? []
        similarDays = try c.decodeIfPresent([SimilarDayMatchSummary].self, forKey: .similarDays) ?? []
        biomarkerDeltas = try c.decodeIfPresent([BiomarkerIntervalSummary].self, forKey: .biomarkerDeltas) ?? []
        activeLot = try c.decodeIfPresent(InventoryLotStatus.self, forKey: .activeLot)
        siteHistory = try c.decodeIfPresent([InjectionSite].self, forKey: .siteHistory) ?? []
        daysLeftOut = try c.decodeIfPresent([String].self, forKey: .daysLeftOut) ?? []
        daysLeftOutUnread = try c.decodeIfPresent(Bool.self, forKey: .daysLeftOutUnread) ?? false
    }
}

/// The dose page as data: the adjusted with/without effect per tab (Welch, AR(1)-VIF, Holm), a Silverman KDE of the
/// first tab, the journal impact table (moving-block bootstrap, BY/HAC) and BY across every p-value. Tabs are an ordered
/// array (D37 B6), never a dictionary. Rest and sick days are in none of it. When those could not be read there is no tab, no
/// KDE and no impact, and `DoseDetailInputs.daysLeftOutUnread` says why.
public struct DoseDetailSnapshot: Codable, Sendable, Hashable, ExplicitNullEncoding {
    public struct Tab: Codable, Sendable, Hashable, ExplicitNullEncoding {
        public var metricKey: String
        public var polarity: MetricPolarity
        public var nWith: Int
        public var nWithout: Int
        public var meanWith: Float
        public var meanWithout: Float
        public var meanDiff: Float
        public var lag1Rho: Float
        public var ar1Vif: Float
        public var adjustedCiLow: Float
        public var adjustedCiHigh: Float
        public var rawP: Double?
        public var holmP: Double?
        public var powered: Bool
        public var tone: EffectSignalTone
    }

    public struct Kde: Codable, Sendable, Hashable {
        public var metricKey: String
        public var bandwidthWith: Float
        public var grid: Float32Samples
        public var densityWith: Float32Samples
        public var densityWithout: Float32Samples
    }

    public struct ImpactRow: Codable, Sendable, Hashable, ExplicitNullEncoding {
        public var canonical: String
        public var displayName: String
        public var outcome: String
        public var nYes: Int
        public var nNo: Int
        public var lagDays: Int
        public var effectDelta: Double?
        public var ciLow: Double?
        public var ciHigh: Double?
        public var pValue: Double?
        public var adjustedP: Double?
        public var byRejected: Bool
        public var ranked: Bool
        /// How many of the answered days are left out, because the day or the night it is compared with is a rest or sick day
        /// (`CoreRead.daysLeftOut`).
        public var leftOut: Int
    }

    public var compoundId: String
    public var startDayIso: String
    public var days: Int
    public var tabs: [Tab]
    public var kde: Kde?
    public var impact: [ImpactRow]
    /// BY-adjusted p over the impact rows' p-values then the tabs' raw p-values, in that order.
    public var byAdjustedP: [Double]
    public var dailyExposure: [DailyPkExposurePoint]
    public var similarDays: [SimilarDayMatchSummary]
    public var biomarkerDeltas: [BiomarkerIntervalSummary]
    public var activeLot: InventoryLotStatus?
    public var siteHistory: [InjectionSite]

    public init(compoundId: String, startDayIso: String, days: Int, tabs: [Tab], kde: Kde?,
                impact: [ImpactRow], byAdjustedP: [Double],
                dailyExposure: [DailyPkExposurePoint] = [], similarDays: [SimilarDayMatchSummary] = [],
                biomarkerDeltas: [BiomarkerIntervalSummary] = [], activeLot: InventoryLotStatus? = nil,
                siteHistory: [InjectionSite] = []) {
        self.compoundId = compoundId
        self.startDayIso = startDayIso
        self.days = days
        self.tabs = tabs
        self.kde = kde
        self.impact = impact
        self.byAdjustedP = byAdjustedP
        self.dailyExposure = dailyExposure
        self.similarDays = similarDays
        self.biomarkerDeltas = biomarkerDeltas
        self.activeLot = activeLot
        self.siteHistory = siteHistory
    }

    private enum CodingKeys: String, CodingKey {
        case compoundId, startDayIso, days, tabs, kde, impact, byAdjustedP,
             dailyExposure, similarDays, biomarkerDeltas, activeLot, siteHistory
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        compoundId = try c.decode(String.self, forKey: .compoundId)
        startDayIso = try c.decode(String.self, forKey: .startDayIso)
        days = try c.decode(Int.self, forKey: .days)
        tabs = try c.decode([Tab].self, forKey: .tabs)
        kde = try c.decodeIfPresent(Kde.self, forKey: .kde)
        impact = try c.decode([ImpactRow].self, forKey: .impact)
        byAdjustedP = try c.decode([Double].self, forKey: .byAdjustedP)
        dailyExposure = try c.decodeIfPresent([DailyPkExposurePoint].self, forKey: .dailyExposure) ?? []
        similarDays = try c.decodeIfPresent([SimilarDayMatchSummary].self, forKey: .similarDays) ?? []
        biomarkerDeltas = try c.decodeIfPresent([BiomarkerIntervalSummary].self, forKey: .biomarkerDeltas) ?? []
        activeLot = try c.decodeIfPresent(InventoryLotStatus.self, forKey: .activeLot)
        siteHistory = try c.decodeIfPresent([InjectionSite].self, forKey: .siteHistory) ?? []
    }

    public static func build(_ input: DoseDetailInputs) throws -> DoseDetailSnapshot {
        guard let start = PkLocalDate(iso: input.startDayIso) else { throw GooseSnapshotError.invalid("startDayIso") }
        let n = input.doseTaken.count
        let tabs = input.series
        let adjusted = CausalInterferometerMath.computeAdjustedInterferometerEffects(tabs)
        let tabRows: [Tab] = tabs.compactMap { t in
            adjusted[t.metricKey].map { e in
                // Too few nights on a side (`ComparedNights`) say nothing of chance, so there is no p-value to print or to rank.
                Tab(metricKey: t.metricKey, polarity: t.polarity, nWith: e.welch.nWith, nWithout: e.welch.nWithout,
                    meanWith: e.welch.meanWith, meanWithout: e.welch.meanWithout, meanDiff: e.welch.meanDiff, lag1Rho: e.lag1Rho,
                    ar1Vif: e.ar1Vif, adjustedCiLow: e.adjustedCiLow, adjustedCiHigh: e.adjustedCiHigh, rawP: e.isPowered ? finiteOrNil(e.rawTwoSidedP) : nil,
                    holmP: e.isPowered ? finiteOrNil(e.holmAdjustedP) : nil, powered: e.isPowered, tone: e.tone)
            }
        }

        var kde: Kde?
        if let first = tabs.first, adjusted[first.metricKey]?.isPowered == true, input.kdePoints >= 2 {
            let all = first.withSamples + first.withoutSamples
            let bw = CausalInterferometerMath.silvermanBandwidth(first.withSamples)
            let pad = bw.isFinite && bw > 0 ? 3 * bw : 1
            let lo = (all.min() ?? 0) - pad, hi = (all.max() ?? 0) + pad
            let step = (hi - lo) / Float(input.kdePoints - 1)
            let grid = (0..<input.kdePoints).map { lo + Float($0) * step }
            kde = Kde(metricKey: first.metricKey, bandwidthWith: bw, grid: Float32Samples(grid),
                      densityWith: Float32Samples(CausalInterferometerMath.evaluateSilvermanKde(first.withSamples, grid: grid)),
                      densityWithout: Float32Samples(CausalInterferometerMath.evaluateSilvermanKde(first.withoutSamples, grid: grid)))
        }

        func byDate(_ values: [Double?]) -> [PkLocalDate: Double] {
            var out: [PkLocalDate: Double] = [:]
            for (k, v) in values.enumerated() { if let v = finiteOrNil(v) { out[start.plusDays(Int64(k))] = v } }
            return out
        }
        var outcomes: [String: [PkLocalDate: Double]] = [:]
        for o in input.outcomes where o.key != input.sleepCovariateKey { outcomes[o.key] = byDate(o.values) }
        var covariates: [JournalCovariate: [PkLocalDate: Double]] = [:]
        if let key = input.sleepCovariateKey, let sleep = input.outcomes.first(where: { $0.key == key }) {
            covariates[.sleepMinutes] = byDate(sleep.values)
        }
        var journal: [JournalBehaviorRow] = []
        for b in input.behaviours {
            for (k, a) in b.answers.enumerated() {
                journal.append(JournalBehaviorRow(date: start.plusDays(Int64(k)), canonical: b.canonical, answeredYes: a,
                                                  displayName: b.displayName))
            }
        }
        let rows = try input.daysLeftOutUnread ? [] : JournalImpactEngine.evaluate(
            outcomesByName: outcomes, journalRows: journal, feverDays: Set(input.daysLeftOut.compactMap(PkLocalDate.init(iso:))),
            bootstrapIterations: max(1, input.bootstrapIterations), fdrQ: input.fdrQ, covariates: covariates)
        let impact = rows.map { r -> ImpactRow in
            let ranked = if case .ranked = r.status { true } else { false }
            return ImpactRow(canonical: r.canonical, displayName: r.displayName, outcome: r.outcome, nYes: r.nYes, nNo: r.nNo,
                             lagDays: r.lagDays, effectDelta: finiteOrNil(r.effectDelta), ciLow: finiteOrNil(r.ciLow), ciHigh: finiteOrNil(r.ciHigh),
                             pValue: finiteOrNil(r.pValue), adjustedP: finiteOrNil(r.adjustedP), byRejected: r.byRejected, ranked: ranked,
                             leftOut: r.feverDaysExcluded)
        }
        let pValues = impact.compactMap(\.pValue) + tabRows.compactMap(\.rawP)
        let by = FalseDiscoveryRate.benjaminiYekutieli(pValues, q: input.fdrQ).adjusted.compactMap { finiteOrNil($0) }
        let resolvedId = GoosePkSampling.resolveSpec(input.compoundId, customCompounds: input.customCompounds)?.id ?? input.compoundId
        return DoseDetailSnapshot(compoundId: resolvedId,
                                  startDayIso: start.description, days: n, tabs: tabRows, kde: kde, impact: impact, byAdjustedP: by,
                                  dailyExposure: input.dailyExposure, similarDays: input.similarDays,
                                  biomarkerDeltas: input.biomarkerDeltas, activeLot: input.activeLot,
                                  siteHistory: input.siteHistory)
    }
}

public enum GooseSnapshotError: Error, Equatable, CustomStringConvertible {
    case invalid(String)
    public var description: String {
        switch self { case .invalid(let field): "invalid input: \(field)" }
    }
}
