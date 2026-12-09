package com.noop.ui.strain

import androidx.compose.foundation.layout.size
import com.noop.ui.goose.TimedDatum
import com.noop.ui.designsystem.*
import com.noop.BuildConfig
import com.noop.biohack.GpxTrackPoint
import com.noop.biohack.HrRrSample
import com.noop.biohack.SailingSessionReport
import com.noop.biohack.SailingTelemetryEngine
import com.noop.core.CoreAnalysis
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreTraining
import com.noop.core.CoreTrainingReports
import com.noop.core.CoreTrainingSession
import com.noop.core.CoreWorkoutEffort
import com.noop.core.runCatchingCancellable
import com.noop.data.DailyMetric
import com.noop.data.DemoSeeder
import com.noop.data.WorkoutRow
import com.noop.location.RoutePointStore
import com.noop.ui.AppViewModel
import com.noop.ui.WorkoutEditing
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

internal data class WorkoutDetailLoaded(
    val resolvedSessionId: String = "",
    val dismissedWorkouts: List<String> = emptyList(),
    val hrSamples: List<TimedDatum> = emptyList(),
    val hrGrainTag: String = "5 min average",
    val workoutEffort: CoreWorkoutEffort.WorkoutEffort? = null,
    val sessionDetail: CoreTrainingSession.Output? = null,
    val strengthReport: CoreTrainingReports.Strength? = null,
    val trainingSnapshot: CoreTraining.Snapshot? = null,
    val sportBounceBack: SportBounceBackProfile? = null,
    val sessionBounceComparison: SessionBounceBackComparison? = null,
    val routeTrack: List<TimedRoutePoint> = emptyList(),
    /** The measured fixes with their own times; null for a session without them (splits need them). */
    val routePoints: List<com.noop.location.RoutePoint>? = null,
    /** Splits of [routePoints], computed off main in [splitsUnit]; null without timed fixes. */
    val splits: WorkoutSplitMath.Result? = null,
    val splitsUnit: com.noop.prefs.UnitSystem = com.noop.prefs.UnitSystem.METRIC,
    val sailingReport: SailingSessionReport? = null,
)

internal data class WorkoutRollingContext(
    val loaded: Boolean = false,
    val workoutsCount: Int = -1,
    val workoutsSignature: Long = 0L,
    val recentDaysCount: Int = -1,
    val dismissedWorkouts: List<String> = emptyList(),
    val strengthReport: CoreTrainingReports.Strength? = null,
    val trainingSnapshot: CoreTraining.Snapshot? = null,
    val bounceSummary: SportBounceBackSummary = SportBounceBackSummary(null, 0, null, emptyList()),
    val bounceDailyByDay: Map<String, DailyRecoverySample> = emptyMap(),
)

internal fun shouldReloadWorkoutRollingContext(
    alreadyLoaded: Boolean,
    coreRevision: Long,
    localRpeMutationRevision: Long,
    inFlightLocalRpeMutations: Int = 0,
    previousWorkoutsCount: Int,
    currentWorkoutsCount: Int,
    previousWorkoutsSignature: Long = 0L,
    currentWorkoutsSignature: Long = 0L,
    previousRecentDaysCount: Int,
    currentRecentDaysCount: Int,
): Boolean {
    if (!alreadyLoaded) return true
    if (
        previousWorkoutsCount != currentWorkoutsCount ||
        previousWorkoutsSignature != currentWorkoutsSignature ||
        previousRecentDaysCount != currentRecentDaysCount
    ) {
        return true
    }
    if (inFlightLocalRpeMutations > 0 || coreRevision == localRpeMutationRevision) return false
    return true
}

internal suspend fun submitWorkoutRpeMutation(
    sessionId: String,
    rpe: Int?,
    dayIso: String,
    dismissedWorkouts: List<String>,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    rateSession: (id: String, rpe: Double?, remove: Boolean, dismissed: List<String>) -> Boolean = CoreTrainingSession::rate,
    rescoreDay: (day: String) -> Boolean = { day -> CoreAnalysis.rescoreAfterEdit(day) },
    noteDataChanged: () -> Unit = CoreReaderState::noteDataChanged,
    readDataRevision: () -> Long = { CoreReaderState.dataRevision.value },
    onMutationStartOnCaller: () -> Unit,
    onMutationSettledOnCaller: (latestRevision: Long?) -> Unit,
) {
    onMutationStartOnCaller()
    var settledRevision: Long? = null
    try {
        settledRevision = withContext(ioDispatcher) {
            rateSession(sessionId, rpe?.toDouble(), rpe == null, dismissedWorkouts)
            val rescored = rescoreDay(dayIso)
            if (!rescored) {
                noteDataChanged()
            }
            readDataRevision()
        }
    } finally {
        onMutationSettledOnCaller(settledRevision)
    }
}

