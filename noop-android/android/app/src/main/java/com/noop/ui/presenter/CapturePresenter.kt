package com.noop.ui.presenter

import com.noop.domain.GooseSessionClocks

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.DoseEvent
import com.noop.biohack.JournalResult
import com.noop.biohack.SaidRefusal
import com.noop.biohack.format.GooseDraw
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.doseNotSaved
import com.noop.biohack.format.journalNotRead
import com.noop.biohack.format.refusal
import com.noop.biohack.format.tooLittleForAll
import com.noop.biohack.journalNotReadWords
import com.noop.core.takesSite
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.Route
import com.noop.core.CoreReaderState
import com.noop.core.DayKey
import com.noop.core.isUsualDose
import com.noop.core.usualDose
import com.noop.food.FoodDataPrefs
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.RegisterGooseLandscapeBlocker
import com.noop.ui.biohack.CHOOSE_A_VIAL
import com.noop.ui.biohack.CaptureTimingSignpost
import com.noop.ui.biohack.DoseDeckActions
import com.noop.ui.biohack.DoseFormValues
import com.noop.ui.biohack.DoseLoggerController
import com.noop.ui.biohack.DoseLoggerLoadedSnapshot
import com.noop.ui.biohack.DoseWriteState
import com.noop.ui.biohack.GooseDoseLoggerMode
import com.noop.ui.biohack.StackDose
import com.noop.ui.biohack.StackUndone
import com.noop.ui.biohack.saveAsStack
import com.noop.data.GooseStoreGateway
import com.noop.ui.biohack.IntakeCommitExecutor
import com.noop.ui.biohack.IntakeStagingPersistence
import com.noop.ui.biohack.IntakeStagingReducer
import com.noop.ui.biohack.IntakeStagingState
import com.noop.ui.biohack.IntakeUndoResult
import com.noop.ui.biohack.LargeAmount
import com.noop.ui.biohack.LossQuestion
import com.noop.ui.biohack.PkReconstitutionSheetTab
import com.noop.ui.biohack.StagedIntakeItem
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.biohack.WeighedDose
import com.noop.ui.biohack.buildStagedDose
import com.noop.ui.biohack.captureTimeBlockReason
import com.noop.ui.biohack.doseAmountProblem
import com.noop.ui.biohack.doseBlockerProblem
import com.noop.ui.biohack.refusedWords
import com.noop.ui.biohack.notSavedWords
import com.noop.ui.biohack.formatConsumerCompoundName
import com.noop.ui.biohack.largeAmounts
import com.noop.ui.biohack.offeredUnits
import com.noop.ui.biohack.drawWithTray
import com.noop.ui.biohack.createDoseEventForSpec
import com.noop.ui.biohack.measuredDoseMg
import com.noop.ui.biohack.rememberDoseCaptureZones
import com.noop.ui.biohack.resolveCanonicalPkCompoundId
import com.noop.ui.biohack.resolveDoseFormValues
import com.noop.ui.biohack.refusedBeforeSave
import com.noop.ui.biohack.toDraft
import com.noop.ui.biohack.rememberDoseReminderAnswer
import com.noop.ui.biohack.resolveDoseLoggerSnapshot
import com.noop.corebridge.FoodAdapter
import com.noop.readmodel.FoodCaptureIntent
import com.noop.readmodel.FoodCaptureRequest
import com.noop.readmodel.FoodCaptureState
import com.noop.readmodel.PageAction
import com.noop.ui.capture.PkStackBundleResolver
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.capture.CaptureSaveFailure
import com.noop.ui.capture.CaptureTimeState
import com.noop.ui.capture.FoodCaptureEntryMode
import com.noop.ui.capture.FoodCaptureLaunch
import com.noop.ui.today.GooseQuickAction
import com.noop.ui.capture.applyCaptureTimestampEdit
import com.noop.ui.capture.exactAmountText
import com.noop.ui.capture.resolveDefaultCaptureEpochSec
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

