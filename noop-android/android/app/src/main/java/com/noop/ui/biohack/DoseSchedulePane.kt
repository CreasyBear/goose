package com.noop.ui.biohack

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.noop.R
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.ScheduleStepKind
import com.noop.biohack.pk.StepAdvanceMode
import com.noop.biohack.pk.TitrationStep
import com.noop.core.CoreDoseRules
import com.noop.domain.LogicalDay
import com.noop.readmodel.ProgramEditIntent
import com.noop.readmodel.ProgramEditorRead
import com.noop.readmodel.ProgramEditorRow
import com.noop.readmodel.ProgramEditorRow.Action
import com.noop.readmodel.ProgramEditorRow.Choices
import com.noop.readmodel.ProgramEditorRow.Field
import com.noop.readmodel.ProgramEditorRow.Heading
import com.noop.readmodel.ProgramEditorRow.Note
import com.noop.readmodel.ProgramEditorRow.Reminder
import com.noop.readmodel.ProgramField
import com.noop.readmodel.ProgramOption
import com.noop.ui.capture.exactAmountText
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.GooseCoreNavRow
import com.noop.ui.designsystem.GooseSearchField
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.widget.DoseLoopPrefs
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlin.math.abs
import kotlinx.coroutines.launch

/** One step row of the form. The amount carries its own unit: a schedule in µg stays in µg for a compound listed in mg. */
internal data class EditableTitrationStep(
    val dose: CoreDoseRules.DoseEntry,
    val durationDaysText: String,
) {
    companion object {
        fun of(dose: DoseQuantity, durationDays: Int) =
            EditableTitrationStep(CoreDoseRules.DoseEntry(if (dose.amount > 0.0) exactAmountText(dose.amount) else "", dose.unit), durationDays.toString())
    }
}

/**
 * The four uniform step intervals Program Studio and `ProgramWords.FORM_HOURS` admit (`24h`, `48h`, `72h`, `168h`),
 * matching iOS `GooseScheduleRecurrence` (`DoseScheduleEditorSheet.swift`).
 */
internal enum class StudioCadence(
    val intervalHours: Double,
    val choiceLabel: String,
    val stepSuffix: String,
) {
    Daily(24.0, "Daily", "daily"),
    EveryTwoDays(48.0, "Every 2 days", "every 2 days"),
    EveryThreeDays(72.0, "Every 3 days", "every 3 days"),
    Weekly(168.0, "Weekly", "weekly"),
    ;

    fun summaryAt(timeText: String, onDow: String): String {
        val shownTime = timeText.ifBlank { "—" }
        return when (this) {
            Daily -> "Daily at $shownTime"
            EveryTwoDays -> "Every 2 days at $shownTime"
            EveryThreeDays -> "Every 3 days at $shownTime"
            Weekly -> "Weekly$onDow at $shownTime"
        }
    }

    companion object {
        fun fromIntervalHours(hours: Double): StudioCadence? =
            entries.firstOrNull { abs(it.intervalHours - hours) < 1e-6 }
    }
}

// ScheduleProgress caps each step at this length. Refuse a larger value instead of saving a different duration.
private const val MAX_PROGRAM_DAYS = 3_650_000

/** The typed step rows as steps at [cadence], or the first thing wrong with them. */
internal fun studioSteps(rows: List<EditableTitrationStep>, cadence: StudioCadence): Pair<List<TitrationStep>, String?> {
    val steps = rows.mapIndexed { idx, row ->
        val quantity = row.dose.quantity
        val days = row.durationDaysText.trim().toIntOrNull()?.takeIf { it in 1..MAX_PROGRAM_DAYS }
        if (quantity == null || days == null) return emptyList<TitrationStep>() to "Step ${idx + 1}: enter valid positive dose and duration days."
        TitrationStep(idx, quantity, cadence.intervalHours, days, "${quantity.formatLogged()} ${cadence.stepSuffix}")
    }
    return steps to null
}

/** Compatibility overload for daily (`false` -> `24h`) and weekly (`true` -> `168h`) callers. */
internal fun studioSteps(rows: List<EditableTitrationStep>, weekly: Boolean): Pair<List<TitrationStep>, String?> =
    studioSteps(rows, if (weekly) StudioCadence.Weekly else StudioCadence.Daily)

/** The instant a schedule starts: [minutes] past midnight on [day], whose day runs 04:00 to 04:00, so 01:00 is the next morning. */
internal fun studioStart(day: LocalDate, minutes: Int, zone: ZoneId): Long =
    LogicalDay.moment(day, java.time.LocalTime.of(minutes / 60, minutes % 60), zone)

