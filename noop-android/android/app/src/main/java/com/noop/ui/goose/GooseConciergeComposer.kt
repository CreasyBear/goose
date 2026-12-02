package com.noop.ui.goose

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DocumentScanner
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import com.noop.ai.AiCoach
import com.noop.ai.AiKeyStore
import com.noop.ai.InlineAudio
import com.noop.ai.InlineImage
import com.noop.concierge.BiometricSnapshot
import com.noop.concierge.CaptureQueueEntry
import com.noop.concierge.CaptureQueueStatus
import com.noop.concierge.CardResolutionState
import com.noop.concierge.ConciergeActionCard
import com.noop.concierge.ConciergeAmplitudeNormalizer
import com.noop.concierge.ConciergeAudioRecorder
import com.noop.concierge.ConciergeCaptureQueue
import com.noop.concierge.ConciergeCardExecutor
import com.noop.concierge.ConciergeCommitResult
import com.noop.concierge.ConciergeInputMode
import com.noop.concierge.ConciergeIntentRouter
import com.noop.concierge.ConciergeNavTarget
import com.noop.concierge.ConciergeProvenance
import com.noop.concierge.ConciergeTier1Gate
import com.noop.concierge.FoodLookupCandidate
import com.noop.concierge.FoodLookupPort
import com.noop.concierge.RecordedAudioClip
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.data.WhoopRepository
import com.noop.food.FoodPhotoEncoder
import com.noop.ui.CoachVoiceInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.sin

internal data class StagedPlatePhoto(
    val jobId: String,
    val jpegBytes: ByteArray,
    val thumbnail: Bitmap?,
)

internal data class ConciergePendingBatch(
    val cards: List<ConciergeActionCard>,
    val itemConfidencesByCardId: Map<String, Map<Int, Double>> = emptyMap(),
    val errorNotice: String? = null,
)

