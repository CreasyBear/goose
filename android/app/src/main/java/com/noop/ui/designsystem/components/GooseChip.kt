package com.noop.ui.designsystem.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseStrapMark
import com.noop.biohack.format.GooseStrapState
import com.noop.biohack.format.GooseStrapTap
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.LocalGooseReducedMotion

internal const val GOOSE_CHIP_TAG = "strap.chip"

private val ChipHeight = 32.dp
private val ChipMarkSize = 8.dp
private val RingWidth = 1.5.dp

/** How far the tap area reaches past the drawing, above and below. */
private val ChipReach = 8.dp

/** The part of the turning ring that is drawn, in degrees, and how long one turn takes. */
private const val RING_ARC = 270f
private const val TURN_MS = 1_000

/**
 * The strap's state: a mark and one to three words, 32 high on Raised. One per page, in the header of a day page and of the
 * Strap page. The twin of `GooseChip.swift`.
 *
 * [state] comes from the shell, which reads the strap once, and brings its own words and mark. [open] is what a tap does.
 * Leave it out on the Strap page, where there is nothing further to open. In sample data [GooseHeader] draws it on every page.
 *
 * [hugs]: the chip takes only the height that is drawn, and its tap area reaches past it. For a place that counts its gaps from
 * the drawing.
 */
@Composable
fun GooseChip(state: GooseStrapState, modifier: Modifier = Modifier, hugs: Boolean = false, open: (() -> Unit)? = null) {
    // Sample data is about the whole app, and stands on pages that have nothing to do with the strap.
    val spoken = if (state == GooseStrapState.Sample) state.text else "Strap, ${state.text}"
    if (open == null) {
        Box(
            modifier.heightIn(min = GooseSpacing.TouchTarget).testTag(GOOSE_CHIP_TAG).clearAndSetSemantics { contentDescription = spoken },
            contentAlignment = Alignment.CenterEnd,
        ) { ChipFace(state) }
        return
    }
    val source = remember { MutableInteractionSource() }
    Box(
        modifier
            .then(if (hugs) Modifier.takesLess(ChipReach) else Modifier)
            .sizeIn(minWidth = GooseSpacing.TouchTarget, minHeight = GooseSpacing.TouchTarget)
            .testTag(GOOSE_CHIP_TAG)
            .clickable(source, indication = null, onClickLabel = opensWhat(state), role = Role.Button, onClick = open)
            .clearAndSetSemantics { contentDescription = spoken }
            .padding(vertical = if (hugs) ChipReach else GooseSpacing.Zero),
        contentAlignment = Alignment.CenterEnd,
    ) { ChipFace(state, Modifier.goosePress(source)) }
}

/** Takes [reach] less room above and below than it has, and reaches that far over its edges. */
private fun Modifier.takesLess(reach: Dp): Modifier = layout { measurable, constraints ->
    val whole = measurable.measure(constraints)
    val over = reach.roundToPx()
    layout(whole.width, whole.height - 2 * over) { whole.placeRelative(0, -over) }
}

@Composable
private fun ChipFace(state: GooseStrapState, modifier: Modifier = Modifier) {
    Row(
        modifier.heightIn(min = ChipHeight).background(GooseTheme.tokens.raised, CircleShape).padding(horizontal = GooseSpacing.S12),
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ChipMark(state.mark)
        GooseText(state.text, GooseType.Detail, color = GooseTheme.tokens.textPrimary)
    }
}

@Composable
private fun ChipMark(mark: GooseStrapMark) {
    val tokens = GooseTheme.tokens
    val turn = if (mark == GooseStrapMark.TurningRing) rememberTurn() else null
    Canvas(Modifier.size(ChipMarkSize)) {
        val line = RingWidth.toPx()
        when (mark) {
            GooseStrapMark.FilledGood -> drawCircle(tokens.good)
            GooseStrapMark.FilledMiddle -> drawCircle(tokens.middle)
            GooseStrapMark.HollowRing -> drawCircle(tokens.textSecondary, radius = (size.minDimension - line) / 2, style = Stroke(line))
            GooseStrapMark.TurningRing -> rotate(turn?.value ?: 0f) {
                drawArc(
                    tokens.strain, startAngle = 0f, sweepAngle = RING_ARC, useCenter = false,
                    topLeft = Offset(line / 2, line / 2), size = Size(size.width - line, size.height - line),
                    style = Stroke(line, cap = StrokeCap.Round),
                )
            }
        }
    }
}

/** One turn a second. With reduced motion it stands still. */
@Composable
private fun rememberTurn(): State<Float>? {
    if (LocalGooseReducedMotion.current) return null
    return rememberInfiniteTransition(label = "strap").animateFloat(
        initialValue = 0f, targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(TURN_MS, easing = LinearEasing), RepeatMode.Restart), label = "strap",
    )
}

/** What TalkBack says a double tap does. */
private fun opensWhat(state: GooseStrapState): String = when {
    state == GooseStrapState.Sample -> "Open the place where sample data is turned off"
    state.tapOpens == GooseStrapTap.StrapPage -> "Open Strap"
    state.tapOpens == GooseStrapTap.Pairing -> "Open pairing"
    else -> "Open Settings"
}
