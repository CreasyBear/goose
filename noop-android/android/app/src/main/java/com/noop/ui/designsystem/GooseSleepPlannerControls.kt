package com.noop.ui.designsystem

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp

/**
 * Core-21 24-hour Sleep Planner clock bezel with glowing bedtime-to-wake arc and
 * amber hatched 02:30–04:00 tail-gap overlay. Kept inside `designsystem/` to keep
 * feature packages (`ui/sleep/`) free of raw Canvas/Path/shape drawing.
 */
@Composable
fun GooseSleepClockRing(
    bedHour24: Float,
    wakeHour24: Float,
    bedText: String,
    wakeText: String,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val measurer = rememberTextMeasurer()
    fun angleOf(hr: Float): Float = ((hr - 12f) % 24f + 24f) % 24f * 15f - 90f
    fun sweepOf(s: Float, e: Float): Float = (((e - s) % 24f + 24f) % 24f * 15f).coerceIn(10f, 340f)
    Box(modifier, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val side = minOf(size.width, size.height)
            val cx = size.width * 0.5f
            val cy = size.height * 0.5f
            val rBezel = side * 0.44f
            val rArc = side * 0.39f
            drawCircle(tokens.coreRecess.copy(alpha = 0.7f), radius = rBezel, center = Offset(cx, cy))
            drawCircle(tokens.borderGraticuleFaint, radius = rBezel, center = Offset(cx, cy), style = Stroke(1.dp.toPx()))

            for (i in 0 until 96) {
                val deg = i * 3.75f - 90f
                val rad = Math.toRadians(deg.toDouble())
                val isMajor = i % 24 == 0
                val isHour = i % 4 == 0
                val len = (if (isMajor) 10f else if (isHour) 6f else 3f).dp.toPx()
                val col = when {
                    isMajor -> tokens.contentPrimary
                    isHour -> tokens.coreMeta.copy(alpha = 0.45f)
                    else -> tokens.coreInkTertiary.copy(alpha = 0.22f)
                }
                drawLine(
                    col,
                    Offset(cx + (rBezel * kotlin.math.cos(rad)).toFloat(), cy + (rBezel * kotlin.math.sin(rad)).toFloat()),
                    Offset(cx + ((rBezel - len) * kotlin.math.cos(rad)).toFloat(), cy + ((rBezel - len) * kotlin.math.sin(rad)).toFloat()),
                    strokeWidth = (if (isMajor) 1.5f else 0.9f).dp.toPx(),
                )
            }

            val labelR = rArc - 20.dp.toPx()
            listOf("12" to -90f, "18" to 0f, "00" to 90f, "06" to 180f).forEach { (txt, deg) ->
                val rad = Math.toRadians(deg.toDouble())
                val tl = measurer.measure(txt, GooseType.AxisTabular.copy(color = tokens.coreMeta), softWrap = false)
                drawText(
                    tl,
                    topLeft = Offset(
                        cx + (labelR * kotlin.math.cos(rad)).toFloat() - tl.size.width * 0.5f,
                        cy + (labelR * kotlin.math.sin(rad)).toFloat() - tl.size.height * 0.5f,
                    ),
                )
            }

            val startDeg = angleOf(bedHour24)
            val sweepDeg = sweepOf(bedHour24, wakeHour24)
            val tlArc = Offset(cx - rArc, cy - rArc)
            val szArc = Size(rArc * 2f, rArc * 2f)
            drawArc(tokens.sigSleep.copy(alpha = 0.22f), startDeg, sweepDeg, false, tlArc, szArc, style = Stroke(12.dp.toPx(), cap = StrokeCap.Round))
            drawArc(tokens.sigSleep.copy(alpha = 0.45f), startDeg, sweepDeg, false, tlArc, szArc, style = Stroke(7.dp.toPx(), cap = StrokeCap.Round))
            drawArc(tokens.sigSleep, startDeg, sweepDeg, false, tlArc, szArc, style = Stroke(3.6.dp.toPx(), cap = StrokeCap.Round))

            val bedRad = Math.toRadians(startDeg.toDouble())
            val bedPt = Offset(cx + (rArc * kotlin.math.cos(bedRad)).toFloat(), cy + (rArc * kotlin.math.sin(bedRad)).toFloat())
            drawCircle(tokens.coreRecess, radius = 6.dp.toPx(), center = bedPt)
            drawCircle(tokens.contentPrimary, radius = 5.5.dp.toPx(), center = bedPt, style = Stroke(2.dp.toPx()))
            val wakeRad = Math.toRadians((startDeg + sweepDeg).toDouble())
            val wakePt = Offset(cx + (rArc * kotlin.math.cos(wakeRad)).toFloat(), cy + (rArc * kotlin.math.sin(wakeRad)).toFloat())
            drawCircle(tokens.coreRecess, radius = 6.dp.toPx(), center = wakePt)
            drawCircle(tokens.sigOxygen, radius = 5.5.dp.toPx(), center = wakePt, style = Stroke(2.dp.toPx()))
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            CoreText("\u263E BEDTIME", size = 10, color = tokens.sigSleep, mono = true)
            GooseDotMatrixText(
                text = bedText,
                style = GooseType.HeroTile,
                color = tokens.contentPrimary,
                semanticText = "Bedtime $bedText",
            )
            CoreText("$bedText \u203A $wakeText", size = 11, color = tokens.coreMeta, mono = true)
        }
    }
}

