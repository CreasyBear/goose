package com.noop.ui

import com.noop.biohack.pk.GooseSeriesStats
import com.noop.biohack.format.GooseFormatter
import com.noop.core.CoreRecord
import com.noop.core.runCatchingCancellable
import com.noop.domain.GooseSessionClocks
import com.noop.domain.WorkoutEditing
import androidx.lifecycle.viewModelScope
import com.noop.analytics.RouteMath
import com.noop.analytics.Sport
import com.noop.analytics.StrainScorer
import com.noop.analytics.WorkoutSport
import com.noop.location.GpsSession
import com.noop.location.RoutePointStore
import com.noop.ble.WhoopConnectionService
import com.noop.data.HrSample
import com.noop.data.WorkoutRow
import com.noop.ingest.HealthConnectWriter
import java.time.Instant
import java.time.LocalTime
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.ui.AppViewModel.ActiveWorkout
import org.json.JSONArray
import org.json.JSONObject

/**
 * How often the core gets what was recorded since the last time. It keeps the running workout, so this is the most a kill
 * of the app can cost.
 */
private const val KEEP_WORKOUT_EVERY_MS = 15_000L

// MARK: - Manual workout tracking
//
// Lets a user start/stop a workout themselves rather than relying on auto-detection (a top request).
// This holds what the page draws. The record is the core's (`workout.saveRunning`, `workout.finish`): it keeps the clock,
// works out the figures of the finished workout and saves it.
// Backing state ([ActiveWorkout], [_activeWorkout], [gpsJob], etc.) is
// declared ABOVE the first init block so synchronous initial StateFlow emissions never see null.

internal fun AppViewModel.invalidateRecoveryStop(row: WorkoutRow) {
    val stop = _trackedRecoveryStop.value ?: return
    if (stop.deviceId == row.deviceId && stop.startTs == row.startTs && stop.sport == row.sport) {
        _trackedRecoveryStop.value = null
    }
}

/** Consume the one-shot (called by LiveScreen on appear). Returns true exactly once per raise, and ONLY
 *  while a workout is actually active, so a stale flag can never open an empty overlay. */
internal fun AppViewModel.consumeActiveWorkoutRequestImpl(): Boolean {
    if (!_presentActiveWorkout.value) return false
    _presentActiveWorkout.value = false
    return _activeWorkout.value != null
}

/** Emit one Workouts & GPS test-mode line tagged .workouts iff the mode is on. The cheap
 *  TestCentre.active(WORKOUTS) gate is read here, so nothing is built when the mode is off. The line
 *  is built lazily by the caller (already a short String, no heavy work). Diagnostic only. */
private fun AppViewModel.emitWorkoutsTrace(build: () -> String) {
    if (com.noop.testcentre.TestCentre.from(appContext)
            .active(com.noop.testcentre.TestDomain.WORKOUTS)
    ) {
        ble.externalLog(build(), com.noop.testcentre.TestDomain.WORKOUTS)
    }
}

/** Begin a workout for [sport]; start GPS route tracking when [gpsEnabled]. Single buzz confirms. */
internal fun AppViewModel.startWorkoutImpl(sport: Sport, gpsEnabled: Boolean,
                 targetZone: Int?) {
    if (noopApp.isSampleProcess || sampleSandbox.state.value.active) return
    if (_activeWorkout.value != null) return
    _lastWorkout.value = null
    _endNotice.value = null
    val startMs = GooseSessionClocks.current().nowMs()
    _trackedRecoveryStop.value?.let { stop ->
        if (startMs / 1000L <= stop.endTs + 65L) _trackedRecoveryStop.value = null
    }
    recoveryRecordingDevice = activeStrapId
    val started = ActiveWorkout(startMs = startMs, sport = sport, gpsEnabled = gpsEnabled,
                                targetZone = targetZone?.takeIf { it in 1..5 }, deviceId = deviceId)
    _activeWorkout.value = started
    NoopPrefs.setRunningWorkoutTargetZone(appContext, started.targetZone)
    keptReadings = 0
    // Raw-motion donation, if the wearer opted in and ticked THIS sport. The core answers null otherwise.
    runCatching {
        if (NoopPrefs.rawDataDonationEnabled(appContext)) RawDonationRecorder.begin(sport.name, context = appContext)
    }
    buzz(1, HapticPrefs.WORKOUT)
    startWorkoutVoice()
    // Workouts & GPS test mode (Test Centre): one session-start line tagged .workouts. Zero-cost when off.
    emitWorkoutsTrace {
        com.noop.analytics.WorkoutsTrace.sessionLine(
            event = "start", sportKey = WorkoutEditing.traceSportKey(sport.name), hrSamples = 0,
        )
    }
    if (gpsEnabled) {
        // Hand the route to the process-level session and make sure the foreground service is up to
        // collect it — even if the user hasn't opted into background connection, the route must keep
        // tracking with the screen off (#215). Then mirror the shared route back into the UI state.
        GpsSession.start(startMs, sport.name)
        WhoopConnectionService.start(appContext)
        observeGpsSession()
    }
    viewModelScope.launch { keepRunningWorkout(started)?.let { startRefused(started, it) } }
}

