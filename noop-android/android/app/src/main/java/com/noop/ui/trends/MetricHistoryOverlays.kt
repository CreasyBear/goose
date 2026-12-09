package com.noop.ui.trends

import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.GooseLogic
import com.noop.ui.goose.PointQuality
import com.noop.ui.goose.PositionedXTick
import com.noop.ui.goose.ScrubReadout
import com.noop.ui.goose.YAxisDomain
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.exp

internal data class LoadedGhostOverlay(
    val metric: GooseMetricKey,
    val range: GooseChartRange,
    val anchorDate: LocalDate,
    val revision: Long,
    val rawHistory: List<Pair<LocalDate, Double>>,
)

internal fun toggleGhostTraceMetric(
    primary: GooseMetricKey,
    currentGhost: GooseMetricKey?,
    tapped: GooseMetricKey,
): GooseMetricKey? = when {
    tapped == primary -> null
    currentGhost == tapped -> null
    else -> tapped
}

internal fun attachGhostOverlayToSeries(
    base: GooseChartSeries,
    ghostMetric: GooseMetricKey,
    ghostRawHistory: List<Pair<LocalDate, Double>>,
): GooseChartSeries {
    val finite = ghostRawHistory.filter { it.second.isFinite() }.sortedBy { it.first }
    if (finite.isEmpty() || base.points.isEmpty()) return base
    val byDay = finite.associate { it.first to it.second }
    val secValues = ArrayList<Double?>(base.points.size)
    var hasAny = false
    for (pt in base.points) {
        val startD = pt.day ?: pt.endDay
        val endD = pt.endDay ?: pt.day
        val gv = when {
            startD == null || endD == null -> null
            startD == endD -> byDay[startD]
            else -> {
                var sum = 0.0
                var count = 0
                for ((d, v) in finite) {
                    if (!d.isBefore(startD) && !d.isAfter(endD)) {
                        sum += v
                        count++
                    }
                }
                if (count > 0) sum / count.toDouble() else null
            }
        }
        if (gv != null && gv.isFinite()) hasAny = true
        secValues.add(gv?.takeIf { it.isFinite() })
    }
    if (!hasAny) return base
    val secPts = base.points.mapIndexed { idx, pt ->
        val gv = secValues[idx]
        pt.copy(
            value = gv,
            min = gv,
            max = gv,
            quality = if (gv != null) PointQuality.SCORED else PointQuality.GAP,
        )
    }
    val mergedPts = base.points.mapIndexed { idx, pt ->
        pt.copy(secondaryValue = secValues[idx])
    }
    val label = ghostMetric.shortLabel.uppercase(Locale.US)
    val baseLegend = base.restLegendText?.takeIf { it.isNotBlank() }
    val legend = if (baseLegend != null) "VS $label · $baseLegend" else "VS $label"
    return base.copy(
        datasetKey = base.datasetKey.copy(windowKey = "${base.datasetKey.windowKey}:ghost:${ghostMetric.wireKey}"),
        points = mergedPts,
        secondaryPoints = secPts,
        secondaryLabel = label,
        secondaryUnit = ghostMetric.unit,
        restLegendText = legend,
    )
}

internal fun attachShadowOverlayToSeries(
    base: GooseChartSeries,
    metric: GooseMetricKey,
    shadow: GooseMetricSeriesLoader.ShadowDiagnostics,
): GooseChartSeries {
    val shadowMap: Map<LocalDate, Double> = when (metric) {
        GooseMetricKey.Hrv -> {
            if (shadow.hrvLtRmssd.isNotEmpty()) {
                shadow.hrvLtRmssd.toMap()
            } else {
                shadow.lnRmssd7v60ByDay.mapValues { exp(it.value.m7) }
            }
        }
        GooseMetricKey.RestingHr -> shadow.rhrLow5.toMap()
        else -> emptyMap()
    }
    if (shadowMap.isEmpty()) return base
    val secPts = base.points.map { pt ->
        val sv = pt.endDay?.let { shadowMap[it] }
        pt.copy(value = sv, min = sv, max = sv, quality = if (sv != null) PointQuality.SCORED else PointQuality.GAP)
    }
    val mergedPts = base.points.mapIndexed { idx, pt ->
        pt.copy(secondaryValue = secPts[idx].value)
    }
    val label = if (metric == GooseMetricKey.Hrv) "LONG-TERM" else "LOWEST 5 MIN"
    return base.copy(
        datasetKey = base.datasetKey.copy(windowKey = "${base.datasetKey.windowKey}:shadow"),
        points = mergedPts,
        secondaryPoints = secPts,
        secondaryLabel = label,
        secondaryUnit = metric.unit,
        restLegendText = "$label · ${base.restLegendText.orEmpty()}".trimEnd(' ', '·'),
    )
}

