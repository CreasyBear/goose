import Foundation

package enum KaRegime: String, Sendable, Hashable, CaseIterable {
    case instantaneousIV = "INSTANTANEOUS_IV", normalAbsorption = "NORMAL_ABSORPTION",
         singularLhopital = "SINGULAR_LHOPITAL", flipFlop = "FLIP_FLOP"
}

package struct KaSolveResult: Sendable, Hashable {
    package var kaPerHour: Double
    package var kePerHour: Double
    package var iterations: Int
    package var regime: KaRegime
}

/// Swift port of `biohack-core` `PkSolver.kt`: textbook 1-compartment solvers.
/// - safeguarded log-ratio Newton-bisection for `ka` from `(Tmax, t½)`
/// - exact Bateman `A_central`, `A_depot`, `A_total` with the cancellation-free `expm1` form
/// - bimodal release (IR Bateman + delayed zero-order infusion)
/// - fed-vs-fasted lag resolution, linear multi-dose superposition, threshold clearance search
///
/// Operation order, tolerances, iteration caps and branch order are the Kotlin ones (R6 §1.6 H7/H8), so
/// `KaSolveResult.iterations` and every discrete output match the JVM exactly.
public enum PkSolver {
    public static let ln2: Double = log(2.0)

    /// Below this `|ka - ke|`, Bateman switches to the exact L'Hôpital limit.
    public static let lhopitalEpsilon: Double = 1e-6

    /// Fed-state meal window: `[takenAt - 2h, takenAt + 30m]`.
    public static let fedLookbackBeforeDoseSec: Int64 = 7_200
    public static let fedLookaheadAfterDoseSec: Int64 = 1_800

    private static let solverTol: Double = 1e-14
    private static let singularAlphaTol: Double = 1e-9
    private static let maxSolverIterations = 64

    package static func eliminationRateKe(_ halfLifeHours: Double) throws -> Double {
        try pkRequire(halfLifeHours.isFinite && halfLifeHours > 0.0, "halfLifeHours must be finite and > 0")
        return ln2 / halfLifeHours
    }

    /// Solves `Tmax = ln(ka / ke) / (ka - ke)` in log-ratio space `u = ln(ka / ke)` by safeguarded Newton-bisection on
    /// the strictly decreasing `g(u) = u / (e^u - 1) = ke * Tmax`. Regimes: `Tmax == 0` IV bolus (`ka = +inf`),
    /// `alpha < 1` normal, `|alpha - 1| <= 1e-9` singular, `alpha > 1` flip-flop.
    package static func solveAbsorptionRateKa(timeToPeakHours: Double, halfLifeHours: Double) throws -> KaSolveResult {
        try pkRequire(timeToPeakHours.isFinite && timeToPeakHours >= 0.0, "timeToPeakHours must be finite and >= 0")
        let ke = try eliminationRateKe(halfLifeHours)
        if timeToPeakHours == 0.0 {
            return KaSolveResult(kaPerHour: .infinity, kePerHour: ke, iterations: 0, regime: .instantaneousIV)
        }

        let alpha = ke * timeToPeakHours
        if abs(alpha - 1.0) <= singularAlphaTol {
            return KaSolveResult(kaPerHour: ke, kePerHour: ke, iterations: 0, regime: .singularLhopital)
        }

        let regime: KaRegime = alpha < 1.0 ? .normalAbsorption : .flipFlop
        var uLo: Double
        var uHi: Double
        var u: Double

        if alpha < 1.0 {
            if alpha > 0.5 {
                u = 2.0 * (1.0 - alpha)
            } else {
                let l = -log(alpha)
                u = max(1e-3, l + log(max(1.0, l)))
            }
            uLo = 0.0
            uHi = max(50.0, 4.0 * u)
            while evalG(uHi) > alpha && uHi < 700.0 { uHi *= 2.0 }
        } else {
            u = alpha < 2.0 ? -2.0 * (alpha - 1.0) : -alpha
            uHi = 0.0
            uLo = min(-50.0, 4.0 * u)
            while evalG(uLo) < alpha && uLo > -700.0 { uLo *= 2.0 }
        }

        let residualTol = solverTol * min(1.0, alpha)
        var iterations = 0
        for iter in 1...maxSolverIterations {
            iterations = iter
            let fu = evalG(u) - alpha
            if fu > 0.0 { uLo = u } else { uHi = u }
            if abs(fu) < residualTol { break }

            let dfu = evalGPrime(u)
            let candidate = dfu.isFinite && abs(dfu) > 1e-30 ? u - fu / dfu : Double.nan
            let uNext = candidate.isFinite && candidate > uLo && candidate < uHi ? candidate : 0.5 * (uLo + uHi)

            let step = abs(uNext - u)
            u = uNext
            if step < solverTol { break }
        }

        return KaSolveResult(kaPerHour: ke * exp(u), kePerHour: ke, iterations: iterations, regime: regime)
    }

