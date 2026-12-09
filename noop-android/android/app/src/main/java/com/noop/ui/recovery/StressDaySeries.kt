package com.noop.ui.recovery

import androidx.compose.runtime.key
import androidx.compose.foundation.layout.size
import com.noop.analytics.DaytimeStress
import com.noop.ui.designsystem.GooseChartColorRole
import com.noop.ui.designsystem.GooseChartSeries
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.goose.ChartMarkStyle
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.DatasetKey
import com.noop.ui.goose.DomainPolicy
import com.noop.ui.goose.PositionedXTick
import com.noop.ui.goose.ScrubReadout
import com.noop.ui.goose.TimedDatum
import com.noop.ui.goose.YAxisDomain
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Heart-rate points the plot keeps: enough to read the day's shape without a point per minute. */
private const val MAX_HR_POINTS = 288

/**
 * One day of stress (0–3, stepped) over heart rate on the civil day's own clock. Stress is the primary series, so
 * the scrub lands on scored stress; heart rate rides as the second line. Hours with no score are gaps, never zero.
 */
internal fun stressDaySeries(
    key: DatasetKey,
    date: LocalDate,
    zone: ZoneId,
    dates: GooseDateFormats,
    stress: List<DaytimeStress.HourPoint>,
    hr: List<TimedDatum>,
): GooseChartSeries {
    val start = date.atStartOfDay(zone).toEpochSecond()
    val end = date.plusDays(1).atStartOfDay(zone).toEpochSecond()
    val span = (end - start).coerceAtLeast(1L).toDouble()
    fun frac(sec: Long) = ((sec - start) / span).coerceIn(0.0, 1.0)
    val points = stress.filter { it.startTs in start until end }.map {
        ChartPoint(xKey = it.startTs.toString(), xFraction = frac(it.startTs), day = date, epochS = it.startTs, value = it.level?.takeIf(Double::isFinite))
    }
    val stride = (hr.size / MAX_HR_POINTS).coerceAtLeast(1)
    val hrPoints = hr.filterIndexed { i, d -> i % stride == 0 && d.ts in start until end }.map {
        ChartPoint(xKey = it.ts.toString(), xFraction = frac(it.ts), day = date, epochS = it.ts, value = it.value?.takeIf(Double::isFinite))
    }
    val ticks = listOf(0, 6, 12, 18).map { h ->
        val at = date.atTime(h, 0).atZone(zone).toEpochSecond()
        PositionedXTick(frac(at), dates.hourLabel(h), at)
    }
    return GooseChartSeries(
        datasetKey = key,
        kicker = "",
        title = "",
        unit = "",
        markStyle = ChartMarkStyle.STEP,
        colorRole = GooseChartColorRole.WARNING,
        points = points,
        secondaryPoints = hrPoints,
        secondaryLabel = "HR",
        secondaryUnit = "bpm",
        xTicks = ticks,
        domainPolicy = DomainPolicy(minPadding = 0.1, paddingFraction = 0.0, legalBounds = 0.0 to 3.0),
        explicitYDomain = YAxisDomain(0.0, 3.0),
        explicitYTicks = listOf(0.0, 1.0, 2.0, 3.0),
        yFormatter = { String.format(Locale.US, "%.0f", it) },
        valueFormatter = { String.format(Locale.US, "%.1f", it) },
        restSummaryValue = "",
        restSummaryTag = "",
        restLegendText = "Steps ${GooseGlossary.DAYTIME_STRESS_SHORT} 0–3 · line heart rate",
        supportsDayJump = false,
    )
}

/** The scrubbed instant: its time, the stress level there and the nearest heart-rate reading. */
internal fun stressReadout(point: ChartPoint, series: GooseChartSeries, dates: GooseDateFormats, zone: ZoneId): ScrubReadout {
    val at = point.epochS ?: 0L
    val hr = series.secondaryPoints.filter { it.value != null }.minByOrNull { abs((it.epochS ?: 0L) - at) }
        ?.takeIf { abs((it.epochS ?: 0L) - at) <= 1800L }?.value
    val level = point.value
    return ScrubReadout(
        primaryLabel = dates.time(at, zone),
        contextLabel = hr?.let { "HR ${it.roundToInt()} bpm" } ?: "No heart rate",
        valueText = level?.let { String.format(Locale.US, "%.1f / 3", it) } ?: "Not scored",
        isGapOrMissing = level == null,
    )
}
