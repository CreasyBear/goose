package com.noop.ui.biohack

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseHowOften
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseProgramLimit
import com.noop.biohack.format.GooseProgramTiming
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseStepState
import com.noop.biohack.format.count
import com.noop.biohack.format.inUse
import com.noop.biohack.format.lastDay
import com.noop.biohack.format.programNotEditable
import com.noop.biohack.format.stepDosesValue
import com.noop.biohack.format.stepLine
import com.noop.biohack.format.stepState
import com.noop.biohack.format.takenIn
import com.noop.biohack.format.takenInValue
import com.noop.biohack.pk.DoseUnit
import com.noop.core.CoreBiohack
import com.noop.domain.logicalDayNow
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseEmptyState
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseHeaderTrailing
import com.noop.ui.designsystem.components.GooseIcon
import com.noop.ui.designsystem.components.GooseLibraryGroup
import com.noop.ui.designsystem.components.GooseLibraryPage
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseTone
import com.noop.ui.presenter.ProgramsRead
import com.noop.ui.presenter.SupplyReads
import com.noop.ui.recovery.RecoveryRead
import com.noop.ui.recovery.valueOrNull
import com.noop.ui.today.TodayLevels
import java.time.LocalDate
import java.time.ZoneId

/** What both pages say of one program, from the core's answer. The twin of `ProgramWords` in `ProgramsPage.swift`. */
internal class ProgramWords(val program: CoreBiohack.ProgramOverviewDto, val zone: ZoneId, val today: LocalDate) {
    /** It moves through amounts. A trial has parts, and several compounds have a row each. */
    val isTitration: Boolean = program.steps.size > 1 && program.trialParts.isEmpty() && program.doses.size == 1
    val stepNow: CoreBiohack.ProgramStepDto? = if (isTitration) program.steps.firstOrNull { it.isNow } else null
    val compoundIds: List<String> = program.doses.map { it.compoundId }.distinct()

    /** `250 µg`, or `2 compounds`. */
    private val what: String = if (program.doses.size == 1) amount(program.doses[0]).text else GooseFormatter.compounds(compoundIds.size)

    /** [onDay]: with the day of the cycle that today is. A program that does not run has none. */
    fun often(onDay: Boolean): GooseHowOften {
        val often = program.howOften
        val on = often.cycleOnDays
        val off = often.cycleOffDays
        val days = often.weekdays
        return when {
            on != null && off != null && off > 0 -> GooseHowOften.Cycle(on, off, often.cycleDay.takeIf { onDay })
            !days.isNullOrEmpty() -> GooseHowOften.Weekdays(days.toSet())
            else -> GooseHowOften.Interval(often.intervalHours)
        }
    }

    val next: Long? = program.nextAtEpochSec.takeIf { program.stands == CoreBiohack.ProgramStands.Running }

    /** The line under its name: the dose first, then when it is taken. */
    val detail: String = run {
        val isRunning = program.stands == CoreBiohack.ProgramStands.Running
        val first = program.firstDoseAtEpochSec
        when {
            stepNow != null -> GooseFormatter.stepLine(stepNow.number, program.steps.size, amount(stepNow))
            program.stands == CoreBiohack.ProgramStands.StartsLater ->
                if (first == null) what else GooseFormatter.programRow(what, GooseProgramTiming.Starts(first), zone, today)
            else -> GooseFormatter.programRow(what, GooseProgramTiming.Running(often(onDay = isRunning), program.timesMinutes, next), zone, today)
        }
    }

    /** The line under that one. */
    val note: String? = when (program.stands) {
        CoreBiohack.ProgramStands.Running -> if (isTitration) GooseFormatter.programWhen(often(onDay = true), program.timesMinutes, next, zone, today) else null
        CoreBiohack.ProgramStands.StartsLater ->
            program.firstDoseAtEpochSec?.takeIf { isTitration }?.let { GooseMissing.Starts(GooseFormatter.dateTime(it, zone, today)).text }
        // Nothing in the journal stores that day.
        CoreBiohack.ProgramStands.Paused -> "The day it was paused was not kept"
        CoreBiohack.ProgramStands.Ended -> program.lastDayIso?.let { GooseFormatter.lastDay(LocalDate.parse(it), today) }
    }

    /** `92% in 28 days`. Nothing for one that does not run. */
    fun share(percent: Double?): GooseShown? = when {
        program.stands != CoreBiohack.ProgramStands.Running -> null
        program.taken28.due == 0 -> GooseShown.Missing(GooseMissing.NothingDue)
        else -> GooseShown.Value(GooseFormatter.takenInValue(28, program.taken28.taken, program.taken28.due, percent))
    }

