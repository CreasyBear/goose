package com.noop.biohack.pk

import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.roundToLong

/**
 * Future schedule forecast projector (`"Projected if adherent"`), multi-compound 24h exact-vs-normalized
 * chart builder, and 30d/90d WHOOP MG biometric overlay aggregator.
 *
 * Honesty contract:
 * - Only confirmed logged doses ever drive historical curves (`epochSec <= asOfEpochSec`).
 * - Planned schedule doses appear exclusively in explicitly tagged future forecast tails (`isProjected = true`).
 * - Multi-compound 24h overlays never sum across compounds or unit families; 2+ active compounds
 *   automatically switch to non-stacked normalized `% of Peak` (`0..100%`).
 */
object PkForecast {

    const val DEFAULT_FORECAST_HORIZON_DAYS: Int = 14
    const val PROJECTED_ADHERENT_LABEL: String = "Projected if adherent"

    /**
     * Generates planned future dose inputs from [schedule] strictly within
     * `(asOfEpochSec, asOfEpochSec + horizonDays * 86_400L]`.
     * Walks each [TitrationStep] by its `durationDays`, then continues the final step as ongoing
     * maintenance cadence while `schedule.active == true`.
     */
    fun generatePlannedDoses(
        schedule: DoseSchedule,
        asOfEpochSec: Long,
        horizonDays: Int = DEFAULT_FORECAST_HORIZON_DAYS,
    ): List<PkDoseInput> {
        require(horizonDays > 0) { "horizonDays must be > 0" }
        if (!schedule.active || schedule.steps.isEmpty()) return emptyList()

        val horizonEnd = asOfEpochSec + horizonDays.toLong() * 86_400L
        if (schedule.startEpochSec > horizonEnd) return emptyList()

        val orderedSteps = schedule.steps.sortedBy { it.stepIndex }
        val planned = mutableListOf<PkDoseInput>()
        var cursor = schedule.startEpochSec
        var seq = 0

        for (idx in orderedSteps.indices) {
            val step = orderedSteps[idx]
            val intervalSec = (step.intervalHours * 3600.0).roundToLong().coerceAtLeast(60L)
            val isFinalStep = idx == orderedSteps.lastIndex
            val stepEnd = if (isFinalStep) {
                horizonEnd
            } else {
                minOf(horizonEnd, cursor + step.durationDays.toLong() * 86_400L - 1L)
            }

            while (cursor <= stepEnd) {
                if (cursor > asOfEpochSec) {
                    seq += 1
                    planned.add(
                        PkDoseInput(
                            id = "projected_${schedule.id}_$seq",
                            compoundId = schedule.compoundId,
                            quantity = step.doseQuantity,
                            takenAtEpochSec = cursor,
                            route = schedule.route,
                            formulation = schedule.formulation,
                            fedState = FedState.FASTED,
                            doseUnknown = false,
                            scheduleId = schedule.id,
                        ),
                    )
                }
                cursor += intervalSec
            }
            if (cursor > horizonEnd) break
        }

        return planned
    }

