package com.noop.ui.biohack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import com.noop.biohack.format.GooseDoseMark
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.dayCounts
import com.noop.biohack.format.dueRow
import com.noop.biohack.format.lateDose
import com.noop.biohack.format.missedDose
import com.noop.biohack.format.monthSoFar
import com.noop.biohack.format.programsNotRead
import com.noop.biohack.format.stepDoses
import com.noop.biohack.format.takenSlot
import com.noop.biohack.pk.DoseUnit
import com.noop.readmodel.CalendarResult
import com.noop.readmodel.CalendarSlot
import com.noop.domain.logicalDayNow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseAnalysisPage
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseHeaderDay
import com.noop.ui.designsystem.components.GooseHeaderTrailing
import com.noop.ui.designsystem.components.GooseIcon
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseMonth
import com.noop.ui.designsystem.components.GooseMonthDay
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseRows
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSheet
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.presenter.CalendarDay
import com.noop.ui.presenter.CalendarProgram
import com.noop.ui.presenter.CalendarRead
import com.noop.ui.presenter.SupplyReads
import com.noop.ui.presenter.TakenShare
import com.noop.ui.recovery.RecoveryRead
import com.noop.ui.recovery.valueOrNull
import com.noop.ui.today.TodayLevels
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/** Where the calendar leads. */
internal class CalendarLinks(
    val back: () -> Unit,
    /** The day everywhere: Journal opens on it. */
    val openDay: (LocalDate) -> Unit,
    val openDose: (doseId: String, day: LocalDate) -> Unit,
    val openCompound: (compoundId: String) -> Unit,
    val logMissed: (com.noop.ui.presenter.MissedDose) -> Unit,
)

/** The table of `dose-entry.md`, "Which mark a day gets", from the core's state of the day. */
internal fun marks(day: CalendarDay): List<GooseDoseMark> {
    val taken = if (day.lateCount > 0) GooseDoseMark.TakenLate else GooseDoseMark.Taken
    return when (day.stateCode) {
        "COMPLETE" -> if (day.skippedCount > 0) listOf(taken, GooseDoseMark.Skipped) else listOf(taken)
        "PARTIAL" -> listOf(GooseDoseMark.PartTaken)
        "MISSED" -> listOf(GooseDoseMark.Missed)
        "SKIPPED" -> listOf(GooseDoseMark.Skipped)
        "FUTURE_PLANNED" -> when {
            day.takenCount > 0 -> listOf(taken, GooseDoseMark.Planned)
            day.skippedCount > 0 -> listOf(GooseDoseMark.Skipped, GooseDoseMark.Planned)
            else -> listOf(GooseDoseMark.Planned)
        }
        else -> emptyList()
    }
}

/**
 * The dose calendar: page type 7, about one month. The grid says which day went wrong, the chosen day lists its doses, and the shares stand
 * last. What a day and a dose are called is the core's answer. The twin of `DosesCalendarScreen.swift`.
 */
@Composable
internal fun CalendarPage(links: CalendarLinks, initialProgramId: String? = null, initialIsProgram: Boolean = false) {
    val context = LocalContext.current
    val zone = rememberDeviceZone()
    val today = logicalDayNow(zone)
    val revisions = SupplyReads.revisions()
    // Nothing until the user turns the month or taps a day: then it is today's.
    var turned by rememberSaveable { mutableStateOf<Long?>(null) }
    var picked by rememberSaveable { mutableStateOf<Long?>(null) }
    // A schedule and a named program can share an ID. Save the kind as well, and read the current title.
    var programId by rememberSaveable { mutableStateOf(initialProgramId) }
    var isProgram by rememberSaveable { mutableStateOf(initialIsProgram) }
    var choosesProgram by rememberSaveable { mutableStateOf(false) }
    var tries by remember { mutableIntStateOf(0) }

    val month = YearMonth.from(turned?.let(LocalDate::ofEpochDay) ?: today)
    val only = programId?.let { CalendarProgram(it, "", isProgram) }
    val readState = remember(month, only, zone, revisions) { mutableStateOf<RecoveryRead<CalendarRead>>(RecoveryRead.Loading) }
    LaunchedEffect(readState, tries) {
        readState.value = RecoveryRead.of { SupplyReads.calendar(context, zone, month, only) }
    }

    val currentRead: RecoveryRead<CalendarRead> = readState.value
    val result = currentRead.valueOrNull()
    val programs = result?.state?.details?.programs.orEmpty()
    val program = programs.singleOrNull { it.id == programId && it.isProgram == isProgram }
    val unavailable = only != null && result != null && program == null
    // The day that was tapped, else today, else the last day of a month that is over.
    val day = picked?.let(LocalDate::ofEpochDay)?.takeIf { YearMonth.from(it) == month } ?: today.takeIf { YearMonth.from(it) == month } ?: month.atEndOfMonth()

    CalendarPageContent(
        found = result.takeUnless { unavailable },
        hasFailed = currentRead is RecoveryRead.NotLoaded,
        unavailable = unavailable,
        retry = {
            readState.value = RecoveryRead.Loading
            tries++
        },
        month = month,
        day = day,
        today = today,
        zone = zone,
        program = program,
        filtered = only != null,
        programs = programs,
        choosesProgram = choosesProgram,
        onTurnMonth = { turned = it.toEpochDay() },
        onPickDay = { picked = it.toEpochDay() },
        onSetChoosesProgram = { choosesProgram = it },
        onChooseProgram = {
            programId = it?.id
            isProgram = it?.isProgram == true
            choosesProgram = false
        },
        links = links,
    )
}

