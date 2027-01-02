package com.noop.ui.biohack

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntRect
import com.noop.NoopApplication
import com.noop.ProcessWriterAdmission
import com.noop.biohack.AdjustedInterferometerEffect
import com.noop.biohack.BiohackStore
import com.noop.biohack.DoseEvent
import com.noop.biohack.DueVial
import com.noop.biohack.MetricPolarity
import com.noop.biohack.SaidRefusal
import com.noop.biohack.format.GooseDraw
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseSavedDose
import com.noop.biohack.format.beforeEdit
import com.noop.biohack.format.discardEdit
import com.noop.biohack.format.feltStrength
import com.noop.biohack.format.forDose
import com.noop.biohack.format.hasExpired
import com.noop.biohack.format.lastDay
import com.noop.biohack.format.readout
import com.noop.biohack.format.routeAndSite
import com.noop.biohack.format.saveStrengthButton
import com.noop.biohack.format.savedNotice
import com.noop.biohack.format.timesUsual
import com.noop.biohack.format.tooLittleLeft
import com.noop.biohack.format.tookFromButton
import com.noop.biohack.format.useTimeButton
import com.noop.biohack.format.vialHasLeft
import com.noop.biohack.pk.DoseNoteMood
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSessionNote
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.UnitFamily
import com.noop.core.CoreBiohack
import com.noop.core.CoreBiohackException
import com.noop.core.CoreDoseRules
import com.noop.core.CoreGooseWire
import com.noop.core.isInjected
import com.noop.core.runCatchingCancellable
import com.noop.core.takesSite
import com.noop.data.InventoryLotDto
import com.noop.data.JournalStore
import com.noop.data.SiteRotationStatusDto
import com.noop.domain.GooseSessionClocks
import com.noop.domain.logicalDay
import com.noop.ui.LocalGooseNotices
import com.noop.ui.capture.exactAmountText
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseCapturePage
import com.noop.ui.designsystem.components.GooseCapturePane
import com.noop.ui.designsystem.components.GooseCard
import com.noop.ui.designsystem.components.GooseCompoundMark
import com.noop.ui.designsystem.components.GooseEmptyState
import com.noop.ui.designsystem.components.GooseField
import com.noop.ui.designsystem.components.GooseFieldKind
import com.noop.ui.designsystem.components.GooseFigure
import com.noop.ui.designsystem.components.GooseFigureSize
import com.noop.ui.designsystem.components.GooseHeader
import com.noop.ui.designsystem.components.GooseLibraryGroup
import com.noop.ui.designsystem.components.GooseLibraryPage
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseMark
import com.noop.ui.designsystem.components.GooseMenu
import com.noop.ui.designsystem.components.GooseMenuRow
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.designsystem.components.GooseRuler
import com.noop.ui.designsystem.components.GooseSection
import com.noop.ui.designsystem.components.GooseSheetButton
import com.noop.ui.designsystem.components.GooseSheetCompare
import com.noop.ui.designsystem.components.GooseSheetFooter
import com.noop.ui.designsystem.components.GooseSheetQuestion
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.designsystem.components.GooseSupporting
import com.noop.ui.designsystem.components.GooseText
import com.noop.ui.designsystem.components.GooseTimeChoice
import com.noop.ui.designsystem.components.GooseTimePicker
import com.noop.ui.designsystem.components.GooseTone
import com.noop.ui.designsystem.components.GooseToneDot
import com.noop.ui.designsystem.components.gooseMenuAnchor
import com.noop.ui.designsystem.field.InterferometerKde
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.journal.JournalDay
import com.noop.ui.journal.JournalDoses
import com.noop.ui.journal.JournalUndo
import com.noop.ui.recovery.RecoveryRead
import com.noop.ui.today.TodayDueLayout
import com.noop.ui.today.TodayLevels
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.UUID
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// The parts of a dose's page that are pages and sheets of their own: every dose of a compound, the edit of one, and how it felt. The twin
// of `DoseDetailSections.swift`. At the end, what other pages still ask of a dose.

// ---- Every dose of a compound ----

/** One dose under its date and time: how it was taken, where, and how much. It opens that dose. */
@Composable
internal fun DoseHistoryRow(dose: DoseEvent, zone: ZoneId, today: LocalDate, open: () -> Unit) = GooseListRow(
    title = GooseFormatter.doseDateTime(dose.takenAtEpochSec, zone, today, dose.utcOffsetSeconds),
    kind = GooseRowKind.Value(if (dose.unreadable != null) GooseShown.Missing(GooseMissing.NotLoaded) else GooseShown.Value(JournalDoses.amount(dose))),
    modifier = Modifier.testTag("doseDetail.dose.${dose.id}"), detail = GooseFormatter.routeAndSite(dose.recordedRoute, dose.injectionSite), open = open,
)

