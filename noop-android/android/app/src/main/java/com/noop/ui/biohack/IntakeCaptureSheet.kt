package com.noop.ui.biohack

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.PkCatalogRegistry
import com.noop.biohack.PkPreset
import com.noop.biohack.StackChangedException
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkReconstitutionMath
import com.noop.biohack.pk.UnitFamily
import com.noop.core.CoreReaderState
import com.noop.core.DayKey
import com.noop.core.runCatchingCancellable
import com.noop.food.FoodDataPrefs
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseSectionLabel
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTextField
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.today.CaptureOption
import com.noop.ui.today.CaptureOptionPrompt
import com.noop.ui.today.CaptureSaveFailure
import com.noop.ui.today.CaptureSaveRecovery
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.today.PkLastDoseMemoryResolver
import com.noop.ui.RegisterGooseLandscapeBlocker
import com.noop.ui.today.applyCaptureTimestampEdit
import com.noop.ui.today.formatCompactDecimal
import com.noop.ui.nutrition.prepareStagedItemsForCommitOffMain
import com.noop.ui.today.resolveDefaultCaptureEpochSec
import com.noop.ui.today.stepCaptureEpochSec
import com.noop.ui.logicalDay
import com.noop.ui.nutrition.FoodCaptureSubView
import com.noop.ui.nutrition.FoodLoggerController
import com.noop.ui.nutrition.FoodLoggerScreen
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun IntakeCaptureSheet(
    selectedDate: LocalDate,
    initialTab: GooseIntakeCaptureTab = GooseIntakeCaptureTab.DOSE_AND_STACK,
    onDismiss: () -> Unit,
    onCommitted: (UndoableCommitReceipt) -> Unit,
    zone: ZoneId = ZoneId.systemDefault(),
    initialCompoundId: String? = null,
    onOpenAnalytics: (() -> Unit)? = null,
    onOpenFullFoodScanner: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    val dayKey = remember(selectedDate) { DayKey.format(selectedDate) }
    val defaultEpoch = remember(selectedDate, zone) { resolveDefaultCaptureEpochSec(selectedDate, Instant.now(), zone) }

    var activeTab by rememberSaveable(initialTab) { mutableStateOf(initialTab) }
    RegisterGooseLandscapeBlocker(
        if (activeTab == GooseIntakeCaptureTab.FOOD_AND_DRINK) GooseLandscapeBlocker.FOOD_LOGGER
        else GooseLandscapeBlocker.DOSE_LOGGER,
    )
    var takenAtEpochSec by rememberSaveable(selectedDate, zone) { mutableLongStateOf(defaultEpoch) }
    var timeExpanded by rememberSaveable { mutableStateOf(false) }
    var stagingState by rememberSaveable(dayKey, stateSaver = IntakeStagingPersistence.Saver) {
        mutableStateOf<IntakeStagingState>(IntakeStagingState.Empty)
    }
    var inspectedDoseKey by rememberSaveable { mutableStateOf<String?>(null) }
    var discardConfirmOpen by rememberSaveable { mutableStateOf(false) }
    var pendingLeaveAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var openScannerNonce by rememberSaveable { mutableIntStateOf(0) }
    var partialCapture by remember(dayKey) { mutableStateOf<CaptureSaveFailure?>(null) }
    var savedWithOption by remember { mutableStateOf<UndoableCommitReceipt?>(null) }
    var statusError by remember { mutableStateOf<String?>(null) }
    var savedPresets by remember { mutableStateOf<List<PkPreset>>(emptyList()) }
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    var initialCompoundSeeded by rememberSaveable(dayKey, initialCompoundId) { mutableStateOf(false) }

    val foodPrefs = remember(context) { FoodDataPrefs(context) }
    val foodController = rememberSaveable(
        dayKey, saver = FoodLoggerController.saver(takenAtEpochSec, foodPrefs.isHabitDismissed(dayKey)),
    ) {
        FoodLoggerController(FoodCaptureSubView.Main, null, takenAtEpochSec, foodPrefs.isHabitDismissed(dayKey))
    }
    val seedDoseSpec = remember(initialCompoundId) {
        initialCompoundId?.let { PkCompoundCatalog.findByIdOrAlias(it) } ?: PkCompoundCatalog.CAFFEINE
    }
    val doseController = rememberSaveable(
        dayKey, initialCompoundId, saver = DoseLoggerController.saver(seedDoseSpec, takenAtEpochSec),
    ) {
        DoseLoggerController(
            GooseDoseLoggerMode.STACK_AND_CABINET, PkReconstitutionSheetTab.VIAL_U100, seedDoseSpec,
            formatCompactDecimal(seedDoseSpec.defaultDose.amount, 2), seedDoseSpec.defaultDose.unit,
            seedDoseSpec.defaultRoute, seedDoseSpec.defaultFormulation, FedState.AUTO, false, "", "", takenAtEpochSec, false,
        )
    }

    LaunchedEffect(dayKey, initialCompoundId, coreRevision, doseController.revision) {
        val shouldSeed = !initialCompoundSeeded && initialCompoundId != null
        val loaded = withContext(Dispatchers.IO) {
            val bioStore = BiohackStoreProvider.get(context)
            val presets = bioStore.listPresets()
            val spec = if (shouldSeed) {
                val all = (PkCatalogRegistry.loadAll(context) + bioStore.listCustomCompounds()).distinctBy { it.id.lowercase(Locale.US) }
                val cid = resolveCanonicalPkCompoundId(initialCompoundId!!, all) ?: initialCompoundId
                all.firstOrNull { it.id.equals(cid, ignoreCase = true) }
            } else null
            val memory = if (spec != null) PkLastDoseMemoryResolver.resolveMap(bioStore.recentDoses(60), listOf(spec)) else emptyMap()
            Triple(presets, spec, memory)
        }
        savedPresets = loaded.first
        if (!initialCompoundSeeded) {
            val (seeded, nextStaging) = seedInitialCompoundOnce(
                initialCompoundSeeded, stagingState, loaded.second, loaded.third, loaded.first, takenAtEpochSec,
            )
            initialCompoundSeeded = seeded
            stagingState = nextStaging
        }
    }

    val dateFormats = BindModelClock()
    val captureWhenLabel = dateFormats.weekdayDayTime(Instant.ofEpochSecond(takenAtEpochSec), zone)

    fun requestLeave(action: () -> Unit) {
        if (stagingState is IntakeStagingState.Staging) {
            pendingLeaveAction = action
            discardConfirmOpen = true
        } else if (stagingState !is IntakeStagingState.Committing) action()
    }
    fun requestClose() = requestLeave(onDismiss)
    fun syncHeaderTakenAt(nextEpochSec: Long) {
        val (syncedEpoch, nextStaging) = applyCaptureTimestampEdit(stagingState, nextEpochSec)
        takenAtEpochSec = syncedEpoch
        stagingState = nextStaging
    }

    fun commitSharedTray() {
        if (partialCapture != null) return
        val current = stagingState as? IntakeStagingState.Staging ?: return
        val stagedDoses = current.items.filterIsInstance<StagedIntakeItem.Dose>()
        val name = doseController.saveStackName.trim().takeIf {
            doseController.saveStackExpanded && it.isNotEmpty() && stagedDoses.size >= 2 && stagedDoses.none { d -> d.journalQuantity != null }
        }
        stagingState = IntakeStagingReducer.beginCommit(current)
        statusError = null
        val io = Dispatchers.IO
        scope.launch {
            val result = withContext(io) {
                runCatchingCancellable {
                    val preparedItems = prepareStagedItemsForCommitOffMain(context, current.items)
                    val bioStore = BiohackStoreProvider.get(context)
                    val foodBackend = CoreFoodIntakeBackend(context.applicationContext)
                    IntakeCommitExecutor.commit(
                        items = preparedItems,
                        takenAtEpochSec = current.takenAtEpochSec,
                        dayKey = Instant.ofEpochSecond(current.takenAtEpochSec).atZone(zone).toLocalDate().toString(),
                        mealSlot = current.mealSlot,
                        biohackStore = bioStore,
                        foodBackend = foodBackend,
                        zone = zone,
                        namedStack = name,
                        replay = current.replay,
                    ).also { receipt ->
                        if (name != null) CaptureOption.savePreset(receipt, name, stagedDoses, current.takenAtEpochSec, bioStore, io)
                    }
                }
            }
            result.onSuccess { receipt ->
                stagingState = IntakeStagingReducer.markCommitted(stagingState, receipt)
                CoreReaderState.noteDataChanged()
                doseController.saveStackExpanded = false
                doseController.saveStackName = ""
                if (receipt.pendingOption == null) onCommitted(receipt) else savedWithOption = receipt
            }.onFailure {
                stagingState = IntakeStagingReducer.markCommitFailed(stagingState)
                val failure = it as? CaptureSaveFailure
                if (failure != null) {
                    partialCapture = failure.takeIf { f -> f.receipt.recoveryMessage != null }
                    stagingState = failure.retryDraft(stagingState)
                }
                statusError = failure?.message ?: (it as? StackChangedException)?.message ?: "Unable to save intake entry. Check values and retry."
            }
        }
    }

    Dialog(
        onDismissRequest = ::requestClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(tokens.surfaceInstrument)
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            CaptureOptionPrompt(savedWithOption) { receipt -> savedWithOption = null; onCommitted(receipt) }
            CaptureSaveRecovery(partialCapture) {
                partialCapture?.let { stagingState = it.retryDraft(stagingState) }
                partialCapture = null
                statusError = "The intake was not saved. Retry when ready."
            }
            IntakeUnifiedTopChrome(
                activeTab = activeTab,
                timeLabel = captureWhenLabel,
                timeExpanded = timeExpanded,
                onSelectTab = { activeTab = it },
                onToggleTime = { timeExpanded = !timeExpanded },
                dateTimeFields = { DoseDateTimeFields(takenAtEpochSec, zone, onChange = ::syncHeaderTakenAt) },
                onStepTime = { deltaSec -> syncHeaderTakenAt(stepCaptureEpochSec(takenAtEpochSec, deltaSec, logicalDay(Instant.ofEpochSecond(takenAtEpochSec).atZone(zone)), zone)) },
                onResetNow = { syncHeaderTakenAt(resolveDefaultCaptureEpochSec(selectedDate, Instant.now(), zone)) },
                onOpenFullFoodScanner = if (activeTab == GooseIntakeCaptureTab.FOOD_AND_DRINK && onOpenFullFoodScanner != null) ({ openScannerNonce++ }) else null,
                onClose = ::requestClose,
            )

            if (discardConfirmOpen) {
                IntakeDiscardConfirmPrompt(
                    stagedCount = stagingState.stagedItems.size,
                    onKeepEditing = { discardConfirmOpen = false; pendingLeaveAction = null },
                    onDiscard = {
                        val leave = pendingLeaveAction ?: onDismiss
                        discardConfirmOpen = false; pendingLeaveAction = null
                        stagingState = IntakeStagingReducer.clear(stagingState)
                        leave()
                    },
                )
            }

            statusError?.let {
                Text(it, style = GooseType.Caption.copy(color = tokens.signalWarning), modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S4))
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (activeTab) {
                    GooseIntakeCaptureTab.FOOD_AND_DRINK -> FoodLoggerScreen(
                        selectedDate = Instant.ofEpochSecond(takenAtEpochSec).atZone(zone).toLocalDate(),
                        onDismiss = ::requestClose,
                        onCommitted = onCommitted,
                        zone = zone,
                        initialAtEpochSec = takenAtEpochSec,
                        sharedStagingState = stagingState,
                        onSharedStagingChange = { next ->
                            discardConfirmOpen = false; pendingLeaveAction = null; stagingState = next
                            if (next is IntakeStagingState.Staging) takenAtEpochSec = next.takenAtEpochSec
                        },
                        onExternalTakenAtChange = ::syncHeaderTakenAt,
                        openScannerNonce = openScannerNonce,
                        onConsumeScannerNonce = { openScannerNonce = 0 },
                        externalController = foodController,
                        showTopChrome = false,
                    )
                    GooseIntakeCaptureTab.DOSE_AND_STACK -> DoseLoggerScreen(
                        selectedDate = selectedDate,
                        onDismiss = ::requestClose,
                        onCommitted = onCommitted,
                        zone = zone,
                        initialCompoundId = initialCompoundId,
                        initialAtEpochSec = takenAtEpochSec,
                        sharedStagingState = stagingState,
                        onSharedStagingChange = { next ->
                            discardConfirmOpen = false; pendingLeaveAction = null; stagingState = next
                            if (next is IntakeStagingState.Staging) takenAtEpochSec = next.takenAtEpochSec
                            if (next.stagedItems.none { it.key == inspectedDoseKey }) inspectedDoseKey = null
                        },
                        onExternalTakenAtChange = ::syncHeaderTakenAt,
                        onOpenAnalytics = onOpenAnalytics?.let { target -> { requestLeave(target) } },
                        externalController = doseController,
                        showTopChrome = false,
                    )
                }
            }

            if (activeTab == GooseIntakeCaptureTab.DOSE_AND_STACK && stagingState.stagedItems.isNotEmpty()) {
                val inspectedDose = stagingState.stagedItems.filterIsInstance<StagedIntakeItem.Dose>().firstOrNull { it.key == inspectedDoseKey }
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
                ) {
                    if (inspectedDose != null) {
                        IntakeStagedDoseInspector(
                            dose = inspectedDose,
                            savedPresets = savedPresets,
                            onUpdate = { updated -> stagingState = IntakeStagingReducer.updateDoseItem(stagingState, inspectedDose.key) { updated } },
                        )
                    }
                    StackPresetNameInput(
                        stagingState, doseController.saveStackExpanded, doseController.saveStackName,
                        onToggleSaveStack = { doseController.saveStackExpanded = !doseController.saveStackExpanded },
                        onSaveStackNameChange = { doseController.saveStackName = it },
                    )
                    IntakeStagingHost(
                        state = stagingState,
                        inspectedDoseKey = inspectedDoseKey,
                        onStepCount = { key, delta ->
                            stagingState = IntakeStagingReducer.stepItemCount(stagingState, key, delta)
                            if (stagingState.stagedItems.none { it.key == inspectedDoseKey }) inspectedDoseKey = null
                        },
                        onToggleInspectDose = { key -> inspectedDoseKey = if (inspectedDoseKey == key) null else key },
                        onClear = { inspectedDoseKey = null; discardConfirmOpen = false; stagingState = IntakeStagingReducer.clear(stagingState) },
                        onCommit = ::commitSharedTray,
                    )
                }
            }
        }
    }
}