private class ConciergeComposerState(
    val context: Context,
    val repo: WhoopRepository,
    val scope: kotlinx.coroutines.CoroutineScope,
) {
    val queue: ConciergeCaptureQueue = ConciergeCaptureQueue.forContext(context)
    val audioRecorder: ConciergeAudioRecorder = ConciergeAudioRecorder(context)
    val executor: ConciergeCardExecutor = ConciergeCardExecutor.android(context, repo)

    var queryText by mutableStateOf("")
    var stagedPhoto by mutableStateOf<StagedPlatePhoto?>(null)
    var stagedAudio by mutableStateOf<RecordedAudioClip?>(null)
    var queuedEntries by mutableStateOf<List<CaptureQueueEntry>>(emptyList())
    var isProcessing by mutableStateOf(false)
    var feedbackBanner by mutableStateOf<String?>(null)
    var cameraPickerOpen by mutableStateOf(false)
    var pendingBatch by mutableStateOf<ConciergePendingBatch?>(null)
    var committingCardId by mutableStateOf<String?>(null)
    var reviewStatusMessage by mutableStateOf<String?>(null)

    // Voice capture state (Mode A on-device STT vs Mode B Tier-1 .m4a recorder)
    var offlineVoiceActive by mutableStateOf(false)
    var offlineVoiceLevel by mutableFloatStateOf(0f)
    var offlineVoiceElapsedMs by mutableStateOf(0L)
    var voiceInitiatedText by mutableStateOf(false)
    var pressGeneration by mutableIntStateOf(0)
    var holdActive by mutableStateOf(false)

    val voiceInput: CoachVoiceInput = CoachVoiceInput(
        context = context,
        onPartial = { partial ->
            if (partial.isNotBlank()) {
                queryText = partial
                voiceInitiatedText = true
            }
        },
        onFinal = { finalText ->
            offlineVoiceActive = false
            offlineVoiceLevel = 0f
            if (finalText.isNotBlank()) {
                queryText = finalText.trim()
                voiceInitiatedText = true
            }
        },
        onError = { err ->
            offlineVoiceActive = false
            offlineVoiceLevel = 0f
            feedbackBanner = err
        },
        onRmsChanged = { rmsDb ->
            offlineVoiceLevel = ConciergeAmplitudeNormalizer.normalizeSpeechRmsDb(rmsDb)
        },
    )

    fun refreshQueue() {
        scope.launch {
            val entries = withContext(Dispatchers.IO) {
                queue.sweep()
                queue.list()
            }
            queuedEntries = entries
        }
    }

    fun handlePickedPhotoUri(uri: android.net.Uri, selectedDate: LocalDate) {
        cameraPickerOpen = false
        scope.launch {
            val staged = withContext(Dispatchers.IO) {
                val b64 = FoodPhotoEncoder.encodeJpegBase64(context, uri) ?: return@withContext null
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                val entry = queue.enqueue(
                    jpegBytes = bytes,
                    dayKey = selectedDate.toString(),
                    status = CaptureQueueStatus.QUEUED_OFFLINE,
                ) ?: return@withContext null
                val thumb = decodeSmallThumb(bytes)
                StagedPlatePhoto(entry.jobId, bytes, thumb)
            }
            if (staged != null) {
                stagedPhoto = staged
                feedbackBanner = "Plate photo attached"
                refreshQueue()
            } else {
                feedbackBanner = "Unable to load selected photo"
            }
        }
    }

    fun removeStagedPhoto(photo: StagedPlatePhoto) {
        val removeId = photo.jobId
        stagedPhoto = null
        scope.launch(Dispatchers.IO) {
            queue.remove(removeId)
            refreshQueue()
        }
    }

    fun removeStagedAudio(clip: RecordedAudioClip) {
        val fileToDelete = clip.file
        stagedAudio = null
        scope.launch(Dispatchers.IO) { fileToDelete.delete() }
    }

    fun startHoldToTalk(
        haptics: androidx.compose.ui.hapticfeedback.HapticFeedback,
        requestAudioPermission: () -> Unit,
    ) {
        val hasAudioPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasAudioPerm) {
            requestAudioPermission()
            return
        }
        feedbackBanner = null
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        pressGeneration++
        val myGen = pressGeneration
        holdActive = true

        // Evaluate Tier-1 gates + provider audio support & start MediaRecorder strictly off Main thread.
        scope.launch {
            val useTier1Audio = withContext(Dispatchers.IO) {
                if (!ConciergeTier1Gate.canCall(context, requiresVision = false)) return@withContext false
                val provider = try {
                    AiKeyStore.readProvider(context.applicationContext ?: context)
                } catch (_: Exception) {
                    return@withContext false
                }
                AiCoach.supportsAudioUpload(provider)
            }
            if (!holdActive || myGen != pressGeneration) return@launch

            if (useTier1Audio) {
                val previousFile = stagedAudio?.file
                stagedAudio = null
                if (previousFile != null) {
                    withContext(Dispatchers.IO) { previousFile.delete() }
                }
                if (!holdActive || myGen != pressGeneration) return@launch

                val started = audioRecorder.startAsync(scope) { clip ->
                    stagedAudio = clip
                    feedbackBanner = "Voice clip ready (${formatElapsedClock(clip.durationMs)})"
                }
                if (!holdActive || myGen != pressGeneration) {
                    if (started) {
                        audioRecorder.cancelAsync()
                    }
                    return@launch
                }
                if (!started) {
                    if (voiceInput.isAvailable()) {
                        offlineVoiceActive = true
                        voiceInput.start()
                    } else {
                        feedbackBanner = "Unable to start microphone recording"
                    }
                }
            } else {
                // Mode A (Coach OFF, or Anthropic text+image provider): strictly on-device STT.
                if (voiceInput.isAvailable()) {
                    offlineVoiceActive = true
                    voiceInput.start()
                } else {
                    feedbackBanner = "On-device speech recognition is unavailable on this device"
                }
            }
        }
    }

    fun finishHoldToTalk(cancelled: Boolean) {
        holdActive = false
        pressGeneration++
        if (offlineVoiceActive) {
            voiceInput.stop()
            offlineVoiceActive = false
            if (cancelled) {
                queryText = ""
                voiceInitiatedText = false
                feedbackBanner = "Voice input cancelled"
            }
            return
        }
        scope.launch {
            if (cancelled) {
                if (audioRecorder.isRecording.value) {
                    audioRecorder.cancelAsync()
                    feedbackBanner = "Recording cancelled"
                }
            } else if (audioRecorder.isRecording.value) {
                val clip = audioRecorder.stopAsync()
                if (clip != null) {
                    stagedAudio = clip
                    feedbackBanner = "Voice note attached (${formatElapsedClock(clip.durationMs)})"
                } else {
                    feedbackBanner = "Hold longer to record a voice note"
                }
            }
        }
    }

    fun dispatchComposerInput(selectedDate: LocalDate, todaySnapshot: GooseTodaySnapshot?) {
        if (isProcessing) return
        val text = queryText.trim()
        val photo = stagedPhoto
        val audio = stagedAudio
        if (text.isEmpty() && photo == null && audio == null) return

        isProcessing = true
        feedbackBanner = null
        val inputMode = when {
            photo != null -> ConciergeInputMode.PHOTO
            audio != null || voiceInitiatedText -> ConciergeInputMode.VOICE
            else -> ConciergeInputMode.TEXT
        }
        val dayKey = selectedDate.toString()
        val zone = ZoneId.systemDefault()
        val plannedBedSec = selectedDate.atTime(23, 0).atZone(zone).toEpochSecond()
        val bioSnapshot = buildBiometricSnapshot(selectedDate, todaySnapshot)

        scope.launch {
            val batch = withContext(Dispatchers.IO) {
                resolveComposerInputIo(
                    context = context,
                    repo = repo,
                    queue = queue,
                    dayKey = dayKey,
                    date = selectedDate,
                    zone = zone,
                    plannedBedSec = plannedBedSec,
                    bioSnapshot = bioSnapshot,
                    text = text,
                    inputMode = inputMode,
                    photo = photo,
                    audio = audio,
                )
            }
            isProcessing = false
            if (batch.cards.isNotEmpty()) {
                reviewStatusMessage = null
                pendingBatch = batch
                queryText = ""
                voiceInitiatedText = false
                stagedPhoto = null
                val audioToDelete = stagedAudio?.file
                stagedAudio = null
                if (audioToDelete != null) {
                    withContext(Dispatchers.IO) { audioToDelete.delete() }
                }
                refreshQueue()
            } else {
                feedbackBanner = batch.errorNotice
                    ?: "Nothing actionable recognized — try phrasing a meal, check-in, or command"
            }
        }
    }

    fun openQueuedEntry(entry: CaptureQueueEntry, selectedDate: LocalDate) {
        if (isProcessing) return
        isProcessing = true
        feedbackBanner = null
        scope.launch {
            val batch = withContext(Dispatchers.IO) {
                val nowMs = System.currentTimeMillis()
                val existingJson = entry.resolvedJson
                if (!existingJson.isNullOrBlank()) {
                    val (card, confs) = ConciergePlatePrompts.parsePlateVisionResponse(
                        rawJson = existingJson,
                        cardId = "queue_${entry.jobId}",
                        dayKey = entry.dayKey.ifBlank { selectedDate.toString() },
                        nowEpochMs = nowMs,
                        localPhotoId = entry.jobId,
                    )
                    return@withContext ConciergePendingBatch(listOf(card), mapOf(card.cardId to confs))
                }
                val file = queue.photoFile(entry.jobId)
                val bytes = if (file.isFile) file.readBytes() else null
                if (bytes != null && ConciergeTier1Gate.canCall(context, requiresVision = true)) {
                    queue.updateStatus(entry.jobId, CaptureQueueStatus.PROCESSING)
                    try {
                        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                        val coach = AiCoach(repo)
                        val reply = coach.completeMinimalMultimodal(
                            ctx = context,
                            systemPrompt = ConciergePlatePrompts.PLATE_VISION_SYSTEM_PROMPT,
                            userPrompt = entry.note.orEmpty(),
                            image = InlineImage(b64, "image/jpeg"),
                            audio = null,
                        )
                        val (card, confs) = ConciergePlatePrompts.parsePlateVisionResponse(
                            rawJson = reply,
                            cardId = "queue_${entry.jobId}",
                            dayKey = entry.dayKey.ifBlank { selectedDate.toString() },
                            nowEpochMs = nowMs,
                            localPhotoId = entry.jobId,
                        )
                        if (card.state == CardResolutionState.READY) {
                            queue.updateStatus(entry.jobId, CaptureQueueStatus.READY, resolvedJson = reply)
                        } else {
                            queue.updateStatus(entry.jobId, CaptureQueueStatus.FAILED, errorMessage = card.errorMessage, incrementRetry = true)
                        }
                        return@withContext ConciergePendingBatch(listOf(card), mapOf(card.cardId to confs))
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        queue.updateStatus(entry.jobId, CaptureQueueStatus.QUEUED_OFFLINE, errorMessage = e.message, incrementRetry = true)
                    }
                }
                val fallback = ConciergeIntentRouter.buildOfflinePhotoFallbackCard(
                    cardId = "queue_${entry.jobId}",
                    dayKey = entry.dayKey.ifBlank { selectedDate.toString() },
                    nowEpochMs = nowMs,
                    localPhotoId = entry.jobId,
                    tier1Enabled = ConciergeTier1Gate.canCall(context, requiresVision = true),
                )
                ConciergePendingBatch(listOf(fallback))
            }
            isProcessing = false
            pendingBatch = batch
            refreshQueue()
        }
    }

    fun confirmCard(
        batch: ConciergePendingBatch,
        confirmedCard: ConciergeActionCard,
        onDataMutated: () -> Unit,
    ) {
        if (committingCardId != null) return
        committingCardId = confirmedCard.cardId
        scope.launch {
            val result = executor.commit(confirmedCard)
            committingCardId = null
            when (result) {
                is ConciergeCommitResult.Committed -> {
                    onDataMutated()
                    refreshQueue()
                    val remaining = batch.cards.filterNot { it.cardId == confirmedCard.cardId }
                    if (remaining.isEmpty()) {
                        pendingBatch = null
                        feedbackBanner = result.summary
                    } else {
                        reviewStatusMessage = result.summary
                        pendingBatch = batch.copy(cards = remaining)
                    }
                }
                is ConciergeCommitResult.Failed -> {
                    reviewStatusMessage = result.message
                }
                is ConciergeCommitResult.ReadOnly,
                is ConciergeCommitResult.RejectedUnconfirmed,
                -> {
                    val remaining = batch.cards.filterNot { it.cardId == confirmedCard.cardId }
                    pendingBatch = remaining.takeIf { it.isNotEmpty() }?.let { batch.copy(cards = it) }
                }
            }
        }
    }

    fun discardCard(batch: ConciergePendingBatch, discarded: ConciergeActionCard) {
        val remaining = batch.cards.filterNot { it.cardId == discarded.cardId }
        if (discarded is ConciergeActionCard.MealCard && !discarded.localPhotoId.isNullOrBlank()) {
            val removeId = discarded.localPhotoId!!
            scope.launch(Dispatchers.IO) {
                queue.remove(removeId)
                refreshQueue()
            }
        }
        pendingBatch = remaining.takeIf { it.isNotEmpty() }?.let { batch.copy(cards = it) }
    }

    fun handleFallbackAction(
        mealCard: ConciergeActionCard.MealCard,
        action: String,
        selectedDate: LocalDate,
        onOpenFoodCapture: (FoodCaptureSubView) -> Unit,
    ) {
        pendingBatch = null
        when (action.trim().lowercase(Locale.US)) {
            "retry_when_online" -> {
                feedbackBanner = "Photo kept in offline queue"
            }
            "retry" -> {
                val jobId = mealCard.localPhotoId
                val entry = jobId?.let { id -> queuedEntries.firstOrNull { it.jobId == id } }
                if (entry != null) {
                    openQueuedEntry(entry, selectedDate)
                } else {
                    feedbackBanner = "Ready to retry input"
                }
            }
            "voice_describe" -> {
                feedbackBanner = "Hold mic to describe this meal"
            }
            "scan_label_ocr" -> onOpenFoodCapture(FoodCaptureSubView.LabelOcr)
            "quick_kcal" -> onOpenFoodCapture(FoodCaptureSubView.QuickMacro)
            "search_catalog" -> onOpenFoodCapture(FoodCaptureSubView.Main)
            else -> when {
                action.contains("label", ignoreCase = true) -> onOpenFoodCapture(FoodCaptureSubView.LabelOcr)
                action.contains("barcode", ignoreCase = true) -> onOpenFoodCapture(FoodCaptureSubView.Barcode)
                action.contains("quick", ignoreCase = true) -> onOpenFoodCapture(FoodCaptureSubView.QuickMacro)
                else -> onOpenFoodCapture(FoodCaptureSubView.Main)
            }
        }
    }
}

