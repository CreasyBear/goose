package com.noop.biohack.pk

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Analytical steady-state metrics, exact Bateman total-body washout duration, lookback window
 * rule enforcement, tissue-saturation timelines (Creatine), and N-of-1 trial washout advice.
 */
object PkSteadyState {

    /** Minimum lookback padding (45 days) for 30d/90d accumulation charts. */
    const val MIN_LOOKBACK_DAYS: Double = 45.0

    /** Default washout residual threshold (`3%` remaining in total body `A_total / (D * F)`). */
    const val DEFAULT_WASHOUT_THRESHOLD_FRACTION: Double = 0.03

    /**
     * Computes exact lookback padding in seconds required prior to `windowStart` so long-acting
     * depots (e.g., weekly GLP-1s) never start artificially zeroed at the left chart edge:
     * `ceil(max(45 days, 6 * maxHalfLifeHours))`.
     */
    fun recommendedLookbackSec(maxHalfLifeHours: Double): Long {
        require(maxHalfLifeHours.isFinite() && maxHalfLifeHours >= 0.0) {
            "maxHalfLifeHours must be finite and >= 0"
        }
        val halfLifeSec = maxHalfLifeHours * 3600.0 * 6.0
        val minSec = MIN_LOOKBACK_DAYS * 86_400.0
        return ceil(max(minSec, halfLifeSec)).toLong()
    }

    /** Elimination-only washout lower bound `t = (-ln(theta) / ln(2)) * t½`. */
    fun eliminationOnlyWashoutHours(
        halfLifeHours: Double,
        thresholdFraction: Double = DEFAULT_WASHOUT_THRESHOLD_FRACTION,
    ): Double {
        require(halfLifeHours.isFinite() && halfLifeHours > 0.0) { "halfLifeHours must be finite and > 0" }
        require(thresholdFraction.isFinite() && thresholdFraction > 0.0 && thresholdFraction < 1.0) {
            "thresholdFraction must be finite and in (0, 1)"
        }
        return (-ln(thresholdFraction) / PkSolver.LN_2) * halfLifeHours
    }

    /**
     * Exact Bateman total-body washout duration solving `A_total(t) / (D * F) = thresholdFraction`
     * via monotone bisection for `t >= lagHours`.
     * Always `>= eliminationOnlyWashoutHours` because GI/SC depot mean residence time `1/ka`
     * extends total body clearance.
     */
    fun exactBatemanWashoutHours(
        halfLifeHours: Double,
        timeToPeakHours: Double,
        thresholdFraction: Double = DEFAULT_WASHOUT_THRESHOLD_FRACTION,
        lagHours: Double = 0.0,
    ): Double {
        require(halfLifeHours.isFinite() && halfLifeHours > 0.0) { "halfLifeHours must be finite and > 0" }
        require(timeToPeakHours.isFinite() && timeToPeakHours >= 0.0) { "timeToPeakHours must be finite and >= 0" }
        require(thresholdFraction.isFinite() && thresholdFraction > 0.0 && thresholdFraction < 1.0) {
            "thresholdFraction must be finite and in (0, 1)"
        }
        require(lagHours.isFinite() && lagHours >= 0.0) { "lagHours must be finite and >= 0" }
        val solved = PkSolver.solveAbsorptionRateKa(timeToPeakHours, halfLifeHours)
        if (solved.kaPerHour.isInfinite()) {
            return lagHours + eliminationOnlyWashoutHours(halfLifeHours, thresholdFraction)
        }

        fun fractionRemaining(tHours: Double): Double = PkSolver.batemanTotal(
            doseCanonical = 1.0,
            bioavailability = 1.0,
            kaPerHour = solved.kaPerHour,
            kePerHour = solved.kePerHour,
            elapsedHours = tHours,
            lagHours = lagHours,
        )

        var lo = lagHours
        var hi = lagHours + max(1.0, eliminationOnlyWashoutHours(halfLifeHours, thresholdFraction) * 1.5 + timeToPeakHours * 4.0)
        while (fractionRemaining(hi) > thresholdFraction) {
            lo = hi
            hi += (hi - lagHours)
        }
        repeat(80) {
            val mid = 0.5 * (lo + hi)
            if (fractionRemaining(mid) > thresholdFraction) {
                lo = mid
            } else {
                hi = mid
            }
        }
        return 0.5 * (lo + hi)
    }

