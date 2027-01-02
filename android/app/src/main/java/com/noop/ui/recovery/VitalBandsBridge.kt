package com.noop.ui.recovery

import com.noop.analytics.Baselines
import com.noop.analytics.MetricCfg
import com.noop.analytics.VitalBands
import com.noop.core.CoreUsualRange
import com.noop.prefs.TemperatureUnit
import com.noop.ui.VitalDirection
import com.noop.ui.trends.GooseMetricKey
import com.noop.vitals.Spo2HonestyGuard
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Core-backed vital range adapter replacing the deleted JVM duplicate `VitalRangeMath`.
 *
 * No range is worked out here: every usual range is the core's (`read.usualRange`). Pure DTOs, the 6-state SpO2
 * honesty predicate and `[0, 1]` bullet-track coordinate normalization remain here for Compose & contract tests.
 */
object VitalBandsBridge {

    const val WARMUP_NIGHTS: Int = Baselines.minNightsTrust

    private val ABSOLUTE_SKIN_TEMP_POP_RANGE: ClosedFloatingPointRange<Double> = 33.0..36.0

    open class VitalDayEvaluation(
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
    ) {
        /** The same directional decision drives the count and the individual row. */
        val direction: VitalDirection = when {
            value == null || !value.isFinite() || lowerEdge == null || upperEdge == null ||
                !lowerEdge.isFinite() || !upperEdge.isFinite() || lowerEdge > upperEdge -> VitalDirection.NO_DATA
            isOutOfRange -> VitalDirection.ADVERSE
            value < lowerEdge || value > upperEdge -> VitalDirection.FAVORABLE
            else -> VitalDirection.IN_RANGE
        }
    }

    open class VitalRangeSummary(
        open val evaluations: List<VitalDayEvaluation>,
        val latestPersonalBand: Pair<Double, Double>?,
        val populationRange: ClosedFloatingPointRange<Double>?,
        val isWarmingUp: Boolean,
        val warmupNights: Int,
        val daysOutsideCount: Int,
    )