/**
 * Quiet matte-obsidian Editorial Dawn Front-Door Universal Concierge Composer.
 *
 * Unifies Hold-to-Talk Mic (with live center-weighted waveform), Snap Plate/Barcode/Label Photo,
 * and Type — supporting simultaneous photo + voice in one shot.
 *
 * Privacy & Safety Invariants:
 * - Strictly `0 0 0 0` default network: when Private Coach is OFF, uses on-device [CoachVoiceInput],
 *   deterministic [ConciergeIntentRouter.routeOffline], and local offline queue/fallback with zero
 *   network calls.
 * - Zero silent unconfirmed DB writes: every parsed card opens [GooseConciergeActionReviewSheet]
 *   with `confirmed = false` and commits ONLY via [ConciergeCardExecutor.commit] after user click.
 * - Clean-room audio/waveform/camera UX pattern from `google-ai-edge/gallery` (Apache-2.0).
 */
@Composable
internal fun GooseConciergeComposerSection(
    selectedDate: LocalDate,
    todaySnapshot: GooseTodaySnapshot?,
    repo: WhoopRepository,
    onNavigate: (ConciergeNavTarget) -> Unit,
    onOpenFoodCapture: (FoodCaptureSubView) -> Unit,
    onDataMutated: () -> Unit,
    modifier: Modifier = Modifier,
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

    // Track elapsed time for Mode A on-device voice sessions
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

    val askAudioPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) {
            state.feedbackBanner = "Microphone permission required for voice capture"
        }
    }

    val pickPhotoLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) {
            state.handlePickedPhotoUri(uri, selectedDate)
        }
    }

    // Lifecycle & disposal safety (`OnAppBackgroundedEffect` pattern)
    DisposableEffect(lifecycleOwner, state) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                state.audioRecorder.cancel()
                if (state.offlineVoiceActive) {
                    state.voiceInput.stop()
                    state.offlineVoiceActive = false
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            state.audioRecorder.release()
            state.voiceInput.destroy()
        }
    }

    val canSend = !state.isProcessing &&
        (state.queryText.isNotBlank() || state.stagedPhoto != null || state.stagedAudio != null)

    // Quiet matte-obsidian Editorial Dawn Universal Concierge Bar
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(GooseShapes.Panel)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Panel)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ConciergeComposerHeaderRow(
            queuedEntries = state.queuedEntries,
            onOpenQueued = { entry -> state.openQueuedEntry(entry, selectedDate) },
        )

        ConciergeAttachmentsStrip(
            stagedPhoto = state.stagedPhoto,
            stagedAudio = state.stagedAudio,
            onRemovePhoto = state::removeStagedPhoto,
            onRemoveAudio = state::removeStagedAudio,
        )

        if (isRecordingAny) {
            ConciergeRecordingWaveformRow(
                elapsedMs = activeElapsedMs,
                audioLevel = activeWaveformLevel,
            )
        }

        ConciergePrimaryInputRow(
            queryText = state.queryText,
            isProcessing = state.isProcessing,
            isRecordingAny = isRecordingAny,
            canSend = canSend,
            onQueryChange = {
                state.queryText = it
                state.voiceInitiatedText = false
            },
            onOpenCamera = { state.cameraPickerOpen = true },
            onStartHoldToTalk = {
                state.startHoldToTalk(haptics) {
                    askAudioPermission.launch(Manifest.permission.RECORD_AUDIO)
                }
            },
            onFinishHoldToTalk = state::finishHoldToTalk,
            onSend = { state.dispatchComposerInput(selectedDate, todaySnapshot) },
        )

        if (state.isProcessing) {
            Text(
                text = "Analyzing input…",
                style = GooseType.MonoCaption.copy(color = tokens.signalLabActive),
            )
        } else if (!state.feedbackBanner.isNullOrBlank()) {
            Text(
                text = state.feedbackBanner.orEmpty(),
                style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    ConciergeComposerOverlays(
        state = state,
        selectedDate = selectedDate,
        isRecordingAny = isRecordingAny,
        onPickLibrary = {
            pickPhotoLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        },
        onOpenFoodCapture = onOpenFoodCapture,
        onNavigate = onNavigate,
        onDataMutated = onDataMutated,
    )
}

@Composable
private fun ConciergeComposerHeaderRow(
    queuedEntries: List<CaptureQueueEntry>,
    onOpenQueued: (CaptureQueueEntry) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = "CONCIERGE",
            style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
        )
        if (queuedEntries.isNotEmpty()) {
            val readyCount = queuedEntries.count { it.status == CaptureQueueStatus.READY }
            val pillLabel = if (readyCount > 0) {
                "$readyCount READY PHOTO${if (readyCount == 1) "" else "S"} · REVIEW"
            } else {
                "${queuedEntries.size} QUEUED PHOTO${if (queuedEntries.size == 1) "" else "S"}"
            }
            Row(
                modifier = Modifier
                    .clip(GooseShapes.Pill)
                    .background(tokens.surfaceElevated)
                    .border(0.5.dp, tokens.borderGridRule, GooseShapes.Pill)
                    .goosePressable(pressedScale = 0.96f) {
                        queuedEntries.firstOrNull()?.let(onOpenQueued)
                    }
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(5.dp)
                        .clip(CircleShape)
                        .background(if (readyCount > 0) tokens.signalLabActive else tokens.signalWarning),
                )
                Text(
                    text = pillLabel,
                    style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
                )
            }
        }
    }
}