@Composable
private fun CalendarPageContent(
    found: CalendarRead?,
    hasFailed: Boolean,
    unavailable: Boolean,
    retry: () -> Unit,
    month: YearMonth,
    day: LocalDate,
    today: LocalDate,
    zone: ZoneId,
    program: CalendarProgram?,
    filtered: Boolean,
    programs: List<CalendarProgram>,
    choosesProgram: Boolean,
    onTurnMonth: (LocalDate) -> Unit,
    onPickDay: (LocalDate) -> Unit,
    onSetChoosesProgram: (Boolean) -> Unit,
    onChooseProgram: (CalendarProgram?) -> Unit,
    links: CalendarLinks,
) {
    val filterTitle = when {
        !filtered -> "All programs"
        program != null -> program.title
        unavailable || hasFailed -> "Unavailable"
        else -> "Loading"
    }
    GooseAnalysisPage(
        header = GooseHeader(
            title = "Calendar", back = GooseAction("Back", run = links.back),
            trailing = GooseHeaderTrailing.Action(
                GooseAction(filterTitle, spoken = "Program, $filterTitle", enabled = programs.isNotEmpty() || unavailable) { onSetChoosesProgram(true) }, GooseIcon.Down,
            ),
            day = GooseHeaderDay.month(month.atDay(1), today, onTurnMonth),
        ),
        plots = {
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                GooseMonth(
                    month = month.atDay(1), today = today, choose = onPickDay, turn = onTurnMonth,
                    modifier = Modifier.testTag("dosesCalendar.month"), marks = monthMarks(month, found, today), chosen = day,
                )
                if (found != null) {
                    val legend = GooseFormatter.programsNotRead(found.state.details.unreadable.size)
                        ?: "A day with no mark had nothing due"
                    GooseText(legend, GooseType.Detail)
                }
            }
        },
        modifier = Modifier.testTag("screen.dosesCalendar"),
        card = if (!hasFailed && !unavailable) null else {
            {
                GooseCard(
                    title = if (unavailable) "This program is unavailable" else "The calendar did not load",
                    lines = listOf(if (unavailable) "Choose another program or All programs." else "Goose could not read the doses for this month."),
                    buttons = listOf(GooseSheetButton(GooseAction("Try again", run = retry), GooseButtonKind.Main)),
                )
            }
        },
        findings = listOf(chosenDay(day, today, zone, found, hasFailed || unavailable, links), shares(month, today, found, hasFailed || unavailable)),
    )

    if (choosesProgram) GooseSheet(title = "Program", dismiss = { onSetChoosesProgram(false) }, footer = {}, modifier = Modifier.testTag("sheet.calendarProgram")) {
        GooseRows(inSheet = true) {
            GooseListRow(title = "All programs", kind = GooseRowKind.Pick(!filtered), inSheet = true, open = { onChooseProgram(null) })
            for (one in programs) GooseListRow(
                title = one.title, kind = GooseRowKind.Pick(program == one), inSheet = true, open = { onChooseProgram(one) },
            )
        }
    }
}

/** Every day of the month has an entry, also one with no mark: a grid with none at all would be a date picker. */
private fun monthMarks(month: YearMonth, found: CalendarRead?, today: LocalDate): Map<LocalDate, GooseMonthDay> {
    val known = found?.state?.days.orEmpty().associateBy { it.dayIso }
    return (1..month.lengthOfMonth()).map(month::atDay).associateWith { day ->
        val one = known[day.toString()] ?: return@associateWith GooseMonthDay(emptyList())
        GooseMonthDay(
            marks(one),
            GooseFormatter.dayCounts(
                day, today, taken = one.takenCount, late = one.lateCount, skipped = one.skippedCount, missed = one.missed, planned = one.openCount,
            ),
        )
    }
}

private fun waiting(hasFailed: Boolean) = GooseRowKind.Reading(if (hasFailed) GooseShown.Missing(GooseMissing.NotLoaded) else GooseShown.Loading)

