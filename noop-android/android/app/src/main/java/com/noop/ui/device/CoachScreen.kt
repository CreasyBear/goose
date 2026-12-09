package com.noop.ui.device

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.noop.ai.AiProvider
import com.noop.ai.ChatMsg
import com.noop.core.CoreCoachDrafts
import com.noop.core.CoreRead
import com.noop.core.runCatchingCancellable
import com.noop.prefs.NoopPrefs
import com.noop.ui.BottomBarStyleStore
import com.noop.ui.CoachHandoff
import com.noop.ui.CoachViewModel
import com.noop.ui.CoachVoiceInput
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTextField
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.today.hasProviderKey
import com.noop.ui.today.isCoachConfigured
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Private Coach (`GooseRoute.Coach`).
 * Strictly honors all 4 fail-closed `0 0 0 0` default-network gates.
 */
@Composable
fun GooseCoachScreen(
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
    coachVm: CoachViewModel = viewModel(),
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val provider by coachVm.provider.collectAsStateWithLifecycle()
    val customConnected by coachVm.customConnected.collectAsStateWithLifecycle()
    val keyVersion by coachVm.keyVersion.collectAsStateWithLifecycle()

    @Suppress("UNUSED_VARIABLE")
    val barCoachFlag = BottomBarStyleStore.coachEnabled
    var coachEnabled by remember { mutableStateOf<Boolean?>(null) }
    var hasKey by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(context, barCoachFlag, provider, keyVersion) {
        val (enabledVal, keyVal) = withContext(Dispatchers.IO) {
            NoopPrefs.coachEnabled(context) to hasProviderKey(context, provider)
        }
        coachEnabled = enabledVal
        hasKey = keyVal
    }
    val resolvedCoachEnabled = coachEnabled
    val resolvedHasKey = hasKey
    if (resolvedCoachEnabled == null || resolvedHasKey == null) {
        Box(Modifier.fillMaxSize().background(tokens.surfaceCanvas).navigationBarsPadding())
        return
    }
    val configured = remember(provider, resolvedHasKey, customConnected) {
        isCoachConfigured(provider = provider, hasKey = resolvedHasKey, customConnected = customConnected)
    }
    if (!resolvedCoachEnabled || !configured) {
        CoachSetupPage(
            coachVm = coachVm, coachEnabled = resolvedCoachEnabled, provider = provider,
            hasKey = resolvedHasKey, customConnected = customConnected, onBack = onBack,
            onToggleEnabled = { on -> coachVm.setCoachFeature(context, on); coachEnabled = on },
            onOpenSettings = onOpenSettings,
        )
        return
    }
    CoachConversationPage(coachVm = coachVm, provider = provider, onBack = onBack, onOpenSettings = onOpenSettings)
}

