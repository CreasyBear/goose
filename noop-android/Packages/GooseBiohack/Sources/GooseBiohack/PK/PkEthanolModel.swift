import Foundation

/// Swift port of `biohack-core` `PkEthanolModel.kt`: Widmark distribution, zero-order (`beta = 0.015 g/dL/h`) and Holford
/// Michaelis-Menten (`Vmax = 8.5 g/h/70 kg`, `Km = 0.009 g/dL`) clearance, sequential multi-drink state propagation,
/// conservative `max(Widmark, MM)` "cleared by". Ethanol has no half-life.
public enum PkEthanolModel {
    public static let usStandardDrinkGrams = 14.0
    public static let defaultZeroOrderBetaGdLPerH = 0.015
    public static let defaultHolfordVmaxGPerHAt70Kg = 8.5
    public static let defaultMichaelisKmGdL = 0.009
    public static let defaultClearThresholdGdL = 0.005

    /// Population fast/slow ADH clearance multipliers.
    public static let fastVmaxMultiplier = 1.33
    public static let slowVmaxMultiplier = 0.67

    public static let epistemicDisclaimer = "Population estimate — not a sobriety or driving test."

    static func widmarkFactor(_ sex: String) -> Double {
        switch sex.kotlinTrimmed.lowercasedUS {
        case "male", "m", "man": 0.68
        case "female", "f", "woman": 0.55
        default: 0.615
        }
    }

    /// `Vd = W * r` in liters.
    static func distributionVolumeLiters(_ body: PkBodyContext) -> Double { body.weightKg * widmarkFactor(body.sex) }

    /// `Delta C0 = M_grams / (10 * W * r)` in g/dL.
    public static func bolusDeltaBacGdL(_ ethanolGrams: Double, _ body: PkBodyContext) -> Double {
        if ethanolGrams <= 0.0 { return 0.0 }
        return ethanolGrams / (10.0 * distributionVolumeLiters(body))
    }

    /// `Vmax_C` in g/dL/h.
    public static func michaelisVmaxGdLPerHour(_ body: PkBodyContext,
                                               holfordVmaxGramsPerHourAt70Kg: Double = defaultHolfordVmaxGPerHAt70Kg) -> Double {
        let vmaxMass = holfordVmaxGramsPerHourAt70Kg * (body.weightKg / 70.0)
        return vmaxMass / (10.0 * distributionVolumeLiters(body))
    }

    static func zeroOrderConcentrationAfter(_ initialBacGdL: Double, _ dtHours: Double,
                                                   betaGdLPerHour: Double = defaultZeroOrderBetaGdLPerH) -> Double {
        if initialBacGdL <= 0.0 { return 0.0 }
        if dtHours <= 0.0 { return initialBacGdL }
        return (initialBacGdL - betaGdLPerHour * dtHours).coerceAtLeast(0.0)
    }

    static func timeToZeroOrderClearHours(_ initialBacGdL: Double,
                                                 betaGdLPerHour: Double = defaultZeroOrderBetaGdLPerH) -> Double {
        if initialBacGdL <= 0.0 { return 0.0 }
        return initialBacGdL / betaGdLPerHour
    }

    /// Closed-form `t = ((C0 - C_th) + Km ln(C0 / C_th)) / Vmax_C`.
    static func timeToMichaelisMentenTargetHours(initialBacGdL: Double, targetBacGdL: Double = defaultClearThresholdGdL,
                                                        vmaxGdLPerHour: Double,
                                                        kmGdL: Double = defaultMichaelisKmGdL) throws -> Double {
        try pkRequire(targetBacGdL.isFinite && targetBacGdL > 0.0, "targetBacGdL must be finite and > 0")
        try pkRequire(vmaxGdLPerHour.isFinite && vmaxGdLPerHour > 0.0, "vmaxGdLPerHour must be finite and > 0")
        try pkRequire(kmGdL.isFinite && kmGdL > 0.0, "kmGdL must be finite and > 0")
        if initialBacGdL <= targetBacGdL { return 0.0 }
        return ((initialBacGdL - targetBacGdL) + kmGdL * log(initialBacGdL / targetBacGdL)) / vmaxGdLPerHour
    }

