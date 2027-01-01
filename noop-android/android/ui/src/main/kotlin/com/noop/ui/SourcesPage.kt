package com.noop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

enum class SourcesPageIntent { Permissions, Retry }

@Composable
fun SourcesPage(read: DataSettingsRead, send: (SourcesPageIntent) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(GooseSpacing.PageMargin), Arrangement.spacedBy(GooseSpacing.S12)) {
        if (read.restriction != null) {
            GooseText(read.restriction, GooseType.RowTitle)
        } else {
            read.status?.let { GooseText(it, GooseType.RowTitle) }
            if (read.retry) DataAction("Retry counts", "sources.retry", true) { send(SourcesPageIntent.Retry) }
            read.detail?.let { GooseText(it, GooseType.Detail, color = GooseTheme.tokens.textSecondary) }
            DataAction("Permissions", "sources.permissions", read.enabled) { send(SourcesPageIntent.Permissions) }
        }
    }
}
