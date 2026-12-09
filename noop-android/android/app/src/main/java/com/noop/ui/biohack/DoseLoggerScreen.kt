package com.noop.ui.biohack

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.PkPreset
import com.noop.biohack.StackChangedException
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.today.CaptureOption
import com.noop.ui.today.CaptureOptionPrompt
import com.noop.ui.today.CaptureSaveFailure
import com.noop.ui.today.CaptureSaveRecovery
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.RegisterGooseLandscapeBlocker
import com.noop.ui.today.applyCaptureTimestampEdit
import com.noop.ui.today.formatCompactDecimal
import com.noop.ui.nutrition.prepareStagedItemsForCommitOffMain
import com.noop.ui.today.resolveDefaultCaptureEpochSec
import com.noop.ui.today.resolveEffectiveCaptureEpochSec
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun DoseEditorSheet(
    writeState: DoseWriteState = DoseWriteState.Ready,
    onJournalOnly: (() -> Unit)? = null,
    selectedDate: LocalDate,
    zone: ZoneId,
    allCompounds: List<PkCompoundSpec>,
    overrides: Map<String, PkCompoundOverride>,
    scheduledSuggestions: List<PkScheduledDoseSuggestion>,
    initialMode: PkSheetMode = PkSheetMode.LOG_DOSE,
    initialCompoundId: String? = null,
    editingDose: DoseEvent? = null,
    recentCompoundIds: Set<String> = emptySet(),
    savedPresets: List<PkPreset> = emptyList(),
    inventoryByCompoundId: Map<String, PkInventoryItem> = emptyMap(),
    initialSupplyTab: PkReconstitutionSheetTab? = null,
    onOpenReconstitutionSheet: ((compoundId: String, tab: PkReconstitutionSheetTab) -> Unit)? = null,
    onCommittedReceipt: ((UndoableCommitReceipt) -> Unit)? = null,
    onDismiss: () -> Unit,
    onSaveDose: (DoseEvent) -> Unit,
    onDeleteDose: (String) -> Unit,
    onSaveSchedule: (DoseSchedule) -> Unit,
    onSaveCustomCompound: (PkCompoundSpec) -> Unit,
    onSaveOverride: (PkCompoundOverride) -> Unit,
    onDeleteOverride: (String) -> Unit,
) {
    val mappedMode = remember(initialMode, initialSupplyTab) { initialMode.toDoseLoggerMode(initialSupplyTab) }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        DoseWriteStatus(writeState, onJournalOnly)
        DoseLoggerScreen(
            selectedDate = selectedDate,
            onDismiss = onDismiss,
            onCommitted = { receipt ->
                receipt.originDayKey = selectedDate.toString()
                onCommittedReceipt?.invoke(receipt)
                onDismiss()
            },
            zone = zone,
            initialMode = mappedMode,
            initialSupplyTab = initialSupplyTab ?: PkReconstitutionSheetTab.VIAL_U100,
            initialCompoundId = initialCompoundId,
            editingDose = editingDose,
            onDirectSaveEditedDose = onSaveDose,
            onDirectDeleteEditedDose = onDeleteDose,
            onDirectSaveSchedule = onSaveSchedule,
            onDirectSaveCustomCompound = onSaveCustomCompound,
            onDirectSaveOverride = onSaveOverride,
            onDirectDeleteOverride = onDeleteOverride,
            showTopChrome = true,
        )
    }
}

