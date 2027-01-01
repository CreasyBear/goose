package com.noop.ui.sleep

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.noop.NoopApplication
import com.noop.alarm.PlannedBedtime
import com.noop.alarm.SmartAlarmStore
import com.noop.biohack.Bedtime
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.UndoAnswer
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.deleted
import com.noop.biohack.format.notUndone
import com.noop.biohack.format.tonight
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreRecord
import com.noop.core.CoreUndo
import com.noop.core.SleepActions
import com.noop.core.runCatchingCancellable
import com.noop.data.JournalStore
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.domain.EpochWindow
import com.noop.domain.GooseChartRange
import com.noop.domain.GooseSessionClocks
import com.noop.ui.AppViewModel
import com.noop.ui.SleepEditorSession
import com.noop.core.SleepCommitReceipt
import com.noop.biohack.format.savedNotice
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.GooseNoticeBoard
import com.noop.ui.LocalGooseLandscapeFullScreenActive
import com.noop.ui.LocalGooseNotices
import com.noop.ui.LocalGooseStrapNow
import com.noop.ui.RegisterGooseLandscapeBlocker
import com.noop.ui.presenter.SleepChartViewMode
import com.noop.ui.recovery.RecoveryBoard
import com.noop.ui.recovery.RecoveryDay
import com.noop.ui.recovery.RecoveryRead
import com.noop.ui.trends.GooseMetricKey
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The night of a day and its naps. Each read belongs to one day, so nothing of another day ever stands under this date.
 *
 * [section] says which of them. The night's records and its timing have no page of their own any more, and where a night came from is
 * a sheet of it.
 * [onSelectDay] is told every day chosen here. The page shows that day at once, also when nobody listens.
 */
