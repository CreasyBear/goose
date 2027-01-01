package com.noop.ui.designsystem.instruments

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.GooseType

/** All 9 states in the Core-21 7×13 adherence heatmap. */
enum class HeatmapCellState(val shortLabel: String) {
    COMPLETE("COMP"),
    RESTORED("REST"),
    PARTIAL("PART"),
    MISSED("MISS"),
    SKIPPED("SKIP"),
    CYCLE_OFF("OFF"),
    WASHOUT("WASH"),
    GAP("GAP"),
    FUTURE("FUT"),
}

/** Pure immutable spec for Core-21 Instrument 5C — **GooseAdherenceHeatmap**. */
@Immutable
data class AdherenceHeatmapSpec(
    val id: String,
    val spoken: String,
    val columns: Int = 13,
    val rows: Int = 7,
    val cells: List<HeatmapCellState>,
    val showLegend: Boolean = true,
    val cellSize: Dp = 12.dp,
    val cellGap: Dp = 3.dp,
    val selectedIndex: Int? = null,
    val fillWidth: Boolean = false,
)

internal fun heatmapColor(state: HeatmapCellState, tokens: GooseTokens): Color = when (state) {
    HeatmapCellState.COMPLETE -> tokens.sigMint
    HeatmapCellState.RESTORED -> tokens.sigOxygen
    HeatmapCellState.PARTIAL -> tokens.sigYellow
    HeatmapCellState.MISSED -> tokens.sigDanger
    HeatmapCellState.SKIPPED -> tokens.coreInkTertiary.copy(alpha = 0.52f)
    HeatmapCellState.CYCLE_OFF -> tokens.sigCaffeine.copy(alpha = 0.34f)
    HeatmapCellState.WASHOUT -> tokens.sigSleep.copy(alpha = 0.34f)
    HeatmapCellState.GAP -> tokens.coreInkTertiary.copy(alpha = 0.18f)
    HeatmapCellState.FUTURE -> tokens.contentPrimary.copy(alpha = 0.06f)
}

/**
 * Core-21 Instrument 5C — **GooseAdherenceHeatmap**.
 * Crisp `7×13` (91-cell) 9-state adherence matrix with dashed stroke on `GAP` cells and compact legend.
 *
 * Frozen: no fixes and no new callers. A month of doses is `GooseMonth`. This goes with its last caller.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GooseAdherenceHeatmap(
    spec: AdherenceHeatmapSpec,
    modifier: Modifier = Modifier,
    onSelectCell: ((Int) -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    val cols = spec.columns.coerceAtLeast(1)
    val rows = spec.rows.coerceAtLeast(1)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .semantics { contentDescription = spec.spoken },
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val cellGap = spec.cellGap
            val resolvedCell = if (spec.fillWidth && maxWidth.value.isFinite()) {
                ((maxWidth - cellGap * (cols - 1)) / cols).coerceAtLeast(8.dp)
            } else {
                spec.cellSize
            }
            val totalW = resolvedCell * cols + cellGap * (cols - 1)
            val totalH = resolvedCell * rows + cellGap * (rows - 1)
            if (onSelectCell == null) {
                Canvas(Modifier.size(totalW, totalH).clearAndSetSemantics { contentDescription = spec.spoken }) {
                    val cellPx = resolvedCell.toPx()
                    val gapPx = cellGap.toPx()
                    val dash = PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 2.dp.toPx()))
                    for (c in 0 until cols) {
                        for (r in 0 until rows) {
                            val idx = c * rows + r
                            val state = spec.cells.getOrElse(idx) { HeatmapCellState.FUTURE }
                            val tl = Offset(c * (cellPx + gapPx), r * (cellPx + gapPx))
                            val sz = Size(cellPx, cellPx)
                            drawRoundRect(heatmapColor(state, tokens), tl, sz, CornerRadius(3.dp.toPx()))
                            if (state == HeatmapCellState.GAP) {
                                drawRoundRect(
                                    tokens.sigSilver.copy(alpha = 0.65f),
                                    tl,
                                    sz,
                                    CornerRadius(3.dp.toPx()),
                                    style = Stroke(1.dp.toPx(), pathEffect = dash),
                                )
                            }
                            if (spec.selectedIndex == idx) {
                                drawRoundRect(
                                    tokens.contentPrimary,
                                    tl,
                                    sz,
                                    CornerRadius(3.dp.toPx()),
                                    style = Stroke(2.dp.toPx()),
                                )
                            }
                        }
                    }
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(cellGap)) {
                    for (c in 0 until cols) {
                        Column(verticalArrangement = Arrangement.spacedBy(cellGap)) {
                            for (r in 0 until rows) {
                                val idx = c * rows + r
                                val state = spec.cells.getOrElse(idx) { HeatmapCellState.FUTURE }
                                val isSel = spec.selectedIndex == idx
                                Box(
                                    Modifier
                                        .size(resolvedCell)
                                        .clip(RoundedCornerShape(3.dp))
                                        .background(heatmapColor(state, tokens))
                                        .drawBehind {
                                            val dash = PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 2.dp.toPx()))
                                            if (state == HeatmapCellState.GAP) {
                                                drawRoundRect(
                                                    tokens.sigSilver.copy(alpha = 0.65f),
                                                    Offset(0.5.dp.toPx(), 0.5.dp.toPx()),
                                                    Size(size.width - 1.dp.toPx(), size.height - 1.dp.toPx()),
                                                    CornerRadius(3.dp.toPx()),
                                                    style = Stroke(1.dp.toPx(), pathEffect = dash),
                                                )
                                            }
                                            if (isSel) {
                                                drawRoundRect(
                                                    tokens.contentPrimary,
                                                    Offset(1.dp.toPx(), 1.dp.toPx()),
                                                    Size(size.width - 2.dp.toPx(), size.height - 2.dp.toPx()),
                                                    CornerRadius(3.dp.toPx()),
                                                    style = Stroke(2.dp.toPx()),
                                                )
                                            }
                                        }
                                        .clickable(role = Role.Button) { onSelectCell(idx) },
                                )
                            }
                        }
                    }
                }
            }
        }

        if (spec.showLegend) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                HeatmapCellState.entries.forEach { state ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(heatmapColor(state, tokens)),
                        )
                        Text(state.shortLabel, style = GooseType.AxisTabular.copy(color = tokens.coreInkTertiary))
                    }
                }
            }
        }
    }
}