    /**
     * Analytical steady-state summary for a repeated fixed dose `D` at regular interval `tauHours`.
     */
    fun evaluateSteadyState(
        doseCanonical: Double,
        bioavailability: Double,
        halfLifeHours: Double,
        timeToPeakHours: Double,
        intervalHours: Double,
        currentCentralCanonical: Double? = null,
    ): SteadyStateSummary {
        require(doseCanonical.isFinite() && doseCanonical > 0.0) { "doseCanonical must be finite and > 0" }
        require(bioavailability.isFinite() && bioavailability > 0.0 && bioavailability <= 1.0) {
            "bioavailability must be finite and in (0, 1]"
        }
        require(intervalHours.isFinite() && intervalHours > 0.0) { "intervalHours must be finite and > 0" }

        val solved = PkSolver.solveAbsorptionRateKa(timeToPeakHours, halfLifeHours)
        val ke = solved.kePerHour
        val ka = solved.kaPerHour
        val df = doseCanonical * bioavailability

        val expKeTau = exp(-ke * intervalHours)
        val denomKe = 1.0 - expKeTau
        val accumulationRatio = 1.0 / denomKe

        val tmaxSs: Double
        val ssTrough: Double
        val ssPeak: Double

        if (ka.isInfinite()) {
            tmaxSs = 0.0
            ssPeak = df / denomKe
            ssTrough = ssPeak * expKeTau
        } else if (abs(ka - ke) < PkSolver.LHOPITAL_EPSILON * max(ka, ke)) {
            val k = 0.5 * (ka + ke)
            val eTau = exp(-k * intervalHours)
            val denom = 1.0 - eTau
            tmaxSs = max(0.0, (1.0 / k) - (intervalHours * eTau / denom))
            fun evalLhopitalSs(t: Double): Double =
                df * k * exp(-k * t) * ((t / denom) + (intervalHours * eTau / (denom * denom)))
            ssTrough = evalLhopitalSs(0.0)
            ssPeak = evalLhopitalSs(tmaxSs)
        } else {
            val denomKa = 1.0 - exp(-ka * intervalHours)
            tmaxSs = ln((ka / denomKa) / (ke / denomKe)) / (ka - ke)
            fun evalSs(t: Double): Double =
                df * (ka / (ka - ke)) * (exp(-ke * t) / denomKe - exp(-ka * t) / denomKa)
            ssTrough = evalSs(0.0)
            ssPeak = evalSs(tmaxSs)
        }

        val hours90 = (-ln(0.10) / PkSolver.LN_2) * halfLifeHours
        val hours95 = (-ln(0.05) / PkSolver.LN_2) * halfLifeHours
        val hours97 = (-ln(0.03) / PkSolver.LN_2) * halfLifeHours
        val exactWashout = exactBatemanWashoutHours(
            halfLifeHours = halfLifeHours,
            timeToPeakHours = timeToPeakHours,
            thresholdFraction = DEFAULT_WASHOUT_THRESHOLD_FRACTION,
        )
        val currentFraction = if (currentCentralCanonical != null && ssPeak > 0.0) {
            (currentCentralCanonical / ssPeak).coerceAtLeast(0.0)
        } else {
            null
        }

        return SteadyStateSummary(
            intervalHours = intervalHours,
            accumulationRatio = accumulationRatio,
            steadyStateTmaxHours = tmaxSs,
            steadyStateTroughCanonical = ssTrough,
            steadyStatePeakCanonical = ssPeak,
            hoursTo90Pct = hours90,
            hoursTo95Pct = hours95,
            hoursTo97Pct = hours97,
            exactWashoutHoursTo3Pct = exactWashout,
            currentFractionOfSteadyStatePeak = currentFraction,
        )
    }

