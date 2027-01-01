package com.noop.ui.biohack

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.noop.biohack.DoseEvent
import com.noop.biohack.format.GooseDraw
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.comparedNights
import com.noop.biohack.format.deleteDoseButton
import com.noop.biohack.format.deletedDose
import com.noop.biohack.format.halfLifeRange
import com.noop.biohack.format.inUse
import com.noop.biohack.format.levelTitle
import com.noop.biohack.format.levelTitleAt
import com.noop.biohack.format.nightsCompared
import com.noop.biohack.format.nightsSoFar
import com.noop.biohack.format.siteNext
import com.noop.biohack.format.siteUsed
import com.noop.biohack.format.stepOf
import com.noop.biohack.format.vialBackTo
import com.noop.biohack.logicalDayNow
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseSessionNote
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.Route
import com.noop.core.CoreBiohack
import com.noop.core.CoreBodyContext
import com.noop.core.CoreGooseWire
import com.noop.core.CoreRead
import com.noop.core.ReadResult
import com.noop.core.isInjected
import com.noop.core.takesSite
import com.noop.data.DueReads
import com.noop.data.GooseStoreGateway
import com.noop.data.InjectionSiteCode
import com.noop.data.InventoryLotDto
import com.noop.data.JournalStore
import com.noop.data.ProgramSummaryDto
import com.noop.data.SiteRotationStatusDto
import com.noop.data.WorkoutRow
import com.noop.ui.LocalGooseNotices
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseChoice
import com.noop.ui.designsystem.components.GooseChoiceLayout
import com.noop.ui.designsystem.components.GooseChoiceOption
import com.noop.ui.designsystem.components.GooseDetailPage
import com.noop.ui.designsystem.components.GooseEmptyState
import com.noop.ui.designsystem.components.GooseFigure
import com.noop.ui.designsystem.components.GooseFigureSize
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseHeaderDay
import com.noop.ui.designsystem.components.GooseHistoryPlot
import com.noop.ui.designsystem.components.GooseHistoryPoint
import com.noop.ui.designsystem.components.GooseLevelCurve
import com.noop.ui.designsystem.components.GooseLevelMeasure
import com.noop.ui.designsystem.components.GooseLevelPlot
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseProblemLine
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseSupporting
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.GooseVialRow
import com.noop.ui.designsystem.components.edgeToEdge
import com.noop.ui.journal.AssumedBedtimeLine
import com.noop.ui.journal.JournalDay
import com.noop.ui.journal.JournalDaySheet
import com.noop.ui.journal.JournalDoses
import com.noop.ui.journal.JournalLevels
import com.noop.ui.journal.JournalNotLoaded
import com.noop.ui.journal.JournalUndo
import com.noop.ui.journal.rememberJournalRevision
import com.noop.ui.presenter.LocalGooseShowUndo
import com.noop.ui.recovery.RecoveryRead
import com.noop.ui.today.TodayDueLayout
import com.noop.ui.today.TodayLevels
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.twin.rememberTodayClockEpochSec
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The pages that a dose's page opens besides its own. Null where the shell has none: the row then opens nothing. */
@Immutable
class DosePageLinks(
    val openSleep: ((LocalDate) -> Unit)? = null,
    val openRecovery: ((LocalDate) -> Unit)? = null,
    val openHrv: ((LocalDate) -> Unit)? = null,
    /** The doses that were logged together, by the id of the stack. */
    val openStack: ((String) -> Unit)? = null,
    /** The saved program, or the schedule itself for a standalone plan. */
    val openProgram: ((programId: String) -> Unit)? = null,
    /** The sleep planner, where a bedtime is set. */
    val openBedtime: (() -> Unit)? = null,
)

/** One dose, open on the page of its compound. */
@Composable
fun DoseDetailScreen(
    doseId: String,
    epochDay: Long,
    onBack: () -> Unit,
    /** The page says itself that a dose is gone, and has its Undo, so nothing is handed to the shell any more. */
    @Suppress("UNUSED_PARAMETER") onDeleted: (UndoableCommitReceipt) -> Unit = {},
    @Suppress("UNUSED_PARAMETER") onOpenWorkout: ((WorkoutRow) -> Unit)? = null,
    onOpenSleepNight: ((Long) -> Unit)? = null,
    onOpenRecoveryDetail: ((Long) -> Unit)? = null,
    onOpenMetricHistory: ((GooseMetricKey, Long) -> Unit)? = null,
    @Suppress("UNUSED_PARAMETER") onPreviousDoses: ((String) -> Unit)? = null,
    onOpenDoseDetail: ((String, Long) -> Unit)? = null,
    onOpenStack: ((String) -> Unit)? = null,
    onOpenProgram: ((String) -> Unit)? = null,
) = DosePage(
    compoundId = null, doseId = doseId, date = LocalDate.ofEpochDay(epochDay), onBack = onBack, onOpenDose = onOpenDoseDetail,
    links = DosePageLinks(
        openSleep = onOpenSleepNight?.let { open -> { open(it.toEpochDay()) } },
        openRecovery = onOpenRecoveryDetail?.let { open -> { open(it.toEpochDay()) } },
        openHrv = onOpenMetricHistory?.let { open -> { open(GooseMetricKey.Hrv, it.toEpochDay()) } },
        openStack = onOpenStack, openProgram = onOpenProgram,
    ),
)

/** A compound without one dose that was tapped. Its last dose is open, if it has any. */
@Composable
internal fun DoseCompoundPage(
    compoundId: String, date: LocalDate, onBack: () -> Unit, onOpenDose: ((String, Long) -> Unit)?, links: DosePageLinks = DosePageLinks(),
) = DosePage(compoundId, doseId = null, date = date, onBack = onBack, onOpenDose = onOpenDose, links = links)

