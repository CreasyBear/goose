package com.noop.ui.designsystem.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType

/**
 * Nothing here yet: what is missing, one sentence on what fills it, and one button. It stands on the page, not in a card.
 * The twin of `GooseEmptyState.swift`.
 */
@Composable
fun GooseEmptyState(title: String, sentence: String, modifier: Modifier = Modifier, button: GooseAction? = null) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
        Column(
            Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
            verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4),
        ) {
            GooseText(title, GooseType.RowTitle)
            if (sentence.isNotEmpty()) GooseText(sentence, GooseType.Body)
        }
        if (button != null) {
            GooseButton(action = button, kind = GooseButtonKind.Secondary, modifier = Modifier.fillMaxWidth())
        }
    }
}
