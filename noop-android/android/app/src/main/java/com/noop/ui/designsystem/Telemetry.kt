package com.noop.ui.designsystem

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.saveable.Saver
import com.noop.ui.goose.ChartDoseMarkTarget
import com.noop.ui.goose.ChartDoseMarks
import com.noop.ui.goose.ChartHit
import com.noop.ui.goose.ChartMarker
import com.noop.ui.goose.ChartPoint
import com.noop.ui.goose.ChartScrubState
import com.noop.ui.goose.ChartZoneBands
import com.noop.ui.goose.DailyCell
import com.noop.ui.goose.DatasetKey
import com.noop.ui.goose.DayWindow
import com.noop.ui.goose.DomainPolicy
import com.noop.ui.goose.GOOSE_SPARKLINE_TAG
import com.noop.ui.goose.GooseChartMath
import com.noop.ui.goose.GooseChartTimeMath
import com.noop.ui.goose.GooseColorResolver
import com.noop.ui.goose.GooseLocalDateStateSaver
import com.noop.ui.goose.PreparedDailySeries
import com.noop.ui.goose.PreparedPointListChart
import com.noop.ui.goose.ScrubMode
import com.noop.ui.goose.ScrubReadout
import com.noop.ui.goose.ValueState
import com.noop.ui.goose.YAxisDomain
import com.noop.ui.goose.rememberChartDoseMarks
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sqrt

/*
 * The chart's model types, reached from here because a feature may not import the chart spine by name. They stay in
 * `com.noop.ui.goose` until the chart engine moves.
 */
typealias GooseChartSeries = com.noop.ui.goose.GooseChartSeries
typealias GooseChartRange = com.noop.ui.goose.GooseChartRange
typealias GooseChartColorRole = com.noop.ui.goose.GooseChartColorRole
/** One heart-rate zone tint behind a trace: `low..high` in the trace's units and its zone (1 to 5). */
typealias GooseChartBand = com.noop.ui.goose.ChartZoneBand

/** A chart's scrub state, hoisted with [rememberGooseScrubState] when charts share a crosshair or a page reads the scrubbed point. */
typealias GooseScrubStateHolder = com.noop.ui.goose.GooseScrubStateHolder

@Composable
fun rememberGooseScrubState(datasetKey: DatasetKey): GooseScrubStateHolder = com.noop.ui.goose.rememberGooseScrubState(datasetKey)

/** The two plot heights a feature may ask for; a chart is never sized per screen. */
enum class GoosePlotHeight(internal val dp: Dp) { Compact(120.dp), Standard(148.dp) }

/**
 * The one time-series instrument: lines, bars, stages, the usual-range corridor, compound overlays and marks, with
 * the fixed readout line under the plot. The model types stay in `com.noop.ui.goose` until the chart engine moves.
 */
@Composable
fun GooseScrubbableChart(
    series: GooseChartSeries,
    modifier: Modifier = Modifier,
    plotHeight: GoosePlotHeight = GoosePlotHeight.Standard,
    scrubHolder: GooseScrubStateHolder = rememberGooseScrubState(series.datasetKey),
    showReadout: Boolean = true,
    showRangeStrip: Boolean = true,
    expandToFillParent: Boolean = false,
    onJumpToDay: ((LocalDate) -> Unit)? = null,
    onZoomBucket: ((LocalDate) -> Unit)? = null,
    onActiveIndexChanged: ((Int?) -> Unit)? = null,
    customReadoutFor: ((Int, ChartPoint) -> ScrubReadout)? = null,
    onEntryMarkTap: ((String) -> Unit)? = null,
) = com.noop.ui.goose.GooseScrubbableChart(
    series = series,
    modifier = modifier,
    plotHeight = plotHeight.dp,
    scrubHolder = scrubHolder,
    showRangeStrip = showRangeStrip,
    expandToFillParent = expandToFillParent,
    onJumpToDay = onJumpToDay,
    onZoomBucket = onZoomBucket,
    onActiveIndexChanged = onActiveIndexChanged,
    customReadoutFor = customReadoutFor,
    onEntryMarkTap = onEntryMarkTap,
    showReadout = showReadout,
)

/** Live scrub / rest readout line routed into [GooseMajorInstrument]'s `readout` slot (`A5`). */
@Composable
fun GooseMajorChartReadout(
    series: GooseChartSeries,
    scrubHolder: GooseScrubStateHolder,
    modifier: Modifier = Modifier,
    onJumpToDay: ((LocalDate) -> Unit)? = null,
    onZoomBucket: ((LocalDate) -> Unit)? = null,
    customReadoutFor: ((Int, ChartPoint) -> ScrubReadout)? = null,
) = com.noop.ui.goose.GooseMajorChartReadout(
    series = series,
    scrubHolder = scrubHolder,
    modifier = modifier,
    onJumpToDay = onJumpToDay,
    onZoomBucket = onZoomBucket,
    customReadoutFor = customReadoutFor,
)

