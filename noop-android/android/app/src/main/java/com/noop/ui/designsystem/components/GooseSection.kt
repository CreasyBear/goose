package com.noop.ui.designsystem.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import com.noop.ui.designsystem.GooseSpacing

/**
 * One section of a page: a title and its rows. The twin of `GooseSection.swift`. Every slot of a page type that can hold rows
 * takes sections, and the page draws them, so the hairlines between the rows are never left to a screen.
 *
 * - [title] to [icon]: as in [GooseSectionHeader]. Leave out [title] only for the one section of a page whose title already
 *   says it.
 * - [rows]: give each row straight, or in a loop, and no [GooseRowLine]. Whatever stands here by itself is a row: something
 *   that belongs to one, such as a [GooseProblemLine] under it, goes in one `Column` with it, and several rows never share one.
 *   It has no default, as on iOS. A section without rows, such as one plot, gives `{}`.
 * - [note]: a line about the rows, 8 under them: a Detail text, or what came of the last tap.
 * - [above]: what is no row and comes first, such as a plot, 16 above the rows.
 * - [below]: what is no row and comes last, such as "Log again" or "Edit", 16 under them.
 */
@Immutable
class GooseSection(
    val title: String? = null,
    val count: Int? = null,
    val action: GooseAction? = null,
    val detail: String? = null,
    val fact: String? = null,
    val opensPage: Boolean = false,
    val icon: GooseIcon? = null,
    val note: (@Composable () -> Unit)? = null,
    val above: (@Composable () -> Unit)? = null,
    val below: (@Composable () -> Unit)? = null,
    val rows: @Composable () -> Unit,
)

/** The sections of one slot, 40 apart on a page and in a sheet. No sections, no part. */
internal fun GoosePagePart.Companion.sections(
    name: String,
    sections: List<GooseSection>,
    above: Dp = GoosePageSize.Section,
    inSheet: Boolean = false,
): GoosePagePart? = if (sections.isEmpty()) {
    null
} else {
    of(name, above) { Apart(GoosePageSize.Section) { for (section in sections) Drawn(section, inSheet) } }
}

@Composable
private fun Drawn(section: GooseSection, inSheet: Boolean) {
    Column(Modifier.fillMaxWidth()) {
        section.title?.let {
            GooseSectionHeader(
                title = it, count = section.count, action = section.action, detail = section.detail, fact = section.fact,
                opensPage = section.opensPage, icon = section.icon,
            )
        }
        Apart(GooseSpacing.S16) {
            section.above?.let { above -> Column(Modifier.fillMaxWidth()) { above() } }
            GooseRows(inSheet = inSheet, note = section.note, rows = section.rows)
            section.below?.let { below -> Column(Modifier.fillMaxWidth()) { below() } }
        }
    }
}