/** How far back the plot reaches. */
private enum class DoseSpan(val days: Int) {
    Week(7), Month(30), Quarter(90), All(0);

    val label: String get() = if (this == All) "All" else GooseFormatter.counted(days, "day")
}

private enum class DoseSheet { Edit, Felt, Vials, Sites, Day }

/** What the slots of the page share. */
@Immutable
internal class DoseFacts(
    val id: String?,
    val date: LocalDate,
    val today: LocalDate,
    val zone: ZoneId,
    val now: Long,
    val day: JournalDay?,
    val hasFailed: Boolean,
    val reads: DosePageReads?,
    val doseId: String?,
    deletedId: String?,
    movedId: String? = null,
) {
    val isToday: Boolean get() = !date.isBefore(today)
    val moment: Long get() = if (isToday) now else day?.bed ?: now
    val waiting: GooseShown get() = if (hasFailed) GooseShown.Missing(GooseMissing.NotLoaded) else GooseShown.Loading
    val spec: PkCompoundSpec? = id?.let { day?.spec(it) }
    val name: String = id?.let { day?.name(it) ?: ClinicalCatalog.findByIdOrAlias(it)?.name }.orEmpty()
    val hasCurve: Boolean get() = JournalLevels.hasCurve(spec)

    /** The All doses link counts the entire compound history, including a dose moved to a later day. */
    val historyCount: Int? = reads?.all?.answer?.count { it.id != deletedId }

    /** Every dose of the compound up to this day, the latest first. */
    val doses: List<DoseEvent> = (reads?.all?.answer ?: day?.doses?.filter { TodayLevels.canonical(it.compoundId) == id }.orEmpty())
        .filter { it.id != deletedId && it.id != movedId && it.takenAtEpochSec <= now && !doseDay(it, zone).isAfter(date) }
        .sortedWith(JournalDoses.LATEST_FIRST)

    /** A refresh must never reopen a dose outside the page or substitute another for the tapped one. */
    val open: DoseEvent? = when {
        deletedId != null || movedId != null -> null
        doseId == null -> doses.firstOrNull()
        else -> doses.firstOrNull { it.id == doseId }
    }

    val hasOtherDoses: Boolean = (historyCount ?: doses.size) > (if (open == null) 0 else 1)

    /** A deliberate history tap targets the exact dose on its own day. */
    fun openHistoryDose(dose: DoseEvent, navigate: ((String, Long) -> Unit)?) {
        navigate?.invoke(dose.id, doseDay(dose, zone).toEpochDay())
    }

    /** What the core says of the compound on board. */
    val onBoard: CoreGooseWire.CoreSubstancesSnapshot.OnBoard? = day?.substances?.onBoard?.firstOrNull { TodayLevels.canonical(it.compoundId) == id }
    val level: TodayLevels.Level? = id?.let { day?.levels?.get(it) }

    val stateLine: String?
        get() = onBoard?.dosesLeftOut?.text
            ?: day?.substances?.weightAssumed?.takeIf { level?.curve?.measure == GooseLevelMeasure.BloodAlcohol }

    /** The bedtime the figure of a past day is of, when nobody set it. The figure of today is of now. */
    val assumedBed: Long? get() = day?.takeIf { !isToday && it.base.core.bedtimeAssumed != null }?.bed

    fun time(dose: DoseEvent): String = GooseFormatter.doseDateTime(dose.takenAtEpochSec, zone, today, dose.utcOffsetSeconds)
}

/**
 * One compound with its open dose: page type 2. The level, its history, the dose as it is stored, the night after it, and the doses before
 * it. It works nothing out: the day and the levels are the core's ([JournalDay], [JournalLevels]), what else the journal knows is in
 * [DosePageReads] and [DoseReads], and the words are the formatter's. The twin of `DoseDetailScreen.swift`.
 */
