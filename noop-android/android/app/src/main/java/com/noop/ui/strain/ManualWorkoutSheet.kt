package com.noop.ui.strain

import com.noop.ui.device.ActivitySubmission
import com.noop.core.ActivitySuggestions
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.noop.ui.biohack.DoseDateTimeFields
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.GooseLogic
import com.noop.ui.RegisterGooseLandscapeBlocker
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.analytics.WorkoutSport
import com.noop.core.CoreReaderState
import com.noop.core.CoreTrainingSession
import com.noop.core.runCatchingCancellable
import com.noop.ingest.HealthConnectWriter
import com.noop.data.WorkoutRow
import com.noop.ui.AppViewModel
import com.noop.ui.WorkoutEditing
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseModalSheet
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStepperRow
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.rememberGooseDateFormats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal data class WorkoutSpan(val start: Long, val end: Long) {
    constructor(row: WorkoutRow) : this(row.startTs, row.endTs)
    val seconds get() = end - start
    fun shift(minutes: Int) = WorkoutSpan(start + minutes * 60L, end + minutes * 60L)
    fun resize(minutes: Int) = copy(end = start + (seconds + minutes * 60L).coerceIn(300L, 480 * 60L))
}

internal class WorkoutDraft(initialSport: String, initialSpan: WorkoutSpan) {
    var sport by mutableStateOf(initialSport)
    var span by mutableStateOf(initialSpan)
    var validationError by mutableStateOf<String?>(null)
    val submission = ActivitySubmission()
}

@Composable
internal fun rememberWorkoutDraft(suggestionId: String?, editing: WorkoutRow?, date: LocalDate, defaultSport: String): WorkoutDraft =
    remember(suggestionId ?: editing, if (suggestionId == null) date else null) {
        val span = if (suggestionId != null) WorkoutSpan(requireNotNull(editing)) else {
            val zone = ZoneId.systemDefault()
            val now = Instant.now().atZone(zone)
            val initial = editing?.let { Instant.ofEpochSecond(it.startTs).atZone(zone) }
                ?: if (date == com.noop.ui.logicalDay(now)) now.minusMinutes(60) else date.atTime(17, 0).atZone(zone)
            val start = initial.withMinute(initial.minute / 5 * 5).withSecond(0).toEpochSecond()
            val minutes = editing?.let { WorkoutEditing.spanDurationMin(it.startTs, it.endTs).coerceIn(5, 360) } ?: 45
            WorkoutSpan(start, start + minutes * 60L)
        }
        WorkoutDraft(editing?.let { WorkoutEditing.displaySport(it.sport) } ?: defaultSport, span)
    }

