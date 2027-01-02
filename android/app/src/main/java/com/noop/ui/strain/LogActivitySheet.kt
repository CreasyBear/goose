package com.noop.ui.strain

import androidx.lifecycle.repeatOnLifecycle

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.analytics.WorkoutSport
import com.noop.biohack.format.GooseDoseAction
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.button
import com.noop.biohack.format.filledFromSession
import com.noop.biohack.format.listedUnder
import com.noop.biohack.format.outOf10
import com.noop.biohack.format.savedNap
import com.noop.biohack.format.savedNotice
import com.noop.biohack.format.savedSession
import com.noop.biohack.format.sessionTimes
import com.noop.biohack.format.since
import com.noop.biohack.format.useTimesButton
import com.noop.biohack.format.zone
import com.noop.core.ActivitySuggestions
import com.noop.core.CoreRead
import com.noop.core.CoreRecord
import com.noop.core.CoreUndo
import com.noop.core.runCatchingCancellable
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.data.WorkoutRow
import com.noop.domain.GooseSessionClocks
import com.noop.domain.WorkoutEditing
import com.noop.sample.NOT_IN_SAMPLE
import com.noop.sample.inSample
import com.noop.ui.AppViewModel
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.GooseNoticeBoard
import com.noop.ui.LocalGooseNotices
import com.noop.ui.RegisterGooseLandscapeBlocker
import com.noop.ui.WorkoutVoicePrefs
import com.noop.ui.device.ActivitySubmission
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.FirstThatFits
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCapturePage
import com.noop.ui.designsystem.components.GooseCapturePane
import com.noop.ui.designsystem.components.GooseChoice
import com.noop.ui.designsystem.components.GooseChoiceOption
import com.noop.ui.designsystem.components.GooseColorRole
import com.noop.ui.designsystem.components.GooseDayLine
import com.noop.ui.designsystem.components.GooseDayLineReading
import com.noop.ui.designsystem.components.GooseDayLineSeries
import com.noop.ui.designsystem.components.GooseField
import com.noop.ui.designsystem.components.GooseFieldKind
import com.noop.ui.designsystem.components.GooseFigure
import com.noop.ui.designsystem.components.GooseFigureSize
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseOption
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseRuler
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseSheetFooter
import com.noop.ui.designsystem.components.GooseSheetQuestion
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseSupporting
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.GooseTimeChoice
import com.noop.ui.designsystem.components.GooseTimePicker
import com.noop.ui.designsystem.components.edgeToEdge
import com.noop.ui.rememberRequestLocation
import com.noop.ui.today.GooseSampleSandbox
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** One of the two ends is set, and the length gives the other. So the start, the end and the length never disagree. */
internal sealed interface ActivityWhen {
    /** It ended at the moment of the tap that saves. */
    data object EndsNow : ActivityWhen
    data class StartsAt(val moment: Long) : ActivityWhen
    data class EndsAt(val moment: Long) : ActivityWhen

    /** Nobody has said it yet. [asks] is what the button says meanwhile. */
    data class Unset(val asks: String) : ActivityWhen
}

/** What the user has set of a session or a nap. A session that runs is not in here: it goes on without the sheet. */
internal data class ActivityEntry(
    val at: ActivityWhen,
    /** Empty while nothing is chosen. */
    val sport: String = "",
    val isNap: Boolean = false,
    /** Null until somebody says it. No length is made up. */
    val minutes: Double? = null,
    /** How hard it felt, 1 to 10. */
    val felt: Int? = null,
    val note: String = "",
    /** The start of the earlier session that the sport and the length came from. */
    val filledFrom: Long? = null,
) {
    val isChosen: Boolean get() = isNap || sport.isNotEmpty()

    /** When it was, as far as anybody knows at [now]. */
    fun hours(now: Long): Pair<Long, Long>? {
        val length = minutes?.takeIf { it > 0 }?.let { Math.round(it * 60) } ?: return null
        return when (at) {
            ActivityWhen.EndsNow -> now - length to now
            is ActivityWhen.StartsAt -> at.moment to at.moment + length
            is ActivityWhen.EndsAt -> at.moment - length to at.moment
            is ActivityWhen.Unset -> null
        }
    }

    fun choose(name: String, earlier: WorkoutRow?): ActivityEntry = copy(
        sport = name, isNap = false, filledFrom = earlier?.startTs,
        minutes = earlier?.let { maxOf(1.0, Math.round(GooseSession(it, null).minutes).toDouble()) } ?: minutes,
    )

    fun chooseNap(): ActivityEntry = copy(sport = "", isNap = true, filledFrom = null)

    companion object {
        /** On another day than today there is no "now", and no time is made up. */
        fun fresh(isPresent: Boolean) = ActivityEntry(if (isPresent) ActivityWhen.EndsNow else ActivityWhen.Unset("Choose a time"))

        /** A stored session as it stands, to the second: whoever only rates it does not move it. */
        fun of(row: WorkoutRow) = ActivityEntry(
            ActivityWhen.StartsAt(row.startTs), sport = WorkoutEditing.displaySport(row.sport), minutes = (row.endTs - row.startTs) / 60.0, note = row.notes.orEmpty(),
        )

        val saver: Saver<ActivityEntry, Any> = listSaver(
            save = {
                val (kind, moment, asks) = when (val at = it.at) {
                    ActivityWhen.EndsNow -> Triple("now", 0L, "")
                    is ActivityWhen.StartsAt -> Triple("start", at.moment, "")
                    is ActivityWhen.EndsAt -> Triple("end", at.moment, "")
                    is ActivityWhen.Unset -> Triple("unset", 0L, at.asks)
                }
                listOf(kind, moment, asks, it.sport, it.isNap, it.minutes ?: -1.0, it.felt ?: -1, it.note, it.filledFrom ?: -1L)
            },
            restore = {
                val moment = it[1] as Long
                val at = when (it[0]) {
                    "now" -> ActivityWhen.EndsNow
                    "start" -> ActivityWhen.StartsAt(moment)
                    "end" -> ActivityWhen.EndsAt(moment)
                    else -> ActivityWhen.Unset(it[2] as String)
                }
                ActivityEntry(
                    at, it[3] as String, it[4] as Boolean, (it[5] as Double).takeIf { value -> value > 0 }, (it[6] as Int).takeIf { value -> value > 0 },
                    it[7] as String, (it[8] as Long).takeIf { value -> value >= 0 },
                )
            },
        )
    }
}