@Composable
private fun DosePage(
    compoundId: String?, doseId: String?, date: LocalDate, onBack: () -> Unit, onOpenDose: ((String, Long) -> Unit)?, links: DosePageLinks,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val notices = LocalGooseNotices.current
    val zone = rememberDeviceZone()
    val now = rememberTodayClockEpochSec()
    val today = remember(now, zone) { logicalDayNow(zone) }
    var epochDay by rememberSaveable(date) { mutableLongStateOf(date.toEpochDay()) }
    val shownDate = LocalDate.ofEpochDay(epochDay)
    val revision = rememberJournalRevision()
    var tries by remember { mutableIntStateOf(0) }

    // A page that was opened for a dose learns from it which compound it is about, and keeps that when the dose is deleted.
    var foundId by rememberSaveable(compoundId, doseId) { mutableStateOf(compoundId?.let(TodayLevels::canonical)) }
    var isGone by rememberSaveable(doseId) { mutableStateOf(false) }
    var findFailed by remember { mutableStateOf(false) }
    LaunchedEffect(doseId, tries) {
        if (foundId != null || doseId == null) return@LaunchedEffect
        val found = RecoveryRead.of { JournalStore.biohackStoreOrShut(context).getDoseById(doseId)?.compoundId.orEmpty() }
        findFailed = found is RecoveryRead.NotLoaded
        found.answer?.let { if (it.isEmpty()) isGone = true else foundId = TodayLevels.canonical(it) }
    }
    val id = foundId

    var dayRead by remember(shownDate, zone) { mutableStateOf<RecoveryRead<JournalDay>>(RecoveryRead.Loading) }
    LaunchedEffect(shownDate, zone, today, revision, tries) {
        if (dayRead is RecoveryRead.NotLoaded) dayRead = RecoveryRead.Loading
        dayRead = RecoveryRead.of { JournalDay.read(context, shownDate, zone) }
    }
    val day = dayRead.answer
    // After a write the page keeps what it had until it has read again.
    var reads by remember(id, shownDate) { mutableStateOf<DosePageReads?>(null) }
    LaunchedEffect(id, day) { if (id != null && day != null) reads = DosePageReads.read(context, day, id) }

    // The dose this page was open for was deleted here. Its place then holds the list of the others.
    var deletedId by rememberSaveable(doseId) { mutableStateOf<String?>(null) }
    // A move only clears this day's selection, including while the old read is still on screen.
    var movedId by rememberSaveable(compoundId, doseId, shownDate) { mutableStateOf<String?>(null) }
    val page = remember(id, shownDate, today, zone, now, day, dayRead, findFailed, reads, doseId, deletedId, movedId) {
        DoseFacts(id, shownDate, today, zone, now, day, dayRead is RecoveryRead.NotLoaded || findFailed, reads, doseId, deletedId, movedId)
    }
    val open = page.open
    var opened by remember(open?.id) { mutableStateOf<DoseReads?>(null) }
    LaunchedEffect(open, day) { if (open != null && day != null) opened = DoseReads.read(context, day, open) }

    var span by rememberSaveable { mutableStateOf(DoseSpan.Month) }
    var sheet by rememberSaveable { mutableStateOf<DoseSheet?>(null) }
    var showsAll by rememberSaveable { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    // Why the last Delete did nothing.
    var problem by remember(open?.id) { mutableStateOf<String?>(null) }

    /** It goes at once. The notice names it and what came back into its vial, and Undo is there for 15 minutes. */
    fun delete(dose: DoseEvent) {
        if (working) return
        working = true
        problem = null
        scope.launch {
            val operationId = "del-undo:${UUID.randomUUID()}"
            try {
                withContext(NonCancellable) { JournalStore.deleteDoseLive(context, dose.id, operationId, journalOnly = false) }
                // A page opened for this dose stays, with the others in its place.
                deletedId = dose.id
                val vial = DoseNotices.vial(context, dose.lotId, zone)?.let { GooseFormatter.vialBackTo(it.name, it.left, it.unit) }
                JournalUndo.announce(
                    context, notices, zone,
                    title = GooseFormatter.deletedDose(JournalDoses.amount(dose), page.name, dose.takenAtEpochSec, zone, today, dose.utcOffsetSeconds),
                    changes = listOfNotNull(vial), undone = { deletedId = null },
                ) { it.id == operationId }
            } catch (stopped: CancellationException) {
                throw stopped
            } catch (error: Exception) {
                problem = notSavedWords(error)
            } finally {
                working = false
            }
        }
    }

    fun openHistoryDose(dose: DoseEvent) = page.openHistoryDose(dose) { selectedId, selectedDay ->
        // All doses belongs to this entry. The router ignores a push of the same ID and day.
        if (selectedId == doseId && selectedDay == date.toEpochDay()) {
            epochDay = selectedDay
            showsAll = false
        } else {
            onOpenDose?.invoke(selectedId, selectedDay)
        }
    }
    if (showsAll && id != null) {
        BackHandler { showsAll = false }
        DoseHistoryPage(id, page.name, zone, today, revision, back = { showsAll = false }, open = ::openHistoryDose)
        return
    }
    GooseDetailPage(
        header = GooseHeader(
            title = page.name, titleShrinks = true, back = GooseAction("Back", run = onBack),
            // A compound's page has no strap chip, so it has no time of the last sync either.
            day = GooseHeaderDay.of(
                shownDate, today, syncedAt = null, now = now, zone = zone, select = { epochDay = it.toEpochDay() }, openCalendar = { sheet = DoseSheet.Day },
            ).copy(syncedText = null),
        ),
        modifier = Modifier.testTag("screen.doseDetail"),
        card = {
            if (page.hasFailed) JournalNotLoaded(shownDate, today, retry = { tries++ }, goToToday = { epochDay = today.toEpochDay() })
        },
        figure = { Figure(page) },
        stateLine = if (page.stateLine == null && page.assumedBed == null) null else drawn {
            Column {
                page.stateLine?.let { GooseText(it, GooseType.Body) }
                page.assumedBed?.let { AssumedBedtimeLine(it, page.zone, open = null) }
            }
        },
        history = { History(page, span) { span = it } },
        parts = doseSections(page, opened, isGone, working, problem, openSheet = { sheet = it }, delete = ::delete),
        source = listOfNotNull(open?.let { nightAfter(it, page, opened, links) }),
        earlier = earlier(page, showAll = { showsAll = true }, open = ::openHistoryDose),
        related = listOf(bodyResponse(page), related(page, links) { sheet = it }),
    )
    val close = { sheet = null }
    when (sheet) {
        DoseSheet.Edit -> {
            val stored = opened
            if (open != null && day != null && stored?.event != null) DoseEditSheet(
                stored.event, page.name, day, stored, reads?.injections.orEmpty(), now, today, close,
                onMove = { movedId = it },
            )
        }
        DoseSheet.Felt -> if (open != null) DoseFeltSheet(open, page.name, zone, today, close)
        DoseSheet.Vials -> if (day != null) DoseCaptureDeck(
            isSample = false, selectedDate = shownDate, zone = zone, allCompounds = day.compounds, overrides = emptyMap(), scheduledSuggestions = emptyList(),
            initialCompoundId = page.spec?.id ?: id, initialSupplyTab = PkReconstitutionSheetTab.VIAL_U100, onDismiss = close, onSaveDose = {}, onDeleteDose = {},
            onSaved = { JournalStore.noteDoseJournalChanged() }, onCommittedReceipt = LocalGooseShowUndo.current,
        )
        DoseSheet.Sites -> SiteRotationOverlay(status = reads?.sites, initialSelectedSite = reads?.sites?.recommendedSite, onDismiss = close)
        DoseSheet.Day -> JournalDaySheet(shownDate, today, choose = { epochDay = it.toEpochDay() }, close = close)
        null -> Unit
    }
}

/** A slot that is there only sometimes, said so that the compiler knows it draws. */
private fun drawn(content: @Composable () -> Unit): @Composable () -> Unit = content

// ---- The figure ----

@Composable
private fun Figure(page: DoseFacts) {
    val half = page.spec?.halfLifeHours
    val range = page.spec?.provenance?.halfLifeRangeHours?.takeIf { half != null && half in it && it.start < it.endInclusive }
    GooseFigure(
        shown = level(page), size = GooseFigureSize.Medium, modifier = Modifier.testTag("doseDetail.currentLevel"),
        label = when {
            page.day == null -> "Level"
            page.assumedBed != null -> GooseFormatter.levelTitleAt(page.moment, page.zone)
            else -> GooseFormatter.levelTitle(page.moment, atBed = !page.isToday, zone = page.zone)
        },
        supporting = half?.let { hours ->
            GooseSupporting.Reading(
                "Half-life", GooseShown.Value(GooseFormatter.halfLife(hours)), range?.let { GooseFormatter.halfLifeRange(it.start, it.endInclusive) },
            )
        },
    )
}

/** Always a level where there can be one: a compound's own page shows also what is too little for the lists. */
private fun level(page: DoseFacts): GooseShown {
    val day = page.day ?: return page.waiting
    if (!page.hasCurve) return GooseShown.Missing(GooseMissing.NoCurve)
    page.id?.let { day.levels.shown(it, page.moment) }?.let { return GooseShown.Value(it).withReason() }
    page.onBoard?.let { return JournalLevels.shown(it.activeNowCanonical, it.displayUnitLabel, page.spec) }
    val all = page.reads?.all ?: return GooseShown.Loading
    return when {
        all is RecoveryRead.NotLoaded -> GooseShown.Missing(GooseMissing.NotLoaded)
        all is RecoveryRead.Loading -> GooseShown.Loading
        page.doses.isEmpty() -> GooseShown.Missing(GooseMissing.NotLogged)
        page.doses.all { it.doseUnknown } -> GooseShown.Missing(GooseMissing.NotMeasured)
        // Nothing of it reaches this day any more.
        else -> page.spec?.let { GooseShown.Value(GooseFormatter.level(0.0, it.defaultDose.unit)) } ?: GooseShown.Missing(GooseMissing.NotLoaded)
    }
}

// ---- The history ----

@Composable
private fun History(page: DoseFacts, span: DoseSpan, choose: (DoseSpan) -> Unit) {
    val context = LocalContext.current
    // "All" goes back to the first dose, and never shows less than a week.
    val days = if (span != DoseSpan.All) span.days.toLong()
    else maxOf(7L, page.doses.lastOrNull()?.let { ChronoUnit.DAYS.between(doseDay(it, page.zone), page.date) + 1 } ?: 7L)
    val first = page.date.minusDays(days - 1)
    // On today a sixth of the plot is still to come: what is left of the doses that were taken.
    val last = if (page.isToday) page.date.plusDays(doseDaysAhead(days)) else page.date
    // The levels of another span or another day never stand under this one.
    var read by remember(page.day?.date, page.id, first) { mutableStateOf<RecoveryRead<JournalLevels>>(RecoveryRead.Loading) }
    val day = page.day
    LaunchedEffect(day, page.id, first, last) {
        if (day != null && page.id != null && page.hasCurve) read = RecoveryRead.of { JournalLevels.read(context, day, first, listOf(page.id), to = last) }
    }
    val curve: GooseLevelCurve? = page.id?.let { read.answer?.get(it)?.curve }
    val start = JournalStore.logicalDayRange(first, page.zone).first
    val end = JournalStore.logicalDayRange(last, page.zone).last + 1
    val hasFailed = page.hasFailed || read is RecoveryRead.NotLoaded
    val isWaiting = if (day == null) !page.hasFailed else page.hasCurve && read is RecoveryRead.Loading
    val now = page.now.takeIf { page.isToday }
    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
        edgeToEdge {
            when {
                isWaiting || hasFailed || day == null -> GooseLevelPlot(
                    curves = emptyList(), start = start, end = end, zone = page.zone, height = 138.dp, modifier = Modifier.testTag("doseDetail.exposure"),
                    emptyReason = GooseMissing.NotLoaded, loading = isWaiting,
                )
                else -> GooseHistoryPlot(
                    points = curve?.points.orEmpty().map { GooseHistoryPoint(it.at, it.level) },
                    measure = curve?.measure ?: GooseLevelMeasure.Dose(page.spec?.defaultDose?.unit ?: DoseUnit.MG),
                    doses = page.doses.map { it.takenAtEpochSec }, mark = day.mark(page.id.orEmpty()), first = first, last = last, today = page.today,
                    zone = page.zone, modifier = Modifier.testTag("doseDetail.exposure"), openDose = page.open?.takenAtEpochSec, now = now,
                )
            }
        }
        GooseChoice(
            options = DoseSpan.entries.map { GooseChoiceOption(it.name, it.label) }, selected = span.name,
            select = { id -> DoseSpan.entries.firstOrNull { it.name == id }?.let(choose) }, layout = GooseChoiceLayout.Range,
        )
    }
}