@Stable
internal class CaptureDeckController(
    val sessionId: String,
    val selectedDate: LocalDate,
    val zone: ZoneId,
    val isSample: Boolean,
    val editingDose: DoseEvent?,
    val editingSchedule: com.noop.biohack.pk.DoseSchedule? = null,
    val writeState: DoseWriteState,
    val editActions: DoseDeckActions,
    val doseController: DoseLoggerController,
    val answerReminders: (Boolean) -> Unit,
    val onDismiss: () -> Unit,
    val onCommitted: (UndoableCommitReceipt) -> Unit,
    val onActivityAction: (GooseQuickAction) -> Unit,
    private val context: Context,
    private val scope: CoroutineScope,
    private val onRequestClosed: () -> Unit,
    private val getStagingState: () -> IntakeStagingState,
    private val setStagingState: (IntakeStagingState) -> Unit,
    private val getTakenAtEpochSec: () -> Long,
    private val setTakenAtEpochSec: (Long) -> Unit,
    private val getTakenIsNow: () -> Boolean,
    private val setTakenIsNow: (Boolean) -> Unit,
    private val getActiveMode: () -> CaptureMode,
    private val setActiveMode: (CaptureMode) -> Unit,
    private val getPath: () -> ArrayList<String>,
    private val setPath: (ArrayList<String>) -> Unit,
    private val getOriginalDoseDraft: () -> String?,
    private val setOriginalDoseDraft: (String?) -> Unit,
    private val getEditSpecResolved: () -> Boolean,
    private val setEditSpecResolved: (Boolean) -> Unit,
    private val getPartialCapture: () -> CaptureSaveFailure?,
    private val setPartialCapture: (CaptureSaveFailure?) -> Unit,
    private val getSavedWithOption: () -> UndoableCommitReceipt?,
    private val setSavedWithOption: (UndoableCommitReceipt?) -> Unit,
    private val getStatusError: () -> String?,
    private val setStatusError: (String?) -> Unit,
    private val getPendingLeaveAction: () -> (() -> Unit)?,
    private val setPendingLeaveAction: ((() -> Unit)?) -> Unit,
    private val doseZonesTimeBlock: () -> String?,
    private val setZoneResolvedInstant: (Long) -> Unit,
    private val getCommitPreview: () -> com.noop.core.CoreGoose.DoseCommitPreviewResponse? = { null },
    private val getPendingDraftWire: () -> com.noop.core.CoreBiohack.DoseDraftWire? = { null },
    private val setCommitPreview: (com.noop.core.CoreGoose.DoseCommitPreviewResponse?) -> Unit = {},
    private val getSaveRefusal: () -> String? = { null },
    /** What the Log sheet holds beside the form and the tray. */
    val log: LogDoseState = LogDoseState(),
    private val getTimeState: () -> CaptureTimeState? = { null },
    private val setTimeUnset: () -> Unit = {},
    private val openedForSchedule: Boolean = false,
    private val getFoodState: () -> FoodCaptureState = {
        FoodCaptureState(
            generation = 0L,
            sourceRevision = 0L,
            dayISO = selectedDate.toString(),
            zoneID = zone.id,
            source = if (isSample) "sample" else "core",
            missingReasons = emptyList(),
            draftId = null,
            barcode = null,
            requiresConsent = false,
            canSubmit = false,
            rankedIds = emptyList(),
            portionsG = emptyList(),
            sources = emptyList(),
            warnings = emptyList(),
        )
    },
    private val onFoodIntent: (FoodCaptureIntent) -> Unit = {},
    private val getFoodEntryMode: () -> FoodCaptureEntryMode = { FoodCaptureEntryMode.Main },
    private val setFoodEntryMode: (FoodCaptureEntryMode) -> Unit = {},
    private val getFoodMealSlot: () -> String? = { null },
    private val missed: MissedDose? = null,
) {
    val foodState: FoodCaptureState get() = getFoodState()
    val foodEntryMode: FoodCaptureEntryMode get() = getFoodEntryMode()
    fun sendFood(intent: FoodCaptureIntent) = onFoodIntent(intent)
    /** What the core would refuse of this save, asked before the tap, or null when it would take it all. */
    val saveRefusal: String? get() = getSaveRefusal()
    val commitPreview: com.noop.core.CoreGoose.DoseCommitPreviewResponse? get() = getCommitPreview()
    val pendingDraftWire: com.noop.core.CoreBiohack.DoseDraftWire? get() = getPendingDraftWire()
    val activeMode: CaptureMode get() = getActiveMode()
    val path: ArrayList<String> get() = getPath()
    val stagingState: IntakeStagingState get() = getStagingState()
    val takenAtEpochSec: Long get() = getTakenAtEpochSec()

    /** True until the wearer picks a time: the dose is then stored at the moment of saving. */
    val takenIsNow: Boolean get() = getTakenIsNow()
    val editSpecResolved: Boolean get() = getEditSpecResolved()
    val partialCapture: CaptureSaveFailure? get() = getPartialCapture()
    val savedWithOption: UndoableCommitReceipt? get() = getSavedWithOption()
    val statusError: String? get() = getStatusError()
    val items: List<StagedIntakeItem> get() = stagingState.stagedItems
    val busy: Boolean get() = doseController.submitting || stagingState is IntakeStagingState.Committing || writeState == DoseWriteState.Pending
    val timeBlock: String? get() = doseZonesTimeBlock()
    val form: DoseFormValues get() = resolveDoseFormValues(doseController)
    /** The form holds a compound at the amount it was last logged at, or the wearer's own edit of it. */
    private val formReady: Boolean get() = isSample || editingDose != null || doseController.memorySeeded
    val validDose: Boolean
        get() = editSpecResolved && doseController.compoundChosen && formReady &&
            (editingDose?.journalQuantity != null || doseController.doseUnknown || (form.parsedAmount ?: 0.0) > 0.0)

    private val strengthMgPerMl: Double?
        get() = formVial?.strength?.takeIf {
            it.unit == com.noop.data.DoseUnitCode.MG && log.vials.asked?.compoundId == doseController.selectedSpec.id
        }?.perMl

    private val unitFits: Boolean
        get() = measuredDoseMg(
            doseController.selectedSpec, form.effectiveQuantity,
            doseController.doseUnknown, doseController.selectedLotId, strengthMgPerMl,
        ) != null

    /** Why the dose on the form cannot be saved, or null when it can (or when no compound is chosen yet). */
    val doseProblem: String?
        get() {
            if (!doseController.compoundChosen || !editSpecResolved || editingDose?.journalQuantity != null) return null
            return doseAmountProblem(doseController.amountText, doseController.doseUnknown)
                ?: "Choose a matching unit or a vial with a known strength.".takeUnless { unitFits }
                ?: commitPreview?.blockers?.let(::blockerProblem)
                ?: GooseFormatter.refusal(formVial?.refusal ?: "lotTooSmall", vialName)
                    .takeIf { editingDose == null && doseController.pickedLotUnusable && !formTakenFromVial }
        }

    /** Several open vials can give the dose on the form, and the wearer has not said which. */
    val asksWhichVial: Boolean
        get() = editingDose == null && !log.asksRoute && doseController.route.takesSite && !doseController.doseUnknown &&
            !doseController.lotTouched && doseController.selectedLotId == null && log.vials.all.count { it.canGive && it.closed == null } > 1

    /** What nobody said yet about the dose on the form, in the words of the button while it is off. Null when nothing is missing. */
    val asks: String?
        get() = when {
            editingDose?.journalQuantity != null -> null
            !doseController.compoundChosen -> "Choose a compound"
            !doseController.doseUnknown && doseController.amountText.isBlank() -> "Enter an amount"
            log.asksUnit && !doseController.doseUnknown -> "Choose a unit"
            log.asksRoute -> "Choose a route"
            asksWhichVial -> CHOOSE_A_VIAL
            else -> null
        }

    /** Nobody set a time yet. On a day that is over there is no "now". */
    val timeUnset: Boolean get() = getTimeState() is CaptureTimeState.Unselected

    /** The wearer said that the dose on the form was taken from its vial, also when Goose counts that one as expired or too empty. */
    val formTakenFromVial: Boolean get() = LogDoseState.FORM in log.takenFrom && doseController.selectedLotId != null

    private fun takenFromVial(item: StagedIntakeItem.Dose): Boolean =
        item.lotId != null && (item.key in log.takenFrom || formTakenFromVial && item.occurrenceId == doseController.immediateOccurrenceId)

    private val doseName: String
        get() = formatConsumerCompoundName(doseController.selectedSpec.id, doseController.journalName?.ifBlank { null } ?: doseController.selectedSpec.name)
    private val vialName: String? get() = doseController.selectedLotId?.let { doseController.selectedLotName ?: "The vial" }

    private fun blockerProblem(blockers: List<String>): String? = doseBlockerProblem(
        blockers, compound = null, vial = vialName,
        unitFits = unitFits,
    )

    /** A dose is filled in on the form while others wait in the tray. It is saved with them, never dropped. */
    val hasUnstagedDose: Boolean get() = editingDose == null && items.isNotEmpty() && doseController.compoundChosen

    /** Everything one tap on Log saves: the tray, and the dose on the form if it is not in the tray yet. */
    val itemsToSave: List<StagedIntakeItem>
        get() = if (hasUnstagedDose) items + buildStagedDose(doseController, form) else items
    val rootKey: String get() = when (activeMode) {
        CaptureMode.Dose -> "dose"
        CaptureMode.Food -> "food"
        CaptureMode.Activity -> "activity"
    }
    /**
     * Every dose the button saves, as the core takes them, or null when there is none to ask about. A form that is not whole
     * says so itself, so only the tray behind it is asked about then.
     */
    fun savingDrafts(nowEpochSec: Long): List<com.noop.core.CoreBiohack.DoseDraftWire>? {
        if (isSample || editingDose != null) return null
        if (items.isEmpty()) return pendingDraftWire?.let(::listOf)
        val saving = if (hasUnstagedDose && !validDose) items else itemsToSave
        val whenDraft = doseWhenWire(false, takenAtEpochSec, nowEpochSec)
        return saving.filterIsInstance<StagedIntakeItem.Dose>().filter { it.journalQuantity == null }
            .map { it.toDraft(whenDraft, zone.id, it.programId).copy(takenFromVial = takenFromVial(it)) }.ifEmpty { null }
    }

    // A due-time preview may be on screen while the vial read for the chosen time is still in flight.
    private val slotReady: Boolean
        get() {
            val slot = doseController.slot ?: return pendingDraftWire?.slot == null
            val draft = pendingDraftWire ?: return false
            val amount = if (doseController.doseUnknown) com.noop.core.CoreBiohack.DoseAmountDraftWire.Unrecorded
                else com.noop.core.CoreBiohack.DoseAmountDraftWire.Known(form.parsedAmount ?: return false, doseController.unit.name)
            return draft.slot == slot && draft.amount == amount && draft.route == doseController.route.name &&
                draft.lot == doseController.lotDecisionWire() &&
                draft.whenDraft == doseWhenWire(takenIsNow, takenAtEpochSec, GooseSessionClocks.current().nowSec()) &&
                (doseController.doseUnknown || !doseController.route.takesSite || log.slotLotsAt == takenAtEpochSec && drawIsCurrent)
        }

    val canCommit: Boolean
        get() = !busy && partialCapture == null && timeBlock == null && slotReady && saveRefusal == null && !trayWaits &&
            (if (items.isNotEmpty()) !hasUnstagedDose || formSaves else activeMode == CaptureMode.Dose && formSaves && (isSample || editingDose != null || resolveDoseCommitGate(isSample = isSample, preview = commitPreview, draftWire = pendingDraftWire, fallbackError = statusError) is DoseCommitGate.CommitViaCore))

    /** The dose on the form is whole and nothing the sheet says is wrong with it: alone or with a tray, Save obeys the same words. */
    private val formSaves: Boolean get() = validDose && doseProblem == null && asks == null

    /** A dose of the tray still waits for its vial, or cannot be saved. Its row says why. */
    val trayWaits: Boolean get() = items.any { problemOf(it.key) != null }

    /** Why the dose [key] of the stack cannot be saved, in the words of its row. */
    fun problemOf(key: String): String? = log.unsaveable[key] ?: log.staged[key]?.problem

    fun selectMode(mode: CaptureMode) {
        if (busy || editingDose != null) return
        setActiveMode(mode)
        setStatusError(null)
    }

    fun selectFoodMode(target: FoodCaptureEntryMode) {
        setFoodEntryMode(target)
        setStatusError(null)
    }

    fun push(key: String) {
        val current = path
        if (key !in current) setPath(ArrayList(current + key))
    }

    fun pop() {
        setPath(ArrayList(path.dropLast(1)))
    }

    fun popToRoot() {
        setPath(arrayListOf())
    }

    fun doseDraftKey(): String = listOf(
        doseController.compoundChosen.toString(),
        doseController.selectedSpec.id,
        doseController.amountText,
        doseController.unit.name,
        doseController.route.name,
        doseController.fedState.name,
        doseController.doseUnknown.toString(),
        doseController.noteText,
        doseController.selectedSiteCode.orEmpty(),
        doseController.selectedSiteSource.orEmpty(),
        // A vial the sheet offered is not the wearer's change.
        if (doseController.lotTouched) doseController.selectedLotId ?: "none" else "",
        doseController.overrideHalfLifeText,
        if (takenIsNow) "now" else takenAtEpochSec.toString(),
    ).joinToString("\u001f")

    fun markEditSpecResolved() {
        setEditSpecResolved(true)
    }

    /** The wearer picked a time. It stands until they pick another. */
    fun syncTakenAt(nextEpochSec: Long) {
        setTakenIsNow(false)
        setTakenAt(nextEpochSec)
    }

    /** Back to the moment of saving. */
    fun takeNow() {
        setTakenIsNow(true)
        setTakenAt(GooseSessionClocks.current().nowSec())
    }

    /** The time has to be set by hand: "now" would say that the dose is still to be taken. */
    fun askForTime() {
        setTakenIsNow(false)
        setTimeUnset()
    }

    /** Moves an unpicked time to the present. A tray being retried keeps the time its first try was written at. */
    fun followNow(nowEpochSec: Long = GooseSessionClocks.current().nowSec()) {
        if (!takenIsNow || busy || (stagingState as? IntakeStagingState.Staging)?.replay == true) return
        setTakenAt(nowEpochSec)
    }

    private fun setTakenAt(nextEpochSec: Long) {
        val (syncedEpoch, nextStaging) = applyCaptureTimestampEdit(stagingState, nextEpochSec)
        setTakenAtEpochSec(syncedEpoch)
        doseController.takenAtEpochSec = syncedEpoch
        setStagingState(nextStaging)
        setZoneResolvedInstant(syncedEpoch)
    }

    /** Puts the form's dose in the tray and clears the form, so the next dose starts from nothing. */
    fun stageDoseItem() {
        if (!validDose || busy || doseProblem != null || !slotReady) return
        val staged = buildStagedDose(doseController, form)
        // A second dose of the same compound is another dose, not a correction of the first.
        val item = if (items.any { it.key == staged.key }) staged.copy(key = "${staged.key}:${staged.occurrenceId}") else staged
        val saidTaken = formTakenFromVial
        val saidNoVial = doseController.lotTouched && doseController.selectedLotId == null
        setStagingState(IntakeStagingReducer.stageAll(stagingState, listOf(item), takenAtEpochSec))
        doseController.clearCompound()
        log.takenFrom = log.takenFrom - LogDoseState.FORM + setOfNotNull(item.key.takeIf { saidTaken })
        if (saidNoVial) log.noVial += item.key
        log.formCleared()
    }

    // ---- The dose on the form, as the Log sheet sets it ----

    /**
     * A compound picked from the list. Its unit and its route are the ones the wearer last logged it with, or the one unit that
     * measures it ([LogDoseState.habit]). What nobody said stays open: a suggestion of the library is no answer.
     */
    fun chooseCompound(spec: PkCompoundSpec) {
        val last = doseController.loaded.lastDoseMemory[spec.id.lowercase(java.util.Locale.US)]
        doseController.applyCompoundSelection(spec, emptyMap())
        doseController.amountText = ""
        last?.let {
            doseController.unit = it.quantity.unit
            doseController.route = it.route
        }
        log.takenFrom -= LogDoseState.FORM
        log.formCleared()
        log.asksUnit = last == null
        log.asksRoute = last == null
        markEditSpecResolved()
    }

    /** One of the usual doses: the wearer's own amount, route and form. Its site and its vial are chosen for each dose. */
    fun takeUsual(dose: DoseEvent) {
        if (!dose.isUsualDose) return
        val id = resolveCanonicalPkCompoundId(dose.compoundId, doseController.loaded.allCompounds) ?: dose.compoundId
        val spec = doseController.loaded.allCompounds.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: return
        chooseCompound(spec)
        doseController.amountText = exactAmountText(dose.doseAmount)
        doseController.unit = dose.doseUnit
        doseController.route = dose.route
        doseController.formulation = dose.formulation
        doseController.fedState = dose.fedState
        log.asksUnit = false
        log.asksRoute = false
    }

    /** Takes an amount that stood beside the empty field. It fills the amount and its unit, and nothing else. */
    fun takeAmount(quantity: DoseQuantity) {
        doseController.amountText = exactAmountText(quantity.amount)
        doseController.unit = quantity.unit
        doseController.doseUnknown = false
        log.asksUnit = false
    }

    /** The unit of the menu. A number typed before there was a unit stays as it is; afterwards the core converts it or clears it. */
    suspend fun chooseUnit(unit: com.noop.biohack.pk.DoseUnit) {
        val typed = com.noop.core.CoreDoseRules.DoseEntry(doseController.amountText.replace(',', '.'), doseController.unit)
        val next = if (log.asksUnit || typed.amountText.isBlank()) typed.copy(unit = unit) else com.noop.core.CoreDoseRules.changeUnit(typed, unit)
        doseController.amountText = next.amountText
        doseController.unit = next.unit
        doseController.doseUnknown = false
        log.asksUnit = false
    }

    /** "Amount not recorded": the dose is listed with its time, and has no number. */
    fun leaveOutAmount() {
        doseController.amountText = ""
        doseController.doseUnknown = true
    }

    fun pickRoute(route: Route) {
        doseController.selectRoute(route)
        val site = doseController.selectedSiteCode
        if (site != null && com.noop.ui.biohack.usualSites(route).none { it.name == site }) doseController.clearSite()
        if (!route.takesSite) log.takenFrom -= LogDoseState.FORM
        log.asksRoute = false
    }

    /** The wearer's own choice for this one dose: a vial, or null for "No vial". [taken]: it was taken from that vial already. */
    fun pickVial(vial: DoseVial?, taken: Boolean = false) {
        if (vial == null) doseController.chooseNoLot() else {
            doseController.selectedLotId = vial.id
            doseController.selectedLotPresetId = vial.presetId
            doseController.selectedLotLabel = vial.name
            doseController.selectedLotSource = "userPicked"
            doseController.lotTouched = true
        }
        log.takenFrom = log.takenFrom - LogDoseState.FORM + setOfNotNull(LogDoseState.FORM.takeIf { taken && vial != null })
    }

    /** The yes to "Was it taken from this vial?", for every dose of the save that names it. */
    fun confirmTaken(lotId: String) {
        val staged = items.filterIsInstance<StagedIntakeItem.Dose>().filter { it.lotId == lotId }.map { it.key }
        log.takenFrom = log.takenFrom + staged + listOfNotNull(LogDoseState.FORM.takeIf { doseController.selectedLotId == lotId })
    }

    // ---- The stack ----

    /** The doses of the stack in their order, with those that were taken out at the place they had. */
    val stackRows: List<StackRow>
        get() {
            val rows = items.filterIsInstance<StagedIntakeItem.Dose>().mapTo(mutableListOf()) { StackRow(it, isRemoved = false) }
            for (gone in log.removed.sortedBy { it.place }) rows.add(gone.place.coerceAtMost(rows.size), StackRow(gone.dose, isRemoved = true))
            return rows
        }

    /** Takes a dose out of the stack. Its row stays until the sheet closes, so it can be put back. */
    fun takeOut(key: String) {
        if (busy) return
        val place = stackRows.indexOfFirst { it.dose.key == key && !it.isRemoved }
        if (place < 0) return
        val dose = stackRows[place].dose
        setStagingState(IntakeStagingReducer.removeItem(stagingState, key))
        log.removed = log.removed + RemovedDose(dose, place)
        if (items.none { it is StagedIntakeItem.Dose }) forgetRecipeName()
    }

    /** Takes the dose being set out of the stack. It keeps a row like any other, and the next one starts from nothing. */
    fun takeOutForm() {
        if (busy || !doseController.compoundChosen) return
        log.removed = log.removed + RemovedDose(buildStagedDose(doseController, form), stackRows.size)
        log.takenFrom -= LogDoseState.FORM
        doseController.clearCompound()
        log.formCleared()
    }

    fun putBack(key: String) {
        if (busy) return
        val gone = log.removed.firstOrNull { it.dose.key == key } ?: return
        val before = stackRows.takeWhile { !(it.isRemoved && it.dose.key == key) }.count { !it.isRemoved }
        log.removed = log.removed - gone
        val current = stagingState as? IntakeStagingState.Staging
        if (current == null) {
            setStagingState(IntakeStagingReducer.stageAll(IntakeStagingState.Empty, listOf(gone.dose), takenAtEpochSec))
            return
        }
        // Its place among the doses. The foods of the tray have rows of their own.
        val at = current.items.withIndex().filter { it.value is StagedIntakeItem.Dose }.map { it.index }.getOrNull(before) ?: current.items.size
        setStagingState(current.copy(items = current.items.toMutableList().apply { add(at, gone.dose) }))
    }

    /** Puts a dose of the stack on the form again, because it still waits for its vial. What was on the form goes in the stack. */
    fun setAgain(key: String): Boolean {
        val dose = items.firstOrNull { it.key == key } as? StagedIntakeItem.Dose ?: return false
        if (busy) return false
        if (doseController.compoundChosen) {
            if (!formSaves) return false
            stageDoseItem()
        }
        val place = stackRows.indexOfFirst { it.dose.key == key }
        setStagingState(IntakeStagingReducer.removeItem(stagingState, key))
        log.removed = log.removed.map { if (it.place > place) it.copy(place = it.place - 1) else it }
        chooseCompound(dose.compoundSpec)
        doseController.slot = missed?.takeIf { it.slot.slotKey == dose.scheduleSlotKey }?.ref
        doseController.amountText = if (dose.doseUnknown) "" else exactAmountText(dose.totalQuantity.amount)
        doseController.unit = dose.quantity.unit
        doseController.doseUnknown = dose.doseUnknown
        doseController.route = dose.route
        doseController.formulation = dose.formulation
        doseController.fedState = dose.fedState
        doseController.noteText = dose.note
        dose.injectionSite?.let { doseController.selectSite(it, dose.injectionSiteSource ?: "userPicked") }
        log.asksUnit = false
        log.asksRoute = false
        return true
    }

    /** The name this save stores a new recipe under: one the wearer typed, never the name of the recipe it came from. */
    val newRecipeName: String?
        get() = doseController.saveStackName.trim().takeIf { it.isNotEmpty() && it != log.loadedRecipe && items.any { item -> item is StagedIntakeItem.Dose } }

    fun nameRecipe(name: String) {
        doseController.saveStackName = name
        doseController.saveStackExpanded = name.isNotBlank()
    }

    private fun forgetRecipeName() {
        nameRecipe("")
        log.loadedRecipe = null
    }

    /** Every dose the button saves, with what the line above it says of the draw. Empty while one of them is not whole. */
    fun savingDoses(): List<SavingDose> = itemsToSave.ifEmpty { listOf(buildStagedDose(doseController, form)) }
        .filterIsInstance<StagedIntakeItem.Dose>().map { dose ->
            val isForm = dose.occurrenceId == doseController.immediateOccurrenceId
            val facts = if (isForm) null else log.staged[dose.key]
            val vial = if (isForm) formVial else null
            SavingDose(
                dose,
                draw = if (isForm) formDraw.takeIf { dose.lotId != null } else facts?.draw,
                vialExpired = if (isForm) formTakenFromVial && vial?.refusal == "expiredLot" else facts?.vialExpired == true,
            )
        }

    /** The vial of the dose on the form, as the core told of it. */
    val formVial: DoseVial? get() = doseController.selectedLotId?.let { id -> log.vials.all.firstOrNull { it.id == id } }

    /** The draw of the dose on the form from the vial it names, or that there is none. The vial is named also when it cannot give it. */
    val formDraw: GooseDraw
        get() {
            if (!doseController.route.takesSite || doseController.selectedLotId == null) return GooseFormatter.draw(null, null, null, null)
            val vial = formVial
            if (vial?.draw?.hasDraw == true && !doseController.doseUnknown) return vial.draw
            return commitPreview?.draw?.takeUnless { doseController.doseUnknown }?.let { drawOf(it, vial?.name ?: vialName.orEmpty()) }
                ?: vial?.withoutDraw() ?: GooseFormatter.draw(null, null, vialName, null)
        }

    /** The draw on the page is that of the amount on the page, and not of the one before it. */
    val drawIsCurrent: Boolean
        get() = editingDose != null || isSample || !doseController.route.takesSite || log.asksRoute ||
            log.vials.asked == LogDoseReads.Asked(doseController.selectedSpec.id, form.effectiveQuantity.takeIf { !doseController.doseUnknown && it.amount > 0 }, doseController.route)

    /** What [quantity] would be on the syringe, from the vial of the dose on the form. For a usual dose beside a large one. */
    suspend fun drawFor(quantity: DoseQuantity): GooseDraw? {
        val draft = pendingDraftWire?.takeIf { it.lot is com.noop.core.CoreBiohack.LotDecisionWire.Confirmed } ?: return null
        val asked = draft.copy(amount = com.noop.core.CoreBiohack.DoseAmountDraftWire.Known(quantity.amount, quantity.unit.name))
        return com.noop.core.runCatchingCancellable { previewDose(asked, GooseSessionClocks.current().nowMs()) }.getOrNull()
            ?.draw?.let { drawOf(it, vialName.orEmpty()) }
    }

    /**
     * Adds a compound of the wearer's own and puts it on the form. One that has the name already is taken in its place, and
     * nothing is added. The answer is why it did not work, or null.
     */
    suspend fun addCompound(form: com.noop.core.CoreBiohack.NewCompoundArgs): String? = com.noop.core.runCatchingCancellable {
        val added = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO + GooseSessionClocks.element()) {
            com.noop.biohack.BiohackJsonCodec.decodeCustomCompound(GooseStoreGateway.biohackStoreOrShut(context).addCompound(form).compoundJson)
        }
        CoreReaderState.noteDoseJournalChanged()
        doseController.revision++
        chooseCompound(added)
        editActions.saved()
    }.exceptionOrNull()?.let(::notSavedWords)

    /** Adds one, unless it is in the tray already. A due slot is there once, whatever it is keyed by. */
    fun stageDoseItem(item: StagedIntakeItem.Dose) {
        if (!busy && items.none { it.key == item.key } && item.scheduleSlotKey?.let(::holdsSlot) != true) {
            setStagingState(IntakeStagingReducer.stageAll(stagingState, listOf(item), takenAtEpochSec))
        }
    }

    /** A dose of a recipe that cannot be saved, such as one of a deleted compound. It has its row, which says [why]. */
    fun stageUnsaveable(item: StagedIntakeItem.Dose, why: String) {
        stageDoseItem(item)
        log.unsaveable = log.unsaveable + (item.key to why)
    }

    /** The due dose of [slotKey] is in the tray, so it is not offered as a dose to add. */
    fun holdsSlot(slotKey: String): Boolean = items.any { (it as? StagedIntakeItem.Dose)?.scheduleSlotKey == slotKey }

    /**
     * Puts a due dose in the tray, at the amount its row said. When the same compound is on the form, the two are one dose:
     * it leaves the form, and what was noted there goes with it. Another dose of it is chosen again, on purpose.
     */
    fun stageDueDose(due: StagedIntakeItem.Dose) {
        if (busy || editingDose != null || due.scheduleSlotKey?.let(::holdsSlot) != false) return
        if (!doseController.compoundChosen || !doseController.selectedSpec.id.equals(due.compoundSpec.id, ignoreCase = true)) return stageDoseItem(due)
        val noted = buildStagedDose(doseController, form)
        val sameRoute = noted.route == due.route
        stageDoseItem(
            due.copy(
                note = noted.note.ifBlank { due.note },
                fedState = noted.fedState,
                overrideHalfLifeHours = noted.overrideHalfLifeHours,
                injectionSite = noted.injectionSite.takeIf { sameRoute },
                injectionSiteSource = noted.injectionSiteSource.takeIf { sameRoute },
            ),
        )
        doseController.clearCompound()
    }

    /** Says [message] on the sheet, until the next save or another tab. Null takes it away. */
    fun say(message: String?) = setStatusError(message)

    /**
     * The open vials that can give [dose] on top of what the tray draws, by the core's rule. None for a dose that is not
     * injected, and none in the sample. Throws when the core cannot say.
     */
    suspend fun usableVials(dose: StagedIntakeItem.Dose): List<com.noop.biohack.DueVial> {
        if (isSample || !dose.route.takesSite) return emptyList()
        val total = drawWithTray(dose.quantity, dose.compoundSpec.id, items)
        return com.noop.core.CoreBiohack.usableLots(
            usableLotsArgs(context, zone, dose.compoundSpec.id, total, dose.route, takenAtEpochSec.takeUnless { takenIsNow }),
        ).usableLots.map { com.noop.biohack.DueVial(it) }
    }

    /** What the core says [recipeId]'s items are at the time on the sheet. */
    suspend fun recipeDoses(recipeId: String): com.noop.core.CoreBiohack.RecipeDosesResponse {
        val nowSec = GooseSessionClocks.current().nowSec()
        return com.noop.core.CoreBiohack.recipeDoses(
            com.noop.core.CoreBiohack.defaultDbPath(context.applicationContext),
            com.noop.core.CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowSec)),
            nowSec, recipeId, takenAtEpochSec.takeUnless { takenIsNow },
        )
    }

    fun stageFoods(foods: List<StagedIntakeItem.Food>) {
        setStagingState(IntakeStagingReducer.stageAll(stagingState, foods, takenAtEpochSec, getFoodMealSlot()))
    }

    fun stepTrayItem(key: String, delta: Int) {
        setStagingState(IntakeStagingReducer.stepItemCount(stagingState, key, delta))
    }

    fun clearSavedOption(): UndoableCommitReceipt? {
        val current = savedWithOption
        setSavedWithOption(null)
        return current
    }

    fun retryPartialCapture() {
        partialCapture?.let { setStagingState(it.retryDraft(stagingState)) }
        setPartialCapture(null)
    }

    fun keepDraft() {
        log.leavesForm = null
        setPendingLeaveAction(null)
        pop()
    }

    fun discardDraft() {
        log.leavesForm?.let { leave ->
            log.leavesForm = null
            log.isFormTyped = false
            pop()
            return leave()
        }
        setStagingState(IntakeStagingState.Empty)
        log.removed = emptyList()
        val leaving = getPendingLeaveAction()
        setPendingLeaveAction(null)
        pop()
        (leaving ?: onDismiss).invoke()
    }

    /** Back from the form of a vial or a program. */
    fun leaveForm() {
        if (busy) return
        letGoOfForm {
            if (openedForSchedule && path.singleOrNull() == "schedule") onDismiss() else pop()
        }
    }

    /** What was typed on such a form is never dropped without a yes. It is asked about by itself: the doses of the sheet stay. */
    private fun letGoOfForm(then: () -> Unit) {
        if (!log.isFormTyped) return then()
        log.leavesForm = then
        push("discard")
    }

    fun requestLeave(action: () -> Unit = onDismiss) {
        if (log.isFormTyped) return letGoOfForm {
            pop()
            requestLeave(action)
        }
        val dirtyDose = getOriginalDoseDraft()?.let { it != doseDraftKey() } == true
        if (stagingState is IntakeStagingState.Staging || dirtyDose) {
            setPendingLeaveAction(action)
            push("discard")
        } else if (!busy) {
            action()
        }
    }

    /** The name that [doses] are saved as a stack under, or null when they are not. */
    private fun stackNameFor(doses: List<StagedIntakeItem.Dose>): String? = doseController.saveStackName.trim().takeIf {
        doseController.saveStackExpanded && it.isNotEmpty() && it != log.loadedRecipe && doses.size >= 2 && doses.none { dose -> dose.journalQuantity != null }
    }

    /** What saving this tray under its stack name would write over for good, to ask about first. Null when nothing would go. */
    val stackLoss: LossQuestion?
        get() {
            val doses = itemsToSave.filterIsInstance<StagedIntakeItem.Dose>()
            val name = stackNameFor(doses)
            if (isSample || name == null) return null
            return PkStackBundleResolver.replacements(name, doses, doseController.loaded.stackItems, doseController.loaded.savedPresets)
                .takeIf { it.isNotEmpty() }?.let { LossQuestion.replaceStack(name, it) }
        }

    /** The one tap on Log or Save. A dose far above the usual is asked about first, and [logLargeAmounts] is the answer. */
    fun commit() {
        if (!canCommit) return
        if (dosesToWeigh().isEmpty() || !com.noop.core.CoreGoose.available) return save()
        doseController.submitting = true
        scope.launch(GooseSessionClocks.element()) {
            var weighed: List<WeighedDose>
            var large: List<LargeAmount>
            do {
                weighed = dosesToWeigh()
                large = largeAmounts(weighed, doseController.loaded.lookbackDoses.filter { it.id != editingDose?.id })
            } while (weighed != dosesToWeigh())
            doseController.submitting = false
            if (large.isEmpty()) save() else doseController.largeAmounts = large
        }
    }

    /** The wearer meant it. */
    fun logLargeAmounts() {
        doseController.largeAmounts = emptyList()
        save()
    }

    /** Back to the amount: the form, or the tray when the large dose is there. */
    fun changeLargeAmounts() {
        val onForm = doseController.largeAmounts.any { it.onForm }
        doseController.largeAmounts = emptyList()
        if (!onForm) push("tray")
    }

    /**
     * Every amount a tap on Log would store. Left out: an amount nobody recorded, an edit that keeps the amount and the
     * compound, and a tray tried again, which was asked about the first time.
     */
    private fun dosesToWeigh(): List<WeighedDose> {
        if (editingDose != null) {
            if (editingDose.journalQuantity != null || doseController.doseUnknown) return emptyList()
            val spec = doseController.selectedSpec
            val quantity = DoseQuantity(form.parsedAmount ?: return emptyList(), doseController.unit)
            val same = editingDose.compoundId == spec.id && quantity == DoseQuantity(editingDose.doseAmount, editingDose.doseUnit)
            return if (same) emptyList() else listOf(WeighedDose(spec, quantity, doseName))
        }
        if ((stagingState as? IntakeStagingState.Staging)?.replay == true) return emptyList()
        val saved = itemsToSave.ifEmpty { if (activeMode == CaptureMode.Dose) listOf(buildStagedDose(doseController, form)) else emptyList() }
        return saved.mapIndexedNotNull { index, item ->
            val dose = (item as? StagedIntakeItem.Dose)?.takeIf { !it.doseUnknown && it.journalQuantity == null && it.quantity.amount > 0.0 }
                ?: return@mapIndexedNotNull null
            WeighedDose(dose.compoundSpec, dose.totalQuantity, formatConsumerCompoundName(dose.compoundSpec.id, dose.enteredName ?: dose.compoundSpec.name), onForm = index >= items.size)
        }
    }

    private fun save() {
        if (!canCommit) return
        if (editingDose == null) followNow()
        if (editingDose != null) {
            val journalOnly = editingDose.journalQuantity != null
            val quantity = if (journalOnly || doseController.doseUnknown) 0.0 else form.parsedAmount ?: return
            val offset = if (takenAtEpochSec == editingDose.takenAtEpochSec) {
                editingDose.utcOffsetSeconds
            } else {
                zone.rules.getOffset(Instant.ofEpochSecond(takenAtEpochSec)).totalSeconds
            }
            val spec = doseController.selectedSpec
            val updated = if (journalOnly) {
                val base = editingDose.copy(note = doseController.noteText, takenAtEpochSec = takenAtEpochSec, utcOffsetSeconds = offset)
                if (!log.asksRoute && editingDose.recordedRoute != doseController.route) {
                    base.withRecordedRoute(doseController.route)
                } else {
                    base
                }
            } else {
                val built = createDoseEventForSpec(
                    id = editingDose.id,
                    spec = spec,
                    quantity = DoseQuantity(quantity, doseController.unit),
                    lotId = doseController.selectedLotId,
                    concentrationMgPerMl = strengthMgPerMl,
                    takenAtEpochSec = takenAtEpochSec,
                    route = doseController.route,
                    formulation = doseController.formulation,
                    fedState = doseController.fedState,
                    scheduleId = editingDose.scheduleId.takeIf { editingDose.compoundId == spec.id },
                    doseUnknown = doseController.doseUnknown,
                    note = doseController.noteText,
                    overrideHalfLifeHours = form.overrideHalfLifeHours ?: editingDose.overrideHalfLifeHours.takeIf { editingDose.compoundId == spec.id },
                ).copy(
                    sourceKind = editingDose.sourceKind,
                    externalRefId = editingDose.externalRefId,
                    utcOffsetSeconds = offset,
                    stack = editingDose.stack,
                    injectionSite = doseController.selectedSiteCode,
                    injectionSiteSource = doseController.selectedSiteSource,
                    presetId = doseController.dosePresetId,
                    programId = editingDose.programId,
                    scheduleStepIndex = editingDose.scheduleStepIndex,
                )
                if (log.asksRoute) built.withRouteOrigin(editingDose.routeOrigin) else built
            }
            editActions.saveDose(updated)
            return
        }

        if (hasUnstagedDose) {
            stageDoseItem()
            if (hasUnstagedDose) return
        }
        val current = stagingState
        if (current is IntakeStagingState.Staging && current.items.isNotEmpty()) {
            commitBatch(
                itemsToCommit = current.items,
                epochSec = current.takenAtEpochSec,
                mealSlot = current.mealSlot,
                replay = current.replay,
                fromSharedTray = true,
            )
        } else if (activeMode == CaptureMode.Dose) {
            when (val gate = resolveDoseCommitGate(isSample = isSample, preview = commitPreview, draftWire = pendingDraftWire, fallbackError = statusError)) {
                is DoseCommitGate.CommitViaCore -> commitSingleDoseViaCore(gate.draft, gate.preview)
                is DoseCommitGate.CommitSampleBatch -> commitBatch(
                    itemsToCommit = listOf(buildStagedDose(doseController, form)),
                    epochSec = takenAtEpochSec,
                    fromSharedTray = false,
                )
                is DoseCommitGate.Blocked -> setStatusError(gate.reason)
            }
        }
    }

    suspend fun previewDose(
        draft: com.noop.core.CoreBiohack.DoseDraftWire,
        nowMs: Long,
        lots: List<com.noop.data.VialBenchLotCardDto> = doseController.activeBenchLots,
    ): com.noop.core.CoreGoose.DoseCommitPreviewResponse = com.noop.core.CoreGoose.doseCommitPreview(
        draft = draft,
        // A vial that was closed since the dose was taken was open then. The bench does not say when it was closed, so the core's
        // answer about it (`biohack.usableLots`) goes with it. The save asks the store again.
        lotsJson = doseLotsJson(lots.map { lot -> if (log.vials.all.any { it.id == lot.id && it.canGive && it.closed != null }) lot.copy(isActiveDraw = true) else lot }),
        nowMs = nowMs,
        zone = com.noop.core.CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochMilli(nowMs)),
        zoneId = zone.id,
    )

    private suspend fun benchLots(compoundId: String, nowSec: Long): List<com.noop.data.VialBenchLotCardDto> {
        return com.noop.core.CoreBiohack.vialBench(
            dbPath = com.noop.core.CoreBiohack.defaultDbPath(context.applicationContext),
            zone = com.noop.core.CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowSec)), nowEpochSec = nowSec, compoundId = compoundId,
        ).lots
    }

    /** The core's answer for a dose from the vial [lotId], as it stands: why that one cannot give it. */
    suspend fun previewFrom(lotId: String, compoundId: String, quantity: DoseQuantity, route: Route, atSec: Long?): com.noop.core.CoreGoose.DoseCommitPreviewResponse {
        val reading = GooseSessionClocks.current().capture(zone)
        return previewDose(
            com.noop.core.CoreBiohack.DoseDraftWire(
                requestId = "vial", compoundId = compoundId, compoundName = doseController.selectedSpec.name,
                amount = com.noop.core.CoreBiohack.DoseAmountDraftWire.Known(quantity.amount, quantity.unit.name), route = route.name,
                formulation = doseController.formulation.name, lot = com.noop.core.CoreBiohack.LotDecisionWire.Confirmed(lotId),
                whenDraft = atSec?.let(com.noop.core.CoreBiohack.DoseWhenDraftWire::At) ?: com.noop.core.CoreBiohack.DoseWhenDraftWire.Now, zoneId = zone.id,
            ),
            reading.epochMs, benchLots(compoundId, reading.epochSec),
        )
    }

    /** What Goose will take for the figures that the form of a new compound leaves open, or null when it takes nothing. */
    suspend fun newCompoundAssumes(compound: com.noop.core.CoreBiohack.NewCompoundArgs): String? =
        com.noop.core.runCatchingCancellable { com.noop.core.CoreGoose.newCompoundAssumes(compound) }.getOrNull()

    /** Why the vial of the dose on the form cannot have given it at [moment], or null. One that is expired or too empty has its own way forward. */
    suspend fun vialProblemAt(moment: Long): String? {
        val draft = pendingDraftWire?.takeIf { it.lot is com.noop.core.CoreBiohack.LotDecisionWire.Confirmed } ?: return null
        val answer = com.noop.core.runCatchingCancellable {
            previewDose(draft.copy(whenDraft = com.noop.core.CoreBiohack.DoseWhenDraftWire.At(moment)), GooseSessionClocks.current().nowMs())
        }.getOrNull() ?: return null
        return if (answer.asksIfTaken == true) null else blockerProblem(answer.blockers)
    }

    /** The core's answer for a dose of the stack, at the time on the sheet. */
    suspend fun previewStaged(dose: StagedIntakeItem.Dose): com.noop.core.CoreGoose.DoseCommitPreviewResponse {
        val nowMs = GooseSessionClocks.current().nowMs()
        val draft = dose.toDraft(doseWhenWire(takenIsNow, takenAtEpochSec, nowMs / 1_000L), zone.id, dose.programId)
        return previewDose(draft.copy(takenFromVial = takenFromVial(dose)), nowMs, if (dose.lotId == null) emptyList() else benchLots(dose.compoundSpec.id, nowMs / 1_000L))
    }

    private fun commitSingleDoseViaCore(
        draft: com.noop.core.CoreBiohack.DoseDraftWire,
        preview: com.noop.core.CoreGoose.DoseCommitPreviewResponse,
    ) {
        if (partialCapture != null || busy) return
        timeBlock?.let {
            setStatusError(it)
            return
        }
        doseController.submitting = true
        setStatusError(null)
        scope.launch(GooseSessionClocks.element()) {
            val tapMs = GooseSessionClocks.current().nowMs()
            val zoneRec = com.noop.core.CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochMilli(tapMs))
            val result = com.noop.core.runCatchingCancellable {
                val contextApp = context.applicationContext
                val admission = checkNotNull(com.noop.NoopApplication.writerAdmissionOrNull(contextApp)) {
                    "Writer admission unavailable."
                }
                when (val admitted = admission.admit(com.noop.ProcessWriterAdmission.Kind.LIVE_MUTATION, expectedGeneration = missed?.generation) {
                    // "Now" files under the day it is saved on. The preview may have been drawn before 04:00, so the
                    // same draft is checked again at the tap; the core still refuses anything else that changed.
                    val atTap = if (draft.whenDraft == com.noop.core.CoreBiohack.DoseWhenDraftWire.Now) previewDose(draft, tapMs) else preview
                    blockerProblem(atTap.blockers)?.let { throw SaidRefusal(it) }
                    // `biohack.commitDose` has no place for the preset of a dose from no vial, so that one is saved by the
                    // call that has, as a save of one dose.
                    val preset = doseController.dosePresetId?.takeIf { draft.lot == com.noop.core.CoreBiohack.LotDecisionWire.NotRecorded }
                    if (preset == null) {
                        com.noop.core.CoreBiohack.commitDose(
                            dbPath = com.noop.core.CoreBiohack.defaultDbPath(contextApp),
                            zone = zoneRec,
                            draft = draft,
                            draftHash = atTap.draftHash,
                            tapEpochMs = tapMs,
                        )
                    } else {
                        val one = try {
                            GooseStoreGateway.biohackStoreOrShut(contextApp)
                                .saveAsStack(listOf(StackDose(draft, presetId = preset)), draft.requestId, zone)
                        } catch (undone: StackUndone) {
                            throw SaveUndone()
                        }
                        com.noop.core.CoreBiohack.CommitDoseResponse(
                            status = one.status, sentence = one.sentences.firstOrNull().orEmpty(), draftHash = atTap.draftHash,
                            doseId = one.doseIds.firstOrNull().orEmpty(), receipt = one.receipt,
                        )
                    }.also { answer -> requireStored(answer.status, draft) }
                }) {
                    is com.noop.ProcessWriterAdmission.AdmissionResult.Executed -> admitted.value
                    else -> error("Live dose save blocked.")
                }
            }
            doseController.submitting = false
            result.onSuccess { resp ->
                setStagingState(IntakeStagingState.Empty)
                setCommitPreview(null)
                doseController.immediateOccurrenceId = "dose_${UUID.randomUUID()}"
                CoreReaderState.noteDoseJournalChanged()
                CaptureTimingSignpost.shared.committed()
                onCommitted(undoable(resp.receipt, resp.sentence, takenAtEpochSec))
            }.onFailure { err ->
                if (err is SaveUndone) doseController.immediateOccurrenceId = "dose_${UUID.randomUUID()}"
                setStatusError(refusedWords(err, doseController::benchVialName) { doseController.selectedSpec.name }?.let(GooseFormatter::doseNotSaved) ?: notSavedWords(err))
            }
        }
    }

    /** What the core stored in one save, with the Undo of all of it. */
    private fun undoable(stored: com.noop.core.CoreBiohack.StackConfirmReceiptDto, label: String, epochSec: Long): UndoableCommitReceipt {
        val receipt = UndoableCommitReceipt(
            receiptId = stored.stackCaptureId,
            dayKey = com.noop.biohack.logicalDay(Instant.ofEpochSecond(epochSec).atZone(zone)).toString(),
            committedAtEpochMs = stored.commitUtcMs,
            undoWindowMs = IntakeCommitExecutor.UNDO_WINDOW_MS,
            summaryLabel = label,
            insertedDoseIds = stored.insertedDoseIds,
            insertedFoodIds = emptyList(),
            commitUtcMs = stored.commitUtcMs,
            undoDeadlineUtcMs = stored.undoDeadlineUtcMs,
            toastCreatedUptimeMs = try { android.os.SystemClock.elapsedRealtime() } catch (_: Throwable) { System.nanoTime() / 1_000_000L },
        )
        val dbPath = com.noop.core.CoreBiohack.defaultDbPath(context.applicationContext)
        val undoZone = zone
        receipt.boundRollback = { nowMs, _ ->
            val outcome = IntakeCommitExecutor.undoStackBatchAuthoritative(
                dbPath = dbPath, stackCaptureId = stored.stackCaptureId, zone = undoZone, committedAtMs = stored.commitUtcMs, nowUtcMs = nowMs,
            )
            val mapped = IntakeCommitExecutor.mapStackUndoOutcome(outcome)
            if (mapped is IntakeUndoResult.Undone) CoreReaderState.noteDoseJournalChanged()
            mapped
        }
        return receipt
    }

    private fun commitBatch(
        itemsToCommit: List<StagedIntakeItem>,
        epochSec: Long,
        mealSlot: String? = getFoodMealSlot(),
        replay: Boolean = false,
        fromSharedTray: Boolean,
    ) {
        if (partialCapture != null || itemsToCommit.isEmpty() || busy) return
        timeBlock?.let {
            setStatusError(it)
            return
        }
        val stagedDoses = itemsToCommit.filterIsInstance<StagedIntakeItem.Dose>()
        val namedStack = if (fromSharedTray) stackNameFor(stagedDoses) else null
        // Before the doses are logged, as on the iPhone: the wearer gives the amount or takes the stack's name away.
        namedStack?.let { PkStackBundleResolver.amountMissing(stagedDoses) }?.let {
            setStatusError(it)
            return
        }
        if (fromSharedTray) {
            (stagingState as? IntakeStagingState.Staging)?.let { cur ->
                setStagingState(IntakeStagingReducer.beginCommit(cur))
            }
        } else {
            doseController.submitting = true
        }
        setStatusError(null)
        scope.launch(GooseSessionClocks.element()) {
            val result = GooseIntakeGateway.commitStagedIntake(
                context = context,
                items = itemsToCommit,
                epochSec = epochSec,
                mealSlot = mealSlot,
                zone = zone,
                namedStack = namedStack,
                replay = replay,
                groupDoses = fromSharedTray,
            )
            doseController.submitting = false
            result.onSuccess { receipt ->
                if (fromSharedTray) {
                    setStagingState(IntakeStagingReducer.markCommitted(stagingState, receipt))
                } else {
                    setStagingState(IntakeStagingState.Empty)
                    doseController.immediateOccurrenceId = "dose_${UUID.randomUUID()}"
                }
                CoreReaderState.noteDoseJournalChanged()
                CaptureTimingSignpost.shared.committed()
                receipt.originDayKey = com.noop.biohack.logicalDay(Instant.ofEpochSecond(epochSec).atZone(zone)).toString()
                if (receipt.recoveryMessage != null) {
                    setSavedWithOption(receipt)
                } else {
                    onCommitted(receipt)
                }
            }.onFailure { err ->
                if (fromSharedTray) setStagingState(IntakeStagingReducer.markCommitFailed(stagingState))
                val refused = refusedWords(err, doseController::benchVialName) { id ->
                    stagedDoses.firstOrNull { it.compoundSpec.id.equals(id, ignoreCase = true) }?.compoundSpec?.name
                }?.let(GooseFormatter::doseNotSaved)
                if (err is CaptureSaveFailure && err.rolledBack) {
                    // Nothing from this tray is saved. The same tray can be tried again, whole.
                    setStagingState(err.retryDraft(stagingState))
                    setStatusError(refused ?: err.message)
                } else if (err is CaptureSaveFailure) {
                    setPartialCapture(err)
                } else {
                    setStatusError(refused ?: notSavedWords(err))
                }
            }
        }
    }
}

