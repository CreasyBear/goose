import Foundation
import GooseAppState
import GooseBiohack
import GooseCore
import StrandCore

/// `pk.*` — the core's level arithmetic, reached without a store (ADR-002).
///
/// A level is arithmetic: doses, a compound's figures, a body and an instant go in, numbers come out. Every op here is
/// a pure function of its arguments. It opens no store, takes no lock, reads no clock, no zone and no defaults, and it
/// answers on the thread that called it. That is why a page may ask one from a `remember` where a `biohack.*` op may
/// not: the op reads `goose_biohack.sqlite` and takes the journal's gate, this does neither.
///
/// Each op calls the same shared function the `biohack.*` op for that question calls, so there is one arithmetic with
/// two ways in. Where the `biohack.*` op reads the wearer's doses, meals, custom compounds, half-life overrides and
/// body from the store, the caller of a `pk.*` op hands them over, because it already has them.
///
/// `CoreCall.run` and `Bridge.call` both send `pk.` here before anything else they do.
public enum CorePk {
    public static let prefix = "pk."

    /// Every op this file answers. A name outside it is refused, so a typo can never fall through to a store op.
    public static let ops: Set<String> = [
        "pk.catalog",
        "pk.caffeineAtBedtime",
        "pk.caffeineOnBoard",
        "pk.curve",
        "pk.levels",
        "pk.dosePreview",
        "pk.steadyState",
        "pk.trialProtocolAdvice",
        "pk.biometricOverlay",
        "pk.multiCompound24h",
        "pk.multiCompoundSeries",
        "pk.recommendedLookback",
    ]

    /// Runs one `pk.` op. Never throws: a refusal comes back as `{"error": …}`, and `said` when the core's own words
    /// are meant for the person (`PkInvalidArgument.isForTheUser`), exactly as `CoreBiohack.ErrorAnswer` does.
    public static func run(_ op: String, _ argsJSON: String) -> String {
        switch op {
        case "pk.catalog": return answer(argsJSON, catalog)
        case "pk.caffeineAtBedtime": return answer(argsJSON, caffeineAtBedtime)
        case "pk.caffeineOnBoard": return answer(argsJSON, caffeineOnBoard)
        case "pk.curve": return answer(argsJSON, curve)
        case "pk.levels": return answer(argsJSON, levels)
        case "pk.dosePreview": return answer(argsJSON, dosePreview)
        case "pk.steadyState": return answer(argsJSON, steadyState)
        case "pk.trialProtocolAdvice": return answer(argsJSON, trialProtocolAdvice)
        case "pk.biometricOverlay": return answer(argsJSON, biometricOverlay)
        case "pk.multiCompound24h": return answer(argsJSON, multiCompound24h)
        case "pk.multiCompoundSeries": return answer(argsJSON, multiCompoundSeries)
        case "pk.recommendedLookback": return answer(argsJSON, recommendedLookback)
        default: return failure(PkInvalidArgument("unknown pure op: \(op)"))
        }
    }

    // MARK: - Plumbing

    private static let decoder: JSONDecoder = {
        let d = JSONDecoder()
        d.nonConformingFloatDecodingStrategy = .convertFromString(
            positiveInfinity: "Infinity", negativeInfinity: "-Infinity", nan: "NaN")
        return d
    }()

    private static func answer<Input: Decodable, Output: Encodable>(_ argsJSON: String,
                                                                    _ work: (Input) throws -> Output) -> String {
        let input: Input
        do {
            input = try decoder.decode(Input.self, from: Data(argsJSON.utf8))
        } catch {
            return CoreRead.json(["error": "invalid arguments: \(error)"])
        }
        do {
            return String(decoding: try CoreGoose.encoder.encode(try work(input)), as: UTF8.self)
        } catch {
            return failure(error)
        }
    }

    private static func failure(_ error: any Error) -> String {
        struct Wire: Encodable { let error: String; let said: String? }
        return CoreRead.json(Wire(error: "\(error)",
                                  said: (error as? PkInvalidArgument).flatMap { $0.isForTheUser ? $0.message : nil }))
    }

    // The host owns the asset bytes. Loading a catalogue never opens a store or changes the current session.
    private struct CatalogArgs: Decodable, Sendable, Equatable {
        let tsv: String?
        let revision: String
    }

    private struct CatalogAnswer: Encodable, Sendable, Equatable {
        let revision: String
        let clinicalCount: Int
        let specs: [PkCompoundSpec]
    }

    private static func catalog(_ args: CatalogArgs) -> CatalogAnswer {
        let catalog = BundledCatalog.load(tsvBytes: args.tsv.map { Data($0.utf8) }, revision: args.revision)
        return CatalogAnswer(revision: catalog.revision, clinicalCount: catalog.clinicalSpecs.count, specs: catalog.mergedSpecs)
    }

    // MARK: - Arguments the ops share

    /// Which compound, as the caller already resolved it: a catalog id, or the wearer's own compound in the shape the
    /// core's own `Codable` reads (`BiohackJsonCodec.encodeCustomCompound` writes it). `overrideHalfLifeHours` is the
    /// wearer's personal half-life for it.
    struct SpecArgs: Decodable {
        let compoundId: String
        let customSpec: PkCompoundSpec?
        let overrideHalfLifeHours: Double?

        func resolved() throws -> PkCompoundSpec {
            let customs = customSpec.map { [$0] } ?? []
            let overrides = try overrideHalfLifeHours.map {
                [try PkCompoundOverride(compoundId: compoundId, overrideHalfLifeHours: $0)]
            } ?? []
            guard let spec = GoosePkSampling.resolveSpec(compoundId, customCompounds: customs, compoundOverrides: overrides) else {
                throw PkInvalidArgument("unknown compound: \(compoundId)")
            }
            return spec
        }
    }

