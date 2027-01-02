package com.noop.ui.designsystem

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.components.GoosePlotLabels
import kotlin.math.ceil

/** One colored span on a biological-day sleep ribbon (`[0f, 1f]`). */
data class BiologicalRibbonSegment(
    val startFraction: Float,
    val endFraction: Float,
    val color: Color,
)

/**
 * 7-day Food Week bar chart with explicit left Y-axis gutter (`0`, mid, max), optional dashed
 * target line, and X-axis date ticks. Kept inside `designsystem/` so feature screens contain zero
 * `Canvas` allocations or off-grid literals.
 */
@Composable
fun GooseFoodWeekBarChart(
    values: List<Double?>,
    xLabels: List<Pair<Int, String>>,
    targetLineVal: Double?,
    burnOnly: Boolean,
    selectedIndex: Int?,
    spokenDescription: String,
    formatKcal: (Double) -> String,
    onSelectIndex: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val measurer = rememberTextMeasurer()
    val maxRaw = maxOf(values.filterNotNull().maxOrNull() ?: 0.0, targetLineVal ?: 0.0, 100.0)
    val yStep = when {
        maxRaw <= 1200.0 -> 600.0
        maxRaw <= 2400.0 -> 1200.0
        maxRaw <= 3000.0 -> 1500.0
        maxRaw <= 4000.0 -> 2000.0
        else -> ceil(maxRaw / 2.0 / 500.0) * 500.0
    }
    val yMax = yStep * 2.0
    val barInk = if (burnOnly) tokens.contentSecondary else tokens.signalStrain
    val tickStyle = GooseType.DiagnosticsMono.copy(color = tokens.coreInkTertiary)
    val xLabelStyle = GooseType.DiagnosticsMono.copy(color = tokens.contentSecondary)

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(152.dp)
            .semantics { contentDescription = spokenDescription }
            .pointerInput(values, targetLineVal, burnOnly) {
                detectTapGestures { offset ->
                    val chartLeftPx = 48.dp.toPx()
                    val chartRightPx = (size.width - 10.dp.toPx()).coerceAtLeast(chartLeftPx + 1f)
                    val frac = ((offset.x - chartLeftPx) / (chartRightPx - chartLeftPx)).coerceIn(0f, 0.9999f)
                    onSelectIndex((frac * 7f).toInt().coerceIn(0, 6))
                }
            },
    ) {
        val yAxisWidth = 40.dp.toPx()
        val chartLeft = yAxisWidth + 8.dp.toPx()
        val chartRight = (size.width - 10.dp.toPx()).coerceAtLeast(chartLeft + 1f)
        val chartTop = 10.dp.toPx()
        val chartBottom = (size.height - 24.dp.toPx()).coerceAtLeast(chartTop + 1f)
        val chartHeight = chartBottom - chartTop
        val plotWidth = chartRight - chartLeft
        val slotWidth = plotWidth / 7f
        val barWidth = (slotWidth * 0.56f).coerceIn(8.dp.toPx(), 24.dp.toPx())
        val corner = CornerRadius(3.dp.toPx(), 3.dp.toPx())

        fun yOf(v: Double): Float = chartBottom - ((v / yMax).coerceIn(0.0, 1.0) * chartHeight).toFloat()

        listOf(0.0, yStep, yMax).forEach { tick ->
            val y = yOf(tick)
            drawLine(tokens.coreDivider, Offset(chartLeft, y), Offset(chartRight, y), strokeWidth = 1.dp.toPx())
            val label = measurer.measure(formatKcal(tick), tickStyle, softWrap = false)
            drawText(
                label,
                topLeft = Offset(
                    (yAxisWidth - label.size.width).coerceAtLeast(0f),
                    (y - label.size.height / 2f).coerceIn(0f, size.height - label.size.height),
                ),
            )
        }

        values.forEachIndexed { idx, value ->
            val v = value ?: return@forEachIndexed
            if (v <= 0.0) return@forEachIndexed
            val cx = chartLeft + (idx + 0.5f) * slotWidth
            val barLeft = cx - barWidth / 2f
            val barTop = yOf(v)
            val barHeight = (chartBottom - barTop).coerceAtLeast(1f)
            val isActive = selectedIndex == null || selectedIndex == idx
            drawRoundRect(
                color = if (isActive) barInk else barInk.copy(alpha = 0.72f),
                topLeft = Offset(barLeft, barTop),
                size = Size(barWidth, barHeight),
                cornerRadius = corner,
            )
        }

        if (targetLineVal != null) {
            val ty = yOf(targetLineVal)
            drawLine(
                color = tokens.contentSecondary.copy(alpha = 0.88f),
                start = Offset(chartLeft, ty),
                end = Offset(chartRight, ty),
                strokeWidth = 1.25.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx())),
            )
        }

        xLabels.forEach { (idx, text) ->
            val cx = chartLeft + (idx + 0.5f) * slotWidth
            val layout = measurer.measure(text, xLabelStyle, softWrap = false)
            val x = (cx - layout.size.width / 2f).coerceIn(chartLeft - 6.dp.toPx(), size.width - layout.size.width)
            drawText(layout, topLeft = Offset(x, chartBottom + 6.dp.toPx()))
        }
    }
}

