import Foundation

/// Each compound goes to its model:
/// Bateman / bimodal to `systemicMass`, saturable ethanol to `ethanolBac`, tissue saturation to `saturationTimeline`,
/// phase envelope to `phaseEnvelope`, homeostatic / tissue-store to `nonKinetic` (never a fabricated decay curve).
/// D34 B2: Kotlin `clearBelowThresholdCanonical: Double? = <catalog default>`. An explicit enum, so passing "no threshold"
/// can never silently mean "use the default" (a `Double??` parameter turned a `nil` literal into the default).
public enum PkThresholdOption: Sendable, Hashable {
    /// Kotlin's default argument: the compound's clearance threshold, else its bedtime caution.
    case catalogDefault
    /// Kotlin `null`: no clear-below epoch.
    case none
    case value(Double)
}

public enum PkEngine {
    /// Evaluates `compound` over `[startEpochSec, endEpochSec]` every `stepSec`. Rejects any known dose whose unit family
    /// differs from the compound's.
    public static func evaluateCurve(compound: PkCompoundSpec, doses: [PkDoseInput], startEpochSec: Int64, endEpochSec: Int64,
                                     stepSec: Int64 = 900, bodyContext: PkBodyContext = .standard, mealEpochsSec: [Int64] = [],
                                     clearBelowThresholdCanonical: PkThresholdOption = .catalogDefault,
                                     routeKineticsMode: PkRouteKineticsMode = .routeAware) throws -> PkCurveResult {
        let threshold: Double?
        switch clearBelowThresholdCanonical {
        case .catalogDefault: threshold = compound.clearanceThresholdCanonical ?? compound.bedtimeCautionCanonicalMg
        case .none: threshold = nil
        case .value(let v): threshold = v
        }
        try pkRequire(stepSec > 0, "stepSec must be > 0")
        let doses = try doses.map { $0.doseUnknown ? $0 : try PkSolver.measured(compound, $0) }

        switch compound.model {
        case .bateman1Comp, .bimodalRelease:
            return .systemicMass(try evaluateSystemicCurve(compound: compound, doses: doses, startEpochSec: startEpochSec,
                                                           endEpochSec: endEpochSec, stepSec: stepSec,
                                                           mealEpochsSec: mealEpochsSec, clearBelowThresholdCanonical: threshold,
                                                           routeKineticsMode: routeKineticsMode))
        case .saturableEthanol(let m):
            return .ethanolBac(try PkEthanolModel.evaluateTimeline(compoundId: compound.id, doses: doses, startEpochSec: startEpochSec,
                                                                   endEpochSec: endEpochSec, stepSec: stepSec, body: bodyContext, model: m))
        case .tissueSaturation(let m):
            return .saturationTimeline(try PkSteadyState.evaluateTissueSaturation(compound: compound, model: m, doses: doses,
                                                                                 startEpochSec: startEpochSec, endEpochSec: endEpochSec))
        case .homeostaticIntake(let m):
            return .nonKinetic(.init(compoundId: compound.id, reason: m.refusalReason, linkedBiomarkerKey: nil,
                                     linkedTelemetry: m.linkedTelemetry, absorptionWindowHours: m.absorptionWindowHours,
                                     halfLifeHours: nil))
        case .tissueStore(let m):
            return .nonKinetic(.init(compoundId: compound.id, reason: m.refusalReason, linkedBiomarkerKey: m.linkedBiomarkerKey,
                                     linkedTelemetry: nil, absorptionWindowHours: nil, halfLifeHours: nil))
        case .phaseEnvelope(let m):
            return .phaseEnvelope(evaluatePhaseEnvelopeCurve(compound: compound, model: m, doses: doses,
                                                             startEpochSec: startEpochSec, endEpochSec: endEpochSec, stepSec: stepSec))
        }
    }

