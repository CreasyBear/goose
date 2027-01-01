package com.noop.ui.designsystem

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Solid circular legend/status dot kept inside `designsystem/` so feature code needs no `CircleShape`. */
@Composable
fun GooseDot(color: Color, size: Dp = GooseSpacing.S8, modifier: Modifier = Modifier) {
    Box(modifier.size(size).background(color, CircleShape))
}

/** Tinted pill badge or inline chip with optional border & click handler. */
@Composable
fun GooseBadgeTag(
    text: String,
    textColor: Color,
    modifier: Modifier = Modifier,
    fillColor: Color = textColor.copy(alpha = 0.14f),
    rimColor: Color? = textColor.copy(alpha = 0.42f),
    dotColor: Color? = null,
    mono: Boolean = false,
    weight: FontWeight = FontWeight.Medium,
    onClick: (() -> Unit)? = null,
) {
    val base = modifier
        .clip(CircleShape)
        .background(fillColor)
        .then(if (rimColor != null) Modifier.border(GooseSpacing.SurfaceHairlineWidth, rimColor, CircleShape) else Modifier)
        .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
        .padding(horizontal = 10.dp, vertical = 4.dp)
    Row(
        base,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        dotColor?.let { GooseDot(it, size = 6.dp) }
        CoreText(
            text = text,
            role = if (mono) GooseType.DiagnosticsMono else GooseType.AxisTabular,
            color = textColor,
            weight = weight,
            maxLines = 1,
        )
    }
}

/** Compact horizontal progress/stage bar with recessed track and rounded fill. */
@Composable
fun GooseCoreProportionBar(
    fraction: Float,
    fillColor: Color,
    modifier: Modifier = Modifier,
    trackColor: Color = GooseTheme.tokens.coreRecess,
    height: Dp = 6.dp,
    fillBrush: Brush? = null,
    showTrackBorder: Boolean = false,
) {
    val clamped = fraction.coerceIn(0f, 1f)
    Box(
        modifier
            .fillMaxWidth()
            .height(height)
            .clip(CircleShape)
            .background(trackColor)
            .then(
                if (showTrackBorder) {
                    Modifier.border(GooseSpacing.SurfaceHairlineWidth, GooseTheme.tokens.borderGraticuleFaint, CircleShape)
                } else Modifier,
            ),
    ) {
        if (clamped > 0f) {
            val fillMod = Modifier
                .fillMaxWidth(clamped)
                .fillMaxHeight()
                .clip(CircleShape)
            if (fillBrush != null) {
                Box(fillMod.background(fillBrush))
            } else {
                Box(fillMod.background(fillColor))
            }
        }
    }
}

/** Rounded container with a tinted outline rim (for selected days, advance-mode rows, etc.). */
@Composable
fun GooseRimFrame(
    rimColor: Color,
    modifier: Modifier = Modifier,
    fillColor: Color = Color.Transparent,
    strokeWidth: Dp = 1.dp,
    radius: Dp = GooseRadius.coreField,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(radius)
    Box(
        modifier
            .clip(shape)
            .then(if (fillColor != Color.Transparent) Modifier.background(fillColor, shape) else Modifier)
            .border(strokeWidth, rimColor, shape),
    ) {
        content()
    }
}

