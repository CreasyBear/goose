package com.noop.ui.designsystem

import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.abs

/*
 * Cartesian (x, y) layout for GooseCartesianPlot: pure projection, lane stacking, pixel-column decimation and honest
 * gap ranges. No Compose drawing, no angles: everything here runs on the host JVM.
 */

internal fun plotFraction(time: Long, range: LongRange): Double {
    val span = range.last.toDouble() - range.first.toDouble()
    return if (span <= 0) 0.0 else (time.toDouble() - range.first) / span
}

internal fun timeAt(fraction: Double, range: LongRange): Long =
    Math.round(range.first + fraction.coerceIn(0.0, 1.0) * (range.last.toDouble() - range.first))

internal object CompositeMetrics {
    val PillRail = 18.dp
    val LaneGap = 6.dp
    val Ruler = 30.dp
    /** The ruler label's line (`AxisTabular`, 16 sp): the ruler grows by what that line grows past font scale 1. */
    val RulerLabelLine = 16.dp
    /** The strip above each labelled lane's curve rect that holds its label: no trace ever strikes through it. */
    val LaneHeader = 16.dp
}

/** A lane's curve rect `[top, bottom]`; its label sits in `[labelTop, top)`, a strip the curves never enter. */
internal data class LaneFrame(val index: Int, val top: Float, val bottom: Float, val labelTop: Float = top) {
    val height: Float get() = bottom - top
}

internal data class CompositeLayout(
    val width: Float,
    val railBottom: Float,
    val lanes: List<LaneFrame>,
    val rulerTop: Float,
    val height: Float,
) {
    val collapsed: Boolean get() = lanes.isEmpty() && height <= 0f
    val plotTop: Float get() = lanes.firstOrNull()?.labelTop ?: railBottom
    val plotBottom: Float get() = lanes.lastOrNull()?.bottom ?: railBottom
}

/**
 * Stack the lanes that hold data under the pill rail and above the ruler inset. A labelled lane reserves
 * [CompositeMetrics.LaneHeader] above its curve rect. The rail is kept when [CompositePlotSpec.showsRail], the ruler
 * when [CompositePlotSpec.showsRuler]; with [CompositePlotSpec.keepsEmptyHeight] a lane without data keeps its room,
 * blank, instead of collapsing. [density] is pixels per dp; a [fontScale] over 1 deepens the ruler so its labels fit.
 */
internal fun layoutComposite(spec: CompositePlotSpec, widthPx: Float, density: Float, fontScale: Float = 1f): CompositeLayout {
    val grown = CompositeMetrics.RulerLabelLine.value * (fontScale - 1f).coerceAtLeast(0f)
    val hasTopPills = spec.markers.any { it.pillAtTop && !it.label.isNullOrEmpty() && it.epochMs in spec.domain }
    val rail = if (spec.showsRail) (CompositeMetrics.PillRail.value + if (hasTopPills) grown else 0f) * density else 0f
    val gap = CompositeMetrics.LaneGap.value * density
    val header = CompositeMetrics.LaneHeader.value * density
    var y = rail
    var bottom = rail
    val frames = ArrayList<LaneFrame>()
    spec.lanes.forEachIndexed { index, lane ->
        val shown = lane.hasData && !spec.domain.isEmpty()
        if (!shown && !spec.keepsEmptyHeight) return@forEachIndexed
        val headerText = lane.caption ?: lane.label
        val top = y + if (headerText.isBlank()) 0f else header
        bottom = top + lane.height.value * density
        if (shown) frames.add(LaneFrame(index, top, bottom, labelTop = y))
        y = bottom + gap
    }
    if (frames.isEmpty() && !spec.keepsEmptyHeight) return CompositeLayout(widthPx, 0f, emptyList(), 0f, 0f)
    val ruler = if (spec.showsRuler) (CompositeMetrics.Ruler.value + grown) * density else 0f
    return CompositeLayout(widthPx, rail, frames, bottom, bottom + ruler)
}

