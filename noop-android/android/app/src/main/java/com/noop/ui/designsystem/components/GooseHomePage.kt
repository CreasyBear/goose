package com.noop.ui.designsystem.components

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.noop.ui.designsystem.GooseSpacing

/**
 * Page type 1, Home. Today only. The twin of `GooseHomePage.swift`.
 *
 * The order is fixed here. Leave out a slot that has nothing to say: it leaves no gap. Loading, a past day and a day that did
 * not load are this page too, with `Loading` or `Missing` values and a card.
 *
 * - [card]: a dose is due, a day did not load, a strap must be paired. At most one. It also stands while a dose is snoozed.
 * - [metrics]: the rows alone. The page draws the hairlines between them.
 * - [onBoard], [logged], [vitals]: one section each. The page draws the title, the rows and the hairlines between them. The
 *   level plot stands `above` the rows of [onBoard].
 * - [undo]: what can still be undone, only while something can.
 * - [pond]: the band, [edgeToEdge]. [pondRow]: the row straight under it.
 */
@Composable
fun GooseHomePage(
    header: GooseHeader,
    dial: @Composable () -> Unit,
    dialKey: @Composable () -> Unit,
    metrics: @Composable () -> Unit,
    onBoard: GooseSection,
    logged: GooseSection,
    vitals: GooseSection,
    pond: @Composable () -> Unit,
    pondRow: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    card: (@Composable () -> Unit)? = null,
    undo: (@Composable () -> Unit)? = null,
) = GoosePage(
    header, hasDock = true,
    parts = listOf(
        GoosePagePart.of("card", GoosePageSize.First, content = card),
        GoosePagePart.of("dial", GoosePageSize.First, content = dial),
        GoosePagePart.of("dialKey", GooseSpacing.S12, content = dialKey),
        GoosePagePart.of("metrics", GooseSpacing.S24) { GooseRows(rows = metrics) },
        GoosePagePart.sections("onBoard", listOf(onBoard)),
        GoosePagePart.sections("logged", listOf(logged)),
        GoosePagePart.sections("vitals", listOf(vitals)),
        GoosePagePart.of("undo", GoosePageSize.Section, content = undo),
        GoosePagePart.of("pond", GoosePageSize.Section, content = pond),
        GoosePagePart.of("pondRow", GooseSpacing.Zero) { GooseRows(rows = pondRow) },
    ),
    modifier = modifier, listState = listState,
)
