package com.noop.ui.designsystem

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas as RasterCanvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.noop.ui.GooseDesignHost
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

data class BoundWidget(val snapshot: WidgetSpec.Snapshot?, val label: String, val intentIds: List<String>)

fun WidgetSpec.bind(): BoundWidget {
    if (locked || hideCompounds) return BoundWidget(null, privateLabel, emptyList())
    if (family == WidgetSpec.Family.Gallery || snapshot == null) return BoundWidget(null, emptyLabel, emptyList())
    return BoundWidget(snapshot, snapshot.spoken, intentIds)
}

private fun WidgetSpec.palette(base: GooseTokens): GooseTokens {
    val ink = base.contentPrimary
    val accent = base.signal(snapshot?.signal ?: Signal.Neutral)
    return when (rendering) {
        WidgetSpec.Rendering.FullColor -> base
        WidgetSpec.Rendering.Accented -> base.copy(
            signalRecoveryHigh = accent, signalSleep = accent, signalPkCaffeine = accent,
            core21 = base.core21.copy(coreFocus = accent, coreIndex = accent, coreDanger = accent),
        )
        WidgetSpec.Rendering.Vibrant -> {
            val neutral = lerp(base.coreMeta, ink, .45f)
            base.copy(
                signalRecoveryHigh = neutral, signalSleep = neutral, signalPkCaffeine = neutral,
                core21 = base.core21.copy(coreFocus = neutral, coreIndex = neutral, coreDanger = neutral),
            )
        }
    }
}

/**
 * Raster for a Glance ImageProvider. Glance renders title, units, accessible description, and any
 * tabular fallback as native text. Accented hosts can tint the foreground and accent images independently.
 * A null bitmap indicates that the requested layer is empty after redaction.
 */
fun renderGooseWidgetBitmap(
    model: WidgetSpec,
    widthDp: Float,
    heightDp: Float,
    density: Density,
    layer: WidgetSpec.BitmapLayer = WidgetSpec.BitmapLayer.Combined,
): Bitmap? {
    val bound = model.bind()
    val snapshot = bound.snapshot ?: return null
    if (!widthDp.isFinite() || !heightDp.isFinite() || widthDp <= 0 || heightDp <= 0 ||
        !density.density.isFinite() || density.density <= 0
    ) return null
    val width = ceil(widthDp * density.density).toInt()
    val height = ceil(heightDp * density.density).toInt()
    val plot = snapshot.plot
    val meter = snapshot.meter
    val hasAccent = plot != null || meter != null
    val matrix = if (model.numeralStyle == GooseNumeralStyle.DOT_MATRIX && density.fontScale <= MONUMENT_MAX_FONT_SCALE)
        coreMatrix(snapshot.value, minOf(33f * density.density, height.toFloat() * if (hasAccent) .37f else 1f)) else null
    val foreground = matrix?.takeUnless { layer == WidgetSpec.BitmapLayer.Accent }
    val showAccent = hasAccent && layer != WidgetSpec.BitmapLayer.Foreground
    if (foreground == null && !showAccent) return null
    val colors = model.palette(resolveGooseTokens(pureOled = model.pureOled, highContrast = model.highContrast))
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    bitmap.density = (160 * density.density).toInt()
    val canvas = RasterCanvas(bitmap.asImageBitmap())
    CanvasDrawScope().draw(density, LayoutDirection.Ltr, canvas, Size(width.toFloat(), height.toFloat())) {
        if (foreground != null) {
            val scale = minOf(1f, size.width / foreground.widthPx, size.height / foreground.heightPx)
            foreground.dots.forEach { dot ->
                drawMatrixDot(dot, foreground.dotRadiusPx, colors.contentPrimary, scale)
            }
        }
    }
    if (showAccent) {
        val top = if (matrix == null) 0f else matrix.heightPx + 6 * density.density
        val availableHeight = height - top
        val chartHeight = if (plot != null || meter == null) availableHeight
            else minOf(availableHeight, with(density) { meter.height.toPx() })
        if (chartHeight > 0f) {
            canvas.save()
            canvas.translate(0f, top)
            CanvasDrawScope().draw(density, LayoutDirection.Ltr, canvas, Size(width.toFloat(), chartHeight)) {
                if (plot != null) {
                    GooseDesignHost.current.drawPlot.invoke(this, plot, width, colors)
                } else if (meter != null) {
                    val values = meter.samples.map { normalize(it, meter.domain) }
                    drawCoreMeter(meter, values, colors.signal(meter.signal), colors.trackSubtle, model.pureOled)
                }
            }
            canvas.restore()
        }
    }
    return bitmap
}

fun normalize(value: Double?, domain: ClosedFloatingPointRange<Double>): Float? {
    val span = domain.endInclusive - domain.start
    if (value == null || !value.isFinite() || !span.isFinite() || span <= 0) return null
    val fraction = ((value - domain.start) / span).coerceIn(0.0, 1.0)
    // Computed in Double; a fraction above zero stays above zero as a Float. A level of 6e-78 mg over its peak is far
    // under the smallest Float and would cast to 0, so the meter's `max(1, …)` rule saw "nothing" where the iPhone
    // (which keeps a Double) lights one LED. It draws as zero anywhere a position is taken from it.
    val cast = fraction.toFloat()
    return if (fraction > 0.0 && cast == 0f) Float.MIN_VALUE else cast
}

