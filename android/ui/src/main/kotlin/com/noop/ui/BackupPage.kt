package com.noop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

/** Value-only boundary. Provider URIs and grants never leave the native host. */
data class DataSettingsRead(
    val restriction: String? = null,
    val status: String? = null,
    val detail: String? = null,
    val enabled: Boolean = false,
    val retry: Boolean = false,
)

enum class BackupPageIntent { Export, Restore }

@Composable
internal fun DataAction(title: String, tag: String, enabled: Boolean, run: () -> Unit) {
    val colors = GooseTheme.tokens
    GooseText(title, GooseType.RowTitle, Modifier.fillMaxWidth().testTag(tag)
        .background(colors.raised, CircleShape).clickable(enabled = enabled, role = Role.Button, onClick = run)
        .padding(horizontal = GooseSpacing.PageMargin, vertical = GooseSpacing.S16),
        color = if (enabled) colors.textPrimary else colors.textSecondary)
}

@Composable
fun BackupPage(read: DataSettingsRead, send: (BackupPageIntent) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(GooseSpacing.PageMargin), Arrangement.spacedBy(GooseSpacing.S12)) {
        if (read.restriction != null) {
            GooseText(read.restriction, GooseType.RowTitle)
        } else {
            GooseText("Back up", GooseType.RowTitle)
            read.detail?.let { GooseText(it, GooseType.Detail, color = GooseTheme.tokens.textSecondary) }
            DataAction("Export a backup", "backup.export", read.enabled) { send(BackupPageIntent.Export) }
            GooseText("Restore", GooseType.RowTitle)
            GooseText("Choose a file. Goose asks before replacing your data.", GooseType.Detail,
                color = GooseTheme.tokens.textSecondary)
            DataAction("Restore a backup", "backup.restore", read.enabled) { send(BackupPageIntent.Restore) }
        }
    }
}
