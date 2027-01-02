package com.noop.ui.designsystem

import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.time.ZoneId

/*
 * GooseCartesianPlot: the one Cartesian engine. The public composite plot (N synchronized lanes in one canvas, one
 * bottom ruler, one top pill rail, one needle); the GoosePlot dispatcher draws every non-circular PlotSpec through it.
 */

/**
 * N synchronized Cartesian lanes in one canvas. Lanes without data collapse; when none has data the plot collapses
 * entirely. Horizontal drags scrub one red needle across every lane with a quarter-hour or day detent.
 *
 * Two layers: the lanes, ruler and markers are built once per (spec without its cursor, size, colours) and kept in
 * their own graphics layer; the needle, its reticles and the callout draw in a layer above that reads the cursor. A
 * scrub frame redraws only the needle layer: no recomposition, no lane path rebuilt.
 */
@Composable
fun GooseCompositePlot(
    spec: CompositePlotSpec,
    modifier: Modifier = Modifier,
    syncCursor: PlotSyncCursor? = null,
    send: Send = {},
) {
    val colors = GooseTheme.colors
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val measurer = rememberTextMeasurer()
    val latestSpec by rememberUpdatedState(spec)
    val latestSend by rememberUpdatedState(send)
    val latestSync by rememberUpdatedState(syncCursor)
    var dragged by remember(spec.id, spec.domain) { mutableStateOf<Long?>(null) }
    var lastDetent by remember { mutableLongStateOf(0L) }
    val ticker = rememberScrubTicker()
    // The phone's clock for a reading that follows it ([CompositePlotSpec.readingClockFollowsPhone]).
    val dates = rememberGooseDateFormats()
    val phoneClock: (Long) -> String = remember(dates, spec.zone) { { ms -> dates.time(ms / 1_000L, spec.zone) } }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val full = if (constraints.hasBoundedWidth) constraints.maxWidth.toFloat() else 0f
        // Whole pixels, as `padding(sideInset)` places the drawn plot: the layout and the box it draws in agree.
        val inset = with(density) { compositeProjection(spec.domain, full, spec.sideInset).left }
        val width = full - 2 * inset
        // Keyed without the cursor: a cursor the screen feeds back on every scrub rebuilds none of the geometry.
        val still = spec.copy(cursor = null)
        val layout = remember(still, width, density.density, density.fontScale) {
            layoutComposite(still, width, density.density, density.fontScale)
        }
        if (layout.collapsed || width <= 0f) return@BoxWithConstraints
        val sorted = remember(still) { still.lanes.map { lane -> lane.series.map { series -> series.samples.sortedBy { it.epochMs } } } }
        val primaries = remember(still, sorted) { readSeries(still, sorted) }
        val lanes = remember(still, layout, colors, measurer) {
            Modifier.graphicsLayer().drawWithCache {
                val scene = compositeScene(still, layout, colors, measurer)
                onDrawBehind { drawCompositeScene(still, layout, scene, colors) }
            }
        }
        val callout = remember(measurer, colors) { CalloutText(measurer, colors) }
        // [tap]: a tap pinned it; [felt] false: a TalkBack step, which plays no haptic.
        fun scrubTo(fraction: Double?, tap: Boolean = false, felt: Boolean = true) {
            val model = latestSpec
            val shown = (dragged ?: model.cursor)?.takeIf { it in model.domain }?.let { plotFraction(it, model.domain) }
            ticker.scrub(model, fraction, tap, shown, play = felt)
            val pitch = model.snapMs ?: model.scale.detentMs()
            val epoch = fraction?.let {
                snapEpoch(timeAt(it, model.domain), model.domain.first, pitch).coerceIn(model.domain.first, model.domain.last)
            }
            val now = SystemClock.elapsedRealtime()
            val previous = dragged
            if (pitch > 0 && epoch != null && previous != null && GooseMotion.detent(previous, epoch, now - lastDetent, true)) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                lastDetent = now
            }
            if (epoch == previous && epoch != null) return
            dragged = epoch
            latestSync?.cursorEpochMs = epoch
            latestSend(Event(model.id, Event.Command.Scrub(epoch)))
        }
        val reading = spec.cursor?.takeIf { it in spec.domain }?.let { compositeReading(spec, it, primaries, phoneClock) }
        // The gesture spans the full width, inset included, so a finger at the plot's edge still scrubs; its x is read
        // on the drawn plot, so the instant sent is the one under the needle.
        Box(
            Modifier.fillMaxWidth().height(with(density) { layout.height.toDp() })
                .cartesianScrub(
                    spec.scrubEnabled, spec.id, spec.domain, full, inset,
                    pinOnRelease = { latestSpec.pinCursorOnRelease },
                    feel = { latestSpec.scrubFeel },
                    onScrub = { at, tap ->
                        val fraction = (at * full - inset) / width
                        val pinned = latestSpec.cursor?.takeIf { it in latestSpec.domain }?.let { plotFraction(it, latestSpec.domain) }
                        if (tap && scrubTapUnpins(latestSpec.scrubFeel, fraction, pinned)) scrubTo(null) else scrubTo(fraction, tap)
                    },
                    onRelease = { if (latestSpec.pinCursorOnRelease) dragged = null else scrubTo(null) },
                ),
        ) {
            Box(
                Modifier.matchParentSize().padding(horizontal = spec.sideInset)
                    .scrubSemantics(spec.spoken, reading, spec.scrubEnabled, { (dragged ?: spec.cursor)?.let { plotFraction(it, spec.domain) } }, spec.scrubFeel) {
                        scrubTo(it?.coerceIn(0.0, 1.0), felt = false)
                        // A pinning plot that steps in slots shows the screen's pin: a step it refuses leaves no needle.
                        if (latestSpec.pinCursorOnRelease && latestSpec.scrubFeel.slotSteps) dragged = null
                    },
            ) {
                Spacer(Modifier.matchParentSize().then(lanes))
                // Its own layer: a scrub frame re-records the needle only, not the Box's display list.
                Spacer(
                    Modifier.matchParentSize().graphicsLayer().drawBehind {
                        val local = dragged
                        val synced = syncCursor?.cursorEpochMs
                        val cursor = (local ?: synced ?: spec.cursor)?.takeIf { it in spec.domain } ?: return@drawBehind
                        drawCompositeNeedle(spec, layout, sorted, primaries, colors, cursor, local != null || synced != null, callout, phoneClock)
                    },
                )
            }
        }
    }
}

