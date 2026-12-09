package com.noop.ui.today

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.glossary.GooseMethodWorking

/**
 * The statistical working behind a figure, one tap below it: a row that opens in place to the summary and its
 * key-value rows. A primary row states the plain effect; nothing here is needed to read the page.
 */
@Composable
fun GooseMethodDisclosure(working: GooseMethodWorking, modifier: Modifier = Modifier) {
    var open by rememberSaveable(working.title) { mutableStateOf(false) }
    Column(modifier.fillMaxWidth()) {
        GooseRecordRow(title = working.title, expanded = open, showChevron = false, onClick = { open = !open })
        if (open) {
            Text(
                working.summary,
                Modifier.padding(vertical = GooseSpacing.S8),
                style = GooseType.Caption.copy(color = GooseTheme.tokens.contentSecondary),
            )
            working.rows.forEach { (key, value) -> GooseKeyValueRow(key = key, value = value) }
        }
    }
}
