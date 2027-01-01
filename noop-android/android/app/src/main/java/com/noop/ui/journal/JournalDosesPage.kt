package com.noop.ui.journal

import com.noop.core.CorePk
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.NoopApplication
import com.noop.ProcessWriterAdmission
import com.noop.biohack.BiohackMutationSignal
import com.noop.biohack.DoseEvent
import com.noop.biohack.SaidRefusal
import com.noop.biohack.UndoAnswer
import com.noop.biohack.UndoableOperation
import com.noop.biohack.format.GooseDoseMark
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.lateDose
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseStrapState
import com.noop.biohack.format.alsoDue
import com.noop.biohack.format.comingUp
import com.noop.biohack.format.dayDidNotLoad
import com.noop.biohack.format.dosesDue
import com.noop.biohack.format.dueRow
import com.noop.biohack.format.inPlot
import com.noop.biohack.format.inUse
import com.noop.biohack.format.journalNotRead
import com.noop.biohack.format.journalNotWritten
import com.noop.biohack.format.levelAt
import com.noop.biohack.format.levelNow
import com.noop.biohack.format.loading
import com.noop.biohack.format.logAgainButton
import com.noop.biohack.format.logAgainLine
import com.noop.biohack.format.nextRow
import com.noop.biohack.format.notUndone
import com.noop.biohack.format.onBoardAt
import com.noop.biohack.format.onlyInPlot
import com.noop.biohack.format.running
import com.noop.biohack.format.takenDetail
import com.noop.biohack.format.withUndo
import com.noop.biohack.logicalDayNow
import com.noop.core.CoreBiohack
import com.noop.core.CoreGoose
import com.noop.core.CoreGooseWire
import com.noop.core.CoreReaderState
import com.noop.core.canRepeatDose
import com.noop.core.runCatchingCancellable
import com.noop.core.takesSite
import com.noop.data.DueDay
import com.noop.data.DueReads
import com.noop.data.InventoryLotDto
import com.noop.data.JournalStore
import com.noop.domain.GooseSessionClocks
import com.noop.ui.GooseNoticeBoard
import com.noop.ui.LocalGooseNotices
import com.noop.ui.LocalGooseStrapNow
import com.noop.ui.biohack.doseBlockerProblem
import com.noop.ui.biohack.notSavedWords
import com.noop.ui.biohack.rememberDeviceZone
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseChoice
import com.noop.ui.designsystem.components.GooseChoiceLayout
import com.noop.ui.designsystem.components.GooseChoiceOption
import com.noop.ui.designsystem.components.GooseEmptyState
import com.noop.ui.designsystem.components.GooseFigure
import com.noop.ui.designsystem.components.GooseFigureSize
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseHeaderDay
import com.noop.ui.designsystem.components.GooseHeaderTrailing
import com.noop.ui.designsystem.components.GooseJournalPage
import com.noop.ui.designsystem.components.GooseLane
import com.noop.ui.designsystem.components.GooseLevelPlot
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseMonth
import com.noop.ui.designsystem.components.GooseProblemLine
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseRows
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSheet
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseSupporting
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.GooseTone
import com.noop.ui.designsystem.components.GooseUndoList
import com.noop.ui.designsystem.components.edgeToEdge
import com.noop.ui.recovery.RecoveryRead
import com.noop.ui.today.AskAgainAt
import com.noop.ui.today.GooseDueChoices
import com.noop.ui.today.LocalGooseDueChoices
import com.noop.ui.today.TodayDueLayout
import com.noop.ui.today.TodayDueNow
import com.noop.ui.today.TodayLevels
import com.noop.ui.today.TodayUndo
import com.noop.ui.twin.rememberTodayClockEpochSec
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Doses, Food, Behaviours. The host of Journal gives them, and a page draws them under its own header. Null outside Journal. */
internal val LocalJournalTabs = compositionLocalOf<(@Composable () -> Unit)?> { null }

/** What the page of Doses opens. */
@Immutable
internal class JournalDosesActions(
    /** Only for the page when it is pushed over another one. */
    val back: (() -> Unit)? = null,
    val select: (LocalDate) -> Unit,
    /** [doseId] is open on the page of its compound, for the day the user is on. */
    val openDose: (doseId: String, day: LocalDate) -> Unit,
    /** The page of a compound that has no dose to open. */
    val openCompound: (compoundId: String) -> Unit,
    /** The Log sheet for the chosen day. */
    val logDose: (compoundId: String?) -> Unit,
    /** What the nights after a dose say of the compounds that are on board. */
    val openBodyResponse: (JournalDoses) -> Unit,
    val openSchedule: () -> Unit,
    /** All programs, or one of them. */
    val openPrograms: (programId: String?) -> Unit,
    val openVials: () -> Unit,
    val openCalendar: () -> Unit,
    val openRecipes: () -> Unit,
    val openWeek: (() -> Unit)?,
    val openBloodMarkers: (() -> Unit)?,
    /** The sleep planner, where a bedtime is set. */
    val openBedtime: (() -> Unit)? = null,
)