/**
 * Program Studio's shapes (iOS `GooseProgramDraft`). Every shape saves as a schema v6 program with its schedule: an
 * On/off cycle keeps its on and off days on the schedule (`cycleOnDays` / `cycleOffDays`), and an N-of-1 trial keeps
 * its washout blocks as washout steps either side of the active block, ending when the last washout ends.
 */
internal enum class ProgramShape(val label: String) {
    DailyStack("Daily stack"), SteppedTitration("Titration"), OnOffCycle("On/off cycle"), NofOneTrial("N-of-1 trial");
}

/**
 * Preserves `(id, programId)` verbatim when editing an existing [DoseSchedule] (keeping `programId == null` for
 * standalone schedules so [com.noop.biohack.saveStudioSchedule] routes to `upsertSchedule` without fabricating a
 * `pk_programs` row), and mints fresh IDs only for genuinely new drafts (`editingSchedule == null`).
 */
internal data class StudioScheduleIdentity(
    val scheduleId: String,
    val programId: String?,
)

internal fun resolveStudioScheduleIdentity(
    editingSchedule: DoseSchedule?,
    compoundId: String,
    newScheduleId: () -> String = { "sched_${compoundId}_${UUID.randomUUID().toString().take(6)}" },
    newProgramId: () -> String = { "program_${UUID.randomUUID().toString().take(8)}" },
): StudioScheduleIdentity = if (editingSchedule != null) {
    StudioScheduleIdentity(
        scheduleId = editingSchedule.id,
        programId = editingSchedule.programId,
    )
} else {
    StudioScheduleIdentity(
        scheduleId = newScheduleId(),
        programId = newProgramId(),
    )
}

internal fun initialStudioShape(editingSchedule: DoseSchedule?, spec: PkCompoundSpec): ProgramShape = when {
    editingSchedule?.steps?.any { it.stepKind == ScheduleStepKind.WASHOUT } == true -> ProgramShape.NofOneTrial
    editingSchedule?.cycleOnDays != null -> ProgramShape.OnOffCycle
    (editingSchedule?.steps?.size ?: 0) > 1 -> ProgramShape.SteppedTitration
    editingSchedule != null -> ProgramShape.DailyStack
    spec.titrationCadence.isNotEmpty() -> ProgramShape.SteppedTitration
    else -> ProgramShape.DailyStack
}

internal fun initialStudioCadence(editingSchedule: DoseSchedule?, spec: PkCompoundSpec): StudioCadence {
    val rawHours = editingSchedule?.steps?.firstOrNull()?.intervalHours
        ?: spec.titrationCadence.firstOrNull()?.intervalHours
        ?: 24.0
    return StudioCadence.fromIntervalHours(rawHours) ?: StudioCadence.Daily
}

/**
 * True only when [schedule] can be opened and saved through Program Studio without losing its interval,
 * step kinds, step target times, cycle bounds, or symmetric washout structure.
 */
internal fun isScheduleEditableByStudio(schedule: DoseSchedule): Boolean {
    if (schedule.steps.isEmpty()) return false
    val cadences = schedule.steps.map { StudioCadence.fromIntervalHours(it.intervalHours) }
    if (cadences.any { it == null } || cadences.toSet().size != 1) return false
    if (schedule.steps.any { it.stepKind == ScheduleStepKind.TAPER }) return false
    if (schedule.steps.mapNotNull { it.targetLocalMin }.distinct().size > 1) return false
    val hasCycle = schedule.cycleOnDays != null || schedule.cycleOffDays != null
    val hasWashout = schedule.steps.any { it.stepKind == ScheduleStepKind.WASHOUT }
    if (hasCycle && hasWashout) return false
    if (hasCycle) {
        val on = schedule.cycleOnDays ?: return false
        val off = schedule.cycleOffDays ?: return false
        if (on <= 0 || off <= 0 || schedule.steps.size != 1 || schedule.steps.single().stepKind != ScheduleStepKind.ACTIVE) {
            return false
        }
    }
    if (hasWashout) {
        if (schedule.steps.size != 3) return false
        val pre = schedule.steps[0]
        val active = schedule.steps[1]
        val post = schedule.steps[2]
        if (pre.stepKind != ScheduleStepKind.WASHOUT ||
            active.stepKind != ScheduleStepKind.ACTIVE ||
            post.stepKind != ScheduleStepKind.WASHOUT ||
            pre.durationDays != post.durationDays ||
            pre.doseQuantity != active.doseQuantity ||
            post.doseQuantity != active.doseQuantity
        ) {
            return false
        }
    }
    return true
}

