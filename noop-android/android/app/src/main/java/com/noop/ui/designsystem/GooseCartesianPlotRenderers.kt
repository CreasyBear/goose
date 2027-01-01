package com.noop.ui.designsystem

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.math.max
import kotlin.math.min

/*
 * DrawScope renderers for GooseCartesianPlot lanes: Line, PkEnvelope, StageBlocks, StackedBars and GapHatch. Each
 * takes pre-computed readings and an (x, y) projection; none interpolates across a null or a gap.
 */

/** A polyline through [samples]; a null lifts the pen, so a missing reading is never bridged. */
internal fun buildLinePath(samples: List<PlotSpec.Sample>, x: (Long) -> Float, y: (Double) -> Float): Path {
    val trace = Path()
    var pen = false
    for (sample in samples) {
        val value = sample.value
        if (value == null || !value.isFinite()) { pen = false; continue }
        if (pen) trace.lineTo(x(sample.epochMs), y(value)) else trace.moveTo(x(sample.epochMs), y(value))
        pen = true
    }
    return trace
}

/** Closed band polygons through [points], split at non-finite points and at every gap; clipped to [range]. */
internal fun buildBandPaths(
    points: List<PlotSpec.BandPoint>,
    range: LongRange,
    gaps: List<LongRange>,
    x: (Long) -> Float,
    y: (Double) -> Float,
): List<Path> {
    if (points.isEmpty() || range.isEmpty()) return emptyList()
    fun inGap(t: Long) = gaps.any { t in it }
    val sorted = if (points.zipWithNext().all { (a, b) -> a.epochMs <= b.epochMs }) points else points.sortedBy { it.epochMs }
    val paths = ArrayList<Path>()
    val segment = ArrayList<PlotSpec.BandPoint>(sorted.size)
    fun flush() {
        if (segment.size >= 2) paths.add(Path().apply {
            moveTo(x(segment[0].epochMs), y(maxOf(segment[0].low, segment[0].high)))
            for (i in 1 until segment.size) lineTo(x(segment[i].epochMs), y(maxOf(segment[i].low, segment[i].high)))
            for (i in segment.indices.reversed()) lineTo(x(segment[i].epochMs), y(minOf(segment[i].low, segment[i].high)))
            close()
        })
        segment.clear()
    }
    var prior: PlotSpec.BandPoint? = null
    for (current in sorted) {
        if (!current.low.isFinite() || !current.high.isFinite()) { flush(); prior = null; continue }
        val prev = prior
        if (prev != null && gaps.any { it.first <= current.epochMs && it.last >= prev.epochMs }) flush()
        else if (prev != null && (prev.epochMs < range.first || current.epochMs > range.last) && current.epochMs > prev.epochMs) {
            for (edge in longArrayOf(range.first, range.last)) {
                if (edge > prev.epochMs && edge < current.epochMs && !inGap(edge)) {
                    val f = (edge.toDouble() - prev.epochMs) / (current.epochMs.toDouble() - prev.epochMs)
                    segment.add(PlotSpec.BandPoint(edge, prev.low + (current.low - prev.low) * f, prev.high + (current.high - prev.high) * f))
                }
            }
        }
        if (current.epochMs > range.last) { flush(); break }
        if (current.epochMs in range) { if (inGap(current.epochMs)) flush() else segment.add(current) }
        prior = current
    }
    flush()
    return paths
}

/**
 * Each series' bar rectangles (iOS `barRects`), stacked per instant when [stacked]: positives upward, negatives
 * downward, in series order. A missing value draws no bar (the hatch shows the hole) and a value of exactly zero draws
 * none either, so a stack never grows a hairline for a series that is not there; both keep their slot.
 */
internal fun barRects(
    series: List<List<PlotSpec.Sample>>,
    barWidth: Float,
    stacked: Boolean,
    x: (Long) -> Float,
    y: (Double) -> Float,
): List<List<Rect>> {
    val positive = HashMap<Long, Double>()
    val negative = HashMap<Long, Double>()
    return series.map { samples ->
        samples.mapNotNull { sample ->
            val value = sample.value?.takeIf { it.isFinite() && it != 0.0 } ?: return@mapNotNull null
            val stack = if (value >= 0) positive else negative
            val base = if (stacked) stack[sample.epochMs] ?: 0.0 else 0.0
            val top = base + value
            if (stacked) stack[sample.epochMs] = top
            val px = x(sample.epochMs)
            Rect(px - barWidth / 2, min(y(top), y(base)), px + barWidth / 2, max(y(top), y(base)))
        }
    }
}

