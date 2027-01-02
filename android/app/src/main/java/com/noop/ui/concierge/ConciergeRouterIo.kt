package com.noop.ui.concierge

import com.noop.biohack.JournalCatalogDescriptor
import com.noop.biohack.PkCoreAdapter
import com.noop.concierge.BiometricSnapshot
import com.noop.concierge.ConciergeActionCard
import com.noop.concierge.ConciergeInputMode
import com.noop.concierge.ConciergeIntentRouter
import com.noop.concierge.FoodLookupPort
import com.noop.domain.GooseLogic
import com.noop.domain.GooseSessionClocks
import com.noop.ui.today.GooseTodaySnapshot
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Pure host-injected Quick Note / Concierge candidate resolution (`DC-P3FBW-074`,
 * `DC-COREDB-2403..2405`, `DC-P3FBW-447..449`).
 *
 * Removes direct `GooseStoreGateway`, `JournalStore`, and `WhoopRepository` imports from the UI
 * namespace while preserving cancellation propagation (`ensureActive`), photo offline fallback,
 * and `buildBiometricSnapshot` for boundary tests (`w5-cross-lane-contracts.md` §1.3).
 */
internal suspend fun resolveQuickNoteCandidates(
    dayKey: String,
    date: LocalDate,
    zone: ZoneId,
    bioSnapshot: BiometricSnapshot?,
    text: String,
    inputMode: ConciergeInputMode = ConciergeInputMode.TEXT,
    photoJobId: String? = null,
    catalog: List<JournalCatalogDescriptor> = emptyList(),
    foodLookup: FoodLookupPort? = null,
    plannedBedtimeEpochSec: Long? = null,
    nowEpochMs: Long = GooseSessionClocks.current().nowMs(),
): List<ConciergeActionCard> {
    currentCoroutineContext().ensureActive()
    if (!photoJobId.isNullOrBlank()) {
        val fallback = ConciergeIntentRouter.buildOfflinePhotoFallbackCard(
            cardId = "photo_$photoJobId",
            dayKey = dayKey,
            nowEpochMs = nowEpochMs,
            localPhotoId = photoJobId,
            tier1Enabled = false,
        )
        return listOf(fallback)
    }
    val cards = ConciergeIntentRouter.routeOffline(
        rawInput = text,
        inputMode = inputMode,
        date = date,
        zone = zone,
        plannedBedtimeEpochSec = plannedBedtimeEpochSec,
        nowEpochMs = nowEpochMs,
        catalog = catalog,
        biometricSnapshot = bioSnapshot,
        foodLookup = foodLookup,
        caffeineAssessor = PkCoreAdapter::assessCaffeineAtBedtimeOrNull,
    )
    currentCoroutineContext().ensureActive()
    return cards
}

internal fun buildBiometricSnapshot(
    date: LocalDate,
    todaySnapshot: GooseTodaySnapshot?,
): BiometricSnapshot? {
    val snap = todaySnapshot ?: return null
    val day = snap.day ?: return null
    val b = snap.typedBaselines
    return BiometricSnapshot(
        dayKey = date.toString(),
        hrvMs = day.hrv,
        hrvBaseline7dMs = b.hrvRmssdMs?.value,
        restingHrBpm = day.restingHr?.toDouble(),
        restingHrBaseline7dBpm = b.restingHrBpm?.value,
        chargePct = day.charge,
        chargeBaseline7dPct = b.chargePct?.value,
        sleepMinutes = day.sleepMinutes,
        sleepBaseline7dMinutes = b.sleepActualMin?.value,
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
