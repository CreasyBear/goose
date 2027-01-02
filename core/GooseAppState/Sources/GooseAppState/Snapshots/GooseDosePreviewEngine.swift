import Foundation
import GooseBiohack

/// The "what this dose adds" preview the capture sheet draws: the wearer's current curve, the curve with the dose they
/// are about to log, and what each reads at bedtime.
///
/// This lived inside the capture sheet as a private `evaluateRealCurve`, which made it the second place in the app
/// that ran a `PkSolver` superposition and the only one that did it from a view (Gate 1 P0-1). It is Core's answer
/// now, and the sheet draws it.
public enum GooseDosePreviewEngine {
    /// Both curves over the preview horizon, in `displayUnit`, plus the bedtime readings.
    ///
    /// `isKinetic` is false for a compound the engine has no curve for (a tissue store, a homeostatic intake): the
    /// series are empty and every bedtime number is `nil`, so the sheet says there is no curve rather than drawing a
    /// flat one.
    public struct CurvePreview: Codable, Equatable, Sendable, ExplicitNullEncoding {
        public var baseline: [Double]
        public var projected: [Double]
        /// Where bedtime falls across the horizon, 0 to 1; `nil` when bedtime is outside it.
        public var bedtimeFraction: Double?
        public var bedtimeBaselineDisplay: Double?
        public var bedtimeTotalDisplay: Double?
        public var bedtimeDeltaDisplay: Double?
        /// The bedtime total in canonical mg, for a mass compound only.
        public var bedtimeTotalCanonicalMg: Double?
        public var displayUnit: DoseUnit
        public var isKinetic: Bool
        /// The horizon the two series span, in seconds from `startEpochSec`.
        public var horizonSec: Int64
        /// The doses that are in neither curve, the one about to be logged among them: every figure here is without them.
        public var dosesLeftOut: DosesLeftOut?

        public init(baseline: [Double], projected: [Double], bedtimeFraction: Double?,
                    bedtimeBaselineDisplay: Double?, bedtimeTotalDisplay: Double?, bedtimeDeltaDisplay: Double?,
                    bedtimeTotalCanonicalMg: Double?, displayUnit: DoseUnit, isKinetic: Bool, horizonSec: Int64,
                    dosesLeftOut: DosesLeftOut? = nil) {
            self.dosesLeftOut = dosesLeftOut
            self.baseline = baseline
            self.projected = projected
            self.bedtimeFraction = bedtimeFraction
            self.bedtimeBaselineDisplay = bedtimeBaselineDisplay
            self.bedtimeTotalDisplay = bedtimeTotalDisplay
            self.bedtimeDeltaDisplay = bedtimeDeltaDisplay
            self.bedtimeTotalCanonicalMg = bedtimeTotalCanonicalMg
            self.displayUnit = displayUnit
            self.isKinetic = isKinetic
            self.horizonSec = horizonSec
        }

        /// The honest empty preview: this compound has no curve to draw.
        public static func noCurve(displayUnit: DoseUnit, horizonSec: Int64) -> CurvePreview {
            CurvePreview(baseline: [], projected: [], bedtimeFraction: nil, bedtimeBaselineDisplay: nil,
                         bedtimeTotalDisplay: nil, bedtimeDeltaDisplay: nil, bedtimeTotalCanonicalMg: nil,
                         displayUnit: displayUnit, isKinetic: false, horizonSec: horizonSec)
        }
    }

    /// The horizon the preview spans: bedtime plus four hours, clamped to 12–24 h.
    package static func horizonSec(startEpochSec: Int64, bedtimeEpochSec: Int64) -> Int64 {
        let bedOffsetHours = Double(bedtimeEpochSec - startEpochSec) / 3_600.0
        let hours = max(12.0, min(24.0, (bedOffsetHours > 0 ? bedOffsetHours : 8.0) + 4.0))
        return Int64((hours * 3_600.0).rounded())
    }

    public static func evaluate(spec: PkCompoundSpec, existingDoses: [PkDoseInput], proposedDose: PkDoseInput?,
                                mealEpochsSec: [Int64], startEpochSec: Int64, bedtimeEpochSec: Int64,
                                displayUnit: DoseUnit, steps: Int = 48) -> CurvePreview {
        let horizon = horizonSec(startEpochSec: startEpochSec, bedtimeEpochSec: bedtimeEpochSec)
        let none = CurvePreview.noCurve(displayUnit: displayUnit, horizonSec: horizon)
        switch spec.model {
        case .bateman1Comp, .bimodalRelease: break
        default: return none
        }
        let unitFactor = max(displayUnit.toCanonicalFactor, 1e-9)
        let count = max(steps, 2)
        let epochs: [Int64] = (0...count).map { i in
            startEpochSec + Int64((Double(i) / Double(count) * Double(horizon)).rounded())
        }
        let validExisting = spec.usable(existingDoses).doses
        let (combined, leftOut) = spec.usable(existingDoses + [proposedDose].compactMap { $0 }.filter { $0.doseUnknown || $0.quantity.amount > 0 })
        guard let resolvedBase = try? validExisting.compactMap({
                  try PkSolver.resolveDoseKinetics(spec, $0, mealEpochsSec: mealEpochsSec)
              }),
              let resolvedProj = try? combined.compactMap({
                  try PkSolver.resolveDoseKinetics(spec, $0, mealEpochsSec: mealEpochsSec)
              }),
              let baseCanonical = try? PkSolver.evaluateSuperpositionSeries(resolvedBase, epochs).central,
              let projCanonical = try? PkSolver.evaluateSuperpositionSeries(resolvedProj, epochs).central else {
            return none
        }
        let bedInHorizon = bedtimeEpochSec >= startEpochSec && bedtimeEpochSec <= startEpochSec + horizon
        let bedFraction = bedInHorizon ? Double(bedtimeEpochSec - startEpochSec) / Double(max(horizon, 1)) : nil
        let bedBaseCanonical = bedInHorizon
            ? ((try? PkSolver.evaluateSuperpositionSeries(resolvedBase, [bedtimeEpochSec]).central.first) ?? 0) : nil
        let bedProjCanonical = bedInHorizon
            ? ((try? PkSolver.evaluateSuperpositionSeries(resolvedProj, [bedtimeEpochSec]).central.first) ?? 0) : nil
        let bedBaseDisplay = bedBaseCanonical.map { $0 / unitFactor }
        let bedProjDisplay = bedProjCanonical.map { $0 / unitFactor }
        return CurvePreview(
            baseline: baseCanonical.map { $0 / unitFactor },
            projected: projCanonical.map { $0 / unitFactor },
            bedtimeFraction: bedFraction,
            bedtimeBaselineDisplay: bedBaseDisplay,
            bedtimeTotalDisplay: bedProjDisplay,
            bedtimeDeltaDisplay: bedProjDisplay.flatMap { p in bedBaseDisplay.map { max(0, p - $0) } },
            bedtimeTotalCanonicalMg: spec.unitFamily == .mass ? bedProjCanonical : nil,
            displayUnit: displayUnit, isKinetic: true, horizonSec: horizon, dosesLeftOut: leftOut)
    }
}