/** Held above the switch of the Log sheet, so going to Dose and back keeps it. */
@Composable
internal fun rememberActivityEntry(day: LocalDate, isNap: Boolean = false): MutableState<ActivityEntry> {
    val isPresent = day == GooseSessionClocks.current().capture().logicalDay
    return rememberSaveable(day, isNap, stateSaver = ActivityEntry.saver) {
        mutableStateOf(ActivityEntry.fresh(isPresent).let { if (isNap) it.chooseNap() else it })
    }
}

/** What was typed belongs to [id], so a row that is read again in the meantime does not take it away. */
@Composable
internal fun rememberActivityEdit(id: Any?, editing: WorkoutRow?, day: LocalDate, today: LocalDate): MutableState<ActivityEntry> =
    rememberSaveable(id, day, stateSaver = ActivityEntry.saver) {
        mutableStateOf(editing?.let(ActivityEntry::of) ?: ActivityEntry.fresh(day == today))
    }

/** Keeps an in-flight save and any conflict sentence bound to [id] while its row is read again. */
@Composable
internal fun rememberActivitySubmission(id: Any?, day: LocalDate): ActivitySubmission =
    remember(id, day) { ActivitySubmission() }

/** What goes with a session that starts now. Only this phone has these. */
internal data class LiveWith(
    val route: Boolean = false,
    /** The phone did not give the precise location. */
    val isRouteRefused: Boolean = false,
    val zone: Int? = null,
    val speaks: Boolean = false,
)

internal enum class ActivityAsk { Close, Overlap }

/** Everything the sheet shows. */
internal class LogActivityPage(
    val entry: ActivityEntry,
    /** As it was when the sheet opened. Closing asks once it differs. */
    val opened: ActivityEntry,
    /** The day the sheet is open for. */
    val day: LocalDate,
    val today: LocalDate,
    val now: Long,
    val zone: ZoneId,
    /** The stored session that is being changed, or a likely one that is being confirmed. */
    val isEdit: Boolean = false,
    /** The core takes an answer about a likely session with a sport and times only. */
    val takesFelt: Boolean = true,
    /** It is a nap and nothing else, so nothing is offered in its place. */
    val isAlone: Boolean = false,
    /** The latest session of each sport, the newest first. */
    val latest: List<WorkoutRow> = emptyList(),
    val energy: CoreRead.WorkoutEnergy? = null,
    /** Why the core would not take these hours. */
    val refusal: String? = null,
    /** The sport and the start of a session that runs already. */
    val running: Pair<String, Long>? = null,
    /** Null where no session can start. */
    val live: LiveWith? = null,
    val working: Boolean = false,
    val problem: String? = null,
    val ask: ActivityAsk? = null,
    /** The words that name the other session. */
    val overlap: String = "",
) {
    val isPresent: Boolean get() = !isEdit && day == today
    val hours: Pair<Long, Long>? get() = entry.hours(now)

    /** A stored session keeps the energy it has, so an edit shows none. */
    val showsEnergy: Boolean get() = !isEdit && !entry.isNap

    /** Everything the button saves, whole. */
    val saved: List<String>
        get() {
            val (start, end) = hours ?: return emptyList()
            val minutes = entry.minutes ?: return emptyList()
            if (!entry.isChosen) return emptyList()
            if (entry.isNap) return listOf(GooseFormatter.savedNap(minutes, start, end, zone, today))
            return listOf(
                GooseFormatter.savedSession(
                    entry.sport, minutes, energy?.readout.takeIf { showsEnergy }, start, end, entry.felt?.let { GooseFormatter.outOf10(it.toDouble()) },
                    entry.note.isNotBlank(), zone, today,
                ),
            )
        }
}

