package com.noop.ui.designsystem.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.LastBaseline
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutModifier
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.MultiContentMeasurePolicy
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.biohack.format.GooseDraw
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseReadoutPart
import com.noop.ui.designsystem.DotMatrixLayout
import com.noop.ui.designsystem.GooseMotion
import com.noop.ui.designsystem.GooseNumeralStyle
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.LocalGooseNumeralStyle
import com.noop.ui.designsystem.LocalGooseReducedMotion
import com.noop.ui.designsystem.coreMatrix
import com.noop.ui.designsystem.drawMatrixDot
import kotlin.math.roundToInt

/**
 * How high the figure is: 40 inside the day dial, 56 on a journal page, a capture sheet and for a figure with a decimal
 * point or a comma, 72 on a metric detail page with a whole number.
 */
enum class GooseFigureSize(internal val height: Dp) { Small(40.dp), Medium(56.dp), Large(72.dp) }

/**
 * The one supporting figure. A draw comes only as a whole [GooseDraw], so its units never stand there without the vial
 * and its strength. A reading can have a tone: its dot stands before the label, "High", or before the line, "Above 100 mg".
 */
sealed interface GooseSupporting {
    data class Reading(
        val label: String,
        val shown: GooseShown,
        val line: String? = null,
        val tone: GooseTone = GooseTone.None,
        val toneAt: GooseTonePlace = GooseTonePlace.Label,
    ) : GooseSupporting

    data class Draw(val draw: GooseDraw) : GooseSupporting
}

/** Which words of a supporting reading its dot belongs to. */
enum class GooseTonePlace { Label, Line }

/** The ways to draw the figure. [forms] has those of a value, from the one it should have to the last resort. */
private sealed interface FigureForm {
    /** The number at this share of its own size. */
    val share: Float get() = 1f

    /** The word after the unit stands under the amount. */
    val wordUnder: Boolean get() = false

    /** On one line. */
    data class Beside(override val share: Float, override val wordUnder: Boolean = false) : FigureForm

    /** The words, or the reason of a missing value, take more lines. */
    data class Broken(override val wordUnder: Boolean = false) : FigureForm

    /** Words, or a dash, over the unit, which may break too. */
    data object UnitUnder : FigureForm
}

private const val MOST_GROWTH = 1.2f

/** The least height of a number. */
private val LeastHeight = 12.dp

/** The sizes a number can have in a line [height] high, as shares of its own, down to the last that is still 12 high. */
private fun shares(height: Dp): List<Float> = (10 downTo 1).map { it / 10f }.filter { height * it >= LeastHeight }

/** How high words are, and the line they stand on. A number with a word in it starts there and gets smaller. */
private const val WORDS_SIZE = 28
private const val WORDS_LINE = 32

/** [scale] is the phone's own text size. A number with a word in it is text, and grows as every text does. */
private fun forms(shown: GooseShown, height: Dp, scale: Float, unitMenu: GooseAction?, edit: GooseAction?): List<FigureForm> = when (shown) {
    is GooseShown.Value -> {
        val own = shown.readout.parts.lastOrNull()?.unit.orEmpty()
        val unit = own.ifEmpty { unitMenu?.label.orEmpty() }
        val hasWord = unitAndWord(own).second != null
        if (isWords(shown.readout)) {
            listOfNotNull(
                FigureForm.Beside(1f), FigureForm.Beside(1f, wordUnder = true).takeIf { hasWord }, FigureForm.Broken(wordUnder = hasWord),
                FigureForm.UnitUnder.takeIf { unit.isNotEmpty() },
            )
        } else {
            val own = if (hasLetters(shown.readout)) WORDS_SIZE.dp * scale else height
            listOfNotNull(FigureForm.Beside(1f).takeIf { hasWord }) + shares(own).map { FigureForm.Beside(it, wordUnder = hasWord) }
        }
    }
    is GooseShown.Missing -> listOfNotNull(
        FigureForm.Beside(1f), FigureForm.Broken().takeIf { edit == null }, FigureForm.UnitUnder.takeIf { unitMenu != null },
    )
    GooseShown.Loading -> listOf(FigureForm.Beside(1f))
}

