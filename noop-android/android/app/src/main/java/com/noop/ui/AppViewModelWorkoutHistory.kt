package com.noop.ui

import com.noop.biohack.logicalDayNow
import com.noop.domain.GooseSessionClocks
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.strain.findIn
import com.noop.ui.strain.sessionMinutes
import com.noop.domain.WorkoutEditing
import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import com.noop.ui.strain.retrySessionWritebacks
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import androidx.lifecycle.viewModelScope
import com.noop.data.WhoopRepository
import com.noop.data.WorkoutRow
import com.noop.domain.UnitFormatter
import com.noop.ingest.ActivityFileImporter
import com.noop.ingest.LiftingImporter
import com.noop.notif.ScheduledReportNotifier
import com.noop.notif.ScheduledReportPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import com.noop.core.runCatchingCancellable
import com.noop.prefs.UnitPrefs

// MARK: - Workouts screen (load + manual edit · relabel · dismiss · delete) (#107)
//
// The screen observes [workouts]; every mutation re-loads it so the list reflects the new state
// immediately. Loads ALL sources — strap (imported + manual), Apple Health / Health Connect, and
// grandfathered DETECTED bouts under "<deviceId>-noop" — then filters out dismissed detected bouts
// so legacy history remains visible and removable. Mirrors macOS
// Repository.workoutRows.

/** The permission sheet returns via resume. Also retry after process death and a fresh opt-in. */
private fun Application.workoutResumes() = callbackFlow<Unit> {
    val listener = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(activity: Activity) { trySend(Unit) }
        override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }
    registerActivityLifecycleCallbacks(listener)
    trySend(Unit)
    awaitClose { unregisterActivityLifecycleCallbacks(listener) }
}

