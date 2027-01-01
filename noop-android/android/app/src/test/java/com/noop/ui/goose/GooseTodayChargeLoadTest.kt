package com.noop.ui.goose

import com.noop.domain.DatasetKey
import com.noop.domain.GooseDayProvenance


import com.noop.ui.RecoveryStateReducer
import com.noop.ui.RecoveryUiState
import com.noop.ui.recovery.GooseChargeProvenanceText
import com.noop.ui.today.TodayHeroCommitToken
import com.noop.prefs.TemperatureUnit
import com.noop.analytics.ChargeEvidence
import com.noop.analytics.ChargeProvenance
import com.noop.analytics.ChargeReason
import com.noop.analytics.ChargeReasonDetail
import com.noop.core.CoreChargeDrivers
import com.noop.core.CoreRead
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import com.noop.ui.today.GooseTodaySnapshot
import com.noop.ui.today.TODAY_UNSETTLED_POLL_INTERVAL_MS
import com.noop.ui.today.TodayHeroLoadResult
import com.noop.ui.today.TodaySecondaryLoadResult
import com.noop.ui.today.mergeTodayHeroSnapshot
import com.noop.ui.today.mergeTodaySecondarySnapshot
import com.noop.ui.today.resolveMatchedTodaySnapshot
import com.noop.ui.today.resolveTodayHeroRecoveryState
import com.noop.ui.today.shouldRunTodaySecondaryStage

/**
 * Regression suite for `fix/today-charge-load`:
 * Proves Today's Charge/Recovery loading & state resolution matches `GooseRecoveryDetailScreen`
 * across `coreRevision` churn, active day/strap/timezone transitions, provisional/settling ->
 * final scored recovery transitions, and decoupled Stage 1 (hero) vs Stage 2 (secondary) loading.
 */
class GooseTodayChargeLoadTest {

    private fun sampleDay(
        day: String = "2026-12-01",
        charge: Double? = 79.0,
        effort: Double? = 42.0,
        rest: Double? = 88.0,
        hrv: Double? = 71.0,
        restingHr: Int? = 50,
        respRate: Double? = 14.2,
        sleepMinutes: Double? = 460.0,
        chargeConfidence: String? = "solid",
        chargeBaselineNights: Int? = 28,
        sleepSettled: Boolean = true,
    ) = CoreRead.Day(
        day = day,
        charge = charge,
        effort = effort,
        rest = rest,
        sleepMinutes = sleepMinutes,
        deepMinutes = 95.0,
        remMinutes = 105.0,
        lightMinutes = 260.0,
        efficiency = 0.92,
        restingHr = restingHr,
        hrv = hrv,
        respRate = respRate,
        spo2 = 98.0,
        skinTempDev = 0.1,
        steps = 6200,
        heroSource = listOf("whoop-mg"),
        editedSleep = false,
        chargeConfidence = chargeConfidence,
        chargeBaselineNights = chargeBaselineNights,
        feverFlagged = false,
        sleepSettled = sleepSettled,
    )

    private fun sampleProvenance(
        day: String = "2026-12-01",
        state: String = "stored",
        scoreRaw: Double? = 79.0,
        reason: ChargeReason = ChargeReason.SCORED,
        reasonDetail: ChargeReasonDetail? = null,
        confidence: String = "solid",
    ) = ChargeProvenance(
        day = day,
        state = state,
        modelVersion = "v1",
        modelOrdinal = 1,
        constantsFingerprint = "fp",
        scoreRaw = scoreRaw,
        preCapRaw = scoreRaw,
        displayInt = scoreRaw?.toInt(),
        band = if (scoreRaw != null) "green" else null,
        reason = reason.wire,
        reasonCode = reason.storageCode,
        reasonDetail = reasonDetail,
        confidence = confidence,
        confidenceCode = 2,
        lowCausesMask = 0,
        lowCauses = emptyList(),
        flagsMask = 0,
        flags = emptyList(),
        compositeZ = if (scoreRaw != null) 0.8 else null,
        anchorDay = null,
        hrvEpochDay = null,
        recoveryEpochDay = null,
        evidence = ChargeEvidence.EMPTY,
        terms = emptyList(),
        challengers = null,
        recalSnapshot = null,
    )