internal class LogActivityActions(
    val change: (ActivityEntry) -> Unit = {},
    val save: () -> Unit = {},
    val saveBoth: () -> Unit = {},
    val close: () -> Unit = {},
    val discard: () -> Unit = {},
    val keepEditing: () -> Unit = {},
    val start: () -> Unit = {},
    val openRunning: () -> Unit = {},
    val changeLive: (LiveWith) -> Unit = {},
)

/**
 * Log a session that is over, start one now, log a nap, or change a session. The twin of `ActivityQuickCaptureSheet.swift`.
 *
 * It works nothing out: the energy is the core's figure for what stands here, and whether the hours can be saved is the core's answer,
 * asked while the user sets them and again by the save.
 *
 * [confirm] takes the answer about a likely session in place of a save.
 */
@Composable
internal fun LogActivitySheet(
    viewModel: AppViewModel,
    day: LocalDate,
    onDismiss: () -> Unit,
    onOpenLive: () -> Unit = {},
    held: MutableState<ActivityEntry>? = null,
    kinds: (@Composable () -> Unit)? = null,
    editing: WorkoutRow? = null,
    editingId: Any? = editing,
    onSaved: (WorkoutRow) -> Unit = {},
    confirm: (suspend (WorkoutRow) -> ActivitySuggestions.Outcome)? = null,
) {
    RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    val context = LocalContext.current
    val app = context.applicationContext
    val scope = rememberCoroutineScope()
    val notices = LocalGooseNotices.current
    // Manual entries stay in the sample's isolated store. Live recording would reach the phone.
    val isSample = inSample() || GooseSampleSandbox.isSampleActive(context)
    val zone = GooseSessionClocks.current().zone
    val now = rememberMinute()
    val today = remember(now, zone) { strainDayOf(now, zone) }
    val state = held ?: rememberActivityEdit(editingId, editing, day, today)
    var entry by state
    var opened by rememberActivityEdit(editingId, editing, day, today)

    // A cleared rating is also a draft. Hydrating it twice would undo the user's edit.
    var storedRating by rememberSaveable(editingId, day) { mutableStateOf<Int?>(null) }
    var ratingLoaded by rememberSaveable(editingId, day) { mutableStateOf(false) }
    LaunchedEffect(editingId, day) {
        if (editing == null || confirm != null || ratingLoaded) return@LaunchedEffect
        storedRating = TrendsAndPhysiologyStore.readWorkoutRating(editing.startTs, editing.sport)
        if (entry.felt == null) entry = entry.copy(felt = storedRating)
        opened = opened.copy(felt = storedRating)
        ratingLoaded = true
    }

    val stored by viewModel.workouts.collectAsStateWithLifecycle()
    val latest = remember(stored) { latestOfEachSport(stored) }
    val active by viewModel.activeWorkout.collectAsStateWithLifecycle()
    val unreadable by viewModel.unreadableWorkout.collectAsStateWithLifecycle()
    var live by remember { mutableStateOf(LiveWith(speaks = WorkoutVoicePrefs.enabled(context))) }
    val requestLocation = rememberRequestLocation { allowed -> live = live.copy(route = allowed, isRouteRefused = !allowed) }

    val submission = rememberActivitySubmission(editingId, day)
    var showSubmissionError by remember(editingId, day) { mutableStateOf(false) }
    var problem by remember(editingId, day) { mutableStateOf<String?>(null) }
    var ask by remember(editingId, day) { mutableStateOf<ActivityAsk?>(null) }
    var overlap by remember(editingId, day) { mutableStateOf("") }
    var energy by remember { mutableStateOf<CoreRead.WorkoutEnergy?>(null) }
    var refusal by remember { mutableStateOf<String?>(null) }

    val hours = entry.hours(now)
    LaunchedEffect(entry.sport, entry.isNap, hours) {
        if (hours == null) {
            energy = null
            refusal = null
            return@LaunchedEffect
        }
        val kind = if (entry.isNap) CoreRecord.Kind.NAP else CoreRecord.Kind.WORKOUT
        // An overlap with another session is a question for the button, not a reason to turn it off.
        refusal = CoreRecord.refusal(kind, hours.first, hours.second)?.takeIf { it.reason != "askOverlap" }?.let { CoreRecord.sentence(kind, it, zone) }
        energy = if (entry.isNap || editing != null) null else TrendsAndPhysiologyStore.readWorkoutEnergy(
            context,
            WorkoutRow(viewModel.activeStrapId, hours.first, hours.second, entry.sport, "manual", durationS = (hours.second - hours.first).toDouble()),
        )
    }

    /** One tap: the hours are read again at this moment, so "now" is the time of the tap. */
    fun save(keepOverlap: Boolean) {
        val typed = entry
        val (start, end) = typed.hours(GooseSessionClocks.current().nowSec()) ?: return
        if (submission.busy) return
        problem = null
        showSubmissionError = true
        fun refused(why: Throwable) {
            val kind = if (typed.isNap) CoreRecord.Kind.NAP else CoreRecord.Kind.WORKOUT
            val words = CoreRecord.sentence(kind, why, zone)
            if ((why as? CoreRecord.Refused)?.reason == "askOverlap") {
                overlap = words.substringBefore(" Tap save")
                ask = ActivityAsk.Overlap
            } else {
                problem = words
            }
        }
        scope.launch {
            if (typed.isNap) {
                submission.submit(onSaved = onDismiss) {
                    val words = saveNap(viewModel, notices, start, end)
                    if (words == null) {
                        ActivitySuggestions.Outcome.Saved
                    } else {
                        problem = words
                        showSubmissionError = false
                        ActivitySuggestions.Outcome.NotSaved
                    }
                }
                return@launch
            }
            var row: WorkoutRow? = null
            submission.submit(
                onSaved = {
                    row?.let(onSaved)
                    onDismiss()
                },
            ) {
                val outcome = guardManualWorkoutMutation(app) {
                    if (confirm != null && editing != null) {
                        val why = CoreRecord.refusal(CoreRecord.Kind.WORKOUT, start, end)
                        if (why != null && !(why.reason == "askOverlap" && keepOverlap)) {
                            refused(why)
                            ActivitySuggestions.Outcome.NotSaved
                        } else {
                            confirm(editing.copy(startTs = start, endTs = end, sport = typed.sport))
                        }
                    } else {
                        val note = typed.note.trim()
                        val session = TypedSession(
                            start, end, typed.sport, rating = typed.felt, unrated = typed.felt == null && storedRating != null,
                            note = note.takeIf { it.isNotEmpty() || !editing?.notes.isNullOrEmpty() },
                        )
                        runCatchingCancellable {
                            row = saveSession(app, viewModel, notices, session, WorkoutEditing.replacingRowFor(editing, isCopy = false), keepOverlap)
                        }.exceptionOrNull()?.let(::refused)
                        if (row == null) ActivitySuggestions.Outcome.NotSaved else ActivitySuggestions.Outcome.Saved
                    }
                }
                if (!outcome.accepted) {
                    if (problem != null || ask != null) {
                        showSubmissionError = false
                    } else if (isSample) {
                        problem = NOT_IN_SAMPLE
                        showSubmissionError = false
                    }
                }
                outcome
            }
        }
    }

    val running = active
    LogActivityContent(
        page = LogActivityPage(
            entry = entry, opened = opened, day = editing?.let { strainDayOf(it.startTs, zone) } ?: day, today = today, now = now, zone = zone,
            isEdit = editing != null, takesFelt = confirm == null, latest = latest, energy = energy, refusal = refusal,
            running = running?.takeIf { editing == null }?.let { it.sport.name to it.startMs / 1000L },
            live = live.takeIf { !isSample && editing == null && day == today && !entry.isNap && running == null && !unreadable },
            working = submission.busy, problem = problem ?: submission.error.takeIf { showSubmissionError }, ask = ask, overlap = overlap,
        ),
        actions = LogActivityActions(
            change = {
                problem = null
                showSubmissionError = false
                entry = it
            },
            save = { save(keepOverlap = false) },
            saveBoth = {
                ask = null
                save(keepOverlap = true)
            },
            close = { if (!submission.busy) { if (entry != opened) ask = ActivityAsk.Close else onDismiss() } },
            discard = onDismiss,
            keepEditing = { ask = null },
            start = {
                val sport = sportOf(entry.sport)
                viewModel.startWorkout(sport = sport, gpsEnabled = live.route && sport.isDistanceSport, targetZone = live.zone)
                if (viewModel.activeWorkout.value != null) {
                    onDismiss()
                    onOpenLive()
                } else {
                    problem = if (isSample) NOT_IN_SAMPLE else "Not started. Try again."
                }
            },
            openRunning = {
                onDismiss()
                onOpenLive()
            },
            changeLive = { next ->
                if (next.speaks != live.speaks) WorkoutVoicePrefs.setBool(context, WorkoutVoicePrefs.ENABLED, next.speaks)
                if (next.route && !live.route) requestLocation() else live = next
            },
        ),
        kinds = kinds,
    )
}

