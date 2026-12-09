package com.noop.ui.device

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.noop.core.CoreRead
import com.noop.core.runCatchingCancellable
import com.noop.prefs.NoopPrefs
import com.noop.ui.BottomBarStyleStore
import com.noop.ui.CoachBriefSettings
import com.noop.ui.CoachViewModel
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseModalSheet
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStepperRow
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.today.hasProviderKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

internal fun formatBriefMinutesClock(minutesOfDay: Int): String {
    val clamped = minutesOfDay.coerceIn(0, CoachBriefSettings.MINUTES_PER_DAY - 1)
    return String.format(Locale.US, "%02d:%02d", clamped / 60, clamped % 60)
}

/**
 * Private Coach settings (`GooseRoute.CoachSettings`).
 * All 4 network/data gates remain fail-closed off by default.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GooseCoachSettingsScreen(
    onBack: () -> Unit,
    coachVm: CoachViewModel = viewModel(),
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens

    val provider by coachVm.provider.collectAsStateWithLifecycle()
    val model by coachVm.model.collectAsStateWithLifecycle()
    val availableModels by coachVm.availableModels.collectAsStateWithLifecycle()
    val refreshingModels by coachVm.refreshingModels.collectAsStateWithLifecycle()
    val consent by coachVm.consent.collectAsStateWithLifecycle()
    val customBaseUrl by coachVm.customBaseUrl.collectAsStateWithLifecycle()
    val customAuthHeader by coachVm.customAuthHeader.collectAsStateWithLifecycle()
    val customConnected by coachVm.customConnected.collectAsStateWithLifecycle()
    val keyVersion by coachVm.keyVersion.collectAsStateWithLifecycle()
    val connectionTest by coachVm.connectionTest.collectAsStateWithLifecycle()
    val coachSettings by coachVm.coachSettings.collectAsStateWithLifecycle()
    val info by coachVm.info.collectAsStateWithLifecycle()
    val briefEnabled by coachVm.briefEnabled.collectAsStateWithLifecycle()
    val briefMinutes by coachVm.briefMinutes.collectAsStateWithLifecycle()
    val briefGenerating by coachVm.briefGenerating.collectAsStateWithLifecycle()
    val briefStatus by coachVm.briefStatus.collectAsStateWithLifecycle()

    @Suppress("UNUSED_VARIABLE")
    val barCoachFlag = BottomBarStyleStore.coachEnabled

    var coachEnabled by remember { mutableStateOf(NoopPrefs.coachEnabled(context)) }
    var howItWorksOpen by remember { mutableStateOf(false) }
    val hasKey = remember(keyVersion, provider) { hasProviderKey(context, provider) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { runCatchingCancellable { CoreRead.open(context) } }
        coachVm.loadBriefSettings(context)
        coachVm.loadCoachSettings()
        coachVm.loadInfo()
    }

    GoosePageShell(
        title = "Coach Settings",
        subtitle = if (coachEnabled) "Private Coach · Local control" else "Private Coach · Off",
        onBack = onBack,
    ) {
        item(key = "master_enable") {
            GooseSection(title = "Private Coach", trailingDoor = if (coachEnabled) "On" else "Off") {
                GooseSwitchRow(
                    title = "Enable Private Coach",
                    subtitle = "Default off · Disabling cancels scheduled briefs immediately",
                    checked = coachEnabled,
                    onCheckedChange = { on ->
                        coachVm.setCoachFeature(context, on)
                        coachEnabled = on
                    },
                )
            }
        }

        item(key = "provider_and_model") {
            CoachProviderSetup(
                coachEnabled = coachEnabled, provider = provider, model = model,
                availableModels = availableModels, refreshingModels = refreshingModels,
                hasKey = hasKey, customBaseUrl = customBaseUrl, customAuthHeader = customAuthHeader,
                customConnected = customConnected, connectionTest = connectionTest, error = null,
                onSelectProvider = { coachVm.selectProvider(context, it) },
                onSaveKey = { coachVm.saveKey(context, it) },
                onDisconnect = { coachVm.disconnect(context) },
                onCustomBaseUrlChange = { coachVm.setCustomBaseUrl(context, it) },
                onCustomAuthHeaderChange = { coachVm.setCustomAuthHeader(context, it) },
                onConnectCustom = { coachVm.connectCustom(context) },
                onSelectModel = { coachVm.selectModel(context, it) },
                onRefreshModels = { coachVm.refreshModels(context) },
                onTestConnection = { coachVm.testConnection(context) },
            )
        }

        item(key = "data_access") {
            GooseSection(title = "Data access", trailingDoor = if (consent) "Allowed" else "Blocked") {
                GooseSwitchRow(
                    title = "Share compact health summary",
                    subtitle = "Default off · Controls whether biometric context can be read by Coach",
                    checked = consent,
                    onCheckedChange = { coachVm.setConsent(context, it) },
                )
            }
        }

        item(key = "morning_brief") {
            GooseSection(
                title = "Morning brief schedule",
                trailingDoor = if (briefEnabled && coachEnabled) formatBriefMinutesClock(briefMinutes) else "Off",
            ) {
                GooseSwitchRow(
                    title = "Daily morning brief",
                    subtitle = "Default off · Local notification once daily at your chosen time",
                    checked = briefEnabled,
                    onCheckedChange = { on -> coachVm.setBriefEnabled(context, on) },
                )
                if (briefEnabled) {
                    GooseHairlineDivider()
                    GooseStepperRow(
                        title = "Brief time",
                        subtitle = "30-minute steps",
                        valueText = formatBriefMinutesClock(briefMinutes),
                        onDecrement = {
                            val next = (briefMinutes - 30 + CoachBriefSettings.MINUTES_PER_DAY) % CoachBriefSettings.MINUTES_PER_DAY
                            coachVm.setBriefMinutes(context, next)
                        },
                        onIncrement = {
                            val next = (briefMinutes + 30) % CoachBriefSettings.MINUTES_PER_DAY
                            coachVm.setBriefMinutes(context, next)
                        },
                    )
                    Spacer(Modifier.height(GooseSpacing.S8))
                    GooseGhostButton(
                        text = if (briefGenerating) "Generating brief…" else "Generate brief now",
                        enabled = coachEnabled && !briefGenerating,
                        onClick = { coachVm.generateBriefNow(context) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    briefStatus?.let { status ->
                        Spacer(Modifier.height(GooseSpacing.S4))
                        Text(status, style = GooseType.Caption.copy(color = tokens.signalWarning))
                    }
                }
            }
        }

        val usageRows = coachSettings?.usage.orEmpty()
        if (usageRows.isNotEmpty()) item(key = "token_usage") {
            GooseSection(title = "Token usage") {
                usageRows.forEachIndexed { idx, row ->
                    GooseKeyValueRow(key = row.title, value = row.line, delta = row.detail, showRule = idx < usageRows.lastIndex)
                }
            }
        }

        item(key = "how_it_works") {
            GooseSection(title = "About Coach", showBottomRule = false) {
                GooseRecordRow(
                    title = "How Coach works",
                    subtitle = "Privacy boundary, tool evidence & local LAN mode",
                    onClick = { howItWorksOpen = true },
                )
            }
        }
    }

    if (howItWorksOpen) {
        GooseModalSheet(
            onDismissRequest = { howItWorksOpen = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            title = info?.infoTitle?.ifBlank { "How Coach works" } ?: "How Coach works",
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
                verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
            ) {
                val coreSections = info?.sections.orEmpty()
                if (coreSections.isNotEmpty()) {
                    coreSections.forEach { (heading, paras) ->
                        Text(heading, style = GooseType.RowTitle.copy(color = tokens.contentPrimary))
                        paras.forEach { p -> Text(p, style = GooseType.Body.copy(color = tokens.contentSecondary)) }
                    }
                } else {
                    Text("Strict opt-in privacy", style = GooseType.RowTitle.copy(color = tokens.contentPrimary))
                    Text(
                        text = "Private Coach is off by default with zero network traffic. Enable it with your own cloud key or a local LAN server such as Ollama or LM Studio.",
                        style = GooseType.Body.copy(color = tokens.contentSecondary),
                    )
                    Text("Evidence-backed answers", style = GooseType.RowTitle.copy(color = tokens.contentPrimary))
                    Text(
                        text = "When data sharing is enabled, replies cite the exact local data sources read and keep all draft actions read-only until you confirm.",
                        style = GooseType.Body.copy(color = tokens.contentSecondary),
                    )
                }
                GooseGhostButton(
                    text = info?.done?.ifBlank { "Done" } ?: "Done",
                    onClick = { howItWorksOpen = false },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