/**
 * Single-source-of-truth `-3..+3` ruler and slider bar for Healthspan delta years.
 * Computes `frac = ((deltaYears + 3f) / 6f).coerceIn(0f, 1f)` ONCE so the yellow numeric callout,
 * vertical tick mark, slider fill, and downward triangle thumb share the exact same X coordinate.
 */
@Composable
fun GooseHealthspanDeltaRuler(
    deltaYears: Float?,
    calloutText: String?,
    spoken: String,
    modifier: Modifier = Modifier,
) {
    val colors = GooseTheme.colors
    val measurer = rememberTextMeasurer()
    val frac = deltaYears?.takeIf { it.isFinite() }?.let { ((it + 3f) / 6f).coerceIn(0f, 1f) }
    val edgeStyle = GooseType.Caption.copy(color = colors.coreMeta)
    val calloutStyle = GooseType.AxisTabular.copy(color = colors.coreIndex, fontWeight = FontWeight.SemiBold)

    Canvas(
        modifier = modifier
            .height(68.dp)
            .semantics { contentDescription = spoken },
    ) {
        val trackStart = 10.dp.toPx()
        val trackWidth = (size.width - 2f * trackStart).coerceAtLeast(1f)
        val markerX = frac?.let { trackStart + it * trackWidth }
        val zeroX = trackStart + 0.5f * trackWidth

        val minLayout = measurer.measure("\u22123", edgeStyle, softWrap = false)
        val maxLayout = measurer.measure("+3", edgeStyle, softWrap = false)
        drawText(minLayout, topLeft = Offset(0f, 0f))
        drawText(maxLayout, topLeft = Offset((size.width - maxLayout.size.width).coerceAtLeast(0f), 0f))

        if (calloutText != null && markerX != null) {
            val valLayout = measurer.measure(calloutText, calloutStyle, softWrap = false)
            val minCalloutX = minLayout.size.width + 6.dp.toPx()
            val maxCalloutX = (size.width - maxLayout.size.width - valLayout.size.width - 6.dp.toPx()).coerceAtLeast(minCalloutX)
            val calloutX = (markerX - valLayout.size.width / 2f).coerceIn(minCalloutX, maxCalloutX)
            drawText(valLayout, topLeft = Offset(calloutX, 0f))
        } else {
            val calLayout = measurer.measure("Calibrating", edgeStyle, softWrap = false)
            drawText(calLayout, topLeft = Offset((size.width - calLayout.size.width) / 2f, 0f))
        }

        val tickCy = 32.dp.toPx()
        val ticks = 30
        for (i in 0..ticks) {
            val tx = trackStart + trackWidth * (i.toFloat() / ticks.toFloat())
            val isLit = markerX != null && tx in minOf(markerX, zeroX)..maxOf(markerX, zeroX) && i != 15
            val half = when {
                i == 15 -> 11.dp.toPx()
                isLit || i % 5 == 0 -> 8.dp.toPx()
                else -> 4.dp.toPx()
            }
            val color = when {
                isLit -> colors.coreIndex.copy(alpha = 0.55f)
                i == 15 -> colors.contentSecondary
                else -> colors.coreMeta
            }
            drawLine(color, Offset(tx, tickCy - half), Offset(tx, tickCy + half), strokeWidth = 1.dp.toPx())
        }

        if (markerX != null) {
            val activeHalf = 12.dp.toPx()
            drawLine(
                color = colors.coreIndex,
                start = Offset(markerX, tickCy - activeHalf),
                end = Offset(markerX, tickCy + activeHalf),
                strokeWidth = 2.dp.toPx(),
            )
        }

        val barY = 56.dp.toPx()
        drawLine(
            color = colors.coreMeta,
            start = Offset(trackStart, barY),
            end = Offset(trackStart + trackWidth, barY),
            strokeWidth = 4.dp.toPx(),
            cap = StrokeCap.Round,
        )
        if (markerX != null) {
            drawLine(
                color = colors.coreIndex,
                start = Offset(trackStart, barY),
                end = Offset(markerX, barY),
                strokeWidth = 4.dp.toPx(),
                cap = StrokeCap.Round,
            )
            val thumb = Path().apply {
                moveTo(markerX, barY + 5.dp.toPx())
                lineTo(markerX - 7.dp.toPx(), barY - 7.dp.toPx())
                lineTo(markerX + 7.dp.toPx(), barY - 7.dp.toPx())
                close()
            }
            drawPath(thumb, colors.coreIndex)
        }
    }
}