/** All doses of a compound: page type 5. A long list is in months, each with its year. */
@Composable
internal fun DoseHistoryPage(
    compoundId: String, name: String, zone: ZoneId, today: LocalDate, revision: String, back: () -> Unit, open: (DoseEvent) -> Unit,
) {
    val context = LocalContext.current
    var tries by remember { mutableIntStateOf(0) }
    var all by remember(compoundId) { mutableStateOf<RecoveryRead<List<DoseEvent>>>(RecoveryRead.Loading) }
    LaunchedEffect(compoundId, revision, tries) {
        all = RecoveryRead.of {
            JournalStore.biohackStoreOrShut(context).listAllDoses().filter { TodayLevels.canonical(it.compoundId) == TodayLevels.canonical(compoundId) }
                .sortedWith(JournalDoses.LATEST_FIRST)
        }
    }
    val months = remember(all, zone) { all.answer.orEmpty().groupBy { YearMonth.from(Instant.ofEpochSecond(it.takenAtEpochSec).atZone(it.captureZoneOr(zone))) } }
    GooseLibraryPage(
        header = GooseHeader(title = name, titleShrinks = true, back = GooseAction("Back", run = back)),
        groups = months.entries.sortedByDescending { it.key }.map { (month, doses) ->
            GooseLibraryGroup(title = GooseFormatter.month(month.year, month.monthValue), items = doses)
        },
        key = { it.id }, modifier = Modifier.testTag("screen.previousDoses"),
        card = {
            if (all is RecoveryRead.NotLoaded) GooseCard(
                title = "The doses did not load", lines = listOf("Goose could not read them from the phone. They are still there."),
                buttons = listOf(GooseSheetButton(GooseAction("Try again") { tries++ }, GooseButtonKind.Main)),
            )
        },
        empty = { if (all is RecoveryRead.Done) GooseEmptyState("No doses logged", "What you log of it shows here.") },
    ) { dose -> DoseHistoryRow(dose, zone, today) { open(dose) } }
}

// ---- A draw ----

/** What a dose is from each vial that can give it. The units, the volume and the strength are the core's. */
internal object DoseDrawing {
    suspend fun usable(context: Context, compoundId: String, quantity: DoseQuantity, route: Route, at: Long, zone: ZoneId): List<DueVial> =
        CoreBiohack.usableLots(
            CoreBiohack.UsableLotsArgs(
                dbPath = CoreBiohack.defaultDbPath(context.applicationContext ?: context), zone = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(at)),
                nowEpochSec = GooseSessionClocks.current().nowSec(), compoundId = compoundId, amount = quantity.amount, unit = quantity.unit, route = route, atEpochSec = at,
            ),
        ).usableLots.map { DueVial(it) }

    /** The same for a dose that is stored. Nothing for one without a vial, without a recorded route or without an amount. */
    suspend fun usable(context: Context, compoundId: String, dose: DoseEvent, zone: ZoneId): List<DueVial> {
        val recordedRoute = dose.recordedRoute ?: return emptyList()
        return if (dose.lotId == null || dose.doseUnknown || dose.doseAmount <= 0) emptyList()
        else usable(context, compoundId, DoseQuantity(dose.doseAmount, dose.doseUnit), recordedRoute, dose.takenAtEpochSec, dose.captureZoneOr(zone))
    }
}

// ---- Edit ----