@Composable
fun GooseSleepScreen(
    section: SleepNightSection = SleepNightSection.NIGHT,
    @Suppress("UNUSED_PARAMETER") interval: EpochWindow? = null,
    onOpenSection: (SleepNightSection) -> Unit,
    @Suppress("UNUSED_PARAMETER") onOpenWorkout: (com.noop.data.WorkoutRow) -> Unit,
    onOpenHistory: () -> Unit,
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    listState: LazyListState = rememberLazyListState(),
    onOpenSleepPlanner: () -> Unit,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit = { _, _ -> },
    @Suppress("UNUSED_PARAMETER") initialViewMode: SleepChartViewMode = SleepChartViewMode.STAGES,
    @Suppress("UNUSED_PARAMETER") onViewModeChanged: (SleepChartViewMode) -> Unit = {},
    @Suppress("UNUSED_PARAMETER") onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit = { _, _ -> },
    onOpenBodyLoadPk: (epochDay: Long) -> Unit = {},
    @Suppress("UNUSED_PARAMETER") onOpenNightOn: (LocalDate) -> Unit = {},
    onBack: () -> Unit = {},
    onSelectDay: (LocalDate) -> Unit = {},
    onOpenCalendar: () -> Unit = {},
    onOpenCompound: ((compoundId: String) -> Unit)? = null,
    onOpenTimeline: ((LocalDate) -> Unit)? = null,
) {
    if (LocalGooseLandscapeFullScreenActive.current) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var epochDay by rememberSaveable(selectedDate) { mutableLongStateOf(selectedDate.toEpochDay()) }
    val date = LocalDate.ofEpochDay(epochDay)
    val revision by TrendsAndPhysiologyStore.dataRevision.collectAsStateWithLifecycle()
    val journal by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumes++ }
    var tries by remember { mutableIntStateOf(0) }
    val reading = remember(resumes, revision, tries, date) { GooseSessionClocks.current().capture() }
    val zone = reading.zone
    val today = reading.logicalDay
    val deletes = rememberSleepDeletes(viewModel)
    fun select(day: LocalDate) {
        epochDay = day.toEpochDay()
        onSelectDay(day)
    }

    if (section == SleepNightSection.NAPS) {
        SleepNapsPage(
            date = date, today = today, zone = zone, now = reading.epochSec, revision = revision + tries, viewModel = viewModel, listState = listState,
            actions = SleepNapsActions(back = onBack, select = ::select, openCalendar = onOpenCalendar, retry = { tries++ }, delete = deletes::delete),
        )
        return
    }

    var read by remember(date) { mutableStateOf<RecoveryRead<SleepNightDay>>(RecoveryRead.Loading) }
    var before by remember(date) { mutableStateOf<RecoveryRead<SleepNightBefore>>(RecoveryRead.Loading) }
    var board by remember(date) { mutableStateOf<RecoveryRead<RecoveryBoard>>(RecoveryRead.Loading) }
    var editor by remember(date) { mutableStateOf<SleepEditorSession?>(null) }
    val admission = NoopApplication.writerAdmissionOrNull(context)
    val mode = admission?.sessionMode?.collectAsStateWithLifecycle()?.value
    LaunchedEffect(date, revision, tries, zone, reading.isSample, mode) {
        if (read is RecoveryRead.NotLoaded) read = RecoveryRead.Loading
        val generation = admission?.currentGeneration()
        val source = CoreReaderState.readerScopeSnapshot()
        val answer = RecoveryRead.of { SleepNightDay.read(context, date) }
        val ref = answer.answer?.night?.night?.displayedRef
        editor = if (ref != null && ref.logicalDay == date.toString() && admission != null && generation != null) {
            SleepEditorSession(ref, zone, admission, generation, source, reading.isSample)
        } else null
        read = answer
    }
    val day = read.answer
    LaunchedEffect(day, revision, tries, zone) {
        if (day != null) before = RecoveryRead.of { SleepNightBefore.read(context, date, day.night.night, viewModel.activeStrapId, zone) }
    }
    val hours = day?.let { RecoveryDay(date = it.date, night = it.night).hours(zone) }
    LaunchedEffect(date, hours, journal, zone, tries) {
        if (hours != null) board = RecoveryRead.of { RecoveryBoard.read(context, date, hours, zone) }
    }
    var tonight by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(today, revision, journal, zone) { tonight = withContext(Dispatchers.IO) { tonightWords(context, today, zone) } }

    // A night that is still settling can be scored as it stands, when the core says so.
    val blocked = editor?.blocked()
    val selected = editor?.takeIf { blocked == null }
    var actions by remember(selected) { mutableStateOf<NightActions?>(null) }
    LaunchedEffect(day, selected) {
        val night = day?.night?.night
        actions = if (day?.isOpen == true && night != null && selected != null && !reading.isSample) {
            withContext(Dispatchers.IO) { loadProjectedNightActions(night.displayedRef, night.actionBlocks, day.row?.wakeTarget) }.firstOrNull { it.containsWakeCandidate }
        } else null
    }
    var scoring by remember(date) { mutableStateOf(false) }
    var scoreProblem by remember(date) { mutableStateOf<String?>(null) }
    val scoreNow = actions?.takeIf { SleepControl.Process in SleepActions.shared.controls(it, wakeSlot = true, settling = true) }?.let { found ->
        SleepScoreNow(scoring, scoreProblem) {
            val wake = found.wakeTarget
            if (!scoring && wake != null && selected != null) {
                scoring = true
                scope.launch {
                    try {
                        scoreProblem = runCatchingCancellable {
                            selected.admit { SleepActions.shared.confirm(wake) }
                        }.fold(
                            onSuccess = { (it as? SleepActions.Result.Failure)?.reason?.message },
                            onFailure = { CoreRecord.sentence(CoreRecord.Kind.NIGHT, it, zone) },
                        )
                    } finally {
                        scoring = false
                    }
                }
            }
        }
    }

    var editing by remember(date) { mutableStateOf<Pair<CoreRead.Night, SleepEditorSession>?>(null) }
    if (editing != null) RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    SleepNightPage(
        page = SleepPage(
            day = date, today = today, now = reading.epochSec, zone = zone, read = read, before = before, board = board,
            strap = LocalGooseStrapNow.current, tonight = tonight, scoreNow = scoreNow,
        ),
        actions = SleepPageActions(
            back = onBack, select = ::select, openCalendar = onOpenCalendar, retry = { tries++ },
            openMetric = { onOpenMetric(it, GooseChartRange.D30) },
            openCompound = { id -> if (onOpenCompound != null) onOpenCompound(id) else onOpenBodyLoadPk(date.toEpochDay()) },
            openPlanner = onOpenSleepPlanner, openHistory = onOpenHistory, openTimeline = onOpenTimeline?.let { show -> { show(date) } },
            openNaps = { onOpenSection(SleepNightSection.NAPS) },
            editUnavailable = blocked?.message,
            edit = if (selected == null) null else { night ->
                if (selected.ref == night.displayedRef && selected.blocked() == null) editing = night to selected
            },
        ),
        listState = listState, opensSource = section == SleepNightSection.SOURCE,
    )
    editing?.let { (night, session) ->
        SleepEditorHost(night, session, today, onCommitted = { receipt, end ->
            deletes.committed(session, receipt, end)
        }, close = { editing = null })
    }
}