private fun hasLetters(readout: GooseReadout): Boolean = readout.parts.any { it.number.any(Char::isLetter) }

/** Words alone, which may break. With a digit in it, `over 999,999 mg`, it is a number and never breaks. */
private fun isWords(readout: GooseReadout): Boolean =
    hasLetters(readout) && readout.parts.none { it.number.any(Char::isDigit) }

/** The word after a unit, which may stand under the amount: `rounded` in `mg rounded`. `of 5` and `of 30 s` have none. */
private fun unitAndWord(unit: String): Pair<String, String?> {
    val word = unit.substringAfter(' ', "")
    return if (word in listOf("est.", "rounded", "assumed")) unit.substringBefore(' ') to word else unit to null
}

/** One drawing for each item, for [FirstThatFits]. */
private fun <T> List<T>.drawn(each: @Composable (T) -> Unit): List<@Composable () -> Unit> = map { item -> @Composable { each(item) } }

/** The formatter's dash as a readout. */
private val NoValue = GooseReadout(listOf(GooseReadoutPart(GooseFormatter.noValue)))

/**
 * The one large number of a page. The twin of `GooseFigure.swift`: same name, same parameters.
 *
 * - [shown]: the whole readout. Each number is in dots and has its unit beside it, so `7h 40m` is two numbers. The dots
 *   draw digits, the decimal point, the comma and the colon of a time, `23:00`, and nothing else: a number with a sign is
 *   in Space Grotesk at the figure's height. Letters, such as `under 0.01`, are Space Grotesk 28 on 32 at first. A missing
 *   value is the dash with its reason beside it.
 * - [label]: above, in Body: what kind of number it is.
 * - [status]: "Above 50 mg" with the dot of its tone, at the right end of the label's line, at least 12 from the label. When
 *   it cannot be, it goes under the label, at the left.
 * - [supporting]: on the right, at least 12 away. When it cannot be, it goes under the figure, still at the right.
 * - [unitMenu]: on a capture sheet only. The unit is larger and primary, has a down arrow and opens the menu. While
 *   the readout has no unit, as while nothing is typed, its `label` stands there: the unit's sign, or "Choose a unit". One
 *   that is off has no arrow and is no button: the unit is only read, and it is no part of the number's button either.
 * - [edit]: opens the keyboard. With it, the reason of a missing value is only read aloud, because the control itself
 *   asks. One that is off asks nothing, so the figure is then as it is without one.
 *
 * It grows to 1.2 times at most and stays in dots. The line it stands on is as high for a dash as for a number, so
 * nothing under it moves when the number comes. When it is too wide even alone, the word after the unit gives way first:
 * `est.`, `rounded` or `assumed` goes under the amount. Then the number gets smaller, in steps of a tenth, and its unit never
 * does: nobody may read an amount without it. It is never under 12 high, and never on another line than its unit. That fits,
 * because an amount has 12 digits at most: what is typed goes through `GooseFormatter.takesDigits` where it is typed. `under`
 * or `over` stays with its number on one line and gets smaller with it. Only words with no digit, such as
 * `Amount not recorded`, keep their size and break between words, and there the unit may go under them.
 */