/** What the form holds. Every field starts with what is stored. */
@Immutable
internal data class DoseEdit(
    val entry: CoreDoseRules.DoseEntry,
    val isUnknown: Boolean,
    val route: Route?,
    val site: String?,
    val lotId: String?,
    /** The preset of the vial that was picked here. */
    val presetId: String?,
    val takenAt: Long,
    val note: String,
    /** The half-life of this one dose, in hours as typed. Empty for the compound's own. */
    val halfLife: String,
    val journalQuantity: com.noop.biohack.JournalQuantity? = null,
) {
    /** A decimal comma is a number. */
    val quantity: DoseQuantity?
        get() {
            if (isUnknown) return null
            val digits = entry.amountText.trim().replace(',', '.')
            // Pasted exponents and signs are accepted by Double but cannot be shown by the amount field.
            if (digits.any { it !in '0'..'9' && it != '.' }) return null
            return entry.copy(amountText = digits).quantity
        }

    val missing: String? get() = when {
        !isUnknown && quantity == null -> "Enter an amount"
        halfLifeIsWrong -> "Enter the half-life"
        else -> null
    }

    /** A choice of numeric unit starts a replacement. The recorded words cannot supply its digits. */
    fun chooseUnit(other: CoreDoseRules.DoseEntry): DoseEdit {
        val blank = journalQuantity != null || !GooseFormatter.takesDigits(other.amountText, before = "")
        return copy(entry = if (blank) other.copy(amountText = "") else other, isUnknown = false, journalQuantity = null)
    }

    fun keepAmount(original: DoseEdit): DoseEdit = copy(
        entry = original.entry, isUnknown = original.isUnknown, journalQuantity = original.journalQuantity,
        lotId = original.lotId, presetId = original.presetId,
    )

    val readout: GooseReadout
        get() = if (isUnknown) {
            journalQuantity?.readout ?: GooseFormatter.amount(null as Double?, null)
        } else GooseFormatter.amount(entry.amountText, entry.unit)

    fun paneLine(name: String): String = GooseFormatter.forDose(readout, name)
    fun savedNotice(name: String): String = GooseFormatter.savedNotice(GooseFormatter.dose(readout, name))

    fun summary(name: String, draw: GooseDraw?, vialExpired: Boolean): GooseSavedDose =
        GooseSavedDose(readout, name, route, site.takeIf { route?.takesSite == true }, draw, vialExpired)

    val isDrawn: Boolean get() = route?.isInjected == true

    /** The hours typed for this dose, or null for the compound's own. */
    val ownHalfLife: Double? get() = halfLife.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }

    /** Something is typed that is no number above zero. */
    val halfLifeIsWrong: Boolean get() = halfLife.isNotBlank() && ownHalfLife == null

    /** Called inside the writer admission for the editor that opened [source]. */
    fun saveTo(store: BiohackStore, source: DoseEvent, zone: ZoneId, takenFromVial: Boolean): String? {
        missing?.let { throw SaidRefusal(it) }
        // The store stamps edits at whole seconds. Two changes in that second still have distinct IDs.
        val before = runCatchingCancellable {
            store.undoable(GooseSessionClocks.current().nowMs()).mapTo(hashSetOf()) { it.id }
        }.getOrNull()
        if (source.unreadable != null || store.getDoseById(source.id) != source) {
            throw SaidRefusal("This dose changed. Open it again")
        }
        store.updateDose(over(source, zone), takenFromVial)
        // An unavailable or ambiguous receipt must not prompt a second write or pick a different edit.
        if (before == null) return null
        return runCatchingCancellable {
            store.undoable(GooseSessionClocks.current().nowMs()).singleOrNull { it.kind == "dose.changed" && it.id !in before }?.id
        }.getOrNull()
    }

    /** A changed time uses this phone's zone. An unchanged time keeps the original capture offset. */
    fun movesDay(source: DoseEvent, zone: ZoneId): Boolean =
        takenAt != source.takenAtEpochSec && doseDay(source, zone) != logicalDay(Instant.ofEpochSecond(takenAt).atZone(zone))

    /** The form over the stored dose. What the form does not show stays as it is. */
    fun over(dose: DoseEvent, zone: ZoneId): DoseEvent {
        val typed = quantity
        val isAnotherTime = takenAt != dose.takenAtEpochSec
        val nextOffset = if (isAnotherTime) zone.rules.getOffset(Instant.ofEpochSecond(takenAt)).totalSeconds else dose.utcOffsetSeconds
        val withAmount = when {
            typed != null -> dose.copy(
                doseAmount = typed.amount, doseUnit = typed.unit, doseUnknown = false,
                doseMg = if (typed.family == UnitFamily.MASS) typed.toCanonical() else 0.0,
                journalQuantity = null,
            )
            dose.doseUnknown -> dose
            else -> dose.copy(doseAmount = 0.0, doseMg = 0.0, doseUnknown = true)
        }
        val chosenRoute = route
        if (chosenRoute == null) {
            return withAmount.copy(
                takenAtEpochSec = takenAt,
                utcOffsetSeconds = nextOffset,
                note = note.trim(),
                overrideHalfLifeHours = ownHalfLife,
            )
        }
        val place = site.takeIf { chosenRoute.takesSite }
        val lot = lotId.takeIf { chosenRoute.isInjected }
        val isAnotherLot = lot != dose.lotId
        return withAmount.withRecordedRoute(chosenRoute).copy(
            injectionSite = place,
            injectionSiteSource = if (place == dose.injectionSite) dose.injectionSiteSource else place?.let { "userPicked" },
            // Another vial brings its own preset.
            lotId = lot, presetId = if (isAnotherLot) presetId.takeIf { lot != null } else dose.presetId,
            takenAtEpochSec = takenAt,
            // Another time is one on this phone's clock.
            utcOffsetSeconds = nextOffset,
            note = note.trim(),
            overrideHalfLifeHours = ownHalfLife,
        )
    }

    companion object {
        fun of(dose: DoseEvent, usual: DoseUnit?): DoseEdit = DoseEdit(
            // A dose with no amount is stored with a unit that nobody chose.
            entry = if (dose.doseUnknown) CoreDoseRules.DoseEntry("", usual ?: dose.doseUnit)
            else CoreDoseRules.DoseEntry(exactAmountText(dose.doseAmount), dose.doseUnit),
            isUnknown = dose.doseUnknown, route = dose.recordedRoute, site = dose.injectionSite, lotId = dose.lotId, presetId = dose.presetId,
            takenAt = dose.takenAtEpochSec, note = dose.note, halfLife = dose.overrideHalfLifeHours?.let(::exactAmountText).orEmpty(),
            journalQuantity = dose.journalQuantity,
        )
    }
}

/** The steps of the ruler for one dose, from the dose itself: a button moves by about a fifth of it. */
internal object DoseRulerScale {
    fun step(amount: Double): Double {
        if (!amount.isFinite() || amount <= 0) return 1.0
        val goal = amount / 5
        val power = 10.0.pow(floor(log10(goal)))
        // The nearest of 1, 2.5 and 5 times a power of ten.
        return listOf(1.0, 2.5, 5.0, 10.0).map { it * power }.minByOrNull { abs(ln(it / goal)) } ?: power
    }
}

private enum class EditPane { Route, Site, Vial, Taken, Note }

private const val UNKNOWN = "unknown"

private const val EXPIRED = "expiredLot"

/** The two reasons that a yes to "Was it taken from this vial?" answers (Swift `DoseRefusal.Reason.asksIfTaken`). The core names no others. */
private val ASKS_IF_TAKEN = setOf(EXPIRED, "lotTooSmall")

/**
 * Edit dose: page type 4, without the kind, the recent items and the plot. The amount and its draw, what was there before, then the rows in
 * the order of the saved sentence, each with its pane. Nothing is written before "Save changes", and closing with changes asks.
 * When the core says that the vial had expired or has too little, the sheet asks whether the dose was taken from it, and saves on a yes.
 */
