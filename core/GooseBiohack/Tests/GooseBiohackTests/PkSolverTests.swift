import Foundation
@testable import GooseBiohack
import Testing

// Ports of `PkReferenceVectorsTest` V01-V06/V08/V09/V11 and the solver half of `PkPropertyAndLedgerTest`, plus exact
// `KaSolveResult.iterations` parity (R6 §1.6 H8).

private let baseEpoch: Int64 = 1_760_000_000

struct KaCase: Sendable, CustomStringConvertible {
    let tmax: Double, halfLife: Double, iterations: Int, regime: KaRegime, ka: Double
    var description: String { "Tmax \(tmax) h, t½ \(halfLife) h" }
}

/// Generated on the host JVM (Java 11, `java.lang.Math` exp/log/expm1, which `kotlin.math` compiles to) by a verbatim
/// transcription of `PkSolver.solveAbsorptionRateKa`; `ka` is Java `Double.toString`. Covers normal, near-singular,
/// singular, flip-flop and extreme-alpha regimes.
let jvmKaCases: [KaCase] = [
    KaCase(tmax: 0.75, halfLife: 5.5, iterations: 6, regime: .normalAbsorption, ka: 5.045776979555127),
    KaCase(tmax: 48.0, halfLife: 168.0, iterations: 6, regime: .normalAbsorption, ka: 0.0598437714576612),
    KaCase(tmax: 24.0, halfLife: 120.0, iterations: 6, regime: .normalAbsorption, ka: 0.13800790897628773),
    KaCase(tmax: 10.0, halfLife: 13.0, iterations: 5, regime: .normalAbsorption, ka: 0.16821254907870412),
    KaCase(tmax: 0.5, halfLife: 2.0, iterations: 6, regime: .normalAbsorption, ka: 6.073893437383955),
    KaCase(tmax: 1.5, halfLife: 0.75, iterations: 4, regime: .flipFlop, ka: 0.46209812037329645),
    KaCase(tmax: 0.5, halfLife: 0.75, iterations: 6, regime: .normalAbsorption, ka: 3.6967849629863747),
    KaCase(tmax: 2.0, halfLife: 6.0, iterations: 6, regime: .normalAbsorption, ka: 1.3415875512082984),
    KaCase(tmax: 4.0, halfLife: 12.0, iterations: 6, regime: .normalAbsorption, ka: 0.6707937756041492),
    KaCase(tmax: 1.0, halfLife: 4.0, iterations: 6, regime: .normalAbsorption, ka: 3.0369467186919774),
    KaCase(tmax: 5.770780163555854, halfLife: 4.0, iterations: 0, regime: .singularLhopital, ka: 0.17328679513998632),
    KaCase(tmax: 0.001, halfLife: 1.0, iterations: 5, regime: .normalAbsorption, ka: 9529.336432676277),
    KaCase(tmax: 0.01, halfLife: 500.0, iterations: 5, regime: .normalAbsorption, ka: 1381.1830581339696),
    KaCase(tmax: 1.0E-6, halfLife: 1.0, iterations: 5, regime: .normalAbsorption, ka: 1.7016189378995225E7),
    KaCase(tmax: 30.0, halfLife: 1.0, iterations: 2, regime: .flipFlop, ka: 6.455436292883453E-10),
    KaCase(tmax: 100.0, halfLife: 1.0, iterations: 1, regime: .flipFlop, ka: 5.467967123079097E-31),
    KaCase(tmax: 0.25, halfLife: 0.25, iterations: 5, regime: .normalAbsorption, ka: 5.545177444479562),
    KaCase(tmax: 3.0, halfLife: 3.0, iterations: 5, regime: .normalAbsorption, ka: 0.46209812037329684),
    KaCase(tmax: 2.5, halfLife: 1.1, iterations: 5, regime: .flipFlop, ka: 0.2341560663158996),
    KaCase(tmax: 1.25, halfLife: 1.0, iterations: 4, regime: .normalAbsorption, ka: 0.9173074433907122),
    KaCase(tmax: 0.1, halfLife: 24.0, iterations: 5, regime: .normalAbsorption, ka: 79.19348957256922),
    KaCase(tmax: 12.0, halfLife: 12.0, iterations: 5, regime: .normalAbsorption, ka: 0.11552453009332421),
    KaCase(tmax: 6.0, halfLife: 8.0, iterations: 5, regime: .normalAbsorption, ka: 0.2852201527737791),
    KaCase(tmax: 72.0, halfLife: 168.0, iterations: 6, regime: .normalAbsorption, ka: 0.03300700859809263),
    KaCase(tmax: 200.0, halfLife: 24.0, iterations: 4, regime: .flipFlop, ka: 9.11909344573839E-5),
]

