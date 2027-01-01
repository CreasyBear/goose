package com.noop.ui.designsystem.components

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.noop.ui.designsystem.GooseSpacing

/**
 * Page type 3, Day journal: what was taken, eaten or done on one day. The twin of `GooseJournalPage.swift`.
 *
 * The order is fixed here. Leave out a slot that has nothing to say: it leaves no gap.
 *
 * [active], [comingUp], [logged] and [related] take sections: the page draws each title, its rows and the hairlines between them.
 *
 * - [tabs]: Doses, Food, Behaviours. They belong to the header, 8 under it.
 * - [card]: something is due. It also stands while a dose is snoozed.
 * - [plot]: with the range choice under it.
 * - [active]: what is active now, one lane or row each. [comingUp]: the next dose of each running program.
 * - [logged]: newest first, with the "Log again" button `below`.
 * - [undo]: what can still be undone, only while something can.
 */
@Composable
fun GooseJournalPage(
    header: GooseHeader,
    tabs: @Composable () -> Unit,
    logged: List<GooseSection>,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    card: (@Composable () -> Unit)? = null,
    figure: (@Composable () -> Unit)? = null,
    plot: (@Composable () -> Unit)? = null,
    active: List<GooseSection> = emptyList(),
    comingUp: List<GooseSection> = emptyList(),
    undo: (@Composable () -> Unit)? = null,
    related: List<GooseSection> = emptyList(),
) = GoosePage(
    header, hasDock = true,
    parts = listOf(
        GoosePagePart.of("tabs", GooseSpacing.S8, leads = true, content = tabs),
        GoosePagePart.of("card", GoosePageSize.First, content = card),
        GoosePagePart.of("figure", GooseSpacing.S24, content = figure),
        GoosePagePart.of("plot", GooseSpacing.S24, content = plot),
        GoosePagePart.sections("active", active),
        GoosePagePart.sections("comingUp", comingUp),
        GoosePagePart.sections("logged", logged),
        GoosePagePart.of("undo", GoosePageSize.Section, content = undo),
        GoosePagePart.sections("related", related),
    ),
    modifier = modifier, listState = listState,
)
