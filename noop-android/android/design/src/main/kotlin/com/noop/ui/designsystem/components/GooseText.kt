package com.noop.ui.designsystem.components

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import com.noop.ui.designsystem.GooseDarkTokens
import com.noop.ui.designsystem.GooseTheme

/** A space no line breaks at. */
const val NBSP = '\u00A0'

/** Draws nothing, and no line breaks beside it. */
private const val WJ = '\u2060'

/** The font scale two steps above the default. */
private const val TWO_STEPS_LARGER = 1.3f

/**
 * The one way to draw text. The twin of `GooseText.swift`: same name, same parameters.
 *
 * [role] is one of the eleven text roles in `type.md`: `FigureUnit`, `PageTitle`, `SectionTitle`, `Value`, `RowTitle`,
 * `Button`, `Choice`, `Body`, `Detail`, `Axis`, `Raw`. The twelfth, the dot-matrix figure, is `GooseFigure`.
 *
 * [color] is the role's own unless given. Pass [lines] = 1 only for a `PageTitle` or a dock label; a name, a value and a
 * button always wrap. `FigureUnit`, `Value` and `Axis` have tabular digits. Pass [digits] = true to turn them on for one
 * text in another role, only when it is a date or a time that changes or lines up in a column. [spoken] is what TalkBack
 * says instead.
 *
 * Lines break by the rule in `type.md`, see [keepTogether].
 */
@Composable
fun GooseText(
    text: String,
    role: TextStyle,
    modifier: Modifier = Modifier,
    color: Color = gooseRoleColor(role),
    lines: Int = Int.MAX_VALUE,
    digits: Boolean = false,
    spoken: String? = null,
) {
    val drawn = remember(text) { keepTogether(text) }
    GooseText(
        text = drawn,
        role = if (digits) role.withTabularDigits() else role,
        modifier = when {
            spoken != null -> modifier.clearAndSetSemantics { contentDescription = spoken }
            // TalkBack and a test read the words as they were given, without the joining characters.
            drawn != text -> modifier.semantics { this.text = AnnotatedString(text) }
            else -> modifier
        },
        color = color,
        lines = lines,
        oldSoftWrap = true,
    )
}

/**
 * What [GooseText] and the old `CoreText` both draw. Only `CoreText` may pass [oldSoftWrap] = false, and this
 * overload goes with it.
 */
@Composable
fun GooseText(
    text: String,
    role: TextStyle,
    modifier: Modifier,
    color: Color,
    lines: Int,
    oldSoftWrap: Boolean,
) {
    Text(
        text,
        modifier,
        maxLines = lines,
        softWrap = oldSoftWrap,
        overflow = TextOverflow.Ellipsis,
        style = role.copy(color = color),
    )
}

/** A month's name, short or in full. */
private const val MONTH = "(?:Jan(?:uary)?|Feb(?:ruary)?|Mar(?:ch)?|Apr(?:il)?|May|June?|July?|Aug(?:ust)?|Sep(?:tember)?|Oct(?:ober)?|Nov(?:ember)?|Dec(?:ember)?)"

/** What stays on one line, each found with the spaces it holds. The same patterns, in the same order, as the Swift twin. */
private val Whole = listOf(
    """\([^()\n]{1,24}\)""", // a name's brackets: `(SC Weekly)`
    """(?<![\p{L}\p{N}.,:])(?:(?:Mon|Tue|Wed|Thu|Fri|Sat|Sun)(?:[a-z]*day)? )?[0-9]{1,2} $MONTH(?: [0-9]{4})?(?![\p{L}\p{N}])""", // `Tue 22 Dec`
    """(?<!\p{L})$MONTH [0-9]{4}(?![\p{L}\p{N}])""", // `December 2026`
    """(?<![\p{L}\p{N}.,:])[0-9,]+h [0-9]{1,2}m(?!\p{L})""", // `7h 40m`
    """(?<![\p{L}\p{N}.,:])(?<!\p{L}-)[0-9](?:[0-9.,:]*[0-9])? (?:to|of) (?=[−+]?[0-9]|under )""", // the start of a range or a count: `106 to 190 mg`, `22:18 to 06:45`, `2 of 4`
    """(?<![\p{L}\p{N}.,:])[0-9,]+ days? and (?=[0-9])""", // the start of a length in two parts: `3 days and 12 hours`
    """(?<![\p{L}\p{N}.,:])(?<!\p{L}-)[0-9](?:[0-9.,]*[0-9])? (?:more )?[\p{L}°%][^ \n]*(?: est\.| (?:rounded|assumed)(?!\p{L}))?""", // `0.125 mg`, `83 mg est.`, `8.3 units rounded`, `70 kg assumed`
    """[^ \n]+ (?:est\.|(?:rounded|assumed)(?!\p{L}))""", // a unit alone: `mg est.`, `units rounded`, `kg assumed`
    """(?<![\p{N}.,:])[0-9]{1,2}:[0-9]{2} (?:local time|on this phone|[^\p{Ll} ,\n][^ ,\n]*(?: [^ ,\n]+){0,3} time)(?!\p{L})""", // `21:00 New York time`, `18:00 on this phone`
    """(?<!\p{L})[Uu]nder (?=[0-9])""", // `under 0.01`. This and the next four hold only the space, so what follows can hold on too
    """(?<!\p{L})[Nn]ot? (?=[^ \n])""", // `Not connected`, `no draw`
    """(?<!\p{L})was (?=[0-9]|under )""", // `was 5`
    """(?<!\p{L})chosen from (?=[0-9])""", // `chosen from 2`
    """(?<!\p{L})Vial (?=[\p{Lu}\p{N}#])""", // `Vial A`
).joinToString("|").toRegex()

/** A hyphen inside a name, and the slash of a unit such as `mg/mL`. */
private val Joint = """(?<=[\p{L}\p{N}])(-(?=[\p{L}\p{N}])|/(?=(?:mL|dL|L|kg|min|h|day)(?!\p{L})))""".toRegex()

/**
 * [text] with the "Breaks" rule of `type.md` in it: a number holds on to the word after it, a date and a hyphenated name
 * stay whole, and a name in brackets breaks before the bracket. It looks the same and only breaks elsewhere. Brackets
 * with more than 24 characters are a sentence, not part of a name, and break as usual.
 */
fun keepTogether(text: String): String {
    if (text.none { it == ' ' || it == '-' || it == '/' }) return text
    return Whole.replace(text) { it.value.replace(' ', NBSP) }.replace(Joint, "$1$WJ")
}

/** The phone's text size is more than two steps above the default: a metric row stacks. */
val isLargerThanTwoSteps: Boolean
    @Composable
    @ReadOnlyComposable
    get() = LocalDensity.current.fontScale > TWO_STEPS_LARGER

/** A role carries its standard colour; this is the same colour with the High Contrast setting applied. */
@Composable
@ReadOnlyComposable
fun gooseRoleColor(role: TextStyle): Color {
    val tokens = GooseTheme.tokens
    return when (role.color) {
        GooseDarkTokens.textPrimary -> tokens.textPrimary
        GooseDarkTokens.textSecondary -> tokens.textSecondary
        GooseDarkTokens.textTertiary -> tokens.textTertiary
        else -> role.color
    }
}

fun TextStyle.withTabularDigits(): TextStyle {
    val features = fontFeatureSettings
    return when {
        features.isNullOrEmpty() -> copy(fontFeatureSettings = "tnum")
        "tnum" in features -> this
        else -> copy(fontFeatureSettings = "$features, tnum")
    }
}
