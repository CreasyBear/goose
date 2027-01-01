package com.noop.ui.designsystem.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.RegisterGooseLandscapeBlocker
import com.noop.ui.designsystem.GooseSpacing

/**
 * A pane inside a capture sheet: the time, a vial, a site, a compound. It has one job. It takes the place of the sheet's
 * middle and of its buttons, with back in place of close.
 *
 * - [line]: which dose or compound it is for, `For 0.25 mg Semaglutide (SC Weekly)`, from the formatter. [mark] is that
 *   compound's.
 * - [action]: one quiet button at the right of the title, such as "Add vial" with [actionIcon], a plus, before it.
 * - [card]: something is refused. It comes first.
 * - [content]: what is no row, such as the time picker. It has no default, as on iOS: a pane of rows alone says `content = null`.
 * - [sections]: the vials, sites or compounds to choose from. The page draws the hairlines between their rows.
 * - [footer]: only when the pane has a button of its own, such as "Use Wed 23 Dec, 01:00".
 */
@Immutable
class GooseCapturePane(
    val title: String,
    val back: () -> Unit,
    val line: String? = null,
    val mark: GooseMark? = null,
    val action: GooseAction? = null,
    val actionIcon: GooseIcon? = null,
    val card: (@Composable () -> Unit)? = null,
    val footer: @Composable () -> Unit = {},
    val sections: List<GooseSection> = emptyList(),
    val content: (@Composable () -> Unit)?,
)

/**
 * Page type 4, Capture sheet: everything needed to log one thing, on one sheet. The twin of `GooseCapturePage.swift`.
 *
 * The order is fixed here. Leave out a slot that has nothing to say: it leaves no gap. An edit and a form, such as a vial or a
 * program, leave out [kinds], [recent], [usual] and [preview].
 *
 * - [name]: takes the title's place once the recent items have scrolled away, so the user always sees what they are logging.
 * - [kinds]: Dose, Food, Activity. [stack]: the section of what is already in it.
 * - [recent]: options. Before anything is chosen: search, and then [usual], the sections of the usual items.
 * - [fields]: a form's own fields, under the figure, such as the full vial and its water.
 * - [settings]: rows in the order of the saved sentence. For a dose always Route, Site, Vial, Taken, Note and more.
 *   The page draws the hairlines between them, and between the rows of every section.
 * - [last]: Delete, 40 under the last row. It scrolls with the rows and never stands beside Save.
 * - [footer]: pinned, a [GooseSheetFooter].
 * - [pane]: the open pane, or null.
 * - [question] and [dismiss]: as in [GooseSheet].
 */
@Composable
fun GooseCapturePage(
    title: String,
    dismiss: () -> Unit,
    footer: @Composable () -> Unit,
    settings: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    name: String? = null,
    question: GooseSheetQuestion? = null,
    pane: GooseCapturePane? = null,
    kinds: (@Composable () -> Unit)? = null,
    stack: List<GooseSection> = emptyList(),
    recent: (@Composable () -> Unit)? = null,
    usual: List<GooseSection> = emptyList(),
    figure: (@Composable () -> Unit)? = null,
    fields: (@Composable () -> Unit)? = null,
    preview: (@Composable () -> Unit)? = null,
    ruler: (@Composable () -> Unit)? = null,
    last: (@Composable () -> Unit)? = null,
) {
    RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    var recentIsAway by remember { mutableStateOf(false) }
    val parts = if (pane != null) {
        listOf(
            GoosePagePart.of("pane card", GooseSpacing.Zero, content = pane.card),
            GoosePagePart.of("pane", GooseSpacing.S16, content = pane.content),
            GoosePagePart.sections("pane sections", pane.sections, above = GooseSpacing.S16, inSheet = true),
        )
    } else {
        listOf(
            GoosePagePart.of("kinds", GooseSpacing.S8, leads = true, content = kinds),
            GoosePagePart.sections("stack", stack, above = GooseSpacing.S24, inSheet = true),
            GoosePagePart.of(RECENT, GooseSpacing.S24, content = recent),
            GoosePagePart.sections("usual", usual, above = GooseSpacing.S24, inSheet = true),
            GoosePagePart.of("figure", GooseSpacing.S16, content = figure),
            GoosePagePart.of("fields", GooseSpacing.S16, content = fields),
            GoosePagePart.of("preview", GooseSpacing.S16, content = preview),
            GoosePagePart.of("ruler", GooseSpacing.S16, content = ruler),
            GoosePagePart.of("settings", GooseSpacing.S24) { GooseRows(inSheet = true, rows = settings) },
            GoosePagePart.of("last", GoosePageSize.Section, content = last),
        )
    }
    GooseSheet(
        title = pane?.title ?: name?.takeIf { recentIsAway && recent != null } ?: title,
        dismiss = dismiss,
        footer = { if (pane != null) pane.footer() else footer() },
        modifier = modifier,
        paneLine = pane?.line,
        paneMark = pane?.mark,
        leading = pane?.let { GooseSheetLeading.Back(it.back) } ?: GooseSheetLeading.Close,
        action = pane?.action,
        actionIcon = pane?.actionIcon,
        question = question,
    ) {
        SheetParts(parts.filterNotNull(), opened = pane?.title) { recentIsAway = it }
    }
}

private const val RECENT = "recent"

/**
 * The slots of a sheet, one under the other. The sheet itself stands 24 between its title and the first of them. [away] says
 * when the recent items have scrolled out of sight. A pane, [opened], opens at its top however far the sheet was scrolled.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SheetParts(parts: List<GoosePagePart>, opened: String?, away: (Boolean) -> Unit) {
    val blank = remember { mutableStateListOf<String>() }
    val hasLead = parts.any { it.leads && it.name !in blank }
    val first = parts.firstOrNull { !it.leads && it.name !in blank }?.name
    val top = remember { BringIntoViewRequester() }
    // The 24 above the first slot belongs to the sheet, and comes into view with it.
    val above = with(LocalDensity.current) { GoosePageSize.First.toPx() }
    LaunchedEffect(opened) { top.bringIntoView(Rect(0f, -above, 1f, 0f)) }
    Column(Modifier.fillMaxWidth()) {
        Spacer(Modifier.fillMaxWidth().bringIntoViewRequester(top))
        for (part in parts) key(part.name) {
            val gap = when {
                // Tabs belong to the title: they stand 8 under it, not 24.
                part.leads -> part.gap - GoosePageSize.First
                part.name != first -> part.gap
                hasLead -> GoosePageSize.First
                else -> GooseSpacing.Zero
            }
            Column(
                Modifier.fillMaxWidth().gapAbove(gap)
                    .onSizeChanged {
                        if (it.height > 0) blank.remove(part.name) else if (part.name !in blank) blank.add(part.name)
                    }
                    .then(
                        // Its bounds are cut to what can be seen of it.
                        if (part.name == RECENT) Modifier.onGloballyPositioned { away(it.size.height > 0 && it.boundsInWindow().height <= 0f) } else Modifier,
                    ),
            ) { part.content?.invoke() }
        }
    }
}
