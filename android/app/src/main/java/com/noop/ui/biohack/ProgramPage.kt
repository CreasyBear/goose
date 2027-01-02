package com.noop.ui.biohack

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Constraints
import com.noop.biohack.UndoableOperation
import com.noop.biohack.format.GooseDraw
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.afterStep
import com.noop.biohack.format.deleteProgramButton
import com.noop.biohack.format.deletedProgram
import com.noop.biohack.format.doses
import com.noop.biohack.format.dosesStay
import com.noop.biohack.format.inUse
import com.noop.biohack.format.missed
import com.noop.biohack.format.oneDose
import com.noop.biohack.format.stepDoses
import com.noop.biohack.format.stepDosesValue
import com.noop.biohack.format.stepName
import com.noop.biohack.format.takenIn
import com.noop.biohack.format.vialLeft
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.Route
import com.noop.core.CoreBiohack
import com.noop.core.isInjected
import com.noop.core.runCatchingCancellable
import com.noop.domain.logicalDayNow
import com.noop.ui.LocalGooseNotices
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseDetailPage
import com.noop.ui.designsystem.components.GooseFigure
import com.noop.ui.designsystem.components.GooseFigureSize
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseProblemLine
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseSheetQuestion
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseSupporting
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.device.GooseQuestionOver
import com.noop.ui.presenter.LocalGooseShowUndo
import com.noop.ui.presenter.ProgramsRead
import com.noop.ui.presenter.SupplyReads
import com.noop.ui.recovery.RecoveryRead
import com.noop.ui.recovery.valueOrNull
import com.noop.ui.today.GooseSampleSandbox
import com.noop.ui.today.TodayLevels
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.launch

private val CoreBiohack.ProgramOverviewDose.isInjected: Boolean get() = Route.valueOf(route.name).isInjected

/** Nothing for a dose that no vial is needed for. */
private fun ProgramsRead.draw(dose: CoreBiohack.ProgramOverviewDose): GooseDraw? = when {
    !dose.isInjected -> null
    else -> draws[dose.scheduleId]?.let(::drawOf) ?: GooseFormatter.draw(null, null, null, null)
}

/** Fail-closed lookup result for resolving one unique editable [DoseSchedule] on [ProgramPage] (`D16`). */
internal sealed interface ProgramScheduleResolution {
    data class Eligible(val schedule: DoseSchedule) : ProgramScheduleResolution

    data class Rejected(val reason: Reason, val message: String) : ProgramScheduleResolution {
        enum class Reason {
            NoProgramDose,
            MissingSchedule,
            AmbiguousScheduleId,
            ProgramMismatch,
            CompoundMismatch,
            CompoundUnavailable,
            UnsupportedCadence,
        }
    }
}

/**
 * Resolves the unique stored [DoseSchedule] (active or paused) backing [program]'s editable dose,
 * verifying exact `scheduleId` uniqueness, program membership (`program.isProgram` vs standalone `programId == null`),
 * compound availability, and canonical compound identity. Fails closed without returning a schedule on any mismatch.
 */
