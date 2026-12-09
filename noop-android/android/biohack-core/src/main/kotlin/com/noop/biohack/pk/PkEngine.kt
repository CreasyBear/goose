package com.noop.biohack.pk

import java.time.ZoneId
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Pure JVM top-level orchestrator for Goose's clean-room pharmacokinetics engine (`:biohack-core`).
 *
 * Dispatches each compound cleanly to its physiologically appropriate kinetic model:
 * - [KineticModel.Bateman1Comp] / [KineticModel.BimodalRelease] -> [PkCurveResult.SystemicMassCurve]
 * - [KineticModel.SaturableEthanol] -> [PkCurveResult.EthanolBacCurve]
 * - [KineticModel.TissueSaturation] -> [PkCurveResult.SaturationTimeline]
 * - [KineticModel.PhaseEnvelope] -> [PkCurveResult.PhaseEnvelopeCurve]
 * - [KineticModel.HomeostaticIntake] / [KineticModel.TissueStore] -> [PkCurveResult.NonKinetic]
 */
object PkEngine {

    /**
     * Evaluates a compound's curve over `[startEpochSec, endEpochSec]` at grid spacing [stepSec].
     * Strictly enforces [UnitFamily] compatibility on every dose input and refuses to fabricate
     * exponential decay curves for non-kinetic / tissue-stored compounds.
     */
    fun evaluateCurve(
        compound: PkCompoundSpec,
        doses: List<PkDoseInput>,
        startEpochSec: Long,
        endEpochSec: Long,
        stepSec: Long = 900L,
        bodyContext: PkBodyContext = PkBodyContext(),
        mealEpochsSec: List<Long> = emptyList(),
        clearBelowThresholdCanonical: Double? = compound.clearanceThresholdCanonical ?: compound.bedtimeCautionCanonicalMg,
    ): PkCurveResult {
        require(stepSec > 0L) { "stepSec must be > 0" }
        for (dose in doses) {
            if (!dose.doseUnknown) {
                require(dose.quantity.family == compound.unitFamily) {
                    "Unit family mismatch for ${compound.id}: expected ${compound.unitFamily}, got ${dose.quantity.family} (${dose.quantity.unit.symbol})"
                }
            }
        }

        return when (val m = compound.model) {
            is KineticModel.Bateman1Comp,
            is KineticModel.BimodalRelease,
            -> evaluateSystemicCurve(
                compound = compound,
                doses = doses,
                startEpochSec = startEpochSec,
                endEpochSec = endEpochSec,
                stepSec = stepSec,
                mealEpochsSec = mealEpochsSec,
                clearBelowThresholdCanonical = clearBelowThresholdCanonical,
            )

            is KineticModel.SaturableEthanol -> PkEthanolModel.evaluateTimeline(
                compoundId = compound.id,
                doses = doses,
                startEpochSec = startEpochSec,
                endEpochSec = endEpochSec,
                stepSec = stepSec,
                body = bodyContext,
                model = m,
            )

            is KineticModel.TissueSaturation -> PkSteadyState.evaluateTissueSaturation(
                compound = compound,
                model = m,
                doses = doses,
                startEpochSec = startEpochSec,
                endEpochSec = endEpochSec,
            )

            is KineticModel.HomeostaticIntake -> PkCurveResult.NonKinetic(
                compoundId = compound.id,
                reason = m.refusalReason,
                linkedTelemetry = m.linkedTelemetry,
                absorptionWindowHours = m.absorptionWindowHours,
                halfLifeHours = null,
            )

            is KineticModel.TissueStore -> PkCurveResult.NonKinetic(
                compoundId = compound.id,
                reason = m.refusalReason,
                linkedBiomarkerKey = m.linkedBiomarkerKey,
                halfLifeHours = null,
            )

            is KineticModel.PhaseEnvelope -> evaluatePhaseEnvelopeCurve(
                compound = compound,
                model = m,
                doses = doses,
                startEpochSec = startEpochSec,
                endEpochSec = endEpochSec,
                stepSec = stepSec,
            )
        }
    }