internal val SLEEP_STAGE_METRICS: Set<GooseMetricKey> = setOf(
    GooseMetricKey.SleepMinutes,
    GooseMetricKey.DeepMinutes,
    GooseMetricKey.RemMinutes,
    GooseMetricKey.LightMinutes,
)

private val stackDates = GooseDateFormats(is24Hour = true)

internal fun stackedStagesMaxMinutes(
    stacks: List<GooseMetricSeriesLoader.SleepStageDayStack>,
): Double {
    val peak = stacks.maxOfOrNull { it.deepMin + it.remMin + it.lightMin } ?: 480.0
    return maxOf(480.0, peak * 1.08)
}

internal data class StackedStageCalendarSlot(
    val day: LocalDate,
    val stack: GooseMetricSeriesLoader.SleepStageDayStack?,
    val startFraction: Double,
    val endFraction: Double,
    val centerFraction: Double,
)

internal fun buildStackedStageCalendarAxis(
    stacks: List<GooseMetricSeriesLoader.SleepStageDayStack>,
    windowStart: LocalDate? = null,
    windowEndInclusive: LocalDate? = null,
): List<StackedStageCalendarSlot> {
    val sorted = stacks.sortedBy { it.day }
    val byDay = sorted.associateBy { it.day }
    val hasExplicitWindow = windowStart != null && windowEndInclusive != null && !windowEndInclusive.isBefore(windowStart)
    val firstDay: LocalDate
    val lastDay: LocalDate
    if (hasExplicitWindow) {
        firstDay = if (sorted.isEmpty()) windowStart!! else minOf(windowStart!!, sorted.first().day)
        lastDay = if (sorted.isEmpty()) windowEndInclusive!! else maxOf(windowEndInclusive!!, sorted.last().day)
    } else {
        if (sorted.isEmpty()) return emptyList()
        firstDay = sorted.first().day
        lastDay = sorted.last().day
    }
    val calendarDays = (ChronoUnit.DAYS.between(firstDay, lastDay).toInt() + 1).coerceAtLeast(1)
    return (0 until calendarDays).map { offset ->
        val day = firstDay.plusDays(offset.toLong())
        StackedStageCalendarSlot(
            day = day,
            stack = byDay[day],
            startFraction = offset.toDouble() / calendarDays.toDouble(),
            endFraction = (offset + 1).toDouble() / calendarDays.toDouble(),
            centerFraction = (offset.toDouble() + 0.5) / calendarDays.toDouble(),
        )
    }
}

internal fun buildStackedStageXTicks(
    slots: List<StackedStageCalendarSlot>,
    dates: GooseDateFormats = stackDates,
): List<PositionedXTick> {
    val n = slots.size
    if (n == 0) return emptyList()
    val indices = when {
        n == 1 -> listOf(0)
        n == 2 -> listOf(0, 1)
        else -> listOf(0, n / 2, n - 1)
    }
    return indices.distinct().map { idx ->
        val slot = slots[idx]
        PositionedXTick(
            fraction = slot.centerFraction,
            label = dates.dayMonth(slot.day).uppercase(Locale.getDefault()),
        )
    }
}

internal fun stackedStagesWindowLabel(
    stacks: List<GooseMetricSeriesLoader.SleepStageDayStack>,
    requestedRange: GooseChartRange,
): String {
    val count = stacks.size
    val capped = requestedRange.days > 30L
    if (count == 0) return if (capped) "0 nights · 30d cap" else "0 nights"
    if (count == 1) return if (capped) "1 scored night · 30d cap" else "1 scored night"
    val sorted = stacks.sortedBy { it.day }
    val spanDays = (ChronoUnit.DAYS.between(sorted.first().day, sorted.last().day) + 1L).coerceAtLeast(1L)
    return when {
        capped && spanDays > count.toLong() -> "$count nights · ${spanDays}d / 30d cap"
        capped -> "$count nights · 30d cap"
        spanDays > count.toLong() -> "$count nights · ${spanDays}d span"
        else -> "$count nights"
    }
}

internal fun formatStackedStageReadout(
    stack: GooseMetricSeriesLoader.SleepStageDayStack,
    dates: GooseDateFormats = stackDates,
): ScrubReadout = formatStackedStageSlotReadout(stack.day, stack, dates)