@Composable
private fun ConciergeAttachmentsStrip(
    stagedPhoto: StagedPlatePhoto?,
    stagedAudio: RecordedAudioClip?,
    onRemovePhoto: (StagedPlatePhoto) -> Unit,
    onRemoveAudio: (RecordedAudioClip) -> Unit,
) {
    val tokens = GooseTheme.tokens
    AnimatedVisibility(visible = stagedPhoto != null || stagedAudio != null) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            stagedPhoto?.let { photo ->
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .clip(GooseShapes.Card)
                        .background(tokens.surfaceElevated)
                        .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card),
                ) {
                    if (photo.thumbnail != null) {
                        Image(
                            bitmap = photo.thumbnail.asImageBitmap(),
                            contentDescription = "Staged plate photo",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.CameraAlt,
                            contentDescription = null,
                            tint = tokens.contentSecondary,
                            modifier = Modifier
                                .size(20.dp)
                                .align(Alignment.Center),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(2.dp)
                            .size(18.dp)
                            .clip(CircleShape)
                            .background(tokens.surfaceCanvas)
                            .goosePressable(pressedScale = 0.9f) { onRemovePhoto(photo) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Remove photo",
                            tint = tokens.contentPrimary,
                            modifier = Modifier.size(11.dp),
                        )
                    }
                }
            }

            stagedAudio?.let { clip ->
                Row(
                    modifier = Modifier
                        .height(40.dp)
                        .clip(GooseShapes.Card)
                        .background(tokens.surfaceElevated)
                        .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.GraphicEq,
                        contentDescription = null,
                        tint = tokens.signalLabActive,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = formatElapsedClock(clip.durationMs),
                        style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                    )
                    Text(
                        text = "VOICE NOTE",
                        style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                    )
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Remove voice note",
                        tint = tokens.contentSecondary,
                        modifier = Modifier
                            .size(15.dp)
                            .goosePressable(pressedScale = 0.9f) { onRemoveAudio(clip) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ConciergeRecordingWaveformRow(
    elapsedMs: Long,
    audioLevel: Float,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(GooseShapes.Card)
            .background(tokens.surfaceInstrument)
            .border(0.5.dp, tokens.signalLabActive, GooseShapes.Card)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(tokens.signalLabActive),
        )
        Text(
            text = formatElapsedClock(elapsedMs),
            style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
        )
        GooseWaveformBars(
            audioLevel = audioLevel,
            barColor = tokens.signalLabActive,
            modifier = Modifier
                .weight(1f)
                .height(26.dp),
        )
        Text(
            text = "Release · Send",
            style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
            maxLines = 1,
        )
    }
}

