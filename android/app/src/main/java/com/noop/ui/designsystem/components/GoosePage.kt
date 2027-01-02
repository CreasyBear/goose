package com.noop.ui.designsystem.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import java.io.Serializable

object GoosePageSize {
    /** Wider screens centre a column this wide. */
    val Column = 430.dp

    /** The last row stops this far above the dock. */
    val ClearOfDock = GooseSpacing.S12

    /** A page without a dock ends this far above the bottom of the screen. */
    val End = 58.dp

    /** Under the header with its tabs or its range, before the first content. */
    val First = GooseSpacing.S24

    /** One section and the next. */
    val Section = GooseSpacing.S40
}

/**
 * One slot of a page type, with the gap above it. The page types make these. A screen never does.
 *
 * [gap] stands above it when something stands above it. The first content stands 24 under the header instead. [leads] is
 * for tabs or a range straight under the header: they belong to it, so what follows is still the first content.
 */
@Immutable
internal class GoosePagePart private constructor(
    val name: String,
    val gap: Dp,
    val leads: Boolean,
    val content: (@Composable () -> Unit)?,
    val list: GooseLongList?,
) {
    companion object {
        /** Nothing when the slot was not given. */
        fun of(name: String, above: Dp, leads: Boolean = false, content: (@Composable () -> Unit)?): GoosePagePart? =
            content?.let { GoosePagePart(name, above, leads, it, null) }

        fun list(name: String, above: Dp, list: GooseLongList): GoosePagePart = GoosePagePart(name, above, false, null, list)
    }
}

/**
 * The rows of a long list, one for each item: how many, the key of each, and its row. A row is made as it comes into view.
 *
 * **An item is a row.** Nobody can know of a row that was not made yet whether it will draw anything. So each stands at least as
 * high as a row of one line, and what has no row is left out of the items.
 */
@Immutable
internal class GooseLongList(val count: Int, val key: (Int) -> Serializable, val row: @Composable (Int) -> Unit)

/**
 * The base of every page. The twin of `GoosePage.swift`. A screen uses one of the seven page types, which are made of it:
 * [GooseHomePage], [GooseDetailPage], [GooseJournalPage], [GooseCapturePage], [GooseLibraryPage], [GooseSettingsPage] and
 * [GooseAnalysisPage].
 *
 * It owns the black page, the margin of 20, the 24 under the header and the 40 between sections, the pinned title line with
 * its hairline, the date line that scrolls away, the room at the end and the column of 430. [hasDock] is true on the four
 * tab pages: the shell draws the dock and the fade over it, and the page keeps clear of both. [listState] lets the shell take
 * a tab page back to its top.
 *
 * What a slot draws keeps to the margin. A plot and the Pond band leave it with [edgeToEdge].
 */
@Composable
internal fun GoosePage(
    header: GooseHeader,
    hasDock: Boolean,
    parts: List<GoosePagePart?>,
    modifier: Modifier,
    listState: LazyListState,
) {
    val hasDay = header.day != null
    val openSampleData = LocalGooseSampleData.current
    val scrolled by remember(listState) {
        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0 }
    }
    // The date line is the first thing in the list. Once it is past, the date comes up into the title line.
    val dateIsAway by remember(listState, hasDay) { derivedStateOf { hasDay && listState.firstVisibleItemIndex > 0 } }
    // The parts that turned out to draw nothing.
    val blank = remember { mutableStateListOf<String>() }
    val given = parts.filterNotNull()
    val first = given.firstOrNull { !it.leads && it.name !in blank }?.name
    val end = if (hasDock) GooseDockSize.top + GoosePageSize.ClearOfDock else GoosePageSize.End

    BoxWithConstraints(
        // Black behind the status bar too, so nothing shows under it.
        modifier.fillMaxSize().background(GooseTheme.tokens.page).statusBarsPadding()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
    ) {
        val margin = maxOf(GooseSpacing.PageMargin, (maxWidth - GoosePageSize.Column) / 2 + GooseSpacing.PageMargin)
        Column(Modifier.fillMaxSize()) {
            GooseHeaderTitleLine(header.copy(scrolled = scrolled), showsDate = dateIsAway, margin = margin)
            LazyColumn(
                // The keyboard takes its room from the page. The room at the end is counted from the bottom of the screen.
                Modifier.weight(1f).fillMaxWidth().imePadding(),
                state = listState,
                contentPadding = PaddingValues(start = margin, end = margin, bottom = end),
            ) {
                header.day?.let { day -> item(key = "date line") { GooseHeaderDateLine(day, margin = GooseSpacing.Zero) } }
                if (openSampleData != null && header.trailing is GooseHeaderTrailing.Action) {
                    item(key = "sample data") { GooseHeaderSampleLine(openSampleData, margin = GooseSpacing.Zero) }
                }
                for (part in given) {
                    val gap = if (part.name == first) GoosePageSize.First else part.gap
                    if (part.list != null) {
                        if (gap > GooseSpacing.Zero) item(key = part.name) { Spacer(Modifier.height(gap)) }
                        // A pair, never a text: the parts of the page have texts, and no id of a row can be one of them.
                        val key = { index: Int -> part.name to part.list.key(index) }
                        items(part.list.count, key = key) { index ->
                            Column(Modifier.fillMaxWidth()) {
                                if (index > 0) GooseRowLine()
                                Column(
                                    Modifier.fillMaxWidth().heightIn(min = gooseRowHeight(lines = 1, inSheet = false)),
                                    verticalArrangement = Arrangement.Center,
                                ) { part.list.row(index) }
                            }
                        }
                    } else {
                        item(key = part.name) {
                            Column(
                                Modifier.fillMaxWidth().gapAbove(gap).onSizeChanged {
                                    if (it.height > 0) blank.remove(part.name) else if (part.name !in blank) blank.add(part.name)
                                },
                            ) { part.content?.invoke() }
                        }
                    }
                }
            }
        }
    }
}