/**
 * The core still holds another running workout, so this one could not be kept and would be lost: it is taken back, and the
 * page says why. Any other failure leaves it running; it is handed over again every [KEEP_WORKOUT_EVERY_MS].
 */
private fun AppViewModel.startRefused(started: ActiveWorkout, refused: Throwable) {
    val reason = (refused as? CoreRecord.Refused)?.reason
    if (reason != "anotherRunning" && reason != "unreadable") return
    if (_activeWorkout.value?.startMs != started.startMs) return
    workoutVoice.stop(); workoutVoice.clearWarning(); RawDonationRecorder.discard(ble)
    leaveActiveWorkout(stopRoute = started.gpsEnabled)
    _endNotice.value = CoreRecord.sentence(CoreRecord.Kind.WORKOUT, refused)
    _unreadableWorkout.value = reason == "unreadable"
    if (reason == "anotherRunning") rehydrateActiveWorkout()
}

private fun AppViewModel.workoutVoiceSnapshot(w: ActiveWorkout, nowMs: Long): WorkoutVoice.Snapshot {
    val elapsed = ActiveWorkoutClock.activeElapsedSeconds(w.startMs, w.pausedAtMs, w.pausedDurationMs, nowMs).toInt()
    val hasRoute = w.gpsEnabled && w.track.size > 1
    // Only a heart rate that is still live, so a dropout is never spoken as a number.
    val bpm = if (w.pausedAtMs == null) liveBpmNow() else null
    // The workout's zones from the core, the ones the live page draws. Below zone 1 is 0; without zones there is no number.
    val zone = bpm?.let { rate -> workoutZones(w)?.let { it.zoneNumber(rate.toDouble()) ?: 0 } }
    return WorkoutVoice.Snapshot(elapsed, if (hasRoute) w.distanceM else null, hasRoute && w.paceSecPerKm != null,
                                 w.pausedAtMs != null, w.paceSecPerKm?.takeIf { it > 0 }?.let { 1000.0 / it }, bpm,
                                 w.sport.name, w.gpsEnabled, zone, w.targetZone)
}

/** The core's zones of the workout [w] (cached there). Blocking. */
internal fun workoutZones(w: ActiveWorkout): com.noop.core.CoreHeartZones.Zones? =
    runCatching { com.noop.core.CoreHeartZones.forWorkout(w.startMs / 1000L) }.getOrNull()

/** Runs the voice each second while a workout is active; it primes first so nothing old is spoken. */
internal fun AppViewModel.startWorkoutVoice() {
    voiceJob?.cancel()
    val first = _activeWorkout.value ?: return
    voiceJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.Default) {
        workoutVoice.begin(workoutVoiceSnapshot(first, GooseSessionClocks.current().nowMs()))
        while (true) {
            kotlinx.coroutines.delay(1_000)
            val w = _activeWorkout.value ?: break
            val now = GooseSessionClocks.current().nowMs()
            if (now - keptAtMs >= KEEP_WORKOUT_EVERY_MS) keepRunningWorkout(w)
            workoutVoice.tick(workoutVoiceSnapshot(w, now))
            runCatching {
                RawDonationRecorder.tick((now - w.startMs) / 1000.0,
                                         ble, live.value.connected)
            }
            // GPS auto-pause, decided in the core as on iOS; a manual pause never resumes by itself.
            when (workoutVoice.autoPauseAction(w.sport.name, w.gpsEnabled, w.pausedAtMs != null, w.autoPaused)) {
                "pause" -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { setWorkoutPaused(true, automatically = true) }
                "resume" -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { setWorkoutPaused(false, automatically = true) }
            }
        }
    }
}