@Composable
private fun ConciergePrimaryInputRow(
    queryText: String,
    isProcessing: Boolean,
    isRecordingAny: Boolean,
    canSend: Boolean,
    onQueryChange: (String) -> Unit,
    onOpenCamera: () -> Unit,
    onStartHoldToTalk: () -> Unit,
    onFinishHoldToTalk: (Boolean) -> Unit,
    onSend: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Camera / Plate / Barcode / Label trigger
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(GooseShapes.Card)
                .background(tokens.surfaceElevated)
                .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
                .goosePressable(enabled = !isProcessing, pressedScale = 0.94f, onClick = onOpenCamera)
                .semantics { contentDescription = "Capture plate photo, barcode, or label" },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.CameraAlt,
                contentDescription = null,
                tint = tokens.contentPrimary,
                modifier = Modifier.size(19.dp),
            )
        }

        // Text Composer Input
        OutlinedTextField(
            value = queryText,
            onValueChange = onQueryChange,
            singleLine = true,
            enabled = !isProcessing,
            placeholder = {
                Text(
                    text = "Log meal, check-in, or ask…",
                    style = GooseType.Body.copy(color = tokens.contentTertiary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            textStyle = GooseType.Body.copy(color = tokens.contentPrimary),
            shape = GooseShapes.Card,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { if (canSend) onSend() }),
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = tokens.contentPrimary,
                unfocusedTextColor = tokens.contentPrimary,
                focusedBorderColor = tokens.contentPrimary,
                unfocusedBorderColor = tokens.borderGridRule,
                cursorColor = tokens.contentPrimary,
                focusedContainerColor = tokens.surfaceInstrument,
                unfocusedContainerColor = tokens.surfaceInstrument,
            ),
            modifier = Modifier.weight(1f),
        )

        // Hold-to-Talk Mic Button (`google-ai-edge/gallery` clean-room press/release + slide-off cancel)
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(GooseShapes.Card)
                .background(if (isRecordingAny) tokens.signalLabActive else tokens.surfaceElevated)
                .border(
                    0.5.dp,
                    if (isRecordingAny) tokens.signalLabActive else tokens.borderGridRule,
                    GooseShapes.Card,
                )
                .pointerInput(isProcessing) {
                    if (isProcessing) return@pointerInput
                    detectTapGestures(
                        onPress = {
                            onStartHoldToTalk()
                            val released = tryAwaitRelease()
                            onFinishHoldToTalk(!released)
                        },
                    )
                }
                .semantics { contentDescription = "Hold to talk" },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Mic,
                contentDescription = null,
                tint = if (isRecordingAny) tokens.contentOnActionPrimary else tokens.contentPrimary,
                modifier = Modifier.size(19.dp),
            )
        }

        // Explicit Send / Dispatch CTA
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(GooseShapes.Card)
                .background(if (canSend) tokens.surfaceActionPrimary else tokens.surfaceElevated)
                .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
                .goosePressable(enabled = canSend, pressedScale = 0.94f, onClick = onSend)
                .semantics { contentDescription = "Analyze input" },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.Send,
                contentDescription = null,
                tint = if (canSend) tokens.contentOnActionPrimary else tokens.contentTertiary,
                modifier = Modifier.size(18.dp),
            )
        }
    }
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
            properties = DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
            ),
        ) {
            GooseConciergeCameraSheet(
                selectedDate = selectedDate,
                queue = state.queue,
                onPhotoCaptured = { staged ->
                    state.stagedPhoto = staged
                    state.cameraPickerOpen = false
                    state.feedbackBanner = "Plate photo attached — add a voice note or send"
                    state.refreshQueue()
                },
                onPickLibrary = onPickLibrary,
                onOpenBarcode = {
                    state.cameraPickerOpen = false
                    onOpenFoodCapture(FoodCaptureSubView.Barcode)
                },
                onOpenLabelOcr = {
                    state.cameraPickerOpen = false
                    onOpenFoodCapture(FoodCaptureSubView.LabelOcr)
                },
                onDismiss = { state.cameraPickerOpen = false },
            )
        }
    }

    // Action Card Review Sheet Overlay (Zero Silent Writes — Explicit Confirm Required)
    state.pendingBatch?.let { batch ->
        Dialog(
            onDismissRequest = { state.pendingBatch = null },
            properties = DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
            ),
        ) {
            GooseConciergeActionReviewSheet(
                cards = batch.cards,
                itemConfidencesByCardId = batch.itemConfidencesByCardId,
                committingCardId = state.committingCardId,
                statusMessage = state.reviewStatusMessage,
                onConfirmCard = { confirmedCard ->
                    state.confirmCard(batch, confirmedCard, onDataMutated)
                },
                onDiscardCard = { discarded ->
                    state.discardCard(batch, discarded)
                },
                onNavigate = onNavigate,
                onFallbackAction = { mealCard, action ->
                    state.handleFallbackAction(mealCard, action, selectedDate, onOpenFoodCapture)
                },
                onClose = { state.pendingBatch = null },
            )
        }
    }
}

