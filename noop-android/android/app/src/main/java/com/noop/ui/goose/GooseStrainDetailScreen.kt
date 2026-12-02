package com.noop.ui.goose

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FitnessCenter
import androidx.compose.material.icons.rounded.Timeline
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
import com.noop.ui.WorkoutEditing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

// =============================================================================
// 3. STRAIN & ACTIVITY DETAIL SCREEN — LAYER B INSTRUMENT MODE
// =============================================================================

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
private data class StrainRollingHorizonData(
    val dismissedWorkouts: List<String> = emptyList(),
    val strengthReport: CoreTrainingReports.Strength? = null,
    val trainingSnapshot: CoreTraining.Snapshot? = null,
    val sportBounceSummary: SportBounceBackSummary = SportBounceBackSummary(null, 0, null, emptyList()),
)

@Immutable
private data class StrainDayCoreData(
    val selectedDate: LocalDate,
    val coreRevision: Long,
    val dismissedWorkouts: List<String> = emptyList(),
    val day: CoreRead.Day?,
    val hrPoints: List<CoreRead.HeartPoint>,
    val provenance: GooseDayProvenance?,
    val dayEffort: CoreWorkoutEffort.DayEffort? = null,
    val trainingLoad: CoreTrainingLoad.Output? = null,
)

@Immutable
private data class StrainDetailData(
    val day: CoreRead.Day?,
    val hrPoints: List<CoreRead.HeartPoint>,
    val provenance: GooseDayProvenance?,
    val dayEffort: CoreWorkoutEffort.DayEffort? = null,
    val trainingLoad: CoreTrainingLoad.Output? = null,
    val strengthReport: CoreTrainingReports.Strength? = null,
    val trainingSnapshot: CoreTraining.Snapshot? = null,
    val sportBounceSummary: SportBounceBackSummary = SportBounceBackSummary(null, 0, null, emptyList()),
    val dismissedWorkouts: List<String> = emptyList(),
)

@Composable
private fun rememberStrainSnapshots(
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

private suspend fun loadStrainRollingHorizonOffMain(
    context: android.content.Context,
    viewModel: AppViewModel,
    horizonAnchorDate: LocalDate,
    workouts: List<WorkoutRow>,
    recentDays: List<DailyMetric>,
    zone: ZoneId,
): StrainRollingHorizonData = withContext(Dispatchers.IO) {
    CoreRead.open(context)
    val dismissed = runCatchingCancellable {
        viewModel.repo.dismissedDetectedUnion(viewModel.activeStrapId)
            .map { "${it.startTs}:${it.endTs}" }
    }.getOrNull().orEmpty()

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
    val dismissed = dismissedOverride ?: runCatchingCancellable {
        viewModel.repo.dismissedDetectedUnion(viewModel.activeStrapId)
            .map { "${it.startTs}:${it.endTs}" }
    }.getOrNull().orEmpty()

    val dayEffort = runCatchingCancellable {
        CoreWorkoutEffort.readDay(
            context = context,
            day = dayKey,
            restingHr = day?.restingHr,
            dismissedWorkouts = dismissed,
        )
    }.getOrNull()

    val isLiveToday = selectedDate == LocalDate.now(zone)
    val profile = if (isLiveToday) {
        runCatchingCancellable { ProfileStore.from(context.applicationContext) }.getOrNull()
    } else null
    val maxHrVal = profile?.hrMax?.toDouble() ?: 190.0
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
        trainingLoad = trainingLoad,
    )
}