@Composable
private fun IntakeUnifiedTopChrome(
    activeTab: GooseIntakeCaptureTab,
    timeLabel: String,
    timeExpanded: Boolean,
    onSelectTab: (GooseIntakeCaptureTab) -> Unit,
    onToggleTime: () -> Unit,
    dateTimeFields: @Composable () -> Unit,
    onStepTime: (Long) -> Unit,
    onResetNow: () -> Unit,
    onOpenFullFoodScanner: (() -> Unit)?,
    onClose: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            GooseUnderlineTabs(items = GooseIntakeCaptureTab.entries.map { it to it.label }, selected = activeTab, onSelect = onSelectTab, modifier = Modifier.weight(1f))
            IconButton(onClick = onClose) {
                Icon(Icons.Rounded.Close, contentDescription = "Close", tint = tokens.contentSecondary)
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            GooseKeyValueRow("When", timeLabel, onClick = onToggleTime)
            if (timeExpanded) {
                dateTimeFields()
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    GooseTextDoor("Now", onResetNow)
                    GooseTextDoor("−15 min", { onStepTime(-900L) })
                    GooseTextDoor("−30 min", { onStepTime(-1_800L) })
                    GooseTextDoor("−1 hour", { onStepTime(-3_600L) })
                    GooseTextDoor("+15 min", { onStepTime(+900L) })
                }
            }
            if (onOpenFullFoodScanner != null) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    GooseTextDoor("Scan", onOpenFullFoodScanner)
                }
            }
        }
    }
}

