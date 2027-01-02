import Foundation
import GooseBiohack

public struct SubstancesInputs: Codable, Sendable, Hashable {
    public var zone: GooseZoneRecord
    /// The river spans `[riverStartEpochSec, riverEndEpochSec]` in 512 samples.
    public var riverStartEpochSec: Int64
    public var riverEndEpochSec: Int64
    public var nowEpochSec: Int64
    public var bedtimeEpochSec: Int64?
    public var doses: [GooseDoseRecord]
    public var mealEpochsSec: [Int64]
    public var schedules: [GooseScheduleRecord]
    public var forecastDays: Int
    public var customCompounds: [PkCompoundSpec]
    public var compoundOverrides: [GooseCompoundOverrideRecord]
    public var stackRecipes: [GooseStackRecipeSummary]
    public var programs: [ProgramSummary]
    public var inventoryLots: [InventoryLotStatus]
    public var siteRecommendations: [String: InjectionSite]
    /// What the store says is due, as in `TodayInputs.due`: given, it is the whole answer; `nil`, the snapshot works out its own.
    public var due: GooseDueList?
    /// The slots the wearer has skipped, as in `TodayInputs.skippedSlotKeys`.
    public var skippedSlotKeys: Set<String>
    /// The store's place of each compound, as in `TodayInputs.compoundPlaces`. The PK overlay reads it from here too.
    public var compoundPlaces: [String: Int]?
    /// The wearer's body for the ethanol model (Widmark volume, Holford clearance); no other model reads it.
    /// `.standard` (75 kg, "unspecified") unless the caller resolved a real one with `PkBodyContext.resolved`.
    ///
    /// Not part of the JSON form: it is neither encoded nor decoded, so the wire shape of these inputs is unchanged and
    /// a decoded value always carries `.standard`. A caller that needs the body across a JSON hop passes it separately.
    public var bodyContext: PkBodyContext

    public init(zone: GooseZoneRecord, riverStartEpochSec: Int64, riverEndEpochSec: Int64, nowEpochSec: Int64,
                bedtimeEpochSec: Int64? = nil, doses: [GooseDoseRecord], mealEpochsSec: [Int64] = [],
                schedules: [GooseScheduleRecord] = [], forecastDays: Int = 7,
                customCompounds: [PkCompoundSpec] = [], compoundOverrides: [GooseCompoundOverrideRecord] = [],
                stackRecipes: [GooseStackRecipeSummary] = [], programs: [ProgramSummary] = [],
                inventoryLots: [InventoryLotStatus] = [], siteRecommendations: [String: InjectionSite] = [:],
                bodyContext: PkBodyContext = .standard, due: GooseDueList? = nil,
                skippedSlotKeys: Set<String> = [], compoundPlaces: [String: Int]? = nil) {
        self.zone = zone
        self.riverStartEpochSec = riverStartEpochSec
        self.riverEndEpochSec = riverEndEpochSec
        self.nowEpochSec = nowEpochSec
        self.bedtimeEpochSec = bedtimeEpochSec
        self.doses = doses
        self.mealEpochsSec = mealEpochsSec
        self.schedules = schedules
        self.forecastDays = forecastDays
        self.customCompounds = customCompounds
        self.compoundOverrides = compoundOverrides
        self.stackRecipes = stackRecipes
        self.programs = programs
        self.inventoryLots = inventoryLots
        self.siteRecommendations = siteRecommendations
        self.bodyContext = bodyContext
        self.due = due
        self.skippedSlotKeys = skippedSlotKeys
        self.compoundPlaces = compoundPlaces
    }

