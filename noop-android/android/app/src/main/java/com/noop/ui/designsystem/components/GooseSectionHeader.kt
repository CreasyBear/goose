package com.noop.ui.designsystem.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import java.util.Locale

/**
 * Starts a section: its title, how many there are, and at the right one quiet button or one short fact. It brings the 8
 * above the first row with it. The twin of `GooseSectionHeader.swift`.
 *
 * - [count]: only where it says something the rows do not. It follows the last word of the title.
 * - [fact]: which time the section is about, `22:18 to 06:45` or `Sun 20 Dec`, from the formatter. It opens nothing. A
 *   section has a button or a fact, never both: with both given, only the button is drawn.
 * - What stands at the right goes under the title, at the left, when both do not fit on one line.
 * - [opensPage]: the button opens a page, so it has a chevron. [icon]: it acts at once.
 * - [detail]: only to say what a plot shows. Never a subtitle.
 */
@Composable
fun GooseSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    count: Int? = null,
    action: GooseAction? = null,
    detail: String? = null,
    fact: String? = null,
    opensPage: Boolean = false,
    icon: GooseIcon? = null,
) {
    Column(modifier.fillMaxWidth().padding(bottom = GooseSpacing.S8), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        OnOneBaseline(
            // The button's tap area has the room already.
            below = if (action == null) GooseSpacing.S4 else GooseSpacing.Zero,
            title = { TitleAndCount(title, count) },
            trailing = {
                if (action != null) {
                    GooseButton(action = action, kind = GooseButtonKind.Quiet, opensPage = opensPage, icon = icon)
                } else if (fact != null) {
                    GooseText(fact, GooseType.Body)
                }
            },
        )
        if (detail != null) GooseText(detail, GooseType.Detail)
    }
}

/** The title, and the count after its last word, also when the title wraps: they are one text. */
@Composable
private fun TitleAndCount(title: String, count: Int?) {
    val heading = Modifier.semantics(mergeDescendants = true) { heading() }
    if (count == null) return GooseText(title, GooseType.SectionTitle, heading)
    val tokens = GooseTheme.tokens
    val number = String.format(Locale.US, "%,d", count)
    // Joined from two pieces, so it takes `GooseText`'s breaks and its style by hand. The count is the section title's role at weight
    // 400, and the space before it never breaks, so it keeps the last word company.
    Text(
        buildAnnotatedString {
            append(keepTogether(title))
            withStyle(SpanStyle(color = tokens.textTertiary, fontWeight = FontWeight.Normal)) { append('\u00A0' + number) }
        },
        // A test and TalkBack read the title and the count as they were given.
        heading.semantics { this[SemanticsProperties.Text] = listOf(AnnotatedString(title), AnnotatedString(number)) },
        style = GooseType.SectionTitle.copy(color = tokens.textPrimary),
    )
}

/**
 * The title, and what stands at the right on the title's baseline. A button's tap area is higher than the title. It adds no
 * height, so the first row stays 8 below the title. Without room for both on one line it goes under the title, at the left: the
 * title never wraps to make some. [below] is the room between the two then.
 */
@Composable
private fun OnOneBaseline(below: Dp, title: @Composable () -> Unit, trailing: @Composable () -> Unit) {
    Layout(content = { Box { title() }; Box { trailing() } }, modifier = Modifier.fillMaxWidth()) { (lead, end), constraints ->
        val gap = GooseSpacing.S12.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val right = end.measure(loose)
        if (right.width > 0 && lead.maxIntrinsicWidth(Constraints.Infinity) + gap + right.width > constraints.maxWidth) {
            val top = lead.measure(loose)
            val from = top.height + below.roundToPx()
            return@Layout layout(constraints.maxWidth, from + right.height) {
                top.placeRelative(0, 0)
                right.placeRelative(0, from)
            }
        }
        val left = lead.measure(loose.copy(maxWidth = (constraints.maxWidth - right.width - gap).coerceAtLeast(0)))
        layout(constraints.maxWidth, left.height) {
            left.placeRelative(0, 0)
            val titleLine = left[FirstBaseline]
            val rightLine = right[FirstBaseline]
            val y = if (titleLine == AlignmentLine.Unspecified || rightLine == AlignmentLine.Unspecified) {
                (left.height - right.height) / 2
            } else {
                titleLine - rightLine
            }
            right.placeRelative(constraints.maxWidth - right.width, y)
        }
    }
}
