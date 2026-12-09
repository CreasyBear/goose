package com.noop.ui.designsystem

import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** One stage block of a [GooseHypnogram]: [start]..[end] as fractions of the night, on lane [lane] (0 is the top). */
@Immutable
data class GooseHypnogramSpan(val start: Float, val end: Float, val lane: Int, val color: Color)

internal const val HYPNOGRAM_PLOT_TAG = "goose_hypnogram_plot"
internal const val HYPNOGRAM_GUTTER_TAG = "goose_hypnogram_gutter"

/** The lane names sit in this column, left of the plot, so no bar or trace is ever drawn over them. */
val GooseHypnogramGutter = 56.dp

/** Top and height of [lane] among [laneCount] equal lanes in a plot [height] px tall. */
internal fun hypnogramLane(lane: Int, laneCount: Int, height: Float): Pair<Float, Float> {
    val h = height / laneCount.coerceAtLeast(1)
    return lane.coerceIn(0, (laneCount - 1).coerceAtLeast(0)) * h to h
}

/** The night fraction (0..1) under a touch at [x] px in a plot [width] px wide. */
internal fun hypnogramFraction(x: Float, width: Float): Float = if (width <= 0f) 0f else (x / width).coerceIn(0f, 1f)

/**
 * The one stepped-stage chart: each stage on its own lane, lane names in a left gutter, an optional trace over the
 * lanes (overnight heart rate, already scaled 0..1 with 1 at the top), an optional ring on one trace point, faint
 * [shaded] ranges for time that was not scored, stems for [marks], and the night's two ends under the plot.
 * A tap or a horizontal drag reports the night fraction through [onScrub]; [activeFraction] draws the cursor.
 */
@Composable
fun GooseHypnogram(
    lanes: List<String>,
    spans: List<GooseHypnogramSpan>,
    startLabel: String,
    endLabel: String,
    modifier: Modifier = Modifier,
    trace: List<List<Pair<Float, Float>>> = emptyList(),
    tracePoint: Pair<Float, Float>? = null,
    shaded: List<ClosedFloatingPointRange<Float>> = emptyList(),
    marks: List<Float> = emptyList(),
    activeFraction: Float? = null,
    onScrub: ((Float) -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    val scrub = rememberUpdatedState(onScrub)
    val static = remember(lanes.size, spans, trace, tracePoint, shaded, marks, tokens) {
        Modifier.drawWithCache {
            val paths = trace.filter { it.size >= 2 }.map { segment ->
                Path().apply {
                    segment.forEachIndexed { i, (x, y) ->
                        val px = x.coerceIn(0f, 1f) * size.width
                        val py = (1f - y.coerceIn(0f, 1f)) * size.height
                        if (i == 0) moveTo(px, py) else lineTo(px, py)
                    }
                }
            }
            val stroke = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            val hairline = 0.5.dp.toPx()
            onDrawBehind {
                shaded.forEach { r ->
                    val a = r.start.coerceIn(0f, 1f) * size.width
                    val b = r.endInclusive.coerceIn(0f, 1f) * size.width
                    if (b > a) drawRect(tokens.trackSubtle, Offset(a, 0f), Size(b - a, size.height))
                }
                for (lane in 1 until lanes.size) {
                    val y = hypnogramLane(lane, lanes.size, size.height).first
                    drawLine(tokens.borderHairline, Offset(0f, y), Offset(size.width, y), hairline)
                }
                val inset = 2.dp.toPx()
                spans.forEach { s ->
                    val (top, h) = hypnogramLane(s.lane, lanes.size, size.height)
                    val a = s.start.coerceIn(0f, 1f) * size.width
                    val b = s.end.coerceIn(0f, 1f) * size.width
                    if (b > a) drawRect(s.color, Offset(a, top + inset), Size(b - a, (h - inset * 2f).coerceAtLeast(1f)))
                }
                paths.forEach { drawPath(it, tokens.contentPrimary, style = stroke) }
                tracePoint?.let { (x, y) ->
                    val c = Offset(x.coerceIn(0f, 1f) * size.width, (1f - y.coerceIn(0f, 1f)) * size.height)
                    drawCircle(tokens.surfaceCanvas, 5.dp.toPx(), c)
                    drawCircle(tokens.contentPrimary, 3.5.dp.toPx(), c, style = Stroke(1.5.dp.toPx()))
                }
                marks.forEach { m ->
                    val x = m.coerceIn(0f, 1f) * size.width
                    drawLine(tokens.contentSecondary, Offset(x, size.height - 8.dp.toPx()), Offset(x, size.height), 1.dp.toPx())
                }
            }
        }
    }
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().weight(1f)) {
            Column(Modifier.width(GooseHypnogramGutter).fillMaxHeight().testTag(HYPNOGRAM_GUTTER_TAG)) {
                lanes.forEach { name ->
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                        Text(name, style = GooseType.Caption.copy(color = tokens.contentSecondary), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            Spacer(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .testTag(HYPNOGRAM_PLOT_TAG)
                    .pointerInput(Unit) { detectTapGestures { p -> scrub.value?.invoke(hypnogramFraction(p.x, size.width.toFloat())) } }
                    .pointerInput(Unit) {
                        detectHorizontalDragGestures { change, _ ->
                            change.consume()
                            scrub.value?.invoke(hypnogramFraction(change.position.x, size.width.toFloat()))
                        }
                    }
                    .then(static)
                    // The cursor is the only thing redrawn while scrubbing.
                    .drawBehind {
                        val f = activeFraction ?: return@drawBehind
                        val x = f.coerceIn(0f, 1f) * size.width
                        drawLine(tokens.chartCrosshair, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                    },
            )
        }
        Row(Modifier.fillMaxWidth().padding(start = GooseHypnogramGutter, top = GooseSpacing.S4)) {
            Text(startLabel, Modifier.weight(1f), style = GooseType.Caption.copy(color = tokens.contentTertiary), maxLines = 1)
            Text(endLabel, style = GooseType.Caption.copy(color = tokens.contentTertiary), maxLines = 1)
        }
    }
}