/** What the plot shows: the day, or that many days that end with it. */
private enum class Span(val days: Int) {
    Day(1), Week(7), Month(30), Quarter(90);

    val label: String get() = if (this == Day) "Day" else GooseFormatter.counted(days, "day")
}

/** The number of times anything these pages show was written, so that they read again. */
@Composable
internal fun rememberJournalRevision(): String {
    val doses by BiohackMutationSignal.generation.collectAsStateWithLifecycle()
    val food by JournalStore.foodWriteRevisions.collectAsStateWithLifecycle()
    val core by JournalStore.coreDataRevisions.collectAsStateWithLifecycle()
    return "$doses.$food.$core"
}

/**
 * Journal, Doses: page type 3. It puts the core's answers in the slots of [GooseJournalPage] and works nothing out: what stands in each is
 * in `JournalDoses.kt`, and the due card is Today's ([TodayDueNow]). Loading, a day that failed and a past day are this same page. The twin
 * of `DosesScreen.swift`.
 */
@Composable
internal fun JournalDosesPage(
    date: LocalDate,
    actions: JournalDosesActions,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    choices: GooseDueChoices? = LocalGooseDueChoices.current,
) {
    val context = LocalContext.current
    val zone = rememberDeviceZone()
    val clock = rememberTodayClockEpochSec()
    val today = remember(clock, zone) { logicalDayNow(zone) }
    val isToday = !date.isBefore(today)
    val revision = rememberJournalRevision()
    var tries by remember { mutableIntStateOf(0) }

    var read by remember(date, zone) { mutableStateOf<RecoveryRead<JournalDay>>(RecoveryRead.Loading) }
    LaunchedEffect(date, zone, isToday, revision, tries) {
        if (read is RecoveryRead.NotLoaded) read = RecoveryRead.Loading
        read = RecoveryRead.of { JournalDay.read(context, date, zone) }
    }
    val day = read.answer
    // A write can refresh the day between minute ticks. Taken and Repeat must see doses
    // through the instant of that read, while still excluding later, scheduled doses.
    val now = maxOf(clock, day?.readAt ?: clock)
    var held by remember { mutableStateOf(JournalReads()) }
    LaunchedEffect(day) { if (day != null) held = JournalReads.read(context, day) }
    val reads = if (held.date == date) held else JournalReads()

    // The core's due list is of the present, whatever day the page is on.
    var due by remember(zone) { mutableStateOf<RecoveryRead<DueDay>>(RecoveryRead.Loading) }
    LaunchedEffect(today, zone, revision, tries) {
        due = RecoveryRead.of {
            val specs = CorePk.catalog(context) + JournalStore.biohackStoreOrShut(context).listCustomCompounds()
            DueReads.load(context, specs, GooseSessionClocks.current().nowSec(), zone)
        }
        due.answer?.let { list -> choices?.wasRead(list.items.mapTo(HashSet()) { it.slotKey }) }
    }
    AskAgainAt(due.answer?.counts?.wakeAtEpochSec) { tries++ }
    val dueNow = remember(due, now, choices?.settled) {
        due.answer?.let { TodayDueLayout.due(it.items, it.snoozedUntil, now, choices?.settled.orEmpty()) }.orEmpty()
    }

    // A dose of a program that cannot be read may be due and is in no list, so the card says how many there are.
    val notRead = due.answer?.unreadable?.size ?: 0

    // The compound the user put in the plot alone. A way of looking: it goes when the app closes or the day turns.
    var chosen by remember(today) { mutableStateOf<String?>(null) }
    var span by rememberSaveable { mutableStateOf(Span.Day) }
    var showsAll by remember(date) { mutableStateOf(false) }
    var choosesPlot by remember(date) { mutableStateOf(false) }
    var choosesDay by remember { mutableStateOf(false) }
    val doses = remember(day, chosen, now) { day?.let { JournalDoses(it, chosen, now) } }
    val hasFailed = read is RecoveryRead.NotLoaded
    val waiting = if (hasFailed) GooseShown.Missing(GooseMissing.NotLoaded) else GooseShown.Loading
    val strap = LocalGooseStrapNow.current

    GooseJournalPage(
        header = GooseHeader(
            title = "Journal", back = actions.back?.let { GooseAction("Back", run = it) },
            trailing = GooseHeaderTrailing.Strap(strap?.state ?: GooseStrapState.NonePaired, strap?.open),
            day = GooseHeaderDay.of(date, today, strap?.syncedAt, now, zone, select = actions.select, openCalendar = { choosesDay = true }),
        ),
        tabs = { LocalJournalTabs.current?.invoke() },
        modifier = modifier.testTag("screen.doses"),
        listState = listState,
        card = {
            when {
                hasFailed || isToday && due is RecoveryRead.NotLoaded -> JournalNotLoaded(
                    date, today, retry = { tries++ }, goToToday = { actions.select(today) },
                    why = if (hasFailed) null else GooseFormatter.journalNotRead,
                    // No card hides a due dose.
                    saved = if (isToday) emptyList() else dueNow.take(1).map {
                        GooseFormatter.alsoDue(it.amount, it.name, it.item.scheduledEpochSec, zone)
                    },
                )
                isToday && choices != null && (dueNow.isNotEmpty() || notRead > 0) -> TodayDueNow(
                    due = dueNow, choices = choices, lots = rememberLots(dueNow, zone, revision), now = now, today = today, zone = zone,
                    mark = { id -> day?.mark(id) ?: TodayLevels.mark(id, JournalLevels.spec(id, emptyList())) },
                    open = { actions.logDose(it.compoundId) }, openSaved = { actions.openDose(it, today) },
                    programsNotRead = notRead,
                )
            }
        },
        figure = { Figure(doses, waiting, hasFailed, actions.openBedtime) },
        plot = { Plot(date, today, day, doses, span, hasFailed, now, zone, choose = { span = it }, openSheet = { choosesPlot = true }) },
        active = listOf(
            onBoard(doses, waiting, showsAll, showAll = { showsAll = true }, actions),
        ),
        comingUp = comingUp(doses, reads, actions),
        logged = logged(doses, reads, waiting, revision, actions),
        undo = { JournalCanBeUndone(revision, now, zone) },
        related = listOf(plans(doses, reads, due.answer, today, actions)),
    )
    if (choosesPlot && doses != null) {
        PlotSheet(
            doses,
            choose = {
                chosen = it
                choosesPlot = false
            },
            close = { choosesPlot = false },
        )
    }
    if (choosesDay) JournalDaySheet(date, today, choose = actions.select) { choosesDay = false }
}

