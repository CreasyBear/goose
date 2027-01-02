package com.noop.ui.biohack

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.refusal
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.DoseEvent
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.core.CoreBiohackException
import com.noop.ui.capture.formatCompactDecimal
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.Event
import com.noop.ui.designsystem.FieldSpec
import com.noop.ui.designsystem.GooseField
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.capture.CaptureTimeState
import com.noop.ui.capture.reconcileCaptureTimeZone
import com.noop.ui.capture.resolveCaptureTimeState
import com.noop.ui.capture.resolveStepperPreviewQuantity
import com.noop.biohack.logicalDayNow
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

// =================================================================================================
// Quick Capture's three zones: what they share, and the rules they keep
// =================================================================================================

internal const val CAPTURE_TAKEN_ROW_TAG = "capture_taken_row"

/**
 * What the three zones of one capture sheet share: the ruler's detent, whether the plot compares against the
 * baseline, whether the Taken controls are open (which gives Zone 1's plot up for its summary), and the time the
 * dose would be saved at.
 */
@Stable
internal class DoseCaptureZoneState(initialTimeState: CaptureTimeState, initialZone: ZoneId) {
    var zoneId by mutableStateOf(initialZone)
    var fineDetent by mutableStateOf(false)
    var compareBaseline by mutableStateOf(false)
    var timePickerOpen by mutableStateOf(false)
    var searchOpen by mutableStateOf(false)
    var timeState by mutableStateOf(initialTimeState)
}


/**
 * The time a capture opens with. On the present day opening means now. On a day already over there is no time until
 * one is deliberately set, so nothing is saved at the minute the sheet happened to open. An edit keeps its instant.
 */
internal fun initialCaptureTimeState(
    selectedDate: LocalDate,
    today: LocalDate,
    defaultEpochSec: Long,
    zone: ZoneId,
    deliberate: Boolean,
): CaptureTimeState =
    if (deliberate || selectedDate == today) {
        CaptureTimeState.Resolved(Instant.ofEpochSecond(defaultEpochSec), zone)
    } else {
        CaptureTimeState.Unselected(selectedDate, zone)
    }

/**
 * Why Log is refused, in the wearer's words, or null when the time may be saved. A wall time that a clock change
 * skipped is refused, one that happens twice waits for a choice, a time picked in another time zone waits to be
 * confirmed, and nothing is logged ahead of now.
 */
internal fun captureTimeBlockReason(
    state: CaptureTimeState,
    zone: ZoneId,
    nowEpochSec: Long,
    formatTime: (LocalTime) -> String,
): String? = when (val current = reconcileCaptureTimeZone(state, zone)) {
    is CaptureTimeState.Unselected -> "Set a time for this day"
    is CaptureTimeState.Gap -> formatTime(current.localDateTime.toLocalTime()) + " was skipped by a clock change"
    is CaptureTimeState.Repeated -> formatTime(current.localDateTime.toLocalTime()) + " happens twice: choose first or second"
    is CaptureTimeState.Stale -> "Time zone changed: confirm the time"
    is CaptureTimeState.Resolved -> if (current.instant.epochSecond > nowEpochSec + 60L) "That time is still ahead" else null
}

/** The form's amount as the engine and the Log bar read it. */
internal data class DoseFormValues(
    val parsedAmount: Double?,
    val effectiveQuantity: DoseQuantity,
    val overrideHalfLifeHours: Double?,
    val injectable: Boolean,
)

/** Why the typed amount cannot be saved, or null when it can. A decimal comma is a number. */
internal fun doseAmountProblem(amountText: String, doseUnknown: Boolean): String? {
    if (doseUnknown) return null
    val typed = amountText.trim()
    if (typed.isEmpty()) return GooseFormatter.refusal("noAmount")
    val value = typed.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
    return if (value == null) GooseFormatter.refusal("amountNotPositive") else null
}

/** The reasons about the time. The sheet has a line of its own for them ([captureTimeBlockReason]). */
private val TIME_REASONS = setOf("futureTime", "skippedTime", "repeatedTime")

/**
 * The first of a preview's [blockers] in the formatter's one sentence, or null when only the time is wrong. A preview sends no names, so
 * the sheet gives the [vial]'s own. [compound] stands in front where the page does not say which dose it is about, and is null where it
 * does. [unitFits] is false when the unit is wrong for the compound, whatever the vial.
 */
internal fun doseBlockerProblem(blockers: List<String>, compound: String?, vial: String?, unitFits: Boolean = true): String? =
    blockers.firstOrNull { it !in TIME_REASONS }?.let { reason ->
        named(compound, GooseFormatter.refusal(reason, vial.takeIf { unitFits || reason != "unitMismatch" }))
    }