    /// Overflow- and cancellation-safe `g(u) = u / (e^u - 1)`.
    static func evalG(_ u: Double) -> Double {
        if abs(u) < 1e-4 {
            let u2 = u * u
            return 1.0 - 0.5 * u + u2 / 12.0 - (u2 * u2) / 720.0
        }
        if u > 0.0 {
            let eNeg = exp(-u)
            return (u * eNeg) / (-expm1(-u))
        }
        return u / expm1(u)
    }

    /// Overflow- and cancellation-safe `g'(u) = ((e^u - 1) - u e^u) / (e^u - 1)^2`.
    static func evalGPrime(_ u: Double) -> Double {
        if abs(u) < 1e-4 {
            let u2 = u * u
            return -0.5 + u / 6.0 - (u * u2) / 180.0
        }
        if u > 0.0 {
            let eNeg = exp(-u)
            let oneMinusENeg = -expm1(-u)
            return (eNeg * (oneMinusENeg - u)) / (oneMinusENeg * oneMinusENeg)
        }
        let ePos = exp(u)
        let denom = expm1(u)
        return (denom - u * ePos) / (denom * denom)
    }

    /// Cancellation-free `(1 - e^-d) / d` for `d >= 0`.
    private static func expm1OverX(_ d: Double) -> Double {
        d < 1e-4 ? 1.0 - 0.5 * d + (d * d) / 6.0 - (d * d * d) / 24.0 : (-expm1(-d)) / d
    }

    /// Exact central amount `A_central(t)` in the factored `expm1` form, continuous through `ka == ke`.
    package static func batemanCentral(doseCanonical: Double, bioavailability: Double, kaPerHour: Double,
                                      kePerHour: Double, elapsedHours: Double, lagHours: Double = 0.0) -> Double {
        if doseCanonical <= 0.0 || bioavailability <= 0.0 || elapsedHours < 0.0 { return 0.0 }
        let te = elapsedHours - lagHours
        let df = doseCanonical * bioavailability
        if kaPerHour.isInfinite { return te < 0.0 ? 0.0 : df * exp(-kePerHour * te) }
        if te <= 0.0 { return 0.0 }
        let kMin = min(kaPerHour, kePerHour)
        let d = abs(kaPerHour - kePerHour) * te
        let value = df * kaPerHour * te * exp(-kMin * te) * expm1OverX(d)
        return value.coerceAtLeast(0.0)
    }

    /// Unabsorbed bioavailable amount `A_depot(t)`.
    package static func batemanDepot(doseCanonical: Double, bioavailability: Double, kaPerHour: Double,
                                    elapsedHours: Double, lagHours: Double = 0.0) -> Double {
        if doseCanonical <= 0.0 || bioavailability <= 0.0 || elapsedHours < 0.0 { return 0.0 }
        let te = elapsedHours - lagHours
        let df = doseCanonical * bioavailability
        if kaPerHour.isInfinite { return te < 0.0 ? df : 0.0 }
        if te <= 0.0 { return df }
        return (df * exp(-kaPerHour * te)).coerceAtLeast(0.0)
    }

    /// `A_total(t) = A_depot(t) + A_central(t)`.
    package static func batemanTotal(doseCanonical: Double, bioavailability: Double, kaPerHour: Double,
                                    kePerHour: Double, elapsedHours: Double, lagHours: Double = 0.0) -> Double {
        if doseCanonical <= 0.0 || bioavailability <= 0.0 || elapsedHours < 0.0 { return 0.0 }
        let te = elapsedHours - lagHours
        let df = doseCanonical * bioavailability
        if kaPerHour.isInfinite { return te < 0.0 ? df : df * exp(-kePerHour * te) }
        if te <= 0.0 { return df }
        let depot = (df * exp(-kaPerHour * te)).coerceAtLeast(0.0)
        let central = batemanCentral(doseCanonical: doseCanonical, bioavailability: bioavailability, kaPerHour: kaPerHour,
                                     kePerHour: kePerHour, elapsedHours: elapsedHours, lagHours: lagHours)
        return (depot + central).coerceAtLeast(0.0)
    }

    /// Bimodal central amount: IR Bateman fraction plus delayed zero-order ER infusion.
    package static func bimodalCentral(doseCanonical: Double, model: KineticModel.BimodalRelease,
                                      elapsedHours: Double) throws -> Double {
        if doseCanonical <= 0.0 || elapsedHours < 0.0 { return 0.0 }
        let ke = try eliminationRateKe(model.halfLifeHours)
        let irKa = try solveAbsorptionRateKa(timeToPeakHours: model.irTimeToPeakHours, halfLifeHours: model.halfLifeHours).kaPerHour
        let irCentral = batemanCentral(doseCanonical: doseCanonical * model.immediateFraction,
                                       bioavailability: model.bioavailability, kaPerHour: irKa, kePerHour: ke,
                                       elapsedHours: elapsedHours)
        let erCentral = zeroOrderInfusionCentral(bioavailableAmount: doseCanonical * model.bioavailability * model.extendedFraction,
                                                 kePerHour: ke, lagHours: model.erLagHours,
                                                 durationHours: model.erDurationHours, elapsedHours: elapsedHours)
        return (irCentral + erCentral).coerceAtLeast(0.0)
    }