internal suspend fun loadWorkoutRollingContextOffMain(
    context: android.content.Context,
    viewModel: AppViewModel,
    workout: WorkoutRow,
    allWorkouts: List<WorkoutRow>,
    workoutsSignature: Long,
    recentDays: List<DailyMetric>,
    zone: ZoneId,
): WorkoutRollingContext = withContext(Dispatchers.IO) {
    CoreRead.open(context)
    val dismissed = runCatchingCancellable {
        viewModel.repo.dismissedDetectedUnion(viewModel.activeStrapId)
            .map { "${it.startTs}:${it.endTs}" }
    }.getOrNull().orEmpty()

    val likelyStrength = isStrengthSportName(workout.sport) ||
        workout.source.equals("lifting", ignoreCase = true) ||
        workout.source.equals("hevy", ignoreCase = true)

    val strengthReport = if (CoreReaderState.coreAvailable && likelyStrength) {
        runCatchingCancellable {
            CoreTrainingReports.strength(days = 120, dismissedWorkouts = dismissed)
        }.getOrNull()
    } else null

    val trainingSnapshot = if (CoreReaderState.coreAvailable && likelyStrength) {
        runCatchingCancellable {
            CoreTraining.snapshot(dismissedWorkouts = dismissed, days = 120)
        }.getOrNull()
    } else null

    val workoutListForCost = if (allWorkouts.isNotEmpty()) allWorkouts else listOf(workout)
    val (bounceSummary, bounceDailyMap) = loadSportBounceBackSnapshotOffMain(
        workouts = workoutListForCost,
        recentDays = recentDays,
        anchorDate = LocalDate.now(zone),
        zone = zone,
    )
    WorkoutRollingContext(
        loaded = true,
        workoutsCount = allWorkouts.size,
        workoutsSignature = workoutsSignature,
        recentDaysCount = recentDays.size,
        dismissedWorkouts = dismissed,
        strengthReport = strengthReport,
        trainingSnapshot = trainingSnapshot,
        bounceSummary = bounceSummary,
        bounceDailyByDay = bounceDailyMap,
    )
}

