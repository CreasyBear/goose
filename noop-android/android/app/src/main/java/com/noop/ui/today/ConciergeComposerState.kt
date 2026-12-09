package com.noop.ui.today

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.core.content.ContextCompat
import com.noop.ai.AiCoach
import com.noop.ai.AiKeyStore
import com.noop.ai.InlineImage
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
import com.noop.concierge.ConciergeTier1Gate
import com.noop.concierge.RecordedAudioClip
import com.noop.data.WhoopRepository
import com.noop.food.FoodPhotoEncoder
import com.noop.ui.CoachVoiceInput
import com.noop.ui.nutrition.ConciergePlatePrompts
import com.noop.ui.nutrition.FoodCaptureSubView
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

internal class ConciergeComposerState(
    val context: Context,
    val repo: WhoopRepository,
    val scope: CoroutineScope,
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

    var offlineVoiceActive by mutableStateOf(false)
    var offlineVoiceLevel by mutableFloatStateOf(0f)
    var offlineVoiceElapsedMs by mutableLongStateOf(0L)
    var voiceInitiatedText by mutableStateOf(false)
    var pressGeneration by mutableIntStateOf(0)
    var holdActive by mutableStateOf(false)

    val voiceInput: CoachVoiceInput = CoachVoiceInput(
        context = context,
        onPartial = { partial -> if (partial.isNotBlank()) { queryText = partial; voiceInitiatedText = true } },
        onFinal = { finalText ->
            offlineVoiceActive = false; offlineVoiceLevel = 0f
            if (finalText.isNotBlank()) { queryText = finalText.trim(); voiceInitiatedText = true }
        },
        onError = { err -> offlineVoiceActive = false; offlineVoiceLevel = 0f; feedbackBanner = err },
        onRmsChanged = { rmsDb -> offlineVoiceLevel = ConciergeAmplitudeNormalizer.normalizeSpeechRmsDb(rmsDb) },
    )

    fun refreshQueue() {
        scope.launch {
            queuedEntries = withContext(Dispatchers.IO) { queue.sweep(); queue.list() }
        }
    }

    fun handlePickedPhotoUri(uri: Uri, selectedDate: LocalDate) {
        cameraPickerOpen = false
        scope.launch {
            val staged = withContext(Dispatchers.IO) {
                val b64 = FoodPhotoEncoder.encodeJpegBase64(context, uri) ?: return@withContext null
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                val entry = queue.enqueue(bytes, selectedDate.toString(), status = CaptureQueueStatus.QUEUED_OFFLINE) ?: return@withContext null
                StagedPlatePhoto(entry.jobId, bytes, decodeSmallThumb(bytes))
            }
            if (staged != null) {
                stagedPhoto = staged; feedbackBanner = "Plate photo attached"; refreshQueue()
            } else {
                feedbackBanner = "Unable to load selected photo"
            }
        }
    }

    fun removeStagedPhoto(photo: StagedPlatePhoto) {
        val removeId = photo.jobId
        stagedPhoto = null
        scope.launch(Dispatchers.IO) { queue.remove(removeId); refreshQueue() }
    }

    fun removeStagedAudio(clip: RecordedAudioClip) {
        val fileToDelete = clip.file
        stagedAudio = null
        scope.launch(Dispatchers.IO) { fileToDelete.delete() }
    }

    fun startHoldToTalk(haptics: HapticFeedback, requestAudioPermission: () -> Unit) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestAudioPermission()
            return
        }
        feedbackBanner = null
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        pressGeneration++
        val myGen = pressGeneration
        holdActive = true

        scope.launch {
            val useTier1Audio = withContext(Dispatchers.IO) {
                if (!ConciergeTier1Gate.canCall(context, requiresVision = false)) return@withContext false
                val provider = try { AiKeyStore.readProvider(context.applicationContext ?: context) } catch (_: Exception) { return@withContext false }
                AiCoach.supportsAudioUpload(provider)
            }
            if (!holdActive || myGen != pressGeneration) return@launch
            if (useTier1Audio) {
                val previousFile = stagedAudio?.file
                stagedAudio = null
                if (previousFile != null) withContext(Dispatchers.IO) { previousFile.delete() }
                if (!holdActive || myGen != pressGeneration) return@launch
                val started = audioRecorder.startAsync(scope) { clip ->
                    stagedAudio = clip; feedbackBanner = "Voice clip ready (${formatElapsedClock(clip.durationMs)})"
                }
                if (!holdActive || myGen != pressGeneration) {
                    if (started) audioRecorder.cancelAsync()
                    return@launch
                }
                if (!started) {
                    if (voiceInput.isAvailable()) { offlineVoiceActive = true; voiceInput.start() }
                    else feedbackBanner = "Unable to start microphone recording"
                }
            } else {
                if (voiceInput.isAvailable()) { offlineVoiceActive = true; voiceInput.start() }
                else feedbackBanner = "On-device speech recognition is unavailable on this device"
            }
        }
    }

    fun finishHoldToTalk(cancelled: Boolean) {
        holdActive = false
        pressGeneration++
        if (offlineVoiceActive) {
            voiceInput.stop(); offlineVoiceActive = false
            if (cancelled) { queryText = ""; voiceInitiatedText = false; feedbackBanner = "Voice input cancelled" }
            return
        }
        scope.launch {
            if (cancelled) {
                if (audioRecorder.isRecording.value) { audioRecorder.cancelAsync(); feedbackBanner = "Recording cancelled" }
            } else if (audioRecorder.isRecording.value) {
                val clip = audioRecorder.stopAsync()
                if (clip != null) { stagedAudio = clip; feedbackBanner = "Voice note attached (${formatElapsedClock(clip.durationMs)})" }
                else feedbackBanner = "Hold longer to record a voice note"
            }
        }
    }

    fun dispatchComposerInput(selectedDate: LocalDate, todaySnapshot: GooseTodaySnapshot?) {
        if (isProcessing) return
        val text = queryText.trim(); val photo = stagedPhoto; val audio = stagedAudio
        if (text.isEmpty() && photo == null && audio == null) return
        isProcessing = true; feedbackBanner = null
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
                resolveComposerInputIo(context, repo, queue, dayKey, selectedDate, zone, plannedBedSec, bioSnapshot, text, inputMode, photo, audio)
            }
            isProcessing = false
            if (batch.cards.isNotEmpty()) {
                reviewStatusMessage = null; pendingBatch = batch; queryText = ""; voiceInitiatedText = false; stagedPhoto = null
                val audioToDelete = stagedAudio?.file; stagedAudio = null
                if (audioToDelete != null) withContext(Dispatchers.IO) { audioToDelete.delete() }
                refreshQueue()
            } else {
                feedbackBanner = batch.errorNotice ?: "Nothing actionable recognized — try phrasing a meal, check-in, or command"
            }
        }
    }

    fun openQueuedEntry(entry: CaptureQueueEntry, selectedDate: LocalDate) {
        if (isProcessing) return
        isProcessing = true; feedbackBanner = null
        scope.launch {
            val batch = withContext(Dispatchers.IO) {
                val nowMs = System.currentTimeMillis()
                val existingJson = entry.resolvedJson
                if (!existingJson.isNullOrBlank()) {
                    val (card, confs) = ConciergePlatePrompts.parsePlateVisionResponse(existingJson, "queue_${entry.jobId}", entry.dayKey.ifBlank { selectedDate.toString() }, nowMs, entry.jobId)
                    return@withContext ConciergePendingBatch(listOf(card), mapOf(card.cardId to confs))
                }
                val file = queue.photoFile(entry.jobId)
                val bytes = if (file.isFile) file.readBytes() else null
                if (bytes != null && ConciergeTier1Gate.canCall(context, requiresVision = true)) {
                    queue.updateStatus(entry.jobId, CaptureQueueStatus.PROCESSING)
                    try {
                        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                        val reply = AiCoach(repo).completeMinimalMultimodal(context, ConciergePlatePrompts.PLATE_VISION_SYSTEM_PROMPT, entry.note.orEmpty(), InlineImage(b64, "image/jpeg"), null)
                        val (card, confs) = ConciergePlatePrompts.parsePlateVisionResponse(reply, "queue_${entry.jobId}", entry.dayKey.ifBlank { selectedDate.toString() }, nowMs, entry.jobId)
                        if (card.state == CardResolutionState.READY) queue.updateStatus(entry.jobId, CaptureQueueStatus.READY, resolvedJson = reply)
                        else queue.updateStatus(entry.jobId, CaptureQueueStatus.FAILED, errorMessage = card.errorMessage, incrementRetry = true)
                        return@withContext ConciergePendingBatch(listOf(card), mapOf(card.cardId to confs))
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        queue.updateStatus(entry.jobId, CaptureQueueStatus.QUEUED_OFFLINE, errorMessage = e.message, incrementRetry = true)
                    }
                }
                val fallback = ConciergeIntentRouter.buildOfflinePhotoFallbackCard("queue_${entry.jobId}", entry.dayKey.ifBlank { selectedDate.toString() }, nowMs, entry.jobId, ConciergeTier1Gate.canCall(context, requiresVision = true))
                ConciergePendingBatch(listOf(fallback))
            }
            isProcessing = false; pendingBatch = batch; refreshQueue()
        }
    }

    fun confirmCard(batch: ConciergePendingBatch, confirmedCard: ConciergeActionCard, onDataMutated: () -> Unit) {
        if (committingCardId != null) return
        committingCardId = confirmedCard.cardId
        scope.launch {
            val result = executor.commit(confirmedCard)
            committingCardId = null
            when (result) {
                is ConciergeCommitResult.Committed -> {
                    onDataMutated(); refreshQueue()
                    val remaining = batch.cards.filterNot { it.cardId == confirmedCard.cardId }
                    if (remaining.isEmpty()) { pendingBatch = null; feedbackBanner = result.summary }
                    else { reviewStatusMessage = result.summary; pendingBatch = batch.copy(cards = remaining) }
                }
                is ConciergeCommitResult.Failed -> reviewStatusMessage = result.message
                is ConciergeCommitResult.ReadOnly, is ConciergeCommitResult.RejectedUnconfirmed -> {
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
            scope.launch(Dispatchers.IO) { queue.remove(removeId); refreshQueue() }
        }
        pendingBatch = remaining.takeIf { it.isNotEmpty() }?.let { batch.copy(cards = it) }
    }

    fun handleFallbackAction(mealCard: ConciergeActionCard.MealCard, action: String, selectedDate: LocalDate, onOpenFoodCapture: (FoodCaptureSubView) -> Unit) {
        pendingBatch = null
        when (action.trim().lowercase(Locale.US)) {
            "retry_when_online" -> feedbackBanner = "Photo kept in offline queue"
            "retry" -> {
                val entry = mealCard.localPhotoId?.let { id -> queuedEntries.firstOrNull { it.jobId == id } }
                if (entry != null) openQueuedEntry(entry, selectedDate) else feedbackBanner = "Ready to retry input"
            }
            "voice_describe" -> feedbackBanner = "Hold mic to describe this meal"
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

internal fun decodeSmallThumb(jpegBytes: ByteArray): Bitmap? = try {
    BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, BitmapFactory.Options().apply { inSampleSize = 4 })
} catch (_: Exception) {
    null
}

internal fun formatElapsedClock(elapsedMs: Long): String {
    val totalSec = (elapsedMs / 1_000L).coerceAtLeast(0L)
    return String.format(Locale.US, "%d:%02d", totalSec / 60L, totalSec % 60L)
}