    private fun evaluateSystemicCurve(
        compound: PkCompoundSpec,
        doses: List<PkDoseInput>,
        startEpochSec: Long,
        endEpochSec: Long,
        stepSec: Long,
        mealEpochsSec: List<Long>,
        clearBelowThresholdCanonical: Double?,
    ): PkCurveResult.SystemicMassCurve {
        val hasUnknownDose = doses.any { it.doseUnknown }
        val sortedMeals = PkSolver.sortMealEpochs(mealEpochsSec)
        val resolved = doses.mapNotNull { PkSolver.resolveDoseKinetics(compound, it, sortedMeals) }
        val effectiveTier = if (resolved.any { it.dose.overrideHalfLifeHours != null }) {
            PkProvenanceTier.USER_OVERRIDE
        } else {
            compound.provenance.sourceTier
        }
        val validRange = compound.provenance.halfLifeRangeHours?.takeIf {
            it.start.isFinite() && it.endInclusive.isFinite() && it.start > 0.0 && it.endInclusive >= it.start
        }
        val isRibbonCollapsed = effectiveTier == PkProvenanceTier.USER_OVERRIDE || validRange == null
        val halfLifeRangeUsed = if (isRibbonCollapsed) null else validRange

        val resolvedLow = if (halfLifeRangeUsed != null) {
            doses.mapNotNull {
                PkSolver.resolveDoseKinetics(compound, it, sortedMeals, forcedHalfLifeHours = halfLifeRangeUsed.start)
            }
        } else {
            null
        }
        val resolvedHigh = if (halfLifeRangeUsed != null) {
            doses.mapNotNull {
                PkSolver.resolveDoseKinetics(compound, it, sortedMeals, forcedHalfLifeHours = halfLifeRangeUsed.endInclusive)
            }
        } else {
            null
        }

        val points = mutableListOf<PkSamplePoint>()
        var peakCentral = 0.0

        if (endEpochSec >= startEpochSec) {
            val sampleTimes = ArrayList<Long>()
            var t = startEpochSec
            while (t <= endEpochSec) {
                sampleTimes.add(t)
                t += stepSec
            }
            if (sampleTimes.lastOrNull() != endEpochSec) {
                sampleTimes.add(endEpochSec)
            }
            val tsArr = sampleTimes.toLongArray()
            val (centralArr, totalArr) = PkSolver.evaluateSuperpositionSeries(resolved, tsArr)
            val lowArr = resolvedLow?.let { PkSolver.evaluateSuperpositionSeries(it, tsArr).first }
            val highArr = resolvedHigh?.let { PkSolver.evaluateSuperpositionSeries(it, tsArr).first }
            for (idx in tsArr.indices) {
                val central = centralArr[idx]
                if (central > peakCentral) peakCentral = central
                val (lowBound, highBound) = if (lowArr != null && highArr != null) {
                    val cLow = lowArr[idx]
                    val cHigh = highArr[idx]
                    minOf(cLow, central, cHigh) to maxOf(cLow, central, cHigh)
                } else {
                    central to central
                }
                points.add(
                    PkSamplePoint(
                        epochSec = tsArr[idx],
                        centralCanonical = central,
                        totalCanonical = totalArr[idx],
                        isProjected = false,
                        centralLowCanonical = lowBound,
                        centralHighCanonical = highBound,
                    ),
                )
            }
        }

        val hasThreshold = clearBelowThresholdCanonical != null && clearBelowThresholdCanonical > 0.0
        val clearEpoch = if (hasThreshold) {
            PkSolver.findClearBelowEpochSec(
                resolvedDoses = resolved,
                thresholdCanonical = clearBelowThresholdCanonical!!,
                referenceEpochSec = startEpochSec,
            )
        } else {
            null
        }

        val clearBelowLowEpoch: Long?
        val clearBelowHighEpoch: Long?
        if (!hasThreshold) {
            clearBelowLowEpoch = null
            clearBelowHighEpoch = null
        } else if (isRibbonCollapsed || resolvedLow == null || resolvedHigh == null) {
            clearBelowLowEpoch = clearEpoch
            clearBelowHighEpoch = clearEpoch
        } else {
            val rawLow = PkSolver.findClearBelowEpochSec(
                resolvedDoses = resolvedLow,
                thresholdCanonical = clearBelowThresholdCanonical!!,
                referenceEpochSec = startEpochSec,
            )
            val rawHigh = PkSolver.findClearBelowEpochSec(
                resolvedDoses = resolvedHigh,
                thresholdCanonical = clearBelowThresholdCanonical,
                referenceEpochSec = startEpochSec,
            )
            clearBelowLowEpoch = if (rawLow != null && clearEpoch != null) minOf(rawLow, clearEpoch) else rawLow
            clearBelowHighEpoch = if (rawHigh != null && clearEpoch != null) maxOf(rawHigh, clearEpoch) else rawHigh
        }

        val steadyState = computeSteadyStateIfApplicable(compound, resolved, endEpochSec)

        return PkCurveResult.SystemicMassCurve(
            compoundId = compound.id,
            displayUnit = compound.defaultDose.unit,
            points = points,
            peakCanonical = peakCentral,
            clearBelowThresholdEpochSec = clearEpoch,
            steadyStateEstimate = steadyState,
            hasUnknownDose = hasUnknownDose,
            provenanceTier = effectiveTier,
            clearBelowLowEpochSec = clearBelowLowEpoch,
            clearBelowHighEpochSec = clearBelowHighEpoch,
            halfLifeRangeHoursUsed = halfLifeRangeUsed,
            isRibbonCollapsed = isRibbonCollapsed,
        )
    }

