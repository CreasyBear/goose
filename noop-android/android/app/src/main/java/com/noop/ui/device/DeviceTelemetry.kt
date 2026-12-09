package com.noop.ui.device

import com.noop.ui.designsystem.GooseChartColorRole
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.DatasetKey
import com.noop.ui.goose.PositionedXTick

/** A raw strip as the live trace wants it: dropouts left out. */
internal fun List<Int?>.asTrace(): List<Float> = mapNotNull { it?.toFloat() }

/**
 * A device signal as a scrubbable series: [points] are (x fraction 0..1, value) in order. Used for beat intervals,
 * the R-R scatter and sample rates, which have no calendar day, so day jumps are off.
 */
internal fun telemetrySeries(
    key: String,
    title: String,
    unit: String,
    points: List<Pair<Double, Double?>>,
    style: ChartMarkStyle = ChartMarkStyle.LINE,
    role: GooseChartColorRole = GooseChartColorRole.PRIMARY,
    legend: String? = null,
    summary: String = "",
    xTicks: List<PositionedXTick> = emptyList(),
    format: (Double) -> String = { String.format(java.util.Locale.US, "%.0f", it) },
): GooseChartSeries = GooseChartSeries(
    datasetKey = DatasetKey(sourceIdentity = "device", metricKey = key, windowKey = "${points.size}", zoneId = "UTC", revision = points.hashCode().toLong()),
    kicker = title,
    title = title,
    unit = unit,
    markStyle = style,
    colorRole = role,
    points = points.mapIndexed { i, (x, v) -> ChartPoint(xKey = "$i", xFraction = x.coerceIn(0.0, 1.0), value = v) },
    xTicks = xTicks,
    yFormatter = format,
    valueFormatter = { "${format(it)} $unit".trim() },
    restSummaryValue = summary,
    restSummaryTag = "",
    restLegendText = legend,
    supportsDayJump = false,
)