/**
 * Clean-room 21-bar center-weighted live audio waveform (`google-ai-edge/gallery` Apache-2.0
 * pattern) using parabolic center envelope and spring smoothing strictly with Goose semantic tokens.
 */
@Composable
internal fun GooseWaveformBars(
    audioLevel: Float,
    barColor: Color,
    modifier: Modifier = Modifier,
    barCount: Int = 21,
) {
    val smoothed by animateFloatAsState(
        targetValue = audioLevel.coerceIn(0f, 1f),
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessHigh,
        ),
        label = "concierge_waveform_level",
    )
    val lifecycleOwner = LocalLifecycleOwner.current
    var idlePhase by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(lifecycleOwner) {
        runWaveformPhaseLoopWhenStarted(lifecycleOwner.lifecycle) {
            idlePhase = (idlePhase + 0.35f) % (2f * PI.toFloat())
        }
    }

    Canvas(modifier = modifier) {
        val count = barCount.coerceAtLeast(3)
        val slotWidth = size.width / count.toFloat()
        val barWidth = (slotWidth * 0.45f).coerceAtLeast(2.dp.toPx())
        val minBarH = 4.dp.toPx().coerceAtMost(size.height)
        val maxBarH = size.height
        val centerIdx = (count - 1) / 2f

        for (i in 0 until count) {
            val dist = if (centerIdx > 0f) (i - centerIdx) / centerIdx else 0f
            val envelope = (1f - 0.65f * dist * dist).coerceIn(0.2f, 1f)
            val ripple = 0.5f + 0.5f * sin(idlePhase + i * 0.55f)
            val level = (0.08f + smoothed * 0.92f) * envelope * (0.55f + 0.45f * ripple)
            val barH = (minBarH + (maxBarH - minBarH) * level.coerceIn(0f, 1f)).coerceIn(minBarH, maxBarH)
            val x = i * slotWidth + (slotWidth - barWidth) / 2f
            val y = (size.height - barH) / 2f
            drawRoundRect(
                color = barColor,
                topLeft = Offset(x, y),
                size = Size(barWidth, barH),
                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
            )
        }
    }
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

/**
 * Editorial Dawn Plate Camera + Capture Picker Sheet using CameraX `PreviewView` + `ImageCapture`.
 */
