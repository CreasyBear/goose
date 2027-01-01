package com.noop.ui.designsystem.instruments

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType

/** One night trace aligned to sleep onset (`0h`). `x` is relative hours (`-3..+8`), `y` is bpm. */
@Immutable
data class AlignedNightTraceSpec(
    val id: String,
    val points: List<Pair<Float, Float?>>,
)

/** HR nadir marker rendered with a glowing yellow `#FFDA69` ring and obsidian pill chip. */
@Immutable
data class AlignedNadirSpec(
    val hourOffset: Float,
    val bpm: Float,
    val label: String,
)

/** Pure immutable spec for Core-21 Instrument 4A — **GooseAlignedNightsPlot**. */
@Immutable
data class AlignedNightsSpec(
    val id: String,
    val spoken: String,
    val historicalNights: List<AlignedNightTraceSpec>,
    val latestNight: AlignedNightTraceSpec?,
    val nadir: AlignedNadirSpec? = null,
    val minHour: Float = -3f,
    val maxHour: Float = 8f,
    val minBpm: Float = 40f,
    val maxBpm: Float = 85f,
    val yTicks: List<Int> = listOf(40, 55, 70, 85),
    val minHourLabel: String = "-3h",
    val onsetLabel: String = "0h",
    val maxHourLabel: String = "+8h",
    val height: Dp = 216.dp,
    val fullBleed: Boolean = false,
)

/**
 * Core-21 Instrument 4A — **GooseAlignedNightsPlot**.
 * `s24v2` 21-night luminous periwinkle spaghetti fan + crisp `#ECEFF3` latest-night trace +
 * glowing `#FFDA69` HR nadir ring and obsidian pill chip (`-3h / 0h / +8h` cleanly inset).
 */