@Test(arguments: jvmKaCases)
func kaSolveIterationsAndRegimeMatchTheJvmExactly(_ c: KaCase) throws {
    let r = try PkSolver.solveAbsorptionRateKa(timeToPeakHours: c.tmax, halfLifeHours: c.halfLife)
    #expect(r.iterations == c.iterations)
    #expect(r.regime == c.regime)
    // H7 parity: continuous outputs within 1e-12 relative of the JVM (libm ulps may differ).
    #expect(abs(r.kaPerHour - c.ka) <= 1e-12 * abs(c.ka))
}

@Test func ivBolusIsInstantaneousWithZeroIterations() throws {
    let iv = try PkSolver.solveAbsorptionRateKa(timeToPeakHours: 0.0, halfLifeHours: 5.5)
    #expect(iv.regime == .instantaneousIV)
    #expect(iv.kaPerHour.isInfinite)
    #expect(iv.iterations == 0)
    expectInvalid("t½ 0") { _ = try PkSolver.solveAbsorptionRateKa(timeToPeakHours: 1.0, halfLifeHours: 0.0) }
    expectInvalid("Tmax NaN") { _ = try PkSolver.solveAbsorptionRateKa(timeToPeakHours: .nan, halfLifeHours: 2.0) }
}

@Test func pkF03NewtonBisectionConvergesAcrossFastSingularAndFlipFlopRegimes() throws {
    let halfLife = 10.0
    let ke = try PkSolver.eliminationRateKe(halfLife)
    let ratios = (0...59).map { 1e-4 * pow(5.0 / 1e-4, Double($0) / 59.0) }
        + [1.0 / PkSolver.ln2, 1.0 / PkSolver.ln2 + 1e-7, 1.0 / PkSolver.ln2 - 1e-7]
    for ratio in ratios {
        let tmax = ratio * halfLife
        let res = try PkSolver.solveAbsorptionRateKa(timeToPeakHours: tmax, halfLifeHours: halfLife)
        #expect(res.iterations <= 12, "ratio \(ratio)")
        #expect(res.kaPerHour.isFinite && res.kaPerHour > 0.0)
        let u = log(res.kaPerHour / ke)
        #expect(near(PkSolver.evalG(u), ke * tmax, 1e-11), "ratio \(ratio) \(res.regime)")
        let reconstructed = abs(res.kaPerHour - ke) < 1e-9 ? 1.0 / ke : u / (res.kaPerHour - ke)
        #expect(near(reconstructed, tmax, abs(res.kaPerHour - ke) < 1e-6 ? 1e-8 : 1e-10), "ratio \(ratio)")
    }
}

@Test func l1UltraSmallAlphaKeepsFullRelativePrecision() throws {
    let ke = try PkSolver.eliminationRateKe(10.0)
    let tmax = 1e-12 / ke
    let res = try PkSolver.solveAbsorptionRateKa(timeToPeakHours: tmax, halfLifeHours: 10.0)
    #expect(res.iterations <= 12)
    let reconstructed = PkSolver.evalG(log(res.kaPerHour / ke)) / ke
    #expect(abs(reconstructed - tmax) / tmax < 1e-12)
}

@Test func v01SingleDoseOralCaffeineMatchesReferenceVectorAndPeakDerivative() throws {
    let s = try PkSolver.solveAbsorptionRateKa(timeToPeakHours: 0.75, halfLifeHours: 5.5)
    #expect(near(s.kePerHour, 0.12602676, 1e-6))
    #expect(near(s.kaPerHour, 5.04577698, 1e-6))
    #expect(s.regime == .normalAbsorption)
    #expect(s.iterations <= 8)
    let rows: [[Double]] = [
        [0.00, 0.0000, 198.0000, 198.0000, 200.0000], [0.25, 139.2546, 195.3370, 56.0824, 193.7969],
        [0.75, 180.1423, 184.6416, 4.4994, 181.9619], [2.00, 157.8198, 157.8280, 0.0082, 155.4406],
        [5.50, 101.5360, 101.5360, 0.0000, 100.0000], [12.00, 44.7566, 44.7566, 0.0000, 44.0796],
        [27.50, 6.3460, 6.3460, 0.0000, 6.2500],
    ]
    for r in rows {
        let t = r[0]
        #expect(near(PkSolver.batemanCentral(doseCanonical: 200, bioavailability: 0.99, kaPerHour: s.kaPerHour, kePerHour: s.kePerHour, elapsedHours: t), r[1], 1e-4))
        #expect(near(PkSolver.batemanTotal(doseCanonical: 200, bioavailability: 0.99, kaPerHour: s.kaPerHour, kePerHour: s.kePerHour, elapsedHours: t), r[2], 1e-4))
        #expect(near(PkSolver.batemanDepot(doseCanonical: 200, bioavailability: 0.99, kaPerHour: s.kaPerHour, elapsedHours: t), r[3], 1e-4))
        let legacy = try Pharmacokinetics.instantaneousDecayFromSingleDose(doseMg: 200, takenAtEpochSec: baseEpoch,
                                                                          targetEpochSec: baseEpoch + (t * 3600.0).kotlinToLong, halfLifeHours: 5.5)
        #expect(near(legacy, r[4], 1e-4))
    }
    let h = 1e-6
    let plus = PkSolver.batemanCentral(doseCanonical: 200, bioavailability: 0.99, kaPerHour: s.kaPerHour, kePerHour: s.kePerHour, elapsedHours: 0.75 + h)
    let minus = PkSolver.batemanCentral(doseCanonical: 200, bioavailability: 0.99, kaPerHour: s.kaPerHour, kePerHour: s.kePerHour, elapsedHours: 0.75 - h)
    #expect(near((plus - minus) / (2.0 * h), 0.0, 1e-6))
}