/** Time to x over `[left, right]`, and back. */
internal class CartesianProjection(val domain: LongRange, val left: Float, val right: Float) {
    fun x(epochMs: Long): Float = left + (plotFraction(epochMs, domain) * (right - left)).toFloat()
    fun epochAt(px: Float): Long = timeAt(((px - left) / (right - left).coerceAtLeast(1f)).toDouble(), domain)
}

/**
 * Time to x across the full width of a composite drawn [sideInset] in from each side, the inset in whole pixels as
 * `padding(sideInset)` places the plot: the projection its lanes, needle and ruler draw with, offset by that inset. A
 * lane laid out beside the plot (a mark lane under it) places its marks with this, on the plot's own time axis.
 */
internal fun Density.compositeProjection(domain: LongRange, fullWidthPx: Float, sideInset: Dp): CartesianProjection {
    val inset = sideInset.roundToPx().toFloat()
    return CartesianProjection(domain, inset, (fullWidthPx - inset).coerceAtLeast(inset))
}

internal fun laneY(value: Double, values: ClosedFloatingPointRange<Double>, frame: LaneFrame): Float =
    frame.bottom - (normalize(value, values) ?: 0f) * frame.height

/** Contiguous runs of finite readings. A null always ends a run: nothing is ever interpolated across it. */
internal fun honestSegments(samples: List<PlotSpec.Sample>): List<List<PlotSpec.Sample>> {
    val runs = ArrayList<List<PlotSpec.Sample>>()
    var run = ArrayList<PlotSpec.Sample>()
    for (sample in samples.sortedBy { it.epochMs }) {
        if (sample.value?.isFinite() == true) run.add(sample)
        else if (run.isNotEmpty()) { runs.add(run); run = ArrayList() }
    }
    if (run.isNotEmpty()) runs.add(run)
    return runs
}

/**
 * The spans with no reading: from the last reading before a run of nulls to the first reading after it, merged with
 * the explicit [gaps] and clipped to [domain]. These are drawn as hatch, never bridged by a line.
 */
internal fun honestGapRanges(samples: List<PlotSpec.Sample>, domain: LongRange, gaps: List<LongRange> = emptyList()): List<LongRange> {
    val spans = ArrayList<LongRange>(gaps)
    var lastReading: Long? = null
    var firstMissing: Long? = null
    for (sample in samples.sortedBy { it.epochMs }) {
        if (sample.value?.isFinite() == true) {
            firstMissing?.let { spans.add((lastReading ?: it)..sample.epochMs) }
            firstMissing = null
            lastReading = sample.epochMs
        } else if (firstMissing == null) firstMissing = sample.epochMs
    }
    firstMissing?.let { spans.add((lastReading ?: it)..maxOf(it, samples.maxOf { s -> s.epochMs })) }
    val merged = ArrayList<LongRange>()
    spans.asSequence()
        .filter { !it.isEmpty() && it.first <= domain.last && it.last >= domain.first }
        .map { maxOf(it.first, domain.first)..minOf(it.last, domain.last) }
        .sortedBy { it.first }
        .forEach { span ->
            val previous = merged.lastOrNull()
            if (previous != null && span.first < previous.last) merged[merged.lastIndex] = previous.first..maxOf(previous.last, span.last)
            else merged.add(span)
        }
    return merged
}

/**
 * A continuous series fully inside the domain can be aggregated per pixel column before sorting. Each column needs
 * only its earliest and latest readings and its amplitude extrema. Segmented or clipped inputs use [PlotEnvelope].
 */