    /// `C_MM(t)` by 80-step monotone bisection on `(C0 - C) + Km ln(C0 / C) = Vmax_C * dt`.
    public static func michaelisMentenConcentrationAfter(_ initialBacGdL: Double, _ dtHours: Double, vmaxGdLPerHour: Double,
                                                         kmGdL: Double = defaultMichaelisKmGdL) -> Double {
        if initialBacGdL <= 0.0 { return 0.0 }
        if dtHours <= 0.0 { return initialBacGdL }
        let target = vmaxGdLPerHour * dtHours
        if target > initialBacGdL && -(target - initialBacGdL) / kmGdL < -700.0 { return 0.0 }
        let exponent = -target / kmGdL
        // Strict lower bound: C > max(C0 - target, C0 * exp(-target / Km)).
        var lo = max(initialBacGdL - target, initialBacGdL * exp(max(-700.0, exponent)))
        var hi = initialBacGdL
        for _ in 0..<80 {
            let mid = 0.5 * (lo + hi)
            if mid <= 0.0 { return 0.0 }
            let lhs = (initialBacGdL - mid) + kmGdL * log(initialBacGdL / mid)
            if lhs > target { lo = mid } else { hi = mid }
        }
        return 0.5 * (lo + hi)
    }

    private struct DrinkEventState {
        let epochSec: Int64
        let cZoAfter: Double
        let cMmAfter: Double
        let cMmFastAfter: Double
        let cMmSlowAfter: Double
    }