@Test func v02StackedOralCaffeineAndBedtimeClearance() throws {
    let t0800 = baseEpoch, t1400 = t0800 + 6 * 3600, t1445 = t0800 + (6.75 * 3600.0).kotlinToLong, t2300 = t0800 + 15 * 3600
    let resolved = try resolveAll(PkCompoundCatalog.caffeine, [
        dose("c1", "caffeine", 150, .mg, t0800, fedState: .fasted), dose("c2", "caffeine", 120, .mg, t1400, fedState: .fasted),
    ])
    let before = try PkSolver.evaluateSuperpositionAt(Array(resolved.prefix(1)), t1400)
    #expect(near(before.central, 71.5015, 1e-4) && near(before.total, 71.5015, 1e-4))
    let after = try PkSolver.evaluateSuperpositionAt(resolved, t1400)
    #expect(near(after.central, 71.5015, 1e-4) && near(after.total, 190.3015, 1e-4))
    let peak = try PkSolver.evaluateSuperpositionAt(resolved, t1445)
    #expect(near(peak.central, 173.1381, 1e-4) && near(peak.total, 175.8377, 1e-4))
    #expect(near(try PkSolver.evaluateSuperpositionAt(resolved, t2300).central, 62.1925, 1e-4))

    let clear50 = try #require(try PkSolver.findClearBelowEpochSec(resolved, thresholdCanonical: 50, referenceEpochSec: t0800))
    let clear10 = try #require(try PkSolver.findClearBelowEpochSec(resolved, thresholdCanonical: 10, referenceEpochSec: t0800))
    #expect(near(Double(clear50 - t0800) / 3600.0, 16.7315, 1e-3))
    #expect(near(Double(clear10 - t0800) / 3600.0, 29.5021, 1e-3))

    let events = [try DoseEvent("c1", "caffeine", "Caffeine", 150, t0800, 5.5, fedState: .fasted),
                  try DoseEvent("c2", "caffeine", "Caffeine", 120, t1400, 5.5, fedState: .fasted)]
    let bed = try Pharmacokinetics.assessCaffeineAtBedtimeBateman(events, bedtimeEpochSec: t2300)
    let atBed = try #require(bed.base)
    #expect(near(atBed.residualMgAtBedtime, 62.1925, 1e-4))
    #expect(atBed.riskTier == .moderate)
    #expect(near(atBed.totalDailyMg, 270.0, 1e-6))
    let clear = try #require(bed.clearBelowCautionEpochSec)
    #expect(near(Double(clear - t0800) / 3600.0, 16.7315, 1e-3))
}

private func evalAt(_ resolved: [PkSolver.ResolvedDoseKinetics], _ hours: Double, exclude: Bool = false) throws -> (central: Double, total: Double) {
    let evalSec = baseEpoch + (hours * 3600.0).kotlinRoundToLong
    let active = exclude ? resolved.filter { $0.dose.takenAtEpochSec < evalSec } : resolved
    return try PkSolver.evaluateSuperpositionAt(active, evalSec)
}

