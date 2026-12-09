package com.noop.ui.strain

import com.noop.ui.logicalDayNow
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.noop.ui.snapshotProfileVariant
import com.noop.ui.goose.DatasetKey
import com.noop.ui.goose.EpochWindow
import com.noop.ui.GooseSnapshotIdentity
import com.noop.ui.GooseSnapshotKeys
import com.noop.ui.biohack.WorkoutPkLoadResult
import com.noop.ui.canCacheBiohackLoad
import com.noop.ui.estimateGooseTrainingBytes
import com.noop.ui.biohack.loadWorkoutPkContextOffMain
import com.noop.ui.rememberGooseSnapshot
import com.noop.ui.rememberGooseSnapshotKeyInputs
import com.noop.ui.designsystem.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.LocalContext
import com.noop.biohack.BiohackMutationSignal
import com.noop.data.WorkoutRow
import com.noop.prefs.ProfileStore
import com.noop.ui.AppViewModel
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

internal data class WorkoutDetailDerived(
    val maxHr: Int,
    val zoneBreakdown: GooseWorkoutHrMath.ResolvedZoneBreakdown,
    val hrrGeometry: GooseWorkoutHrMath.HrrMarker,
    val datasetKey: DatasetKey,
)

@Composable
internal fun rememberWorkoutDetailDerived(
    workout: WorkoutRow,
    loaded: WorkoutDetailLoaded,
    authoritativeStop: Boolean,
    fallbackMaxHr: Int,
    fallbackRestingHr: Double?,
    zone: ZoneId,
    coreRevision: Long,
): WorkoutDetailDerived {
    val effort = loaded.workoutEffort
    val hrSamples = loaded.hrSamples
    return remember(workout, effort, hrSamples, authoritativeStop, fallbackMaxHr, fallbackRestingHr, zone, coreRevision) {
        val maxHr = effort?.effort?.hrMax?.takeIf { it.isFinite() && it > 0.0 }?.roundToInt() ?: fallbackMaxHr
        val trim = effort?.trim
        val activeWindow = if (trim != null && trim.trimmed && trim.end > trim.start) {
            EpochWindow(trim.start, trim.end)
        } else {
            EpochWindow(workout.startTs, maxOf(workout.startTs + 1L, workout.endTs))
        }
        val measured = WorkoutZoneMath.resolveZoneBreakdown(
            effort = effort?.effort,
            fallbackSamples = hrSamples,
            activeWindow = activeWindow,
            fallbackMaxHr = fallbackMaxHr,
            fallbackRestingHr = fallbackRestingHr,
        )
        // No heart-rate result: read the row's own stored zones (WHOOP imports carry them).
        val stored = if (measured.slices.none { it.minutes > 0.0 }) {
            GooseWorkoutHrMath.storedZoneMinutes(workout.zonesJSON, workout.sessionMinutes())
        } else null
        val storedOrMeasured = stored?.let {
            measured.copy(slices = WorkoutZoneMath.slicesFromAuthoritativeMinutes(it, measured.zoneModel), refusalTag = null)
        } ?: measured
        // Samples in the window decide the zones; core or stored zones stand only without them.
        val fromTrace = hrSamples.any { it.ts in activeWindow.startS..activeWindow.endS && it.value != null }
        val zoneBreakdown = storedOrMeasured.copy(
            noReadingMin = if (fromTrace) WorkoutZoneMath.noReadingMinutes(hrSamples, workout.startTs, workout.endTs, pausedS = ((workout.endTs - workout.startTs) - (workout.durationS ?: (workout.endTs - workout.startTs).toDouble()).toLong()).coerceAtLeast(0L)) else null,
            slices = WorkoutZoneMath.zonesFromTraceOr(storedOrMeasured.slices, measured.zoneModel, hrSamples, activeWindow),
            refusalTag = if (storedOrMeasured.slices.none { it.minutes > 0.0 } && hrSamples.isEmpty()) storedOrMeasured.refusalTag else null,
        )
        val hrrGeometry = GooseWorkoutHrMath.buildHrrGeometry(
            activeStartTs = workout.startTs,
            cessationTs = workout.endTs,
            postTailS = 120L,
            isAuthoritativeCessation = authoritativeStop,
            hrr60Bpm = effort?.hrr60,
            hrrEndHr = effort?.hrrEndHr,
            refusal = effort?.hrrRefusalReason,
        )
        val datasetKey = DatasetKey(
            sourceIdentity = workout.deviceId.ifBlank { "workout" },
            metricKey = "workout_hr:${workout.sport}",
            windowKey = "${workout.startTs}:${workout.endTs}",
            zoneId = zone.id,
            revision = coreRevision,
        )
        WorkoutDetailDerived(maxHr, zoneBreakdown, hrrGeometry, datasetKey)
    }
}

