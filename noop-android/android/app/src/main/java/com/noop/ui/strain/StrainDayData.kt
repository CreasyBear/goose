package com.noop.ui.strain

import com.noop.analytics.EffortScore
import com.noop.ui.logicalDayNow
import kotlin.math.max
import kotlin.math.min
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.noop.ui.snapshotProfileVariant
import com.noop.ui.goose.EpochWindow
import com.noop.ui.GooseDayProvenance
import com.noop.ui.GooseLogic
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.GooseSnapshotIdentity
import com.noop.ui.GooseSnapshotKeyInputs
import com.noop.ui.GooseSnapshotKeys
import com.noop.ui.GooseTelemetryMath
import com.noop.ui.StrainTargetBand
import com.noop.ui.estimateGooseTrainingBytes
import com.noop.ui.nutrition.measuredDayBurnKcal
import com.noop.ui.rememberGooseSnapshot
import com.noop.ui.designsystem.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.noop.core.CoreEnergyDetail
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreTraining
import com.noop.core.CoreTrainingLoad
import com.noop.core.CoreTrainingReports
import com.noop.core.CoreWorkoutEffort
import com.noop.core.runCatchingCancellable
import com.noop.data.DailyMetric
import com.noop.data.WorkoutRow
import com.noop.prefs.ProfileStore
import com.noop.ui.AppViewModel
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Immutable
internal data class StrainHorizonKey(
    val coreRevision: Long,
    val workoutsSize: Int,
    val workoutsSignature: Long,
    val recentDaysSize: Int,
    val horizonAnchorDate: LocalDate,
)

internal fun computeWorkoutsSignature(workouts: List<WorkoutRow>): Long {
    var sig = 1_125_899_906_842_597L
    for (w in workouts) {
        sig = 31L * sig + w.startTs
        sig = 31L * sig + w.endTs
        sig = 31L * sig + w.sport.hashCode().toLong()
        sig = 31L * sig + w.source.hashCode().toLong()
    }
    return sig
}

internal fun buildStrainHorizonKey(
    selectedDate: LocalDate,
    todayDate: LocalDate,
    coreRevision: Long,
    workouts: List<WorkoutRow>,
    recentDays: List<DailyMetric>,
): StrainHorizonKey = StrainHorizonKey(
    coreRevision = coreRevision,
    workoutsSize = workouts.size,
    workoutsSignature = computeWorkoutsSignature(workouts),
    recentDaysSize = recentDays.size,
    horizonAnchorDate = maxOf(selectedDate, todayDate),
)

internal fun shouldReloadStrainDayCore(
    loadedForDate: LocalDate?,
    loadedForRevision: Long,
    loadedDismissedWorkouts: List<String>?,
    selectedDate: LocalDate,
    coreRevision: Long,
    rollingDismissedWorkouts: List<String>?,
): Boolean {
    if (loadedForDate != selectedDate || loadedForRevision != coreRevision || loadedDismissedWorkouts == null) {
        return true
    }
    if (rollingDismissedWorkouts != null && rollingDismissedWorkouts != loadedDismissedWorkouts) {
        return true
    }
    return false
}

@Immutable
internal data class StrainRollingHorizonData(
    val dismissedWorkouts: List<String> = emptyList(),
    val strengthReport: CoreTrainingReports.Strength? = null,
    val trainingSnapshot: CoreTraining.Snapshot? = null,
    val sportBounceSummary: SportBounceBackSummary = SportBounceBackSummary(null, 0, null, emptyList()),
)

@Immutable
internal data class StrainDayCoreData(
    val selectedDate: LocalDate,
    val coreRevision: Long,
    val dismissedWorkouts: List<String> = emptyList(),
    val day: CoreRead.Day?,
    val hrPoints: List<CoreRead.HeartPoint>,
    val provenance: GooseDayProvenance?,
    val dayEffort: CoreWorkoutEffort.DayEffort? = null,
    val steps: CoreRead.Point? = null,
    val burn: CoreEnergyDetail.DailyBurn? = null,
    val trainingLoad: CoreTrainingLoad.Output? = null,
)

