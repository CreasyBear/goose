package com.noop.ui.recovery

import com.noop.analytics.BaselineState
import com.noop.analytics.BaselineStatus
import com.noop.analytics.Baselines
import com.noop.analytics.MetricCfg
import com.noop.analytics.VitalBands
import com.noop.prefs.TemperatureUnit
import com.noop.ui.trends.GooseMetricKey
import java.time.LocalDate

/**
 * Pure JVM test oracle delegating to [com.noop.analytics.VitalBands] / [Baselines] so unit tests
 * that run without native `CoreRuntime` can still verify leak-free `< day` personal banding and
 * [VitalBandsBridge.buildBulletBounds] geometry. Production code routes strictly through
 * `CoreGoose.vitalBands` via [VitalBandsBridge] with zero duplicate math in `src/main`.
 */
internal object TestVitalBandsOracle {

    private val ABSOLUTE_SKIN_TEMP_POP_RANGE: ClosedFloatingPointRange<Double> = 33.0..36.0

    private fun emptyState(cfg: MetricCfg): BaselineState = BaselineState(
        baseline = VitalBands.midpoint(cfg.minVal, cfg.maxVal),
        spread = cfg.floorSpread,
        nValid = 0,
        nightsSinceUpdate = 0,
        status = BaselineStatus.CALIBRATING,
    )

    private fun deviationTag(metric: GooseMetricKey, value: Double?, lo: Double?, hi: Double?, temp: TemperatureUnit): String? {
        if (value == null || lo == null || hi == null) return null
        return when {
            value > hi -> "${metric.formatDelta(value - hi, temp = temp) ?: ""} above range".trim()
            value < lo -> "${metric.formatDelta(value - lo, temp = temp) ?: ""} below range".trim()
            else -> "In range"
        }
    }

    private fun evalDay(
        metric: GooseMetricKey,
        day: LocalDate,
        value: Double?,
        cfg: MetricCfg?,
        pop: ClosedFloatingPointRange<Double>?,
        state: BaselineState?,
        temp: TemperatureUnit,
    ): VitalBandsBridge.VitalDayEvaluation {
        if (cfg == null || state == null) {
            val out = value != null && pop != null && !pop.contains(value)
            return VitalBandsBridge.VitalDayEvaluation(
                day, value, pop?.start, pop?.endInclusive, pop?.let { VitalBands.midpoint(it.start, it.endInclusive) },
                VitalBands.Basis.POPULATION, 0, out, false, deviationTag(metric, value, pop?.start, pop?.endInclusive, temp),
            )
        }
        val isLog = cfg == Baselines.hrvLnCfg || cfg == Baselines.readinessHRVLnCfg
        val trusted = state.trusted && state.nValid >= VitalBandsBridge.WARMUP_NIGHTS
        return if (trusted) {
            val band = VitalBands.personalDisplayBand(state.baseline, Baselines.sigma(state), logDomain = isLog)
            val out = if (value == null) false else {
                val ev = if (isLog) Baselines.hrvLn(value) else value
                ev == null || !(cfg.minVal <= ev && ev <= cfg.maxVal) || ev < band.evalLow || ev > band.evalHigh
            }
            val dev = when {
                value == null -> null
                !out -> "In range"
                else -> deviationTag(metric, value, band.low, band.high, temp)
            }
            VitalBandsBridge.VitalDayEvaluation(day, value, band.low, band.high, band.center, VitalBands.Basis.PERSONAL, state.nValid, out, false, dev)
        } else {
            val out = value != null && pop != null && !pop.contains(value)
            VitalBandsBridge.VitalDayEvaluation(
                day, value, null, null, null, VitalBands.Basis.POPULATION, state.nValid, out, true,
                if (value != null) "Calibrating (${state.nValid}/${VitalBandsBridge.WARMUP_NIGHTS} nights)" else null,
            )
        }
    }

