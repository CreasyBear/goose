package com.noop.ui.designsystem.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseReadoutPart
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import kotlin.math.roundToInt

/** What stands at the right of a row, and with it what a tap does. The chevron follows from this, never from the screen. */
sealed interface GooseRowKind {
    /**
     * A word, or nothing, then a chevron. A tap opens a page. A value from the formatter goes in whole as [readout], in place of
     * the word: its text alone would lose what a screen reader says, "190 beats per minute".
     */
    data class Link(val word: String? = null, val readout: GooseReadout? = null) : GooseRowKind

    /** A value with its unit, then a chevron. A tap opens that item. */
    data class Value(val shown: GooseShown) : GooseRowKind

    /** A value with its unit. No chevron, no tap. */
    data class Reading(val shown: GooseShown) : GooseRowKind

    /**
     * Words. No chevron, no tap. An empty text leaves the right side empty. [readout] as in [Link]. [tone] puts its dot before the
     * words, for one that needs a look: "Missed".
     */
    data class Fact(val word: String = "", val readout: GooseReadout? = null, val tone: GooseTone = GooseTone.None) : GooseRowKind

    /** Not available yet: the title in secondary, the reason on the second line, nothing at the right, no tap. */
    data class NotYet(val reason: String) : GooseRowKind

    /** [GooseSwitch]. A tap anywhere on the row flips it, and it acts at once. */
    data class Toggle(val isOn: Boolean, val change: (Boolean) -> Unit) : GooseRowKind

    /** A check when it is the current choice. A tap calls `open`, which chooses it. */
    data class Pick(val chosen: Boolean) : GooseRowKind

    /** [GooseAnswer]. The two pills act at once, the row itself does nothing. */
    data class Answer(val answer: Boolean?, val change: (Boolean?) -> Unit) : GooseRowKind

    /** [GooseStepper]. Never for a dose. The round buttons act at once, the row itself does nothing. */
    data class Count(val count: Int?, val lowest: Int, val step: Int, val unit: String?, val change: (Int) -> Unit) : GooseRowKind
}

/**
 * The one row: a title at the left, one thing at the right. The twin of `GooseListRow.swift`: same name, same parameters.
 *
 * - **A chevron means it opens. No chevron means it does not.** `Link` and `Value` draw one, and open, when [open] is there.
 *   Without it, as for a dash whose page has nothing to show, or while the row is off, both are gone.
 * - [detail] is the line under the title, [note] a second one. [detailAmount] is the part of [detail] that reads the same,
 *   drawn in primary: `07:30, 300 mg`. A titration has its step in [detail] and when it is taken in [note].
 * - [detailTone] puts its dot before [detail]: "Expired, use by Mon 14 Dec", "Used Thu 24 Dec, 2 days ago".
 * - A missing value is a dash, and its reason stands on a line under the title.
 * - [action] is one small button at the end: "Put back", or only [actionIcon], such as the close mark that takes a dose out of
 *   a stack, whose words are then read aloud. A row with one does not open. A switch, a pick, an answer, a count and
 *   `NotYet` have none: there is one thing to do in a row.
 * - [isRemoved]: what was taken out, "Removed 200 mg L-Theanine". Its title is in secondary, so it cannot be read as still in the
 *   stack, and its button is as always.
 * - [enabled] `= false` turns the whole row off, its button too. A screen reader then has one thing: the title, the lines under
 *   it with the reason, what stands at the right, and that it is off. `NotYet` is read the same way.
 * - [problem] stands straight under the row and stays until the user acts. [retry] is its way out, at the right of it.
 *   With [retryOpensPage] that has a chevron, because it opens the place where this is fixed.
 * - Nothing is saved by tapping a row. Only a switch, an answer and a count act at once.
 * - Everything wraps, and a title only between its words. When there is no room beside it, or not for its longest word, what is at
 *   the right moves under it. With a button at the end the
 *   title wraps first, then the value goes under it, and the button stays at the right with its words whole.
 *
 * The row has no side margin: its page, sheet or card gives it with [modifier]. The pressed colour reaches 20 past both
 * sides, so clip a card to its own shape. [GooseRows] draws the line between two rows.
 */