    private static func body(_ weightKg: Double?, _ sex: String?) -> PkBodyContext {
        PkBodyContext.resolved(weightKg: weightKg, sex: sex)
    }

    /// The doses, in the units the compound is solved in, and those that no level can have (`PkCompoundSpec.usable`).
    /// A dose in mL whose vial strength was recorded counts here through `heldMg`; one of unknown strength is left out
    /// and named, never read as zero. Unknown-amount (`doseUnknown`) records stay in `doses` so `PkEngine.evaluateCurve`
    /// preserves `hasUnknownDose` while every solver ignores them for mass.
    private static func usable(_ records: [GooseDoseRecord], of spec: PkCompoundSpec) throws -> (doses: [PkDoseInput], leftOut: DosesLeftOut?) {
        let inputs = try records.map { try $0.pkInput() }
        let (_, leftOut) = spec.usable(inputs)
        let engineInputs = inputs.compactMap { dose -> PkDoseInput? in
            if dose.doseUnknown { return dose }
            return dose.measured(for: spec)
        }
        return (engineInputs, leftOut)
    }

    // MARK: - pk.caffeineAtBedtime

    /// Which model the caller is asking for. The core owns both; the caller names the one its question is about, so
    /// neither can be read as the other.
    enum CaffeineModel: String, Decodable {
        /// `Pharmacokinetics.assessCaffeineAtBedtime`: the legacy instantaneous 5.5 h decay.
        case instantaneous
        /// `Pharmacokinetics.assessCaffeineAtBedtimeBateman`: oral absorption, fed lag, depot and clear-by.
        case bateman
    }

    struct CaffeineAtBedtimeArgs: Decodable {
        let model: CaffeineModel
        /// Every caffeine dose the caller knows of, carry-over included. The core filters and models them.
        let doses: [GooseDoseRecord]
        let bedtimeEpochSec: Int64
        let mealEpochsSec: [Int64]?
        let overrideHalfLifeHours: Double?
    }

    /// `CaffeineBatemanAssessment`, flat. For `instantaneous` the depot, the total body amount and the clear-by time
    /// are absent: that model has none of them.
    struct CaffeineAtBedtimeAnswer: Encodable {
        let residualMgAtBedtime: Double?
        let totalDailyMg: Double?
        let riskTier: String?
        let hoursSinceLastDose: Double?
        let summary: String
        let depotMgAtBedtime: Double?
        let totalBodyMgAtBedtime: Double?
        let clearBelowCautionEpochSec: Int64?
        let hasUnknownDose: Bool
        let provenanceTier: String
        let dosesLeftOut: DosesLeftOut?
    }

    private static func caffeineAtBedtime(_ args: CaffeineAtBedtimeArgs) throws -> CaffeineAtBedtimeAnswer {
        let events = try args.doses.map { try doseEvent($0) }
        switch args.model {
        case .instantaneous:
            let a = try Pharmacokinetics.assessCaffeineAtBedtime(events, bedtimeEpochSec: args.bedtimeEpochSec)
            return CaffeineAtBedtimeAnswer(
                residualMgAtBedtime: a.residualMgAtBedtime, totalDailyMg: a.totalDailyMg, riskTier: a.riskTier.rawValue,
                hoursSinceLastDose: a.hoursSinceLastDose, summary: a.summary, depotMgAtBedtime: nil,
                totalBodyMgAtBedtime: nil, clearBelowCautionEpochSec: nil,
                hasUnknownDose: events.contains { $0.doseUnknown },
                provenanceTier: PkCompoundCatalog.caffeine.provenance.sourceTier.rawValue, dosesLeftOut: nil)
        case .bateman:
            let a = try Pharmacokinetics.assessCaffeineAtBedtimeBateman(
                events, bedtimeEpochSec: args.bedtimeEpochSec, mealEpochsSec: args.mealEpochsSec ?? [],
                overrideHalfLifeHours: args.overrideHalfLifeHours)
            return CaffeineAtBedtimeAnswer(
                residualMgAtBedtime: a.base?.residualMgAtBedtime, totalDailyMg: a.base?.totalDailyMg,
                riskTier: a.base?.riskTier.rawValue, hoursSinceLastDose: a.base?.hoursSinceLastDose,
                summary: a.base?.summary ?? a.dosesLeftOut?.text ?? "",
                depotMgAtBedtime: a.depotMgAtBedtime, totalBodyMgAtBedtime: a.totalBodyMgAtBedtime,
                clearBelowCautionEpochSec: a.clearBelowCautionEpochSec, hasUnknownDose: a.hasUnknownDose,
                provenanceTier: a.provenanceTier.rawValue, dosesLeftOut: a.dosesLeftOut)
        }
    }