    /// `[start, start + step, ...]` up to `end`, plus `end` itself when the grid misses it.
    static func sampleGrid(_ startEpochSec: Int64, _ endEpochSec: Int64, _ stepSec: Int64) -> [Int64] {
        guard startEpochSec <= endEpochSec, stepSec > 0 else { return [] }
        var times: [Int64] = []
        var t = startEpochSec
        while t <= endEpochSec {
            times.append(t)
            let (next, overflow) = t.addingReportingOverflow(stepSec)
            if overflow { break }
            t = next
        }
        if times.last != endEpochSec { times.append(endEpochSec) }
        return times
    }

    private static func evaluateSystemicCurve(compound: PkCompoundSpec, doses: [PkDoseInput], startEpochSec: Int64,
                                              endEpochSec: Int64, stepSec: Int64, mealEpochsSec: [Int64],
                                              clearBelowThresholdCanonical: Double?,
                                              routeKineticsMode: PkRouteKineticsMode) throws -> PkCurveResult.SystemicMassCurve {
        let hasUnknownDose = doses.contains { $0.doseUnknown }
        let sortedMeals = PkSolver.sortMealEpochs(mealEpochsSec)
        let resolved = try doses.compactMap {
            try PkSolver.resolveDoseKinetics(compound, $0, sortedMealEpochsSec: sortedMeals, routeKineticsMode: routeKineticsMode)
        }
        let effectiveTier: PkProvenanceTier = resolved.contains { $0.dose.overrideHalfLifeHours != nil }
            ? .userOverride : compound.provenance.sourceTier
        let validRange = compound.provenance.halfLifeRangeHours.flatMap { r in
            r.lowerBound.isFinite && r.upperBound.isFinite && r.lowerBound > 0.0 && r.upperBound >= r.lowerBound ? r : nil
        }
        let isRibbonCollapsed = effectiveTier == .userOverride || validRange == nil
        let halfLifeRangeUsed = isRibbonCollapsed ? nil : validRange

        let resolvedLow = try halfLifeRangeUsed.map { r in
            try doses.compactMap { try PkSolver.resolveDoseKinetics(compound, $0, sortedMealEpochsSec: sortedMeals,
                                                                    forcedHalfLifeHours: r.lowerBound,
                                                                    routeKineticsMode: routeKineticsMode) }
        }
        let resolvedHigh = try halfLifeRangeUsed.map { r in
            try doses.compactMap { try PkSolver.resolveDoseKinetics(compound, $0, sortedMealEpochsSec: sortedMeals,
                                                                    forcedHalfLifeHours: r.upperBound,
                                                                    routeKineticsMode: routeKineticsMode) }
        }

        var points: [PkSamplePoint] = []
        var peakCentral = 0.0
        if endEpochSec >= startEpochSec {
            let ts = sampleGrid(startEpochSec, endEpochSec, stepSec)
            let (centralArr, totalArr) = try PkSolver.evaluateSuperpositionSeries(resolved, ts)
            let lowArr = try resolvedLow.map { try PkSolver.evaluateSuperpositionSeries($0, ts).central }
            let highArr = try resolvedHigh.map { try PkSolver.evaluateSuperpositionSeries($0, ts).central }
            points.reserveCapacity(ts.count)
            for idx in ts.indices {
                let central = centralArr[idx]
                if central > peakCentral { peakCentral = central }
                var lowBound = central, highBound = central
                if let lowArr, let highArr {
                    let cLow = lowArr[idx], cHigh = highArr[idx]
                    lowBound = kotlinMin(kotlinMin(cLow, central), cHigh)
                    highBound = kotlinMax(kotlinMax(cLow, central), cHigh)
                }
                points.append(PkSamplePoint(epochSec: ts[idx], centralCanonical: central, totalCanonical: totalArr[idx],
                                            isProjected: false, centralLowCanonical: lowBound, centralHighCanonical: highBound))
            }
        }

        let threshold = clearBelowThresholdCanonical.flatMap { $0 > 0.0 ? $0 : nil }
        let clearEpoch = try threshold.flatMap {
            try PkSolver.findClearBelowEpochSec(resolved, thresholdCanonical: $0, referenceEpochSec: startEpochSec)
        }

        var clearBelowLowEpoch: Int64? = nil
        var clearBelowHighEpoch: Int64? = nil
        if let threshold {
            if isRibbonCollapsed || resolvedLow == nil || resolvedHigh == nil {
                clearBelowLowEpoch = clearEpoch
                clearBelowHighEpoch = clearEpoch
            } else if let resolvedLow, let resolvedHigh {
                let rawLow = try PkSolver.findClearBelowEpochSec(resolvedLow, thresholdCanonical: threshold, referenceEpochSec: startEpochSec)
                let rawHigh = try PkSolver.findClearBelowEpochSec(resolvedHigh, thresholdCanonical: threshold, referenceEpochSec: startEpochSec)
                clearBelowLowEpoch = if let rawLow, let clearEpoch { min(rawLow, clearEpoch) } else { rawLow }
                clearBelowHighEpoch = if let rawHigh, let clearEpoch { max(rawHigh, clearEpoch) } else { rawHigh }
            }
        }

        let steadyState = try computeSteadyStateIfApplicable(compound, resolved, endEpochSec)

        return .init(compoundId: compound.id, displayUnit: compound.defaultDose.unit, points: points, peakCanonical: peakCentral,
                     clearBelowThresholdEpochSec: clearEpoch, steadyStateEstimate: steadyState, hasUnknownDose: hasUnknownDose,
                     provenanceTier: effectiveTier, clearBelowLowEpochSec: clearBelowLowEpoch,
                     clearBelowHighEpochSec: clearBelowHighEpoch, halfLifeRangeHoursUsed: halfLifeRangeUsed,
                     isRibbonCollapsed: isRibbonCollapsed)
    }

