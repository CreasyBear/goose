package com.noop.ui.glossary

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseCoreNavRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.glossary.GooseMethodWorking

/**
 * The statistical working behind a figure, one tap below it: a row that opens in place to the summary and its
 * key-value rows. A primary row states the plain effect; nothing here is needed to read the page.
 */
@Composable
fun GooseMethodDisclosure(working: GooseMethodWorking, modifier: Modifier = Modifier) {
    var open by rememberSaveable(working.title) { mutableStateOf(false) }
    Column(modifier.fillMaxWidth()) {
        GooseCoreNavRow(title = working.title, valueText = if (open) "Hide" else "Show", onClick = { open = !open })
        if (open) {
            CoreText(
                working.summary,
                Modifier.padding(vertical = GooseSpacing.S8),
                size = 12,
                color = GooseTheme.colors.contentSecondary,
            )
            working.rows.forEach { (key, value) -> GooseCoreNavRow(title = key, valueText = value) }
        }
    }
}