@Composable
fun GooseListRow(
    title: String,
    kind: GooseRowKind,
    modifier: Modifier = Modifier,
    detail: String? = null,
    detailAmount: GooseReadout? = null,
    detailTone: GooseTone = GooseTone.None,
    note: String? = null,
    mark: GooseMark? = null,
    inSheet: Boolean = false,
    isRemoved: Boolean = false,
    enabled: Boolean = true,
    problem: String? = null,
    retry: GooseAction? = null,
    retryOpensPage: Boolean = false,
    action: GooseAction? = null,
    actionIcon: GooseIcon? = null,
    open: (() -> Unit)? = null,
) {
    @Suppress("NAME_SHADOWING")
    val kind = when (kind) {
        is GooseRowKind.Value -> GooseRowKind.Value(kind.shown.withReason())
        is GooseRowKind.Reading -> GooseRowKind.Reading(kind.shown.withReason())
        else -> kind
    }
    // The small button at the end, for the kinds that can have one.
    val button = when (kind) {
        is GooseRowKind.Link, is GooseRowKind.Value, is GooseRowKind.Reading, is GooseRowKind.Fact ->
            // A row that is off is off as a whole.
            action?.copy(enabled = action.enabled && enabled)
        is GooseRowKind.NotYet, is GooseRowKind.Toggle, is GooseRowKind.Pick, is GooseRowKind.Answer, is GooseRowKind.Count -> null
    }
    // Where the row goes, also while it is off. Then a screen reader says that it is off, with or without an [open].
    val leads = button == null && (kind is GooseRowKind.Link || kind is GooseRowKind.Value) && (open != null || !enabled)
    // Off as a whole, with nothing in it that says so for the row: what is in it says so only for itself, or is not there.
    val off = when (kind) {
        is GooseRowKind.NotYet -> true
        // Without a button these two lead somewhere, and say it themselves: see `leads`.
        is GooseRowKind.Link, is GooseRowKind.Value -> !enabled && button != null
        is GooseRowKind.Reading, is GooseRowKind.Fact, is GooseRowKind.Answer, is GooseRowKind.Count -> !enabled
        is GooseRowKind.Toggle, is GooseRowKind.Pick -> false
    }
    // A row that opens something: it has the chevron and the tap. No other row has either.
    val opens = open.takeIf { leads && enabled }
    val shown = (kind as? GooseRowKind.Value)?.shown ?: (kind as? GooseRowKind.Reading)?.shown
    val lines = buildList {
        if (kind is GooseRowKind.NotYet) add(GooseRowText(kind.reason))
        if (detail != null) add(GooseRowText(detail, detailAmount, tone = detailTone))
        if (note != null) add(GooseRowText(note))
        // A dash is never without its reason.
        if (shown is GooseShown.Missing) add(GooseRowText(shown.reason.text))
    }
    val source = remember { MutableInteractionSource() }
    val tap = when {
        kind is GooseRowKind.Toggle -> Modifier.toggleable(
            kind.isOn, source, indication = null, enabled = enabled, role = Role.Switch, onValueChange = kind.change,
        )
        kind is GooseRowKind.Pick -> Modifier.selectable(
            kind.chosen, source, indication = null, enabled = enabled && open != null, role = Role.RadioButton,
        ) { open?.invoke() }
        // One that is off is read as the row that is off and leads somewhere.
        leads || off -> Modifier.clickable(source, indication = null, enabled = opens != null, role = Role.Button) { open?.invoke() }
        // One thing to a screen reader, unless a control of its own stands in it.
        kind is GooseRowKind.Answer || kind is GooseRowKind.Count || button != null -> Modifier
        else -> Modifier.semantics(mergeDescendants = true) {}
    }
    Column(modifier.fillMaxWidth()) {
        GooseRowFace(
            title = title,
            muted = isRemoved || off || !enabled && (leads || kind is GooseRowKind.Toggle || kind is GooseRowKind.Pick),
            lines = lines,
            minHeight = if (kind is GooseRowKind.Toggle) ToggleRowHeight else gooseRowHeight(lines.size + 1, inSheet),
            modifier = tap.gooseRowPress(source, inSheet),
            opens = opens != null,
            lead = { if (mark != null) GooseCompoundMark(mark) },
            end = {
                // The title says that the row is off, and it says it once.
                if (button != null) Box(if (off) Modifier.clearAndSetSemantics {} else Modifier) { RowAction(button, actionIcon) }
            },
        ) {
            val stored = if (off) kind.stored() else null
            Box(if (stored == null) Modifier else Modifier.clearAndSetSemantics { contentDescription = stored }) {
                RowRight(title, kind, enabled)
            }
        }
        if (problem != null) {
            GooseProblemLine(problem, Modifier.padding(bottom = GooseSpacing.S12), retry = retry, opensPage = retryOpensPage)
        }
    }
}