internal data class WorkoutDetailSnapshot(
    val rolling: WorkoutRollingContext = WorkoutRollingContext(),
    val loaded: WorkoutDetailLoaded = WorkoutDetailLoaded(),
    val pkLoad: WorkoutPkLoadResult = WorkoutPkLoadResult(),
)

internal data class WorkoutDetailDisplay(
    val loaded: WorkoutDetailLoaded,
    val pkLoad: WorkoutPkLoadResult,
    val fallbackRestingHr: Double?,
)

/**
 * The detail snapshot's cache key. The distance unit is part of it because the loaded splits are computed in that unit:
 * switching km and miles must miss the cache and recompute them, not serve the old unit's table.
 */
internal fun workoutDetailCacheKey(
    inputs: com.noop.ui.GooseSnapshotKeyInputs,
    workout: WorkoutRow,
    workoutDate: LocalDate,
    logicalToday: Long,
    today: LocalDate,
    authoritativeStop: Boolean,
    fallbackMaxHr: Int,
    profileVariant: String,
    distanceUnit: com.noop.prefs.UnitSystem,
) = GooseSnapshotKeys.workout(
    inputs, workoutDate.toEpochDay(), logicalToday,
    workout.deviceId, workout.source, workout.sport, workout.startTs, workout.endTs,
    "$authoritativeStop|$fallbackMaxHr|$today|$profileVariant|${distanceUnit.raw}",
)