/** How many days after today a history of [days] days goes on: 5 after 30, so that "Now" has the room it has in the render. */
internal fun doseDaysAhead(days: Long): Long = (days / 6).coerceIn(1, 15)

// ---- The open dose ----

private fun doseSections(
    page: DoseFacts, extra: DoseReads?, isGone: Boolean, working: Boolean, problem: String?, openSheet: (DoseSheet) -> Unit, delete: (DoseEvent) -> Unit,
): List<GooseSection> {
    fun waits(shown: GooseShown) = listOf(GooseSection("Doses") { GooseListRow("Doses", GooseRowKind.Reading(shown)) })
    if (page.day == null) return if (isGone) listOf(none()) else waits(page.waiting)
    val dose = page.open
    if (dose == null) {
        if (page.hasOtherDoses) return emptyList()
        return when (page.reads?.all) {
            null, RecoveryRead.Loading -> if (isGone) listOf(none()) else waits(GooseShown.Loading)
            RecoveryRead.NotLoaded -> waits(GooseShown.Missing(GooseMissing.NotLoaded))
            is RecoveryRead.Done -> listOf(none())
        }
    }
    val amount = JournalDoses.amount(dose)
    val isReadable = dose.unreadable == null
    return listOf(
        GooseSection(
            page.time(dose), detail = GooseFormatter.onThisPhone(dose.takenAtEpochSec, dose.utcOffsetSeconds, page.zone, page.today),
            below = {
                Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S40)) {
                    GooseButton(
                        "Edit dose", GooseButtonKind.Secondary, Modifier.fillMaxWidth().testTag("doseDetail.edit"),
                        // Nothing is changed of a dose that could not be read: the form would write back less than there was.
                        enabled = isReadable && !working && extra?.event != null,
                    ) { openSheet(DoseSheet.Edit) }
                    Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                        GooseButton(
                            GooseFormatter.deleteDoseButton(amount, dose.takenAtEpochSec, page.zone, page.today, dose.utcOffsetSeconds),
                            GooseButtonKind.Destructive, Modifier.fillMaxWidth().testTag("doseDetail.delete"), enabled = isReadable, working = working,
                        ) { delete(dose) }
                        problem?.let { GooseProblemLine(it) }
                    }
                }
            },
        ) {
            GooseListRow(
                "Amount", if (isReadable) GooseRowKind.Fact(readout = amount) else GooseRowKind.Reading(GooseShown.Missing(GooseMissing.NotLoaded)),
            )
            GooseListRow("Route", GooseRowKind.Fact(GooseFormatter.route(dose.recordedRoute)))
            if (dose.recordedRoute?.takesSite == true || dose.injectionSite != null) {
                GooseListRow("Site", GooseRowKind.Fact(GooseFormatter.site(dose.injectionSite) ?: GooseMissing.NotRecorded.text))
            }
            if (dose.recordedRoute?.isInjected == true || dose.lotId != null) Vial(dose, extra) { openSheet(DoseSheet.Vials) }
            dose.overrideHalfLifeHours?.let { GooseListRow("Half-life for this dose", GooseRowKind.Fact(readout = GooseFormatter.halfLife(it))) }
            val note = extra?.event?.note
            when {
                extra == null -> GooseListRow("Note", GooseRowKind.Reading(GooseShown.Loading))
                note == null -> GooseListRow("Note", GooseRowKind.Reading(GooseShown.Missing(GooseMissing.NotLoaded)))
                note.isBlank() -> GooseListRow("Note", GooseRowKind.Fact("None"))
                else -> GooseListRow("Note", GooseRowKind.Fact(), detail = note)
            }
            GooseListRow(
                "How it felt",
                when {
                    extra == null -> GooseRowKind.Value(GooseShown.Loading)
                    extra.felt == null -> GooseRowKind.Value(GooseShown.Missing(GooseMissing.NotLoaded))
                    else -> GooseRowKind.Link(if (extra.felt.isEmpty()) "None" else GooseFormatter.counted(extra.felt.size, "note"))
                },
                Modifier.testTag("doseDetail.felt"), open = { openSheet(DoseSheet.Felt) },
            )
        },
    )
}