    /// Bimodal total: IR depot + IR central + unreleased ER matrix + ER central.
    static func bimodalTotal(doseCanonical: Double, model: KineticModel.BimodalRelease,
                                    elapsedHours: Double) throws -> Double {
        if doseCanonical <= 0.0 || elapsedHours < 0.0 { return 0.0 }
        let ke = try eliminationRateKe(model.halfLifeHours)
        let irKa = try solveAbsorptionRateKa(timeToPeakHours: model.irTimeToPeakHours, halfLifeHours: model.halfLifeHours).kaPerHour
        let irTotal = batemanTotal(doseCanonical: doseCanonical * model.immediateFraction,
                                   bioavailability: model.bioavailability, kaPerHour: irKa, kePerHour: ke,
                                   elapsedHours: elapsedHours)
        let erBio = doseCanonical * model.bioavailability * model.extendedFraction
        let erUnreleased: Double
        if elapsedHours <= model.erLagHours {
            erUnreleased = erBio
        } else if elapsedHours >= model.erLagHours + model.erDurationHours {
            erUnreleased = 0.0
        } else {
            erUnreleased = erBio * (1.0 - (elapsedHours - model.erLagHours) / model.erDurationHours)
        }
        let erCentral = zeroOrderInfusionCentral(bioavailableAmount: erBio, kePerHour: ke, lagHours: model.erLagHours,
                                                 durationHours: model.erDurationHours, elapsedHours: elapsedHours)
        return (irTotal + erUnreleased + erCentral).coerceAtLeast(0.0)
    }

    private static func zeroOrderInfusionCentral(bioavailableAmount: Double, kePerHour: Double, lagHours: Double,
                                                 durationHours: Double, elapsedHours: Double) -> Double {
        if bioavailableAmount <= 0.0 || elapsedHours <= lagHours { return 0.0 }
        let r0 = bioavailableAmount / durationHours
        let endInfusion = lagHours + durationHours
        if elapsedHours <= endInfusion {
            return (r0 / kePerHour) * (1.0 - exp(-kePerHour * (elapsedHours - lagHours)))
        }
        return (r0 / kePerHour) * (1.0 - exp(-kePerHour * durationHours)) * exp(-kePerHour * (elapsedHours - endInfusion))
    }

    static func sortMealEpochs(_ mealEpochsSec: [Int64]) -> [Int64] { mealEpochsSec.sorted() }

    /// Fed if `FED`, never if `FASTED`, else any meal in `[takenAt - 2h, takenAt + 30m]`.
    static func isDoseFed(_ dose: PkDoseInput, mealEpochsSec: [Int64]) -> Bool {
        switch dose.fedState {
        case .fed: return true
        case .fasted: return false
        case .auto:
            let lo = dose.takenAtEpochSec - fedLookbackBeforeDoseSec
            let hi = dose.takenAtEpochSec + fedLookaheadAfterDoseSec
            return mealEpochsSec.contains { $0 >= lo && $0 <= hi }
        }
    }

    static func isDoseFedSorted(_ dose: PkDoseInput, sortedMealEpochsSec: [Int64]) -> Bool {
        switch dose.fedState {
        case .fed: return true
        case .fasted: return false
        case .auto:
            if sortedMealEpochsSec.isEmpty { return false }
            let lo = dose.takenAtEpochSec - fedLookbackBeforeDoseSec
            let hi = dose.takenAtEpochSec + fedLookaheadAfterDoseSec
            // First index with value >= lo (Kotlin binarySearch insertion point; ties land on a match either way).
            var a = 0, b = sortedMealEpochsSec.count
            while a < b {
                let mid = (a + b) >> 1
                if sortedMealEpochsSec[mid] < lo { a = mid + 1 } else { b = mid }
            }
            return a < sortedMealEpochsSec.count && sortedMealEpochsSec[a] <= hi
        }
    }

    public struct ResolvedDoseKinetics: Sendable, Hashable {
        public var dose: PkDoseInput
        public var doseCanonical: Double
        public var halfLifeHours: Double
        public var kePerHour: Double
        public var kaPerHour: Double
        public var bioavailability: Double
        public var lagHours: Double
        public var bimodal: KineticModel.BimodalRelease?
    }