    /// `GooseDoseRecord` as the legacy `DoseEvent` the two caffeine assessments take. The same conversion
    /// `CoreBiohack.unsavedDoseEvent` makes for a draft dose that has not been saved.
    private static func doseEvent(_ record: GooseDoseRecord) throws -> DoseEvent {
        let quantity = DoseQuantity(record.amount, record.unit)
        let defaultHalfLife = PkCompoundCatalog.findByIdOrAlias(record.compoundId)?.halfLifeHours ?? 0.0
        let held = (quantity.family == .volume ? record.heldMg : nil).flatMap { $0.isFinite && $0 > 0 ? $0 : nil }
        let doseMg = quantity.family == .mass ? quantity.toCanonical() : (held ?? 0.0)
        let origin: DoseRouteOrigin = record.routeUnrecorded == true ? .omitted : .recorded(record.route ?? .oral)
        var ev = try DoseEvent(
            record.id, record.compoundId, record.compoundId,
            doseMg, record.takenAtEpochSec, defaultHalfLife,
            doseAmount: record.amount, doseUnit: record.unit, route: origin.recordedRoute ?? .oral,
            formulation: record.formulation ?? .immediateRelease, fedState: record.fedState ?? .auto,
            scheduleId: record.scheduleId, doseUnknown: (record.doseUnknown ?? false) || (record.unreadable == true),
            overrideHalfLifeHours: record.overrideHalfLifeHours,
            // An offset no place has is none, not a dose that stops the answer (`GooseDoseRecord.pkInput`).
            utcOffsetSeconds: record.utcOffsetSeconds.flatMap { abs($0) <= 64_800 ? $0 : nil },
            lotId: record.lotId ?? (held != nil ? "held" : nil),
            routeOrigin: origin)
        if record.unreadable == true {
            ev.unreadable = UnreadableDose(amount: record.amount, unit: record.unit.rawValue)
        }
        return ev
    }

    // MARK: - pk.caffeineOnBoard

    struct CaffeineOnBoardArgs: Decodable {
        let spec: SpecArgs
        /// The doses the caller holds; the core keeps the caffeine ones of the 72 h before `atEpochSec`.
        let doses: [GooseDoseRecord]
        let mealEpochsSec: [Int64]?
        let atEpochSec: Int64
        let bodyWeightKg: Double?
        let bodySex: String?
    }

    struct CaffeineOnBoardAnswer: Encodable {
        let activeMg: Double
        let specId: String
        let halfLifeHours: Double?
    }

    /// `GoosePkSampling.caffeineMg`, the same function `biohack.caffeineOnBoard` calls: caffeine on board at an
    /// instant, from the doses of the 72 h before it, with the wearer's own caffeine spec.
    private static func caffeineOnBoard(_ args: CaffeineOnBoardArgs) throws -> CaffeineOnBoardAnswer {
        let spec = try args.spec.resolved()
        let mg = try GoosePkSampling.caffeineMg(at: args.atEpochSec,
                                                doses: try args.doses.map { try $0.pkInput() },
                                                meals: args.mealEpochsSec ?? [], spec: spec,
                                                bodyContext: body(args.bodyWeightKg, args.bodySex))
        return CaffeineOnBoardAnswer(activeMg: mg, specId: spec.id, halfLifeHours: spec.halfLifeHours)
    }

    // MARK: - pk.levels

    struct LevelsArgs: Decodable {
        let spec: SpecArgs
        let doses: [GooseDoseRecord]
        /// The instants to read, ascending. One of them is "the level at a moment"; a span's worth is the series a
        /// band draws. The whole series comes back in one answer; nobody asks once for each point.
        let epochsSec: [Int64]
        let mealEpochsSec: [Int64]?
        /// Also return the compound's peak over `[historyStartEpochSec, historyEndEpochSec]` (`GoosePkSampling.historyPeak`).
        let historyStartEpochSec: Int64?
        let historyEndEpochSec: Int64?
        let bodyWeightKg: Double?
        let bodySex: String?
        let legacyDefaultRouteKinetics: Bool?
    }

    struct LevelsAnswer: Encodable {
        let compoundId: String
        /// `A_central` at each of `epochsSec`, in the unit `displayUnitLabel` names.
        let central: [Double]
        /// Depot plus central where the model has both; the same as `central` where it has not.
        let total: [Double]
        let displayUnitLabel: String
        let historyPeak: Double?
        let dosesLeftOut: DosesLeftOut?
    }

    private static func levels(_ args: LevelsArgs) throws -> LevelsAnswer {
        if args.epochsSec.count > 1 {
            for i in 1..<args.epochsSec.count {
                try pkRequire(args.epochsSec[i] >= args.epochsSec[i - 1], "epochsSec must be sorted ascending")
            }
        }
        let spec = try args.spec.resolved()
        let bodyContext = body(args.bodyWeightKg, args.bodySex)
        let meals = args.mealEpochsSec ?? []
        let (doses, leftOut) = try usable(args.doses, of: spec)
        let solved: (central: [Double], total: [Double])
        if args.legacyDefaultRouteKinetics == true {
            switch spec.model {
            case .bateman1Comp, .bimodalRelease:
                let resolved = try doses.compactMap {
                    try PkSolver.resolveDoseKinetics(spec, $0, mealEpochsSec: meals, routeKineticsMode: .legacyDefaultModel)
                }
                solved = try PkSolver.evaluateSuperpositionSeries(resolved, args.epochsSec)
            default:
                solved = try GoosePkSampling.levels(spec, doses, at: args.epochsSec, meals: meals, bodyContext: bodyContext)
            }
        } else {
            solved = try GoosePkSampling.levels(spec, doses, at: args.epochsSec, meals: meals, bodyContext: bodyContext)
        }
        let peak: Double?
        if let start = args.historyStartEpochSec, let end = args.historyEndEpochSec {
            peak = try GoosePkSampling.historyPeak(spec, doses, start: start, end: end, meals: meals, bodyContext: bodyContext)
        } else {
            peak = nil
        }
        return LevelsAnswer(compoundId: spec.id, central: solved.central, total: solved.total,
                            displayUnitLabel: GoosePkSampling.displayUnitLabel(spec), historyPeak: peak,
                            dosesLeftOut: leftOut)
    }