/** Every vial as the core counts it, for the name of one that has expired. Only a dose with no vial at all has to say why. */
@Composable
private fun rememberLots(due: List<TodayDueLayout.Due>, zone: ZoneId, revision: String): List<InventoryLotDto> {
    val context = LocalContext.current
    val asks = due.any { it.item.usableVials.isEmpty() && it.item.route.takesSite }
    var lots by remember { mutableStateOf(emptyList<InventoryLotDto>()) }
    LaunchedEffect(asks, revision, zone) {
        if (asks) lots = runCatchingCancellable { TodayDueLayout.lots(context, zone) }.getOrDefault(emptyList())
    }
    return lots
}

/** A day that could not be read. [why] stands in place of the usual line, and [saved] last. */
@Composable
internal fun JournalNotLoaded(
    date: LocalDate, today: LocalDate, retry: () -> Unit, goToToday: () -> Unit, why: String? = null, saved: List<String> = emptyList(),
) {
    val isToday = !date.isBefore(today)
    val again = GooseSheetButton(GooseAction("Try again", run = retry), GooseButtonKind.Main)
    val back = GooseSheetButton(GooseAction("Go to today", run = goToToday), GooseButtonKind.Secondary)
    val words = why ?: "Goose could not read this day from the phone."
    GooseCard(
        title = GooseFormatter.dayDidNotLoad(date, today), lines = listOf(if (isToday) words else "$words Other days still work."),
        buttons = if (isToday) listOf(again) else listOf(back, again), saved = saved,
    )
}

/** The month behind the date of a page: one tap on a day goes there and closes. A day after today is off. */
@Composable
internal fun JournalDaySheet(date: LocalDate, today: LocalDate, choose: (LocalDate) -> Unit, close: () -> Unit) {
    var month by remember { mutableStateOf(date.withDayOfMonth(1)) }
    fun go(day: LocalDate) {
        choose(day)
        close()
    }
    GooseSheet(
        title = "Choose a day", dismiss = close,
        footer = {
            if (date.isBefore(today)) GooseButton("Go to today", GooseButtonKind.Secondary, Modifier.fillMaxWidth()) { go(today) }
        },
    ) { GooseMonth(month = month, today = today, choose = ::go, turn = { month = it }, chosen = date, latest = today) }
}

// ---- Figure ----

@Composable
private fun Figure(doses: JournalDoses?, waiting: GooseShown, hasFailed: Boolean, openBedtime: (() -> Unit)?) {
    val figure = doses?.figure ?: JournalFigure(
        "Level at bed", waiting, supporting = if (hasFailed) null else GooseSupporting.Reading("", GooseShown.Loading),
    )
    Column(Modifier.testTag("doses.figure"), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        GooseFigure(
            shown = figure.shown, size = GooseFigureSize.Medium, label = figure.label, status = figure.status?.let { it to GooseTone.Middle },
            supporting = figure.supporting,
        )
        // What stands there and nobody gave: the weight behind a level of alcohol, and the bedtime.
        doses?.weightAssumed?.let { GooseText(it, GooseType.Detail) }
        if (doses != null && doses.isBedAssumed) AssumedBedtimeLine(doses.bed, doses.zone, open = openBedtime.takeIf { doses.isToday })
    }
}

