package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.noop.ai.AiProvider
import com.noop.ai.CustomAiAuthHeader
import com.noop.core.CoreRead
import com.noop.core.runCatchingCancellable
import com.noop.prefs.NoopPrefs
import com.noop.ui.BottomBarStyleStore
import com.noop.ui.CoachBriefSettings
import com.noop.ui.CoachViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

internal fun formatBriefMinutesClock(minutesOfDay: Int): String {
    val clamped = minutesOfDay.coerceIn(0, CoachBriefSettings.MINUTES_PER_DAY - 1)
    return String.format(Locale.US, "%02d:%02d", clamped / 60, clamped % 60)
}

/**
 * Streamlined Layer B Private Coach Settings (`GooseRoute.CoachSettings`).
 *
 * Manages:
 * - Master Enable switch (`NoopPrefs.coachEnabled` + `CoachBriefScheduler.reschedule`, default OFF)
 * - Provider / Model / LAN URL / Encrypted Key + `Test connection`
 * - Single Data Access consent (`AiKeyStore.saveConsent`, default OFF)
 * - Optional Morning Brief schedule (`CoachBriefScheduler`, default OFF)
 * - Read-only token usage (`CoreCoach.CoachSettings.usage`) & `"How Coach works"` (`CoreCoach.info()`)
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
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
    var keyDraft by remember(provider) { mutableStateOf("") }
    var keyVisible by remember { mutableStateOf(false) }
    var customModelDraft by remember(provider, model) { mutableStateOf(model) }
    var howItWorksOpen by remember { mutableStateOf(false) }

    val hasKey = remember(keyVersion, provider) { hasProviderKey(context, provider) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            runCatchingCancellable { CoreRead.open(context) }
        }
        coachVm.loadBriefSettings(context)
        coachVm.loadCoachSettings()
        coachVm.loadInfo()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument)
            .navigationBarsPadding(),
    ) {
        GooseSubpageHeader(
            title = "Coach Settings",
            subtitle = if (coachEnabled) "PRIVATE COACH · LOCAL CONTROL" else "PRIVATE COACH · OFF",
            onBack = onBack,
            instrumentMode = true,
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
        ) {
            // 1. Master Enable (strictly 0 0 0 0 default OFF)
            GooseInstrumentPanel(
                title = "PRIVATE COACH",
                trailing = if (coachEnabled) "ON" else "OFF",
                trailingColor = if (coachEnabled) tokens.signalRecoveryHigh else tokens.contentTertiary,
            ) {
                GooseCoachSwitchRow(
                    title = "Enable Private Coach",
                    subtitle = "Default off · Disabling cancels scheduled briefs immediately",
                    checked = coachEnabled,
                    onCheckedChange = { on ->
                        coachVm.setCoachFeature(context, on)
                        coachEnabled = on
                    },
                )
            }

            Spacer(Modifier.height(10.dp))

            // 2. Provider, Endpoint, Key & Model
            GooseInstrumentPanel(
                title = "PROVIDER & MODEL",
                trailing = when {
                    refreshingModels -> "REFRESHING…"
                    coachEnabled -> "REFRESH"
                    else -> null
                },
                onTrailingClick = if (coachEnabled && !refreshingModels) {
                    { coachVm.refreshModels(context) }
                } else null,
            ) {
                GooseCoachProviderPills(
                    selected = provider,
                    onSelect = { coachVm.selectProvider(context, it) },
                )
                Spacer(Modifier.height(12.dp))

                if (provider == AiProvider.CUSTOM) {
                    OutlinedTextField(
                        value = customBaseUrl,
                        onValueChange = { coachVm.setCustomBaseUrl(context, it) },
                        placeholder = {
                            Text("http://192.168.1.42:11434/v1", style = GooseType.MonoCaption.copy(color = tokens.contentTertiary))
                        },
                        textStyle = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                        singleLine = true,
                        shape = GooseShapes.Card,
                        colors = coachFieldColors(tokens),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CoachLanPreset.entries.forEach { preset ->
                            CoachChip(
                                label = preset.label,
                                selected = customBaseUrl.trim() == preset.baseUrl,
                                onClick = { coachVm.setCustomBaseUrl(context, preset.baseUrl) },
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CustomAiAuthHeader.entries.forEach { hdr ->
                            CoachChip(
                                label = hdr.displayName,
                                selected = customAuthHeader == hdr,
                                onClick = { coachVm.setCustomAuthHeader(context, hdr) },
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = keyDraft,
                        onValueChange = { keyDraft = it },
                        placeholder = {
                            Text(
                                text = if (hasKey) "Optional key saved" else "Optional API key",
                                style = GooseType.Caption.copy(color = tokens.contentTertiary),
                            )
                        },
                        textStyle = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                        singleLine = true,
                        visualTransformation = if (keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { keyVisible = !keyVisible }) {
                                Icon(
                                    imageVector = if (keyVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (keyVisible) "Hide key" else "Show key",
                                    tint = tokens.contentSecondary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        },
                        shape = GooseShapes.Card,
                        colors = coachFieldColors(tokens),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GooseGhostButton(
                            text = if (customConnected) "Reconnect" else "Connect Local / LAN",
                            enabled = coachEnabled && customBaseUrl.isNotBlank() && isAllowedCustomCoachUrl(customBaseUrl),
                            onClick = {
                                if (keyDraft.isNotBlank()) {
                                    coachVm.saveKey(context, keyDraft)
                                    keyDraft = ""
                                }
                                coachVm.connectCustom(context)
                            },
                            modifier = Modifier.weight(1f),
                        )
                        if (customConnected || hasKey) {
                            GooseGhostButton(
                                text = "Disconnect",
                                accent = tokens.signalWarning,
                                onClick = { coachVm.disconnect(context) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                } else {
                    OutlinedTextField(
                        value = keyDraft,
                        onValueChange = { keyDraft = it },
                        placeholder = {
                            Text(
                                text = if (hasKey) "Encrypted key saved" else "Paste API key",
                                style = GooseType.Caption.copy(color = tokens.contentTertiary),
                            )
                        },
                        textStyle = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                        singleLine = true,
                        visualTransformation = if (keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { keyVisible = !keyVisible }) {
                                Icon(
                                    imageVector = if (keyVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (keyVisible) "Hide key" else "Show key",
                                    tint = tokens.contentSecondary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        },
                        shape = GooseShapes.Card,
                        colors = coachFieldColors(tokens),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GoosePrimaryButton(
                            text = "Save Key",
                            enabled = keyDraft.isNotBlank(),
                            onClick = {
                                coachVm.saveKey(context, keyDraft)
                                keyDraft = ""
                            },
                            modifier = Modifier.weight(1f),
                        )
                        if (hasKey) {
                            GooseGhostButton(
                                text = "Disconnect",
                                accent = tokens.signalWarning,
                                onClick = { coachVm.disconnect(context) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                GooseHairlineDivider()
                Spacer(Modifier.height(10.dp))

                if (availableModels.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        availableModels.take(8).forEach { m ->
                            CoachChip(
                                label = m,
                                selected = m == model,
                                onClick = {
                                    customModelDraft = m
                                    coachVm.selectModel(context, m)
                                },
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = customModelDraft,
                        onValueChange = { customModelDraft = it },
                        placeholder = { Text("Model id", style = GooseType.MonoCaption.copy(color = tokens.contentTertiary)) },
                        textStyle = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                        singleLine = true,
                        shape = GooseShapes.Card,
                        colors = coachFieldColors(tokens),
                        modifier = Modifier.weight(1f),
                    )
                    GooseGhostButton(
                        text = "Set",
                        enabled = customModelDraft.isNotBlank() && customModelDraft.trim() != model,
                        onClick = { coachVm.selectModel(context, customModelDraft) },
                    )
                }

                Spacer(Modifier.height(12.dp))
                GooseGhostButton(
                    text = "Test connection",
                    icon = Icons.Rounded.Refresh,
                    enabled = coachEnabled,
                    onClick = { coachVm.testConnection(context) },
                    modifier = Modifier.fillMaxWidth(),
                )
                connectionTest?.let { (ok, line) ->
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = line.ifBlank { "Testing connection…" },
                        style = GooseType.MonoCaption.copy(
                            color = when {
                                line.isBlank() -> tokens.contentSecondary
                                ok -> tokens.signalRecoveryHigh
                                else -> tokens.signalWarning
                            },
                        ),
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            // 3. Single Data-Sharing Consent (canonical concise factual concierge voice)
            GooseInstrumentPanel(
                title = "DATA ACCESS",
                trailing = if (consent) "ALLOWED" else "BLOCKED",
                trailingColor = if (consent) tokens.signalRecoveryHigh else tokens.contentTertiary,
            ) {
                GooseCoachSwitchRow(
                    title = "Share compact health summary",
                    subtitle = "Default off · Controls whether biometric context can be read by Coach",
                    checked = consent,
                    onCheckedChange = { coachVm.setConsent(context, it) },
                )
            }

            Spacer(Modifier.height(10.dp))

            // 5. Morning Brief Schedule (default OFF)
            GooseInstrumentPanel(
                title = "MORNING BRIEF SCHEDULE",
                trailing = if (briefEnabled && coachEnabled) formatBriefMinutesClock(briefMinutes) else "OFF",
                trailingColor = if (briefEnabled && coachEnabled) tokens.signalRecoveryHigh else tokens.contentTertiary,
            ) {
                GooseCoachSwitchRow(
                    title = "Daily morning brief",
                    subtitle = "Default off · Local notification once daily at your chosen time",
                    checked = briefEnabled,
                    onCheckedChange = { on -> coachVm.setBriefEnabled(context, on) },
                )
                if (briefEnabled) {
                    GooseHairlineDivider()
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("BRIEF TIME", style = GooseType.MonoLabel.copy(color = tokens.contentTertiary))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CoachCompactActionPill(
                                label = "−30m",
                                accent = tokens.contentSecondary,
                                onClick = {
                                    val next = (briefMinutes - 30 + CoachBriefSettings.MINUTES_PER_DAY) % CoachBriefSettings.MINUTES_PER_DAY
                                    coachVm.setBriefMinutes(context, next)
                                },
                            )
                            Text(
                                text = formatBriefMinutesClock(briefMinutes),
                                style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                            )
                            CoachCompactActionPill(
                                label = "+30m",
                                accent = tokens.contentSecondary,
                                onClick = {
                                    val next = (briefMinutes + 30) % CoachBriefSettings.MINUTES_PER_DAY
                                    coachVm.setBriefMinutes(context, next)
                                },
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    GooseGhostButton(
                        text = if (briefGenerating) "Generating brief…" else "Generate brief now",
                        enabled = coachEnabled && !briefGenerating,
                        onClick = { coachVm.generateBriefNow(context) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    briefStatus?.let { status ->
                        Spacer(Modifier.height(6.dp))
                        Text(status, style = GooseType.MonoCaption.copy(color = tokens.signalWarning))
                    }
                }
            }

            // 6. Token Usage
            val usageRows = coachSettings?.usage.orEmpty()
            if (usageRows.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                GooseInstrumentPanel(title = "TOKEN USAGE") {
                    usageRows.forEachIndexed { idx, row ->
                        GooseInstrumentKvRow(
                            key = row.title.uppercase(Locale.US),
                            value = row.line,
                            delta = row.detail,
                            showRule = idx < usageRows.lastIndex,
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // 7. How Coach Works
            Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                GooseHairlineRow(
                    title = "How Coach works",
                    subtitle = "Privacy boundary, tool evidence & local LAN mode",
                    onClick = { howItWorksOpen = true },
                )
                GooseHairlineDivider()
            }

            Spacer(Modifier.height(28.dp))
        }
    }

    if (howItWorksOpen) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { howItWorksOpen = false },
            sheetState = sheetState,
            containerColor = tokens.surfaceSlab,
            contentColor = tokens.contentPrimary,
            shape = GooseShapes.Sheet,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = info?.infoTitle?.ifBlank { "HOW COACH WORKS" }?.uppercase(Locale.US) ?: "HOW COACH WORKS",
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                )
                val coreSections = info?.sections.orEmpty()
                if (coreSections.isNotEmpty()) {
                    coreSections.forEach { (heading, paras) ->
                        Text(heading, style = GooseType.CardTitle.copy(color = tokens.contentPrimary))
                        paras.forEach { p ->
                            Text(p, style = GooseType.Body.copy(color = tokens.contentSecondary))
                        }
                    }
                } else {
                    Text("Strict opt-in privacy", style = GooseType.CardTitle.copy(color = tokens.contentPrimary))
                    Text(
                        text = "Private Coach is off by default with zero network traffic. Enable it with your own cloud key or a local LAN server such as Ollama or LM Studio.",
                        style = GooseType.Body.copy(color = tokens.contentSecondary),
                    )
                    Text("Evidence-backed answers", style = GooseType.CardTitle.copy(color = tokens.contentPrimary))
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
                Spacer(Modifier.height(14.dp))
            }
        }
    }
}
