package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.floor

internal const val PK_LUMINANCE_STRIP_HEIGHT_DP = 8f

internal data class PkLuminanceRect(val color: Color, val topLeft: Offset, val size: Size)

internal class PkLuminanceStripCache(val rectangles: List<PkLuminanceRect>)

internal fun buildPkLuminanceStripCache(
    model: PkLuminanceStripModel, tokens: GooseTokens,
    left: Float, top: Float, width: Float, height: Float,
    laneGapPx: Float, gateWidthPx: Float,
): PkLuminanceStripCache {
    val laneHeight = (height - laneGapPx * (model.lanes.size - 1)) / model.lanes.size
    val binWidth = width / PK_LUMINANCE_BIN_COUNT
    return PkLuminanceStripCache(buildList {
        for ((index, lane) in model.lanes.withIndex()) {
            val y = top + index * (laneHeight + laneGapPx)
            add(PkLuminanceRect(tokens.trackSubtle, Offset(left, y), Size(width, laneHeight)))
            val color = lane.colorRole?.let { resolvePkSeriesColor(it, tokens) } ?: tokens.contentSecondary
            var start = 0
            while (start < lane.alphas.size) {
                val alpha = lane.alphas[start]
                var end = start + 1
                while (end < lane.alphas.size && lane.alphas[end] == alpha) end++
                if (alpha > 0f) add(PkLuminanceRect(color.copy(alpha = alpha),
                    Offset(left + start * binWidth, y), Size((end - start) * binWidth, laneHeight)))
                start = end
            }
        }
        model.bedtimeFraction?.let { fraction ->
            val color = if (model.isBedtimeCaution) tokens.signalWarning else tokens.contentTertiary
            val x = (width * fraction - gateWidthPx / 2).coerceIn(0f, (width - gateWidthPx).coerceAtLeast(0f))
            add(PkLuminanceRect(color, Offset(left + x, top), Size(minOf(width, gateWidthPx), height)))
        }
    })
}

internal fun DrawScope.drawPkLuminanceStrip(cache: PkLuminanceStripCache) {
    for (rect in cache.rectangles) drawRect(rect.color, rect.topLeft, rect.size)
}

@Composable
internal fun GoosePkLuminanceStrip(
    model: PkLuminanceStripModel,
    modifier: Modifier = Modifier,
    crosshairEpochSec: Long? = null,
) {
    val tokens = GooseTheme.tokens
    val description = remember(model) { "Estimated active load: " + model.lanes.joinToString { it.label } }
    Box(modifier.fillMaxWidth().height(PK_LUMINANCE_STRIP_HEIGHT_DP.dp)
        .semantics { contentDescription = description }) {
        Spacer(remember(model, tokens) {
            Modifier.fillMaxSize().drawWithCache {
                val cache = buildPkLuminanceStripCache(model, tokens, 0f, 0f, size.width, size.height, 1.dp.toPx(), 1.5.dp.toPx())
                onDrawBehind { drawPkLuminanceStrip(cache) }
            }
        })
        Spacer(Modifier.fillMaxSize().drawBehind {
            val epoch = crosshairEpochSec ?: return@drawBehind
            if (epoch !in model.windowStartEpochSec..model.windowEndEpochSec) return@drawBehind
            val fraction = (epoch - model.windowStartEpochSec).toFloat() / (model.windowEndEpochSec - model.windowStartEpochSec)
            val x = floor(size.width * fraction) + 0.5f
            drawLine(tokens.chartCrosshair, Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
        })
    }
}

internal fun resolvePkSeriesColor(role: PkSeriesColorRole, tokens: GooseTokens): Color = when (role) {
    PkSeriesColorRole.LAB_ACTIVE -> tokens.signalLabActive
    PkSeriesColorRole.STRAIN -> tokens.signalStrain
    PkSeriesColorRole.RECOVERY_MID -> tokens.signalRecoveryMid
    PkSeriesColorRole.WARNING -> tokens.signalWarning
    PkSeriesColorRole.SLEEP -> tokens.signalSleep
    PkSeriesColorRole.REM -> tokens.stageRem
}

@Composable
internal fun PkFilterChip(
    label: String,
    selected: Boolean,
    dotColor: Color,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .heightIn(min = 36.dp)
            .clip(GooseShapes.Control)
            .background(if (selected) tokens.surfaceElevated else tokens.surfaceSlab)
            .border(
                width = 0.5.dp,
                color = if (selected) dotColor.copy(alpha = 0.8f) else tokens.borderHairline,
                shape = GooseShapes.Control,
            )
            .goosePressable(pressedScale = 0.97f, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = label,
            style = GooseType.MonoCaption.copy(
                color = if (selected) tokens.contentPrimary else tokens.contentSecondary,
            ),
            maxLines = 1,
        )
    }

}