@Immutable
internal data class StrainDetailData(
    val day: CoreRead.Day?,
    val hrPoints: List<CoreRead.HeartPoint>,
    val provenance: GooseDayProvenance?,
    val dayEffort: CoreWorkoutEffort.DayEffort? = null,
    val steps: CoreRead.Point? = null,
    val burn: CoreEnergyDetail.DailyBurn? = null,
    val trainingLoad: CoreTrainingLoad.Output? = null,
    val strengthReport: CoreTrainingReports.Strength? = null,
    val trainingSnapshot: CoreTraining.Snapshot? = null,
    val sportBounceSummary: SportBounceBackSummary = SportBounceBackSummary(null, 0, null, emptyList()),
    val dismissedWorkouts: List<String> = emptyList(),
)

@Composable
internal fun rememberStrainSnapshots(
    viewModel: AppViewModel,
    date: LocalDate,
    calendarToday: LocalDate,
    anchor: LocalDate,
    workouts: List<WorkoutRow>,
    recentDays: List<DailyMetric>,
    inputs: GooseSnapshotKeyInputs,
    zone: ZoneId,
): Pair<StrainRollingHorizonData?, StrainDayCoreData?> {
    val context = LocalContext.current
    val cache = viewModel.gooseSnapshots
    val identity = GooseSnapshotIdentity(listOf(workouts, recentDays))
    val logicalToday = com.noop.ui.logicalDayNow(zone).toEpochDay()
    val horizon = GooseSnapshotKeys.strainHorizon(inputs, anchor.toEpochDay(), logicalToday, null)
    val horizonKey = remember(cache, horizon, identity) { cache.resolveStrainKey(horizon, identity) }
    var rollingData by rememberGooseSnapshot<StrainRollingHorizonData>(cache, horizonKey, identity)
    val dismissed = rollingData?.dismissedWorkouts
    val day = GooseSnapshotKeys.strainDay(
        inputs, date.toEpochDay(), logicalToday, dismissed?.toSet()?.hashCode(),
        "$calendarToday|${ProfileStore.from(context).snapshotProfileVariant()}",
    )
    val noIdentity = GooseSnapshotIdentity(emptyList())
    val dayKey = remember(cache, day) { if (dismissed == null) cache.resolveStrainKey(day, noIdentity) else day }
    val dayState = remember(cache, day.args, day.epochDay, day.zoneId, day.readerScope) {
        mutableStateOf(cache.peek<StrainDayCoreData>(dayKey)?.value)
    }

    LaunchedEffect(horizonKey, identity) {
        val hit = cache.peek<StrainRollingHorizonData>(horizonKey, identity.inputs)
        if (hit?.fresh == true) {
            rollingData = hit.value
            return@LaunchedEffect
        }
        val loaded = loadStrainRollingHorizonOffMain(context, viewModel, anchor, workouts, recentDays, zone)
        val committed = GooseSnapshotKeys.strainHorizon(inputs, anchor.toEpochDay(), logicalToday, loaded.dismissedWorkouts.toSet().hashCode())
        val bytes = 32_768L + 256L * loaded.sportBounceSummary.profiles.size +
            estimateGooseTrainingBytes(loaded.trainingSnapshot, loaded.strengthReport)
        cache.put(committed, loaded, bytes, identity.inputs)
        rollingData = loaded
    }

    LaunchedEffect(dayKey) {
        val hit = cache.peek<StrainDayCoreData>(dayKey)
        if (hit?.fresh == true) {
            dayState.value = hit.value
            return@LaunchedEffect
        }
        val current = dayState.value
        if (hit == null && !shouldReloadStrainDayCore(
                loadedForDate = current?.selectedDate,
                loadedForRevision = current?.coreRevision ?: -1L,
                loadedDismissedWorkouts = current?.dismissedWorkouts,
                selectedDate = date,
                coreRevision = inputs.coreRevision,
                rollingDismissedWorkouts = dismissed,
            )
        ) return@LaunchedEffect
        val loaded = loadStrainDayCoreOffMain(context, viewModel, date, inputs.coreRevision, dismissed, zone)
        val committed = dayKey.copy(variant = loaded.dismissedWorkouts.toSet().hashCode().toString())
        cache.put(committed, loaded, loaded.approxBytes())
        dayState.value = loaded
    }
    return rollingData to dayState.value.takeIf { current ->
        dismissed == null || current?.dismissedWorkouts == dismissed
    }
}

