package com.noop.ui.designsystem.instruments

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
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

/** Phase band across an 84-day program horizon (`ON`, `CYCLE_OFF`, `WASHOUT`). */
enum class ProgramPhaseKind { ON, CYCLE_OFF, WASHOUT }

@Immutable
data class ProgramPhaseBandSpec(
    val startDay: Float,
    val endDay: Float,
    val label: String,
    val kind: ProgramPhaseKind,
)

/** Restored or notable event dot on the 84-day titration sawtooth. */
@Immutable
data class ProgramHorizonMarkerSpec(
    val day: Float,
    val value: Float,
    val color: Color,
)

/** Pure immutable spec for Core-21 Instrument 5B — **GooseProgramHorizon**. */
@Immutable
data class ProgramHorizonSpec(
    val id: String,
    val spoken: String,
    val totalDays: Float = 84f,
    val nowDay: Float = 28f,
    val pastValues: List<Pair<Float, Float>>,
    val futureValues: List<Pair<Float, Float>>,
    val missedDipValues: List<Pair<Float, Float>> = emptyList(),
    val phaseBands: List<ProgramPhaseBandSpec> = emptyList(),
    val markers: List<ProgramHorizonMarkerSpec> = emptyList(),
    val curveColor: Color? = null,
    val startLabel: String = "",
    val centerLabel: String = "",
    val endLabel: String = "",
    val height: Dp = 128.dp,
    val fullBleed: Boolean = false,
)

/**
 * Core-21 Instrument 5B — **GooseProgramHorizon**.
 * 84-day glowing titration sawtooth: solid past, dashed future projection, dashed rose missed-slot dip,
 * translucent `ON / CYCLE_OFF / WASHOUT` phase bands, restored dot markers, and crimson `now` shaft.
 */