/**
 * Hands the core the running workout: its pauses, its route, and the readings it does not have yet. The same again changes
 * nothing, so a call that failed is made good by the next one. Null when it is kept, else why it is not.
 */
internal suspend fun AppViewModel.keepRunningWorkout(w: ActiveWorkout): Throwable? = runningWorkoutLock.withLock {
    // The core takes the ten limits with the first hand-over and counts the time in each zone from then on.
    val zones = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { workoutZones(w) }?.zones
    val args = JSONObject().put("start", w.startMs / 1000.0).put("sport", w.sport.name)
        .put("pauses", JSONArray(w.pauses.map { pause ->
            JSONObject().put("startUnixSeconds", pause.startMs / 1000.0)
                .apply { pause.endMs?.let { put("endUnixSeconds", it / 1000.0) } }
        }))
        .put("readings", JSONArray(w.samples.drop(keptReadings).map {
            JSONObject().put("at", (it.recvMs ?: (it.ts * 1000L)) / 1000.0).put("bpm", it.bpm)
        }))
    w.deviceId?.let { args.put("deviceId", it) }
    if (zones != null) {
        args.put("zoneLowerBPM", JSONArray(zones.map { it.lower })).put("zoneUpperBPM", JSONArray(zones.map { it.upper }))
    }
    if (w.distanceM > 0) args.put("distanceM", w.distanceM)
    if (w.track.size >= 2) args.put("route", RouteMath.encode(w.track))
    keptAtMs = GooseSessionClocks.current().nowMs()
    val refused = runCatchingCancellable { CoreRecord.ask("workout.saveRunning", args) }.exceptionOrNull()
    if (refused == null) keptReadings = maxOf(keptReadings, w.samples.size)
    refused
}

/** Mirror the process-level [GpsSession] route into [_activeWorkout] while the ViewModel is alive.
 *  Re-attachable: also used by [rehydrateActiveWorkout] after a VM/process restart. */
private fun AppViewModel.observeGpsSession() {
    gpsJob?.cancel()
    gpsJob = viewModelScope.launch {
        GpsSession.state.collect { s ->
            val w = _activeWorkout.value ?: return@collect
            _activeWorkout.value = w.copy(track = s.track, distanceM = s.distanceM, paceSecPerKm = s.paceSecPerKm)
        }
    }
}

/**
 * Brings back the workout that was running when the app was closed, from the core's record: its start, its pauses and every
 * reading with its time. A route goes on when the location service still records it (#215); otherwise it ends where the app
 * was closed, and the page says so. A workout that is already on the page stays.
 */
internal fun AppViewModel.rehydrateActiveWorkout() {
    if (noopApp.isSampleProcess || sampleSandbox.state.value.active) return
    viewModelScope.launch {
        val kept = runCatchingCancellable { CoreRecord.ask("workout.readRunning") }
        val gps = GpsSession.state.value
        if (_activeWorkout.value != null) return@launch
        kept.exceptionOrNull()?.let {
            if ((it as? CoreRecord.Refused)?.reason == "unreadable") {
                _unreadableWorkout.value = true
                _endNotice.value = CoreRecord.sentence(CoreRecord.Kind.WORKOUT, it)
            }
        }
        val running = kept.getOrNull()?.let { runningWorkout(it) }
            ?: gps.takeIf { it.active }?.let {
                ActiveWorkout(startMs = it.startMs, sport = sportNamed(it.sportName), gpsEnabled = true, deviceId = deviceId,
                              pauses = listOfNotNull(it.pausedAtMs?.let { at -> AppViewModel.WorkoutPause(at) }))
            } ?: return@launch
        val routeGoesOn = gps.active && gps.startMs == running.startMs
        _activeWorkout.value = running.copy(
            gpsEnabled = routeGoesOn, targetZone = NoopPrefs.runningWorkoutTargetZone(appContext),
            track = if (routeGoesOn) gps.track else running.track,
            distanceM = if (routeGoesOn) gps.distanceM else running.distanceM,
            paceSecPerKm = gps.paceSecPerKm.takeIf { routeGoesOn },
        )
        keptReadings = running.samples.size
        if (routeGoesOn) observeGpsSession()
        else if (running.track.size >= 2) _endNotice.value = "The app was closed during this workout. Its route ends there."
        startWorkoutVoice()
    }
}