    private data class PhaseBreakpoints(
        val tOnsetMin: Double,
        val tPeakStartMin: Double,
        val tPeakEndMin: Double,
        val tEndMin: Double,
    )

    private fun resolvePhaseBreakpoints(
        onsetMin: Double,
        comeupMin: Double,
        peakMin: Double,
        offsetMin: Double,
        totalMin: Double,
    ): PhaseBreakpoints {
        val tOnset = onsetMin.coerceAtLeast(0.0)
        val tEnd = totalMin.coerceAtLeast(tOnset)
        val rawSum = comeupMin + peakMin + offsetMin
        if (tEnd <= tOnset + 1e-6) {
            return PhaseBreakpoints(
                tOnsetMin = tOnset,
                tPeakStartMin = tOnset,
                tPeakEndMin = tOnset,
                tEndMin = tOnset,
            )
        }
        val activeSpan = tEnd - tOnset

        val cDur: Double
        val pDur: Double
        val oDur: Double

        when {
            comeupMin <= 0.0 && peakMin <= 0.0 && offsetMin <= 0.0 -> {
                cDur = 0.20 * activeSpan
                pDur = 0.40 * activeSpan
                oDur = 0.40 * activeSpan
            }
            comeupMin > 0.0 && peakMin > 0.0 && offsetMin > 0.0 -> {
                val scale = activeSpan / rawSum
                cDur = comeupMin * scale
                pDur = peakMin * scale
                oDur = offsetMin * scale
            }
            comeupMin <= 0.0 && peakMin > 0.0 && offsetMin > 0.0 -> {
                val known = peakMin + offsetMin
                if (known < activeSpan) {
                    val slack = activeSpan - known
                    cDur = min(slack, 0.25 * activeSpan)
                    val rem = activeSpan - cDur
                    pDur = peakMin * (rem / known)
                    oDur = offsetMin * (rem / known)
                } else {
                    cDur = 0.10 * activeSpan
                    val rem = activeSpan - cDur
                    pDur = peakMin * (rem / known)
                    oDur = offsetMin * (rem / known)
                }
            }
            comeupMin <= 0.0 && peakMin > 0.0 && offsetMin <= 0.0 -> {
                if (peakMin < activeSpan) {
                    val slack = activeSpan - peakMin
                    cDur = 0.35 * slack
                    pDur = peakMin
                    oDur = 0.65 * slack
                } else {
                    cDur = 0.15 * activeSpan
                    pDur = 0.60 * activeSpan
                    oDur = 0.25 * activeSpan
                }
            }
            comeupMin > 0.0 && peakMin > 0.0 && offsetMin <= 0.0 -> {
                val known = comeupMin + peakMin
                if (known < activeSpan) {
                    cDur = comeupMin
                    pDur = peakMin
                    oDur = activeSpan - known
                } else {
                    oDur = 0.15 * activeSpan
                    val rem = activeSpan - oDur
                    cDur = comeupMin * (rem / known)
                    pDur = peakMin * (rem / known)
                }
            }
            comeupMin > 0.0 && peakMin <= 0.0 && offsetMin > 0.0 -> {
                val known = comeupMin + offsetMin
                if (known < activeSpan) {
                    cDur = comeupMin
                    pDur = activeSpan - known
                    oDur = offsetMin
                } else {
                    val scale = activeSpan / known
                    cDur = comeupMin * scale
                    pDur = 0.0
                    oDur = offsetMin * scale
                }
            }
            comeupMin > 0.0 && peakMin <= 0.0 && offsetMin <= 0.0 -> {
                val cCap = min(comeupMin, 0.40 * activeSpan)
                val rem = activeSpan - cCap
                cDur = cCap
                pDur = 0.50 * rem
                oDur = 0.50 * rem
            }
            else -> {
                // Only offsetMin > 0
                val oCap = min(offsetMin, 0.60 * activeSpan)
                val rem = activeSpan - oCap
                cDur = 0.35 * rem
                pDur = 0.65 * rem
                oDur = oCap
            }
        }

        val tPeakStart = tOnset + cDur
        val tPeakEnd = tPeakStart + pDur
        return PhaseBreakpoints(
            tOnsetMin = tOnset,
            tPeakStartMin = tPeakStart,
            tPeakEndMin = tPeakEnd,
            tEndMin = tPeakEnd + oDur,
        )
    }