@Composable
private fun IntakeDiscardConfirmPrompt(
    stagedCount: Int,
    onKeepEditing: () -> Unit,
    onDiscard: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "Discard $stagedCount staged ${if (stagedCount == 1) "item" else "items"} without logging?",
            style = GooseType.Body.copy(color = tokens.contentPrimary),
            modifier = Modifier.weight(1f),
        )
        GooseTextDoor("Keep", onKeepEditing)
        GooseTextDoor("Discard", onDiscard)
    }
}

@Composable
private fun IntakeStagedDoseInspector(
    dose: StagedIntakeItem.Dose,
    savedPresets: List<PkPreset>,
    onUpdate: (StagedIntakeItem.Dose) -> Unit,
) {
    var amountText by rememberSaveable(dose.key) { mutableStateOf(formatCompactDecimal(dose.quantity.amount, 2)) }
    var overrideText by rememberSaveable(dose.key) { mutableStateOf(dose.overrideHalfLifeHours?.let { formatCompactDecimal(it, 2) }.orEmpty()) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = GooseSpacing.SheetListMax)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
    ) {
        GooseSectionLabel("Details · ${dose.label}")
        if (!dose.doseUnknown) {
            GooseTextField(
                value = amountText,
                onValueChange = { raw ->
                    amountText = raw
                    val parsed = raw.trim().toDoubleOrNull()
                    if (parsed != null && parsed.isFinite() && parsed > 0.0) {
                        onUpdate(dose.copy(quantity = DoseQuantity(parsed, dose.quantity.unit)))
                    }
                },
                label = "Unit dose",
                suffix = dose.quantity.unit.symbol,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            )
            val allowedUnits = allowedUnitsForFamily(dose.compoundSpec.unitFamily)
            if (allowedUnits.size > 1) {
                GooseUnderlineTabs(items = allowedUnits.map { it to it.symbol }, selected = dose.quantity.unit, onSelect = { onUpdate(dose.copy(quantity = DoseQuantity(dose.quantity.amount, it))) })
            }
        }
        GooseSwitchRow("Dose unrecorded", null, dose.doseUnknown, { onUpdate(dose.copy(doseUnknown = it)) })
        GooseSectionLabel("Taken with food")
        GooseUnderlineTabs(items = FedState.entries.map { it to it.label }, selected = dose.fedState, onSelect = { onUpdate(dose.copy(fedState = it)) })
        GooseTextField(dose.note, { onUpdate(dose.copy(note = it)) }, label = "Optional note")
        if (dose.compoundSpec.halfLifeHours != null) {
            GooseTextField(
                value = overrideText,
                onValueChange = { raw ->
                    overrideText = raw
                    onUpdate(dose.copy(overrideHalfLifeHours = raw.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.05..1000.0 }))
                },
                label = "Personal half-life",
                suffix = "h",
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            )
        }
        if (dose.isInjectableOrVial && dose.totalQuantity.family == UnitFamily.MASS) {
            val matchingVialPreset = savedPresets.firstOrNull { it.compoundId.equals(dose.compoundSpec.id, ignoreCase = true) && it.vialMg != null && it.diluentMl != null }
            IntakeReconstitutionMiniCalc(dose.key, dose.totalQuantity.toCanonical(), matchingVialPreset?.vialMg, matchingVialPreset?.diluentMl)
        }
    }
}

