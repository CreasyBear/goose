package com.noop.ui.biohack

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.noop.biohack.BiohackStore
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.PkPreset
import com.noop.biohack.SaidRefusal
import com.noop.biohack.UndoAnswer
import com.noop.biohack.UndoableOperation
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.deleted
import com.noop.biohack.format.notUndone
import com.noop.biohack.journalNotWrittenWords
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.core.CoreReaderState
import com.noop.core.CoreStoreError
import com.noop.core.StoreFailure
import com.noop.core.runCatchingCancellable
import com.noop.data.GooseStoreGateway
import com.noop.data.JournalStore
import com.noop.ui.LocalGooseNotices
import com.noop.ui.capture.GooseCaptureDeck
import com.noop.ui.designsystem.GooseState
import com.noop.ui.designsystem.StateSpec
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseListRow
import com.noop.ui.designsystem.components.GooseRowKind
import com.noop.ui.journal.JournalUndo
import com.noop.ui.presenter.CaptureMode
import com.noop.ui.presenter.ProgramSource
import com.noop.ui.presenter.SupplyReads
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The day a dose's time is edited on: the 04:00 day it is in, on this phone's clock. The page's own day may be another
 * one (a list that names calendar dates, a dose logged abroad), and a 01:00 dose edited on it would jump a day.
 */
internal fun doseEditDay(dose: DoseEvent, zone: ZoneId): LocalDate =
    com.noop.biohack.logicalDay(Instant.ofEpochSecond(dose.takenAtEpochSec).atZone(zone))

@Composable
internal fun DoseCaptureDeck(
    isSample: Boolean,
    writeState: DoseWriteState = DoseWriteState.Ready,
    onJournalOnly: (() -> Unit)? = null,
    selectedDate: LocalDate,
    zone: ZoneId,
    allCompounds: List<PkCompoundSpec>,
    overrides: Map<String, PkCompoundOverride>,
    scheduledSuggestions: List<PkScheduledDoseSuggestion>,
    initialMode: PkSheetMode = PkSheetMode.LOG_DOSE,
    initialCompoundId: String? = null,
    missed: com.noop.ui.presenter.MissedDose? = null,
    editingDose: DoseEvent? = null,
    editingSchedule: com.noop.biohack.pk.DoseSchedule? = null,
    recentCompoundIds: Set<String> = emptySet(),
    savedPresets: List<PkPreset> = emptyList(),
    inventoryByCompoundId: Map<String, PkInventoryItem> = emptyMap(),
    initialSupplyTab: PkReconstitutionSheetTab? = null,
    onOpenReconstitutionSheet: ((compoundId: String, tab: PkReconstitutionSheetTab) -> Unit)? = null,
    onCommittedReceipt: ((UndoableCommitReceipt) -> Unit)? = null,
    onDismiss: () -> Unit,
    onSaveDose: (DoseEvent) -> Unit,
    onDeleteDose: (String) -> Unit,
    /** The store has a program, a compound or a half-life that was set here. */
    onSaved: () -> Unit,
) {
    GooseCaptureDeck(
        selectedDate = editingDose?.let { doseEditDay(it, zone) } ?: selectedDate,
        initialMode = CaptureMode.Dose,
        zone = zone,
        isSample = isSample,
        initialCompoundId = initialCompoundId,
        missed = missed,
        initialDoseSpec = allCompounds.firstOrNull { it.id.equals(initialCompoundId, ignoreCase = true) },
        initialDoseMode = initialMode.toDoseLoggerMode(initialSupplyTab),
        initialSupplyTab = initialSupplyTab ?: PkReconstitutionSheetTab.VIAL_U100,
        editingDose = editingDose,
        editingSchedule = editingSchedule,
        writeState = writeState,
        editActions = DoseDeckActions(onSaveDose, onDeleteDose, onJournalOnly) {
            onSaved()
            // Opened only for that form, the sheet is done. Opened to log, it keeps the dose that was being set.
            if (initialMode != PkSheetMode.LOG_DOSE) onDismiss()
        },
        onDismiss = onDismiss,
        onCommitted = { receipt ->
            receipt.originDayKey = selectedDate.toString()
            onCommittedReceipt?.invoke(receipt)
            onDismiss()
        },
    )
}

/** Why a save did not happen, on a form that keeps what was typed. */
internal fun notSavedWords(e: Throwable): String = doseNotSaved(e) ?: "Not saved. ${journalNotWrittenWords(e)}"