@Composable
fun GooseFigure(
    shown: GooseShown,
    size: GooseFigureSize,
    modifier: Modifier = Modifier,
    label: String? = null,
    status: Pair<String, GooseTone>? = null,
    supporting: GooseSupporting? = null,
    unitMenu: GooseAction? = null,
    edit: GooseAction? = null,
) {
    val given = shown.withReason()
    val asks = edit?.takeIf { it.enabled }
    val scale = LocalDensity.current.fontScale
    val height = size.height * scale.coerceAtMost(MOST_GROWTH)
    val forms = forms(given, height, scale, unitMenu, asks)
    // The figure's own words begin with the label and the status.
    val first = listOfNotNull(label, status?.first?.let(::gooseSpokenForm)).joinToString(", ").ifEmpty { null }
    val line: @Composable (FigureForm, Modifier) -> Unit = { form, place ->
        FigureLine(given, first, size, height, unitMenu, asks, form, place)
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        if (status != null) {
            LabelAndStatus(label, status)
        } else if (label != null) {
            GooseText(label, GooseType.Body, Modifier.clearAndSetSemantics {})
        }
        if (supporting == null) {
            FirstThatFits(Modifier, forms.drawn { form -> line(form, Modifier) })
        } else {
            val support = supporting.parts()
            FirstThatFits(
                Modifier.fillMaxWidth(),
                listOf<@Composable () -> Unit>(
                    {
                        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.Bottom) {
                            line(FigureForm.Beside(1f), Modifier.padding(end = GooseSpacing.S12))
                            FigureSupportView(support)
                        }
                    },
                    {
                        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(GooseSpacing.S12), Alignment.Bottom) {
                            line(FigureForm.Beside(1f), Modifier)
                            Box(Modifier.weight(1f).breakable(), Alignment.BottomEnd) { FigureSupportView(support) }
                        }
                    },
                ) + forms.drawn { form ->
                    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(GooseSpacing.S12)) {
                        line(form, Modifier)
                        FigureSupportView(support, Modifier.align(Alignment.End))
                    }
                },
            )
        }
    }
}

/** The label, and the status at its right. Side by side the label is on one line, else the status goes under it. */
@Composable
private fun LabelAndStatus(label: String?, status: Pair<String, GooseTone>) {
    val (words, tone) = status
    FirstThatFits(
        Modifier.fillMaxWidth().clearAndSetSemantics {},
        listOf<@Composable () -> Unit>(
            {
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
                    GooseText(label.orEmpty(), GooseType.Body, Modifier.alignBy(FirstBaseline).padding(end = GooseSpacing.S12))
                    Box(Modifier.alignBy(FirstBaseline)) { Noted(words, tone, GooseType.Detail) }
                }
            },
            {
                Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(GooseSpacing.S4)) {
                    if (label != null) GooseText(label, GooseType.Body)
                    Noted(words, tone, GooseType.Detail)
                }
            },
        ),
    )
}

// --- The figure ---

@Composable
private fun FigureLine(
    shown: GooseShown,
    label: String?,
    size: GooseFigureSize,
    height: Dp,
    unitMenu: GooseAction?,
    edit: GooseAction?,
    form: FigureForm,
    modifier: Modifier,
) {
    val unit = when {
        unitMenu != null -> FigureUnitStyle(24, 28, GooseTheme.tokens.textPrimary)
        size == GooseFigureSize.Large -> FigureUnitStyle(28, 32, GooseTheme.tokens.textSecondary)
        else -> FigureUnitStyle(20, 24, GooseTheme.tokens.textSecondary)
    }
    Box(modifier.heightIn(min = height), Alignment.BottomStart) {
        when (shown) {
            is GooseShown.Value -> ValueLine(shown, label, height, unitMenu, unit, edit, form)
            is GooseShown.Missing -> MissingLine(shown, label, height, unitMenu, unit, edit, form)
            GooseShown.Loading -> Box(
                Modifier.height(height).clearAndSetSemantics { contentDescription = listOfNotNull(label, shown.aloud()).joinToString(", ") },
                Alignment.CenterStart,
            ) { GoosePlaceholder(width = height) }
        }
    }
}

private class FigureUnitStyle(val size: Int, val line: Int, val colour: Color)

@Composable
private fun ValueLine(
    shown: GooseShown.Value, label: String?, height: Dp, unitMenu: GooseAction?, unit: FigureUnitStyle, edit: GooseAction?, form: FigureForm,
) {
    val readout = shown.readout
    val last = readout.parts.lastOrNull()
    if (form == FigureForm.UnitUnder) {
        UnitUnder(last?.unit, unitMenu, unit) {
            Numbers(readout, height, unit, form, leavesUnit = true, Modifier.speaking(edit, label, shown.aloud()))
        }
    } else {
        val high = height * form.share
        val gap = last?.let { gapAfter(it, high) } ?: GooseSpacing.S8
        val (own, word) = unitAndWord(last?.unit.orEmpty())
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
            Box(Modifier.heightIn(min = height), Alignment.BottomStart) {
                Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                    // The unit has its room first. What is left is for the number.
                    Numbers(
                        readout, high, unit, form, leavesUnit = unitMenu != null,
                        Modifier.weight(1f, fill = false).alignBy(LastBaseline).speaking(edit, label, shown.aloud()),
                    )
                    if (unitMenu != null) {
                        MenuUnit(unitMenu, if (form.wordUnder) own else last?.unit, unit, form, Modifier.alignBy(LastBaseline))
                    }
                }
            }
            // The number has said it.
            if (form.wordUnder && word != null) GooseText(word, GooseType.Detail, Modifier.clearAndSetSemantics {})
        }
    }
}

