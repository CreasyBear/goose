package com.noop.ui.designsystem.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.VerbatimTtsAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseReadoutPart
import com.noop.ui.designsystem.GooseRadius
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType

private val FieldHeight = 52.dp
private val FieldOutline = 1.5.dp
private val EmptyIcon = 16.dp
private val SentenceHeight = 88.dp
private val SentenceMost = 160.dp

/** Above and under a sentence. */
private val SentenceMargin = 16.dp

enum class GooseFieldKind {
    Text,

    /** An amount, a count, a weight: it takes the digits `GooseFormatter.takesDigits` takes, on every page, with or without a unit. */
    Number,

    /**
     * The digits under a barcode. They are a name and not a number: no point and no unit, the zeros in front stay, and a screen
     * reader says them one by one. It takes the digits `GooseFormatter.takesBarcode` takes, from the page too: a scanned code comes
     * in by the same rule as a typed one. What is no digit is left out first.
     */
    Barcode,

    /** The same field with a search icon. Its placeholder says what it searches, so no label stands above it. */
    Search,

    /**
     * A note, or what Goose is to read: 88 high, growing with the text to 160, and from there it scrolls inside. Return
     * starts a new line, so there is no `submit`: the sheet's own button saves. It has no unit and no icon.
     */
    Sentence,
}

private fun digitsIn(text: String): String = text.filter { it in '0'..'9' }

/** Under a field that refused a change. */
private val GooseFieldKind.refusal: String?
    get() = when (this) {
        GooseFieldKind.Number -> GooseFormatter.tooManyDigits
        GooseFieldKind.Barcode -> GooseFormatter.tooManyBarcodeDigits
        GooseFieldKind.Text, GooseFieldKind.Search, GooseFieldKind.Sentence -> null
    }

/**
 * What stands in the field after a change from [before] to [typed], or null when the field refuses it. Every change by the user goes
 * through here, so no page has a way round it.
 */
private fun GooseFieldKind.taken(typed: String, before: String): String? = when (this) {
    GooseFieldKind.Number -> typed.takeIf { GooseFormatter.takesDigits(it, before) }
    GooseFieldKind.Barcode -> digitsIn(typed).takeIf { GooseFormatter.takesBarcode(it, before) }
    GooseFieldKind.Text, GooseFieldKind.Search, GooseFieldKind.Sentence -> typed
}

/**
 * The one text field: 52 high, black on a sheet, the label above it in Detail, the unit inside at the right. The twin of
 * `GooseField.swift`.
 *
 * - **An empty field shows no number, not even a grey one.** [placeholder] takes words only, such as "Search". One with a
 *   number in it is not drawn. A suggestion stands beside the field as a [GooseOption], never in it.
 * - An empty field is not an error, and is not red. [error] is one line that says how to fix what was typed.
 * - [change] gets the text exactly as typed, a decimal comma too. `DoseAmountEntry` reads both.
 * - **A number has 12 digits at most.** [kind] `Number` refuses a change with more, unless there were as many before. The text
 *   stays as it was, and the line under the field says so until the next change. The page passes nothing for it.
 * - [onPage] is for a field that stands on the black page instead of on a sheet, such as a library's search.
 * - [opensKeyboard]: this field takes the focus as its [GooseSheet] opens, so a sheet that asks one thing needs no extra tap. It
 *   does so once, and only a field that is there and not off at that moment. On a page it does nothing. One field of a sheet at
 *   most. The caret stands after what is already in it. It needs an [id], and without one it does nothing.
 * - [id] says which field this is, such as the id of the note it writes. The label does not: two notes both say "Note". Another id
 *   in the same place is another field, and it gets nothing from the one before: no focus, no caret and no request for the
 *   keyboard. What is new and has no id yet gets a fixed word, such as "new". Without an id, what stands in one place is one field.
 */
@Composable
fun GooseField(
    label: String,
    text: String,
    change: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    unit: String? = null,
    error: String? = null,
    kind: GooseFieldKind = GooseFieldKind.Text,
    enabled: Boolean = true,
    onPage: Boolean = false,
    opensKeyboard: Boolean = false,
    id: String? = null,
    submit: (() -> Unit)? = null,
) = key(id) {
    GooseFieldFace(
        id = id, label = label, text = text, change = change, modifier = modifier,
        showsLabel = kind != GooseFieldKind.Search, placeholder = placeholder,
        unit = unit, mistake = error, kind = kind,
        enabled = enabled, onPage = onPage, keyboardOptions = gooseKeyboard(kind),
        keyboardActions = if (submit == null || kind == GooseFieldKind.Sentence) KeyboardActions.Default else KeyboardActions { submit() },
        singleLine = kind != GooseFieldKind.Sentence,
        opensKeyboard = opensKeyboard && id != null,
    )
}

