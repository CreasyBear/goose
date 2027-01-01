package com.noop.ui.designsystem

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.floor

/*
 * The one synchronized scrub needle of GooseCartesianPlot: shared cursor state, a horizontal-dominance gesture that
 * never fights vertical page scroll, the 1.25 dp red needle and its floating callout.
 */

/** Lightweight synchronized scrub cursor shared across stacked plots without recomposing parent screens. */
@Stable
class PlotSyncCursor(initialEpochMs: Long? = null) {
    var cursorEpochMs: Long? by mutableStateOf(initialEpochMs)
}

@Composable
fun rememberPlotSyncCursor(initialEpochMs: Long? = null): PlotSyncCursor = remember { PlotSyncCursor(initialEpochMs) }

/**
 * Horizontal-dominance scrub. The gesture claims the pointer only once [scrubEngage] says so for the plot's [feel]
 * (by default: past touch slop, more horizontally than vertically); a vertical drag is left unconsumed so the page
 * scrolls. With [ScrubFeel.holdToScrub] a finger held still for [SCRUB_HOLD_MS] claims it too. [onScrub] receives the
 * pointer's fraction of the width, and true when a tap (not a drag) pinned it; [onRelease] runs when the pointer lifts
 * or the gesture is cancelled.
 */
internal fun Modifier.cartesianScrub(
    enabled: Boolean,
    vararg keys: Any?,
    pinOnRelease: () -> Boolean,
    feel: () -> ScrubFeel = { ScrubFeel() },
    onScrub: (Double, Boolean) -> Unit,
    onRelease: () -> Unit,
): Modifier = if (!enabled) this else pointerInput(*keys) {
    val slop = viewConfiguration.touchSlop
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        fun fraction(x: Float) = x.toDouble() / size.width.coerceAtLeast(1)
        val rule = feel()
        var held = rule.holdToScrub
        var waiting = true
        var initialMove: PointerInputChange? = null
        var engaged = false
        var tapped = false
        var follows = false
        // One event of the wait for the scrub to start: false once the wait is over (it started, left, lifted or lost).
        fun waitOn(event: PointerEvent): Boolean {
            val change = event.changes.firstOrNull { it.id == down.id } ?: return false
            if (change.isConsumed) return false
            if (!change.pressed) {
                if (pinOnRelease()) { change.consume(); engaged = true; tapped = true }
                return false
            }
            val dx = abs(change.position.x - down.position.x)
            val dy = abs(change.position.y - down.position.y)
            held = held && scrubStillHeld(dx, dy, slop)
            val engage = scrubEngage(dx, dy, slop, rule)
            if (engage == ScrubEngage.Scrub) { change.consume(); initialMove = change; engaged = true; follows = true }
            return engage == ScrubEngage.Wait
        }
        // The hold: one deadline per gesture, armed once at the down. Inside it every event is waited on as below; it
        // ends early when the finger moves past half the slop (no more hold), lifts, or the scrub starts or leaves.
        // Held still to the deadline, the scrub starts where the finger rests.
        if (held && withTimeoutOrNull(SCRUB_HOLD_MS) { while (waiting && held) waiting = waitOn(awaitPointerEvent()) } == null) {
            engaged = true; follows = true; waiting = false
        }
        while (waiting) waiting = waitOn(awaitPointerEvent())
        if (!engaged) return@awaitEachGesture
        var position = down.position
        onScrub(fraction(position.x), tapped)
        initialMove?.let { move ->
            if (move.position != down.position) { position = move.position; onScrub(fraction(position.x), false) }
        }
        try {
            while (follows) {
                // The hold's deadline resumes this gesture outside any wait: a lift dispatched in that moment reached no
                // one, and the loop would then have followed the next finger, leaving the reading on screen until a
                // second lift (gate 2: a held, released plot sent no clear). The last event the plot was given says so.
                if (currentEvent.changes.firstOrNull { it.id == down.id }?.pressed == false) break
                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed || change.isConsumed) break
                if (position != change.position) {
                    position = change.position
                    change.consume()
                    onScrub(fraction(position.x), false)
                }
            }
        } finally {
            onRelease()
        }
    }
}

/** Accessible scrubbing: a compound name, the cursor's reading as state, and step ([scrubStep]) / clear actions. */
internal fun Modifier.scrubSemantics(
    spoken: String,
    reading: String?,
    enabled: Boolean,
    cursorFraction: () -> Double?,
    feel: ScrubFeel = ScrubFeel(),
    scrubTo: (Double?) -> Unit,
): Modifier = semantics {
    contentDescription = spoken
    reading?.let { stateDescription = it }
    if (enabled) {
        customActions = listOf(
            CustomAccessibilityAction("Previous time") { scrubTo(scrubStep(cursorFraction(), -1, feel)); true },
            CustomAccessibilityAction("Next time") { scrubTo(scrubStep(cursorFraction(), 1, feel)); true },
            CustomAccessibilityAction("Clear cursor") { scrubTo(null); true },
        )
    }
}