    static func resolveRouteKinetics(for compound: PkCompoundSpec, route: Route,
                                            mode: PkRouteKineticsMode = .routeAware) -> RouteKinetics? {
        switch compound.model {
        case .bateman1Comp(let m):
            if mode == .legacyDefaultModel {
                if route == .ivBolus {
                    return RouteKinetics(route: .ivBolus, bioavailability: m.bioavailability, tmaxHours: 0.0,
                                         lagHours: 0.0, absorptionKind: .bolus, appliesFedEffect: false)
                }
                return RouteKinetics(route: route, bioavailability: m.bioavailability, tmaxHours: m.timeToPeakHours,
                                     lagHours: 0.0, absorptionKind: .firstOrder, appliesFedEffect: true)
            }
            if let override = compound.routeOverrides[route] { return override }
            if route == compound.defaultRoute {
                return RouteKinetics(route: route, bioavailability: m.bioavailability, tmaxHours: m.timeToPeakHours,
                                     lagHours: 0.0, absorptionKind: route == .ivBolus ? .bolus : .firstOrder,
                                     appliesFedEffect: route == .oral)
            }
            return RouteKinetics.defaultProfile(for: route, baseBioavailability: m.bioavailability,
                                                baseTmaxHours: m.timeToPeakHours)
        case .bimodalRelease(let m):
            if mode == .routeAware, let override = compound.routeOverrides[route] { return override }
            return RouteKinetics(route: route, bioavailability: m.bioavailability, tmaxHours: m.irTimeToPeakHours,
                                 lagHours: 0.0, absorptionKind: route == .ivBolus && mode == .routeAware ? .bolus : .bimodal,
                                 appliesFedEffect: false)
        default:
            return nil
        }
    }

    public static func resolveDoseKinetics(_ compound: PkCompoundSpec, _ dose: PkDoseInput, mealEpochsSec: [Int64],
                                           forcedHalfLifeHours: Double? = nil,
                                           routeKineticsMode: PkRouteKineticsMode = .routeAware) throws -> ResolvedDoseKinetics? {
        try resolve(compound, dose, forcedHalfLifeHours, routeKineticsMode: routeKineticsMode) {
            isDoseFed(dose, mealEpochsSec: mealEpochsSec)
        }
    }

    static func resolveDoseKinetics(_ compound: PkCompoundSpec, _ dose: PkDoseInput, sortedMealEpochsSec: [Int64],
                                    forcedHalfLifeHours: Double? = nil,
                                    routeKineticsMode: PkRouteKineticsMode = .routeAware) throws -> ResolvedDoseKinetics? {
        try resolve(compound, dose, forcedHalfLifeHours, routeKineticsMode: routeKineticsMode) {
            isDoseFedSorted(dose, sortedMealEpochsSec: sortedMealEpochsSec)
        }
    }

    private static func resolve(_ compound: PkCompoundSpec, _ dose: PkDoseInput, _ forcedHalfLifeHours: Double?,
                                routeKineticsMode: PkRouteKineticsMode, isFed: () -> Bool) throws -> ResolvedDoseKinetics? {
        if let f = forcedHalfLifeHours { try pkRequire(f.isFinite && f > 0.0, "forcedHalfLifeHours must be finite and > 0") }
        if dose.doseUnknown || dose.isRouteUnrecorded { return nil }
        let canonical = try measured(compound, dose).quantity.toCanonical()
        if canonical <= 0.0 { return nil }
        let effectiveRoute = dose.hasExplicitRoute ? dose.route : compound.defaultRoute

        switch compound.model {
        case .bateman1Comp(let m):
            let effectiveHalfLife = forcedHalfLifeHours ?? dose.overrideHalfLifeHours ?? m.halfLifeHours
            let rk = resolveRouteKinetics(for: compound, route: effectiveRoute, mode: routeKineticsMode)
                ?? RouteKinetics(route: effectiveRoute, bioavailability: m.bioavailability, tmaxHours: m.timeToPeakHours)
            let fed = m.fedEffect
            let fedActive = rk.appliesFedEffect && fed != nil && isFed()
            let effectiveTmax: Double
            if effectiveRoute == .ivBolus {
                effectiveTmax = 0.0
            } else if fedActive, let fed {
                effectiveTmax = rk.tmaxHours * fed.tmaxMultiplier
            } else {
                effectiveTmax = rk.tmaxHours
            }
            let lagHours = effectiveRoute == .ivBolus ? 0.0 : rk.lagHours + (fedActive ? (fed?.lagHours ?? 0.0) : 0.0)
            let solved = try solveAbsorptionRateKa(timeToPeakHours: effectiveTmax, halfLifeHours: effectiveHalfLife)
            return ResolvedDoseKinetics(dose: dose, doseCanonical: canonical, halfLifeHours: effectiveHalfLife,
                                        kePerHour: solved.kePerHour, kaPerHour: solved.kaPerHour,
                                        bioavailability: rk.bioavailability, lagHours: lagHours, bimodal: nil)
        case .bimodalRelease(let m):
            let effectiveHalfLife = forcedHalfLifeHours ?? dose.overrideHalfLifeHours ?? m.halfLifeHours
            if routeKineticsMode == .routeAware, (effectiveRoute == .ivBolus || compound.routeOverrides[effectiveRoute] != nil) {
                let rk = resolveRouteKinetics(for: compound, route: effectiveRoute, mode: .routeAware)!
                let solved = try solveAbsorptionRateKa(timeToPeakHours: rk.route == .ivBolus ? 0.0 : rk.tmaxHours,
                                                       halfLifeHours: effectiveHalfLife)
                return ResolvedDoseKinetics(dose: dose, doseCanonical: canonical, halfLifeHours: effectiveHalfLife,
                                            kePerHour: solved.kePerHour, kaPerHour: solved.kaPerHour,
                                            bioavailability: rk.bioavailability,
                                            lagHours: rk.route == .ivBolus ? 0.0 : rk.lagHours, bimodal: nil)
            }
            var effectiveModel = m
            if effectiveHalfLife != m.halfLifeHours { effectiveModel.halfLifeHours = effectiveHalfLife }
            let ke = try eliminationRateKe(effectiveHalfLife)
            let ka = try solveAbsorptionRateKa(timeToPeakHours: effectiveModel.irTimeToPeakHours,
                                               halfLifeHours: effectiveHalfLife).kaPerHour
            return ResolvedDoseKinetics(dose: dose, doseCanonical: canonical, halfLifeHours: effectiveHalfLife,
                                        kePerHour: ke, kaPerHour: ka, bioavailability: effectiveModel.bioavailability,
                                        lagHours: 0.0, bimodal: effectiveModel)
        default:
            return nil
        }
    }