/**
 * `Assumes bed at 23:00`, and the way to set it. [open] is null on a past day: the sleep planner plans the night to come, so nothing there
 * changes a day that is over. Journal, the page of a compound and Today say it with this line.
 */
@Composable
internal fun AssumedBedtimeLine(bed: Long, zone: ZoneId, open: (() -> Unit)?) {
    Column {
        GooseText(GooseFormatter.assumesBedtime(bed, zone), GooseType.Detail)
        if (open != null) GooseButton(GooseFormatter.setBedtimeButton, GooseButtonKind.Quiet, Modifier.testTag("bedtime.set"), opensPage = true, press = open)
    }
}

// ---- Plot ----

@Composable
private fun Plot(
    date: LocalDate, today: LocalDate, day: JournalDay?, doses: JournalDoses?, span: Span, hasFailed: Boolean, now: Long, zone: ZoneId,
    choose: (Span) -> Unit, openSheet: () -> Unit,
) {
    val context = LocalContext.current
    // The levels over several days. Those of another day or another span never stand here.
    var spanned by remember(day?.date, span) { mutableStateOf<RecoveryRead<JournalLevels>>(RecoveryRead.Loading) }
    val from = date.minusDays(span.days - 1L)
    LaunchedEffect(day, span) {
        if (day != null && span != Span.Day) spanned = RecoveryRead.of { JournalLevels.read(context, day, from, day.levels.all.map { it.id }) }
    }
    val levels = if (span == Span.Day) null else spanned.answer
    val drawn = if (doses == null || span != Span.Day && levels == null) null else doses.plot(levels)
    val didNotLoad = hasFailed || span != Span.Day && spanned is RecoveryRead.NotLoaded
    val isWaiting = drawn == null && !didNotLoad
    val core = day?.base?.core?.takeIf { span == Span.Day }
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
        edgeToEdge {
            GooseLevelPlot(
                curves = drawn?.curves.orEmpty(), start = core?.windowStartEpochSec ?: levels?.start ?: JournalStore.logicalDayRange(from, zone).first,
                end = core?.windowEndEpochSec ?: levels?.end ?: (JournalStore.logicalDayRange(date, zone).last + 1), zone = zone, height = 226.dp,
                modifier = Modifier.testTag("doses.river"), others = drawn?.others.orEmpty(), now = now, bed = doses?.bedBeam?.takeIf { span == Span.Day },
                emptyReason = if (didNotLoad) GooseMissing.NotLoaded else GooseMissing.NotLogged, loading = isWaiting,
                loadingText = if (doses == null) GooseFormatter.loading(date, today) else null, ownUnit = drawn?.ownUnit ?: false,
            )
        }
        Column {
            GooseChoice(
                options = Span.entries.map { GooseChoiceOption(it.name, it.label) }, selected = span.name,
                select = { id -> Span.entries.firstOrNull { it.name == id }?.let(choose) }, modifier = Modifier.testTag("doses.span"),
                layout = GooseChoiceLayout.Range,
            )
            if (doses != null && doses.inPlot.size > 1) {
                GooseListRow(
                    title = "In the plot",
                    kind = GooseRowKind.Link(if (doses.chosen == null) GooseFormatter.inPlot(doses.drawnCount, doses.inPlot.size) else null),
                    modifier = Modifier.testTag("doses.inThePlot"), detail = doses.chosen?.let { GooseFormatter.onlyInPlot(it.curve.name) }, open = openSheet,
                )
            }
        }
    }
}

/** The sheet that only chooses: all together, or one compound with a curve on this day. */
@Composable
private fun PlotSheet(doses: JournalDoses, choose: (String?) -> Unit, close: () -> Unit) {
    GooseSheet(title = "In the plot", dismiss = close, footer = {}, modifier = Modifier.testTag("screen.inThePlot")) {
        GooseRows(inSheet = true) {
            GooseListRow(
                title = "All together", kind = GooseRowKind.Pick(doses.chosen == null), inSheet = true, open = { choose(null) },
                detail = if (doses.drawnCount == MOST_DRAWN) "Four at once, each as a share of its own peak" else "Each as a share of its own peak",
            )
            for (level in doses.inPlot) {
                GooseListRow(
                    title = level.curve.name, kind = GooseRowKind.Pick(doses.chosen?.id == level.id), note = doses.whyNotDrawn(level),
                    mark = level.curve.mark, inSheet = true, open = { choose(level.id) },
                    detail = doses.levels.shown(level.id, doses.moment)?.let {
                        if (doses.isToday) GooseFormatter.levelNow(it) else GooseFormatter.levelAt(it, doses.moment, doses.zone)
                    },
                )
            }
        }
    }
}

/** The most curves that the core puts in one plot. The sentence above says that number in words. */
private const val MOST_DRAWN = 4

// ---- On board ----

