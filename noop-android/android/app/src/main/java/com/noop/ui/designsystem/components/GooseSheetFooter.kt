package com.noop.ui.designsystem.components

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseFormatter
import com.noop.ui.designsystem.GooseMotion
import com.noop.ui.designsystem.GooseRadius
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.LocalGooseReducedMotion

// What stands above the buttons of a sheet or a card, and the buttons. The twin of `GooseSheetFooter.swift`.

/** One button of a footer, a question or a card. */
@Immutable
data class GooseSheetButton(val action: GooseAction, val kind: GooseButtonKind)

/**
 * The lines a button saves, exactly as the formatter gives them: one under the other, in that order. Never join, split,
 * number or reorder them. Read aloud, there is a stop after each.
 */
@Composable
internal fun GooseSavedLines(lines: List<String>, modifier: Modifier = Modifier, centred: Boolean = false) {
    val spoken = lines.joinToString(". ")
    val style = if (centred) GooseType.Detail.copy(textAlign = TextAlign.Center) else GooseType.Detail
    Column(
        modifier.fillMaxWidth().clearAndSetSemantics { contentDescription = spoken },
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
        horizontalAlignment = if (centred) Alignment.CenterHorizontally else Alignment.Start,
    ) {
        for (line in lines) GooseText(line, style)
    }
}

/**
 * One or two buttons. The last one stands on the right and takes the spare width. When the two do not fit beside each other
 * they stand one above the other, the last one on top.
 *
 * [working] says that a write runs. The button here that was tapped last shows the ring, and the other is off until the
 * write is done. If the write began somewhere else, both are off and no ring shows.
 */
@Composable
internal fun GooseButtonPair(buttons: List<GooseSheetButton>, modifier: Modifier = Modifier, working: Boolean = false) {
    var tapped by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(working) { if (!working) tapped = null }
    Layout(
        content = {
            buttons.forEachIndexed { index, given ->
                val ring = working && index == tapped
                GooseButton(
                    action = GooseAction(
                        label = given.action.label,
                        spoken = given.action.spoken,
                        enabled = given.action.enabled && (!working || ring),
                    ) {
                        if (!working) {
                            tapped = index
                            given.action.run()
                        }
                    },
                    kind = given.kind,
                    working = ring,
                )
            }
        },
        modifier = modifier.fillMaxWidth(),
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val gap = GooseSpacing.S16.roundToPx()
        val wanted = measurables.map { it.maxIntrinsicWidth(Constraints.Infinity) }
        if (wanted.sum() + gap * (wanted.size - 1) <= width) {
            var spare = width - gap * (wanted.size - 1)
            val widths = wanted.mapIndexed { index, own ->
                if (index == wanted.lastIndex) spare else own.also { spare -= it }
            }
            val height = measurables.mapIndexed { index, button -> button.maxIntrinsicHeight(widths[index]) }.maxOrNull() ?: 0
            val placed = measurables.mapIndexed { index, button ->
                button.measure(Constraints(minWidth = widths[index], maxWidth = widths[index], minHeight = height))
            }
            layout(width, placed.maxOfOrNull { it.height } ?: 0) {
                var x = 0
                for (button in placed) {
                    button.placeRelative(x, 0)
                    x += button.width + gap
                }
            }
        } else {
            val placed = measurables.map { it.measure(Constraints.fixedWidth(width)) }.reversed()
            layout(width, placed.sumOf { it.height } + gap * (placed.size - 1)) {
                var y = 0
                for (button in placed) {
                    button.placeRelative(0, y)
                    y += button.height + gap
                }
            }
        }
    }
}

/**
 * Pinned at the bottom of a sheet: what will be saved, what went wrong, and one or two buttons.
 *
 * - [lines]: from the formatter, all of them, as they come. See [GooseSavedLines].
 * - [problem]: a write that failed: `Not saved. The phone could not write it.` The sheet stays open with everything typed.
 * - [buttons]: the main one last. When it is off, its label says what is missing.
 * - [working]: a write runs. See [GooseButtonPair].
 *
 * With many lines, or large text, the lines scroll and the buttons stay in view.
 */
@Composable
fun GooseSheetFooter(
    lines: List<String>,
    buttons: List<GooseSheetButton>,
    modifier: Modifier = Modifier,
    problem: String? = null,
    retry: GooseAction? = null,
    working: Boolean = false,
) {
    ScrollOverButtons(
        modifier = modifier,
        gap = GooseSpacing.S12,
        buttons = { GooseButtonPair(buttons = buttons, working = working) },
    ) {
        if (lines.isNotEmpty() || problem != null) {
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                if (lines.isNotEmpty()) GooseSavedLines(lines, centred = true)
                if (problem != null) GooseProblemLine(text = problem, retry = retry)
            }
        }
    }
}

/**
 * One of two values side by side: its [label], the value, and under it the draw or what else belongs to it. The [line] is
 * drawn whole, so a draw in it keeps the vial it belongs to.
 */
@Immutable
data class GooseSheetCompare(val label: String, val shown: GooseShown, val line: String? = null)