@Composable
internal fun rememberCaptureDeckPresenter(
    selectedDate: LocalDate,
    initialMode: CaptureMode = CaptureMode.Dose,
    initialFoodMode: FoodCaptureEntryMode = FoodCaptureEntryMode.Main,
    foodRequest: FoodCaptureLaunch? = null,
    initialMealSlot: String? = foodRequest?.mealSlot,
    initialAtEpochSec: Long? = foodRequest?.atEpochSec,
    initialVoiceStart: Boolean = foodRequest?.autoStartVoice ?: false,
    initialCompoundId: String? = null,
    missed: MissedDose? = null,
    initialDoseSpec: PkCompoundSpec? = null,
    initialDoseMode: GooseDoseLoggerMode = GooseDoseLoggerMode.STACK_AND_CABINET,
    initialSupplyTab: PkReconstitutionSheetTab = PkReconstitutionSheetTab.VIAL_U100,
    editingDose: DoseEvent? = null,
    editingSchedule: com.noop.biohack.pk.DoseSchedule? = null,
    writeState: DoseWriteState = DoseWriteState.Ready,
    editActions: DoseDeckActions = DoseDeckActions(),
    isSample: Boolean = false,
    zone: ZoneId = GooseSessionClocks.current().zone,
    onDismiss: () -> Unit,
    onCommitted: (UndoableCommitReceipt) -> Unit,
    onActivityAction: (GooseQuickAction) -> Unit = {},
): CaptureDeckController {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dayKey = remember(selectedDate) { DayKey.format(selectedDate) }
    val defaultEpoch = remember(selectedDate) {
        // Evaluate vial availability on the due date. The taken time still needs an explicit choice.
        editingDose?.takenAtEpochSec ?: initialAtEpochSec ?: missed?.slot?.dueAtSec
            ?: resolveDefaultCaptureEpochSec(selectedDate, GooseSessionClocks.current().now(), zone)
    }

    var activeMode by rememberSaveable(initialMode) { mutableStateOf(initialMode) }
    RegisterGooseLandscapeBlocker(
        if (activeMode == CaptureMode.Food) GooseLandscapeBlocker.FOOD_LOGGER
        else GooseLandscapeBlocker.DOSE_LOGGER,
    )
    // Not keyed on the zone: a zone change keeps the picked instant and asks for it to be confirmed.
    var takenAtEpochSec by rememberSaveable(selectedDate) { mutableLongStateOf(defaultEpoch) }
    var takenIsNow by rememberSaveable(selectedDate) {
        mutableStateOf(missed == null && editingDose == null && initialAtEpochSec == null && selectedDate == com.noop.biohack.logicalDayNow(zone))
    }
    var stagingState by rememberSaveable(dayKey, stateSaver = IntakeStagingPersistence.Saver) {
        mutableStateOf<IntakeStagingState>(IntakeStagingState.Empty)
    }
    val session = rememberSaveable { "intake-${UUID.randomUUID()}" }
    var path by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    val firstDosePane = when (initialDoseMode) {
        GooseDoseLoggerMode.STACK_AND_CABINET -> null
        GooseDoseLoggerMode.SCHEDULE -> "schedule"
        GooseDoseLoggerMode.CUSTOM -> "custom"
        GooseDoseLoggerMode.SUPPLY_AND_VIAL -> "supply"
        GooseDoseLoggerMode.HALF_LIFE_OVERRIDE -> "half-life"
    }
    var initialPaneBound by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        // A pending discard stores a callback. After restoration return to the unsaved form.
        if (path.lastOrNull() == "discard" && path.getOrNull(path.lastIndex - 1) == "schedule") {
            path = ArrayList(path.dropLast(1))
        }
        if (!initialPaneBound) {
            firstDosePane?.let { path = arrayListOf(it) }
            initialPaneBound = true
        }
    }

    var pendingLeaveAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var partialCapture by remember(dayKey) { mutableStateOf<CaptureSaveFailure?>(null) }
    var savedWithOption by remember { mutableStateOf<UndoableCommitReceipt?>(null) }
    var statusError by remember { mutableStateOf<String?>(null) }
    var commitPreview by remember(session) { mutableStateOf<com.noop.core.CoreGoose.DoseCommitPreviewResponse?>(null) }
    var saveRefusal by remember(session) { mutableStateOf<String?>(null) }
    var pendingDraftWire by remember(session) { mutableStateOf<com.noop.core.CoreBiohack.DoseDraftWire?>(null) }
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    var initialCompoundSeeded by rememberSaveable(dayKey, initialCompoundId) { mutableStateOf(false) }

    val foodPrefs = remember(context) { FoodDataPrefs(context) }
    var foodEntryMode by rememberSaveable(dayKey) {
        mutableStateOf(
            if (initialVoiceStart) FoodCaptureEntryMode.Voice else (foodRequest?.mode ?: initialFoodMode),
        )
    }
    var foodMealSlot by rememberSaveable(dayKey) { mutableStateOf(initialMealSlot) }
    var foodQuery by rememberSaveable(dayKey) { mutableStateOf("") }
    var foodCaptureState by remember(dayKey) {
        mutableStateOf(
            FoodCaptureState(
                generation = 0L,
                sourceRevision = coreRevision,
                dayISO = dayKey,
                zoneID = zone.id,
                source = if (isSample) "sample" else "core",
                missingReasons = listOf("loading"),
                draftId = null,
                barcode = null,
                requiresConsent = false,
                canSubmit = false,
                rankedIds = emptyList(),
                portionsG = emptyList(),
                sources = emptyList(),
                warnings = emptyList(),
            ),
        )
    }
    val stagedFoodIds = remember(stagingState) {
        stagingState.stagedItems.filterIsInstance<StagedIntakeItem.Food>().map { it.key }
    }
    LaunchedEffect(dayKey, coreRevision, foodQuery, stagedFoodIds, takenAtEpochSec, isSample) {
        val generation = com.noop.NoopApplication.writerAdmissionOrNull(context)?.currentGeneration() ?: 0L
        val req = FoodCaptureRequest(
            generation = generation,
            sessionId = if (isSample) "sample" else "live",
            sourceRevision = coreRevision,
            nowSec = GooseSessionClocks.current().nowSec(),
            dayISO = dayKey,
            zoneID = zone.id,
            entryId = null,
            consent = !isSample && foodPrefs.consent,
            selectedEpochSec = takenAtEpochSec,
            query = foodQuery.takeIf { it.isNotBlank() },
            stagedLineIds = stagedFoodIds,
        )
        val proj = if (isSample) {
            loadSampleFoodCapture(context, req).getOrNull()
        } else {
            com.noop.data.JournalStore.loadFoodCaptureProjection(context, req).getOrNull()
        }
        foodCaptureState = if (proj != null) {
            FoodCaptureState(
                generation = proj.generation,
                sourceRevision = proj.sourceRevision,
                dayISO = proj.dayISO,
                zoneID = proj.zoneID,
                source = proj.source,
                missingReasons = proj.missingReasons,
                draftId = proj.draftId,
                barcode = proj.barcode,
                requiresConsent = proj.requiresConsent,
                canSubmit = proj.canSubmit || stagedFoodIds.isNotEmpty(),
                rankedIds = proj.rankedIds,
                portionsG = proj.portionsG,
                sources = proj.sources,
                warnings = proj.warnings,
            )
        } else {
            foodCaptureState.copy(
                missingReasons = emptyList(),
                canSubmit = stagedFoodIds.isNotEmpty(),
            )
        }
    }
    val requestedSpec = remember(initialDoseSpec, initialCompoundId, missed) {
        missed?.spec ?: initialDoseSpec ?: initialCompoundId?.let(ClinicalCatalog::findByIdOrAlias)
    }
    // Only a placeholder until a compound is asked for or picked: `compoundChosen` keeps it off the sheet and unsaveable.
    val seedDoseSpec = requestedSpec ?: ClinicalCatalog.CAFFEINE
    val opensWithCompound = requestedSpec != null || editingDose != null
    var editSpecResolved by remember(editingDose?.id, requestedSpec) {
        mutableStateOf(editingDose == null || editingDose.journalQuantity != null || requestedSpec != null)
    }
    val doseController = rememberSaveable(
        dayKey, initialCompoundId, saver = DoseLoggerController.saver(seedDoseSpec, takenAtEpochSec),
    ) {
        DoseLoggerController(
            GooseDoseLoggerMode.STACK_AND_CABINET, initialSupplyTab, seedDoseSpec,
            // A selected slot has its own amount. An ordinary Log still starts blank.
            (editingDose?.doseAmount ?: missed?.slot?.amount?.takeIf { it.isFinite() && it > 0 })?.let(::exactAmountText).orEmpty(),
            editingDose?.doseUnit ?: missed?.slot?.unit?.let { DoseUnit.valueOf(it.name) } ?: seedDoseSpec.defaultDose.unit,
            editingDose?.recordedRoute ?: missed?.route ?: seedDoseSpec.defaultRoute,
            editingDose?.formulation ?: missed?.formulation ?: seedDoseSpec.defaultFormulation,
            editingDose?.fedState ?: FedState.AUTO, editingDose?.doseUnknown ?: false,
            editingDose?.note.orEmpty(), "", takenAtEpochSec, false,
            initialMemorySeeded = editingDose != null || missed != null,
            initialCompoundChosen = opensWithCompound,
        ).also { c ->
            c.slot = missed?.ref
            editingDose?.let { d ->
                c.selectedSiteCode = d.injectionSite
                c.selectedSiteSource = d.injectionSiteSource
                c.selectedLotId = d.lotId
                c.selectedLotPresetId = d.presetId
                c.selectedLotLabel = d.lotId?.let { "Saved vial" }
            }
        }
    }
    val log = rememberSaveable(dayKey, initialCompoundId, saver = LogDoseState.Saver) {
        LogDoseState(asksRoute = editingDose != null && editingDose.recordedRoute == null)
    }
    var originalDoseDraft by rememberSaveable(session) { mutableStateOf<String?>(null) }

    val dateFormats = rememberGooseDateFormats()
    val answerReminders = rememberDoseReminderAnswer()
    val doseZones = rememberDoseCaptureZones(selectedDate, zone, defaultEpoch,
        editing = editingDose != null || initialAtEpochSec != null, requireTime = missed != null)

    val signpostOwner = remember { Any() }
    DisposableEffect(signpostOwner) {
        CaptureTimingSignpost.shared.open(signpostOwner)
        onDispose { CaptureTimingSignpost.shared.abandon(signpostOwner) }
    }

    val controller = remember(session, selectedDate, zone, isSample, editingDose, editingSchedule, writeState) {
        CaptureDeckController(
            sessionId = session,
            missed = missed,
            openedForSchedule = initialDoseMode == GooseDoseLoggerMode.SCHEDULE,
            selectedDate = selectedDate,
            zone = zone,
            isSample = isSample,
            editingDose = editingDose,
            editingSchedule = editingSchedule,
            writeState = writeState,
            editActions = editActions,
            doseController = doseController,
            answerReminders = answerReminders,
            onDismiss = onDismiss,
            onCommitted = onCommitted,
            onActivityAction = onActivityAction,
            context = context,
            scope = scope,
            onRequestClosed = onDismiss,
            getStagingState = { stagingState },
            setStagingState = { stagingState = it },
            getTakenAtEpochSec = { takenAtEpochSec },
            setTakenAtEpochSec = { takenAtEpochSec = it },
            getTakenIsNow = { takenIsNow },
            setTakenIsNow = { takenIsNow = it },
            getActiveMode = { activeMode },
            setActiveMode = { activeMode = it },
            getPath = { path },
            setPath = { path = it },
            getOriginalDoseDraft = { originalDoseDraft },
            setOriginalDoseDraft = { originalDoseDraft = it },
            getEditSpecResolved = { editSpecResolved },
            setEditSpecResolved = { editSpecResolved = it },
            getPartialCapture = { partialCapture },
            setPartialCapture = { partialCapture = it },
            getSavedWithOption = { savedWithOption },
            setSavedWithOption = { savedWithOption = it },
            getStatusError = { statusError },
            setStatusError = { statusError = it },
            getPendingLeaveAction = { pendingLeaveAction },
            setPendingLeaveAction = { pendingLeaveAction = it },
            doseZonesTimeBlock = { captureTimeBlockReason(doseZones.timeState, zone, GooseSessionClocks.current().nowSec()) { t -> dateFormats.time(t) } },
            setZoneResolvedInstant = { epoch -> doseZones.timeState = CaptureTimeState.Resolved(Instant.ofEpochSecond(epoch), zone) },
            getCommitPreview = { commitPreview },
            getPendingDraftWire = { pendingDraftWire },
            setCommitPreview = { commitPreview = it },
            getSaveRefusal = { saveRefusal },
            log = log,
            getTimeState = { doseZones.timeState },
            setTimeUnset = { doseZones.timeState = CaptureTimeState.Unselected(selectedDate, zone) },
            getFoodState = { foodCaptureState },
            onFoodIntent = { intent ->
                val intentDraft = intent.draftId
                val intentEntity = intent.entityId
                when (intent.action) {
                    PageAction.seek -> foodQuery = intentDraft.orEmpty()
                    PageAction.selectHour -> path = ArrayList((path + "time").distinct())
                    PageAction.requestPermission -> if (!isSample) {
                        foodPrefs.consent = true
                        foodPrefs.unknownBarcodesOnline = true
                    }
                    PageAction.revoke -> if (!isSample) foodPrefs.revokeOnlineConsent()
                    PageAction.edit -> if (intentDraft != null && (intentDraft.startsWith("stage:") || intentDraft.startsWith("stage;"))) {
                        scope.launch(GooseSessionClocks.element()) {
                            val staged = resolveValidatedCaptureFoodOffMain(
                                entityId = intentEntity,
                                sampleIds = foodCaptureState.rankedIds.takeIf { isSample },
                                draftPayload = intentDraft.removePrefix("stage;").removePrefix("stage:"),
                                index = stagingState.stagedItems.size,
                            )
                            if (staged == null) {
                                statusError = "Select a food from the catalogue or enter explicit calories."
                            } else {
                                stagingState = IntakeStagingReducer.stageAll(stagingState, listOf(staged), takenAtEpochSec, foodMealSlot)
                            }
                        }
                    }
                    PageAction.save -> {
                        scope.launch(GooseSessionClocks.element()) {
                            val itemsToSave = if (stagingState.stagedItems.isNotEmpty()) {
                                stagingState.stagedItems
                            } else {
                                val single = resolveValidatedCaptureFoodOffMain(
                                    entityId = intentEntity,
                                    sampleIds = foodCaptureState.rankedIds.takeIf { isSample },
                                    draftPayload = intentDraft.orEmpty(),
                                    index = 0,
                                )
                                if (single == null) {
                                    statusError = "Select a food from the catalogue or enter explicit calories."
                                    return@launch
                                }
                                listOf(single)
                            }
                            val res = GooseIntakeGateway.commitStagedIntake(
                                context = context,
                                items = itemsToSave,
                                epochSec = takenAtEpochSec,
                                mealSlot = foodMealSlot,
                                zone = zone,
                                namedStack = null,
                            )
                            res.onSuccess { rcpt ->
                                stagingState = IntakeStagingState.Empty
                                onCommitted(rcpt)
                                onDismiss()
                            }.onFailure { err ->
                                statusError = err.message ?: "Could not save the meal."
                            }
                        }
                    }
                    else -> Unit
                }
            },
            getFoodEntryMode = { foodEntryMode },
            setFoodEntryMode = { foodEntryMode = it },
            getFoodMealSlot = { foodMealSlot },
        )
    }

    LaunchedEffect(controller, takenIsNow) {
        while (takenIsNow) {
            controller.followNow()
            kotlinx.coroutines.delay(60_000L - GooseSessionClocks.current().nowMs() % 60_000L)
        }
    }

    // What the sheet opened with. Leaving asks first once the form differs from it.
    LaunchedEffect(session) {
        val settled = missed != null || isSample || (editingDose == null && initialCompoundId == null && initialDoseSpec == null)
        if (settled && originalDoseDraft == null) originalDoseDraft = controller.doseDraftKey()
    }

    LaunchedEffect(dayKey, initialCompoundId, coreRevision, doseController.revision, isSample) {
        val shouldSeed = missed == null && !isSample && !initialCompoundSeeded && initialCompoundId != null && editingDose == null
        if (shouldSeed) {
            val loaded = GooseIntakeGateway.seedInitialCompoundOffMain(context, initialCompoundId!!) ?: return@LaunchedEffect
            initialCompoundSeeded = true
            // A compound picked while this loaded stays picked.
            loaded.first?.takeUnless { doseController.memorySeeded }?.let {
                doseController.loaded = doseController.loaded.copy(lastDoseMemory = loaded.second)
                controller.chooseCompound(it)
                if (originalDoseDraft == null) originalDoseDraft = controller.doseDraftKey()
            }
        }
    }

    val captureDate = remember(takenAtEpochSec, zone) {
        com.noop.biohack.logicalDay(Instant.ofEpochSecond(takenAtEpochSec).atZone(zone))
    }
    val captureDayKey = remember(captureDate) { captureDate.toString() }
    LaunchedEffect(captureDayKey, coreRevision, doseController.revision, isSample) {
        // The sample person has doses of their own, and the form reads those.
        if (isSample && !com.noop.ui.today.GooseSampleSandbox.isSampleActive(context)) return@LaunchedEffect
        var read: JournalResult<DoseLoggerLoadedSnapshot> = JournalResult.Shut
        val snap = resolveDoseLoggerSnapshot(doseController, captureDayKey, coreRevision, doseController.revision) {
            GooseIntakeGateway.loadDoseLoggerSnapshot(context, captureDate, captureDayKey, zone).also { read = it }.orNull()
        }
        if (snap == null) {
            // Shut, the card is in the app's place. Open, the form says that this read failed, and keeps what was typed.
            statusError = if (read == JournalResult.Failed) GooseFormatter.journalNotRead else GooseStoreGateway.journalHoldFlow().value?.message
            return@LaunchedEffect
        }
        doseController.loaded = snap
        if (editingDose != null && !editSpecResolved) {
            val id = resolveCanonicalPkCompoundId(editingDose.compoundId, snap.allCompounds)
            snap.allCompounds.firstOrNull { it.id.equals(id, true) }?.let {
                doseController.selectedSpec = it
                editSpecResolved = true
                if (originalDoseDraft == null) originalDoseDraft = controller.doseDraftKey()
            } ?: run { statusError = "This compound could not be loaded." }
        }
        if (!doseController.memorySeeded && doseController.journalName == null && doseController.selectedAlias == null) {
            val targetId = resolveCanonicalPkCompoundId(initialCompoundId, snap.allCompounds)
            val asked = targetId?.let { tid -> snap.allCompounds.firstOrNull { it.id.equals(tid, true) } }
                ?: doseController.selectedSpec.takeIf { doseController.compoundChosen }
            asked?.let(controller::chooseCompound)
        }
        if (editSpecResolved && originalDoseDraft == null) originalDoseDraft = controller.doseDraftKey()
    }

    LaunchedEffect(
        isSample,
        editingDose?.id,
        doseController.selectedSpec.id,
        doseController.compoundChosen,
        coreRevision,
        doseController.revision,
        zone.id,
    ) {
        if (isSample || !doseController.compoundChosen || editingDose != null || !com.noop.core.CoreBiohack.available) {
            doseController.activeBenchLots = emptyList()
            return@LaunchedEffect
        }
        val nowSec = GooseSessionClocks.current().nowSec()
        val zoneRec = com.noop.core.CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowSec))
        val snap = com.noop.core.runCatchingCancellable {
            com.noop.core.CoreBiohack.vialBench(
                dbPath = com.noop.core.CoreBiohack.defaultDbPath(context.applicationContext),
                zone = zoneRec,
                nowEpochSec = nowSec,
                compoundId = doseController.selectedSpec.id,
            )
        }.getOrNull()
        doseController.activeBenchLots = snap?.lots.orEmpty()
    }

    // What the core says the form may fill in or suggest, and in which units the compound can be measured.
    LaunchedEffect(
        isSample, editingDose?.id, doseController.selectedSpec.id, doseController.compoundChosen, doseController.selectedLotId, coreRevision,
        doseController.revision,
    ) {
        if (!doseController.compoundChosen) return@LaunchedEffect
        val spec = doseController.selectedSpec
        val live = !isSample && com.noop.core.CoreBiohack.available
        val lotId = doseController.selectedLotId
        val habit = if (live) com.noop.core.runCatchingCancellable { LogDoseReads.habit(context, zone, spec.id) }.getOrNull() else null
        val offered = if (!live) null else com.noop.core.runCatchingCancellable {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO + GooseSessionClocks.element()) {
                GooseStoreGateway.biohackStoreBlocking(context, "the units of a dose")?.offeredUnits(spec.id, listOfNotNull(lotId))
            }
        }.getOrNull()
        if (doseController.selectedSpec.id != spec.id) return@LaunchedEffect
        log.usual = habit?.usual?.takeIf { it.amount > 0.0 }?.let {
            UsualAmount(DoseQuantity(it.amount, com.noop.biohack.pk.DoseUnit.valueOf(it.unit.name)), isOwn = it.source == "yours")
        } ?: spec.usualDose?.takeIf { habit == null }?.let { UsualAmount(it, isOwn = false) }
        log.units = offered?.units ?: com.noop.biohack.pk.DoseUnit.entries.filter { it.family == spec.unitFamily }
        val wasAsOpened = originalDoseDraft == controller.doseDraftKey()
        if (log.asksUnit) {
            val own = habit?.lastUnit?.let { com.noop.biohack.pk.DoseUnit.valueOf(it.name) }?.takeIf { it in log.units } ?: log.units.singleOrNull()
            if (own != null) {
                doseController.unit = own
                log.asksUnit = false
            }
        }
        if (log.asksRoute) habit?.lastRoute?.let {
            doseController.route = Route.valueOf(it.name)
            log.asksRoute = false
        }
        // What the sheet filled in itself is not the wearer's change.
        if (wasAsOpened) originalDoseDraft = controller.doseDraftKey()
    }

    // The wearer's own doses at this hour, their recipes, and the sites that rested longest.
    LaunchedEffect(isSample, editingDose?.id, takenAtEpochSec / 3_600L, coreRevision, doseController.revision, doseController.loaded.initialized) {
        if (editingDose != null || !doseController.loaded.initialized) return@LaunchedEffect
        val recent = doseController.loaded.lookbackDoses
        log.usuals = com.noop.core.runCatchingCancellable { LogDoseReads.usuals(context, zone, takenAtEpochSec, isSample) }.getOrNull()
            ?: LogDoseReads.latest(recent)
        log.usualVials = if (isSample || !com.noop.core.CoreBiohack.available) emptyMap() else log.usuals.take(4).filter { it.route.takesSite }.mapNotNull { dose ->
            com.noop.core.runCatchingCancellable { LogDoseReads.onlyVial(context, zone, dose) }.getOrNull()?.let { dose.id to it }
        }.toMap()
        log.recipes = if (isSample) emptyList() else com.noop.data.CaptureRecipeReads.active(context, zone, GooseSessionClocks.current().nowSec())
    }
    LaunchedEffect(isSample, doseController.compoundChosen, doseController.route, coreRevision, doseController.revision) {
        val injected = doseController.compoundChosen && doseController.route.takesSite
        log.sites = if (!injected || isSample || !com.noop.core.CoreBiohack.available) null
        else com.noop.core.runCatchingCancellable { LogDoseReads.sites(context, zone, doseController.route) }.getOrNull()
    }

    // A dose carried over from the last one can have a unit that does not measure its compound. No form offers that unit.
    LaunchedEffect(
        isSample, editingDose?.id, doseController.selectedSpec.id, doseController.compoundChosen, doseController.unit, doseController.slot, coreRevision,
        doseController.revision,
    ) {
        if (isSample || doseController.slot != null || !doseController.compoundChosen || editingDose != null || !com.noop.core.CoreBiohack.available) return@LaunchedEffect
        val compoundId = doseController.selectedSpec.id
        val unit = doseController.unit
        val own = com.noop.core.runCatchingCancellable { GooseIntakeGateway.unitToReplaceWith(context, compoundId, unit, zone) }.getOrNull()
        // A compound or a unit chosen while this asked has an effect of its own.
        if (own != null && doseController.selectedSpec.id == compoundId && doseController.unit == unit) doseController.replaceUnit(own)
    }

    // Which vials this dose can come from. With one, the sheet opens with it picked; the wearer's own pick always stays.
    LaunchedEffect(
        isSample,
        editingDose?.id,
        doseController.selectedSpec.id,
        doseController.compoundChosen,
        doseController.amountText,
        doseController.unit,
        doseController.doseUnknown,
        doseController.route,
        doseController.selectedLotId.takeIf { doseController.lotTouched },
        doseController.slot,
        stagingState.stagedItems,
        takenAtEpochSec.takeUnless { takenIsNow },
        log.asksRoute,
        coreRevision,
        doseController.revision,
        zone.id,
    ) {
        val slotAt = takenAtEpochSec.takeIf { doseController.slot != null }
        log.slotLotsAt = null
        val amount = doseController.amountText.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 && !doseController.doseUnknown }
        if (isSample || !doseController.compoundChosen || !doseController.route.takesSite || log.asksRoute || !com.noop.core.CoreBiohack.available) {
            log.vials = DoseVials()
        } else {
            val asked = LogDoseReads.Asked(doseController.selectedSpec.id, amount?.let { DoseQuantity(it, doseController.unit) }, doseController.route)
            // With no answer the row says nothing about a vial, and the old answer does not stand beside a new amount.
            log.vials = com.noop.core.runCatchingCancellable {
                LogDoseReads.vials(context, zone, asked, takenAtEpochSec.takeUnless { takenIsNow }, controller)
            }.getOrNull() ?: DoseVials(asked)
        }
        if (editingDose != null) return@LaunchedEffect
        // Without its amount the dose keeps the vial it had: that stays on the record, and nothing goes down.
        if (doseController.doseUnknown) return@LaunchedEffect
        if (isSample || !doseController.compoundChosen || amount == null || !com.noop.core.CoreBiohack.available) {
            doseController.applyUsableLots(null)
            return@LaunchedEffect
        }
        val compoundId = doseController.selectedSpec.id
        val total = drawWithTray(DoseQuantity(amount, doseController.unit), compoundId, stagingState.stagedItems, doseController.selectedLotId.takeIf { doseController.lotTouched })
        val answer = com.noop.core.runCatchingCancellable {
            com.noop.core.CoreBiohack.usableLots(
                usableLotsArgs(context, zone, compoundId, total, doseController.route, takenAtEpochSec.takeUnless { takenIsNow }),
            )
        }.getOrNull()
        doseController.applyUsableLots(answer)
        log.slotLotsAt = slotAt
    }

    LaunchedEffect(
        isSample,
        editingDose?.id,
        doseController.selectedSpec.id,
        doseController.compoundChosen,
        doseController.journalName,
        doseController.amountText,
        doseController.unit,
        doseController.doseUnknown,
        doseController.route,
        doseController.formulation,
        doseController.fedState,
        doseController.noteText,
        doseController.overrideHalfLifeText,
        doseController.immediateOccurrenceId,
        doseController.slot,
        doseController.selectedSiteCode,
        doseController.selectedSiteSource,
        doseController.selectedLotId,
        doseController.selectedLotPresetId,
        doseController.selectedLotSource,
        doseController.activeBenchLots,
        log.takenFrom,
        log.asksUnit,
        log.asksRoute,
        takenAtEpochSec,
        takenIsNow,
        zone.id,
    ) {
        if (isSample || !doseController.compoundChosen || editingDose != null || !com.noop.core.CoreBiohack.available) {
            pendingDraftWire = null
            commitPreview = null
            return@LaunchedEffect
        }
        val parsedAmount = doseController.amountText.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
        // Only "Amount not recorded" logs an unknown amount. A blank or bad one is a mistake to fix, and a unit or a route that
        // nobody said is no answer, so there is no draft.
        if (!doseController.doseUnknown && (parsedAmount == null || log.asksUnit) || log.asksRoute) {
            pendingDraftWire = null
            commitPreview = null
            return@LaunchedEffect
        }
        val amountWire = if (doseController.doseUnknown || parsedAmount == null) {
            com.noop.core.CoreBiohack.DoseAmountDraftWire.Unrecorded
        } else {
            com.noop.core.CoreBiohack.DoseAmountDraftWire.Known(parsedAmount, doseController.unit.name)
        }
        val overrideHl = doseController.overrideHalfLifeText.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
        val nowMs = GooseSessionClocks.current().nowMs()
        val nowSec = nowMs / 1_000L
        val whenWire = doseWhenWire(takenIsNow, takenAtEpochSec, nowSec)
        val draft = com.noop.core.CoreBiohack.DoseDraftWire(
            requestId = doseController.immediateOccurrenceId,
            compoundId = doseController.selectedSpec.id,
            compoundName = doseController.journalName?.takeIf { it.isNotBlank() } ?: doseController.selectedSpec.name,
            amount = amountWire,
            route = doseController.route.name,
            formulation = doseController.formulation.name,
            fedState = doseController.fedState.name,
            site = doseController.siteDecisionWire(),
            lot = doseController.lotDecisionWire(),
            slot = doseController.slot,
            whenDraft = whenWire,
            note = doseController.noteText,
            overrideHalfLifeHours = overrideHl,
            zoneId = zone.id,
            takenFromVial = controller.formTakenFromVial,
        )
        if (draft.slot != null || pendingDraftWire?.slot != null) commitPreview = null
        pendingDraftWire = draft
        val previewRes = com.noop.core.runCatchingCancellable { controller.previewDose(draft, nowMs) }
        val nextPreview = previewRes.getOrNull()
        commitPreview = nextPreview
        if (nextPreview == null) {
            statusError = previewRes.exceptionOrNull()?.let { journalNotReadWords(it) ?: GooseFormatter.journalNotRead }
                ?: "Core dose preview unavailable — dose cannot be saved."
        } else if (statusError?.startsWith("Core dose preview") == true) {
            statusError = null
        }
    }

    // The level at bed rests on the core's bedtime, and on what the core had to assume or leave out.
    LaunchedEffect(pendingDraftWire, takenAtEpochSec / 60L, coreRevision, doseController.revision, doseController.loaded.initialized) {
        val quantity = controller.form.effectiveQuantity
        if (isSample || pendingDraftWire == null || doseController.doseUnknown || quantity.family != doseController.selectedSpec.unitFamily) {
            log.preview = null
            return@LaunchedEffect
        }
        log.preview = com.noop.core.runCatchingCancellable { LogDoseReads.preview(context, zone, controller, quantity) }.getOrNull()
    }

    val saving = controller.itemsToSave
    LaunchedEffect(
        saving, log.takenFrom, takenAtEpochSec.takeUnless { takenIsNow }, coreRevision, doseController.revision, zone.id,
    ) {
        val staged = stagingState.stagedItems.filterIsInstance<StagedIntakeItem.Dose>()
        log.staged = if (isSample || !com.noop.core.CoreBiohack.available) emptyMap()
        else staged.filter { it.key !in log.unsaveable }.mapNotNull { dose ->
            com.noop.core.runCatchingCancellable { LogDoseReads.staged(context, zone, dose, controller) }.getOrNull()?.let { dose.key to it }
        }.toMap()
    }
    LaunchedEffect(
        controller, saving, pendingDraftWire, log.takenFrom, log.staged, log.unsaveable, takenAtEpochSec, controller.busy, coreRevision, doseController.revision, zone.id,
    ) {
        saveRefusal = null
        log.refusedVial = null
        if (controller.busy || !com.noop.core.CoreBiohack.available) return@LaunchedEffect
        val nowMs = GooseSessionClocks.current().nowMs()
        log.dueSlots = emptyList()
        // A dose of the stack that cannot be saved holds all of them back, on the page of a meal too.
        saveRefusal = stagingState.stagedItems.firstNotNullOfOrNull { item -> controller.problemOf(item.key)?.let { "${item.label}: $it" } }
        if (saveRefusal != null) return@LaunchedEffect
        // With no answer the button stays on: the save asks the same again and stores all of it or nothing.
        saveRefusal = com.noop.core.runCatchingCancellable {
            controller.savingDrafts(nowMs / 1_000L)?.let { drafts ->
                val answer = GooseIntakeGateway.stackShortfalls(context, drafts, nowMs)
                // The vial holds enough for each dose, and not for all that name it.
                val short = answer.shortfalls.firstOrNull()?.takeIf { answer.refusals.isEmpty() }?.let { lack ->
                    val compound = drafts.getOrNull(lack.index)?.compoundName ?: lack.compoundName
                    "$compound: " +
                        GooseFormatter.tooLittleForAll(doseController.benchVialName(lack.lotId) ?: lack.lotLabel.ifBlank { "The vial" })
                }
                (short ?: refusedBeforeSave(answer, drafts, doseController::benchVialName)).also { why ->
                    log.refusedVial = if (why == null) null else LogDoseReads.refusedVial(answer, takenIsNow, why, controller)
                }
            }
        }.getOrNull()
        log.dueSlots = com.noop.core.runCatchingCancellable {
            controller.savingDrafts(nowMs / 1_000L)?.let { drafts ->
                com.noop.core.CoreBiohack.slotsFilledBy(
                    dbPath = com.noop.core.CoreBiohack.defaultDbPath(context.applicationContext),
                    zone = com.noop.core.CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochMilli(nowMs)), nowEpochSec = nowMs / 1_000L, drafts = drafts,
                ).slots
            }
        }.getOrNull().orEmpty()
    }

    return controller
}