/**
 * Every number of the readout with its unit beside it. The last unit is left out where it stands outside the button. Only its
 * word goes under the amount: a word on an earlier unit stays there, or nobody would see which number it is about.
 */
@Composable
private fun Numbers(
    readout: GooseReadout, height: Dp, unit: FigureUnitStyle, form: FigureForm, leavesUnit: Boolean, modifier: Modifier,
) {
    val ink = if (readout.isAssumed) GooseTheme.tokens.textSecondary else GooseTheme.tokens.textPrimary
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        readout.parts.forEachIndexed { index, part ->
            Row(Modifier.alignBy(LastBaseline), horizontalArrangement = Arrangement.spacedBy(gapAfter(part, height))) {
                val room = Modifier.weight(1f, fill = false).alignBy(LastBaseline)
                Face(part.number, height, form.share, ink, if (form is FigureForm.Broken) room.breakable() else room)
                val words = part.unit
                val isLast = index == readout.parts.lastIndex
                if (!words.isNullOrEmpty() && (!leavesUnit || !isLast)) {
                    UnitText(if (form.wordUnder && isLast) unitAndWord(words).first else words, unit, form, Modifier.alignBy(LastBaseline))
                }
            }
        }
    }
}

/** Only beside dots does every unit stand off. In plain digits `%` touches its number, as in a text. */
@Composable
private fun gapAfter(part: GooseReadoutPart, height: Dp): Dp =
    if (matrixOf(part.number, height) != null || part.spaced) GooseSpacing.S8 else 0.dp

@Composable
private fun Face(number: String, height: Dp, share: Float, ink: Color, modifier: Modifier) {
    val matrix = matrixOf(number, height)
    when {
        number.any(Char::isLetter) -> GooseText(
            number, figureText(WORDS_SIZE * share, WORDS_LINE * share), modifier,
            color = ink, lines = if (number.any(Char::isDigit)) 1 else Int.MAX_VALUE,
        )
        matrix != null -> {
            // The feet of the digits. A comma goes one row deeper, and does not make the line higher.
            val foot = (6.5f * matrix.pitchPx + matrix.dotRadiusPx).roundToInt()
            val wide = with(LocalDensity.current) { matrix.widthPx.toDp() }
            Canvas(modifier.baselineAt(foot).size(wide, height)) {
                matrix.dots.forEach { drawMatrixDot(it, matrix.dotRadiusPx, ink) }
            }
        }
        else -> Plain(number, height, ink, modifier)
    }
}

/** The dots of a number, seven rows in the figure's exact height. Null when it is not drawn in dots. */
@Composable
private fun matrixOf(number: String, height: Dp): DotMatrixLayout? {
    val pixels = with(LocalDensity.current) { height.toPx() }
    val inDots = LocalGooseNumeralStyle.current == GooseNumeralStyle.DOT_MATRIX && isForDots(number)
    return remember(number, pixels, inDots) { if (inDots) coreMatrix(number, pixels) else null }
}

/** The colon is for a clock time that is the figure of the page, such as tonight's bedtime. */
private fun isForDots(number: String): Boolean =
    number.any(Char::isDigit) && number.all { it.isDigit() || it in ".,:" }

/** The dash, a number with a sign, and every number when the user chose plain digits. */
@Composable
private fun Plain(text: String, height: Dp, ink: Color, modifier: Modifier) {
    // The figure has grown already, so its height is turned back into a text size.
    val size = with(LocalDensity.current) { height.toSp() }
    Box(modifier.height(height), Alignment.Center) {
        GooseText(
            text,
            GooseType.FigureUnit.copy(fontSize = size, lineHeight = size),
            Modifier.wrapContentHeight(unbounded = true),
            color = ink,
            lines = 1,
        )
    }
}