private fun onBoard(doses: JournalDoses?, waiting: GooseShown, showsAll: Boolean, showAll: () -> Unit, actions: JournalDosesActions): GooseSection {
    if (doses == null) return GooseSection("On board") { GooseListRow("Levels", GooseRowKind.Reading(waiting)) }
    val lanes = doses.lanes
    val shown = if (showsAll) lanes else lanes.take(JournalDoses.FIRST)
    val almostGone = doses.almostGone
    return GooseSection(
        title = if (doses.isToday) "On board" else GooseFormatter.onBoardAt(doses.bed, doses.zone), count = lanes.size.takeIf { it > 0 },
        note = if (almostGone == null) null else ({ GooseText(almostGone, GooseType.Detail) }),
        above = {
            if (lanes.isEmpty()) {
                GooseText(if (doses.isToday) "Nothing is on board." else "Nothing was on board then.", GooseType.Body, Modifier.testTag("doses.empty"))
            } else {
                edgeToEdge {
                    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S24)) {
                        for (lane in shown) {
                            Strip(lane, doses, isLast = lane.id == shown.last().id, tag = if (lane.id == shown.first().id) "doses.firstCompound" else "doses.card.${lane.id}") {
                                openCompound(lane.id, doses, actions)
                            }
                        }
                    }
                }
                if (lanes.size > shown.size) {
                    GooseButton(GooseFormatter.showMore(lanes.size - shown.size), GooseButtonKind.Quiet, press = showAll)
                }
            }
        },
    ) {
        GooseListRow(
            "Body response", GooseRowKind.Link("HRV, heart rate, sleep"), Modifier.testTag("doses.bodyResponse"),
            open = { actions.openBodyResponse(doses) },
        )
    }
}

/** A share of its strongest phase is no amount, so such a compound has its row and no strip. */
@Composable
private fun Strip(lane: JournalLane, doses: JournalDoses, isLast: Boolean, tag: String, open: () -> Unit) {
    val core = doses.day.base.core
    val level = lane.level
    if (level == null) {
        GooseListRow(
            lane.name, GooseRowKind.Value(lane.shown), Modifier.padding(horizontal = GooseSpacing.PageMargin).testTag(tag), detail = lane.detail,
            mark = lane.mark, open = open,
        )
    } else {
        GooseLane(
            mark = lane.mark, name = lane.name, shown = lane.shown, measure = level.curve.measure, points = level.curve.points,
            start = core.windowStartEpochSec, end = core.windowEndEpochSec, zone = doses.zone, modifier = Modifier.testTag(tag), detail = lane.detail,
            now = doses.now, bed = doses.bedBeam, showsTimes = isLast, open = open,
        )
    }
}

/** A compound opens with its last dose. */
private fun openCompound(compoundId: String, doses: JournalDoses, actions: JournalDosesActions) {
    val last = doses.day.doses.filter { TodayLevels.canonical(it.compoundId) == TodayLevels.canonical(compoundId) && it.takenAtEpochSec <= doses.moment }
        .minWithOrNull(JournalDoses.LATEST_FIRST)
    if (last == null) actions.openCompound(compoundId) else actions.openDose(last.id, doses.day.date)
}

// ---- Coming up ----

/** Only on today: what a past day still had to come is in its list of taken, skipped and missed doses. */
private fun comingUp(doses: JournalDoses?, reads: JournalReads, actions: JournalDosesActions): List<GooseSection> {
    if (doses == null || !doses.isToday) return emptyList()
    val coming = when (val read = reads.comingUp) {
        RecoveryRead.Loading -> return listOf(GooseSection("Coming up") { GooseListRow("Doses", GooseRowKind.Reading(GooseShown.Loading)) })
        RecoveryRead.NotLoaded -> return listOf(
            GooseSection("Coming up") { GooseListRow("Doses", GooseRowKind.Reading(GooseShown.Missing(GooseMissing.NotLoaded))) },
        )
        is RecoveryRead.Done -> read.value
    }
    if (coming.isEmpty()) return emptyList()
    return listOf(
        GooseSection("Coming up", count = coming.size) {
            for (next in coming) {
                GooseListRow(
                    next.title, GooseRowKind.Value(GooseShown.Value(next.shown)), Modifier.testTag("doses.comingUp.${next.id}"),
                    detail = GooseFormatter.comingUp(next.at, now = doses.now, zone = doses.zone, today = doses.day.date), mark = next.compoundId?.let(doses.day::mark),
                    open = {
                        when {
                            // One dose of today opens on the Log sheet: taking it early is a step of its own. Any other opens what plans it.
                            next.isOfToday && next.compoundId != null -> actions.logDose(next.compoundId)
                            next.programId != null && doses.day.programs.any { it.id == next.programId } -> actions.openPrograms(next.programId)
                            next.compoundId != null -> openCompound(next.compoundId, doses, actions)
                            else -> actions.openSchedule()
                        }
                    },
                )
            }
        },
    )
}

// ---- Logged ----