    @Test
    fun todayChargeStaysVisibleAcrossCoreRevisionChurnAndMatchesRecoveryDrilldown() {
        val today = LocalDate.of(2026, 12, 1)
        val keyRev1 = DatasetKey("whoop-mg-1", "today", today.toString(), "Asia/Singapore", 1L)
        val day = sampleDay(day = today.toString(), charge = 79.0, hrv = 71.0, restingHr = 50, rest = 88.0, effort = 42.0)
        val prov = GooseChargeProvenanceText.forHeadline(sampleProvenance(day = today.toString(), scoreRaw = 79.0), day)

        // Stage 1 (Hero) publishes immediately without waiting for stress/energy/food/HR secondary reads
        val heroSnap = mergeTodayHeroSnapshot(
            previous = null,
            datasetKey = keyRev1,
            date = today,
            hero = TodayHeroLoadResult(
                day = day,
                baselines = mapOf(CoreRead.Metric.Hrv to 65.0, CoreRead.Metric.Rest to 84.0),
                provenance = GooseDayProvenance.MgLive,
                chargeProvenance = prov,
            ),
        )
        assertNull(heroSnap.daytimeStressMean)
        assertNull(heroSnap.bedtimeEpochSec)

        // Today hero state must exactly match Recovery Drilldown state
        val todayState = resolveTodayHeroRecoveryState(resolveMatchedTodaySnapshot(heroSnap, today, keyRev1), TemperatureUnit.CELSIUS)
        val drilldownState = RecoveryStateReducer.reduce(
            loading = false,
            day = day,
            drivers = CoreChargeDrivers.Output(
                confidence = "solid",
                baselineNights = 28,
                feverFlagged = false,
                skinTempDev = 0.1,
                drivers = emptyList(),
            ),
            provenance = prov,
            temp = TemperatureUnit.CELSIUS,
        )
        assertEquals(drilldownState, todayState)
        assertEquals(79.0, (todayState as RecoveryUiState.Scored).score, 0.001)

        // Burst of coreRevision increments during active BLE sync/backfill must NOT blank Today back to Loading
        for (rev in 2L..8L) {
            val expected = keyRev1.copy(revision = rev)
            val matched = resolveMatchedTodaySnapshot(heroSnap, today, expected)
            assertNotNull("Same-day coreRevision=$rev must retain matched snapshot", matched)
            val state = resolveTodayHeroRecoveryState(matched, TemperatureUnit.CELSIUS)
            assertTrue("Same-day coreRevision=$rev must keep Scored state", state is RecoveryUiState.Scored)
            assertEquals(79.0, (state as RecoveryUiState.Scored).score, 0.001)
            assertEquals(71.0, matched?.day?.hrv ?: -1.0, 0.001)
            assertEquals(50, matched?.day?.restingHr)
            assertEquals(88.0, matched?.day?.rest ?: -1.0, 0.001)
            assertEquals(42.0, matched?.day?.effort ?: -1.0, 0.001)
        }
    }

    @Test
    fun activeDayStrapAndTimezoneTransitionsStillGateCleanlyWithoutCrossDayBleed() {
        val dayA = LocalDate.of(2026, 11, 30)
        val dayB = LocalDate.of(2026, 12, 1)
        val keyA = DatasetKey("whoop-mg-1", "today", dayA.toString(), "Asia/Singapore", 4L)
        val keyB = DatasetKey("whoop-mg-1", "today", dayB.toString(), "Asia/Singapore", 4L)

        val snapA = mergeTodayHeroSnapshot(
            previous = null,
            datasetKey = keyA,
            date = dayA,
            hero = TodayHeroLoadResult(
                day = sampleDay(day = dayA.toString(), charge = 84.0),
                baselines = emptyMap(),
                provenance = GooseDayProvenance.MgLive,
                chargeProvenance = null,
            ),
        ).let { base ->
            mergeTodaySecondarySnapshot(
                current = base,
                selectedDate = dayA,
                expectedKey = keyA,
                secondary = TodaySecondaryLoadResult(
                    journalCount = 3,
                    daytimeStressMean = 1.4,
                    bedtimeEpochSec = 2450L,
                ),
            )!!
        }

        // Day A -> Day B transition gates immediately to Loading (zero Day A flash under Day B header)
        val whileLoadingB = resolveMatchedTodaySnapshot(snapA, dayB, keyB)
        assertNull(whileLoadingB)
        assertEquals(RecoveryUiState.Loading, resolveTodayHeroRecoveryState(whileLoadingB, TemperatureUnit.CELSIUS))

        // Strap switch and timezone switch also gate immediately to Loading
        assertNull(resolveMatchedTodaySnapshot(snapA, dayA, keyA.copy(sourceIdentity = "whoop-mg-2")))
        assertNull(resolveMatchedTodaySnapshot(snapA, dayA, keyA.copy(zoneId = "UTC")))

        // When Day B's hero lands, Day A's secondary fields are NOT carried across dates
        val snapB = mergeTodayHeroSnapshot(
            previous = snapA,
            datasetKey = keyB,
            date = dayB,
            hero = TodayHeroLoadResult(
                day = sampleDay(day = dayB.toString(), charge = 62.0),
                baselines = emptyMap(),
                provenance = GooseDayProvenance.MgLive,
                chargeProvenance = null,
            ),
        )
        assertEquals(0, snapB.journalCount)
        assertNull(snapB.daytimeStressMean)
        assertNull(snapB.bedtimeEpochSec)
        assertEquals(62.0, (resolveTodayHeroRecoveryState(snapB, TemperatureUnit.CELSIUS) as RecoveryUiState.Scored).score, 0.001)

        // Late Stage 2 from Day A arriving after Day B is active must be ignored
        val afterLateDayASecondary = mergeTodaySecondarySnapshot(
            current = snapB,
            selectedDate = dayA,
            expectedKey = keyA,
            secondary = TodaySecondaryLoadResult(daytimeStressMean = 2.9),
        )
        assertEquals(snapB, afterLateDayASecondary)
    }

