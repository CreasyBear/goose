import Foundation
import GooseBiohack

/// The PK sampling every snapshot shares, ported from the Kotlin field builder (`PkFieldBuilder`, `PkSnapshotLoader`).
public enum GoosePkSampling {
    /// `FIELD_SAMPLE_COUNT`: every stream, river and channel has 512 samples.
    public static let sampleCount = 512
    public static let daySeconds: Int64 = 86_400
    /// Nominal spacing of a day stream, `86_400 / 511` s. The sample epochs themselves are whole seconds (below).
    public static let dayStepSec = 86_400.0 / 511.0

    /// Kotlin `windowStart + (idx * span) / (FIELD_SAMPLE_COUNT - 1)`: whole-second epochs, 169 or 170 s apart for a day.
    public static func sampleEpochs(start: Int64, span: Int64 = daySeconds, count: Int = sampleCount) -> [Int64] {
        (0..<count).map { start + Int64($0) * span / Int64(count - 1) }
    }

    /// `PkCompoundCatalog.spec`.
    package static func resolveSpec(
        _ idOrAlias: String,
        customCompounds: [PkCompoundSpec] = [],
        compoundOverrides: [PkCompoundOverride] = []
    ) -> PkCompoundSpec? {
        PkCompoundCatalog.spec(idOrAlias, customCompounds: customCompounds, overrides: compoundOverrides)
    }

    /// Doses grouped by resolved catalog/custom id in first-seen order, breaking equal first-seen timestamp ties by
    /// resolved canonical id (UTF-16 order): unknown doses, unknown compounds, unit-family mismatches and non-positive
    /// amounts are dropped.
    public static func groupByCompound(
        _ doses: [PkDoseInput],
        customCompounds: [PkCompoundSpec] = [],
        compoundOverrides: [PkCompoundOverride] = []
    ) -> [(spec: PkCompoundSpec, doses: [PkDoseInput])] {
        var order: [(id: String, at: Int64)] = []
        var groups: [String: (PkCompoundSpec, [PkDoseInput])] = [:]
        var specCache: [String: PkCompoundSpec?] = [:]
        for dose in doses where !dose.doseUnknown {
            let resolved: PkCompoundSpec?
            if let hit = specCache[dose.compoundId] {
                resolved = hit
            } else {
                let s = resolveSpec(dose.compoundId, customCompounds: customCompounds, compoundOverrides: compoundOverrides)
                specCache[dose.compoundId] = s
                resolved = s
            }
            guard let spec = resolved, let dose = dose.measured(for: spec), dose.quantity.toCanonical() > 0 else { continue }
            if groups[spec.id] == nil {
                order.append((spec.id, dose.takenAtEpochSec))
                groups[spec.id] = (spec, [])
            }
            groups[spec.id]!.1.append(dose)
        }
        var runStart = 0
        while runStart < order.count {
            var runEnd = runStart + 1
            while runEnd < order.count, order[runEnd].at == order[runStart].at { runEnd += 1 }
            if runEnd - runStart > 1 {
                order[runStart..<runEnd].sort { $0.id.utf16.lexicographicallyPrecedes($1.id.utf16) }
            }
            runStart = runEnd
        }
        return order.map { (groups[$0.id]!.0, groups[$0.id]!.1) }
    }

    /// Every dose of each compound, usable or not, by resolved id. `groupByCompound` keeps only the doses a level can be made
    /// of; an answer that says what it left out needs both (`PkCompoundSpec.usable`).
    static func allByCompound(
        _ doses: [PkDoseInput],
        customCompounds: [PkCompoundSpec] = [],
        compoundOverrides: [PkCompoundOverride] = []
    ) -> [String: [PkDoseInput]] {
        var out: [String: [PkDoseInput]] = [:]
        var specCache: [String: PkCompoundSpec?] = [:]
        for dose in doses {
            let resolved: PkCompoundSpec?
            if let hit = specCache[dose.compoundId] {
                resolved = hit
            } else {
                let s = resolveSpec(dose.compoundId, customCompounds: customCompounds, compoundOverrides: compoundOverrides)
                specCache[dose.compoundId] = s
                resolved = s
            }
            guard let spec = resolved else { continue }
            out[spec.id, default: []].append(dose)
        }
        return out
    }

    /// Full lookback `[windowStart - max(45d, 6 * t½)]` so weekly/monthly depot compounds never cold-start.
    public static func recommendedWindowLookbackStart(specs: [PkCompoundSpec], windowStart: Int64) -> Int64 {
        let maxT12 = specs.compactMap(\.halfLifeHours).max() ?? 24.0
        let lookback = (try? PkSteadyState.recommendedLookbackSec(maxHalfLifeHours: maxT12)) ?? (45 * daySeconds)
        return windowStart < Int64.min + lookback ? .min : windowStart - lookback
    }

