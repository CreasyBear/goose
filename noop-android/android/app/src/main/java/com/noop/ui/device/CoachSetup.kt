package com.noop.ui.device

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.ai.AiProvider
import com.noop.ai.CustomAiAuthHeader
import com.noop.ui.CoachViewModel
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTextField
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.today.CoachLanPreset
import com.noop.ui.today.isAllowedCustomCoachUrl

internal val ORDERED_COACH_PROVIDERS: List<Pair<AiProvider, String>> = listOf(
    AiProvider.ANTHROPIC to "Anthropic",
    AiProvider.OPENAI to "OpenAI",
    AiProvider.GEMINI to "Gemini",
    AiProvider.CUSTOM to "Local / LAN",
)

@Composable
internal fun CoachSetupPage(
    coachVm: CoachViewModel,
    coachEnabled: Boolean,
    provider: AiProvider,
    hasKey: Boolean,
    customConnected: Boolean,
    onBack: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val model by coachVm.model.collectAsStateWithLifecycle()
    val availableModels by coachVm.availableModels.collectAsStateWithLifecycle()
    val refreshingModels by coachVm.refreshingModels.collectAsStateWithLifecycle()
    val consent by coachVm.consent.collectAsStateWithLifecycle()
    val customBaseUrl by coachVm.customBaseUrl.collectAsStateWithLifecycle()
    val customAuthHeader by coachVm.customAuthHeader.collectAsStateWithLifecycle()
    val connectionTest by coachVm.connectionTest.collectAsStateWithLifecycle()
    val error by coachVm.error.collectAsStateWithLifecycle()

    GoosePageShell(
        title = "Private Coach",
        subtitle = if (coachEnabled) "Setup · BYOK or local LAN" else "Off · Zero network",
        onBack = onBack,
        trailing = {
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Rounded.Settings, contentDescription = "Coach settings", tint = tokens.contentSecondary)
            }
        },
    ) {
        item(key = "setup_access") {
            GooseSection(title = "Private Coach access", trailingDoor = if (coachEnabled) "Enabled" else "Off") {
                GooseSwitchRow(
                    title = "Enable Private Coach",
                    subtitle = "Default off · No network requests until enabled and triggered",
                    checked = coachEnabled,
                    onCheckedChange = onToggleEnabled,
                )
            }
        }
        item(key = "setup_provider") {
            CoachProviderSetup(
                coachEnabled = coachEnabled, provider = provider, model = model,
                availableModels = availableModels, refreshingModels = refreshingModels,
                hasKey = hasKey, customBaseUrl = customBaseUrl, customAuthHeader = customAuthHeader,
                customConnected = customConnected, connectionTest = connectionTest, error = error,
                onSelectProvider = { coachVm.selectProvider(context, it) },
                onSaveKey = { coachVm.saveKey(context, it) },
                onDisconnect = { coachVm.clearKey(context) },
                onCustomBaseUrlChange = { coachVm.setCustomBaseUrl(context, it) },
                onCustomAuthHeaderChange = { coachVm.setCustomAuthHeader(context, it) },
                onConnectCustom = { coachVm.connectCustom(context) },
                onSelectModel = { coachVm.selectModel(context, it) },
                onRefreshModels = { coachVm.refreshModels(context) },
                onTestConnection = { coachVm.testConnection(context) },
            )
        }
        item(key = "setup_consent") {
            GooseSection(title = "Data consent", trailingDoor = if (consent) "Allowed" else "Blocked", showBottomRule = false) {
                GooseSwitchRow(
                    title = "Share compact health summary",
                    subtitle = "Default off · Sends summarized metrics only when you ask",
                    checked = consent,
                    onCheckedChange = { coachVm.setConsent(context, it) },
                )
            }
        }
    }
}

