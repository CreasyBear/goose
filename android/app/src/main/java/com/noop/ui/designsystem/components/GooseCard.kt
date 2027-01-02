package com.noop.ui.designsystem.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseDraw
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.canBeUsed
import com.noop.biohack.format.chosenFrom
import com.noop.ui.designsystem.GooseRadius
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType

/**
 * Something the user must do or fix, and nothing else. The twin of `GooseCard.swift`.
 *
 * - [status]: a word or two behind a middle mark, straight under the title: `Overdue since 21:00`.
 * - [lines]: what the card is about, under the title: `Due since 21:30`, or why a page did not load.
 * - [rows]: what the user picks from or checks, such as a dose and its [GooseVialRow].
 * - [saved]: what a button here will do, straight above the buttons: `Saves both as taken now, 21:35, site not recorded`.
 *   A due dose that this card stands in front of is named in its last line: `Also due: 250 µg BPC-157, since 21:30`.
 * - [buttons]: one or two, the main one last.
 * - [working]: a write runs. See [GooseButtonPair].
 */
@Composable
fun GooseCard(
    title: String,
    buttons: List<GooseSheetButton>,
    modifier: Modifier = Modifier,
    status: String? = null,
    lines: List<String> = emptyList(),
    saved: List<String> = emptyList(),
    working: Boolean = false,
    rows: (@Composable () -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(GooseRadius.cardCorner))
            .background(tokens.raised)
            .padding(GooseSpacing.S16),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
            GooseText(title, GooseType.RowTitle, Modifier.semantics { heading() })
            if (status != null) {
                Row(
                    Modifier.semantics(mergeDescendants = true) {},
                    horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                ) {
                    GooseToneDot(tone = GooseTone.Middle, role = GooseType.Body)
                    GooseText(status, GooseType.Body, color = tokens.textPrimary)
                }
            }
            for (line in lines) GooseText(line, GooseType.Body)
        }
        if (rows != null) Column(Modifier.fillMaxWidth()) { rows() }
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
            if (saved.isNotEmpty()) GooseSavedLines(saved)
            GooseButtonPair(buttons = buttons, working = working)
        }
    }
}

private val VialRowHeight = 52.dp

/**
 * Under an injected dose on a card: which vial it is drawn from, and what to draw. It opens the Vial pane. The twin of
 * `GooseVialRow` in `GooseCard.swift`.
 *
 * It takes a whole [GooseDraw], so units cannot stand here without their vial and its strength.
 *
 * - [draw]: null while the user has to choose. The row then says `Choose a vial` and shows no units.
 * - [canBeUsed]: how many vials can give this dose. With more than one, a chosen vial says `chosen from 2`, so it never
 *   looks as if there was no choice.
 * - [reason]: why there is no vial, under `No vial`: `Vial B has expired, use by Mon 14 Dec`.
 */
@Composable
fun GooseVialRow(
    draw: GooseDraw?,
    canBeUsed: Int,
    open: () -> Unit,
    modifier: Modifier = Modifier,
    reason: String? = null,
) {
    // Null while there is a choice to make. With no vial that can be used the formatter says so.
    val shown = when {
        draw != null -> draw
        canBeUsed > 0 -> null
        else -> remember { GooseFormatter.draw(units = null, milliliters = null, vial = null, strength = null) }
    }
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val pressedColor = GooseTheme.tokens.pressed
    Column(
        modifier
            .fillMaxWidth()
            // Under a finger: the next surface up, across the full width of the card.
            .drawBehind {
                if (pressed) {
                    val inset = GooseSpacing.S16.toPx()
                    drawRect(pressedColor, Offset(-inset, 0f), size.copy(width = size.width + 2 * inset))
                }
            }
            .clickable(source, indication = null, role = Role.Button, onClick = open)
            .heightIn(min = VialRowHeight)
            .padding(vertical = GooseSpacing.S4),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4, Alignment.CenterVertically),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isLargerThanTwoSteps) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                    VialAndStrength(shown, canBeUsed, reason)
                    if (shown != null) Units(shown, Alignment.Start)
                }
            } else {
                Column(Modifier.weight(1f)) { VialAndStrength(shown, canBeUsed, reason) }
                if (shown != null) Units(shown, Alignment.End)
            }
            GooseReadingChevron(opens = true)
        }
        // On a line of its own, so it never pushes the strength out.
        shown?.problem?.let { problem ->
            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                GooseToneDot(tone = GooseTone.Middle, role = GooseType.Detail)
                GooseText(problem, GooseType.Detail, color = GooseTheme.tokens.textPrimary)
            }
        }
    }
}

@Composable
private fun VialAndStrength(shown: GooseDraw?, canBeUsed: Int, reason: String?) {
    val strength = shown?.strength
    val under = when {
        shown == null -> GooseFormatter.canBeUsed(vials = canBeUsed)
        strength == null -> reason
        else -> GooseFormatter.chosenFrom(strength, vials = canBeUsed)
    }
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        GooseText(shown?.vial ?: "Choose a vial", GooseType.RowTitle)
        if (under != null) GooseText(under, GooseType.Detail)
    }
}

@Composable
private fun Units(shown: GooseDraw, alignment: Alignment.Horizontal) {
    Column(horizontalAlignment = alignment, verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        GooseText(shown.value, GooseType.RowTitle)
        GooseText(shown.line, GooseType.Detail)
    }
}