    /// Models the day field draws (`isKineticModelSupported`).
    public static func isDrawn(_ spec: PkCompoundSpec) -> Bool {
        switch spec.model {
        case .bateman1Comp, .bimodalRelease, .saturableEthanol, .phaseEnvelope: true
        case .tissueSaturation, .homeostaticIntake, .tissueStore: false
        }
    }

    /// `displayUnitLabelFor`: the unit a channel's raw samples are in. The engine solves in mg, mL or IU whatever unit
    /// the compound is dosed in, so this is that unit and never the usual dose's: 0.25 mg on board of a compound dosed
    /// in µg reads `0.25 mg`. `doseUnitLevel` is the same level in the unit the wearer doses it in.
    public static func displayUnitLabel(_ spec: PkCompoundSpec) -> String {
        switch spec.model {
        case .saturableEthanol: "g/dL"
        case .phaseEnvelope: "%"
        default: spec.unitFamily.canonicalUnit.symbol
        }
    }

    /// One of this engine's levels in the unit the wearer doses the compound in: 0.25 mg on board of a compound dosed in
    /// µg is `(250, "µg")`. A blood-alcohol level and a phase intensity have no dose unit and come back unchanged.
    public static func doseUnitLevel(_ level: Double, _ spec: PkCompoundSpec) -> (value: Double, unitLabel: String) {
        switch spec.model {
        case .saturableEthanol, .phaseEnvelope:
            return (level, displayUnitLabel(spec))
        default:
            let unit = spec.defaultDose.unit
            return (level / unit.toCanonicalFactor, unit.symbol)
        }
    }

    /// `PkSnapshotLoader.compound24hLookbackStartSec`: how far back a dose still shapes a 24 h window.
    public static func lookbackStart(_ spec: PkCompoundSpec, windowStart: Int64) -> Int64 {
        let seconds: Int64
        switch spec.model {
        case .bateman1Comp(let m):
            let t12 = m.halfLifeHours
            let steadyLookback = (try? PkSteadyState.recommendedLookbackSec(maxHalfLifeHours: t12)) ?? (45 * daySeconds)
            seconds = max(steadyLookback, Int64(ceil(max(86_400.0, 10.0 * t12 * 3_600.0))))
        case .bimodalRelease(let m):
            seconds = Int64(ceil(max(86_400.0, (m.erLagHours + m.erDurationHours + 10.0 * m.halfLifeHours) * 3_600.0)))
        case .saturableEthanol: seconds = 48 * 3_600
        case .phaseEnvelope(let m): seconds = Int64(ceil(max(86_400.0, (m.totalMaxMin + m.afterEffectsMaxMin) * 60.0)))
        case .tissueSaturation: return .min
        case .homeostaticIntake, .tissueStore: seconds = 0
        }
        return windowStart < Int64.min + seconds ? .min : windowStart - seconds
    }

    /// The compound's level at each of `epochs` (sorted): Bateman/bimodal central amount through the engine's own
    /// superposition (`PkSolver`, exact at every epoch); ethanol BAC (Michaelis-Menten, g/dL) and phase-envelope intensity
    /// (%) interpolated from the engine curve. Also returns the total-body amount where the model has one.
    ///
    /// `bodyContext` reaches only the ethanol model (Widmark volume and Holford clearance); every other model ignores
    /// it. The default is the engine's own default, so a caller that passes none gets the answer it always got.
    public static func levels(_ spec: PkCompoundSpec, _ doses: [PkDoseInput], at epochs: [Int64], meals: [Int64],
                       bodyContext: PkBodyContext = .standard) throws
        -> (central: [Double], total: [Double]) {
        let zero = [Double](repeating: 0, count: epochs.count)
        guard !doses.isEmpty, let first = epochs.first, let last = epochs.last else { return (zero, zero) }
        switch spec.model {
        case .bateman1Comp, .bimodalRelease:
            let resolved = try doses.compactMap { try PkSolver.resolveDoseKinetics(spec, $0, mealEpochsSec: meals) }
            return try PkSolver.evaluateSuperpositionSeries(resolved, epochs)
        case .saturableEthanol, .phaseEnvelope:
            let curve = try PkEngine.evaluateCurve(compound: spec, doses: doses, startEpochSec: first, endEpochSec: last, stepSec: 300,
                                                   bodyContext: bodyContext, mealEpochsSec: meals,
                                                   clearBelowThresholdCanonical: .none)
            let points: [(Int64, Double)]
            switch curve {
            case .ethanolBac(let c): points = c.points.map { ($0.epochSec, $0.michaelisMentenGdL) }
            case .phaseEnvelope(let c): points = c.points.map { ($0.epochSec, $0.centralCanonical * 100.0) }
            default: points = []
            }
            let values = interpolate(points, at: epochs)
            return (values, values)
        default:
            return (zero, zero)
        }
    }