internal fun resolveEditableProgramSchedule(
    program: CoreBiohack.ProgramOverviewDto,
    schedules: List<DoseSchedule>,
    compounds: List<PkCompoundSpec> = ClinicalCatalog.ALL,
): ProgramScheduleResolution {
    val primaryDose = program.doses.firstOrNull()
        ?: return ProgramScheduleResolution.Rejected(
            ProgramScheduleResolution.Rejected.Reason.NoProgramDose,
            "This program has no editable schedule.",
        )
    val matchesById = schedules.filter { it.id == primaryDose.scheduleId }
    if (matchesById.isEmpty()) {
        return ProgramScheduleResolution.Rejected(
            ProgramScheduleResolution.Rejected.Reason.MissingSchedule,
            "This program could not be opened for editing.",
        )
    }
    if (matchesById.size > 1) {
        return ProgramScheduleResolution.Rejected(
            ProgramScheduleResolution.Rejected.Reason.AmbiguousScheduleId,
            "This program could not be opened for editing.",
        )
    }
    val candidate = matchesById.single()
    val belongsToProgram = if (program.isProgram) {
        candidate.programId == program.id
    } else {
        candidate.programId == null && candidate.id == program.id
    }
    if (!belongsToProgram) {
        return ProgramScheduleResolution.Rejected(
            ProgramScheduleResolution.Rejected.Reason.ProgramMismatch,
            "This program changed since the page opened. Try again.",
        )
    }
    val candidateCanonical = resolveCanonicalPkCompoundId(candidate.compoundId, compounds)
    val doseCanonical = resolveCanonicalPkCompoundId(primaryDose.compoundId, compounds)
    val matchingSpec = candidateCanonical?.let { id -> compounds.firstOrNull { it.id.equals(id, ignoreCase = true) } }
    if (matchingSpec == null) {
        return ProgramScheduleResolution.Rejected(
            ProgramScheduleResolution.Rejected.Reason.CompoundUnavailable,
            "This program's compound is not in your library any more.",
        )
    }
    if (doseCanonical == null || !candidateCanonical.equals(doseCanonical, ignoreCase = true)) {
        return ProgramScheduleResolution.Rejected(
            ProgramScheduleResolution.Rejected.Reason.CompoundMismatch,
            "This program changed since the page opened. Try again.",
        )
    }
    if (!isScheduleEditableByStudio(candidate)) {
        return ProgramScheduleResolution.Rejected(
            ProgramScheduleResolution.Rejected.Reason.UnsupportedCadence,
            "Goose follows this program, but its form cannot edit its schedule.",
        )
    }
    return ProgramScheduleResolution.Eligible(candidate)
}

/**
 * One program: page type 2. One dose with its draw, its steps, when it is taken, what was taken, and what changes it. Pause, End and Delete work
 * for each; one that the form cannot hold says why in the place of Edit. The twin of `ProgramPage.swift`.
 */
@Composable
internal fun ProgramPage(programId: String, links: ProgramLinks) {
    val context = LocalContext.current
    val zone = rememberDeviceZone()
    val today = logicalDayNow(zone)
    val revisions = SupplyReads.revisions()
    var tries by remember { mutableIntStateOf(0) }
    val readState = remember(programId) { mutableStateOf<RecoveryRead<ProgramsRead>>(RecoveryRead.Loading) }
    LaunchedEffect(programId, zone, revisions, tries) {
        readState.value = RecoveryRead.of { SupplyReads.programs(context, zone, programId) }
    }

    val currentRead: RecoveryRead<ProgramsRead> = readState.value
    ProgramPageContent(
        programId = programId,
        answer = currentRead.valueOrNull(),
        hasFailed = currentRead is RecoveryRead.NotLoaded,
        retry = {
            readState.value = RecoveryRead.Loading
            tries++
        },
        refresh = { tries++ },
        zone = zone,
        today = today,
        links = links,
    )
}

@Composable
private fun ProgramPageContent(
    programId: String,
    answer: ProgramsRead?,
    hasFailed: Boolean,
    retry: () -> Unit,
    refresh: () -> Unit,
    zone: ZoneId,
    today: LocalDate,
    links: ProgramLinks,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val notices = LocalGooseNotices.current
    var working by remember(programId) { mutableStateOf(false) }
    var problem by remember(programId) { mutableStateOf<String?>(null) }

    fun write(title: String? = null, leaves: Boolean = false, telling: (UndoableOperation) -> List<String> = { emptyList() }, work: suspend () -> Boolean) {
        if (working || answer?.canChange(context) != true) return
        working = true
        problem = null
        scope.launch {
            val failed = runCatchingCancellable { check(work()) { "the program was not there" } }.exceptionOrNull()
            if (failed == null) SupplyNotices.saved("program", context, notices, zone, title, telling = telling) else problem = notSavedWords(failed)
            working = false
            if (failed == null && leaves) links.back()
        }
    }

    val loadedAnswer = answer
    val loadedProgram = loadedAnswer?.programs?.firstOrNull { it.id == programId }
    if (loadedAnswer != null && loadedProgram != null) {
        ProgramPageLoaded(
            programId = programId,
            answer = loadedAnswer,
            program = loadedProgram,
            words = ProgramWords(loadedProgram, zone, today),
            working = working,
            problem = problem,
            zone = zone,
            links = links,
            onSetActive = { active -> write { SupplyReads.setProgramActive(context, zone, programId, active) } },
            onEnd = { write(title = "Ended ${loadedProgram.title}") { SupplyReads.endProgram(context, zone, loadedProgram.id) } },
            onDelete = {
                write(
                    GooseFormatter.deletedProgram(loadedProgram.title),
                    leaves = true,
                    telling = { listOfNotNull(GooseFormatter.dosesStay(it.counts["loggedDoses"] ?: 0)) },
                ) { SupplyReads.deleteProgram(context, zone, loadedProgram.id, loadedProgram.isProgram) }
            },
            onEditProblem = { problem = it },
            onSavedEdit = {
                problem = null
                refresh()
            },
        )
    } else {
        ProgramPageUnloaded(
            answerLoaded = loadedAnswer != null,
            hasFailed = hasFailed,
            working = working,
            retry = retry,
            links = links,
        )
    }
}