    private struct PhaseBreakpoints {
        let tOnsetMin: Double
        let tPeakStartMin: Double
        let tPeakEndMin: Double
        let tEndMin: Double
    }

    private static func resolvePhaseBreakpoints(onsetMin: Double, comeupMin: Double, peakMin: Double, offsetMin: Double,
                                                totalMin: Double) -> PhaseBreakpoints {
        let tOnset = onsetMin.coerceAtLeast(0.0)
        let tEnd = totalMin.coerceAtLeast(tOnset)
        let rawSum = comeupMin + peakMin + offsetMin
        if tEnd <= tOnset + 1e-6 {
            return PhaseBreakpoints(tOnsetMin: tOnset, tPeakStartMin: tOnset, tPeakEndMin: tOnset, tEndMin: tOnset)
        }
        let activeSpan = tEnd - tOnset
        let cDur: Double, pDur: Double, oDur: Double

        if comeupMin <= 0.0 && peakMin <= 0.0 && offsetMin <= 0.0 {
            cDur = 0.20 * activeSpan
            pDur = 0.40 * activeSpan
            oDur = 0.40 * activeSpan
        } else if comeupMin > 0.0 && peakMin > 0.0 && offsetMin > 0.0 {
            let scale = activeSpan / rawSum
            cDur = comeupMin * scale
            pDur = peakMin * scale
            oDur = offsetMin * scale
        } else if comeupMin <= 0.0 && peakMin > 0.0 && offsetMin > 0.0 {
            let known = peakMin + offsetMin
            if known < activeSpan {
                let slack = activeSpan - known
                cDur = min(slack, 0.25 * activeSpan)
            } else {
                cDur = 0.10 * activeSpan
            }
            let rem = activeSpan - cDur
            pDur = peakMin * (rem / known)
            oDur = offsetMin * (rem / known)
        } else if comeupMin <= 0.0 && peakMin > 0.0 && offsetMin <= 0.0 {
            if peakMin < activeSpan {
                let slack = activeSpan - peakMin
                cDur = 0.35 * slack
                pDur = peakMin
                oDur = 0.65 * slack
            } else {
                cDur = 0.15 * activeSpan
                pDur = 0.60 * activeSpan
                oDur = 0.25 * activeSpan
            }
        } else if comeupMin > 0.0 && peakMin > 0.0 && offsetMin <= 0.0 {
            let known = comeupMin + peakMin
            if known < activeSpan {
                cDur = comeupMin
                pDur = peakMin
                oDur = activeSpan - known
            } else {
                oDur = 0.15 * activeSpan
                let rem = activeSpan - oDur
                cDur = comeupMin * (rem / known)
                pDur = peakMin * (rem / known)
            }
        } else if comeupMin > 0.0 && peakMin <= 0.0 && offsetMin > 0.0 {
            let known = comeupMin + offsetMin
            if known < activeSpan {
                cDur = comeupMin
                pDur = activeSpan - known
                oDur = offsetMin
            } else {
                let scale = activeSpan / known
                cDur = comeupMin * scale
                pDur = 0.0
                oDur = offsetMin * scale
            }
        } else if comeupMin > 0.0 && peakMin <= 0.0 && offsetMin <= 0.0 {
            let cCap = min(comeupMin, 0.40 * activeSpan)
            let rem = activeSpan - cCap
            cDur = cCap
            pDur = 0.50 * rem
            oDur = 0.50 * rem
        } else {
            // Only offsetMin > 0.
            let oCap = min(offsetMin, 0.60 * activeSpan)
            let rem = activeSpan - oCap
            cDur = 0.35 * rem
            pDur = 0.65 * rem
            oDur = oCap
        }

        let tPeakStart = tOnset + cDur
        let tPeakEnd = tPeakStart + pDur
        return PhaseBreakpoints(tOnsetMin: tOnset, tPeakStartMin: tPeakStart, tPeakEndMin: tPeakEnd, tEndMin: tPeakEnd + oDur)
    }