    /// Linear interpolation of a sorted `(epoch, value)` curve; 0 outside it.
    static func interpolate(_ points: [(Int64, Double)], at epochs: [Int64]) -> [Double] {
        guard !points.isEmpty else { return [Double](repeating: 0, count: epochs.count) }
        var j = 0
        return epochs.map { t in
            while j + 1 < points.count && points[j + 1].0 <= t { j += 1 }
            if t < points[0].0 || t > points[points.count - 1].0 { return 0 }
            if j + 1 >= points.count || points[j].0 == t { return points[j].1 }
            let (t0, v0) = points[j], (t1, v1) = points[j + 1]
            return v0 + (v1 - v0) * Double(t - t0) / Double(t1 - t0)
        }
    }

    /// `evaluateHistoryPeak`: the compound's peak over `[start, end]` at 15-minute steps, in its channel unit.
    package static func historyPeak(_ spec: PkCompoundSpec, _ doses: [PkDoseInput], start: Int64, end: Int64, meals: [Int64],
                            bodyContext: PkBodyContext = .standard) throws -> Double {
        if doses.isEmpty || end < start { return 0 }
        switch try PkEngine.evaluateCurve(compound: spec, doses: doses, startEpochSec: start, endEpochSec: end, stepSec: 900,
                                          bodyContext: bodyContext, mealEpochsSec: meals,
                                          clearBelowThresholdCanonical: .none) {
        case .systemicMass(let c): return c.peakCanonical
        case .ethanolBac(let c): return c.peakMichaelisMentenBacGdL
        case .phaseEnvelope(let c): return c.peakIntensity * 100.0
        default: return 0
        }
    }

    /// Kotlin `TodayTimeStreamEngine.evaluateCaffeineAtEpochMg`: caffeine central amount at `epoch` from the doses of the
    /// 72 h before it, never negative.
    ///
    /// `spec` is the wearer's own caffeine spec — `resolveSpec` with their custom compounds and half-life overrides
    /// applied — not the catalog entry. Passing the catalog entry here is what made Today's headline disagree with the
    /// `substances` on-board figure for anyone with an override (Gate 1 P0-7), so the parameter has no default.
    ///
    /// `bodyContext` is threaded for the one-body rule; caffeine's Bateman model does not read it, so it cannot move
    /// this number today.
    public static func caffeineMg(at epoch: Int64, doses: [PkDoseInput], meals: [Int64],
                                  spec: PkCompoundSpec, bodyContext: PkBodyContext = .standard) throws -> Double {
        let catalogId = PkCompoundCatalog.caffeine.id
        let active = doses.filter {
            !$0.doseUnknown && PkCompoundCatalog.findByIdOrAlias($0.compoundId)?.id == catalogId
                && $0.measured(for: spec) != nil && $0.takenAtEpochSec >= epoch - caffeineLookbackSec
                && $0.takenAtEpochSec <= epoch
        }
        if active.isEmpty { return 0 }
        guard case .systemicMass(let curve) = try PkEngine.evaluateCurve(compound: spec, doses: active, startEpochSec: epoch,
                                                                         endEpochSec: epoch + 60, stepSec: 60,
                                                                         bodyContext: bodyContext, mealEpochsSec: meals),
              let mg = curve.points.first?.centralCanonical, mg.isFinite else { return 0 }
        return max(0, mg)
    }

    /// `CAFFEINE_LOOKBACK_SEC`.
    public static let caffeineLookbackSec: Int64 = 72 * 3_600
}

extension Array where Element == Double {
    var floats: Float32Samples { Float32Samples(self) }
}

/// One compound's modelled level over an arbitrary set of instants, for the screens that draw a single lane (the 36 h
/// timeline band, the overnight clearance strip).
///
/// Both of those used to call `PkSolver` from the view layer, resolving ids against the catalog alone, which lost the
/// wearer's own compounds and half-life overrides (Gate 1 P0-1). This is the one Core entry point they share.
public enum GooseCompoundLevels {
    /// Whether the engine has a decay curve for this compound at all.
    public static func isKinetic(_ spec: PkCompoundSpec) -> Bool {
        switch spec.model {
        case .bateman1Comp, .bimodalRelease: true
        default: false
        }
    }

    /// The level of `compoundId` at each of `epochs`, in `GoosePkSampling.displayUnitLabel`, from the wearer's own logged
    /// doses. `nil` when the compound is unknown, has no kinetic model, or has no usable dose: a screen draws nothing
    /// rather than a flat line.
    public static func levels(compoundId: String, doses: [GooseDoseRecord], compounds: GooseCompoundResolver,
                              meals: [Int64], at epochs: [Int64]) -> (spec: PkCompoundSpec, levels: [Double])? {
        guard let spec = compounds.spec(compoundId), isKinetic(spec), !epochs.isEmpty else { return nil }
        let mine = doses.filter { compounds.canonicalId($0.compoundId) == spec.id && $0.doseUnknown != true }
        let inputs = mine.compactMap { try? $0.pkInput().measured(for: spec) }
        guard !inputs.isEmpty, let values = try? GoosePkSampling.levels(spec, inputs, at: epochs, meals: meals).central,
              values.contains(where: { $0 > 0 }) else { return nil }
        return (spec, values)
    }
}