@Composable
private fun ProgramPageUnloaded(
    answerLoaded: Boolean,
    hasFailed: Boolean,
    working: Boolean,
    retry: () -> Unit,
    links: ProgramLinks,
) {
    GooseDetailPage(
        header = GooseHeader(title = "Program", titleShrinks = true, back = GooseAction("Back", run = links.back)),
        figure = {
            if (!answerLoaded && !hasFailed) {
                GooseFigure(shown = GooseShown.Loading, size = GooseFigureSize.Medium, label = "One dose")
            }
        },
        modifier = Modifier.testTag("screen.stackDetail"),
        card = when {
            hasFailed -> {
                {
                    GooseCard(
                        title = "This program did not load", lines = listOf("Goose could not read it from the phone. No dose was changed."),
                        buttons = listOf(GooseSheetButton(GooseAction("Try again", run = retry), GooseButtonKind.Main)),
                    )
                }
            }
            answerLoaded && !working -> {
                {
                    GooseCard(
                        title = "This program is not there any more", lines = listOf("Its logged doses stay on their days."), modifier = Modifier.testTag("program.empty"),
                        buttons = listOf(GooseSheetButton(GooseAction("Back", run = links.back), GooseButtonKind.Main)),
                    )
                }
            }
            else -> null
        },
        parts = emptyList(),
        source = emptyList(),
        switches = emptyList(),
        related = emptyList(),
        last = null,
    )
}