internal fun seedStudioStartTime(editingSchedule: DoseSchedule?, zone: ZoneId): String =
    editingSchedule?.let {
        // The wall clock the dose was set for; the start instant says it only in the zone it was made in.
        it.steps.firstOrNull()?.targetLocalMin?.let { minutes -> com.noop.domain.GooseClockText.of(minutes / 60, minutes % 60) }
            ?: Instant.ofEpochSecond(it.startEpochSec).atZone(zone)
                .let { zdt -> com.noop.domain.GooseClockText.of(zdt.hour, zdt.minute) }
    } ?: "08:00"

internal fun parseStudioStartMinutes(startTimeText: String): Int? {
    val m = Regex("^(\\d{1,2}):(\\d{2})$").matchEntire(startTimeText.trim()) ?: return null
    val hh = m.groupValues[1].toIntOrNull() ?: return null
    val mm = m.groupValues[2].toIntOrNull() ?: return null
    if (hh !in 0..23 || mm !in 0..59) return null
    return hh * 60 + mm
}

internal fun assembleStudioDraft(
    editingSchedule: DoseSchedule?,
    identity: StudioScheduleIdentity,
    selectedDate: LocalDate,
    zone: ZoneId,
    selectedSpec: PkCompoundSpec,
    shape: ProgramShape,
    cadence: StudioCadence,
    startTimeText: String,
    seedTime: String,
    stepRows: List<EditableTitrationStep>,
    onDaysText: String,
    offDaysText: String,
    washoutDaysText: String,
    activeDaysText: String,
    route: Route = editingSchedule?.route ?: selectedSpec.defaultRoute,
    formulation: Formulation = editingSchedule?.formulation ?: selectedSpec.defaultFormulation,
): Pair<DoseSchedule?, String?> {
    if (editingSchedule != null && !isScheduleEditableByStudio(editingSchedule)) {
        return null to "This schedule cannot be edited in this form without losing its cadence."
    }
    if (editingSchedule != null && (identity.scheduleId != editingSchedule.id || identity.programId != editingSchedule.programId ||
            !com.noop.biohack.pk.ClinicalCatalog.matchesSpec(selectedSpec, editingSchedule.compoundId))) {
        return null to "This schedule changed. Open it again."
    }
    if (stepRows.isEmpty() || stepRows.any { it.dose.unit.family != selectedSpec.unitFamily }) {
        return null to "Choose an amount and unit for this compound."
    }
    val startMin = parseStudioStartMinutes(startTimeText) ?: return null to "Enter start time as HH:mm (e.g. 08:00)."
    val (builtSteps, stepError) = studioSteps(stepRows, cadence)
    if (stepError != null) return null to stepError
    val on = onDaysText.trim().toIntOrNull()
    val off = offDaysText.trim().toIntOrNull()
    val washout = washoutDaysText.trim().toIntOrNull()
    val activeDays = activeDaysText.trim().toIntOrNull()
    if (shape == ProgramShape.OnOffCycle && (on == null || on !in 1..MAX_PROGRAM_DAYS || off == null || off !in 1..MAX_PROGRAM_DAYS)) {
        return null to "Enter at least 1 on day and 1 off day."
    }
    if (shape == ProgramShape.NofOneTrial && (washout == null || washout !in 1..MAX_PROGRAM_DAYS || activeDays == null || activeDays !in 1..MAX_PROGRAM_DAYS)) {
        return null to "Enter positive washout and active days."
    }
    // A stored schedule brings its first day from the core. No day is worked out here for one that has none.
    val baseDate = if (editingSchedule == null) selectedDate else editingSchedule.startDayIso?.let(LocalDate::parse)
    val anchorDayIso = when {
        editingSchedule == null -> selectedDate.toString()
        shape == ProgramShape.OnOffCycle -> editingSchedule.cycleAnchorDayIso ?: editingSchedule.startDayIso ?: selectedDate.toString()
        else -> editingSchedule.cycleAnchorDayIso
    }
    val first = builtSteps.first()
    val steps = when (shape) {
        ProgramShape.NofOneTrial -> {
            val washoutDays = requireNotNull(washout)
            val activeLength = requireNotNull(activeDays)
            listOf(
                first.copy(stepIndex = 0, durationDays = washoutDays, label = "Washout", stepKind = ScheduleStepKind.WASHOUT),
                first.copy(stepIndex = 1, durationDays = activeLength, label = "Active"),
                first.copy(stepIndex = 2, durationDays = washoutDays, label = "Washout", stepKind = ScheduleStepKind.WASHOUT),
            )
        }
        ProgramShape.OnOffCycle -> {
            val days = requireNotNull(on) + requireNotNull(off)
            listOf(first.copy(stepIndex = 0, durationDays = days))
        }
        else -> builtSteps
    }
    val start = baseDate?.let { studioStart(it, startMin, zone) } ?: checkNotNull(editingSchedule).startEpochSec
    val built = DoseSchedule(
        id = identity.scheduleId, programId = identity.programId,
        compoundId = editingSchedule?.compoundId ?: selectedSpec.id,
        startEpochSec = start, active = editingSchedule?.active ?: true,
        steps = steps, route = route, formulation = formulation,
        // The wire length encodes a count of days (PkHorizonEngine.lastDay). The core resolves each local due time.
        endEpochSec = if (shape == ProgramShape.NofOneTrial) start + steps.sumOf { it.durationDays.toLong() } * 86_400L - 1 else null,
        cycleOnDays = on.takeIf { shape == ProgramShape.OnOffCycle },
        cycleOffDays = off.takeIf { shape == ProgramShape.OnOffCycle },
        cycleAnchorDayIso = anchorDayIso,
        stepAdvanceMode = if (shape == ProgramShape.SteppedTitration) StepAdvanceMode.ACTUAL_DOSE_ALIGNED else StepAdvanceMode.CALENDAR,
    )
    val preserved = editingSchedule?.let { e ->
        val hadWashout = e.steps.any { it.stepKind == ScheduleStepKind.WASHOUT }
        val sameShape = shape == initialStudioShape(e, selectedSpec)
        val preservedSteps = if (
            shape == ProgramShape.OnOffCycle &&
            e.cycleOnDays == on &&
            e.cycleOffDays == off &&
            e.steps.size == 1 &&
            built.steps.size == 1
        ) {
            listOf(built.steps.single().copy(durationDays = e.steps.single().durationDays))
        } else {
            built.steps
        }
        built.copy(
            steps = preservedSteps,
            note = e.note,
            stackRecipeId = e.stackRecipeId,
            trialId = e.trialId,
            endEpochSec = if (shape == ProgramShape.NofOneTrial) built.endEpochSec else if (hadWashout) null else e.endEpochSec,
            stepAdvanceMode = if (sameShape) e.stepAdvanceMode else built.stepAdvanceMode,
        )
    } ?: built
    // The form has one time. While it is left as it was, a step that was set for another keeps its own.
    val ownMinutes = editingSchedule?.takeIf { startTimeText == seedTime }?.steps.orEmpty()
        .associate { it.stepIndex to it.targetLocalMin }
    return preserved.copy(
        startDayIso = baseDate?.toString(),
        steps = preserved.steps.map { it.copy(targetLocalMin = ownMinutes[it.stepIndex] ?: startMin) },
    ) to null
}