@Composable
internal fun DoseEditSheet(
    dose: DoseEvent, name: String, day: JournalDay, stored: DoseReads, history: List<DoseEvent>, now: Long, today: LocalDate, close: () -> Unit,
    onMove: (String?) -> Unit,
) {
    val context = LocalContext.current
    val notices = LocalGooseNotices.current
    val zone = day.zone
    val source = remember(dose.id) { dose }
    val writer = NoopApplication.writerAdmissionOrNull(context)
    val generation = remember(source.id) { writer?.currentGeneration() }
    DoseEditForm(
        source, name, day.spec(source.compoundId), day.mark(source.compoundId), zone, stored, day.doses, now, today, close,
        offeredUnits = { lotId ->
            JournalStore.biohackStoreOrShut(context).doseUnits(source.compoundId, lotId).units.map { DoseUnit.valueOf(it.name) }
        },
    ) { submitted, takenFromVial ->
        if (writer == null || generation == null) throw SaidRefusal("Open the dose again")
        var operationId: String? = null
        val result = writer.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION, generation) {
            JournalStore.mutateBiohackStore(context) { operationId = submitted.saveTo(it, source, zone, takenFromVial) }
        }
        if (result !is ProcessWriterAdmission.AdmissionResult.Executed) throw SaidRefusal("The journal changed. Open the dose again")
        val moved = submitted.movesDay(source, zone)
        if (moved) onMove(source.id)
        val vial = DoseNotices.vial(context, submitted.lotId ?: source.lotId, zone)?.let { GooseFormatter.vialHasLeft(it.name, it.left, it.unit) }
        JournalUndo.announce(
            context, notices, zone, title = submitted.savedNotice(name), changes = listOfNotNull(vial),
            undone = { if (moved) onMove(null) },
        ) { it.id == operationId }
    }
}