    /**
     * Projects an optional dashed future tail over `[asOfEpochSec, asOfEpochSec + horizonDays * 86_400L]`
     * combining confirmed historical doses (`takenAtEpochSec <= asOfEpochSec`) with planned future doses
     * from [schedule]. Returns `null` for non-kinetic or saturable compounds.
     */
    fun projectAdherentTail(
        compound: PkCompoundSpec,
        confirmedDoses: List<PkDoseInput>,
        schedule: DoseSchedule,
        asOfEpochSec: Long,
        horizonDays: Int = DEFAULT_FORECAST_HORIZON_DAYS,
        stepSec: Long = 3_600L,
        mealEpochsSec: List<Long> = emptyList(),
    ): PkForecastTail? {
        require(stepSec > 0L) { "stepSec must be > 0" }
        for (dose in confirmedDoses) {
            if (!dose.doseUnknown) {
                require(dose.quantity.family == compound.unitFamily) {
                    "Unit family mismatch for ${compound.id}: expected ${compound.unitFamily}, got ${dose.quantity.family} (${dose.quantity.unit.symbol})"
                }
            }
        }
        for (step in schedule.steps) {
            require(step.doseQuantity.family == compound.unitFamily) {
                "Unit family mismatch in schedule ${schedule.id} step ${step.stepIndex} for ${compound.id}: expected ${compound.unitFamily}, got ${step.doseQuantity.family} (${step.doseQuantity.unit.symbol})"
            }
        }
        if (compound.model !is KineticModel.Bateman1Comp && compound.model !is KineticModel.BimodalRelease) {
            return null
        }

        val confirmedHistory = confirmedDoses.filter { it.takenAtEpochSec <= asOfEpochSec }
        val plannedFuture = generatePlannedDoses(schedule, asOfEpochSec, horizonDays)
        val combined = confirmedHistory + plannedFuture
        val resolved = combined.mapNotNull { PkSolver.resolveDoseKinetics(compound, it, mealEpochsSec) }

        val endEpochSec = asOfEpochSec + horizonDays.toLong() * 86_400L
        val points = mutableListOf<PkSamplePoint>()
        var t = asOfEpochSec
        while (t <= endEpochSec) {
            val (central, total) = PkSolver.evaluateSuperpositionAt(resolved, t)
            points.add(PkSamplePoint(t, central, total, isProjected = true))
            t += stepSec
        }
        if (points.lastOrNull()?.epochSec != endEpochSec) {
            val (central, total) = PkSolver.evaluateSuperpositionAt(resolved, endEpochSec)
            points.add(PkSamplePoint(endEpochSec, central, total, isProjected = true))
        }

        return PkForecastTail(
            compoundId = compound.id,
            displayUnit = compound.defaultDose.unit,
            startEpochSec = asOfEpochSec,
            endEpochSec = endEpochSec,
            points = points,
            plannedDoseEpochsSec = plannedFuture.map { it.takenAtEpochSec },
            label = PROJECTED_ADHERENT_LABEL,
        )
    }

    /**
     * Builds 24h multi-compound chart series adhering to Owner Design Choice #4:
     * - 1 active kinetic compound -> [MultiCompoundYAxisMode.EXACT_SINGLE_COMPOUND] in exact compound units
     *   (or Michaelis-Menten `g/dL` for ethanol).
     * - 2+ active kinetic compounds -> [MultiCompoundYAxisMode.NORMALIZED_PCT_OF_PEAK] (`0.0..100.0` %
     *   of each compound's own peak, non-stacked hairlines — never summing across compounds or unit families).
     */
    fun buildMultiCompoundSeries(
        evaluated: List<Pair<PkCompoundSpec, PkCurveResult>>,
    ): PkMultiCompoundChartData {
        data class RawSeries(
            val spec: PkCompoundSpec,
            val displayUnit: DoseUnit?,
            val peak: Double,
            val points: List<Pair<Long, Double>>,
        )

        val activeRaw = mutableListOf<RawSeries>()
        for ((spec, result) in evaluated) {
            when (result) {
                is PkCurveResult.SystemicMassCurve -> {
                    val unitFactor = result.displayUnit.toCanonicalFactor
                    val pts = result.points.map { it.epochSec to (it.centralCanonical / unitFactor) }
                    val peakInDisplay = result.peakCanonical / unitFactor
                    if (peakInDisplay > 0.0 && pts.isNotEmpty()) {
                        activeRaw.add(RawSeries(spec, result.displayUnit, peakInDisplay, pts))
                    }
                }
                is PkCurveResult.EthanolBacCurve -> {
                    // Render smooth Michaelis-Menten curve per Owner Design Choice #2.
                    val pts = result.points.map { it.epochSec to it.michaelisMentenGdL }
                    val peak = result.peakMichaelisMentenBacGdL
                    if (peak > 0.0 && pts.isNotEmpty()) {
                        activeRaw.add(RawSeries(spec, null, peak, pts))
                    }
                }
                is PkCurveResult.PhaseEnvelopeCurve -> {
                    val pts = result.points.map { it.epochSec to (it.centralCanonical * 100.0).coerceIn(0.0, 100.0) }
                    val peak = (result.peakIntensity * 100.0).coerceIn(0.0, 100.0)
                    if (peak > 0.0 && pts.isNotEmpty()) {
                        activeRaw.add(RawSeries(spec, null, peak, pts))
                    }
                }
                is PkCurveResult.SaturationTimeline,
                is PkCurveResult.NonKinetic,
                -> Unit // Refused from acute mass/BAC overlay.
            }
        }

        if (activeRaw.size <= 1) {
            return PkMultiCompoundChartData(
                yAxisMode = MultiCompoundYAxisMode.EXACT_SINGLE_COMPOUND,
                series = activeRaw.map { raw ->
                    PkNormalizedSeries(
                        compoundId = raw.spec.id,
                        compoundName = raw.spec.name,
                        displayUnit = raw.displayUnit,
                        peakValue = raw.peak,
                        points = raw.points,
                    )
                },
            )
        }

        return PkMultiCompoundChartData(
            yAxisMode = MultiCompoundYAxisMode.NORMALIZED_PCT_OF_PEAK,
            series = activeRaw.map { raw ->
                val normPts = raw.points.map { (ts, v) -> ts to ((v / raw.peak) * 100.0).coerceIn(0.0, 100.0) }
                PkNormalizedSeries(
                    compoundId = raw.spec.id,
                    compoundName = raw.spec.name,
                    displayUnit = raw.displayUnit,
                    peakValue = raw.peak,
                    points = normPts,
                )
            },
        )
    }