@Composable
private fun MissingLine(
    shown: GooseShown.Missing, label: String?, height: Dp, unitMenu: GooseAction?, unit: FigureUnitStyle, edit: GooseAction?, form: FigureForm,
) {
    val dash: @Composable (Modifier) -> Unit = { place ->
        Plain(GooseFormatter.noValue, height, GooseTheme.tokens.textTertiary, place.speaking(edit, label, shown.aloud()))
    }
    // The reason of a missing value. With an `edit` the control itself asks.
    val why: @Composable (Modifier) -> Unit = { place ->
        if (edit == null) GooseText(shown.reason.text, GooseType.Body, place.clearAndSetSemantics {})
    }
    if (form == FigureForm.UnitUnder) {
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
            UnitUnder(null, unitMenu, unit) { dash(Modifier) }
            why(Modifier)
        }
    } else {
        val first: @Composable (Modifier) -> Unit = { place ->
            Row(place, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                dash(Modifier.alignBy(LastBaseline))
                if (unitMenu != null) MenuUnit(unitMenu, null, unit, form, Modifier.alignBy(LastBaseline))
            }
        }
        if (form is FigureForm.Broken) {
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                first(Modifier)
                why(Modifier.breakable())
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                first(Modifier.alignBy(LastBaseline))
                why(Modifier.alignBy(LastBaseline))
            }
        }
    }
}

/**
 * Words or a dash over the last unit, [own] or the menu's. With a menu to open they stand 20 apart, so that their tap areas do
 * not overlap.
 */
@Composable
private fun UnitUnder(own: String?, unitMenu: GooseAction?, style: FigureUnitStyle, number: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(if (unitMenu?.enabled == true) GooseSpacing.S20 else GooseSpacing.S4)) {
        number()
        if (unitMenu != null) {
            MenuUnit(unitMenu, own, style, FigureForm.UnitUnder, Modifier)
        } else if (own != null) {
            // The number has said it.
            UnitText(own, style, FigureForm.UnitUnder, Modifier.clearAndSetSemantics {})
        }
    }
}

/** Says [words], and opens the keyboard when there is an [edit]. */
@Composable
private fun Modifier.speaking(edit: GooseAction?, vararg words: String?): Modifier {
    val said = words.filterNotNull().joinToString(", ")
    // The words take the place of everything inside. The click, which is further out, stays.
    return (if (edit == null) this else figurePressable(edit)).clearAndSetSemantics { contentDescription = said }
}

// --- Its unit ---

private fun figureText(size: Float, line: Float): TextStyle = GooseType.FigureUnit.copy(fontSize = size.sp, lineHeight = line.sp)

/** As wide as it is. Only on a line of its own, under words, does it get no more than there is. */
@Composable
private fun UnitText(text: String, style: FigureUnitStyle, form: FigureForm, modifier: Modifier) = GooseText(
    text, figureText(style.size.toFloat(), style.line.toFloat()), modifier,
    color = style.colour, lines = if (form == FigureForm.UnitUnder) Int.MAX_VALUE else 1,
)

/**
 * The unit on a capture sheet, after the number and outside its button: the readout's [own], or the menu's label when that
 * has none. It opens the menu, or is only read when the menu is off. The number has said its own unit already.
 */
@Composable
private fun MenuUnit(menu: GooseAction, own: String?, style: FigureUnitStyle, form: FigureForm, modifier: Modifier) {
    val unit = own?.takeIf(String::isNotEmpty)
    if (menu.enabled) {
        UnitButton(unit ?: menu.label, menu, style, form, modifier)
    } else {
        val said = gooseSpokenForm(menu.label)
        UnitText(unit ?: menu.label, style, form, modifier.clearAndSetSemantics { if (unit == null) contentDescription = said })
    }
}