private fun sportNamed(name: String): Sport =
    WorkoutSport.all.firstOrNull { it.name == name } ?: WorkoutSport.default.copy(name = name)

/** The answer of `workout.readRunning`, as the page draws it. */
private fun AppViewModel.runningWorkout(json: JSONObject): ActiveWorkout? {
    val startMs = json.optDouble("start", 0.0).let { Math.round(it * 1000.0) }
    if (startMs <= 0L) return null
    fun <T> list(key: String, read: (JSONObject) -> T): List<T> =
        json.optJSONArray(key)?.let { a -> (0 until a.length()).map { read(a.getJSONObject(it)) } }.orEmpty()
    fun ms(from: JSONObject, key: String) = Math.round(from.getDouble(key) * 1000.0)
    val owner = json.optString("deviceId").ifEmpty { deviceId }
    val samples = list("readings") { ms(it, "at").let { at -> HrSample(deviceId = owner, ts = at / 1000L, bpm = it.getInt("bpm"), recvMs = at) } }
    val track = if (json.isNull("route")) emptyList() else RouteMath.decode(json.optString("route"))
    return ActiveWorkout(
        startMs = startMs, sport = sportNamed(json.optString("sport")), gpsEnabled = false, deviceId = owner,
        samples = samples, avgHr = GooseSeriesStats.mean(samples.map { it.bpm.toDouble() })?.roundToInt() ?: 0,
        peakHr = samples.maxOfOrNull { it.bpm } ?: 0, liveStrain = liveStrain(samples),
        pauses = list("pauses") {
            AppViewModel.WorkoutPause(ms(it, "startUnixSeconds"), if (it.has("endUnixSeconds") && !it.isNull("endUnixSeconds")) ms(it, "endUnixSeconds") else null)
        },
        track = track, distanceM = maxOf(json.optDouble("distanceM", 0.0), RouteMath.totalMeters(track)),
    )
}

/** The running estimate under the clock. The figure of the finished workout is the core's. */
private fun AppViewModel.liveStrain(samples: List<HrSample>): Double? = StrainScorer.strain(
    samples, maxHR = profileStore.hrMax?.toDouble(), restingHR = _today.value?.restingHr?.toDouble(),
    lowIntensity = com.noop.analytics.EffortScore.LowIntensity.Counted)

internal fun AppViewModel.toggleWorkoutPauseImpl() = setWorkoutPaused(_activeWorkout.value?.pausedAtMs == null, automatically = false)

/** Pauses or resumes; [automatically] marks an auto-pause, which only moving again (or the wearer) undoes. */
private fun AppViewModel.setWorkoutPaused(pause: Boolean, automatically: Boolean) {
    val w = _activeWorkout.value ?: return
    if (w.endedAtMs != null) return // finished: only its save is left
    if (pause == (w.pausedAtMs != null)) return
    val now = GooseSessionClocks.current().nowMs()
    val updated = if (pause) {
        if (w.gpsEnabled) GpsSession.pause()
        workoutVoice.paused()
        w.copy(pauses = w.pauses + AppViewModel.WorkoutPause(now), autoPaused = automatically)
    } else {
        if (w.gpsEnabled) GpsSession.resume()
        workoutVoice.resumed()
        w.copy(pauses = w.pauses.dropLast(1) + w.pauses.last().copy(endMs = now), autoPaused = false)
    }
    _activeWorkout.value = updated
    viewModelScope.launch { keepRunningWorkout(updated) }
}

/** Discards the running workout. It leaves the page once the core has let go of it, so it cannot come back at the next launch. */
internal fun AppViewModel.discardWorkoutImpl() {
    val w = _activeWorkout.value
    if (w == null && !_unreadableWorkout.value) return
    viewModelScope.launch {
        if (runCatchingCancellable { CoreRecord.ask("workout.discardRunning") }.isFailure) {
            _endNotice.value = "The workout was not discarded. Try again."
            return@launch
        }
        _unreadableWorkout.value = false
        _endNotice.value = null
        workoutVoice.stop(); workoutVoice.clearWarning(); RawDonationRecorder.discard(ble)
        leaveActiveWorkout(stopRoute = w?.gpsEnabled == true)
        _lastWorkout.value = null
    }
}