@Composable
private fun IntakeReconstitutionMiniCalc(
    doseKey: String,
    targetDoseMg: Double,
    initialVialMg: Double?,
    initialDiluentMl: Double?,
) {
    val tokens = GooseTheme.tokens
    var vialText by remember(doseKey, initialVialMg) { mutableStateOf(initialVialMg?.let { formatCompactDecimal(it, 2) }.orEmpty()) }
    var diluentText by remember(doseKey, initialDiluentMl) { mutableStateOf(initialDiluentMl?.let { formatCompactDecimal(it, 2) }.orEmpty()) }
    val calc = PkReconstitutionMath.computeVialReconstitutionOrNull(vialText.trim().toDoubleOrNull(), diluentText.trim().toDoubleOrNull(), targetDoseMg)
    Column(Modifier.fillMaxWidth().padding(vertical = GooseSpacing.S8), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        GooseSectionLabel("Vial reconstitution (U-100)")
        Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
            GooseTextField(vialText, { vialText = it }, label = "Vial", suffix = "mg", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
            GooseTextField(diluentText, { diluentText = it }, label = "Diluent", suffix = "mL", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
        }
        if (calc != null) {
            Text("${calc.formatConcentration()} · Draw ${calc.formatDrawMl()} (${calc.formatU100Units()}) · ${calc.formatDosesPerVial()}", style = GooseType.Caption.copy(color = tokens.contentPrimary))
        }
        Text(PkReconstitutionMath.ARITHMETIC_DISCLAIMER, style = GooseType.Caption.copy(color = tokens.contentTertiary))
    }
}