    private static func evalSinglePhaseIntensity(_ dtMin: Double, _ bp: PhaseBreakpoints) -> Double {
        if dtMin <= bp.tOnsetMin || dtMin >= bp.tEndMin { return 0.0 }
        if dtMin < bp.tPeakStartMin {
            let span = (bp.tPeakStartMin - bp.tOnsetMin).coerceAtLeast(1e-9)
            let u = ((dtMin - bp.tOnsetMin) / span).coerceIn(0.0, 1.0)
            return 0.5 * (1.0 - cos(Double.pi * u))
        }
        if dtMin <= bp.tPeakEndMin { return 1.0 }
        let span = (bp.tEndMin - bp.tPeakEndMin).coerceAtLeast(1e-9)
        let u = ((dtMin - bp.tPeakEndMin) / span).coerceIn(0.0, 1.0)
        return 0.5 * (1.0 + cos(Double.pi * u))
    }

    /// `C^1` raised-cosine `0...1` intensity with a non-crossing `[fast, slow]` ribbon; doses combine as
    /// `min(1, sum_i intensity_i(t))`.
    private static func evaluatePhaseEnvelopeCurve(compound: PkCompoundSpec, model: KineticModel.PhaseEnvelope,
                                                   doses: [PkDoseInput], startEpochSec: Int64, endEpochSec: Int64,
                                                   stepSec: Int64) -> PkCurveResult.PhaseEnvelopeCurve {
        let hasUnknownDose = doses.contains { $0.doseUnknown }
        let activeDoses = doses.filter { $0.doseUnknown || $0.quantity.toCanonical() > 0.0 }

        let bpFast = resolvePhaseBreakpoints(onsetMin: model.onsetMinMin, comeupMin: model.comeupMinMin,
                                             peakMin: model.peakMinMin, offsetMin: model.offsetMinMin, totalMin: model.totalMinMin)
        let bpNom = resolvePhaseBreakpoints(onsetMin: 0.5 * (model.onsetMinMin + model.onsetMaxMin),
                                            comeupMin: 0.5 * (model.comeupMinMin + model.comeupMaxMin),
                                            peakMin: 0.5 * (model.peakMinMin + model.peakMaxMin),
                                            offsetMin: 0.5 * (model.offsetMinMin + model.offsetMaxMin),
                                            totalMin: 0.5 * (model.totalMinMin + model.totalMaxMin))
        let bpSlow = resolvePhaseBreakpoints(onsetMin: model.onsetMaxMin, comeupMin: model.comeupMaxMin,
                                             peakMin: model.peakMaxMin, offsetMin: model.offsetMaxMin, totalMin: model.totalMaxMin)

        func evalSuperposed(_ epochSec: Int64, _ bp: PhaseBreakpoints) -> Double {
            var sum = 0.0
            for d in activeDoses {
                let dtSec = epochSec - d.takenAtEpochSec
                if dtSec <= 0 { continue }
                sum += evalSinglePhaseIntensity(Double(dtSec) / 60.0, bp)
                if sum >= 1.0 { return 1.0 }
            }
            return min(1.0, sum).coerceAtLeast(0.0)
        }

        var peakIntensity = 0.0
        func sampleAt(_ epochSec: Int64) -> PkSamplePoint {
            let vFast = evalSuperposed(epochSec, bpFast)
            let vNom = evalSuperposed(epochSec, bpNom)
            let vSlow = evalSuperposed(epochSec, bpSlow)
            if vNom > peakIntensity { peakIntensity = vNom }
            return PkSamplePoint(epochSec: epochSec, centralCanonical: vNom, totalCanonical: vNom, isProjected: false,
                                 centralLowCanonical: kotlinMin(kotlinMin(vFast, vNom), vSlow).coerceIn(0.0, 1.0),
                                 centralHighCanonical: kotlinMax(kotlinMax(vFast, vNom), vSlow).coerceIn(0.0, 1.0))
        }

        let points = sampleGrid(startEpochSec, endEpochSec, stepSec).map(sampleAt)

        let latestDoseEpoch = activeDoses.map(\.takenAtEpochSec).max()
        let onsetNominalEpoch = latestDoseEpoch.map { $0 + (bpNom.tOnsetMin * 60.0).kotlinRoundToLong }
        let peakStartNominalEpoch = latestDoseEpoch.map { e -> Int64 in
            let raw = e + (bpNom.tPeakStartMin * 60.0).kotlinRoundToLong
            return onsetNominalEpoch.map { max($0, raw) } ?? raw
        }
        let peakEndNominalEpoch = latestDoseEpoch.map { e -> Int64 in
            let raw = e + (bpNom.tPeakEndMin * 60.0).kotlinRoundToLong
            return peakStartNominalEpoch.map { max($0, raw) } ?? raw
        }
        let rawFastEnd = activeDoses.map { $0.takenAtEpochSec + (bpFast.tEndMin * 60.0).kotlinRoundToLong }.max()
        let rawNomEnd = activeDoses.map { $0.takenAtEpochSec + (bpNom.tEndMin * 60.0).kotlinRoundToLong }.max()
        let rawSlowEnd = activeDoses.map { $0.takenAtEpochSec + (bpSlow.tEndMin * 60.0).kotlinRoundToLong }.max()
        let offsetEndNominalEpoch = if let f = rawFastEnd, let n = rawNomEnd { max(f, n) } else { rawNomEnd }
        let offsetEndSlowEpoch = if let n = offsetEndNominalEpoch, let s = rawSlowEnd { max(n, s) } else { rawSlowEnd }

        return .init(compoundId: compound.id, points: points, peakIntensity: peakIntensity,
                     onsetNominalEpochSec: onsetNominalEpoch, peakStartNominalEpochSec: peakStartNominalEpoch,
                     peakEndNominalEpochSec: peakEndNominalEpoch, offsetEndFastEpochSec: rawFastEnd,
                     offsetEndNominalEpochSec: offsetEndNominalEpoch, offsetEndSlowEpochSec: offsetEndSlowEpoch,
                     disclaimer: PkCurveResult.phaseEnvelopeDisclaimer, hasUnknownDose: hasUnknownDose)
    }