internal fun formatStackedStageSlotReadout(
    day: LocalDate,
    stack: GooseMetricSeriesLoader.SleepStageDayStack?,
    dates: GooseDateFormats = stackDates,
): ScrubReadout {
    val hasAnyKnown = stack != null && (stack.deepKnown || stack.remKnown || stack.lightKnown)
    val totalMin = stack?.let {
        (if (it.deepKnown) it.deepMin else 0.0) +
            (if (it.remKnown) it.remMin else 0.0) +
            (if (it.lightKnown) it.lightMin else 0.0)
    } ?: 0.0
    if (!hasAnyKnown || !totalMin.isFinite()) {
        return ScrubReadout(
            primaryLabel = dates.weekdayDayMonth(day),
            contextLabel = "No stage data",
            valueText = "—",
            deltaOrTag = "Unscored",
            isGapOrMissing = true,
            actionLabel = "Open day ›",
            actionDay = day,
        )
    }
    val nonNullStack = stack!!
    val totalStr = GooseLogic.formatDurationMinutes(totalMin)
    val deepStr = if (nonNullStack.deepKnown) GooseLogic.formatDurationMinutes(nonNullStack.deepMin) else "—"
    val remStr = if (nonNullStack.remKnown) GooseLogic.formatDurationMinutes(nonNullStack.remMin) else "—"
    val lightStr = if (nonNullStack.lightKnown) GooseLogic.formatDurationMinutes(nonNullStack.lightMin) else "—"
    val isPartial = !(nonNullStack.deepKnown && nonNullStack.remKnown && nonNullStack.lightKnown)
    return ScrubReadout(
        primaryLabel = dates.weekdayDayMonth(day),
        contextLabel = "Deep $deepStr · REM $remStr · Light $lightStr",
        valueText = totalStr,
        deltaOrTag = if (isPartial) "Partial" else "Total",
        isGapOrMissing = false,
        actionLabel = "Open day ›",
        actionDay = day,
    )
}


/** Minutes of scored stages in a night; null when no stage is known. */
internal fun stackedStageTotalMinutes(stack: GooseMetricSeriesLoader.SleepStageDayStack?): Double? {
    if (stack == null || !(stack.deepKnown || stack.remKnown || stack.lightKnown)) return null
    return (if (stack.deepKnown) stack.deepMin else 0.0) + (if (stack.remKnown) stack.remMin else 0.0) +
        (if (stack.lightKnown) stack.lightMin else 0.0)
}

/**
 * The stage view of a sleep series: each night's bar is its scored stage minutes, and scrubbing a night reads its
 * Deep, REM and Light split ([formatStackedStageSlotReadout]).
 */
internal fun stackedStagesSeries(
    base: GooseChartSeries,
    stacks: List<GooseMetricSeriesLoader.SleepStageDayStack>,
    requestedRange: GooseChartRange,
): GooseChartSeries {
    val byDay = stacks.associateBy { it.day }
    val points = base.points.map { pt ->
        val total = (pt.endDay ?: pt.day)?.let { stackedStageTotalMinutes(byDay[it]) }
        pt.copy(
            value = total, min = null, max = null, secondaryValue = null, deltaText = null, qualityTag = null,
            quality = if (total != null) PointQuality.SCORED else PointQuality.GAP, isOutOfRange = false,
        )
    }
    val top = stackedStagesMaxMinutes(stacks)
    return base.copy(
        datasetKey = base.datasetKey.copy(metricKey = "${base.datasetKey.metricKey}:stacked"),
        points = points,
        secondaryPoints = emptyList(),
        secondaryLabel = null,
        markStyle = ChartMarkStyle.BAR,
        perPointBands = emptyList(),
        baselineBand = null,
        fallbackDashedBand = null,
        explicitYDomain = YAxisDomain(0.0, top),
        explicitYTicks = listOf(0.0, top / 2.0, top),
        restLegendText = stackedStagesWindowLabel(stacks, requestedRange),
    )
}

/** The window's average minutes of Deep, REM and Light over the nights that scored each. */
internal fun stackedStageAverages(stacks: List<GooseMetricSeriesLoader.SleepStageDayStack>): Triple<Double?, Double?, Double?> {
    fun avg(known: (GooseMetricSeriesLoader.SleepStageDayStack) -> Boolean, value: (GooseMetricSeriesLoader.SleepStageDayStack) -> Double) =
        stacks.filter(known).map(value).takeIf { it.isNotEmpty() }?.average()
    return Triple(avg({ it.deepKnown }) { it.deepMin }, avg({ it.remKnown }) { it.remMin }, avg({ it.lightKnown }) { it.lightMin })
}
