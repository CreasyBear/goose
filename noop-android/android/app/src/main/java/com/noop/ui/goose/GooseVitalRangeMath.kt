package com.noop.ui.goose

import com.noop.analytics.Baselines
import com.noop.analytics.MetricCfg
import com.noop.analytics.VitalBands
import com.noop.vitals.Spo2HonestyGuard
import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.exp

/**
 * Pure, Compose-free personal normal range helper for Health Monitor & Metric Drilldown (`2.7`).
 *
 * Computes leak-free per-day personal normal edges (`mean ± 2σ`) using strictly prior history
 * (`Baselines.foldHistory` + `VitalBands.sigmaK = 2.0`), falling back to population range with
 * explicit warm-up progress (`n / 14`) below 14 trusted nights.
 */
object GooseVitalRangeMath {

    const val WARMUP_NIGHTS: Int = Baselines.minNightsTrust

    // Canonical population fallbacks aligned strictly with HealthVitalsLogic / VitalBands
    private val ABSOLUTE_SKIN_TEMP_POP_RANGE: ClosedFloatingPointRange<Double> = 33.0..36.0

    data class VitalDayEvaluation(
        val day: LocalDate,
        val value: Double?,
        val lowerEdge: Double?,
        val upperEdge: Double?,
        val center: Double?,
        val basis: VitalBands.Basis,
        val nightsUsed: Int,
        val isOutOfRange: Boolean,
        val isWarmingUp: Boolean,
        val deviationText: String?,
    )

    data class VitalRangeSummary(
        val evaluations: List<VitalDayEvaluation>,
        val latestPersonalBand: Pair<Double, Double>?,
        val populationRange: ClosedFloatingPointRange<Double>?,
        val isWarmingUp: Boolean,
        val warmupNights: Int,
        val daysOutsideCount: Int,
    )

    fun configFor(metric: GooseMetricKey): Pair<MetricCfg?, ClosedFloatingPointRange<Double>?> = when (metric) {
        GooseMetricKey.Hrv -> Baselines.hrvLnCfg to (40.0..120.0)
        GooseMetricKey.RestingHr -> Baselines.restingHRCfg to (40.0..60.0)
        GooseMetricKey.RespRate -> Baselines.respCfg to (12.0..20.0)
        GooseMetricKey.SkinTemp -> VitalBands.skinTempDeviationCfg to (-0.6..0.6)
        GooseMetricKey.SpO2 -> null to (95.0..100.0)
        else -> null to null
    }