private fun logged(doses: JournalDoses?, reads: JournalReads, waiting: GooseShown, revision: String, actions: JournalDosesActions): List<GooseSection> {
    if (doses == null) return listOf(GooseSection("Taken") { GooseListRow("Doses", GooseRowKind.Reading(waiting)) })
    val untaken = reads.untaken.answer
    val missed = untaken?.missed.orEmpty()
    val skipped = untaken?.skipped.orEmpty()
    return buildList {
        // A day whose slots are not read says nothing of them, and a read that failed says so.
        if (reads.untaken is RecoveryRead.NotLoaded) {
            add(GooseSection("Missed") { GooseListRow("Doses", GooseRowKind.Reading(GooseShown.Missing(GooseMissing.NotLoaded))) })
        }
        // One missed dose has the button under it. Several have one each, so that nobody has to guess which is logged.
        val only = missed.singleOrNull()
        if (missed.isNotEmpty()) add(
            GooseSection(
                "Missed", count = missed.size,
                below = if (only == null) null else ({
                    GooseButton("Log the missed dose", GooseButtonKind.Secondary, Modifier.fillMaxWidth().testTag("doses.logMissed")) {
                        actions.logDose(only.compoundId)
                    }
                }),
            ) {
                for (slot in missed) WasDue(slot, "Missed", GooseTone.Middle, doses, log = if (missed.size > 1) ({ actions.logDose(slot.compoundId) }) else null)
            },
        )
        if (skipped.isNotEmpty()) add(GooseSection("Skipped", count = skipped.size) { for (slot in skipped) WasDue(slot, "Skipped", GooseTone.None, doses) })
        add(taken(doses, untaken?.late.orEmpty(), revision, actions))
    }
}

@Composable
private fun WasDue(slot: JournalSlot, word: String, tone: GooseTone, doses: JournalDoses, log: (() -> Unit)? = null) {
    val name = doses.day.name(slot.compoundId)
    GooseListRow(
        name, GooseRowKind.Fact(word, tone = tone), Modifier.testTag("doses.slot.${slot.slotKey}"),
        detail = GooseFormatter.dueRow(slot.dueAt, slot.amount, doses.zone), detailAmount = slot.amount,
        mark = doses.day.mark(slot.compoundId), action = log?.let { GooseAction("Log", spoken = "Log $name", run = it) },
    )
}

private fun taken(doses: JournalDoses, late: Map<String, JournalSlot>, revision: String, actions: JournalDosesActions): GooseSection {
    val all = doses.taken
    val last = doses.last?.takeIf { doses.isToday }
    return GooseSection(
        "Taken", count = all.size.takeIf { it > 0 },
        above = if (all.isNotEmpty()) null else ({
            GooseEmptyState(
                title = if (doses.isToday) "No doses today" else "No doses that day", sentence = "What you log or take shows here.",
                modifier = Modifier.testTag("doses.none"), button = GooseAction("Log dose") { actions.logDose(null) },
            )
        }),
        below = if (last == null) null else ({ JournalRepeat(last, doses.day, revision) }),
    ) {
        for (dose in all) {
            val amount = JournalDoses.amount(dose)
            val due = late[dose.id]?.dueAt
            GooseListRow(
                doses.day.name(dose.compoundId),
                if (due != null) GooseRowKind.Link(GooseDoseMark.TakenLate.text)
                else GooseRowKind.Value(if (dose.unreadable != null) GooseShown.Missing(GooseMissing.NotLoaded) else GooseShown.Value(amount)),
                Modifier.testTag("doses.taken.${dose.id}"),
                detail = if (due != null) GooseFormatter.lateDose(dose.takenAtEpochSec, due, amount, doses.zone, dose.utcOffsetSeconds)
                else GooseFormatter.takenDetail(
                    dose.takenAtEpochSec, dose.recordedRoute, hasVial = dose.lotId != null, hasCurve = JournalLevels.hasCurve(doses.day.spec(dose.compoundId)),
                    zone = doses.zone, loggedOffsetSec = dose.utcOffsetSeconds,
                ),
                detailAmount = amount.takeIf { due != null },
                mark = doses.day.mark(dose.compoundId), open = { actions.openDose(dose.id, doses.day.date) },
            )
        }
    }
}

/** A preview verifies the new draft, not the saved row from which it came. Recheck that row by id before writing. */
internal suspend fun <T> repeatJournalDose(
    source: DoseEvent,
    writer: ProcessWriterAdmission,
    generation: Long,
    read: (String) -> DoseEvent?,
    save: suspend () -> T,
): T {
    val result = writer.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION, generation) {
        if (!source.canRepeatDose || JournalDoses.isOfAMeal(source) || read(source.id) != source) {
            throw SaidRefusal("This dose cannot be repeated. Check the dose again")
        }
        save()
    }
    if (result is ProcessWriterAdmission.AdmissionResult.Executed) return result.value
    throw SaidRefusal("The journal changed. Check the dose again")
}

/**
 * "Log 120 mg Caffeine again", and under it what else that records. One tap stores the dose that the button names, at the moment of the tap.
 * It never copies the site, the vial or the meal of the last one, because the page does not show them. A dose with a release form or a
 * half-life of its own has no such button: nothing here could say so before the tap. It is logged on the Log sheet.
 */