    open class VitalBulletBounds(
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

    fun configFor(metric: GooseMetricKey): Pair<MetricCfg?, ClosedFloatingPointRange<Double>?> = when (metric) {
        GooseMetricKey.Hrv -> Baselines.hrvLnCfg to (40.0..120.0)
        GooseMetricKey.RestingHr -> Baselines.restingHRCfg to (40.0..60.0)
        GooseMetricKey.RespRate -> Baselines.respCfg to (12.0..20.0)
        GooseMetricKey.SkinTemp -> VitalBands.skinTempDeviationCfg to (-0.6..0.6)
        GooseMetricKey.SpO2 -> null to (95.0..100.0)
        else -> null to null
    }

    /**
     * Strict 6-state SpO2 honesty predicate: permits plotting calibrated strap firmware, imported
     * Health Connect (`HC`), or imported archive (`CSV`), while NEVER permitting an uncalibrated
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

    private fun deviationTag(
        metric: GooseMetricKey,
        value: Double?,
        low: Double?,
        high: Double?,
        temp: TemperatureUnit,
    ): String? {
        if (value == null || low == null || high == null) return null
        return when {
            value > high -> "${metric.formatDelta(value - high, temp = temp) ?: ""} above range".trim()
            value < low -> "${metric.formatDelta(value - low, temp = temp) ?: ""} below range".trim()
            else -> "In range"
        }
    }

    /** The core's key for a metric that has a usual range, else null. */
    private fun usualRangeKey(metric: GooseMetricKey): String? = when (metric) {
        GooseMetricKey.Hrv -> "hrv"
        GooseMetricKey.RestingHr -> "restingHr"
        GooseMetricKey.RespRate -> "respRate"
        GooseMetricKey.SkinTemp -> "skinTemp"
        GooseMetricKey.SpO2 -> "spo2"
        else -> null
    }

    /** The core's range for [value] on [day]; null when it has none to give or could not be read. */
    private fun usualRangeOf(metric: GooseMetricKey, day: LocalDate, value: Double?): CoreUsualRange.Range? {
        val key = usualRangeKey(metric) ?: return null
        // The core's skin-temperature range is of the change from usual; it says nothing about degrees on the skin.
        if (metric == GooseMetricKey.SkinTemp && value != null && VitalBands.isAbsoluteSkinTemp(value)) return null
        return runCatching { CoreUsualRange.forDay(day.toString()) }.getOrNull()?.byKey?.get(key)
    }

    /** One day against the core's usual range. Without a range nothing is flagged. */
    fun evaluate(
        metric: GooseMetricKey,
        day: LocalDate,
        value: Double?,
        range: CoreUsualRange.Range?,
        temp: TemperatureUnit = TemperatureUnit.CELSIUS,
    ): VitalDayEvaluation {
        val (low, high) = when (range) {
            is CoreUsualRange.Range.Own -> range.low to range.high
            is CoreUsualRange.Range.General -> range.low to range.high
            is CoreUsualRange.Range.TooFew, null -> null to null
        }
        val outOfRange = value != null && low != null && high != null && when (metric) {
            GooseMetricKey.Hrv, GooseMetricKey.SpO2 -> value < low
            GooseMetricKey.RestingHr, GooseMetricKey.RespRate -> value > high
            else -> value < low || value > high
        }
        val tooFew = range as? CoreUsualRange.Range.TooFew
        return VitalDayEvaluation(
            day = day,
            value = value,
            lowerEdge = low,
            upperEdge = high,
            center = if (low != null && high != null) (low + high) * 0.5 else null,
            basis = if (range is CoreUsualRange.Range.Own) VitalBands.Basis.PERSONAL else VitalBands.Basis.POPULATION,
            nightsUsed = (range as? CoreUsualRange.Range.Own)?.nights ?: tooFew?.nights ?: 0,
            isOutOfRange = outOfRange,
            isWarmingUp = tooFew != null,
            deviationText = when {
                value == null -> null
                tooFew != null -> "Calibrating (${tooFew.nights}/${tooFew.needed} nights)"
                low == null -> null
                !outOfRange -> "In range"
                else -> deviationTag(metric, value, low, high, temp)
            },
        )
    }

    /** Each of [displayDays] against the core's usual range of that day. */
    suspend fun evaluateSeriesViaCore(
        metric: GooseMetricKey,
        allSortedHistory: List<Pair<LocalDate, Double>>,
        displayDays: List<LocalDate>,
        temp: TemperatureUnit,
    ): VitalRangeSummary = withContext(Dispatchers.IO) {
        val (_, defaultPop) = configFor(metric)
        val byDay = allSortedHistory.filter { it.second.isFinite() }.associate { it.first to it.second }
        val evals = displayDays.map { day ->
            val value = byDay[day]
            // A day without a reading has nothing to place, so it is not asked about.
            evaluate(metric, day, value, value?.let { usualRangeOf(metric, day, it) }, temp)
        }
        val last = evals.lastOrNull { it.value != null }
        val lastLow = last?.lowerEdge
        val lastHigh = last?.upperEdge
        val personalBand = if (last?.basis == VitalBands.Basis.PERSONAL && lastLow != null && lastHigh != null) {
            lastLow to lastHigh
        } else null
        VitalRangeSummary(
            evaluations = evals,
            latestPersonalBand = personalBand,
            populationRange = defaultPop.takeIf { metric == GooseMetricKey.SpO2 },
            isWarmingUp = last?.isWarmingUp == true,
            warmupNights = (last?.nightsUsed ?: 0).coerceIn(0, WARMUP_NIGHTS),
            daysOutsideCount = evals.count { it.value != null && it.isOutOfRange },
        )
    }

    /**
     * Pure `[0, 1]` horizontal bullet-track geometry from a [VitalDayEvaluation] (personal band when
     * calibrated, else population fallback). Zero baseline-folding math.
     */
    fun buildBulletBounds(
        metric: GooseMetricKey,
        evaluation: VitalDayEvaluation?,
        actualValue: Double?,
        allowPlotValue: Boolean = true,
    ): VitalBulletBounds? {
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

        return VitalBulletBounds(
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

    /** The bullet track of each Health Monitor row, against the core's usual range; none where it has none. */
    suspend fun evaluateBulletsViaCore(
        requests: List<Triple<GooseMetricKey, List<Pair<LocalDate, Double>>, Pair<LocalDate, Pair<Double?, Boolean>>>>,
    ): List<VitalBulletBounds?> = withContext(Dispatchers.IO) {
        requests.map { (metric, _, dayPayload) ->
            val (day, valueAndAllow) = dayPayload
            val (value, allowPlot) = valueAndAllow
            val range = usualRangeOf(metric, day, value)
            if (range !is CoreUsualRange.Range.Own && range !is CoreUsualRange.Range.General) return@map null
            buildBulletBounds(metric, evaluate(metric, day, value, range), value, allowPlot)
        }
    }
}