@Composable
private fun UnitButton(text: String, menu: GooseAction, style: FigureUnitStyle, form: FigureForm, modifier: Modifier) {
    // Compose itself makes the tap area 48 both ways where the drawing is smaller.
    Row(
        modifier.figurePressable(menu).clearAndSetSemantics {
            contentDescription = menu.spoken
            stateDescription = gooseSpokenForm(text)
        },
        horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
    ) {
        UnitText(text, style, form, Modifier.weight(1f, fill = false).alignBy(LastBaseline))
        val ink = GooseTheme.tokens.textTertiary
        Canvas(Modifier.align(Alignment.CenterVertically).size(16.dp)) {
            val middle = Offset(size.width * .5f, size.height * .65f)
            drawLine(ink, Offset(size.width * .2f, size.height * .36f), middle, 2.dp.toPx(), StrokeCap.Round)
            drawLine(ink, middle, Offset(size.width * .8f, size.height * .36f), 2.dp.toPx(), StrokeCap.Round)
        }
    }
}

// --- The supporting figure ---

/** [line] is the caller's, or the draw's. */
private class FigureSupport(
    val label: String,
    val shown: GooseShown,
    val line: String?,
    val problem: String?,
    val labelTone: GooseTone = GooseTone.None,
    val lineTone: GooseTone = GooseTone.None,
) {
    /** Under the value. A dash has its reason there, also when there is another line. */
    val lines: List<Pair<String, GooseTone>>
        get() = listOfNotNull((shown as? GooseShown.Missing)?.let { it.reason.text to GooseTone.None }, line?.let { it to lineTone })

    val spoken: String get() = listOfNotNull(label, shown.aloud(), line?.let(::gooseSpokenForm), problem).joinToString(", ")
}

private fun GooseSupporting.parts(): FigureSupport = when (this) {
    is GooseSupporting.Reading -> FigureSupport(
        label, shown.withReason(), line, problem = null,
        labelTone = tone.takeIf { toneAt == GooseTonePlace.Label } ?: GooseTone.None,
        lineTone = tone.takeIf { toneAt == GooseTonePlace.Line } ?: GooseTone.None,
    )
    is GooseSupporting.Draw -> FigureSupport(draw.label, GooseShown.Value(draw.value), draw.line, draw.problem)
}

@Composable
private fun FigureSupportView(support: FigureSupport, modifier: Modifier = Modifier) {
    val detail = GooseType.Detail.copy(textAlign = TextAlign.End)
    Column(
        modifier.clearAndSetSemantics { contentDescription = support.spoken },
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
        horizontalAlignment = Alignment.End,
    ) {
        Noted(support.label, support.labelTone, detail)
        GooseShownValue(support.shown)
        support.lines.forEach { (line, tone) -> Noted(line, tone, detail) }
        support.problem?.let { Noted(it, GooseTone.Middle, detail) }
    }
}

/** Words with the dot of their tone 8 before them, or the words alone. */
@Composable
private fun Noted(words: String, tone: GooseTone, role: TextStyle) {
    if (tone == GooseTone.None) {
        GooseText(words, role)
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            GooseNoteDot(tone)
            GooseText(words, role, Modifier.alignByBaseline())
        }
    }
}

// --- Shared with the rows ---

/** A value in a supporting figure or a row: the whole readout, the dash, or the bar while it is coming. */
@Composable
internal fun GooseShownValue(shown: GooseShown, modifier: Modifier = Modifier) {
    val tokens = GooseTheme.tokens
    when (val normalized = shown.withReason()) {
        is GooseShown.Value -> GooseText(
            normalized.readout, GooseType.Value, modifier,
            color = if (normalized.readout.isAssumed) tokens.textSecondary else tokens.textPrimary,
        )
        is GooseShown.Missing -> GooseText(NoValue, GooseType.Value, modifier, color = tokens.textTertiary)
        // As high as the line that will come.
        GooseShown.Loading -> Box(modifier.widthIn(min = 56.dp).clearAndSetSemantics {}, Alignment.CenterEnd) {
            GooseText(NoValue, GooseType.Value, color = Color.Transparent)
            GoosePlaceholder(width = 56.dp)
        }
    }
}