    /**
     * Evaluates daily intramuscular saturation `S(d) in [0.0, 1.0]` for tissue-saturation compounds
     * such as Creatine Monohydrate (Hultman et al. 1996; Kreider et al. 2017 ISSN).
     * Never produces a plasma exponential decay curve.
     */
    fun evaluateTissueSaturation(
        compound: PkCompoundSpec,
        model: KineticModel.TissueSaturation,
        doses: List<PkDoseInput>,
        startEpochSec: Long,
        endEpochSec: Long,
    ): PkCurveResult.SaturationTimeline {
        for (d in doses) {
            if (!d.doseUnknown) {
                require(d.quantity.family == compound.unitFamily) {
                    "Unit family mismatch for ${compound.id}: expected ${compound.unitFamily}, got ${d.quantity.family} (${d.quantity.unit.symbol})"
                }
            }
        }
        val hasUnknownDose = doses.any { it.doseUnknown }
        if (endEpochSec < startEpochSec) {
            return PkCurveResult.SaturationTimeline(
                compoundId = compound.id,
                dailySaturationFraction = emptyList(),
                currentSaturationPct = 0.0,
                estimatedWashoutDays = model.washoutDays,
                hasUnknownDose = hasUnknownDose,
            )
        }

        val startDay = Instant.ofEpochSecond(startEpochSec).atZone(ZoneOffset.UTC).toLocalDate()
        val endDay = Instant.ofEpochSecond(endEpochSec).atZone(ZoneOffset.UTC).toLocalDate()

        val dailyGrams = mutableMapOf<LocalDate, Double>()
        for (d in doses) {
            if (d.doseUnknown) continue
            val g = d.quantity.convertTo(DoseUnit.G).amount
            if (g <= 0.0) continue
            val day = Instant.ofEpochSecond(d.takenAtEpochSec).atZone(ZoneOffset.UTC).toLocalDate()
            dailyGrams[day] = (dailyGrams[day] ?: 0.0) + g
        }

        val earliestDoseDay = dailyGrams.keys.minOrNull()
        val simStart = if (earliestDoseDay != null && earliestDoseDay.isBefore(startDay)) {
            earliestDoseDay
        } else {
            startDay
        }

        // Calibrated per PK_MODELS.md §2.6:
        // 5 g/d maintenance -> ~28 d to 100% (5/140 = 0.035714/d);
        // 20 g/d loading -> capped at 0.18/d (~6-7 d to 100%);
        // washout decays linearly over ~35 days (-1/35 per missed day).
        val maintenanceScale = model.maintenanceDaysToSaturation * 5.0
        val dailyDecay = 1.0 / max(model.washoutDays.toDouble(), 35.0)

        var saturation = 0.0
        val timeline = mutableListOf<Pair<String, Double>>()
        var day = simStart
        while (!day.isAfter(endDay)) {
            val grams = dailyGrams[day] ?: 0.0
            saturation = if (grams > 0.0) {
                val deltaUp = min(0.18, grams / maintenanceScale)
                min(1.0, saturation + deltaUp)
            } else {
                max(0.0, saturation - dailyDecay)
            }
            if (!day.isBefore(startDay)) {
                timeline.add(day.toString() to saturation)
            }
            day = day.plusDays(1)
        }

        val currentPct = (timeline.lastOrNull()?.second ?: 0.0) * 100.0
        return PkCurveResult.SaturationTimeline(
            compoundId = compound.id,
            dailySaturationFraction = timeline,
            currentSaturationPct = currentPct,
            estimatedWashoutDays = model.washoutDays,
            hasUnknownDose = hasUnknownDose,
        )
    }