    private enum CodingKeys: String, CodingKey {
        case zone, riverStartEpochSec, riverEndEpochSec, nowEpochSec, bedtimeEpochSec, doses, mealEpochsSec,
             schedules, forecastDays, customCompounds, compoundOverrides, stackRecipes, programs, inventoryLots,
             siteRecommendations, due, skippedSlotKeys, compoundPlaces
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        zone = try c.decode(GooseZoneRecord.self, forKey: .zone)
        riverStartEpochSec = try c.decode(Int64.self, forKey: .riverStartEpochSec)
        riverEndEpochSec = try c.decode(Int64.self, forKey: .riverEndEpochSec)
        nowEpochSec = try c.decode(Int64.self, forKey: .nowEpochSec)
        bedtimeEpochSec = try c.decodeIfPresent(Int64.self, forKey: .bedtimeEpochSec)
        doses = try c.decode([GooseDoseRecord].self, forKey: .doses)
        mealEpochsSec = try c.decodeIfPresent([Int64].self, forKey: .mealEpochsSec) ?? []
        schedules = try c.decodeIfPresent([GooseScheduleRecord].self, forKey: .schedules) ?? []
        forecastDays = try c.decodeIfPresent(Int.self, forKey: .forecastDays) ?? 7
        customCompounds = try c.decodeIfPresent([PkCompoundSpec].self, forKey: .customCompounds) ?? []
        compoundOverrides = try c.decodeIfPresent([GooseCompoundOverrideRecord].self, forKey: .compoundOverrides) ?? []
        stackRecipes = try c.decodeIfPresent([GooseStackRecipeSummary].self, forKey: .stackRecipes) ?? []
        programs = try c.decodeIfPresent([ProgramSummary].self, forKey: .programs) ?? []
        inventoryLots = try c.decodeIfPresent([InventoryLotStatus].self, forKey: .inventoryLots) ?? []
        siteRecommendations = try c.decodeIfPresent([String: InjectionSite].self, forKey: .siteRecommendations) ?? [:]
        due = try c.decodeIfPresent(GooseDueList.self, forKey: .due)
        skippedSlotKeys = try c.decodeIfPresent(Set<String>.self, forKey: .skippedSlotKeys) ?? []
        compoundPlaces = try c.decodeIfPresent([String: Int].self, forKey: .compoundPlaces)
        bodyContext = .standard
    }
}

/// `PkOverlapNoteKind`, by name.
public enum GooseOverlapKind: String, Codable, Sendable, CaseIterable {
    case glp1OralAbsorptionTiming = "GLP1_ORAL_ABSORPTION_TIMING"
    case multipleStimulantsPreSleep = "MULTIPLE_STIMULANTS_PRE_SLEEP"
    case ethanolCnsActiveOverlap = "ETHANOL_CNS_ACTIVE_OVERLAP"

    init(_ kind: PkOverlapNoteKind) {
        switch kind {
        case .glp1OralAbsorptionTiming: self = .glp1OralAbsorptionTiming
        case .multipleStimulantsPreSleep: self = .multipleStimulantsPreSleep
        case .ethanolCnsActiveOverlap: self = .ethanolCnsActiveOverlap
        }
    }
}

/// The Substances screen as data: one PK river per compound, what is on board now, the adherent forecast per schedule,
/// observational overlap notes, and today's schedule slots.
public struct SubstancesSnapshot: Codable, Sendable, Hashable {
    public struct River: Codable, Sendable, Hashable {
        public var compoundId: String
        public var slot: Int
        public var displayUnitLabel: String
        public var peakCanonical: Double
        public var centralSamples: Float32Samples
        public var totalSamples: Float32Samples
    }

    public struct OnBoard: Codable, Sendable, Hashable, ExplicitNullEncoding {
        public var compoundId: String
        public var displayUnitLabel: String
        public var activeNowCanonical: Double
        /// When the compound falls below its clearance (or bedtime-caution) threshold, if it has one and gets there.
        public var clearBelowEpochSec: Int64?
        /// The wearer's own half-life for this compound, overrides applied; `nil` for a model that has none (an
        /// ethanol BAC, a homeostatic intake). A row with no half-life reads "Steady" and draws no decay.
        public var halfLifeHours: Double?
        /// What the engine says is left an hour from now, as a fraction of the level now. `nil` where there is no
        /// kinetic model — never a stand-in constant, which is what `DosesScreen` used to draw for an unknown
        /// half-life (Gate 1 P0-1).
        public var fractionRemainingInOneHour: Double?
        /// The doses of this compound that reach into now and are in none of this level (`PkCompoundSpec.usable`). The row
        /// prints `text` beside the level. A compound whose doses can none of them be used has no row at all: it is named
        /// once, in `GooseOnBoard.withoutLevelIds`.
        public var dosesLeftOut: DosesLeftOut?
    }

