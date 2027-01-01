@file:JvmName("GooseReadoutText")

package com.noop.ui.designsystem.components

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import com.noop.biohack.format.GooseReadout
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType

/** Turns off the tabular digits a unit would take over from its number's role. */
private const val PLAIN_DIGITS = "tnum 0"

/**
 * A number from the formatter: the number in [role], its unit in `Body`, secondary. A unit is never larger than its
 * number, so in `Detail` and `Axis` it keeps the role. The readout says whether a space stands between them: `91 ms`,
 * `82%`. It is one piece of text, so a number and its unit stay on one line. The readout brings its own [spoken] words.
 */
@Composable
fun GooseText(
    text: GooseReadout,
    role: TextStyle,
    modifier: Modifier = Modifier,
    color: Color = gooseRoleColor(role),
    lines: Int = Int.MAX_VALUE,
    digits: Boolean = false,
    spoken: String? = null,
) {
    val words = spoken ?: text.spoken
    val unitRole = if (role.fontSize.value > GooseType.Body.fontSize.value) GooseType.Body else role
    val unitStyle = unitRole.copy(
        color = GooseTheme.tokens.textSecondary,
        fontFeatureSettings = unitRole.fontFeatureSettings ?: PLAIN_DIGITS,
    ).toSpanStyle()
    val drawn = remember(text, unitStyle) {
        buildAnnotatedString {
            text.parts.forEachIndexed { index, part ->
                if (index > 0) withStyle(unitStyle) { append(NBSP) }
                append(keepTogether(part.number))
                val unit = part.unit.orEmpty()
                if (unit.isNotEmpty()) {
                    withStyle(unitStyle) {
                        if (part.spaced) append(NBSP)
                        append(keepTogether(unit))
                    }
                }
            }
        }
    }
    Text(
        drawn,
        modifier.clearAndSetSemantics { contentDescription = words },
        maxLines = lines,
        overflow = TextOverflow.Ellipsis,
        style = (if (digits) role.withTabularDigits() else role).copy(color = color),
    )
}