/** What an answer and a count hold, in words, for a row that is off: what is stored, and not their buttons. */
private fun GooseRowKind.stored(): String? = when (this) {
    is GooseRowKind.Answer -> answer?.let { if (it) "Yes" else "No" } ?: NOT_ANSWERED
    is GooseRowKind.Count -> count?.let { GooseReadout(listOf(GooseReadoutPart(it.toString(), unit))).spoken } ?: NOT_ANSWERED
    else -> null
}

@Composable
private fun RowRight(title: String, kind: GooseRowKind, enabled: Boolean) {
    when (kind) {
        is GooseRowKind.Link -> RowWords(kind.word.orEmpty(), kind.readout)
        is GooseRowKind.Value -> RowValue(kind.shown)
        is GooseRowKind.Reading -> RowValue(kind.shown)
        is GooseRowKind.Fact -> if (kind.tone == GooseTone.None) {
            RowWords(kind.word, kind.readout)
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                GooseNoteDot(kind.tone)
                Box(Modifier.alignByBaseline()) { RowWords(kind.word, kind.readout) }
            }
        }
        is GooseRowKind.NotYet -> Unit
        is GooseRowKind.Toggle -> GooseSwitchFace(kind.isOn, enabled = enabled)
        is GooseRowKind.Pick -> if (kind.chosen) GooseIconView(GooseIcon.Check)
        is GooseRowKind.Answer -> GooseAnswer(kind.answer, spoken = title, change = kind.change, enabled = enabled)
        is GooseRowKind.Count -> GooseStepper(
            kind.count, kind.lowest, spoken = title, change = kind.change, step = kind.step, unit = kind.unit, enabled = enabled,
        )
    }
}

@Composable
private fun RowWords(word: String, readout: GooseReadout?) {
    if (readout != null) GooseText(readout, GooseType.Body) else if (word.isNotEmpty()) GooseText(word, GooseType.Body)
}

@Composable
private fun RowValue(shown: GooseShown) {
    when (shown) {
        is GooseShown.Value -> GooseText(shown.readout, GooseType.Value)
        // The reason under the title is what is read aloud.
        is GooseShown.Missing ->
            GooseText(GooseFormatter.noValue, GooseType.Value, Modifier.clearAndSetSemantics {}, color = GooseTheme.tokens.textTertiary)
        GooseShown.Loading -> GoosePlaceholder(width = 56.dp)
    }
}

@Composable
private fun RowAction(action: GooseAction, icon: GooseIcon?) {
    if (icon == null) return GooseButton(action, GooseButtonKind.Quiet)
    val tokens = GooseTheme.tokens
    val source = remember { MutableInteractionSource() }
    Box(
        Modifier
            // The least a finger needs, both ways: 48.
            .sizeIn(minWidth = GooseSpacing.TouchTarget, minHeight = GooseSpacing.TouchTarget)
            .semantics { contentDescription = action.spoken }
            .clickable(source, indication = null, enabled = action.enabled, role = Role.Button, onClick = action.run)
            .goosePress(source),
        contentAlignment = Alignment.CenterEnd,
    ) {
        GooseIconView(icon, color = if (action.enabled) tokens.textPrimary else tokens.textTertiary)
    }
}

/** The hairline between two rows. None above the first, none below the last. Like the row it has no side margin. */
@Composable
fun GooseRowLine(modifier: Modifier = Modifier, inSheet: Boolean = false) {
    val tokens = GooseTheme.tokens
    Box(modifier.fillMaxWidth().height(1.dp).background(if (inSheet) tokens.line else tokens.faintLine))
}