@Composable
internal fun DoseEditForm(
    dose: DoseEvent, name: String, spec: PkCompoundSpec?, mark: GooseMark, zone: ZoneId, stored: DoseReads,
    recent: List<DoseEvent>, now: Long, today: LocalDate, close: () -> Unit,
    offeredUnits: (String?) -> List<DoseUnit>, commit: suspend (DoseEdit, Boolean) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val original = remember(dose.id) { DoseEdit.of(dose, spec?.defaultDose?.unit) }
    var edit by remember(dose.id) { mutableStateOf(original) }
    var pane by remember { mutableStateOf<EditPane?>(null) }
    var asksToClose by remember { mutableStateOf(false) }
    var large by remember { mutableStateOf<LargeAmount?>(null) }
    // The core counts too little in the vial, or its last day was over.
    var refusedVial by remember { mutableStateOf<CoreBiohack.DoseRefusalWire?>(null) }
    var typing by remember { mutableStateOf(false) }
    var choosesUnit by remember { mutableStateOf(false) }
    var figureFrame by remember { mutableStateOf(IntRect.Zero) }
    var picked by remember { mutableStateOf<GooseTimeChoice>(GooseTimeChoice.Empty) }
    var working by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }

    // The clock where the dose was taken. Another time is on this phone's.
    fun offsetAt(moment: Long) = dose.utcOffsetSeconds.takeIf { moment == original.takenAt }
    fun takenTime(moment: Long) = GooseFormatter.doseDateTime(moment, zone, today, offsetAt(moment))
    val offset = offsetAt(edit.takenAt)
    val doseZone = if (offset == null) zone else dose.captureZoneOr(zone)
    val words = original.journalQuantity
    val replacing = words != null && !edit.isUnknown

    // What the core says each vial can give of the dose as it stands on the form.
    val asked = edit.quantity ?: original.quantity ?: spec?.defaultDose?.takeIf { words == null && it.amount > 0 }
    var usable by remember(asked, edit.route, edit.takenAt) { mutableStateOf<List<DueVial>?>(null) }
    LaunchedEffect(asked, edit.route, edit.takenAt) {
        val chosenRoute = edit.route
        usable = if (asked == null || chosenRoute == null || !chosenRoute.isInjected) emptyList()
        else RecoveryRead.of { DoseDrawing.usable(context, dose.compoundId, asked, chosenRoute, edit.takenAt, doseZone) }.answer
    }
    var sites by remember { mutableStateOf<SiteRotationStatusDto?>(null) }
    LaunchedEffect(edit.route, edit.takenAt) {
        val chosenRoute = edit.route
        sites = if (chosenRoute != null && chosenRoute.takesSite) RecoveryRead.of { DoseSites.status(context, chosenRoute, edit.takenAt, zone) }.answer else null
    }
    // The units the core offers, each with the same dose in it. Null under a unit is a dose that has no amount there.
    var units by remember(choosesUnit, edit) { mutableStateOf<List<CoreDoseRules.DoseEntry>>(emptyList()) }
    LaunchedEffect(choosesUnit, edit) {
        if (!choosesUnit) return@LaunchedEffect
        val draft = edit
        val offered = RecoveryRead.of { offeredUnits(draft.lotId.takeIf { draft.isDrawn }) }.answer.orEmpty()
        if (draft.journalQuantity != null && offered.isEmpty()) {
            choosesUnit = false
            problem = "Could not load units. Try again."
            return@LaunchedEffect
        }
        val choices = if (draft.journalQuantity != null) offered else offered + draft.entry.unit
        val from = draft.entry.copy(amountText = draft.entry.amountText.replace(',', '.'))
        units = choices.distinct().map { unit ->
            if (draft.quantity == null) CoreDoseRules.DoseEntry("", unit) else CoreDoseRules.changeUnit(from, unit)
        }
    }

    fun lot(id: String?): InventoryLotDto? = stored.lots.firstOrNull { it.id == id }

    /** The dose of the form from the vial [id]. A vial that cannot give it has its name and no draw. */
    fun draw(id: String?): GooseDraw {
        val vials = usable.orEmpty()
        val own = vials.firstOrNull { it.lot.lotId == id }
        return when {
            own != null && edit.quantity != null -> TodayDueLayout.draw(own, vials)
            id != null && id == original.lotId && edit.quantity == original.quantity && stored.draw != null -> stored.draw
            else -> GooseFormatter.draw(units = null, milliliters = null, vial = lot(id)?.label, strength = lot(id)?.concentrationMgPerMl)
        }
    }
    val drawNow = draw(edit.lotId.takeIf { edit.isDrawn })

    // What the edit does to the vial. Another vial names both draws, and the same one says how much more or less it gives.
    val changeLine = when {
        edit.lotId != original.lotId && edit.isDrawn -> stored.draw?.let { GooseFormatter.drawChanged(it, drawNow, edit.readout) }
        edit.quantity == original.quantity -> null
        else -> {
            val after = usable?.firstOrNull { it.lot.lotId == original.lotId }?.lot?.drawAmount?.takeIf { edit.quantity != null && edit.isDrawn }
            val change = if (after == null || stored.drawAmount == null) 0.0 else after - stored.drawAmount
            val before = stored.draw ?: GooseFormatter.draw(units = null, milliliters = null, vial = null, strength = null)
            GooseFormatter.beforeEdit(original.readout, before, change, lot(original.lotId)?.let { DoseUnit.fromCode(it.unitLabel) } ?: DoseUnit.MG)
        }
    }
    // What the button waits for.
    val missing = edit.missing
    // Everything the button saves, in the core's order.
    val lines = if (missing != null) emptyList() else {
        val vial = lot(edit.lotId).takeIf { edit.isDrawn }
        val lastDay = vial?.lastDayIso?.let(LocalDate::parse)
        GooseFormatter.savedSentence(
            listOf(
                edit.summary(
                    name = name,
                    draw = drawNow.takeIf { vial != null },
                    vialExpired = lastDay != null && lastDay.isBefore(logicalDay(Instant.ofEpochSecond(edit.takenAt).atZone(doseZone))),
                ),
            ),
            takenAt = edit.takenAt, zone = zone, today = today, loggedOffsetSec = offset,
        )
    }

    fun save(confirmed: Boolean = false, takenFromVial: Boolean = false) {
        if (working || missing != null) return
        large = null
        refusedVial = null
        problem = null
        working = true
        val submitted = edit
        val typed = submitted.quantity
        scope.launch {
            try {
                if (!confirmed && typed != null && typed != original.quantity && spec != null) {
                    large = largeAmounts(listOf(WeighedDose(spec, typed, name)), recent.filter { it.id != dose.id }).firstOrNull()
                    if (edit != submitted) {
                        large = null
                        return@launch
                    }
                    if (large != null) return@launch
                }
                // A committed move can unmount the editor while the Undo notice is being prepared.
                withContext(NonCancellable) {
                    commit(submitted, takenFromVial)
                    close()
                }
            } catch (stopped: CancellationException) {
                throw stopped
            } catch (error: Exception) {
                val refusal = generateSequence<Throwable>(error) { it.cause }.take(8).filterIsInstance<CoreBiohackException>().firstNotNullOfOrNull { it.refusal }
                if (!takenFromVial && refusal != null && refusal.reason in ASKS_IF_TAKEN) refusedVial = refusal else problem = notSavedWords(error)
            } finally {
                working = false
            }
        }
    }

    val asking = large
    val refused = refusedVial
    val question = when {
        asksToClose -> GooseSheetQuestion(
            title = "Close without saving?", sentences = listOf(GooseFormatter.discardEdit(original.readout, lot(original.lotId)?.label)),
            buttons = listOf(
                GooseSheetButton(GooseAction("Discard changes", run = close), GooseButtonKind.Destructive),
                GooseSheetButton(GooseAction("Keep editing") { asksToClose = false }, GooseButtonKind.Main),
            ),
        )
        asking != null -> {
            val usual = GooseFormatter.amount(asking.usual.amount, asking.usual.unit)
            val typed = GooseFormatter.amount(asking.typed.amount, asking.typed.unit)
            GooseSheetQuestion(
                title = GooseFormatter.timesUsual(typed, asking.times), sentences = listOf("Nothing is saved yet."),
                compare = listOf(
                    GooseSheetCompare("Usual", GooseShown.Value(usual)),
                    GooseSheetCompare("Typed", GooseShown.Value(typed), drawNow.takeIf { it.hasDraw }?.short),
                ),
                saved = lines,
                buttons = listOf(
                    GooseSheetButton(GooseAction(GooseFormatter.saveStrengthButton(edit.readout)) { save(confirmed = true) }, GooseButtonKind.Secondary),
                    GooseSheetButton(GooseAction("Change amount") { large = null }, GooseButtonKind.Main),
                ),
            )
        }
        refused != null -> {
            val isExpired = refused.reason == EXPIRED
            val lastDay = lot(refused.lotId)?.lastDayIso?.let(LocalDate::parse)?.takeIf { isExpired }
            GooseSheetQuestion(
                title = if (isExpired) GooseFormatter.hasExpired(drawNow.vial) else GooseFormatter.tooLittleLeft(drawNow.vial),
                sentences = listOfNotNull(lastDay?.let { "${GooseFormatter.lastDay(it, today)}." }, "Nothing is saved yet."), saved = lines,
                buttons = listOf(
                    GooseSheetButton(
                        GooseAction(GooseFormatter.tookFromButton(drawNow.vial)) { save(confirmed = true, takenFromVial = true) }, GooseButtonKind.Secondary,
                    ),
                    GooseSheetButton(
                        GooseAction("Choose another vial") {
                            refusedVial = null
                            pane = EditPane.Vial
                        },
                        GooseButtonKind.Main,
                    ),
                ),
            )
        }
        else -> null
    }

    val back = { pane = null }
    val line = edit.paneLine(name)
    val shownPane = when (pane) {
        null -> null
        EditPane.Route -> GooseCapturePane(
            "Route", back, line, mark, content = null,
            sections = listOf(
                GooseSection {
                    for (route in Route.entries) GooseListRow(
                        GooseFormatter.route(route), GooseRowKind.Pick(route == edit.route), inSheet = true,
                        open = {
                            edit = edit.copy(route = route)
                            back()
                        },
                    )
                },
            ),
        )
        EditPane.Site -> GooseCapturePane(
            "Site", back, line, mark, content = null,
            sections = listOf(
                GooseSection {
                    for (site in DoseSites.all(sites, logicalDay(Instant.ofEpochSecond(edit.takenAt).atZone(zone)), today)) GooseListRow(
                        site.name, GooseRowKind.Pick(site.code == edit.site), detail = site.detail, inSheet = true,
                        open = {
                            edit = edit.copy(site = site.code)
                            back()
                        },
                    )
                    GooseListRow(
                        GooseMissing.NotRecorded.text, GooseRowKind.Pick(edit.site == null), inSheet = true,
                        open = {
                            edit = edit.copy(site = null)
                            back()
                        },
                    )
                },
            ),
        )
        EditPane.Vial -> GooseCapturePane(
            "Vial", back, line, mark, content = null,
            sections = listOf(
                GooseSection {
                    val vials = usable.orEmpty()
                    // The vial it is saved with stands here also when it could not give the dose any more.
                    val own = original.lotId?.takeIf { id -> vials.none { it.lot.lotId == id } }
                    if (own != null) {
                        GooseListRow(
                            draw(own).vial, GooseRowKind.Pick(edit.lotId == own), detail = draw(own).takeIf { it.hasDraw }?.detail, inSheet = true,
                            open = {
                                edit = edit.copy(lotId = own, presetId = original.presetId)
                                back()
                            },
                        )
                    }
                    if (usable == null) GooseListRow("Vials", GooseRowKind.Reading(GooseShown.Missing(GooseMissing.NotLoaded)), inSheet = true)
                    for (vial in vials) {
                        val from = TodayDueLayout.draw(vial, vials)
                        GooseListRow(
                            from.vial, GooseRowKind.Pick(vial.lot.lotId == edit.lotId), detail = from.detail, inSheet = true,
                            open = {
                                edit = edit.copy(lotId = vial.lot.lotId, presetId = vial.lot.presetId)
                                back()
                            },
                        )
                    }
                    GooseListRow(
                        "No vial", GooseRowKind.Pick(edit.lotId == null), detail = "No draw is shown and no vial goes down", inSheet = true,
                        open = {
                            edit = edit.copy(lotId = null, presetId = null)
                            back()
                        },
                    )
                },
            ),
        )
        EditPane.Taken -> {
            val moment = (picked as? GooseTimeChoice.At)?.moment
            GooseCapturePane(
                "Taken", back, line, mark,
                footer = {
                    GooseSheetFooter(
                        lines = emptyList(),
                        buttons = listOf(
                            GooseSheetButton(
                                GooseAction(moment?.let { GooseFormatter.useTimeButton(takenTime(it)) } ?: "Choose a time", enabled = moment != null) {
                                    if (moment != null) edit = edit.copy(takenAt = moment)
                                    back()
                                },
                                GooseButtonKind.Main,
                            ),
                        ),
                    )
                },
                content = {
                    GooseTimePicker(
                        choice = GooseTimeChoice.At(edit.takenAt), day = today, today = today, zone = zone, now = now,
                        listedUnder = { logicalDay(Instant.ofEpochSecond(it).atZone(zone)) }, change = { picked = it }, offersNow = false,
                        formatMoment = ::takenTime,
                    )
                },
            )
        }
        EditPane.Note -> GooseCapturePane(
            "Note and more", back, line, mark,
            content = {
                Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
                    GooseField(
                        "Note", edit.note, change = { edit = edit.copy(note = it) }, modifier = Modifier.testTag("doseDetail.edit.note"),
                        kind = GooseFieldKind.Sentence, id = "note.${dose.id}",
                    )
                    GooseField(
                        "Half-life for this dose", edit.halfLife, change = { edit = edit.copy(halfLife = it) },
                        modifier = Modifier.testTag("doseDetail.edit.override"), unit = "h", error = if (edit.halfLifeIsWrong) "Enter a number" else null,
                        kind = GooseFieldKind.Number, id = "halfLife.${dose.id}",
                    )
                    GooseText("Leave it empty to use the half-life of the compound.", GooseType.Detail)
                }
            },
        )
    }

    GooseCapturePage(
        title = "Edit dose", name = name, question = question, pane = shownPane, modifier = Modifier.testTag("sheet.editDose"),
        dismiss = {
            when {
                working -> Unit
                edit == original -> close()
                else -> asksToClose = true
            }
        },
        recent = {
            Row(Modifier.semantics(mergeDescendants = true) {}, Arrangement.spacedBy(GooseSpacing.S8)) {
                GooseCompoundMark(mark)
                GooseText(name, GooseType.Detail)
            }
        },
        figure = {
            Box {
                GooseFigure(
                    shown = when {
                        edit.journalQuantity != null -> GooseShown.Value(edit.readout)
                        edit.isUnknown -> GooseShown.Missing(GooseMissing.NotRecorded)
                        edit.quantity == null -> GooseShown.Missing(GooseMissing.NotLogged)
                        else -> GooseShown.Value(edit.readout)
                    },
                    size = GooseFigureSize.Medium, modifier = Modifier.gooseMenuAnchor { figureFrame = it }.testTag("doseDetail.edit.amount"),
                    supporting = if (edit.isDrawn) GooseSupporting.Draw(drawNow) else null,
                    unitMenu = GooseAction(
                        edit.journalQuantity?.unit ?: if (edit.isUnknown) "Choose a unit" else edit.entry.unit.symbol,
                        spoken = when {
                            edit.journalQuantity != null -> "Replace amount, choose a unit"
                            edit.isUnknown -> "Choose a unit"
                            else -> edit.entry.unit.symbol
                        },
                        enabled = !working,
                    ) {
                        problem = null
                        choosesUnit = true
                    },
                    edit = if (edit.isUnknown) null else GooseAction("Type the amount", enabled = !working) { typing = true },
                )
                if (choosesUnit && units.isNotEmpty()) GooseMenu(
                    rows = units.map { other ->
                        val clears = other.quantity == null && edit.quantity != null
                        GooseMenuRow(
                            id = other.unit.name, title = other.unit.symbol,
                            detail = when {
                                edit.journalQuantity != null -> "Enter a new amount"
                                clears -> "Clears the amount"
                                else -> null
                            },
                            trailing = other.quantity?.let { GooseFormatter.amount(other.amountText, other.unit).text },
                            chosen = !edit.isUnknown && other.unit == edit.entry.unit,
                        )
                    } + if (words == null) listOf(
                        GooseMenuRow(UNKNOWN, GooseFormatter.amountNotRecorded, "Saves the dose with no number", chosen = edit.isUnknown),
                    ) else emptyList(),
                    anchor = figureFrame,
                    select = { id ->
                        val other = units.firstOrNull { it.unit.name == id }
                        if (other != null) {
                            if (edit.isUnknown) typing = true
                            edit = edit.chooseUnit(other)
                        } else if (id == UNKNOWN && words == null) {
                            typing = false
                            edit = edit.copy(isUnknown = true)
                        }
                    },
                    dismiss = { choosesUnit = false },
                )
            }
        },
        fields = {
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                if (edit.journalQuantity != null) GooseText("Choose a unit to replace this amount.", GooseType.Detail)
                if (typing && !edit.isUnknown) GooseField(
                    "Amount", edit.entry.amountText, change = { edit = edit.copy(entry = edit.entry.copy(amountText = it)) }, unit = edit.entry.unit.symbol,
                    error = if (edit.quantity == null) "Enter a number" else null, kind = GooseFieldKind.Number, id = "amount.${dose.id}",
                    enabled = !working, opensKeyboard = replacing,
                )
                if (replacing) GooseButton("Keep ${original.readout.text}", GooseButtonKind.Quiet, enabled = !working) {
                    edit = edit.keepAmount(original)
                    problem = null
                    typing = false
                }
            }
        },
        ruler = {
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S16)) {
                if (!edit.isUnknown && !working) AmountRuler(edit, original, spec?.defaultDose) { edit = edit.copy(entry = it) }
                if (changeLine != null) Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    if (edit.lotId != original.lotId) GooseToneDot(GooseTone.Middle, GooseType.Detail)
                    GooseText(changeLine, GooseType.Detail)
                }
            }
        },
        settings = {
            GooseListRow("Route", GooseRowKind.Link(GooseFormatter.route(edit.route)), inSheet = true, open = { pane = EditPane.Route })
            if (edit.route?.takesSite == true) GooseListRow(
                "Site", GooseRowKind.Link(GooseFormatter.site(edit.site) ?: GooseMissing.NotRecorded.text), inSheet = true, open = { pane = EditPane.Site },
            )
            if (edit.isDrawn && (words == null || edit.quantity != null)) {
                GooseListRow("Vial", GooseRowKind.Link(drawNow.vial), inSheet = true, open = { pane = EditPane.Vial })
            }
            GooseListRow(
                "Taken", GooseRowKind.Link(takenTime(edit.takenAt)), inSheet = true,
                open = {
                    picked = GooseTimeChoice.At(edit.takenAt)
                    pane = EditPane.Taken
                },
            )
            GooseListRow(
                "Note and more", GooseRowKind.Link(if (edit.note.isEmpty() && edit.halfLife.isEmpty()) "None" else null), inSheet = true,
                detail = edit.note.ifEmpty { null }, open = { pane = EditPane.Note },
            )
        },
        footer = {
            val isChanged = edit != original
            GooseSheetFooter(
                lines = lines, problem = problem, working = working,
                buttons = listOf(
                    GooseSheetButton(
                        GooseAction(missing ?: if (isChanged) "Save changes" else "No changes yet", enabled = missing == null && isChanged) { save() },
                        GooseButtonKind.Main,
                    ),
                ),
            )
        },
    )
}