/** Compact biological-day (`04:00–04:00`) sleep stages & meals ribbon with optional hatched gap. */
@Composable
fun GooseBiologicalDayRibbon(
    sleepSegments: List<BiologicalRibbonSegment>,
    mealHourOffsets: List<Float>,
    cutoffFraction: Float,
    hasGap: Boolean,
    modifier: Modifier = Modifier,
    gapEndFraction: Float = 1f,
) {
    val tokens = GooseTheme.tokens
    Canvas(modifier.fillMaxWidth().height(42.dp)) {
        val w = size.width
        val sleepRowY = 4.dp.toPx()
        val mealRowY = 25.dp.toPx()
        val rowH = 12.dp.toPx()
        val gapX = w * cutoffFraction
        drawRoundRect(tokens.borderGraticuleFaint.copy(alpha = 0.35f), Offset(0f, sleepRowY), Size(gapX, rowH), CornerRadius(3.dp.toPx()))
        sleepSegments.forEach { seg ->
            val s = seg.startFraction.coerceIn(0f, cutoffFraction)
            val e = seg.endFraction.coerceIn(s, cutoffFraction)
            if (e > s) {
                drawRoundRect(seg.color, Offset(w * s, sleepRowY), Size((w * (e - s)).coerceAtLeast(3.dp.toPx()), rowH), CornerRadius(2.dp.toPx()))
            }
        }
        drawLine(tokens.borderGraticuleFaint.copy(alpha = 0.5f), Offset(0f, mealRowY + 6.dp.toPx()), Offset(gapX, mealRowY + 6.dp.toPx()), 1.dp.toPx())
        mealHourOffsets.forEach { hr ->
            val mx = w * (hr / 24f).coerceIn(0f, cutoffFraction)
            drawCircle(tokens.sigCaffeine, radius = 4.dp.toPx(), center = Offset(mx, mealRowY + 6.dp.toPx()))
        }
        if (hasGap) {
            val gapEndX = (w * gapEndFraction.coerceIn(cutoffFraction, 1f))
            clipRect(gapX, 0f, gapEndX, size.height) {
                drawRect(tokens.sigCaffeine.copy(alpha = 0.10f), Offset(gapX, 0f), Size((gapEndX - gapX).coerceAtLeast(0f), size.height))
                val step = 5.dp.toPx()
                var hx = gapX - size.height
                while (hx <= gapEndX + size.height) {
                    drawLine(tokens.sigCaffeine.copy(alpha = 0.42f), Offset(hx, size.height), Offset(hx + size.height, 0f), 1.dp.toPx())
                    hx += step
                }
            }
            drawLine(tokens.sigCrimson, Offset(gapX, 0f), Offset(gapX, size.height), 1.4.dp.toPx())
        }
    }
}