/** The digits of a barcode, one by one, for a screen reader. They look the same. */
private val DigitByDigit = VisualTransformation { text ->
    if (text.isEmpty()) return@VisualTransformation TransformedText(text, OffsetMapping.Identity)
    val said = buildAnnotatedString {
        pushTtsAnnotation(VerbatimTtsAnnotation(text.text))
        append(text)
        pop()
    }
    TransformedText(said, OffsetMapping.Identity)
}

internal fun gooseKeyboard(kind: GooseFieldKind): KeyboardOptions = when (kind) {
    GooseFieldKind.Text -> KeyboardOptions.Default
    GooseFieldKind.Number -> KeyboardOptions(keyboardType = KeyboardType.Decimal)
    GooseFieldKind.Barcode -> KeyboardOptions(keyboardType = KeyboardType.Number)
    GooseFieldKind.Search -> KeyboardOptions(imeAction = ImeAction.Search)
    // A capital at the start of each sentence, as the other phone's keyboard gives by itself.
    GooseFieldKind.Sentence -> KeyboardOptions(capitalization = KeyboardCapitalization.Sentences)
}

private val NumberInWords = Regex("""(?<![\p{L}\p{N}])[0-9]""")

/** This text, or nothing when there is a number in it. A digit inside a name, such as "CC0", is not a number. */
internal fun String.wordsOnly(): String = if (NumberInWords.containsMatchIn(this)) "" else this

/**
 * What [GooseField] and the old calls draw. Only the old calls pass [inputModifier], [singleLine] and the lines, and [clear]:
 * a button that empties the field, called [clearLabel].
 */