/** The bedtime of [today], as the core gives it. Blocking; off the main thread only. */
internal suspend fun tonightsBedtime(context: android.content.Context, today: LocalDate, zone: ZoneId): Bedtime {
    val logged = JournalStore.readBiohackStore(context, "the sleep page") { it.metabolicLog(today.toString())?.bedtimeEpochSec }.orNull()
    return PlannedBedtime.of(context, today, zone, logged)
}

/** The bedtime of today, and the next time the clock shows the wake time that the planner plans for. */
private suspend fun tonightWords(context: android.content.Context, today: LocalDate, zone: ZoneId): String {
    val bed = tonightsBedtime(context, today, zone).epochSec
    return GooseFormatter.tonight(bed, SleepWake.after(bed, SmartAlarmStore.from(context), zone).at, zone)
}

/** What a page of sleep deletes, at once, with the shell's Undo and the journal's 15-minute `Can be undone` row. */
internal class SleepDeletes(
    private val viewModel: AppViewModel,
    private val notices: GooseNoticeBoard?,
) {
    fun committed(session: SleepEditorSession, receipt: SleepCommitReceipt, end: Long) {
        val day = session.ref.logicalDay
        val wakeDay = Instant.ofEpochSecond(end).atZone(session.zone).toLocalDate().toString()
        notifyAndRescoreAfterSleepMutation(viewModel, day, wakeDay)
        val title = if (receipt.kind.endsWith(".deleted")) GooseFormatter.deleted(receipt.name) else GooseFormatter.savedNotice(receipt.name)
        notices?.show(title = title, id = receipt.undoId) {
            val words = when (val answer = session.admit { CoreUndo.undo(receipt.undoId) }) {
                UndoAnswer.Done -> null
                is UndoAnswer.ChangedSince -> GooseFormatter.notUndone(answer.name, answer.atMs / 1_000, session.zone)
                UndoAnswer.TooLate, UndoAnswer.NotFound -> "Not undone"
            }
            if (words == null) notifyAndRescoreAfterSleepMutation(viewModel, day, wakeDay)
            words
        }
    }

    /** Deletes the night or the nap of [ref]. Null once it is gone, else why it is not. */
    suspend fun delete(ref: com.noop.core.NightRef): String? = withContext(NonCancellable) {
        val operation = runCatchingCancellable { CoreUndo.deleteNight(ref) }.getOrElse { error ->
            return@withContext when ((error as? CoreRecord.Refused)?.reason) {
                "sleepChanged" -> SLEEP_RECORD_UNAVAILABLE
                else -> CoreRecord.sentence(CoreRecord.Kind.NIGHT, error)
            }
        }
        val dayKey = operation.day ?: ref.logicalDay
        notifyAndRescoreAfterSleepMutation(viewModel, dayKey)
        notices?.show(title = GooseFormatter.deleted(operation.name.ifEmpty { "Sleep" }), id = operation.id) {
            val words = when (val answer = CoreUndo.undo(operation.id)) {
                UndoAnswer.Done -> null
                is UndoAnswer.ChangedSince -> GooseFormatter.notUndone(answer.name, answer.atMs / 1_000, GooseSessionClocks.current().zone)
                UndoAnswer.TooLate, UndoAnswer.NotFound -> "Not undone"
            }
            if (words == null) notifyAndRescoreAfterSleepMutation(viewModel, dayKey)
            words
        }
        null
    }
}

/** Publishes the mutation immediately and re-publishes once `rescoreAfterEdit` finishes on a process-surviving scope. */
private fun notifyAndRescoreAfterSleepMutation(viewModel: AppViewModel, vararg days: String) {
    BiohackMutationSignal.noteCommitted()
    TrendsAndPhysiologyStore.noteDataChanged()
    viewModel.gooseSnapshots.noteLocalMutation()
    val targets = days.distinct().filter { it.isNotBlank() }
    if (targets.isEmpty()) return
    val appScope = NoopApplication.instanceOrNull()?.appIoScope ?: viewModel.viewModelScope
    appScope.launch {
        targets.forEach { viewModel.rescoreAfterEdit(it) }
        TrendsAndPhysiologyStore.noteDataChanged()
        viewModel.gooseSnapshots.noteLocalMutation()
    }
}

@Composable
private fun rememberSleepDeletes(viewModel: AppViewModel): SleepDeletes {
    val notices = LocalGooseNotices.current
    return remember(viewModel, notices) { SleepDeletes(viewModel, notices) }
}