/** A text of the formatter's that came as a text and not as a readout, as it is read aloud: `+12 against 7 days`. */
internal fun gooseSpokenForm(text: String): String = GooseReadout(listOf(GooseReadoutPart(text))).spoken

/** A number nobody gave, from `GooseFormatter.assumed`: `70 kg assumed`. It is secondary wherever it stands. */
internal val GooseReadout.isAssumed: Boolean get() = parts.lastOrNull()?.unit?.substringAfterLast(' ') == "assumed"

/** The dot before a word that has a tone, on its first line. It says nothing itself: the word does. */
@Composable
internal fun RowScope.GooseNoteDot(tone: GooseTone) {
    val colour = tone.bandColour() ?: return
    // In the middle of the small letters.
    val lift = with(LocalDensity.current) { 1.dp.roundToPx() }
    Box(Modifier.alignBy { it.measuredHeight + lift }.size(8.dp).background(colour, CircleShape))
}

/**
 * Something that can be pressed: it gets a little smaller, or fainter when the phone asks for less motion. [clickLabel] is
 * what TalkBack says a double tap does.
 */
@Composable
internal fun Modifier.figurePressable(action: GooseAction, clickLabel: String? = action.spoken): Modifier {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val reduced = LocalGooseReducedMotion.current
    val scale by animateFloatAsState(
        if (pressed && !reduced) GooseMotion.PRESS_SCALE else 1f,
        GooseMotion.specOrSnap(reduced, GooseMotion.press), label = "press",
    )
    return this
        .clickable(source, indication = null, enabled = action.enabled, onClickLabel = clickLabel, role = Role.Button, onClick = action.run)
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
            alpha = if (pressed && reduced) 0.5f else 1f
        }
}

/** Where the baseline of a drawing is, [foot] pixels from its top. */
private fun Modifier.baselineAt(foot: Int): Modifier = layout { measurable, constraints ->
    val placed = measurable.measure(constraints)
    val lines: Map<AlignmentLine, Int> = mapOf(FirstBaseline to foot, LastBaseline to foot)
    layout(placed.width, placed.height, lines) { placed.place(0, 0) }
}

/**
 * Draws the first of [forms] that fits the width with every text on as few lines as it may have, else the last: what
 * SwiftUI calls `ViewThatFits`. The others are measured for that and never placed.
 */
@Composable
internal fun FirstThatFits(modifier: Modifier, forms: List<@Composable () -> Unit>) {
    Layout(
        contents = forms,
        modifier = modifier,
        measurePolicy = MultiContentMeasurePolicy { all, constraints ->
            val each = all.map { it.single() }
            val chosen = each.firstOrNull { it.maxIntrinsicWidth(constraints.maxHeight) <= constraints.maxWidth } ?: each.last()
            // A row that gives its text what is left has nothing to give in endless room.
            val width = if (constraints.hasBoundedWidth) constraints.maxWidth else chosen.maxIntrinsicWidth(constraints.maxHeight)
            val placed = chosen.measure(constraints.copy(maxWidth = width.coerceAtLeast(constraints.minWidth), minHeight = 0))
            layout(placed.width, placed.height) { placed.place(0, 0) }
        },
    )
}

/**
 * Text that [FirstThatFits] takes for as long as it can break between words. It asks for the widest that a text wants to
 * be, which is all of it on one line. Here it is the width of its longest piece that never breaks, or as much more as it
 * takes to stay as low as [mostLines] lines.
 */
internal fun Modifier.breakable(mostLines: Int? = null): Modifier = this then GooseBreakable(mostLines)

private data class GooseBreakable(val mostLines: Int?) : LayoutModifier {
    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val placed = measurable.measure(constraints)
        return layout(placed.width, placed.height) { placed.place(0, 0) }
    }

    override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int): Int {
        val whole = measurable.maxIntrinsicWidth(height)
        var width = measurable.minIntrinsicWidth(height)
        if (mostLines != null) {
            val most = measurable.maxIntrinsicHeight(whole) * mostLines + 1
            while (width < whole && measurable.maxIntrinsicHeight(width) > most) width += 4
        }
        return minOf(width, whole)
    }
}