    /** What moves the step on, or why it has not moved. A dose taken on another day moves nothing here: the step waits for as many doses as before. */
    val state: String? = stepNow?.let { step ->
        val current = amount(step)
        val after = program.steps.firstOrNull { it.number == step.number + 1 } ?: return@let GooseFormatter.stepState(GooseStepState.Last(current), today)
        val left = maxOf(0, step.doses - step.logged)
        if (left == 0) return@let null
        val following = amount(after)
        val day = program.stepStateDayIso?.let(LocalDate::parse)
        GooseFormatter.stepState(
            when {
                program.stepState == CoreBiohack.ProgramStepState.Missed && day != null -> GooseStepState.Missed(current, day, left, following)
                program.stepState == CoreBiohack.ProgramStepState.Skipped -> GooseStepState.Skipped(current, left, following)
                else -> GooseStepState.OnTime(following, left, day.takeIf { program.stepState == CoreBiohack.ProgramStepState.OnTime })
            },
            today,
        )
    }

    /** The step waits for something that did not happen. */
    val stateTone: GooseTone =
        if (program.stepState == CoreBiohack.ProgramStepState.Missed && state != null && stepNow?.number != program.steps.size) GooseTone.Middle else GooseTone.None

    /** Why the form cannot hold it, or nothing. */
    val notEditable: String? = run {
        val limit = program.formLimit
        val hours = program.howOften.intervalHours
        when {
            program.doses.size > 1 && (program.steps.size > 1 || program.trialParts.isNotEmpty() || limit == CoreBiohack.ProgramFormLimit.Interval) ->
                "Goose follows this program, but its form cannot edit it: its doses have different steps. To change it, add a new program and end this one"
            limit == CoreBiohack.ProgramFormLimit.StepTimes -> GooseFormatter.programNotEditable(GooseProgramLimit.StepTimes)
            limit == CoreBiohack.ProgramFormLimit.StepIntervals -> GooseFormatter.programNotEditable(GooseProgramLimit.StepIntervals)
            limit == CoreBiohack.ProgramFormLimit.StepsInCycle || (program.howOften.cycleOffDays ?: 0) > 0 && program.steps.size > 1 ->
                GooseFormatter.programNotEditable(GooseProgramLimit.StepsInCycle)
            // The core says this of every trial, and the form has the three parts.
            limit == CoreBiohack.ProgramFormLimit.TrialParts && program.trialParts.size != 3 -> GooseFormatter.programNotEditable(GooseProgramLimit.TrialParts)
            hours !in FORM_HOURS -> GooseFormatter.programNotEditable(GooseProgramLimit.Interval(hours))
            else -> null
        }
    }

    companion object {
        /** Every day, every 2 days, every 3 days, every week. */
        val FORM_HOURS: List<Double> = listOf(24.0, 48.0, 72.0, 168.0)

        fun amount(dose: CoreBiohack.ProgramOverviewDose): GooseReadout = GooseFormatter.amount(dose.amount, DoseUnit.valueOf(dose.unit.name))
        fun amount(step: CoreBiohack.ProgramStepDto): GooseReadout = GooseFormatter.amount(step.amount, DoseUnit.valueOf(step.unit.name))
    }
}

/** Where the pages of programs lead. */
internal class ProgramLinks(
    val back: () -> Unit, val add: () -> Unit, val edit: (scheduleId: String, compoundId: String) -> Unit, val openProgram: (programId: String) -> Unit,
    val openCompound: (compoundId: String) -> Unit, val openCalendar: (CoreBiohack.ProgramOverviewDto?) -> Unit,
    val openVials: () -> Unit, val openRecipes: () -> Unit,
)

private data class ProgramItem(val id: String, val program: CoreBiohack.ProgramOverviewDto?)

private val GROUPS = listOf(
    CoreBiohack.ProgramStands.Running to "Running", CoreBiohack.ProgramStands.StartsLater to "Starting later", CoreBiohack.ProgramStands.Paused to "Paused",
    CoreBiohack.ProgramStands.Ended to "Ended",
)

/**
 * The programs: page type 5. Four groups by how they stand, each row with its dose, when it is taken and what became of the last 28 days. A
 * titration has its step with the doses that move it. The twin of `ProgramsPage.swift`.
 */
@Composable
internal fun ProgramsPage(links: ProgramLinks) {
    val context = LocalContext.current
    val zone = rememberDeviceZone()
    val today = logicalDayNow(zone)
    val revisions = SupplyReads.revisions()
    var tries by remember { mutableIntStateOf(0) }
    val readState = remember { mutableStateOf<RecoveryRead<ProgramsRead>>(RecoveryRead.Loading) }
    LaunchedEffect(zone, revisions, tries) { readState.value = RecoveryRead.of { SupplyReads.programs(context, zone) } }

    val currentRead: RecoveryRead<ProgramsRead> = readState.value
    ProgramsPageContent(
        answer = currentRead.valueOrNull(),
        hasFailed = currentRead is RecoveryRead.NotLoaded,
        retry = {
            readState.value = RecoveryRead.Loading
            tries++
        },
        zone = zone,
        today = today,
        links = links,
    )
}