/**
 * The spans a lane hatches (iOS `hatchSpans`): every gap, plus every missing run of its primary series when the lane
 * [CompositeLaneSpec.hatchesMissingReadings]. Comparison series never hatch over it, and stage steps show their own
 * holes (gaps only, as iOS hatches a stage lane).
 */
internal fun hatchSpans(lane: CompositeLaneSpec, domain: LongRange, gaps: List<LongRange>): List<LongRange> {
    val missing = lane.hatchesMissingReadings && lane.kind != CompositeLaneSpec.Kind.StageSteps
    return honestGapRanges(if (missing) lane.series.firstOrNull()?.samples.orEmpty() else emptyList(), domain, gaps)
}

/**
 * One composite lane inside [frame], prepared once per (spec, size, colours): its paths, bar rects, rings and hatch
 * spans are built here, and the block it returns only issues draw calls, so redrawing the lane builds no geometry.
 */
internal fun Density.prepareCompositeLane(
    lane: CompositeLaneSpec,
    frame: LaneFrame,
    projection: CartesianProjection,
    colors: GooseTokens,
    gaps: List<LongRange>,
    dash: PathEffect,
    focusedSeriesId: String? = null,
    phaseBands: List<PlotSpec.PhaseBand> = emptyList(),
): DrawScope.() -> Unit {
    val x = projection::x
    val y = { value: Double -> laneY(value, lane.values, frame) }
    val marks = ArrayList<DrawScope.() -> Unit>()
    val hasFocus = !focusedSeriesId.isNullOrBlank()
    val laneHasFocused = hasFocus && lane.series.any { it.seriesId == focusedSeriesId }
    fun isFocused(series: CompositeLaneSpec.Series) = !hasFocus || series.seriesId == focusedSeriesId
    fun ink(series: CompositeLaneSpec.Series): Color {
        val base = if (series.dashed) colors.coreTitleTail else series.ink(colors)
        return if (isFocused(series)) base else base.copy(alpha = GooseMotion.FOCUS_PEER_ALPHA)
    }
    if (lane.kind != CompositeLaneSpec.Kind.StageBlocks) marks.add { drawGraticule(frame.top, frame.bottom, colors.coreDivider) }
    if (laneHasFocused && phaseBands.isNotEmpty()) {
        val focusedInk = lane.series.first { it.seriesId == focusedSeriesId }.ink(colors)
        phaseBands.forEach { band ->
            val start = maxOf(band.epochMsRange.first, projection.domain.first)
            val end = minOf(band.epochMsRange.last, projection.domain.last)
            if (end > start) {
                val left = x(start)
                val right = x(end)
                if (band.isCycleOff) marks.add { drawGapHatch(left, right, frame.top, frame.bottom, colors) }
                else marks.add { drawRect(focusedInk.copy(alpha = 0.08f), Offset(left, frame.top), Size(right - left, frame.bottom - frame.top)) }
            }
        }
    }
    if (!hasFocus || laneHasFocused) {
        lane.quartiles?.takeIf { it.start.isFinite() && it.endInclusive.isFinite() }?.let { q ->
            val fill = (lane.series.firstOrNull()?.ink(colors) ?: colors.coreMark).copy(alpha = .12f)
            val top = y(q.endInclusive)
            val height = y(q.start) - top
            marks.add { drawRect(fill, Offset(0f, top), Size(size.width, height)) }
        }
        lane.bands.filter { it.alpha > 0f }.forEach { band ->
            val fill = colors.signal(band.signal).copy(alpha = band.alpha.coerceIn(0f, 1f))
            val paths = buildBandPaths(band.points, projection.domain, gaps, x, y)
            marks.add { paths.forEach { drawPath(it, fill) } }
        }
    }
    val orderedSeries = if (hasFocus) lane.series.sortedBy { if (isFocused(it)) 1 else 0 } else lane.series
    if (lane.kind != CompositeLaneSpec.Kind.StageBlocks && lane.kind != CompositeLaneSpec.Kind.Scatter) {
        val rawRadius = 1.25.dp.toPx()
        orderedSeries.forEach { series ->
            val raw = series.rawSamples ?: if (series.smoothSamples != null) series.samples else null
            if (raw == null) return@forEach
            val alpha = if (isFocused(series)) GooseMotion.RAW_SAMPLE_ALPHA else GooseMotion.FOCUS_PEER_ALPHA
            val dotColor = colors.signal(series.signal).copy(alpha = alpha)
            val points = raw.mapNotNull { s ->
                val v = s.value?.takeIf { it.isFinite() } ?: return@mapNotNull null
                if (s.epochMs !in projection.domain || gaps.any { s.epochMs in it }) return@mapNotNull null
                Offset(x(s.epochMs), y(v))
            }
            if (points.isNotEmpty()) marks.add { points.forEach { drawCircle(dotColor, rawRadius, it) } }
        }
    }
    when (lane.kind) {
        CompositeLaneSpec.Kind.Line, CompositeLaneSpec.Kind.PkEnvelope -> {
            if (lane.kind == CompositeLaneSpec.Kind.PkEnvelope && (!hasFocus || laneHasFocused)) {
                val fill = (lane.series.firstOrNull()?.ink(colors) ?: colors.signal(Signal.Caffeine)).copy(alpha = .18f)
                val paths = buildBandPaths(lane.band, projection.domain, gaps, x, y)
                marks.add { paths.forEach { drawPath(it, fill) } }
            }
            orderedSeries.forEach { series ->
                if (isFocused(series)) {
                    series.envelope?.takeIf { it.alpha > 0f }?.let { env ->
                        val envBase = if (series.compoundSlot != null || series.colorOverride != null || env.signal == Signal.Neutral) {
                            series.ink(colors)
                        } else colors.signal(env.signal)
                        val fill = envBase.copy(alpha = env.alpha.coerceIn(0f, 1f))
                        val paths = buildBandPaths(env.points, projection.domain, gaps, x, y)
                        marks.add { paths.forEach { drawPath(it, fill) } }
                    }
                }
                val stroke = Stroke((if (series.dashed) 1.dp else 1.5.dp).toPx(), cap = StrokeCap.Round, pathEffect = if (series.dashed) dash else null)
                val color = ink(series)
                val lineSamples = series.smoothSamples ?: series.samples
                val runs = honestSegments(lineSamples)
                val paths = runs.map { buildLinePath(it, x, y) }
                val ramp = laneRamp(series.ramp, colors, frame)
                if (ramp == null) marks.add { paths.forEach { drawPath(it, color, style = stroke) } }
                else {
                    val starts = runs.map { Offset(x(it.first().epochMs), y(it.first().value!!)) }
                    val dot = 1.5.dp.toPx()
                    marks.add {
                        starts.forEach { drawCircle(ramp, dot, it) }
                        paths.forEach { drawPath(it, ramp, style = stroke) }
                    }
                }
                series.highMarkerFloor?.let { floor ->
                    val radius = 2.dp.toPx().coerceAtMost(minOf(frame.height, projection.right - projection.left) / 2).coerceAtLeast(0f)
                    val dots = series.samples.mapNotNull { sample ->
                        sample.value?.takeIf { it.isFinite() && it >= floor }?.let {
                            Offset(x(sample.epochMs).coerceIn(radius, (projection.right - radius).coerceAtLeast(radius)),
                                (y(it) - 4.dp.toPx()).coerceAtLeast(frame.top + radius))
                        }
                    }
                    val marker = series.ramp.firstOrNull()?.let(colors::signal) ?: color
                    marks.add { dots.forEach { drawCircle(marker, radius, it) } }
                }
            }
            val pad = 4.dp.toPx()
            orderedSeries.filter(::isFocused).forEach { series ->
                val last = endpointOf(series, projection.domain, gaps) ?: return@forEach
                val ringAt = Offset(
                    x(last.epochMs).coerceIn(projection.left + pad, (projection.right - pad).coerceAtLeast(projection.left + pad)),
                    y(last.value!!).coerceIn(frame.top + pad, (frame.bottom - pad).coerceAtLeast(frame.top + pad)),
                )
                val color = ink(series)
                marks.add { drawPlotRing(color, colors.coreField, ringAt) }
            }
        }
        CompositeLaneSpec.Kind.StageBlocks -> lane.series.firstOrNull()?.let { series ->
            val samples = series.samples.sortedBy { it.epochMs }
            marks.add { drawStageBlocks(samples, frame, colors, projection.domain.last, x) }
        }
        CompositeLaneSpec.Kind.StageSteps -> orderedSeries.forEach { series ->
            val samples = series.samples.sortedBy { it.epochMs }
            val color = ink(series)
            marks.add { drawStageSteps(samples, color, x, y) }
        }
        CompositeLaneSpec.Kind.StackedBars, CompositeLaneSpec.Kind.Bars -> {
            val columns = lane.series.maxOfOrNull { it.samples.size } ?: 1
            val barWidth = ((projection.right - projection.left) / columns.coerceAtLeast(1) * .62f).coerceAtLeast(1f)
            val stacked = lane.kind == CompositeLaneSpec.Kind.StackedBars
            val rects = barRects(lane.series.map { it.samples }, barWidth, stacked, x, y)
            val inks = lane.series.map(::ink)
            // Clipped to the plot's width, as the old well and the iOS canvas clip: an edge bar shows its inner half.
            marks.add {
                clipRect(left = projection.left, right = projection.right) {
                    rects.forEachIndexed { index, bars -> bars.forEach { drawRect(inks[index], it.topLeft, it.size) } }
                }
            }
        }
        CompositeLaneSpec.Kind.Scatter -> {
            val dotRadius = 1.25.dp.toPx()
            orderedSeries.forEach { series ->
                val alpha = if (isFocused(series)) GooseMotion.RAW_SAMPLE_ALPHA else GooseMotion.FOCUS_PEER_ALPHA
                val dotColor = colors.signal(series.signal).copy(alpha = alpha)
                val points = (series.samples + series.rawSamples.orEmpty()).mapNotNull { s ->
                    val v = s.value?.takeIf { it.isFinite() } ?: return@mapNotNull null
                    if (s.epochMs !in projection.domain || gaps.any { s.epochMs in it }) return@mapNotNull null
                    Offset(x(s.epochMs), y(v))
                }
                if (points.isNotEmpty()) marks.add { points.forEach { drawCircle(dotColor, dotRadius, it) } }
            }
        }
    }
    val hatches = hatchSpans(lane, projection.domain, gaps).map { x(it.first) to x(it.last) }
    marks.add { hatches.forEach { (left, right) -> drawGapHatch(left, right, frame.top, frame.bottom, colors) } }
    val floorBar = 3.dp.toPx().coerceAtMost(frame.height)
    val masked = lane.maskedWindows.map { window ->
        val left = x(window.first.coerceIn(projection.domain))
        val width = maxOf(x(window.last.coerceIn(projection.domain)) - left, 2.dp.toPx()).coerceAtMost(projection.right)
        Rect(left.coerceAtMost(projection.right - width), frame.bottom - floorBar, left.coerceAtMost(projection.right - width) + width, frame.bottom)
    }
    if (masked.isNotEmpty()) marks.add { masked.forEach { drawRect(colors.coreMeta, it.topLeft, it.size) } }
    return { clipRect(top = frame.top, bottom = frame.bottom) { marks.forEach { it(this) } } }
}

/** The reading an [CompositeLaneSpec.Series.endpoint] rings: the last finite one in the domain and outside every gap. */
internal fun endpointOf(series: CompositeLaneSpec.Series, domain: LongRange, gaps: List<LongRange>): PlotSpec.Sample? =
    if (!series.endpoint) null else series.samples.filter { s ->
        s.epochMs in domain && s.value?.isFinite() == true && gaps.none { it.first < s.epochMs && s.epochMs < it.last }
    }.maxByOrNull { it.epochMs }

/** A series' ramp brush down [frame] (Android widget only), or null for a flat ink. */
internal fun laneRamp(ramp: List<Signal>, colors: GooseTokens, frame: LaneFrame): Brush? =
    ramp.takeIf { it.size >= 2 }?.let { Brush.verticalGradient(it.map(colors::signal), startY = frame.top, endY = frame.bottom) }