/** The red needle from [top] to [bottom], pixel-aligned, with a small index head. */
internal fun DrawScope.drawScrubNeedle(color: Color, x: Float, top: Float, bottom: Float) {
    val stroke = GooseNeedleStroke.toPx()
    val axis = if (stroke <= 1.5f) floor(x) + .5f else x
    drawLine(color, Offset(axis, top), Offset(axis, bottom), stroke)
    val half = 4.dp.toPx()
    triangle(color, Offset(axis, top + half), Offset(axis - half, top), Offset(axis + half, top))
}

internal fun DrawScope.drawPlotRing(ink: Color, ground: Color, center: Offset) {
    val radius = 3.dp.toPx()
    drawCircle(ground, radius, center)
    drawCircle(ink, radius, center, style = Stroke(1.25.dp.toPx()))
}

/**
 * The reading under [cursor]: an exact sample, or the nearer neighbour when both sides are readings of one source
 * and unit with no gap between them. Across a gap or a null there is no reading.
 */
internal fun sampleAtCursor(samples: List<PlotSpec.Sample>, cursor: Long, gaps: List<LongRange>): PlotSpec.Sample? {
    val index = samples.binarySearchBy(cursor) { it.epochMs }
    if (index >= 0) return samples[index].takeIf { it.value != null }
    val right = -index - 1
    val before = samples.getOrNull(right - 1) ?: return null
    val after = samples.getOrNull(right) ?: return null
    if (before.value == null || after.value == null || before.source != after.source || before.unit != after.unit) return null
    if (gaps.any { it.first <= after.epochMs && it.last >= before.epochMs }) return null
    return if (cursor.toDouble() - before.epochMs < after.epochMs.toDouble() - cursor) before else after
}

/** A stage lane: the needle reads and rings neither kind. */
internal val CompositeLaneSpec.Kind.isStage: Boolean
    get() = this == CompositeLaneSpec.Kind.StageBlocks || this == CompositeLaneSpec.Kind.StageSteps

/** The reticles the needle rings on each lane (iOS `CartesianNeedle.reticles` and `ringColor`). */
internal object CartesianNeedle {
    /** One reticle: the instant and value it sits on, and the series whose ink rings it. */
    data class Reticle(val epochMs: Long, val value: Double, val series: Int)

    /** A reticle's ring: its series' ink, which on a stacked-bar lane is the paint of the segment it marks. */
    fun ringColor(lane: CompositeLaneSpec, series: Int, colors: GooseTokens): Color = lane.series[series].ink(colors)

    /**
     * The reticles a lane shows at [cursor], from its series [sorted] by time. A line lane rings its first series, or
     * every series with [CompositeLaneSpec.reticleEverySeries], each on its own honest reading. A stacked-bar lane's y
     * axis is the stack's sum, so it gets one reticle on the top of the bar nearest the needle, ringed in the series
     * that tops it. A stage lane gets none, and nothing is read inside a gap or from outside the domain.
     */
    fun reticles(lane: CompositeLaneSpec, sorted: List<List<PlotSpec.Sample>>, cursor: Long, domain: LongRange, gaps: List<LongRange>): List<Reticle> {
        fun offWrist(at: Long) = gaps.any { it.first < at && at < it.last }
        if (lane.kind.isStage || cursor !in domain || offWrist(cursor)) return emptyList()
        val stacked = lane.kind == CompositeLaneSpec.Kind.StackedBars
        val read = if (stacked || lane.reticleEverySeries) sorted.indices else sorted.indices.take(1)
        val hits = read.mapNotNull { index ->
            sampleAtCursor(sorted[index], cursor, gaps)?.takeIf { it.epochMs in domain }?.let { sample ->
                sample.value?.takeIf { it.isFinite() }?.let { Reticle(sample.epochMs, it, index) }
            }
        }
        if (!stacked) return hits
        val bar = hits.minByOrNull { abs(it.epochMs.toDouble() - cursor) }?.epochMs?.takeUnless(::offWrist) ?: return emptyList()
        // The bar as `barRects` stacks it: positives upward, negatives downward, in series order, so the last positive
        // segment is the one on top.
        var positive = 0.0
        var negative = 0.0
        var top = -1
        var bottom = -1
        var zeroed = -1
        sorted.forEachIndexed { index, series ->
            val value = series.getOrNull(series.binarySearchBy(bar) { it.epochMs })?.value?.takeIf { it.isFinite() } ?: return@forEachIndexed
            zeroed = index
            if (value > 0) { positive += value; top = index } else if (value < 0) { negative += value; bottom = index }
        }
        return when {
            top >= 0 -> listOf(Reticle(bar, positive, top))
            bottom >= 0 -> listOf(Reticle(bar, negative, bottom))
            // Every share is zero: no bar is drawn, and the reticle rests on the lane's zero.
            zeroed >= 0 -> listOf(Reticle(bar, 0.0, zeroed))
            else -> emptyList()
        }
    }
}