internal fun AppViewModel.observeWorkoutHistory() {
    viewModelScope.launch {
        combine(noopApp.workoutResumes(), hcWriteback) { _, enabled -> enabled }
            .collect { enabled -> if (enabled) retrySessionWritebacks() }
    }
    // The saved sessions are read when the app starts and again whenever the store changes. The first pass waits for
    // the view model to be built: this runs from its `init`.
    viewModelScope.launch {
        kotlinx.coroutines.yield()
        com.noop.core.CoreReaderState.dataRevision.collect {
            try {
                workoutReadLock.withLock { refreshWorkoutRows() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                com.noop.core.ActivitySuggestions.from(appContext).reportRefreshFailure()
            }
        }
    }
    viewModelScope.launch {
        val suggestions = com.noop.core.ActivitySuggestions.from(appContext)
        launch {
            combine(recentDays, com.noop.core.activityReaderScopes) { _, _ -> Unit }
                .collect { suggestions.reload() }
        }
        suggestions.workoutRevision.collect { revision ->
            if (revision > 0) try {
                workoutReadLock.withLock { refreshWorkoutRows() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                suggestions.reportRefreshFailure()
            }
        }
    }
}

internal fun AppViewModel.loadWorkoutsImpl() {
    viewModelScope.launch { workoutReadLock.withLock { refreshWorkoutRows() } }
}

internal suspend fun AppViewModel.readWorkoutHistoryImpl(): List<WorkoutRow> {
    if (com.noop.ui.today.GooseSampleSandbox.isSampleActive(appContext)) {
        return sampleSandbox.fixture(anchorDate = logicalDayNow()).workouts
    }
    return (if (coreReadsReady()) coreWorkouts() else null) ?: roomWorkouts(storedWorkouts())
}

/** A restored entry can predate the loaded history. Keep the lookup in its own session. */
internal suspend fun AppViewModel.workoutCandidates(route: GooseRoute.Workout): List<WorkoutRow> {
    if (com.noop.ui.today.GooseSampleSandbox.isSampleActive(appContext)) return readWorkoutHistory()
    val rows = repo.workouts(route.deviceId, route.startTs, route.startTs, Int.MAX_VALUE)
    return if (route.deviceId == route.source && route.findIn(rows) == null) readWorkoutHistory() else rows
}

private suspend fun AppViewModel.refreshWorkoutRows() {
    val sorted = readWorkoutHistory()
    _workouts.value = sorted
    // Post-workout summary (#517) — opt-in, default OFF. The newest session (by start) drives a
    // one-shot Effort + duration + avg-HR notification when it's strictly newer than the last one
    // summarised, so a re-sync of the same backlog never re-fires. Honest timing: a strap-only
    // workout only surfaces on the next history offload, so the copy says "after your strap synced".
    if (!noopApp.isSampleProcess && !sampleSandbox.state.value.active) sorted.firstOrNull()?.let { maybeNotifyWorkout(it) }
}

/** Room's and the core's workout lists side by side for the Lab check; null without a core. */
internal suspend fun AppViewModel.compareWorkoutsWithCoreImpl(): List<com.noop.core.CoreWorkoutRows.Deviation>? {
    val core = coreWorkouts() ?: return null
    // Only the comparison needs the former sample-count fill. A displayed row must not
    // present an estimate based on a sample count as a stored average.
    val (cardio, lifting) = storedWorkouts()
    val comparison = roomWorkouts(repo.fillWorkoutHrFromStrap(cardio, strapDeviceId = deviceId) to lifting)
    return com.noop.core.CoreWorkoutRows.compare(comparison, core)
}

/**
 * The shared core's workout list, each row keyed back onto the Room row it mirrors (device id and GPS route), so
 * delete, dismiss and the HR lookups find it; null without a core.
 */
private suspend fun AppViewModel.coreWorkouts(): List<WorkoutRow>? {
    val core = withContext(Dispatchers.IO) {
        com.noop.core.CoreWorkoutRows.rows(4000, com.noop.prefs.dismissedTrainingWorkouts(appContext))
    } ?: return null
    return com.noop.core.CoreWorkoutRows.withRoomKeys(core, storedWorkouts().let { it.first + it.second })
}

/** Room's stored workout rows across every namespace the Workouts list reads (cardio to lifting), before any HR fill or dedup. */
private suspend fun AppViewModel.storedWorkouts(): Pair<List<WorkoutRow>, List<WorkoutRow>> {
    val now = GooseSessionClocks.current().nowSec()
    // #28: read across the strap-id + "my-whoop" union (like HR/sleep), so a re-added/newly-paired
    // strap whose workouts live under "my-whoop" isn't shown an empty Workouts screen.
    val whoop = repo.workoutsUnion(deviceId, 0L, now)
    val apple = repo.workouts("apple-health", 0L, now) +
        repo.workouts("health-connect", 0L, now)
    val detected = repo.detectedWorkoutsUnion(deviceId, 0L, now)
    // Imported lifting sessions (Hevy / Liftosaur) carry a volume-load note but no HR — they're
    // a strength-volume estimate, not cardio. Kept OUT of the strap HR-fill below so we never
    // fabricate a heart rate the lift never measured.
    val lifting = repo.workouts(LiftingImporter.SOURCE_ID, 0L, now)
    // #29: imported activity FILES (FIT / GPX / TCX) live under their own "activity-file" source, so
    // without reading it a successful file import never appears in the Workouts list (Data Sources
    // counts it, the load didn't). They're cardio (often GPS + HR), so they go through the strap
    // HR-fill below like the imported Apple sessions — a GPX with no HR borrows the strap's, while a
    // FIT that already carries HR is untouched (fill only fills nulls).
    val activityFiles = repo.workouts(ActivityFileImporter.SOURCE_ID, 0L, now)
    return Pair(whoop + apple + detected + activityFiles, lifting)
}

/** Keep stored figures intact on fallback. Workout detail resolves any missing average by active-minute coverage. */
private suspend fun AppViewModel.roomWorkouts(stored: Pair<List<WorkoutRow>, List<WorkoutRow>>): List<WorkoutRow> {
    val markers = repo.dismissedDetectedUnion(deviceId)
    // #687: collapse the SAME activity tracked live under the strap AND imported from Health
    // Connect / Apple Health into one richer entry — they sit under different sources so without
    // this they show as two sessions. Dedup runs on the dismissed-filtered set, before the sort.
    val filteredRows = WorkoutEditing.filterDismissed(stored.first + stored.second, markers)
    // Workouts & GPS test mode: when on, run the dedup twin which returns the BYTE-IDENTICAL kept list
    // plus a trace line per collapsed cross-source pair, tagged .workouts. Zero-cost when off (the gate
    // is one SharedPreferences bool read), and the kept list equals dedupCrossSource exactly, so the
    // workout list the screen shows is unchanged. Mirrors the macOS Repository.workoutRows wiring.
    val deduped = if (com.noop.testcentre.TestCentre.from(appContext)
            .active(com.noop.testcentre.TestDomain.WORKOUTS)
    ) {
        val (kept, trace) = WorkoutEditing.dedupCrossSourceTrace(filteredRows)
        for (line in trace) ble.externalLog(line, com.noop.testcentre.TestDomain.WORKOUTS)
        kept
    } else {
        WorkoutEditing.dedupCrossSource(filteredRows)
    }
    return deduped.sortedByDescending { it.startTs }
}

/** Seed the post-workout notification frontier to the newest existing workout WITHOUT notifying, so
 *  enabling the toggle doesn't immediately fire a summary for a session already in history (#517).
 *  Called from the Settings toggle. Reads the already-loaded list; only advances the marker forward. */
internal fun AppViewModel.seedWorkoutReportFrontierImpl() {
    ScheduledReportNotifier.seedWorkoutFrontier(appContext, _workouts.value.maxOfOrNull { it.startTs })
}

/** Build the opt-in post-workout summary copy from [row] (Effort on the user's scale, duration, avg HR)
 *  and hand it to the notifier, which applies the strictly-newer gate. avgHr is omitted when absent —
 *  never invented. No-op when the toggle is off (gated inside the notifier). */
private fun AppViewModel.maybeNotifyWorkout(row: WorkoutRow) {
    // Effort is the workout's stored 0–100 strain, shown on the user's chosen scale (0–100 or 0–21).
    // A session with no scored strain still gets a summary (duration + HR), but without an Effort line.
    val scale = UnitPrefs.effortScale(appContext)
    val durMin = row.sessionMinutes().roundToInt()
    val (title, body) = if (row.strain != null) {
        ScheduledReportPolicy.workoutCopy(
            sportLabel = WorkoutEditing.displaySport(row.sport),
            effortDisplay = UnitFormatter.effortDisplay(row.strain, scale),
            effortMaxLabel = UnitFormatter.effortScaleMax(scale),
            durationLabel = ScheduledReportPolicy.durationLabel(durMin),
            avgHr = row.avgHr,
        )
    } else {
        // No strain: a leaner summary that still tells the user the session landed.
        val pieces = buildList {
            add(ScheduledReportPolicy.durationLabel(durMin))
            row.avgHr?.let { add("avg $it bpm") }
        }
        "Workout logged: ${WorkoutEditing.displaySport(row.sport)}" to
            (pieces.joinToString(" · ") + ". Summarised after your strap synced.")
    }
    ScheduledReportNotifier.onWorkout(appContext, row.startTs, title, body)
}

// MARK: - Workout detail reads (#410) — suspend helpers, additive

internal suspend fun AppViewModel.workoutHrBucketsImpl(
    from: Long,
    to: Long,
    source: String,
    rowDeviceId: String,
): List<com.noop.data.HrBucket> =
    runCatchingCancellable { repo.workoutBuckets(from, to, source, rowDeviceId, deviceId) }.getOrDefault(emptyList())

/** Mirror WorkoutPhysiology's recording source and resolution. The store query includes its upper bound. */
internal suspend fun WhoopRepository.workoutBuckets(
    from: Long, to: Long, source: String, rowDeviceId: String, activeStrapId: String,
): List<com.noop.data.HrBucket> {
    if (to <= from) return emptyList()
    val tracker = source.takeIf { it.startsWith("native-training:") }?.substringAfter(':')
    val ids = when {
        !tracker.isNullOrBlank() -> listOf(tracker)
        source == "manual" && rowDeviceId.isNotEmpty() -> listOf(rowDeviceId)
        source.equals("oura-api", ignoreCase = true) -> importedSourceIds(activeStrapId) + "oura-api"
        else -> WhoopRepository.workoutHrDeviceIds(source, rowDeviceId, activeStrapId)
    }
    return hrBucketsFor(ids, from, to - 1, ((to - from) / 120).coerceIn(15L, 300L))
}

/** HRR for one workout (#516), derived from a narrow workout-end + post-workout HR read. The pure
 *  engine owns the intensity and coverage gates, so a disconnect after exercise returns null rather
 *  than an interpolated value. Mirrors macOS Repository.workoutHeartRateRecovery. */
internal suspend fun AppViewModel.workoutHeartRateRecoveryImpl(
    from: Long,
    to: Long,
    source: String,
    rowDeviceId: String,
): com.noop.analytics.HeartRateRecovery.Result? {
    if (to <= from) return null
    val readFrom = maxOf(from, to - com.noop.analytics.HeartRateRecovery.eligibilityLookbackSeconds)
    val readTo = to + 5 * 60 + com.noop.analytics.HeartRateRecovery.measurementToleranceSeconds
    // #856: the same resolved ids as the chart, zones and Avg HR — the fourth surface on this card.
    // The recovery window extends PAST the bout, but the strap that recorded it is still the one on
    // the wrist a few minutes later, so a detected bout reads its own strap here too.
    val ids = WhoopRepository.workoutHrDeviceIds(source, rowDeviceId, deviceId)
    val samples = runCatchingCancellable {
        repo.hrSamplesFor(ids, readFrom, readTo, limit = 2_000)
    }.getOrDefault(emptyList())
    return com.noop.analytics.HeartRateRecovery.calculate(
        samples = samples,
        workoutStart = from,
        workoutEnd = to,
        maxHr = profileStore.hrMax?.toDouble() ?: return null,
    )
}

/** Steps over a manual-workout window `[from, to]` from the strap's own `step_motion_counter@57`
 *  (#398): the shared wrap-aware `StepsCounter` delta-sum, then the per-user `stepTicksPerStep`
 *  calibration the daily total applies (#139, floor 0.5). null when no strap counter covers the window
 *  — a WHOOP 4.0 (no @57 counter) or an MG/5.0 that hasn't offloaded the window yet. Mirrors Swift
 *  `Repository.strapStepTicks` + the WorkoutDetailView scaling; the phone-pedometer fallback iOS adds is
 *  not available on Android (no cheap windowed step source), so a 4.0 window simply shows no steps. */
internal suspend fun AppViewModel.workoutStepsImpl(from: Long, to: Long): Int? {
    if (to <= from) return null
    val samples = runCatchingCancellable { repo.stepSamples(deviceId, from, to) }.getOrDefault(emptyList())
    val ticks = com.noop.analytics.StepsCounter.stepsInWindow(samples) ?: return null
    val scaled = (ticks.toDouble() / maxOf(profileStore.stepTicksPerStep, 0.5)).roundToInt()
    return if (scaled > 0) scaled else null
}
