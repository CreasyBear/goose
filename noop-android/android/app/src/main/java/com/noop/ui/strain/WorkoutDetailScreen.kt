package com.noop.ui.strain

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.noop.ui.GooseLogic
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.core.CoreReaderState
import com.noop.prefs.ProfileStore
import com.noop.data.WorkoutRow
import com.noop.ui.AppViewModel
import com.noop.ui.WorkoutEditing
import com.noop.ui.designsystem.GooseTheme
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import kotlin.math.roundToInt

@Composable
fun WorkoutDetailScreen(
    workout: WorkoutRow,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit = { _, _ -> },
    onOpenBodyLoadPk: (epochDay: Long) -> Unit = {},
    onPreviousSessions: ((WorkoutRow) -> Unit)? = null,
    onWorkoutSaved: (WorkoutRow) -> Unit = {},
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val trackedStop by viewModel.trackedRecoveryStop.collectAsStateWithLifecycle()
    var activeWorkout by remember(workout) { mutableStateOf(workout) }
    val authoritativeStop = GooseLogic.matchesTrackedStop(activeWorkout, trackedStop)
    var localRpeMutationRevision by remember { mutableLongStateOf(-1L) }
    var inFlightLocalRpeMutations by remember { mutableIntStateOf(0) }
    var highlightedZone by rememberSaveable(activeWorkout.deviceId, activeWorkout.startTs, activeWorkout.endTs) { mutableStateOf<Int?>(null) }
    var scrubTimestampSec by rememberSaveable(activeWorkout.deviceId, activeWorkout.startTs, activeWorkout.endTs) { mutableStateOf<Long?>(null) }
    var showEditSheet by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var deleteError by remember { mutableStateOf<String?>(null) }
    var deleteBusy by remember { mutableStateOf(false) }
    var showProgressionView by rememberSaveable(activeWorkout.deviceId, activeWorkout.startTs, activeWorkout.endTs) { mutableStateOf(false) }
    var progressionExerciseId by rememberSaveable(activeWorkout.deviceId, activeWorkout.startTs, activeWorkout.endTs) { mutableStateOf<String?>(null) }

    val zone = ZoneId.systemDefault()
    val workoutDate = Instant.ofEpochSecond(activeWorkout.startTs).atZone(zone).toLocalDate()
    val resolvedHrMax by ProfileStore.resolvedHrMax.collectAsStateWithLifecycle() // the core's HRmax, refreshed off main
    val fallbackMaxHr = remember(resolvedHrMax) { ProfileStore.from(context.applicationContext).hrMax }
    val distanceUnitSystem = rememberDistanceUnitSystem()
    val detail = rememberWorkoutDetailSnapshot(
        viewModel, activeWorkout, workoutDate, zone, authoritativeStop, fallbackMaxHr,
        localRpeMutationRevision, inFlightLocalRpeMutations, distanceUnitSystem,
    )
    val loaded = detail.loaded
    val pkLoad = detail.pkLoad
    val fallbackRestingHr = detail.fallbackRestingHr
    var currentRpe by remember(activeWorkout) {
        mutableStateOf(loaded.sessionDetail?.rating?.rpe?.roundToInt())
    }
    LaunchedEffect(loaded.sessionDetail) {
        loaded.sessionDetail?.let { currentRpe = it.rating?.rpe?.roundToInt() }
    }

    val derived = rememberWorkoutDetailDerived(
        workout = activeWorkout,
        loaded = loaded,
        authoritativeStop = authoritativeStop,
        fallbackMaxHr = fallbackMaxHr,
        fallbackRestingHr = fallbackRestingHr,
        zone = zone,
        coreRevision = coreRevision,
    )
    val allWorkouts by viewModel.workouts.collectAsStateWithLifecycle()
    val previousSessions = remember(allWorkouts, activeWorkout) {
        allWorkouts.filter { it.sport.equals(activeWorkout.sport, ignoreCase = true) && it.startTs < activeWorkout.startTs }
            .sortedByDescending { it.startTs }
    }
    val canEditOrDelete = WorkoutEditing.classify(activeWorkout.source).let {
        it == com.noop.ui.WorkoutSource.MANUAL || it == com.noop.ui.WorkoutSource.DETECTED
    }

    showProgressionView.let { isProgressionOpen ->
        if (isProgressionOpen) {
            StrengthProgressionScreen(
                initialExerciseId = progressionExerciseId,
                dismissedWorkouts = loaded.dismissedWorkouts,
                onBack = { showProgressionView = false },
                initialStrengthReport = loaded.strengthReport,
                initialSnapshot = loaded.trainingSnapshot,
            )
        } else {
            WorkoutSessionContent(
                workout = activeWorkout,
                workoutDate = workoutDate,
                zone = zone,
                loaded = loaded,
                derived = derived,
                pkLoad = pkLoad,
                distanceUnitSystem = distanceUnitSystem,
                scrubTimestampSec = scrubTimestampSec,
                currentRpe = currentRpe,
                canEditOrDelete = canEditOrDelete,
                previousSessions = previousSessions,
                onBack = onBack,
                onPreviousSessions = onPreviousSessions?.let { open -> { open(activeWorkout) } },
                onScrubTimestampChanged = { scrubTimestampSec = it },
                onSelectRpe = { next ->
                    currentRpe = next
                    val rateId = loaded.resolvedSessionId.ifBlank {
                        GooseTrainingSessionResolver.candidateSessionIds(activeWorkout).first()
                    }
                    val dismissedList = loaded.dismissedWorkouts
                    val dayIso = workoutDate.toString()
                    scope.launch {
                        submitWorkoutRpeMutation(
                            sessionId = rateId,
                            rpe = next,
                            dayIso = dayIso,
                            dismissedWorkouts = dismissedList,
                            onMutationStartOnCaller = { inFlightLocalRpeMutations++ },
                            onMutationSettledOnCaller = { latestRevision ->
                                if (latestRevision != null) {
                                    localRpeMutationRevision = latestRevision
                                }
                                inFlightLocalRpeMutations = (inFlightLocalRpeMutations - 1).coerceAtLeast(0)
                            },
                        )
                    }
                },
                onOpenExerciseProgression = { exId ->
                    progressionExerciseId = exId
                    showProgressionView = true
                },
                onOpenDoseDetail = onOpenDoseDetail,
                onOpenBodyLoadPk = onOpenBodyLoadPk,
                onEdit = { showEditSheet = true },
                onDelete = { showDeleteConfirm = true },
            )
        }
    }

    if (showEditSheet) {
        ManualWorkoutSheet(
            selectedDate = workoutDate,
            editing = activeWorkout,
            viewModel = viewModel,
            initialRpe = currentRpe,
            existingSessionId = loaded.resolvedSessionId,
            onSaved = { updatedRow, updatedRpe ->
                activeWorkout = updatedRow
                currentRpe = updatedRpe
                onWorkoutSaved(updatedRow)
            },
            onDismiss = { showEditSheet = false },
        )
    }

    if (showDeleteConfirm) {
        ConfirmWorkoutDelete(
            workoutDate = workoutDate,
            error = deleteError,
            onDismiss = { showDeleteConfirm = false; deleteError = null },
            busy = deleteBusy,
            onConfirm = {
                deleteBusy = true
                scope.launch {
                    try {
                        if (viewModel.deleteWorkout(activeWorkout)) {
                            showDeleteConfirm = false
                            deleteError = null
                            onBack()
                        } else {
                            deleteError = "The activity was not deleted. Retry when ready."
                        }
                    } finally {
                        deleteBusy = false
                    }
                }
            },
        )
    }
}

