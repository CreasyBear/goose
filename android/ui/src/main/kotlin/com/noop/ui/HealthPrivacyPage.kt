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

enum class HealthPrivacyPageIntent { Close }

/** The system can request this explanation before a store or permission request exists. */
@Composable
fun HealthPrivacyPage(read: DataSettingsRead, send: (HealthPrivacyPageIntent) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(GooseSpacing.PageMargin), Arrangement.spacedBy(GooseSpacing.S12)) {
        GooseText("How goose handles Health Connect data", GooseType.RowTitle)
        GooseText("Goose stores imports in a private database on this phone. It uses the data for sleep, recovery, workout and nutrition calculations.", GooseType.Detail)
        GooseText("No accounts or remote analytics", GooseType.RowTitle)
        GooseText("You can choose to export a file or send data to your own server.", GooseType.Detail)
        GooseText("Change access", GooseType.RowTitle)
        GooseText("In Health Connect, open App permissions and choose Goose. You can revoke individual permissions. Earlier imports stay on this phone.", GooseType.Detail)
        read.restriction?.let { GooseText(it, GooseType.Detail, color = GooseTheme.tokens.textSecondary) }
        DataAction("Close", "privacy.close", true) { send(HealthPrivacyPageIntent.Close) }
    }
}