/** Marker labels as plain text at their x under the plot, on the chart's own right gutter. */
@Composable
fun GooseChartMarkLane(markers: List<ChartMarker>) = com.noop.ui.goose.GooseChartMarkLane(markers = markers)

/** A row's trend: the values as a line, a dashed mean and a dot on the last value. */
@Composable
fun GooseSparkline(
    values: List<Double?>,
    accent: Color,
    modifier: Modifier = Modifier.size(width = 72.dp, height = 28.dp),
) = com.noop.ui.goose.GooseSparkline(values = values, accent = accent, modifier = modifier)

/** A zero-centred effect (-1 to 1) with an optional 95% CI whisker on the same scale, inset 4 dp from each edge. */
@Composable
fun GooseDivergingEffectBar(
    value: Double,
    color: Color,
    modifier: Modifier = Modifier,
    ci: ClosedFloatingPointRange<Double>? = null,
) {
    val tokens = GooseTheme.tokens
    val resolvedColor = if (ci != null && ci.start.isFinite() && ci.endInclusive.isFinite() &&
        ci.start <= 0.0 && ci.endInclusive >= 0.0
    ) {
        tokens.signalNeutralSilver
    } else {
        color
    }
    com.noop.ui.goose.GooseDivergingEffectBar(value = value, color = resolvedColor, modifier = modifier, ci = ci)
}

/**
 * One share of a [GooseProportionTrack]: its fraction of the whole and its role colour. [hatched] lays a 135° hatch
 * over the fill (behind pace); [outlined] draws a 1 dp outline with no fill (not started, not measured yet), so the
 * state never rides on colour alone. [dashed] makes that outline dashed (a span that is set but cannot happen yet, such
 * as a wake window the phone is not allowed to ring); it has no effect without [outlined].
 */
@Immutable
data class GooseProportionShare(
    val fraction: Float,
    val color: Color,
    val hatched: Boolean = false,
    val outlined: Boolean = false,
    val dashed: Boolean = false,
)

internal const val PROPORTION_TRACK_TAG = "goose_proportion_track"

/** Where a fraction (0..1) lands on a track [width] px wide with [inset] px clear at each end. */
internal fun proportionX(fraction: Float, width: Float, inset: Float): Float =
    inset + fraction.coerceIn(0f, 1f) * (width - inset * 2f).coerceAtLeast(0f)

/** Each share's start and end as fractions of the track, in order; shares that sum past 1 are scaled to fit. */
internal fun proportionSpans(shares: List<GooseProportionShare>): List<Pair<Float, Float>> {
    val clean = shares.map { if (it.fraction.isFinite()) it.fraction.coerceAtLeast(0f) else 0f }
    val scale = clean.sum().let { if (it > 1f) 1f / it else 1f }
    var at = 0f
    return clean.map { f -> (at to at + f * scale).also { at += f * scale } }
}

/**
 * The one horizontal proportion track: [shares] laid end to end (sleep stages, HR zones), an optional usual-range
 * [band] (a driver's personal band, a bloodwork reference range) and an optional [marker] for where today sits.
 * Fractions are 0..1 of the track. Flat, [thickness] tall (4 dp by default) on a `thickness + 10 dp` canvas, inset
 * 4 dp so the marker never touches the edge. A collapsed [band] (start == end) is one pace tick across the track, not
 * a round marker, which on a bar reads as a slider thumb. In high contrast every solid or hatched fill gains a 1 px
 * core line along its middle; outlined, transparent (gap) and bare-track (`trackSubtle`) shares do not.
 */