    /// `dose` in the units `compound` is solved in (`PkDoseInput.measured`). Throws when it cannot be told in them.
    static func measured(_ compound: PkCompoundSpec, _ dose: PkDoseInput) throws -> PkDoseInput {
        if let measured = dose.measured(for: compound) { return measured }
        throw PkInvalidArgument(
            "Unit family mismatch for \(compound.id): expected \(compound.unitFamily.rawValue), got \(dose.quantity.family.rawValue) (\(dose.quantity.unit.symbol))")
    }

    private static func centralAndTotal(_ rd: ResolvedDoseKinetics, _ elapsedHours: Double) throws -> (Double, Double) {
        if let bimodal = rd.bimodal {
            return (try bimodalCentral(doseCanonical: rd.doseCanonical, model: bimodal, elapsedHours: elapsedHours),
                    try bimodalTotal(doseCanonical: rd.doseCanonical, model: bimodal, elapsedHours: elapsedHours))
        }
        return (batemanCentral(doseCanonical: rd.doseCanonical, bioavailability: rd.bioavailability, kaPerHour: rd.kaPerHour,
                               kePerHour: rd.kePerHour, elapsedHours: elapsedHours, lagHours: rd.lagHours),
                batemanTotal(doseCanonical: rd.doseCanonical, bioavailability: rd.bioavailability, kaPerHour: rd.kaPerHour,
                             kePerHour: rd.kePerHour, elapsedHours: elapsedHours, lagHours: rd.lagHours))
    }

    /// Linear superposition `(A_central, A_total)` at `evalEpochSec`.
    package static func evaluateSuperpositionAt(_ resolvedDoses: [ResolvedDoseKinetics],
                                               _ evalEpochSec: Int64) throws -> (central: Double, total: Double) {
        var sumCentral = 0.0
        var sumTotal = 0.0
        for rd in resolvedDoses {
            if evalEpochSec < rd.dose.takenAtEpochSec { continue }
            let elapsedHours = Double(evalEpochSec - rd.dose.takenAtEpochSec) / 3600.0
            let (c, t) = try centralAndTotal(rd, elapsedHours)
            sumCentral += c
            sumTotal += t
        }
        return (sumCentral, sumTotal)
    }

    private struct RateKey: Hashable {
        let kaBits: UInt64
        let keBits: UInt64
    }

    private struct TailBucket {
        let ka: Double
        let ke: Double
        var depot = 0.0
        var central = 0.0

        mutating func advance(_ dtHours: Double) {
            if dtHours <= 0.0 { return }
            if ka.isInfinite {
                central = (central * exp(-ke * dtHours)).coerceAtLeast(0.0)
                depot = 0.0
            } else {
                let kMin = min(ka, ke)
                let d = abs(ka - ke) * dtHours
                let transfer = depot * ka * dtHours * exp(-kMin * dtHours) * PkSolver.expm1OverX(d)
                central = (central * exp(-ke * dtHours) + transfer).coerceAtLeast(0.0)
                depot = (depot * exp(-ka * dtHours)).coerceAtLeast(0.0)
            }
        }
    }

    private struct ScheduledDoseEntry {
        let rd: ResolvedDoseKinetics
        let startSec: Int64
        let tailSec: Int64
    }

