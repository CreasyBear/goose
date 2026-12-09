package com.noop.ui.today

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.noop.R
import com.noop.ui.AppChangelog
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseType
import com.noop.ui.uiString

/**
 * The in-app changelog, shown once after an update: what to expect, then one section per release, newest first.
 */
@Composable
fun WhatsNewSheet(onClose: () -> Unit) {
    GoosePageShell(
        title = "What's new",
        subtitle = "goose ${AppChangelog.CURRENT_VERSION}",
        onBack = onClose,
        trailing = { GooseTextDoor(text = uiString(R.string.l10n_whats_new_sheet_got_it_5b8027fa), onClick = onClose) },
    ) {
        item {
            GooseSection(title = "What to expect") {
                AppChangelog.expectations.forEach { e ->
                    Column {
                        Text(e.title, style = GooseType.RowTitle)
                        Text(e.body, style = GooseType.Body)
                        Spacer(Modifier.height(GooseSpacing.S12))
                    }
                }
            }
        }
        items(AppChangelog.releases) { release ->
            GooseSection(title = "v${release.version} · ${release.date}") {
                Text(release.title, style = GooseType.RowTitle)
                release.items.forEach { Text("· $it", style = GooseType.Body) }
            }
        }
    }
}