/** 60-minute R-R transport viewport ruler with cutoff marker and hatched off-wrist gap. */
@Composable
fun GooseRrTransportRuler(
    vpStartLabel: String,
    vpMidLabel: String,
    vpEndLabel: String,
    modifier: Modifier = Modifier,
    cutoffFraction: Float = 50f / 60f,
) {
    val tokens = GooseTheme.tokens
    val measurer = rememberTextMeasurer()
    Canvas(modifier.fillMaxWidth().height(54.dp).semantics {
        contentDescription = "R-R window $vpStartLabel – $vpEndLabel"
    }) {
        val w = size.width
        val railY = size.height * 0.42f
        val cutFrac = cutoffFraction.coerceIn(0f, 1f)
        val cutX = w * cutFrac
        drawLine(tokens.sigMint, Offset(0f, railY), Offset(cutX, railY), 3.dp.toPx())
        if (cutFrac < 0.99f) {
            clipRect(cutX, 0f, w, size.height * 0.66f) {
                drawRect(tokens.sigCaffeine.copy(alpha = 0.12f), Offset(cutX, 0f), Size(w - cutX, size.height * 0.66f))
                val step = 5.dp.toPx()
                var hx = cutX - size.height
                while (hx <= w + size.height) {
                    drawLine(tokens.sigCaffeine.copy(alpha = 0.48f), Offset(hx, size.height * 0.66f), Offset(hx + size.height, 0f), 1.dp.toPx())
                    hx += step
                }
            }
            drawLine(tokens.sigCrimson, Offset(cutX, 0f), Offset(cutX, size.height * 0.68f), 1.8.dp.toPx())
        }
        // Last capture has its own row. The ruler always labels the full window.
        val labels = listOf(vpStartLabel, vpMidLabel, vpEndLabel).map {
            measurer.measure(it, GooseType.DiagnosticsMono.copy(color = tokens.coreInkTertiary), softWrap = false)
        }
        val lefts = GoosePlotLabels.ticks(w, 0f, 8.dp.toPx(), listOf(0f, w / 2, w), labels.map { it.size.width.toFloat() })
        lefts.forEachIndexed { index, left ->
            val label = labels[index]
            if (left != null) drawText(label, topLeft = Offset(left, size.height - label.size.height))
        }
    }
}

/**
 * Core-21 ruled IQR personal range track for Health Monitor vital rows.
 * Renders a full-width recessed track across `[axisMin, axisMax]`, subtle ruler tick marks,
 * a translucent shaded personal/population IQR window rectangle, an optional center reference
 * tick/label (e.g., `0.0` for skin temperature delta), a bright circular current-value pin with
 * halo positioned strictly at `valueFraction`, and explicit flanking numeric axis bounds.
 */