    // MARK: - pk.curve

    struct CurveArgs: Decodable {
        struct Interval: Decodable, Sendable, Equatable {
            let start: Int64
            let end: Int64
        }
        let window: Interval?
        let plotEndEpochSec: Int64?
        let spec: SpecArgs
        let doses: [GooseDoseRecord]
        let startEpochSec: Int64
        let endEpochSec: Int64
        let stepSec: Int64?
        let mealEpochsSec: [Int64]?
        let bodyWeightKg: Double?
        let bodySex: String?
        /// Absent: the compound's own clearance threshold. `false`: no clear-below time at all. A number: that
        /// threshold. The three are kept apart here as `PkThresholdOption` keeps them apart in the engine (D34 B2).
        let clearBelowThresholdCanonical: ClearBelow?
        let legacyDefaultRouteKinetics: Bool?

        enum ClearBelow: Decodable {
            case none
            case value(Double)

            init(from decoder: Decoder) throws {
                let container = try decoder.singleValueContainer()
                if let flag = try? container.decode(Bool.self), flag == false {
                    self = .none
                } else {
                    self = .value(try container.decode(Double.self))
                }
            }

            var option: PkThresholdOption {
                switch self {
                case .none: .none
                case .value(let v): .value(v)
                }
            }
        }
    }

    /// `PkCurveResult`, whole: one of five kinds, named by `kind`, with every field of that kind. The series comes
    /// back in one answer.
    struct CurveAnswer: Encodable {
        let kind: String
        let compoundId: String
        let dosesLeftOut: DosesLeftOut?
        var window: PkEngine.Window?
        var plot: [Double]?
        var systemicMass: SystemicMass?
        var ethanolBac: EthanolBac?
        var saturationTimeline: Saturation?
        var nonKinetic: NonKinetic?
        var phaseEnvelope: PhaseEnvelope?

        struct SamplePoint: Encodable {
            let epochSec: Int64
            let centralCanonical: Double
            let totalCanonical: Double
            let isProjected: Bool
            let centralLowCanonical: Double?
            let centralHighCanonical: Double?

            init(_ p: PkSamplePoint) {
                epochSec = p.epochSec
                centralCanonical = p.centralCanonical
                totalCanonical = p.totalCanonical
                isProjected = p.isProjected
                centralLowCanonical = p.centralLowCanonical
                centralHighCanonical = p.centralHighCanonical
            }
        }

        struct SteadyState: Encodable {
            let intervalHours: Double
            let accumulationRatio: Double
            let steadyStateTmaxHours: Double
            let steadyStateTroughCanonical: Double
            let steadyStatePeakCanonical: Double
            let hoursTo90Pct: Double
            let hoursTo95Pct: Double
            let hoursTo97Pct: Double
            let exactWashoutHoursTo3Pct: Double
            let currentFractionOfSteadyStatePeak: Double?

            init(_ s: SteadyStateSummary) {
                intervalHours = s.intervalHours
                accumulationRatio = s.accumulationRatio
                steadyStateTmaxHours = s.steadyStateTmaxHours
                steadyStateTroughCanonical = s.steadyStateTroughCanonical
                steadyStatePeakCanonical = s.steadyStatePeakCanonical
                hoursTo90Pct = s.hoursTo90Pct
                hoursTo95Pct = s.hoursTo95Pct
                hoursTo97Pct = s.hoursTo97Pct
                exactWashoutHoursTo3Pct = s.exactWashoutHoursTo3Pct
                currentFractionOfSteadyStatePeak = s.currentFractionOfSteadyStatePeak
            }
        }

        struct SystemicMass: Encodable {
            let displayUnit: DoseUnit
            let points: [SamplePoint]
            let peakCanonical: Double
            let clearBelowThresholdEpochSec: Int64?
            let steadyStateEstimate: SteadyState?
            let hasUnknownDose: Bool
            let provenanceTier: String
            let clearBelowLowEpochSec: Int64?
            let clearBelowHighEpochSec: Int64?
            let halfLifeRangeLowHours: Double?
            let halfLifeRangeHighHours: Double?
            let isRibbonCollapsed: Bool
        }

        struct EthanolPoint: Encodable {
            let epochSec: Int64
            let zeroOrderGdL: Double
            let michaelisMentenGdL: Double
            let mmLowGdL: Double?
            let mmHighGdL: Double?
        }

        struct EthanolBac: Encodable {
            let points: [EthanolPoint]
            let peakZeroOrderBacGdL: Double
            let peakMichaelisMentenBacGdL: Double
            let zeroOrderClearedByEpochSec: Int64?
            let michaelisMentenClearedByEpochSec: Int64?
            let clearedByEpochSec: Int64?
            let disclaimer: String
            let hasUnknownDose: Bool
            let clearedByFastEpochSec: Int64?
            let clearedBySlowEpochSec: Int64?
        }

        struct Saturation: Encodable {
            struct DayFraction: Encodable { let dayIso: String; let fraction: Double }
            let dailySaturationFraction: [DayFraction]
            let currentSaturationPct: Double
            let estimatedWashoutDays: Int
            let hasUnknownDose: Bool
        }

        struct NonKinetic: Encodable {
            let reason: String
            let linkedBiomarkerKey: String?
            let linkedTelemetry: String?
            let absorptionWindowLowHours: Double?
            let absorptionWindowHighHours: Double?
            let halfLifeHours: Double?
        }