    /**
     * Computes PK-grounded N-of-1 trial washout and steady-state ramp guidance for [compoundId].
     * Never mutates an already-frozen `FrozenTrialProtocol`.
     */
    fun adviseTrialProtocol(
        compoundId: String,
        customSpec: PkCompoundSpec? = null,
        overrideHalfLifeHours: Double? = null,
        defaultWashoutDays: Int = 7,
    ): PkTrialAdvice {
        val baseSpec = customSpec ?: PkCompoundCatalog.findByIdOrAlias(compoundId)
        if (baseSpec == null) {
            return PkTrialAdvice(
                compoundId = compoundId,
                recommendedWashoutDays = defaultWashoutDays,
                exactWashoutHours = null,
                steadyStateRampDays = null,
                isTissueStored = false,
                isNonKinetic = true,
                rationale = "Unmapped compound; using default $defaultWashoutDays-day washout floor.",
            )
        }

        val spec = if (overrideHalfLifeHours != null && baseSpec.halfLifeHours != null) {
            baseSpec.withUserOverrideHalfLife(overrideHalfLifeHours)
        } else {
            baseSpec
        }

        return when (val m = spec.model) {
            is KineticModel.Bateman1Comp -> {
                val washoutHours = exactBatemanWashoutHours(
                    halfLifeHours = m.halfLifeHours,
                    timeToPeakHours = m.timeToPeakHours,
                    thresholdFraction = DEFAULT_WASHOUT_THRESHOLD_FRACTION,
                )
                val washoutDays = ceil(washoutHours / 24.0).toInt().coerceAtLeast(1)
                val ssRampHours = (-ln(0.05) / PkSolver.LN_2) * m.halfLifeHours
                val ssRampDays = ceil(ssRampHours / 24.0).toInt().coerceAtLeast(1)
                PkTrialAdvice(
                    compoundId = spec.id,
                    recommendedWashoutDays = washoutDays,
                    exactWashoutHours = washoutHours,
                    steadyStateRampDays = ssRampDays,
                    isTissueStored = false,
                    isNonKinetic = false,
                    rationale = "Exact Bateman total-body washout (<3% remaining): ${String.format(java.util.Locale.US, "%.1f", washoutHours)} h ($washoutDays d); 95% steady state ~${ssRampDays} d.",
                )
            }
            is KineticModel.BimodalRelease -> {
                val washoutHours = m.erLagHours + m.erDurationHours + eliminationOnlyWashoutHours(m.halfLifeHours)
                val washoutDays = ceil(washoutHours / 24.0).toInt().coerceAtLeast(1)
                val ssRampDays = ceil(((-ln(0.05) / PkSolver.LN_2) * m.halfLifeHours) / 24.0).toInt().coerceAtLeast(1)
                PkTrialAdvice(
                    compoundId = spec.id,
                    recommendedWashoutDays = washoutDays,
                    exactWashoutHours = washoutHours,
                    steadyStateRampDays = ssRampDays,
                    isTissueStored = false,
                    isNonKinetic = false,
                    rationale = "Extended release clearance (<3% remaining): ${String.format(java.util.Locale.US, "%.1f", washoutHours)} h ($washoutDays d).",
                )
            }
            is KineticModel.TissueSaturation -> PkTrialAdvice(
                compoundId = spec.id,
                recommendedWashoutDays = m.washoutDays,
                exactWashoutHours = null,
                steadyStateRampDays = m.maintenanceDaysToSaturation,
                isTissueStored = true,
                isNonKinetic = true,
                rationale = "Tissue saturation store: ~${m.maintenanceDaysToSaturation} d maintenance saturation; ${m.washoutDays} d depletion washout.",
            )
            is KineticModel.TissueStore -> PkTrialAdvice(
                compoundId = spec.id,
                recommendedWashoutDays = m.washoutDays,
                exactWashoutHours = null,
                steadyStateRampDays = m.steadyStateWeeks.first * 7,
                isTissueStored = true,
                isNonKinetic = true,
                rationale = "Tissue-stored micronutrient (${m.linkedBiomarkerKey}): ${m.steadyStateWeeks.first}–${m.steadyStateWeeks.last} wk equilibration; ${m.washoutDays} d washout.",
            )
            is KineticModel.HomeostaticIntake -> PkTrialAdvice(
                compoundId = spec.id,
                recommendedWashoutDays = defaultWashoutDays,
                exactWashoutHours = null,
                steadyStateRampDays = null,
                isTissueStored = false,
                isNonKinetic = true,
                rationale = "Homeostatically regulated intake; using $defaultWashoutDays-day washout floor.",
            )
            is KineticModel.SaturableEthanol -> PkTrialAdvice(
                compoundId = spec.id,
                recommendedWashoutDays = 1,
                exactWashoutHours = null,
                steadyStateRampDays = null,
                isTissueStored = false,
                isNonKinetic = false,
                rationale = "Saturable zero-order/Michaelis-Menten clearance (clears within hours; no multi-day half-life accumulation).",
            )
            is KineticModel.PhaseEnvelope -> {
                val maxWindowDays = ceil((m.totalMaxMin + m.afterEffectsMaxMin) / 1_440.0).toInt().coerceAtLeast(1)
                val recommended = max(defaultWashoutDays, maxWindowDays)
                PkTrialAdvice(
                    compoundId = spec.id,
                    recommendedWashoutDays = recommended,
                    exactWashoutHours = null,
                    steadyStateRampDays = null,
                    isTissueStored = false,
                    isNonKinetic = true,
                    rationale = "Duration phase window (dose.wiki CC0) — no plasma half-life; using conservative $recommended-day washout floor.",
                )
            }
        }
    }
}
