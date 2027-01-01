package com.noop.ui.trends

import com.noop.biohack.pk.GooseSeriesStats
import com.noop.domain.GooseChartRange
import com.noop.domain.GooseChartSeries
import com.noop.domain.GooseLogic
import com.noop.domain.PointQuality
import com.noop.domain.ScrubReadout
import com.noop.ui.designsystem.GooseDateFormats
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.Locale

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
            else -> GooseSeriesStats.mean(finite.filter { (d, _) -> !d.isBefore(startD) && !d.isAfter(endD) }.map { it.second })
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

private val stackDates = GooseDateFormats()

internal fun stackedStagesMaxMinutes(
    stacks: List<GooseMetricSeriesLoader.SleepStageDayStack>,
): Double {
    val peak = stacks.maxOfOrNull { it.deepMin + it.remMin + it.lightMin } ?: 480.0
    return maxOf(480.0, peak * 1.08)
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

internal fun formatOrdinal(n: Int): String {
    val mod100 = n % 100
    val suffix = if (mod100 in 11..13) "th" else when (n % 10) {
        1 -> "st"
        2 -> "nd"
        3 -> "rd"
        else -> "th"
    }
    return "$n$suffix"
}