/**
 * Core-21 horizontal vernier wake-time caliper with crimson center hairline and draggable ticks.
 */
@Composable
fun GooseSleepVernierCaliper(
    leftLabel: String,
    centerLabel: String,
    rightLabel: String,
    onStepMinutes: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val latestStep = androidx.compose.runtime.rememberUpdatedState(onStepMinutes)
    val shape = RoundedCornerShape(GooseRadius.coreField)
    Box(
        modifier
            .clip(shape)
            .background(tokens.coreRecess)
            .border(GooseSpacing.SurfaceHairlineWidth, tokens.borderGraticuleFaint, shape)
            .pointerInput(Unit) {
                var accum = 0f
                detectHorizontalDragGestures(onDragEnd = { accum = 0f }) { change, dragAmount ->
                    change.consume()
                    accum += dragAmount
                    if (kotlin.math.abs(accum) >= 18f) {
                        latestStep.value(if (accum > 0f) -5 else 5)
                        accum = 0f
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val count = 24
            val pad = 10.dp.toPx()
            val span = (size.width - pad * 2f).coerceAtLeast(1f)
            for (i in 0..count) {
                val x = pad + span * (i / count.toFloat())
                val isMajor = i % 4 == 0
                val len = (if (isMajor) 9f else 5f).dp.toPx()
                drawLine(tokens.coreInkTertiary.copy(alpha = if (isMajor) 0.55f else 0.30f), Offset(x, 0f), Offset(x, len), 1.dp.toPx())
                drawLine(tokens.coreInkTertiary.copy(alpha = if (isMajor) 0.55f else 0.30f), Offset(x, size.height - len), Offset(x, size.height), 1.dp.toPx())
            }
            val cx = size.width * 0.5f
            drawLine(tokens.sigCrimson, Offset(cx, 0f), Offset(cx, size.height), 1.6.dp.toPx())
            val topTri = Path().apply { moveTo(cx - 4.dp.toPx(), 0f); lineTo(cx + 4.dp.toPx(), 0f); lineTo(cx, 6.dp.toPx()); close() }
            val botTri = Path().apply { moveTo(cx - 4.dp.toPx(), size.height); lineTo(cx + 4.dp.toPx(), size.height); lineTo(cx, size.height - 6.dp.toPx()); close() }
            drawPath(topTri, tokens.sigCrimson)
            drawPath(botTri, tokens.sigCrimson)
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 18.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CoreText(leftLabel, size = 12, color = tokens.coreMeta, mono = true)
            Box(Modifier.background(tokens.coreRecess.copy(alpha = 0.85f)).padding(horizontal = 6.dp, vertical = 2.dp)) {
                CoreText(centerLabel, size = 13, weight = FontWeight.Bold, color = tokens.contentPrimary, mono = true)
            }
            CoreText(rightLabel, size = 12, color = tokens.coreMeta, mono = true)
        }
    }
}