/**
 * Throws when `biohack.commitDose` stored nothing and said so in its status: the slot had its dose, or this form's save had
 * been undone. The other answers, a new save and the same tap again, both mean the dose is in the journal.
 */
internal fun requireStored(status: String, draft: com.noop.core.CoreBiohack.DoseDraftWire) {
    if (status == "ALREADY_LOGGED") {
        val refusal = com.noop.core.CoreBiohack.DoseRefusalWire("slotAlreadyLogged", draft.compoundId, draft.compoundName)
        throw com.noop.core.CoreBiohackException("slotAlreadyLogged", refusal)
    }
    if (status == "UNDONE") throw SaveUndone()
}

/** This form's id belongs to a save that was undone, so the next tap needs a new one. */
internal class SaveUndone : SaidRefusal("That save was undone. Tap Log to save it again.")

/**
 * When a dose is stored. Left alone it is the moment of saving, however long the sheet has been open; a picked time is
 * that time. A picked minute that starts within the next one counts as now, because the core takes no future time.
 */
internal fun doseWhenWire(takenIsNow: Boolean, takenAtEpochSec: Long, nowEpochSec: Long): com.noop.core.CoreBiohack.DoseWhenDraftWire =
    if (takenIsNow || takenAtEpochSec in (nowEpochSec + 1)..(nowEpochSec + 60L)) com.noop.core.CoreBiohack.DoseWhenDraftWire.Now
    else com.noop.core.CoreBiohack.DoseWhenDraftWire.At(takenAtEpochSec)