/**
 * The floating value callout, centred on the needle in the top rail, or with [beside] (no rail) next to the needle on
 * the side with more room, so it is never under the finger (iOS `CartesianCallout.frame`). Clamped inside the plot.
 */
internal fun DrawScope.drawScrubCallout(layout: TextLayoutResult, needleX: Float, top: Float, colors: GooseTokens, beside: Boolean = false) {
    val padH = 6.dp.toPx()
    val padV = 1.dp.toPx()
    val width = (layout.size.width + padH * 2).coerceAtMost(size.width)
    val height = layout.size.height + padV * 2
    val left = if (beside) calloutBesideLeft(needleX, width, size.width, 10.dp.toPx())
    else (needleX - width / 2).coerceIn(0f, (size.width - width).coerceAtLeast(0f))
    val corner = CornerRadius(height / 2)
    drawRoundRect(colors.surfaceElevated, Offset(left, top), Size(width, height), corner)
    drawRoundRect(colors.coreNeedle, Offset(left, top), Size(width, height), corner, style = Stroke(1f))
    drawText(layout, topLeft = Offset(left + padH, top + padV))
}

/** iOS `CartesianCallout.frame` without a rail: right of the needle when it fits or the needle is left of centre. */
internal fun calloutBesideLeft(needleX: Float, width: Float, plotWidth: Float, gap: Float): Float {
    val w = minOf(width, plotWidth)
    val right = needleX + gap + w <= plotWidth || needleX < plotWidth / 2
    return if (right) minOf(needleX + gap, plotWidth - w) else maxOf(0f, needleX - gap - w)
}

/** The callout's text, measured again only when the reading changes. */
internal class CalloutText(private val measurer: TextMeasurer, private val colors: GooseTokens) {
    private var text: String? = null
    private var layout: TextLayoutResult? = null

    fun measure(reading: String): TextLayoutResult = layout?.takeIf { reading == text }
        ?: measurer.measure(reading, GooseType.AxisTabular.copy(color = colors.contentPrimary), softWrap = false, maxLines = 1)
            .also { text = reading; layout = it }
}

/**
 * The needle layer at [cursor]: the red needle through every lane, each lane's reticles and the callout. With a top
 * rail the callout sits in it; without one it shows only while a finger or a synced plot holds the needle (iOS), and
 * only where the plot is tall enough to hold it. A null [callout] (a draw-only plot) draws none.
 */
internal fun DrawScope.drawCompositeNeedle(
    spec: CompositePlotSpec,
    layout: CompositeLayout,
    sorted: List<List<List<PlotSpec.Sample>>>,
    primaries: List<List<PlotSpec.Sample>>,
    colors: GooseTokens,
    cursor: Long,
    scrubbing: Boolean,
    callout: CalloutText?,
    clock: ((Long) -> String)? = null,
) {
    if (layout.lanes.isEmpty()) return
    val projection = CartesianProjection(spec.domain, 0f, layout.width)
    val needleX = projection.x(cursor)
    drawScrubNeedle(colors.coreNeedle, needleX, layout.plotTop, layout.plotBottom)
    layout.lanes.forEach { frame ->
        val lane = spec.lanes[frame.index]
        CartesianNeedle.reticles(lane, sorted[frame.index], cursor, spec.domain, spec.gaps).forEach { reticle ->
            drawPlotRing(CartesianNeedle.ringColor(lane, reticle.series, colors), colors.coreField,
                Offset(projection.x(reticle.epochMs), laneY(reticle.value, lane.values, frame)))
        }
    }
    val rail = layout.railBottom > 0f
    if (callout == null || !(rail || scrubbing)) return
    val text = callout.measure(compositeReading(spec, cursor, primaries, clock))
    if (rail) drawScrubCallout(text, needleX, 0f, colors)
    else if (layout.plotBottom - layout.plotTop >= text.size.height + 6.dp.toPx()) {
        drawScrubCallout(text, needleX, layout.plotTop + 2.dp.toPx(), colors, beside = true)
    }
}