private fun none() = GooseSection(
    title = "Doses",
    above = {
        GooseEmptyState("No doses logged", "Its level and its history show once a dose is logged.", Modifier.testTag("doseDetail.empty"))
    },
) {}

/** The vial and what was drawn from it, whole. A vial that was closed or deleted since has its name and no draw. */
@Composable
private fun Vial(dose: DoseEvent, extra: DoseReads?, open: () -> Unit) {
    val draw = extra?.draw
    val name = extra?.lots?.firstOrNull { it.id == dose.lotId }?.label
    when {
        dose.lotId == null -> GooseListRow("Vial", GooseRowKind.Fact("No vial"))
        draw != null -> GooseVialRow(draw = draw, canBeUsed = 1, open = open)
        name != null -> GooseListRow("Vial", GooseRowKind.Link(name), open = open)
        else -> GooseListRow("Vial", GooseRowKind.Reading(if (extra == null) GooseShown.Loading else GooseShown.Missing(GooseMissing.NotLoaded)))
    }
}

// ---- The night after it ----

private fun nightAfter(dose: DoseEvent, page: DoseFacts, extra: DoseReads?, links: DosePageLinks): GooseSection {
    val night = doseDay(dose, page.zone).plusDays(1)
    val title = "The night after"
    val fact = GooseFormatter.shortDate(night, page.today)
    if (night.isAfter(page.today)) return GooseSection(title, fact = fact, above = { GooseText("That night is still to come.", GooseType.Body) }) {}
    val read = extra?.night ?: RecoveryRead.Loading
    fun shown(value: (DoseNight) -> Double?, write: (Double) -> GooseReadout): GooseRowKind = GooseRowKind.Value(
        when (read) {
            RecoveryRead.Loading -> GooseShown.Loading
            RecoveryRead.NotLoaded -> GooseShown.Missing(GooseMissing.NotLoaded)
            is RecoveryRead.Done -> value(read.value)?.let { GooseShown.Value(write(it)).withReason() } ?: GooseShown.Missing(read.value.why)
        },
    )
    return GooseSection(title, fact = fact) {
        GooseListRow("Sleep", shown({ it.sleepMinutes }) { GooseFormatter.duration(it) }, open = links.openSleep?.let { { it(night) } })
        GooseListRow("Recovery", shown({ it.recovery }) { GooseFormatter.percent(it) }, open = links.openRecovery?.let { { it(night) } })
        GooseListRow("HRV", shown({ it.hrvMs }) { GooseFormatter.hrv(it) }, open = links.openHrv?.let { { it(night) } })
    }
}