@Composable
private fun GooseConciergeCameraSheet(
    selectedDate: LocalDate,
    queue: ConciergeCaptureQueue,
    onPhotoCaptured: (StagedPlatePhoto) -> Unit,
    onPickLibrary: () -> Unit,
    onOpenBarcode: () -> Unit,
    onOpenLabelOcr: () -> Unit,
    onDismiss: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var cameraGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
        )
    }
    var previewView by remember { mutableStateOf<PreviewView?>(null) }
    var imageCapture by remember { mutableStateOf<ImageCapture?>(null) }
    var capturing by remember { mutableStateOf(false) }
    var captureError by remember { mutableStateOf<String?>(null) }

    val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        cameraGranted = granted
    }

    DisposableEffect(cameraGranted, previewView, lifecycleOwner) {
        val view = previewView
        if (!cameraGranted || view == null) {
            return@DisposableEffect onDispose {}
        }
        var disposed = false
        var boundProvider: ProcessCameraProvider? = null
        val mainExecutor = ContextCompat.getMainExecutor(context)
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener(
            {
                if (disposed) return@addListener
                val provider = try {
                    future.get()
                } catch (_: Exception) {
                    null
                } ?: return@addListener
                if (disposed) return@addListener
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(view.surfaceProvider)
                }
                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()
                try {
                    provider.unbindAll()
                    provider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        capture,
                    )
                    if (!disposed) {
                        boundProvider = provider
                        imageCapture = capture
                    } else {
                        provider.unbindAll()
                    }
                } catch (_: Exception) {
                    captureError = "Unable to bind camera preview"
                }
            },
            mainExecutor,
        )
        onDispose {
            disposed = true
            imageCapture = null
            try {
                boundProvider?.unbindAll()
            } catch (_: Exception) {
                // Ignore teardown error
            }
            boundProvider = null
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            GooseSubpageHeader(
                title = "Capture Meal",
                subtitle = "PLATE PHOTO · BARCODE · LABEL OCR",
                onBack = onDismiss,
                instrumentMode = true,
            )

            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (cameraGranted) {
                    AndroidView(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(300.dp)
                            .clip(GooseShapes.Card)
                            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card),
                        factory = { ctx -> PreviewView(ctx).also { previewView = it } },
                        onRelease = { v -> if (previewView === v) previewView = null },
                    )
                    GoosePrimaryButton(
                        text = if (capturing) "Capturing..." else "Snap Plate Photo",
                        icon = Icons.Rounded.CameraAlt,
                        enabled = !capturing && imageCapture != null,
                        onClick = {
                            val cap = imageCapture ?: return@GoosePrimaryButton
                            capturing = true
                            captureError = null
                            val captureExecutor = Executors.newSingleThreadExecutor()
                            val tempFile = File(context.cacheDir, "plate_${UUID.randomUUID()}.jpg")
                            val opts = ImageCapture.OutputFileOptions.Builder(tempFile).build()
                            cap.takePicture(
                                opts,
                                captureExecutor,
                                object : ImageCapture.OnImageSavedCallback {
                                    override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                                        captureExecutor.shutdown()
                                        scope.launch {
                                            val staged = withContext(Dispatchers.IO) {
                                                try {
                                                    val entry = queue.enqueueFile(
                                                        sourcePhoto = tempFile,
                                                        dayKey = selectedDate.toString(),
                                                        status = CaptureQueueStatus.QUEUED_OFFLINE,
                                                    ) ?: return@withContext null
                                                    val savedFile = queue.photoFile(entry.jobId)
                                                    val bytes = if (savedFile.isFile) savedFile.readBytes() else return@withContext null
                                                    StagedPlatePhoto(entry.jobId, bytes, decodeSmallThumb(bytes))
                                                } finally {
                                                    tempFile.delete()
                                                }
                                            }
                                            capturing = false
                                            if (staged != null) {
                                                onPhotoCaptured(staged)
                                            } else {
                                                captureError = "Unable to encode captured photo"
                                            }
                                        }
                                    }

                                    override fun onError(exception: ImageCaptureException) {
                                        captureExecutor.shutdown()
                                        tempFile.delete()
                                        scope.launch {
                                            capturing = false
                                            captureError = "Camera capture failed"
                                        }
                                    }
                                },
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    GooseStatusStrip(
                        title = "Camera access required",
                        detail = "Allow camera access for plate photos, barcodes, and nutrition labels",
                        dotColor = tokens.signalWarning,
                        actionLabel = "ALLOW",
                        onAction = { askCamera.launch(Manifest.permission.CAMERA) },
                    )
                }

                captureError?.let { err ->
                    Text(
                        text = err,
                        style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
                    )
                }

                GooseHairlineDivider(color = tokens.borderGridRule)

                // Quick secondary capture routes (Photo Library · Offline Barcode · Offline Label OCR)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CameraModeButton(
                        label = "Library",
                        icon = Icons.Rounded.PhotoLibrary,
                        onClick = onPickLibrary,
                        modifier = Modifier.weight(1f),
                    )
                    CameraModeButton(
                        label = "Barcode",
                        icon = Icons.Rounded.QrCodeScanner,
                        onClick = onOpenBarcode,
                        modifier = Modifier.weight(1f),
                    )
                    CameraModeButton(
                        label = "Label OCR",
                        icon = Icons.Rounded.DocumentScanner,
                        onClick = onOpenLabelOcr,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun CameraModeButton(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = modifier
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
            .goosePressable(pressedScale = 0.96f, onClick = onClick)
            .padding(vertical = 12.dp, horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tokens.contentPrimary,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = label,
            style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
            maxLines = 1,
        )
    }
}

private suspend fun resolveComposerInputIo(
    context: Context,
    repo: WhoopRepository,
    queue: ConciergeCaptureQueue,
    dayKey: String,
    date: LocalDate,
    zone: ZoneId,
    plannedBedSec: Long,
    bioSnapshot: BiometricSnapshot?,
    text: String,
    inputMode: ConciergeInputMode,
    photo: StagedPlatePhoto?,
    audio: RecordedAudioClip?,
): ConciergePendingBatch {
    val nowMs = System.currentTimeMillis()
    CoreRead.open(context)

    val foodLookup = FoodLookupPort { query, limit ->
        CoreFood.search(query, limit).mapNotNull { item ->
            val kcal = item.per100g["energy_kcal"] ?: return@mapNotNull null
            FoodLookupCandidate(
                foodId = item.id,
                name = item.name,
                servingG = item.servingG,
                kcalPer100g = kcal,
                proteinPer100g = item.per100g["protein_g"],
                carbsPer100g = item.per100g["carbs_g"],
                fatPer100g = item.per100g["fat_g"],
                catalogJson = item.json.toString(),
            )
        }
    }

    // 1. Photo path (with optional simultaneous voice clip or typed caption)
    if (photo != null) {
        val visionAllowed = ConciergeTier1Gate.canCall(context, requiresVision = true)
        if (!visionAllowed) {
            val fallback = ConciergeIntentRouter.buildOfflinePhotoFallbackCard(
                cardId = "photo_${photo.jobId}",
                dayKey = dayKey,
                nowEpochMs = nowMs,
                localPhotoId = photo.jobId,
                tier1Enabled = false,
            )
            return ConciergePendingBatch(listOf(fallback))
        }

        queue.updateStatus(photo.jobId, CaptureQueueStatus.PROCESSING)
        return try {
            val inlineImage = InlineImage(
                base64 = Base64.encodeToString(photo.jpegBytes, Base64.NO_WRAP),
                mimeType = "image/jpeg",
            )
            val inlineAudio = audio?.takeIf { it.file.isFile && it.file.length() > 0L }?.let {
                InlineAudio(
                    base64 = Base64.encodeToString(it.file.readBytes(), Base64.NO_WRAP),
                    mimeType = it.mimeType,
                )
            }
            val coach = AiCoach(repo)
            val reply = coach.completeMinimalMultimodal(
                ctx = context,
                systemPrompt = ConciergePlatePrompts.PLATE_VISION_SYSTEM_PROMPT,
                userPrompt = text,
                image = inlineImage,
                audio = inlineAudio,
            )
            val (card, confs) = ConciergePlatePrompts.parsePlateVisionResponse(
                rawJson = reply,
                cardId = "photo_${photo.jobId}",
                dayKey = dayKey,
                nowEpochMs = nowMs,
                localPhotoId = photo.jobId,
            )
            if (card.state == CardResolutionState.READY) {
                queue.updateStatus(photo.jobId, CaptureQueueStatus.READY, resolvedJson = reply)
            } else {
                queue.updateStatus(photo.jobId, CaptureQueueStatus.FAILED, errorMessage = card.errorMessage, incrementRetry = true)
            }
            ConciergePendingBatch(listOf(card), mapOf(card.cardId to confs))
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            queue.updateStatus(photo.jobId, CaptureQueueStatus.QUEUED_OFFLINE, errorMessage = e.message, incrementRetry = true)
            val fallback = ConciergeIntentRouter.buildOfflinePhotoFallbackCard(
                cardId = "photo_${photo.jobId}",
                dayKey = dayKey,
                nowEpochMs = nowMs,
                localPhotoId = photo.jobId,
                tier1Enabled = true,
            )
            ConciergePendingBatch(listOf(fallback))
        }
    }

    // 2. Audio-only or Audio+Text Tier-1 path (strictly gated)
    if (audio != null && audio.file.isFile && audio.file.length() > 0L &&
        ConciergeTier1Gate.canCall(context, requiresVision = false)
    ) {
        try {
            val inlineAudio = InlineAudio(
                base64 = Base64.encodeToString(audio.file.readBytes(), Base64.NO_WRAP),
                mimeType = audio.mimeType,
            )
            val coach = AiCoach(repo)
            val reply = coach.completeMinimalMultimodal(
                ctx = context,
                systemPrompt = ConciergePlatePrompts.MULTI_DOMAIN_SYSTEM_PROMPT,
                userPrompt = text,
                image = null,
                audio = inlineAudio,
            )
            val cards = ConciergeIntentRouter.parseTier1MultiDomainJson(
                rawJson = reply,
                rawInput = text.ifBlank { "Voice note" },
                inputMode = ConciergeInputMode.VOICE,
                date = date,
                zone = zone,
                plannedBedtimeEpochSec = plannedBedSec,
                nowEpochMs = nowMs,
                biometricSnapshot = bioSnapshot,
                foodLookup = foodLookup,
            )
            if (cards.isNotEmpty()) {
                return ConciergePendingBatch(cards)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (text.isBlank()) {
                return ConciergePendingBatch(
                    cards = emptyList(),
                    errorNotice = e.message?.takeIf { it.isNotBlank() }
                        ?: "Voice analysis unavailable — use on-device dictation or type your note.",
                )
            }
            // Fall back cleanly to deterministic Tier-0 offline routing when typed text is present
        }
    }

    // 3. Default 0 0 0 0 Tier-0 Deterministic Offline Router (<20 ms, zero network calls)
    val offlineCards = ConciergeIntentRouter.routeOffline(
        rawInput = text,
        inputMode = inputMode,
        date = date,
        zone = zone,
        plannedBedtimeEpochSec = plannedBedSec,
        nowEpochMs = nowMs,
        biometricSnapshot = bioSnapshot,
        foodLookup = foodLookup,
    )
    return ConciergePendingBatch(offlineCards)
}

internal fun buildBiometricSnapshot(
    date: LocalDate,
    todaySnapshot: GooseTodaySnapshot?,
): BiometricSnapshot? {
    val snap = todaySnapshot ?: return null
    val day = snap.day ?: return null
    val b = snap.baselines
    return BiometricSnapshot(
        dayKey = date.toString(),
        hrvMs = day.hrv,
        hrvBaseline7dMs = b[CoreRead.Metric.Hrv],
        restingHrBpm = day.restingHr?.toDouble(),
        restingHrBaseline7dBpm = b[CoreRead.Metric.RestingHr],
        chargePct = day.charge,
        chargeBaseline7dPct = b[CoreRead.Metric.Charge],
        sleepMinutes = day.sleepMinutes,
        sleepBaseline7dMinutes = b[CoreRead.Metric.Rest],
        deepMinutes = day.deepMinutes,
        remMinutes = day.remMinutes,
        sleepEfficiencyPct = day.efficiency,
        strain = day.effort?.let { GooseLogic.effortToWhoopStrain(it) },
        stressMean = snap.daytimeStressMean,
        skinTempDevC = day.skinTempDev,
        respRateBpm = day.respRate,
        spo2Pct = day.spo2,
    )
}

private fun decodeSmallThumb(jpegBytes: ByteArray): Bitmap? = try {
    val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
    BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
} catch (_: Exception) {
    null
}

private fun formatElapsedClock(elapsedMs: Long): String {
    val totalSec = (elapsedMs / 1_000L).coerceAtLeast(0L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return String.format(Locale.US, "%d:%02d", mins, secs)
}
