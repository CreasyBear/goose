package com.noop.ui.designsystem

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.max
import kotlin.math.min

/*
 * GoosePlot: the backwards-compatible PlotSpec entry point, as on iOS (`GooseCore14Plot.swift`). It holds no geometry:
 * it prepares readings (clip, gap-break, per-pixel decimation) and dispatches Circular24h to GoosePolarDial and every
 * other mode to GooseCompositePlot as a one-lane composite spec.
 */

internal data class PreparedPlot(val lanes: List<List<PlotSpec.Sample>>, val gaps: List<LongRange>) {
    fun inGap(time: Long): Boolean {
        val index = gaps.binarySearchBy(time) { it.first }
        return if (index >= 0) true else gaps.getOrNull(-index - 2)?.contains(time) == true
    }
}

internal fun preparePlot(model: PlotSpec, columns: Int): PreparedPlot {
    val domain = model.domain
    if (domain.isEmpty()) return PreparedPlot(emptyList(), emptyList())
    val gaps = ArrayList<LongRange>()
    model.gaps.asSequence()
        .filter { it.last.toDouble() - it.first > 2500.0 && it.first <= domain.last && it.last >= domain.first }
        .map { max(it.first, domain.first)..min(it.last, domain.last) }
        .sortedBy { it.first }
        .forEach { gap ->
            val previous = gaps.lastOrNull()
            if (previous != null && gap.first <= previous.last) gaps[gaps.lastIndex] = previous.first..max(previous.last, gap.last)
            else gaps.add(gap)
        }
    val hasGaps = gaps.isNotEmpty()
    val edges = if (domain.first == domain.last) longArrayOf(domain.first) else longArrayOf(domain.first, domain.last)
    val prepared = model.lanes.map { lane ->
        val width = columns.coerceIn(1, 65_536)
        val downsample = model.mode == PlotSpec.Mode.Line || model.mode == PlotSpec.Mode.Distribution
        // Very dense continuous traces skip sorting readings that will not survive the pixel envelope.
        if (downsample && !hasGaps && lane.samples.size > width * 8) {
            continuousEnvelope(lane.samples, domain, width)?.let { return@map it }
        }
        val sorted = sortPlotSamples(lane.samples)
        val envelope = if (downsample) PlotEnvelope(domain, width) else null
        val visible = ArrayList<PlotSpec.Sample>(min(sorted.size, width * 4))
        var lastWasReading = false
        fun append(sample: PlotSpec.Sample) {
            if (envelope != null) envelope.append(sample) else visible.add(sample)
            lastWasReading = sample.value != null
        }
        var gapIndex = 0
        var containingGapIndex = 0
        var prior: PlotSpec.Sample? = null
        val interpolate = model.mode == PlotSpec.Mode.Line || model.mode == PlotSpec.Mode.Stage
        for (current in sorted) {
            val previous = prior
            prior = current
            val time = current.epochMs
            val before = previous?.epochMs ?: time
            val gap = if (hasGaps) {
                while (gapIndex < gaps.size && gaps[gapIndex].last < before) gapIndex++
                gaps.getOrNull(gapIndex)
            } else null
            val broken = gap != null && gap.first <= time && gap.last >= before
            val continuous = previous != null && !broken && previous.source == current.source && previous.unit == current.unit
            if (interpolate && continuous && previous != null && (before < domain.first || time > domain.last)) {
                val a = previous.value
                val b = current.value
                if (a != null && b != null && a.isFinite() && b.isFinite() && time > before) {
                    for (edge in edges) {
                        if (edge > before && edge < time) {
                            val fraction = (edge.toDouble() - before) / (time.toDouble() - before)
                            append(previous.copy(epochMs = edge, value = if (model.mode == PlotSpec.Mode.Stage) a else a + (b - a) * fraction))
                        }
                    }
                }
            }
            if (time > domain.last) break
            if (time in domain) {
                if (previous != null && !continuous && lastWasReading) append(current.copy(value = null))
                val inside = if (hasGaps) {
                    while (containingGapIndex < gaps.size && gaps[containingGapIndex].last < time) containingGapIndex++
                    gaps.getOrNull(containingGapIndex)?.contains(time) == true
                } else false
                append(if (inside || current.value?.isFinite() == false) current.copy(value = null) else current)
            }
        }
        envelope?.finish() ?: visible
    }
    return PreparedPlot(prepared, gaps)
}