/**
 * The amounts of [draft] the wearer typed or changed, each once: every one of them repeats with each dose. Left out are the
 * steps already saved in [saved] and the library's own titration.
 */
internal fun typedAmounts(draft: DoseSchedule, saved: DoseSchedule?, spec: PkCompoundSpec): List<WeighedDose> {
    val known = saved?.takeIf { it.compoundId.equals(draft.compoundId, ignoreCase = true) }?.steps.orEmpty() + spec.titrationCadence
    val steps = draft.steps.filter { it.stepKind != ScheduleStepKind.WASHOUT }
    val name = formatConsumerCompoundName(spec.id, spec.name)
    return steps.withIndex().filter { (_, step) -> known.none { it.doseQuantity == step.doseQuantity } }.distinctBy { it.value.doseQuantity }
        .map { (index, step) -> WeighedDose(spec, step.doseQuantity, if (steps.size > 1) "$name · Step ${index + 1}" else name) }
}

private val stepSaver = listSaver<MutableList<EditableTitrationStep>, String>(
    save = { rows -> rows.flatMap { listOf(it.dose.amountText, it.dose.unit.name, it.durationDaysText) } },
    restore = { values ->
        mutableStateListOf<EditableTitrationStep>().apply {
            values.chunked(3).forEach { (amount, unit, days) ->
                add(EditableTitrationStep(CoreDoseRules.DoseEntry(amount, DoseUnit.valueOf(unit)), days))
            }
        }
    },
)