    private static func foldDoseIntoTailBucket(_ rd: ResolvedDoseKinetics, _ evalEpochSec: Int64,
                                               _ bucketIndex: inout [RateKey: Int], _ buckets: inout [TailBucket]) throws {
        let elapsedHours = Double(evalEpochSec - rd.dose.takenAtEpochSec) / 3600.0
        let addDepot: Double
        let addCentral: Double
        if let bimodal = rd.bimodal {
            addDepot = batemanDepot(doseCanonical: rd.doseCanonical * bimodal.immediateFraction,
                                    bioavailability: bimodal.bioavailability, kaPerHour: rd.kaPerHour, elapsedHours: elapsedHours)
            addCentral = try bimodalCentral(doseCanonical: rd.doseCanonical, model: bimodal, elapsedHours: elapsedHours)
        } else {
            addDepot = batemanDepot(doseCanonical: rd.doseCanonical, bioavailability: rd.bioavailability,
                                    kaPerHour: rd.kaPerHour, elapsedHours: elapsedHours, lagHours: rd.lagHours)
            addCentral = batemanCentral(doseCanonical: rd.doseCanonical, bioavailability: rd.bioavailability,
                                        kaPerHour: rd.kaPerHour, kePerHour: rd.kePerHour, elapsedHours: elapsedHours,
                                        lagHours: rd.lagHours)
        }
        let key = RateKey(kaBits: rd.kaPerHour.bitPattern, keBits: rd.kePerHour.bitPattern)
        let idx: Int
        if let existing = bucketIndex[key] {
            idx = existing
        } else {
            idx = buckets.count
            buckets.append(TailBucket(ka: rd.kaPerHour, ke: rd.kePerHour))
            bucketIndex[key] = idx
        }
        buckets[idx].depot += addDepot
        buckets[idx].central += addCentral
    }

    /// Superposition `(central, total)` over non-decreasing `sortedEvalEpochsSec` in `O(M + N log N)`: each dose folds
    /// into an exact `(ka, ke)` ODE state bucket once it leaves its lag / ER infusion window.
    public static func evaluateSuperpositionSeries(_ resolvedDoses: [ResolvedDoseKinetics],
                                                   _ sortedEvalEpochsSec: [Int64]) throws -> (central: [Double], total: [Double]) {
        let m = sortedEvalEpochsSec.count
        for i in sortedEvalEpochsSec.indices.dropFirst() {
            try pkRequire(sortedEvalEpochsSec[i] >= sortedEvalEpochsSec[i - 1], "timestamps must be sorted non-decreasing at index \(i)")
        }
        var centralOut = [Double](repeating: 0.0, count: m)
        var totalOut = [Double](repeating: 0.0, count: m)
        if m == 0 || resolvedDoses.isEmpty { return (centralOut, totalOut) }

        var entries: [ScheduledDoseEntry] = []
        entries.reserveCapacity(resolvedDoses.count)
        for rd in resolvedDoses {
            let startSec = rd.dose.takenAtEpochSec
            let tailSec: Int64
            if let bimodal = rd.bimodal {
                let endH = max(0.0, bimodal.erLagHours + bimodal.erDurationHours)
                tailSec = endH <= 0.0 ? startSec : startSec + ceil(endH * 3600.0).kotlinToLong.coerceAtLeast(0) + 1
            } else {
                tailSec = rd.lagHours <= 0.0 ? startSec : startSec + ceil(rd.lagHours * 3600.0).kotlinToLong.coerceAtLeast(0) + 1
            }
            entries.append(ScheduledDoseEntry(rd: rd, startSec: startSec, tailSec: tailSec))
        }
        // Kotlin `sortBy` is stable; Swift `sort` is not, so break ties by input order.
        entries = entries.enumerated().sorted { ($0.element.startSec, $0.offset) < ($1.element.startSec, $1.offset) }.map(\.element)

        var bucketIndex: [RateKey: Int] = [:]
        var buckets: [TailBucket] = []
        var transientActive: [ScheduledDoseEntry] = []
        var pStart = 0
        let n = entries.count
        var prevT = sortedEvalEpochsSec[0]

        for i in 0..<m {
            let t = sortedEvalEpochsSec[i]
            if i > 0 && t > prevT {
                let dtHours = Double(t - prevT) / 3600.0
                for b in buckets.indices { buckets[b].advance(dtHours) }
            }
            prevT = t

            var k = 0
            while k < transientActive.count {
                let entry = transientActive[k]
                if entry.tailSec <= t {
                    try foldDoseIntoTailBucket(entry.rd, t, &bucketIndex, &buckets)
                    transientActive.remove(at: k)
                } else {
                    k += 1
                }
            }

            while pStart < n && entries[pStart].startSec <= t {
                let entry = entries[pStart]
                if entry.tailSec <= t {
                    try foldDoseIntoTailBucket(entry.rd, t, &bucketIndex, &buckets)
                } else {
                    transientActive.append(entry)
                }
                pStart += 1
            }

            var sumCentral = 0.0
            var sumTotal = 0.0
            for b in buckets {
                sumCentral += b.central
                sumTotal += b.depot + b.central
            }
            for entry in transientActive {
                let rd = entry.rd
                let (c, tot) = try centralAndTotal(rd, Double(t - rd.dose.takenAtEpochSec) / 3600.0)
                sumCentral += c
                sumTotal += tot
            }
            centralOut[i] = sumCentral
            totalOut[i] = sumTotal
        }
        return (centralOut, totalOut)
    }