@Composable
fun GooseProportionTrack(
    modifier: Modifier = Modifier,
    shares: List<GooseProportionShare> = emptyList(),
    band: ClosedFloatingPointRange<Float>? = null,
    marker: Float? = null,
    markerColor: Color = GooseTheme.tokens.contentPrimary,
    thickness: Dp = GooseSpacing.S4,
) {
    val tokens = GooseTheme.tokens
    val highContrast = LocalGooseHighContrast.current
    val draw = remember(shares, band, marker, markerColor, thickness, highContrast, tokens) {
        Modifier.drawWithCache {
            val inset = GooseSpacing.S4.toPx()
            val midY = size.height / 2f
            val trackH = thickness.toPx()
            val top = midY - trackH / 2f
            val spans = proportionSpans(shares).map { (a, b) -> proportionX(a, size.width, inset) to proportionX(b, size.width, inset) }
            val bandPx = band?.let { proportionX(it.start, size.width, inset) to proportionX(it.endInclusive, size.width, inset) }
            val paceTick = band?.let { abs(it.endInclusive - it.start) < 1e-4f } == true
            val markerX = marker?.takeIf { it.isFinite() }?.let { proportionX(it, size.width, inset) }
            val outline = 1.dp.toPx()
            val dash = GooseSpacing.S4.toPx().let { PathEffect.dashPathEffect(floatArrayOf(it, it)) }
            val hatchStep = 5.dp.toPx() * sqrt(2f)
            val hatchWidth = 2.dp.toPx()
            // Pixel-aligned so the 1 px line is one crisp row, not two half-lit ones.
            val coreY = floor(midY) + 0.5f
            onDrawBehind {
                drawRect(tokens.trackSubtle, Offset(inset, top), Size(size.width - inset * 2f, trackH))
                spans.forEachIndexed { i, (a, b) ->
                    if (b <= a) return@forEachIndexed
                    val share = shares[i]
                    if (share.outlined) {
                        val half = outline / 2f
                        val box = Size((b - a - outline).coerceAtLeast(0f), (trackH - outline).coerceAtLeast(0f))
                        drawRect(share.color, Offset(a + half, top + half), box, style = Stroke(outline, pathEffect = dash.takeIf { share.dashed }))
                        return@forEachIndexed
                    }
                    drawRect(share.color, Offset(a, top), Size(b - a, trackH))
                    if (share.hatched) clipRect(a, top, b, top + trackH) {
                        var x = a - trackH
                        while (x < b) {
                            drawLine(tokens.surfaceCanvas.copy(alpha = 0.85f), Offset(x, top + trackH), Offset(x + trackH, top), hatchWidth)
                            x += hatchStep
                        }
                    }
                    if (highContrast && share.color.alpha > 0f && share.color != tokens.trackSubtle) {
                        drawLine(tokens.contentPrimary, Offset(a, coreY), Offset(b, coreY), 1f)
                    }
                }
                bandPx?.let { (a, b) ->
                    if (paceTick) {
                        drawLine(tokens.surfaceCanvas, Offset(a, 0f), Offset(a, size.height), 3.dp.toPx())
                        drawLine(tokens.contentPrimary, Offset(a, 0f), Offset(a, size.height), 1.5.dp.toPx())
                        return@let
                    }
                    drawRect(tokens.contentSecondary.copy(alpha = 0.28f), Offset(a, top - GooseSpacing.S4.toPx() / 2f), Size(b - a, trackH + GooseSpacing.S4.toPx()))
                    val tick = 0.75.dp.toPx()
                    drawLine(tokens.contentTertiary, Offset(a, 0f), Offset(a, size.height), tick)
                    drawLine(tokens.contentTertiary, Offset(b, 0f), Offset(b, size.height), tick)
                }
                markerX?.let { x ->
                    drawCircle(tokens.surfaceCanvas, radius = 5.dp.toPx(), center = Offset(x, midY))
                    drawCircle(markerColor, radius = 3.5.dp.toPx(), center = Offset(x, midY))
                }
            }
        }
    }
    Spacer(modifier.fillMaxWidth().height(thickness + 10.dp).testTag(PROPORTION_TRACK_TAG).then(draw))
}

internal const val LIVE_WAVEFORM_TAG = "goose_live_waveform"

/**
 * A streaming trace for live signals (100 Hz ECG, R-R, IMU): the newest [samples] drawn right-aligned on a fixed
 * [capacity]-sample x scale, so the trace scrolls left as samples arrive. [range] fixes the y scale; without it the
 * trace fits the window shown. A faint centre rule keeps the baseline readable when the signal is flat. [zoneBands]
 * tint the heart-rate zones behind the trace, the same as [GooseScrubbableChart]'s; they need a [range].
 */
