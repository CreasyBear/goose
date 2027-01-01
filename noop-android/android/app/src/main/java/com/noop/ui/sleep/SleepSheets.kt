package com.noop.ui.sleep

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.deleteNightButton
import com.noop.biohack.format.savedNight
import com.noop.biohack.format.stretchesChanged
import com.noop.core.CoreRead
import com.noop.core.CoreRecord
import com.noop.core.SleepActions
import com.noop.core.SleepCommitReceipt
import com.noop.core.runCatchingCancellable
import com.noop.readmodel.SleepEditIntent
import com.noop.readmodel.SleepEditorRead
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.RegisterGooseLandscapeBlocker
import com.noop.ui.SleepEditorSession
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCapturePage
import com.noop.ui.designsystem.components.GooseCapturePane
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSheet
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseSheetFooter
import com.noop.ui.designsystem.components.GooseSheetQuestion
import com.noop.ui.strain.AddNapPage
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val stageNames = linkedMapOf(
    "deep" to "Deep", "rem" to "REM", "light" to "Light", "wake" to "Awake", "unscored" to "Without a stage",
)

/** One civil minute may have two instants. Keep both offsets and the original second. */
internal fun sleepClockChoices(bedtime: Boolean, minute: Int, anchor: Long, original: Long, zone: ZoneId): List<Long> {
    val date = Instant.ofEpochSecond(anchor).atZone(zone).toLocalDate()
    val time = LocalTime.of(minute / 60, minute % 60)
    for (day in listOf(date, date.plusDays(if (bedtime) -1L else 1L))) {
        val local = day.atTime(time)
        val offsets = zone.rules.getValidOffsets(local)
        if (offsets.isEmpty()) return emptyList()
        val choices = offsets.map { local.toEpochSecond(it) }
            .map { if (it / 60 == original / 60) original else it }
            .filter { if (bedtime) it < anchor else it > anchor }
        if (choices.isNotEmpty()) return choices
    }
    return emptyList()
}