@Composable
private fun AmountRuler(edit: DoseEdit, original: DoseEdit, usual: DoseQuantity?, change: (CoreDoseRules.DoseEntry) -> Unit) {
    val unit = edit.entry.unit
    val base = listOfNotNull(original.quantity, usual).firstOrNull { it.family == unit.family && it.amount > 0 }?.convertTo(unit)?.amount ?: 1.0
    val step = DoseRulerScale.step(base)
    GooseRuler(
        value = edit.quantity?.amount, tick = step / 5, buttonStep = step, range = step / 5..maxOf(base * 20, step * 20), unit = unit.symbol,
        format = { GooseFormatter.amount(it, unit) }, spoken = "Amount",
    ) { change(CoreDoseRules.DoseEntry(exactAmountText(it), unit)) }
}

// ---- How it felt ----

/**
 * The notes about a dose that were made after it, each with its own time, and a new one. A note is about how it felt: it changes nothing of
 * the dose.
 */
@Composable
internal fun DoseFeltSheet(dose: DoseEvent, name: String, zone: ZoneId, today: LocalDate, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var notes by remember(dose.id) { mutableStateOf<RecoveryRead<List<DoseSessionNote>>>(RecoveryRead.Loading) }
    LaunchedEffect(dose.id) { notes = RecoveryRead.of { JournalStore.biohackStoreOrShut(context).getDoseNotes(dose.id) } }
    var mood by rememberSaveable { mutableStateOf<DoseNoteMood?>(null) }
    var strength by rememberSaveable { mutableStateOf<Int?>(null) }
    var text by rememberSaveable { mutableStateOf("") }
    var asksToClose by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    // Kept until the note is saved, so a tap that arrives twice is one note.
    val noteId = rememberSaveable { "note:${UUID.randomUUID()}" }
    val isEmpty = mood == null && strength == null && text.isBlank()

    fun save() {
        if (isEmpty || working) return
        // The moment of the tap.
        val note = DoseSessionNote(
            id = noteId, doseId = dose.id, recordedAtEpochSec = GooseSessionClocks.current().nowSec(), mood = mood, intensity = strength, text = text.trim(),
        )
        working = true
        problem = null
        scope.launch {
            try {
                withContext(NonCancellable) { JournalStore.mutateBiohackStore(context) { it.insertDoseNote(note) } }
                close()
            } catch (stopped: CancellationException) {
                throw stopped
            } catch (error: Exception) {
                problem = notSavedWords(error)
            } finally {
                working = false
            }
        }
    }

    val stored = notes
    GooseCapturePage(
        title = "How it felt", modifier = Modifier.testTag("sheet.doseFelt"),
        dismiss = { if (isEmpty) close() else if (!working) asksToClose = true },
        question = if (!asksToClose) null else GooseSheetQuestion(
            title = "Close without saving?", sentences = listOf("The note is not saved yet."),
            buttons = listOf(
                GooseSheetButton(GooseAction("Discard note", run = close), GooseButtonKind.Destructive),
                GooseSheetButton(GooseAction("Keep editing") { asksToClose = false }, GooseButtonKind.Main),
            ),
        ),
        stack = when {
            stored is RecoveryRead.NotLoaded -> listOf(
                GooseSection("Notes") { GooseListRow("Notes", GooseRowKind.Reading(GooseShown.Missing(GooseMissing.NotLoaded)), inSheet = true) },
            )
            stored.answer.isNullOrEmpty() -> emptyList()
            else -> listOf(
                GooseSection("Notes", count = stored.answer?.size) {
                    for (note in stored.answer.orEmpty()) GooseListRow(
                        GooseFormatter.dateTime(note.recordedAtEpochSec, zone, today), GooseRowKind.Fact(note.intensity?.let { GooseFormatter.feltStrength(it) }.orEmpty()),
                        detail = note.mood?.label, note = note.text.ifEmpty { null }, inSheet = true,
                    )
                },
            )
        },
        recent = { GooseText(GooseFormatter.forDose(JournalDoses.amount(dose), name), GooseType.Detail) },
        fields = {
            GooseField("Note", text, change = { text = it }, modifier = Modifier.testTag("doseDetail.felt.text"), kind = GooseFieldKind.Sentence, id = noteId)
        },
        settings = {
            GooseListRow(
                "Strength", GooseRowKind.Count(strength, lowest = 1, step = 1, unit = null) { strength = it.coerceIn(1, 5) }, detail = "From 1 to 5", inSheet = true,
            )
            for (one in DoseNoteMood.entries) GooseListRow(
                one.label, GooseRowKind.Pick(mood == one), inSheet = true, open = { mood = if (mood == one) null else one },
            )
        },
        footer = {
            GooseSheetFooter(
                lines = emptyList(), problem = problem, working = working,
                buttons = listOf(GooseSheetButton(GooseAction(if (isEmpty) "Enter a note" else "Save note", enabled = !isEmpty) { save() }, GooseButtonKind.Main)),
            )
        },
    )
}