@Composable
fun GooseLiveWaveform(
    samples: List<Float>,
    color: Color,
    modifier: Modifier = Modifier,
    capacity: Int = samples.size,
    range: ClosedFloatingPointRange<Float>? = null,
    zoneBands: List<GooseChartBand> = emptyList(),
) {
    val tokens = GooseTheme.tokens
    val zoneFillAlpha = ChartZoneBands.fillAlpha(LocalGoosePureOled.current)
    val draw = remember(samples, color, capacity, range, zoneBands, zoneFillAlpha, tokens) {
        Modifier.drawWithCache {
            val shown = samples.takeLast(capacity.coerceAtLeast(2)).filter { it.isFinite() }
            val lo = range?.start ?: shown.minOrNull() ?: 0f
            val hi = range?.endInclusive ?: shown.maxOrNull() ?: 1f
            val span = (hi - lo).takeIf { it > 0f } ?: 1f
            val pad = GooseSpacing.S4.toPx()
            val innerH = (size.height - pad * 2f).coerceAtLeast(1f)
            val step = size.width / (capacity.coerceAtLeast(2) - 1)
            val startX = size.width - step * (shown.size - 1)
            val path = Path()
            shown.forEachIndexed { i, v ->
                val x = startX + i * step
                val y = pad + innerH * (1f - ((v - lo) / span).coerceIn(0f, 1f))
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            val stroke = Stroke(1.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            val zoneSpans = range?.takeIf { it.endInclusive > it.start }?.let {
                ChartZoneBands.spans(zoneBands, YAxisDomain(it.start.toDouble(), it.endInclusive.toDouble()))
            }.orEmpty()
            val rule = 0.5.dp.toPx()
            onDrawBehind {
                for ((zone, top, bottom) in zoneSpans) {
                    val zoneColor = tokens.zoneColors.getOrElse(zone - 1) { tokens.contentTertiary }
                    val yTop = pad + innerH * top.toFloat()
                    val yBot = pad + innerH * bottom.toFloat()
                    drawRect(zoneColor.copy(alpha = zoneFillAlpha), Offset(0f, yTop), Size(size.width, yBot - yTop))
                    drawLine(zoneColor.copy(alpha = ChartZoneBands.RULE_ALPHA), Offset(0f, yTop), Offset(size.width, yTop), rule)
                    drawLine(zoneColor.copy(alpha = ChartZoneBands.RULE_ALPHA), Offset(0f, yBot), Offset(size.width, yBot), rule)
                }
                drawLine(tokens.borderHairline, Offset(0f, size.height / 2f), Offset(size.width, size.height / 2f), 0.5.dp.toPx())
                if (shown.size >= 2) drawPath(path, color, style = stroke)
            }
        }
    }
    Spacer(modifier.fillMaxWidth().height(96.dp).testTag(LIVE_WAVEFORM_TAG).then(draw))
}

internal fun chartRoleColor(role: GooseChartColorRole, tokens: GooseTokens, recoveryValue: Double? = null): Color =
    GooseColorResolver.resolve(role, tokens, recoveryValue)

internal val localDateStateSaver = GooseLocalDateStateSaver

internal typealias DoseMarks = ChartDoseMarks
internal typealias DoseMarkTarget = ChartDoseMarkTarget

@Composable
internal fun rememberDoseMarks(series: GooseChartSeries?, zone: ZoneId): DoseMarks? = rememberChartDoseMarks(series, zone)

internal typealias ChartRangeStats = GooseChartMath.RangeStats

internal fun chartRangeStats(values: List<Double?>): ChartRangeStats? = GooseChartMath.rangeStats(values)
internal fun chartWindowStats(points: List<ChartPoint>): ChartRangeStats? = GooseChartMath.windowStatsFromPoints(points)
internal fun chartYDomain(values: List<Double>, policy: DomainPolicy): YAxisDomain? = GooseChartMath.yDomain(values, policy)
internal fun chartNiceTicks(domain: YAxisDomain, maxTicks: Int): List<Double> = GooseChartMath.niceTicks(domain, maxTicks)
internal fun chartLocalDayWindow(date: LocalDate, zone: ZoneId) = GooseChartTimeMath.localDayWindow(date, zone)
internal fun mapStepMarkersToChartMarkers(stepMarkers: List<com.noop.biohack.PkStepMarker>, points: List<ChartPoint>): List<ChartMarker> =
    com.noop.ui.goose.mapPkStepMarkersToChartMarkers(stepMarkers, points)

internal fun prepareMeasuredDailySeries(window: DayWindow, history: List<Pair<LocalDate, Double>>, policy: DomainPolicy) =
    PreparedDailySeries.prepare(window = window, records = history.map { (d, v) -> DailyCell(d, ValueState.Measured(v)) }, domainPolicy = policy)

internal const val SPARKLINE_TEST_TAG = GOOSE_SPARKLINE_TAG

internal fun pinnedHistoryScrubSaver(series: GooseChartSeries): Saver<GooseScrubStateHolder, String> = Saver(
    save = { holder ->
        val hit = (holder.state.mode as? ScrubMode.Pinned)?.hit as? ChartHit.DayCell
        hit?.let { series.points.getOrNull(it.canonicalIndex)?.xKey }.orEmpty()
    },
    restore = { key ->
        GooseScrubStateHolder(series.datasetKey).also { holder ->
            val index = series.points.indexOfFirst { it.xKey == key }
            PreparedPointListChart(series.points).hitAtCanonicalIndex(index)?.let { hit ->
                holder.state = ChartScrubState(series.datasetKey, ScrubMode.Pinned(hit))
            }
        }
    },
)