/** Hatched amber off-wrist gap banner shared by Recovery and Timeline views. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GooseHatchedGapStrip(
    leftText: String,
    rightText: String,
    modifier: Modifier = Modifier,
    accentColor: Color = GooseTheme.tokens.sigCaffeine,
) {
    val tokens = GooseTheme.tokens
    val shape = RoundedCornerShape(GooseRadius.coreField)
    Box(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .border(GooseSpacing.SurfaceHairlineWidth, accentColor.copy(alpha = 0.35f), shape),
    ) {
        Canvas(Modifier.matchParentSize()) {
            drawRect(accentColor.copy(alpha = 0.08f))
            clipRect {
                val step = 10.dp.toPx()
                var x = -size.height
                while (x <= size.width + size.height) {
                    drawLine(
                        accentColor.copy(alpha = 0.22f),
                        Offset(x, size.height),
                        Offset(x + size.height, 0f),
                        1.dp.toPx(),
                    )
                    x += step
                }
            }
        }
        FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.S12, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
        ) {
            // Reserve a gap even when the labels would just touch. The reason can take its own row.
            CoreText(
                leftText, role = GooseType.AxisTabular, color = accentColor, weight = FontWeight.Medium,
                modifier = Modifier.padding(end = GooseSpacing.S8),
            )
            CoreText(rightText, role = GooseType.AxisTabular, color = tokens.coreMeta)
        }
    }
}

/** Shared Core-21 vertical target gauge for compact KPI tiles (e.g. Recovery). */
@Composable
fun GooseMiniTargetGauge(
    fraction: Float,
    accentColor: Color,
    modifier: Modifier = Modifier,
    trackColor: Color = GooseTheme.tokens.borderGraticuleFaint,
    targetFraction: Float = 0.67f,
) {
    val clamped = fraction.coerceIn(0f, 1f)
    val clampedTarget = targetFraction.coerceIn(0.1f, 0.9f)
    Canvas(modifier) {
        val barW = (size.width * 0.42f).coerceIn(5.dp.toPx(), 10.dp.toPx())
        val barX = size.width - barW
        val topPad = 2.dp.toPx()
        val trackH = (size.height - topPad * 2f).coerceAtLeast(8f)
        val radius = CornerRadius(barW / 2f)

        // Subtle left reference ticks (0 / 33 / 67 / 100)
        for (i in 0..3) {
            val ty = topPad + trackH * (1f - i / 3f)
            val tickLen = if (i == 0 || i == 3) 6.dp.toPx() else 4.dp.toPx()
            drawLine(
                color = trackColor,
                start = Offset((barX - 4.dp.toPx() - tickLen).coerceAtLeast(0f), ty),
                end = Offset((barX - 3.dp.toPx()).coerceAtLeast(0f), ty),
                strokeWidth = 1.dp.toPx(),
            )
        }

        // Recessed vertical track
        drawRoundRect(
            color = trackColor,
            topLeft = Offset(barX, topPad),
            size = Size(barW, trackH),
            cornerRadius = radius,
        )

        // Active fill bar from bottom
        if (clamped > 0f) {
            val fillH = (trackH * clamped).coerceAtLeast(barW * 0.6f).coerceAtMost(trackH)
            drawRoundRect(
                color = accentColor,
                topLeft = Offset(barX, topPad + trackH - fillH),
                size = Size(barW, fillH),
                cornerRadius = radius,
            )
        }

        // Horizontal target threshold mark
        val targetY = topPad + trackH * (1f - clampedTarget)
        drawLine(
            color = accentColor.copy(alpha = 0.75f),
            start = Offset((barX - 3.dp.toPx()).coerceAtLeast(0f), targetY),
            end = Offset(size.width, targetY),
            strokeWidth = 1.25.dp.toPx(),
        )
    }
}

/** Shared Core-21 vertical distribution mini-bars for compact KPI tiles (e.g. HRV). */
@Composable
fun GooseMiniDistributionBars(
    values: List<Float>,
    accentColor: Color,
    modifier: Modifier = Modifier,
    trackColor: Color = GooseTheme.tokens.borderGraticuleFaint,
    activeIndex: Int = values.lastIndex,
) {
    Canvas(modifier.fillMaxWidth()) {
        val count = values.size.coerceAtLeast(1)
        val gap = 3.dp.toPx()
        val barW = ((size.width - gap * (count - 1)) / count).coerceAtLeast(2.dp.toPx())
        val radius = CornerRadius(barW / 2f)
        values.forEachIndexed { idx, raw ->
            val v = raw.coerceIn(0.08f, 1f)
            val bh = (size.height * v).coerceAtLeast(3.dp.toPx())
            val x = idx * (barW + gap)
            val isActive = idx == activeIndex
            drawRoundRect(
                color = if (isActive) accentColor else trackColor,
                topLeft = Offset(x, size.height - bh),
                size = Size(barW, bh),
                cornerRadius = radius,
            )
        }
    }
}

/** Shared Core-21 horizontal mini line sparkline for compact KPI tiles (e.g. Resting HR). */
@Composable
fun GooseMiniSparkline(
    values: List<Float>,
    accentColor: Color,
    modifier: Modifier = Modifier,
    trackColor: Color = GooseTheme.tokens.borderGraticuleFaint,
) {
    Canvas(modifier.fillMaxWidth()) {
        val midY = size.height * 0.52f
        drawLine(
            color = trackColor,
            start = Offset(0f, midY),
            end = Offset(size.width, midY),
            strokeWidth = 1.dp.toPx(),
        )
        if (values.isEmpty()) return@Canvas
        val pad = 3.dp.toPx()
        val usableH = (size.height - pad * 2f).coerceAtLeast(4f)
        if (values.size == 1) {
            val y = pad + usableH * (1f - values[0].coerceIn(0f, 1f))
            drawLine(
                color = accentColor.copy(alpha = 0.7f),
                start = Offset(0f, y),
                end = Offset(size.width - 4.dp.toPx(), y),
                strokeWidth = 1.5.dp.toPx(),
            )
            drawCircle(accentColor, radius = 3.dp.toPx(), center = Offset(size.width - 4.dp.toPx(), y))
            return@Canvas
        }
        val stepX = (size.width - pad * 2f) / (values.size - 1).coerceAtLeast(1)
        val pts = values.mapIndexed { i, v ->
            Offset(pad + i * stepX, pad + usableH * (1f - v.coerceIn(0f, 1f)))
        }
        for (i in 0 until pts.lastIndex) {
            drawLine(
                color = accentColor.copy(alpha = 0.85f),
                start = pts[i],
                end = pts[i + 1],
                strokeWidth = 1.5.dp.toPx(),
            )
        }
        drawCircle(accentColor.copy(alpha = 0.28f), radius = 5.dp.toPx(), center = pts.last())
        drawCircle(accentColor, radius = 2.6.dp.toPx(), center = pts.last())
    }
}