    private static func doseTmaxHours(_ rd: ResolvedDoseKinetics) -> Double {
        if rd.kaPerHour.isInfinite { return 0.0 }
        let u = log(rd.kaPerHour / rd.kePerHour)
        return evalG(u) / rd.kePerHour
    }

    private static func doseLastPeakOffsetSec(_ rd: ResolvedDoseKinetics) -> Double {
        if let b = rd.bimodal { return max(b.irTimeToPeakHours, b.erLagHours + b.erDurationHours) * 3600.0 }
        return (rd.lagHours + doseTmaxHours(rd)) * 3600.0
    }

    private static func isDoseRisingOnInterval(_ rd: ResolvedDoseKinetics, _ bLo: Double, _ bHi: Double) -> Bool {
        let t0 = Double(rd.dose.takenAtEpochSec)
        if let b = rd.bimodal {
            let irEnd = t0 + b.irTimeToPeakHours * 3600.0
            let erStart = t0 + b.erLagHours * 3600.0
            let erEnd = erStart + b.erDurationHours * 3600.0
            let irRising = bLo < irEnd - 1e-6 && bHi > t0 + 1e-6
            let erRising = bLo < erEnd - 1e-6 && bHi > erStart + 1e-6
            return irRising || erRising
        }
        if rd.kaPerHour.isInfinite { return false }
        let onset = t0 + rd.lagHours * 3600.0
        let peak = onset + doseTmaxHours(rd) * 3600.0
        return bLo < peak - 1e-6 && bHi > onset + 1e-6
    }

    private static func evaluateCentralAtSec(_ resolvedDoses: [ResolvedDoseKinetics], _ evalEpochSec: Double) throws -> Double {
        var sumCentral = 0.0
        for rd in resolvedDoses {
            let elapsedSec = evalEpochSec - Double(rd.dose.takenAtEpochSec)
            if elapsedSec < 0.0 { continue }
            let elapsedHours = elapsedSec / 3600.0
            if let b = rd.bimodal {
                sumCentral += try bimodalCentral(doseCanonical: rd.doseCanonical, model: b, elapsedHours: elapsedHours)
            } else {
                sumCentral += batemanCentral(doseCanonical: rd.doseCanonical, bioavailability: rd.bioavailability,
                                             kaPerHour: rd.kaPerHour, kePerHour: rd.kePerHour, elapsedHours: elapsedHours,
                                             lagHours: rd.lagHours)
            }
        }
        return sumCentral
    }

    private static func bisectDownwardCrossing(_ doses: [ResolvedDoseKinetics], _ loInit: Double, _ hiInit: Double,
                                               _ thresholdCanonical: Double) throws -> Int64 {
        var lo = loInit
        var hi = hiInit
        for _ in 0..<64 {
            let mid = 0.5 * (lo + hi)
            if try evaluateCentralAtSec(doses, mid) > thresholdCanonical { lo = mid } else { hi = mid }
        }
        return hi.kotlinRoundToLong
    }

    private static func goldenSectionMax(_ doses: [ResolvedDoseKinetics], _ aInit: Double,
                                         _ bInit: Double) throws -> (Double, Double) {
        let invPhi = 0.6180339887498949
        let invPhi2 = 0.3819660112501051
        var a = aInit
        var b = bInit
        var c = a + invPhi2 * (b - a)
        var d = a + invPhi * (b - a)
        var fc = try evaluateCentralAtSec(doses, c)
        var fd = try evaluateCentralAtSec(doses, d)
        for _ in 0..<40 {
            if fc < fd {
                a = c
                c = d
                fc = fd
                d = a + invPhi * (b - a)
                fd = try evaluateCentralAtSec(doses, d)
            } else {
                b = d
                d = c
                fd = fc
                c = a + invPhi2 * (b - a)
                fc = try evaluateCentralAtSec(doses, c)
            }
        }
        let tMax = 0.5 * (a + b)
        return (tMax, try evaluateCentralAtSec(doses, tMax))
    }