        struct PhaseEnvelope: Encodable {
            let points: [SamplePoint]
            let peakIntensity: Double
            let onsetNominalEpochSec: Int64?
            let peakStartNominalEpochSec: Int64?
            let peakEndNominalEpochSec: Int64?
            let offsetEndFastEpochSec: Int64?
            let offsetEndNominalEpochSec: Int64?
            let offsetEndSlowEpochSec: Int64?
            let disclaimer: String
            let hasUnknownDose: Bool
        }

        init(_ result: PkCurveResult, leftOut: DosesLeftOut?) {
            compoundId = result.compoundId
            dosesLeftOut = leftOut
            switch result {
            case .systemicMass(let c):
                kind = "systemicMass"
                systemicMass = SystemicMass(
                    displayUnit: c.displayUnit, points: c.points.map(SamplePoint.init), peakCanonical: c.peakCanonical,
                    clearBelowThresholdEpochSec: c.clearBelowThresholdEpochSec,
                    steadyStateEstimate: c.steadyStateEstimate.map(SteadyState.init), hasUnknownDose: c.hasUnknownDose,
                    provenanceTier: c.provenanceTier.rawValue, clearBelowLowEpochSec: c.clearBelowLowEpochSec,
                    clearBelowHighEpochSec: c.clearBelowHighEpochSec,
                    halfLifeRangeLowHours: c.halfLifeRangeHoursUsed?.lowerBound,
                    halfLifeRangeHighHours: c.halfLifeRangeHoursUsed?.upperBound,
                    isRibbonCollapsed: c.isRibbonCollapsed)
            case .ethanolBac(let c):
                kind = "ethanolBac"
                ethanolBac = EthanolBac(
                    points: c.points.map {
                        EthanolPoint(epochSec: $0.epochSec, zeroOrderGdL: $0.zeroOrderGdL,
                                     michaelisMentenGdL: $0.michaelisMentenGdL, mmLowGdL: $0.mmLowGdL,
                                     mmHighGdL: $0.mmHighGdL)
                    },
                    peakZeroOrderBacGdL: c.peakZeroOrderBacGdL, peakMichaelisMentenBacGdL: c.peakMichaelisMentenBacGdL,
                    zeroOrderClearedByEpochSec: c.zeroOrderClearedByEpochSec,
                    michaelisMentenClearedByEpochSec: c.michaelisMentenClearedByEpochSec,
                    clearedByEpochSec: c.clearedByEpochSec, disclaimer: c.disclaimer, hasUnknownDose: c.hasUnknownDose,
                    clearedByFastEpochSec: c.clearedByFastEpochSec, clearedBySlowEpochSec: c.clearedBySlowEpochSec)
            case .saturationTimeline(let c):
                kind = "saturationTimeline"
                saturationTimeline = Saturation(
                    dailySaturationFraction: c.dailySaturationFraction.map {
                        Saturation.DayFraction(dayIso: $0.dayIso, fraction: $0.fraction)
                    },
                    currentSaturationPct: c.currentSaturationPct, estimatedWashoutDays: c.estimatedWashoutDays,
                    hasUnknownDose: c.hasUnknownDose)
            case .nonKinetic(let c):
                kind = "nonKinetic"
                nonKinetic = NonKinetic(
                    reason: c.reason, linkedBiomarkerKey: c.linkedBiomarkerKey, linkedTelemetry: c.linkedTelemetry,
                    absorptionWindowLowHours: c.absorptionWindowHours?.lowerBound,
                    absorptionWindowHighHours: c.absorptionWindowHours?.upperBound, halfLifeHours: c.halfLifeHours)
            case .phaseEnvelope(let c):
                kind = "phaseEnvelope"
                phaseEnvelope = PhaseEnvelope(
                    points: c.points.map(SamplePoint.init), peakIntensity: c.peakIntensity,
                    onsetNominalEpochSec: c.onsetNominalEpochSec, peakStartNominalEpochSec: c.peakStartNominalEpochSec,
                    peakEndNominalEpochSec: c.peakEndNominalEpochSec, offsetEndFastEpochSec: c.offsetEndFastEpochSec,
                    offsetEndNominalEpochSec: c.offsetEndNominalEpochSec, offsetEndSlowEpochSec: c.offsetEndSlowEpochSec,
                    disclaimer: c.disclaimer, hasUnknownDose: c.hasUnknownDose)
            }
        }
    }

    /// `PkEngine.evaluateCurve`, the owner of a level, over `[startEpochSec, endEpochSec]`.
    private static func curve(_ args: CurveArgs) throws -> CurveAnswer {
        let spec = try args.spec.resolved()
        let (doses, leftOut) = try usable(args.doses, of: spec)
        let routeMode: PkRouteKineticsMode = args.legacyDefaultRouteKinetics == true ? .legacyDefaultModel : .routeAware
        let result = try PkEngine.evaluateCurve(
            compound: spec, doses: doses, startEpochSec: args.startEpochSec, endEpochSec: args.endEpochSec,
            stepSec: args.stepSec ?? 900, bodyContext: body(args.bodyWeightKg, args.bodySex),
            mealEpochsSec: args.mealEpochsSec ?? [],
            clearBelowThresholdCanonical: args.clearBelowThresholdCanonical?.option ?? .catalogDefault,
            routeKineticsMode: routeMode)
        var answer = CurveAnswer(result, leftOut: leftOut)
        // A missing strength gives no mass reading. A duration-only profile still has a known onset.
        let hasReading = leftOut == nil || doses.contains { !$0.doseUnknown }
            || (answer.phaseEnvelope != nil && !doses.isEmpty)
        if let interval = args.window, hasReading {
            answer.window = PkEngine.window(result, from: interval.start, through: interval.end)
        }
        if let end = args.plotEndEpochSec, hasReading {
            answer.plot = PkEngine.previewPlot(result, through: end)
        }
        return answer
    }