@Composable
private fun JournalRepeat(last: DoseEvent, day: JournalDay, revision: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val notices = LocalGooseNotices.current
    val spec = day.spec(last.compoundId)
    if (!last.canRepeatDose) return
    val recordedRoute = last.recordedRoute ?: return
    if (last.overrideHalfLifeHours != null || spec != null && last.formulation != spec.defaultFormulation) return
    val writer = NoopApplication.writerAdmissionOrNull(context) ?: return
    val generation = remember(day, writer) { writer.currentGeneration() }
    // Retries of one tap keep its request id until the core confirms the save.
    var requestId by remember(last.id) { mutableStateOf("repeat-${UUID.randomUUID()}") }
    var working by remember { mutableStateOf(false) }
    // Keep this snapshot's button closed until the journal has read back a successful save.
    var committed by remember(day) { mutableStateOf(false) }
    var problem by remember(last.id) { mutableStateOf<String?>(null) }
    // Why the core would not store it now.
    var refused by remember(last.id) { mutableStateOf<String?>(null) }
    val name = day.name(last.compoundId)
    val zone = day.zone
    val draft = remember(last, requestId, zone) {
        CoreBiohack.DoseDraftWire(
            requestId = requestId, compoundId = spec?.id ?: last.compoundId, compoundName = spec?.name ?: last.compoundName,
            amount = if (last.doseUnknown || last.doseAmount <= 0) CoreBiohack.DoseAmountDraftWire.Unrecorded
            else CoreBiohack.DoseAmountDraftWire.Known(last.doseAmount, last.doseUnit.name),
            route = recordedRoute.name, formulation = last.formulation.name, zoneId = zone.id,
        )
    }

    suspend fun preview(at: Long) = CoreGoose.doseCommitPreview(
        draft, nowMs = at, zone = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochMilli(at)), zoneId = zone.id,
    )
    LaunchedEffect(draft, revision) {
        refused = runCatchingCancellable { doseBlockerProblem(preview(GooseSessionClocks.current().nowMs()).blockers, name, vial = null) }.getOrNull()
    }

    fun log() {
        if (working || committed) return
        working = true
        problem = null
        scope.launch {
            val at = GooseSessionClocks.current().nowMs()
            val stored = withContext(Dispatchers.IO + NonCancellable) {
                runCatchingCancellable {
                    val hash = preview(at).draftHash
                    repeatJournalDose(last, writer, generation, { JournalStore.biohackStoreOrShut(context).getDoseById(it) }) {
                        CoreBiohack.commitDose(
                            dbPath = CoreBiohack.defaultDbPath(context.applicationContext), zone = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochMilli(at)),
                            draft = draft, draftHash = hash, tapEpochMs = at,
                        )
                    }
                }
            }
            stored.onSuccess { answer ->
                committed = true
                CoreReaderState.noteDoseJournalChanged()
                // Another tap is another dose.
                requestId = "repeat-${UUID.randomUUID()}"
                if (answer.status != "REPLAYED" && answer.status != "UNDONE") {
                    JournalUndo.announce(context, notices, zone) { it.madeAtMs >= at && it.kind.startsWith("dose") }
                }
            }.onFailure { problem = notSavedWords(it) }
            working = false
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        GooseButton(
            GooseFormatter.logAgainButton(JournalDoses.amount(last), name), GooseButtonKind.Secondary, Modifier.fillMaxWidth().testTag("doses.repeat"),
            enabled = !working && !committed && refused == null, working = working, press = ::log,
        )
        val wrong = problem
        if (wrong != null) GooseProblemLine(wrong)
        else Box(Modifier.fillMaxWidth(), Alignment.Center) { GooseText(refused ?: GooseFormatter.logAgainLine(recordedRoute), GooseType.Detail) }
    }
}

// ---- Can be undone ----