/** Null when the nap is stored, else why it is not. */
internal suspend fun saveNap(viewModel: AppViewModel, notices: GooseNoticeBoard?, start: Long, end: Long): String? {
    viewModel.addManualNap(start, end)?.let { return it }
    // The write does not hand on the id of its Undo. The newest nap that was added is this one.
    val operation = runCatchingCancellable { CoreUndo.all().firstOrNull { it.kind == "nap.added" } }.getOrNull()
    if (operation != null) offerUndo(viewModel, notices, GooseFormatter.savedNotice(operation.name), operation)
    return null
}

/** The clock, once a minute: "now" moves while the sheet is open. */
@Composable
private fun rememberMinute(): Long {
    var now by remember { mutableLongStateOf(GooseSessionClocks.current().nowSec()) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) {
                val reading = GooseSessionClocks.current().capture()
                now = reading.epochSec
                delay(com.noop.ui.twin.millisUntilNextMinute(reading.epochMs))
            }
        }
    }
    return now
}

internal fun latestOfEachSport(rows: List<WorkoutRow>): List<WorkoutRow> =
    strainDayWorkouts(rows).sortedByDescending { it.startTs }.distinctBy { WorkoutEditing.displaySport(it.sport).lowercase() }

/** One that is in no list keeps its own name. */
private fun sportOf(name: String) = WorkoutSport.all.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: WorkoutSport.default.copy(name = name)