    public struct Forecast: Codable, Sendable, Hashable {
        public var scheduleId: String
        public var compoundId: String
        public var startEpochSec: Int64
        public var stepSec: Int64
        public var plannedDoseEpochsSec: [Int64]
        public var centralSamples: Float32Samples
    }

    public struct Overlap: Codable, Sendable, Hashable {
        public var kind: GooseOverlapKind
        public var compoundIds: [String]
        public var startEpochSec: Int64
        public var endEpochSec: Int64
        public var headline: String
        public var detail: String
        public var citation: String
    }

    public var riverStartEpochSec: Int64
    public var riverEndEpochSec: Int64
    public var sampleCount: Int
    public var nowEpochSec: Int64
    public var rivers: [River]
    /// The level of each compound that is on board, and of no other (`GooseOnBoard`).
    public var onBoard: [OnBoard]

    /// Sum of `onBoard` for mass compounds, mg.
    public var onBoardMassTotalMg: Double
    public var forecasts: [Forecast]
    public var overlaps: [Overlap]
    public var dueCheckIns: [GooseDueCheckIn]
    public var stackRecipes: [GooseStackRecipeSummary]
    public var programs: [ProgramSummary]
    public var inventoryLots: [InventoryLotStatus]
    public var siteRecommendations: [String: InjectionSite]

    public init(riverStartEpochSec: Int64, riverEndEpochSec: Int64, sampleCount: Int, nowEpochSec: Int64,
                rivers: [River], onBoard: [OnBoard], onBoardMassTotalMg: Double, forecasts: [Forecast],
                overlaps: [Overlap], dueCheckIns: [GooseDueCheckIn],
                stackRecipes: [GooseStackRecipeSummary] = [], programs: [ProgramSummary] = [],
                inventoryLots: [InventoryLotStatus] = [], siteRecommendations: [String: InjectionSite] = [:]) {
        self.riverStartEpochSec = riverStartEpochSec
        self.riverEndEpochSec = riverEndEpochSec
        self.sampleCount = sampleCount
        self.nowEpochSec = nowEpochSec
        self.rivers = rivers
        self.onBoard = onBoard
        self.onBoardMassTotalMg = onBoardMassTotalMg
        self.forecasts = forecasts
        self.overlaps = overlaps
        self.dueCheckIns = dueCheckIns
        self.stackRecipes = stackRecipes
        self.programs = programs
        self.inventoryLots = inventoryLots
        self.siteRecommendations = siteRecommendations
    }

    private enum CodingKeys: String, CodingKey {
        case riverStartEpochSec, riverEndEpochSec, sampleCount, nowEpochSec, rivers, onBoard,
             onBoardMassTotalMg, forecasts, overlaps, dueCheckIns, stackRecipes, programs, inventoryLots,
             siteRecommendations
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        riverStartEpochSec = try c.decode(Int64.self, forKey: .riverStartEpochSec)
        riverEndEpochSec = try c.decode(Int64.self, forKey: .riverEndEpochSec)
        sampleCount = try c.decode(Int.self, forKey: .sampleCount)
        nowEpochSec = try c.decode(Int64.self, forKey: .nowEpochSec)
        rivers = try c.decode([River].self, forKey: .rivers)
        onBoard = try c.decode([OnBoard].self, forKey: .onBoard)
        onBoardMassTotalMg = try c.decode(Double.self, forKey: .onBoardMassTotalMg)
        forecasts = try c.decode([Forecast].self, forKey: .forecasts)
        overlaps = try c.decode([Overlap].self, forKey: .overlaps)
        dueCheckIns = try c.decode([GooseDueCheckIn].self, forKey: .dueCheckIns)
        stackRecipes = try c.decodeIfPresent([GooseStackRecipeSummary].self, forKey: .stackRecipes) ?? []
        programs = try c.decodeIfPresent([ProgramSummary].self, forKey: .programs) ?? []
        inventoryLots = try c.decodeIfPresent([InventoryLotStatus].self, forKey: .inventoryLots) ?? []
        siteRecommendations = try c.decodeIfPresent([String: InjectionSite].self, forKey: .siteRecommendations) ?? [:]
    }

    public static func build(_ input: SubstancesInputs, slotReferenceEpochSec: Int64? = nil) throws -> SubstancesSnapshot {
        try answer(input, slotReferenceEpochSec: slotReferenceEpochSec).snapshot
    }