@Composable
fun GooseMeter(model: MeterSpec, modifier: Modifier = Modifier) {
    val colors = GooseTheme.colors
    val ink = model.colorOverride ?: colors.signal(model.signal)
    val oled = LocalGoosePureOled.current
    val values = remember(model.samples, model.domain) { model.samples.map { normalize(it, model.domain) } }
    Canvas(modifier.fillMaxWidth().height(model.height).semantics { contentDescription = model.spoken }) {
        drawCoreMeter(
            model,
            values,
            ink,
            if (model.mode == MeterSpec.Mode.Led) colors.coreSwitchWell else colors.trackSubtle,
            oled,
            nowTickColor = colors.contentPrimary,
        )
    }
}

private fun DrawScope.drawCoreMeter(
    model: MeterSpec,
    values: List<Float?>,
    ink: Color,
    track: Color,
    oled: Boolean,
    nowTickColor: Color = ink,
) {
    val latest = values.lastOrNull() ?: 0f
    when (model.mode) {
        MeterSpec.Mode.Led -> {
            val count = model.pips.coerceIn(1, 120)
            val pitch = size.width / count
            // The iPhone's rule (`GooseMeter.litCount`): none at zero, at least one for any level above zero, all only
            // when the fraction rounds to full. A sliver left is not "empty".
            val active = if (latest.isFinite() && latest > 0f) (count * latest.coerceAtMost(1f)).roundToInt().coerceIn(1, count) else 0
            for (i in 0 until count) {
                val x = (i + .2f) * pitch
                val rounding = CornerRadius(1.dp.toPx())
                if (i < active && !oled) {
                    val center = Offset(x + pitch * .3f, size.height / 2)
                    val radius = max(pitch * .58f, size.height * .62f).coerceAtLeast(1f)
                    val bloom = Brush.radialGradient(
                        .24f to ink.copy(alpha = .29f), 1f to ink.copy(alpha = 0f),
                        center = center, radius = radius,
                    )
                    drawCircle(bloom, radius, center)
                }
                drawRoundRect(if (i < active) ink else track, Offset(x, 1f), Size(pitch * .6f, (size.height - 2).coerceAtLeast(0f)), rounding)
            }
        }
        MeterSpec.Mode.Track -> {
            val radius = CornerRadius(size.height / 2)
            drawRoundRect(track, cornerRadius = radius)
            val span = model.span
            if (span != null) {
                val start = span.start.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)?.toFloat() ?: 0f
                val end = span.endInclusive.takeIf { it.isFinite() }?.coerceIn(start.toDouble(), 1.0)?.toFloat() ?: start
                if (end > start && size.width > 0f) {
                    val left = start * size.width
                    val width = ((end - start) * size.width).coerceAtLeast(minOf(size.height, size.width - left))
                    drawRoundRect(ink, Offset(left, 0f), Size(width, size.height), cornerRadius = radius)
                }
                val now = model.nowFraction?.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)?.toFloat()
                if (now != null && size.width > 0f) {
                    val tickStroke = 1.5.dp.toPx()
                    val tickX = (now * size.width).coerceIn(tickStroke / 2f, (size.width - tickStroke / 2f).coerceAtLeast(tickStroke / 2f))
                    drawLine(nowTickColor, Offset(tickX, 0f), Offset(tickX, size.height), tickStroke)
                }
            } else if (latest > 0f) {
                drawRoundRect(ink, size = Size(size.width * latest, size.height), cornerRadius = radius)
            }
        }
        MeterSpec.Mode.Spark -> {
            val pitch = size.width / (values.size - 1).coerceAtLeast(1)
            val trace = Path()
            val gapDash = PathEffect.dashPathEffect(floatArrayOf(2.5.dp.toPx(), 3.dp.toPx()))
            var connected = false
            var gapStart: Int? = null
            var highlightPoint: Offset? = null
            fun markGap(end: Int) {
                val start = gapStart ?: return
                val left = ((start - .5f) * pitch).coerceAtLeast(0f)
                val right = ((end - .5f) * pitch).coerceAtMost(size.width)
                if (right > left) {
                    drawLine(ink.copy(alpha = .45f), Offset(left, center.y), Offset(right, center.y), 1.dp.toPx(),
                        pathEffect = gapDash)
                }
            }
            values.forEachIndexed { index, fraction ->
                if (fraction == null) {
                    if (model.samples[index] == null && gapStart == null) gapStart = index
                    connected = false
                } else {
                    markGap(index)
                    gapStart = null
                    val x = index * pitch
                    val y = 1f + (size.height - 2) * (1 - fraction)
                    if (index == model.highlightIndex) highlightPoint = Offset(x, y)
                    if (connected) trace.lineTo(x, y) else trace.moveTo(x, y)
                    connected = true
                }
            }
            markGap(values.size)
            drawPath(trace, ink, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
            highlightPoint?.let { drawCircle(ink, 2.5.dp.toPx(), it) }
        }
        MeterSpec.Mode.Wave -> {
            val pitch = size.width / values.size.coerceAtLeast(1)
            values.forEachIndexed { index, fraction ->
                if (fraction != null) {
                    val amplitude = fraction * size.height / 2
                    drawRect(ink, Offset((index + .24f) * pitch, center.y - amplitude), Size(pitch * .52f, amplitude * 2))
                }
            }
        }
    }
}
