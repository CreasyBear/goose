package com.noop.ui.sleep

import com.noop.ui.AppViewModel
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import com.noop.core.CoreRead
import com.noop.ui.goose.EpochWindow
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.recovery.GooseSpo2Data
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.platform.LocalContext
import java.time.LocalDate
import com.noop.ui.LocalGooseLandscapeFullScreenActive
import java.time.LocalTime
import androidx.compose.ui.Modifier
import kotlinx.coroutines.NonCancellable
import com.noop.biohack.PkPreSleepContextSnapshot
import com.noop.ui.RegisterGooseLandscapeBlocker
import com.noop.ui.SleepChartViewMode
import com.noop.data.SleepSession
import com.noop.ui.SleepStateReducer
import com.noop.ui.SleepUiState
import androidx.compose.material3.Text
import java.time.ZoneId
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.rememberGooseSnapshot
import com.noop.ui.rememberGooseSnapshotKeyInputs
import com.noop.ui.recovery.rememberHealthConnectSpo2ByDay
import androidx.compose.foundation.lazy.rememberLazyListState
import com.noop.ui.sleepSnapshotKey
import kotlinx.coroutines.withContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.layout.fillMaxSize
import kotlinx.coroutines.launch
import com.noop.ui.loadSnapshot
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.background
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

/**
 * The Sleep tab and the pages a night opens. It loads the night once, then shows the page [section] names: the night
 * itself, its timing, its naps, its overnight records or its source. Edit and add-nap sheets open over any of them.
 */