    private fun evalSinglePhaseIntensity(dtMin: Double, bp: PhaseBreakpoints): Double {
        if (dtMin <= bp.tOnsetMin || dtMin >= bp.tEndMin) return 0.0
        if (dtMin < bp.tPeakStartMin) {
            val span = (bp.tPeakStartMin - bp.tOnsetMin).coerceAtLeast(1e-9)
            val u = ((dtMin - bp.tOnsetMin) / span).coerceIn(0.0, 1.0)
            return 0.5 * (1.0 - cos(PI * u))
        }
        if (dtMin <= bp.tPeakEndMin) return 1.0
        val span = (bp.tEndMin - bp.tPeakEndMin).coerceAtLeast(1e-9)
        val u = ((dtMin - bp.tPeakEndMin) / span).coerceIn(0.0, 1.0)
        return 0.5 * (1.0 + cos(PI * u))
    }

    /**
     * Evaluates a [KineticModel.PhaseEnvelope] into a smooth `C^1` raised-cosine `0.0..1.0`
     * relative intensity curve with a strictly non-crossing `[fast_duration, slow_duration]` ribbon
     * (`centralLowCanonical <= centralCanonical <= centralHighCanonical`).
     *
     * Multi-dose combination uses capped additive superposition `min(1.0, sum_i intensity_i(t))`
     * so overlapping redoses reinforce cleanly up to the `100%` relative ceiling without exceeding `1.0`.
     */
    private fun evaluatePhaseEnvelopeCurve(
        compound: PkCompoundSpec,
        model: KineticModel.PhaseEnvelope,
        doses: List<PkDoseInput>,
        startEpochSec: Long,
        endEpochSec: Long,
        stepSec: Long,
    ): PkCurveResult.PhaseEnvelopeCurve {
        val hasUnknownDose = doses.any { it.doseUnknown }
        val activeDoses = doses.filter { it.doseUnknown || it.quantity.toCanonical() > 0.0 }

        val bpFast = resolvePhaseBreakpoints(
            onsetMin = model.onsetMinMin,
            comeupMin = model.comeupMinMin,
            peakMin = model.peakMinMin,
            offsetMin = model.offsetMinMin,
            totalMin = model.totalMinMin,
        )
        val bpNom = resolvePhaseBreakpoints(
            onsetMin = 0.5 * (model.onsetMinMin + model.onsetMaxMin),
            comeupMin = 0.5 * (model.comeupMinMin + model.comeupMaxMin),
            peakMin = 0.5 * (model.peakMinMin + model.peakMaxMin),
            offsetMin = 0.5 * (model.offsetMinMin + model.offsetMaxMin),
            totalMin = 0.5 * (model.totalMinMin + model.totalMaxMin),
        )
        val bpSlow = resolvePhaseBreakpoints(
            onsetMin = model.onsetMaxMin,
            comeupMin = model.comeupMaxMin,
            peakMin = model.peakMaxMin,
            offsetMin = model.offsetMaxMin,
            totalMin = model.totalMaxMin,
        )

        fun evalSuperposed(epochSec: Long, bp: PhaseBreakpoints): Double {
            var sum = 0.0
            for (d in activeDoses) {
                val dtSec = epochSec - d.takenAtEpochSec
                if (dtSec <= 0L) continue
                sum += evalSinglePhaseIntensity(dtSec / 60.0, bp)
                if (sum >= 1.0) return 1.0
            }
            return min(1.0, sum).coerceAtLeast(0.0)
        }

        val points = mutableListOf<PkSamplePoint>()
        var peakIntensity = 0.0

        fun sampleAt(epochSec: Long): PkSamplePoint {
            val vFast = evalSuperposed(epochSec, bpFast)
            val vNom = evalSuperposed(epochSec, bpNom)
            val vSlow = evalSuperposed(epochSec, bpSlow)
            if (vNom > peakIntensity) peakIntensity = vNom
            val low = minOf(vFast, vNom, vSlow).coerceIn(0.0, 1.0)
            val high = maxOf(vFast, vNom, vSlow).coerceIn(0.0, 1.0)
            return PkSamplePoint(
                epochSec = epochSec,
                centralCanonical = vNom,
                totalCanonical = vNom,
                isProjected = false,
                centralLowCanonical = low,
                centralHighCanonical = high,
            )
        }

        if (endEpochSec >= startEpochSec) {
            var t = startEpochSec
            while (t <= endEpochSec) {
                points.add(sampleAt(t))
                t += stepSec
            }
            if (points.lastOrNull()?.epochSec != endEpochSec) {
                points.add(sampleAt(endEpochSec))
            }
        }

        val latestDoseEpoch = activeDoses.maxOfOrNull { it.takenAtEpochSec }
        val onsetNominalEpoch = latestDoseEpoch?.let { it + (bpNom.tOnsetMin * 60.0).roundToLong() }
        val peakStartNominalEpoch = latestDoseEpoch?.let {
            val raw = it + (bpNom.tPeakStartMin * 60.0).roundToLong()
            if (onsetNominalEpoch != null) maxOf(onsetNominalEpoch, raw) else raw
        }
        val peakEndNominalEpoch = latestDoseEpoch?.let {
            val raw = it + (bpNom.tPeakEndMin * 60.0).roundToLong()
            if (peakStartNominalEpoch != null) maxOf(peakStartNominalEpoch, raw) else raw
        }
        val rawFastEnd = activeDoses.maxOfOrNull { it.takenAtEpochSec + (bpFast.tEndMin * 60.0).roundToLong() }
        val rawNomEnd = activeDoses.maxOfOrNull { it.takenAtEpochSec + (bpNom.tEndMin * 60.0).roundToLong() }
        val rawSlowEnd = activeDoses.maxOfOrNull { it.takenAtEpochSec + (bpSlow.tEndMin * 60.0).roundToLong() }
        val offsetEndFastEpoch = rawFastEnd
        val offsetEndNominalEpoch = if (offsetEndFastEpoch != null && rawNomEnd != null) {
            maxOf(offsetEndFastEpoch, rawNomEnd)
        } else {
            rawNomEnd
        }
        val offsetEndSlowEpoch = if (offsetEndNominalEpoch != null && rawSlowEnd != null) {
            maxOf(offsetEndNominalEpoch, rawSlowEnd)
        } else {
            rawSlowEnd
        }

        return PkCurveResult.PhaseEnvelopeCurve(
            compoundId = compound.id,
            points = points,
            peakIntensity = peakIntensity,
            onsetNominalEpochSec = onsetNominalEpoch,
            peakStartNominalEpochSec = peakStartNominalEpoch,
            peakEndNominalEpochSec = peakEndNominalEpoch,
            offsetEndFastEpochSec = offsetEndFastEpoch,
            offsetEndNominalEpochSec = offsetEndNominalEpoch,
            offsetEndSlowEpochSec = offsetEndSlowEpoch,
            disclaimer = PkCurveResult.PHASE_ENVELOPE_DISCLAIMER,
            hasUnknownDose = hasUnknownDose,
        )
    }