/** UTC feed order is usually chronological. Radix-sort only the varying bytes for out-of-order feeds. */
private fun sortPlotSamples(samples: List<PlotSpec.Sample>): List<PlotSpec.Sample> {
    val origin = samples.firstOrNull()?.epochMs ?: return samples
    var previous = origin
    var isOrdered = true
    var varying = 0L
    for (sample in samples) {
        val epoch = sample.epochMs
        if (epoch < previous) isOrdered = false
        varying = varying or (origin xor epoch)
        previous = epoch
    }
    if (isOrdered) return samples
    var input = samples.toTypedArray()
    var output = input.copyOf()
    val counts = IntArray(256)
    var shift = 0
    while (varying != 0L) {
        if (varying and 255L != 0L) {
            counts.fill(0)
            val sign = if (shift == 56) 128 else 0
            for (sample in input) counts[((sample.epochMs ushr shift).toInt() and 255) xor sign]++
            var start = 0
            for (i in counts.indices) {
                val count = counts[i]
                counts[i] = start
                start += count
            }
            for (sample in input) output[counts[((sample.epochMs ushr shift).toInt() and 255) xor sign]++] = sample
            val swap = input
            input = output
            output = swap
        }
        shift += 8
        varying = varying ushr 8
    }
    return input.asList()
}

/** A Circular24h [PlotSpec] as polar input: each lane's contiguous readings become arcs on that lane's ring. */
internal fun PlotSpec.toPolarDialSpec(prepared: PreparedPlot): PolarDialSpec = PolarDialSpec(
    id = id,
    spoken = spoken,
    dayStartEpochMs = domain.first,
    dayEndEpochMs = domain.last,
    arcs = prepared.lanes.flatMapIndexed { ring, points ->
        points.zipWithNext().filter { (a, b) -> a.value != null && b.value != null && b.epochMs > a.epochMs }
            .map { (a, b) -> PolarArc(a.epochMs, b.epochMs, lanes[ring].signal, ring) }
    },
    marks = markers.map { PolarMark(it.epochMs, it.signal, it.dashed) },
    events = eventEpochMs.filter { it in domain && !prepared.inGap(it) },
    cursor = cursor,
    scrubEnabled = scrubEnabled,
    hourLabels = axisLabels,
    ticksPerHour = ((dialConfig?.ticks ?: 96) / 24).coerceIn(1, 12),
    glow = dialConfig?.ambientGlowSignal,
    glowAlpha = dialConfig?.ambientGlowAlpha ?: 0f,
    centerLabel = dialConfig?.clockLabel,
    pinCursorOnRelease = pinCursorOnRelease,
)

/**
 * The Kotlin twin of iOS `CompositePlotSpec(legacy:)`: one legacy plot is a composite of one lane, `"plot"`. Its
 * prepared readings become the lane's series; its markers move to the composite's markers (a labelled pill gets the
 * rail); its axis labels become the ruler under the lane, laid out per [PlotSpec.axisFormat] as iOS lays it. The lane
 * keeps [laneHeight] (the plot's own `height`), blank when it has no data. A scrub reads the exact instant (no detent),
 * so the events are those the legacy plot sent. Dropped as iOS drops them: `eventEpochMs` and `dialConfig` (polar only).
 * Kept for the Android-only widget traces iOS has no field for: a lane's `ramp` and `highMarkerFloor`, `maskedWindows`.
 * With a [PlotSpec.lowerLane], the lanes marked [PlotSpec.Lane.lower] become a second lane, `"lower"`, under it.
 */
internal fun PlotSpec.toCompositePlotSpec(prepared: PreparedPlot, laneHeight: Dp = height): CompositePlotSpec {
    val kind = when (mode) {
        PlotSpec.Mode.Stage -> CompositeLaneSpec.Kind.StageSteps
        PlotSpec.Mode.StackedBars -> CompositeLaneSpec.Kind.StackedBars
        PlotSpec.Mode.Distribution -> CompositeLaneSpec.Kind.Bars
        PlotSpec.Mode.Scatter -> CompositeLaneSpec.Kind.Scatter
        PlotSpec.Mode.Line, PlotSpec.Mode.Circular24h -> CompositeLaneSpec.Kind.Line
    }
    val series = lanes.mapIndexed { index, lane ->
        CompositeLaneSpec.Series(
            lane.id, lane.signal, prepared.lanes.getOrElse(index) { emptyList() }, lane.dashed,
            colorOverride = lane.colorOverride, endpoint = lane.endpoint, ramp = lane.ramp, highMarkerFloor = lane.highMarkerFloor,
            rawSamples = lane.rawSamples, seriesId = lane.seriesId, envelope = lane.envelope, compoundSlot = lane.compoundSlot,
        )
    }
    // With a lower lane, the lanes marked lower draw there; every other lane is the plot's own (all of them without one).
    val below = lowerLane
    val own = lanes.indices.filter { below == null || !lanes[it].lower }
    // The callout reads the focused series, else the series ringed at its end (Aligned nights), else the first.
    val ownSeries = own.map { series[it] }
    val focusedIndex = focusedSeriesId?.let { id -> ownSeries.indexOfFirst { it.seriesId == id } }?.takeIf { it >= 0 }
    val read = focusedIndex ?: own.indexOfFirst { lanes[it].endpoint }.coerceAtLeast(0)
    val unit = ownSeries.getOrNull(read)?.samples?.firstOrNull { it.unit.isNotBlank() }?.unit.orEmpty()
    val lower = below?.let { l ->
        CompositeLaneSpec(
            id = "lower", kind = kind, label = l.label, series = lanes.indices.filter { lanes[it].lower }.map { series[it] },
            unit = l.unit, values = l.values, height = l.height, reticleEverySeries = true, hatchesMissingReadings = false,
            caption = l.caption,
        )
    }
    val lane = CompositeLaneSpec(
        id = "plot", kind = kind, label = "", series = ownSeries, unit = unit, values = values, height = laneHeight,
        bands = bands, quartiles = quartiles, reticleEverySeries = true, maskedWindows = maskedWindows, readSeries = read,
        // A null in a prepared lane is a break: a source or unit change, a moving span, a cohort the lane is not in,
        // or a reading inside a gap. Only the plot's own `gaps` say "no data here", so only they are hatched.
        hatchesMissingReadings = false,
    )
    return CompositePlotSpec(
        id = id, domain = domain, lanes = listOfNotNull(lane, lower), spoken = spoken, markers = markers, gaps = prepared.gaps,
        cursor = cursor, scrubEnabled = scrubEnabled && !domain.isEmpty(), snapMs = 0L, axisFormat = axisFormat,
        showsRuler = axisLabels && domain.last > domain.first, reservesRail = false, keepsEmptyHeight = true,
        pinCursorOnRelease = pinCursorOnRelease, scrubFeel = scrubFeel,
        focusedSeriesId = focusedSeriesId, phaseBands = phaseBands,
    )
}