@Composable
fun GooseStrainDetailScreen(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onStartActivity: () -> Unit,
    onAddPastActivity: () -> Unit,
    onOpenWorkout: (WorkoutRow) -> Unit = {},
    onOpenTimeline: () -> Unit,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit = { _, _ -> },
    onOpenBodyLoadPk: (epochDay: Long) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val inputs = rememberGooseSnapshotKeyInputs(viewModel)
    val coreRevision = inputs.coreRevision
    val workouts by viewModel.workouts.collectAsStateWithLifecycle()
    val recentDays by viewModel.recentDays.collectAsStateWithLifecycle()

    var showProgressionView by rememberSaveable(selectedDate.toString()) { mutableStateOf(false) }
    var progressionExerciseId by rememberSaveable(selectedDate.toString()) { mutableStateOf<String?>(null) }
    var progressionMuscleId by rememberSaveable(selectedDate.toString()) { mutableStateOf<String?>(null) }

    if (showProgressionView) {
        RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    }

    val zone = ZoneId.of(inputs.zoneId)
    val todayDate = remember(coreRevision, zone) { LocalDate.now(zone) }
    val horizonKey = remember(selectedDate, todayDate, coreRevision, workouts, recentDays) {
        buildStrainHorizonKey(
            selectedDate = selectedDate,
            todayDate = todayDate,
            coreRevision = coreRevision,
            workouts = workouts,
            recentDays = recentDays,
        )
    }

    val (rollingData, dayData) = rememberStrainSnapshots(
        viewModel, selectedDate, todayDate, horizonKey.horizonAnchorDate, workouts, recentDays, inputs, zone,
    )

    val isLiveToday = selectedDate == todayDate
    val data = remember(dayData, rollingData, isLiveToday) {
        val d = dayData ?: return@remember null
        StrainDetailData(
            day = d.day,
            hrPoints = d.hrPoints,
            provenance = d.provenance,
            dayEffort = d.dayEffort,
            trainingLoad = d.trainingLoad,
            strengthReport = rollingData?.strengthReport,
            trainingSnapshot = if (isLiveToday) rollingData?.trainingSnapshot else null,
            sportBounceSummary = rollingData?.sportBounceSummary ?: SportBounceBackSummary(null, 0, null, emptyList()),
            dismissedWorkouts = rollingData?.dismissedWorkouts ?: d.dismissedWorkouts,
        )
    }

    AnimatedContent(
        targetState = showProgressionView,
        transitionSpec = { GooseMotion.drillTransition(targetState) },
        label = "strain_strength_progression",
    ) { isProgressionOpen ->
        if (isProgressionOpen) {
            GooseStrengthProgressionView(
                initialExerciseId = progressionExerciseId,
                dismissedWorkouts = rollingData?.dismissedWorkouts.orEmpty(),
                onBack = { showProgressionView = false },
                initialMuscleId = progressionMuscleId,
                initialStrengthReport = rollingData?.strengthReport,
                initialSnapshot = rollingData?.trainingSnapshot,
            )
        } else {
            StrainDetailContentScaffold(
                selectedDate = selectedDate,
                zone = zone,
                viewModel = viewModel,
                workouts = workouts,
                coreRevision = coreRevision,
                data = data,
                onBack = onBack,
                onStartActivity = onStartActivity,
                onAddPastActivity = onAddPastActivity,
                onOpenWorkout = onOpenWorkout,
                onOpenTimeline = onOpenTimeline,
                onOpenDoseDetail = onOpenDoseDetail,
                onOpenBodyLoadPk = onOpenBodyLoadPk,
                onOpenProgression = { exId ->
                    progressionExerciseId = exId
                    progressionMuscleId = null
                    showProgressionView = true
                },
                onOpenMuscleProgression = { mId ->
                    progressionExerciseId = null
                    progressionMuscleId = mId
                    showProgressionView = true
                },
                onDecideAmbiguousPair = { ids, merge ->
                    scope.launch(Dispatchers.IO) {
                        if (CoreTrainingLoad.decidePair(ids, merge)) {
                            CoreReaderState.noteDataChanged()
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun StrainDetailContentScaffold(
    selectedDate: LocalDate,
    zone: ZoneId,
    viewModel: AppViewModel,
    workouts: List<WorkoutRow>,
    coreRevision: Long,
    data: StrainDetailData?,
    onBack: () -> Unit,
    onStartActivity: () -> Unit,
    onAddPastActivity: () -> Unit,
    onOpenWorkout: (WorkoutRow) -> Unit,
    onOpenTimeline: () -> Unit,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit,
    onOpenBodyLoadPk: (epochDay: Long) -> Unit,
    onOpenProgression: (String?) -> Unit,
    onOpenMuscleProgression: (String) -> Unit,
    onDecideAmbiguousPair: (List<String>, Boolean) -> Unit,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val fallbackMaxHr = remember {
        runCatching { ProfileStore.from(context.applicationContext).hrMax }.getOrDefault(190)
    }
    val maxHr = remember(data?.dayEffort?.effort?.hrMax, fallbackMaxHr) {
        data?.dayEffort?.effort?.hrMax?.takeIf { it.isFinite() && it > 0.0 }?.roundToInt() ?: fallbackMaxHr
    }
    val dayWindow = remember(selectedDate, zone) { GooseChartTimeMath.localDayWindow(selectedDate, zone) }
    val zones = remember(data?.dayEffort?.effort?.zoneMinutes, data?.hrPoints, dayWindow, maxHr) {
        val auth = data?.dayEffort?.effort?.zoneMinutes
        if (auth != null && auth.size == 5) {
            GooseWorkoutHrMath.slicesFromAuthoritativeMinutes(auth)
        } else {
            GooseWorkoutHrMath.computeActiveZoneSlicesFromSamples(
                samples = data?.hrPoints.orEmpty().map { TimedDatum(it.ts, it.bpm) },
                activeWindow = dayWindow,
                maxHr = maxHr,
                maxJoinGapS = 600L,
            )
        }
    }
    val dayWorkouts = remember(workouts, selectedDate, zone) {
        workouts.filter {
            Instant.ofEpochSecond(it.startTs).atZone(zone).toLocalDate() == selectedDate
        }.sortedByDescending { it.startTs }
    }

    val nowSec = remember(selectedDate, coreRevision) {
        val (_, endSec) = GooseTelemetryMath.localDayBoundsEpoch(selectedDate, zone)
        minOf(endSec, System.currentTimeMillis() / 1000L)
    }
    val todayDate = remember(selectedDate, coreRevision, zone) {
        LocalDate.now(zone)
    }
    val dayStrain0To21 = remember(data?.dayEffort?.effort?.value, data?.day?.effort) {
        GooseLogic.effortToWhoopStrain(data?.dayEffort?.effort?.value ?: data?.day?.effort)
    }
    val trainingCtx = remember(
        selectedDate,
        todayDate,
        data?.day?.charge,
        dayStrain0To21,
        data?.trainingLoad,
        data?.strengthReport,
        data?.trainingSnapshot,
        nowSec,
        zone,
    ) {
        resolveStrainScreenTrainingContext(
            selectedDate = selectedDate,
            todayDate = todayDate,
            charge = data?.day?.charge,
            dayStrain0To21 = dayStrain0To21,
            trainingLoad = data?.trainingLoad,
            strengthReport = data?.strengthReport,
            trainingSnapshot = data?.trainingSnapshot,
            nowEpochSec = nowSec,
            zone = zone,
        )
    }
    val prescription = trainingCtx.prescription
    val dualLaneModel = trainingCtx.dualLaneModel
    val muscleSummary = trainingCtx.muscleSummary
    val portraitScrollState = rememberScrollState()
    if (LocalGooseLandscapeFullScreenActive.current) {
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument)
            .navigationBarsPadding(),
    ) {
        GooseSubpageHeader(
            title = "Strain & Activities",
            subtitle = "$selectedDate · STRAIN",
            onBack = onBack,
            instrumentMode = true,
        )
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(portraitScrollState),
            ) {
                StrainHeroPanel(
                    day = data?.day,
                    dayEffortResult = data?.dayEffort?.effort,
                    hrPoints = data?.hrPoints.orEmpty(),
                    dayWindow = dayWindow,
                    dayWorkouts = dayWorkouts,
                    zones = zones,
                    maxHr = maxHr,
                    zone = zone,
                    prescription = prescription,
                    onStartActivity = onStartActivity,
                    onAddPastActivity = onAddPastActivity,
                )

                if (dualLaneModel != null) {
                    Spacer(Modifier.height(12.dp))
                    GooseDualLaneLoadPanel(
                        model = dualLaneModel,
                        onDecideAmbiguousPair = onDecideAmbiguousPair,
                    )
                }

                if (muscleSummary != null &&
                    (muscleSummary.items.isNotEmpty() || muscleSummary.unattributedSets > 0 || muscleSummary.trackedExerciseCount > 0)
                ) {
                    Spacer(Modifier.height(12.dp))
                    GooseMuscleFreshnessStrip(
                        summary = muscleSummary,
                        onOpenProgression = onOpenProgression,
                        onOpenMuscle = onOpenMuscleProgression,
                    )
                }

                Spacer(Modifier.height(12.dp))

                StrainRecordedActivitiesPanel(
                    viewModel = viewModel,
                    selectedDate = selectedDate,
                    dayWorkouts = dayWorkouts,
                    strengthReport = data?.strengthReport,
                    onStartActivity = onStartActivity,
                    onOpenWorkout = onOpenWorkout,
                )

                Spacer(Modifier.height(12.dp))

                StrainPkActivitiesHost(
                    selectedDate = selectedDate,
                    dayWorkouts = dayWorkouts,
                    coreRevision = coreRevision,
                    onOpenDoseDetail = onOpenDoseDetail,
                    onOpenBodyLoadPk = onOpenBodyLoadPk,
                )

                Spacer(Modifier.height(12.dp))

                StrainHeartRateZonesPanel(
                    zones = zones,
                    maxHr = maxHr,
                )

                Spacer(Modifier.height(12.dp))

                GooseStrainSportCostSummaryPanel(
                    summary = data?.sportBounceSummary ?: SportBounceBackSummary(null, 0, null, emptyList()),
                )

                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                    GooseHairlineRow(
                        icon = Icons.Rounded.Timeline,
                        iconTint = tokens.contentSecondary,
                        title = "Full-Day Timeline",
                        subtitle = "24h cardiac trace, sleep & day events",
                        onClick = onOpenTimeline,
                    )
                    GooseHairlineDivider()
                    Spacer(Modifier.height(10.dp))
                    GooseProvenanceCaption(provenance = data?.provenance)
                }
                Spacer(Modifier.height(32.dp))
            }
            GooseBottomEdgeScrim(modifier = Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
private fun StrainHeroPanel(
    day: CoreRead.Day?,
    dayEffortResult: com.noop.analytics.EffortScore.EffortResult?,
    hrPoints: List<CoreRead.HeartPoint>,
    dayWindow: EpochWindow,
    dayWorkouts: List<WorkoutRow>,
    zones: List<HrZoneSlice>,
    maxHr: Int,
    zone: ZoneId,
    prescription: DailyLoadPrescription,
    onStartActivity: () -> Unit,
    onAddPastActivity: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val target = remember(prescription.targetMin, prescription.targetMax, prescription.adjustment) {
        StrainTargetBand(prescription.targetMin, prescription.targetMax, prescription.adjustment)
    }
    val dayCoverageText = GooseLogic.formatCoveragePercent(
        dayEffortResult?.coverage,
        dayEffortResult?.lowCoverage == true,
    )
    GooseInstrumentPanel(
        title = "DAY STRAIN",
        trailing = if (dayCoverageText != null) {
            "LOW COVERAGE"
        } else {
            "TARGET ${GooseLogic.formatStrain(target.min)}–${GooseLogic.formatStrain(target.max)}"
        },
        trailingColor = if (dayCoverageText != null) tokens.signalWarning else tokens.signalStrain,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom,
        ) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = GooseLogic.formatStrainFromEffort(day?.effort),
                    style = GooseType.MonoHero.copy(fontSize = 44.sp, lineHeight = 48.sp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "/ 21.0",
                    style = GooseType.MonoCaption.copy(fontSize = 14.sp),
                    modifier = Modifier.padding(bottom = 7.dp),
                )
            }
        }
        Spacer(Modifier.height(14.dp))
        val chronographModel = remember(
            hrPoints,
            dayWindow,
            dayWorkouts,
            dayEffortResult?.restingHR,
            day?.restingHr,
            maxHr,
            target,
            dayEffortResult?.value,
            day?.effort,
        ) {
            val restingHr = dayEffortResult?.restingHR?.takeIf { it.isFinite() && it > 0.0 }
                ?: day?.restingHr?.toDouble()
                ?: 60.0
            val authStrain = GooseLogic.effortToWhoopStrain(dayEffortResult?.value ?: day?.effort)
            computeCumulativeStrainChronograph(
                hrPoints = hrPoints.map { TimedDatum(it.ts, it.bpm) },
                dayWindow = dayWindow,
                workouts = dayWorkouts,
                restingHr = restingHr,
                maxHr = maxHr.toDouble(),
                target = target,
                authoritativeDayStrain0To21 = authStrain,
            )
        }
        GooseStrainChronograph(
            model = chronographModel,
            zone = zone,
        )
        if (dayCoverageText != null) {
            Spacer(Modifier.height(10.dp))
            GooseInstrumentKvRow(
                key = "HR COVERAGE",
                value = dayCoverageText,
                valueColor = tokens.signalWarning,
                showRule = false,
            )
        }
        val strainSummary = remember(day?.effort, dayEffortResult, dayWorkouts, zones, target) {
            summarizeDayStrainMetrics(
                dayEffortScore = day?.effort,
                dayEffortResult = dayEffortResult,
                dayWorkouts = dayWorkouts,
                zoneTotalMinutes = zones.sumOf { it.minutes },
                target = target,
            )
        }
        Spacer(Modifier.height(12.dp))
        DayStrainSummaryStrip(summary = strainSummary)
        Spacer(Modifier.height(12.dp))
        GooseDailyLoadPrescriptionSlab(prescription = prescription)
        Spacer(Modifier.height(14.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GoosePrimaryButton(
                text = "Start Activity",
                onClick = onStartActivity,
                modifier = Modifier.weight(1f),
            )
            GooseGhostButton(
                text = "Add Past",
                onClick = onAddPastActivity,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun StrainRecordedActivitiesPanel(
    viewModel: AppViewModel,
    selectedDate: LocalDate,
    dayWorkouts: List<WorkoutRow>,
    strengthReport: CoreTrainingReports.Strength?,
    onStartActivity: () -> Unit,
    onOpenWorkout: (WorkoutRow) -> Unit,
) {
    val tokens = GooseTheme.tokens
    GooseInstrumentPanel(
        title = "RECORDED ACTIVITIES",
        trailing = "${dayWorkouts.size} LOGGED",
    ) {
        GooseActivityConfirmation(viewModel, selectedDate, "sheet", matchDate = true)
        if (dayWorkouts.isEmpty()) {
            GooseStatusStrip(
                title = "No activities recorded",
                detail = "Start a live workout or backfill a past session for $selectedDate",
                actionLabel = "START",
                onAction = onStartActivity,
            )
        } else {
            dayWorkouts.forEachIndexed { idx, w ->
                val prCount = remember(w, strengthReport) {
                    StrengthSessionHighlightResolver.countEarnedRecordsForWorkout(w, strengthReport)
                }
                if (prCount > 0) {
                    val durationMin = (w.durationS ?: (w.endTs - w.startTs).toDouble()) / 60.0
                    val timeWindow = "${GooseLogic.formatEpochTime(w.startTs)} – ${GooseLogic.formatEpochTime(w.endTs)}"
                    val prLabel = if (prCount == 1) "1 NEW PR" else "$prCount NEW PRs"
                    val subtitle = "$timeWindow · ${GooseLogic.formatDurationMinutes(durationMin)}" +
                        (w.avgHr?.let { " · $it bpm" } ?: "") + " · $prLabel"
                    GooseHairlineRow(
                        icon = Icons.Rounded.FitnessCenter,
                        iconTint = tokens.signalRecoveryHigh,
                        title = WorkoutEditing.displaySport(w.sport),
                        subtitle = subtitle,
                        trailingText = w.strain?.let { GooseLogic.formatStrainFromEffort(it) },
                        trailingColor = tokens.contentPrimary,
                        onClick = { onOpenWorkout(w) },
                    )
                } else {
                    GooseActivityRow(workout = w, onClick = { onOpenWorkout(w) })
                }
                if (idx < dayWorkouts.lastIndex) GooseHairlineDivider()
            }
        }
    }
}

@Composable
private fun StrainHeartRateZonesPanel(
    zones: List<HrZoneSlice>,
    maxHr: Int,
) {
    GooseInstrumentPanel(
        title = "HEART RATE ZONES",
        trailing = "MAX $maxHr BPM",
    ) {
        zones.forEachIndexed { idx, slice ->
            val zColor = GooseColors.ZoneColors.getOrElse(idx) { GooseColors.Strain }
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Z${slice.zone} · ${slice.name.uppercase()} (${slice.rangeLabel})",
                        style = GooseType.MonoCaption.copy(color = GooseColors.Bone, fontSize = 11.sp),
                    )
                    Text(
                        text = GooseLogic.formatDurationMinutes(slice.minutes),
                        style = GooseType.MonoValue.copy(fontSize = 12.sp, color = zColor),
                    )
                }
                Spacer(Modifier.height(6.dp))
                GooseMicroTickBar(
                    fraction = slice.fraction,
                    accent = zColor,
                    segments = 20,
                    height = 10.dp,
                )
            }
            if (idx < zones.lastIndex) Spacer(Modifier.height(12.dp))
        }
    }
}

internal fun strainTargetWindowFractions(target: StrainTargetBand): Pair<Float, Float> {
    val lo = (target.min / 21.0).coerceIn(0.0, 1.0).toFloat()
    val hi = (target.max / 21.0).coerceIn(lo.toDouble(), 1.0).toFloat()
    return lo to hi
}

internal data class DayStrainSummaryMetrics(
    val activeDurationText: String,
    val activeSubText: String,
    val workoutDurationText: String,
    val workoutSubText: String,
    val strainValueText: String,
    val strainSubText: String,
)

internal fun summarizeDayStrainMetrics(
    dayEffortScore: Double?,
    dayEffortResult: com.noop.analytics.EffortScore.EffortResult?,
    dayWorkouts: List<WorkoutRow>,
    zoneTotalMinutes: Double,
    target: StrainTargetBand,
): DayStrainSummaryMetrics {
    val creditedMin = dayEffortResult?.creditedMinutes?.takeIf { it.isFinite() && it > 0.0 }
    val activeMin = creditedMin ?: zoneTotalMinutes.takeIf { it.isFinite() && it > 0.0 }
    val coverageSub = dayEffortResult?.coverage?.takeIf { it.isFinite() }?.let {
        "${(it * 100.0).roundToInt().coerceIn(0, 100)}% HR COV"
    } ?: "Z1–Z5 LOAD"

    val workoutMin = dayWorkouts.sumOf { w ->
        val sec = w.durationS ?: (w.endTs - w.startTs).coerceAtLeast(0L).toDouble()
        (sec / 60.0).coerceAtLeast(0.0)
    }
    val workoutDuration = if (dayWorkouts.isNotEmpty()) {
        GooseLogic.formatDurationMinutes(workoutMin)
    } else {
        "0m"
    }
    val workoutSub = GooseLogic.formatSessionCount(dayWorkouts.size)

    val peakWorkoutEffort = dayWorkouts.mapNotNull { it.strain?.takeIf { s -> s.isFinite() } }.maxOrNull()
    val dayStrainText = GooseLogic.formatStrainFromEffort(dayEffortResult?.value ?: dayEffortScore)
    val (strainVal, strainSub) = if (peakWorkoutEffort != null) {
        GooseLogic.formatStrainFromEffort(peakWorkoutEffort) to "OF $dayStrainText DAY"
    } else {
        dayStrainText to "TGT ${GooseLogic.formatStrain(target.min)}–${GooseLogic.formatStrain(target.max)}"
    }

    return DayStrainSummaryMetrics(
        activeDurationText = activeMin?.let { GooseLogic.formatDurationMinutes(it) } ?: "—",
        activeSubText = coverageSub,
        workoutDurationText = workoutDuration,
        workoutSubText = workoutSub,
        strainValueText = strainVal,
        strainSubText = strainSub,
    )
}

@Composable
private fun DayStrainSummaryStrip(
    summary: DayStrainSummaryMetrics,
) {
    val tokens = GooseTheme.tokens
    Column(modifier = Modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(0.5.dp)
                .background(tokens.borderHairline),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StrainSummaryCol(
                label = "ACTIVE",
                value = summary.activeDurationText,
                sub = summary.activeSubText,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .width(0.5.dp)
                    .fillMaxHeight()
                    .background(tokens.borderGridRule),
            )
            StrainSummaryCol(
                label = "WORKOUTS",
                value = summary.workoutDurationText,
                sub = summary.workoutSubText,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .width(0.5.dp)
                    .fillMaxHeight()
                    .background(tokens.borderGridRule),
            )
            StrainSummaryCol(
                label = "PEAK / DAY",
                value = summary.strainValueText,
                sub = summary.strainSubText,
                valueColor = tokens.signalStrain,
                modifier = Modifier.weight(1f),
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(0.5.dp)
                .background(tokens.borderHairline),
        )
    }
}

@Composable
private fun StrainSummaryCol(
    label: String,
    value: String,
    sub: String,
    valueColor: Color = GooseTheme.tokens.contentPrimary,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = modifier.padding(horizontal = 6.dp),
        horizontalAlignment = Alignment.Start,
    ) {
        Text(
            text = label,
            style = GooseType.MonoLabel.copy(fontSize = 8.5.sp, color = tokens.contentTertiary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = value,
            style = GooseType.MonoValue.copy(fontSize = 13.sp, color = valueColor),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(1.dp))
        Text(
            text = sub,
            style = GooseType.MonoCaption.copy(fontSize = 9.sp, color = tokens.contentTertiary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