@Composable
fun GooseVitalRangeBullet(
    bandStartFraction: Float?,
    bandEndFraction: Float?,
    valueFraction: Float?,
    signal: Signal,
    minLabel: String,
    maxLabel: String,
    spoken: String,
    modifier: Modifier = Modifier,
    centerFraction: Float? = null,
    centerLabel: String? = null,
    isPopulation: Boolean = false,
) {
    val tokens = GooseTheme.tokens
    val measurer = rememberTextMeasurer()
    val accent = tokens.signal(signal)
    val labelStyle = GooseType.Coordinate.copy(
        color = tokens.coreInkTertiary.copy(alpha = 0.84f),
        fontFeatureSettings = "tnum",
    )
    val centerStyle = GooseType.Coordinate.copy(
        color = tokens.contentSecondary.copy(alpha = 0.72f),
        fontFeatureSettings = "tnum",
    )

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(34.dp)
            .semantics { contentDescription = spoken },
    ) {
        val inset = 7.dp.toPx()
        val trackW = (size.width - 2f * inset).coerceAtLeast(1f)
        val trackH = 8.dp.toPx()
        val trackCenterY = 10.dp.toPx()
        val trackTop = trackCenterY - trackH / 2f
        val trackRadius = CornerRadius(trackH / 2f, trackH / 2f)

        fun xOf(fraction: Float): Float = inset + fraction.coerceIn(0f, 1f) * trackW

        // 1. Full-width recessed track spanning the expanded physiological axis.
        drawRoundRect(
            color = tokens.contentPrimary.copy(alpha = 0.08f),
            topLeft = Offset(inset, trackTop),
            size = Size(trackW, trackH),
            cornerRadius = trackRadius,
        )
        drawRoundRect(
            color = tokens.contentPrimary.copy(alpha = 0.12f),
            topLeft = Offset(inset, trackTop),
            size = Size(trackW, trackH),
            cornerRadius = trackRadius,
            style = Stroke(width = 0.75.dp.toPx()),
        )

        // 2. Shaded personal IQR (or population) window rectangle with crisp edge caps.
        if (bandStartFraction != null && bandEndFraction != null &&
            bandStartFraction.isFinite() && bandEndFraction.isFinite()
        ) {
            val bx1 = xOf(bandStartFraction)
            val bx2 = xOf(bandEndFraction.coerceAtLeast(bandStartFraction))
            val bw = (bx2 - bx1).coerceAtLeast(4.dp.toPx())
            val bandFillAlpha = if (isPopulation) 0.18f else 0.24f
            val bandStrokeAlpha = if (isPopulation) 0.42f else 0.56f
            val bandRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx())
            drawRoundRect(
                color = accent.copy(alpha = bandFillAlpha),
                topLeft = Offset(bx1, trackTop),
                size = Size(bw, trackH),
                cornerRadius = bandRadius,
            )
            drawRoundRect(
                color = accent.copy(alpha = bandStrokeAlpha),
                topLeft = Offset(bx1, trackTop),
                size = Size(bw, trackH),
                cornerRadius = bandRadius,
                style = Stroke(
                    width = 1.dp.toPx(),
                    pathEffect = if (isPopulation) {
                        PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 2.5.dp.toPx()))
                    } else {
                        null
                    },
                ),
            )
            // Vertical end-cap ticks framing the IQR band.
            val capPad = 2.dp.toPx()
            val capColor = accent.copy(alpha = if (isPopulation) 0.55f else 0.78f)
            drawLine(capColor, Offset(bx1, trackTop - capPad), Offset(bx1, trackTop + trackH + capPad), strokeWidth = 1.25.dp.toPx())
            drawLine(capColor, Offset(bx2, trackTop - capPad), Offset(bx2, trackTop + trackH + capPad), strokeWidth = 1.25.dp.toPx())
        }

        // 3. Subtle ruler ticks along the axis baseline.
        val tickTop = trackTop + trackH + 1.5.dp.toPx()
        val tickCount = 8
        for (i in 0..tickCount) {
            val tx = xOf(i.toFloat() / tickCount.toFloat())
            val tickLen = when {
                i % 4 == 0 -> 4.dp.toPx()
                i % 2 == 0 -> 3.dp.toPx()
                else -> 2.dp.toPx()
            }
            val tickAlpha = if (i % 4 == 0) 0.62f else 0.34f
            drawLine(
                color = tokens.coreInkTertiary.copy(alpha = tickAlpha),
                start = Offset(tx, tickTop),
                end = Offset(tx, tickTop + tickLen),
                strokeWidth = 1.dp.toPx(),
            )
        }

        // Optional center reference hairline inside the track (e.g. `0.0` for skin temp delta).
        if (centerFraction != null && centerFraction.isFinite()) {
            val cx = xOf(centerFraction)
            drawLine(
                color = tokens.contentPrimary.copy(alpha = 0.42f),
                start = Offset(cx, trackTop - 1.5.dp.toPx()),
                end = Offset(cx, trackTop + trackH + 1.5.dp.toPx()),
                strokeWidth = 1.dp.toPx(),
            )
        }

        // 4. Bright circular current-value pin with subtle halo at exact valueFraction.
        if (valueFraction != null && valueFraction.isFinite()) {
            val px = xOf(valueFraction)
            val center = Offset(px, trackCenterY)
            drawCircle(accent.copy(alpha = 0.24f), radius = 7.dp.toPx(), center = center)
            drawCircle(tokens.surfaceVoid.copy(alpha = 0.92f), radius = 4.8.dp.toPx(), center = center)
            drawCircle(accent, radius = 3.6.dp.toPx(), center = center)
            drawCircle(tokens.contentPrimary.copy(alpha = 0.85f), radius = 1.2.dp.toPx(), center = center)
        }

        // 5. Explicit flanking numeric axis labels underneath the ruler.
        val labelY = tickTop + 4.5.dp.toPx()
        val minLayout = measurer.measure(minLabel, labelStyle, softWrap = false)
        val maxLayout = measurer.measure(maxLabel, labelStyle, softWrap = false)
        drawText(minLayout, topLeft = Offset(0f, labelY))
        drawText(maxLayout, topLeft = Offset((size.width - maxLayout.size.width).coerceAtLeast(0f), labelY))

        if (centerLabel != null && centerFraction != null && centerFraction.isFinite()) {
            val cLayout = measurer.measure(centerLabel, centerStyle, softWrap = false)
            val cx = (xOf(centerFraction) - cLayout.size.width / 2f)
            val minClear = minLayout.size.width + 8.dp.toPx()
            val maxClear = size.width - maxLayout.size.width - cLayout.size.width - 8.dp.toPx()
            if (cx >= minClear && cx <= maxClear) {
                drawText(cLayout, topLeft = Offset(cx, labelY))
            }
        }
    }
}
