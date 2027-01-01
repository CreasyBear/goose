package com.noop.ui.designsystem.components

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType

private val AnswerWidth = 56.dp

/**
 * Yes and No, two pills 44 high in an area of 48, at least 56 wide, 8 apart. The twin of `GooseAnswer.swift`.
 *
 * - Not answered (null): both filled, neither outlined.
 * - Answered: the chosen one has the outline of [GooseOption], the other loses its fill and turns tertiary.
 * - A tap on the chosen one clears the answer. A tap saves at once: [change] gets what to store.
 *
 * [spoken] is the question. A screen reader says it before each of the two.
 */
@Composable
fun GooseAnswer(
    answer: Boolean?,
    spoken: String,
    change: (Boolean?) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Row(modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        AnswerPill("Yes", value = true, answer, spoken, enabled, change)
        AnswerPill("No", value = false, answer, spoken, enabled, change)
    }
}

@Composable
private fun AnswerPill(
    word: String,
    value: Boolean,
    answer: Boolean?,
    spoken: String,
    enabled: Boolean,
    change: (Boolean?) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val chosen = answer == value
    val filled = answer == null || chosen
    val source = remember { MutableInteractionSource() }
    Box(
        Modifier
            .selectable(chosen, source, indication = null, enabled = enabled, role = Role.RadioButton) { change(if (chosen) null else value) }
            .goosePress(source)
            // With the 44 of the pill this is the least a finger needs: 48.
            .padding(vertical = GoosePillMargin)
            .widthIn(min = AnswerWidth)
            .heightIn(min = GoosePillHeight)
            .goosePillShape(if (filled) tokens.raised else Color.Transparent, outlined = chosen)
            .padding(horizontal = GooseSpacing.S12, vertical = GooseSpacing.S8),
        contentAlignment = Alignment.Center,
    ) {
        GooseText(
            word,
            GooseType.Choice,
            color = if (enabled && filled) tokens.textPrimary else tokens.textTertiary,
            spoken = "$spoken, $word",
        )
    }
}