    /// The snapshot with the whole answer to what is on board: it also names what is almost gone, and what has no level. `weightAssumed` is
    /// `Assumes 75 kg`, beside a level of alcohol, when nobody gave a weight.
    public static func answer(_ input: SubstancesInputs, slotReferenceEpochSec: Int64? = nil) throws
        -> (snapshot: SubstancesSnapshot, onBoard: GooseOnBoard, weightAssumed: String?) {
        let zone = input.zone.pkZone
        let meals = input.mealEpochsSec
        let body = input.bodyContext
        let start = input.riverStartEpochSec, end = max(input.riverStartEpochSec, input.riverEndEpochSec)
        let epochs = GoosePkSampling.sampleEpochs(start: start, span: end - start)
        let doses = try input.doses.map { try $0.pkInput() }
        let overrides = try input.compoundOverrides.map {
            try PkCompoundOverride(compoundId: $0.compoundId, overrideHalfLifeHours: $0.overrideHalfLifeHours, note: $0.note)
        }
        let groups = GoosePkSampling.groupByCompound(doses, customCompounds: input.customCompounds, compoundOverrides: overrides)
        let slots = GooseCompoundPlaces.slots(input.compoundPlaces, drawing: groups, customCompounds: input.customCompounds)
        var specCache: [String: PkCompoundSpec?] = [:]
        func resolveCached(_ rawId: String) -> PkCompoundSpec? {
            if let hit = specCache[rawId] { return hit }
            let resolved = GoosePkSampling.resolveSpec(rawId, customCompounds: input.customCompounds, compoundOverrides: overrides)
            specCache[rawId] = resolved
            return resolved
        }

        let standing = try GooseOnBoard.at(input.nowEpochSec, doses: doses, meals: meals, zone: zone, customCompounds: input.customCompounds,
                                           compoundOverrides: overrides, bodyContext: body)
        var rivers: [River] = []
        var onBoard: [OnBoard] = []
        var overlapCurves: [(String, PkCurveResult)] = []
        let overlapStart = input.nowEpochSec - GoosePkSampling.daySeconds
        let overlapEnd = input.nowEpochSec + GoosePkSampling.daySeconds
        for (spec, list) in groups where GoosePkSampling.isDrawn(spec) {
            let lookback = GoosePkSampling.lookbackStart(spec, windowStart: start)
            let inRiver = list.filter { $0.takenAtEpochSec >= lookback && $0.takenAtEpochSec <= end }
            let (central, total) = try GoosePkSampling.levels(spec, inRiver, at: epochs, meals: meals, bodyContext: body)
            let peak = central.max() ?? 0
            let refFloor = (spec.clearanceThresholdCanonical ?? spec.bedtimeCautionCanonicalMg ?? 0.0) * 0.005
            if peak > 0 && peak >= refFloor {
                rivers.append(River(compoundId: spec.id, slot: slots[spec.id] ?? 0,
                                    displayUnitLabel: GoosePkSampling.displayUnitLabel(spec), peakCanonical: peak,
                                    centralSamples: central.floats, totalSamples: total.floats))
            }
            let isAnalyticalSystemic: Bool
            switch spec.model {
            case .bateman1Comp, .bimodalRelease: isAnalyticalSystemic = true
            default: isAnalyticalSystemic = false
            }
            let pastLookback: Int64 = isAnalyticalSystemic ? .min : GoosePkSampling.lookbackStart(spec, windowStart: input.nowEpochSec)
            let past = list.filter { $0.takenAtEpochSec >= pastLookback && $0.takenAtEpochSec <= input.nowEpochSec }
            if past.isEmpty { continue }
            let now = try PkEngine.evaluateCurve(compound: spec, doses: past, startEpochSec: input.nowEpochSec,
                                                 endEpochSec: input.nowEpochSec, stepSec: 60, bodyContext: body,
                                                 mealEpochsSec: meals)
            switch now {
            case .systemicMass(let c):
                let level = c.points.first?.centralCanonical ?? 0
                if standing.compoundIds.contains(spec.id) {
                    // What the engine itself says is left an hour from now, through the same superposition: the
                    // screen draws this instead of raising 0.5 to a power of its own.
                    let inAnHour = try PkEngine.evaluateCurve(compound: spec, doses: past,
                                                              startEpochSec: input.nowEpochSec + 3_600,
                                                              endEpochSec: input.nowEpochSec + 3_600, stepSec: 60,
                                                              bodyContext: body, mealEpochsSec: meals)
                    var fraction: Double?
                    if case .systemicMass(let later) = inAnHour, let next = later.points.first?.centralCanonical,
                       next.isFinite {
                        fraction = max(0, min(1, next / level))
                    }
                    onBoard.append(OnBoard(compoundId: spec.id, displayUnitLabel: GoosePkSampling.displayUnitLabel(spec),
                                           activeNowCanonical: level, clearBelowEpochSec: c.clearBelowThresholdEpochSec,
                                           halfLifeHours: spec.halfLifeHours, fractionRemainingInOneHour: fraction,
                                           dosesLeftOut: standing.dosesLeftOut[spec.id]))
                }
            case .ethanolBac(let c):
                let level = c.points.first?.michaelisMentenGdL ?? 0
                if standing.compoundIds.contains(spec.id) {
                    // Ethanol clears at a near-constant rate, not by a half-life: the row says so by having none.
                    onBoard.append(OnBoard(compoundId: spec.id, displayUnitLabel: "g/dL", activeNowCanonical: level,
                                           clearBelowEpochSec: c.clearedByEpochSec, halfLifeHours: nil,
                                           fractionRemainingInOneHour: nil, dosesLeftOut: standing.dosesLeftOut[spec.id]))
                }
            case .phaseEnvelope(let c):
                // A share of its strongest phase, as its curve is. It is no amount.
                if standing.compoundIds.contains(spec.id) {
                    onBoard.append(OnBoard(compoundId: spec.id, displayUnitLabel: GoosePkSampling.displayUnitLabel(spec),
                                           activeNowCanonical: (c.points.first?.centralCanonical ?? 0) * 100, clearBelowEpochSec: c.offsetEndNominalEpochSec,
                                           halfLifeHours: nil, fractionRemainingInOneHour: nil,
                                           dosesLeftOut: standing.dosesLeftOut[spec.id]))
                }
            default:
                break
            }
            if list.contains(where: { $0.takenAtEpochSec >= overlapStart - 2 * GoosePkSampling.daySeconds && $0.takenAtEpochSec <= overlapEnd }) {
                let overlapLookback: Int64 = isAnalyticalSystemic ? .min : GoosePkSampling.lookbackStart(spec, windowStart: overlapStart)
                overlapCurves.append((spec.id, try PkEngine.evaluateCurve(
                    compound: spec, doses: list.filter { $0.takenAtEpochSec >= overlapLookback && $0.takenAtEpochSec <= overlapEnd }, startEpochSec: overlapStart,
                    endEpochSec: overlapEnd, stepSec: 900, bodyContext: body, mealEpochsSec: meals,
                    clearBelowThresholdCanonical: .none)))
            }
        }

        var forecasts: [Forecast] = []
        var confirmedBySpecId: [String: [PkDoseInput]]? = nil
        for record in input.schedules where record.active ?? true {
            guard let spec = resolveCached(record.compoundId) else {
                continue
            }
            if confirmedBySpecId == nil {
                var grouped: [String: [PkDoseInput]] = [:]
                for d in doses {
                    if let dSpec = resolveCached(d.compoundId) {
                        grouped[dSpec.id, default: []].append(d)
                    }
                }
                confirmedBySpecId = grouped
            }
            let schedule = try record.schedule()
            let confirmed = confirmedBySpecId?[spec.id] ?? []
            guard let tail = try PkEngine.projectAdherentForecast(compound: spec, confirmedDoses: confirmed, schedule: schedule,
                                                                  asOfEpochSec: input.nowEpochSec, horizonDays: max(1, input.forecastDays),
                                                                  stepSec: 3_600, mealEpochsSec: meals, zone: zone) else { continue }
            forecasts.append(Forecast(scheduleId: record.id, compoundId: spec.id, startEpochSec: tail.startEpochSec, stepSec: 3_600,
                                      plannedDoseEpochsSec: tail.plannedDoseEpochsSec,
                                      centralSamples: tail.points.map(\.centralCanonical).floats))
        }

        let overlapIds = Set(overlapCurves.map(\.0))
        let events: [DoseEvent] = overlapIds.isEmpty ? [] : try doses.compactMap { d -> DoseEvent? in
            guard d.takenAtEpochSec >= overlapStart - 2 * GoosePkSampling.daySeconds, d.takenAtEpochSec <= overlapEnd,
                  let spec = resolveCached(d.compoundId),
                  overlapIds.contains(spec.id) else { return nil }
            let origin: DoseRouteOrigin = d.isRouteUnrecorded ? .omitted : .recorded(d.hasExplicitRoute ? d.route : spec.defaultRoute)
            return try DoseEvent(d.id, spec.id, spec.name, d.quantity.family == .mass ? d.quantity.toCanonical() : d.heldMg ?? 0, d.takenAtEpochSec,
                                 d.overrideHalfLifeHours ?? spec.halfLifeHours ?? 0, doseAmount: d.quantity.amount, doseUnit: d.quantity.unit,
                                 route: origin.recordedRoute ?? .oral, formulation: d.formulation, fedState: d.fedState, scheduleId: d.scheduleId,
                                 doseUnknown: d.doseUnknown, overrideHalfLifeHours: d.overrideHalfLifeHours, routeOrigin: origin)
        }
        let overlaps = try PkOverlapNotes.findOverlapsFromCurves(events, curvesByCompoundId: overlapCurves,
                                                                 bedtimeEpochSec: input.bedtimeEpochSec).map {
            Overlap(kind: GooseOverlapKind($0.kind), compoundIds: $0.compoundIds, startEpochSec: $0.overlapStartEpochSec,
                    endEpochSec: $0.overlapEndEpochSec, headline: $0.headline, detail: $0.detail, citation: $0.citation)
        }

        let massTotal = onBoard.filter {
            resolveCached($0.compoundId)?.unitFamily == .mass
                && $0.displayUnitLabel != "g/dL"
        }.reduce(0) { $0 + $1.activeNowCanonical }

        // Compute injection site recommendations automatically if caller didn't override them.
        var siteRecs = input.siteRecommendations
        let siteUses = SiteUse.of(input.doses, zone: zone)
        for (spec, _) in groups where siteRecs[spec.id] == nil {
            siteRecs[spec.id] = InjectionSiteRotationAdvisor.recommendNextSite(
                route: spec.defaultRoute, uses: siteUses, nowEpochSec: input.nowEpochSec)?.recommendedSite
        }

        return (SubstancesSnapshot(
            riverStartEpochSec: start, riverEndEpochSec: end, sampleCount: GoosePkSampling.sampleCount, nowEpochSec: input.nowEpochSec,
            rivers: rivers, onBoard: onBoard, onBoardMassTotalMg: massTotal, forecasts: forecasts, overlaps: overlaps,
            dueCheckIns: input.due?.checkIns
                ?? GooseScheduleSlots.pending(day: DoseDueSlots.logicalDay(nowSec: input.nowEpochSec, zone: zone), zone: zone,
                                              schedules: input.schedules, doses: input.doses,
                                              referenceEpochSec: slotReferenceEpochSec ?? input.nowEpochSec)
                    .filter { !input.skippedSlotKeys.contains($0.slotKey) },
            stackRecipes: input.stackRecipes, programs: input.programs,
            inventoryLots: input.inventoryLots, siteRecommendations: siteRecs), standing, body.weightAssumed(for: groups.map(\.spec)))
    }

    /// The next injection site for a route, or `nil` for one that does not rotate. It goes by every injection in `doses`, whatever
    /// was in it, so it asks neither for the compound nor for its settings. `TodaySnapshot` still passes them. Which site rested
    /// longest is a matter of moments and not of days, so no clock is asked for either.
    static func recommendedSite(compoundId _: String, route: Route, doses: [GooseDoseRecord], customCompounds _: [PkCompoundSpec],
                                compoundOverrides _: [PkCompoundOverride], nowEpochSec: Int64) throws -> InjectionSite? {
        InjectionSiteRotationAdvisor.recommendNextSite(route: route, uses: SiteUse.of(doses, zone: .utc), nowEpochSec: nowEpochSec)?.recommendedSite
    }
}
