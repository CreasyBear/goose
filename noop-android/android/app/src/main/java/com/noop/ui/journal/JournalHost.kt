package com.noop.ui.journal

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.components.GooseChoice
import com.noop.ui.designsystem.components.GooseChoiceOption
import com.noop.ui.presenter.JournalSegment
import java.time.LocalDate

internal const val JOURNAL_SEGMENTS_TAG = "journal_segments"

private val JOURNAL_TABS = JournalSegment.entries.map { GooseChoiceOption(it.name, it.label) }

/**
 * The Journal tab: Doses, Food and Behaviours. Each segment renders its own `GooseJournalPage` with a single header
 * and inset owner, receiving the shared tab switch via [LocalJournalTabs].
 */
@Composable
internal fun JournalHost(
    segment: JournalSegment,
    onSelectSegment: (JournalSegment) -> Unit,
    onActiveDayChanged: (JournalSegment, LocalDate) -> Unit,
    modifier: Modifier = Modifier,
    page: @Composable (segment: JournalSegment, onActiveDateChanged: (LocalDate) -> Unit) -> Unit,
) {
    val pages = rememberSaveableStateHolder()
    val reportActiveDay by rememberUpdatedState(onActiveDayChanged)
    val tabs: @Composable () -> Unit = {
        GooseChoice(
            options = JOURNAL_TABS,
            selected = segment.name,
            select = { id ->
                JournalSegment.entries.firstOrNull { it.name == id }?.let(onSelectSegment)
            },
            modifier = Modifier.testTag(JOURNAL_SEGMENTS_TAG),
        )
    }
    Column(modifier.fillMaxSize().background(GooseTheme.tokens.page)) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            CompositionLocalProvider(LocalJournalTabs provides tabs) {
                pages.SaveableStateProvider(segment.name) {
                    // Bound to the page's own segment, so a late report from a page on its way out is filed under that page.
                    page(segment, remember(segment) { { day: LocalDate -> reportActiveDay(segment, day) } })
                }
            }
        }
    }
}