// ---- What other pages ask of a dose ----

/** `Sat 19 Dec, 21:00`, on the clock of [zone]. */
internal fun formatDoseWhen(takenAtEpochSec: Long, zone: ZoneId): String = GooseFormatter.dateTime(
    takenAtEpochSec, zone, today = GooseSessionClocks.current().now().atZone(zone).toLocalDate(),
)

/** What was taken. Null when no amount is on record. A dose whose row cannot be read says that here. */
internal fun DoseEvent.recordedQuantity(): String? =
    if (doseUnknown && journalQuantity == null && unreadable == null) null else JournalDoses.amount(this).text

/** One outcome of the nights after a dose, as `JournalPresenter` reads it: both sides' nights and the core's effect. */
internal class DoseImpactTab(
    val metric: DoseImpactMetric,
    val withSamples: FloatArray,
    val withoutSamples: FloatArray,
    val adjusted: AdjustedInterferometerEffect,
    val kde: InterferometerKde? = null,
    /** The window's nights with no score; null when the core did not count them. */
    val gaps: Int? = null,
    /** How many of the [gaps] are rest or sick days. */
    val leftOut: Int? = null,
)

/** The names are the core's keys. */
internal enum class DoseImpactMetric(
    val tabLabel: String,
    val metricLabel: String,
    val unit: String,
    val polarity: MetricPolarity,
) {
    HRV(tabLabel = "HRV", metricLabel = GooseGlossary.HRV, unit = "ms", polarity = MetricPolarity.HIGHER_IS_FAVORABLE),
    RHR(tabLabel = "RHR", metricLabel = GooseGlossary.RESTING_HR, unit = "bpm", polarity = MetricPolarity.LOWER_IS_FAVORABLE),
    DEEP_SLEEP(tabLabel = "Deep sleep", metricLabel = "Deep sleep", unit = "m", polarity = MetricPolarity.HIGHER_IS_FAVORABLE),
}