@Test func v03WeeklySemaglutideAccumulationAndSteadyState() throws {
    let s = try PkSolver.solveAbsorptionRateKa(timeToPeakHours: 48, halfLifeHours: 168)
    #expect(near(s.kePerHour, 0.00412588, 1e-6) && near(s.kaPerHour, 0.05984377, 1e-6))
    let ss = try PkSteadyState.evaluateSteadyState(doseCanonical: 0.5, bioavailability: 0.89, halfLifeHours: 168,
                                                   timeToPeakHours: 48, intervalHours: 168)
    #expect(near(ss.accumulationRatio, 2.0, 1e-5))
    #expect(near(ss.steadyStateTmaxHours, 35.5605, 1e-4))
    #expect(near(ss.steadyStateTroughCanonical, 0.477931, 1e-4))
    #expect(near(ss.steadyStatePeakCanonical, 0.768548, 1e-4))
    #expect(near(ss.hoursTo90Pct / 24, 23.3, 0.1) && near(ss.hoursTo95Pct / 24, 30.3, 0.1) && near(ss.hoursTo97Pct / 24, 35.4, 0.1))

    let resolved = try resolveAll(PkCompoundCatalog.semaglutideSC, (0..<10).map {
        try dose("sema_w\($0 + 1)", "semaglutide_sc", 0.5, .mg, baseEpoch + Int64($0) * 168 * 3600, route: .subcutaneous)
    })
    let expected: [(Double, Bool, Double, Double)] = [
        (48, false, 0.365049, 0.390217), (168, true, 0.238955, 0.238975), (504, true, 0.418187, 0.418207),
        (504 + ss.steadyStateTmaxHours, false, 0.716957, 0.769944), (552, false, 0.708119, 0.733288),
        (840, true, 0.462995, 0.463015), (840 + ss.steadyStateTmaxHours, false, 0.755650, 0.808637),
    ]
    for (h, ex, c, t) in expected {
        let v = try evalAt(resolved, h, exclude: ex)
        #expect(near(v.central, c, 1e-4) && near(v.total, t, 1e-4), "t=\(h)")
    }
    let w9Trough = try evalAt(resolved, 1344, exclude: true).central
    let w9Peak = try evalAt(resolved, 1344 + ss.steadyStateTmaxHours).central
    #expect(abs(w9Trough - ss.steadyStateTroughCanonical) / ss.steadyStateTroughCanonical < 0.005)
    #expect(abs(w9Peak - ss.steadyStatePeakCanonical) / ss.steadyStatePeakCanonical < 0.005)
}

@Test func v04WeeklyTirzepatideTitrationStep() throws {
    let s = try PkSolver.solveAbsorptionRateKa(timeToPeakHours: 24, halfLifeHours: 120)
    #expect(near(s.kePerHour, 0.00577623, 1e-6) && near(s.kaPerHour, 0.13800791, 1e-6))
    let ss5 = try PkSteadyState.evaluateSteadyState(doseCanonical: 5, bioavailability: 0.8, halfLifeHours: 120,
                                                    timeToPeakHours: 24, intervalHours: 168)
    #expect(near(ss5.accumulationRatio, 1.610122, 1e-5) && near(ss5.steadyStateTmaxHours, 20.3979, 1e-4))
    #expect(near(ss5.steadyStateTroughCanonical, 2.547096, 1e-4) && near(ss5.steadyStatePeakCanonical, 5.724650, 1e-4))
    let resolved = try resolveAll(PkCompoundCatalog.tirzepatideSC, (0..<8).map {
        try dose("tirz_w\($0 + 1)", "tirzepatide_sc", $0 < 4 ? 2.5 : 5.0, .mg, baseEpoch + Int64($0) * 168 * 3600, route: .subcutaneous)
    })
    let expected: [(Double, Bool, Double, Double)] = [
        (24, false, 1.741101, 1.813974), (168, true, 0.790964, 0.790964), (672, true, 1.247291, 1.247291),
        (672 + ss5.steadyStateTmaxHours, false, 4.569314, 4.808916), (696, false, 4.568032, 4.713777),
        (1176, true, 2.476374, 2.476374), (1176 + ss5.steadyStateTmaxHours, false, 5.661789, 5.901391),
    ]
    for (h, ex, c, t) in expected {
        let v = try evalAt(resolved, h, exclude: ex)
        #expect(near(v.central, c, 1e-4) && near(v.total, t, 1e-4), "t=\(h)")
    }
}

