package com.noop.ui.goose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Concept B — Skunk Works Telemetry Goose Emblem rendered directly from [GooseTheme.tokens]:
 * machined-titanium circular bezel enclosing a sharp bone-fog delta V-wing chevron over a
 * soft sage-emerald heartbeat horizon line on Nordic Slate.
 */
@Composable
fun GooseBrandEmblem(
    size: Dp = 56.dp,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Canvas(
        modifier = modifier
            .size(size)
            .semantics { contentDescription = "Goose telemetry emblem" },
    ) {
        val w = this.size.width
        val cx = w * 0.5f
        val cy = w * 0.5f
        val outerR = w * 0.46f
        val innerR = w * 0.405f

        // Matte instrument aperture ground
        drawCircle(
            color = tokens.surfaceInstrument,
            radius = outerR,
            center = Offset(cx, cy),
        )

        // Inner telemetry bezel hairline
        drawCircle(
            color = tokens.borderGridRule,
            radius = innerR,
            center = Offset(cx, cy),
            style = Stroke(width = w * 0.015f),
        )

        // Four cardinal vernier calibration ticks
        val tickStroke = w * 0.022f
        val tickOuter = outerR - w * 0.012f
        val tickInner = outerR - w * 0.065f
        drawLine(tokens.contentSecondary, Offset(cx, cy - tickOuter), Offset(cx, cy - tickInner), strokeWidth = tickStroke)
        drawLine(tokens.contentSecondary, Offset(cx + tickOuter, cy), Offset(cx + tickInner, cy), strokeWidth = tickStroke)
        drawLine(tokens.contentSecondary, Offset(cx, cy + tickOuter), Offset(cx, cy + tickInner), strokeWidth = tickStroke)
        drawLine(tokens.contentSecondary, Offset(cx - tickOuter, cy), Offset(cx - tickInner, cy), strokeWidth = tickStroke)

        // Soft sage-emerald heartbeat horizon trace
        val horizonY = cy + w * 0.115f
        val ecgPath = Path().apply {
            moveTo(cx - w * 0.385f, horizonY)
            lineTo(cx - w * 0.150f, horizonY)
            lineTo(cx - w * 0.100f, horizonY - w * 0.048f)
            lineTo(cx - w * 0.052f, horizonY + w * 0.076f)
            lineTo(cx + w * 0.008f, cy - w * 0.068f)
            lineTo(cx + w * 0.064f, horizonY + w * 0.048f)
            lineTo(cx + w * 0.110f, horizonY)
            lineTo(cx + w * 0.385f, horizonY)
        }
        drawPath(
            path = ecgPath,
            color = tokens.signalRecoveryHigh,
            style = Stroke(
                width = w * 0.038f,
                cap = StrokeCap.Round,
                join = StrokeJoin.Round,
            ),
        )

        // Sharp bone-fog delta V-wing chevron
        val chevronPath = Path().apply {
            moveTo(cx, cy - w * 0.340f)
            lineTo(cx + w * 0.318f, cy - w * 0.055f)
            lineTo(cx + w * 0.240f, cy - w * 0.012f)
            lineTo(cx, cy - w * 0.195f)
            lineTo(cx - w * 0.240f, cy - w * 0.012f)
            lineTo(cx - w * 0.318f, cy - w * 0.055f)
            close()
        }
        drawPath(
            path = chevronPath,
            color = tokens.contentPrimary,
        )

        // Machined center-keel facet rule
        drawLine(
            color = tokens.surfaceInstrument,
            start = Offset(cx, cy - w * 0.328f),
            end = Offset(cx, cy - w * 0.200f),
            strokeWidth = w * 0.018f,
        )

        // Machined-titanium outer circular bezel ring
        drawCircle(
            color = tokens.contentSecondary,
            radius = outerR,
            center = Offset(cx, cy),
            style = Stroke(width = w * 0.042f),
        )
    }
}