    // MARK: - pk.dosePreview

    struct DosePreviewArgs: Decodable {
        let spec: SpecArgs
        /// The doses already logged of this compound.
        let existingDoses: [GooseDoseRecord]
        /// The dose about to be logged; absent for the curve as it stands.
        let proposedDose: GooseDoseRecord?
        let mealEpochsSec: [Int64]?
        let startEpochSec: Int64
        let bedtimeEpochSec: Int64
        /// The unit the two series are in; absent, the compound's default dose unit.
        let displayUnit: DoseUnit?
        let steps: Int?
    }

    struct DosePreviewAnswer: Encodable {
        let compoundId: String
        let startEpochSec: Int64
        let horizonSec: Int64
        let displayUnit: DoseUnit
        let isKinetic: Bool
        let baseline: [Double]
        let projected: [Double]
        let bedtimeFraction: Double?
        let bedtimeBaselineDisplay: Double?
        let bedtimeTotalDisplay: Double?
        let bedtimeDeltaDisplay: Double?
        let bedtimeTotalCanonicalMg: Double?
        let dosesLeftOut: DosesLeftOut?
    }

    /// `GooseDosePreviewEngine.evaluate`, the same function `biohack.dosePreview` calls: the curve the capture sheet
    /// draws before and after the dose, and what each reads at bedtime.
    private static func dosePreview(_ args: DosePreviewArgs) throws -> DosePreviewAnswer {
        let spec = try args.spec.resolved()
        let unit = args.displayUnit ?? spec.defaultDose.unit
        let (existing, leftOutExisting) = try usable(args.existingDoses, of: spec)
        let proposedInput = try args.proposedDose.map { try $0.pkInput() }
        let proposed = proposedInput.flatMap { $0.measured(for: spec) }
        let preview = GooseDosePreviewEngine.evaluate(
            spec: spec, existingDoses: existing, proposedDose: proposed, mealEpochsSec: args.mealEpochsSec ?? [],
            startEpochSec: args.startEpochSec, bedtimeEpochSec: args.bedtimeEpochSec, displayUnit: unit,
            steps: args.steps ?? 48)
        // A proposed dose the engine cannot use is named beside the two series, as a stored one is.
        let leftOut = preview.dosesLeftOut ?? leftOutExisting
        return DosePreviewAnswer(
            compoundId: spec.id, startEpochSec: args.startEpochSec, horizonSec: preview.horizonSec,
            displayUnit: preview.displayUnit, isKinetic: preview.isKinetic, baseline: preview.baseline,
            projected: preview.projected, bedtimeFraction: preview.bedtimeFraction,
            bedtimeBaselineDisplay: preview.bedtimeBaselineDisplay, bedtimeTotalDisplay: preview.bedtimeTotalDisplay,
            bedtimeDeltaDisplay: preview.bedtimeDeltaDisplay, bedtimeTotalCanonicalMg: preview.bedtimeTotalCanonicalMg,
            dosesLeftOut: leftOut)
    }

    // MARK: - pk.steadyState

    struct SteadyStateArgs: Decodable {
        let compoundId: String?
        let doseCanonical: Double
        let bioavailability: Double
        let halfLifeHours: Double
        let timeToPeakHours: Double
        let intervalHours: Double
        let currentCentralCanonical: Double?
    }

    struct SteadyStateAnswer: Encodable {
        let intervalHours: Double
        let accumulationRatio: Double
        let steadyStateTmaxHours: Double
        let steadyStateTroughCanonical: Double
        let steadyStatePeakCanonical: Double
        let hoursTo90Pct: Double
        let hoursTo95Pct: Double
        let hoursTo97Pct: Double
        let exactWashoutHoursTo3Pct: Double
        let currentFractionOfSteadyStatePeak: Double?
    }

    /// `PkSteadyStateView.evaluate`, the same function `biohack.steadyState` calls.
    private static func steadyState(_ args: SteadyStateArgs) throws -> SteadyStateAnswer {
        let s = try PkSteadyStateView.evaluate(
            doseCanonical: args.doseCanonical, bioavailability: args.bioavailability, halfLifeHours: args.halfLifeHours,
            timeToPeakHours: args.timeToPeakHours, intervalHours: args.intervalHours,
            currentCentralCanonical: args.currentCentralCanonical)
        return SteadyStateAnswer(
            intervalHours: s.intervalHours, accumulationRatio: s.accumulationRatio,
            steadyStateTmaxHours: s.steadyStateTmaxHours, steadyStateTroughCanonical: s.steadyStateTroughCanonical,
            steadyStatePeakCanonical: s.steadyStatePeakCanonical, hoursTo90Pct: s.hoursTo90Pct,
            hoursTo95Pct: s.hoursTo95Pct, hoursTo97Pct: s.hoursTo97Pct,
            exactWashoutHoursTo3Pct: s.exactWashoutHoursTo3Pct,
            currentFractionOfSteadyStatePeak: s.currentFractionOfSteadyStatePeak)
    }

    // MARK: - pk.trialProtocolAdvice

    struct TrialProtocolAdviceArgs: Decodable {
        let compoundId: String
        let customSpec: PkCompoundSpec?
        let overrideHalfLifeHours: Double?
        /// Absent, 7 (the engine's default).
        let defaultWashoutDays: Int?
    }

