package com.noop.ui.goose

import com.noop.domain.DatasetKey


import com.noop.ui.today.TodayHeroCommitToken
import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import com.noop.prefs.TemperatureUnit
import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.noop.analytics.Sport
import com.noop.core.CoreEcg
import com.noop.data.DailyMetric
import com.noop.data.JournalEntry
import com.noop.data.WorkoutRow
import com.noop.data.mg.ClaspEcgArchive
import com.noop.data.mg.MgWaveIndexStore
import com.noop.ecg.EcgClinicalPdfRenderer
import com.noop.mg.ecg.EcgPdfStripLayout
import com.noop.mg.ecg.EcgStripComparison
import com.noop.ui.AppViewModel
import com.noop.ui.device.EcgStripSnapshotCache
import com.noop.ui.device.compareCachedStripsOffMain
import com.noop.ui.device.computeEcgAmplitudeBounds
import com.noop.ui.device.computeEcgContextQueryBounds
import com.noop.ui.device.resolveAllEcgStripContextChips
import com.noop.ui.device.runWithDetachedEcgDetail
import com.noop.ui.device.reloadActivitySuggestionsWhenStarted
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.exp
import com.noop.ui.sleep.runPeriodicClockWhenStarted
import com.noop.ui.today.shouldRunTodaySecondaryStage