/** Everything a composite draws but its needle, built once per (spec, size, colours). */
internal class CompositeScene(
    val lanes: List<DrawScope.() -> Unit>,
    val laneLabels: List<Pair<Float, TextLayoutResult>>,
    val markerLabels: Map<Int, TextLayoutResult>,
    val ticks: List<RulerTick>,
    val rulerLabels: Map<String, TextLayoutResult>,
    val dash: PathEffect,
    val x: (Long) -> Float,
)

/** Builds the [CompositeScene] for [layout]. With no [measurer] (a draw-only widget) nothing textual is drawn. */
internal fun Density.compositeScene(spec: CompositePlotSpec, layout: CompositeLayout, colors: GooseTokens, measurer: TextMeasurer?): CompositeScene {
    val projection = CartesianProjection(spec.domain, 0f, layout.width)
    val dash = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))
    val style = GooseType.AxisTabular.copy(color = colors.coreMeta)
    fun measure(text: String) = measurer?.measure(text, style, softWrap = false, maxLines = 1)
    val width = { text: String -> measure(text)?.size?.width?.toFloat() ?: 0f }
    val gap = 8.dp.toPx()
    val chip = 4.dp.toPx()
    val ticks = when {
        !spec.showsRuler -> emptyList()
        spec.axisFormat != null -> layoutAxisRuler(spec.domain, spec.axisFormat, layout.width, spec.zone, gap, chip, width)
        else -> layoutRulerTicks(spec.domain, spec.scale, 0f, layout.width, spec.zone, gap, chip, width)
    }
    val focusedId = spec.focusedSeriesId?.takeIf { it.isNotBlank() }
    return CompositeScene(
        lanes = layout.lanes.map {
            prepareCompositeLane(spec.lanes[it.index], it, projection, colors, spec.gaps, dash, focusedId, spec.phaseBands)
        },
        laneLabels = if (measurer == null) emptyList()
        else layout.lanes.mapNotNull { frame ->
            val lane = spec.lanes[frame.index]
            val suppressPeerLabel = focusedId != null &&
                lane.series.any { it.seriesId != null } &&
                lane.series.none { it.seriesId == focusedId }
            if (suppressPeerLabel) null
            else laneLabel(lane, measurer, colors)?.let { frame.labelTop to it }
        },
        markerLabels = if (measurer == null) emptyMap() else measureMarkerLabels(spec.markers, spec.domain, measurer, colors),
        ticks = ticks,
        rulerLabels = ticks.mapNotNull { it.label }.distinct().mapNotNull { text -> measure(text)?.let { text to it } }.toMap(),
        dash = dash,
        x = projection::x,
    )
}