    private static func computeSteadyStateIfApplicable(_ compound: PkCompoundSpec, _ resolved: [PkSolver.ResolvedDoseKinetics],
                                                       _ evalEpochSec: Int64) throws -> SteadyStateSummary? {
        guard case .bateman1Comp(let model) = compound.model, let intervalHours = model.typicalIntervalHours else { return nil }
        // Kotlin `maxByOrNull` keeps the first maximum.
        guard let latest = resolved.reduce(nil, { (best: PkSolver.ResolvedDoseKinetics?, rd) in
            best.map { rd.dose.takenAtEpochSec > $0.dose.takenAtEpochSec ? rd : $0 } ?? rd
        }) else { return nil }
        let currentCentral = try PkSolver.evaluateSuperpositionAt(resolved, evalEpochSec).central
        return try PkSteadyState.evaluateSteadyState(doseCanonical: latest.doseCanonical, bioavailability: latest.bioavailability,
                                                     halfLifeHours: latest.halfLifeHours, timeToPeakHours: model.timeToPeakHours,
                                                     intervalHours: intervalHours, currentCentralCanonical: currentCentral)
    }

    package static func evaluateMultiCompound24h(_ compoundsWithDoses: [(PkCompoundSpec, [PkDoseInput])], startEpochSec: Int64,
                                                endEpochSec: Int64, stepSec: Int64 = 900, bodyContext: PkBodyContext = .standard,
                                                mealEpochsSec: [Int64] = [],
                                                routeKineticsMode: PkRouteKineticsMode = .routeAware) throws -> PkMultiCompoundChartData {
        let evaluated = try compoundsWithDoses.map { spec, doses in
            (spec, try evaluateCurve(compound: spec, doses: doses, startEpochSec: startEpochSec, endEpochSec: endEpochSec,
                                     stepSec: stepSec, bodyContext: bodyContext, mealEpochsSec: mealEpochsSec,
                                     routeKineticsMode: routeKineticsMode))
        }
        return PkForecast.buildMultiCompoundSeries(evaluated)
    }