/** GoosePlot's drawn room each side (iOS `.padding(.horizontal, 4)`); the scrub still answers across it. */
internal val GoosePlotSideInset: Dp = 4.dp

/** Time to x across a GoosePlot [fullWidthPx] wide: the composite's own projection at GoosePlot's inset. */
internal fun Density.goosePlotProjection(domain: LongRange, fullWidthPx: Float): CartesianProjection =
    compositeProjection(domain, fullWidthPx, GoosePlotSideInset)

@Composable
fun GoosePlot(
    model: PlotSpec,
    twin: Slot,
    modifier: Modifier = Modifier,
    syncCursor: PlotSyncCursor? = null,
    send: Send,
) {
    BoxWithConstraints(modifier) {
        val columns = constraints.maxWidth.coerceIn(1, 4096)
        val prepared = remember(model.lanes, model.gaps, model.domain, model.mode, columns) { preparePlot(model, columns) }
        if (model.mode == PlotSpec.Mode.Circular24h) {
            val dial = remember(model, prepared) { model.toPolarDialSpec(prepared) }
            GoosePolarDial(dial, Modifier.fillMaxWidth().height(model.height), syncCursor, send, twin)
            return@BoxWithConstraints
        }
        // iOS pads the plot 4 pt a side; here the 4 dp is drawn room inside the composite, so the scrub still answers
        // over it, as it did across the whole of the old well.
        val spec = remember(model, prepared) { model.toCompositePlotSpec(prepared).copy(sideInset = GoosePlotSideInset) }
        GooseCompositePlot(spec, Modifier, syncCursor, send)
    }
}

/**
 * Draw-only dispatch for widgets and snapshots: no gestures, and no text without a [textMeasurer]. A Cartesian plot is
 * drawn by the composite engine, inset 4 dp a side as GoosePlot insets it, its lane filling what the rail and ruler leave.
 */
internal fun DrawScope.drawCorePlot(
    model: PlotSpec,
    prepared: PreparedPlot,
    colors: GooseTokens,
    textMeasurer: TextMeasurer? = null,
) {
    if (model.mode == PlotSpec.Mode.Circular24h) {
        drawPolarDial(model.toPolarDialSpec(prepared), colors, emptyMap(), model.cursor, textMeasurer)
        return
    }
    val side = GoosePlotSideInset.toPx()
    if (size.width <= 2 * side || size.height <= 0f) return
    inset(horizontal = side) {
        val spec = model.toCompositePlotSpec(prepared)
        val chrome = layoutComposite(spec.copy(lanes = spec.lanes.map { it.copy(height = 0.dp) }), size.width, density, fontScale).height
        val fitted = spec.copy(lanes = spec.lanes.map { it.copy(height = ((size.height - chrome).coerceAtLeast(0f) / density).dp) })
        val layout = layoutComposite(fitted, size.width, density, fontScale)
        if (layout.collapsed) return@inset
        drawCompositeScene(fitted, layout, compositeScene(fitted, layout, colors, textMeasurer), colors)
        val cursor = fitted.cursor?.takeIf { it in fitted.domain } ?: return@inset
        val sorted = fitted.lanes.map { lane -> lane.series.map { series -> series.samples.sortedBy { it.epochMs } } }
        drawCompositeNeedle(fitted, layout, sorted, readSeries(fitted, sorted), colors, cursor, scrubbing = false, callout = null)
    }
}

/** Widgets use the same decimation, gap hatching and scales as the interactive plot. */
internal fun DrawScope.drawWidgetPlot(plot: PlotSpec, width: Int, colors: GooseTokens) {
    drawCorePlot(plot, preparePlot(plot, width), colors)
}