@Test func v05DailyLiraglutideSteadyState() throws {
    let s = try PkSolver.solveAbsorptionRateKa(timeToPeakHours: 10, halfLifeHours: 13)
    #expect(near(s.kePerHour, 0.05331901, 1e-6) && near(s.kaPerHour, 0.16821255, 1e-6))
    let ss = try PkSteadyState.evaluateSteadyState(doseCanonical: 1.8, bioavailability: 0.55, halfLifeHours: 13,
                                                   timeToPeakHours: 10, intervalHours: 24)
    #expect(near(ss.accumulationRatio, 1.385296, 1e-5) && near(ss.steadyStateTmaxHours, 7.3183, 1e-4))
    #expect(near(ss.steadyStateTroughCanonical, 0.532421, 1e-4) && near(ss.steadyStatePeakCanonical, 0.928355, 1e-4))
    let resolved = try resolveAll(PkCompoundCatalog.liraglutideSC, (0..<6).map {
        try dose("lira_d\($0 + 1)", "liraglutide_sc", 1.8, .mg, baseEpoch + Int64($0) * 24 * 3600, route: .subcutaneous)
    })
    #expect(near(try evalAt(resolved, 10).central, 0.580863, 1e-4))
    #expect(near(try evalAt(resolved, 24, exclude: true).central, 0.377554, 1e-4))
    #expect(near(try evalAt(resolved, 72, exclude: true).central, 0.520406, 1e-4))
    #expect(near(try evalAt(resolved, 72 + ss.steadyStateTmaxHours).central, 0.920221, 1e-4))
    let d6 = try evalAt(resolved, 120 + ss.steadyStateTmaxHours).central
    #expect(abs(d6 - ss.steadyStatePeakCanonical) / ss.steadyStatePeakCanonical < 0.005)
}

@Test func v06LhopitalSingularLimitIsStableAndC1Continuous() throws {
    let ke = try PkSolver.eliminationRateKe(4.0)
    let tmax = 1.0 / ke
    #expect(near(ke, 0.1732867951, 1e-9) && near(tmax, 5.7707801636, 1e-9))
    let singular = try PkSolver.solveAbsorptionRateKa(timeToPeakHours: tmax, halfLifeHours: 4.0)
    #expect(singular.regime == .singularLhopital && near(singular.kaPerHour, ke, 1e-12))
    for (eps, c, t) in [(0.0, 36.7879441171, 73.5758882343), (1e-12, 36.7879441171, 73.5758882343),
                        (1e-7, 36.7879459565, 73.5758863949), (1e-5, 36.7881280556, 73.5757042952)] {
        let ka = ke * (1.0 + eps)
        let central = PkSolver.batemanCentral(doseCanonical: 100, bioavailability: 1, kaPerHour: ka, kePerHour: ke, elapsedHours: tmax)
        let total = PkSolver.batemanTotal(doseCanonical: 100, bioavailability: 1, kaPerHour: ka, kePerHour: ke, elapsedHours: tmax)
        let depot = PkSolver.batemanDepot(doseCanonical: 100, bioavailability: 1, kaPerHour: ka, elapsedHours: tmax)
        #expect(central.isFinite && total.isFinite)
        #expect(near(central, c, 1e-6) && near(total, t, 1e-6), "eps \(eps)")
        #expect(near(depot + central, total, 1e-12))
    }
    #expect(near(PkSolver.batemanCentral(doseCanonical: 100, bioavailability: 1, kaPerHour: ke, kePerHour: ke, elapsedHours: tmax), 100 * exp(-1.0), 1e-10))
    #expect(near(PkSolver.batemanCentral(doseCanonical: 100, bioavailability: 1, kaPerHour: ke * (1.0 + 1e-12), kePerHour: ke, elapsedHours: tmax), 100 * exp(-1.0), 1e-10))
    #expect(!near(PkSolver.batemanCentral(doseCanonical: 100, bioavailability: 1, kaPerHour: ke * (1.0 + 1e-3), kePerHour: ke, elapsedHours: tmax), 100 * exp(-1.0), 1e-10))
    #expect(near(PkSolver.batemanTotal(doseCanonical: 100, bioavailability: 1, kaPerHour: ke, kePerHour: ke, elapsedHours: tmax), 200 * exp(-1.0), 1e-10))
    let below = PkSolver.batemanCentral(doseCanonical: 100, bioavailability: 1, kaPerHour: ke + 0.999e-6, kePerHour: ke, elapsedHours: tmax)
    let above = PkSolver.batemanCentral(doseCanonical: 100, bioavailability: 1, kaPerHour: ke + 1.001e-6, kePerHour: ke, elapsedHours: tmax)
    #expect(abs(below - above) < 1e-5)
    let ke168 = try PkSolver.eliminationRateKe(168)
    let t168 = 1.0 / ke168
    let b168 = PkSolver.batemanCentral(doseCanonical: 100, bioavailability: 1, kaPerHour: ke168 + 0.999e-6, kePerHour: ke168, elapsedHours: t168)
    let a168 = PkSolver.batemanCentral(doseCanonical: 100, bioavailability: 1, kaPerHour: ke168 + 1.001e-6, kePerHour: ke168, elapsedHours: t168)
    let d168 = PkSolver.batemanDepot(doseCanonical: 100, bioavailability: 1, kaPerHour: ke168 + 0.999e-6, elapsedHours: t168)
    let tot168 = PkSolver.batemanTotal(doseCanonical: 100, bioavailability: 1, kaPerHour: ke168 + 0.999e-6, kePerHour: ke168, elapsedHours: t168)
    #expect(abs(b168 - a168) < 1e-4)
    #expect(near(d168 + b168, tot168, 1e-12))
}

