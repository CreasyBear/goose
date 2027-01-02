package com.noop.ui.designsystem.components

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType

private val ChosenLine = 2.dp

/** How far the tap area of an option reaches past its word, on both sides. */
private val TapReach = 12.dp

/** One thing to choose in a [GooseChoice]. */
@Immutable
data class GooseChoiceOption(val id: String, val label: String, val enabled: Boolean = true)

enum class GooseChoiceLayout {
    /** From the left, 24 apart. */
    Tabs,

    /** Four or five are spread over the width. Two or three start at the left, 24 apart, so they read as one control. */
    Range,
}

/**
 * Text with a line 2 thick under the chosen one, 44 high in an area of 48. The only control for tabs and ranges, five at
 * most. A yes or no is a [GooseAnswer]. The twin of `GooseChoice.swift`.
 *
 * Options that do not fit beside each other go on to a next line, and then nothing is spread: every line starts at the left, 24
 * apart. A label is never cut.
 *
 * Each is laid out as wide as its word, so 24 stand between the words and the first word stands on the margin. Its tap area
 * reaches 12 further on both sides: to the middle of a gap, and at an outer side into the margin.
 */
@Composable
fun GooseChoice(
    options: List<GooseChoiceOption>,
    selected: String?,
    select: (String) -> Unit,
    modifier: Modifier = Modifier,
    layout: GooseChoiceLayout = GooseChoiceLayout.Tabs,
) = ChoiceLine(options, selected, select, modifier.fillMaxWidth(), spreads = layout == GooseChoiceLayout.Range && options.size > 3, tag = null)

/** For the old `GooseCompactSwitch` only: as wide as its options, at the end of a row. [tag] names each for a test. */
@Composable
internal fun GooseHuggingChoice(
    options: List<GooseChoiceOption>,
    selected: String?,
    select: (String) -> Unit,
    modifier: Modifier,
    tag: (String) -> String,
) = ChoiceLine(options, selected, select, modifier, spreads = false, tag = tag)

@Composable
private fun ChoiceLine(
    options: List<GooseChoiceOption>,
    selected: String?,
    select: (String) -> Unit,
    modifier: Modifier,
    spreads: Boolean,
    tag: ((String) -> String)?,
) {
    val tokens = GooseTheme.tokens
    ChoiceLayout(modifier.selectableGroup(), spreads) {
        options.forEach { option ->
            key(option.id) {
                val chosen = option.id == selected
                val source = remember { MutableInteractionSource() }
                Box(
                    Modifier
                        // [ChoiceLayout] takes the reach at both sides off again.
                        .heightIn(min = GooseSpacing.TouchTarget)
                        .then(if (tag == null) Modifier else Modifier.testTag(tag(option.id)))
                        .selectable(chosen, source, indication = null, enabled = option.enabled, role = Role.Tab) { select(option.id) }
                        .padding(horizontal = TapReach)
                        .goosePress(source),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    // No line limit: the label wraps.
                    GooseText(
                        option.label,
                        GooseType.Choice,
                        Modifier
                            .drawBehind {
                                if (chosen) {
                                    val line = ChosenLine.toPx()
                                    drawRect(tokens.textPrimary, Offset(0f, size.height - line), Size(size.width, line))
                                }
                            }
                            .padding(vertical = GooseSpacing.S8),
                        color = when {
                            !option.enabled -> tokens.textTertiary
                            chosen -> tokens.textPrimary
                            else -> tokens.textSecondary
                        },
                    )
                }
            }
        }
    }
}

/** The options side by side, on a next line when they do not fit. Each is measured with [TapReach] at both sides and placed by its word. */
@Composable
private fun ChoiceLayout(modifier: Modifier, spreads: Boolean, options: @Composable () -> Unit) {
    Layout(options, modifier) { measurables, constraints ->
        val reach = TapReach.roundToPx()
        val gap = GooseSpacing.S24.roundToPx()
        val limit = constraints.maxWidth
        val placed = measurables.map {
            it.measure(Constraints(maxWidth = if (constraints.hasBoundedWidth) limit + 2 * reach else Constraints.Infinity))
        }
        fun word(option: Placeable) = option.width - 2 * reach
        fun wide(row: List<Placeable>) = row.sumOf { word(it) } + gap * (row.size - 1)
        val rows = mutableListOf<MutableList<Placeable>>()
        for (option in placed) {
            val row = rows.lastOrNull()
            if (row != null && (!constraints.hasBoundedWidth || wide(row) + gap + word(option) <= limit)) row.add(option)
            else rows.add(mutableListOf(option))
        }
        val width = (rows.maxOfOrNull { wide(it) } ?: 0).coerceIn(constraints.minWidth, limit)
        val heights = rows.map { row -> row.maxOf { it.height } }
        layout(width, heights.sum().coerceAtLeast(constraints.minHeight)) {
            var y = 0
            rows.forEachIndexed { index, row ->
                val more = if (spreads && rows.size == 1 && row.size > 1) (width - wide(row)).coerceAtLeast(0) / (row.size - 1) else 0
                var x = 0
                for (option in row) {
                    option.placeRelative(x - reach, y + (heights[index] - option.height) / 2)
                    x += word(option) + gap + more
                }
                y += heights[index]
            }
        }
    }
}