@Composable
fun GooseProgramHorizon(
    spec: ProgramHorizonSpec,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val measurer = rememberTextMeasurer()
    val strokeColor = spec.curveColor ?: tokens.sigSema

    Core21GraphWell(
        modifier = modifier
            .fillMaxWidth()
            .height(spec.height)
            .clearAndSetSemantics { contentDescription = spec.spoken },
        fullBleed = spec.fullBleed,
        recessed = true,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val total = spec.totalDays.coerceAtLeast(1f)
            val padL = 12.dp.toPx()
            val padR = 12.dp.toPx()
            val padT = 22.dp.toPx()
            val padB = 22.dp.toPx()
            val pw = (size.width - padL - padR).coerceAtLeast(1f)
            val ph = (size.height - padT - padB).coerceAtLeast(1f)

            val maxVal = (
                spec.pastValues.map { it.second } +
                    spec.futureValues.map { it.second } +
                    spec.missedDipValues.map { it.second } +
                    spec.markers.map { it.value }
                ).maxOrNull()?.takeIf { it > 0f }?.times(1.08f) ?: 1f

            fun xOf(d: Float) = padL + (d.coerceIn(0f, total) / total) * pw
            fun yOf(v: Float) = padT + ph - (v / maxVal).coerceIn(0f, 1f) * (ph - 6.dp.toPx())

            // ON / CYCLE_OFF / WASHOUT phase bands with collision-free label placement
            var prevLabelRight = padL - 100f
            spec.phaseBands.forEach { band ->
                val col = when (band.kind) {
                    ProgramPhaseKind.ON -> tokens.sigSema
                    ProgramPhaseKind.CYCLE_OFF -> tokens.sigCaffeine
                    ProgramPhaseKind.WASHOUT -> tokens.sigSleep
                }
                val alpha = if (band.kind == ProgramPhaseKind.ON) 0.08f else 0.12f
                val bx = xOf(band.startDay)
                val bw = (xOf(band.endDay) - bx).coerceAtLeast(0f)
                drawRect(col.copy(alpha = alpha), Offset(bx, padT), Size(bw, ph))
                if (band.label.isNotBlank() && bw >= 24.dp.toPx()) {
                    val style = GooseType.AxisTabular.copy(color = col, fontWeight = FontWeight.SemiBold)
                    var bl = measurer.measure(band.label, style, softWrap = false)
                    var tx = (bx + (bw - bl.size.width) / 2f).coerceIn(padL, (size.width - padR - bl.size.width).coerceAtLeast(padL))
                    if (tx < prevLabelRight + 8.dp.toPx() || bl.size.width > bw - 2.dp.toPx()) {
                        val compact = when (band.kind) {
                            ProgramPhaseKind.CYCLE_OFF -> "OFF"
                            ProgramPhaseKind.WASHOUT -> "WASH"
                            ProgramPhaseKind.ON -> "ON"
                        }
                        bl = measurer.measure(compact, style, softWrap = false)
                        tx = (bx + (bw - bl.size.width) / 2f).coerceIn(padL, (size.width - padR - bl.size.width).coerceAtLeast(padL))
                    }
                    if (tx >= prevLabelRight + 6.dp.toPx() && tx + bl.size.width <= size.width - padR + 1.dp.toPx()) {
                        drawText(bl, topLeft = Offset(tx, padT - bl.size.height - 3.dp.toPx()))
                        prevLabelRight = tx + bl.size.width
                    }
                }
            }

            // Missed-slot dip (dashed rose)
            if (spec.missedDipValues.size >= 2) {
                val dipPath = polylinePath(spec.missedDipValues.map { (d, v) -> Offset(xOf(d), yOf(v)) })
                drawPath(
                    path = dipPath,
                    color = tokens.sigDanger.copy(alpha = 0.88f),
                    style = Stroke(
                        width = 1.4.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx())),
                        cap = StrokeCap.Round,
                    ),
                )
            }

            // Past solid curve with phosphor glow
            if (spec.pastValues.size >= 2) {
                val pastPath = polylinePath(spec.pastValues.map { (d, v) -> Offset(xOf(d), yOf(v)) })
                drawPhosphorPath(pastPath, strokeColor, coreWidthPx = 2.dp.toPx(), haloWidthPx = 5.dp.toPx(), tightGlowWidthPx = 3.dp.toPx())
            }

            // Future dashed projection
            if (spec.futureValues.size >= 2) {
                val futPath = polylinePath(spec.futureValues.map { (d, v) -> Offset(xOf(d), yOf(v)) })
                drawPath(
                    path = futPath,
                    color = strokeColor.copy(alpha = 0.72f),
                    style = Stroke(
                        width = 1.6.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())),
                        cap = StrokeCap.Round,
                    ),
                )
            }

            // Crimson now vertical shaft
            drawVerticalShaft(xOf(spec.nowDay), padT, padT + ph, tokens.sigCrimson, dashed = false)

            // Restored / notable dot markers
            spec.markers.forEach { m ->
                val center = Offset(xOf(m.day), yOf(m.value))
                drawCircle(m.color, radius = 3.6.dp.toPx(), center = center)
                drawCircle(tokens.coreRecess, radius = 3.6.dp.toPx(), center = center, style = Stroke(1.2.dp.toPx()))
            }

            // Bottom X-axis labels
            val axisY = size.height - 16.dp.toPx()
            val labelGap = 8.dp.toPx()
            var startRight = padL
            if (spec.startLabel.isNotBlank()) {
                val sl = measurer.measure(spec.startLabel, GooseType.AxisTabular.copy(color = tokens.coreInkTertiary), softWrap = false)
                drawText(sl, topLeft = Offset(padL, axisY))
                startRight = padL + sl.size.width + labelGap
            }
            var endLeft = size.width - padR
            if (spec.endLabel.isNotBlank()) {
                val el = measurer.measure(spec.endLabel, GooseType.AxisTabular.copy(color = tokens.coreInkTertiary), softWrap = false)
                endLeft = (size.width - padR - el.size.width).coerceAtLeast(padL)
                drawText(el, topLeft = Offset(endLeft, axisY))
                endLeft = (endLeft - labelGap).coerceAtLeast(startRight)
            }
            if (spec.centerLabel.isNotBlank()) {
                val centerColor = if (spec.centerLabel.contains("miss", ignoreCase = true)) tokens.sigDanger else tokens.sigMint
                val cl = measurer.measure(spec.centerLabel, GooseType.AxisTabular.copy(color = centerColor, fontWeight = FontWeight.SemiBold), softWrap = false)
                val cx = if (spec.markers.size == 1) xOf(spec.markers.first().day) else xOf(spec.nowDay)
                val maxLeft = (endLeft - cl.size.width).coerceAtLeast(startRight)
                drawText(cl, topLeft = Offset((cx - cl.size.width / 2f).coerceIn(startRight, maxLeft), axisY))
            }
        }
    }
}