internal const val LOG_ACTIVITY_TAG = "screen.activityCapture"

private const val RECENT_LIMIT = 3

/** The length of a day, in minutes. The core says when it is too long, with its own limit. */
private const val LONGEST = 1_440.0

private enum class ActivityPane { Activities, Time, Felt, Note, Live }

/** The sheet itself, on what it is given. */
@Composable
internal fun LogActivityContent(page: LogActivityPage, actions: LogActivityActions, kinds: (@Composable () -> Unit)? = null) {
    var search by rememberSaveable { mutableStateOf("") }
    var pane by rememberSaveable { mutableStateOf<ActivityPane?>(null) }
    val entry = page.entry
    val frozen = page.working
    fun close() {
        search = ""
        pane = null
    }
    val choose: (String) -> Unit = { name ->
        actions.change(entry.choose(name, page.latest.takeUnless { page.isEdit }?.firstOrNull { WorkoutEditing.displaySport(it.sport).equals(name, ignoreCase = true) }))
        close()
    }
    val searchField: @Composable () -> Unit = {
        GooseField(
            label = "Search activities", text = search, change = { search = it }, placeholder = "Search activities", kind = GooseFieldKind.Search,
            enabled = !frozen, id = "activity.search",
        )
    }
    val recent: @Composable () -> Unit = {
        if (entry.isChosen) Recent(page, choose) { pane = ActivityPane.Activities } else searchField()
    }
    val open: (ActivityPane) -> Unit = { pane = it }
    val preview: @Composable () -> Unit = { page.hours?.let { Preview(page, it) } }
    GooseCapturePage(
        title = if (page.isAlone) "Add nap" else if (page.isEdit) "Edit session" else "Log",
        dismiss = actions.close,
        footer = { Footer(page, actions) },
        settings = { if (entry.isChosen) Settings(page, open) },
        modifier = Modifier.testTag(LOG_ACTIVITY_TAG),
        name = if (entry.isNap) "Nap" else entry.sport.ifEmpty { null },
        question = question(page, actions),
        pane = when (pane) {
            null -> null
            ActivityPane.Activities -> GooseCapturePane(
                title = "All activities", back = ::close, sections = found(search, entry.sport, choose), content = searchField,
            )
            ActivityPane.Time -> timePane(page, actions, ::close)
            ActivityPane.Felt -> feltPane(page, actions, ::close)
            ActivityPane.Note -> GooseCapturePane(title = "Note", back = ::close, content = {
                GooseField(
                    label = "Note", text = entry.note, change = { actions.change(entry.copy(note = it)) }, kind = GooseFieldKind.Sentence, id = "activity.note",
                )
            })
            ActivityPane.Live -> livePane(page, actions, ::close)
        },
        kinds = kinds,
        stack = runningNow(page, actions),
        recent = recent.takeIf { !page.isEdit && !page.isAlone },
        usual = if (entry.isChosen) emptyList() else usual(page, search, choose, nap = {
            actions.change(entry.chooseNap())
            close()
        }) { pane = ActivityPane.Activities },
        figure = if (!entry.isChosen) null else ({ Figure(page) }),
        preview = preview.takeIf { page.showsEnergy && page.energy != null && page.hours != null },
        ruler = if (!entry.isChosen) null else ({
            GooseRuler(
                value = entry.minutes, tick = 1.0, buttonStep = 5.0, range = 1.0..LONGEST, unit = "min", format = { GooseFormatter.duration(it) },
                enabled = !frozen, spoken = "Length",
            ) { actions.change(entry.copy(minutes = it)) }
        }),
    )
}

/** A session that runs already. Only one can. */
private fun runningNow(page: LogActivityPage, actions: LogActivityActions): List<GooseSection> {
    val (name, start) = page.running ?: return emptyList()
    return listOf(
        GooseSection {
            GooseListRow(
                title = name, detail = "In progress", kind = GooseRowKind.Link(GooseFormatter.since(start, page.zone)), inSheet = true, open = actions.openRunning,
            )
        },
    )
}

/** As many as stand on one line at the user's text size, and always "All". */
@Composable
private fun Recent(page: LogActivityPage, choose: (String) -> Unit, all: () -> Unit) {
    val chosen = if (page.entry.isNap) "Nap" else page.entry.sport
    val others = page.latest.map { WorkoutEditing.displaySport(it.sport) }.filter { !it.equals(chosen, ignoreCase = true) }.take(RECENT_LIMIT - 1)
    val current: @Composable () -> Unit = { GooseOption(chosen, chosen = true, press = {}, enabled = !page.working) }
    val everything: @Composable () -> Unit = { GooseOption("All", chosen = false, press = all, enabled = !page.working) }
    val stacked: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
            current()
            everything()
        }
    }
    val forms: List<@Composable () -> Unit> = (others.size downTo 0).map { count ->
        @Composable {
            Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                current()
                for (name in others.take(count)) GooseOption(name, chosen = false, press = { choose(name) }, enabled = !page.working)
                everything()
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        FirstThatFits(Modifier.fillMaxWidth(), forms + stacked)
        page.entry.filledFrom?.let { GooseText(GooseFormatter.filledFromSession(it, page.zone, page.today), GooseType.Detail) }
    }
}