// The parts [GooseListRow] and the old `GooseRow` share.

/** The least height of a row. It grows when its text wraps. */
internal val ToggleRowHeight = 72.dp

internal fun gooseRowHeight(lines: Int, inSheet: Boolean): Dp = when {
    lines <= 1 -> if (inSheet) 52.dp else 56.dp
    lines == 2 -> if (inSheet) 64.dp else 68.dp
    else -> 88.dp
}

/**
 * One line under the title. The part that reads like [amount] is in primary. [color] is secondary unless given. [tone] puts its dot
 * before the line.
 */
@Immutable
internal data class GooseRowText(val text: String, val amount: GooseReadout? = null, val color: Color? = null, val tone: GooseTone = GooseTone.None)

/**
 * A pressed row is the next surface up, [reach] past both sides: Raised on the page, Pressed on a sheet or a card. An old row
 * has its margin inside, so it reaches no further.
 */
@Composable
internal fun Modifier.gooseRowPress(source: InteractionSource, inSheet: Boolean, reach: Dp = GooseSpacing.PageMargin): Modifier {
    val pressed by source.collectIsPressedAsState()
    if (!pressed) return this
    val color = if (inSheet) GooseTheme.tokens.pressed else GooseTheme.tokens.raised
    return drawBehind {
        val past = reach.toPx()
        drawRect(color, Offset(-past, 0f), Size(size.width + 2 * past, size.height))
    }
}

private const val MOST_FOR_THE_RIGHT = 0.6f
private val RowGap = 12.dp
private val LeadGap = 8.dp

/** A title and one line. With more text than this there is at least 12 above and below it. */
private val TwoLines = 44.dp

/**
 * What every row draws. [lead] stands before the title and level with it, so the lines under the title line up with the name.
 * An old row with something taller there centres it. [under] stands below them. [end] is the button after [trail]. Empty, either
 * of the two takes no room. A row that [opens] has the chevron in the place of the button: always at the right edge and in the middle
 * of the row's height, also when the value has gone under the name.
 *
 * What is in [trail] and the button stand beside the words while all fit, or while they leave the words two fifths of the width to
 * wrap in and the longest word of the title fits there. Otherwise the first moves under the words, and the button stays at the right
 * by the same measure. Only a button with no room there moves under them too.
 */