/** Takes the workout off the page. What was recorded of it is stored, discarded or was never taken by then. */
private fun AppViewModel.leaveActiveWorkout(stopRoute: Boolean) {
    recoveryRecordingDevice = null
    _activeWorkout.value = null
    _endQuestion.value = null
    voiceJob?.cancel(); voiceJob = null
    gpsJob?.cancel(); gpsJob = null
    NoopPrefs.setRunningWorkoutTargetZone(appContext, null)
    if (stopRoute) {
        GpsSession.stop()
        if (!NoopPrefs.backgroundConnection(appContext)) WhoopConnectionService.stop(appContext)
    }
}

/**
 * Finish: the route and the clock stop here, and the core saves the workout. It asks about one of under a minute; the page
 * passes the question on, and a second tap keeps it.
 */
internal fun AppViewModel.endWorkoutImpl(): Boolean {
    val running = _activeWorkout.value ?: return false
    if (savingWorkout) return true
    // Finish tapped again after a refused save: the session is already closed, so only the write is left.
    if (running.endedAtMs != null) return saveEndedWorkout(running)
    // Leaves a pending donation when a window recorded; sending is a separate press on the page.
    runCatching {
        RawDonationRecorder.finish(appContext, ble,
                                   if (live.value.whoop5Detected) "whoop5" else "whoop4", null)
    }
    val w = running
    val endMs = GooseSessionClocks.current().nowMs()
    voiceJob?.cancel(); voiceJob = null
    workoutVoice.clearWarning()
    run {
        // The spoken recap, as iOS's `WorkoutVoiceCoach.ended`: active time, the route and the average heart rate.
        val activeSeconds = ActiveWorkoutClock.activeElapsedSeconds(w.startMs, w.pausedAtMs, w.pausedDurationMs, endMs)
        val dist = if (w.gpsEnabled) RouteMath.totalMeters(w.track) else null
        workoutVoice.ended(activeSeconds.toInt(), dist, w.sport.name, w.avgHr.takeIf { it > 0 })
    }
    gpsJob?.cancel(); gpsJob = null
    // The process-level session is authoritative for the route: it kept accumulating even if this
    // ViewModel was cleared mid-ride (screen off), so [w.track] may be stale. Stop it and take its
    // final track. A non-GPS workout has nothing in the session, so fall back to the local track. (#215)
    val (track, routePoints) = if (w.gpsEnabled) GpsSession.stopWithPoints() else w.track to emptyList()
    val distanceM = if (w.gpsEnabled) RouteMath.totalMeters(track) else w.distanceM
    // If we promoted the foreground service ONLY to keep GPS tracking alive (the user hasn't opted
    // into the background connection), drop it now the route is finished — otherwise a lingering
    // "Connected" notification would outlive the workout. With background-connection on, leave it
    // up. Done here (before the discard early-return) so an empty GPS session tears down too. (#215)
    if (w.gpsEnabled && !NoopPrefs.backgroundConnection(appContext)) {
        WhoopConnectionService.stop(appContext)
    }
    // Held from here on, so it stays at this length until the store has it, also when the app is closed before that.
    val ended = w.copy(
        track = track, distanceM = distanceM, routePoints = routePoints, gpsEnabled = false, endedAtMs = endMs,
        pauses = if (w.pausedAtMs == null) w.pauses + AppViewModel.WorkoutPause(endMs) else w.pauses, autoPaused = false,
    )
    _activeWorkout.value = ended
    return saveEndedWorkout(ended, unpausedStop = w.pausedAtMs == null)
}

/**
 * Ends the held workout at [minutes] after midnight, the first time the clock showed that after the start. The start's own
 * minute is the start, which the core refuses. The time is not kept on the workout, so after a refusal the next Finish asks
 * again.
 */
internal fun AppViewModel.endWorkoutAtImpl(minutes: Int): Boolean {
    val held = _activeWorkout.value ?: return false
    _endQuestion.value = null
    if (savingWorkout || held.endedAtMs == null || minutes !in 0 until 1_440) return false
    val start = Instant.ofEpochMilli(held.startMs).atZone(GooseSessionClocks.current().zone).truncatedTo(ChronoUnit.MINUTES)
    val sameDay = start.with(LocalTime.of(minutes / 60, minutes % 60))
    val end = if (sameDay.isBefore(start)) sameDay.plusDays(1) else sameDay
    return saveEndedWorkout(held.copy(endedAtMs = end.toInstant().toEpochMilli()))
}