internal suspend fun loadWorkoutDetailOffMain(
    context: android.content.Context,
    viewModel: AppViewModel,
    workout: WorkoutRow,
    rolling: WorkoutRollingContext,
    workoutDate: LocalDate,
    zone: ZoneId,
    fallbackMaxHr: Int,
    fallbackRestingHr: Double?,
    authoritativeStop: Boolean,
    // The session the page showed before an edit: a fused session keeps its first id, which names the old sport.
    carriedSessionId: String? = null,
    // The page's one distance-unit read (rememberDistanceUnitSystem): header, cache key and splits share it.
    splitsUnit: com.noop.prefs.UnitSystem = com.noop.prefs.UnitPrefs.distanceSystem(context),
): WorkoutDetailLoaded = withContext(Dispatchers.IO) {
    CoreRead.open(context)
    val durS = (workout.endTs - workout.startTs).coerceAtLeast(60L)
    val bucketS = GooseWorkoutHrMath.bucketSecondsForDuration(durS)
    val tailEndTs = workout.endTs + 120L

    val dismissed = if (rolling.loaded) {
        rolling.dismissedWorkouts
    } else {
        runCatchingCancellable {
            viewModel.repo.dismissedDetectedUnion(viewModel.activeStrapId)
                .map { "${it.startTs}:${it.endTs}" }
        }.getOrNull().orEmpty()
    }

    val effort = if (CoreReaderState.coreAvailable) {
        runCatchingCancellable {
            CoreWorkoutEffort.readWorkout(
                context = context,
                start = workout.startTs,
                end = workout.endTs,
                source = workout.source,
                deviceId = workout.deviceId,
                sport = workout.sport,
                isAuthoritativeCessation = authoritativeStop,
            )
        }.getOrNull()
    } else null

    val resolvedZoneModel = GooseWorkoutHrMath.zoneModelFor(
        effort = effort?.effort,
        fallbackMaxHr = fallbackMaxHr,
        fallbackRestingHr = fallbackRestingHr,
    )
    val zoneEdges = workoutZoneBpmEdges(resolvedZoneModel)

    var strengthReport = rolling.strengthReport
    val candidateIds = GooseTrainingSessionResolver.candidateSessionIds(
        workout = workout,
        recentStrengthSessions = strengthReport?.recentSessions.orEmpty(),
    )

    var detail: CoreTrainingSession.Output? = null
    if (CoreReaderState.coreAvailable) {
        for (candId in candidateIds + listOfNotNull(carriedSessionId)) {
            val hit = runCatchingCancellable {
                CoreTrainingSession.read(candId, resolvedZoneModel.maxHr, zoneEdges, dismissed)
            }.getOrNull()
            if (hit != null) {
                detail = hit
                break
            }
        }
    }

    if (CoreReaderState.coreAvailable && detail?.groups?.isNotEmpty() == true && strengthReport == null) {
        strengthReport = runCatchingCancellable {
            CoreTrainingReports.strength(days = 120, dismissedWorkouts = dismissed)
        }.getOrNull()
    }
    val trainingSnapshot = rolling.trainingSnapshot ?: if (CoreReaderState.coreAvailable && detail?.groups?.isNotEmpty() == true) {
        runCatchingCancellable {
            CoreTraining.snapshot(dismissedWorkouts = dismissed, days = 120)
        }.getOrNull()
    } else null

    val resolvedSessionId = detail?.canonicalId
        ?: detail?.id
        ?: candidateIds.firstOrNull()
        ?: GooseTrainingSessionResolver.manualEnvelopeId(
            startTs = workout.startTs,
            rawSport = workout.sport,
            source = workout.source.ifBlank { "manual" },
        )

    // Prefer CoreTrainingSession fine HR + hrBucketsUnion +120s post-workout tail; fall back honestly to 5 MIN MEAN
    val tailBuckets = runCatchingCancellable {
        viewModel.repo.hrBucketsUnion(viewModel.activeStrapId, workout.endTs, tailEndTs, bucketS)
    }.getOrNull().orEmpty()
    val detailHr = detail?.heartRate.orEmpty()
    val (resolvedHr, resolvedGrain) = if (detailHr.isNotEmpty()) {
        val merged = (detailHr.map { TimedDatum(it.ts, it.bpm) } +
            tailBuckets.filter { it.bucket > workout.endTs }.map { TimedDatum(it.bucket, it.avgBpm) })
            .distinctBy { it.ts }
            .sortedBy { it.ts }
        merged to "${detail?.bucketSeconds ?: bucketS} s average"
    } else {
        val repoBuckets = runCatchingCancellable {
            viewModel.repo.hrBucketsUnion(viewModel.activeStrapId, workout.startTs, tailEndTs, bucketS)
        }.getOrNull().orEmpty()
        if (repoBuckets.isNotEmpty()) {
            repoBuckets.map { TimedDatum(it.bucket, it.avgBpm) } to "$bucketS s average"
        } else {
            val coreHr = CoreRead.heartRate(workout.startTs, tailEndTs)
            if (coreHr.isEmpty() && BuildConfig.ENABLE_DEMO && !viewModel.live.value.connected) {
                DemoSeeder.buildAlignedDemoHeartRateForDay(
                    date = workoutDate,
                    zone = zone,
                    rhr = null,
                    night = null,
                    workouts = listOf(workout),
                    stepSeconds = 60L,
                ).filter { it.ts in workout.startTs..tailEndTs }.map { TimedDatum(it.ts, it.bpm) } to "60 s average"
            } else {
                coreHr.map { TimedDatum(it.ts, it.bpm) } to "5 min average"
            }
        }
    }

    val storedRoute = runCatchingCancellable {
        RoutePointStore.load(context, workout.startTs, workout.sport)
    }.getOrNull()
    val routeTrack = resolveRouteTrackPoints(
        routePoints = storedRoute,
        routePolyline = workout.routePolyline,
        startTs = workout.startTs,
        endTs = workout.endTs,
    )

    val splits = runCatchingCancellable {
        WorkoutSplitMath.compute(storedRoute, WorkoutSplitMath.unitMeters(splitsUnit), resolvedHr, resolvedZoneModel)
    }.getOrNull()

    val sailingReport = if (workout.sport.equals("Sailing", ignoreCase = true)) {
        val hrRrSamples = resolvedHr.mapNotNull { pt ->
            if (pt.ts in workout.startTs..workout.endTs && pt.value != null && pt.value.isFinite()) {
                HrRrSample(pt.ts, pt.value)
            } else null
        }
        if (hrRrSamples.size >= 2) {
            runCatchingCancellable {
                SailingTelemetryEngine.analyze(
                    sessionId = resolvedSessionId,
                    title = WorkoutEditing.displaySport(workout.sport),
                    hrSamples = hrRrSamples,
                    gpxPoints = routeTrack.map { GpxTrackPoint(it.tsSec, it.lat, it.lon) },
                    maxHr = resolvedZoneModel.maxHr.roundToInt(),
                )
            }.getOrNull()
        } else null
    } else null

    val displaySport = WorkoutEditing.displaySport(workout.sport).trim()
    val sportProfile = rolling.bounceSummary.profiles.firstOrNull { it.sport.equals(displaySport, ignoreCase = true) }
    val sessionComp = if (rolling.loaded) {
        GooseSportBounceBackCalculator.evaluateSessionComparison(
            workoutDay = workoutDate.toString(),
            rawSport = workout.sport,
            summary = rolling.bounceSummary,
            dailyByDay = rolling.bounceDailyByDay,
        )
    } else null

    WorkoutDetailLoaded(
        resolvedSessionId = resolvedSessionId,
        dismissedWorkouts = dismissed,
        hrSamples = resolvedHr,
        hrGrainTag = resolvedGrain,
        workoutEffort = effort,
        sessionDetail = detail,
        strengthReport = strengthReport,
        trainingSnapshot = trainingSnapshot,
        sportBounceBack = sportProfile,
        sessionBounceComparison = sessionComp,
        routeTrack = routeTrack,
        routePoints = storedRoute,
        splits = splits,
        splitsUnit = splitsUnit,
        sailingReport = sailingReport,
    )
}

