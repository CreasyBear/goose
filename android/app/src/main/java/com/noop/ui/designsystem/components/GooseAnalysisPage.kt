package com.noop.ui.designsystem.components

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.noop.ui.designsystem.GooseSpacing

/**
 * Page type 7, Analysis: several measurements on one time axis, over many days. The twin of `GooseAnalysisPage.swift`.
 *
 * There is no figure. The plots are the answer. The order is fixed here. Leave out a slot that has nothing to say: it leaves
 * no gap.
 *
 * [findings] and [related] take sections: the page draws each title, its rows and the hairlines between them.
 *
 * - [hasDock]: true on Trends.
 * - [range]: above the plots, because it changes them all. It belongs to the header, 8 under it.
 * - [card]: the days did not load.
 * - [plots]: [edgeToEdge], on one shared time axis. On the dose calendar the month, with its key.
 * - [choose]: options, each with its mark, under the plots.
 * - [findings]: rows, each with the number of nights behind it. On the dose calendar the chosen day's doses, then "Doses taken".
 */
@Composable
fun GooseAnalysisPage(
    header: GooseHeader,
    plots: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    hasDock: Boolean = false,
    listState: LazyListState = rememberLazyListState(),
    range: (@Composable () -> Unit)? = null,
    card: (@Composable () -> Unit)? = null,
    choose: (@Composable () -> Unit)? = null,
    findings: List<GooseSection> = emptyList(),
    related: List<GooseSection> = emptyList(),
) = GoosePage(
    header, hasDock = hasDock,
    parts = listOf(
        GoosePagePart.of("range", GooseSpacing.S8, leads = true, content = range),
        GoosePagePart.of("card", GoosePageSize.First, content = card),
        GoosePagePart.of("plots", GooseSpacing.S24, content = plots),
        GoosePagePart.of("choose", GooseSpacing.S16, content = choose),
        GoosePagePart.sections("findings", findings),
        GoosePagePart.sections("related", related),
    ),
    modifier = modifier, listState = listState,
)
