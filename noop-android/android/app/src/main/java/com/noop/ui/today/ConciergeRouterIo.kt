package com.noop.ui.today

import android.content.Context
import android.util.Base64
import com.noop.ai.AiCoach
import com.noop.ai.InlineAudio
import com.noop.ai.InlineImage
import com.noop.concierge.BiometricSnapshot
import com.noop.concierge.CaptureQueueStatus
import com.noop.concierge.CardResolutionState
import com.noop.concierge.ConciergeCaptureQueue
import com.noop.concierge.ConciergeInputMode
import com.noop.concierge.ConciergeIntentRouter
import com.noop.concierge.ConciergeTier1Gate
import com.noop.concierge.FoodLookupCandidate
import com.noop.concierge.FoodLookupPort
import com.noop.concierge.RecordedAudioClip
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.data.WhoopRepository
import com.noop.ui.nutrition.ConciergePlatePrompts
import com.noop.ui.GooseLogic
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CancellationException

internal suspend fun resolveComposerInputIo(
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

    if (photo != null) {
        val visionAllowed = ConciergeTier1Gate.canCall(context, requiresVision = true)
        if (!visionAllowed) {
            val fallback = ConciergeIntentRouter.buildOfflinePhotoFallbackCard("photo_${photo.jobId}", dayKey, nowMs, photo.jobId, tier1Enabled = false)
            return ConciergePendingBatch(listOf(fallback))
        }
        queue.updateStatus(photo.jobId, CaptureQueueStatus.PROCESSING)
        return try {
            val inlineImage = InlineImage(Base64.encodeToString(photo.jpegBytes, Base64.NO_WRAP), "image/jpeg")
            val inlineAudio = audio?.takeIf { it.file.isFile && it.file.length() > 0L }?.let {
                InlineAudio(Base64.encodeToString(it.file.readBytes(), Base64.NO_WRAP), it.mimeType)
            }
            val reply = AiCoach(repo).completeMinimalMultimodal(context, ConciergePlatePrompts.PLATE_VISION_SYSTEM_PROMPT, text, inlineImage, inlineAudio)
            val (card, confs) = ConciergePlatePrompts.parsePlateVisionResponse(reply, "photo_${photo.jobId}", dayKey, nowMs, photo.jobId)
            if (card.state == CardResolutionState.READY) queue.updateStatus(photo.jobId, CaptureQueueStatus.READY, resolvedJson = reply)
            else queue.updateStatus(photo.jobId, CaptureQueueStatus.FAILED, errorMessage = card.errorMessage, incrementRetry = true)
            ConciergePendingBatch(listOf(card), mapOf(card.cardId to confs))
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            queue.updateStatus(photo.jobId, CaptureQueueStatus.QUEUED_OFFLINE, errorMessage = e.message, incrementRetry = true)
            val fallback = ConciergeIntentRouter.buildOfflinePhotoFallbackCard("photo_${photo.jobId}", dayKey, nowMs, photo.jobId, tier1Enabled = true)
            ConciergePendingBatch(listOf(fallback))
        }
    }

    if (audio != null && audio.file.isFile && audio.file.length() > 0L && ConciergeTier1Gate.canCall(context, requiresVision = false)) {
        try {
            val inlineAudio = InlineAudio(Base64.encodeToString(audio.file.readBytes(), Base64.NO_WRAP), audio.mimeType)
            val reply = AiCoach(repo).completeMinimalMultimodal(context, ConciergePlatePrompts.MULTI_DOMAIN_SYSTEM_PROMPT, text, null, inlineAudio)
            val cards = ConciergeIntentRouter.parseTier1MultiDomainJson(
                rawJson = reply, rawInput = text.ifBlank { "Voice note" }, inputMode = ConciergeInputMode.VOICE,
                date = date, zone = zone, plannedBedtimeEpochSec = plannedBedSec, nowEpochMs = nowMs,
                biometricSnapshot = bioSnapshot, foodLookup = foodLookup,
            )
            if (cards.isNotEmpty()) return ConciergePendingBatch(cards)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (text.isBlank()) {
                return ConciergePendingBatch(
                    cards = emptyList(),
                    errorNotice = e.message?.takeIf { it.isNotBlank() } ?: "Voice analysis unavailable — use on-device dictation or type your note.",
                )
            }
        }
    }

    val offlineCards = ConciergeIntentRouter.routeOffline(
        rawInput = text, inputMode = inputMode, date = date, zone = zone,
        plannedBedtimeEpochSec = plannedBedSec, nowEpochMs = nowMs,
        biometricSnapshot = bioSnapshot, foodLookup = foodLookup,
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