    struct TrialProtocolAdviceAnswer: Encodable {
        let compoundId: String
        let recommendedWashoutDays: Int
        let exactWashoutHours: Double?
        let steadyStateRampDays: Int?
        let isTissueStored: Bool
        let isNonKinetic: Bool
        let rationale: String
    }

    /// `PkTrialProtocolAdvice.advise`, the same function `biohack.trialProtocolAdvice` calls.
    private static func trialProtocolAdvice(_ args: TrialProtocolAdviceArgs) throws -> TrialProtocolAdviceAnswer {
        let a = try PkTrialProtocolAdvice.advise(compoundId: args.compoundId, customSpec: args.customSpec,
                                                 overrideHalfLifeHours: args.overrideHalfLifeHours,
                                                 defaultWashoutDays: args.defaultWashoutDays ?? 7)
        return TrialProtocolAdviceAnswer(
            compoundId: a.compoundId, recommendedWashoutDays: a.recommendedWashoutDays,
            exactWashoutHours: a.exactWashoutHours, steadyStateRampDays: a.steadyStateRampDays,
            isTissueStored: a.isTissueStored, isNonKinetic: a.isNonKinetic, rationale: a.rationale)
    }

    // MARK: - pk.biometricOverlay

    struct BiometricOverlayArgs: Decodable {
        let spec: SpecArgs
        let confirmedDoses: [GooseDoseRecord]
        let dailyRhrBpm: [String: Double]?
        let dailyHrvMs: [String: Double]?
        let windowStartDayIso: String
        let windowEndDayIso: String
        let mealEpochsSec: [Int64]?
        let titrationMarkersByDay: [String: String]?
        let zone: GooseZoneRecord
        let legacyDefaultRouteKinetics: Bool?
    }

    struct BiometricOverlayAnswer: Encodable {
        struct DayPoint: Encodable {
            let dayIso: String
            let pkMeanCanonical: Double
            let pkPeakCanonical: Double
            let pkTroughCanonical: Double
            let restingHrBpm: Double?
            let hrvMs: Double?
            let titrationStepLabel: String?
        }

        let compoundId: String
        let days: [DayPoint]
        let preStartBaselineRhrBpm: Double?
        let recent14dMeanRhrBpm: Double?
        let deltaRhrBpm: Double?
        let preStartBaselineHrvMs: Double?
        let recent14dMeanHrvMs: Double?
        let deltaHrvMs: Double?
        let dosesLeftOut: DosesLeftOut?
    }

    /// `PkEngine.evaluateBiometricOverlay` over `[windowStartDayIso, windowEndDayIso]` in the caller's explicit zone.
    private static func biometricOverlay(_ args: BiometricOverlayArgs) throws -> BiometricOverlayAnswer {
        let spec = try args.spec.resolved()
        let (doses, leftOut) = try usable(args.confirmedDoses, of: spec)
        let routeMode: PkRouteKineticsMode = args.legacyDefaultRouteKinetics == true ? .legacyDefaultModel : .routeAware
        let s = try PkEngine.evaluateBiometricOverlay(
            compound: spec, confirmedDoses: doses, dailyRhrBpm: args.dailyRhrBpm ?? [:],
            dailyHrvMs: args.dailyHrvMs ?? [:], windowStartDayIso: args.windowStartDayIso,
            windowEndDayIso: args.windowEndDayIso, mealEpochsSec: args.mealEpochsSec ?? [],
            titrationMarkersByDay: args.titrationMarkersByDay ?? [:], zone: args.zone.pkZone,
            routeKineticsMode: routeMode)
        return BiometricOverlayAnswer(
            compoundId: s.compoundId,
            days: s.days.map {
                BiometricOverlayAnswer.DayPoint(
                    dayIso: $0.dayIso, pkMeanCanonical: $0.pkMeanCanonical, pkPeakCanonical: $0.pkPeakCanonical,
                    pkTroughCanonical: $0.pkTroughCanonical, restingHrBpm: $0.restingHrBpm, hrvMs: $0.hrvMs,
                    titrationStepLabel: $0.titrationStepLabel)
            },
            preStartBaselineRhrBpm: s.preStartBaselineRhrBpm, recent14dMeanRhrBpm: s.recent14dMeanRhrBpm,
            deltaRhrBpm: s.deltaRhrBpm, preStartBaselineHrvMs: s.preStartBaselineHrvMs,
            recent14dMeanHrvMs: s.recent14dMeanHrvMs, deltaHrvMs: s.deltaHrvMs, dosesLeftOut: leftOut)
    }

    // MARK: - pk.multiCompound24h & pk.multiCompoundSeries

    struct MultiCompoundChartAnswer: Encodable {
        struct Point: Encodable {
            let epochSec: Int64
            let value: Double
        }

        struct Series: Encodable {
            let compoundId: String
            let compoundName: String
            let displayUnit: DoseUnit?
            let peakValue: Double
            let points: [Point]
        }

        let yAxisMode: String
        let series: [Series]

        init(_ chart: PkMultiCompoundChartData) {
            yAxisMode = chart.yAxisMode.rawValue
            series = chart.series.map { s in
                Series(compoundId: s.compoundId, compoundName: s.compoundName, displayUnit: s.displayUnit,
                       peakValue: s.peakValue, points: s.points.map { Point(epochSec: $0.epochSec, value: $0.value) })
            }
        }
    }

    struct MultiCompound24hArgs: Decodable {
        struct Item: Decodable {
            let spec: SpecArgs
            let doses: [GooseDoseRecord]
        }

