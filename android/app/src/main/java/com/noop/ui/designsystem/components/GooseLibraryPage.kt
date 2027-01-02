package com.noop.ui.designsystem.components

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import com.noop.ui.designsystem.GooseSpacing
import java.io.Serializable

/**
 * One group of a library: "In use", "December". [title] to [icon] are as in [GooseSectionHeader]. [note] is a line under the
 * rows, 8 below them. A group with a title and no items keeps the title, and its [note] says why. A group with neither is not
 * there.
 */
@Immutable
class GooseLibraryGroup<T>(
    val title: String? = null,
    val count: Int? = null,
    val action: GooseAction? = null,
    val opensPage: Boolean = false,
    val icon: GooseIcon? = null,
    val items: List<T>,
    val note: (@Composable () -> Unit)? = null,
) {
    internal val isShown: Boolean get() = title != null || items.isNotEmpty()
}

/**
 * Page type 5, Library: a collection the user keeps. The twin of `GooseLibraryPage.swift`.
 *
 * The order is fixed here. Leave out a slot that has nothing to say: it leaves no gap.
 *
 * - [header]: with back and one add button.
 * - [finder]: search or tabs, for more than about 12 items. It belongs to the header, 8 under it.
 * - [card]: an item needs attention, or the list did not load.
 * - [groups], [key], [row]: one row for each item, and the item's own id, one that no other item of its group has. The page
 *   makes the row as it comes into view, and draws the titles and the hairlines. **An item is a row:** leave out of `items`
 *   what has none to show. Each stands at least as high as a row of one line.
 * - [empty]: a [GooseEmptyState], for a page with nothing in it: no item, and no group with a title. A group with a title says
 *   itself that it is empty. While the list is not there yet, leave [empty] out.
 * - [related]: links to other pages, always last.
 */
@Composable
fun <T> GooseLibraryPage(
    header: GooseHeader,
    groups: List<GooseLibraryGroup<T>>,
    key: (T) -> Serializable,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    finder: (@Composable () -> Unit)? = null,
    card: (@Composable () -> Unit)? = null,
    empty: (@Composable () -> Unit)? = null,
    related: List<GooseSection> = emptyList(),
    row: @Composable (T) -> Unit,
) {
    GoosePage(
        header, hasDock = false,
        parts = listOf(
            GoosePagePart.of("finder", GooseSpacing.S8, leads = true, content = finder),
            GoosePagePart.of("card", GoosePageSize.First, content = card),
            GoosePagePart.of("empty", GoosePageSize.First, content = empty.takeIf { groups.none { it.isShown } }),
        ) +
            groups.flatMapIndexed { index, group -> partsOf(group, "group $index", key, row) } +
            listOf(GoosePagePart.sections("related", related)),
        modifier = modifier, listState = listState,
    )
}

/** The title, the rows and the note of one group, each a part of the page by itself, so that only the rows in view are made. */
private fun <T> partsOf(group: GooseLibraryGroup<T>, name: String, key: (T) -> Serializable, row: @Composable (T) -> Unit): List<GoosePagePart?> {
    val (title, items) = group.title to group.items
    return listOf(
        title?.let {
            GoosePagePart.of("$name title", GoosePageSize.Section) {
                GooseSectionHeader(title = it, count = group.count, action = group.action, opensPage = group.opensPage, icon = group.icon)
            }
        },
        if (items.isEmpty()) {
            null
        } else {
            GoosePagePart.list(
                name, if (title == null) GoosePageSize.Section else GooseSpacing.Zero,
                GooseLongList(items.size, { key(items[it]) }) { row(items[it]) },
            )
        },
        when {
            items.isNotEmpty() -> GoosePagePart.of("$name note", GooseSpacing.S8, content = group.note)
            // The title brings the 8 with it.
            title != null -> GoosePagePart.of("$name note", GooseSpacing.Zero, content = group.note)
            else -> null
        },
    )
}