    private fun computeSteadyStateIfApplicable(
        compound: PkCompoundSpec,
        resolved: List<PkSolver.ResolvedDoseKinetics>,
        evalEpochSec: Long,
    ): SteadyStateSummary? {
        val model = compound.model as? KineticModel.Bateman1Comp ?: return null
        val intervalHours = model.typicalIntervalHours ?: return null
        val latest = resolved.maxByOrNull { it.dose.takenAtEpochSec } ?: return null
        val currentCentral = PkSolver.evaluateSuperpositionAt(resolved, evalEpochSec).first
        return PkSteadyState.evaluateSteadyState(
            doseCanonical = latest.doseCanonical,
            bioavailability = latest.bioavailability,
            halfLifeHours = latest.halfLifeHours,
            timeToPeakHours = model.timeToPeakHours,
            intervalHours = intervalHours,
            currentCentralCanonical = currentCentral,
        )
    }

    fun evaluateMultiCompound24h(
        compoundsWithDoses: List<Pair<PkCompoundSpec, List<PkDoseInput>>>,
        startEpochSec: Long,
        endEpochSec: Long,
        stepSec: Long = 900L,
        bodyContext: PkBodyContext = PkBodyContext(),
        mealEpochsSec: List<Long> = emptyList(),
    ): PkMultiCompoundChartData {
        val evaluated = compoundsWithDoses.map { (spec, doses) ->
            spec to evaluateCurve(
                compound = spec,
                doses = doses,
                startEpochSec = startEpochSec,
                endEpochSec = endEpochSec,
                stepSec = stepSec,
                bodyContext = bodyContext,
                mealEpochsSec = mealEpochsSec,
            )
        }
        return PkForecast.buildMultiCompoundSeries(evaluated)
    }