        let compounds: [Item]
        let startEpochSec: Int64
        let endEpochSec: Int64
        let stepSec: Int64?
        let mealEpochsSec: [Int64]?
        let bodyWeightKg: Double?
        let bodySex: String?
        let legacyDefaultRouteKinetics: Bool?
    }

    struct MultiCompound24hAnswer: Encodable {
        let curves: [CurveAnswer]
        let chart: MultiCompoundChartAnswer
    }

    private static func multiCompound24h(_ args: MultiCompound24hArgs) throws -> MultiCompound24hAnswer {
        let bodyContext = body(args.bodyWeightKg, args.bodySex)
        let meals = args.mealEpochsSec ?? []
        let step = args.stepSec ?? 900
        let routeMode: PkRouteKineticsMode = args.legacyDefaultRouteKinetics == true ? .legacyDefaultModel : .routeAware
        var curveAnswers: [CurveAnswer] = []
        var evaluated: [(PkCompoundSpec, PkCurveResult)] = []
        curveAnswers.reserveCapacity(args.compounds.count)
        evaluated.reserveCapacity(args.compounds.count)
        for item in args.compounds {
            let spec = try item.spec.resolved()
            let (doses, leftOut) = try usable(item.doses, of: spec)
            let result = try PkEngine.evaluateCurve(
                compound: spec, doses: doses, startEpochSec: args.startEpochSec, endEpochSec: args.endEpochSec,
                stepSec: step, bodyContext: bodyContext, mealEpochsSec: meals, routeKineticsMode: routeMode)
            curveAnswers.append(CurveAnswer(result, leftOut: leftOut))
            evaluated.append((spec, result))
        }
        return MultiCompound24hAnswer(
            curves: curveAnswers,
            chart: MultiCompoundChartAnswer(PkForecast.buildMultiCompoundSeries(evaluated)))
    }

    struct MultiCompoundSeriesArgs: Decodable {
        struct RawPoint: Decodable {
            let epochSec: Int64
            let value: Double
        }

        struct Item: Decodable {
            let compoundId: String
            let compoundName: String
            let kind: String
            let displayUnit: DoseUnit?
            let peak: Double?
            let points: [RawPoint]?
        }

        let evaluated: [Item]
    }

    private static func multiCompoundSeries(_ args: MultiCompoundSeriesArgs) throws -> MultiCompoundChartAnswer {
        let pairs: [(PkCompoundSpec, PkCurveResult)] = args.evaluated.map { item in
            let unit = item.displayUnit ?? .mg
            let stubSpec = PkCompoundSpec(
                id: item.compoundId, name: item.compoundName, category: .custom, defaultRoute: .oral,
                defaultFormulation: .immediateRelease, unitFamily: unit.family, defaultDose: DoseQuantity(1.0, unit),
                model: .homeostaticIntake(.init(absorptionWindowHours: nil, refusalReason: "series stub")),
                provenance: PkProvenance(sourceTier: .userCustom, citation: "series stub"),
                qualitativeNotes: "")
            let pts = item.points ?? []
            let curve: PkCurveResult
            switch item.kind {
            case "systemicMass":
                let samplePts = pts.map {
                    PkSamplePoint(epochSec: $0.epochSec, centralCanonical: $0.value, totalCanonical: $0.value,
                                  isProjected: false)
                }
                curve = .systemicMass(.init(
                    compoundId: item.compoundId, displayUnit: unit, points: samplePts,
                    peakCanonical: item.peak ?? 0.0, clearBelowThresholdEpochSec: nil, steadyStateEstimate: nil,
                    hasUnknownDose: false, provenanceTier: .userCustom))
            case "ethanolBac":
                let ethPts = pts.map {
                    EthanolSamplePoint(epochSec: $0.epochSec, zeroOrderGdL: $0.value, michaelisMentenGdL: $0.value)
                }
                curve = .ethanolBac(.init(
                    compoundId: item.compoundId, points: ethPts, peakZeroOrderBacGdL: item.peak ?? 0.0,
                    peakMichaelisMentenBacGdL: item.peak ?? 0.0, zeroOrderClearedByEpochSec: nil,
                    michaelisMentenClearedByEpochSec: nil, clearedByEpochSec: nil, disclaimer: "",
                    hasUnknownDose: false))
            case "phaseEnvelope":
                let phasePts = pts.map {
                    PkSamplePoint(epochSec: $0.epochSec, centralCanonical: $0.value, totalCanonical: $0.value,
                                  isProjected: false)
                }
                curve = .phaseEnvelope(.init(
                    compoundId: item.compoundId, points: phasePts, peakIntensity: item.peak ?? 0.0,
                    onsetNominalEpochSec: nil, peakStartNominalEpochSec: nil, peakEndNominalEpochSec: nil,
                    offsetEndFastEpochSec: nil, offsetEndNominalEpochSec: nil, offsetEndSlowEpochSec: nil))
            default:
                curve = .nonKinetic(.init(compoundId: item.compoundId, reason: "excluded"))
            }
            return (stubSpec, curve)
        }
        return MultiCompoundChartAnswer(PkForecast.buildMultiCompoundSeries(pairs))
    }

    // MARK: - pk.recommendedLookback

    struct RecommendedLookbackArgs: Decodable {
        let maxHalfLifeHours: Double
    }

    struct RecommendedLookbackAnswer: Encodable {
        let lookbackSec: Int64
    }

    private static func recommendedLookback(_ args: RecommendedLookbackArgs) throws -> RecommendedLookbackAnswer {
        RecommendedLookbackAnswer(lookbackSec: try PkSteadyState.recommendedLookbackSec(maxHalfLifeHours: args.maxHalfLifeHours))
    }
}