@Test func v08ImmediateVsBimodalExtendedReleaseMelatonin() throws {
    guard case .bateman1Comp(let ir) = PkCompoundCatalog.melatoninIR.model,
          case .bimodalRelease(let er) = PkCompoundCatalog.melatoninER.model else { Issue.record("melatonin models"); return }
    let s = try PkSolver.solveAbsorptionRateKa(timeToPeakHours: ir.timeToPeakHours, halfLifeHours: ir.halfLifeHours)
    #expect(near(s.kePerHour, 0.924196, 1e-5) && near(s.kaPerHour, 3.696785, 1e-5))
    for r in [[0.5, 28.35, 47.25], [1.0, 22.32, 59.73], [2.0, 9.41, 61.34], [3.0, 3.75, 61.07], [4.5, 0.94, 60.92],
              [6.0, 0.23, 15.23], [8.0, 0.04, 2.40]] {
        let irMcg = PkSolver.batemanCentral(doseCanonical: 0.3, bioavailability: ir.bioavailability, kaPerHour: s.kaPerHour,
                                            kePerHour: s.kePerHour, elapsedHours: r[0]) * 1000
        let erMcg = try PkSolver.bimodalCentral(doseCanonical: 2.0, model: er, elapsedHours: r[0]) * 1000
        #expect(near(irMcg, r[1], 0.05) && near(erMcg, r[2], 0.05), "t=\(r[0])")
    }
    for step in 10...45 {
        #expect(try PkSolver.bimodalCentral(doseCanonical: 2.0, model: er, elapsedHours: Double(step) / 10) * 1000 > 55)
    }
}

@Test func v09FedStateLagConservesAuc() throws {
    let meal = baseEpoch - 1_800
    let fasted = try dose("f1", "caffeine", 200, .mg, baseEpoch, fedState: .fasted)
    let auto = try dose("f2", "caffeine", 200, .mg, baseEpoch, fedState: .auto)
    #expect(!PkSolver.isDoseFed(fasted, mealEpochsSec: [meal]))
    #expect(PkSolver.isDoseFed(auto, mealEpochsSec: [meal]))
    let fk = try #require(try PkSolver.resolveDoseKinetics(PkCompoundCatalog.caffeine, fasted, mealEpochsSec: []))
    let fed = try #require(try PkSolver.resolveDoseKinetics(PkCompoundCatalog.caffeine, auto, mealEpochsSec: [meal]))
    #expect(near(fk.kaPerHour, 5.045777, 1e-5))
    // Fed: tmaxMultiplier 2.0 -> Tmax 1.5 h, lag 0.25 h.
    #expect(near(fed.kaPerHour, 1.953170, 1e-5))
    #expect(near(fed.lagHours, 0.25, 1e-9))
    #expect(try PkSolver.resolveDoseKinetics(PkCompoundCatalog.caffeine, auto, sortedMealEpochsSec: [meal])?.lagHours == 0.25)
    for r in [[0.25, 139.2546, 0.0], [0.75, 180.1423, 119.0223], [1.75, 162.8504, 163.8951], [5.5, 101.5360, 109.2084],
              [12.0, 44.7566, 48.1419]] {
        let t = baseEpoch + (r[0] * 3600).kotlinRoundToLong
        #expect(near(try PkSolver.evaluateSuperpositionAt([fk], t).central, r[1], 1e-4))
        #expect(near(try PkSolver.evaluateSuperpositionAt([fed], t).central, r[2], 1e-4))
    }
    let analytic = (200.0 * 0.99) / fk.kePerHour
    #expect(near(analytic, 1571.0949, 1e-4))
    let dt = 0.01
    var aF = 0.0, aFed = 0.0, pF = 0.0, pFed = 0.0
    for i in 1...Int(160.0 / dt) {
        let t = Double(i) * dt
        let cF = PkSolver.batemanCentral(doseCanonical: 200, bioavailability: 0.99, kaPerHour: fk.kaPerHour, kePerHour: fk.kePerHour, elapsedHours: t)
        let cFed = PkSolver.batemanCentral(doseCanonical: 200, bioavailability: 0.99, kaPerHour: fed.kaPerHour, kePerHour: fed.kePerHour,
                                           elapsedHours: t, lagHours: fed.lagHours)
        aF += 0.5 * (pF + cF) * dt
        aFed += 0.5 * (pFed + cFed) * dt
        pF = cF
        pFed = cFed
    }
    #expect(near(aF, analytic, 0.05) && near(aFed, analytic, 0.05) && near(aF, aFed, 0.05))
}