private fun usual(page: LogActivityPage, search: String, choose: (String) -> Unit, nap: () -> Unit, all: () -> Unit): List<GooseSection> {
    if (search.isNotBlank()) return found(search, "", choose)
    val everything = GooseSection {
        GooseListRow(title = "All activities", kind = GooseRowKind.Link(), inSheet = true, open = all)
        GooseListRow(title = "Nap", kind = GooseRowKind.Link(), inSheet = true, open = nap)
    }
    if (page.latest.isEmpty()) return listOf(everything)
    return listOf(
        GooseSection("Your recent sessions") {
            for (row in page.latest.take(RECENT_LIMIT)) key(row.startTs, row.sport) {
                val session = GooseSession(row, null)
                GooseListRow(
                    title = session.name, detail = GooseFormatter.dateTime(row.startTs, page.zone, page.today),
                    kind = GooseRowKind.Link(readout = GooseFormatter.duration(session.minutes)), inSheet = true, open = { choose(session.name) },
                )
            }
        },
        everything,
    )
}

/** By name. One that is in no list is taken as it is typed. */
private fun found(search: String, current: String, choose: (String) -> Unit): List<GooseSection> {
    val words = search.trim()
    val names = WorkoutSport.all.map { it.name }.filter { words.isEmpty() || it.contains(words, ignoreCase = true) }
    val isListed = words.isEmpty() || names.any { it.equals(words, ignoreCase = true) }
    return listOfNotNull(
        if (names.isEmpty()) null else GooseSection {
            for (name in names) key(name) {
                GooseListRow(title = name, kind = GooseRowKind.Pick(name.equals(current, ignoreCase = true)), inSheet = true, open = { choose(name) })
            }
        },
        if (isListed) null else GooseSection {
            GooseListRow(title = words, detail = "A name of your own", kind = GooseRowKind.Link(), inSheet = true, open = { choose(words) })
        },
    )
}

@Composable
private fun Figure(page: LogActivityPage) {
    val minutes = page.entry.minutes
    GooseFigure(
        shown = minutes?.let { GooseShown.Value(GooseFormatter.duration(it)) } ?: GooseShown.Missing(GooseMissing.NotRecorded), size = GooseFigureSize.Medium,
        supporting = if (!page.showsEnergy || minutes == null) null else GooseSupporting.Reading(
            "Energy", page.energy?.let { GooseShown.Value(it.readout) } ?: GooseShown.Missing(GooseMissing.NotMeasured), line = null,
        ),
    )
}

/** The core's one figure, from nothing at the start to the whole at the end. */
@Composable
private fun Preview(page: LogActivityPage, hours: Pair<Long, Long>) {
    val energy = page.energy ?: return
    val (start, end) = hours
    val length = end - start
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S4)) {
        edgeToEdge {
            GooseDayLine(
                lines = listOf(
                    GooseDayLineSeries(
                        name = null, readings = listOf(GooseDayLineReading(start, 0.0), GooseDayLineReading(end, energy.kcal)), colour = GooseColorRole.Strain,
                        estimatedFrom = start,
                    ),
                ),
                unit = if (energy.withoutHeartRate) "kcal, est." else "kcal", start = start - length / 6, end = end + length / 5, zone = page.zone,
                guide = { GooseFormatter.energy(it).parts.first().number }, read = { listOf("At the end" to GooseShown.Value(energy.readout)) },
                emptyReason = GooseMissing.NotMeasured, now = end.takeIf { page.entry.at == ActivityWhen.EndsNow },
            )
        }
        GooseText("Strain is added when heart rate arrives", GooseType.Detail)
    }
}

@Composable
private fun Settings(page: LogActivityPage, open: (ActivityPane) -> Unit) {
    val entry = page.entry
    val on = !page.working
    if (page.isEdit) {
        GooseListRow(title = "Activity", kind = GooseRowKind.Link(entry.sport), inSheet = true, enabled = on, open = { open(ActivityPane.Activities) })
    }
    // From 00:00 to 04:00 it is still the day before.
    val listed = page.hours?.first?.let { start ->
        strainDayOf(start, page.zone).takeIf { it != Instant.ofEpochSecond(start).atZone(page.zone).toLocalDate() }
    }
    GooseListRow(
        title = "Time", detail = listed?.let { GooseFormatter.listedUnder(it, page.today) }, kind = GooseRowKind.Link(timeWords(page)), inSheet = true, enabled = on,
        open = { open(ActivityPane.Time) },
    )
    if (entry.isNap || !page.takesFelt) return
    GooseListRow(
        title = "How hard it felt", kind = GooseRowKind.Link(entry.felt?.let { GooseFormatter.outOf10(it.toDouble()) } ?: GooseMissing.NotRecorded.text),
        inSheet = true, enabled = on, open = { open(ActivityPane.Felt) },
    )
    val note = entry.note.trim()
    GooseListRow(
        title = "Note", detail = note.ifEmpty { null }, kind = GooseRowKind.Link(GooseMissing.NotRecorded.text.takeIf { note.isEmpty() }), inSheet = true, enabled = on,
        open = { open(ActivityPane.Note) },
    )
    page.live?.let { live ->
        val with = listOfNotNull(
            "route".takeIf { live.route && sportOf(entry.sport).isDistanceSport }, live.zone?.let { GooseFormatter.zone(it).lowercase() }, "spoken cues".takeIf { live.speaks },
        )
        GooseListRow(
            title = "Start live with", kind = GooseRowKind.Link(with.joinToString(", ").replaceFirstChar(Char::uppercase).ifEmpty { "None" }), inSheet = true, enabled = on,
            open = { open(ActivityPane.Live) },
        )
    }
}