@Composable
private fun ProgramsPageContent(
    answer: ProgramsRead?,
    hasFailed: Boolean,
    retry: () -> Unit,
    zone: ZoneId,
    today: LocalDate,
    links: ProgramLinks,
) {
    val relatedAnswer: ProgramsRead? = answer
    val context = LocalContext.current
    val add = GooseAction("Add program", enabled = answer?.canChange(context) == true) {
        if (answer?.canChange(context) == true) links.add()
    }
    GooseLibraryPage(
        header = GooseHeader(
            title = "Programs", back = GooseAction("Back", run = links.back),
            trailing = GooseHeaderTrailing.Action(add, GooseIcon.Plus),
        ),
        groups = if (answer == null) listOf(GooseLibraryGroup("Running", items = listOf(ProgramItem("waiting", null)))) else GROUPS.mapNotNull { (stands, title) ->
            val items = answer.programs.filter { it.stands == stands }.map { ProgramItem(it.id, it) }
            if (items.isEmpty()) null else GooseLibraryGroup(title, count = items.size, items = items)
        },
        key = { it.id }, modifier = Modifier.testTag("screen.programs"),
        card = if (!hasFailed) null else {
            {
                GooseCard(
                    title = "Your programs did not load", lines = listOf("Goose could not read them from the phone. No program or dose was changed."),
                    buttons = listOf(GooseSheetButton(GooseAction("Try again", run = retry), GooseButtonKind.Main)),
                )
            }
        },
        empty = if (answer == null) null else {
            {
                GooseEmptyState(
                    "No programs yet", "A program plans doses ahead. Goose then says when each is due and how many were taken.", Modifier.testTag("programs.empty"),
                    button = add,
                )
            }
        },
        related = listOf(
            GooseSection("Related") {
                GooseListRow(
                    title = "Calendar",
                    kind = GooseRowKind.Link(relatedAnswer?.let { it.last28?.takeIf { all -> all.due > 0 }?.let { all -> GooseFormatter.takenIn(28, all.taken, all.due, all.percent) } ?: "None" }),
                    modifier = Modifier.testTag("programs.calendar"), open = { links.openCalendar(null) },
                )
                GooseListRow(
                    title = "Vials", kind = GooseRowKind.Link(relatedAnswer?.let { if (it.supply.open.isEmpty()) "None" else GooseFormatter.inUse(it.supply.open.size) }),
                    modifier = Modifier.testTag("programs.vials"), open = links.openVials,
                )
                GooseListRow(
                    title = "Recipes", kind = GooseRowKind.Link(relatedAnswer?.let { if (it.supply.recipes == 0) "None" else GooseFormatter.count(it.supply.recipes) }),
                    modifier = Modifier.testTag("programs.recipes"), open = links.openRecipes,
                )
            },
        ),
    ) { item ->
        val program = item.program
        if (program == null || answer == null) {
            GooseListRow(title = "Programs", kind = GooseRowKind.Reading(if (hasFailed) GooseShown.Missing(GooseMissing.NotLoaded) else GooseShown.Loading))
        } else {
            ProgramRow(ProgramWords(program, zone, today), answer) { links.openProgram(program.id) }
        }
    }
}

@Composable
private fun ProgramRow(words: ProgramWords, read: ProgramsRead, open: () -> Unit) {
    val program = words.program
    val mark = words.compoundIds.singleOrNull()?.let { TodayLevels.mark(it, read.supply.spec(it)) }
    val step = words.stepNow
    val tag = Modifier.testTag("programs.program.${program.id}")
    if (program.stands == CoreBiohack.ProgramStands.Running && step != null && step.number < program.steps.size) {
        SupplyBarRow(
            title = program.title, detail = words.detail, note = words.note, mark = mark,
            kind = GooseRowKind.Value(GooseShown.Value(GooseFormatter.stepDosesValue(step.logged, step.doses))), part = step.logged.toDouble(), whole = step.doses.toDouble(),
            wholeName = "the step", modifier = tag, open = open,
        ) { words.state?.let { SupplyDotLine(it, words.stateTone) } }
    } else {
        GooseListRow(
            title = program.title, kind = words.share(read.recent[program.id])?.let { GooseRowKind.Value(it) } ?: GooseRowKind.Link(), modifier = tag,
            detail = words.detail, note = words.note, mark = mark, open = open,
        )
    }
}