@Composable
private fun ProgramPageLoaded(
    programId: String,
    answer: ProgramsRead,
    program: CoreBiohack.ProgramOverviewDto,
    words: ProgramWords,
    working: Boolean,
    problem: String?,
    zone: ZoneId,
    links: ProgramLinks,
    onSetActive: (Boolean) -> Unit,
    onEnd: () -> Unit,
    onDelete: () -> Unit,
    onEditProblem: (String?) -> Unit,
    onSavedEdit: () -> Unit,
) {
    val context = LocalContext.current
    var asksToEnd by remember(programId) { mutableStateOf(false) }
    var editingId by rememberSaveable(programId) { mutableStateOf<String?>(null) }
    val writable = answer.canChange(context)
    val enabled = writable && !working

    val question = if (!asksToEnd || !writable) null else GooseSheetQuestion(
        title = "End ${program.title}?",
        sentences = listOf("No more doses are planned after now. Logged doses and what it did stay."),
        buttons = listOf(
            GooseSheetButton(
                GooseAction("End program", enabled = enabled) {
                    asksToEnd = false
                    onEnd()
                },
                GooseButtonKind.Destructive,
            ),
            GooseSheetButton(GooseAction("Keep program") { asksToEnd = false }, GooseButtonKind.Main),
        ),
    )

    GooseQuestionOver(question) {
        GooseDetailPage(
            header = GooseHeader(title = program.title, titleShrinks = true, back = GooseAction("Back", run = links.back)),
            figure = {
                program.doses.singleOrNull()?.let { dose ->
                    GooseFigure(
                        shown = GooseShown.Value(ProgramWords.amount(dose)), size = GooseFigureSize.Medium, modifier = Modifier.testTag("program.dose"),
                        label = GooseFormatter.oneDose(words.next, zone, words.today), supporting = answer.draw(dose)?.let { GooseSupporting.Draw(it) },
                    )
                }
            },
            modifier = Modifier.testTag("screen.stackDetail"),
            card = null,
            parts = parts(words, answer, links),
            source = listOf(schedule(words, answer.whole[programId])),
            switches = listOf(
                switches(
                    words,
                    enabled = enabled,
                    problem = problem,
                    edit = edit@{
                        if (working || !answer.canChange(context)) return@edit
                        when (val resolved = resolveEditableProgramSchedule(program, answer.schedules, answer.compounds)) {
                            is ProgramScheduleResolution.Eligible -> {
                                onEditProblem(null)
                                editingId = resolved.schedule.id
                            }
                            is ProgramScheduleResolution.Rejected -> {
                                editingId = null
                                onEditProblem(resolved.message)
                            }
                        }
                    },
                    setActive = onSetActive,
                    askToEnd = { if (!working && answer.canChange(context)) asksToEnd = true },
                ),
            ),
            related = listOf(related(words, answer, links)),
            last = {
                // At once. Every logged dose stays, and the vials.
                GooseButton(
                    GooseFormatter.deleteProgramButton(program.title), GooseButtonKind.Destructive,
                    Modifier.fillMaxWidth().testTag("program.delete"), enabled = enabled,
                    press = onDelete,
                )
            },
        )
    }

    // Restore the address, never a detached copy of a schedule or a new-program fallback.
    val activeEditingSchedule = editingId?.takeIf { writable }?.let { id ->
        val target = resolveEditableProgramSchedule(program, answer.schedules, answer.compounds)
        (target as? ProgramScheduleResolution.Eligible)?.schedule?.takeIf {
            it.id == id && words.notEditable == null && program.stands != CoreBiohack.ProgramStands.Ended
        }
    }
    LaunchedEffect(writable, editingId, activeEditingSchedule) {
        if (!writable) {
            editingId = null
            asksToEnd = false
        } else if (editingId != null && activeEditingSchedule == null) {
            editingId = null
            onEditProblem("This schedule changed. Open it again to edit it.")
        }
    }
    if (activeEditingSchedule != null) {
        DoseCaptureDeck(
            isSample = GooseSampleSandbox.isSampleActive(context),
            selectedDate = words.today,
            zone = zone,
            allCompounds = answer.compounds,
            overrides = answer.overrides,
            scheduledSuggestions = emptyList(),
            initialMode = PkSheetMode.SCHEDULE,
            initialCompoundId = activeEditingSchedule.compoundId,
            editingSchedule = activeEditingSchedule,
            onCommittedReceipt = LocalGooseShowUndo.current,
            onDismiss = { editingId = null },
            onSaveDose = {},
            onDeleteDose = {},
            onSaved = {
                editingId = null
                onSavedEdit()
            },
        )
    }
}

private fun parts(words: ProgramWords, read: ProgramsRead, links: ProgramLinks): List<GooseSection> = when {
    words.program.trialParts.isNotEmpty() -> listOf(trial(words))
    words.program.doses.size > 1 -> listOf(doses(words.program, read, links))
    words.isTitration -> listOf(steps(words))
    else -> emptyList()
}

private fun doses(program: CoreBiohack.ProgramOverviewDto, read: ProgramsRead, links: ProgramLinks) = GooseSection("Doses", count = program.doses.size) {
    for (dose in program.doses) GooseListRow(
        title = dose.compoundName, kind = GooseRowKind.Value(GooseShown.Value(ProgramWords.amount(dose))), modifier = Modifier.testTag("program.dose.${dose.scheduleId}"),
        detail = GooseFormatter.route(Route.valueOf(dose.route.name)), note = read.draw(dose)?.short, mark = TodayLevels.mark(dose.compoundId, read.supply.spec(dose.compoundId)),
        open = { links.openCompound(dose.compoundId) },
    )
}

/** The last day it has doses on, in a row whose title says so. */
private fun end(words: ProgramWords): String = words.program.lastDayIso?.let { GooseFormatter.shortDate(LocalDate.parse(it), words.today) } ?: "No end"