// ---- Earlier doses ----

private fun earlier(page: DoseFacts, showAll: () -> Unit, open: (DoseEvent) -> Unit): List<GooseSection> {
    if (!page.hasOtherDoses) return emptyList()
    val shown = page.open
    val before = if (shown == null) page.doses else page.doses.filter { JournalDoses.LATEST_FIRST.compare(it, shown) > 0 }
    return listOf(
        GooseSection(if (shown == null) "Doses" else "Earlier doses", count = before.size) {
            for (dose in before.take(3)) DoseHistoryRow(dose, page.zone, page.today) { open(dose) }
            GooseListRow("All doses", GooseRowKind.Link(page.historyCount?.toString()), Modifier.testTag("doseDetail.history"), open = showAll)
        },
    )
}

// ---- Body response ----

/** The nights with it against the nights without. Until the core has enough of both, how far it is. */
private fun bodyResponse(page: DoseFacts): GooseSection {
    val title = "Body response"
    val detail = when (val read = page.reads?.detail) {
        null, RecoveryRead.Loading ->
            return GooseSection(title) { GooseListRow("Nights after a dose", GooseRowKind.Reading(page.waiting)) }
        RecoveryRead.NotLoaded ->
            return GooseSection(title) { GooseListRow("Nights after a dose", GooseRowKind.Reading(GooseShown.Missing(GooseMissing.NotLoaded))) }
        is RecoveryRead.Done -> read.value
    }
    // How many a comparison needs is the core's. Without that nobody can say how far it is.
    val need = detail.nightsNeeded
        ?: return GooseSection(title) { GooseListRow("Nights after a dose", GooseRowKind.Reading(GooseShown.Missing(GooseMissing.NotLoaded))) }
    val enough = detail.analysisDto?.tabs.orEmpty().filter { it.nWith >= need.with && it.nWithout >= need.without }
        .mapNotNull { tab -> DoseImpactMetric.entries.firstOrNull { it.name == tab.metricKey }?.let { it to tab } }
    if (enough.isNotEmpty()) return GooseSection(
        title, note = { GooseText("The average night after a dose, against the average of the other nights.", GooseType.Detail) },
    ) {
        for ((metric, tab) in enough) {
            GooseListRow(
                metric.metricLabel,
                GooseRowKind.Reading(
                    GooseShown.Value(
                        if (metric == DoseImpactMetric.DEEP_SLEEP) GooseFormatter.lengthChange(tab.meanWithout, tab.meanWith)
                        else GooseFormatter.change(tab.meanWithout, tab.meanWith, metric.unit),
                    ).withReason(),
                ),
                Modifier.testTag("doseDetail.tab.${tab.metricKey}"), detail = GooseFormatter.comparedNights(tab.nWith, tab.nWithout),
            )
        }
    }
    // Every outcome waits for its own nights. The one that has the most says how far the page is.
    val most = detail.nightCounts.maxByOrNull { it.with }
    val toGo = NightsToGo(most?.with ?: 0, most?.without ?: 0, need)
    val isShortWithout = toGo.isShortWithout
    val leftOut = most?.let { GooseFormatter.restOrSickAmong(it.leftOut) }
    return GooseSection(
        title, note = leftOut?.let { words -> drawn { GooseText(words, GooseType.Detail) } },
        above = { GooseText(GooseFormatter.nightsCompared(toGo.need, isShortWithout), GooseType.Body) },
    ) {
        GooseListRow(if (isShortWithout) "Nights without a dose" else "Nights after a dose", GooseRowKind.Fact(readout = GooseFormatter.nightsSoFar(toGo.have, toGo.need)))
    }
}

// ---- Related ----

/** ProgramOverview groups by program ID, falling back to the schedule ID only for standalone schedules. */
internal class DosePrograms(
    private val schedules: List<DoseSchedule>,
    private val states: List<CoreBiohack.ScheduleStateWire>,
) {
    data class Target(val id: String, val title: String, val step: String?)

    fun target(dose: DoseEvent, programs: List<ProgramSummaryDto>, compounds: List<PkCompoundSpec>): Target? {
        if (dose.unreadable != null || dose.compoundId.isBlank()) return null
        fun sameCompound(schedule: DoseSchedule): Boolean {
            if (schedule.compoundId == dose.compoundId) return true
            val canonical = resolveCanonicalPkCompoundId(dose.compoundId, compounds) ?: return false
            return canonical.equals(resolveCanonicalPkCompoundId(schedule.compoundId, compounds), ignoreCase = true)
        }
        val scheduleId = dose.scheduleId ?: dose.programId?.let { programId ->
            schedules.singleOrNull { it.programId == programId && sameCompound(it) }?.id
        } ?: return null
        val schedule = schedules.singleOrNull { it.id == scheduleId } ?: return null
        if (!sameCompound(schedule) || (dose.programId != null && dose.programId != schedule.programId)) return null
        val id = schedule.programId ?: schedule.id
        if (id.isBlank() || '\n' in id) return null // Supply trail entries are newline-separated.
        val title = if (schedule.programId != null) {
            if (schedules.any { it.programId == null && it.id == id }) return null
            programs.singleOrNull { it.id == id }?.title ?: return null
        } else {
            if (programs.any { it.id == id } || schedules.any { it.programId == id }) return null
            dose.compoundName
        }
        val step = states.singleOrNull { it.scheduleId == schedule.id }?.takeIf { it.stepCount > 1 }
        return Target(id, title, step?.let { GooseFormatter.stepOf(it.stepNumber, it.stepCount) })
    }
}