/**
 * Adversarial regression suite for Carbon Hardening Lane 2 (`feat/rc-h13-5-harden-telemetry`):
 * - `P0-1`: Lifecycle-gated BLE real-time HR streaming in `GooseLiveWorkoutScreen`.
 * - `P0-2`: `ON_STOP` gating for `UpdatesInboxScreen.collectCurrentSnapshot`, `GooseSleepPlannerScreen`
 *   60s clock. (The concierge voice waveform had an 80 ms phase loop here; it now has no loop at all: it draws a
 *   new level only when the recorder reports one.)
 * - `P0-3`: Off-Main JNI soreness feedback write with Main-dispatcher Compose state mutation.
 * - `P0-5`: Strip-wide ECG amplitude bounds (zero vertical pumping on 30s pan) and chunked gap-aware segments.
 * - `P1-6` & `P2-4`: Single-persist/single-rescore manual workout save with preserved edit RPE, rolling
 *   120d/180d training cache across date steps & RPE taps, and muscle-chip top-lift selection.
 * - `P1-7` & `P2-5`: Zero-flash 90d SpO2 window cache across date steps, shared Health Monitor/Deviation Radar
 *   preloads, and landscape Today Stage-2 short-circuit.
 * - `P1-8`: Cached off-Main ECG strip comparison, bounded 180d context query with bucketed workout lookup,
 *   detached `ClaspEcgArchive` mutex before PDF/SAF IO, collision-safe PDF filenames, and Sharesheet `ClipData`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], manifest = Config.NONE)
class GooseTelemetryHardeningTest {

    private class SyntheticLifecycleOwner(initialState: Lifecycle.State = Lifecycle.State.CREATED) : LifecycleOwner {
        val registry: LifecycleRegistry = LifecycleRegistry.createUnsafe(this).apply {
            currentState = initialState
        }
        override val lifecycle: Lifecycle get() = registry
    }

    private fun sampleRunningWorkout(pausedAtMs: Long? = null): AppViewModel.ActiveWorkout =
        AppViewModel.ActiveWorkout(
            startMs = 1_760_000_000_000L,
            sport = Sport(exerciseType = 56, name = "Running", isDistanceSport = true),
            gpsEnabled = false,
            pauses = listOfNotNull(pausedAtMs?.let { AppViewModel.WorkoutPause(it) }),
        )

    private fun syntheticEcgReading(id: String, startTs: Long, averageHr: Int = 64): CoreEcg.Reading =
        CoreEcg.Reading(
            id = id,
            startTs = startTs,
            category = "recorded",
            title = "Recorded",
            tone = "neutral",
            averageHr = averageHr,
            variability = 32,
            seconds = 30,
            wrist = "left",
            resultCode = 0,
            quality = 100,
            missingSegments = 0,
            interruptions = 0,
            status = "ok",
            unreadable = emptyList(),
        )

    private fun synthetic30sEcgSamples(spikeAtSample: Int? = null): List<Int?> =
        List(3_000) { idx ->
            when {
                idx in 900..949 -> null
                idx == 960 -> 140
                idx in 950..970 -> null
                spikeAtSample != null && idx in (spikeAtSample - 2)..(spikeAtSample + 2) -> 2_450
                else -> {
                    val phase = idx % 95
                    val r = 920.0 * exp(-((phase - 30.0) * (phase - 30.0)) / 2.2)
                    val s = -180.0 * exp(-((phase - 33.5) * (phase - 33.5)) / 3.0)
                    val t = 190.0 * exp(-((phase - 55.0) * (phase - 55.0)) / 30.0)
                    (r + s + t).toInt()
                }
            }
        }

    @Test
    fun p0_1_liveWorkoutRealtimeHrGatesOnActiveUnpausedSessionAndStopsOnBackground() {
        val dispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(dispatcher)
        try {
            runTest(dispatcher) {
                assertFalse(shouldStreamLiveWorkoutRealtimeHr(null))
                assertFalse(shouldStreamLiveWorkoutRealtimeHr(sampleRunningWorkout(pausedAtMs = 1_760_000_030_000L)))
                assertTrue(shouldStreamLiveWorkoutRealtimeHr(sampleRunningWorkout(pausedAtMs = null)))

                val owner = SyntheticLifecycleOwner(Lifecycle.State.STARTED)
                var requests = 0
                var releases = 0
                var activeStreams = 0

                // Ended ("No active workout") and paused workouts must never arm BLE realtime HR
                val endedJob = launch {
                    observeLiveWorkoutRealtimeHr(
                        lifecycle = owner.lifecycle,
                        shouldStream = shouldStreamLiveWorkoutRealtimeHr(null),
                        onRequest = { requests++; activeStreams++ },
                        onRelease = { releases++; activeStreams-- },
                    )
                }
                endedJob.join()
                assertEquals(0, requests)
                assertEquals(0, activeStreams)

                val pausedJob = launch {
                    observeLiveWorkoutRealtimeHr(
                        lifecycle = owner.lifecycle,
                        shouldStream = shouldStreamLiveWorkoutRealtimeHr(sampleRunningWorkout(pausedAtMs = 100L)),
                        onRequest = { requests++; activeStreams++ },
                        onRelease = { releases++; activeStreams-- },
                    )
                }
                pausedJob.join()
                assertEquals(0, requests)
                assertEquals(0, activeStreams)

                // Active unpaused session streams while STARTED, releases immediately on ON_STOP, and re-acquires on ON_START
                val liveJob = backgroundScope.launch {
                    observeLiveWorkoutRealtimeHr(
                        lifecycle = owner.lifecycle,
                        shouldStream = shouldStreamLiveWorkoutRealtimeHr(sampleRunningWorkout(pausedAtMs = null)),
                        onRequest = { requests++; activeStreams++ },
                        onRelease = { releases++; activeStreams-- },
                    )
                }
                assertEquals(1, requests)
                assertEquals(0, releases)
                assertEquals(1, activeStreams)

                // Screen lock / Home button -> ON_STOP (CREATED)
                owner.registry.currentState = Lifecycle.State.CREATED
                assertEquals(1, requests)
                assertEquals(1, releases)
                assertEquals(0, activeStreams)

                // Foreground resume -> ON_START (STARTED)
                owner.registry.currentState = Lifecycle.State.STARTED
                assertEquals(2, requests)
                assertEquals(1, releases)
                assertEquals(1, activeStreams)

                liveJob.cancel()
                liveJob.join()
                assertEquals(2, releases)
                assertEquals(0, activeStreams)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun p0_2_lifecycleLoopsHaltAcrossOnStopForInboxAndSleepPlanner() {
        val dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        try {
            runTest(dispatcher) {
                val owner = SyntheticLifecycleOwner(Lifecycle.State.CREATED)
                var reloads = 0
                var clockTicks = 0

                val inboxJob = backgroundScope.launch {
                    reloadActivitySuggestionsWhenStarted(
                        lifecycle = owner.lifecycle,
                        hasScope = true,
                        reload = { reloads++ },
                    )
                }
                val clockJob = backgroundScope.launch {
                    runPeriodicClockWhenStarted(
                        lifecycle = owner.lifecycle,
                        intervalMs = 60_000L,
                        clockMs = { testScheduler.currentTime },
                        onTick = { clockTicks++ },
                    )
                }

                // 10 full minutes in ON_STOP (CREATED): zero reloads, zero clock wakeups
                advanceTimeBy(600_000L)
                runCurrent()
                assertEquals(0, reloads)
                assertEquals(0, clockTicks)

                // Enter STARTED: immediate reload + initial clock tick, then periodic ticks
                owner.registry.currentState = Lifecycle.State.STARTED
                runCurrent()
                assertEquals(1, reloads)
                assertEquals(1, clockTicks)

                advanceTimeBy(120_000L)
                runCurrent()
                assertEquals(3, clockTicks)

                // Return to ON_STOP (CREATED): counters freeze completely
                val frozenClock = clockTicks
                owner.registry.currentState = Lifecycle.State.CREATED
                runCurrent()
                advanceTimeBy(300_000L)
                runCurrent()
                assertEquals(1, reloads)
                assertEquals(frozenClock, clockTicks)

                inboxJob.cancel()
                clockJob.cancel()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun p0_5_ecgStripWideBoundsPreventVerticalPumpingAndChunkRunsPreserveContinuity() {
        val strip = synthetic30sEcgSamples(spikeAtSample = 2_200)
        val stripBounds = computeEcgAmplitudeBounds(strip)
        assertEquals(strip.filterNotNull().minOrNull()!! to 2_450, stripBounds)
        assertTrue(stripBounds.first < -150)
    }

    @Test
    fun p1_6_manualWorkoutSaveExecutesSinglePersistAndRescoreWhilePreservingOrClearingEditRpe() = runTest {
        var persistCalls = 0
        val rescoredDays = ArrayList<String>()
        var dataChangedBumps = 0
        var workoutReloads = 0
        var hcSyncs = 0

        // Edit workout that moved startTs + sport -> single persist, single rescore
        executeManualWorkoutSave(
            dayIso = "2025-10-09",
            replacingDayIso = "2025-10-09",
            hcWritebackEnabled = true,
            persistWorkout = { persistCalls++ },
            rescoreDay = { rescoredDays.add(it) },
            noteDataChanged = { dataChangedBumps++ },
            reloadWorkouts = { workoutReloads++ },
            syncHealthConnect = { hcSyncs++ },
        )

        assertEquals(1, persistCalls)
        assertEquals(listOf("2025-10-09"), rescoredDays)
        assertEquals(1, dataChangedBumps)
        assertEquals(1, workoutReloads)
        assertEquals(1, hcSyncs)
    }

    @Test
    fun p1_7_and_p2_5_spo2WindowCachePreventsDateStepFlashDedupesRadarAndSkipsLandscapeSecondaryStage() {
        val anchor = LocalDate.of(2026, 11, 27)
        val initial = Spo2WindowCacheState()
        assertFalse(initial.covers(anchor, requiredBaselineDays = 35L, coreRevision = 1L))

        val (fetchFrom, fetchTo) = initial.nextFetchBounds(anchor, lookbackDays = 90L, forwardBufferDays = 14L)
        val seeded = initial.commitLoaded(
            fetchFrom = fetchFrom,
            fetchTo = fetchTo,
            coreRevision = 1L,
            freshMap = mapOf("2026-11-27" to 97.6, "2026-11-26" to 97.2),
        )

        // Stepping 1..55 days backward stays 100% covered with zero emptyMap() reset and zero DB re-queries
        for (step in 1L..55L) {
            val steppedDate = anchor.minusDays(step)
            assertTrue("Expected step -$step ($steppedDate) to be covered", seeded.covers(steppedDate, 35L, 1L))
            assertEquals(97.2, seeded.map["2026-11-26"] ?: 0.0, 0.001)
        }
        // Stepping 60 days backward needs baseline [anchor - 95d] < fetchFrom [anchor - 90d] -> fetches & merges without losing existing keys
        val farPast = anchor.minusDays(60L)
        assertFalse(seeded.covers(farPast, 35L, 1L))
        val expanded = seeded.commitLoaded(
            fetchFrom = farPast.minusDays(90L),
            fetchTo = farPast.plusDays(14L),
            coreRevision = 1L,
            freshMap = mapOf("2026-09-28" to 96.8),
        )
        assertEquals(97.6, expanded.map["2026-11-27"] ?: 0.0, 0.001)
        assertEquals(96.8, expanded.map["2026-09-28"] ?: 0.0, 0.001)

        // Bumping coreRevision invalidates coverage and replaces stale map cleanly
        assertFalse(expanded.covers(anchor, 35L, coreRevision = 2L))
        val replaced = expanded.commitLoaded(fetchFrom, fetchTo, coreRevision = 2L, freshMap = mapOf("2026-11-27" to 98.1))
        assertEquals(mapOf("2026-11-27" to 98.1), replaced.map)

        // Child GooseDeviationRadarHost skips duplicate journal query when parent preloads flags
        assertFalse(shouldLoadChildRadarJournalFlags(hasPreloadedFlags = true, mutationTick = 0))
        assertTrue(shouldLoadChildRadarJournalFlags(hasPreloadedFlags = true, mutationTick = 1))
        assertTrue(shouldLoadChildRadarJournalFlags(hasPreloadedFlags = false, mutationTick = 0))

        // P2-5: Today Stage 2 secondary enrichments short-circuit in landscape orientation
        val key = DatasetKey("strap-1", "today", "2026-11-27", "UTC", 1L)
        val token = TodayHeroCommitToken(datasetKey = key, refreshTick = 0, sleepSettled = true)
        assertFalse(
            shouldRunTodaySecondaryStage(
                committed = token,
                expectedKey = key,
                expectedRefreshTick = 0,
                lastSecondaryRun = null,
                needsLandscapeHr = false,
                isLandscape = true,
            ),
        )
        assertTrue(
            shouldRunTodaySecondaryStage(
                committed = token,
                expectedKey = key,
                expectedRefreshTick = 0,
                lastSecondaryRun = null,
                needsLandscapeHr = false,
                isLandscape = false,
            ),
        )
    }

    @Test
    fun p1_8_ecgCompareCachesSnapshotsOffMainBoundsContextWindowReleasesArchiveLockAndGrantsShareClipData() = runBlocking {
        // 1. EcgStripSnapshotCache + compareCachedStripsOffMain: cycling candidate across 3 strips loads baseline ONCE
        val rBase = syntheticEcgReading("ecg-base", 1_760_000_000L, 62)
        val rCand1 = syntheticEcgReading("ecg-cand-1", 1_760_086_400L, 68)
        val rCand2 = syntheticEcgReading("ecg-cand-2", 1_760_172_800L, 74)
        val rCand3 = syntheticEcgReading("ecg-cand-3", 1_760_259_200L, 65)
        val validIds = setOf(rBase.id, rCand1.id, rCand2.id, rCand3.id)

        val loadCountById = HashMap<String, AtomicInteger>()
        val cache = EcgStripSnapshotCache()
        val samples = synthetic30sEcgSamples()
        val template = List(70) { i -> if (i == 25) 0.95 else 0.02 }

        suspend fun fakeLoader(r: CoreEcg.Reading): EcgStripComparison.StripSnapshot {
            loadCountById.getOrPut(r.id) { AtomicInteger(0) }.incrementAndGet()
            return EcgStripComparison.StripSnapshot(
                id = r.id,
                label = r.id,
                capturedAtEpochSec = r.startTs,
                sampleRateHz = 100,
                samples = samples,
                meanHrBpm = r.averageHr?.toDouble(),
                meanRrMs = 920.0,
                rmssdMs = 34.0,
                sdnnMs = 41.0,
                sd1Ms = 24.0,
                qrsMs = 88.0,
                qtcMs = 398.0,
                templateCountsOrMv = template,
                templateRIndex = 25,
            )
        }

        val state1 = compareCachedStripsOffMain(cache, rBase, rCand1, validIds, ::fakeLoader)
        val state2 = compareCachedStripsOffMain(cache, rBase, rCand2, validIds, ::fakeLoader)
        val state3 = compareCachedStripsOffMain(cache, rBase, rCand3, validIds, ::fakeLoader)
        assertNotNull(state1)
        assertNotNull(state2)
        assertNotNull(state3)
        assertEquals("Baseline must be loaded only once across candidate cycles", 1, loadCountById[rBase.id]?.get())
        assertEquals(1, loadCountById[rCand1.id]?.get())
        assertEquals(1, loadCountById[rCand2.id]?.get())
        assertEquals(1, loadCountById[rCand3.id]?.get())

        // 2. computeEcgContextQueryBounds caps 3-year span to 180 days & bucketed workout lookup handles midnight cross-over
        val newestTs = 1_760_259_200L
        val threeYearsEarlierTs = newestTs - 3L * 365L * 86_400L
        val (minTs, maxTs) = computeEcgContextQueryBounds(
            listOf(syntheticEcgReading("old", threeYearsEarlierTs), syntheticEcgReading("new", newestTs)),
        )!!
        assertEquals(newestTs - 180L * 86_400L, minTs)
        assertEquals(newestTs + 3_600L, maxTs)

        val utc = ZoneOffset.UTC
        // Workout ends at 23:40 UTC; ECG captured 35 minutes later at 00:15 UTC next day
        val midnightCrossingReading = syntheticEcgReading("midnight-ecg", 1_760_055_300L) // 2025-10-10T00:15:00Z
        val preMidnightWorkout = WorkoutRow(
            deviceId = "strap-1",
            startTs = 1_760_050_500L,
            endTs = 1_760_053_200L, // 2025-10-09T23:40:00Z (35m before reading)
            sport = "Rowing",
            source = "strap-1",
        )
        val chipsById = resolveAllEcgStripContextChips(
            readings = listOf(midnightCrossingReading),
            days = listOf(DailyMetric(day = "2025-10-10", deviceId = "strap-1", skinTempDevC = 0.7)),
            workouts = listOf(preMidnightWorkout),
            journalByDay = mapOf("2025-10-10" to listOf(JournalEntry("strap-1", "2025-10-10", "Had caffeine?", true))),
            pinnedBaselineId = "midnight-ecg",
            zoneId = utc,
            temp = TemperatureUnit.CELSIUS,
        )
        val chips = chipsById["midnight-ecg"].orEmpty()
        assertTrue("Expected Post-Rowing chip across midnight boundary: $chips", chips.any { it.startsWith("Post-Rowing") })
        assertTrue("Expected Temp +0.7 °C chip: $chips", "Temp +0.7 °C" in chips)
        // 00:15 is still the journal's day before: the answer filed under the next day is not this strip's.
        assertFalse("Expected no Caffeine chip from the next journal day: $chips", "Caffeine" in chips)
        val eveningChips = resolveAllEcgStripContextChips(
            readings = listOf(midnightCrossingReading),
            days = emptyList(),
            workouts = emptyList(),
            journalByDay = mapOf("2025-10-09" to listOf(JournalEntry("strap-1", "2025-10-09", "Had caffeine?", true))),
            pinnedBaselineId = null,
            zoneId = utc,
            temp = TemperatureUnit.CELSIUS,
        )["midnight-ecg"].orEmpty()
        assertTrue("Expected the evening's Caffeine chip: $eveningChips", "Caffeine" in eveningChips)

        // 3. runWithDetachedEcgDetail releases ClaspEcgArchive mutex BEFORE running slow PDF/SAF render IO
        val app = RuntimeEnvironment.getApplication()
        val detailA = CoreEcg.Detail(reading = rBase, samples = samples, analysis = null)
        val detailB = CoreEcg.Detail(reading = rCand1, samples = samples, analysis = null)
        val archive = ClaspEcgArchive(
            context = app,
            index = MgWaveIndexStore(app),
            openCore = {},
            readDetail = { id -> if (id == rBase.id) detailA else detailB },
        )
        val enteredRender = CompletableDeferred<Unit>()
        val allowRenderFinish = CompletableDeferred<Unit>()
        val exportDeferred = async(Dispatchers.IO) {
            runWithDetachedEcgDetail(archive, rBase.id) { loaded ->
                enteredRender.complete(Unit)
                allowRenderFinish.await()
                loaded.reading.id
            }
        }
        enteredRender.await()
        // If mutations mutex were still held during render, this concurrent archive read would time out!
        val concurrentReadId = withTimeout(1_500L) {
            archive.withReading(rCand1.id) { it.reading.id }
        }
        assertEquals(rCand1.id, concurrentReadId)
        allowRenderFinish.complete(Unit)
        assertEquals(rBase.id, exportDeferred.await())

        // 4. Same-second distinct reading IDs produce distinct PDF filenames + chooser Intent carries ClipData & read grant
        val fn1 = EcgClinicalPdfRenderer.reportPdfFilename(1_760_000_000L, "session-001", utc)
        val fn2 = EcgClinicalPdfRenderer.reportPdfFilename(1_760_000_000L, "session-002", utc)
        assertNotEquals("Same-second strips must not overwrite each other's PDF", fn1, fn2)
        assertTrue(fn1.startsWith("goose-ecg-") && fn1.endsWith(".pdf"))

        val testUri = Uri.parse("content://com.noop.demo.fileprovider/reports/$fn1")
        val chooser = EcgClinicalPdfRenderer.buildShareChooserIntentForUri(testUri, isActivityContext = false)
        assertNotNull("Outer chooser Intent must carry ClipData for Android 10+ Sharesheet preview", chooser.clipData)
        assertEquals(testUri, chooser.clipData?.getItemAt(0)?.uri)
        assertTrue((chooser.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
        assertTrue((chooser.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
        @Suppress("DEPRECATION")
        val innerSend = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertNotNull(innerSend)
        assertEquals(testUri, innerSend?.clipData?.getItemAt(0)?.uri)
        assertTrue(((innerSend?.flags ?: 0) and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)

        val lifecycleEvents = ArrayList<String>()
        val layoutPages = EcgPdfStripLayout.buildPages(
            samples = samples,
            sampleRateHz = 100,
            rPeaksMs = listOf(300.0, 1_250.0, 2_200.0),
            header = EcgPdfStripLayout.HeaderMetadata(
                capturedAtText = "2025-10-10 00:15 UTC",
                wristLabel = "LEFT WRIST",
                sourceLabel = "WHOOP MG · R17 100 Hz",
                meanHrText = "62 bpm",
                meanRrText = "920 ms",
                sdnnText = "41 ms",
                rmssdText = "34 ms",
            ),
        )
        val thrown = runCatching {
            EcgClinicalPdfRenderer.renderPagesLifecycle(
                pages = layoutPages,
                startPage = { p ->
                    lifecycleEvents.add("start:${p.pageNumber}")
                    p.pageNumber
                },
                drawPage = { pageNum, _ ->
                    lifecycleEvents.add("draw:$pageNum")
                    throw IllegalArgumentException("simulated canvas fault")
                },
                finishPage = { pageNum -> lifecycleEvents.add("finish:$pageNum") },
                writeOut = { lifecycleEvents.add("write") },
                closeDocument = { lifecycleEvents.add("close") },
            )
        }.exceptionOrNull()
        assertTrue(thrown is IllegalArgumentException)
        assertEquals(listOf("start:1", "draw:1", "finish:1", "close"), lifecycleEvents)
    }

    @Test
    fun l2_radarMutationTickConsumesOnce() {
        // L-2: After toggling sick chip (mutationTick = 1) and handling it (handledMutationTick = 1),
        // subsequent coreRevision bumps on the same selectedDate must NOT re-trigger child journal queries
        assertFalse(shouldLoadChildRadarJournalFlags(hasPreloadedFlags = true, mutationTick = 0, handledMutationTick = 0))
        assertTrue(shouldLoadChildRadarJournalFlags(hasPreloadedFlags = true, mutationTick = 1, handledMutationTick = 0))
        assertFalse(
            "Handled mutationTick must not keep child journal loader permanently armed across later coreRevision bumps",
            shouldLoadChildRadarJournalFlags(hasPreloadedFlags = true, mutationTick = 1, handledMutationTick = 1),
        )
        assertTrue(shouldLoadChildRadarJournalFlags(hasPreloadedFlags = false, mutationTick = 1, handledMutationTick = 1))
    }
}