private fun usableLotsArgs(
    context: Context, zone: ZoneId, compoundId: String, quantity: DoseQuantity, route: com.noop.biohack.pk.Route, atEpochSec: Long?,
): com.noop.core.CoreBiohack.UsableLotsArgs {
    val nowSec = GooseSessionClocks.current().nowSec()
    return com.noop.core.CoreBiohack.UsableLotsArgs(
        dbPath = com.noop.core.CoreBiohack.defaultDbPath(context.applicationContext),
        zone = com.noop.core.CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowSec)),
        nowEpochSec = nowSec, compoundId = compoundId, amount = quantity.amount, unit = quantity.unit, route = route, atEpochSec = atEpochSec,
    )
}

private fun doseLotsJson(lots: List<com.noop.data.VialBenchLotCardDto>): org.json.JSONArray = org.json.JSONArray().apply {
    lots.forEach { l ->
        put(
            org.json.JSONObject()
                .put("id", l.id)
                .put("compoundId", l.compoundId)
                .apply { l.presetId?.let { put("presetId", it) } }
                .put("label", l.label)
                .put("mode", l.mode.name)
                .put("initialAmount", l.initialAmount)
                .put("remainingAmount", l.remainingAmount)
                .put("lowThreshold", l.lowThreshold)
                .put("unitLabel", l.unitLabel)
                .apply { l.vialMg?.let { put("vialMg", it) } }
                .apply { l.diluentMl?.let { put("diluentMl", it) } }
                .apply { l.expiresAtEpochSec?.let { put("expiresAtEpochSec", it) } }
                .put("isActiveDraw", l.isActiveDraw),
        )
    }
}