    /// Full BAC timeline over `[startEpochSec, endEpochSec]` with fast (`1.33x Vmax`) / slow (`0.67x Vmax`) MM bounds.
    package static func evaluateTimeline(compoundId: String = "ethanol", doses: [PkDoseInput], startEpochSec: Int64,
                                        endEpochSec: Int64, stepSec: Int64 = 900, body: PkBodyContext = .standard,
                                        model: KineticModel.SaturableEthanol = .init()) throws -> PkCurveResult.EthanolBacCurve {
        try pkRequire(stepSec > 0, "stepSec must be > 0")
        for dose in doses where !dose.doseUnknown {
            try pkRequire(dose.quantity.family == .mass,
                          "Unit family mismatch for \(compoundId): expected MASS, got \(dose.quantity.family.rawValue) (\(dose.quantity.unit.symbol))")
        }
        let hasUnknownDose = doses.contains { $0.doseUnknown }
        let validDoses = doses.enumerated()
            .filter { !$0.element.doseUnknown && $0.element.takenAtEpochSec <= endEpochSec && $0.element.quantity.toCanonical() > 0.0 }
            .sorted { ($0.element.takenAtEpochSec, $0.offset) < ($1.element.takenAtEpochSec, $1.offset) }
            .map(\.element)

        if validDoses.isEmpty || endEpochSec < startEpochSec {
            return .init(compoundId: compoundId, points: [], peakZeroOrderBacGdL: 0.0, peakMichaelisMentenBacGdL: 0.0,
                         zeroOrderClearedByEpochSec: nil, michaelisMentenClearedByEpochSec: nil, clearedByEpochSec: nil,
                         disclaimer: epistemicDisclaimer, hasUnknownDose: hasUnknownDose,
                         clearedByFastEpochSec: nil, clearedBySlowEpochSec: nil)
        }

        let vmaxC = michaelisVmaxGdLPerHour(body, holfordVmaxGramsPerHourAt70Kg: model.holfordVmaxGramsPerHourAt70Kg)
        let vmaxFastC = vmaxC * fastVmaxMultiplier
        let vmaxSlowC = vmaxC * slowVmaxMultiplier
        let km = model.michaelisKmGdL
        var states: [DrinkEventState] = []
        var currentZo = 0.0, currentMm = 0.0, currentMmFast = 0.0, currentMmSlow = 0.0
        var prevEpoch = validDoses[0].takenAtEpochSec

        for dose in validDoses {
            let dtHours = Double(dose.takenAtEpochSec - prevEpoch) / 3600.0
            if dtHours > 0.0 {
                currentZo = zeroOrderConcentrationAfter(currentZo, dtHours, betaGdLPerHour: model.zeroOrderBetaGdLPerHour)
                currentMm = michaelisMentenConcentrationAfter(currentMm, dtHours, vmaxGdLPerHour: vmaxC, kmGdL: km)
                currentMmFast = michaelisMentenConcentrationAfter(currentMmFast, dtHours, vmaxGdLPerHour: vmaxFastC, kmGdL: km)
                currentMmSlow = michaelisMentenConcentrationAfter(currentMmSlow, dtHours, vmaxGdLPerHour: vmaxSlowC, kmGdL: km)
            }
            let ethanolGrams = try dose.quantity.convertTo(.g).amount
            let deltaC = bolusDeltaBacGdL(ethanolGrams, body)
            currentZo += deltaC
            currentMm += deltaC
            currentMmFast += deltaC
            currentMmSlow += deltaC
            prevEpoch = dose.takenAtEpochSec
            states.append(DrinkEventState(epochSec: dose.takenAtEpochSec, cZoAfter: currentZo, cMmAfter: currentMm,
                                          cMmFastAfter: currentMmFast, cMmSlowAfter: currentMmSlow))
        }

        func sampleAt(_ epochSec: Int64) -> EthanolSamplePoint {
            var idx = -1
            for i in states.indices {
                if states[i].epochSec <= epochSec { idx = i } else { break }
            }
            if idx < 0 {
                return EthanolSamplePoint(epochSec: epochSec, zeroOrderGdL: 0.0, michaelisMentenGdL: 0.0, mmLowGdL: 0.0, mmHighGdL: 0.0)
            }
            let st = states[idx]
            let dtHours = Double(epochSec - st.epochSec) / 3600.0
            let zo = zeroOrderConcentrationAfter(st.cZoAfter, dtHours, betaGdLPerHour: model.zeroOrderBetaGdLPerHour)
            let mm = michaelisMentenConcentrationAfter(st.cMmAfter, dtHours, vmaxGdLPerHour: vmaxC, kmGdL: km)
            let mmFast = michaelisMentenConcentrationAfter(st.cMmFastAfter, dtHours, vmaxGdLPerHour: vmaxFastC, kmGdL: km)
            let mmSlow = michaelisMentenConcentrationAfter(st.cMmSlowAfter, dtHours, vmaxGdLPerHour: vmaxSlowC, kmGdL: km)
            return EthanolSamplePoint(epochSec: epochSec, zeroOrderGdL: zo, michaelisMentenGdL: mm,
                                      mmLowGdL: kotlinMin(kotlinMin(mmFast, mm), mmSlow),
                                      mmHighGdL: kotlinMax(kotlinMax(mmFast, mm), mmSlow))
        }

        var points: [EthanolSamplePoint] = []
        var peakZo = 0.0, peakMm = 0.0
        for t in PkEngine.sampleGrid(startEpochSec, endEpochSec, stepSec) {
            let pt = sampleAt(t)
            if pt.zeroOrderGdL > peakZo { peakZo = pt.zeroOrderGdL }
            if pt.michaelisMentenGdL > peakMm { peakMm = pt.michaelisMentenGdL }
            points.append(pt)
        }

        // Exact drink-event peaks inside the window, even between grid samples.
        for st in states where st.epochSec >= startEpochSec && st.epochSec <= endEpochSec {
            if st.cZoAfter > peakZo { peakZo = st.cZoAfter }
            if st.cMmAfter > peakMm { peakMm = st.cMmAfter }
        }

        let last = states[states.count - 1]
        let threshold = model.clearThresholdGdL
        let zoClearHours = timeToZeroOrderClearHours(last.cZoAfter, betaGdLPerHour: model.zeroOrderBetaGdLPerHour)
        let mmClearHours = try timeToMichaelisMentenTargetHours(initialBacGdL: last.cMmAfter, targetBacGdL: threshold,
                                                                vmaxGdLPerHour: vmaxC, kmGdL: km)
        let mmFastClearHours = try timeToMichaelisMentenTargetHours(initialBacGdL: last.cMmFastAfter, targetBacGdL: threshold,
                                                                    vmaxGdLPerHour: vmaxFastC, kmGdL: km)
        let mmSlowClearHours = try timeToMichaelisMentenTargetHours(initialBacGdL: last.cMmSlowAfter, targetBacGdL: threshold,
                                                                    vmaxGdLPerHour: vmaxSlowC, kmGdL: km)
        let zoClearedEpoch = last.epochSec + (zoClearHours * 3600.0).kotlinRoundToLong
        let mmClearedEpoch = last.epochSec + (mmClearHours * 3600.0).kotlinRoundToLong
        let mmFastClearedEpoch = last.epochSec + (mmFastClearHours * 3600.0).kotlinRoundToLong
        let mmSlowClearedEpoch = last.epochSec + (mmSlowClearHours * 3600.0).kotlinRoundToLong

        return .init(compoundId: compoundId, points: points, peakZeroOrderBacGdL: peakZo, peakMichaelisMentenBacGdL: peakMm,
                     zeroOrderClearedByEpochSec: zoClearedEpoch, michaelisMentenClearedByEpochSec: mmClearedEpoch,
                     clearedByEpochSec: max(zoClearedEpoch, mmClearedEpoch), disclaimer: epistemicDisclaimer,
                     hasUnknownDose: hasUnknownDose, clearedByFastEpochSec: mmFastClearedEpoch,
                     clearedBySlowEpochSec: mmSlowClearedEpoch)
    }
}