@Composable
private fun CoachConversationPage(
    coachVm: CoachViewModel,
    provider: AiProvider,
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val model by coachVm.model.collectAsStateWithLifecycle()
    val consent by coachVm.consent.collectAsStateWithLifecycle()
    val coachName by coachVm.coachName.collectAsStateWithLifecycle()
    val messages by coachVm.messages.collectAsStateWithLifecycle()
    val sending by coachVm.sending.collectAsStateWithLifecycle()
    val error by coachVm.error.collectAsStateWithLifecycle()
    val keyRejected by coachVm.keyRejected.collectAsStateWithLifecycle()
    val canDeepen by coachVm.canDeepen.collectAsStateWithLifecycle()
    val chrome by coachVm.chrome.collectAsStateWithLifecycle()
    val suggestions by coachVm.suggestions.collectAsStateWithLifecycle()

    var historyOpen by remember { mutableStateOf(false) }
    var memoryOpen by remember { mutableStateOf(false) }
    var draftPreviewOpen by remember { mutableStateOf(false) }
    var drafts by remember { mutableStateOf<CoreCoachDrafts.Drafts?>(null) }
    var editingReceipt by remember { mutableStateOf<ChatMsg.Saved?>(null) }
    val listState = rememberLazyListState()

    LaunchedEffect(coachVm) {
        drafts = withContext(Dispatchers.IO) {
            runCatchingCancellable { CoreRead.open(context); CoreCoachDrafts.drafts(context) }.getOrNull()
        }
        coachVm.loadCoachName()
        coachVm.refreshSuggestions()
        coachVm.markSeen()
        val pendingCard = CoachHandoff.consumeCard()
        val pendingPrompt = if (pendingCard == null) CoachHandoff.consume() else null
        if (pendingCard != null) {
            coachVm.askAboutCard(context, pendingCard.first, pendingCard.second)
        } else if (pendingPrompt != null) {
            coachVm.send(context, pendingPrompt)
        } else {
            coachVm.loadPersistedMessagesIfNeeded()
            coachVm.retireStaleConversationIfNeeded()
            coachVm.consumeScheduledBriefIfAny(context)
            coachVm.refreshChrome()
        }
    }

    LaunchedEffect(sending) {
        if (!sending) {
            drafts = withContext(Dispatchers.IO) {
                runCatchingCancellable { CoreRead.open(context); CoreCoachDrafts.drafts(context) }.getOrNull()
            }
        }
    }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.lastIndex)
    }

    val providerSubtitle = buildString {
        append(if (provider == AiProvider.CUSTOM) "Local LAN" else provider.displayName)
        if (model.isNotBlank()) append(" · $model")
    }
    val hasPendingDraft = drafts?.let { it.routine != null || it.workout != null || it.goalId != null } == true

    Column(Modifier.fillMaxSize().background(tokens.surfaceCanvas).navigationBarsPadding().imePadding()) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            GoosePageShell(
                title = coachName.ifBlank { "Private Coach" },
                subtitle = providerSubtitle,
                onBack = onBack,
                listState = listState,
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { historyOpen = true }) {
                            Icon(Icons.Rounded.History, contentDescription = "Coach conversation history", tint = tokens.contentSecondary)
                        }
                        IconButton(onClick = { memoryOpen = true }) {
                            Icon(Icons.Rounded.Psychology, contentDescription = "Coach memory", tint = tokens.contentSecondary)
                        }
                        IconButton(onClick = onOpenSettings) {
                            Icon(Icons.Rounded.Settings, contentDescription = "Coach settings", tint = tokens.contentSecondary)
                        }
                    }
                },
            ) {
                if (!consent) item(key = "consent_off") {
                    GooseStatusStrip(
                        title = "Health summary sharing is off",
                        detail = "General coaching only until health context is enabled",
                        dotColor = tokens.contentTertiary, actionLabel = "Enable",
                        onAction = { coachVm.setConsent(context, true) },
                        modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
                    )
                    GooseHairlineDivider()
                }
                if (hasPendingDraft) item(key = "pending_draft") {
                    GooseStatusStrip(
                        title = "Draft proposal ready",
                        detail = drafts?.routine?.title ?: drafts?.workout?.header ?: "Goal & routine proposal",
                        dotColor = tokens.signalStrain, actionLabel = "Review",
                        onAction = { draftPreviewOpen = true },
                        modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
                    )
                    GooseHairlineDivider()
                }
                if (!error.isNullOrBlank()) item(key = "coach_error") {
                    GooseStatusStrip(
                        title = error.orEmpty(),
                        detail = if (keyRejected) "Check API key in Coach Settings" else null,
                        dotColor = tokens.signalWarning, detailMaxLines = 2,
                        actionLabel = if (keyRejected) "Settings" else "Dismiss",
                        onAction = { if (keyRejected) onOpenSettings() else coachVm.clearError() },
                        modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
                    )
                    GooseHairlineDivider()
                }
                if (messages.isEmpty()) {
                    item(key = "suggested_prompts") {
                        GooseSection(title = "Suggested prompts", showBottomRule = false) {
                            suggestions.forEachIndexed { idx, prompt ->
                                if (idx > 0) GooseHairlineDivider()
                                GooseRecordRow(title = prompt, subtitleMaxLines = 2, onClick = { coachVm.send(context, prompt) })
                            }
                        }
                    }
                } else {
                    itemsIndexed(items = messages, key = { idx, msg -> "${msg.id}_$idx" }, contentType = { _, msg -> msg.role }) { idx, msg ->
                        val isLastAssistant = idx == messages.lastIndex && msg.role == "assistant"
                        CoachTurnItem(
                            msg = msg, isLastAssistant = isLastAssistant, sending = sending, canDeepen = canDeepen,
                            followUps = if (isLastAssistant && !sending) chrome.cardSuggestions.ifEmpty { coachVm.followUpSuggestions }.take(3) else emptyList(),
                            onStop = { coachVm.stopReply() },
                            onRegenerate = { coachVm.regenerate(deeper = false) },
                            onDeepen = { coachVm.regenerate(deeper = true) },
                            onFollowUp = { coachVm.send(context, it) },
                            onConfirmReceipt = { id -> coachVm.receipt("confirm", id) },
                            onEditReceipt = { saved -> editingReceipt = saved },
                            onForgetReceipt = { id -> coachVm.receipt("remove", id) },
                        )
                    }
                }
            }
        }
        GooseHairlineDivider()
        CoachComposer(sending = sending, onSend = { text -> coachVm.send(context, text) }, onStop = { coachVm.stopReply() })
    }

    CoachConversationModals(
        coachVm = coachVm, historyOpen = historyOpen, onDismissHistory = { historyOpen = false },
        memoryOpen = memoryOpen, onDismissMemory = { memoryOpen = false },
        draftPreviewOpen = draftPreviewOpen, drafts = drafts,
        onDraftsUpdated = { updated ->
            drafts = updated
            if (updated == null || (updated.routine == null && updated.workout == null && updated.goalId == null)) draftPreviewOpen = false
        },
        onDismissDraftPreview = { draftPreviewOpen = false },
        editingReceipt = editingReceipt, onDismissEditingReceipt = { editingReceipt = null },
    )
}