private fun steps(words: ProgramWords): GooseSection {
    val steps = words.program.steps
    val now = words.stepNow?.number ?: 1
    return GooseSection("Steps", count = steps.size) {
        for (step in steps) {
            val title = GooseFormatter.stepName(step.number, ProgramWords.amount(step))
            val isLast = step.number == steps.size
            when {
                step.isNow && !isLast -> SupplyBarRow(
                    title = title, detail = "Now", mark = null, kind = GooseRowKind.Reading(GooseShown.Value(GooseFormatter.stepDosesValue(step.logged, step.doses))),
                    part = step.logged.toDouble(), whole = step.doses.toDouble(), wholeName = "the step",
                ) { words.state?.let { SupplyDotLine(it, words.stateTone) } }
                step.isNow -> GooseListRow(title = title, kind = GooseRowKind.Fact(end(words)), detail = "Now", note = words.state)
                step.number < now -> GooseListRow(title = title, kind = GooseRowKind.Fact(GooseFormatter.stepDoses(step.logged, step.doses)), detail = "Done")
                isLast -> GooseListRow(
                    title = title, kind = GooseRowKind.Fact(end(words)),
                    detail = if (words.program.lastDayIso == null) "Until you change or end it" else GooseFormatter.afterStep(step.number - 1),
                )
                else -> GooseListRow(title = title, kind = GooseRowKind.Fact(readout = GooseFormatter.doses(step.doses)), detail = GooseFormatter.afterStep(step.number - 1))
            }
        }
    }
}

private fun trial(words: ProgramWords): GooseSection {
    val parts = words.program.trialParts
    val names = if (parts.size == 3) listOf("Before", "During", "After") else parts.map { it.name }
    return GooseSection("Parts", count = parts.size) {
        parts.forEachIndexed { index, part ->
            GooseListRow(
                title = names[index], kind = GooseRowKind.Fact(GooseFormatter.counted(part.days, "day")),
                detail = GooseFormatter.dayRange(LocalDate.parse(part.fromDayIso), LocalDate.parse(part.toDayIso), words.today),
            )
        }
    }
}

private fun schedule(words: ProgramWords, percent: Double?): GooseSection {
    val program = words.program
    val taken = program.takenSoFar
    fun moment(at: Long) = GooseFormatter.dateTime(at, words.zone, words.today)
    return GooseSection("Schedule") {
        val startsLater = program.stands == CoreBiohack.ProgramStands.StartsLater
        GooseListRow(
            title = if (startsLater) "Starts" else "Started", kind = GooseRowKind.Fact(GooseFormatter.shortDate(LocalDate.parse(program.startedDayIso), words.today)),
        )
        GooseListRow(
            title = "How often", kind = GooseRowKind.Fact(GooseFormatter.programWhen(words.often(onDay = false), program.timesMinutes, null, words.zone, words.today)),
        )
        if ((program.howOften.cycleOffDays ?: 0) > 0 && program.timesMinutes.isNotEmpty()) {
            GooseListRow(title = "Time", kind = GooseRowKind.Fact(GooseFormatter.times(program.timesMinutes)))
        }
        if (startsLater || program.stands == CoreBiohack.ProgramStands.Running) {
            program.nextAtEpochSec?.let { GooseListRow(title = "Next", kind = GooseRowKind.Fact(moment(it))) }
            program.thenAtEpochSec?.let { GooseListRow(title = "Then", kind = GooseRowKind.Fact(moment(it))) }
        }
        if (program.lastDayIso != null) {
            GooseListRow(title = if (program.stands == CoreBiohack.ProgramStands.Ended) "Ended" else "Ends", kind = GooseRowKind.Fact(end(words)))
        }
        if (!startsLater) {
            val counts = GooseFormatter.stepDoses(taken.taken, taken.due)
            when {
                taken.due == 0 -> GooseListRow(title = "Taken so far", kind = GooseRowKind.Reading(GooseShown.Missing(GooseMissing.NothingDue)))
                percent != null -> GooseListRow(title = "Taken so far", kind = GooseRowKind.Reading(GooseShown.Value(GooseFormatter.percent(percent))), detail = counts)
                else -> GooseListRow(title = "Taken so far", kind = GooseRowKind.Fact(counts))
            }
        }
    }
}