private fun timeWords(page: LogActivityPage): String {
    page.hours?.let { (start, end) -> return GooseFormatter.sessionTimes(start, end, page.zone, page.today) }
    return when (val at = page.entry.at) {
        ActivityWhen.EndsNow -> "Ended now"
        is ActivityWhen.StartsAt -> GooseFormatter.dateTime(at.moment, page.zone, page.today)
        is ActivityWhen.EndsAt -> GooseFormatter.dateTime(at.moment, page.zone, page.today)
        is ActivityWhen.Unset -> at.asks
    }
}

/** Setting one end moves the other: the length stays as it is. */
@Composable
private fun timePane(page: LogActivityPage, actions: LogActivityActions, back: () -> Unit): GooseCapturePane {
    val entry = page.entry
    val zone = page.zone
    var setsEnd by rememberSaveable { mutableStateOf(page.isPresent) }
    var picked by remember { mutableStateOf<GooseTimeChoice?>(null) }
    val stands = standing(page, setsEnd)
    val next = entry.copy(
        at = when (val choice = picked ?: stands) {
            GooseTimeChoice.Now -> ActivityWhen.EndsNow
            is GooseTimeChoice.At -> if (setsEnd) ActivityWhen.EndsAt(choice.moment) else ActivityWhen.StartsAt(choice.moment)
            is GooseTimeChoice.Unset -> ActivityWhen.Unset(choice.asks)
        },
    )
    val label = next.hours(page.now)?.let { (start, end) -> GooseFormatter.useTimesButton(start, end, zone, page.today) }
        ?: (next.at as? ActivityWhen.Unset)?.asks ?: "Use this time"
    return GooseCapturePane(
        title = "Time", back = back,
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
                GooseChoice(
                    options = listOf(GooseChoiceOption("start", "When it started"), GooseChoiceOption("end", "When it ended")), selected = if (setsEnd) "end" else "start",
                    select = {
                        setsEnd = it == "end"
                        picked = null
                    },
                )
                key(setsEnd) {
                    GooseTimePicker(
                        choice = stands, day = page.day, today = page.today, zone = zone, now = page.now, listedUnder = { strainDayOf(it, zone) }, change = { picked = it },
                        offersNow = setsEnd && page.isPresent,
                    )
                }
            }
        },
        footer = {
            GooseSheetFooter(
                lines = emptyList(),
                buttons = listOf(
                    GooseSheetButton(
                        GooseAction(label, enabled = next.at !is ActivityWhen.Unset) {
                            actions.change(next)
                            back()
                        },
                        GooseButtonKind.Main,
                    ),
                ),
            )
        },
    )
}

/** The end that is being set, as it stands now. */
private fun standing(page: LogActivityPage, setsEnd: Boolean): GooseTimeChoice {
    val at = page.entry.at
    return when {
        at is ActivityWhen.Unset -> GooseTimeChoice.Empty
        at == ActivityWhen.EndsNow && setsEnd -> GooseTimeChoice.Now
        at is ActivityWhen.EndsAt && setsEnd -> GooseTimeChoice.At(at.moment)
        at is ActivityWhen.StartsAt && !setsEnd -> GooseTimeChoice.At(at.moment)
        // The other end, on the minute.
        else -> page.hours?.let { (start, end) -> if (setsEnd) end else start }?.let { GooseTimeChoice.At(it - it % 60) } ?: GooseTimeChoice.Empty
    }
}

private fun feltPane(page: LogActivityPage, actions: LogActivityActions, back: () -> Unit): GooseCapturePane {
    val entry = page.entry
    return GooseCapturePane(
        title = "How hard it felt", back = back, content = null,
        sections = listOf(
            GooseSection {
                GooseListRow(
                    title = "Effort", detail = "From 1 to 10",
                    kind = GooseRowKind.Count(entry.felt, lowest = 1, step = 1, unit = null) { actions.change(entry.copy(felt = it.coerceIn(1, 10))) }, inSheet = true,
                )
                GooseListRow(
                    title = GooseMissing.NotRecorded.text, kind = GooseRowKind.Pick(entry.felt == null), inSheet = true, open = { actions.change(entry.copy(felt = null)) },
                )
            },
        ),
    )
}