    package static func projectAdherentForecast(compound: PkCompoundSpec, confirmedDoses: [PkDoseInput], schedule: DoseSchedule,
                                               asOfEpochSec: Int64, horizonDays: Int = PkForecast.defaultForecastHorizonDays,
                                               stepSec: Int64 = 3_600, mealEpochsSec: [Int64] = [],
                                               zone: PkZone) throws -> PkForecastTail? {
        try PkForecast.projectAdherentTail(compound: compound, confirmedDoses: confirmedDoses, schedule: schedule,
                                           asOfEpochSec: asOfEpochSec, horizonDays: horizonDays, stepSec: stepSec,
                                           mealEpochsSec: mealEpochsSec, zone: zone)
    }

    /// `zone` is required: Kotlin defaults to `ZoneId.systemDefault()`, which a shared core must never read (H9).
    package static func evaluateBiometricOverlay(compound: PkCompoundSpec, confirmedDoses: [PkDoseInput],
                                                dailyRhrBpm: [String: Double], dailyHrvMs: [String: Double],
                                                windowStartDayIso: String, windowEndDayIso: String, mealEpochsSec: [Int64] = [],
                                                titrationMarkersByDay: [String: String] = [:],
                                                zone: PkZone,
                                                routeKineticsMode: PkRouteKineticsMode = .routeAware,
                                                daysNeeded: (Int) -> Int = { _ in 1 }) throws -> PkBiometricOverlaySummary {
        try PkForecast.evaluateBiometricOverlay(compound: compound, confirmedDoses: confirmedDoses, dailyRhrBpm: dailyRhrBpm,
                                                dailyHrvMs: dailyHrvMs, windowStartDayIso: windowStartDayIso,
                                                windowEndDayIso: windowEndDayIso, mealEpochsSec: mealEpochsSec,
                                                titrationMarkersByDay: titrationMarkersByDay, zone: zone,
                                                routeKineticsMode: routeKineticsMode, daysNeeded: daysNeeded)
    }