private fun related(page: DoseFacts, links: DosePageLinks, openSheet: (DoseSheet) -> Unit): GooseSection {
    val reads = page.reads
    val dose = page.open
    val stack = dose?.stack
    val day = page.day
    val target = if (dose == null || day == null) null else reads?.program?.target(dose, day.programs, day.compounds)
    return GooseSection("Related") {
        GooseListRow(
            "Program", when {
                target != null -> GooseRowKind.Link(target.title)
                day == null || reads == null -> GooseRowKind.Reading(page.waiting)
                dose != null && dose.unreadable == null && dose.programId == null && dose.scheduleId == null -> GooseRowKind.Fact("None")
                else -> GooseRowKind.Reading(GooseShown.Missing(GooseMissing.NotLoaded))
            }, Modifier.testTag("doseDetail.program"), detail = target?.step,
            open = target?.let { program -> links.openProgram?.let { open -> { open(program.id) } } },
        )
        if (stack != null) GooseListRow("Logged together", GooseRowKind.Link(stack.recipe.name), open = links.openStack?.let { { it(stack.id) } })
        if (reads != null && (reads.injectedBy != null || reads.hasVial)) {
            GooseListRow(
                "Vials",
                when (val open = reads.openVials) {
                    RecoveryRead.NotLoaded -> GooseRowKind.Value(GooseShown.Missing(GooseMissing.NotLoaded))
                    else -> GooseRowKind.Link(open.answer?.let { count ->
                        val left = reads.vialInUse?.remainingDoses
                        when {
                            count == 0 -> "None"
                            left != null -> GooseFormatter.dosesLeft(left, reads.vialInUse?.lastDayIso?.let(LocalDate::parse), page.today)
                            else -> GooseFormatter.inUse(count)
                        }
                    })
                },
                Modifier.testTag("doseDetail.vials"), open = { openSheet(DoseSheet.Vials) },
            )
        }
        if (reads?.injectedBy != null) {
            GooseListRow(
                "Sites", GooseRowKind.Link(GooseFormatter.siteNext(reads.sites?.recommendedSite?.name)), Modifier.testTag("doseDetail.sites"),
                open = { openSheet(DoseSheet.Sites) },
            )
        }
    }
}

// ---- What the page reads ----

/** What the journal knows of a compound besides the day. Each has its own answer. */
@Immutable
internal class DosePageReads(
    /** Every dose of the compound, however old, the latest first. */
    val all: RecoveryRead<List<DoseEvent>>,
    /** Every injection of every compound: a site rests from the needle and not from what was in it. */
    val injections: List<DoseEvent>,
    val detail: RecoveryRead<CoreBiohack.DoseDetailResponse>,
    /** The vials of the compound that a dose can still come out of. */
    val openVials: RecoveryRead<Int>,
    /** The one vial in use, for how much is left in it. Null with none, and with several. */
    val vialInUse: InventoryLotDto?,
    val hasVial: Boolean,
    /** The route it is injected by, or null for one that is not: as last logged, as it is planned, else as the library has it. */
    val injectedBy: Route?,
    /** With the core's suggestion, which is never a record. */
    val sites: SiteRotationStatusDto?,
    val program: DosePrograms?,
) {
    companion object {
        /** How many nights a comparison looks back over, as the core's other callers ask it. */
        const val NIGHTS = 90

        /** What the core says of the nights after a dose of [compoundId]. */
        suspend fun detail(
            context: Context, compoundId: String, nowEpochSec: Long, zone: ZoneId, mealEpochsSec: List<Long>,
        ): RecoveryRead<CoreBiohack.DoseDetailResponse> = RecoveryRead.of {
            val app = context.applicationContext ?: context
            CoreBiohack.doseDetail(
                CoreBiohack.DoseDetailArgs(
                    dbPath = CoreBiohack.defaultDbPath(app), zone = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowEpochSec)),
                    compoundId = compoundId, nowEpochSec = nowEpochSec, nightsBack = NIGHTS, curveWindowHours = 24.0,
                    mealEpochsSec = mealEpochsSec, body = CoreBodyContext.forPk(app),
                ),
            )
        }

        suspend fun read(context: Context, day: JournalDay, id: String): DosePageReads {
            val app = context.applicationContext ?: context
            val dbPath = CoreBiohack.defaultDbPath(app)
            val zone = CoreGooseWire.ZoneRecord.of(day.zone, Instant.ofEpochSecond(day.readAt))
            val every = RecoveryRead.of { JournalStore.biohackStoreOrShut(app).listAllDoses() }
            val own = every.answer.orEmpty().filter { TodayLevels.canonical(it.compoundId) == id }.sortedWith(JournalDoses.LATEST_FIRST)
            val lots = RecoveryRead.of { CoreBiohack.vialLots(CoreBiohack.VialLotsArgs(dbPath = dbPath, compoundId = id, nowEpochSec = day.readAt, zone = zone)) }
            // The day only carries active schedules. A recorded dose can belong to a paused program.
            val program = if (own.none { it.scheduleId != null || it.programId != null }) null else {
                val schedules = RecoveryRead.of { JournalStore.biohackStoreOrShut(app).listSchedules() }.answer
                schedules?.let {
                    val states = RecoveryRead.of { DueReads.source(app, day.zone).at(day.readAt).scheduleStates }.answer
                    DosePrograms(it, states.orEmpty())
                }
            }
            val plannedRoute = day.schedules.firstOrNull { TodayLevels.canonical(it.compoundId) == id }?.route
            val route = (own.mapNotNull { it.recordedRoute } + listOfNotNull(plannedRoute, day.spec(id)?.defaultRoute)).firstOrNull { it.takesSite }
            return DosePageReads(
                all = if (every is RecoveryRead.Done) RecoveryRead.Done(own) else RecoveryRead.NotLoaded,
                injections = every.answer.orEmpty().filter { it.recordedRoute?.takesSite == true },
                detail = detail(app, day.spec(id)?.id ?: id, day.readAt, day.zone, day.base.mealEpochsSec),
                openVials = when (lots) {
                    is RecoveryRead.Done -> RecoveryRead.Done(lots.value.openLotIds.size)
                    else -> RecoveryRead.NotLoaded
                },
                vialInUse = lots.answer?.let { found -> found.openLotIds.singleOrNull()?.let { one -> found.lots.firstOrNull { it.id == one } } },
                hasVial = lots.answer?.lots?.isNotEmpty() == true, injectedBy = route,
                sites = route?.let { RecoveryRead.of { DoseSites.status(app, it, day.readAt, day.zone) }.answer },
                program = program,
            )
        }
    }
}

