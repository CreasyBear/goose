package com.noop.ui.today

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.noop.concierge.CaptureQueueStatus
import com.noop.concierge.ConciergeActionCard
import com.noop.concierge.ConciergeAudioRecorder
import com.noop.concierge.ConciergeNavTarget
import com.noop.data.WhoopRepository
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseLiveWaveform
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSectionLabel
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTextField
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.nutrition.FoodCaptureSubView
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.RegisterGooseLandscapeBlocker
import java.time.LocalDate
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
internal fun ConciergeComposer(
    selectedDate: LocalDate,
    todaySnapshot: GooseTodaySnapshot?,
    repo: WhoopRepository,
    onNavigate: (ConciergeNavTarget) -> Unit,
    onOpenFoodCapture: (FoodCaptureSubView) -> Unit,
    onDataMutated: () -> Unit,
    modifier: Modifier = Modifier,
    reviewSheetSlot: (@Composable (
        cards: List<ConciergeActionCard>,
        confidences: Map<String, Map<Int, Double>>,
        committingId: String?,
        statusMessage: String?,
        onConfirm: (ConciergeActionCard) -> Unit,
        onDiscard: (ConciergeActionCard) -> Unit,
        onNavigate: (ConciergeNavTarget) -> Unit,
        onFallback: (ConciergeActionCard.MealCard, String) -> Unit,
        onClose: () -> Unit,
    ) -> Unit)? = null,
) {
    val tokens = GooseTheme.tokens
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val state = remember(context, repo, scope) { ConciergeComposerState(context, repo, scope) }

    val recorderActive by state.audioRecorder.isRecording.collectAsStateWithLifecycle()
    val recorderLevel by state.audioRecorder.amplitudeNormalized.collectAsStateWithLifecycle()
    val recorderElapsedMs by state.audioRecorder.elapsedMs.collectAsStateWithLifecycle()

    val isRecordingAny = recorderActive || state.offlineVoiceActive
    val activeWaveformLevel = if (recorderActive) recorderLevel else state.offlineVoiceLevel
    val activeElapsedMs = if (recorderActive) recorderElapsedMs else state.offlineVoiceElapsedMs

    LaunchedEffect(state) {
        withContext(Dispatchers.IO) {
            ConciergeAudioRecorder.sweepCacheDir(context)
            state.queue.sweep()
        }
        state.refreshQueue()
    }
    LaunchedEffect(state.offlineVoiceActive) {
        if (state.offlineVoiceActive) {
            val startMs = System.currentTimeMillis()
            while (state.offlineVoiceActive) {
                state.offlineVoiceElapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
                delay(100L)
            }
        } else {
            state.offlineVoiceElapsedMs = 0L
            state.offlineVoiceLevel = 0f
        }
    }

    val askAudioPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) state.feedbackBanner = "Microphone permission required for voice capture"
    }
    val pickPhotoLauncher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) state.handlePickedPhotoUri(uri, selectedDate)
    }

    DisposableEffect(lifecycleOwner, state) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                state.audioRecorder.cancel()
                if (state.offlineVoiceActive) { state.voiceInput.stop(); state.offlineVoiceActive = false }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            state.audioRecorder.release()
            state.voiceInput.destroy()
        }
    }

    val canSend = !state.isProcessing && (state.queryText.isNotBlank() || state.stagedPhoto != null || state.stagedAudio != null)
    val readyCount = state.queuedEntries.count { it.status == CaptureQueueStatus.READY }
    val queueDoorLabel = when {
        state.queuedEntries.isEmpty() -> null
        readyCount > 0 -> "$readyCount ready · Review ›"
        else -> "${state.queuedEntries.size} queued ›"
    }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        GooseSectionLabel(
            title = "Concierge",
            trailing = queueDoorLabel,
            onTrailingClick = if (queueDoorLabel != null) {
                { state.queuedEntries.firstOrNull()?.let { state.openQueuedEntry(it, selectedDate) } }
            } else null,
        )

        AnimatedVisibility(visible = state.stagedPhoto != null || state.stagedAudio != null) {
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
                state.stagedPhoto?.let { photo ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                        if (photo.thumbnail != null) {
                            Image(bitmap = photo.thumbnail.asImageBitmap(), contentDescription = "Staged plate photo", contentScale = ContentScale.Crop, modifier = Modifier.size(GooseSpacing.TouchTarget))
                        }
                        Text("Plate photo attached", Modifier.weight(1f), style = GooseType.Caption.copy(color = tokens.contentPrimary))
                        IconButton(onClick = { state.removeStagedPhoto(photo) }, modifier = Modifier.size(GooseSpacing.TouchTarget)) {
                            Icon(Icons.Rounded.Close, contentDescription = "Remove photo", tint = tokens.contentSecondary)
                        }
                    }
                }
                state.stagedAudio?.let { clip ->
                    GooseRecordRow(
                        leadingDotColor = tokens.signalLabActive,
                        title = "Voice note",
                        trailingText = formatElapsedClock(clip.durationMs),
                        showChevron = false,
                        trailingContent = {
                            GooseTextDoor(text = "Remove", onClick = { state.removeStagedAudio(clip) })
                        },
                    )
                }
            }
        }

        if (isRecordingAny) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                Text(formatElapsedClock(activeElapsedMs), style = GooseType.TabularSmall.copy(color = tokens.contentPrimary))
                GooseWaveform(audioLevel = activeWaveformLevel, barColor = tokens.signalLabActive, modifier = Modifier.weight(1f).height(GooseSpacing.S32))
                Text("Release · Send", style = GooseType.Caption.copy(color = tokens.contentTertiary), maxLines = 1)
            }
        }

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            IconButton(
                onClick = { state.cameraPickerOpen = true },
                enabled = !state.isProcessing,
                modifier = Modifier.size(GooseSpacing.TouchTarget).semantics { contentDescription = "Capture plate photo, barcode, or label" },
            ) {
                Icon(Icons.Rounded.CameraAlt, contentDescription = null, tint = tokens.contentPrimary)
            }
            GooseTextField(
                value = state.queryText,
                onValueChange = { state.queryText = it; state.voiceInitiatedText = false },
                placeholder = "Log meal, check-in, or ask…",
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { if (canSend) state.dispatchComposerInput(selectedDate, todaySnapshot) }),
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .size(GooseSpacing.TouchTarget)
                    .pointerInput(state.isProcessing) {
                        if (state.isProcessing) return@pointerInput
                        detectTapGestures(onPress = {
                            state.startHoldToTalk(haptics) { askAudioPermission.launch(Manifest.permission.RECORD_AUDIO) }
                            val released = tryAwaitRelease()
                            state.finishHoldToTalk(!released)
                        })
                    }
                    .semantics { contentDescription = "Hold to talk" },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Mic, contentDescription = null, tint = if (isRecordingAny) tokens.signalLabActive else tokens.contentPrimary)
            }
            IconButton(
                onClick = { state.dispatchComposerInput(selectedDate, todaySnapshot) },
                enabled = canSend,
                modifier = Modifier.size(GooseSpacing.TouchTarget).semantics { contentDescription = "Analyze input" },
            ) {
                Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = null, tint = if (canSend) tokens.contentPrimary else tokens.contentTertiary)
            }
        }

        if (state.isProcessing) {
            Text("Analyzing input…", style = GooseType.Caption.copy(color = tokens.signalLabActive))
        } else if (!state.feedbackBanner.isNullOrBlank()) {
            Text(state.feedbackBanner.orEmpty(), style = GooseType.Caption.copy(color = tokens.contentSecondary), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        GooseHairlineDivider()
    }

    ConciergeComposerOverlays(
        state = state,
        selectedDate = selectedDate,
        isRecordingAny = isRecordingAny,
        onPickLibrary = { pickPhotoLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
        onOpenFoodCapture = onOpenFoodCapture,
        onNavigate = onNavigate,
        onDataMutated = onDataMutated,
        reviewSheetSlot = reviewSheetSlot,
    )
}

@Composable
private fun ConciergeComposerOverlays(
    state: ConciergeComposerState,
    selectedDate: LocalDate,
    isRecordingAny: Boolean,
    onPickLibrary: () -> Unit,
    onOpenFoodCapture: (FoodCaptureSubView) -> Unit,
    onNavigate: (ConciergeNavTarget) -> Unit,
    onDataMutated: () -> Unit,
    reviewSheetSlot: (@Composable (
        cards: List<ConciergeActionCard>,
        confidences: Map<String, Map<Int, Double>>,
        committingId: String?,
        statusMessage: String?,
        onConfirm: (ConciergeActionCard) -> Unit,
        onDiscard: (ConciergeActionCard) -> Unit,
        onNavigate: (ConciergeNavTarget) -> Unit,
        onFallback: (ConciergeActionCard.MealCard, String) -> Unit,
        onClose: () -> Unit,
    ) -> Unit)?,
) {
    if (
        state.cameraPickerOpen ||
        state.pendingBatch != null ||
        isRecordingAny ||
        state.isProcessing ||
        state.stagedPhoto != null ||
        state.stagedAudio != null ||
        state.queryText.isNotBlank()
    ) {
        RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    }

    // Camera / Capture Picker Overlay
    if (state.cameraPickerOpen) {
        Dialog(
            onDismissRequest = { state.cameraPickerOpen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            ConciergeCameraScreen(
                selectedDate = selectedDate,
                queue = state.queue,
                onPhotoCaptured = { staged ->
                    state.stagedPhoto = staged
                    state.cameraPickerOpen = false
                    state.feedbackBanner = "Plate photo attached — add a voice note or send"
                    state.refreshQueue()
                },
                onPickLibrary = onPickLibrary,
                onOpenBarcode = { state.cameraPickerOpen = false; onOpenFoodCapture(FoodCaptureSubView.Barcode) },
                onOpenLabelOcr = { state.cameraPickerOpen = false; onOpenFoodCapture(FoodCaptureSubView.LabelOcr) },
                onDismiss = { state.cameraPickerOpen = false },
            )
        }
    }

    state.pendingBatch?.let { batch ->
        Dialog(
            onDismissRequest = { state.pendingBatch = null },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            reviewSheetSlot?.invoke(
                batch.cards,
                batch.itemConfidencesByCardId,
                state.committingCardId,
                state.reviewStatusMessage,
                { confirmed -> state.confirmCard(batch, confirmed, onDataMutated) },
                { discarded -> state.discardCard(batch, discarded) },
                onNavigate,
                { mealCard, action -> state.handleFallbackAction(mealCard, action, selectedDate, onOpenFoodCapture) },
                { state.pendingBatch = null },
            )
        }
    }
}

@Composable
internal fun GooseWaveform(
    audioLevel: Float,
    barColor: Color,
    modifier: Modifier = Modifier,
    sampleCount: Int = 21,
) {
    val smoothed by animateFloatAsState(
        targetValue = audioLevel.coerceIn(0f, 1f),
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessHigh),
        label = "concierge_waveform_level",
    )
    val lifecycleOwner = LocalLifecycleOwner.current
    var idlePhase by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(lifecycleOwner) {
        runWaveformPhaseLoopWhenStarted(lifecycleOwner.lifecycle) {
            idlePhase = (idlePhase + 0.35f) % (2f * PI.toFloat())
        }
    }
    val samples = remember(smoothed, idlePhase, sampleCount) {
        val count = sampleCount.coerceAtLeast(3)
        val center = (count - 1) / 2f
        List(count) { i ->
            val dist = if (center > 0f) (i - center) / center else 0f
            val env = (1f - 0.65f * dist * dist).coerceIn(0.2f, 1f)
            val ripple = 0.5f + 0.5f * sin(idlePhase + i * 0.55f)
            (0.08f + smoothed * 0.92f) * env * (0.55f + 0.45f * ripple)
        }
    }
    GooseLiveWaveform(samples = samples, color = barColor, capacity = samples.size, range = 0f..1f, modifier = modifier)
}

internal suspend fun runWaveformPhaseLoopWhenStarted(
    lifecycle: Lifecycle,
    delayMs: Long = 80L,
    onStep: () -> Unit,
) {
    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
        while (true) {
            delay(delayMs)
            onStep()
        }
    }
}