@Composable
internal fun GooseFieldFace(
    id: String?,
    label: String,
    text: String,
    change: (String) -> Unit,
    modifier: Modifier,
    showsLabel: Boolean,
    placeholder: String,
    unit: String?,
    mistake: String?,
    kind: GooseFieldKind,
    enabled: Boolean,
    onPage: Boolean,
    keyboardOptions: KeyboardOptions,
    keyboardActions: KeyboardActions,
    inputModifier: Modifier = Modifier,
    singleLine: Boolean = true,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    clear: (() -> Unit)? = null,
    clearLabel: String = "",
    opensKeyboard: Boolean = false,
) {
    val tokens = GooseTheme.tokens
    var focused by remember(id) { mutableStateOf(false) }
    var editing by remember(id) { mutableStateOf(TextFieldValue(text, TextRange(text.length))) }
    val value = if (editing.text == text) editing else editing.copy(
        text = text,
        // The caret stands after text that comes into an empty field, and otherwise stays where it was.
        selection = if (editing.text.isEmpty()) TextRange(text.length)
        else TextRange(editing.selection.start.coerceAtMost(text.length), editing.selection.end.coerceAtMost(text.length)),
        composition = null,
    )
    SideEffect { if (editing != value) editing = value }
    // The text the field last took, from the user or from the page. A change was refused since then: the line under the field says so.
    var stood by remember(id) { mutableStateOf("") }
    var refused by remember(id) { mutableStateOf(false) }
    val wrong = kind.refusal.takeIf { refused && text == stood } ?: mistake
    LaunchedEffect(id, text) {
        if (text == stood) return@LaunchedEffect
        // A barcode that the page put in, such as a scanned one, is held to what the field takes, and the page is given back what
        // stands. A number from a file may be longer than what is typed, so it stays.
        val taken = if (kind == GooseFieldKind.Barcode) kind.taken(text, before = stood) else text
        refused = taken == null
        if (taken == text) stood = text else change(taken ?: stood)
    }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val sheetOpens = LocalGooseSheetOpens.current
    // Settled when the field is first there. A field that comes later, or is turned on later, never takes the focus from another.
    // The request belongs to this field alone: `GooseField` keys all of this by its id.
    val asks = remember { opensKeyboard && enabled && sheetOpens }
    if (asks) {
        // Once, and only when its window has the focus: before that a sheet's window gets no keyboard.
        var asked by remember { mutableStateOf(false) }
        val windowFocused = LocalWindowInfo.current.isWindowFocused
        LaunchedEffect(windowFocused) {
            if (windowFocused && !asked) {
                asked = true
                // Still on, and still asked for. The caret goes after what is in it.
                if (opensKeyboard && enabled) {
                    editing = editing.copy(selection = TextRange(editing.text.length))
                    focus.requestFocus()
                }
            }
        }
    }
    val shape = RoundedCornerShape(GooseRadius.fieldCorner)
    val sentence = kind == GooseFieldKind.Sentence
    val shownUnit = unit.takeIf { !sentence && kind != GooseFieldKind.Barcode }
    val margin = if (sentence) SentenceMargin else GooseSpacing.Zero
    val outline = when {
        wrong != null -> tokens.low
        focused -> tokens.textPrimary
        else -> null
    }
    val words = placeholder.wordsOnly()
    val canClear = clear != null && enabled && text.isNotEmpty()
    Column(modifier, verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        // The field itself says its label to a screen reader.
        if (showsLabel) GooseText(label, GooseType.Detail, Modifier.clearAndSetSemantics {})
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = if (sentence) SentenceHeight else FieldHeight)
                .background(if (onPage) tokens.raised else tokens.page, shape)
                .then(if (outline == null) Modifier else Modifier.border(FieldOutline, outline, shape))
                // The icon, the unit and the space at the sides belong to the field too.
                .pointerInput(enabled, keyboard) {
                    if (enabled) detectTapGestures {
                        focus.requestFocus()
                        // It may have the focus already, with the keyboard put away.
                        keyboard?.show()
                    }
                }
                .padding(start = GooseSpacing.S16, end = if (canClear) GooseSpacing.Zero else GooseSpacing.S16, top = margin, bottom = margin),
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
            verticalAlignment = if (sentence) Alignment.Top else Alignment.CenterVertically,
        ) {
            if (kind == GooseFieldKind.Search) GooseIconView(GooseIcon.Search, color = tokens.textTertiary)
            BasicTextField(
                value,
                { next ->
                    val taken = if (next.text == text) text else kind.taken(next.text, before = text)
                    if (taken == null) {
                        // Nothing is kept of it, so the field draws again what it had, with the caret where it was.
                        refused = true
                    } else {
                        // Something can be left out on both sides of the caret, so it goes after the digits that were before it.
                        editing = if (taken == next.text) next
                        else TextFieldValue(taken, TextRange(digitsIn(next.text.take(next.selection.end)).length))
                        if (taken != text) {
                            refused = false
                            change(taken)
                        }
                    }
                },
                Modifier
                    .weight(1f)
                    // The least a finger needs: 48. A sentence scrolls inside once it is as high as it may be.
                    .heightIn(
                        min = if (sentence) SentenceHeight - SentenceMargin * 2 else GooseSpacing.TouchTarget,
                        max = if (sentence) SentenceMost - SentenceMargin * 2 else Dp.Unspecified,
                    )
                    .then(inputModifier)
                    .focusRequester(focus)
                    .onFocusChanged { focused = it.isFocused }
                    .semantics {
                        if (label.isNotBlank()) contentDescription = label
                        if (shownUnit != null) stateDescription = GooseReadout(listOf(GooseReadoutPart(shownUnit))).spoken
                        wrong?.let { error(it) }
                    },
                enabled = enabled,
                singleLine = singleLine,
                minLines = minLines,
                maxLines = maxLines,
                textStyle = (if (kind == GooseFieldKind.Barcode) GooseType.RowTitle.withTabularDigits() else GooseType.RowTitle)
                    .copy(color = if (enabled) tokens.textPrimary else tokens.textTertiary),
                visualTransformation = if (kind == GooseFieldKind.Barcode) DigitByDigit else VisualTransformation.None,
                cursorBrush = SolidColor(tokens.textPrimary),
                keyboardOptions = keyboardOptions,
                keyboardActions = keyboardActions,
                decorationBox = { input ->
                    Box(contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart) {
                        if (text.isEmpty() && words.isNotEmpty()) {
                            GooseText(words, GooseType.RowTitle, Modifier.clearAndSetSemantics {}, color = tokens.textTertiary)
                        }
                        input()
                    }
                },
            )
            if (shownUnit != null) GooseText(shownUnit, GooseType.Body, Modifier.clearAndSetSemantics {})
            if (canClear) EmptyButton(clearLabel) { clear?.invoke() }
        }
        if (wrong != null) GooseText(wrong, GooseType.Detail, color = tokens.low)
    }
}

@Composable
private fun EmptyButton(spoken: String, press: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    Box(
        Modifier
            .size(GooseSpacing.TouchTarget)
            .semantics { contentDescription = spoken }
            .clickable(source, indication = null, role = Role.Button, onClick = press)
            .goosePress(source),
        contentAlignment = Alignment.Center,
    ) {
        GooseIconView(GooseIcon.Close, size = EmptyIcon, color = GooseTheme.tokens.textTertiary)
    }
}

/** Two short numbers side by side, 12 apart, each with its label. They stack at larger text. Never for words. */
@Composable
fun GooseFieldPair(first: @Composable () -> Unit, second: @Composable () -> Unit, modifier: Modifier = Modifier) {
    if (isLargerThanTwoSteps) {
        Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
            first()
            second()
        }
    } else {
        Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
            Box(Modifier.weight(1f)) { first() }
            Box(Modifier.weight(1f)) { second() }
        }
    }
}
