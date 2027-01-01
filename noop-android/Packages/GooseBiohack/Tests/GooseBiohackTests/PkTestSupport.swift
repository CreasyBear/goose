import Foundation
@testable import GooseBiohack
import Testing

// Shared helpers for the PK ports of the `biohack-core` JVM tests.

func near(_ actual: Double, _ expected: Double, _ tolerance: Double) -> Bool { abs(actual - expected) <= tolerance }

func dose(_ id: String, _ compoundId: String, _ amount: Double, _ unit: DoseUnit, _ takenAt: Int64, route: Route = .oral,
          formulation: Formulation = .immediateRelease, fedState: FedState = .auto, doseUnknown: Bool = false,
          overrideHalfLifeHours: Double? = nil, scheduleId: String? = nil) throws -> PkDoseInput {
    try PkDoseInput(id: id, compoundId: compoundId, quantity: DoseQuantity(amount, unit), takenAtEpochSec: takenAt, route: route,
                    formulation: formulation, fedState: fedState, doseUnknown: doseUnknown,
                    overrideHalfLifeHours: overrideHalfLifeHours, scheduleId: scheduleId)
}

func resolveAll(_ spec: PkCompoundSpec, _ doses: [PkDoseInput], meals: [Int64] = []) throws -> [PkSolver.ResolvedDoseKinetics] {
    try doses.compactMap { try PkSolver.resolveDoseKinetics(spec, $0, mealEpochsSec: meals) }
}

func date(_ y: Int, _ m: Int, _ d: Int) -> PkLocalDate { PkLocalDate(year: y, month: m, day: d)! }

func zone(_ id: String) -> PkZone { PkZone.identifier(id)! }

extension PkLocalDate {
    /// `LocalDate.atTime(h, m).atZone(zone).toEpochSecond()`.
    func at(_ hour: Int, _ minute: Int, _ zone: PkZone) -> Int64 {
        zone.epochSec(ofLocalSeconds: epochDay * 86_400 + Int64(hour * 3_600 + minute * 60))
    }
}

extension PkCurveResult {
    var systemic: SystemicMassCurve? { if case .systemicMass(let c) = self { c } else { nil } }
    var ethanol: EthanolBacCurve? { if case .ethanolBac(let c) = self { c } else { nil } }
    var saturation: SaturationTimeline? { if case .saturationTimeline(let c) = self { c } else { nil } }
    var nonKineticResult: NonKinetic? { if case .nonKinetic(let c) = self { c } else { nil } }
    var phase: PhaseEnvelopeCurve? { if case .phaseEnvelope(let c) = self { c } else { nil } }
}

func expectInvalid(_ label: String = "", sourceLocation: SourceLocation = #_sourceLocation, _ body: () throws -> Void) {
    #expect(throws: PkInvalidArgument.self, "\(label)", sourceLocation: sourceLocation) { try body() }
}