/** Shared provider, endpoint, encrypted key, model, and connection test controls used by Settings and initial setup. */
@Composable
internal fun CoachProviderSetup(
    coachEnabled: Boolean,
    provider: AiProvider,
    model: String,
    availableModels: List<String>,
    refreshingModels: Boolean,
    hasKey: Boolean,
    customBaseUrl: String,
    customAuthHeader: CustomAiAuthHeader,
    customConnected: Boolean,
    connectionTest: Pair<Boolean, String>?,
    error: String?,
    onSelectProvider: (AiProvider) -> Unit,
    onSaveKey: (String) -> Unit,
    onDisconnect: () -> Unit,
    onCustomBaseUrlChange: (String) -> Unit,
    onCustomAuthHeaderChange: (CustomAiAuthHeader) -> Unit,
    onConnectCustom: () -> Unit,
    onSelectModel: (String) -> Unit,
    onRefreshModels: () -> Unit,
    onTestConnection: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    var keyDraft by remember(provider) { mutableStateOf("") }
    var customModelDraft by remember(provider, model) { mutableStateOf(model) }

    GooseSection(
        title = "Provider & model",
        trailingDoor = when {
            refreshingModels -> "Refreshing…"
            coachEnabled -> "Refresh"
            else -> null
        },
        onTrailingClick = if (coachEnabled && !refreshingModels) onRefreshModels else null,
    ) {
        GooseUnderlineTabs(items = ORDERED_COACH_PROVIDERS, selected = provider, onSelect = onSelectProvider)
        Spacer(Modifier.height(GooseSpacing.S12))

        if (provider == AiProvider.CUSTOM) {
            GooseTextField(
                value = customBaseUrl,
                onValueChange = onCustomBaseUrlChange,
                label = "LAN / local server URL",
                placeholder = "http://192.168.1.42:11434/v1",
            )
            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                CoachLanPreset.entries.forEach { preset ->
                    GooseTextDoor(text = preset.label, onClick = { onCustomBaseUrlChange(preset.baseUrl) })
                }
            }
            if (customBaseUrl.isNotBlank() && !isAllowedCustomCoachUrl(customBaseUrl)) {
                Text(
                    text = "Use http:// for localhost/LAN IPs or https:// for remote servers",
                    style = GooseType.Caption.copy(color = tokens.signalWarning),
                )
            }
            Spacer(Modifier.height(GooseSpacing.S8))
            GooseUnderlineTabs(
                items = CustomAiAuthHeader.entries.map { it to it.displayName },
                selected = customAuthHeader,
                onSelect = onCustomAuthHeaderChange,
            )
            Spacer(Modifier.height(GooseSpacing.S8))
            GooseTextField(
                value = keyDraft,
                onValueChange = { keyDraft = it },
                label = if (hasKey) "Optional key saved" else "Optional API key",
                placeholder = "Leave blank if unauthenticated",
            )
            Spacer(Modifier.height(GooseSpacing.S8))
            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                GoosePrimaryButton(
                    text = if (customConnected) "Reconnect" else "Connect Local / LAN",
                    enabled = coachEnabled && customBaseUrl.isNotBlank() && isAllowedCustomCoachUrl(customBaseUrl),
                    onClick = {
                        if (keyDraft.isNotBlank()) {
                            onSaveKey(keyDraft)
                            keyDraft = ""
                        }
                        onConnectCustom()
                    },
                    modifier = Modifier.weight(1f),
                )
                if (customConnected || hasKey) {
                    GooseGhostButton(text = "Disconnect", onClick = onDisconnect, modifier = Modifier.weight(1f))
                }
            }
        } else {
            GooseTextField(
                value = keyDraft,
                onValueChange = { keyDraft = it },
                label = if (hasKey) "Encrypted key saved (${provider.displayName})" else "API key (${provider.displayName})",
                placeholder = "Paste API key",
            )
            Spacer(Modifier.height(GooseSpacing.S8))
            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                GoosePrimaryButton(
                    text = "Save Key",
                    enabled = keyDraft.isNotBlank(),
                    onClick = {
                        onSaveKey(keyDraft)
                        keyDraft = ""
                    },
                    modifier = Modifier.weight(1f),
                )
                if (hasKey) {
                    GooseGhostButton(text = "Disconnect", onClick = onDisconnect, modifier = Modifier.weight(1f))
                }
            }
        }

        Spacer(Modifier.height(GooseSpacing.S12))
        GooseHairlineDivider()
        Spacer(Modifier.height(GooseSpacing.S8))

        if (availableModels.isNotEmpty()) {
            GooseUnderlineTabs(
                items = availableModels.take(8).map { it to it },
                selected = model,
                onSelect = { m ->
                    customModelDraft = m
                    onSelectModel(m)
                },
            )
            Spacer(Modifier.height(GooseSpacing.S8))
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            GooseTextField(
                value = customModelDraft,
                onValueChange = { customModelDraft = it },
                placeholder = "Model identifier",
                modifier = Modifier.weight(1f),
            )
            GooseGhostButton(
                text = "Set",
                enabled = customModelDraft.isNotBlank() && customModelDraft.trim() != model,
                onClick = { onSelectModel(customModelDraft) },
            )
        }

        Spacer(Modifier.height(GooseSpacing.S12))
        GooseGhostButton(
            text = "Test connection",
            icon = Icons.Rounded.Refresh,
            enabled = coachEnabled && (hasKey || (provider == AiProvider.CUSTOM && customBaseUrl.isNotBlank())),
            onClick = onTestConnection,
            modifier = Modifier.fillMaxWidth(),
        )
        connectionTest?.let { (ok, line) ->
            Spacer(Modifier.height(GooseSpacing.S4))
            Text(
                text = line.ifBlank { "Testing connection…" },
                style = GooseType.Caption.copy(
                    color = when {
                        line.isBlank() -> tokens.contentSecondary
                        ok -> tokens.signalRecoveryHigh
                        else -> tokens.signalWarning
                    },
                ),
            )
        }
        if (!error.isNullOrBlank()) {
            Spacer(Modifier.height(GooseSpacing.S4))
            Text(text = error, style = GooseType.Caption.copy(color = tokens.signalWarning))
        }
    }
}