private fun StrainDayCoreData.approxBytes(): Long = 8_192L + 64L * hrPoints.size

private suspend fun loadDismissedKeys(viewModel: AppViewModel): List<String> = runCatchingCancellable {
    viewModel.repo.dismissedDetectedUnion(viewModel.activeStrapId).map { "${it.startTs}:${it.endTs}" }
}.getOrNull().orEmpty()

private suspend fun loadStrainRollingHorizonOffMain(
    context: android.content.Context,
    viewModel: AppViewModel,
    horizonAnchorDate: LocalDate,
    workouts: List<WorkoutRow>,
    recentDays: List<DailyMetric>,
    zone: ZoneId,
): StrainRollingHorizonData = withContext(Dispatchers.IO) {
    CoreRead.open(context)
    val dismissed = loadDismissedKeys(viewModel)

    val strengthReport = if (CoreReaderState.coreAvailable) {
        runCatchingCancellable {
            CoreTrainingReports.strength(days = 120, dismissedWorkouts = dismissed)
        }.getOrNull()
    } else null

    val trainingSnapshot = if (CoreReaderState.coreAvailable) {
        runCatchingCancellable {
            CoreTraining.snapshot(dismissedWorkouts = dismissed, days = 120)
        }.getOrNull()
    } else null

    val (sportBounceSummary, _) = loadSportBounceBackSnapshotOffMain(
        workouts = workouts,
        recentDays = recentDays,
        anchorDate = horizonAnchorDate,
        zone = zone,
    )

    StrainRollingHorizonData(
        dismissedWorkouts = dismissed,
        strengthReport = strengthReport,
        trainingSnapshot = trainingSnapshot,
        sportBounceSummary = sportBounceSummary,
    )
}

private suspend fun loadStrainDayCoreOffMain(
    context: android.content.Context,
    viewModel: AppViewModel,
    selectedDate: LocalDate,
    coreRevision: Long,
    dismissedOverride: List<String>?,
    zone: ZoneId,
): StrainDayCoreData = withContext(Dispatchers.IO) {
    CoreRead.open(context)
    val (startSec, endSec) = GooseTelemetryMath.localDayBoundsEpoch(selectedDate, zone)
    val dayKey = selectedDate.toString()
    val day = CoreRead.day(dayKey)
    val provenance = viewModel.resolveDayProvenance(dayKey, day?.heroSource.orEmpty())
    val dismissed = dismissedOverride ?: loadDismissedKeys(viewModel)

    val dayEffort = runCatchingCancellable {
        CoreWorkoutEffort.readDay(
            context = context,
            day = dayKey,
            restingHr = day?.restingHr,
            dismissedWorkouts = dismissed,
            curve = true,
        )
    }.getOrNull()

    val isLiveToday = selectedDate == LocalDate.now(zone)
    val profile = if (isLiveToday) {
        runCatchingCancellable { ProfileStore.from(context.applicationContext) }.getOrNull()
    } else null
    val maxHrVal = profile?.refreshHrMax()?.bpm?.toDouble() ?: 190.0
    val sexVal = profile?.sex ?: "male"

    val trainingLoad = if (isLiveToday && CoreReaderState.coreAvailable) {
        runCatchingCancellable {
            CoreTrainingLoad.read(
                maxHR = maxHrVal,
                sex = sexVal,
                dismissedWorkouts = dismissed,
            )
        }.getOrNull()
    } else null

    StrainDayCoreData(
        selectedDate = selectedDate,
        coreRevision = coreRevision,
        dismissedWorkouts = dismissed,
        day = day,
        hrPoints = CoreRead.heartRate(startSec, endSec),
        provenance = provenance,
        dayEffort = dayEffort,
        steps = CoreRead.series(CoreRead.Metric.Steps, dayKey, dayKey).firstOrNull { it.day == dayKey },
        burn = CoreEnergyDetail.burns(context, dayKey, dayKey, dismissed).firstOrNull()?.let { b ->
            // The same above-zero rule Food & Energy applies; a day with none says so.
            val total = measuredDayBurnKcal(null, null, dayKey, b)
            b.copy(total = total, active = b.active?.takeIf { total != null })
        },
        trainingLoad = trainingLoad,
    )
}