@Composable
internal fun SleepEditorHost(
    night: CoreRead.Night,
    session: SleepEditorSession,
    today: LocalDate,
    onCommitted: (SleepCommitReceipt, Long) -> Unit,
    close: () -> Unit,
) {
    RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    val blocked = if (night.displayedRef == session.ref) session.blocked() else SleepEditorSession.Block.STALE
    if (blocked != null) {
        GooseSheet(title = "Edit sleep", dismiss = close, footer = {}) {
            GooseListRow("Edit this night", GooseRowKind.NotYet(blocked.message), inSheet = true)
        }
        return
    }
    val zone = session.zone
    val day = LocalDate.parse(session.ref.logicalDay)
    val scope = rememberCoroutineScope()
    var read by remember(session) { mutableStateOf<SleepEditorRead?>(null) }
    var draft by remember(session) { mutableStateOf<SleepEditIntent>(SleepEditIntent.None) }
    var attempt by remember(session) { mutableStateOf<Pair<SleepEditIntent, String>?>(null) }
    var working by remember(session) { mutableStateOf(false) }
    var problem by remember(session) { mutableStateOf<String?>(null) }
    var discarding by remember(session) { mutableStateOf(false) }
    var picker by remember(session) { mutableStateOf<Boolean?>(null) }
    var repeated by remember(session) { mutableStateOf<Pair<Boolean, List<Long>>?>(null) }
    var index by remember(session) { mutableStateOf<Int?>(null) }
    var blocks by remember(session) { mutableStateOf<List<NightActions>>(emptyList()) }

    fun preview(next: SleepEditIntent) {
        if (working) return
        working = true
        scope.launch {
            try {
                runCatchingCancellable { session.preview(next, read) }
                    .onSuccess {
                        read = it
                        draft = next
                        attempt = null
                        problem = null
                    }
                    .onFailure { problem = CoreRecord.sentence(CoreRecord.Kind.NIGHT, it, zone) }
            } finally { working = false }
        }
    }

    LaunchedEffect(session) {
        preview(SleepEditIntent.None)
        blocks = withContext(Dispatchers.IO) { loadProjectedNightActions(session.ref, night.actionBlocks, null) }
    }

    val shown = read
    fun save(intent: SleepEditIntent) {
        if (working || shown == null || shown.conflict != null) return
        val id = attempt?.takeIf { it.first == intent }?.second ?: UUID.randomUUID().toString()
        attempt = intent to id
        working = true
        scope.launch {
            try {
                runCatchingCancellable { session.commit(shown, intent, id) { onCommitted(it, shown.end) } }
                    .onSuccess { close() }
                    .onFailure { problem = CoreRecord.sentence(CoreRecord.Kind.NIGHT, it, zone) }
            } finally { working = false }
        }
    }

    fun send(event: SleepControlIntent) {
        if (working || shown == null) return
        when (event) {
            is SleepControlIntent.Time -> picker = event.bedtime
            is SleepControlIntent.Stretch -> index = event.index
            SleepControlIntent.Delete -> if (shown.canDelete) save(SleepEditIntent.Delete)
            SleepControlIntent.Undo -> if (shown.canUndo) save(SleepEditIntent.Undo)
            SleepControlIntent.Save -> if (shown.dirty) save(draft)
        }
    }

    fun dismiss() {
        if (working) return
        when {
            index != null -> index = null
            repeated != null -> repeated = null
            shown?.dirty == true -> discarding = true
            else -> close()
        }
    }

    val question = if (!discarding) null else GooseSheetQuestion(
        title = "Close without saving?", sentences = listOf("The night stays as it was."),
        buttons = listOf(
            GooseSheetButton(GooseAction("Discard changes", run = close), GooseButtonKind.Destructive),
            GooseSheetButton(GooseAction("Keep editing") { discarding = false }, GooseButtonKind.Main),
        ),
    )
    val pane = shown?.let { state ->
        index?.let { i ->
            val span = state.stages[i]
            GooseCapturePane(
                title = GooseFormatter.timeRange(span.start, span.end, zone), back = { index = null }, content = null,
                sections = listOf(GooseSection {
                    for ((id, label) in stageNames) {
                        GooseListRow(label, GooseRowKind.Pick(span.stage == id), inSheet = true) {
                            state.changeStage(i, id)?.let(::preview)
                            index = null
                        }
                    }
                }),
            )
        } ?: repeated?.let { (bed, choices) ->
            GooseCapturePane(
                title = "Which time?", back = { repeated = null }, content = null,
                sections = listOf(GooseSection {
                    choices.forEachIndexed { i, moment ->
                        val offset = Instant.ofEpochSecond(moment).atZone(zone).offset
                        GooseListRow(
                            if (i == 0) "First" else "Second", GooseRowKind.Link(GooseFormatter.time(moment, zone)),
                            detail = "UTC$offset", inSheet = true,
                        ) {
                            state.changeTime(bed, moment)?.let(::preview)
                            repeated = null
                        }
                    }
                }),
            )
        }
    }

    GooseCapturePage(
        title = "Edit sleep", question = question, pane = pane, dismiss = ::dismiss,
        settings = {
            if (shown != null) {
                SleepEditPage(
                    shown, working, ::send,
                    time = { bed, enabled, open ->
                        GooseListRow(
                            if (bed) "Bedtime" else "Wake time",
                            GooseRowKind.Link(GooseFormatter.dateTime(if (bed) shown.start else shown.end, zone, today)),
                            detail = if (shown.changedStretches > 0) "Save the stages first" else null,
                            inSheet = true, enabled = enabled, open = open,
                        )
                    },
                    undo = { enabled, apply ->
                        GooseListRow("Changed by you", GooseRowKind.Fact(), detail = "Restore the original times and stages",
                            inSheet = true, action = GooseAction("Put back", enabled = enabled, run = apply))
                    },
                    locked = { GooseListRow("Stages", GooseRowKind.NotYet("Save the new times first"), inSheet = true) },
                    stretch = { i, enabled, open ->
                        val span = shown.stages[i]
                        val label = stageNames[span.stage] ?: "Without a stage"
                        GooseListRow(
                            GooseFormatter.timeRange(span.start, span.end, zone),
                            if (i in shown.gaps) GooseRowKind.Fact(label) else GooseRowKind.Link(label),
                            enabled = enabled, inSheet = true, open = open.takeIf { i !in shown.gaps },
                        )
                    },
                )
            }
        },
        last = {
            if (shown != null) {
                if (!shown.dirty) {
                    SleepBlockControls(blocks, session, working, { working = it }, close)
                }
                GooseButton(GooseAction(GooseFormatter.deleteNightButton(day, today), enabled = !working && shown.canDelete) {
                    send(SleepControlIntent.Delete)
                }, GooseButtonKind.Destructive)
            }
        },
        footer = {
            val lines = when {
                shown == null -> emptyList()
                shown.hasNewTimes -> listOf(GooseFormatter.savedNight(day, shown.start, shown.end, zone, today))
                shown.changedStretches > 0 -> listOf(GooseFormatter.stretchesChanged(shown.changedStretches))
                else -> emptyList()
            }
            val button = if (shown == null) GooseAction("Try again", enabled = !working) { preview(SleepEditIntent.None) }
            else GooseAction("Save", enabled = shown.dirty && !working && shown.conflict == null) { send(SleepControlIntent.Save) }
            GooseSheetFooter(
                lines, listOf(GooseSheetButton(button, GooseButtonKind.Main)), working = working,
                problem = problem ?: shown?.conflict?.let { CoreRecord.sentence(CoreRecord.Kind.NIGHT, CoreRecord.Refused(it), zone) },
            )
        },
    )

    if (shown != null) picker?.let { bed ->
        val local = Instant.ofEpochSecond(if (bed) shown.start else shown.end).atZone(zone)
        GooseTimePickerDialog(
            title = if (bed) "Bedtime" else "Wake time",
            initialMinutes = local.hour * 60 + local.minute,
            onConfirm = { minutes ->
                picker = null
                val choices = sleepClockChoices(bed, minutes, if (bed) shown.end else shown.start,
                    if (bed) shown.originalStart else shown.originalEnd, zone)
                when (choices.size) {
                    0 -> problem = "The clock skips this time. Choose another minute."
                    1 -> shown.changeTime(bed, choices.single())?.let(::preview)
                    else -> repeated = bed to choices
                }
            },
            onDismiss = { picker = null },
        )
    }
}