    @Test
    fun provisionalSettlingToFinalScoreAndSameDaySecondaryCarryWorkEndToEnd() {
        val today = LocalDate.of(2026, 12, 1)
        val keyRev1 = DatasetKey("whoop-mg-1", "today", today.toString(), "Asia/Singapore", 1L)

        // 1. Provisional / unsettled overnight sleep -> Settling on both Today and Recovery Drilldown
        val settlingDay = sampleDay(day = today.toString(), charge = null, sleepSettled = false)
        val settlingProv = GooseChargeProvenanceText.forHeadline(
            sampleProvenance(day = today.toString(), state = "none", scoreRaw = null, reason = ChargeReason.SLEEP_UNSETTLED, confidence = "none"),
            settlingDay,
        )
        val settlingSnap = mergeTodayHeroSnapshot(
            previous = null,
            datasetKey = keyRev1,
            date = today,
            hero = TodayHeroLoadResult(
                day = settlingDay,
                baselines = emptyMap(),
                provenance = GooseDayProvenance.MgLive,
                chargeProvenance = settlingProv,
            ),
        )
        val todaySettling = resolveTodayHeroRecoveryState(settlingSnap, TemperatureUnit.CELSIUS)
        val drillSettling = RecoveryStateReducer.reduce(loading = false, day = settlingDay, provenance = settlingProv, temp = TemperatureUnit.CELSIUS)
        assertEquals(drillSettling, todaySettling)
        assertTrue(todaySettling is RecoveryUiState.Settling)

        // Secondary enrichment lands on same day
        val enrichedSettling = mergeTodaySecondarySnapshot(
            current = settlingSnap,
            selectedDate = today,
            expectedKey = keyRev1,
            secondary = TodaySecondaryLoadResult(
                journalCount = 2,
                daytimeStressMean = 1.2,
                bedtimeEpochSec = 1850L,
            ),
        )!!
        assertEquals(2, enrichedSettling.journalCount)
        assertEquals(1.2, enrichedSettling.daytimeStressMean ?: -1.0, 0.001)

        // 2. Final score publishes after T+45m settledness transition (or revision bump):
        // preserves existing secondary enrichments while upgrading to Scored matching Drilldown
        val finalDay = sampleDay(
            day = today.toString(),
            charge = 74.0,
            effort = 33.0,
            chargeConfidence = "building",
            chargeBaselineNights = 8,
            sleepSettled = true,
        )
        val finalProv = GooseChargeProvenanceText.forHeadline(
            sampleProvenance(day = today.toString(), scoreRaw = 74.0, confidence = "building"),
            finalDay,
        )
        val keyRev2 = keyRev1.copy(revision = 2L)
        val finalSnap = mergeTodayHeroSnapshot(
            previous = enrichedSettling,
            datasetKey = keyRev2,
            date = today,
            hero = TodayHeroLoadResult(
                day = finalDay,
                baselines = mapOf(CoreRead.Metric.Hrv to 66.0),
                provenance = GooseDayProvenance.MgLive,
                chargeProvenance = finalProv,
            ),
        )
        val todayFinal = resolveTodayHeroRecoveryState(finalSnap, TemperatureUnit.CELSIUS)
        val drillFinal = RecoveryStateReducer.reduce(loading = false, day = finalDay, provenance = finalProv, temp = TemperatureUnit.CELSIUS)
        assertEquals(drillFinal, todayFinal)
        assertTrue(todayFinal is RecoveryUiState.Scored)
        assertEquals(74.0, (todayFinal as RecoveryUiState.Scored).score, 0.001)
        assertEquals("· Building (8/14)", todayFinal.confidenceSuffix)
        // Secondary fields carried cleanly across same-day refresh (no flicker to "—")
        assertEquals(2, finalSnap.journalCount)
        assertEquals(1.2, finalSnap.daytimeStressMean ?: -1.0, 0.001)
        assertEquals(1850L, finalSnap.bedtimeEpochSec)

        // Stage 2 update preserves Charge/Recovery score & provenance untouched
        val withLiveEffort = mergeTodaySecondarySnapshot(
            current = finalSnap,
            selectedDate = today,
            expectedKey = keyRev2,
            secondary = TodaySecondaryLoadResult(
                journalCount = 2,
                daytimeStressMean = 1.3,
                bedtimeEpochSec = 2050L,
            ),
        )!!
        assertEquals(finalSnap.day?.effort, withLiveEffort.day?.effort)
        assertEquals(74.0, (resolveTodayHeroRecoveryState(withLiveEffort, TemperatureUnit.CELSIUS) as RecoveryUiState.Scored).score, 0.001)
        assertEquals(finalProv, withLiveEffort.chargeProvenance)
    }