@Test func v11BuccalNicotineRepeatedDosing() throws {
    let s = try PkSolver.solveAbsorptionRateKa(timeToPeakHours: 0.5, halfLifeHours: 2.0)
    #expect(near(s.kePerHour, 0.346574, 1e-5) && near(s.kaPerHour, 6.073893, 1e-5))
    let resolved = try resolveAll(PkCompoundCatalog.nicotineBuccal, [0, 3, 6].enumerated().map {
        try dose("nic_\($0.offset)", "nicotine_buccal", 4, .mg, baseEpoch + Int64($0.element) * 3600, route: .buccal)
    })
    #expect(near(try PkSolver.evaluateSuperpositionAt(resolved, baseEpoch + 1_800).central, 1.6818, 1e-4))
    #expect(near(try PkSolver.evaluateSuperpositionAt(resolved, baseEpoch + (3.5 * 3600).kotlinToLong).central, 2.3124, 1e-4))
    #expect(near(try PkSolver.evaluateSuperpositionAt(resolved, baseEpoch + (6.5 * 3600).kotlinToLong).central, 2.5353, 1e-4))
    #expect(near(try PkSolver.evaluateSuperpositionAt(resolved, baseEpoch + 14 * 3600).central, 0.1960, 1e-4))
}

@Test func batemanAndBimodalConserveMassAndNeverRiseInTotal() throws {
    let scenarios: [[Double]] = [
        [200, 0.99, 0.75, 5.5, 0], [0.5, 0.89, 48, 168, 0],
        [100, 1.0, 1.0 / (try PkSolver.eliminationRateKe(4.0)), 4.0, 0], [100, 0.8, 15, 4, 0.5],
    ]
    for s in scenarios {
        let (d, f, lag) = (s[0], s[1], s[4])
        let df = d * f
        let solved = try PkSolver.solveAbsorptionRateKa(timeToPeakHours: s[2], halfLifeHours: s[3])
        var prev = df
        for step in 0...200 {
            let t = Double(step) * (s[3] * 0.08)
            let c = PkSolver.batemanCentral(doseCanonical: d, bioavailability: f, kaPerHour: solved.kaPerHour, kePerHour: solved.kePerHour, elapsedHours: t, lagHours: lag)
            let tot = PkSolver.batemanTotal(doseCanonical: d, bioavailability: f, kaPerHour: solved.kaPerHour, kePerHour: solved.kePerHour, elapsedHours: t, lagHours: lag)
            let dep = PkSolver.batemanDepot(doseCanonical: d, bioavailability: f, kaPerHour: solved.kaPerHour, elapsedHours: t, lagHours: lag)
            #expect(c >= 0 && c <= tot + 1e-9 && tot <= df + 1e-9)
            #expect(near(dep + c, tot, 1e-7))
            #expect(tot <= prev + 1e-9)
            prev = tot
        }
        let far = PkSolver.batemanTotal(doseCanonical: d, bioavailability: f, kaPerHour: solved.kaPerHour, kePerHour: solved.kePerHour,
                                        elapsedHours: lag + 14.0 / min(solved.kaPerHour, solved.kePerHour), lagHours: lag)
        #expect(far < df * 1e-4)
    }
    guard case .bimodalRelease(let er) = PkCompoundCatalog.melatoninER.model else { Issue.record("ER model"); return }
    let erDf = 2.0 * er.bioavailability
    var prev = erDf
    for step in 0...120 {
        let t = Double(step) * 0.1
        let c = try PkSolver.bimodalCentral(doseCanonical: 2, model: er, elapsedHours: t)
        let tot = try PkSolver.bimodalTotal(doseCanonical: 2, model: er, elapsedHours: t)
        #expect(c >= 0 && c <= tot + 1e-9 && tot <= erDf + 1e-9 && tot <= prev + 1e-9)
        prev = tot
    }
}

