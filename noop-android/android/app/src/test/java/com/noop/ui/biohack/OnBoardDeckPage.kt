package com.noop.ui.biohack

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.noop.ui.journal.JournalPage

/**
 * The on-board deck as the Doses page hosts it: an item of a scrolling page, so its height is unbounded. Mounted in the
 * screen's bounded height instead, a `Column` gives each later row only the height the rows above it left, and a deck
 * taller than the screen measured its last rows at 0 dp (gate 2: fixture 01's compact line, the deck's last, was a
 * 0 dp row with its amount reported cut).
 */
@Composable
internal fun OnBoardDeckPage(lines: List<JournalPage.ExposureLine>, onOpen: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
        JournalExposureDeck(lines, onOpen = onOpen)
    }
}