/** [gap] above it, and nothing at all when it has no height. */
internal fun Modifier.gapAbove(gap: Dp): Modifier = layout { measurable, constraints ->
    val content = measurable.measure(constraints)
    val above = if (content.height == 0) 0 else gap.roundToPx()
    layout(content.width, content.height + above) { content.placeRelative(0, above) }
}

/**
 * The rows of one section with the hairlines between them, and under them, 8 below, an optional line about them: "Used for
 * heart rate zones and energy burned", or what came of the last tap. The page types draw every section with this. A screen gives
 * them a [GooseSection], which says what counts as a row.
 */
@Composable
fun GooseRows(
    modifier: Modifier = Modifier,
    inSheet: Boolean = false,
    note: (@Composable () -> Unit)? = null,
    rows: @Composable () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Apart(GooseSpacing.S8, modifier) {
        Apart(RowLine, line = if (inSheet) tokens.line else tokens.faintLine, content = rows)
        if (note != null) Column(Modifier.fillMaxWidth()) { note() }
    }
}

/** The hairline between two rows. */
private val RowLine = 1.dp

/** One under the other, [gap] apart, with [line] filling each gap. A child that draws nothing takes no gap. */
@Composable
internal fun Apart(gap: Dp, modifier: Modifier = Modifier, line: Color? = null, content: @Composable () -> Unit) {
    // Where each gap starts. Set when the rows are measured, read when the lines are drawn.
    var gaps by remember { mutableStateOf(emptyList<Int>()) }
    val drawn = if (line == null) modifier else modifier.drawBehind {
        for (top in gaps) drawRect(line, Offset(0f, top.toFloat()), Size(size.width, gap.roundToPx().toFloat()))
    }
    Layout(content, drawn.fillMaxWidth()) { children, constraints ->
        val placed = children.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
        val between = gap.roundToPx()
        val starts = mutableListOf<Int>()
        var height = 0
        val tops = placed.map { child ->
            if (child.height > 0 && height > 0) {
                starts += height
                height += between
            }
            height.also { height += child.height }
        }
        gaps = starts
        layout(constraints.maxWidth, height) { placed.forEachIndexed { index, child -> child.placeRelative(0, tops[index]) } }
    }
}

/**
 * Lets a plot or the Pond band leave the page's side margin and reach both edges. Labels inside it keep the margin
 * themselves. Works on a page, in a card list and in a sheet: all have the same 20.
 */
@Suppress("ComposableNaming")
@Composable
fun edgeToEdge(content: @Composable () -> Unit) {
    Column(
        Modifier.layout { measurable, constraints ->
            val margin = GooseSpacing.PageMargin.roundToPx()
            val width = constraints.maxWidth + 2 * margin
            val whole = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
            layout(constraints.maxWidth, whole.height) { whole.placeRelative(-margin, 0) }
        },
    ) { content() }
}