private fun livePane(page: LogActivityPage, actions: LogActivityActions, back: () -> Unit): GooseCapturePane {
    val live = page.live ?: LiveWith()
    return GooseCapturePane(
        title = "Start live with", back = back, content = null,
        sections = listOf(
            GooseSection {
                if (sportOf(page.entry.sport).isDistanceSport) {
                    GooseListRow(
                        title = "Route", inSheet = true, kind = GooseRowKind.Toggle(live.route) { actions.changeLive(live.copy(route = it)) },
                        detail = if (live.isRouteRefused) "Goose may not use the precise location. Allow it in the phone's settings" else "Distance and pace, from this phone",
                    )
                }
                GooseListRow(
                    title = "Spoken cues", detail = "The time, the distance and the heart rate", inSheet = true,
                    kind = GooseRowKind.Toggle(live.speaks) { actions.changeLive(live.copy(speaks = it)) },
                )
            },
            GooseSection("Zone to keep to") {
                GooseListRow(title = "None", kind = GooseRowKind.Pick(live.zone == null), inSheet = true, open = { actions.changeLive(live.copy(zone = null)) })
                for (number in 1..5) {
                    GooseListRow(
                        title = GooseFormatter.zone(number), kind = GooseRowKind.Pick(live.zone == number), inSheet = true,
                        open = { actions.changeLive(live.copy(zone = number)) },
                    )
                }
            },
        ),
    )
}

@Composable
private fun Footer(page: LogActivityPage, actions: LogActivityActions) {
    val entry = page.entry
    val at = entry.at
    val minutes = entry.minutes
    val label = when {
        !entry.isChosen -> "Choose an activity"
        minutes == null -> "Choose how long"
        at is ActivityWhen.Unset -> at.asks
        page.isEdit -> "Save session"
        else -> GooseFormatter.button(GooseDoseAction.Log, GooseFormatter.duration(minutes))
    }
    val main = GooseSheetButton(GooseAction(label, enabled = entry.isChosen && page.hours != null && page.refusal == null, run = actions.save), GooseButtonKind.Main)
    val start = GooseSheetButton(GooseAction("Start live", run = actions.start), GooseButtonKind.Secondary)
    GooseSheetFooter(
        lines = page.saved, buttons = if (entry.isChosen && page.live != null) listOf(start, main) else listOf(main), problem = page.problem ?: page.refusal,
        working = page.working,
    )
}

private fun question(page: LogActivityPage, actions: LogActivityActions): GooseSheetQuestion? {
    val keep = GooseSheetButton(GooseAction("Keep editing", run = actions.keepEditing), GooseButtonKind.Main)
    fun discard(label: String) = GooseSheetButton(GooseAction(label, run = actions.discard), GooseButtonKind.Destructive)
    return when (page.ask) {
        null -> null
        ActivityAsk.Close -> if (page.isEdit) {
            GooseSheetQuestion("Close without saving?", listOf("The session stays as it was."), buttons = listOf(discard("Discard changes"), keep))
        } else {
            GooseSheetQuestion(
                "Close without logging?", listOf("Keep editing leaves everything as you typed it. Discard drops it. Nothing has been logged."),
                buttons = listOf(discard(if (page.entry.isNap) "Discard nap" else "Discard session"), keep),
            )
        }
        ActivityAsk.Overlap -> GooseSheetQuestion(
            "Save this session too?", listOf(page.overlap, "Both count, each by itself."), saved = page.saved,
            buttons = listOf(GooseSheetButton(GooseAction("Save both", run = actions.saveBoth), GooseButtonKind.Secondary), keep),
        )
    }
}

/** The nap of the Log sheet, by itself. [save] gets the start and the end, and [error] says why they were not taken. */
@Composable
internal fun AddNapPage(day: LocalDate, error: String?, save: (Long, Long) -> Unit, dismiss: () -> Unit) {
    val zone = GooseSessionClocks.current().zone
    val now = rememberMinute()
    val today = remember(now, zone) { strainDayOf(now, zone) }
    var entry by rememberActivityEntry(day, isNap = true)
    val opened = remember(day) { ActivityEntry.fresh(day == today).chooseNap() }
    var asks by remember { mutableStateOf(false) }
    var refusal by remember { mutableStateOf<String?>(null) }
    val hours = entry.hours(now)
    LaunchedEffect(hours) {
        refusal = hours?.let { (start, end) -> CoreRecord.refusal(CoreRecord.Kind.NAP, start, end) }?.let { CoreRecord.sentence(CoreRecord.Kind.NAP, it, zone) }
    }
    LogActivityContent(
        page = LogActivityPage(
            entry = entry, opened = opened, day = day, today = today, now = now, zone = zone, isAlone = true, refusal = refusal, problem = error,
            ask = ActivityAsk.Close.takeIf { asks },
        ),
        actions = LogActivityActions(
            change = { entry = it }, save = { entry.hours(GooseSessionClocks.current().nowSec())?.let { (start, end) -> save(start, end) } },
            close = { if (entry == opened) dismiss() else asks = true }, discard = dismiss, keepEditing = { asks = false },
        ),
    )
}