private fun named(compound: String?, words: String): String = if (compound == null) words else "$compound: $words"

/**
 * Why the core refused a save, `Semaglutide: Vial A was closed before this dose`, or null when it failed for another reason. [nameVial]
 * gives a vial's name by its id where the caller knows the others it could be mistaken for, and [nameOf] a compound's.
 */
internal fun refusedWords(error: Throwable, nameVial: (String) -> String? = { null }, nameOf: (String) -> String? = { null }): String? {
    val refusal = generateSequence(error) { it.cause }.take(8).filterIsInstance<CoreBiohackException>().firstNotNullOfOrNull { it.refusal }
        ?: return null
    val id = refusal.compoundId.orEmpty()
    val name = refusal.compoundName?.takeIf { it.isNotBlank() && !it.equals(id, ignoreCase = true) }
        ?: nameOf(id) ?: ClinicalCatalog.findByIdOrAlias(id)?.name
    val vial = refusal.lotId?.let { nameVial(it) ?: refusal.lotLabel?.ifBlank { null } ?: "The vial" }
    return named(name, GooseFormatter.refusal(refusal.reason, vial, mixed = refusal.lotDayIso?.let(java.time.LocalDate::parse)))
}

/**
 * [refusedWords] for a page that says it in one line. [several] is a save of more than one dose, which is stored whole or not at all.
 */
internal fun doseNotSaved(
    error: Throwable, several: Boolean = false, nameVial: (String) -> String? = { null }, nameOf: (String) -> String? = { null },
): String? = refusedWords(error, nameVial, nameOf)?.let { (if (several) "Nothing was saved. " else "Not saved. ") + it + "." }

/** What to ask before an amount far above the usual is saved, or null when there is nothing to ask. */
internal fun largeAmountQuestion(check: com.noop.core.CoreDoseRules.AmountCheck?): String? {
    if (check?.isLarge != true) return null
    val times = check.multiple ?: return null
    val usual = DoseQuantity(check.usualAmount ?: return null, DoseUnit.valueOf((check.usualUnit ?: return null).name))
    return "That is ${formatCompactDecimal(times, 0)} times your usual ${usual.formatLogged()}. Log it?"
}

/** The amounts of a compound the wearer logged lately, which the core weighs a new one against. */
internal fun recentAmounts(compoundId: String, doses: List<DoseEvent>): List<DoseQuantity> =
    doses.filter { it.compoundId.equals(compoundId, ignoreCase = true) && !it.doseUnknown && it.doseAmount > 0.0 }
        .map { DoseQuantity(it.doseAmount, it.doseUnit) }

/**
 * The dose on the form plus what the tray already draws, in the form's unit: from the vial [lotId] when one is picked, else
 * from any vial of the compound.
 */
internal fun drawWithTray(quantity: DoseQuantity, compoundId: String, staged: List<StagedIntakeItem>, lotId: String? = null): DoseQuantity =
    staged.filterIsInstance<StagedIntakeItem.Dose>()
        .filter { it.lotId != null && (lotId == null || it.lotId == lotId) && !it.doseUnknown && it.compoundSpec.id.equals(compoundId, ignoreCase = true) && it.quantity.family == quantity.family }
        .fold(quantity) { total, dose -> total + dose.totalQuantity }

internal fun resolveDoseFormValues(controller: DoseLoggerController): DoseFormValues {
    val (parsed, effective) = resolveStepperPreviewQuantity(controller.amountText, controller.unit)
    return DoseFormValues(
        parsedAmount = parsed,
        effectiveQuantity = effective,
        overrideHalfLifeHours = controller.overrideHalfLifeText.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.05..1_000.0 },
        injectable = isInjectableOrVialCompound(controller.selectedSpec, controller.loaded.savedPresets),
    )
}

