package com.noop.ui.device

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.noop.R
import com.noop.ui.AppChangelog
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseCoreActionPill
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseUtilityScreen
import com.noop.ui.uiString
import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment

/**
 * The in-app changelog, shown once after an update: what to expect, then one section per release, newest first.
 */
@Composable
fun WhatsNewSheet(onClose: () -> Unit) {
    val colors = GooseTheme.colors
    GooseUtilityScreen(
        title = "What's new",
        subtitle = "goose ${AppChangelog.CURRENT_VERSION}",
        onBack = onClose,
        trailing = { GooseCoreActionPill(label = uiString(R.string.l10n_whats_new_sheet_got_it_5b8027fa), onClick = onClose) },
    ) {
        item {
            GooseSurface(Tier.Slab, Wash.None, false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
                CoreText("What to expect", role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4))
                AppChangelog.expectations.forEach { e ->
                    Column {
                        CoreText(e.title, size = 15, color = colors.contentPrimary)
                        CoreText(e.body, size = 14, color = colors.contentSecondary)
                        Spacer(Modifier.height(GooseSpacing.S12))
                    }
                }
            }}
        }
        items(AppChangelog.releases) { release ->
            GooseSurface(Tier.Slab, Wash.None, false, Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) { Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S12), Arrangement.spacedBy(GooseSpacing.S4)) {
                CoreText("v${release.version} · ${release.date}", role = GooseType.TabularSmall, color = GooseTheme.colors.contentSecondary, modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4))
                CoreText(release.title, size = 15, color = colors.contentPrimary)
                release.items.forEach { CoreText("· $it", size = 14, color = colors.contentSecondary) }
            }}
        }
    }
}
