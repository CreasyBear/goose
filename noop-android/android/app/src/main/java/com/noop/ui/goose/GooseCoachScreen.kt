package com.noop.ui.goose

import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.noop.ai.AiProvider
import com.noop.ai.ChatMsg
import com.noop.ai.CustomAiAuthHeader
import com.noop.core.CoreCoach
import com.noop.core.CoreCoachDrafts
import com.noop.core.CoreRead
import com.noop.core.runCatchingCancellable
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.ui.BottomBarStyleStore
import com.noop.ui.CoachHandoff
import com.noop.ui.CoachViewModel
import com.noop.ui.CoachVoiceInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 100% Native Editorial Dawn Private Coach (`GooseRoute.Coach`).
 *
 * - Strictly honors all 4 fail-closed `0 0 0 0` default-network gates (`NoopPrefs.coachEnabled`,
 *   `AiKeyStore` provider-pinned key / LAN server, `AiKeyStore.readConsent`, `CoachBriefSettings.enabled`).
 * - Zero legacy Forge imports, zero raw hex colors, zero raw `fontSize` overrides, zero C16 copy.
 * - Lazy-instantiated via `viewModel()` only when navigated to Coach.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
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
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(tokens.surfaceInstrument)
                .navigationBarsPadding(),
        )
        return
    }
    val configured = remember(provider, resolvedHasKey, customConnected) {
        isCoachConfigured(provider = provider, hasKey = resolvedHasKey, customConnected = customConnected)
    }
    val showConversation = resolvedCoachEnabled && configured

    if (!showConversation) {
        GooseCoachSetupHost(
            coachVm = coachVm,
            coachEnabled = resolvedCoachEnabled,
            provider = provider,
            hasKey = resolvedHasKey,
            onBack = onBack,
            onToggleEnabled = { on ->
                coachVm.setCoachFeature(context, on)
                coachEnabled = on
            },
            onOpenSettings = onOpenSettings,
        )
        return
    }

    GooseCoachConversationContent(
        coachVm = coachVm,
        provider = provider,
        onBack = onBack,
        onOpenSettings = onOpenSettings,
    )
}