@Composable
internal fun DoseLoggerScreen(
    selectedDate: LocalDate,
    onDismiss: () -> Unit,
    onCommitted: (UndoableCommitReceipt) -> Unit,
    zone: ZoneId = ZoneId.systemDefault(),
    initialMode: GooseDoseLoggerMode = GooseDoseLoggerMode.STACK_AND_CABINET,
    initialSupplyTab: PkReconstitutionSheetTab = PkReconstitutionSheetTab.VIAL_U100,
    initialCompoundId: String? = null,
    initialAtEpochSec: Long? = null,
    editingDose: DoseEvent? = null,
    sharedStagingState: IntakeStagingState? = null,
    onSharedStagingChange: ((IntakeStagingState) -> Unit)? = null,
    onExternalTakenAtChange: ((Long) -> Unit)? = null,
    onOpenAnalytics: (() -> Unit)? = null,
    onDirectSaveEditedDose: ((DoseEvent) -> Unit)? = null,
    onDirectDeleteEditedDose: ((String) -> Unit)? = null,
    onDirectSaveSchedule: ((DoseSchedule) -> Unit)? = null,
    onDirectSaveCustomCompound: ((PkCompoundSpec) -> Unit)? = null,
    onDirectSaveOverride: ((PkCompoundOverride) -> Unit)? = null,
    onDirectDeleteOverride: ((String) -> Unit)? = null,
    externalController: DoseLoggerController? = null,
    showTopChrome: Boolean = true,
) {
    RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.DOSE_LOGGER)
    BindModelClock()
    val tokens = GooseTheme.tokens
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val dayKey = remember(selectedDate) { selectedDate.toString() }
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    // D25: held above the mode switch, so a notification grant that returns after Save leaves SCHEDULE still reconciles.
    val answerReminders = rememberDoseReminderAnswer()

    val defaultEpoch = remember(selectedDate, editingDose?.id, initialAtEpochSec, zone) {
        editingDose?.takenAtEpochSec ?: initialAtEpochSec ?: resolveDefaultCaptureEpochSec(selectedDate, Instant.now(), zone)
    }
    val seedSpec = remember(initialCompoundId, editingDose?.compoundId) {
        val raw = editingDose?.compoundId ?: initialCompoundId
        raw?.let { PkCompoundCatalog.findByIdOrAlias(it) } ?: PkCompoundCatalog.CAFFEINE
    }

    val controller = externalController ?: rememberSaveable(
        dayKey, initialMode, editingDose?.id, saver = DoseLoggerController.saver(seedSpec, defaultEpoch),
    ) {
        val sameSpec = editingDose != null
        val initAmt = if (sameSpec) editingDose!!.doseAmount else seedSpec.defaultDose.amount
        val initUnit = if (sameSpec && editingDose!!.doseUnit.family == seedSpec.unitFamily) editingDose.doseUnit else seedSpec.defaultDose.unit
        DoseLoggerController(
            initialMode = if (editingDose != null) GooseDoseLoggerMode.STACK_AND_CABINET else initialMode,
            initialSupplyTab = initialSupplyTab,
            initialSpec = seedSpec,
            initialAmountText = formatCompactDecimal(initAmt, 2),
            initialUnit = initUnit,
            initialRoute = editingDose?.route ?: seedSpec.defaultRoute,
            initialFormulation = editingDose?.formulation ?: seedSpec.defaultFormulation,
            initialFedState = editingDose?.fedState ?: FedState.AUTO,
            initialDoseUnknown = editingDose?.doseUnknown ?: false,
            initialNoteText = editingDose?.note.orEmpty(),
            initialOverrideText = editingDose?.overrideHalfLifeHours?.let { formatCompactDecimal(it, 2) }.orEmpty(),
            initialEpochSec = defaultEpoch,
            initialOptionsExpanded = editingDose != null && (editingDose.doseUnknown || editingDose.note.isNotBlank() || editingDose.fedState != FedState.AUTO),
            initialMemorySeeded = editingDose != null,
        )
    }

    var localStaging by rememberSaveable(dayKey, stateSaver = IntakeStagingPersistence.Saver) {
        mutableStateOf<IntakeStagingState>(IntakeStagingState.Empty)
    }
    var savedWithOption by remember(dayKey) { mutableStateOf<UndoableCommitReceipt?>(null) }
    var partialCapture by remember(dayKey) { mutableStateOf<CaptureSaveFailure?>(null) }
    val activeStaging = sharedStagingState ?: localStaging
    fun updateStaging(next: IntakeStagingState) {
        if (onSharedStagingChange != null) onSharedStagingChange(next) else localStaging = next
    }

    LaunchedEffect(initialAtEpochSec, editingDose?.id) {
        if (editingDose == null && initialAtEpochSec != null && controller.takenAtEpochSec != initialAtEpochSec) {
            controller.takenAtEpochSec = initialAtEpochSec
        }
    }

    val effectiveTakenAtEpochSec = if (editingDose != null) controller.takenAtEpochSec else resolveEffectiveCaptureEpochSec(
        stagingState = activeStaging,
        externalTakenAtEpochSec = if (!showTopChrome) initialAtEpochSec else null,
        controllerTakenAtEpochSec = controller.takenAtEpochSec,
    )
    val captureDate = Instant.ofEpochSecond(effectiveTakenAtEpochSec).atZone(zone).toLocalDate()
    val captureDayKey = captureDate.toString()

    LaunchedEffect(captureDayKey, coreRevision, controller.revision) {
        val snap = resolveDoseLoggerSnapshot(controller, captureDayKey, coreRevision, controller.revision) {
            withContext(Dispatchers.IO) { loadDoseLoggerSnapshotOffMain(context, captureDate, captureDayKey, zone) }
        }
        controller.loaded = snap
        if (!controller.memorySeeded && controller.journalName == null && controller.selectedAlias == null) {
            controller.memorySeeded = true
            val targetId = resolveCanonicalPkCompoundId(initialCompoundId, snap.allCompounds)
            val resolvedSpec = targetId?.let { tid -> snap.allCompounds.firstOrNull { it.id.equals(tid, true) } } ?: controller.selectedSpec
            controller.applyCompoundSelection(resolvedSpec, snap.lastDoseMemory)
        } else if (editingDose != null) {
            val editCid = resolveCanonicalPkCompoundId(editingDose.compoundId, snap.allCompounds) ?: editingDose.compoundId
            snap.allCompounds.firstOrNull { it.id.equals(editCid, true) }?.let { controller.selectedSpec = it }
        }
    }

    fun requestClose() {
        if (showTopChrome && activeStaging is IntakeStagingState.Staging) controller.discardConfirmOpen = true
        else if (!controller.submitting) onDismiss()
    }
    BackHandler(enabled = showTopChrome) { requestClose() }

    fun commitStagedItems(itemsToCommit: List<StagedIntakeItem>, epochSec: Long = effectiveTakenAtEpochSec, trayCommit: Boolean = false) {
        if (partialCapture != null || itemsToCommit.isEmpty() || controller.submitting) return
        controller.submitting = true
        controller.statusNotice = null
        val trayDoses = itemsToCommit.filterIsInstance<StagedIntakeItem.Dose>()
        val customStackName = controller.saveStackName.trim().takeIf {
            trayCommit && controller.saveStackExpanded && it.isNotEmpty() && trayDoses.size >= 2 && trayDoses.none { d -> d.journalQuantity != null }
        }
        val writerDispatcher = Dispatchers.IO
        scope.launch {
            val result = withContext(writerDispatcher) {
                runCatchingCancellable {
                    val preparedItems = prepareStagedItemsForCommitOffMain(context, itemsToCommit)
                    val bioStore = BiohackStoreProvider.get(context)
                    val foodBackend = CoreFoodIntakeBackend(context.applicationContext)
                    val receipt = IntakeCommitExecutor.commit(
                        items = preparedItems, takenAtEpochSec = epochSec,
                        dayKey = Instant.ofEpochSecond(epochSec).atZone(zone).toLocalDate().toString(),
                        mealSlot = (activeStaging as? IntakeStagingState.Staging)?.mealSlot,
                        biohackStore = bioStore, foodBackend = foodBackend, namedStack = customStackName, zone = zone,
                    )
                    if (customStackName != null) {
                        val stagedDoses = preparedItems.filterIsInstance<StagedIntakeItem.Dose>()
                        if (stagedDoses.isNotEmpty()) CaptureOption.savePreset(receipt, customStackName, stagedDoses, epochSec, bioStore, writerDispatcher)
                    }
                    receipt
                }
            }
            controller.submitting = false
            result.onSuccess { receipt ->
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                updateStaging(IntakeStagingState.Empty)
                controller.immediateOccurrenceId = "dose_${UUID.randomUUID()}"
                controller.saveStackExpanded = false; controller.saveStackName = ""; controller.revision++
                CoreReaderState.noteDataChanged()
                if (receipt.pendingOption == null) onCommitted(receipt) else savedWithOption = receipt
            }.onFailure {
                val failure = it as? CaptureSaveFailure
                if (failure != null) {
                    partialCapture = failure.takeIf { f -> f.receipt.recoveryMessage != null }
                    updateStaging(failure.retryDraft(activeStaging))
                }
                controller.statusNotice = failure?.message ?: (it as? StackChangedException)?.message ?: "Unable to log dose. Check values and retry."
            }
        }
    }

    val rootMod = if (showTopChrome) { Modifier.statusBarsPadding().navigationBarsPadding().imePadding() } else Modifier
    Column(modifier = Modifier.fillMaxSize().background(tokens.surfaceInstrument).then(rootMod)) {
        CaptureOptionPrompt(savedWithOption) { primary -> savedWithOption = null; onCommitted(primary) }
        CaptureSaveRecovery(partialCapture) {
            partialCapture?.let { updateStaging(it.retryDraft(activeStaging)) }
            partialCapture = null
            controller.statusNotice = "The intake was not saved. Retry when ready."
        }
        if (showTopChrome) {
            DoseLoggerChrome(
                dayKey = captureDayKey, editing = editingDose != null, discardConfirmOpen = controller.discardConfirmOpen,
                stagedCount = activeStaging.stagedItems.size, onKeepEditing = { controller.discardConfirmOpen = false },
                onConfirmDiscard = { controller.discardConfirmOpen = false; updateStaging(IntakeStagingState.Empty); onDismiss() },
                onClose = ::requestClose,
            )
        }
        if (editingDose == null && controller.mode != GooseDoseLoggerMode.STACK_AND_CABINET) {
            GooseUnderlineTabs(items = GooseDoseLoggerMode.entries.map { it to it.label }, selected = controller.mode, onSelect = { controller.mode = it }, modifier = Modifier.fillMaxWidth())
        }
        if (partialCapture == null) controller.statusNotice?.let { message ->
            Text(message, style = GooseType.Caption.copy(color = tokens.signalWarning), modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4))
        }

        val bottomTrayClearance = GooseSpacing.S24 + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        when (controller.mode) {
            GooseDoseLoggerMode.STACK_AND_CABINET -> DoseStackAndCabinetBody(
                controller = controller, selectedDate = selectedDate, dayKey = captureDayKey, zone = zone,
                effectiveTakenAtEpochSec = effectiveTakenAtEpochSec, showTopChrome = showTopChrome, editingDose = editingDose,
                activeStaging = activeStaging, isSharedTray = sharedStagingState != null, onUpdateStaging = ::updateStaging,
                onTakenAtChange = { nextEpochSec ->
                    val (syncedEpoch, nextStaging) = applyCaptureTimestampEdit(activeStaging, nextEpochSec)
                    controller.takenAtEpochSec = syncedEpoch; onExternalTakenAtChange?.invoke(syncedEpoch); updateStaging(nextStaging)
                },
                onCommitItems = { items, at -> commitStagedItems(items, at) },
                onSaveEditedDose = { changes ->
                    val previous = checkNotNull(editingDose)
                    val updated = changes.copy(
                        utcOffsetSeconds = if (previous.takenAtEpochSec == changes.takenAtEpochSec) previous.utcOffsetSeconds
                        else zone.rules.getOffset(Instant.ofEpochSecond(changes.takenAtEpochSec)).totalSeconds,
                    )
                    if (onDirectSaveEditedDose != null) onDirectSaveEditedDose(updated) else scope.launch {
                        withContext(Dispatchers.IO) { BiohackStoreProvider.get(context).updateDose(updated) }
                        CoreReaderState.noteDoseJournalChanged(); onDismiss()
                    }
                },
                onDeleteEditedDose = { id ->
                    if (onDirectDeleteEditedDose != null) onDirectDeleteEditedDose(id) else scope.launch {
                        DoseWriteOwner().deleteDose(context, id, selectedDate.toString()) { CoreReaderState.noteDoseJournalChanged(); onDismiss() }
                    }
                },
                onOpenAnalytics = onOpenAnalytics, modifier = Modifier.weight(1f).fillMaxWidth(),
            )
            GooseDoseLoggerMode.SCHEDULE -> LazyColumn(
                Modifier.weight(1f).fillMaxWidth().imePadding(),
                contentPadding = PaddingValues(start = GooseSpacing.PageEdge, top = GooseSpacing.PageEdge, end = GooseSpacing.PageEdge, bottom = bottomTrayClearance),
            ) {
                item(key = "sched_builder") {
                    DoseScheduleBuilder(
                        selectedDate = selectedDate, zone = zone, allCompounds = controller.loaded.allCompounds,
                        initialCompoundId = controller.selectedSpec.id, recentCompoundIds = controller.loaded.recentCompoundIds,
                        onAnswerReminders = answerReminders,
                        onSaveSchedule = { sched ->
                            if (onDirectSaveSchedule != null) onDirectSaveSchedule(sched) else scope.launch {
                                withContext(Dispatchers.IO) { BiohackStoreProvider.get(context).upsertSchedule(sched) }
                                controller.revision++; controller.mode = GooseDoseLoggerMode.STACK_AND_CABINET; CoreReaderState.noteDoseJournalChanged()
                            }
                        },
                    )
                }
            }
            GooseDoseLoggerMode.CUSTOM -> LazyColumn(
                Modifier.weight(1f).fillMaxWidth().imePadding(),
                contentPadding = PaddingValues(start = GooseSpacing.PageEdge, top = GooseSpacing.PageEdge, end = GooseSpacing.PageEdge, bottom = bottomTrayClearance),
            ) {
                item(key = "custom_builder") {
                    CustomCompoundBuilder { spec ->
                        if (onDirectSaveCustomCompound != null) onDirectSaveCustomCompound(spec) else scope.launch {
                            withContext(Dispatchers.IO) { BiohackStoreProvider.get(context).upsertCustomCompound(spec) }
                            controller.revision++; controller.selectedSpec = spec; controller.mode = GooseDoseLoggerMode.STACK_AND_CABINET; CoreReaderState.noteDoseJournalChanged()
                        }
                    }
                }
            }
            GooseDoseLoggerMode.SUPPLY_AND_VIAL -> LazyColumn(
                Modifier.weight(1f).fillMaxWidth().imePadding(),
                contentPadding = PaddingValues(start = GooseSpacing.PageEdge, top = GooseSpacing.PageEdge, end = GooseSpacing.PageEdge, bottom = bottomTrayClearance),
            ) {
                item(key = "inline_supply_vial") {
                    InlineSupplyAndVialBody(
                        allCompounds = controller.loaded.allCompounds, savedPresets = controller.loaded.savedPresets,
                        inventoryByCompoundId = controller.loaded.inventoryByCompoundId, initialCompoundId = controller.selectedSpec.id,
                        initialTab = controller.supplyTab,
                        onSavePreset = { preset -> scope.launch { withContext(Dispatchers.IO) { BiohackStoreProvider.get(context).upsertPreset(preset) }; controller.revision++; CoreReaderState.noteDoseJournalChanged() } },
                        onDeletePreset = { id -> scope.launch { withContext(Dispatchers.IO) { BiohackStoreProvider.get(context).deletePreset(id) }; controller.revision++; CoreReaderState.noteDoseJournalChanged() } },
                        onApplyPresetDose = { cid, qty, label ->
                            controller.loaded.allCompounds.firstOrNull { it.id.equals(cid, true) }?.let { spec ->
                                controller.selectedSpec = spec; controller.amountText = formatCompactDecimal(qty.amount, 2)
                                controller.unit = qty.unit; controller.noteText = label; controller.mode = GooseDoseLoggerMode.STACK_AND_CABINET
                            }
                        },
                        onSaveInventory = { item -> scope.launch { withContext(Dispatchers.IO) { BiohackStoreProvider.get(context).upsertInventory(item) }; controller.revision++; CoreReaderState.noteDoseJournalChanged() } },
                        onDeleteInventory = { cid -> scope.launch { withContext(Dispatchers.IO) { BiohackStoreProvider.get(context).deleteInventory(cid) }; controller.revision++; CoreReaderState.noteDoseJournalChanged() } },
                    )
                }
            }
            GooseDoseLoggerMode.HALF_LIFE_OVERRIDE -> LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(GooseSpacing.PageEdge)) {
                item(key = "override_panel") {
                    HalfLifeOverrideEditor(
                        allCompounds = controller.loaded.allCompounds, overrides = controller.loaded.overrides,
                        initialCompoundId = controller.selectedSpec.id,
                        onSaveOverride = { ov ->
                            if (onDirectSaveOverride != null) onDirectSaveOverride(ov) else scope.launch {
                                withContext(Dispatchers.IO) { BiohackStoreProvider.get(context).upsertCompoundOverride(ov) }
                                controller.revision++; controller.mode = GooseDoseLoggerMode.STACK_AND_CABINET; CoreReaderState.noteDoseJournalChanged()
                            }
                        },
                        onDeleteOverride = { cid ->
                            if (onDirectDeleteOverride != null) onDirectDeleteOverride(cid) else scope.launch {
                                withContext(Dispatchers.IO) { BiohackStoreProvider.get(context).deleteCompoundOverride(cid) }
                                controller.revision++; CoreReaderState.noteDoseJournalChanged()
                            }
                        },
                    )
                }
            }
        }

        if (showTopChrome && activeStaging.stagedItems.isNotEmpty()) {
            DoseStickyStagingFooter(
                stagingState = activeStaging, inspectedDoseKey = controller.inspectedDoseKey,
                saveStackExpanded = controller.saveStackExpanded, saveStackName = controller.saveStackName,
                onStepCount = { key, delta -> updateStaging(IntakeStagingReducer.stepItemCount(activeStaging, key, delta)) },
                onToggleInspect = { key -> controller.inspectedDoseKey = if (controller.inspectedDoseKey == key) null else key },
                onToggleSaveStack = { controller.saveStackExpanded = !controller.saveStackExpanded },
                onSaveStackNameChange = { controller.saveStackName = it },
                onClear = { controller.inspectedDoseKey = null; updateStaging(IntakeStagingState.Empty) },
                onCommit = { commitStagedItems(activeStaging.stagedItems, effectiveTakenAtEpochSec, trayCommit = true) },
            )
        }
    }
}