/** Owns the draft for the lifetime of the enclosing capture sheet, including restoration. */
@Composable
internal fun ProgramEditorHost(
    selectedDate: LocalDate,
    zone: ZoneId,
    allCompounds: List<PkCompoundSpec>,
    initialCompoundId: String?,
    recentCompoundIds: Set<String>,
    onAnswerReminders: (Boolean) -> Unit,
    onSaveSchedule: (DoseSchedule) -> Unit,
    onDismiss: () -> Unit = {},
    editingSchedule: DoseSchedule? = null,
    existingScheduleCompoundIds: Set<String> = emptySet(),
    progressBadge: String? = null,
    confirmationGuardFootnote: String? = null,
    stepOverride: List<TitrationStep>? = null,
    activeStepIndex: Int? = null,
    eyebrowOverride: String? = null,
    failures: Int = 0,
    /** Whether the form holds something that is not saved, for the sheet to ask about before it closes the pane. */
    onEdited: (Boolean) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    var query by rememberSaveable { mutableStateOf("") }
    var reviewing by rememberSaveable { mutableStateOf(false) }
    val prioritized = remember(allCompounds) {
        allCompounds.filter { it.titrationCadence.isNotEmpty() } + allCompounds.filter { it.titrationCadence.isEmpty() }
    }
    val canonicalInitialId = remember(editingSchedule?.compoundId, initialCompoundId, prioritized) {
        resolveCanonicalPkCompoundId(editingSchedule?.compoundId ?: initialCompoundId, prioritized)
    }
    var selectedId by rememberSaveable(editingSchedule?.id) {
        mutableStateOf(canonicalInitialId ?: prioritized.firstOrNull()?.id)
    }
    val selectedSpec = prioritized.firstOrNull { it.id == selectedId }
    if (selectedSpec == null || editingSchedule != null && (canonicalInitialId != selectedId || !isScheduleEditableByStudio(editingSchedule))) {
        CoreText("This program cannot be edited without changing its compound or cadence.", role = GooseType.Body)
        return
    }
    var shape by rememberSaveable(editingSchedule?.id, selectedId) { mutableStateOf(initialStudioShape(editingSchedule, selectedSpec)) }
    var cadence by rememberSaveable(editingSchedule?.id, selectedId) { mutableStateOf(initialStudioCadence(editingSchedule, selectedSpec)) }
    val seedTime = remember(editingSchedule?.id) { seedStudioStartTime(editingSchedule, zone) }
    var startTimeText by rememberSaveable(editingSchedule?.id) { mutableStateOf(seedTime) }
    val blockTimed = shape == ProgramShape.OnOffCycle || shape == ProgramShape.NofOneTrial
    val stepRows = rememberSaveable(editingSchedule?.id, selectedSpec.id, stepOverride, saver = stepSaver) {
        mutableStateListOf<EditableTitrationStep>().apply {
            val source = (stepOverride?.takeIf { it.isNotEmpty() } ?: editingSchedule?.steps)
                ?.filter { it.stepKind != ScheduleStepKind.WASHOUT }
                ?.takeIf { it.isNotEmpty() }
            if (source != null) {
                source.forEach { st ->
                    add(EditableTitrationStep.of(st.doseQuantity, st.durationDays))
                }
            } else if (shape == ProgramShape.SteppedTitration && selectedSpec.titrationCadence.isNotEmpty()) {
                selectedSpec.titrationCadence.forEach { st ->
                    add(EditableTitrationStep.of(st.doseQuantity, st.durationDays))
                }
            } else {
                add(EditableTitrationStep.of(selectedSpec.defaultDose, 28))
            }
        }
    }
    // Both are stored with every dose of the program, so the form shows them. They start as what is usual for the compound.
    var route by rememberSaveable(editingSchedule?.id, selectedSpec.id) { mutableStateOf(editingSchedule?.route ?: selectedSpec.defaultRoute) }
    var formulation by rememberSaveable(editingSchedule?.id, selectedSpec.id) {
        mutableStateOf(editingSchedule?.formulation ?: selectedSpec.defaultFormulation)
    }
    var choosingRoute by rememberSaveable(editingSchedule?.id, selectedSpec.id) { mutableStateOf(false) }
    var converting by remember { mutableStateOf(false) }
    var submitted by remember(selectedSpec.id, failures) { mutableStateOf(false) }
    var onDaysText by rememberSaveable(editingSchedule?.id) { mutableStateOf((editingSchedule?.cycleOnDays ?: 5).toString()) }
    var offDaysText by rememberSaveable(editingSchedule?.id) { mutableStateOf((editingSchedule?.cycleOffDays ?: 2).toString()) }
    var washoutDaysText by rememberSaveable(editingSchedule?.id) {
        mutableStateOf((editingSchedule?.steps?.firstOrNull { it.stepKind == ScheduleStepKind.WASHOUT }?.durationDays ?: 7).toString())
    }
    var activeDaysText by rememberSaveable(editingSchedule?.id) {
        mutableStateOf((editingSchedule?.steps?.firstOrNull { it.stepKind != ScheduleStepKind.WASHOUT }?.durationDays ?: 14).toString())
    }
    fun shownSteps() = when (shape) {
        ProgramShape.OnOffCycle, ProgramShape.NofOneTrial -> stepRows.take(1)
        else -> stepRows.toList()
    }
    val typed = listOf(
        selectedSpec.id, shape.name, cadence.name, startTimeText, route.name, formulation.name,
        onDaysText, offDaysText, washoutDaysText, activeDaysText,
    ) + stepRows.flatMap { listOf(it.dose.amountText, it.dose.unit.name, it.durationDaysText) }
    // As the form opened. What differs from it was typed or chosen here.
    val opened = rememberSaveable(editingSchedule?.id) { ArrayList(typed) }
    val dirty = typed != opened
    LaunchedEffect(dirty) { onEdited(dirty) }
    DisposableEffect(Unit) { onDispose { onEdited(false) } }
    // Both made once for a new draft, and kept when the phone is turned: a save that is tried again writes the same rows,
    // not a second dose that is due as well. An edit keeps the stored schedule's own id and nullable programId.
    val generatedProgramId = rememberSaveable(editingSchedule?.id) {
        "program_${UUID.randomUUID().toString().take(8)}"
    }
    val generatedScheduleId = rememberSaveable(editingSchedule?.id, selectedSpec.id) {
        "sched_${selectedSpec.id}_${UUID.randomUUID().toString().take(6)}"
    }
    val identity = remember(editingSchedule?.id, editingSchedule?.programId, selectedSpec.id, generatedScheduleId, generatedProgramId) {
        resolveStudioScheduleIdentity(
            editingSchedule = editingSchedule,
            compoundId = selectedSpec.id,
            newScheduleId = { generatedScheduleId },
            newProgramId = { generatedProgramId },
        )
    }
    // A stored schedule brings its first day from the core. No day is worked out here for one that has none.
    val baseDate = remember(editingSchedule?.id, selectedDate) {
        if (editingSchedule == null) selectedDate else editingSchedule.startDayIso?.let(LocalDate::parse)
    }
    var errorText by rememberSaveable { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val askReminders = remember { DoseLoopPrefs.remindersAnswer(context) == null }
    var remindMe by rememberSaveable { mutableStateOf(true) }

    fun buildDraft(): Pair<DoseSchedule?, String?> = assembleStudioDraft(
        editingSchedule = editingSchedule,
        identity = identity,
        selectedDate = selectedDate,
        zone = zone,
        selectedSpec = selectedSpec,
        shape = shape,
        cadence = cadence,
        startTimeText = startTimeText,
        seedTime = seedTime,
        stepRows = shownSteps(),
        onDaysText = onDaysText,
        offDaysText = offDaysText,
        washoutDaysText = washoutDaysText,
        activeDaysText = activeDaysText,
        route = route,
        formulation = formulation,
    )

    val studioEyebrow = eyebrowOverride ?: if (editingSchedule != null) "EDIT SCHEDULE" else "${formatPkChipLabel(selectedSpec).uppercase()} DRAFT"
    var edited by remember(editingSchedule?.id) { mutableStateOf<DoseSchedule?>(null) }
    fun save(draft: DoseSchedule) {
        submitted = true
        if (askReminders && DoseLoopPrefs.remindersAnswer(context) == null) onAnswerReminders(remindMe)
        onSaveSchedule(draft)
    }
    fun loss(draft: DoseSchedule) = editingSchedule?.let { LossQuestion.scheduleEdit(it, draft, formatConsumerCompoundName(selectedSpec.id, selectedSpec.name)) }
    AskBeforeLoss(edited?.let(::loss), onKeep = { edited = null }) {
        edited?.let(::save)
        edited = null
    }
    val saveLabel = if (editingSchedule != null) "Save changes" else "Save schedule draft"
    val amounts = rememberAmountQuestion(saveLabel)
    fun submit(review: Boolean) {
        val (draft, err) = try { buildDraft() } catch (_: IllegalArgumentException) {
            null to "Check the start time and step lengths."
        }
        errorText = err
        if (draft == null || submitted) return
        if (review) {
            reviewing = true
            return
        }
        amounts.beforeSaving(typedAmounts(draft, editingSchedule, selectedSpec)) {
            if (selectedId == selectedSpec.id && !converting && !submitted && buildDraft().first == draft) {
                if (loss(draft) != null) edited = draft else save(draft)
            }
        }
    }
    val onDow = baseDate?.dayOfWeek?.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.US)?.let { " on $it" }.orEmpty()
    val reminder = stringResource(R.string.doses_s_remind_first)
    val visible = remember(prioritized, query, recentCompoundIds, selectedId) {
        filterCompoundsForPicker(prioritized, query, recentCompoundIds, selectedSpec.id, maxResults = 8)
    }
    val rows = buildList<ProgramEditorRow> {
        add(Heading(studioEyebrow))
        if (reviewing) {
            add(Heading("Review"))
            add(Note(formatPkChipLabel(selectedSpec)))
            add(Note("${shape.label} · ${route.label} · ${formulation.label}"))
            add(Note(cadence.summaryAt(startTimeText, onDow)))
            if (shape == ProgramShape.OnOffCycle) add(Note("$onDaysText days on, $offDaysText days off"))
            if (shape == ProgramShape.NofOneTrial) add(Note("$washoutDaysText days washout before and after $activeDaysText active days"))
            shownSteps().forEach { row ->
                val days = if (blockTimed) "" else " · ${row.durationDaysText} days"
                add(Note("${row.dose.amountText} ${row.dose.unit.symbol}$days"))
            }
            add(Action("Edit draft", ProgramEditIntent.Edit))
        } else {
            add(Heading("SCHEDULE KIND"))
            add(Choices(ProgramShape.entries.map {
                ProgramOption(it.label, ProgramEditIntent.Kind(it.name), it == shape)
            }))
            if (editingSchedule == null) {
                add(Field(ProgramField.Search, "Search compounds", query))
                if (visible.isEmpty()) add(Note("No matching compounds."))
                add(Choices(visible.map {
                    ProgramOption(formatPkChipLabel(it), ProgramEditIntent.Compound(it.id), it.id == selectedId)
                }))
                if (existingScheduleCompoundIds.any { it.equals(selectedSpec.id, true) }) {
                    add(Note("An active schedule already exists for ${formatPkChipLabel(selectedSpec)}. Saving will add another schedule.", true))
                }
            } else add(Note(formatPkChipLabel(selectedSpec)))
            add(Heading("Route"))
            add(Action(route.label, ProgramEditIntent.ChooseRoute))
            if (choosingRoute) add(Choices(Route.entries.map {
                ProgramOption(it.label, ProgramEditIntent.Route(it.name), it == route)
            }))
            add(Choices(Formulation.entries.map {
                ProgramOption(it.label, ProgramEditIntent.Formulation(it.name), it == formulation)
            }))
            add(Choices(StudioCadence.entries.map {
                ProgramOption(it.choiceLabel, ProgramEditIntent.Cadence(it.name), it == cadence)
            }))
            add(Field(ProgramField.StartTime, "START TIME (HH:mm)", startTimeText))
            add(Note(cadence.summaryAt(startTimeText, onDow)))
            if (shape == ProgramShape.OnOffCycle) {
                add(Field(ProgramField.OnDays, "On days", onDaysText))
                add(Field(ProgramField.OffDays, "Off days", offDaysText))
            }
            if (shape == ProgramShape.NofOneTrial) {
                add(Field(ProgramField.WashoutDays, "Washout days", washoutDaysText))
                add(Field(ProgramField.ActiveDays, "Active days", activeDaysText))
            }
            add(Heading("STEPS"))
            progressBadge?.let { add(Note(it)) }
            val units = DoseUnit.entries.filter { it.family == selectedSpec.unitFamily }
            shownSteps().forEachIndexed { index, row ->
                val current = if (index == activeStepIndex) " · Current" else ""
                add(Field(ProgramField.Amount(index), "Step ${index + 1} · ${row.dose.unit.symbol}$current", row.dose.amountText))
                if (units.size > 1) add(Choices(units.map {
                    ProgramOption(it.symbol, ProgramEditIntent.UnitOfMeasure(index, it.name), it == row.dose.unit)
                }))
                if (!blockTimed) {
                    add(Field(ProgramField.Duration(index), "Days", row.durationDaysText))
                    if (stepRows.size > 1) add(Action("Remove step ${index + 1}", ProgramEditIntent.RemoveStep(index)))
                }
            }
            if (!blockTimed) add(Action("+ Add step", ProgramEditIntent.AddStep))
            if (shape == ProgramShape.SteppedTitration) add(Note(confirmationGuardFootnote
                ?: "Advancing waits for actual confirmed doses. Reference cadence — follow prescriber instructions."))
            add(Action("Review", ProgramEditIntent.Review))
        }
        errorText?.let { add(Note(it, true)) }
        if (askReminders) add(Reminder(reminder, remindMe))
        add(Action(saveLabel, ProgramEditIntent.Save, primary = true))
        add(Action("Cancel", ProgramEditIntent.Cancel))
    }
    ProgramEditorPage(ProgramEditorRead(editingSchedule?.id, rows, submitted || converting)) { event ->
        if (submitted || converting) return@ProgramEditorPage
        errorText = null
        when (event) {
            is ProgramEditIntent.Type -> when (val field = event.field) {
                ProgramField.Search -> query = event.text
                ProgramField.StartTime -> startTimeText = event.text
                ProgramField.OnDays -> onDaysText = event.text
                ProgramField.OffDays -> offDaysText = event.text
                ProgramField.WashoutDays -> washoutDaysText = event.text
                ProgramField.ActiveDays -> activeDaysText = event.text
                is ProgramField.Amount -> stepRows[field.step].let { row ->
                    stepRows[field.step] = row.copy(dose = row.dose.copy(amountText = event.text.replace(',', '.')))
                }
                is ProgramField.Duration -> stepRows[field.step] = stepRows[field.step].copy(durationDaysText = event.text)
            }
            is ProgramEditIntent.Compound -> { selectedId = event.id; query = "" }
            is ProgramEditIntent.Cadence -> cadence = StudioCadence.valueOf(event.code)
            is ProgramEditIntent.Kind -> shape = ProgramShape.valueOf(event.code)
            is ProgramEditIntent.Route -> { route = Route.valueOf(event.code); choosingRoute = false }
            is ProgramEditIntent.Formulation -> formulation = Formulation.valueOf(event.code)
            is ProgramEditIntent.Remind -> remindMe = event.enabled
            is ProgramEditIntent.RemoveStep -> {
                if (stepRows.size > 1) stepRows.removeAt(event.step)
            }
            is ProgramEditIntent.UnitOfMeasure -> {
                val row = stepRows[event.step]
                converting = true
                scope.launch {
                    try {
                        val changed = CoreDoseRules.changeUnit(row.dose, DoseUnit.valueOf(event.code))
                        if (stepRows.getOrNull(event.step) == row) stepRows[event.step] = row.copy(dose = changed)
                    } finally {
                        converting = false
                    }
                }
            }
            ProgramEditIntent.ChooseRoute -> choosingRoute = !choosingRoute
            ProgramEditIntent.AddStep -> stepRows.add(stepRows.last())
            ProgramEditIntent.Review -> submit(review = true)
            ProgramEditIntent.Edit -> reviewing = false
            ProgramEditIntent.Save -> submit(review = false)
            ProgramEditIntent.Cancel -> onDismiss()
        }
    }
}