    /// The last timestamp `>= referenceEpochSec` where superposed `A_central` crosses below `thresholdCanonical` and
    /// stays there. `nil` with no doses, or when `A_central <= threshold` for all `t >= referenceEpochSec`.
    package static func findClearBelowEpochSec(_ resolvedDoses: [ResolvedDoseKinetics], thresholdCanonical: Double,
                                              referenceEpochSec: Int64) throws -> Int64? {
        if resolvedDoses.isEmpty || !thresholdCanonical.isFinite || thresholdCanonical <= 0.0 { return nil }
        let refSec = Double(referenceEpochSec)
        let maxHalfLife = resolvedDoses.map(\.halfLifeHours).reduce(-Double.infinity, kotlinMax)
        let lastPeakSec = kotlinMax(refSec, resolvedDoses.map { Double($0.dose.takenAtEpochSec) + doseLastPeakOffsetSec($0) }
            .reduce(-Double.infinity, kotlinMax))

        // 1. After lastPeakSec every dose is in its strictly decreasing elimination tail.
        if try evaluateCentralAtSec(resolvedDoses, lastPeakSec) > thresholdCanonical {
            var lo = lastPeakSec
            var hi = lo + max(3600.0, maxHalfLife * 3600.0)
            let maxHorizon = lo + max(7.0 * 86_400.0, 60.0 * maxHalfLife * 3600.0)
            while try evaluateCentralAtSec(resolvedDoses, hi) > thresholdCanonical && hi < maxHorizon {
                lo = hi
                hi += (hi - lastPeakSec).coerceAtLeast(3600.0)
            }
            if try evaluateCentralAtSec(resolvedDoses, hi) > thresholdCanonical { return nil }
            return try bisectDownwardCrossing(resolvedDoses, lo, hi, thresholdCanonical)
        }

        // 2. A_central <= threshold for all t >= lastPeakSec: partition [refSec, lastPeakSec] by every kinetic breakpoint
        //    and scan right to left for the latest downward crossing.
        var rawBreakpoints = [refSec, lastPeakSec]
        for rd in resolvedDoses {
            let t0 = Double(rd.dose.takenAtEpochSec)
            rawBreakpoints.append(t0)
            if let b = rd.bimodal {
                rawBreakpoints.append(t0 + b.irTimeToPeakHours * 3600.0)
                rawBreakpoints.append(t0 + b.erLagHours * 3600.0)
                rawBreakpoints.append(t0 + (b.erLagHours + b.erDurationHours) * 3600.0)
            } else {
                if rd.lagHours > 0.0 { rawBreakpoints.append(t0 + rd.lagHours * 3600.0) }
                let peakOffset = doseLastPeakOffsetSec(rd)
                if peakOffset > 0.0 { rawBreakpoints.append(t0 + peakOffset) }
            }
        }
        var seen = Set<UInt64>()
        let breakpoints = rawBreakpoints
            .filter { $0 >= refSec && $0 <= lastPeakSec }
            .filter { seen.insert($0.bitPattern).inserted }  // Kotlin `distinct()` on boxed Double compares bits
            .sorted(by: kotlinDoubleLess)

        var k = breakpoints.count - 2
        while k >= 0 {
            defer { k -= 1 }
            let bLo = breakpoints[k]
            let bHi = breakpoints[k + 1]
            if bHi <= bLo { continue }
            // No dose starts strictly inside (bLo, bHi), so this active set is continuous on [bLo, bHi].
            let intervalDoses = resolvedDoses.filter { Double($0.dose.takenAtEpochSec) <= bLo }
            if intervalDoses.isEmpty { continue }

            if !intervalDoses.contains(where: { isDoseRisingOnInterval($0, bLo, bHi) }) {
                if try evaluateCentralAtSec(intervalDoses, bLo) > thresholdCanonical {
                    return try bisectDownwardCrossing(intervalDoses, bLo, bHi, thresholdCanonical)
                }
                continue
            }

            let samples = 64
            let dt = (bHi - bLo) / Double(samples)
            let ts = (0...samples).map { j in j == samples ? bHi : bLo + Double(j) * dt }
            let vals = try ts.map { try evaluateCentralAtSec(intervalDoses, $0) }

            for j in stride(from: samples - 1, through: 0, by: -1) where vals[j] > thresholdCanonical {
                if vals[j + 1] > thresholdCanonical { return bHi.kotlinRoundToLong }
                return try bisectDownwardCrossing(intervalDoses, ts[j], ts[j + 1], thresholdCanonical)
            }

            // Catch a narrow interior superposed peak that rises above threshold between grid samples.
            if vals[samples] >= vals[samples - 1] {
                let (tPeak, vPeak) = try goldenSectionMax(intervalDoses, ts[samples - 1], ts[samples])
                if vPeak > thresholdCanonical {
                    return try bisectDownwardCrossing(intervalDoses, tPeak, ts[samples], thresholdCanonical)
                }
            }
            for j in stride(from: samples - 1, through: 1, by: -1) where vals[j] >= vals[j - 1] && vals[j] >= vals[j + 1] {
                let (tPeak, vPeak) = try goldenSectionMax(intervalDoses, ts[j - 1], ts[j + 1])
                if vPeak > thresholdCanonical {
                    return try bisectDownwardCrossing(intervalDoses, tPeak, ts[j + 1], thresholdCanonical)
                }
            }
            let (tPeak0, vPeak0) = try goldenSectionMax(intervalDoses, ts[0], ts[1])
            if vPeak0 > thresholdCanonical {
                return try bisectDownwardCrossing(intervalDoses, tPeak0, ts[1], thresholdCanonical)
            }
        }
        return nil
    }
}