/** What to ask after the core found [w] too long to end now. It opens on the last reading inside the core's own limit. */
private fun endQuestionFor(w: ActiveWorkout, refused: CoreRecord.Refused): AppViewModel.EndQuestion {
    val reading = GooseSessionClocks.current().capture()
    val zone = reading.zone
    val start = w.startMs / 1000L
    // The core's limit; an answer without one leaves the last reading as it is.
    val limit = refused.answer?.takeIf { it.has("maxSeconds") }?.let { start + it.getLong("maxSeconds") }
    val offered = w.samples.map { (it.recvMs ?: (it.ts * 1000L)) / 1000L }.lastOrNull { limit == null || it <= limit - 60 } ?: start
    val clock = Instant.ofEpochSecond(offered).atZone(zone)
    val started = GooseFormatter.dateTime(start, zone, reading.logicalDay)
    return AppViewModel.EndQuestion(
        "${CoreRecord.sentence(CoreRecord.Kind.WORKOUT, refused)} It started $started. When did it end?",
        clock.hour * 60 + clock.minute,
    )
}

/** The wearer's body as far as it is known. What is missing gives no figure in the core, never an assumed one. */
private fun AppViewModel.finishArgs(w: ActiveWorkout, endMs: Long): JSONObject {
    val args = JSONObject().put("end", endMs / 1000.0).put("keepShort", w.askedShort)
    profileStore.weightKg?.let { args.put("weightKg", it) }
    profileStore.heightCm?.let { args.put("heightCm", it) }
    profileStore.age?.let { args.put("age", it) }
    profileStore.sex?.let { args.put("sex", it) }
    profileStore.hrMax?.let { args.put("maxHR", it) }
    _today.value?.restingHr?.let { args.put("restingHR", it) }
    return args
}

/**
 * Hands over the last readings and has the core save the workout, once. Null from `workout.finish` means that nothing runs
 * any more: an earlier Finish stored it, and its row is there. The row as it is stored, or [CoreRecord.Refused].
 */
private suspend fun AppViewModel.finishInCore(w: ActiveWorkout, endMs: Long): WorkoutRow {
    keepRunningWorkout(w)?.let { if ((it as? CoreRecord.Refused)?.reason != "alreadyEnded") throw it }
    val saved = CoreRecord.write("workout.finish", finishArgs(w, endMs))
    val key = saved ?: JSONObject().put("deviceId", w.deviceId ?: deviceId).put("startTs", w.startMs / 1000L).put("sport", w.sport.name)
    return runCatchingCancellable { repo.workout(key) }.getOrNull() ?: throw CoreRecord.Refused(if (saved == null) "alreadyEnded" else "noAnswer")
}

