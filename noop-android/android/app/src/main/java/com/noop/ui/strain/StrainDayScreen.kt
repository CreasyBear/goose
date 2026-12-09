package com.noop.ui.strain

import com.noop.data.NamedWeekRange
import androidx.compose.runtime.State
import com.noop.data.readNamedWeekSources
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.RegisterGooseLandscapeBlocker
import com.noop.ui.biohack.SubstancesWeekScreen
import com.noop.ui.designsystem.buildNamedWeek
import com.noop.ui.rememberGooseSnapshotKeyInputs
import com.noop.ui.designsystem.weekReadIsCurrent
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.noop.core.CoreReaderState
import com.noop.core.CoreTrainingLoad
import com.noop.data.WorkoutRow
import com.noop.ui.AppViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId

@Composable
fun StrainDayScreen(
    selectedDate: LocalDate,
    substances: Boolean,
    onSelectDate: (LocalDate) -> Unit,
    onOpenSubstancesWeek: (LocalDate) -> Unit,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onStartActivity: () -> Unit,
    onAddPastActivity: () -> Unit,
    onOpenWorkout: (WorkoutRow) -> Unit = {},
    onOpenTimeline: (LocalDate) -> Unit,
    onOpenMetric: (GooseMetricKey, LocalDate) -> Unit,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit = { _, _ -> },
    onOpenBodyLoadPk: (epochDay: Long) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val visitZone = rememberSaveable { ZoneId.systemDefault().id }
    val inputs = rememberGooseSnapshotKeyInputs(viewModel).copy(zoneId = visitZone)
    val coreRevision = inputs.coreRevision
    val storedWorkouts by viewModel.workouts.collectAsStateWithLifecycle()
    // A8: one collapse of the strap + Health Connect copies of a session, so the hero count, the week and the list
    // rows all count the same sessions. Idempotent on a list the read path already collapsed.
    val workouts = remember(storedWorkouts) { strainDayWorkouts(storedWorkouts) }
    val zone = remember(visitZone) { ZoneId.of(visitZone) }
    var todayDate by remember(zone) { mutableStateOf(LocalDate.now(zone)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { todayDate = LocalDate.now(zone) }
    val range = remember(selectedDate, zone) { NamedWeekRange.containing(selectedDate, zone) }
    val owner = LocalLifecycleOwner.current
    var sources by remember(range, inputs.readerScope, inputs.biohackGeneration) { mutableStateOf<com.noop.data.NamedWeekSources?>(null) }
    var retry by remember { mutableStateOf(0) }
    LaunchedEffect(owner, range, inputs, todayDate, retry, substances) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val loaded = readNamedWeekSources(context, range, todayDate, substances)
            if (inputs.weekReadIsCurrent()) sources = loaded
        }
    }
    val week = remember(range, todayDate, sources, workouts) {
        sources?.let { buildNamedWeek(range, todayDate, it.effort, workouts, it.doses, it.nights) }
    }
    if (substances) {
        SubstancesWeekScreen(week, range, selectedDate, todayDate, inputs, onSelectDate,
            onBack, onOpenDoseDetail, onOpenBodyLoadPk, onRetry = { retry++ })
        return
    }
    val recentDays by viewModel.recentDays.collectAsStateWithLifecycle()

    var section by rememberSaveable { mutableStateOf<StrainSection?>(null) }
    var showProgressionView by rememberSaveable(selectedDate.toString()) { mutableStateOf(false) }
    var progressionExerciseId by rememberSaveable(selectedDate.toString()) { mutableStateOf<String?>(null) }
    var progressionMuscleId by rememberSaveable(selectedDate.toString()) { mutableStateOf<String?>(null) }

    BackHandler(enabled = showProgressionView) { showProgressionView = false }
    if (showProgressionView) {
        RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    }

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
            steps = d.steps,
            burn = d.burn,
            trainingLoad = d.trainingLoad,
            strengthReport = rollingData?.strengthReport,
            trainingSnapshot = if (isLiveToday) rollingData?.trainingSnapshot else null,
            sportBounceSummary = rollingData?.sportBounceSummary ?: SportBounceBackSummary(null, 0, null, emptyList()),
            dismissedWorkouts = rollingData?.dismissedWorkouts ?: d.dismissedWorkouts,
        )
    }

    val pageState = rememberSaveableStateHolder()
    showProgressionView.let { isProgressionOpen ->
        if (isProgressionOpen) {
            StrengthProgressionScreen(
                initialExerciseId = progressionExerciseId,
                dismissedWorkouts = rollingData?.dismissedWorkouts.orEmpty(),
                onBack = { showProgressionView = false },
                initialMuscleId = progressionMuscleId,
                initialStrengthReport = rollingData?.strengthReport,
                initialSnapshot = rollingData?.trainingSnapshot,
            )
        } else pageState.SaveableStateProvider("strain") {
            StrainDayContent(
                selectedDate = selectedDate,
                section = section,
                onSection = { section = it },
                todayDate = todayDate,
                week = week,
                range = range,
                onSelectDate = onSelectDate,
                onOpenSubstancesWeek = { onOpenSubstancesWeek(selectedDate) },
                onRetry = { retry++ },
                zone = zone,
                activityConfirmation = { ActivityConfirmation(viewModel, selectedDate, "sheet", matchDate = true) },
                workouts = workouts,
                coreRevision = coreRevision,
                data = data,
                onBack = onBack,
                onStartActivity = onStartActivity,
                onAddPastActivity = onAddPastActivity,
                onOpenWorkout = onOpenWorkout,
                onOpenTimeline = { onOpenTimeline(selectedDate) },
                onOpenMetric = { onOpenMetric(it, selectedDate) },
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

/** The sessions the Strain day shows: cross-source duplicates of one activity collapsed into the richer row (A8). */
internal fun strainDayWorkouts(rows: List<com.noop.data.WorkoutRow>): List<com.noop.data.WorkoutRow> =
    com.noop.ui.WorkoutEditing.dedupCrossSource(rows)