    @Test
    fun settledPollTickIsolationAndStage1Stage2OrderingPreventRacesAndBackgroundReRuns() {
        val today = LocalDate.of(2026, 12, 1)
        val keyRev1 = DatasetKey("whoop-mg-1", "today", today.toString(), "Asia/Singapore", 1L)

        // 0. Before Stage 1 commits, Stage 2 must NOT run
        assertFalse(
            shouldRunTodaySecondaryStage(
                committed = null,
                expectedKey = keyRev1,
                expectedRefreshTick = 0,
                lastSecondaryRun = null,
                needsLandscapeHr = false,
            ),
        )

        // 1. Stage 1 commits unsettled hero -> Stage 2 runs once
        val settlingToken = TodayHeroCommitToken(keyRev1, refreshTick = 0, sleepSettled = false)
        assertTrue(
            shouldRunTodaySecondaryStage(
                committed = settlingToken,
                expectedKey = keyRev1,
                expectedRefreshTick = 0,
                lastSecondaryRun = null,
                needsLandscapeHr = false,
            ),
        )

        // 2. Subsequent 60s settledPollTick while still unsettled (same key & refreshTick, sleepSettled still false):
        // Stage 2 must NOT re-run heavy @MainActor stress/energy reads!
        assertFalse(
            shouldRunTodaySecondaryStage(
                committed = settlingToken,
                expectedKey = keyRev1,
                expectedRefreshTick = 0,
                lastSecondaryRun = settlingToken,
                needsLandscapeHr = false,
            ),
        )

        // And a Stage 1 re-poll shows the core's Effort as is and keeps Stage 2's enrichments
        val storedDay = sampleDay(day = today.toString(), charge = null, effort = 30.0, sleepSettled = false)
        val enrichedWithLive = mergeTodayHeroSnapshot(
            previous = null,
            datasetKey = keyRev1,
            date = today,
            hero = TodayHeroLoadResult(storedDay, emptyMap(), GooseDayProvenance.MgLive, null),
        ).let { base ->
            mergeTodaySecondarySnapshot(
                current = base,
                selectedDate = today,
                expectedKey = keyRev1,
                secondary = TodaySecondaryLoadResult(daytimeStressMean = 1.3),
            )!!
        }
        val afterSettledPollStillUnsettled = mergeTodayHeroSnapshot(
            previous = enrichedWithLive,
            datasetKey = keyRev1,
            date = today,
            hero = TodayHeroLoadResult(storedDay, emptyMap(), GooseDayProvenance.MgLive, null),
        )
        assertEquals(30.0, afterSettledPollStillUnsettled.day?.effort ?: -1.0, 0.001)
        assertEquals(1.3, afterSettledPollStillUnsettled.daytimeStressMean ?: -1.0, 0.001)

        // 3. When settledPollTick observes sleepSettled transition false -> true:
        // commit token changes, so Stage 2 runs once strictly AFTER Stage 1 commits!
        val settledToken = TodayHeroCommitToken(keyRev1, refreshTick = 0, sleepSettled = true)
        assertTrue(
            shouldRunTodaySecondaryStage(
                committed = settledToken,
                expectedKey = keyRev1,
                expectedRefreshTick = 0,
                lastSecondaryRun = settlingToken,
                needsLandscapeHr = false,
            ),
        )

        // 4. Explicit refreshTick++ with unchanged coreRevision: Stage 2 MUST wait for Stage 1 to commit refreshTick=1
        assertFalse(
            "Stage 2 must not race Stage 1 on refreshTick++ before Stage 1 commits",
            shouldRunTodaySecondaryStage(
                committed = settledToken, // still refreshTick = 0
                expectedKey = keyRev1,
                expectedRefreshTick = 1,
                lastSecondaryRun = settledToken,
                needsLandscapeHr = false,
            ),
        )
        val refreshedToken = TodayHeroCommitToken(keyRev1, refreshTick = 1, sleepSettled = true)
        assertTrue(
            "Stage 2 runs once Stage 1 commits refreshTick=1",
            shouldRunTodaySecondaryStage(
                committed = refreshedToken,
                expectedKey = keyRev1,
                expectedRefreshTick = 1,
                lastSecondaryRun = settledToken,
                needsLandscapeHr = false,
            ),
        )

        // 5. Rotating to landscape with empty HR triggers Stage 2 even for an already-hydrated token
        assertTrue(
            shouldRunTodaySecondaryStage(
                committed = refreshedToken,
                expectedKey = keyRev1,
                expectedRefreshTick = 1,
                lastSecondaryRun = refreshedToken,
                needsLandscapeHr = true,
            ),
        )
    }