/** Five hairline graduations through `[top, bottom]`. */
internal fun DrawScope.drawGraticule(top: Float, bottom: Float, color: Color) {
    for (i in 0..4) {
        val line = top + i * (bottom - top - 1) / 4
        drawLine(color, Offset(0f, line), Offset(size.width, line), 1f)
    }
}

/** Explicit missing-data hatch over `[left, right] x [top, bottom]`: a recessed field with 6 dp diagonal rules. */
internal fun DrawScope.drawGapHatch(left: Float, right: Float, top: Float, bottom: Float, colors: GooseTokens) {
    if (right <= left || bottom <= top) return
    clipRect(left = left, top = top, right = right, bottom = bottom) {
        drawRect(colors.coreField, Offset(left, top), Size(right - left, bottom - top))
        val height = bottom - top
        val spacing = 6.dp.toPx()
        var line = left - height
        while (line < right) {
            drawLine(colors.coreMark, Offset(line, bottom), Offset(line + height, top), 1f)
            line += spacing
        }
    }
}

/** The stage-steps trace ([CompositeLaneSpec.Kind.StageSteps]): a 5 dp plateau per reading joined by elbows. */
internal fun DrawScope.drawStageSteps(samples: List<PlotSpec.Sample>, color: Color, x: (Long) -> Float, y: (Double) -> Float) {
    var previous: Offset? = null
    val stageHeight = 5.dp.toPx()
    for (sample in samples) {
        val point = sample.value?.let { Offset(x(sample.epochMs), y(it)) }
        if (point != null) previous?.let {
            drawRect(color, Offset(it.x, it.y - stageHeight / 2), Size((point.x - it.x).coerceAtLeast(0f), stageHeight))
            drawLine(color, Offset(point.x, it.y), point, 1f)
        }
        previous = point
    }
}

/** Stage ink by depth: awake, REM, light, deep, each a distinct value step as well as a hue. */
internal fun GooseTokens.stageInk(level: Int): Color = when (level) {
    0 -> stageAwake
    1 -> stageRem
    2 -> stageLight
    else -> stageDeep
}

/**
 * Full-height rounded stage blocks. A reading holds its stage until the next sample; a null reading ends the block,
 * so missing time is left open for the gap hatch.
 */
internal fun DrawScope.drawStageBlocks(samples: List<PlotSpec.Sample>, frame: LaneFrame, colors: GooseTokens, rangeEnd: Long, x: (Long) -> Float) {
    val radius = CornerRadius(3.dp.toPx())
    val inset = 1.dp.toPx()
    samples.forEachIndexed { index, sample ->
        val level = sample.value?.takeIf { it.isFinite() }?.toInt() ?: return@forEachIndexed
        val end = samples.getOrNull(index + 1)?.epochMs ?: rangeEnd
        val left = x(sample.epochMs)
        val width = (x(end) - left - inset).coerceAtLeast(1f)
        drawRoundRect(colors.stageInk(level), Offset(left, frame.top), Size(width, frame.height), radius)
    }
}

/** Draws a [CompositeScene]: the lanes, their labels, the vertical markers and the ruler. */
internal fun DrawScope.drawCompositeScene(spec: CompositePlotSpec, layout: CompositeLayout, scene: CompositeScene, colors: GooseTokens) {
    scene.lanes.forEach { it(this) }
    // Labels sit in each lane's own header strip, above its curve rect, so no trace crosses them.
    scene.laneLabels.forEach { (top, label) -> drawText(label, topLeft = Offset(0f, top)) }
    // A plot that keeps its room with no reading still marks its instants (a clock change, a workout) across that room.
    val blank = layout.lanes.isEmpty() && spec.keepsEmptyHeight && !spec.domain.isEmpty()
    if (layout.lanes.isNotEmpty() || blank) {
        val bottom = if (blank) layout.rulerTop else layout.plotBottom
        val railTop = if (layout.railBottom > 0f) 0f else layout.plotTop + 2.dp.toPx()
        drawVerticalMarkers(spec.markers, spec.domain, colors, scene.markerLabels, scene.dash, layout.plotTop, bottom, railTop, scene.x)
    }
    if (spec.showsRuler) drawRuler(scene.ticks, layout.rulerTop, scene.rulerLabels, colors)
}