@Composable
internal fun rememberDoseCaptureZones(
    selectedDate: LocalDate,
    zone: ZoneId,
    initialEpochSec: Long,
    editing: Boolean,
    requireTime: Boolean = false,
): DoseCaptureZoneState {
    val saver = listSaver<DoseCaptureZoneState, String>(
        save = { zones ->
            val state = zones.timeState
            val picked = (state as? CaptureTimeState.Stale)?.previousState ?: state
            val time = when (picked) {
                is CaptureTimeState.Unselected -> listOf("date", picked.selectedDate.toString(), picked.zoneId.id)
                is CaptureTimeState.Resolved -> listOf("instant", picked.instant.toString(), picked.zoneId.id)
                is CaptureTimeState.Gap -> listOf("wall", picked.localDateTime.toString(), picked.zoneId.id)
                is CaptureTimeState.Repeated -> listOf("wall", picked.localDateTime.toString(), picked.zoneId.id)
                is CaptureTimeState.Stale -> error("A stale time must wrap its original choice")
            }
            time + listOf((state as? CaptureTimeState.Stale)?.currentZoneId?.id.orEmpty())
        },
        restore = { saved ->
            val sourceZone = ZoneId.of(saved[2])
            val picked = when (saved[0]) {
                "date" -> CaptureTimeState.Unselected(LocalDate.parse(saved[1]), sourceZone)
                "instant" -> CaptureTimeState.Resolved(Instant.parse(saved[1]), sourceZone)
                else -> LocalDateTime.parse(saved[1]).let {
                    resolveCaptureTimeState(it.toLocalDate(), it.toLocalTime(), sourceZone)
                }
            }
            val previouslyStaleIn = saved[3].takeIf { it.isNotEmpty() }?.let(ZoneId::of)
            val state = if (previouslyStaleIn == null) picked
            else CaptureTimeState.Stale(sourceZone, previouslyStaleIn, picked)
            DoseCaptureZoneState(reconcileCaptureTimeZone(state, zone), zone)
        },
    )
    val zones = rememberSaveable(selectedDate, editing, requireTime, saver = saver) {
        val initial = if (requireTime) CaptureTimeState.Unselected(selectedDate, zone)
            else initialCaptureTimeState(selectedDate, logicalDayNow(), initialEpochSec, zone, editing)
        DoseCaptureZoneState(initial, zone)
    }
    SideEffect {
        zones.zoneId = zone
        zones.timeState = reconcileCaptureTimeZone(zones.timeState, zone)
    }
    return zones
}


internal fun buildStagedDose(controller: DoseLoggerController, form: DoseFormValues): StagedIntakeItem.Dose {
    val spec = controller.selectedSpec
    val slot = controller.slot
    return StagedIntakeItem.Dose(
        key = slot?.slotKey ?: "dose:manual:${spec.id}:${controller.route.name}",
        scheduleId = slot?.scheduleId,
        scheduleSlotKey = slot?.slotKey,
        programId = slot?.programId?.ifBlank { null },
        scheduleStepIndex = slot?.scheduleStepIndex,
        occurrenceId = controller.immediateOccurrenceId,
        compoundSpec = spec,
        label = controller.selectedAlias ?: formatPkChipLabel(spec),
        enteredName = controller.selectedAlias,
        quantity = DoseQuantity(if (controller.doseUnknown) 0.0 else (form.parsedAmount ?: 0.0), controller.unit),
        route = controller.route,
        formulation = controller.formulation,
        fedState = controller.fedState,
        doseUnknown = controller.doseUnknown,
        note = controller.noteText,
        overrideHalfLifeHours = form.overrideHalfLifeHours,
        isInjectableOrVial = form.injectable,
        injectionSite = controller.selectedSiteCode,
        injectionSiteSource = controller.selectedSiteSource,
        lotId = controller.selectedLotId,
        presetId = controller.dosePresetId,
    )
}


/** Excludes upcoming future schedules ("Next in …") so only genuinely due doses appear under Scheduled. */
internal fun filterDueSchedules(
    dueSchedules: List<PkScheduledDoseSuggestion>,
): List<PkScheduledDoseSuggestion> =
    dueSchedules.filter { it.isDue && !it.dueLabel.trim().startsWith("Next ", ignoreCase = true) }

internal class DoseDeckActions(
    val saveDose: (DoseEvent) -> Unit = {},
    val deleteDose: (String) -> Unit = {},
    val journalOnly: (() -> Unit)? = null,
    /** The store has a program, a compound or a half-life that was set on the sheet. */
    val saved: () -> Unit = {},
)

@Composable
internal fun CaptureAction(
    id: String,
    label: String,
    kind: PillSpec.Kind = PillSpec.Kind.Glass,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    GoosePill(PillSpec(kind, listOf(Action(id, label, enabled)))) { onClick() }
}

@Composable
internal fun CaptureInput(
    id: String,
    label: String,
    value: String,
    unit: String? = null,
    kind: FieldSpec.Kind = FieldSpec.Kind.Text,
    showClear: Boolean = true,
    onEdit: (String) -> Unit,
) {
    GooseField(FieldSpec(id, kind, value, label, unit), Modifier, showClear = showClear) {
        val edit = it.command as? Event.Command.Edit
        if (edit != null) onEdit(edit.text)
    }
}

@Composable
internal fun CaptureEntry(title: String, subtitle: String? = null, enabled: Boolean = true, onClick: (() -> Unit)? = null) {
    val actionId = rememberSaveable { java.util.UUID.randomUUID().toString() }
    GooseRow(
        RowSpec(
            RowSpec.Mode.Standard,
            title = title,
            subtitle = subtitle,
            accessory = if (onClick != null && enabled) RowSpec.Accessory.Chevron else RowSpec.Accessory.None,
            action = onClick?.let { Action(actionId, title, enabled = enabled) },
        ),
        {},
        {},
    ) { if (enabled) onClick?.invoke() }
}