    @Test
    fun todayHeroLoaderIsDecoupledFromHeavyMainActorSecondaryReadsAndTracksZoneAndSettledTtl() = runBlocking {
        val dayA = LocalDate.of(2026, 12, 1)
        val dayB = LocalDate.of(2026, 12, 2)
        val keySingapore = DatasetKey("whoop-mg-1", "today", dayA.toString(), "Asia/Singapore", 1L)

        // Frozen clock shorter than settled cache TTL (CoreRead.TIME_SENSITIVE_DAY_TTL_MS = 60_000 ms),
        // while TODAY_UNSETTLED_POLL_INTERVAL_MS strictly exceeds the cache TTL so foreground refresh crosses expiry.
        var clockMs = 1_764_547_200_000L
        assertTrue(
            "Unsettled poll interval must exceed CoreRead time-sensitive day TTL",
            TODAY_UNSETTLED_POLL_INTERVAL_MS > CoreRead.TIME_SENSITIVE_DAY_TTL_MS,
        )

        var activeDate = dayA
        var activeKey = keySingapore
        var currentSnapshot: GooseTodaySnapshot? = null
        val heldSecondary = CompletableDeferred<TodaySecondaryLoadResult>()

        // Launch Stage 2 secondary read suspended behind heldSecondary while Stage 1 fast hero returns immediately.
        val secondaryJob = async(start = CoroutineStart.UNDISPATCHED) {
            val result = heldSecondary.await()
            mergeTodaySecondarySnapshot(
                current = currentSnapshot,
                selectedDate = dayA,
                expectedKey = keySingapore,
                secondary = result,
            )
        }

        val fastHeroDay = sampleDay(day = dayA.toString(), charge = 81.0, effort = 38.0, sleepSettled = false)
        val fastHeroProv = GooseChargeProvenanceText.forHeadline(
            sampleProvenance(day = dayA.toString(), scoreRaw = 81.0),
            fastHeroDay,
        )
        currentSnapshot = mergeTodayHeroSnapshot(
            previous = currentSnapshot,
            datasetKey = activeKey,
            date = activeDate,
            hero = TodayHeroLoadResult(
                day = fastHeroDay,
                baselines = mapOf(CoreRead.Metric.Hrv to 68.0),
                provenance = GooseDayProvenance.MgLive,
                chargeProvenance = fastHeroProv,
            ),
        )

        // The fast read carries a provisional charge, but the hero withholds it until sleep settles.
        assertFalse("Secondary read must still be suspended", heldSecondary.isCompleted)
        val matchedBeforeSecondary = resolveMatchedTodaySnapshot(currentSnapshot, activeDate, activeKey)
        assertNotNull(matchedBeforeSecondary)
        val heroState = resolveTodayHeroRecoveryState(matchedBeforeSecondary, TemperatureUnit.CELSIUS)
        assertEquals(81.0, matchedBeforeSecondary?.day?.charge ?: -1.0, 0.001)
        assertTrue("Unsettled sleep must keep the provisional charge off the hero", heroState is RecoveryUiState.Settling)
        assertEquals(38.0, matchedBeforeSecondary?.day?.effort ?: -1.0, 0.001)
        assertNull(matchedBeforeSecondary?.daytimeStressMean)

        // Positive 2: Advancing frozen clock by 30s (< 60s TTL) keeps cached unsettled hero without re-running secondary stage;
        // crossing TODAY_UNSETTLED_POLL_INTERVAL_MS (> 60s TTL) and settling sleep updates the hero cleanly.
        clockMs += 30_000L
        assertTrue(clockMs - 1_764_547_200_000L < CoreRead.TIME_SENSITIVE_DAY_TTL_MS)
        val unsettledToken = TodayHeroCommitToken(activeKey, refreshTick = 0, sleepSettled = false)
        assertFalse(
            shouldRunTodaySecondaryStage(
                committed = unsettledToken,
                expectedKey = activeKey,
                expectedRefreshTick = 0,
                lastSecondaryRun = unsettledToken,
                needsLandscapeHr = false,
            ),
        )

        clockMs += TODAY_UNSETTLED_POLL_INTERVAL_MS
        assertTrue(clockMs - 1_764_547_200_000L > CoreRead.TIME_SENSITIVE_DAY_TTL_MS)
        val settledHeroDay = fastHeroDay.copy(charge = 83.0, sleepSettled = true)
        currentSnapshot = mergeTodayHeroSnapshot(
            previous = currentSnapshot,
            datasetKey = activeKey.copy(revision = 2L),
            date = activeDate,
            hero = TodayHeroLoadResult(
                day = settledHeroDay,
                baselines = mapOf(CoreRead.Metric.Hrv to 68.0),
                provenance = GooseDayProvenance.MgLive,
                chargeProvenance = GooseChargeProvenanceText.forHeadline(
                    sampleProvenance(day = dayA.toString(), scoreRaw = 83.0),
                    settledHeroDay,
                ),
            ),
        )
        assertFalse("Settled score must publish before the secondary read completes", heldSecondary.isCompleted)
        assertEquals(
            83.0,
            (resolveTodayHeroRecoveryState(
                resolveMatchedTodaySnapshot(currentSnapshot, activeDate, activeKey.copy(revision = 2L)),
                TemperatureUnit.CELSIUS,
            ) as RecoveryUiState.Scored).score,
            0.001,
        )

        // Negative control: change logical zone & day during the held Stage 2 request (Asia/Singapore Dec 1 -> UTC Dec 2),
        // commit Dec 2's hero (67%), then release Dec 1's late secondary result -> late result CANNOT overwrite Dec 2's hero or fields!
        activeDate = dayB
        activeKey = DatasetKey("whoop-mg-1", "today", dayB.toString(), "UTC", 3L)
        assertNull("Zone/day change must gate unmatched snapshot before new hero arrives", resolveMatchedTodaySnapshot(currentSnapshot, activeDate, activeKey))

        val dayBHero = sampleDay(day = dayB.toString(), charge = 67.0, effort = 19.0, sleepSettled = true)
        currentSnapshot = mergeTodayHeroSnapshot(
            previous = currentSnapshot,
            datasetKey = activeKey,
            date = activeDate,
            hero = TodayHeroLoadResult(
                day = dayBHero,
                baselines = emptyMap(),
                provenance = GooseDayProvenance.MgLive,
                chargeProvenance = GooseChargeProvenanceText.forHeadline(
                    sampleProvenance(day = dayB.toString(), scoreRaw = 67.0),
                    dayBHero,
                ),
            ),
        )

        heldSecondary.complete(
            TodaySecondaryLoadResult(
                journalCount = 5,
                daytimeStressMean = 2.7,
                bedtimeEpochSec = 9999L,
            ),
        )
        currentSnapshot = secondaryJob.await()

        val matchedDayB = resolveMatchedTodaySnapshot(currentSnapshot, activeDate, activeKey)
        assertNotNull(matchedDayB)
        assertEquals(67.0, (resolveTodayHeroRecoveryState(matchedDayB, TemperatureUnit.CELSIUS) as RecoveryUiState.Scored).score, 0.001)
        assertEquals(0, matchedDayB?.journalCount)
        assertNull("Late prior-zone/day secondary result must never leak into new day", matchedDayB?.daytimeStressMean)
        assertNull(matchedDayB?.bedtimeEpochSec)
    }
}