@Composable
internal fun DoseDeckResources(
    key: String,
    controller: DoseLoggerController,
    date: LocalDate,
    zone: ZoneId,
    actions: DoseDeckActions,
    answerReminders: (Boolean) -> Unit,
    editingSchedule: DoseSchedule? = null,
    pop: () -> Unit,
    leaveForm: () -> Unit = pop,
    onLossQuestion: (String) -> Unit = {},
    /** Whether the form of a vial or a program holds something that is not saved. */
    onEdited: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    var failures by remember { mutableIntStateOf(0) }
    var removed by remember { mutableStateOf<UndoableOperation?>(null) }
    val loaded = controller.loaded
    val spec = controller.selectedSpec
    val compounds = loaded.allCompounds.ifEmpty { listOf(spec) }
    /** Runs [mutation], and only when the store has it closes the pane. A failure keeps the form as it is, with the reason above it. */
    fun write(close: Boolean = false, saved: () -> Unit = {}, mutation: suspend () -> Unit) {
        if (controller.submitting) return
        controller.submitting = true
        error = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { mutation() }
                controller.revision++
                CoreReaderState.noteDoseJournalChanged()
                if (close) pop()
                saved()
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (e: Exception) {
                failures++
                error = if (key == "schedule" && e is StoreFailure && e.reason == CoreStoreError.Stale) {
                    "The journal changed. Reopen this program to review the latest values."
                } else if (com.noop.ui.today.GooseSampleSandbox.isSampleActive(context) &&
                    e.message?.let { it.contains("read-only", ignoreCase = true) && !it.startsWith("Sample Mode") } == true
                ) {
                    "Vials are read-only in Sample Mode."
                } else {
                    notSavedWords(e)
                }
            } finally {
                controller.submitting = false
            }
        }
    }
    /** Deletes at once, and offers the Undo of it. The core keeps what every delete took away for as long as the offer stands. */
    fun remove(delete: (BiohackStore) -> Unit) {
        removed = null
        write {
            val store = GooseStoreGateway.biohackStoreOrShut(context)
            val nowMs = com.noop.domain.GooseSessionClocks.current().nowMs()
            val before = store.undoable(nowMs).mapTo(HashSet()) { it.id }
            delete(store)
            removed = store.undoable(nowMs).filter { it.id !in before }.maxByOrNull { it.madeAtMs }
        }
    }
    removed?.let { gone ->
        GooseListRow(
            title = GooseFormatter.deleted(gone.name), kind = GooseRowKind.Fact(), inSheet = true,
            action = GooseAction("Undo", spoken = "Undo, ${GooseFormatter.deleted(gone.name)}", enabled = !controller.submitting) {
                write {
                    val answer = GooseStoreGateway.biohackStoreOrShut(context).undo(gone.id, com.noop.domain.GooseSessionClocks.current().nowMs())
                    if (answer is UndoAnswer.ChangedSince) throw SaidRefusal(GooseFormatter.notUndone(answer.name, answer.atMs / 1_000, zone))
                    removed = null
                }
            },
        )
    }
    error?.let {
        GooseState(StateSpec(StateSpec.Kind.StatusBanner, it, status = StateSpec.Status.Warning)) {}
    }
    when (key) {
        "schedule" -> {
            val notices = LocalGooseNotices.current
            var source by remember(editingSchedule?.id, zone) { mutableStateOf<ProgramSource?>(null) }
            var retry by remember { mutableIntStateOf(0) }
            var openedRevision by rememberSaveable { mutableStateOf<Long?>(null) }
            var openedGeneration by rememberSaveable { mutableStateOf<Long?>(null) }
            val openedZone = rememberSaveable { zone.id }
            val openedDay = rememberSaveable { date.toEpochDay() }
            val openedId = rememberSaveable { editingSchedule?.id.orEmpty() }
            LaunchedEffect(editingSchedule?.id, zone, retry) {
                error = null
                source = runCatchingCancellable {
                    if (openedZone != zone.id || openedId != editingSchedule?.id.orEmpty()) throw StoreFailure(CoreStoreError.Stale)
                    val current = SupplyReads.programEditor(context, zone, editingSchedule)
                    if (openedRevision != null && (current.generation != openedGeneration || current.revision != openedRevision)) {
                        throw StoreFailure(CoreStoreError.Stale)
                    }
                    openedGeneration = current.generation
                    openedRevision = current.revision
                    onLossQuestion(current.lossQuestion)
                    current
                }.getOrElse {
                    error = when {
                        it is StoreFailure && it.reason == CoreStoreError.Stale -> "This program changed. Reopen it before editing."
                        it is SaidRefusal -> it.message ?: "This program cannot be edited."
                        com.noop.ui.today.GooseSampleSandbox.isSampleActive(context) -> "Programs are read-only in Sample Mode."
                        else -> "The program could not be loaded."
                    }
                    null
                }
            }
            val opened = source
            if (opened == null) {
                if (error == null) GooseState(StateSpec(StateSpec.Kind.StatusBanner, "Loading program…")) {}
                else CaptureSecondary(text = "Try again", onClick = { retry++ }, modifier = androidx.compose.ui.Modifier)
            } else ProgramEditorHost(
                LocalDate.ofEpochDay(openedDay), zone, opened.compounds, spec.id, loaded.recentCompoundIds, answerReminders,
                onSaveSchedule = { schedule ->
                    write(close = true, saved = actions.saved) {
                        val receipt = SupplyReads.saveProgram(context, opened, schedule)
                        withContext(Dispatchers.Main.immediate) {
                            JournalUndo.announce(context, notices, zone, title = "Program saved") { it.id == receipt }
                        }
                    }
                },
                editingSchedule = opened.editing,
                existingScheduleCompoundIds = opened.activeCompounds,
                onDismiss = leaveForm,
                failures = failures,
                onEdited = onEdited,
            )
        }
        "half-life" -> HalfLifeOverridePane(compounds, loaded.overrides, spec.id,
            onSaveOverride = { override ->
                write(close = true, saved = actions.saved) { JournalStore.mutateBiohackStore(context) { it.upsertCompoundOverride(override) } }
            },
            onDeleteOverride = { id ->
                remove { it.deleteCompoundOverride(id) }
            },
            failures = failures,
        )
        "supply" -> DoseSupplyPane(
            allCompounds = compounds, savedPresets = loaded.savedPresets,
            inventoryByCompoundId = loaded.inventoryByCompoundId, initialCompoundId = spec.id,
            initialTab = controller.supplyTab,
            onSavePreset = { preset -> write { GooseStoreGateway.biohackStoreOrShut(context).upsertPreset(preset) } },
            onDeletePreset = { id -> remove { it.deletePreset(id) } },
            onApplyPresetDose = { id, quantity, _, presetId ->
                compounds.firstOrNull { it.id.equals(id, ignoreCase = true) }?.let { picked ->
                    if (controller.applyPresetDose(picked, quantity, loaded.lastDoseMemory, presetId)) pop()
                    else error = "${picked.name} is not measured in ${quantity.unit.symbol}. The dose was not changed."
                }
            },
            onReconstituteVial = { args ->
                if (com.noop.ui.today.GooseSampleSandbox.isSampleActive(context)) {
                    error = "Vials are read-only in Sample Mode."
                } else {
                    write(close = true) {
                        val app = context.applicationContext
                        val admission = checkNotNull(com.noop.NoopApplication.writerAdmissionOrNull(app)) { "Writer admission unavailable." }
                        val res = admission.admit(com.noop.ProcessWriterAdmission.Kind.LIVE_MUTATION) {
                            com.noop.core.CoreBiohack.reconstituteVial(
                                args.copy(
                                    dbPath = com.noop.core.CoreBiohack.defaultDbPath(app),
                                    zone = com.noop.core.CoreGooseWire.ZoneRecord.of(zone, com.noop.domain.GooseSessionClocks.current().now()),
                                ),
                            )
                        }
                        check(res is com.noop.ProcessWriterAdmission.AdmissionResult.Executed) { "Vial save blocked." }
                        com.noop.biohack.BiohackMutationSignal.noteCommitted()
                    }
                }
            },
            onSaveInventory = { item -> write { JournalStore.mutateBiohackStore(context) { it.upsertInventory(item) } } },
            onDeleteInventory = { id -> remove { it.deleteInventory(id) } },
            selectedSiteCode = controller.selectedSiteCode,
            selectedLotId = controller.selectedLotId,
            onSelectSite = { code, src -> controller.selectSite(code, src) },
            onSelectLot = { lot, src -> controller.selectLot(lot, src) },
            onLotsLoaded = { lots -> controller.activeBenchLots = lots },
            usableLotIds = controller.usableLots?.mapTo(HashSet()) { it.lotId },
            onEdited = onEdited,
        )
    }
}
