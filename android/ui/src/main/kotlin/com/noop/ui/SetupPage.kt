package com.noop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseText

data class SetupSource(val id: String, val title: String, val scope: String, val enabled: Boolean, val tag: String)

data class SetupRead(
    val title: String, val subtitle: String, val sources: List<SetupSource>,
    val version: String, val checked: Boolean, val consent: String, val skip: String,
    val terms: String, val disclaimer: String, val notice: String?,
    val points: List<Pair<String, String>>, val attest: String, val statements: List<String>, val footer: String,
)

sealed interface SetupPageIntent {
    data class Check(val value: Boolean) : SetupPageIntent
    data class Open(val id: String) : SetupPageIntent
    data object Skip : SetupPageIntent
    data object Terms : SetupPageIntent
}

@Composable
fun SetupPage(read: SetupRead, send: (SetupPageIntent) -> Unit) {
    val tokens = GooseTheme.tokens
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        GooseText(read.title, GooseType.SectionTitle, Modifier.semantics { heading() })
        GooseText(read.subtitle, GooseType.Body, color = tokens.textSecondary)
        Column {
            read.sources.forEach { source ->
                Column(
                    Modifier.fillMaxWidth().heightIn(min = 68.dp).testTag(source.tag)
                        .clickable(enabled = source.enabled, role = Role.Button) { send(SetupPageIntent.Open(source.id)) }
                        .padding(vertical = 8.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    GooseText(source.title, GooseType.RowTitle)
                    GooseText(source.scope, GooseType.Detail, color = tokens.textSecondary)
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(tokens.line))
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).heightIn(min = 60.dp).testTag("goose_setup_consent")
                    .toggleable(read.checked, role = Role.Checkbox) { send(SetupPageIntent.Check(it)) },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(Modifier.size(24.dp).background(tokens.raised, RoundedCornerShape(6.dp)), contentAlignment = Alignment.Center) {
                    GooseText(if (read.checked) "✓" else "□", GooseType.Button, Modifier.clearAndSetSemantics {})
                }
                Column {
                    GooseText(read.consent, GooseType.Body)
                    GooseText(read.version, GooseType.Detail, color = tokens.textSecondary)
                }
            }
            FoodActionPill(read.terms, primary = false, modifier = Modifier.heightIn(min = 48.dp),
                testTag = "goose_setup_terms") { send(SetupPageIntent.Terms) }
        }
        read.notice?.let {
            GooseText(it, GooseType.Body,
                Modifier.testTag("goose_setup_notice").semantics { liveRegion = LiveRegionMode.Polite },
                color = tokens.signalDestructive)
        }
        FoodActionPill(read.skip, primary = true, testTag = "goose_setup_skip") { send(SetupPageIntent.Skip) }
        GooseText(read.disclaimer, GooseType.Detail, color = tokens.textSecondary)
    }
}