/** Law 3 commit gate: non-sample single doses may NEVER bypass Core `doseCommitPreview` + `draftHash`. */
internal sealed interface DoseCommitGate {
    data class CommitViaCore(
        val draft: com.noop.core.CoreBiohack.DoseDraftWire,
        val preview: com.noop.core.CoreGoose.DoseCommitPreviewResponse,
    ) : DoseCommitGate

    data object CommitSampleBatch : DoseCommitGate

    data class Blocked(val reason: String) : DoseCommitGate
}

internal fun resolveDoseCommitGate(
    isSample: Boolean,
    preview: com.noop.core.CoreGoose.DoseCommitPreviewResponse?,
    draftWire: com.noop.core.CoreBiohack.DoseDraftWire?,
    fallbackError: String? = null,
): DoseCommitGate = when {
    isSample -> DoseCommitGate.CommitSampleBatch
    preview == null || draftWire == null ->
        DoseCommitGate.Blocked(fallbackError?.takeIf { it.isNotBlank() } ?: "Core dose preview unavailable — dose not saved.")
    preview.blockers.isNotEmpty() ->
        DoseCommitGate.Blocked(
            doseBlockerProblem(
                preview.blockers, compound = null,
                vial = "The vial".takeIf { draftWire.lot is com.noop.core.CoreBiohack.LotDecisionWire.Confirmed },
            ) ?: "Check the time of this dose.",
        )
    preview.draftHash.isBlank() ->
        DoseCommitGate.Blocked("Core dose preview missing draftHash — dose not saved.")
    else -> DoseCommitGate.CommitViaCore(draftWire, preview)
}