@Test func superpositionSeriesMatchesThePointwiseOracleAcrossAllRegimes() throws {
    var singular = PkCompoundCatalog.caffeine
    singular.id = "test_singular_lhopital"
    singular.model = .bateman1Comp(.init(halfLifeHours: PkSolver.ln2, timeToPeakHours: 1.0, bioavailability: 0.9,
                                         fedEffect: FedEffectSpec(tmaxMultiplier: 1.5, lagHours: 0.75)))
    var flipFlop = PkCompoundCatalog.caffeine
    flipFlop.id = "test_flipflop"
    flipFlop.model = .bateman1Comp(.init(halfLifeHours: 2.0, timeToPeakHours: 6.0, bioavailability: 0.8))
    let specs = PkCompoundCatalog.all.filter {
        switch $0.model { case .bateman1Comp, .bimodalRelease: true; default: false }
    } + [singular, flipFlop]
    let sortedMeals = PkSolver.sortMealEpochs([baseEpoch + 3_600, baseEpoch + 25_000, baseEpoch + 55_000])
    let grid = (0..<240).map { baseEpoch + Int64($0) * 900 }
    for spec in specs {
        let isBateman = if case .bateman1Comp = spec.model { true } else { false }
        let doses = try (0..<10).map { k in
            try PkDoseInput(id: "\(spec.id)_\(k)", compoundId: spec.id, quantity: spec.defaultDose, takenAtEpochSec: baseEpoch + Int64(k) * 14_400,
                            route: k == 3 && isBateman ? .ivBolus : spec.defaultRoute, formulation: spec.defaultFormulation, fedState: .auto)
        }
        let resolved = try doses.compactMap { try PkSolver.resolveDoseKinetics(spec, $0, sortedMealEpochsSec: sortedMeals) }
        let series = try PkSolver.evaluateSuperpositionSeries(resolved, grid)
        for i in grid.indices {
            let oracle = try PkSolver.evaluateSuperpositionAt(resolved, grid[i])
            #expect(near(series.central[i], oracle.central, 1e-10), "\(spec.id) central[\(i)]")
            #expect(near(series.total[i], oracle.total, 1e-10), "\(spec.id) total[\(i)]")
        }
    }
}

@Test func superpositionSeriesRejectsUnsortedEpochsEvenWithoutDoses() throws {
    expectInvalid { _ = try PkSolver.evaluateSuperpositionSeries([], [2_000, 1_000]) }
    let rd = try #require(try PkSolver.resolveDoseKinetics(PkCompoundCatalog.caffeine, dose("caf_sort", "caffeine", 100, .mg, baseEpoch),
                                                           sortedMealEpochsSec: []))
    expectInvalid { _ = try PkSolver.evaluateSuperpositionSeries([rd], [baseEpoch, baseEpoch + 3_600, baseEpoch + 1_800]) }
    let central = try PkSolver.evaluateSuperpositionSeries([rd], [baseEpoch, baseEpoch, baseEpoch + 2_700]).central
    #expect(central.count == 3 && near(central[0], central[1], 1e-12) && central[2] > central[0])
}

@Test func m1ClearanceFinderHandlesMixedFedFastedAndLargeThenSmallSequences() throws {
    let t0800 = baseEpoch, t1900 = t0800 + 11 * 3600, t2000 = t0800 + 12 * 3600
    let ceA = try Pharmacokinetics.assessCaffeineAtBedtimeBateman([
        DoseEvent("a1", "caffeine", "Caffeine", 115, t0800, 5.5, fedState: .fed),
        DoseEvent("a2", "caffeine", "Caffeine", 28, t1900, 5.5, fedState: .fasted),
    ], bedtimeEpochSec: t2000)
    let bedA = try #require(ceA.base)
    #expect(bedA.riskTier == .moderate)
    #expect(near(bedA.residualMgAtBedtime, 52.5623, 1e-3))
    let clearA = try #require(ceA.clearBelowCautionEpochSec)
    #expect(near(Double(clearA - t2000) / 60.0, 25.24, 0.25))

    let ceB = try resolveAll(PkCompoundCatalog.caffeine, [dose("b1", "caffeine", 200, .mg, t0800, fedState: .fasted),
                                                          dose("b2", "caffeine", 10, .mg, t2000, fedState: .fasted)])
    let clearB = try #require(try PkSolver.findClearBelowEpochSec(ceB, thresholdCanonical: 50, referenceEpochSec: t0800))
    #expect(near(Double(clearB - t0800) / 3600, 12.6952, 1e-2))

    let ceB5 = try resolveAll(PkCompoundCatalog.caffeine, [dose("b5_1", "caffeine", 200, .mg, t0800, fedState: .fasted),
                                                           dose("b5_2", "caffeine", 5, .mg, t2000, fedState: .fasted)])
    let clearB5 = try #require(try PkSolver.findClearBelowEpochSec(ceB5, thresholdCanonical: 50, referenceEpochSec: t0800))
    #expect(near(Double(clearB5 - t0800) / 3600, 11.1210, 1e-2))

    let low = try resolveAll(PkCompoundCatalog.caffeine, [dose("l1", "caffeine", 20, .mg, t0800, fedState: .fasted),
                                                          dose("l2", "caffeine", 10, .mg, t1900, fedState: .fasted)])
    #expect(try PkSolver.findClearBelowEpochSec(low, thresholdCanonical: 50, referenceEpochSec: t0800) == nil)
}