@Composable
private fun DoseLoggerChrome(
    dayKey: String,
    editing: Boolean,
    discardConfirmOpen: Boolean,
    stagedCount: Int,
    onKeepEditing: () -> Unit,
    onConfirmDiscard: () -> Unit,
    onClose: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val formats = BindModelClock()
    val date = remember(dayKey) { runCatchingCancellable { LocalDate.parse(dayKey) }.getOrNull() }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(if (editing) "Edit dose" else "Log dose", style = GooseType.HeaderTitle.copy(color = tokens.contentPrimary))
            date?.let { Text(formats.weekdayDayMonth(it), style = GooseType.Caption.copy(color = tokens.contentSecondary)) }
        }
        IconButton(onClick = onClose) {
            Icon(Icons.Rounded.Close, contentDescription = "Close", tint = tokens.contentSecondary)
        }
    }
    GooseHairlineDivider()
    if (discardConfirmOpen) {
        Row(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge), verticalAlignment = Alignment.CenterVertically) {
            Text("Discard $stagedCount staged?", style = GooseType.Body.copy(color = tokens.contentPrimary), modifier = Modifier.weight(1f))
            GooseTextDoor("Keep", onKeepEditing)
            GooseTextDoor("Discard", onConfirmDiscard)
        }
    }
}

@Composable
private fun DoseStickyStagingFooter(
    stagingState: IntakeStagingState,
    inspectedDoseKey: String?,
    saveStackExpanded: Boolean,
    saveStackName: String,
    onStepCount: (String, Int) -> Unit,
    onToggleInspect: (String) -> Unit,
    onToggleSaveStack: () -> Unit,
    onSaveStackNameChange: (String) -> Unit,
    onClear: () -> Unit,
    onCommit: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
    ) {
        StackPresetNameInput(stagingState, saveStackExpanded, saveStackName, onToggleSaveStack, onSaveStackNameChange)
        IntakeStagingHost(stagingState, inspectedDoseKey, onStepCount, onToggleInspect, onClear, onCommit)
    }
}