/**
 * What a sheet asks before it goes on. It takes the place of the footer.
 *
 * - [title]: a question, or the fact that makes the sheet ask: `2.5 mg is 10 times your usual dose`.
 * - [sentences]: what each answer keeps. For what cannot be undone: what goes, what stays, `This cannot be undone.`
 * - [compare]: empty, or two values side by side.
 * - [saved]: the footer's own lines, whole, whenever one of the buttons saves.
 * - [buttons]: each names what it does. **The safe one is `Main`, and last.** Every way of closing the sheet while it asks
 *   gives that answer. The button that saves takes the question away in the same step, so the footer shows the ring.
 */
@Immutable
data class GooseSheetQuestion(
    val title: String,
    val sentences: List<String>,
    val compare: List<GooseSheetCompare> = emptyList(),
    val saved: List<String> = emptyList(),
    val buttons: List<GooseSheetButton>,
) {
    /** The answer that loses nothing. */
    val safe: GooseAction? get() = buttons.lastOrNull { it.kind == GooseButtonKind.Main && it.action.enabled }?.action
}

/** The question, drawn where the footer was. [under] keeps it clear of what stands below the sheet. */
@Composable
internal fun GooseSheetAsk(question: GooseSheetQuestion, modifier: Modifier = Modifier, under: Modifier = Modifier) {
    val shape = RoundedCornerShape(topStart = GooseRadius.sheetCorner, topEnd = GooseRadius.sheetCorner)
    val reduced = LocalGooseReducedMotion.current
    // It comes up from the bottom.
    val rise = remember { Animatable(if (reduced) 1f else 0f) }
    LaunchedEffect(Unit) { rise.animateTo(1f, GooseMotion.specOrSnap(reduced, GooseMotion.sheet)) }
    ScrollOverButtons(
        modifier = modifier
            .graphicsLayer { translationY = size.height * (1f - rise.value) }
            .clip(shape)
            .background(GooseTheme.tokens.raised)
            .semantics { paneTitle = question.title }
            .then(under)
            .padding(
                start = GooseSpacing.PageMargin, end = GooseSpacing.PageMargin,
                top = GooseSpacing.S24, bottom = GooseSpacing.S16,
            ),
        gap = if (question.saved.isEmpty()) GooseSpacing.S16 else GooseSpacing.S12,
        buttons = { GooseButtonPair(buttons = question.buttons) },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                GooseText(question.title, GooseType.SectionTitle, Modifier.semantics { heading() })
                for (sentence in question.sentences) GooseText(sentence, GooseType.Body)
            }
            if (question.compare.isNotEmpty()) GooseCompareRow(question.compare)
            if (question.saved.isNotEmpty()) GooseSavedLines(question.saved)
        }
    }
}

/**
 * Two values side by side, or one above the other at larger text. On a card it goes in `rows`: `Left in Vial C` beside
 * `This dose needs`.
 */
@Composable
fun GooseCompareRow(values: List<GooseSheetCompare>, modifier: Modifier = Modifier) {
    if (isLargerThanTwoSteps) {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
            for (value in values) CompareValue(value, Modifier.fillMaxWidth())
        }
    } else {
        Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
            for (value in values) CompareValue(value, Modifier.weight(1f))
        }
    }
}

@Composable
private fun CompareValue(value: GooseSheetCompare, modifier: Modifier) {
    Column(modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        GooseText(value.label, GooseType.Detail)
        when (val shown = value.shown.withReason()) {
            is GooseShown.Value -> GooseText(shown.readout, GooseType.Value)
            is GooseShown.Missing -> {
                // The dash is read aloud with its reason, so the reason is not read twice.
                GooseText(GooseFormatter.noValue, GooseType.Value, color = GooseTheme.tokens.textTertiary, spoken = shown.aloud())
                GooseText(shown.reason.text, GooseType.Detail, Modifier.clearAndSetSemantics {})
            }
            GooseShown.Loading -> GoosePlaceholder(width = 64.dp)
        }
        if (value.line != null) GooseText(value.line, GooseType.Detail)
    }
}

/** What scrolls needs a limit. No text gets this high. */
private const val NO_LIMIT_PX = 20_000

/** What is above the buttons is as high as it wants, and scrolls when there is less room. The buttons keep their height. */
@Composable
private fun ScrollOverButtons(modifier: Modifier, gap: Dp, buttons: @Composable () -> Unit, above: @Composable () -> Unit) {
    Layout(
        content = {
            Box(Modifier.verticalScroll(rememberScrollState())) { above() }
            Box { buttons() }
        },
        modifier = modifier.fillMaxWidth(),
    ) { (text, row), constraints ->
        val buttonRow = row.measure(constraints.copy(minHeight = 0))
        val space = gap.roundToPx()
        val left = if (constraints.hasBoundedHeight) (constraints.maxHeight - buttonRow.height - space).coerceAtLeast(0) else NO_LIMIT_PX
        val words = text.measure(constraints.copy(minHeight = 0, maxHeight = left))
        val top = if (words.height > 0) words.height + space else 0
        layout(constraints.maxWidth, top + buttonRow.height) {
            words.placeRelative(0, 0)
            buttonRow.placeRelative(0, top)
        }
    }
}