    /**
     * Aligns daily systemic PK load (peak / mean / trough) against daily WHOOP MG nocturnal RHR and HRV
     * across `[windowStartDayIso, windowEndDayIso]` (inclusive) and quantifies pre-start baseline vs.
     * recent 14-day delta across titration steps.
     *
     * Callers MUST supply [confirmedDoses] fetched with [PkSteadyState.recommendedLookbackSec] prior
     * to `windowStartDayIso` so left-edge steady-state tails are mathematically exact.
     */
    fun evaluateBiometricOverlay(
        compound: PkCompoundSpec,
        confirmedDoses: List<PkDoseInput>,
        dailyRhrBpm: Map<String, Double>,
        dailyHrvMs: Map<String, Double>,
        windowStartDayIso: String,
        windowEndDayIso: String,
        mealEpochsSec: List<Long> = emptyList(),
        titrationMarkersByDay: Map<String, String> = emptyMap(),
    ): PkBiometricOverlaySummary {
        for (dose in confirmedDoses) {
            if (!dose.doseUnknown) {
                require(dose.quantity.family == compound.unitFamily) {
                    "Unit family mismatch for ${compound.id}: expected ${compound.unitFamily}, got ${dose.quantity.family} (${dose.quantity.unit.symbol})"
                }
            }
        }
        val startDay = LocalDate.parse(windowStartDayIso)
        val endDay = LocalDate.parse(windowEndDayIso)
        if (endDay.isBefore(startDay)) {
            return PkBiometricOverlaySummary(
                compoundId = compound.id,
                days = emptyList(),
                preStartBaselineRhrBpm = null,
                recent14dMeanRhrBpm = null,
                deltaRhrBpm = null,
                preStartBaselineHrvMs = null,
                recent14dMeanHrvMs = null,
                deltaHrvMs = null,
            )
        }

        val resolved = confirmedDoses.mapNotNull { PkSolver.resolveDoseKinetics(compound, it, mealEpochsSec) }
        val firstDoseDay = confirmedDoses
            .filter { !it.doseUnknown && it.quantity.toCanonical() > 0.0 }
            .minOfOrNull { java.time.Instant.ofEpochSecond(it.takenAtEpochSec).atZone(ZoneOffset.UTC).toLocalDate() }

        // Detect automatic dose step-up markers from confirmed dose history if caller didn't override.
        val autoStepMarkers = mutableMapOf<String, String>()
        var lastDoseCanonical: Double? = null
        for (d in confirmedDoses.filter { !it.doseUnknown && it.quantity.toCanonical() > 0.0 }.sortedBy { it.takenAtEpochSec }) {
            val c = d.quantity.toCanonical()
            if (lastDoseCanonical != null && kotlin.math.abs(c - lastDoseCanonical) > 1e-6) {
                val dayIso = java.time.Instant.ofEpochSecond(d.takenAtEpochSec).atZone(ZoneOffset.UTC).toLocalDate().toString()
                val prevFormatted = DoseQuantity(
                    amount = lastDoseCanonical / d.quantity.unit.toCanonicalFactor,
                    unit = d.quantity.unit,
                ).formatCompact()
                autoStepMarkers[dayIso] = "$prevFormatted → ${d.quantity.formatCompact()}"
            }
            lastDoseCanonical = c
        }

        val dayPoints = mutableListOf<PkBiometricDayPoint>()
        var day = startDay
        while (!day.isAfter(endDay)) {
            val dayStartSec = day.atStartOfDay(ZoneOffset.UTC).toEpochSecond()
            // Sample every 4 hours across the day (7 points: 00, 04, 08, 12, 16, 20, 24h)
            // using trapezoidal weights (0.5 on midnight endpoints, 1.0 interior) over 6 intervals.
            var weightedSumCentral = 0.0
            var peakCentral = 0.0
            var troughCentral = Double.POSITIVE_INFINITY
            val intervals = 6
            for (k in 0..intervals) {
                val ts = dayStartSec + k * 4L * 3_600L
                val c = PkSolver.evaluateSuperpositionAt(resolved, ts).first
                val weight = if (k == 0 || k == intervals) 0.5 else 1.0
                weightedSumCentral += weight * c
                if (c > peakCentral) peakCentral = c
                if (c < troughCentral) troughCentral = c
            }
            if (!troughCentral.isFinite()) troughCentral = 0.0
            val iso = day.toString()
            dayPoints.add(
                PkBiometricDayPoint(
                    dayIso = iso,
                    pkMeanCanonical = weightedSumCentral / intervals,
                    pkPeakCanonical = peakCentral,
                    pkTroughCanonical = troughCentral,
                    restingHrBpm = dailyRhrBpm[iso],
                    hrvMs = dailyHrvMs[iso],
                    titrationStepLabel = titrationMarkersByDay[iso] ?: autoStepMarkers[iso],
                ),
            )
            day = day.plusDays(1)
        }

        val preStartDays = if (firstDoseDay != null) {
            dayPoints.filter { LocalDate.parse(it.dayIso).isBefore(firstDoseDay) }
        } else {
            emptyList()
        }
        val recent14Days = dayPoints.takeLast(14)

        val preRhr = preStartDays.mapNotNull { it.restingHrBpm }.takeIf { it.isNotEmpty() }?.average()
        val recRhr = recent14Days.mapNotNull { it.restingHrBpm }.takeIf { it.isNotEmpty() }?.average()
        val deltaRhr = if (preRhr != null && recRhr != null) recRhr - preRhr else null

        val preHrv = preStartDays.mapNotNull { it.hrvMs }.takeIf { it.isNotEmpty() }?.average()
        val recHrv = recent14Days.mapNotNull { it.hrvMs }.takeIf { it.isNotEmpty() }?.average()
        val deltaHrv = if (preHrv != null && recHrv != null) recHrv - preHrv else null

        return PkBiometricOverlaySummary(
            compoundId = compound.id,
            days = dayPoints,
            preStartBaselineRhrBpm = preRhr,
            recent14dMeanRhrBpm = recRhr,
            deltaRhrBpm = deltaRhr,
            preStartBaselineHrvMs = preHrv,
            recent14dMeanHrvMs = recHrv,
            deltaHrvMs = deltaHrv,
        )
    }
}