/** Has a finished session saved. It leaves the page only once the store has it; a refusal says why it is still here. */
private fun AppViewModel.saveEndedWorkout(w: AppViewModel.ActiveWorkout, unpausedStop: Boolean = false): Boolean {
    val endMs = w.endedAtMs ?: return false
    savingWorkout = true
    _endNotice.value = null
    _endQuestion.value = null
    val sameRecoveryDevice = recoveryRecordingDevice == deviceId && activeStrapId == deviceId
    _trackedRecoveryStop.value = null
    viewModelScope.launch {
        val finished: ActiveWorkout
        val stored = try {
            // The clock is stopped. Let the final eligible packets reach this session before
            // taking its last checkpoint, including a packet already being judged by the core.
            workoutHearts.awaitRecording()
            val current = _activeWorkout.value?.takeIf { it.recordingId === w.recordingId } ?: return@launch
            finished = current.copy(endedAtMs = endMs)
            // Not tied to the page: a write that has begun is seen through.
            withContext(NonCancellable) { runCatchingCancellable { finishInCore(finished, endMs) } }
        } finally {
            savingWorkout = false
        }
        val row = stored.getOrElse { refused ->
            val asks = (refused as? CoreRecord.Refused)?.reason == "askShort"
            if (asks) _activeWorkout.value = _activeWorkout.value?.copy(askedShort = true)
            _endNotice.value = CoreRecord.sentence(CoreRecord.Kind.WORKOUT, refused)
            // Longer than the core lets a recording end now: only the wearer knows when it stopped.
            if (refused is CoreRecord.Refused && refused.reason == "tooLong") _endQuestion.value = endQuestionFor(finished, refused)
            return@launch
        }
        leaveActiveWorkout(stopRoute = false)
        _lastWorkout.value = row
        val samples = finished.samples
        // Workouts & GPS test mode: one session-end summary tagged .workouts (the lastSessionSummary readout source).
        emitWorkoutsTrace {
            com.noop.analytics.WorkoutsTrace.sessionLine(
                event = "end", sportKey = WorkoutEditing.traceSportKey(row.sport), hrSamples = samples.size,
                durationSec = row.durationS?.toInt(), gpsPoints = w.track.size.takeIf { it > 0 },
            )
        }
        buzz(2, HapticPrefs.WORKOUT)
        if (sameRecoveryDevice && unpausedStop) _trackedRecoveryStop.value = row
        // The fixes with their times and heights, beside the row's polyline, for exports and Health Connect.
        if (row.routePolyline != null) {
            withContext(Dispatchers.IO) { RoutePointStore.save(appContext, row.startTs, row.sport, w.routePoints) }
        }
        // #528: persist the live 1 Hz workout HR into hrSample so it can export to Health Connect
        // at full resolution NOW (the HR export keeps workout-window samples un-decimated), instead
        // of only after the next strap offload sync. IGNORE-on-conflict makes a later sync of the
        // same seconds a no-op.
        runCatching {
            val dated = samples.filter { it.ts in 1L..(Long.MAX_VALUE / 1000L) }
            if (dated.isNotEmpty()) {
                repo.insertHr(
                    dated,
                    clock = com.noop.data.WriteClock.PHONE_RECEIPT,
                    recvMs = dated.map { it.recvMs ?: it.ts * 1000L },
                )
            }
        }
        // The Workouts screen collects this list even while the live capture sheet is open. Refresh
        // after the row and HR are persisted so its sessions, stats and first-workout empty state
        // update without leaving and re-entering the screen.
        rescoreAfterEdit(epochToLocalDayKey(row.startTs))
        loadWorkouts()
        if (_hcWriteback.value) {
            runCatching { HealthConnectWriter.writeExercise(appContext, row, w.sport.exerciseType) }
            // #528: export the just-captured HR series now (workout row already upserted above, so
            // the export's window logic keeps these samples at full 1 Hz rather than ~1/30 s).
            writebackHealthConnectNow(everything = false)
        }
    }
    return true
}

/** Append the current smoothed bpm to the active workout and recompute its running strain. Called
 *  from [ingestHeart] for every packet that brought one; a no-op when no workout is running. */
internal fun AppViewModel.captureWorkoutSample(bpm: Int, recvMs: Long, owner: String) {
    val w = _activeWorkout.value ?: return
    if (w.deviceId != null && w.deviceId != owner) return
    if (recvMs < w.startMs || w.endedAtMs?.let { recvMs > it } == true) return
    if (w.pauses.any { recvMs >= it.startMs && (it.endMs == null || recvMs < it.endMs) }) return
    // One sample a second. A strap can send two packets in one second, and Effort
    // credits a zero gap with a full second (`StrainScorer.sampleDurationsMinutes`): each repeat counted
    // as another second of effort, live and in the saved workout. A refused reading still reaches the peak on the page,
    // with no rescore. Twin of iOS `ActiveWorkout.recordSample`.
    val ts = recvMs / 1000L
    if (ts <= 0L) return
    if (ts < (w.samples.lastOrNull()?.ts ?: 0L)) return
    if (w.samples.lastOrNull()?.ts == ts) {
        if (bpm > w.peakHr) _activeWorkout.value = w.copy(peakHr = bpm)
        return
    }
    val s = w.samples + HrSample(deviceId = owner, ts = ts, bpm = bpm, recvMs = recvMs)
    val updated = w.copy(
        // Grown by comparison, not recomputed from `s`, so a peak folded in from a repeated second is kept.
        samples = s, avgHr = GooseSeriesStats.mean(s.map { it.bpm.toDouble() })?.roundToInt() ?: bpm, peakHr = maxOf(w.peakHr, bpm), liveStrain = liveStrain(s),
    )
    _activeWorkout.value = updated
}