@Composable
internal fun CaptureFormInput(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String? = null,
    suffix: String? = null,
    showClear: Boolean = true,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    barcode: Boolean = false,
) {
    val title = label ?: placeholder.orEmpty()
    val kind = when {
        barcode -> FieldSpec.Kind.Barcode
        keyboardOptions.keyboardType == KeyboardType.Decimal || keyboardOptions.keyboardType == KeyboardType.Number -> FieldSpec.Kind.Numeric
        else -> FieldSpec.Kind.Text
    }
    val id = rememberSaveable { java.util.UUID.randomUUID().toString() }
    Box(modifier) { CaptureInput(id, title, value, suffix, kind, showClear = showClear, onEdit = onValueChange) }
}

@Composable
internal fun CapturePrimary(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val id = rememberSaveable { java.util.UUID.randomUUID().toString() }
    Box(modifier) { CaptureAction(id, text, PillSpec.Kind.Primary, enabled, onClick) }
}

@Composable
internal fun CaptureSecondary(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val id = rememberSaveable { java.util.UUID.randomUUID().toString() }
    Box(modifier) { CaptureAction(id, text, enabled = enabled, onClick = onClick) }
}

@Composable
internal fun CaptureDoor(text: String, onClick: (() -> Unit)?, modifier: Modifier = Modifier) {
    if (onClick == null) CoreText(text, modifier) else CaptureSecondary(text, onClick, modifier)
}

@Composable
internal fun <T> CaptureChoices(items: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit) {
    if (items.isEmpty()) return
    val selectedIndex = items.indexOfFirst { it.first == selected }
    GoosePill(
        PillSpec(
            PillSpec.Kind.Segmented,
            items.mapIndexed { i, (_, label) -> Action(i.toString(), label) },
            selectedIndex.toString(),
        ),
    ) { event ->
        event.id.toIntOrNull()?.let(items::getOrNull)?.let { onSelect(it.first) }
    }
}

@Composable
internal fun CaptureToggle(title: String, subtitle: String?, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    val id = rememberSaveable { java.util.UUID.randomUUID().toString() }
    GooseRow(
        RowSpec(
            RowSpec.Mode.Standard,
            title,
            subtitle,
            accessory = RowSpec.Accessory.Switch(checked, Action(id, title)),
        ),
        {},
        {},
    ) { onCheckedChange(!checked) }
}

internal fun formatConciseUsualCompoundName(compoundId: String, rawLabel: String): String {
    val cleaned = rawLabel.trim()
    val clinicalId = ClinicalCatalog.findByIdOrAlias(compoundId)?.compoundId
    return when {
        clinicalId == ClinicalCatalog.MAGNESIUM_GLYCINATE.compoundId ||
            cleaned.startsWith("Magnesium Glycinate", ignoreCase = true) ||
            cleaned.startsWith("Magnesium Bisglycinate", ignoreCase = true) -> "Mg Glycinate"
        clinicalId == ClinicalCatalog.CREATINE_MONOHYDRATE.compoundId ||
            cleaned.startsWith("Creatine Monohydrate", ignoreCase = true) -> "Creatine"
        else -> cleaned
    }
}

internal class CaptureTimingSignpost(
    private val clockNanos: () -> Long = System::nanoTime,
    private val sink: (name: String, durationMs: Long) -> Unit = { name, ms -> android.util.Log.i(TAG, "$name ${ms}ms") },
) {
    private var openedAtNanos: Long? = null
    private var owner: Any? = null

    var lastOpenToCommittedMs: Long? = null
        private set

    val isOpen: Boolean
        @Synchronized get() = openedAtNanos != null

    @Synchronized
    fun open(owner: Any) {
        if (openedAtNanos != null) return
        openedAtNanos = clockNanos()
        this.owner = owner
    }

    @Synchronized
    fun committed(): Long? {
        val start = openedAtNanos ?: return null
        val durationMs = ((clockNanos() - start) / 1_000_000L).coerceAtLeast(0L)
        openedAtNanos = null
        owner = null
        lastOpenToCommittedMs = durationMs
        sink(OPEN_TO_COMMITTED, durationMs)
        return durationMs
    }

    @Synchronized
    fun abandon(owner: Any) {
        if (this.owner === owner) {
            openedAtNanos = null
            this.owner = null
        }
    }

    companion object {
        const val OPEN_TO_COMMITTED = "capture.open -> committed"
        private const val TAG = "GooseSignpost"
        val shared = CaptureTimingSignpost()
    }
}