@Composable
internal fun rememberWorkoutDetailSnapshot(
    viewModel: AppViewModel,
    workout: WorkoutRow,
    workoutDate: LocalDate,
    zone: ZoneId,
    authoritativeStop: Boolean,
    fallbackMaxHr: Int,
    localRpeMutationRevision: Long,
    inFlightLocalRpeMutations: Int,
    distanceUnit: com.noop.prefs.UnitSystem,
): WorkoutDetailDisplay {
    val context = LocalContext.current
    val inputs = rememberGooseSnapshotKeyInputs(viewModel).copy(zoneId = zone.id)
    val recentDays by viewModel.recentDays.collectAsStateWithLifecycle()
    val workouts by viewModel.workouts.collectAsStateWithLifecycle()
    val identity = GooseSnapshotIdentity(listOf(workouts, recentDays))
    val recentRhr = remember(identity) {
        recentDays.lastOrNull { d -> d.restingHr?.let { it in 30..120 } == true }?.restingHr?.toDouble()
    }
    val cacheKey = workoutDetailCacheKey(
        inputs, workout, workoutDate, com.noop.ui.logicalDayNow(zone).toEpochDay(), LocalDate.now(zone), authoritativeStop,
        fallbackMaxHr, ProfileStore.from(context).snapshotProfileVariant(), distanceUnit,
    )
    val cache = viewModel.gooseSnapshots
    var snapshot by key(cacheKey.args, authoritativeStop) {
        rememberGooseSnapshot<WorkoutDetailSnapshot>(cache, cacheKey, identity)
    }
    // An edit changes the key; the last complete snapshot stays mounted until the new one lands, so the page keeps its scroll.
    var held by remember { mutableStateOf<WorkoutDetailSnapshot?>(null) }
    var previousRolling by remember(cacheKey.readerScope, workout.sport, workout.source) { mutableStateOf(WorkoutRollingContext()) }
    LaunchedEffect(cacheKey, identity) {
        cache.peek<WorkoutDetailSnapshot>(cacheKey, identity.inputs)?.takeIf { it.fresh }?.let {
            snapshot = it.value
            previousRolling = it.value.rolling
            return@LaunchedEffect
        }
        val startGeneration = BiohackMutationSignal.generation.value
        val result = coroutineScope {
            val pk = async {
                loadWorkoutPkContextOffMain(context, workout.startTs, workout.endTs, workoutDate, zone)
            }
            val signature = computeWorkoutsSignature(workouts)
            val rolling = if (shouldReloadWorkoutRollingContext(
                    alreadyLoaded = previousRolling.loaded,
                    coreRevision = inputs.coreRevision,
                    localRpeMutationRevision = localRpeMutationRevision,
                    inFlightLocalRpeMutations = inFlightLocalRpeMutations,
                    previousWorkoutsCount = previousRolling.workoutsCount,
                    currentWorkoutsCount = workouts.size,
                    previousWorkoutsSignature = previousRolling.workoutsSignature,
                    currentWorkoutsSignature = signature,
                    previousRecentDaysCount = previousRolling.recentDaysCount,
                    currentRecentDaysCount = recentDays.size,
                )
            ) loadWorkoutRollingContextOffMain(context, viewModel, workout, workouts, signature, recentDays, zone)
            else previousRolling
            val loaded = loadWorkoutDetailOffMain(
                context, viewModel, workout, rolling, workoutDate, zone, fallbackMaxHr, recentRhr, authoritativeStop,
                held?.loaded?.resolvedSessionId, distanceUnit,
            )
            WorkoutDetailSnapshot(rolling, loaded, pk.await())
        }
        previousRolling = result.rolling
        if (cacheKey.canCacheBiohackLoad(startGeneration)) {
            cache.put(cacheKey, result, result.approxBytes(), identity.inputs)
        }
        snapshot = result
    }
    val value = holdMountedSnapshot(snapshot, held) ?: WorkoutDetailSnapshot()
    SideEffect { held = value }
    return WorkoutDetailDisplay(value.loaded, value.pkLoad, recentRhr)
}

/** The loaded snapshot, else the one already mounted (a reload after an edit); null only before the first load. */
internal fun <T : Any> holdMountedSnapshot(loaded: T?, mounted: T?): T? = loaded ?: mounted

internal fun WorkoutDetailSnapshot.approxBytes(): Long = 24_576L +
    96L * (loaded.hrSamples.size + loaded.routeTrack.size + (loaded.routePoints?.size ?: 0) + pkLoad.doseTickEpochs.size) +
    // A split holds its own five zone totals beside its figures (R2 B3).
    160L * (loaded.splits?.splits?.size ?: 0) +
    512L * rolling.bounceDailyByDay.size + estimateGooseTrainingBytes(rolling.trainingSnapshot, rolling.strengthReport)

/**
 * The distance unit as one value the whole page reads (round-3 nit): the header, the snapshot cache key, the loader
 * and the splits all take this, and a change to the pref while the page is up re-reads it once for all of them.
 */
@Composable
internal fun rememberDistanceUnitSystem(): com.noop.prefs.UnitSystem {
    val context = LocalContext.current
    var unit by remember(context) { mutableStateOf(com.noop.prefs.UnitPrefs.distanceSystem(context)) }
    androidx.compose.runtime.DisposableEffect(context) {
        val prefs = com.noop.prefs.NoopPrefs.of(context)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == com.noop.prefs.NoopPrefs.KEY_DISTANCE_UNIT_SYSTEM || key == com.noop.prefs.NoopPrefs.KEY_UNIT_SYSTEM) {
                unit = com.noop.prefs.UnitPrefs.distanceSystem(context)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return unit
}