@Composable
private fun GooseCoachSetupHost(
    coachVm: CoachViewModel,
    coachEnabled: Boolean,
    provider: AiProvider,
    hasKey: Boolean,
    onBack: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val model by coachVm.model.collectAsStateWithLifecycle()
    val availableModels by coachVm.availableModels.collectAsStateWithLifecycle()
    val refreshingModels by coachVm.refreshingModels.collectAsStateWithLifecycle()
    val consent by coachVm.consent.collectAsStateWithLifecycle()
    val customBaseUrl by coachVm.customBaseUrl.collectAsStateWithLifecycle()
    val customAuthHeader by coachVm.customAuthHeader.collectAsStateWithLifecycle()
    val connectionTest by coachVm.connectionTest.collectAsStateWithLifecycle()
    val error by coachVm.error.collectAsStateWithLifecycle()

    GooseCoachSetupContent(
        coachEnabled = coachEnabled,
        provider = provider,
        model = model,
        availableModels = availableModels,
        refreshingModels = refreshingModels,
        consent = consent,
        hasKey = hasKey,
        customBaseUrl = customBaseUrl,
        customAuthHeader = customAuthHeader,
        connectionTest = connectionTest,
        error = error,
        onBack = onBack,
        onToggleEnabled = onToggleEnabled,
        onSelectProvider = { coachVm.selectProvider(context, it) },
        onSaveKey = { coachVm.saveKey(context, it) },
        onClearKey = { coachVm.clearKey(context) },
        onCustomBaseUrlChange = { coachVm.setCustomBaseUrl(context, it) },
        onCustomAuthHeaderChange = { coachVm.setCustomAuthHeader(context, it) },
        onConnectCustom = { coachVm.connectCustom(context) },
        onSelectModel = { coachVm.selectModel(context, it) },
        onRefreshModels = { coachVm.refreshModels(context) },
        onToggleConsent = { coachVm.setConsent(context, it) },
        onTestConnection = { coachVm.testConnection(context) },
        onOpenSettings = onOpenSettings,
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun GooseCoachConversationContent(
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
        // Ensure SwiftCore store is open on IO before any CoreCoach.* reads on cold entry.
        drafts = withContext(Dispatchers.IO) {
            runCatchingCancellable {
                CoreRead.open(context)
                CoreCoachDrafts.drafts(context)
            }.getOrNull()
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
                runCatchingCancellable {
                    CoreRead.open(context)
                    CoreCoachDrafts.drafts(context)
                }.getOrNull()
            }
        }
    }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    val activeTitle = coachName.ifBlank { "Private Coach" }
    val providerSubtitle = buildString {
        append(if (provider == AiProvider.CUSTOM) "LOCAL LAN" else provider.displayName.uppercase(Locale.US))
        if (model.isNotBlank()) {
            append(" · ")
            append(model.uppercase(Locale.US))
        }
    }

    val hasPendingDraft = drafts?.let { d ->
        d.routine != null || d.workout != null || d.goalId != null
    } == true

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument)
            .navigationBarsPadding()
            .imePadding(),
    ) {
        GooseSubpageHeader(
            title = activeTitle,
            subtitle = providerSubtitle,
            onBack = onBack,
            instrumentMode = true,
            trailing = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { historyOpen = true }) {
                        Icon(
                            imageVector = Icons.Rounded.History,
                            contentDescription = "Coach conversation history",
                            tint = tokens.contentSecondary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    IconButton(onClick = { memoryOpen = true }) {
                        Icon(
                            imageVector = Icons.Rounded.Psychology,
                            contentDescription = "Coach memory",
                            tint = tokens.contentSecondary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            imageVector = Icons.Rounded.Settings,
                            contentDescription = "Coach settings",
                            tint = tokens.contentSecondary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            },
        )

        if (!consent) {
            Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                GooseStatusStrip(
                    title = "Health summary sharing is off",
                    detail = "General coaching only until health context is enabled",
                    dotColor = tokens.contentTertiary,
                    actionLabel = "ENABLE",
                    onAction = { coachVm.setConsent(context, true) },
                )
                GooseHairlineDivider()
            }
        }

        if (hasPendingDraft) {
            Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                GooseQuietSlab(onClick = { draftPreviewOpen = true }) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "DRAFT PROPOSAL READY",
                                style = GooseType.MonoLabel.copy(color = tokens.signalStrain),
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = drafts?.routine?.title
                                    ?: drafts?.workout?.header
                                    ?: "Goal & routine proposal",
                                style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = "REVIEW ›",
                            style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
                        )
                    }
                }
            }
        }

        if (!error.isNullOrBlank()) {
            Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                GooseStatusStrip(
                    title = error.orEmpty(),
                    detail = if (keyRejected) "Check API key in Coach Settings" else null,
                    dotColor = tokens.signalWarning,
                    detailMaxLines = 2,
                    actionLabel = if (keyRejected) "SETTINGS" else "DISMISS",
                    onAction = {
                        if (keyRejected) onOpenSettings() else coachVm.clearError()
                    },
                )
                GooseHairlineDivider()
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (messages.isEmpty()) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 20.dp),
                ) {
                    item(key = "suggestions_header", contentType = "section_header") {
                        Text(
                            text = "SUGGESTED PROMPTS",
                            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                        )
                        Spacer(Modifier.height(10.dp))
                    }
                    itemsIndexed(
                        items = suggestions,
                        key = { idx, prompt -> "suggestion_${idx}_${prompt.hashCode()}" },
                        contentType = { _, _ -> "suggestion_row" },
                    ) { idx, prompt ->
                        GooseHairlineRow(
                            icon = Icons.Rounded.AutoAwesome,
                            iconTint = tokens.contentSecondary,
                            title = prompt,
                            onClick = { coachVm.send(context, prompt) },
                        )
                        if (idx < suggestions.lastIndex) GooseHairlineDivider()
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    itemsIndexed(
                        items = messages,
                        key = { idx, msg -> "${msg.id}_$idx" },
                        contentType = { _, msg -> msg.role },
                    ) { idx, msg ->
                        val isLastAssistant = idx == messages.lastIndex && msg.role == "assistant"
                        if (msg.role == "user") {
                            CoachUserBubble(text = msg.text)
                        } else {
                            CoachAssistantTurn(
                                msg = msg,
                                isLastAssistant = isLastAssistant,
                                sending = sending,
                                canDeepen = canDeepen,
                                followUps = if (isLastAssistant && !sending) {
                                    chrome.cardSuggestions.ifEmpty { coachVm.followUpSuggestions }.take(3)
                                } else {
                                    emptyList()
                                },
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
        }

        GooseGridRule()
        GooseCoachComposerBar(
            sending = sending,
            onSend = { text -> coachVm.send(context, text) },
            onStop = { coachVm.stopReply() },
        )
    }

    GooseCoachConversationModals(
        coachVm = coachVm,
        historyOpen = historyOpen,
        onDismissHistory = { historyOpen = false },
        memoryOpen = memoryOpen,
        onDismissMemory = { memoryOpen = false },
        draftPreviewOpen = draftPreviewOpen,
        drafts = drafts,
        onDraftsUpdated = { updated ->
            drafts = updated
            if (updated == null || (updated.routine == null && updated.workout == null && updated.goalId == null)) {
                draftPreviewOpen = false
            }
        },
        onDismissDraftPreview = { draftPreviewOpen = false },
        editingReceipt = editingReceipt,
        onDismissEditingReceipt = { editingReceipt = null },
    )
}

@Composable
private fun GooseCoachComposerBar(
    sending: Boolean,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
) {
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
            onError = { err ->
                voiceRecording = false
                voiceError = err
            },
        )
    }
    DisposableEffect(voiceInput) {
        onDispose {
            voiceInput.stop()
            voiceInput.destroy()
            voiceRecording = false
        }
    }
    val voiceAvailable = remember(voiceInput) {
        runCatching { voiceInput.isAvailable() }.getOrDefault(false)
    }
    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            voiceError = null
            voiceBase = inputText
            voiceInput.start()
            voiceRecording = voiceInput.recording()
        } else {
            voiceError = "Microphone permission required"
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.surfaceCanvas)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        if (!voiceError.isNullOrBlank()) {
            Text(
                text = voiceError.orEmpty(),
                style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
            )
            Spacer(Modifier.height(6.dp))
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = inputText,
                onValueChange = {
                    inputText = it
                    voiceError = null
                },
                placeholder = {
                    Text(
                        text = if (voiceRecording) "Listening on device…" else "Ask Private Coach…",
                        style = GooseType.Body.copy(color = tokens.contentTertiary),
                    )
                },
                textStyle = GooseType.Body.copy(color = tokens.contentPrimary),
                minLines = 1,
                maxLines = 4,
                shape = GooseShapes.Card,
                colors = coachFieldColors(tokens),
                modifier = Modifier.weight(1f),
            )
            if (voiceAvailable) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(GooseShapes.Card)
                        .background(
                            if (voiceRecording) tokens.signalLabActive.copy(alpha = 0.16f)
                            else tokens.surfaceElevated,
                        )
                        .border(
                            width = 0.5.dp,
                            color = if (voiceRecording) tokens.signalLabActive else tokens.borderGridRule,
                            shape = GooseShapes.Card,
                        )
                        .goosePressable(pressedScale = 0.95f, role = Role.Button) {
                            voiceError = null
                            if (voiceRecording) {
                                voiceInput.stop()
                                voiceRecording = false
                            } else if (voiceInput.isPermissionGranted()) {
                                voiceBase = inputText
                                voiceInput.start()
                                voiceRecording = voiceInput.recording()
                            } else {
                                micPermissionLauncher.launch(voiceInput.requiredPermission)
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (voiceRecording) Icons.Rounded.GraphicEq else Icons.Rounded.Mic,
                        contentDescription = if (voiceRecording) "Stop voice input" else "Start on-device voice input",
                        tint = if (voiceRecording) tokens.signalLabActive else tokens.contentPrimary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            val canSend = inputText.isNotBlank() && !sending
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(GooseShapes.Card)
                    .background(
                        when {
                            sending -> tokens.surfaceElevated
                            canSend -> tokens.surfaceActionPrimary
                            else -> tokens.surfaceSlab
                        },
                    )
                    .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
                    .goosePressable(
                        enabled = sending || canSend,
                        pressedScale = 0.95f,
                        role = Role.Button,
                    ) {
                        if (sending) {
                            onStop()
                        } else {
                            if (voiceRecording) {
                                voiceInput.stop()
                                voiceRecording = false
                            }
                            val text = inputText.trim()
                            if (text.isNotEmpty()) {
                                inputText = ""
                                onSend(text)
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (sending) Icons.Rounded.Stop else Icons.AutoMirrored.Rounded.Send,
                    contentDescription = if (sending) "Stop reply" else "Send message",
                    tint = when {
                        sending -> tokens.signalWarning
                        canSend -> tokens.contentOnActionPrimary
                        else -> tokens.contentTertiary
                    },
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun GooseCoachConversationModals(
    coachVm: CoachViewModel,
    historyOpen: Boolean,
    onDismissHistory: () -> Unit,
    memoryOpen: Boolean,
    onDismissMemory: () -> Unit,
    draftPreviewOpen: Boolean,
    drafts: CoreCoachDrafts.Drafts?,
    onDraftsUpdated: (CoreCoachDrafts.Drafts?) -> Unit,
    onDismissDraftPreview: () -> Unit,
    editingReceipt: ChatMsg.Saved?,
    onDismissEditingReceipt: () -> Unit,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()

    if (historyOpen) {
        GooseCoachHistorySheet(
            onDismiss = onDismissHistory,
            onPicked = {
                onDismissHistory()
                coachVm.showCoreConversation()
            },
        )
    }

    if (memoryOpen) {
        GooseCoachMemorySheet(
            onDismiss = onDismissMemory,
        )
    }

    if (draftPreviewOpen && drafts != null) {
        GooseCoachDraftPreviewSheet(
            drafts = drafts,
            onDismiss = onDismissDraftPreview,
            onAct = { op, id ->
                scope.launch {
                    val updated = withContext(Dispatchers.IO) {
                        runCatchingCancellable {
                            CoreRead.open(context)
                            CoreCoachDrafts.drafts(context, op = op, id = id)
                        }.getOrNull()
                    }
                    onDraftsUpdated(updated)
                }
            },
            onRefreshDrafts = {
                scope.launch {
                    val updated = withContext(Dispatchers.IO) {
                        runCatchingCancellable {
                            CoreRead.open(context)
                            CoreCoachDrafts.drafts(context)
                        }.getOrNull()
                    }
                    onDraftsUpdated(updated)
                }
            },
        )
    }

    editingReceipt?.let { saved ->
        var editedText by remember(saved.id) { mutableStateOf(saved.text) }
        AlertDialog(
            onDismissRequest = onDismissEditingReceipt,
            containerColor = tokens.surfaceSlab,
            titleContentColor = tokens.contentPrimary,
            textContentColor = tokens.contentSecondary,
            title = { Text("Edit Coach Memory", style = GooseType.CardTitle) },
            text = {
                OutlinedTextField(
                    value = editedText,
                    onValueChange = { editedText = it },
                    textStyle = GooseType.Body.copy(color = tokens.contentPrimary),
                    shape = GooseShapes.Card,
                    colors = coachFieldColors(tokens),
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val trimmed = editedText.trim()
                        if (trimmed.isNotEmpty()) {
                            coachVm.receipt("update", saved.id, trimmed)
                        }
                        onDismissEditingReceipt()
                    },
                ) {
                    Text("Save", style = GooseType.TabularSmall.copy(color = tokens.contentPrimary))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissEditingReceipt) {
                    Text("Cancel", style = GooseType.TabularSmall.copy(color = tokens.contentTertiary))
                }
            },
        )
    }
}

// =============================================================================
// SETUP PANEL (UNCONFIGURED / DISABLED STATE)
// =============================================================================

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GooseCoachSetupContent(
    coachEnabled: Boolean,
    provider: AiProvider,
    model: String,
    availableModels: List<String>,
    refreshingModels: Boolean,
    consent: Boolean,
    hasKey: Boolean,
    customBaseUrl: String,
    customAuthHeader: CustomAiAuthHeader,
    connectionTest: Pair<Boolean, String>?,
    error: String?,
    onBack: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onSelectProvider: (AiProvider) -> Unit,
    onSaveKey: (String) -> Unit,
    onClearKey: () -> Unit,
    onCustomBaseUrlChange: (String) -> Unit,
    onCustomAuthHeaderChange: (CustomAiAuthHeader) -> Unit,
    onConnectCustom: () -> Unit,
    onSelectModel: (String) -> Unit,
    onRefreshModels: () -> Unit,
    onToggleConsent: (Boolean) -> Unit,
    onTestConnection: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    var keyDraft by remember(provider) { mutableStateOf("") }
    var keyVisible by remember { mutableStateOf(false) }
    var customModelDraft by remember(provider, model) { mutableStateOf(model) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument)
            .navigationBarsPadding(),
    ) {
        GooseSubpageHeader(
            title = "Private Coach",
            subtitle = if (coachEnabled) "SETUP · BYOK OR LOCAL LAN" else "OFF · ZERO NETWORK",
            onBack = onBack,
            instrumentMode = true,
            trailing = {
                IconButton(onClick = onOpenSettings) {
                    Icon(
                        imageVector = Icons.Rounded.Settings,
                        contentDescription = "Coach settings",
                        tint = tokens.contentSecondary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            },
        )

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(bottom = 28.dp),
        ) {
            item(key = "setup_access", contentType = "panel") {
                GooseInstrumentPanel(
                    title = "PRIVATE COACH ACCESS",
                    trailing = if (coachEnabled) "ENABLED" else "OFF",
                    trailingColor = if (coachEnabled) tokens.signalRecoveryHigh else tokens.contentTertiary,
                ) {
                    GooseCoachSwitchRow(
                        title = "Enable Private Coach",
                        subtitle = "Default off · No network requests until enabled and triggered",
                        checked = coachEnabled,
                        onCheckedChange = onToggleEnabled,
                    )
                }
                Spacer(Modifier.height(10.dp))
            }

            item(key = "setup_provider", contentType = "panel") {
                GooseInstrumentPanel(
                    title = "PROVIDER",
                    trailing = if (provider == AiProvider.CUSTOM) "LOCAL LAN" else provider.displayName.uppercase(Locale.US),
                ) {
                    GooseCoachProviderPills(
                        selected = provider,
                        onSelect = onSelectProvider,
                    )

                    Spacer(Modifier.height(14.dp))

                    if (provider == AiProvider.CUSTOM) {
                        Text(
                            text = "LAN / LOCAL SERVER BASE URL",
                            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                        )
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            value = customBaseUrl,
                            onValueChange = onCustomBaseUrlChange,
                            placeholder = {
                                Text(
                                    text = "http://192.168.1.42:11434/v1",
                                    style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                                )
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
                                    onClick = { onCustomBaseUrlChange(preset.baseUrl) },
                                )
                            }
                        }
                        if (customBaseUrl.isNotBlank() && !isAllowedCustomCoachUrl(customBaseUrl)) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = "Use http:// for localhost/LAN IPs or https:// for remote servers",
                                style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
                            )
                        }

                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = "OPTIONAL AUTH HEADER",
                            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                        )
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CustomAiAuthHeader.entries.forEach { hdr ->
                                CoachChip(
                                    label = hdr.displayName,
                                    selected = customAuthHeader == hdr,
                                    onClick = { onCustomAuthHeaderChange(hdr) },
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
                        GoosePrimaryButton(
                            text = "Connect Local / LAN Server",
                            enabled = coachEnabled && customBaseUrl.isNotBlank() && isAllowedCustomCoachUrl(customBaseUrl),
                            onClick = {
                                if (keyDraft.isNotBlank()) {
                                    onSaveKey(keyDraft)
                                    keyDraft = ""
                                }
                                onConnectCustom()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        Text(
                            text = "ENCRYPTED API KEY (${provider.displayName.uppercase(Locale.US)})",
                            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                        )
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            value = keyDraft,
                            onValueChange = { keyDraft = it },
                            placeholder = {
                                Text(
                                    text = if (hasKey) "Key saved in Android Keystore" else "Paste API key",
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
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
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
                                GooseGhostButton(
                                    text = "Clear",
                                    accent = tokens.signalWarning,
                                    onClick = onClearKey,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
            }

            item(key = "setup_model", contentType = "panel") {
                GooseInstrumentPanel(
                    title = "MODEL",
                    trailing = when {
                        refreshingModels -> "REFRESHING…"
                        coachEnabled -> "REFRESH"
                        else -> null
                    },
                    onTrailingClick = if (coachEnabled && !refreshingModels) onRefreshModels else null,
                ) {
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
                                        onSelectModel(m)
                                    },
                                )
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = customModelDraft,
                            onValueChange = { customModelDraft = it },
                            placeholder = {
                                Text(
                                    text = "Model identifier",
                                    style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                                )
                            },
                            textStyle = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                            singleLine = true,
                            shape = GooseShapes.Card,
                            colors = coachFieldColors(tokens),
                            modifier = Modifier.weight(1f),
                        )
                        GooseGhostButton(
                            text = "Set",
                            enabled = customModelDraft.isNotBlank() && customModelDraft.trim() != model,
                            onClick = { onSelectModel(customModelDraft) },
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
            }

            item(key = "setup_consent", contentType = "panel") {
                GooseInstrumentPanel(
                    title = "DATA CONSENT & CONNECTION",
                    trailing = if (consent) "CONSENT ON" else "CONSENT OFF",
                    trailingColor = if (consent) tokens.signalRecoveryHigh else tokens.contentTertiary,
                ) {
                    GooseCoachSwitchRow(
                        title = "Share compact health summary",
                        subtitle = "Default off · Sends summarized metrics only when you ask",
                        checked = consent,
                        onCheckedChange = onToggleConsent,
                    )
                    Spacer(Modifier.height(12.dp))
                    GooseGhostButton(
                        text = "Test connection",
                        icon = Icons.Rounded.Refresh,
                        enabled = coachEnabled && (hasKey || (provider == AiProvider.CUSTOM && customBaseUrl.isNotBlank())),
                        onClick = onTestConnection,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    connectionTest?.let { (ok, line) ->
                        Spacer(Modifier.height(8.dp))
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
                    if (!error.isNullOrBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = error,
                            style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
                        )
                    }
                }
            }
        }
    }
}

// =============================================================================
// TRANSCRIPT TURNS, EVIDENCE CHAIN, INLINE CHART/CARD & MEMORY RECEIPTS
// =============================================================================

@Composable
private fun CoachUserBubble(text: String) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
    ) {
        Box(
            modifier = Modifier
                .widthIn(max = 300.dp)
                .clip(GooseShapes.Sheet)
                .background(tokens.surfaceSlab)
                .border(0.5.dp, tokens.borderHairline, GooseShapes.Sheet)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Text(
                text = text,
                style = GooseType.Body.copy(color = tokens.contentPrimary),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CoachAssistantTurn(
    msg: ChatMsg,
    isLastAssistant: Boolean,
    sending: Boolean,
    canDeepen: Boolean,
    followUps: List<String>,
    onStop: () -> Unit,
    onRegenerate: () -> Unit,
    onDeepen: () -> Unit,
    onFollowUp: (String) -> Unit,
    onConfirmReceipt: (String) -> Unit,
    onEditReceipt: (ChatMsg.Saved) -> Unit,
    onForgetReceipt: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    var evidenceExpanded by remember(msg.id) { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        msg.gotInTouch?.takeIf { it.isNotBlank() }?.let { kicker ->
            Text(
                text = kicker.uppercase(Locale.US),
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
            )
        }

        if (msg.text.isNotBlank()) {
            GooseCoachMarkdown(text = msg.text)
        } else if (isLastAssistant && sending) {
            Text(
                text = "Thinking…",
                style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
            )
        }

        msg.chart?.let { chart ->
            CoachInlineChart(chart = chart)
        }

        msg.card?.let { card ->
            CoachInlineMetricCard(card = card)
        }

        if (msg.saved.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(GooseShapes.Card)
                    .background(tokens.surfaceSlab)
                    .border(0.5.dp, tokens.borderHairline, GooseShapes.Card)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "MEMORY RECEIPT",
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                )
                msg.saved.forEachIndexed { idx, saved ->
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = saved.line.ifBlank { saved.text },
                            style = GooseType.Caption.copy(color = tokens.contentPrimary),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!saved.confirmed) {
                                CoachCompactActionPill(
                                    label = "Confirm",
                                    accent = tokens.signalRecoveryHigh,
                                    onClick = { onConfirmReceipt(saved.id) },
                                )
                            }
                            CoachCompactActionPill(
                                label = "Edit",
                                accent = tokens.contentSecondary,
                                onClick = { onEditReceipt(saved) },
                            )
                            CoachCompactActionPill(
                                label = "Forget",
                                accent = tokens.signalWarning,
                                onClick = { onForgetReceipt(saved.id) },
                            )
                        }
                    }
                    if (idx < msg.saved.lastIndex) GooseHairlineDivider()
                }
            }
        }

        if (msg.evidence.isNotEmpty()) {
            Column(modifier = Modifier.fillMaxWidth()) {
                GooseHairlineDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 42.dp)
                        .goosePressable(pressedScale = 0.99f, role = Role.Button) {
                            evidenceExpanded = !evidenceExpanded
                        }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = formatEvidenceSummary(msg.evidence, msg.evidenceHeader),
                        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Icon(
                        imageVector = if (evidenceExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = if (evidenceExpanded) "Hide evidence sources" else "Show evidence sources",
                        tint = tokens.contentTertiary,
                        modifier = Modifier.size(16.dp),
                    )
                }
                if (evidenceExpanded) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        msg.evidence.forEach { src ->
                            Box(
                                modifier = Modifier
                                    .clip(GooseShapes.Control)
                                    .background(tokens.surfaceSlab)
                                    .border(0.5.dp, tokens.borderHairline, GooseShapes.Control)
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = src.uppercase(Locale.US),
                                    style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                                )
                            }
                        }
                    }
                }
                GooseHairlineDivider()
            }
        }

        if (isLastAssistant) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (sending) {
                    CoachCompactActionPill(
                        label = "Stop",
                        accent = tokens.signalWarning,
                        onClick = onStop,
                    )
                } else {
                    CoachCompactActionPill(
                        label = "Regenerate",
                        accent = tokens.contentSecondary,
                        onClick = onRegenerate,
                    )
                    if (canDeepen) {
                        CoachCompactActionPill(
                            label = "Closer look",
                            accent = tokens.contentPrimary,
                            onClick = onDeepen,
                        )
                    }
                }
            }
            if (followUps.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    followUps.forEach { chip ->
                        CoachChip(
                            label = chip,
                            selected = false,
                            onClick = { onFollowUp(chip) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CoachInlineChart(chart: ChatMsg.Chart) {
    val tokens = GooseTheme.tokens
    val tracePoints = remember(chart.points) { buildCoachChartTracePoints(chart.points) }
    val minVal = remember(chart.lo, tracePoints) {
        val raw = chart.lo.takeIf { it.isFinite() } ?: tracePoints.minOfOrNull { it.second } ?: 0.0
        raw
    }
    val maxVal = remember(chart.hi, tracePoints, minVal) {
        val raw = chart.hi.takeIf { it.isFinite() } ?: tracePoints.maxOfOrNull { it.second } ?: (minVal + 1.0)
        raw.coerceAtLeast(minVal + 1.0)
    }
    val traceColor = when (chart.kind.lowercase(Locale.US)) {
        "charge", "recovery" -> tokens.signalRecoveryHigh
        "effort", "strain" -> tokens.signalStrain
        "sleep", "rest" -> tokens.signalSleep
        else -> tokens.contentPrimary
    }
    val staticFrameModifier = remember(chart.title, minVal, maxVal, tokens.borderHairline) {
        Modifier.drawWithCache {
            val ruleColor = tokens.borderHairline
            val strokePx = 0.5.dp.toPx()
            onDrawBehind {
                drawLine(
                    color = ruleColor,
                    start = Offset(0f, 0f),
                    end = Offset(size.width, 0f),
                    strokeWidth = strokePx,
                )
            }
        }
    }

    GooseInstrumentPanel(
        title = chart.title.ifBlank { "METRIC TRACE" },
        trailing = if (tracePoints.isNotEmpty()) "${tracePoints.size} PTS" else null,
    ) {
        if (tracePoints.size >= 2) {
            Box(modifier = Modifier.fillMaxWidth().then(staticFrameModifier)) {
                GooseOscilloscopeTrace(
                    values = tracePoints,
                    minVal = minVal,
                    maxVal = maxVal,
                    traceColor = traceColor,
                    height = 120.dp,
                    yAxisFormatter = { v ->
                        if (v >= 100.0) v.roundToInt().toString()
                        else String.format(Locale.US, "%.1f", v)
                    },
                    highlightLatestValue = { v ->
                        if (v >= 100.0) v.roundToInt().toString()
                        else String.format(Locale.US, "%.1f", v)
                    },
                )
            }
        } else {
            Text(
                text = "Insufficient points to plot",
                style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
            )
        }
    }
}

@Composable
private fun CoachInlineMetricCard(card: ChatMsg.Card) {
    val tokens = GooseTheme.tokens
    val valueTint = when (card.tint.lowercase(Locale.US)) {
        "green", "high", "charge" -> tokens.signalRecoveryHigh
        "amber", "yellow", "mid" -> tokens.signalRecoveryMid
        "red", "low", "warning" -> tokens.signalRecoveryLow
        "blue", "strain", "effort" -> tokens.signalStrain
        "sleep", "rest" -> tokens.signalSleep
        else -> tokens.contentPrimary
    }

    GooseInstrumentPanel(
        title = card.title.ifBlank { "METRIC SUMMARY" },
        trailing = card.value.takeIf { it.isNotBlank() },
        trailingColor = valueTint,
    ) {
        card.caption?.takeIf { it.isNotBlank() }?.let { caption ->
            Text(
                text = caption,
                style = GooseType.Caption.copy(color = tokens.contentSecondary),
            )
            if (card.rows.isNotEmpty()) Spacer(Modifier.height(8.dp))
        }
        card.rows.forEachIndexed { idx, (label, value) ->
            GooseInstrumentKvRow(
                key = label.uppercase(Locale.US),
                value = value,
                showRule = idx < card.rows.lastIndex,
            )
        }
    }
}

// =============================================================================
// NATIVE EDITORIAL DAWN MARKDOWN RENDERER (STRICT GooseType + LocalGooseTokens)
// =============================================================================

private sealed class CoachMarkdownBlock {
    data object Blank : CoachMarkdownBlock()
    data class Heading(val text: AnnotatedString, val small: Boolean) : CoachMarkdownBlock()
    data class Bullet(val text: AnnotatedString) : CoachMarkdownBlock()
    data class Paragraph(val text: AnnotatedString) : CoachMarkdownBlock()
}

@Composable
private fun GooseCoachMarkdown(text: String) {
    val tokens = GooseTheme.tokens
    val blocks = remember(text, tokens.contentPrimary) {
        text.replace("\r\n", "\n").split("\n").map { raw ->
            val line = raw.trimEnd()
            when {
                line.isBlank() -> CoachMarkdownBlock.Blank
                line.startsWith("### ") -> CoachMarkdownBlock.Heading(
                    text = formatCoachInlineMarkdown(line.removePrefix("### "), tokens),
                    small = true,
                )
                line.startsWith("## ") -> CoachMarkdownBlock.Heading(
                    text = formatCoachInlineMarkdown(line.removePrefix("## "), tokens),
                    small = false,
                )
                line.startsWith("# ") -> CoachMarkdownBlock.Heading(
                    text = formatCoachInlineMarkdown(line.removePrefix("# "), tokens),
                    small = false,
                )
                line.startsWith("- ") || line.startsWith("* ") -> CoachMarkdownBlock.Bullet(
                    text = formatCoachInlineMarkdown(line.drop(2), tokens),
                )
                else -> CoachMarkdownBlock.Paragraph(
                    text = formatCoachInlineMarkdown(line, tokens),
                )
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        blocks.forEach { block ->
            when (block) {
                CoachMarkdownBlock.Blank -> Spacer(Modifier.height(4.dp))
                is CoachMarkdownBlock.Heading -> Text(
                    text = block.text,
                    style = (if (block.small) GooseType.CardTitle else GooseType.EditorialTitle)
                        .copy(color = tokens.contentPrimary),
                )
                is CoachMarkdownBlock.Bullet -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("•", style = GooseType.Body.copy(color = tokens.contentSecondary))
                        Text(
                            text = block.text,
                            style = GooseType.Body.copy(color = tokens.contentPrimary),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                is CoachMarkdownBlock.Paragraph -> Text(
                    text = block.text,
                    style = GooseType.Body.copy(color = tokens.contentPrimary),
                )
            }
        }
    }
}

private fun formatCoachInlineMarkdown(
    line: String,
    tokens: GooseTokens,
): AnnotatedString = buildAnnotatedString {
    var i = 0
    val n = line.length
    while (i < n) {
        when {
            line.startsWith("**", i) -> {
                val end = line.indexOf("**", i + 2)
                if (end > i + 2) {
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = tokens.contentPrimary)) {
                        append(line.substring(i + 2, end))
                    }
                    i = end + 2
                } else {
                    append(line[i]); i++
                }
            }
            line[i] == '`' -> {
                val end = line.indexOf('`', i + 1)
                if (end > i + 1) {
                    withStyle(SpanStyle(fontFamily = FontFamily.Monospace, color = tokens.contentPrimary)) {
                        append(line.substring(i + 1, end))
                    }
                    i = end + 1
                } else {
                    append(line[i]); i++
                }
            }
            line[i] == '*' && (i == 0 || line[i - 1].isWhitespace()) -> {
                val end = line.indexOf('*', i + 1)
                if (end > i + 1) {
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic, color = tokens.contentPrimary)) {
                        append(line.substring(i + 1, end))
                    }
                    i = end + 1
                } else {
                    append(line[i]); i++
                }
            }
            else -> {
                append(line[i])
                i++
            }
        }
    }
}

// =============================================================================
// HISTORY, MEMORY & DRAFT PREVIEW SHEETS (ALL JNI ON Dispatchers.IO)
// =============================================================================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GooseCoachHistorySheet(
    onDismiss: () -> Unit,
    onPicked: () -> Unit,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var conversations by remember { mutableStateOf<List<CoreCoach.Conversation>>(emptyList()) }
    var search by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        conversations = withContext(Dispatchers.IO) {
            runCatchingCancellable {
                CoreRead.open(context)
                CoreCoach.conversations().orEmpty()
            }.getOrDefault(emptyList())
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = tokens.surfaceSlab,
        contentColor = tokens.contentPrimary,
        shape = GooseShapes.Sheet,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("CONVERSATIONS", style = GooseType.MonoLabel.copy(color = tokens.contentTertiary))
                CoachCompactActionPill(
                    label = "+ New thread",
                    accent = tokens.contentPrimary,
                    onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                runCatchingCancellable {
                                    CoreRead.open(context)
                                    CoreCoach.newConversation()
                                }
                            }
                            onPicked()
                        }
                    },
                )
            }
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                placeholder = { Text("Search threads", style = GooseType.Caption.copy(color = tokens.contentTertiary)) },
                textStyle = GooseType.Body.copy(color = tokens.contentPrimary),
                singleLine = true,
                shape = GooseShapes.Card,
                colors = coachFieldColors(tokens),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))
            val filtered = remember(conversations, search) {
                val query = search.trim()
                if (query.isEmpty()) conversations
                else conversations.filter {
                    it.searchText.contains(query, ignoreCase = true) ||
                        it.title.contains(query, ignoreCase = true)
                }
            }
            if (filtered.isEmpty()) {
                Text(
                    text = "No saved conversations",
                    style = GooseType.Caption.copy(color = tokens.contentTertiary),
                    modifier = Modifier.padding(vertical = 16.dp),
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp),
                ) {
                    itemsIndexed(
                        items = filtered,
                        key = { _, conv -> conv.id },
                        contentType = { _, _ -> "history_row" },
                    ) { idx, conv ->
                        val previewText = remember(conv.preview, conv.updatedAt) {
                            conv.preview.ifBlank { DateUtils.getRelativeTimeSpanString(conv.updatedAt).toString() }
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .goosePressable(pressedScale = 0.99f) {
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            runCatchingCancellable {
                                                CoreRead.open(context)
                                                CoreCoach.conversationOp("switch", conv.id)
                                            }
                                        }
                                        onPicked()
                                    }
                                }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = conv.title.ifBlank { "Conversation" },
                                    style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = previewText,
                                    style = GooseType.Caption.copy(color = tokens.contentSecondary),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            IconButton(
                                onClick = {
                                    scope.launch {
                                        conversations = withContext(Dispatchers.IO) {
                                            runCatchingCancellable {
                                                CoreRead.open(context)
                                                CoreCoach.conversationOp("delete", conv.id).orEmpty()
                                            }.getOrDefault(conversations)
                                        }
                                    }
                                },
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.DeleteOutline,
                                    contentDescription = "Delete conversation",
                                    tint = tokens.contentTertiary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        if (idx < filtered.lastIndex) GooseHairlineDivider()
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GooseCoachMemorySheet(
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var memory by remember { mutableStateOf<CoreCoach.Memory?>(null) }
    var newFactText by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        memory = withContext(Dispatchers.IO) {
            runCatchingCancellable {
                CoreRead.open(context)
                CoreCoach.memory()
            }.getOrNull()
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = tokens.surfaceSlab,
        contentColor = tokens.contentPrimary,
        shape = GooseShapes.Sheet,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 4.dp),
        ) {
            Text("COACH MEMORY", style = GooseType.MonoLabel.copy(color = tokens.contentTertiary))
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = newFactText,
                    onValueChange = { newFactText = it },
                    placeholder = { Text("Add a memory note…", style = GooseType.Caption.copy(color = tokens.contentTertiary)) },
                    textStyle = GooseType.Body.copy(color = tokens.contentPrimary),
                    singleLine = true,
                    shape = GooseShapes.Card,
                    colors = coachFieldColors(tokens),
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(GooseShapes.Card)
                        .background(if (newFactText.isNotBlank()) tokens.surfaceActionPrimary else tokens.surfaceElevated)
                        .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
                        .goosePressable(enabled = newFactText.isNotBlank(), pressedScale = 0.95f) {
                            val text = newFactText.trim()
                            newFactText = ""
                            scope.launch {
                                memory = withContext(Dispatchers.IO) {
                                    runCatchingCancellable {
                                        CoreRead.open(context)
                                        CoreCoach.memory("add", text = text)
                                    }.getOrNull() ?: memory
                                }
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = "Add memory",
                        tint = if (newFactText.isNotBlank()) tokens.contentOnActionPrimary else tokens.contentTertiary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            val facts = memory?.facts.orEmpty()
            if (facts.isEmpty()) {
                Text(
                    text = "No saved Coach memories",
                    style = GooseType.Caption.copy(color = tokens.contentTertiary),
                    modifier = Modifier.padding(vertical = 14.dp),
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 340.dp),
                ) {
                    itemsIndexed(
                        items = facts,
                        key = { _, fact -> fact.id },
                        contentType = { _, _ -> "memory_row" },
                    ) { idx, fact ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                if (fact.categoryLabel.isNotBlank()) {
                                    Text(
                                        text = fact.categoryLabel.uppercase(Locale.US),
                                        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                                    )
                                }
                                Text(
                                    text = fact.text,
                                    style = GooseType.Body.copy(color = tokens.contentPrimary),
                                )
                            }
                            IconButton(
                                onClick = {
                                    scope.launch {
                                        memory = withContext(Dispatchers.IO) {
                                            runCatchingCancellable {
                                                CoreRead.open(context)
                                                CoreCoach.memory("remove", id = fact.id)
                                            }.getOrNull() ?: memory
                                        }
                                    }
                                },
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.DeleteOutline,
                                    contentDescription = "Forget memory",
                                    tint = tokens.signalWarning,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        if (idx < facts.lastIndex) GooseHairlineDivider()
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GooseCoachDraftPreviewSheet(
    drafts: CoreCoachDrafts.Drafts,
    onDismiss: () -> Unit,
    onAct: (op: String, id: String) -> Unit,
    onRefreshDrafts: () -> Unit,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val weightKg = remember(context) { ProfileStore.from(context).toUserProfile().weightKg }
    var goalReview by remember(drafts.goalId) { mutableStateOf<CoreCoachDrafts.Review?>(null) }
    var goalBusy by remember(drafts.goalId) { mutableStateOf(false) }

    LaunchedEffect(drafts.goalId) {
        val goalId = drafts.goalId ?: return@LaunchedEffect
        goalReview = withContext(Dispatchers.IO) {
            runCatchingCancellable {
                CoreRead.open(context)
                CoreCoachDrafts.review("open", JSONObject().put("id", goalId).put("weightKg", weightKg))
            }.getOrNull()
        }
    }

    fun runGoalReviewOp(op: String, args: JSONObject = JSONObject()) {
        if (goalBusy) return
        goalBusy = true
        scope.launch {
            val next = withContext(Dispatchers.IO) {
                runCatchingCancellable {
                    CoreRead.open(context)
                    CoreCoachDrafts.review(op, args.put("weightKg", weightKg))
                }.getOrNull()
            }
            goalBusy = false
            if (next != null) {
                goalReview = next
            }
            if (op == "decline" || next?.applied == true) {
                onRefreshDrafts()
            }
        }
    }

    val selectedRoutines = remember(goalReview) {
        goalReview?.routines?.filter { it.selected }.orEmpty()
    }
    val selectedPeriods = remember(goalReview) {
        goalReview?.periods?.filter { it.selected }.orEmpty()
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = tokens.surfaceSlab,
        contentColor = tokens.contentPrimary,
        shape = GooseShapes.Sheet,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "draft_header", contentType = "header") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "COACH DRAFT PREVIEW",
                        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                    )
                    Text(
                        text = "Read-only preview · Nothing changes until you confirm below.",
                        style = GooseType.Caption.copy(color = tokens.contentSecondary),
                    )
                }
            }

            drafts.routine?.let { routine ->
                item(key = "draft_routine_${routine.id}", contentType = "panel") {
                    GooseInstrumentPanel(title = routine.header.ifBlank { "ROUTINE DRAFT" }, trailing = routine.counts) {
                        Text(routine.title, style = GooseType.CardTitle.copy(color = tokens.contentPrimary))
                        if (routine.rationale.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(routine.rationale, style = GooseType.Caption.copy(color = tokens.contentSecondary))
                        }
                        Spacer(Modifier.height(8.dp))
                        routine.exercises.forEachIndexed { idx, ex ->
                            GooseInstrumentKvRow(
                                key = ex.title.uppercase(Locale.US),
                                value = ex.sets.joinToString(" · "),
                                showRule = idx < routine.exercises.lastIndex,
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            GoosePrimaryButton(
                                text = "Confirm & Send",
                                onClick = { onAct("routine.send", routine.id) },
                                modifier = Modifier.weight(1f),
                            )
                            GooseGhostButton(
                                text = "Decline",
                                accent = tokens.signalWarning,
                                onClick = { onAct("routine.decline", routine.id) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }

            drafts.workout?.let { workout ->
                item(key = "draft_workout_${workout.id}", contentType = "panel") {
                    GooseInstrumentPanel(title = workout.header.ifBlank { "WORKOUT DRAFT" }) {
                        workout.cards.forEachIndexed { idx, card ->
                            GooseInstrumentKvRow(
                                key = card.title.uppercase(Locale.US),
                                value = card.volume,
                                delta = card.date,
                                showRule = idx < workout.cards.lastIndex,
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            GoosePrimaryButton(
                                text = "Confirm & Send",
                                onClick = { onAct("workout.send", workout.id) },
                                modifier = Modifier.weight(1f),
                            )
                            GooseGhostButton(
                                text = "Decline",
                                accent = tokens.signalWarning,
                                onClick = { onAct("workout.decline", workout.id) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }

            if (drafts.goalId != null) {
                item(key = "draft_goal_${drafts.goalId}", contentType = "panel") {
                    val review = goalReview
                    GooseInstrumentPanel(
                        title = review?.title?.takeIf { it.isNotBlank() }?.uppercase(Locale.US) ?: "GOAL & ROUTINE DRAFT",
                    ) {
                        when {
                            review == null -> {
                                Text(
                                    text = "Loading proposal…",
                                    style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                                )
                            }
                            !review.open -> {
                                Text(
                                    text = review.error ?: "Proposal no longer open.",
                                    style = GooseType.Caption.copy(color = tokens.contentSecondary),
                                )
                            }
                            else -> {
                                if (review.rationale.isNotBlank()) {
                                    Text(
                                        text = review.rationale,
                                        style = GooseType.Caption.copy(color = tokens.contentSecondary),
                                    )
                                    Spacer(Modifier.height(8.dp))
                                }
                                review.goal?.let { g ->
                                    Text(
                                        text = g.title.ifBlank { g.templateTitle ?: "Goal" },
                                        style = GooseType.CardTitle.copy(color = tokens.contentPrimary),
                                    )
                                    if (g.showBaseline && g.baseline.isNotBlank()) {
                                        GooseInstrumentKvRow(
                                            key = g.baselineLabel.uppercase(Locale.US),
                                            value = g.baseline,
                                        )
                                    }
                                    if (g.showTarget && g.target.isNotBlank()) {
                                        GooseInstrumentKvRow(
                                            key = g.targetLabel.uppercase(Locale.US),
                                            value = g.target,
                                            showRule = review.routines.isNotEmpty() || review.periods.isNotEmpty(),
                                        )
                                    }
                                    g.safetyWarning?.let { w ->
                                        Spacer(Modifier.height(4.dp))
                                        Text(w, style = GooseType.MonoCaption.copy(color = tokens.signalWarning))
                                    }
                                    g.volumeWarning?.let { w ->
                                        Spacer(Modifier.height(4.dp))
                                        Text(w, style = GooseType.MonoCaption.copy(color = tokens.signalWarning))
                                    }
                                }
                                selectedRoutines.forEachIndexed { idx, rt ->
                                    GooseInstrumentKvRow(
                                        key = rt.title.uppercase(Locale.US),
                                        value = rt.detail.ifBlank { rt.linked },
                                        showRule = idx < selectedRoutines.lastIndex || selectedPeriods.isNotEmpty(),
                                    )
                                }
                                selectedPeriods.forEachIndexed { idx, p ->
                                    GooseInstrumentKvRow(
                                        key = p.title.uppercase(Locale.US),
                                        value = p.amount,
                                        showRule = idx < selectedPeriods.lastIndex,
                                    )
                                }
                                review.error?.takeIf { it.isNotBlank() }?.let { err ->
                                    Spacer(Modifier.height(6.dp))
                                    Text(err, style = GooseType.MonoCaption.copy(color = tokens.signalWarning))
                                }
                                Spacer(Modifier.height(10.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    GoosePrimaryButton(
                                        text = review.labels["apply"]?.ifBlank { "Apply" } ?: "Apply",
                                        enabled = review.canApply && !goalBusy,
                                        onClick = { runGoalReviewOp("apply", JSONObject().put("stage", "start")) },
                                        modifier = Modifier.weight(1f),
                                    )
                                    GooseGhostButton(
                                        text = review.labels["decline"]?.ifBlank { "Decline" } ?: "Decline",
                                        accent = tokens.signalWarning,
                                        enabled = !goalBusy,
                                        onClick = { runGoalReviewOp("decline") },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            drafts.error?.takeIf { it.isNotBlank() }?.let { err ->
                item(key = "draft_error", contentType = "error") {
                    Text(err, style = GooseType.MonoCaption.copy(color = tokens.signalWarning))
                }
            }

            item(key = "draft_close", contentType = "footer") {
                GooseGhostButton(
                    text = "Close",
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    val pendingReview = goalReview
    if (pendingReview != null && pendingReview.ask == "replace") {
        AlertDialog(
            onDismissRequest = { goalReview = pendingReview.copy(ask = null) },
            containerColor = tokens.surfaceSlab,
            titleContentColor = tokens.contentPrimary,
            textContentColor = tokens.contentSecondary,
            title = {
                Text(
                    text = pendingReview.labels["replaceTitle"]?.ifBlank { "Replace existing goal?" } ?: "Replace existing goal?",
                    style = GooseType.CardTitle,
                )
            },
            text = {
                Text(
                    text = pendingReview.labels["replaceText"]?.ifBlank { "Choose whether to replace your active goal or keep both." }
                        ?: "Choose whether to replace your active goal or keep both.",
                    style = GooseType.Body,
                )
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (pendingReview.keepBoth) {
                        TextButton(
                            onClick = { runGoalReviewOp("apply", JSONObject().put("stage", "keep")) },
                        ) {
                            Text(
                                text = pendingReview.labels["keepBoth"]?.ifBlank { "Keep both" } ?: "Keep both",
                                style = GooseType.TabularSmall.copy(color = tokens.contentSecondary),
                            )
                        }
                    }
                    TextButton(
                        onClick = { runGoalReviewOp("apply", JSONObject().put("stage", "replace")) },
                    ) {
                        Text(
                            text = pendingReview.labels["replace"]?.ifBlank { "Replace" } ?: "Replace",
                            style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                        )
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { goalReview = pendingReview.copy(ask = null) }) {
                    Text("Cancel", style = GooseType.TabularSmall.copy(color = tokens.contentTertiary))
                }
            },
        )
    }
}

// =============================================================================
// SHARED NATIVE COACH UI PRIMITIVES (USED BY GooseCoachScreen & GooseCoachSettingsScreen)
// =============================================================================

private val ORDERED_COACH_PROVIDERS: List<Pair<AiProvider, String>> = listOf(
    AiProvider.ANTHROPIC to "Anthropic",
    AiProvider.OPENAI to "OpenAI",
    AiProvider.GEMINI to "Gemini",
    AiProvider.CUSTOM to "Local / LAN",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GooseCoachProviderPills(
    selected: AiProvider,
    onSelect: (AiProvider) -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ORDERED_COACH_PROVIDERS.forEach { (prov, label) ->
            CoachChip(
                label = label,
                selected = prov == selected,
                onClick = { onSelect(prov) },
            )
        }
    }
}

@Composable
internal fun CoachChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = modifier
            .heightIn(min = 38.dp)
            .clip(GooseShapes.Control)
            .background(if (selected) tokens.surfaceActionPrimary else tokens.surfaceSlab)
            .border(
                width = 0.5.dp,
                color = if (selected) tokens.surfaceActionPrimary else tokens.borderGridRule,
                shape = GooseShapes.Control,
            )
            .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = GooseType.MonoCaption.copy(
                color = if (selected) tokens.contentOnActionPrimary else tokens.contentPrimary,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun CoachCompactActionPill(
    label: String,
    accent: Color,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Box(
        modifier = Modifier
            .heightIn(min = 34.dp)
            .clip(GooseShapes.Control)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
            .goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = GooseType.MonoCaption.copy(color = accent),
            maxLines = 1,
        )
    }
}

@Composable
internal fun GooseCoachSwitchRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = GooseType.Caption.copy(color = tokens.contentTertiary),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = tokens.contentOnPrimarySurface,
                checkedTrackColor = tokens.contentPrimary,
                uncheckedThumbColor = tokens.contentSecondary,
                uncheckedTrackColor = tokens.surfaceElevated,
                uncheckedBorderColor = tokens.borderGridRule,
            ),
        )
    }
}

@Composable
internal fun coachFieldColors(tokens: GooseTokens) = OutlinedTextFieldDefaults.colors(
    focusedTextColor = tokens.contentPrimary,
    unfocusedTextColor = tokens.contentPrimary,
    focusedBorderColor = tokens.contentPrimary,
    unfocusedBorderColor = tokens.borderGridRule,
    cursorColor = tokens.contentPrimary,
    focusedContainerColor = tokens.surfaceSlab,
    unfocusedContainerColor = tokens.surfaceSlab,
)