@Composable
private fun CoachComposer(sending: Boolean, onSend: (String) -> Unit, onStop: () -> Unit) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    var inputText by rememberSaveable { mutableStateOf("") }
    var voiceRecording by remember { mutableStateOf(false) }
    var voiceBase by remember { mutableStateOf("") }
    var voiceError by remember { mutableStateOf<String?>(null) }

    val voiceInput = remember(context) {
        CoachVoiceInput(
            context = context,
            onPartial = { partial ->
                val base = voiceBase.trim()
                inputText = if (base.isEmpty()) partial else "$base $partial"
            },
            onFinal = { finalText ->
                voiceRecording = false
                val trimmed = finalText.trim()
                if (trimmed.isNotEmpty()) {
                    val base = voiceBase.trim()
                    inputText = if (base.isEmpty()) trimmed else "$base $trimmed"
                }
            },
            onError = { err -> voiceRecording = false; voiceError = err },
        )
    }
    DisposableEffect(voiceInput) {
        onDispose { voiceInput.stop(); voiceInput.destroy(); voiceRecording = false }
    }
    val voiceAvailable = remember(voiceInput) { runCatching { voiceInput.isAvailable() }.getOrDefault(false) }
    val micPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            voiceError = null; voiceBase = inputText; voiceInput.start(); voiceRecording = voiceInput.recording()
        } else {
            voiceError = "Microphone permission required"
        }
    }

    Column(Modifier.fillMaxWidth().background(tokens.surfaceCanvas).padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8)) {
        if (!voiceError.isNullOrBlank()) {
            Text(voiceError.orEmpty(), style = GooseType.Caption.copy(color = tokens.signalWarning))
            Spacer(Modifier.height(GooseSpacing.S4))
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            GooseTextField(
                value = inputText,
                onValueChange = { inputText = it; voiceError = null },
                placeholder = if (voiceRecording) "Listening on device…" else "Ask Private Coach…",
                singleLine = false,
                modifier = Modifier.weight(1f),
            )
            if (voiceAvailable) {
                IconButton(onClick = {
                    voiceError = null
                    if (voiceRecording) {
                        voiceInput.stop(); voiceRecording = false
                    } else if (voiceInput.isPermissionGranted()) {
                        voiceBase = inputText; voiceInput.start(); voiceRecording = voiceInput.recording()
                    } else {
                        micPermissionLauncher.launch(voiceInput.requiredPermission)
                    }
                }) {
                    Icon(
                        imageVector = if (voiceRecording) Icons.Rounded.GraphicEq else Icons.Rounded.Mic,
                        contentDescription = if (voiceRecording) "Stop voice input" else "Start on-device voice input",
                        tint = if (voiceRecording) tokens.signalLabActive else tokens.contentPrimary,
                    )
                }
            }
            val canSend = inputText.isNotBlank() && !sending
            IconButton(
                enabled = sending || canSend,
                onClick = {
                    if (sending) onStop() else {
                        if (voiceRecording) { voiceInput.stop(); voiceRecording = false }
                        val text = inputText.trim()
                        if (text.isNotEmpty()) { inputText = ""; onSend(text) }
                    }
                },
            ) {
                Icon(
                    imageVector = if (sending) Icons.Rounded.Stop else Icons.AutoMirrored.Rounded.Send,
                    contentDescription = if (sending) "Stop reply" else "Send message",
                    tint = when {
                        sending -> tokens.signalWarning
                        canSend -> tokens.contentDoor
                        else -> tokens.contentTertiary
                    },
                )
            }
        }
    }
}