// ---- What the Log sheet holds besides the form and the tray ----

/** A row of the stack. A dose that was taken out keeps its row until the sheet closes. */
internal data class StackRow(val dose: StagedIntakeItem.Dose, val isRemoved: Boolean)

/** A dose that was taken out of the stack, and its place among all the rows. */
internal data class RemovedDose(val dose: StagedIntakeItem.Dose, val place: Int)

/** A dose that the button saves, with its draw. [vialExpired]: it was taken already, on a day after its vial's last day. */
internal data class SavingDose(val dose: StagedIntakeItem.Dose, val draw: GooseDraw?, val vialExpired: Boolean)

/** What the wearer usually takes of a compound, or with [isOwn] false what Goose lists. It stands beside the empty field. */
internal data class UsualAmount(val quantity: DoseQuantity, val isOwn: Boolean)

/** One vial of the compound on the form, by the core's own answers. */
@Immutable
internal data class DoseVial(
    val id: String,
    val presetId: String?,
    /** With what is left in it when two vials share a name. */
    val name: String,
    /** The dose on the form from this vial. */
    val draw: GooseDraw?,
    val strength: com.noop.core.CoreGoose.DrawStrengthDto?,
    val left: Double,
    val unit: com.noop.biohack.pk.DoseUnit?,
    val mixed: LocalDate?,
    val lastDay: LocalDate?,
    /** The day it was closed, for one that was open when the dose was taken. */
    val closed: LocalDate?,
    val dosesLeft: Int?,
    /** Its last day, when that is what stops the count. */
    val countedTo: LocalDate?,
    /** `mayBeOff` or `cannotFollow`: what the count cannot follow. */
    val note: String?,
    /** The core's reason why it cannot give the dose, `expiredLot` or `lotTooSmall`. */
    val refusal: String? = null,
    /** The core would save the dose after a yes to "Was it taken from this vial?". */
    val asksIfTaken: Boolean = false,
) {
    val canGive: Boolean get() = refusal == null

    fun withoutDraw(): GooseDraw = GooseFormatter.vialDraw(null, null, name, strength?.perMl, strength.unit())
}

/** The vials of the compound on the form, the one to use first on top. [asked] is the dose the answer is for. */
@Immutable
internal data class DoseVials(val asked: LogDoseReads.Asked? = null, val all: List<DoseVial> = emptyList())

/** A dose of the stack: its draw from its vial, and why it cannot be saved. */
@Immutable
internal data class StagedFacts(val draw: GooseDraw?, val vialExpired: Boolean, val problem: String?, val asksVial: Boolean)

/** Several doses, or one of the stack, name a vial that cannot give them. All that stands against the save is whether they were taken from it. */
internal data class RefusedVial(val lotId: String, val name: String, val why: String)

/** What the core says beside a level: bedtime, and what it had to assume or leave out. */
@Immutable
internal data class DosePreviewFacts(val bedEpochSec: Long, val bedAssumed: String?, val weightAssumed: String?, val leftOut: String?)

/** Where the injections went, whatever was in them. [suggested] is null while no injection has a site. */
@Immutable
internal data class DoseSites(val suggested: String?, val order: List<com.noop.data.InjectionSiteCode>, val lastUsed: Map<String, LocalDate>)

@Stable
internal class LogDoseState(
    asksUnit: Boolean = false,
    asksRoute: Boolean = false,
    takenFrom: Set<String> = emptySet(),
    removed: List<RemovedDose> = emptyList(),
    loadedRecipe: String? = null,
    noVial: Set<String> = emptySet(),
    unsaveable: Map<String, String> = emptyMap(),
    vialsExpired: Set<String> = emptySet(),
) {
    var slotLotsAt by mutableStateOf<Long?>(null)
    /** Nobody said yet in which unit, or which way. What the form holds is then no answer, and nothing is saved with it. */
    var asksUnit by mutableStateOf(asksUnit)
    var asksRoute by mutableStateOf(asksRoute)

    /** The yes to "Was it taken from this vial?": a dose of the stack by its key, the one on the form by [FORM]. */
    var takenFrom by mutableStateOf(takenFrom)
    var removed by mutableStateOf(removed)

    /** The doses of the stack that the wearer said come from no vial. Nobody is asked again which vial it was. */
    var noVial by mutableStateOf(noVial)

    /** The saved recipe the stack came from. */
    var loadedRecipe by mutableStateOf(loadedRecipe)

    /** The doses of a recipe that cannot be saved, by their key, each with why. */
    var unsaveable by mutableStateOf(unsaveable)

    /** The injections of a recipe whose every open vial has expired: they can be saved with no vial, and say why they have none. */
    var vialsExpired by mutableStateOf(vialsExpired)

    /** The form of a vial or a program holds something that is not saved, and what to do once the wearer lets go of it. */
    var programLossQuestion by mutableStateOf("Discard this program?")
    var isFormTyped by mutableStateOf(false)
    var leavesForm by mutableStateOf<(() -> Unit)?>(null)

    // What the core answered. It is read again when the sheet comes back.
    var usual by mutableStateOf<UsualAmount?>(null)
    var units by mutableStateOf<List<com.noop.biohack.pk.DoseUnit>>(emptyList())
    var vials by mutableStateOf(DoseVials())
    var staged by mutableStateOf<Map<String, StagedFacts>>(emptyMap())
    var refusedVial by mutableStateOf<RefusedVial?>(null)
    var dueSlots by mutableStateOf<List<com.noop.core.CoreBiohack.FilledSlotWire>>(emptyList())
    var preview by mutableStateOf<DosePreviewFacts?>(null)
    var sites by mutableStateOf<DoseSites?>(null)
    var usuals by mutableStateOf<List<DoseEvent>>(emptyList())

    /** The one vial that can give a usual dose now, by the dose. With several the wearer picks later, so none is named. */
    var usualVials by mutableStateOf<Map<String, String>>(emptyMap())
    var recipes by mutableStateOf<List<com.noop.core.CoreBiohack.StackRecipeWire>>(emptyList())

    /** The form holds another compound, or none: nothing said of the last one stands beside it. */
    fun formCleared() {
        asksUnit = false
        asksRoute = false
        usual = null
        units = emptyList()
        vials = DoseVials()
        preview = null
    }

    companion object {
        /** The dose on the form, in [takenFrom]. */
        const val FORM = "form"

        val Saver: androidx.compose.runtime.saveable.Saver<LogDoseState, Any> = androidx.compose.runtime.saveable.listSaver<LogDoseState, String>(
            save = { state ->
                listOf(
                    state.asksUnit.toString(), state.asksRoute.toString(), state.takenFrom.joinToString("\u001f"), state.loadedRecipe.orEmpty(),
                    state.removed.joinToString(",") { it.place.toString() },
                    if (state.removed.isEmpty()) "" else IntakeStagingPersistence.encode(IntakeStagingState.Staging(state.removed.map { it.dose }, 0L)),
                    state.noVial.joinToString("\u001f"),
                    state.unsaveable.entries.joinToString("\u001e") { "${it.key}\u001f${it.value}" }, state.vialsExpired.joinToString("\u001f"),
                )
            },
            restore = { kept ->
                val doses = kept[5].takeIf { it.isNotEmpty() }?.let(IntakeStagingPersistence::decode)?.stagedItems.orEmpty().filterIsInstance<StagedIntakeItem.Dose>()
                val places = kept[4].split(",").mapNotNull(String::toIntOrNull)
                LogDoseState(
                    kept[0].toBoolean(), kept[1].toBoolean(), kept[2].split("\u001f").filterTo(HashSet()) { it.isNotEmpty() },
                    doses.zip(places) { dose, place -> RemovedDose(dose, place) }, kept[3].ifEmpty { null },
                    kept[6].split("\u001f").filterTo(HashSet()) { it.isNotEmpty() },
                    kept[7].split("\u001e").filter { "\u001f" in it }.associate { it.substringBefore("\u001f") to it.substringAfter("\u001f") },
                    kept[8].split("\u001f").filterTo(HashSet()) { it.isNotEmpty() },
                )
            },
        )
    }
}

private fun com.noop.core.CoreGoose.DrawStrengthDto?.unit(): com.noop.biohack.pk.DoseUnit =
    this?.let { com.noop.biohack.pk.DoseUnit.valueOf(it.unit.name) } ?: com.noop.biohack.pk.DoseUnit.MG

/** A draw as the core gives it, with the vial's own name. */
internal fun drawOf(draw: com.noop.core.CoreGoose.SyringeDrawDto, vial: String): GooseDraw = GooseFormatter.vialDraw(
    draw.units, draw.milliliters, vial, draw.strength?.perMl ?: draw.concentrationMgPerMl, draw.strength.unit(),
)

/**
 * The core's answers for the Log sheet. Some are ops the app had no reader for, and some have fields that the app's own reader
 * leaves out: the day a vial was mixed or closed, the doses left in it, and what a count cannot follow.
 */
internal object LogDoseReads {
    /** The dose that vials are asked for. Without an amount there is no draw, and the vial still goes on the record. */
    data class Asked(val compoundId: String, val quantity: DoseQuantity?, val route: Route)

    @Serializable
    data class Habit(val usual: Usual? = null, val lastUnit: com.noop.data.DoseUnitCode? = null, val lastRoute: com.noop.data.RouteCode? = null) {
        @Serializable
        data class Usual(val amount: Double, val unit: com.noop.data.DoseUnitCode, val source: String)
    }

    @Serializable
    private data class Left(val count: Int, val useByIso: String? = null)

    @Serializable
    private data class Usable(
        val lotId: String, val presetId: String? = null, val label: String, val remainingAmount: Double, val unitLabel: String,
        val u100Units: Double? = null, val milliliters: Double? = null, val strength: com.noop.core.CoreGoose.DrawStrengthDto? = null,
        val mixedDayIso: String? = null, val useByIso: String? = null, val closedDayIso: String? = null, val dosesLeft: Left? = null,
    )

    @Serializable
    private data class UsableAnswer(val usableLots: List<Usable> = emptyList())

    @Serializable
    private data class Supply(
        val lotId: String, val strength: com.noop.core.CoreGoose.DrawStrengthDto? = null, val dosesLeft: Left? = null, val note: String? = null,
    )

    @Serializable
    private data class Lots(
        val lots: List<com.noop.data.InventoryLotDto> = emptyList(), val supplies: List<Supply> = emptyList(), val openLotIds: List<String> = emptyList(),
    )

    @Serializable
    private data class LeftOut(val text: String? = null)

    @Serializable
    private data class Preview(
        val bedtimeEpochSec: Long, val bedtimeAssumed: String? = null, val weightAssumed: String? = null, val dosesLeftOut: LeftOut? = null,
    )

    private enum class CaptureRead(val selector: String) {
        Habit("biohack.doseHabit"),
        Lots(com.noop.core.CoreBiohack.VIAL_LOTS),
        Usable(com.noop.core.CoreBiohack.USABLE_LOTS),
        Preview(com.noop.core.CoreBiohack.DOSE_PREVIEW),
    }