    /**
     * Evaluates every display day strictly against earlier history (`< day`, zero look-ahead).
     */
    fun evaluateSeries(
        metric: GooseMetricKey,
        allSortedHistory: List<Pair<LocalDate, Double>>,
        displayDays: List<LocalDate>,
    ): VitalRangeSummary {
        val (baseCfg, popRange) = configFor(metric)
        val byDay = allSortedHistory
            .filter { it.second.isFinite() }
            .associate { it.first to it.second }
        val allRows = allSortedHistory
            .filter { it.second.isFinite() }
            .sortedBy { it.first }

        val evals = ArrayList<VitalDayEvaluation>(displayDays.size)
        for (day in displayDays) {
            val value = byDay[day]
            val priorRows = allRows
                .filter { it.first.isBefore(day) }
                .map { it.first.toString() to (it.second as Double?) }
            val paddedHistory = VitalBands.calendarSeries(priorRows, endDayExclusive = day.toString())

            val effectiveCfg = if (metric == GooseMetricKey.SkinTemp && value != null && VitalBands.isAbsoluteSkinTemp(value)) {
                Baselines.metricCfg["skin_temp"]
            } else {
                baseCfg
            }
            val effectivePop = if (metric == GooseMetricKey.SkinTemp && value != null && VitalBands.isAbsoluteSkinTemp(value)) {
                ABSOLUTE_SKIN_TEMP_POP_RANGE
            } else {
                popRange
            }
            val filteredHistory = if (metric == GooseMetricKey.SkinTemp && value != null) {
                VitalBands.skinTempHistory(value, paddedHistory)
            } else {
                paddedHistory
            }

            if (effectiveCfg == null) {
                val outOfRange = value != null && effectivePop != null && !effectivePop.contains(value)
                evals.add(
                    VitalDayEvaluation(
                        day = day,
                        value = value,
                        lowerEdge = effectivePop?.start,
                        upperEdge = effectivePop?.endInclusive,
                        center = effectivePop?.let { (it.start + it.endInclusive) * 0.5 },
                        basis = VitalBands.Basis.POPULATION,
                        nightsUsed = 0,
                        isOutOfRange = outOfRange,
                        isWarmingUp = false,
                        deviationText = deviationTag(metric, value, effectivePop?.start, effectivePop?.endInclusive),
                    ),
                )
                continue
            }

            val isLog = effectiveCfg == Baselines.hrvLnCfg || effectiveCfg == Baselines.readinessHRVLnCfg
            val evalHistory = if (isLog) filteredHistory.map { it?.let(Baselines::hrvLn) } else filteredHistory
            val state = Baselines.foldHistory(evalHistory, effectiveCfg, rejectHardOutliers = !isLog)
            val trusted = state.trusted && state.nValid >= WARMUP_NIGHTS

            if (trusted) {
                val sigma = Baselines.sigma(state)
                val loEval = state.baseline - VitalBands.sigmaK * sigma
                val hiEval = state.baseline + VitalBands.sigmaK * sigma
                val lo = if (isLog) exp(loEval) else loEval
                val hi = if (isLog) exp(hiEval) else hiEval
                val center = if (isLog) exp(state.baseline) else state.baseline
                val outOfRange = if (value == null) {
                    false
                } else {
                    val evalVal = if (isLog) Baselines.hrvLn(value) else value
                    if (evalVal == null || !(effectiveCfg.minVal <= evalVal && evalVal <= effectiveCfg.maxVal)) {
                        true
                    } else {
                        evalVal < loEval || evalVal > hiEval
                    }
                }
                val deviation = when {
                    value == null -> null
                    !outOfRange -> "IN RANGE"
                    else -> deviationTag(metric, value, lo, hi)
                }
                evals.add(
                    VitalDayEvaluation(
                        day = day,
                        value = value,
                        lowerEdge = lo,
                        upperEdge = hi,
                        center = center,
                        basis = VitalBands.Basis.PERSONAL,
                        nightsUsed = state.nValid,
                        isOutOfRange = outOfRange,
                        isWarmingUp = false,
                        deviationText = deviation,
                    ),
                )
            } else {
                val outOfRange = value != null && effectivePop != null && !effectivePop.contains(value)
                evals.add(
                    VitalDayEvaluation(
                        day = day,
                        value = value,
                        lowerEdge = null,
                        upperEdge = null,
                        center = null,
                        basis = VitalBands.Basis.POPULATION,
                        nightsUsed = state.nValid,
                        isOutOfRange = outOfRange,
                        isWarmingUp = true,
                        deviationText = if (value != null) "BASELINE ${state.nValid}/$WARMUP_NIGHTS" else null,
                    ),
                )
            }
        }

        val last = evals.lastOrNull()
        val personalBand = if (last != null && last.basis == VitalBands.Basis.PERSONAL &&
            last.lowerEdge != null && last.upperEdge != null
        ) {
            last.lowerEdge to last.upperEdge
        } else null
        val warmupNights = last?.nightsUsed ?: 0
        val isWarmingUp = baseCfg != null && personalBand == null

        return VitalRangeSummary(
            evaluations = evals,
            latestPersonalBand = personalBand,
            populationRange = popRange,
            isWarmingUp = isWarmingUp,
            warmupNights = warmupNights.coerceIn(0, WARMUP_NIGHTS),
            daysOutsideCount = evals.count { it.value != null && it.isOutOfRange },
        )
    }

    private fun deviationTag(
        metric: GooseMetricKey,
        value: Double?,
        low: Double?,
        high: Double?,
    ): String? {
        if (value == null || low == null || high == null) return null
        return when {
            value > high -> "${metric.formatDelta(value - high) ?: ""} ABOVE RANGE".trim()
            value < low -> "${metric.formatDelta(value - low) ?: ""} BELOW RANGE".trim()
            else -> "IN RANGE"
        }
    }

    /**
     * Pure normalized geometry for a Health Monitor horizontal personal-range bullet track.
     * [valueFraction] is strictly `null` when no honest calibrated reading exists (including
     * uncalibrated/candidate SpO2).
     */
    data class VitalBulletGeometry(
        val bandStartFraction: Float,
        val bandEndFraction: Float,
        val centerFraction: Float,
        val valueFraction: Float?,
        val isPersonalBand: Boolean,
        val isOutOfRange: Boolean,
        val lowerEdge: Double,
        val upperEdge: Double,
        val center: Double,
        val trackMin: Double,
        val trackMax: Double,
        val nightsUsed: Int,
    )

    /**
     * Strict 6-state SpO2 honesty predicate: permits plotting calibrated strap firmware, imported
     * Health Connect (`HC`), or imported WHOOP CSV (`CSV`), while NEVER permitting an uncalibrated
     * estimate or absent/zero-valid/toggle-off night onto the Health Monitor bullet track.
     */
    fun allowSpo2Plot(
        isEstimate: Boolean,
        isNoData: Boolean,
        state: Spo2HonestyGuard.Spo2NightState,
    ): Boolean = !isEstimate && !isNoData && (
        state == Spo2HonestyGuard.Spo2NightState.VALID_CALIBRATED ||
            state == Spo2HonestyGuard.Spo2NightState.IMPORTED_HEALTH_CONNECT ||
            state == Spo2HonestyGuard.Spo2NightState.IMPORTED_CSV_ONLY
        )