    fun projectAdherentForecast(
        compound: PkCompoundSpec,
        confirmedDoses: List<PkDoseInput>,
        schedule: DoseSchedule,
        asOfEpochSec: Long,
        horizonDays: Int = PkForecast.DEFAULT_FORECAST_HORIZON_DAYS,
        stepSec: Long = 3_600L,
        mealEpochsSec: List<Long> = emptyList(),
    ): PkForecastTail? = PkForecast.projectAdherentTail(
        compound = compound,
        confirmedDoses = confirmedDoses,
        schedule = schedule,
        asOfEpochSec = asOfEpochSec,
        horizonDays = horizonDays,
        stepSec = stepSec,
        mealEpochsSec = mealEpochsSec,
    )

    fun evaluateBiometricOverlay(
        compound: PkCompoundSpec,
        confirmedDoses: List<PkDoseInput>,
        dailyRhrBpm: Map<String, Double>,
        dailyHrvMs: Map<String, Double>,
        windowStartDayIso: String,
        windowEndDayIso: String,
        mealEpochsSec: List<Long> = emptyList(),
        titrationMarkersByDay: Map<String, String> = emptyMap(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): PkBiometricOverlaySummary = PkForecast.evaluateBiometricOverlay(
        compound = compound,
        confirmedDoses = confirmedDoses,
        dailyRhrBpm = dailyRhrBpm,
        dailyHrvMs = dailyHrvMs,
        windowStartDayIso = windowStartDayIso,
        windowEndDayIso = windowEndDayIso,
        mealEpochsSec = mealEpochsSec,
        titrationMarkersByDay = titrationMarkersByDay,
        zone = zone,
    )

    fun adviseTrialProtocol(
        compoundId: String,
        customSpec: PkCompoundSpec? = null,
        overrideHalfLifeHours: Double? = null,
        defaultWashoutDays: Int = 7,
    ): PkTrialAdvice = PkSteadyState.adviseTrialProtocol(
        compoundId = compoundId,
        customSpec = customSpec,
        overrideHalfLifeHours = overrideHalfLifeHours,
        defaultWashoutDays = defaultWashoutDays,
    )
}