@Composable
internal fun GooseRowFace(
    title: String,
    muted: Boolean,
    lines: List<GooseRowText>,
    minHeight: Dp,
    modifier: Modifier = Modifier,
    centresLead: Boolean = false,
    opens: Boolean = false,
    lead: @Composable () -> Unit = {},
    under: @Composable () -> Unit = {},
    end: @Composable () -> Unit = {},
    trail: @Composable RowScope.() -> Unit,
) {
    val tokens = GooseTheme.tokens
    val titleLine = with(LocalDensity.current) { GooseType.RowTitle.lineHeight.toDp() }
    Layout(
        modifier = modifier.fillMaxWidth(),
        content = {
            Row(
                Modifier.heightIn(min = titleLine),
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                verticalAlignment = Alignment.CenterVertically,
            ) { lead() }
            // No line limit: a name wraps.
            GooseText(title, GooseType.RowTitle, color = if (muted) tokens.textSecondary else tokens.textPrimary)
            Column {
                lines.forEachIndexed { index, line ->
                    val place = Modifier.padding(top = if (index == 0) GooseSpacing.S4 else GooseSpacing.Zero)
                    if (line.tone == GooseTone.None) {
                        RowLineText(line, place)
                    } else {
                        Row(place, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                            GooseNoteDot(line.tone)
                            RowLineText(line, Modifier.alignByBaseline())
                        }
                    }
                }
            }
            Column { under() }
            Row(horizontalArrangement = Arrangement.spacedBy(RowGap), verticalAlignment = Alignment.CenterVertically) { trail() }
            Box { if (opens) GooseReadingChevron(opens = true) else end() }
        },
    ) { parts, constraints ->
        val (leadPart, name, linesPart, underPart, valuePart) = parts
        val endPart = parts[5]
        val gap = RowGap.roundToPx()
        val below = GooseSpacing.S8.roundToPx()
        val most = if (constraints.hasBoundedWidth) constraints.maxWidth else Constraints.Infinity
        val loose = Constraints(maxWidth = most)
        val ideal = maxOf(name.maxIntrinsicWidth(Constraints.Infinity), linesPart.maxIntrinsicWidth(Constraints.Infinity))
        // What no line of the title can be narrower than: its longest word, or what stays together in it.
        val longest = name.minIntrinsicWidth(Constraints.Infinity)
        val leadBox = leadPart.measure(loose)
        val indent = if (leadBox.width > 0) leadBox.width + LeadGap.roundToPx() else 0
        // Never wider than the words' own column, where it goes when it does not fit beside them.
        val widest = if (constraints.hasBoundedWidth) Constraints(maxWidth = (most - indent).coerceAtLeast(0)) else loose
        val endBox = endPart.measure(widest)
        val end = if (endBox.width > 0) endBox.width + gap else 0
        // Beside a button it is asked for its width beforehand. What an old call puts here may not be able to answer, and has none.
        val alone = if (end == 0) valuePart.measure(widest) else null
        val valueWidth = alone?.width ?: valuePart.maxIntrinsicWidth(Constraints.Infinity)
        val value = if (valueWidth > 0) valueWidth + gap else 0
        // The chevron stands 4 after the value, a button 12.
        val afterValue = if (opens && valueWidth > 0) endBox.width + GooseSpacing.S4.roundToPx() else end
        val atTheRight = value + afterValue
        val whole = indent + ideal + atTheRight
        val width = maxOf(if (constraints.hasBoundedWidth) constraints.maxWidth else whole, constraints.minWidth)
        // The words keep enough room beside what is [wide] at the right.
        fun leavesRoom(wide: Int) = indent + wide <= width * MOST_FOR_THE_RIGHT && indent + longest + wide <= width
        val valueBeside = whole <= width || leavesRoom(atTheRight)
        val endBeside = opens || valueBeside || end == 0 || indent + maxOf(ideal, valueWidth) + end <= width || leavesRoom(end)
        val room = (width - indent - if (endBeside) end else 0).coerceAtLeast(0)
        val valueBox = alone ?: valuePart.measure(Constraints(maxWidth = room))
        val wordsRoom = Constraints(maxWidth = if (valueBeside) (width - indent - atTheRight).coerceAtLeast(0) else room)
        val nameBox = name.measure(wordsRoom)
        val linesBox = linesPart.measure(wordsRoom)
        val underBox = underPart.measure(wordsRoom)
        val wordsHeight = nameBox.height + linesBox.height + underBox.height
        // The words, and what stands under them.
        val column = wordsHeight +
            (if (valueBeside || value == 0) 0 else below + valueBox.height) +
            (if (endBeside) 0 else below + endBox.height)
        val content = maxOf(
            column, leadBox.height, maxOf(if (valueBeside) valueBox.height else 0, if (endBeside) endBox.height else 0),
        )
        val text = if (valueBeside) wordsHeight else maxOf(column, leadBox.height)
        val margin = if (text > TwoLines.roundToPx()) GooseSpacing.S12 else GooseSpacing.S8
        // A control at the right has 2 of its margin in its own 48, so the row is as high as on the other phone.
        val edge = GooseSpacing.S8 - GoosePillMargin
        val height = maxOf(minHeight.roundToPx(), text + 2 * margin.roundToPx(), content + 2 * edge.roundToPx(), constraints.minHeight)
        layout(width, height) {
            val top = ((height - content) / 2f).roundToInt()
            val wordsTop = top + (content - column) / 2
            leadBox.placeRelative(0, if (centresLead) top + (content - leadBox.height) / 2 else wordsTop)
            nameBox.placeRelative(indent, wordsTop)
            linesBox.placeRelative(indent, wordsTop + nameBox.height)
            underBox.placeRelative(indent, wordsTop + nameBox.height + linesBox.height)
            if (valueBeside) {
                valueBox.placeRelative(width - afterValue - valueBox.width, top + (content - valueBox.height) / 2)
            } else {
                valueBox.placeRelative(indent, wordsTop + wordsHeight + below)
            }
            if (endBeside) {
                endBox.placeRelative(width - endBox.width, top + (content - endBox.height) / 2)
            } else {
                endBox.placeRelative(indent, wordsTop + column - endBox.height)
            }
        }
    }
}