@Composable
fun GooseSleepScreen(
    section: SleepNightSection = SleepNightSection.NIGHT,
    interval: EpochWindow? = null,
    onOpenSection: (SleepNightSection) -> Unit,
    onOpenWorkout: (com.noop.data.WorkoutRow) -> Unit,
    onOpenHistory: () -> Unit,
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    listState: LazyListState = rememberLazyListState(),
    onOpenSleepPlanner: () -> Unit,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit = { _, _ -> },
    initialViewMode: SleepChartViewMode = SleepChartViewMode.STAGES,
    onViewModeChanged: (SleepChartViewMode) -> Unit = {},
    onAskCoach: ((title: String, summary: String) -> Unit)? = null,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit = { _, _ -> },
    onOpenBodyLoadPk: (epochDay: Long) -> Unit = {},
    onOpenNightOn: (LocalDate) -> Unit = {},
    /** What was on board overnight, under the night plot; another area draws it, so the host passes it in. */
    onBoard: (@Composable (PkPreSleepContextSnapshot, activeTs: Long?) -> Unit)? = { snapshot, activeTs -> SleepOnBoardView(snapshot, activeTs) },
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tokens = GooseTheme.tokens
    val dates = rememberGooseDateFormats()
    val shownSection = if (section == SleepNightSection.FACTORS) SleepNightSection.NIGHT else section
    val inputs = rememberGooseSnapshotKeyInputs(viewModel)
    val coreRevision = inputs.coreRevision
    val napDetectionOn by viewModel.napDetectionEnabled.collectAsStateWithLifecycle()
    val cache = viewModel.gooseSnapshots
    val dayKey = sleepSnapshotKey(inputs, selectedDate, com.noop.ui.logicalDayNow(), napDetectionOn)
    // Logged doses and meals change the overnight substance rows, so they join the key once they exist.
    val loggedArgs = if (inputs.biohackGeneration == 0L && inputs.foodRevision == 0L) "" else
        "${inputs.biohackGeneration}|${inputs.foodRevision}"
    val cacheKey = if (interval == null && loggedArgs.isEmpty()) dayKey
        else dayKey.copy(args = (interval?.let { "${it.startS}/${it.endS}" } ?: "") + loggedArgs)
    var data by rememberGooseSnapshot<GooseSleepSnapshot>(cache, cacheKey)
    var editingNight by remember { mutableStateOf<CoreRead.Night?>(null) }
    var showAddNap by remember { mutableStateOf(false) }
    var addNapError by remember { mutableStateOf<String?>(null) }
    var undoSessions by remember { mutableStateOf<List<SleepSession>>(emptyList()) }

    LaunchedEffect(selectedDate, coreRevision, napDetectionOn, cacheKey) {
        data = cache.loadSnapshot(cacheKey, approxBytes = GooseSleepSnapshot::approxBytes) {
            loadGooseSleepSnapshot(context, viewModel, selectedDate, napDetectionOn, interval)
        }
    }

    fun undoDelete() {
        val restore = undoSessions
        undoSessions = emptyList()
        scope.launch {
            viewModel.undoDeleteSleepSessions(restore)
            cache.noteLocalMutation()
        }
    }

    val matchedData = data?.takeIf { it.date == selectedDate }
    val workouts by viewModel.workouts.collectAsStateWithLifecycle()
    val records = if (shownSection == SleepNightSection.NIGHT || shownSection == SleepNightSection.RECORDS || shownSection == SleepNightSection.NAPS)
        rememberSleepRecords(matchedData?.night, inputs, workouts) else emptyList()
    val wakeGroup = matchedData?.actions?.firstOrNull { it.containsWakeCandidate }
    val sleepState = remember(matchedData, selectedDate) {
        SleepStateReducer.reduce(loading = matchedData == null, date = selectedDate, day = matchedData?.day, night = matchedData?.night)
    }
    val recentDays by viewModel.recentDays.collectAsStateWithLifecycle()
    val hcSpo2ByDay = rememberHealthConnectSpo2ByDay(viewModel = viewModel, anchorDate = selectedDate)
    val spo2 = remember(selectedDate, recentDays, hcSpo2ByDay) {
        GooseSpo2Data.resolveNightSpo2(selectedDate, recentDays, hcSpo2ByDay)
    }
    val pk = matchedData?.pk

    if (editingNight != null || showAddNap) RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    if (LocalGooseLandscapeFullScreenActive.current) return

    val movedOnly = interval != null && matchedData != null && matchedData.night == null
    Box(Modifier.fillMaxSize().background(tokens.surfaceInstrument)) {
        when {
            movedOnly -> GoosePageShell(showHeader = false, reserveBottomDock = true, listState = listState) {
                item {
                    Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
                        val movedTo = matchedData?.movedTo
                        if (movedTo != null) GooseRecordRow("Moved to ${dates.weekdayDayMonth(movedTo)}", onClick = { onOpenNightOn(movedTo) })
                        else Text("This night is no longer available.", Modifier.padding(vertical = GooseSpacing.S16), style = GooseType.Body)
                        if (undoSessions.isNotEmpty()) SleepDeletedUndo { undoDelete() }
                    }
                }
            }
            shownSection == SleepNightSection.NIGHT -> SleepNightPage(
                selectedDate, sleepState, matchedData, wakeGroup,
                onEditNight = { editingNight = it }, onAddNap = { showAddNap = true },
                hasUndo = undoSessions.isNotEmpty(), onUndo = { undoDelete() },
                onOpenMetric = onOpenMetric, onOpenSection = onOpenSection, onOpenHistory = onOpenHistory,
                records = records, spo2 = spo2, pk = pk, coreRevision = coreRevision,
                initialViewMode = initialViewMode, onViewModeChanged = onViewModeChanged,
                onOpenDoseDetail = onOpenDoseDetail, onOpenBodyLoadPk = onOpenBodyLoadPk, onAskCoach = onAskCoach,
                planner = { SleepPlannerDoor(viewModel, dates, onOpenSleepPlanner) },
                onBoard = if (pk != null && onBoard != null) ({ ts -> onBoard(pk, ts) }) else null,
                listState = listState,
            )
            shownSection == SleepNightSection.NAPS -> SleepNapsPage(
                selectedDate = selectedDate, matchedData = matchedData, records = records, viewModel = viewModel,
                listState = listState, hasUndo = undoSessions.isNotEmpty(), onUndo = { undoDelete() },
                onAddNap = { showAddNap = true }, onOpenSection = onOpenSection,
                onDeleted = { undoSessions = it },
                onCandidateSettled = { id -> data = data?.let { s -> s.copy(napCandidates = s.napCandidates.filterNot { it.id == id }) } },
            )
            else -> GoosePageShell(showHeader = false, reserveBottomDock = true, listState = listState) {
                if (shownSection == SleepNightSection.RECORDS && matchedData != null) {
                    item(key = "records", contentType = "records") {
                        SleepRecordList(records, matchedData.night?.startTs, ZoneId.systemDefault(), onOpenDoseDetail, onOpenWorkout)
                    }
                }
                if (shownSection == SleepNightSection.SOURCE) {
                    item(key = "telemetry_drawer", contentType = "source") {
                        SleepSourcePage(matchedData, (sleepState as? SleepUiState.Scored)?.edited == true)
                    }
                }
                if (shownSection == SleepNightSection.TIMING && sleepState is SleepUiState.Scored) {
                    item(key = "circadian_corridor", contentType = "corridor") {
                        GooseSleepCircadianHost(selectedDate, viewModel, matchedData?.regularity, matchedData?.sleepDebt,
                            onOpenSleepPlanner, onOpenSriMetric = { onOpenMetric(GooseMetricKey.Sri, GooseChartRange.D30) })
                    }
                }
            }
        }
    }

    editingNight?.let { targetNight ->
        SleepEditSheet(
            night = targetNight,
            nightActions = matchedData?.actions.orEmpty(),
            onSave = { start, end ->
                // Not tied to the sheet: swiping it away mid-save must not skip the cache refresh.
                withContext(NonCancellable) {
                    val rows = gooseNightSessions(viewModel, targetNight)
                    val refusal = if (rows.isEmpty()) "This night has no saved sleep record to change."
                    else viewModel.updateSleepGroupTimes(rows, start, end)
                    if (refusal == null) { cache.noteLocalMutation(); editingNight = null }
                    refusal
                }
            },
            onDelete = {
                editingNight = null
                scope.launch {
                    val group = gooseNightSessions(viewModel, targetNight)
                    group.forEach { viewModel.deleteSleepSession(it) }
                    if (group.isNotEmpty()) cache.noteLocalMutation()
                    undoSessions = group
                }
            },
            onDismiss = { editingNight = null },
        )
    }

    if (showAddNap) {
        GooseAddNapSheet(
            selectedDate = selectedDate,
            error = addNapError,
            onSave = { startSec, endSec ->
                scope.launch {
                    if (viewModel.addManualNap(startSec, endSec)) {
                        showAddNap = false
                        addNapError = null
                        cache.noteLocalMutation()
                    } else {
                        addNapError = NAP_NOT_SAVED
                    }
                }
            },
            onDismiss = { showAddNap = false; addNapError = null },
        )
    }
}

/** The night page's door to the planner: which alarm is set, and for when. */
@Composable
private fun SleepPlannerDoor(viewModel: AppViewModel, dates: GooseDateFormats, onOpenSleepPlanner: () -> Unit) {
    val smartAlarmOn by viewModel.smartAlarmEnabled.collectAsStateWithLifecycle()
    val smartAlarmMin by viewModel.smartAlarmMinutes.collectAsStateWithLifecycle()
    val phoneAlarmOn by viewModel.phoneAlarmEnabled.collectAsStateWithLifecycle()
    val phoneAlarmMin by viewModel.phoneAlarmTargetMinutes.collectAsStateWithLifecycle()
    GooseRecordRow(
        title = "Wake window and alarm",
        subtitle = when {
            smartAlarmOn -> "Strap alarm · ${dates.time(LocalTime.of(smartAlarmMin / 60, smartAlarmMin % 60))}"
            phoneAlarmOn -> "Phone alarm · ${dates.time(LocalTime.of(phoneAlarmMin / 60, phoneAlarmMin % 60))}"
            else -> "Alarm off"
        },
        subtitleMaxLines = 2,
        onClick = onOpenSleepPlanner,
    )
}