private fun switches(
    words: ProgramWords,
    enabled: Boolean,
    problem: String?,
    edit: () -> Unit,
    setActive: (Boolean) -> Unit,
    askToEnd: () -> Unit,
): GooseSection {
    val isOver = words.program.stands == CoreBiohack.ProgramStands.Ended
    val isPaused = words.program.stands == CoreBiohack.ProgramStands.Paused
    val reason = words.notEditable.takeIf { !isOver }
    return GooseSection(
        title = if (reason == null) null else "Editing", above = if (reason == null) null else { { GooseText(reason, GooseType.Body) } },
        below = {
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
                if (!isOver) {
                    if (reason == null) {
                        GooseButton("Edit program", GooseButtonKind.Secondary, Modifier.fillMaxWidth().testTag("program.edit"), enabled = enabled, press = edit)
                    }
                    ProgramActionPair(
                        first = {
                            GooseButton(if (isPaused) "Resume" else "Pause", GooseButtonKind.Secondary, Modifier.testTag("program.pause"), enabled = enabled) {
                                setActive(isPaused)
                            }
                        },
                        second = {
                            GooseButton("End program", GooseButtonKind.Secondary, Modifier.testTag("program.end"), enabled = enabled, press = askToEnd)
                        },
                    )
                }
                if (problem != null) GooseProblemLine(problem)
            }
        },
    ) {}
}

/** Side-by-side equal-width pair of program buttons (`Pause` and `End program`), stacking vertically at large text when tight. */
@Composable
private fun ProgramActionPair(first: @Composable () -> Unit, second: @Composable () -> Unit) {
    Layout(
        modifier = Modifier.fillMaxWidth(),
        content = {
            first()
            second()
        },
    ) { measurables, constraints ->
        val gap = GooseSpacing.S16.roundToPx()
        val width = constraints.maxWidth
        val half = ((width - gap) / 2).coerceAtLeast(0)
        val fitsSideBySide = constraints.hasBoundedWidth &&
            measurables[0].maxIntrinsicWidth(Constraints.Infinity) <= half &&
            measurables[1].maxIntrinsicWidth(Constraints.Infinity) <= half
        if (fitsSideBySide) {
            val cell = Constraints.fixedWidth(half)
            val left = measurables[0].measure(cell)
            val right = measurables[1].measure(cell)
            val height = maxOf(left.height, right.height)
            layout(width, height) {
                left.placeRelative(0, (height - left.height) / 2)
                right.placeRelative(half + gap, (height - right.height) / 2)
            }
        } else {
            val full = if (constraints.hasBoundedWidth) Constraints.fixedWidth(width) else constraints
            val top = measurables[0].measure(full)
            val bottom = measurables[1].measure(full)
            val height = top.height + gap + bottom.height
            layout(maxOf(top.width, bottom.width), height) {
                top.placeRelative(0, 0)
                bottom.placeRelative(0, top.height + gap)
            }
        }
    }
}

private fun related(words: ProgramWords, read: ProgramsRead, links: ProgramLinks): GooseSection {
    val program = words.program
    val recent = program.taken28
    val injected = program.doses.filter { it.isInjected }.map { it.compoundId }.distinct()
    return GooseSection("Related") {
        GooseListRow(
            title = "Calendar", modifier = Modifier.testTag("program.calendar"), open = { links.openCalendar(program) },
            kind = GooseRowKind.Link(
                when {
                    program.missedDays > 0 -> GooseFormatter.missed(program.missedDays)
                    recent.due > 0 -> GooseFormatter.takenIn(28, recent.taken, recent.due, read.recent[program.id])
                    else -> null
                },
            ),
        )
        if (injected.isNotEmpty()) GooseListRow(
            title = "Vials", kind = GooseRowKind.Link(vials(injected, read, words.today)), modifier = Modifier.testTag("program.vials"), open = links.openVials,
        )
    }
}

/** The vial of its one injection with the doses left in it, or how many are in use. */
private fun vials(injected: List<String>, read: ProgramsRead, today: LocalDate): String {
    val lots = injected.mapNotNull(read.supply::toUse)
    val lot = lots.singleOrNull()?.takeIf { injected.size == 1 } ?: return if (lots.isEmpty()) "None" else GooseFormatter.inUse(lots.size)
    val left = read.supply.supplies[lot.id]?.dosesLeft ?: return lot.label
    return GooseFormatter.vialLeft(lot.label, left.count, left.useBy, today)
}