/** The day score the core reports (Today's dial, Trends); the page's HR recompute only when there is no row. */
internal fun resolveDayEffort(stored: Double?, computed: Double?): Double? = stored ?: computed

internal fun strainTargetWindowFractions(target: StrainTargetBand): Pair<Float, Float> {
    val lo = (target.min / 21.0).coerceIn(0.0, 1.0).toFloat()
    val hi = (target.max / 21.0).coerceIn(lo.toDouble(), 1.0).toFloat()
    return lo to hi
}

/** Credited heart-rate minutes over the day's length, to now for today; null without credited time. */
internal fun dayCoverageFraction(creditedMinutes: Double?, dayWindow: EpochWindow, nowEpochSec: Long): Double? {
    val credited = creditedMinutes?.takeIf { it.isFinite() && it > 0.0 } ?: return null
    val elapsedSec = minOf(dayWindow.endS, nowEpochSec) - dayWindow.startS
    return if (elapsedSec > 0L) (credited * 60.0 / elapsedSec).coerceIn(0.0, 1.0) else null
}

internal data class DayStrainSummaryMetrics(
    val activeLabel: String,
    val activeDurationText: String,
    val activeSubText: String,
    val workoutDurationText: String,
    val workoutSubText: String,
    val strainValueText: String,
    val strainSubText: String,
    val strainLabel: String,
    val distanceKm: Double?,
    val peakMetric: GooseMetricKey,
)

internal fun summarizeDayStrainMetrics(
    dayEffortScore: Double?,
    dayEffortResult: com.noop.analytics.EffortScore.EffortResult?,
    dayWorkouts: List<WorkoutRow>,
    zoneTotalMinutes: Double,
    dayWindow: EpochWindow,
    nowEpochSec: Long,
): DayStrainSummaryMetrics {
    val creditedMin = dayEffortResult?.creditedMinutes?.takeIf { it.isFinite() && it > 0.0 }
    val activeMin = strainActiveMinutes(dayEffortResult, zoneTotalMinutes)
    val coverageSub = dayCoverageFraction(dayEffortResult?.creditedMinutes, dayWindow, nowEpochSec)?.let {
        "${(it * 100.0).roundToInt().coerceIn(0, 100)}% of day" + if (nowEpochSec < dayWindow.endS) " so far" else ""
    } ?: "Zones 1–5"

    val workoutMin = dayWorkouts.sumOf { w ->
        val sec = w.durationS ?: (w.endTs - w.startTs).coerceAtLeast(0L).toDouble()
        // Whole minutes per session, so the total equals the sum of the rows shown.
        (sec / 60.0).coerceAtLeast(0.0).roundToInt().toDouble()
    }
    val workoutDuration = if (dayWorkouts.isNotEmpty()) {
        GooseLogic.formatDurationMinutes(workoutMin)
    } else {
        "0m"
    }
    val workoutSub = GooseLogic.formatSessionCount(dayWorkouts.size).lowercase(Locale.US)

    val peakWorkoutEffort = peakWorkoutEffort(dayWorkouts)
    val dayStrainText = GooseLogic.formatStrainFromEffort(dayEffortScore ?: dayEffortResult?.value)
    val (strainVal, strainSub) = if (peakWorkoutEffort != null) {
        GooseLogic.formatStrainFromEffort(peakWorkoutEffort) to ""
    } else {
        dayStrainText to ""
    }

    return DayStrainSummaryMetrics(
        // Credited minutes are time the strap covered, so say that; the zone total is the active time.
        activeLabel = if (creditedMin != null) "HR covered" else "Active",
        activeDurationText = activeMin?.let { GooseLogic.formatDurationMinutes(it) } ?: "No data",
        activeSubText = coverageSub,
        workoutDurationText = workoutDuration,
        workoutSubText = workoutSub,
        strainValueText = strainVal,
        strainSubText = strainSub,
        strainLabel = if (peakWorkoutEffort != null) "Peak workout" else "Day strain",
        distanceKm = workoutDistanceKm(dayWorkouts),
        peakMetric = if (peakWorkoutEffort == null) GooseMetricKey.Strain else GooseMetricKey.PeakStrain,
    )
}