private fun chosenDay(
    day: LocalDate, today: LocalDate, zone: ZoneId, found: CalendarRead?, hasFailed: Boolean, links: CalendarLinks,
): GooseSection {
    val title = GooseFormatter.shortDate(day, today)
    if (found == null) return GooseSection(title) { GooseListRow(title = "Doses", kind = waiting(hasFailed)) }
    val slots = found.state.details.slots.filter { it.day == day }
        .sortedWith(compareByDescending<CalendarSlot> { it.dueAtSec }.thenByDescending { it.slotKey })
    val extra = found.state.extraDoses(day)
    val doses = found.state.details.doses.associateBy { it.id }
    fun name(id: String) = found.spec(id)?.name ?: VialLine.UNKNOWN_COMPOUND
    fun mark(id: String) = TodayLevels.mark(id, found.spec(id))
    fun planned(slot: CalendarSlot) = GooseFormatter.amount(slot.amount.takeIf { it.isFinite() && it > 0 }, DoseUnit.valueOf(slot.unit.name))
    return GooseSection(
        title, action = if (day.isAfter(today)) null else GooseAction("Open day", spoken = "Open $title") { links.openDay(day) }, opensPage = true,
        above = if (slots.isNotEmpty() || extra.isNotEmpty() || found.state.details.unreadable.isNotEmpty()) null
            else { { GooseText("Nothing was due.", GooseType.Body) } },
    ) {
        for (slot in slots) {
            val dose = slot.doseId?.let(doses::get)
            val amount = dose?.let { found.amounts.getValue(it.id) } ?: planned(slot)
            val word = when (slot.result) {
                CalendarResult.taken -> GooseDoseMark.Taken
                CalendarResult.takenLate -> GooseDoseMark.TakenLate
                CalendarResult.skipped -> GooseDoseMark.Skipped
                CalendarResult.missed -> GooseDoseMark.Missed
                CalendarResult.due, CalendarResult.comingUp -> GooseDoseMark.Planned
            }
            val detail = when {
                dose == null -> GooseFormatter.dueRow(slot.dueAtSec, amount, zone)
                slot.result == CalendarResult.takenLate -> GooseFormatter.lateDose(dose.takenAtEpochSec, slot.dueAtSec, amount, zone, dose.utcOffsetSeconds)
                else -> GooseFormatter.takenSlot(dose.takenAtEpochSec, amount, dose.injectionSite, zone, dose.utcOffsetSeconds)
            }
            GooseListRow(
                title = name(slot.compoundId), kind = GooseRowKind.Link(word.text), modifier = Modifier.testTag("dosesCalendar.slot.${slot.slotKey}"),
                detail = detail, detailAmount = amount, mark = mark(slot.compoundId),
                open = { slot.doseId?.let { links.openDose(it, dose?.day ?: day) } ?: links.openCompound(slot.compoundId) },
            )
        }
        for (dose in extra) {
            val amount = found.amounts.getValue(dose.id)
            GooseListRow(
                title = name(dose.compoundId), kind = GooseRowKind.Link("Not planned"), modifier = Modifier.testTag("dosesCalendar.dose.${dose.id}"),
                detail = GooseFormatter.takenSlot(dose.takenAtEpochSec, amount, dose.injectionSite, zone, dose.utcOffsetSeconds), detailAmount = amount,
                mark = mark(dose.compoundId), open = { links.openDose(dose.id, day) },
            )
        }
        for (slot in slots) if (slot.result == CalendarResult.missed) {
            val missed = found.missed[slot.slotKey]
            GooseListRow(
                title = "Log the missed dose", kind = GooseRowKind.Link(), modifier = Modifier.testTag("dosesCalendar.logMissed.${slot.slotKey}"),
                detail = GooseFormatter.missedDose(planned(slot), name(slot.compoundId), day, today),
                enabled = missed != null, open = { missed?.let(links.logMissed) },
            )
        }
    }
}

private fun shares(month: YearMonth, today: LocalDate, found: CalendarRead?, hasFailed: Boolean) = GooseSection("Doses taken") {
    Share(GooseFormatter.monthSoFar(month.atDay(1), today), found, found?.state?.month, hasFailed)
    Share("Last 28 days", found, found?.state?.last28, hasFailed)
    Share("Last 7 days", found, found?.state?.last7, hasFailed)
}

/** With fewer than four due there is no share, and both counts stand in its place. */
@Composable
private fun Share(title: String, found: CalendarRead?, share: TakenShare?, hasFailed: Boolean) {
    val counts = share?.takeIf { it.due > 0 }?.let { GooseFormatter.stepDoses(it.taken, it.due) }
    val percent = share?.percent
    GooseListRow(
        title = title, detail = if (percent == null) null else counts,
        kind = when {
            percent != null -> GooseRowKind.Reading(GooseShown.Value(GooseFormatter.percent(percent)))
            counts != null -> GooseRowKind.Fact(counts)
            found == null -> waiting(hasFailed)
            found.state.details.unreadable.isNotEmpty() -> waiting(true)
            else -> GooseRowKind.Reading(GooseShown.Missing(GooseMissing.NothingDue))
        },
    )
}