/** Shared Core-21 vertical stage bars for compact KPI tiles (e.g. Sleep). */
@Composable
fun GooseMiniStageBars(
    bars: List<Pair<Float, Color>>,
    modifier: Modifier = Modifier,
    trackColor: Color = GooseTheme.tokens.borderGraticuleFaint,
) {
    Canvas(modifier.fillMaxWidth()) {
        val count = bars.size.coerceAtLeast(1)
        val gap = 3.dp.toPx()
        val barW = ((size.width - gap * (count - 1)) / count).coerceAtLeast(2.dp.toPx())
        val radius = CornerRadius(2.dp.toPx())
        bars.forEachIndexed { idx, (raw, color) ->
            val x = idx * (barW + gap)
            drawRoundRect(
                color = trackColor.copy(alpha = 0.45f),
                topLeft = Offset(x, 0f),
                size = Size(barW, size.height),
                cornerRadius = radius,
            )
            val v = raw.coerceIn(0f, 1f)
            if (v > 0f) {
                val bh = (size.height * v).coerceAtLeast(3.dp.toPx())
                drawRoundRect(
                    color = color,
                    topLeft = Offset(x, size.height - bh),
                    size = Size(barW, bh),
                    cornerRadius = radius,
                )
            }
        }
    }
}

/** Graduated vertical target scale (ticks + active fill + target line + pointer) for compact Recovery KPI tile. */
@Composable
fun GooseMiniTargetScale(
    fraction: Float,
    accentColor: Color,
    trackColor: Color,
    targetFraction: Float,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier) {
        val barW = 6.dp.toPx()
        val barX = size.width - barW - 2.dp.toPx()
        val topPad = 3.dp.toPx()
        val trackH = (size.height - topPad * 2f).coerceAtLeast(12f)
        val radius = CornerRadius(barW / 2f)
        for (i in 0..8) {
            val ty = topPad + trackH * (1f - i / 8f)
            val isMajor = i == 0 || i == 4 || i == 8
            val tickLen = if (isMajor) 7.dp.toPx() else 4.dp.toPx()
            drawLine(
                color = trackColor.copy(alpha = if (isMajor) 0.95f else 0.55f),
                start = Offset((barX - 3.dp.toPx() - tickLen).coerceAtLeast(0f), ty),
                end = Offset((barX - 2.dp.toPx()).coerceAtLeast(0f), ty),
                strokeWidth = if (isMajor) 1.2.dp.toPx() else 0.9.dp.toPx(),
            )
        }
        drawRoundRect(trackColor.copy(alpha = 0.65f), Offset(barX, topPad), Size(barW, trackH), radius)
        val fillH = (trackH * fraction.coerceIn(0f, 1f)).coerceAtLeast(barW * 0.6f).coerceAtMost(trackH)
        val fillTop = topPad + trackH - fillH
        drawRoundRect(accentColor, Offset(barX, fillTop), Size(barW, fillH), radius)
        val targetY = topPad + trackH * (1f - targetFraction.coerceIn(0.1f, 0.9f))
        drawLine(accentColor.copy(alpha = 0.65f), Offset((barX - 3.dp.toPx()).coerceAtLeast(0f), targetY), Offset(size.width, targetY), 1.dp.toPx())
        val pointerPath = Path().apply {
            moveTo(barX - 2.dp.toPx(), fillTop)
            lineTo(barX - 8.dp.toPx(), fillTop - 3.5.dp.toPx())
            lineTo(barX - 8.dp.toPx(), fillTop + 3.5.dp.toPx())
            close()
        }
        drawPath(pointerPath, accentColor)
    }
}

/** Mirrored vertical distribution bars around center baseline for compact HRV KPI tile. */
@Composable
fun GooseMiniMirroredDistribution(
    amplitudes: List<Float>,
    activeIndex: Int,
    accentColor: Color,
    trackColor: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier) {
        val count = amplitudes.size.coerceAtLeast(1)
        val midY = size.height * 0.5f
        drawLine(trackColor.copy(alpha = 0.7f), Offset(0f, midY), Offset(size.width, midY), 0.8.dp.toPx())
        val gap = 2.5.dp.toPx()
        val barW = ((size.width - gap * (count - 1)) / count).coerceAtLeast(2.dp.toPx())
        val radius = CornerRadius(barW / 2f)
        amplitudes.forEachIndexed { idx, raw ->
            val halfH = ((size.height * 0.48f) * raw.coerceIn(0.15f, 1f)).coerceAtLeast(2.dp.toPx())
            val x = idx * (barW + gap)
            val isActive = idx == activeIndex
            val col = if (isActive) accentColor else trackColor.copy(alpha = 0.9f)
            drawRoundRect(col, Offset(x, midY - halfH), Size(barW, halfH * 2f), radius)
        }
    }
}
