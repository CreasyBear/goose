package com.noop.ui.designsystem.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseReadoutPart
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType

private val CountWidth = 56.dp
internal const val NOT_ANSWERED = "not answered"

/** How many steps up a screen reader may go. A count has no highest value of its own. */
private const val SPOKEN_STEPS = 1_000

/**
 * A count: round minus and plus, 48, with the Value between them in 56. The twin of `GooseStepper.swift`.
 *
 * - Not set (null) is a dash with no reason beside it, because the control itself asks. It is never 0. The first tap on plus
 *   gives the first step.
 * - Minus is off at the lowest value, and while nothing is set.
 * - A tap saves at once.
 * - Never for a dose. A dose has the ruler.
 *
 * A screen reader has it as one control that goes up and down, and says [spoken], then the count.
 */
@Composable
fun GooseStepper(
    count: Int?,
    lowest: Int,
    spoken: String,
    change: (Int) -> Unit,
    modifier: Modifier = Modifier,
    step: Int = 1,
    unit: String? = null,
    enabled: Boolean = true,
) {
    val tokens = GooseTheme.tokens
    // Nothing at the lowest value, and while nothing is set.
    val less = count?.takeIf { it > lowest }?.let { maxOf(lowest, it - step) }
    val more = if (count == null) maxOf(lowest, step) else count + step
    val readout = count?.let { GooseReadout(listOf(GooseReadoutPart(it.toString(), unit))) }
    Row(
        modifier.clearAndSetSemantics {
            contentDescription = spoken
            stateDescription = readout?.spoken ?: NOT_ANSWERED
            if (enabled) {
                val now = (count ?: lowest).toFloat()
                progressBarRangeInfo = ProgressBarRangeInfo(now, lowest.toFloat()..(lowest + step * SPOKEN_STEPS).toFloat(), SPOKEN_STEPS - 1)
                setProgress { target ->
                    val next = if (target > now) more else less
                    next?.let(change)
                    next != null
                }
            } else {
                disabled()
            }
        },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RoundButton(GooseIcon.Minus, less, enabled, change)
        Box(Modifier.widthIn(min = CountWidth), contentAlignment = Alignment.Center) {
            when {
                readout == null -> GooseText(GooseFormatter.noValue, GooseType.Value, color = tokens.textTertiary)
                enabled -> GooseText(readout, GooseType.Value)
                else -> GooseText(readout, GooseType.Value, color = tokens.textTertiary)
            }
        }
        RoundButton(GooseIcon.Plus, more, enabled, change)
    }
}

/** 48 round, which is also the least a finger needs. */
@Composable
private fun RoundButton(icon: GooseIcon, next: Int?, enabled: Boolean, change: (Int) -> Unit) {
    val tokens = GooseTheme.tokens
    val active = enabled && next != null
    val source = remember { MutableInteractionSource() }
    Box(
        Modifier
            .size(GooseSpacing.TouchTarget)
            .clickable(source, indication = null, enabled = active) { next?.let(change) }
            .goosePress(source)
            .background(tokens.raised, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        GooseIconView(icon, color = if (active) tokens.textPrimary else tokens.textTertiary)
    }
}