@Composable
private fun RowLineText(line: GooseRowText, modifier: Modifier) {
    val tokens = GooseTheme.tokens
    val color = line.color ?: tokens.textSecondary
    val amount = line.amount
    val drawn = remember(line) { keepTogether(line.text) }
    val at = remember(line) { amount?.let { amountRange(drawn, keepTogether(it.text)) } }
    if (amount == null || at == null) {
        GooseText(line.text, GooseType.Detail, modifier, color = color)
        return
    }
    // Two colours in one text, so it takes `GooseText`'s breaks and its style by hand.
    val primary = SpanStyle(color = tokens.textPrimary)
    val words = remember(line, primary) {
        buildAnnotatedString {
            append(drawn.substring(0, at.first))
            withStyle(primary) { append(drawn.substring(at)) }
            append(drawn.substring(at.last + 1))
        }
    }
    // The line is searched once, so what is said as an amount is always what is drawn in primary.
    val spoken = remember(line) { plain(drawn.substring(0, at.first)) + amount.spoken + plain(drawn.substring(at.last + 1)) }
    Text(
        words,
        modifier.clearAndSetSemantics { contentDescription = spoken },
        style = GooseType.Detail.copy(color = color),
    )
}

/** Without the joining characters [keepTogether] put in, which are only for the eye. */
private fun plain(drawn: String): String = drawn.replace('\u00A0', ' ').replace("\u2060", "")

/** The first place in [text] that reads [amount] and is not the tail of a longer number, such as the 3 mg of 13 mg. */
private fun amountRange(text: String, amount: String): IntRange? {
    if (amount.isEmpty()) return null
    var at = text.indexOf(amount)
    while (at >= 0) {
        val end = at + amount.length
        val before = text.getOrNull(at - 1)
        val after = text.getOrNull(end)
        val startsHere = before == null || !(before.isDigit() || before == '.' || before == ',')
        if (startsHere && (after == null || !after.isLetterOrDigit())) return at until end
        at = text.indexOf(amount, end)
    }
    return null
}

/**
 * A row with how much of a whole under it, over the full width, and then what there is to say about that: a vial with what is left,
 * a step of a titration with its doses, or an energy budget. It is a [GooseListRow] and a [GooseAmountBar], and all of it opens the
 * same thing. The twin of `GooseBarRow` in `GooseListRow.swift`.
 */
@Composable
fun GooseBarRow(
    title: String,
    detail: String?,
    mark: GooseMark?,
    kind: GooseRowKind,
    part: Double?,
    whole: Double?,
    wholeName: String,
    modifier: Modifier = Modifier,
    open: (() -> Unit)? = null,
    note: String? = null,
    under: @Composable () -> Unit,
) = Column(modifier.fillMaxWidth()) {
    GooseListRow(title = title, kind = kind, detail = detail, note = note, mark = mark, open = open)
    Column(
        // The row above is the control. This is more room for the same tap, so a screen reader meets one control and not two.
        Modifier.fillMaxWidth()
            .then(if (open == null) Modifier else Modifier.pointerInput(open) { detectTapGestures { open() } })
            .padding(bottom = GooseSpacing.S16),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
    ) {
        // The row has said how much, so a screen reader does not hear it twice.
        GooseAmountBar(
            part = part, whole = whole, wholeName = wholeName,
            modifier = Modifier.clearAndSetSemantics {}, width = GooseTrackWidth.Full,
        )
        Column(Modifier.semantics(mergeDescendants = true) {}, verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) { under() }
    }
}

/** A Detail line with a dot before it, for a word that needs a look. */
@Composable
fun GooseDotLine(text: String, tone: GooseTone, modifier: Modifier = Modifier) =
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        if (tone != GooseTone.None) GooseToneDot(tone, GooseType.Detail)
        GooseText(text, GooseType.Detail)
    }