    /**
     * Builds normalized `[0, 1]` horizontal bullet-track coordinates from a leak-free
     * [VitalDayEvaluation] (personal `mean ± 2σ` when trusted, else population fallback).
     */
    fun buildBulletGeometry(
        metric: GooseMetricKey,
        evaluation: VitalDayEvaluation?,
        actualValue: Double?,
        allowPlotValue: Boolean = true,
    ): VitalBulletGeometry? {
        val plotted = actualValue?.takeIf { allowPlotValue && it.isFinite() }
        val (_, defaultPop) = configFor(metric)
        val effectivePop = if (metric == GooseMetricKey.SkinTemp && actualValue != null && VitalBands.isAbsoluteSkinTemp(actualValue)) {
            ABSOLUTE_SKIN_TEMP_POP_RANGE
        } else {
            defaultPop
        }

        val isPersonal = evaluation != null &&
            evaluation.basis == VitalBands.Basis.PERSONAL &&
            evaluation.lowerEdge != null &&
            evaluation.upperEdge != null &&
            evaluation.upperEdge > evaluation.lowerEdge

        val bandLo: Double
        val bandHi: Double
        val center: Double
        if (isPersonal) {
            bandLo = evaluation!!.lowerEdge!!
            bandHi = evaluation.upperEdge!!
            center = evaluation.center?.takeIf { it.isFinite() } ?: ((bandLo + bandHi) * 0.5)
        } else {
            val pop = effectivePop ?: return null
            bandLo = pop.start
            bandHi = pop.endInclusive
            center = (bandLo + bandHi) * 0.5
        }

        val bandSpan = (bandHi - bandLo).coerceAtLeast(1e-6)
        val trackMin: Double
        val trackMax: Double
        if (metric == GooseMetricKey.SpO2) {
            // SpO2 upper bound is physically 100%; leave tiny 0.5% right headroom so a 100% halo never clips.
            val lowTarget = if (plotted != null) minOf(91.0, plotted - 1.5) else 91.0
            trackMin = lowTarget.coerceAtLeast(70.0)
            trackMax = 100.5
        } else {
            val sidePad = bandSpan * 0.45
            val rawMin = if (plotted != null) minOf(bandLo - sidePad, plotted - bandSpan * 0.14) else bandLo - sidePad
            val rawMax = if (plotted != null) maxOf(bandHi + sidePad, plotted + bandSpan * 0.14) else bandHi + sidePad
            trackMin = rawMin
            trackMax = rawMax.coerceAtLeast(rawMin + 1e-6)
        }

        val trackSpan = (trackMax - trackMin).coerceAtLeast(1e-6)
        fun norm(v: Double): Float = ((v - trackMin) / trackSpan).toFloat().coerceIn(0.03f, 0.97f)

        val bandStartFrac = norm(bandLo)
        val bandEndFrac = norm(bandHi).coerceAtLeast((bandStartFrac + 0.04f).coerceAtMost(0.97f))
        val centerFrac = norm(center).coerceIn(bandStartFrac, bandEndFrac)
        val valueFrac = plotted?.let(::norm)
        val outOfRange = plotted != null && (evaluation?.isOutOfRange ?: (plotted < bandLo || plotted > bandHi))

        return VitalBulletGeometry(
            bandStartFraction = bandStartFrac,
            bandEndFraction = bandEndFrac,
            centerFraction = centerFrac,
            valueFraction = valueFrac,
            isPersonalBand = isPersonal,
            isOutOfRange = outOfRange,
            lowerEdge = bandLo,
            upperEdge = bandHi,
            center = center,
            trackMin = trackMin,
            trackMax = trackMax,
            nightsUsed = evaluation?.nightsUsed ?: 0,
        )
    }

    /**
     * Convenience entry point for Health Monitor rows: evaluates strictly prior history (`< targetDay`)
     * via [evaluateSeries] and returns horizontal bullet-track geometry for [targetDay].
     */
    fun evaluateBulletForDay(
        metric: GooseMetricKey,
        allSortedHistory: List<Pair<LocalDate, Double>>,
        targetDay: LocalDate,
        actualValue: Double?,
        allowPlotValue: Boolean = true,
    ): VitalBulletGeometry? {
        val plotted = actualValue?.takeIf { allowPlotValue && it.isFinite() }
        val priorHistory = allSortedHistory.filter { it.first.isBefore(targetDay) && it.second.isFinite() }
        val combinedHistory = if (plotted != null) {
            priorHistory + (targetDay to plotted)
        } else {
            priorHistory
        }
        val summary = evaluateSeries(
            metric = metric,
            allSortedHistory = combinedHistory,
            displayDays = listOf(targetDay),
        )
        return buildBulletGeometry(
            metric = metric,
            evaluation = summary.evaluations.singleOrNull(),
            actualValue = actualValue,
            allowPlotValue = allowPlotValue,
        )
    }
}