/** The three figures of a night, and why one of them is missing. */
@Immutable
internal class DoseNight(val sleepMinutes: Double?, val recovery: Double?, val hrvMs: Double?, val why: GooseMissing)

/** What the journal and the strap's store know of the one dose that is open. */
@Immutable
internal class DoseReads(
    /** The dose with everything that is stored of it. Null when it could not be read. */
    val event: DoseEvent?,
    /** Null when they could not be read. */
    val felt: List<DoseSessionNote>?,
    /** Every vial, as the core counts it. */
    val lots: List<InventoryLotDto>,
    /** What the core says this dose is from its vial. Null for a vial that cannot give it any more. */
    val draw: GooseDraw?,
    /** The same in the unit of the vial. */
    val drawAmount: Double?,
    val night: RecoveryRead<DoseNight>,
) {
    companion object {
        suspend fun read(context: Context, day: JournalDay, dose: DoseEvent): DoseReads {
            val app = context.applicationContext ?: context
            val stored = RecoveryRead.of {
                val store = JournalStore.biohackStoreOrShut(app)
                checkNotNull(store.getDoseById(dose.id)) { "The dose is gone" } to store.getDoseNotes(dose.id)
            }.answer
            val usable = RecoveryRead.of { DoseDrawing.usable(app, dose.compoundId, dose, day.zone) }.answer.orEmpty()
            val own = usable.firstOrNull { it.lot.lotId == dose.lotId }
            return DoseReads(
                event = stored?.first, felt = stored?.second, lots = RecoveryRead.of { TodayDueLayout.lots(app, day.zone) }.answer.orEmpty(),
                draw = own?.let { TodayDueLayout.draw(it, usable) }, drawAmount = own?.lot?.drawAmount,
                night = RecoveryRead.of { night(app, doseDay(dose, day.zone).plusDays(1)) },
            )
        }

        private suspend fun night(context: Context, date: LocalDate): DoseNight = withContext(Dispatchers.IO) {
            GooseStoreGateway.openCoreReadBlocking(context)
            val row = when (val dayRead = CoreRead.dayResult(date.toString())) {
                is ReadResult.Ready -> dayRead.value
                ReadResult.Missing -> null
                is ReadResult.Failed -> throw IllegalStateException("$date was not read: ${dayRead.wireCode ?: dayRead.error}")
            }
            val isOpen = row?.sleepSettled != true
            val finished = row?.takeIf { it.sleepSettled }
            DoseNight(
                sleepMinutes = finished?.sleepMinutes, recovery = finished?.charge, hrvMs = finished?.hrv,
                why = when {
                    isOpen -> GooseMissing.Settling
                    row?.scoresBeingWorkedOut == true -> GooseMissing.BeingWorkedOut
                    else -> GooseMissing.NoSleep
                },
            )
        }
    }
}

/** What a notice about a dose says of its vial. */
internal object DoseNotices {
    class Left(val name: String, val left: Double, val unit: DoseUnit)

    /** The vial as it is after the write, or nothing for a dose that names none. */
    suspend fun vial(context: Context, lotId: String?, zone: ZoneId): Left? {
        if (lotId == null) return null
        val lot = RecoveryRead.of { TodayDueLayout.lots(context, zone) }.answer?.firstOrNull { it.id == lotId } ?: return null
        return DoseUnit.fromCode(lot.unitLabel)?.let { Left(lot.label, lot.remainingAmount, it) }
    }
}

/** The places of an injection, as the core has them. */
internal object DoseSites {
    /** A site that was used in these days is not the one to use first. */
    const val RECENT_DAYS = 7

    private val places = InjectionSiteCode.entries.filter { it != InjectionSiteCode.SUBLINGUAL && it != InjectionSiteCode.ORAL }

    /** Every compound's injections count. */
    suspend fun status(context: Context, route: Route, at: Long, zone: ZoneId): SiteRotationStatusDto = CoreBiohack.siteRotation(
        dbPath = CoreBiohack.defaultDbPath(context.applicationContext ?: context), zone = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(at)),
        compoundId = null, route = route, allowedSites = places, nowEpochSec = at,
    )

    class Site(val code: String, val name: String, val detail: String)

    /** All twelve, every time: the one the core suggests on top, then the ones that rested longest, then those of the last 7 days. */
    fun all(status: SiteRotationStatusDto?, on: LocalDate, today: LocalDate): List<Site> {
        val next = status?.recommendedSite
        fun since(site: InjectionSiteCode): Int? = status?.daysSinceBySite?.get(site.name)
        return places.sortedWith(compareBy<InjectionSiteCode> { it != next }.thenByDescending { since(it) ?: Int.MAX_VALUE }).map { site ->
            val days = since(site)
            val used = days?.takeIf { it <= 90 }?.let { GooseFormatter.siteUsed(on.minusDays(it.toLong()), today) }
            val isRecent = days != null && days < RECENT_DAYS
            Site(
                site.name, GooseFormatter.site(site.name) ?: GooseMissing.NotRecorded.text,
                if (site == next && !isRecent) "Suggested" else used ?: "Not used in 90 days",
            )
        }
    }
}