    fun evaluateSeries(
        metric: GooseMetricKey,
        allSortedHistory: List<Pair<LocalDate, Double>>,
        displayDays: List<LocalDate>,
        temp: TemperatureUnit,
    ): VitalBandsBridge.VitalRangeSummary {
        val (baseCfg, popRange) = VitalBandsBridge.configFor(metric)
        val allRows = allSortedHistory.filter { it.second.isFinite() }.sortedBy { it.first }
        val byDay = allRows.associate { it.first to it.second }
        val firstRowDay = allRows.firstOrNull()?.first
        val sortedDays = displayDays.distinct().sorted()
        val evalByDay = HashMap<LocalDate, VitalBandsBridge.VitalDayEvaluation>(sortedDays.size)
        if (baseCfg == null) {
            for (day in sortedDays) evalByDay[day] = evalDay(metric, day, byDay[day], null, popRange, null, temp)
        } else if (metric == GooseMetricKey.SkinTemp) {
            val absCfg = Baselines.metricCfg["skin_temp"]
            var raw: BaselineState? = null; var dev: BaselineState? = null; var abs: BaselineState? = null
            var cursor = firstRowDay
            for (day in sortedDays) {
                val lastPrior = day.minusDays(1)
                val startDay = cursor
                if (startDay != null && !startDay.isAfter(lastPrior)) {
                    var d: LocalDate = startDay
                    while (!d.isAfter(lastPrior)) {
                        val v = byDay[d]
                        raw = Baselines.update(raw, v, baseCfg, rejectHardOutliers = true)
                        dev = Baselines.update(dev, v?.takeIf { !VitalBands.isAbsoluteSkinTemp(it) }, baseCfg, rejectHardOutliers = true)
                        if (absCfg != null) abs = Baselines.update(abs, v?.takeIf { VitalBands.isAbsoluteSkinTemp(it) }, absCfg, rejectHardOutliers = true)
                        d = d.plusDays(1)
                    }
                    cursor = d
                }
                val v = byDay[day]; val isAbs = v != null && VitalBands.isAbsoluteSkinTemp(v)
                val cfg = if (isAbs) absCfg else baseCfg
                val pop = if (isAbs) ABSOLUTE_SKIN_TEMP_POP_RANGE else popRange
                val st = when {
                    cfg == null -> null
                    firstRowDay == null || !firstRowDay.isBefore(day) -> emptyState(cfg)
                    v == null -> raw ?: emptyState(cfg)
                    isAbs -> abs ?: emptyState(cfg)
                    else -> dev ?: emptyState(cfg)
                }
                evalByDay[day] = evalDay(metric, day, v, cfg, pop, st, temp)
            }
        } else {
            val isLog = baseCfg == Baselines.hrvLnCfg || baseCfg == Baselines.readinessHRVLnCfg
            var st: BaselineState? = null; var cursor = firstRowDay
            for (day in sortedDays) {
                val lastPrior = day.minusDays(1)
                val startDay = cursor
                if (startDay != null && !startDay.isAfter(lastPrior)) {
                    var d: LocalDate = startDay
                    while (!d.isAfter(lastPrior)) {
                        val raw = byDay[d]
                        st = Baselines.update(st, if (isLog) raw?.let(Baselines::hrvLn) else raw, baseCfg, rejectHardOutliers = !isLog)
                        d = d.plusDays(1)
                    }
                    cursor = d
                }
                val eff = if (firstRowDay == null || !firstRowDay.isBefore(day)) emptyState(baseCfg) else (st ?: emptyState(baseCfg))
                evalByDay[day] = evalDay(metric, day, byDay[day], baseCfg, popRange, eff, temp)
            }
        }
        val evals = displayDays.map { evalByDay.getValue(it) }
        val last = evals.lastOrNull()
        val lastLo = last?.lowerEdge
        val lastHi = last?.upperEdge
        val personal = if (last != null && last.basis == VitalBands.Basis.PERSONAL && lastLo != null && lastHi != null) {
            lastLo to lastHi
        } else null
        return VitalBandsBridge.VitalRangeSummary(
            evals, personal, popRange, baseCfg != null && personal == null,
            (last?.nightsUsed ?: 0).coerceIn(0, VitalBandsBridge.WARMUP_NIGHTS),
            evals.count { it.value != null && it.isOutOfRange },
        )
    }

    fun evaluateBulletForDay(
        metric: GooseMetricKey,
        allSortedHistory: List<Pair<LocalDate, Double>>,
        targetDay: LocalDate,
        actualValue: Double?,
        allowPlotValue: Boolean = true,
    ): VitalBandsBridge.VitalBulletBounds? {
        val plotted = actualValue?.takeIf { allowPlotValue && it.isFinite() }
        val prior = allSortedHistory.filter { it.first.isBefore(targetDay) && it.second.isFinite() }
        val combined = if (plotted != null) prior + (targetDay to plotted) else prior
        val summary = evaluateSeries(metric, combined, listOf(targetDay), TemperatureUnit.CELSIUS)
        return VitalBandsBridge.buildBulletBounds(metric, summary.evaluations.singleOrNull(), actualValue, allowPlotValue)
    }
}