@Composable
internal fun CompoundCatalogSelector(
    allCompounds: List<PkCompoundSpec>,
    selectedCompoundId: String,
    recentCompoundIds: Set<String>,
    onSelect: (PkCompoundSpec) -> Unit,
) {
    val colors = GooseTheme.colors
    var query by remember { mutableStateOf("") }
    val visibleCompounds = remember(allCompounds, query, recentCompoundIds, selectedCompoundId) {
        filterCompoundsForPicker(allCompounds, query, recentCompoundIds, selectedCompoundId, maxResults = 8)
    }

    GooseSearchField(
        query = query,
        onQueryChange = { query = it },
        placeholder = "Search compounds",
        onClear = { query = "" },
    )
    Spacer(Modifier.height(GooseSpacing.S4))
    if (visibleCompounds.isEmpty()) {
        CoreText("No matching compounds for \"$query\".", size = 12, color = colors.contentSecondary)
    } else {
        CoreText("COMPOUND", size = 12, color = colors.coreMeta)
        visibleCompounds.forEach { spec ->
            key(spec.id) {
                val active = spec.id == selectedCompoundId
                GooseCoreNavRow(
                    title = formatPkChipLabel(spec),
                    subtitle = spec.defaultRoute.label,
                    leadingDotColor = GooseCompoundColors.forCompound(spec.id),
                    valueText = if (active) "Selected" else null,
                    chevron = false,
                    onClick = { onSelect(spec) },
                )
            }
        }
    }
}