@Composable
fun GooseAlignedNightsPlot(
    spec: AlignedNightsSpec,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val measurer = rememberTextMeasurer()

    Core21GraphWell(
        modifier = modifier
            .fillMaxWidth()
            .height(spec.height)
            .clearAndSetSemantics { contentDescription = spec.spoken },
        fullBleed = spec.fullBleed,
        recessed = true,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val padL = 16.dp.toPx()
            val padR = 40.dp.toPx()
            val padT = 26.dp.toPx()
            val hasNadirChip = spec.nadir?.label?.isNotBlank() == true
            val padB = if (hasNadirChip) 34.dp.toPx() else 26.dp.toPx()
            val pw = (size.width - padL - padR).coerceAtLeast(1f)
            val ph = (size.height - padT - padB).coerceAtLeast(1f)
            val xSpan = (spec.maxHour - spec.minHour).takeIf { it > 0f } ?: 1f
            val ySpan = (spec.maxBpm - spec.minBpm).takeIf { it > 0f } ?: 1f

            fun xOf(hr: Float) = padL + ((hr - spec.minHour) / xSpan).coerceIn(0f, 1f) * pw
            fun yOf(bpm: Float) = padT + ph - ((bpm - spec.minBpm) / ySpan).coerceIn(0f, 1f) * ph

            // Y-axis unit label ("bpm") cleanly above top tick
            val unitL = measurer.measure("bpm", GooseType.Coordinate.copy(color = tokens.coreInkTertiary), softWrap = false)
            drawText(unitL, topLeft = Offset(size.width - padR + 6.dp.toPx(), 2.dp.toPx()))

            // Horizontal BPM rules + right-axis labels
            spec.yTicks.forEach { bpm ->
                val y = yOf(bpm.toFloat())
                drawLine(tokens.borderGraticuleFaint, Offset(padL, y), Offset(size.width - padR, y), 1.dp.toPx())
                val tl = measurer.measure(bpm.toString(), GooseType.AxisTabular.copy(color = tokens.coreInkTertiary), softWrap = false)
                drawText(tl, topLeft = Offset(size.width - padR + 6.dp.toPx(), y - tl.size.height / 2f))
            }

            // 0h sleep-onset dashed rail + subtle top label so bottom "0h" centers cleanly under rail
            val x0 = xOf(0f)
            val dash = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx()))
            drawLine(
                color = tokens.sigSleep.copy(alpha = 0.72f),
                start = Offset(x0, padT),
                end = Offset(x0, padT + ph),
                strokeWidth = 1.2.dp.toPx(),
                pathEffect = dash,
            )
            val onsetTopL = measurer.measure("Sleep onset", GooseType.Coordinate.copy(color = tokens.sigSleep.copy(alpha = 0.85f), fontWeight = FontWeight.Medium), softWrap = false)
            drawText(onsetTopL, topLeft = Offset((x0 - onsetTopL.size.width / 2f).coerceIn(padL, (size.width - padR - onsetTopL.size.width).coerceAtLeast(padL)), 2.dp.toPx()))

            // 21-night luminous periwinkle spaghetti fan (broken honestly on nulls)
            spec.historicalNights.forEach { night ->
                val pts = night.points.map { (h, bpm) -> xOf(h) to bpm?.let(::yOf) }
                buildHonestSegments(pts).forEach { seg ->
                    if (seg.size >= 2) {
                        drawPath(
                            path = smoothAlignedPath(seg),
                            color = tokens.sigSleep.copy(alpha = 0.20f),
                            style = Stroke(width = 1.05.dp.toPx(), cap = StrokeCap.Round),
                        )
                    }
                }
            }

            // Latest night smooth V-trough #ECEFF3 trace
            spec.latestNight?.let { latest ->
                val pts = latest.points.map { (h, bpm) -> xOf(h) to bpm?.let(::yOf) }
                buildHonestSegments(pts).forEach { seg ->
                    if (seg.size >= 2) {
                        drawPhosphorPath(
                            path = smoothAlignedPath(seg),
                            color = tokens.contentPrimary,
                            coreWidthPx = 2.dp.toPx(),
                            haloWidthPx = 4.5.dp.toPx(),
                            tightGlowWidthPx = 2.8.dp.toPx(),
                        )
                    }
                }
            }

            // Glowing yellow #FFDA69 HR Nadir ring + obsidian pill chip cleanly BELOW the dot
            spec.nadir?.let { nadir ->
                val nx = xOf(nadir.hourOffset)
                val ny = yOf(nadir.bpm)
                drawCircle(tokens.sigYellow.copy(alpha = 0.26f), radius = 9.dp.toPx(), center = Offset(nx, ny))
                drawCircle(tokens.coreRecess, radius = 5.dp.toPx(), center = Offset(nx, ny))
                drawCircle(tokens.sigYellow, radius = 5.dp.toPx(), center = Offset(nx, ny), style = Stroke(2.2.dp.toPx()))
                if (nadir.label.isNotBlank()) {
                    val nl = measurer.measure(
                        nadir.label,
                        GooseType.AxisTabular.copy(color = tokens.sigYellow, fontWeight = FontWeight.SemiBold),
                        softWrap = false,
                    )
                    val chipW = nl.size.width + 12.dp.toPx()
                    val chipH = nl.size.height + 4.dp.toPx()
                    val chipX = (nx - chipW / 2f).coerceIn(padL, (size.width - padR - chipW).coerceAtLeast(padL))
                    val axisLimit = size.height - 20.dp.toPx() - chipH
                    val belowY = (ny + 10.dp.toPx()).coerceAtMost(axisLimit.coerceAtLeast(padT + 2.dp.toPx()))
                    drawRoundRect(tokens.coreRecess.copy(alpha = 0.94f), Offset(chipX, belowY), Size(chipW, chipH), CornerRadius(5.dp.toPx()))
                    drawRoundRect(tokens.sigYellow.copy(alpha = 0.45f), Offset(chipX, belowY), Size(chipW, chipH), CornerRadius(5.dp.toPx()), style = Stroke(0.9.dp.toPx()))
                    drawText(nl, topLeft = Offset(chipX + 6.dp.toPx(), belowY + 2.dp.toPx()))
                }
            }

            // Inset X-axis labels (-3h / 0h / +8h)
            val axisY = size.height - 17.dp.toPx()
            val minL = measurer.measure(spec.minHourLabel, GooseType.AxisTabular.copy(color = tokens.coreInkTertiary), softWrap = false)
            val onsetL = measurer.measure(spec.onsetLabel, GooseType.AxisTabular.copy(color = tokens.sigSleep, fontWeight = FontWeight.SemiBold), softWrap = false)
            val maxL = measurer.measure(spec.maxHourLabel, GooseType.AxisTabular.copy(color = tokens.coreInkTertiary), softWrap = false)
            drawText(minL, topLeft = Offset(padL, axisY))
            drawText(onsetL, topLeft = Offset((x0 - onsetL.size.width / 2f).coerceIn(padL + minL.size.width + 4.dp.toPx(), (size.width - padR - maxL.size.width - onsetL.size.width - 4.dp.toPx()).coerceAtLeast(padL)), axisY))
            drawText(maxL, topLeft = Offset((size.width - padR - maxL.size.width).coerceAtLeast(padL), axisY))
        }
    }
}

private fun smoothAlignedPath(points: List<Offset>): Path = Path().apply {
    if (points.isEmpty()) return@apply
    moveTo(points[0].x, points[0].y)
    if (points.size == 2) {
        lineTo(points[1].x, points[1].y)
        return@apply
    }
    for (i in 1 until points.size - 1) {
        val midX = (points[i].x + points[i + 1].x) * 0.5f
        val midY = (points[i].y + points[i + 1].y) * 0.5f
        quadraticBezierTo(points[i].x, points[i].y, midX, midY)
    }
    lineTo(points.last().x, points.last().y)
}
