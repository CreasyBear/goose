package com.noop.ui.designsystem.components

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.noop.ui.designsystem.GooseSpacing

/**
 * Page type 2, Metric detail: one measurement or one compound, for one day. The twin of `GooseDetailPage.swift`.
 *
 * The order is fixed here. Leave out a slot that has nothing to say: it leaves no gap.
 *
 * The slots after [history] take sections: the page draws each title, its rows and the hairlines between them.
 *
 * - [card]: a day did not load, something is refused, a sign of illness. Straight under the header.
 * - [stateLine]: one line, only when something is unusual: settling, no sleep found, too few nights.
 * - [history]: the plot, the range choice under it and the line that sums it up.
 * - [parts]: what it is made of. [source]: the night or the day it came from. [switches]: what changes it.
 * - [earlier]: three of them, then a row that opens all.
 * - [last]: a destructive action, alone. It does not need an Edit: where a program cannot be edited, [switches] holds the
 *   section "Editing" with its two sentences.
 */
@Composable
fun GooseDetailPage(
    header: GooseHeader,
    figure: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    card: (@Composable () -> Unit)? = null,
    stateLine: (@Composable () -> Unit)? = null,
    history: (@Composable () -> Unit)? = null,
    parts: List<GooseSection> = emptyList(),
    source: List<GooseSection> = emptyList(),
    switches: List<GooseSection> = emptyList(),
    earlier: List<GooseSection> = emptyList(),
    related: List<GooseSection> = emptyList(),
    last: (@Composable () -> Unit)? = null,
) = GoosePage(
    header, hasDock = false,
    parts = listOf(
        GoosePagePart.of("card", GoosePageSize.First, content = card),
        GoosePagePart.of("figure", GooseSpacing.S24, content = figure),
        GoosePagePart.of("stateLine", GooseSpacing.S16, content = stateLine),
        GoosePagePart.of("history", GooseSpacing.S24, content = history),
        GoosePagePart.sections("parts", parts),
        GoosePagePart.sections("source", source),
        GoosePagePart.sections("switches", switches),
        GoosePagePart.sections("earlier", earlier),
        GoosePagePart.sections("related", related),
        GoosePagePart.of("last", GoosePageSize.Section, content = last),
    ),
    modifier = modifier, listState = listState,
)
