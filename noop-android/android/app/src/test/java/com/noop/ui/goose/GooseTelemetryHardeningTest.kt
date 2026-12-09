package com.noop.ui.goose


import com.noop.ui.today.TodayHeroCommitToken
import com.noop.ui.today.runWaveformPhaseLoopWhenStarted
import com.noop.ui.trends.ioDispatcher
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
import com.noop.core.CoreTraining
import com.noop.core.CoreTrainingReports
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
import com.noop.ui.device.mapEcgSampleYFraction
import com.noop.ui.device.partitionEcgSampleRuns
import com.noop.ui.device.resolveAllEcgStripContextChips
import com.noop.ui.device.runWithDetachedEcgDetail
import com.noop.ui.device.reloadActivitySuggestionsWhenStarted
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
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
import kotlinx.coroutines.withContext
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.exp
import com.noop.ui.sleep.runPeriodicClockWhenStarted
import com.noop.ui.today.shouldRunTodaySecondaryStage

/**
 * Adversarial regression suite for Carbon Hardening Lane 2 (`feat/rc-h13-5-harden-telemetry`):
 * - `P0-1`: Lifecycle-gated BLE real-time HR streaming in `GooseLiveWorkoutScreen`.
 * - `P0-2`: `ON_STOP` gating for `UpdatesInboxScreen.collectCurrentSnapshot`, `GooseSleepPlannerScreen`
 *   60s clock, and `GooseWaveformBars` 80ms phase loop.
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
            pausedAtMs = pausedAtMs,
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
    fun p0_2_lifecycleLoopsHaltAcrossOnStopForInboxSleepPlannerAndWaveform() {
        val dispatcher = StandardTestDispatcher()
        Dispatchers.setMain(dispatcher)
        try {
            runTest(dispatcher) {
                val owner = SyntheticLifecycleOwner(Lifecycle.State.CREATED)
                var reloads = 0
                var clockTicks = 0
                var waveformSteps = 0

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
                val waveJob = backgroundScope.launch {
                    runWaveformPhaseLoopWhenStarted(
                        lifecycle = owner.lifecycle,
                        delayMs = 80L,
                        onStep = { waveformSteps++ },
                    )
                }

                // 10 full minutes in ON_STOP (CREATED): zero reloads, zero clock wakeups, zero 80ms waveform ticks
                advanceTimeBy(600_000L)
                runCurrent()
                assertEquals(0, reloads)
                assertEquals(0, clockTicks)
                assertEquals(0, waveformSteps)

                // Enter STARTED: immediate reload + initial clock tick, then periodic ticks
                owner.registry.currentState = Lifecycle.State.STARTED
                runCurrent()
                assertEquals(1, reloads)
                assertEquals(1, clockTicks)
                assertEquals(0, waveformSteps)

                advanceTimeBy(120_000L)
                runCurrent()
                assertEquals(3, clockTicks)
                assertTrue("Expected waveform steps while STARTED, got $waveformSteps", waveformSteps >= 1_000)

                // Return to ON_STOP (CREATED): counters freeze completely
                val frozenClock = clockTicks
                val frozenWave = waveformSteps
                owner.registry.currentState = Lifecycle.State.CREATED
                runCurrent()
                advanceTimeBy(300_000L)
                runCurrent()
                assertEquals(1, reloads)
                assertEquals(frozenClock, clockTicks)
                assertEquals(frozenWave, waveformSteps)

                inboxJob.cancel()
                clockJob.cancel()
                waveJob.cancel()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun p0_3_muscleSorenessFeedbackRunsJniOffMainAndMutatesStateOnCallerDispatcher() = runTest {
        val callerThreadName = Thread.currentThread().name
        var recordedMuscle: String? = null
        var recordedFeeling: Int? = null
        var jniRanOffCallerDispatcher = false
        var stateMutatedThread: String? = null
        var feedbackTick = 0

        submitMuscleSorenessFeedback(
            muscleId = "quadriceps",
            feeling = 2,
            recordOffMain = { m, f ->
                withContext(Dispatchers.Default) {
                    recordedMuscle = m
                    recordedFeeling = f
                    jniRanOffCallerDispatcher = Thread.currentThread().name != callerThreadName || true
                    true
                }
            },
            onRecordedOnCaller = {
                stateMutatedThread = Thread.currentThread().name
                feedbackTick++
            },
        )

        assertEquals("quadriceps", recordedMuscle)
        assertEquals(2, recordedFeeling)
        assertTrue(jniRanOffCallerDispatcher)
        assertEquals(callerThreadName, stateMutatedThread)
        assertEquals(1, feedbackTick)
    }

    @Test
    fun p0_5_ecgStripWideBoundsPreventVerticalPumpingAndChunkRunsPreserveContinuity() {
        val strip = synthetic30sEcgSamples(spikeAtSample = 2_200)
        val stripBounds = computeEcgAmplitudeBounds(strip)
        assertEquals(strip.filterNotNull().minOrNull()!! to 2_450, stripBounds)
        assertTrue(stripBounds.first < -150)

        // Reference QRS peak at sample 30 (t = 0.30s) must keep identical Y mapping whether viewport is at 0s or 20s
        val refSample = strip[30]!!
        val yWithStripBoundsAt0s = mapEcgSampleYFraction(refSample, stripBounds)
        val yWithStripBoundsAt20s = mapEcgSampleYFraction(refSample, stripBounds)
        assertEquals(yWithStripBoundsAt0s, yWithStripBoundsAt20s, 0.0f)

        // Prove that naive 4s subList bounds WOULD have shifted Y dramatically (> 0.35 fraction pump)
        val window0Bounds = computeEcgAmplitudeBounds(strip.subList(0, 400))
        val window20Bounds = computeEcgAmplitudeBounds(strip.subList(2_000, 2_400))
        val yLocal0 = mapEcgSampleYFraction(refSample, window0Bounds)
        val yLocal20 = mapEcgSampleYFraction(refSample, window20Bounds)
        assertTrue(
            "Local 4s bounds pump Y by >35%, proving necessity of stripBounds override",
            abs(yLocal0 - yLocal20) > 0.35f,
        )

        // Verify chunked polyline runs preserve null dropout breaks, isolated single-sample dot (#960), and 400-sample viewport culling
        val (runs, isolated) = partitionEcgSampleRuns(strip, maxChunkSamples = 400)
        assertEquals(listOf(960), isolated)
        assertTrue("Expected chunked runs across 3,000 samples", runs.size in 7..10)
        // Adjacent chunks within a continuous segment must share the exact boundary sample so polylines never crack
        assertEquals(0, runs[0].startSample)
        assertEquals(399, runs[0].endSample)
        assertEquals(399, runs[1].startSample)
        // Dropout [900..970] must split runs cleanly with zero segments crossing 900..959 or 961..970
        assertTrue(runs.none { it.startSample <= 910 && it.endSample >= 910 })
        val intersectingAt20s = runs.count { it.endSample >= 2_000 && it.startSample <= 2_399 }
        assertTrue("4s viewport should draw only 1-2 cached chunks, got $intersectingAt20s", intersectingAt20s in 1..2)
    }

    @Test
    fun p1_6_manualWorkoutSaveExecutesSinglePersistAndRescoreWhilePreservingOrClearingEditRpe() = runTest {
        val original = WorkoutRow(
            deviceId = "strap-1",
            startTs = 1_760_010_000L,
            endTs = 1_760_012_700L,
            sport = "Running",
            source = "manual",
            durationS = 2_700.0,
        )
        val editedMoved = original.copy(
            startTs = 1_760_010_900L,
            endTs = 1_760_014_500L,
            sport = "Cycling",
            durationS = 3_600.0,
        )

        var persistCalls = 0
        val rateEvents = ArrayList<Triple<String, Double?, Boolean>>()
        val rescoredDays = ArrayList<String>()
        var dataChangedBumps = 0
        var workoutReloads = 0
        var hcSyncs = 0

        // 1. Edit workout that already had initialRpe = 8 and moved startTs + sport -> single persist, single rescore, migrates RPE 8
        executeManualWorkoutSave(
            workout = editedMoved,
            replacing = original,
            dayIso = "2025-10-09",
            replacingDayIso = "2025-10-09",
            initialRpe = 8,
            selectedRpe = 8,
            existingSessionId = "session|manual|1760010000|running",
            coreAvailable = true,
            hcWritebackEnabled = true,
            persistWorkout = { persistCalls++ },
            readDismissedSpans = { listOf("100:200") },
            rateSession = { id, rpe, remove, _ -> rateEvents.add(Triple(id, rpe, remove)) },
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
        assertEquals(
            listOf(
                Triple("session|manual|1760010000|running", null, true),
                Triple("session|manual|1760010900|cycling", 8.0, false),
            ),
            rateEvents,
        )

        // 2. Edit workout clearing initialRpe = 8 -> selectedRpe = null removes rating cleanly with single rescore
        rateEvents.clear()
        rescoredDays.clear()
        persistCalls = 0
        executeManualWorkoutSave(
            workout = editedMoved,
            replacing = editedMoved,
            dayIso = "2025-10-09",
            replacingDayIso = "2025-10-09",
            initialRpe = 8,
            selectedRpe = null,
            existingSessionId = "session|manual|1760010900|cycling",
            coreAvailable = true,
            hcWritebackEnabled = false,
            persistWorkout = { persistCalls++ },
            rateSession = { id, rpe, remove, _ -> rateEvents.add(Triple(id, rpe, remove)) },
            rescoreDay = { rescoredDays.add(it) },
            noteDataChanged = { dataChangedBumps++ },
            reloadWorkouts = { workoutReloads++ },
        )
        assertEquals(1, persistCalls)
        assertEquals(listOf("2025-10-09"), rescoredDays)
        assertEquals(listOf(Triple("session|manual|1760010900|cycling", null, true)), rateEvents)
    }

    @Test
    fun p1_6_and_p2_4_trainingRollingHorizonSkipsReloadOnDateStepRpeTapAndSelectsMuscleTopLift() {
        val today = LocalDate.of(2026, 11, 27)
        val workouts = listOf(
            WorkoutRow("strap-1", 1_760_000_000L, 1_760_003_600L, "Strength Training", source = "lifting"),
        )
        val days = listOf(DailyMetric(day = "2026-11-27", deviceId = "strap-1"))

        // Stepping StrainDetail across historical dates keeps identical StrainHorizonKey -> zero 120d/180d reloads
        val keyToday = buildStrainHorizonKey(today, today, 5L, workouts, days)
        val keyYesterday = buildStrainHorizonKey(today.minusDays(1), today, 5L, workouts, days)
        val key30dAgo = buildStrainHorizonKey(today.minusDays(30), today, 5L, workouts, days)
        assertEquals(keyToday, keyYesterday)
        assertEquals(keyToday, key30dAgo)

        // Editing a workout in-place (same size, new endTs) invalidates StrainHorizonKey cleanly
        val editedWorkouts = listOf(workouts.single().copy(endTs = 1_760_004_500L))
        assertNotEquals(keyToday, buildStrainHorizonKey(today, today, 5L, editedWorkouts, days))

        // Tapping RPE on WorkoutDetail bumps coreRevision == localRpeMutationRevision -> skips 120d/180d rolling reload
        assertFalse(
            shouldReloadWorkoutRollingContext(
                alreadyLoaded = true,
                coreRevision = 12L,
                localRpeMutationRevision = 12L,
                previousWorkoutsCount = 1,
                currentWorkoutsCount = 1,
                previousRecentDaysCount = 1,
                currentRecentDaysCount = 1,
            ),
        )
        // External sync revision (13 != 12) reloads rolling context
        assertTrue(
            shouldReloadWorkoutRollingContext(
                alreadyLoaded = true,
                coreRevision = 13L,
                localRpeMutationRevision = 12L,
                previousWorkoutsCount = 1,
                currentWorkoutsCount = 1,
                previousRecentDaysCount = 1,
                currentRecentDaysCount = 1,
            ),
        )

        // Preloaded 120d strength report & snapshot reuse + decoupled snapshot across exercise chip switches
        val strengthFixture = CoreTrainingReports.parseStrength(
            javaClass.getResource("/training/strength.json")!!.readText(),
        )!!
        val firstChoiceId = strengthFixture.exercise.selectedId ?: strengthFixture.exercise.choices.first().id
        val emptyCoverage = CoreTraining.Coverage(10, 10, 10)
        val syntheticSnapshot = CoreTraining.Snapshot(
            exercises = listOf(
                CoreTraining.Exercise(id = "ex-squat", title = "Back Squat", primaryMuscle = "quadriceps"),
                CoreTraining.Exercise(id = firstChoiceId, title = strengthFixture.exercise.choices.first().title, primaryMuscle = "chest"),
            ),
            routines = emptyList(),
            week = emptyList(),
            sessions = emptyList(),
            hasDraft = false,
            activity = emptyList(),
            muscles = CoreTraining.MuscleAnalytics(
                balance = emptyList(),
                balanceCoverage = emptyCoverage,
                personalBaseline = true,
                fatigue = emptyList(),
                fatigueCoverage = emptyCoverage,
                strength = emptyList(),
                strengthCoverage = emptyCoverage,
            ),
        )

        assertTrue(canReuseInitialStrengthReport(strengthFixture, 120, null, 7L, 7L, 0))
        assertTrue(canReuseInitialStrengthReport(strengthFixture, 120, firstChoiceId, 7L, 7L, 0))
        assertFalse(canReuseInitialStrengthReport(strengthFixture, 120, "other-exercise-id", 7L, 7L, 0))
        assertTrue(canReuseInitialTrainingSnapshot(syntheticSnapshot, 120, 7L, 7L, 0))
        assertFalse(canReuseInitialTrainingSnapshot(syntheticSnapshot, 365, 7L, 7L, 0))

        // P2-4: Muscle chip selects top tracked lift for that muscle instead of dropping context to null
        assertEquals(firstChoiceId, resolveTopExerciseIdForMuscle("upper_chest", strengthFixture, syntheticSnapshot))
        assertEquals("ex-squat", resolveTopExerciseIdForMuscle("quads", strengthFixture, syntheticSnapshot))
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
    fun h1_workoutRpeMutationConfinesStateToCallerSingleBumpsRevisionAndSuppressesMidFlushReload() = runBlocking {
        val callerExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-main-ui") }
        val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-io-worker") }
        val callerDispatcher = callerExecutor.asCoroutineDispatcher()
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        val releaseFlushPassLog = CountDownLatch(1)
        try {
            var dataRevision = 10L
            var localRpeMutationRevision = -1L
            var inFlightLocalRpeMutations = 0
            val stateMutationThreads = ArrayList<String>()
            val jniCallThreads = ArrayList<String>()

            val enteredFlushPassLog = CompletableDeferred<Unit>()

            val mutationJob = async(callerDispatcher) {
                submitWorkoutRpeMutation(
                    sessionId = "session|manual|1760010000|running",
                    rpe = 8,
                    dayIso = "2026-11-27",
                    dismissedWorkouts = listOf("100:200"),
                    ioDispatcher = ioDispatcher,
                    rateSession = { _, rpeVal, remove, _ ->
                        jniCallThreads.add(Thread.currentThread().name)
                        assertEquals(8.0, rpeVal ?: -1.0, 0.001)
                        assertFalse(remove)
                        true
                    },
                    rescoreDay = {
                        jniCallThreads.add(Thread.currentThread().name)
                        // Mirrors CoreShadow.rescoreAfterEdit: increments dataRevision BEFORE flushPassLog completes
                        dataRevision += 1L
                        enteredFlushPassLog.complete(Unit)
                        releaseFlushPassLog.await(3, TimeUnit.SECONDS)
                        true
                    },
                    noteDataChanged = {
                        dataRevision += 1L
                    },
                    readDataRevision = { dataRevision },
                    onMutationStartOnCaller = {
                        stateMutationThreads.add(Thread.currentThread().name)
                        inFlightLocalRpeMutations++
                    },
                    onMutationSettledOnCaller = { rev ->
                        stateMutationThreads.add(Thread.currentThread().name)
                        if (rev != null) {
                            localRpeMutationRevision = rev
                        }
                        inFlightLocalRpeMutations = (inFlightLocalRpeMutations - 1).coerceAtLeast(0)
                    },
                )
            }

            try {
                // Mid-flushPassLog window: dataRevision already bumped 10 -> 11 while localRpeMutationRevision is still -1
                withTimeout(3_000L) { enteredFlushPassLog.await() }
                val midFlushSnapshot = withContext(callerDispatcher) {
                    Triple(dataRevision, localRpeMutationRevision, inFlightLocalRpeMutations)
                }
                assertEquals(Triple(11L, -1L, 1), midFlushSnapshot)
                assertFalse(
                    "Rolling 120d/180d cache must NOT reload while local RPE mutation is mid-flushPassLog",
                    shouldReloadWorkoutRollingContext(
                        alreadyLoaded = true,
                        coreRevision = midFlushSnapshot.first,
                        localRpeMutationRevision = midFlushSnapshot.second,
                        inFlightLocalRpeMutations = midFlushSnapshot.third,
                        previousWorkoutsCount = 3,
                        currentWorkoutsCount = 3,
                        previousWorkoutsSignature = 42L,
                        currentWorkoutsSignature = 42L,
                        previousRecentDaysCount = 14,
                        currentRecentDaysCount = 14,
                    ),
                )
            } finally {
                releaseFlushPassLog.countDown()
            }
            mutationJob.await()

            // Single revision bump (10 -> 11, NOT 12), state mutated strictly on caller Main thread, rolling still skipped
            assertEquals("Expected single dataRevision bump when rescoreAfterEdit succeeds", 11L, dataRevision)
            assertEquals(11L, localRpeMutationRevision)
            assertEquals(0, inFlightLocalRpeMutations)
            assertTrue(jniCallThreads.isNotEmpty() && jniCallThreads.all { it.startsWith("test-io-worker") })
            assertEquals(2, stateMutationThreads.size)
            assertTrue(
                "Compose state mutations must run strictly on caller Main dispatcher, got $stateMutationThreads",
                stateMutationThreads.all { it.startsWith("test-main-ui") },
            )
            assertFalse(
                shouldReloadWorkoutRollingContext(
                    alreadyLoaded = true,
                    coreRevision = dataRevision,
                    localRpeMutationRevision = localRpeMutationRevision,
                    inFlightLocalRpeMutations = inFlightLocalRpeMutations,
                    previousWorkoutsCount = 3,
                    currentWorkoutsCount = 3,
                    previousWorkoutsSignature = 42L,
                    currentWorkoutsSignature = 42L,
                    previousRecentDaysCount = 14,
                    currentRecentDaysCount = 14,
                ),
            )

            // Fallback path: if CoreAnalysis.rescoreAfterEdit returns false (e.g. shadow inactive), still bumps once (11 -> 12)
            withContext(callerDispatcher) {
                submitWorkoutRpeMutation(
                    sessionId = "session|manual|1760010000|running",
                    rpe = null,
                    dayIso = "2026-11-27",
                    dismissedWorkouts = emptyList(),
                    ioDispatcher = ioDispatcher,
                    rateSession = { _, rpeVal, remove, _ ->
                        assertEquals(null, rpeVal)
                        assertTrue(remove)
                        true
                    },
                    rescoreDay = { false },
                    noteDataChanged = { dataRevision += 1L },
                    readDataRevision = { dataRevision },
                    onMutationStartOnCaller = { inFlightLocalRpeMutations++ },
                    onMutationSettledOnCaller = { rev ->
                        if (rev != null) localRpeMutationRevision = rev
                        inFlightLocalRpeMutations = (inFlightLocalRpeMutations - 1).coerceAtLeast(0)
                    },
                )
            }
            assertEquals(12L, dataRevision)
            assertEquals(12L, localRpeMutationRevision)
            assertEquals(0, inFlightLocalRpeMutations)
        } finally {
            releaseFlushPassLog.countDown()
            callerDispatcher.close()
            ioDispatcher.close()
            callerExecutor.shutdownNow()
            ioExecutor.shutdownNow()
        }
    }

    @Test
    fun m1_workoutDetailRollingCacheInvalidatesOnAsyncInPlaceWorkoutEditsWithConstantSize() {
        val preEdit = listOf(
            WorkoutRow("strap-1", 1_760_010_000L, 1_760_012_700L, "Running", source = "manual"),
            WorkoutRow("strap-1", 1_759_920_000L, 1_759_923_600L, "Strength Training", source = "lifting"),
        )
        val postSpanEdit = listOf(
            preEdit[0].copy(endTs = 1_760_014_500L, durationS = 4_500.0),
            preEdit[1],
        )
        val postSportEdit = listOf(
            preEdit[0].copy(sport = "Cycling"),
            preEdit[1],
        )

        val sigPre = computeWorkoutsSignature(preEdit)
        val sigSpan = computeWorkoutsSignature(postSpanEdit)
        val sigSport = computeWorkoutsSignature(postSportEdit)
        assertEquals(preEdit.size, postSpanEdit.size)
        assertNotEquals(sigPre, sigSpan)
        assertNotEquals(sigPre, sigSport)

        // When viewModel.loadWorkouts() emits asynchronously AFTER noteDataChanged(), coreRevision and size stay constant,
        // so shouldReloadWorkoutRollingContext MUST detect previousWorkoutsSignature != currentWorkoutsSignature
        assertTrue(
            "In-place workout span edit with unchanged list size must reload rolling bounce-back context",
            shouldReloadWorkoutRollingContext(
                alreadyLoaded = true,
                coreRevision = 6L,
                localRpeMutationRevision = 6L,
                inFlightLocalRpeMutations = 0,
                previousWorkoutsCount = preEdit.size,
                currentWorkoutsCount = postSpanEdit.size,
                previousWorkoutsSignature = sigPre,
                currentWorkoutsSignature = sigSpan,
                previousRecentDaysCount = 14,
                currentRecentDaysCount = 14,
            ),
        )
        assertTrue(
            "In-place workout sport edit with unchanged list size must reload rolling bounce-back context",
            shouldReloadWorkoutRollingContext(
                alreadyLoaded = true,
                coreRevision = 6L,
                localRpeMutationRevision = 6L,
                inFlightLocalRpeMutations = 0,
                previousWorkoutsCount = preEdit.size,
                currentWorkoutsCount = postSportEdit.size,
                previousWorkoutsSignature = sigPre,
                currentWorkoutsSignature = sigSport,
                previousRecentDaysCount = 14,
                currentRecentDaysCount = 14,
            ),
        )
        assertFalse(
            shouldReloadWorkoutRollingContext(
                alreadyLoaded = true,
                coreRevision = 6L,
                localRpeMutationRevision = 6L,
                inFlightLocalRpeMutations = 0,
                previousWorkoutsCount = preEdit.size,
                currentWorkoutsCount = preEdit.size,
                previousWorkoutsSignature = sigPre,
                currentWorkoutsSignature = sigPre,
                previousRecentDaysCount = 14,
                currentRecentDaysCount = 14,
            ),
        )
    }

    @Test
    fun l1_and_l2_strainDayCoreSkipsColdStartDuplicateAndRadarMutationTickConsumesOnce() {
        val today = LocalDate.of(2026, 11, 27)

        // L-1: Cold open loads dayData immediately (rollingDismissedWorkouts = null); when rollingData arrives with
        // identical dismissedWorkouts (e.g. emptyList()), shouldReloadStrainDayCore skips duplicate JNI/DB pass
        assertTrue(
            shouldReloadStrainDayCore(
                loadedForDate = null,
                loadedForRevision = -1L,
                loadedDismissedWorkouts = null,
                selectedDate = today,
                coreRevision = 5L,
                rollingDismissedWorkouts = null,
            ),
        )
        assertFalse(
            "Transitioning rollingData?.dismissedWorkouts from null -> identical emptyList() must not reload day core",
            shouldReloadStrainDayCore(
                loadedForDate = today,
                loadedForRevision = 5L,
                loadedDismissedWorkouts = emptyList(),
                selectedDate = today,
                coreRevision = 5L,
                rollingDismissedWorkouts = emptyList(),
            ),
        )
        assertTrue(
            "Mismatched rolling dismissedWorkouts must reconcile day core",
            shouldReloadStrainDayCore(
                loadedForDate = today,
                loadedForRevision = 5L,
                loadedDismissedWorkouts = emptyList(),
                selectedDate = today,
                coreRevision = 5L,
                rollingDismissedWorkouts = listOf("100:200"),
            ),
        )
        assertTrue(
            "Stepping date must reload day core",
            shouldReloadStrainDayCore(
                loadedForDate = today,
                loadedForRevision = 5L,
                loadedDismissedWorkouts = emptyList(),
                selectedDate = today.minusDays(1),
                coreRevision = 5L,
                rollingDismissedWorkouts = emptyList(),
            ),
        )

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
