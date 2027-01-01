import Foundation

/// Swift port of `biohack-core` `PkSteadyState.kt`: analytical steady state, exact Bateman washout, lookback padding,
/// tissue-saturation timelines and N-of-1 washout advice.
package enum PkSteadyState {
    /// Minimum lookback padding (45 days) for 30d/90d accumulation charts.
    package static let minLookbackDays = 45.0

    /// Default washout residual threshold (3% of `D * F` left in the body).
    package static let defaultWashoutThresholdFraction = 0.03

    /// `ceil(max(45 days, 6 * maxHalfLifeHours))` seconds of history to load before a chart window.
    package static func recommendedLookbackSec(maxHalfLifeHours: Double) throws -> Int64 {
        try pkRequire(maxHalfLifeHours.isFinite && maxHalfLifeHours >= 0.0, "maxHalfLifeHours must be finite and >= 0")
        let halfLifeSec = maxHalfLifeHours * 3600.0 * 6.0
        let minSec = minLookbackDays * 86_400.0
        return ceil(max(minSec, halfLifeSec)).kotlinToLong
    }

    /// Elimination-only washout `t = (-ln(theta) / ln 2) * t½`.
    static func eliminationOnlyWashoutHours(halfLifeHours: Double,
                                                   thresholdFraction: Double = defaultWashoutThresholdFraction) throws -> Double {
        try pkRequire(halfLifeHours.isFinite && halfLifeHours > 0.0, "halfLifeHours must be finite and > 0")
        try pkRequire(thresholdFraction.isFinite && thresholdFraction > 0.0 && thresholdFraction < 1.0,
                      "thresholdFraction must be finite and in (0, 1)")
        return (-log(thresholdFraction) / PkSolver.ln2) * halfLifeHours
    }

    /// Solves `A_total(t) / (D * F) = thresholdFraction` by monotone bisection for `t >= lagHours`.
    package static func exactBatemanWashoutHours(halfLifeHours: Double, timeToPeakHours: Double,
                                                thresholdFraction: Double = defaultWashoutThresholdFraction,
                                                lagHours: Double = 0.0) throws -> Double {
        try pkRequire(halfLifeHours.isFinite && halfLifeHours > 0.0, "halfLifeHours must be finite and > 0")
        try pkRequire(timeToPeakHours.isFinite && timeToPeakHours >= 0.0, "timeToPeakHours must be finite and >= 0")
        try pkRequire(thresholdFraction.isFinite && thresholdFraction > 0.0 && thresholdFraction < 1.0,
                      "thresholdFraction must be finite and in (0, 1)")
        try pkRequire(lagHours.isFinite && lagHours >= 0.0, "lagHours must be finite and >= 0")
        let solved = try PkSolver.solveAbsorptionRateKa(timeToPeakHours: timeToPeakHours, halfLifeHours: halfLifeHours)
        let elimination = try eliminationOnlyWashoutHours(halfLifeHours: halfLifeHours, thresholdFraction: thresholdFraction)
        if solved.kaPerHour.isInfinite { return lagHours + elimination }

        func fractionRemaining(_ tHours: Double) -> Double {
            PkSolver.batemanTotal(doseCanonical: 1.0, bioavailability: 1.0, kaPerHour: solved.kaPerHour,
                                  kePerHour: solved.kePerHour, elapsedHours: tHours, lagHours: lagHours)
        }

        var lo = lagHours
        var hi = lagHours + max(1.0, elimination * 1.5 + timeToPeakHours * 4.0)
        while fractionRemaining(hi) > thresholdFraction {
            lo = hi
            hi += (hi - lagHours)
        }
        for _ in 0..<80 {
            let mid = 0.5 * (lo + hi)
            if fractionRemaining(mid) > thresholdFraction { lo = mid } else { hi = mid }
        }
        return 0.5 * (lo + hi)
    }

    /// Analytical steady state for a fixed dose `D` repeated every `intervalHours`.
    package static func evaluateSteadyState(doseCanonical: Double, bioavailability: Double, halfLifeHours: Double,
                                           timeToPeakHours: Double, intervalHours: Double,
                                           currentCentralCanonical: Double? = nil) throws -> SteadyStateSummary {
        try pkRequire(doseCanonical.isFinite && doseCanonical > 0.0, "doseCanonical must be finite and > 0")
        try pkRequire(bioavailability.isFinite && bioavailability > 0.0 && bioavailability <= 1.0,
                      "bioavailability must be finite and in (0, 1]")
        try pkRequire(intervalHours.isFinite && intervalHours > 0.0, "intervalHours must be finite and > 0")

        let solved = try PkSolver.solveAbsorptionRateKa(timeToPeakHours: timeToPeakHours, halfLifeHours: halfLifeHours)
        let ke = solved.kePerHour
        let ka = solved.kaPerHour
        let df = doseCanonical * bioavailability

        let expKeTau = exp(-ke * intervalHours)
        let denomKe = 1.0 - expKeTau
        let accumulationRatio = 1.0 / denomKe

        let tmaxSs: Double
        let ssTrough: Double
        let ssPeak: Double
        if ka.isInfinite {
            tmaxSs = 0.0
            ssPeak = df / denomKe
            ssTrough = ssPeak * expKeTau
        } else if abs(ka - ke) < PkSolver.lhopitalEpsilon * max(ka, ke) {
            let k = 0.5 * (ka + ke)
            let eTau = exp(-k * intervalHours)
            let denom = 1.0 - eTau
            tmaxSs = max(0.0, (1.0 / k) - (intervalHours * eTau / denom))
            func evalLhopitalSs(_ t: Double) -> Double {
                df * k * exp(-k * t) * ((t / denom) + (intervalHours * eTau / (denom * denom)))
            }
            ssTrough = evalLhopitalSs(0.0)
            ssPeak = evalLhopitalSs(tmaxSs)
        } else {
            let denomKa = 1.0 - exp(-ka * intervalHours)
            tmaxSs = log((ka / denomKa) / (ke / denomKe)) / (ka - ke)
            func evalSs(_ t: Double) -> Double { df * (ka / (ka - ke)) * (exp(-ke * t) / denomKe - exp(-ka * t) / denomKa) }
            ssTrough = evalSs(0.0)
            ssPeak = evalSs(tmaxSs)
        }

        let hours90 = (-log(0.10) / PkSolver.ln2) * halfLifeHours
        let hours95 = (-log(0.05) / PkSolver.ln2) * halfLifeHours
        let hours97 = (-log(0.03) / PkSolver.ln2) * halfLifeHours
        let exactWashout = try exactBatemanWashoutHours(halfLifeHours: halfLifeHours, timeToPeakHours: timeToPeakHours,
                                                        thresholdFraction: defaultWashoutThresholdFraction)
        let currentFraction: Double? = if let c = currentCentralCanonical, ssPeak > 0.0 { (c / ssPeak).coerceAtLeast(0.0) } else { nil }

        return SteadyStateSummary(intervalHours: intervalHours, accumulationRatio: accumulationRatio,
                                  steadyStateTmaxHours: tmaxSs, steadyStateTroughCanonical: ssTrough,
                                  steadyStatePeakCanonical: ssPeak, hoursTo90Pct: hours90, hoursTo95Pct: hours95,
                                  hoursTo97Pct: hours97, exactWashoutHoursTo3Pct: exactWashout,
                                  currentFractionOfSteadyStatePeak: currentFraction)
    }

    /// Daily intramuscular saturation `S(d)` in `0...1` for tissue-saturation compounds (creatine). Days are UTC days,
    /// as in Kotlin (`ZoneOffset.UTC`). Never a plasma decay curve.
    static func evaluateTissueSaturation(compound: PkCompoundSpec, model: KineticModel.TissueSaturation,
                                                doses: [PkDoseInput], startEpochSec: Int64,
                                                endEpochSec: Int64) throws -> PkCurveResult.SaturationTimeline {
        let doses = try doses.map { $0.doseUnknown ? $0 : try PkSolver.measured(compound, $0) }
        let hasUnknownDose = doses.contains { $0.doseUnknown }
        if endEpochSec < startEpochSec {
            return .init(compoundId: compound.id, dailySaturationFraction: [], currentSaturationPct: 0.0,
                         estimatedWashoutDays: model.washoutDays, hasUnknownDose: hasUnknownDose)
        }

        let startDay = PkLocalDate(epochSec: startEpochSec, zone: .utc)
        let endDay = PkLocalDate(epochSec: endEpochSec, zone: .utc)

        var dailyGrams: [PkLocalDate: Double] = [:]
        for d in doses where !d.doseUnknown {
            let g = try d.quantity.convertTo(.g).amount
            if g <= 0.0 { continue }
            let day = PkLocalDate(epochSec: d.takenAtEpochSec, zone: .utc)
            dailyGrams[day] = (dailyGrams[day] ?? 0.0) + g
        }

        let simStart = dailyGrams.keys.min().map { $0 < startDay ? $0 : startDay } ?? startDay

        // PK_MODELS.md §2.6: 5 g/d maintenance reaches 100% in ~28 d (5/140 per day); 20 g/d loading caps at 0.18/d;
        // washout falls 1/35 per missed day.
        let maintenanceScale = Double(model.maintenanceDaysToSaturation) * 5.0
        let dailyDecay = 1.0 / max(Double(model.washoutDays), 35.0)

        var saturation = 0.0
        var timeline: [PkCurveResult.SaturationTimeline.DayFraction] = []
        var day = simStart
        while day <= endDay {
            let grams = dailyGrams[day] ?? 0.0
            saturation = grams > 0.0 ? min(1.0, saturation + min(0.18, grams / maintenanceScale)) : max(0.0, saturation - dailyDecay)
            if day >= startDay { timeline.append(.init(dayIso: day.description, fraction: saturation)) }
            day = day.plusDays(1)
        }

        return .init(compoundId: compound.id, dailySaturationFraction: timeline,
                     currentSaturationPct: (timeline.last?.fraction ?? 0.0) * 100.0,
                     estimatedWashoutDays: model.washoutDays, hasUnknownDose: hasUnknownDose)
    }

    /// PK-grounded N-of-1 washout and steady-state ramp guidance. Never mutates a frozen trial protocol.
    package static func adviseTrialProtocol(compoundId: String, customSpec: PkCompoundSpec? = nil,
                                           overrideHalfLifeHours: Double? = nil, defaultWashoutDays: Int = 7) throws -> PkTrialAdvice {
        guard let baseSpec = customSpec ?? PkCompoundCatalog.findByIdOrAlias(compoundId) else {
            return PkTrialAdvice(compoundId: compoundId, recommendedWashoutDays: defaultWashoutDays, exactWashoutHours: nil,
                                 steadyStateRampDays: nil, isTissueStored: false, isNonKinetic: true,
                                 rationale: "Unmapped compound; using default \(defaultWashoutDays)-day washout floor.")
        }
        let spec = if let o = overrideHalfLifeHours, baseSpec.halfLifeHours != nil {
            try baseSpec.withUserOverrideHalfLife(o)
        } else {
            baseSpec
        }

        switch spec.model {
        case .bateman1Comp(let m):
            let washoutHours = try exactBatemanWashoutHours(halfLifeHours: m.halfLifeHours, timeToPeakHours: m.timeToPeakHours,
                                                            thresholdFraction: defaultWashoutThresholdFraction)
            let washoutDays = ceil(washoutHours / 24.0).kotlinToInt.coerceAtLeast(1)
            let ssRampHours = (-log(0.05) / PkSolver.ln2) * m.halfLifeHours
            let ssRampDays = ceil(ssRampHours / 24.0).kotlinToInt.coerceAtLeast(1)
            return PkTrialAdvice(compoundId: spec.id, recommendedWashoutDays: washoutDays, exactWashoutHours: washoutHours,
                                 steadyStateRampDays: ssRampDays, isTissueStored: false, isNonKinetic: false,
                                 rationale: "Exact Bateman total-body washout (<3% remaining): \(javaFormatFixed(washoutHours, 1)) h (\(washoutDays) d); 95% steady state ~\(ssRampDays) d.")
        case .bimodalRelease(let m):
            let washoutHours = m.erLagHours + m.erDurationHours + (try eliminationOnlyWashoutHours(halfLifeHours: m.halfLifeHours))
            let washoutDays = ceil(washoutHours / 24.0).kotlinToInt.coerceAtLeast(1)
            let ssRampDays = ceil(((-log(0.05) / PkSolver.ln2) * m.halfLifeHours) / 24.0).kotlinToInt.coerceAtLeast(1)
            return PkTrialAdvice(compoundId: spec.id, recommendedWashoutDays: washoutDays, exactWashoutHours: washoutHours,
                                 steadyStateRampDays: ssRampDays, isTissueStored: false, isNonKinetic: false,
                                 rationale: "Extended release clearance (<3% remaining): \(javaFormatFixed(washoutHours, 1)) h (\(washoutDays) d).")
        case .tissueSaturation(let m):
            return PkTrialAdvice(compoundId: spec.id, recommendedWashoutDays: m.washoutDays, exactWashoutHours: nil,
                                 steadyStateRampDays: m.maintenanceDaysToSaturation, isTissueStored: true, isNonKinetic: true,
                                 rationale: "Tissue saturation store: ~\(m.maintenanceDaysToSaturation) d maintenance saturation; \(m.washoutDays) d depletion washout.")
        case .tissueStore(let m):
            return PkTrialAdvice(compoundId: spec.id, recommendedWashoutDays: m.washoutDays, exactWashoutHours: nil,
                                 steadyStateRampDays: m.steadyStateWeeks.lowerBound * 7, isTissueStored: true, isNonKinetic: true,
                                 rationale: "Tissue-stored micronutrient (\(m.linkedBiomarkerKey)): \(m.steadyStateWeeks.lowerBound)–\(m.steadyStateWeeks.upperBound) wk equilibration; \(m.washoutDays) d washout.")
        case .homeostaticIntake:
            return PkTrialAdvice(compoundId: spec.id, recommendedWashoutDays: defaultWashoutDays, exactWashoutHours: nil,
                                 steadyStateRampDays: nil, isTissueStored: false, isNonKinetic: true,
                                 rationale: "Homeostatically regulated intake; using \(defaultWashoutDays)-day washout floor.")
        case .saturableEthanol:
            return PkTrialAdvice(compoundId: spec.id, recommendedWashoutDays: 1, exactWashoutHours: nil, steadyStateRampDays: nil,
                                 isTissueStored: false, isNonKinetic: false,
                                 rationale: "Saturable zero-order/Michaelis-Menten clearance (clears within hours; no multi-day half-life accumulation).")
        case .phaseEnvelope(let m):
            let maxWindowDays = ceil((m.totalMaxMin + m.afterEffectsMaxMin) / 1_440.0).kotlinToInt.coerceAtLeast(1)
            let recommended = max(defaultWashoutDays, maxWindowDays)
            return PkTrialAdvice(compoundId: spec.id, recommendedWashoutDays: recommended, exactWashoutHours: nil,
                                 steadyStateRampDays: nil, isTissueStored: false, isNonKinetic: true,
                                 rationale: "Duration phase window (dose.wiki CC0) — no plasma half-life; using conservative \(recommended)-day washout floor.")
        }
    }
}