internal suspend fun executeManualWorkoutSave(
    workout: WorkoutRow,
    replacing: WorkoutRow?,
    dayIso: String,
    replacingDayIso: String? = null,
    initialRpe: Int? = null,
    selectedRpe: Int? = null,
    existingSessionId: String? = null,
    coreAvailable: Boolean,
    hcWritebackEnabled: Boolean,
    persistWorkout: suspend () -> Unit,
    readDismissedSpans: suspend () -> List<String> = { emptyList() },
    rateSession: suspend (sessionId: String, rpe: Double?, remove: Boolean, dismissed: List<String>) -> Unit,
    rescoreDay: suspend (String) -> Unit,
    noteDataChanged: () -> Unit,
    reloadWorkouts: () -> Unit,
    syncHealthConnect: suspend () -> Unit = {},
) {
    persistWorkout()
    if (coreAvailable) {
        val newSessionId = GooseTrainingSessionResolver.manualEnvelopeId(
            startTs = workout.startTs,
            rawSport = workout.sport,
            source = workout.source.ifBlank { "manual" },
        )
        val oldSessionId = replacing?.let { rep ->
            existingSessionId?.takeIf { it.isNotBlank() }
                ?: GooseTrainingSessionResolver.manualEnvelopeId(
                    startTs = rep.startTs,
                    rawSport = rep.sport,
                    source = rep.source.ifBlank { "manual" },
                )
        }
        if (selectedRpe != null) {
            val dismissed = readDismissedSpans()
            if (oldSessionId != null && oldSessionId != newSessionId && initialRpe != null) {
                rateSession(oldSessionId, null, true, dismissed)
            }
            rateSession(newSessionId, selectedRpe.toDouble(), false, dismissed)
        } else if (initialRpe != null) {
            val dismissed = readDismissedSpans()
            rateSession(oldSessionId ?: newSessionId, null, true, dismissed)
        }
    }
    rescoreDay(dayIso)
    if (replacingDayIso != null && replacingDayIso != dayIso) {
        rescoreDay(replacingDayIso)
    }
    noteDataChanged()
    reloadWorkouts()
    if (hcWritebackEnabled) {
        syncHealthConnect()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ManualWorkoutSheet(
    selectedDate: LocalDate,
    editing: WorkoutRow? = null,
    viewModel: AppViewModel,
    suggestionId: String? = null,
    onConfirmSuggestion: (suspend (WorkoutRow) -> com.noop.core.ActivitySuggestions.Outcome)? = null,
    initialRpe: Int? = null,
    existingSessionId: String? = null,
    onSaved: ((WorkoutRow, Int?) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    val zone = ZoneId.systemDefault()
    val sports = remember {
        val quick = QUICK_SPORT_NAMES.mapNotNull { q ->
            WorkoutSport.all.firstOrNull { it.name.equals(q, ignoreCase = true) }
        }
        val rest = WorkoutSport.all.filter { it !in quick }
        quick + rest
    }
    val draft = rememberWorkoutDraft(suggestionId, editing, selectedDate, sports.first().name)
    val submission = draft.submission
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true,
        confirmValueChange = { it != androidx.compose.material3.SheetValue.Hidden || !submission.busy })

    var selectedRpe by remember(editing, initialRpe) { mutableStateOf(initialRpe) }
    val baseDate = Instant.ofEpochSecond(draft.span.start).atZone(zone).toLocalDate()
    val allWorkouts by viewModel.workouts.collectAsStateWithLifecycle()
    var overlapAcknowledged by remember(draft.span) { mutableStateOf(false) }

    val dates = rememberGooseDateFormats()
    val recents = recentSportNames(allWorkouts)
    val hasStrapHr = editing?.avgHr != null

    GooseModalSheet(
        onDismissRequest = { if (!submission.busy) onDismiss() },
        sheetState = sheetState,
        title = if (editing != null) "Edit activity" else "Add past activity",
        subtitle = dates.dayMonthYear(baseDate),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
        ) {
            WorkoutSportList(sports, draft.sport, recents, enabled = !submission.busy) { draft.sport = it.name }
            GooseHairlineDivider()

            // The day and start time are fields of the sheet (the dose sheet's own date and time pickers), not the page's day.
            DoseDateTimeFields(draft.span.start, zone) { picked -> if (!submission.busy) draft.span = draft.span.shift(((picked - draft.span.start) / 60).toInt()) }
            GooseHairlineDivider()
            GooseStepperRow(
                title = "Duration",
                subtitle = null,
                valueText = GooseLogic.formatDurationMinutes(draft.span.seconds / 60.0),
                onDecrement = { if (!submission.busy) draft.span = draft.span.resize(-5) },
                onIncrement = { if (!submission.busy) draft.span = draft.span.resize(5) },
            )
            GooseHairlineDivider()

            // Ratings attach to a stored workout.
            if (onConfirmSuggestion == null) {
                GooseStepperRow(
                    title = if (isStrengthSportName(draft.sport)) "Session effort (strength load)" else "Session effort (optional)",
                    subtitle = "How hard it felt, 1 to 10",
                    valueText = selectedRpe?.let { "$it of 10" } ?: "Not rated",
                    onDecrement = { selectedRpe = selectedRpe?.let { if (it > 1) it - 1 else null } },
                    onIncrement = { selectedRpe = ((selectedRpe ?: 0) + 1).coerceAtMost(10) },
                    canDecrement = selectedRpe != null && !submission.busy,
                    canIncrement = (selectedRpe ?: 0) < 10 && !submission.busy,
                )
                GooseHairlineDivider()
            }

            // Decision 15: said before saving, not discovered afterwards as a silent 0.0.
            if (onConfirmSuggestion == null) {
                Spacer(Modifier.height(GooseSpacing.S8))
                Text(
                    text = if (hasStrapHr) "Strain uses the heart rate already recorded for this activity."
                    else "Counts toward strain only if your strap recorded heart rate for this time. With none, it shows no strain and is not counted.",
                    style = GooseType.Caption.copy(color = tokens.contentSecondary),
                )
            }

            (draft.validationError ?: submission.error)?.let { err ->
                Spacer(Modifier.height(GooseSpacing.S8))
                Text(err, style = GooseType.Body.copy(color = tokens.signalWarning))
            }

            Spacer(Modifier.height(GooseSpacing.S12))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12),
            ) {
                GooseGhostButton(
                    text = "Cancel",
                    onClick = onDismiss,
                    enabled = !submission.busy,
                    modifier = Modifier.weight(1f),
                )
                GoosePrimaryButton(
                    text = if (submission.busy) "Saving…" else if (editing != null) "Save changes" else "Save activity",
                    enabled = !submission.busy,
                    onClick = {
                        val nowSec = System.currentTimeMillis() / 1000L
                        val built = WorkoutEditing.buildManualRowFromSpan(
                            deviceId = viewModel.activeStrapId,
                            startSeconds = draft.span.start,
                            endSeconds = draft.span.end,
                            sport = draft.sport,
                            avgHr = editing?.avgHr,
                            energyKcal = editing?.energyKcal,
                            nowSeconds = nowSec,
                            distanceM = editing?.distanceM,
                        )
                        if (built == null) {
                            draft.validationError = "End time must be in the past and at least 1 minute after start."
                            return@GoosePrimaryButton
                        }
                        val preserved = WorkoutEditing.preservingCaptured(built, editing)
                        if (onConfirmSuggestion != null) {
                            draft.validationError = null
                            scope.launch { submission.submit(onDismiss) { onConfirmSuggestion(preserved) } }
                            return@GoosePrimaryButton
                        }
                        val replacing = WorkoutEditing.replacingRowFor(editing, isCopy = false)
                        val overlaps = allWorkouts.any {
                            it.startTs < preserved.endTs && it.endTs > preserved.startTs &&
                                !(replacing != null && it.startTs == replacing.startTs && it.endTs == replacing.endTs)
                        }
                        if (overlaps && !overlapAcknowledged) {
                            overlapAcknowledged = true
                            draft.validationError = "This overlaps another activity. Tap save again to keep both."
                            return@GoosePrimaryButton
                        }
                        val rpeVal = selectedRpe
                        val dayIso = baseDate.toString()
                        val replacingDayIso = replacing?.let {
                            Instant.ofEpochSecond(it.startTs).atZone(zone).toLocalDate().toString()
                        }
                        val appCtx = context.applicationContext
                        draft.validationError = null
                        scope.launch {
                            submission.submit(onDismiss) {
                                val written = runCatchingCancellable { withContext(NonCancellable + Dispatchers.IO) {
                                    executeManualWorkoutSave(
                                        workout = preserved,
                                        replacing = replacing,
                                        dayIso = dayIso,
                                        replacingDayIso = replacingDayIso,
                                        initialRpe = initialRpe,
                                        selectedRpe = rpeVal,
                                        existingSessionId = existingSessionId,
                                        coreAvailable = CoreReaderState.coreAvailable,
                                        hcWritebackEnabled = viewModel.hcWriteback.value,
                                        persistWorkout = {
                                            viewModel.repo.saveManualWorkout(preserved, replacing)
                                        },
                                        readDismissedSpans = {
                                            runCatchingCancellable {
                                                viewModel.repo.dismissedDetectedUnion(viewModel.activeStrapId)
                                                    .map { "${it.startTs}:${it.endTs}" }
                                            }.getOrNull().orEmpty()
                                        },
                                        rateSession = { sessionId, rpeDouble, remove, dismissed ->
                                            CoreTrainingSession.rate(
                                                id = sessionId,
                                                rpe = rpeDouble,
                                                remove = remove,
                                                dismissed = dismissed,
                                            )
                                        },
                                        rescoreDay = { targetDay ->
                                            viewModel.rescoreAfterEdit(targetDay)
                                        },
                                        noteDataChanged = CoreReaderState::noteDataChanged,
                                        reloadWorkouts = viewModel::loadWorkouts,
                                        syncHealthConnect = {
                                            runCatchingCancellable {
                                                replacing?.let { HealthConnectWriter.deleteExercise(appCtx, it.startTs) }
                                                HealthConnectWriter.writeExercise(
                                                    appCtx,
                                                    preserved,
                                                    WorkoutSport.exerciseTypeForName(preserved.sport),
                                                )
                                            }
                                        },
                                    )
                                } }
                                // A failed write keeps the sheet open with the error line; the page never shows the unsaved value.
                                if (written.isFailure) return@submit com.noop.core.ActivitySuggestions.Outcome.NotSaved
                                onSaved?.invoke(preserved, rpeVal)
                                com.noop.core.ActivitySuggestions.Outcome.Saved
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(GooseSpacing.S16))
        }
    }
}

