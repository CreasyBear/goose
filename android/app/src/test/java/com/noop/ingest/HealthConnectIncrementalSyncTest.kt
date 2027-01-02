package com.noop.ingest

import android.app.Application
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HydrationRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Length
import androidx.health.connect.client.units.Volume
import com.noop.data.WorkoutRow
import com.noop.prefs.NoopPrefs
import com.noop.ui.nextHcWritebackRevision
import com.noop.ui.shouldRunMaintenanceHcWriteback
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class HealthConnectIncrementalSyncTest {

    private val zone = ZoneOffset.UTC
    private val now = Instant.parse("2026-11-30T12:00:00Z")

    private fun stepsRecord(
        start: Instant,
        end: Instant,
        count: Long,
        pkg: String = "com.sec.android.app.shealth",
    ): StepsRecord = StepsRecord(
        startTime = start,
        startZoneOffset = ZoneOffset.UTC,
        endTime = end,
        endZoneOffset = ZoneOffset.UTC,
        count = count,
        metadata = Metadata(dataOrigin = DataOrigin(pkg)),
    )

    @Test
    fun changesTokenPersistsAndClearsOnSelectionOrPermissionChange() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.clearHcChangesToken(ctx)
        assertNull(NoopPrefs.hcChangesToken(ctx))
        assertNull(NoopPrefs.hcChangesTokenScope(ctx))

        NoopPrefs.setHcChangesToken(ctx, "tok-1")
        NoopPrefs.setHcChangesTokenScope(ctx, "scope-a")
        assertEquals("tok-1", NoopPrefs.hcChangesToken(ctx))
        assertEquals("scope-a", NoopPrefs.hcChangesTokenScope(ctx))

        HealthConnectImporter.setSelectedTypes(ctx, setOf(HealthConnectImporter.ImportType.STEPS))
        assertNull("setSelectedTypes must invalidate stale hcChangesToken", NoopPrefs.hcChangesToken(ctx))

        NoopPrefs.setHcChangesToken(ctx, "tok-2")
        HealthConnectImporter.markPermissionsAsked(ctx, setOf(HealthConnectImporter.ImportType.STEPS))
        assertNull("markPermissionsAsked must invalidate stale hcChangesToken", NoopPrefs.hcChangesToken(ctx))
    }

    @Test
    fun manualAndInitialSyncUseFullTenYearWindowAndAcquireToken() = runBlocking {
        var tokenRequests = 0
        val manual = HealthConnectImporter.resolveSyncPlan(
            incremental = false,
            storedToken = "old-token",
            storedScope = "scope-a",
            currentScope = "scope-a",
            lastSyncMs = now.minusSeconds(3600).toEpochMilli(),
            now = now,
            zone = zone,
            selfPackage = "com.noop",
            fetchChanges = { error("manual full import must not call getChanges") },
            requestFreshToken = { tokenRequests++; "fresh-manual" },
        ) as HealthConnectImporter.SyncWindowDecision.ReadWindows

        assertTrue(manual.fullScan)
        assertNull(manual.filterToDays)
        assertEquals("fresh-manual", manual.nextTokenToSave)
        assertEquals(1, manual.windows.size)
        assertEquals(Instant.parse("2016-11-30T00:00:00Z"), manual.windows.single().first)
        assertEquals(1, tokenRequests)

        val initial = HealthConnectImporter.resolveSyncPlan(
            incremental = true,
            storedToken = null,
            storedScope = null,
            currentScope = "scope-a",
            lastSyncMs = 0L,
            now = now,
            zone = zone,
            selfPackage = "com.noop",
            fetchChanges = { error("initial sync with no prior sync must not call getChanges") },
            requestFreshToken = { tokenRequests++; "fresh-initial" },
        ) as HealthConnectImporter.SyncWindowDecision.ReadWindows

        assertTrue(initial.fullScan)
        assertEquals("fresh-initial", initial.nextTokenToSave)
        assertEquals(Instant.parse("2016-11-30T00:00:00Z"), initial.windows.single().first)
        assertEquals(2, tokenRequests)
    }

    @Test
    fun incrementalSyncWithNoChangesShortCircuitsWithoutReadingRecords() = runBlocking {
        val fetchedTokens = mutableListOf<String>()
        val decision = HealthConnectImporter.resolveSyncPlan(
            incremental = true,
            storedToken = "tok-0",
            storedScope = "scope-a",
            currentScope = "scope-a",
            lastSyncMs = now.minusSeconds(3600).toEpochMilli(),
            now = now,
            zone = zone,
            selfPackage = "com.noop",
            fetchChanges = { tok ->
                fetchedTokens += tok
                if (tok == "tok-0") {
                    HealthConnectImporter.ChangesPage(
                        upsertedRecords = listOf(
                            // Self-written record must be ignored so NOOP writeback never triggers re-import.
                            stepsRecord(
                                now.minusSeconds(600),
                                now.minusSeconds(300),
                                100,
                                pkg = "com.noop",
                            ),
                        ),
                        deletionCount = 0,
                        nextChangesToken = "tok-1",
                        hasMore = true,
                        changesTokenExpired = false,
                    )
                } else {
                    HealthConnectImporter.ChangesPage(
                        upsertedRecords = emptyList(),
                        deletionCount = 0,
                        nextChangesToken = "tok-2",
                        hasMore = false,
                        changesTokenExpired = false,
                    )
                }
            },
            requestFreshToken = { error("valid token must not request fresh token") },
        )

        assertEquals(listOf("tok-0", "tok-1"), fetchedTokens)
        assertEquals(HealthConnectImporter.SyncWindowDecision.NoChanges("tok-2"), decision)
    }

    @Test
    fun incrementalSyncWithUpsertsBuildsNarrowDayWindowsInsteadOfTenYearScan() = runBlocking {
        val recToday = stepsRecord(
            Instant.parse("2026-11-30T08:00:00Z"),
            Instant.parse("2026-11-30T08:30:00Z"),
            1200,
        )
        val decision = HealthConnectImporter.resolveSyncPlan(
            incremental = true,
            storedToken = "tok-10",
            storedScope = "scope-a",
            currentScope = "scope-a",
            lastSyncMs = now.minusSeconds(7200).toEpochMilli(),
            now = now,
            zone = zone,
            selfPackage = "com.noop",
            fetchChanges = {
                HealthConnectImporter.ChangesPage(
                    upsertedRecords = listOf(recToday),
                    deletionCount = 0,
                    nextChangesToken = "tok-11",
                    hasMore = false,
                    changesTokenExpired = false,
                )
            },
            requestFreshToken = { error("valid token must not request fresh token") },
        ) as HealthConnectImporter.SyncWindowDecision.ReadWindows

        assertFalse(decision.fullScan)
        assertFalse("non-hydration change should skip 30-day hydration read", decision.readHydration)
        assertEquals("tok-11", decision.nextTokenToSave)
        assertEquals(setOf("2026-11-30"), decision.filterToDays)
        assertEquals(1, decision.windows.size)
        val (lo, hi) = decision.windows.single()
        assertEquals(Instant.parse("2026-11-29T00:00:00Z"), lo)
        assertEquals(now, hi)
        assertTrue(Duration.between(lo, hi).toDays() <= 2L)

        // When a HydrationRecord upsert arrives, readHydration must be true.
        val hydration = HydrationRecord(
            startTime = Instant.parse("2026-11-30T09:00:00Z"),
            startZoneOffset = ZoneOffset.UTC,
            endTime = Instant.parse("2026-11-30T09:05:00Z"),
            endZoneOffset = ZoneOffset.UTC,
            volume = Volume.milliliters(350.0),
            metadata = Metadata(dataOrigin = DataOrigin("com.other.water")),
        )
        val hydrationDecision = HealthConnectImporter.resolveSyncPlan(
            incremental = true,
            storedToken = "tok-11",
            storedScope = "scope-a",
            currentScope = "scope-a",
            lastSyncMs = now.minusSeconds(3600).toEpochMilli(),
            now = now,
            zone = zone,
            selfPackage = "com.noop",
            fetchChanges = {
                HealthConnectImporter.ChangesPage(
                    upsertedRecords = listOf(hydration),
                    deletionCount = 0,
                    nextChangesToken = "tok-12",
                    hasMore = false,
                    changesTokenExpired = false,
                )
            },
            requestFreshToken = { error("valid token must not request fresh token") },
        ) as HealthConnectImporter.SyncWindowDecision.ReadWindows
        assertTrue(hydrationDecision.readHydration)
    }

    @Test
    fun expiredChangesTokenFallsBackToNarrowRollingWindowAndRefreshesToken() = runBlocking {
        val lastSync = Instant.parse("2026-11-29T06:00:00Z")
        var freshRequested = 0
        val decision = HealthConnectImporter.resolveSyncPlan(
            incremental = true,
            storedToken = "expired-tok",
            storedScope = "scope-a",
            currentScope = "scope-a",
            lastSyncMs = lastSync.toEpochMilli(),
            now = now,
            zone = zone,
            selfPackage = "com.noop",
            fetchChanges = {
                HealthConnectImporter.ChangesPage(
                    upsertedRecords = emptyList(),
                    deletionCount = 0,
                    nextChangesToken = "",
                    hasMore = false,
                    changesTokenExpired = true,
                )
            },
            requestFreshToken = { freshRequested++; "reissued-tok" },
        ) as HealthConnectImporter.SyncWindowDecision.ReadWindows

        assertFalse(decision.fullScan)
        assertNull(decision.filterToDays)
        assertEquals("reissued-tok", decision.nextTokenToSave)
        assertEquals(1, freshRequested)
        // [hcLastSync - 2d, now] = 2026-11-27T06:00:00Z .. 2026-11-30T12:00:00Z
        assertEquals(Instant.parse("2026-11-27T06:00:00Z"), decision.windows.single().first)
        assertEquals(now, decision.windows.single().second)
    }

    @Test
    fun scopeChangeOrDeletionUsesNarrowRollingWindow() = runBlocking {
        val lastSync = Instant.parse("2026-11-29T12:00:00Z")
        var getChangesCalls = 0
        val scopeMismatch = HealthConnectImporter.resolveSyncPlan(
            incremental = true,
            storedToken = "tok-old-scope",
            storedScope = "scope-a",
            currentScope = "scope-b",
            lastSyncMs = lastSync.toEpochMilli(),
            now = now,
            zone = zone,
            selfPackage = "com.noop",
            fetchChanges = { getChangesCalls++; error("must not call getChanges on scope mismatch") },
            requestFreshToken = { "tok-new-scope" },
        ) as HealthConnectImporter.SyncWindowDecision.ReadWindows

        assertEquals(0, getChangesCalls)
        assertFalse(scopeMismatch.fullScan)
        assertEquals("tok-new-scope", scopeMismatch.nextTokenToSave)
        assertEquals(Instant.parse("2026-11-27T12:00:00Z"), scopeMismatch.windows.single().first)

        val deletionDecision = HealthConnectImporter.resolveSyncPlan(
            incremental = true,
            storedToken = "tok-del-0",
            storedScope = "scope-b",
            currentScope = "scope-b",
            lastSyncMs = lastSync.toEpochMilli(),
            now = now,
            zone = zone,
            selfPackage = "com.noop",
            fetchChanges = {
                HealthConnectImporter.ChangesPage(
                    upsertedRecords = emptyList(),
                    deletionCount = 1,
                    nextChangesToken = "tok-del-1",
                    hasMore = false,
                    changesTokenExpired = false,
                )
            },
            requestFreshToken = { error("valid deletion page advances existing token") },
        ) as HealthConnectImporter.SyncWindowDecision.ReadWindows

        assertFalse(deletionDecision.fullScan)
        assertEquals("tok-del-1", deletionDecision.nextTokenToSave)
        assertEquals(Instant.parse("2026-11-27T12:00:00Z"), deletionDecision.windows.single().first)
    }

    @Test
    fun workoutEnrichmentSkips2NIpcWhenHrAndDistanceAlreadyPersisted() {
        val fresh = WorkoutRow(
            deviceId = HealthConnectImporter.HC_DEVICE,
            startTs = 1_700_000_000L,
            endTs = 1_700_003_600L,
            sport = "Running",
            source = "health-connect",
            durationS = 3600.0,
            energyKcal = 510.0,
            avgHr = null,
            maxHr = null,
            strain = null,
            distanceM = null,
            zonesJSON = null,
            notes = "Morning Run",
        )
        val storedFull = fresh.copy(
            avgHr = 152,
            maxHr = 178,
            strain = 14.2,
            distanceM = 10_040.0,
            zonesJSON = """{"z3":40}""",
        )

        val fullPlan = HealthConnectImporter.planWorkoutEnrichment(fresh, storedFull)
        assertFalse("persisted HR must skip HeartRateRecord IPC", fullPlan.fetchHr)
        assertFalse("persisted distance must skip DistanceRecord IPC", fullPlan.fetchDistance)
        assertEquals(152, fullPlan.row.avgHr)
        assertEquals(178, fullPlan.row.maxHr)
        assertEquals(14.2, fullPlan.row.strain)
        assertEquals(10_040.0, fullPlan.row.distanceM)
        assertEquals("""{"z3":40}""", fullPlan.row.zonesJSON)

        val hrOnlyPlan = HealthConnectImporter.planWorkoutEnrichment(fresh, storedFull.copy(distanceM = null))
        assertFalse(hrOnlyPlan.fetchHr)
        assertTrue("missing distance must still fetch DistanceRecord", hrOnlyPlan.fetchDistance)

        val distOnlyPlan = HealthConnectImporter.planWorkoutEnrichment(fresh, storedFull.copy(avgHr = null, maxHr = null))
        assertTrue("missing HR must still fetch HeartRateRecord", distOnlyPlan.fetchHr)
        assertFalse(distOnlyPlan.fetchDistance)

        val resizedPlan = HealthConnectImporter.planWorkoutEnrichment(fresh, storedFull.copy(endTs = fresh.endTs + 60))
        assertTrue("resized session must refresh HR", resizedPlan.fetchHr)
        assertTrue("resized session must refresh distance", resizedPlan.fetchDistance)

        val newPlan = HealthConnectImporter.planWorkoutEnrichment(fresh, null)
        assertTrue(newPlan.fetchHr)
        assertTrue(newPlan.fetchDistance)
    }

    @Test
    fun midnightSpanningHeartRateAndDistanceIncludeBothDaysAndPriorEvening() {
        val midnightHr = HeartRateRecord(
            startTime = Instant.parse("2026-11-29T23:45:00Z"),
            startZoneOffset = ZoneOffset.UTC,
            endTime = Instant.parse("2026-11-30T00:30:00Z"),
            endZoneOffset = ZoneOffset.UTC,
            samples = listOf(
                HeartRateRecord.Sample(Instant.parse("2026-11-29T23:50:00Z"), 135),
                HeartRateRecord.Sample(Instant.parse("2026-11-30T00:20:00Z"), 142),
            ),
            metadata = Metadata(dataOrigin = DataOrigin("com.sec.android.app.shealth")),
        )
        val hrDays = HealthConnectImporter.touchedDaysForRecord(midnightHr, zone)
        assertTrue("must include startDay", "2026-11-29" in hrDays)
        assertTrue("must include post-midnight endDay / sample day", "2026-11-30" in hrDays)
        assertTrue("must include prior evening for midnight-crossing workouts", "2026-11-28" in hrDays)

        val postMidnightDistance = DistanceRecord(
            startTime = Instant.parse("2026-11-30T00:05:00Z"),
            startZoneOffset = ZoneOffset.UTC,
            endTime = Instant.parse("2026-11-30T00:25:00Z"),
            endZoneOffset = ZoneOffset.UTC,
            distance = Length.meters(3200.0),
            metadata = Metadata(dataOrigin = DataOrigin("com.sec.android.app.shealth")),
        )
        val distDays = HealthConnectImporter.touchedDaysForRecord(postMidnightDistance, zone)
        assertEquals(setOf("2026-11-30", "2026-11-29"), distDays)
    }

    @Test
    fun changesPaginationAdvancesReadEndPastPreCallNow() = runBlocking {
        var clock = now
        val lateRecordEnd = now.plusSeconds(15)
        val lateSteps = stepsRecord(
            now.plusSeconds(5),
            lateRecordEnd,
            420,
        )
        val decision = HealthConnectImporter.resolveSyncPlan(
            incremental = true,
            storedToken = "tok-race-0",
            storedScope = "scope-a",
            currentScope = "scope-a",
            lastSyncMs = now.minusSeconds(3600).toEpochMilli(),
            now = now,
            nowProvider = { clock },
            zone = zone,
            selfPackage = "com.noop",
            fetchChanges = {
                // Simulate wall clock advancing and a record landing during getChanges pagination.
                clock = now.plusSeconds(10)
                HealthConnectImporter.ChangesPage(
                    upsertedRecords = listOf(lateSteps),
                    deletionCount = 0,
                    nextChangesToken = "tok-race-1",
                    hasMore = false,
                    changesTokenExpired = false,
                )
            },
            requestFreshToken = { error("valid token must not request fresh token") },
        ) as HealthConnectImporter.SyncWindowDecision.ReadWindows

        val windowEnd = decision.windows.single().second
        assertTrue(
            "read window upper bound ($windowEnd) must cover record written during getChanges pagination ($lateRecordEnd)",
            windowEnd.isAfter(lateRecordEnd),
        )
    }

    @Test
    fun todayStepsCooldownDebouncesWithinWindowResetsOnNewDayAndRollsBackOnCancellation() = runBlocking {
        val cooldown = HealthConnectImporter.TodayStepsCooldown(cooldownMs = 5 * 60_000L)
        assertTrue(cooldown.shouldRefresh("2026-11-30", 1_000_000L))
        assertFalse("repeat emission 10s later must be debounced", cooldown.shouldRefresh("2026-11-30", 1_010_000L))
        assertFalse("repeat emission 4m59s later must be debounced", cooldown.shouldRefresh("2026-11-30", 1_299_999L))
        assertTrue("emission at 5m00s must refresh", cooldown.shouldRefresh("2026-11-30", 1_300_000L))
        assertTrue("midnight rollover to next dayKey must refresh immediately", cooldown.shouldRefresh("2026-12-01", 1_301_000L))

        // L2: Cancellation during in-flight IPC must roll back the cooldown so the next attempt runs immediately.
        cooldown.reset()
        var cancelled = false
        try {
            HealthConnectImporter.runWithTodayStepsCooldown(cooldown, "2026-12-02", 2_000_000L) {
                throw CancellationException("LaunchedEffect restarted")
            }
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue("CancellationException must propagate", cancelled)
        assertTrue(
            "cancelled refresh must roll back cooldown and allow immediate retry",
            cooldown.shouldRefresh("2026-12-02", 2_001_000L),
        )
    }

    @Test
    fun maintenanceHcWritebackGateHandlesCoreFallbackAndDoesNotAdvanceRevisionOnFailure() {
        assertTrue("initial tick must write", shouldRunMaintenanceHcWriteback(currentRevision = 0L, lastWrittenRevision = Long.MIN_VALUE, coreAvailable = true))
        assertFalse("idle maintenance tick with unchanged dataRevision must skip when core is available", shouldRunMaintenanceHcWriteback(currentRevision = 7L, lastWrittenRevision = 7L, coreAvailable = true))
        assertTrue("maintenance tick after scoring bumped dataRevision must write", shouldRunMaintenanceHcWriteback(currentRevision = 8L, lastWrittenRevision = 7L, coreAvailable = true))
        assertTrue(
            "non-core fallback path (coreAvailable=false) must still run writeback even when dataRevision stays 0L",
            shouldRunMaintenanceHcWriteback(currentRevision = 0L, lastWrittenRevision = 0L, coreAvailable = false),
        )

        // M1: Failed WritebackResult (ok=false) or null (thrown error) must NOT advance lastHcWritebackRevision.
        val failedPermission = WritebackResult(written = 0, failures = listOf(WritebackFailure.PERMISSION_DENIED))
        assertFalse(failedPermission.ok)
        assertEquals(
            7L,
            nextHcWritebackRevision(currentRevision = 8L, lastWrittenRevision = 7L, result = failedPermission),
        )
        val failedRemote = WritebackResult(written = 0, failures = listOf(WritebackFailure.REMOTE_ERROR))
        assertEquals(
            7L,
            nextHcWritebackRevision(currentRevision = 8L, lastWrittenRevision = 7L, result = failedRemote),
        )
        assertEquals(
            7L,
            nextHcWritebackRevision(currentRevision = 8L, lastWrittenRevision = 7L, result = null),
        )

        // Successful WritebackResult (ok=true) advances lastHcWritebackRevision to currentRevision.
        val succeeded = WritebackResult(written = 3, failures = emptyList())
        assertTrue(succeeded.ok)
        assertEquals(
            8L,
            nextHcWritebackRevision(currentRevision = 8L, lastWrittenRevision = 7L, result = succeeded),
        )
    }
}