/** Every tap of the last 15 minutes that can be taken back, by the core's own list, so it is the same after the app was closed. */
@Composable
internal fun JournalCanBeUndone(revision: String, now: Long, zone: ZoneId) {
    val context = LocalContext.current
    val notices = LocalGooseNotices.current
    val scope = rememberCoroutineScope()
    var operations by remember { mutableStateOf(emptyList<UndoableOperation>()) }
    // Why the last Undo here did not work.
    var problem by remember { mutableStateOf<String?>(null) }
    var undoing by remember { mutableStateOf(false) }
    var again by remember { mutableIntStateOf(0) }
    LaunchedEffect(revision, notices?.notice?.id, again) {
        // One that cannot be read has nothing to offer: a list from memory could undo the wrong tap.
        operations = runCatchingCancellable { JournalUndo.all(context) }.getOrDefault(emptyList())
    }
    val items = remember(operations, now) {
        val nowMs = GooseSessionClocks.current().nowMs()
        operations.mapNotNull { TodayUndo.item(it, nowMs, zone) }
    }

    fun undo(id: String) {
        val operation = operations.firstOrNull { it.id == id } ?: return
        if (undoing) return
        undoing = true
        scope.launch {
            problem = JournalUndo.takeBack(context, operation, notices, zone)
            again++
            undoing = false
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        GooseUndoList(items, ::undo)
        problem?.takeIf { items.isNotEmpty() }?.let { GooseProblemLine(it) }
    }
}

// ---- Related ----

/** The pages of the plan and the supply. They open also while the day loads, and then say nothing of it. */
private fun plans(doses: JournalDoses?, reads: JournalReads, due: DueDay?, today: LocalDate, actions: JournalDosesActions): GooseSection {
    fun count(number: Int) = if (number == 0) "None" else number.toString()
    fun counted(read: RecoveryRead<Int>, word: (Int) -> String): GooseRowKind = when (read) {
        RecoveryRead.NotLoaded -> GooseRowKind.Value(GooseShown.Missing(GooseMissing.NotLoaded))
        else -> GooseRowKind.Link(read.answer?.let { if (it == 0) "None" else word(it) })
    }
    val next = reads.comingUp.answer?.takeIf { doses?.isToday == true }
    val schedule = when {
        doses?.isToday == true && (due?.counts?.due ?: 0) > 0 -> GooseFormatter.dosesDue(due?.counts?.due ?: 0)
        next != null -> next.firstOrNull()?.let { GooseFormatter.nextRow(it.at, doses?.zone ?: GooseSessionClocks.current().zone, today) } ?: "None"
        else -> null
    }
    val month = doses?.day?.adherence
    return GooseSection("Plans and supply") {
        GooseListRow("Schedule", GooseRowKind.Link(schedule), Modifier.testTag("doses.manageSchedules"), open = actions.openSchedule)
        GooseListRow(
            "Programs", counted(reads.programsRunning) { GooseFormatter.running(it) }, Modifier.testTag("doses.programs.open"),
            open = { actions.openPrograms(null) },
        )
        GooseListRow("Vials", counted(reads.vialsInUse) { GooseFormatter.inUse(it) }, Modifier.testTag("doses.vialBench"), open = actions.openVials)
        GooseListRow("Recipes", GooseRowKind.Link(doses?.let { count(it.day.recipes) }), Modifier.testTag("doses.nav.recipes"), open = actions.openRecipes)
        GooseListRow(
            "Calendar",
            GooseRowKind.Link(month?.let { JournalDoses.takenInMonth(it, today) }),
            Modifier.testTag("doses.calendar"), open = actions.openCalendar,
        )
        actions.openWeek?.let { GooseListRow("Nights after doses", GooseRowKind.Link(), Modifier.testTag("doses.nav.week"), open = it) }
        actions.openBloodMarkers?.let {
            GooseListRow("Blood markers", counted(reads.bloodMarkers) { number -> count(number) }, Modifier.testTag("doses.nav.biomarkers"), open = it)
        }
    }
}

/** A tap of the last 15 minutes and its one Undo, from a notice or from the list. */
internal object JournalUndo {
    suspend fun all(context: Context): List<UndoableOperation> = withContext(Dispatchers.IO) {
        JournalStore.biohackStoreOrShut(context).undoable(GooseSessionClocks.current().nowMs())
    }

    /** Says what a tap did, by the core's list, with its Undo. [which] finds the tap. [changes] are what else it changed. */
    suspend fun announce(
        context: Context, notices: GooseNoticeBoard?, zone: ZoneId, title: String? = null, changes: List<String> = emptyList(),
        undone: () -> Unit = {}, which: (UndoableOperation) -> Boolean,
    ) {
        val operation = runCatchingCancellable { all(context).firstOrNull(which) }.getOrNull()
        val words = title ?: operation?.let { TodayUndo.title(it, zone) } ?: return
        if (operation == null) {
            notices?.show(title = words, detail = changes.joinToString(". ").ifEmpty { null })
            return
        }
        notices?.show(title = words, detail = GooseFormatter.withUndo(changes), id = operation.id) {
            takeBack(context, operation, notices, zone).also { if (it == null) undone() }
        }
    }

    /** Null when it worked, else the words that say why not. */
    suspend fun takeBack(
        context: Context, operation: UndoableOperation, notices: GooseNoticeBoard?, zone: ZoneId,
    ): String? {
        val answer = withContext(Dispatchers.IO + NonCancellable) {
            runCatchingCancellable { JournalStore.biohackStoreOrShut(context).undo(operation.id, GooseSessionClocks.current().nowMs()) }.getOrNull()
        }
        return when (answer) {
            UndoAnswer.Done -> {
                CoreReaderState.noteDoseJournalChanged()
                notices?.show(title = TodayUndo.undone(operation))
                null
            }
            is UndoAnswer.ChangedSince -> GooseFormatter.notUndone(answer.name, answer.atMs / 1_000, zone)
            // It is gone from the list, which is read again.
            UndoAnswer.TooLate, UndoAnswer.NotFound -> "Not undone"
            null -> GooseFormatter.journalNotWritten
        }
    }
}
