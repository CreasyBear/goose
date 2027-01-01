package com.noop.ui.designsystem.components

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** One section of a settings page: its title, and switch, value and link rows. */
typealias GooseSettingsSection = GooseSection

/**
 * Page type 6, Settings: choices and links, grouped by what the user wants to change. The twin of `GooseSettingsPage.swift`.
 *
 * - [hasDock]: true on More.
 * - [card]: the one thing to do or fix, on a page such as Store locked.
 * - [sections]: the page draws each title. Leave out a section that has nothing in it.
 * - [last]: a destructive action, alone.
 */
@Composable
fun GooseSettingsPage(
    header: GooseHeader,
    sections: List<GooseSettingsSection>,
    modifier: Modifier = Modifier,
    hasDock: Boolean = false,
    listState: LazyListState = rememberLazyListState(),
    card: (@Composable () -> Unit)? = null,
    last: (@Composable () -> Unit)? = null,
) = GoosePage(
    header, hasDock = hasDock,
    parts = listOf(GoosePagePart.of("card", GoosePageSize.First, content = card)) +
        sections.mapIndexed { index, section -> GoosePagePart.sections("section $index", listOf(section)) } +
        listOf(GoosePagePart.of("last", GoosePageSize.Section, content = last)),
    modifier = modifier, listState = listState,
)