    package static func adviseTrialProtocol(_ compoundId: String, customSpec: PkCompoundSpec? = nil,
                                           overrideHalfLifeHours: Double? = nil, defaultWashoutDays: Int = 7) throws -> PkTrialAdvice {
        try PkSteadyState.adviseTrialProtocol(compoundId: compoundId, customSpec: customSpec,
                                              overrideHalfLifeHours: overrideHalfLifeHours, defaultWashoutDays: defaultWashoutDays)
    }
}


// MARK: - Readouts from the solved grid

extension PkEngine {
    package struct Readout: Encodable, Sendable, Equatable {
        let epochSec: Int64
        let low: Double
        let nominal: Double
        let high: Double
        let unitLabel: String
    }

    package struct Window: Encodable, Sendable, Equatable {
        let start: Readout
        let peak: Readout
        let end: Readout
    }

    /// A point outside the solved interval, or a model without a timed level, has no reading.
    /// All three ribbon channels use the same two adjacent epochs, including across a clock fold.
    package static func window(_ curve: PkCurveResult, from start: Int64, through end: Int64) -> Window? {
        guard start <= end else { return nil }
        let readings: [Readout]
        switch curve {
        case .systemicMass(let mass):
            readings = mass.points.map { display($0, factor: mass.displayUnit.toCanonicalFactor, label: mass.displayUnit.symbol) }
        case .phaseEnvelope(let phase):
            readings = phase.points.map { display($0, factor: 1, label: "% phase") }
        case .ethanolBac(let bac):
            readings = bac.points.map {
                Readout(epochSec: $0.epochSec, low: $0.mmLowGdL ?? $0.michaelisMentenGdL, nominal: $0.michaelisMentenGdL,
                        high: $0.mmHighGdL ?? $0.michaelisMentenGdL, unitLabel: "g/dL")
            }
        case .nonKinetic, .saturationTimeline:
            return nil
        }
        guard let first = interpolate(readings, at: start), let last = interpolate(readings, at: end) else { return nil }
        // Keep the earliest high-ribbon maximum on the chart's sampled grid.
        let peak = readings.lazy.filter { (start...end).contains($0.epochSec) }.max { $0.high < $1.high }
        return Window(start: first, peak: peak ?? first, end: last)
    }

    private static func display(_ p: PkSamplePoint, factor: Double, label: String) -> Readout {
        Readout(epochSec: p.epochSec, low: (p.centralLowCanonical ?? p.centralCanonical) / factor,
                nominal: p.centralCanonical / factor, high: (p.centralHighCanonical ?? p.centralCanonical) / factor,
                unitLabel: label)
    }

    private static func interpolate(_ points: [Readout], at epoch: Int64) -> Readout? {
        guard let index = points.firstIndex(where: { $0.epochSec >= epoch }) else { return nil }
        let right = points[index]
        if right.epochSec == epoch { return right }
        guard index > 0 else { return nil }
        let left = points[index - 1]
        let fraction = Double(epoch - left.epochSec) / Double(right.epochSec - left.epochSec)
        func blend(_ a: Double, _ b: Double) -> Double { a + (b - a) * fraction }
        return Readout(epochSec: epoch, low: blend(left.low, right.low), nominal: blend(left.nominal, right.nominal),
                       high: blend(left.high, right.high), unitLabel: left.unitLabel)
    }

    /// The dose sheet uses the nearest existing grid point at each of 48 subdivisions, in canonical units.
    package static func previewPlot(_ curve: PkCurveResult, through end: Int64) -> [Double] {
        guard case .systemicMass(let mass) = curve else { return [] }
        let points = mass.points.prefix { $0.epochSec <= end }
        guard points.count >= 2 else { return [] }
        return (0...48).map { i in
            let index = Int((Double(i) / 48 * Double(points.count - 1)).rounded())
            return max(0, points[index].centralCanonical)
        }
    }
}