internal fun continuousEnvelope(samples: List<PlotSpec.Sample>, domain: LongRange, width: Int): List<PlotSpec.Sample>? {
    val first = samples.first()
    val origin = domain.first.toDouble()
    val projection = if (domain.first == domain.last) 0.0 else width / (domain.last.toDouble() - origin)
    val buckets = arrayOfNulls<EnvelopeBucket>(width)
    for (index in samples.indices) {
        val sample = samples[index]
        val value = sample.value ?: return null
        val time = sample.epochMs
        if (!value.isFinite() || time !in domain || sample.source != first.source || sample.unit != first.unit) return null
        val column = ((time - origin) * projection).toInt().coerceIn(0, width - 1)
        val bucket = buckets[column]
        if (bucket == null) buckets[column] = EnvelopeBucket(sample, index, value) else bucket.offer(sample, index, value)
    }
    val result = ArrayList<PlotSpec.Sample>(width * 4)
    for (bucket in buckets) bucket?.appendTo(result)
    return result
}

internal class EnvelopeBucket(sample: PlotSpec.Sample, index: Int, value: Double) {
    private var start = sample
    private var end = sample
    private var low = sample
    private var high = sample
    private var lowIndex = index
    private var highIndex = index
    private var lowValue = value
    private var highValue = value

    fun offer(sample: PlotSpec.Sample, index: Int, value: Double) {
        val time = sample.epochMs
        if (time < start.epochMs) start = sample
        if (time >= end.epochMs) end = sample
        if (value < lowValue || (value == lowValue && time < low.epochMs)) { low = sample; lowIndex = index; lowValue = value }
        if (value > highValue || (value == highValue && time < high.epochMs)) { high = sample; highIndex = index; highValue = value }
    }

    fun appendTo(result: MutableList<PlotSpec.Sample>) {
        result.add(start)
        if (low.epochMs < high.epochMs || (low.epochMs == high.epochMs && lowIndex <= highIndex)) {
            appendExtreme(low, result)
            appendExtreme(high, result)
        } else {
            appendExtreme(high, result)
            appendExtreme(low, result)
        }
        if (result.last() !== end) result.add(end)
    }

    private fun appendExtreme(sample: PlotSpec.Sample, result: MutableList<PlotSpec.Sample>) {
        if (sample !== start && sample !== end && result.last() !== sample) result.add(sample)
    }
}

/** One pass over the clipped stream retains the edges and extrema of each occupied pixel column. */
internal class PlotEnvelope(domain: LongRange, private val width: Int) {
    private val origin = domain.first.toDouble()
    private val projection = if (domain.first == domain.last) 0.0 else width / (domain.last.toDouble() - origin)
    private val output = ArrayList<PlotSpec.Sample>(width)
    private var column = -1
    private var ordinal = 0
    private var lowOrder = 0
    private var highOrder = 0
    private var first: PlotSpec.Sample? = null
    private var low: PlotSpec.Sample? = null
    private var high: PlotSpec.Sample? = null
    private var last: PlotSpec.Sample? = null

    fun append(sample: PlotSpec.Sample) {
        val value = sample.value
        if (value == null) {
            flush()
            if (output.lastOrNull()?.value != null) output.add(sample)
            return
        }
        val pixel = ((sample.epochMs - origin) * projection).toInt().coerceIn(0, width - 1)
        if (pixel != column) flush()
        if (first == null) {
            first = sample; low = sample; high = sample
            lowOrder = ordinal; highOrder = ordinal
        } else {
            if (value < low!!.value!!) { low = sample; lowOrder = ordinal }
            if (value > high!!.value!!) { high = sample; highOrder = ordinal }
        }
        last = sample
        column = pixel
        ordinal++
    }

    private fun flush() {
        val start = first ?: return
        output.add(start)
        if (lowOrder <= highOrder) { addDistinct(low); addDistinct(high) } else { addDistinct(high); addDistinct(low) }
        addDistinct(last)
        first = null
    }

    private fun addDistinct(sample: PlotSpec.Sample?) {
        if (sample != null && output.lastOrNull() !== sample) output.add(sample)
    }

    fun finish(): List<PlotSpec.Sample> {
        flush()
        return output
    }
}

/** Scrub detent pitch: a quarter hour on the 36-hour ruler, a day on the 21- and 90-day rulers. */
internal fun RulerScale.detentMs(): Long = if (this == RulerScale.Hours36) 900_000L else 86_400_000L