@Composable
private fun SleepBlockControls(
    blocks: List<NightActions>,
    session: SleepEditorSession,
    working: Boolean,
    busy: (Boolean) -> Unit,
    close: () -> Unit,
) {
    val execute: suspend (suspend () -> SleepActions.Result) -> SleepActions.Result = { action ->
        if (working) SleepActions.Result.Failure(SleepActions.Error.StoreFailed)
        else {
            busy(true)
            try {
                runCatchingCancellable { session.admit(action) }
                    .getOrElse { SleepActions.Result.Failure(SleepActions.Error.StoreFailed) }
                    .also { if (it == SleepActions.Result.Saved) close() }
            } finally { busy(false) }
        }
    }
    for (block in blocks) {
        if (SleepControl.Clear in SleepActions.shared.controls(block, wakeSlot = true, settling = false)) {
            GooseSleepActions(block, wakeSlot = true, execute = execute)
        }
        if (block.overrides is SleepActions.Result.Failure ||
            SleepActions.shared.controls(block, wakeSlot = false, settling = false).isNotEmpty()
        ) GooseSleepActions(block, wakeSlot = false, execute = execute)
    }
}

/** Add a nap: the Log sheet's nap alone, for the page Sleep. [error] is why the last save did not work. */
@Composable
fun GooseAddNapSheet(
    selectedDate: LocalDate,
    error: String? = null,
    onSave: (Long, Long) -> Unit,
    onDismiss: () -> Unit,
) {
    RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    AddNapPage(selectedDate, error, onSave, onDismiss)
}