    private suspend fun ask(
        context: Context, zone: ZoneId, op: CaptureRead,
        nowSec: Long = GooseSessionClocks.current().nowSec(),
        readOp: suspend (String, String, String) -> String = { selector, args, path ->
            com.noop.core.CoreBiohack.callReadOp(selector, args, path)
        },
        fill: org.json.JSONObject.() -> Unit,
    ): String =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO + GooseSessionClocks.element()) {
            val source = CoreReaderState.readerScopeSnapshot()
            val path = com.noop.core.CoreBiohack.defaultDbPath(context.applicationContext)
            val args = org.json.JSONObject()
                .put("dbPath", path)
                .put("zone", com.noop.core.CoreGooseWire.encode(com.noop.core.CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowSec))))
                .put("nowEpochSec", nowSec)
                .apply(fill)
            val answer = readOp(op.selector, args.toString(), path)
            check(source == CoreReaderState.readerScopeSnapshot()) { "Capture source changed during read" }
            answer
        }

    private inline fun <reified T> read(raw: String): T = com.noop.core.CoreBiohack.wire.decodeFromString(kotlinx.serialization.serializer<T>(), raw)

    private fun day(iso: String?): LocalDate? = iso?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

    private fun unit(code: String): com.noop.biohack.pk.DoseUnit? =
        com.noop.biohack.pk.DoseUnit.entries.firstOrNull { it.name.equals(code, ignoreCase = true) || it.symbol.equals(code, ignoreCase = true) }

    suspend fun habit(context: Context, zone: ZoneId, compoundId: String): Habit = read(ask(context, zone, CaptureRead.Habit) { put("compoundId", compoundId) })

    private suspend fun lots(context: Context, zone: ZoneId, compoundId: String): Lots =
        read(ask(context, zone, CaptureRead.Lots) { put("compoundId", compoundId).put("activeOnly", true) })

    private suspend fun usable(context: Context, zone: ZoneId, asked: Asked, atSec: Long?): List<Usable> {
        val quantity = asked.quantity ?: return emptyList()
        return read<UsableAnswer>(
            ask(context, zone, CaptureRead.Usable) {
                put("compoundId", asked.compoundId).put("amount", quantity.amount).put("unit", quantity.unit.name).put("route", asked.route.name)
                if (atSec != null) put("atEpochSec", atSec)
            },
        ).usableLots
    }

    /**
     * The vials that can give the dose, the one to use first on top, then one that was closed since it was taken, then those that
     * hold too little or whose last day is over. An empty one, one that is not mixed and one of another compound are not listed.
     */
    suspend fun vials(context: Context, zone: ZoneId, asked: Asked, atSec: Long?, deck: CaptureDeckController): DoseVials {
        val bench = lots(context, zone, asked.compoundId)
        val supplies = bench.supplies.associateBy { it.lotId }
        val usable = usable(context, zone, asked, atSec)
        val labels = bench.lots.map { it.label } + usable.filter { it.closedDayIso != null }.map { it.label }
        fun name(label: String, left: Double, unit: String) = com.noop.ui.biohack.vialName(label, left, unit, labels)
        fun of(lot: com.noop.data.InventoryLotDto, refusal: String?, asks: Boolean): DoseVial {
            val supply = supplies[lot.id]
            return DoseVial(
                lot.id, null, name(lot.label, lot.remainingAmount, lot.unitLabel), draw = null, supply?.strength, lot.remainingAmount, unit(lot.unitLabel),
                mixed = null, day(lot.lastDayIso), closed = null, supply?.dosesLeft?.count, day(supply?.dosesLeft?.useByIso), supply?.note, refusal, asks,
            )
        }
        val giving = if (asked.quantity != null) {
            usable.map { lot ->
                val supply = supplies[lot.lotId]
                val left = supply?.dosesLeft ?: lot.dosesLeft
                val shown = name(lot.label, lot.remainingAmount, lot.unitLabel)
                DoseVial(
                    lot.lotId, lot.presetId, shown, GooseFormatter.vialDraw(lot.u100Units, lot.milliliters, shown, lot.strength?.perMl, lot.strength.unit()),
                    lot.strength, lot.remainingAmount, unit(lot.unitLabel), day(lot.mixedDayIso), day(lot.useByIso), day(lot.closedDayIso),
                    left?.count, day(left?.useByIso), supply?.note,
                )
            }
        } else {
            bench.openLotIds.mapNotNull { id -> bench.lots.firstOrNull { it.id == id } }.map { of(it, null, false) }
        }
        val rest = bench.lots.filter { lot -> !lot.isEmpty && lot.remainingAmount > 0.0 && giving.none { it.id == lot.id } }.mapNotNull { lot ->
            val quantity = asked.quantity
                ?: return@mapNotNull if (lot.isExpired) of(lot, "expiredLot", asks = true) else null
            // The core says why, by the rule that the save goes by.
            val refused = com.noop.core.runCatchingCancellable { deck.previewFrom(lot.id, asked.compoundId, quantity, asked.route, atSec) }.getOrNull()
            refused?.blockers?.firstOrNull { it == "expiredLot" || it == "lotTooSmall" }?.let { of(lot, it, refused.asksIfTaken == true) }
        }
        return DoseVials(asked, giving + rest)
    }

    suspend fun onlyVial(context: Context, zone: ZoneId, dose: DoseEvent): String? =
        usable(context, zone, Asked(dose.compoundId, DoseQuantity(dose.doseAmount, dose.doseUnit), dose.route), null)
            .filter { it.closedDayIso == null }.singleOrNull()?.label

    /** The draw of a dose of the stack, and why it cannot be saved. */
    suspend fun staged(context: Context, zone: ZoneId, dose: StagedIntakeItem.Dose, deck: CaptureDeckController): StagedFacts {
        val quantity = dose.totalQuantity.takeIf { !dose.doseUnknown && dose.journalQuantity == null && it.amount > 0.0 }
        val atSec = deck.takenAtEpochSec.takeUnless { deck.takenIsNow }
        if (dose.route.takesSite && dose.lotId == null && quantity != null && dose.key !in deck.log.noVial) {
            val open = usable(context, zone, Asked(dose.compoundSpec.id, quantity, dose.route), atSec).filter { it.closedDayIso == null }
            if (open.size > 1) return StagedFacts(null, vialExpired = false, problem = CHOOSE_A_VIAL, asksVial = true)
        }
        val answer = deck.previewStaged(dose)
        val lotId = dose.lotId
        val lot = lotId?.let { id -> lots(context, zone, dose.compoundSpec.id).let { all -> all.lots.firstOrNull { it.id == id } to all.supplies.firstOrNull { it.lotId == id } } }
        val label = lot?.first?.label ?: answer.draw?.lotLabel
        val taken = java.time.Instant.ofEpochSecond(deck.takenAtEpochSec).atZone(zone)
        val expired = day(lot?.first?.lastDayIso)?.let { com.noop.biohack.logicalDay(taken) > it } == true
        return StagedFacts(
            draw = if (lotId == null) null else answer.draw?.let { drawOf(it, label.orEmpty()) }
                ?: GooseFormatter.vialDraw(null, null, label, lot?.second?.strength?.perMl, lot?.second?.strength.unit()),
            vialExpired = expired && lotId != null && dose.key in deck.log.takenFrom,
            problem = doseBlockerProblem(answer.blockers, compound = null, vial = label)
                // The page asks whether it was taken from the vial. The button goes to that question.
                ?.takeUnless { answer.asksIfTaken == true },
            asksVial = false,
        )
    }

    /** Whether all that stands against the save is "Was it taken from this vial?", and about which vial. */
    fun refusedVial(
        answer: com.noop.core.CoreBiohack.StackShortfallsResponse, isNow: Boolean, why: String, deck: CaptureDeckController,
    ): RefusedVial? {
        val refusal = answer.refusals.firstOrNull()
        val lotId = when {
            // "Now" would say that the dose is still to be drawn, and nobody draws from an expired vial.
            refusal != null && (refusal.reason == "lotTooSmall" || refusal.reason == "expiredLot" && !isNow) -> refusal.lotId
            refusal != null -> null
            else -> answer.shortfalls.firstOrNull()?.lotId
        } ?: return null
        val label = refusal?.lotLabel ?: answer.shortfalls.firstOrNull { it.lotId == lotId }?.lotLabel
        // For the dose on the form the Vial pane says it, with every way forward, unless the doses of the stack share its vial.
        val shared = deck.itemsToSave.count { (it as? StagedIntakeItem.Dose)?.lotId == lotId } > 1
        if (deck.doseController.selectedLotId == lotId && !shared) return null
        return RefusedVial(lotId, label?.ifBlank { null } ?: "this vial", why)
    }

    suspend fun preview(context: Context, zone: ZoneId, deck: CaptureDeckController, quantity: DoseQuantity): DosePreviewFacts {
        val reading = GooseSessionClocks.current().capture(zone)
        val form = deck.doseController
        // The sheet was read with the bedtime of its own day. A dose taken on another one is asked about with that day's.
        val day = com.noop.biohack.logicalDay(Instant.ofEpochSecond(deck.takenAtEpochSec).atZone(zone))
        val bed = if (day == deck.selectedDate) form.loaded.plannedBedtimeEpochSec else bedtimeOf(context, zone, day)
        val args = com.noop.core.CoreBiohack.encode(
            com.noop.core.CoreBiohack.DosePreviewArgs(
                nowEpochSec = reading.epochSec,
                draft = com.noop.core.CoreGooseWire.DoseRecord(
                    "preview", form.selectedSpec.id, quantity.amount, quantity.unit, deck.takenAtEpochSec, form.route, form.formulation, form.fedState,
                ),
                mealEpochsSec = form.loaded.mealEpochsSec, bedtimeEpochSec = bed,
                body = com.noop.core.CoreBodyContext.Body.of(form.loaded.bodyContext),
            ),
        )
        val answer = read<Preview>(ask(context, zone, CaptureRead.Preview, reading.epochSec) { for (key in args.keys()) put(key, args.get(key)) })
        return DosePreviewFacts(answer.bedtimeEpochSec, answer.bedtimeAssumed, answer.weightAssumed, answer.dosesLeftOut?.text)
    }

    /** Null when nobody knows it: the core then assumes one, and says so. */
    private suspend fun bedtimeOf(context: Context, zone: ZoneId, day: LocalDate): Long? =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO + GooseSessionClocks.element()) {
            val logged = GooseStoreGateway.biohackStoreOrShut(context).metabolicLog(day.toString())?.bedtimeEpochSec
            com.noop.alarm.PlannedBedtime.of(context, day, zone, logged).known
        }

    /** All twelve sites, the one that rested longest first. The suggestion is one that is usual for the route. */
    suspend fun sites(context: Context, zone: ZoneId, route: Route): DoseSites {
        val nowSec = GooseSessionClocks.current().nowSec()
        suspend fun rotation(among: List<com.noop.data.InjectionSiteCode>) = com.noop.core.CoreBiohack.siteRotation(
            dbPath = com.noop.core.CoreBiohack.defaultDbPath(context.applicationContext),
            zone = com.noop.core.CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowSec)),
            // Every compound counts: a site rests from the needle, not from what was in it (DOSES-034).
            compoundId = null, route = route, allowedSites = among, nowEpochSec = nowSec, cooldownDays = com.noop.ui.biohack.SITE_REST_DAYS,
        )
        val usual = rotation(com.noop.ui.biohack.usualSites(route))
        val all = rotation(com.noop.ui.biohack.ALL_SITES)
        val known = usual.historyState?.toString()?.contains("known") == true
        val suggested = usual.recommendedSite?.takeIf { known }
        val today = com.noop.domain.LogicalDay.of(Instant.ofEpochSecond(nowSec), zone)
        return DoseSites(
            suggested?.name, listOfNotNull(suggested) + all.candidateOrder.filter { it != suggested },
            all.daysSinceBySite.mapNotNull { (site, days) -> days?.takeIf { it in 0..com.noop.ui.biohack.SITE_RECENT_DAYS }?.let { site to today.minusDays(it.toLong()) } }.toMap(),
        )
    }

    /** The doses this person takes most around this hour, by the core's own ranking. */
    suspend fun usuals(context: Context, zone: ZoneId, atSec: Long, isSample: Boolean): List<DoseEvent>? {
        if (isSample) return null
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO + GooseSessionClocks.element()) {
            val store = GooseStoreGateway.biohackStoreBlocking(context, "the usual doses") ?: return@withContext null
            com.noop.core.CoreCapture({ store }, zone)
                .suggestions(com.noop.biohack.logicalDay(Instant.ofEpochSecond(atSec).atZone(zone)), atSec, emptyList(), emptyList())
                .choices.mapNotNull { (it.command as? com.noop.core.CaptureCommand.Dose)?.template }
        }
    }

    /** Without the core there is no ranking: the last dose of each compound, the newest first. */
    fun latest(doses: List<DoseEvent>): List<DoseEvent> = doses.filter { it.isUsualDose }
        .sortedByDescending { it.takenAtEpochSec }.distinctBy { it.compoundId.lowercase(java.util.Locale.US) }
}

internal suspend fun loadSampleFoodCapture(
    context: Context,
    request: FoodCaptureRequest,
): com.noop.core.Result<com.noop.readmodel.FoodCaptureProjection, com.noop.core.CoreStoreError> =
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val sample = JournalPresenter.sampleSourceOrNull(context, LocalDate.parse(request.dayISO), ZoneId.of(request.zoneID))
        if (sample == null || sample.sessionGeneration != request.generation || request.sessionId != "sample") {
            return@withContext com.noop.core.Result.Err(com.noop.core.CoreStoreError.Stale)
        }
        val items = sample.allFoodDays().flatMap { it.meals }.flatMap { it.entries }
            .sortedByDescending { it.loggedAt }.distinctBy { it.foodId }.mapNotNull { entry ->
                val id = entry.foodId ?: return@mapNotNull null
                val grams = entry.grams?.takeIf { it.isFinite() && it > 0 } ?: return@mapNotNull null
                val nutrients = entry.per100g ?: entry.totals.mapValues { it.value * 100 / grams }
                com.noop.readmodel.CoreFoodItemView(id, "sample", entry.name, entry.brand, grams,
                    entry.portionLabel, nutrients, barcode = null)
            }
        com.noop.corebridge.FoodAdapter.foodCapture(request, items)
    }

private suspend fun resolveValidatedCaptureFoodOffMain(
    entityId: String?,
    sampleIds: List<String>?,
    draftPayload: String,
    index: Int,
): StagedIntakeItem.Food? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
    if (sampleIds != null && !draftPayload.startsWith("quick:")) {
        val ranked = sampleIds as? com.noop.readmodel.RankedFoodIds ?: return@withContext null
        val selected = ranked.itemAt(ranked.indexOf(entityId ?: return@withContext null)) ?: return@withContext null
        val prefix = "item:" + selected.id + ";grams:"
        if (selected.source != "sample" || !draftPayload.startsWith(prefix)) return@withContext null
        val grams = draftPayload.removePrefix(prefix).toDoubleOrNull()?.takeIf { it in 1.0..5_000.0 } ?: return@withContext null
        val item = com.noop.core.CoreFood.itemJson(selected.id, selected.source, selected.name, selected.brand,
            selected.servingG, selected.servingLabel, selected.per100g, null)
        return@withContext StagedIntakeItem.Food(
            key = "food:" + selected.id + ":$index", label = selected.name, item = item, grams = grams,
            portionLabel = selected.servingLabel, origin = "sample",
        )
    }
    val line = com.noop.corebridge.FoodAdapter.resolveCaptureLine(draftPayload, entityId) ?: return@withContext null
    val item = line.itemJson?.let { com.noop.core.CoreFood.item(org.json.JSONObject(it)) }
    StagedIntakeItem.Food(
        key = "food:" + (item?.id ?: line.name) + ":$index",
        label = item?.name ?: line.name,
        item = item,
        grams = line.grams,
        portionLabel = line.portionLabel,
        origin = line.origin,
        quickKcal = if (item == null) line.kcal else null,
        quickProteinG = if (item == null) line.proteinG else null,
        quickCarbsG = if (item == null) line.carbsG else null,
        quickFatG = if (item == null) line.fatG else null,
    )
}
