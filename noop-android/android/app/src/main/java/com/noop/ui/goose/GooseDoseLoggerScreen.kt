package com.noop.ui.goose

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.BiohackJsonCodec
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkCatalogRegistry
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.PkPreset
import com.noop.biohack.StackCompound
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkReconstitutionMath
import com.noop.biohack.pk.Route
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.prefs.ProfileStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.UUID

internal enum class GooseDoseLoggerMode(val label: String) {
    STACK_AND_CABINET("STACK & CABINET"),
    SCHEDULE("SCHEDULE"),
    CUSTOM("CUSTOM"),
    SUPPLY_AND_VIAL("SUPPLY & VIAL"),
    HALF_LIFE_OVERRIDE("t½ OVERRIDE"),
}

internal data class DoseLoggerLoadedSnapshot(
    val initialized: Boolean = false,
    val allCompounds: List<PkCompoundSpec> = PkCompoundCatalog.ALL,
    val stackItems: List<StackCompound> = emptyList(),
    val savedPresets: List<PkPreset> = emptyList(),
    val inventoryByCompoundId: Map<String, PkInventoryItem> = emptyMap(),
    val overrides: Map<String, PkCompoundOverride> = emptyMap(),
    val dueSchedules: List<PkScheduledDoseSuggestion> = emptyList(),
    val todayDoses: List<DoseEvent> = emptyList(),
    val recentCompoundIds: Set<String> = emptySet(),
    val lastDoseMemory: Map<String, PkLastDoseMemory> = emptyMap(),
    val plannedBedtimeEpochSec: Long? = null,
    val bodyContext: PkBodyContext = PkBodyContext(),
    val mealEpochsSec: List<Long> = emptyList(),
)

/**
 * Single-slot `@Stable` state holder for [GooseDoseLoggerScreen] keeping Compose bytecode `max locals`
 * well below 150.
 */
@Stable
internal class DoseLoggerController(
    initialMode: GooseDoseLoggerMode,
    initialSupplyTab: PkReconstitutionSheetTab,
    initialSpec: PkCompoundSpec,
    initialAmountText: String,
    initialUnit: DoseUnit,
    initialRoute: Route,
    initialFormulation: Formulation,
    initialFedState: FedState,
    initialDoseUnknown: Boolean,
    initialNoteText: String,
    initialOverrideText: String,
    initialEpochSec: Long,
    initialOptionsExpanded: Boolean,
    initialMemorySeeded: Boolean = false,
) {
    var mode by mutableStateOf(initialMode)
    var supplyTab by mutableStateOf(initialSupplyTab)
    var selectedSpec by mutableStateOf(initialSpec)
    var searchQuery by mutableStateOf("")
    var amountText by mutableStateOf(initialAmountText)
    var unit by mutableStateOf(initialUnit)
    var route by mutableStateOf(initialRoute)
    var formulation by mutableStateOf(initialFormulation)
    var fedState by mutableStateOf(initialFedState)
    var doseUnknown by mutableStateOf(initialDoseUnknown)
    var noteText by mutableStateOf(initialNoteText)
    var overrideHalfLifeText by mutableStateOf(initialOverrideText)
    var takenAtEpochSec by mutableLongStateOf(initialEpochSec)
    var optionsExpanded by mutableStateOf(initialOptionsExpanded)
    var inlineVialExpanded by mutableStateOf(false)
    var inlineVialMgText by mutableStateOf("10")
    var inlineDiluentMlText by mutableStateOf("2.0")
    var uncheckedStackItemKeys by mutableStateOf<Set<String>>(emptySet())
    var saveStackExpanded by mutableStateOf(false)
    var saveStackName by mutableStateOf("")
    var inspectedDoseKey by mutableStateOf<String?>(null)
    var discardConfirmOpen by mutableStateOf(false)
    var submitting by mutableStateOf(false)
    var statusNotice by mutableStateOf<String?>(null)
    var revision by mutableIntStateOf(0)
    var memorySeeded by mutableStateOf(initialMemorySeeded)
    var loaded by mutableStateOf(DoseLoggerLoadedSnapshot())
    var loadedDayKey: String? = null
    var loadedCoreRevision: Long = -1L
    var loadedRevision: Int = -1

    fun applyCompoundSelection(spec: PkCompoundSpec, memoryMap: Map<String, PkLastDoseMemory>) {
        val mem = PkLastDoseMemoryResolver.resolveDefaultForSpec(spec, memoryMap)
        selectedSpec = spec
        amountText = formatCompactDecimal(mem.quantity.amount, 2)
        unit = mem.quantity.unit
        route = mem.route
        formulation = mem.formulation
        fedState = mem.fedState
        doseUnknown = false
        statusNotice = null
    }

    companion object {
        fun encodeState(controller: DoseLoggerController): String = JSONObject().apply {
            put("mode", controller.mode.name)
            put("supplyTab", controller.supplyTab.name)
            put("specJson", BiohackJsonCodec.encodeCustomCompound(controller.selectedSpec))
            put("searchQuery", controller.searchQuery)
            put("amountText", controller.amountText)
            put("unit", controller.unit.name)
            put("route", controller.route.name)
            put("formulation", controller.formulation.name)
            put("fedState", controller.fedState.name)
            put("doseUnknown", controller.doseUnknown)
            put("noteText", controller.noteText)
            put("overrideHalfLifeText", controller.overrideHalfLifeText)
            put("takenAtEpochSec", controller.takenAtEpochSec)
            put("optionsExpanded", controller.optionsExpanded)
            put("inlineVialExpanded", controller.inlineVialExpanded)
            put("inlineVialMgText", controller.inlineVialMgText)
            put("inlineDiluentMlText", controller.inlineDiluentMlText)
            put("uncheckedKeys", JSONArray(controller.uncheckedStackItemKeys.sorted()))
            put("saveStackExpanded", controller.saveStackExpanded)
            put("saveStackName", controller.saveStackName)
            controller.inspectedDoseKey?.let { put("inspectedDoseKey", it) }
            put("discardConfirmOpen", controller.discardConfirmOpen)
            put("memorySeeded", controller.memorySeeded)
        }.toString()

        fun decodeState(
            raw: String,
            fallbackSpec: PkCompoundSpec,
            fallbackEpochSec: Long,
        ): DoseLoggerController {
            val o = try {
                JSONObject(raw)
            } catch (_: Exception) {
                return DoseLoggerController(
                    initialMode = GooseDoseLoggerMode.STACK_AND_CABINET,
                    initialSupplyTab = PkReconstitutionSheetTab.VIAL_U100,
                    initialSpec = fallbackSpec,
                    initialAmountText = formatCompactDecimal(fallbackSpec.defaultDose.amount, 2),
                    initialUnit = fallbackSpec.defaultDose.unit,
                    initialRoute = fallbackSpec.defaultRoute,
                    initialFormulation = fallbackSpec.defaultFormulation,
                    initialFedState = FedState.AUTO,
                    initialDoseUnknown = false,
                    initialNoteText = "",
                    initialOverrideText = "",
                    initialEpochSec = fallbackEpochSec,
                    initialOptionsExpanded = false,
                )
            }
            val spec = try {
                BiohackJsonCodec.decodeCustomCompound(o.optString("specJson", ""))
            } catch (_: Exception) {
                fallbackSpec
            }
            val mode = GooseDoseLoggerMode.entries.firstOrNull { it.name == o.optString("mode") }
                ?: GooseDoseLoggerMode.STACK_AND_CABINET
            val supplyTab = PkReconstitutionSheetTab.entries.firstOrNull { it.name == o.optString("supplyTab") }
                ?: PkReconstitutionSheetTab.VIAL_U100
            val unit = DoseUnit.entries.firstOrNull { it.name == o.optString("unit") }
                ?.takeIf { it.family == spec.unitFamily }
                ?: spec.defaultDose.unit
            val route = Route.entries.firstOrNull { it.name == o.optString("route") } ?: spec.defaultRoute
            val form = Formulation.entries.firstOrNull { it.name == o.optString("formulation") } ?: spec.defaultFormulation
            val fed = FedState.entries.firstOrNull { it.name == o.optString("fedState") } ?: FedState.AUTO
            val uncheckedArr = o.optJSONArray("uncheckedKeys")
            val unchecked = buildSet {
                if (uncheckedArr != null) {
                    for (i in 0 until uncheckedArr.length()) {
                        val v = uncheckedArr.optString(i, "")
                        if (v.isNotEmpty()) add(v)
                    }
                }
            }
            return DoseLoggerController(
                initialMode = mode,
                initialSupplyTab = supplyTab,
                initialSpec = spec,
                initialAmountText = o.optString("amountText", formatCompactDecimal(spec.defaultDose.amount, 2)),
                initialUnit = unit,
                initialRoute = route,
                initialFormulation = form,
                initialFedState = fed,
                initialDoseUnknown = o.optBoolean("doseUnknown", false),
                initialNoteText = o.optString("noteText", ""),
                initialOverrideText = o.optString("overrideHalfLifeText", ""),
                initialEpochSec = o.optLong("takenAtEpochSec", fallbackEpochSec),
                initialOptionsExpanded = o.optBoolean("optionsExpanded", false),
                initialMemorySeeded = o.optBoolean("memorySeeded", false),
            ).also { c ->
                c.searchQuery = o.optString("searchQuery", "")
                c.inlineVialExpanded = o.optBoolean("inlineVialExpanded", false)
                c.inlineVialMgText = o.optString("inlineVialMgText", "10")
                c.inlineDiluentMlText = o.optString("inlineDiluentMlText", "2.0")
                c.uncheckedStackItemKeys = unchecked
                c.saveStackExpanded = o.optBoolean("saveStackExpanded", false)
                c.saveStackName = o.optString("saveStackName", "")
                c.inspectedDoseKey = o.optString("inspectedDoseKey", "").ifEmpty { null }
                c.discardConfirmOpen = o.optBoolean("discardConfirmOpen", false)
            }
        }

        fun saver(
            fallbackSpec: PkCompoundSpec,
            fallbackEpochSec: Long,
        ): Saver<DoseLoggerController, String> = Saver(
            save = { encodeState(it) },
            restore = { raw -> decodeState(raw, fallbackSpec, fallbackEpochSec) },
        )
    }
}

internal suspend fun resolveDoseLoggerSnapshot(
    controller: DoseLoggerController,
    dayKey: String,
    coreRevision: Long,
    revision: Int,
    load: suspend () -> DoseLoggerLoadedSnapshot,
): DoseLoggerLoadedSnapshot {
    if (controller.loadedDayKey == dayKey &&
        controller.loadedCoreRevision == coreRevision &&
        controller.loadedRevision == revision &&
        controller.loaded.initialized
    ) {
        return controller.loaded
    }
    val snap = load()
    controller.loadedDayKey = dayKey
    controller.loadedCoreRevision = coreRevision
    controller.loadedRevision = revision
    return snap
}

private val COMMON_ROUTES: List<Route> = listOf(
    Route.ORAL,
    Route.SUBLINGUAL,
    Route.BUCCAL,
    Route.SUBCUTANEOUS,
    Route.INTRAMUSCULAR,
)

/**
 * Full-screen Apple-Health / MacroFactor-grade Dose & Stack Logger (`GooseDoseLoggerScreen`):
 * - 1-Tap Stack Checkoff cards (`Morning Stack`, `Pre-Sleep Stack`, `Workout / Daytime`, custom stacks)
 *   with `GooseMicroTickBar` daily progress, per-pill uncheck, and 1-tap `[✓ LOG REMAINING]` + 5s `UNDO`
 * - Virtualized 443-compound search separating 20 Clinical profiles from 423 CC0 DoseWiki reference items
 * - `My Cabinet` personal shelf + `PkLastDoseMemoryResolver` remembering last dose/unit/route
 * - Smart `GooseDoseStepperCard` (`− / +` stepper, `0.5× / 1× / 1.5× / 2×` chips, retro time chips)
 * - Live `< 1 ms` `LiveDosePreviewStrip` (peak, caffeine bedtime residual vs 28mg, ethanol clearance, U-100, supply)
 * - Quiet inline Vial Reconstitution & Supply panel (zero modal-on-modal swap!).
 */
@Composable
internal fun GooseDoseLoggerScreen(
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
    val tokens = GooseTheme.tokens
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val dayKey = remember(selectedDate) { selectedDate.toString() }
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()

    val defaultEpoch = remember(selectedDate, editingDose?.id, initialAtEpochSec, zone) {
        editingDose?.takenAtEpochSec
            ?: initialAtEpochSec
            ?: resolveDefaultCaptureEpochSec(selectedDate, Instant.now(), zone)
    }
    val seedSpec = remember(initialCompoundId, editingDose?.compoundId) {
        val raw = editingDose?.compoundId ?: initialCompoundId
        raw?.let { PkCompoundCatalog.findByIdOrAlias(it) } ?: PkCompoundCatalog.CAFFEINE
    }

    val controller = externalController ?: rememberSaveable(
        dayKey,
        initialMode,
        editingDose?.id,
        saver = DoseLoggerController.saver(seedSpec, defaultEpoch),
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
            initialOptionsExpanded = editingDose != null &&
                (editingDose.doseUnknown || editingDose.note.isNotBlank() || editingDose.fedState != FedState.AUTO),
            initialMemorySeeded = editingDose != null,
        )
    }

    var localStaging by rememberSaveable(
        dayKey,
        stateSaver = IntakeStagingPersistence.Saver,
    ) { mutableStateOf<IntakeStagingState>(IntakeStagingState.Empty) }
    val activeStaging = sharedStagingState ?: localStaging
    fun updateStaging(next: IntakeStagingState) {
        if (onSharedStagingChange != null) onSharedStagingChange(next) else localStaging = next
    }

    LaunchedEffect(initialAtEpochSec, editingDose?.id) {
        if (editingDose == null && initialAtEpochSec != null && controller.takenAtEpochSec != initialAtEpochSec) {
            controller.takenAtEpochSec = initialAtEpochSec
        }
    }

    val effectiveTakenAtEpochSec = if (editingDose != null) {
        controller.takenAtEpochSec
    } else {
        resolveEffectiveCaptureEpochSec(
            stagingState = activeStaging,
            externalTakenAtEpochSec = if (!showTopChrome) initialAtEpochSec else null,
            controllerTakenAtEpochSec = controller.takenAtEpochSec,
        )
    }

    LaunchedEffect(dayKey, coreRevision, controller.revision) {
        val snap = resolveDoseLoggerSnapshot(
            controller = controller,
            dayKey = dayKey,
            coreRevision = coreRevision,
            revision = controller.revision,
            load = {
                withContext(Dispatchers.IO) {
                    loadDoseLoggerSnapshotOffMain(context, selectedDate, dayKey, zone)
                }
            },
        )
        controller.loaded = snap
        if (!controller.memorySeeded) {
            controller.memorySeeded = true
            val targetId = resolveCanonicalPkCompoundId(initialCompoundId, snap.allCompounds)
            val resolvedSpec = targetId?.let { tid -> snap.allCompounds.firstOrNull { it.id.equals(tid, true) } }
                ?: controller.selectedSpec
            controller.applyCompoundSelection(resolvedSpec, snap.lastDoseMemory)
        } else if (editingDose != null) {
            val editCid = resolveCanonicalPkCompoundId(editingDose.compoundId, snap.allCompounds) ?: editingDose.compoundId
            snap.allCompounds.firstOrNull { it.id.equals(editCid, true) }?.let { controller.selectedSpec = it }
        }
    }

    fun requestClose() {
        if (showTopChrome && activeStaging is IntakeStagingState.Staging) {
            controller.discardConfirmOpen = true
        } else if (!controller.submitting) {
            onDismiss()
        }
    }
    BackHandler(enabled = showTopChrome) { requestClose() }

    fun commitStagedItems(itemsToCommit: List<StagedIntakeItem>, epochSec: Long = effectiveTakenAtEpochSec) {
        if (itemsToCommit.isEmpty() || controller.submitting) return
        controller.submitting = true
        controller.statusNotice = null
        val customStackName = controller.saveStackName.trim().takeIf { controller.saveStackExpanded && it.isNotEmpty() }
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingCancellable {
                    val preparedItems = prepareStagedItemsForCommitOffMain(context, itemsToCommit)
                    val bioStore = BiohackStoreProvider.get(context)
                    val foodBackend = CoreFoodIntakeBackend(context.applicationContext)
                    val receipt = IntakeCommitExecutor.commit(
                        items = preparedItems,
                        takenAtEpochSec = epochSec,
                        dayKey = dayKey,
                        mealSlot = (activeStaging as? IntakeStagingState.Staging)?.mealSlot,
                        biohackStore = bioStore,
                        foodBackend = foodBackend,
                        zone = zone,
                    )
                    if (customStackName != null) {
                        val stagedDoses = preparedItems.filterIsInstance<StagedIntakeItem.Dose>()
                        if (stagedDoses.isNotEmpty()) {
                            PkStackBundleResolver.saveCustomStackFromStagedDoses(customStackName, stagedDoses, bioStore, epochSec)
                        }
                    }
                    receipt
                }
            }
            controller.submitting = false
            result.onSuccess { receipt ->
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                updateStaging(IntakeStagingState.Empty)
                controller.saveStackExpanded = false
                controller.saveStackName = ""
                controller.revision++
                CoreReaderState.noteDataChanged()
                onCommitted(receipt)
            }.onFailure {
                controller.statusNotice = "Unable to log dose. Check values and retry."
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument)
            .then(
                if (showTopChrome) {
                    Modifier.statusBarsPadding().navigationBarsPadding().imePadding()
                } else {
                    Modifier
                },
            ),
    ) {
        if (showTopChrome) {
            DoseLoggerTopBar(
                dayKey = dayKey,
                editing = editingDose != null,
                mode = controller.mode,
                discardConfirmOpen = controller.discardConfirmOpen,
                stagedCount = activeStaging.stagedItems.size,
                onSelectMode = { controller.mode = it },
                onOpenAnalytics = onOpenAnalytics,
                onKeepEditing = { controller.discardConfirmOpen = false },
                onConfirmDiscard = {
                    controller.discardConfirmOpen = false
                    updateStaging(IntakeStagingState.Empty)
                    onDismiss()
                },
                onClose = ::requestClose,
            )
        } else if (editingDose == null) {
            DoseModeSubStrip(
                selected = controller.mode,
                onSelect = { controller.mode = it },
                onOpenAnalytics = onOpenAnalytics,
            )
        }

        when (controller.mode) {
            GooseDoseLoggerMode.STACK_AND_CABINET -> DoseStackAndCabinetBody(
                controller = controller,
                selectedDate = selectedDate,
                dayKey = dayKey,
                zone = zone,
                effectiveTakenAtEpochSec = effectiveTakenAtEpochSec,
                showTopChrome = showTopChrome,
                editingDose = editingDose,
                activeStaging = activeStaging,
                isSharedTray = sharedStagingState != null,
                onUpdateStaging = ::updateStaging,
                onTakenAtChange = { nextEpochSec ->
                    val (syncedEpoch, nextStaging) = applyCaptureTimestampEdit(activeStaging, nextEpochSec)
                    controller.takenAtEpochSec = syncedEpoch
                    onExternalTakenAtChange?.invoke(syncedEpoch)
                    updateStaging(nextStaging)
                },
                onCommitItems = ::commitStagedItems,
                onSaveEditedDose = { updated ->
                    if (onDirectSaveEditedDose != null) {
                        onDirectSaveEditedDose(updated)
                    } else {
                        scope.launch {
                            withContext(Dispatchers.IO) { BiohackStoreProvider.get(context).updateDose(updated) }
                            CoreReaderState.noteDataChanged()
                            onDismiss()
                        }
                    }
                },
                onDeleteEditedDose = { id ->
                    if (onDirectDeleteEditedDose != null) {
                        onDirectDeleteEditedDose(id)
                    } else {
                        scope.launch {
                            withContext(Dispatchers.IO) { BiohackStoreProvider.get(context).deleteDose(id) }
                            CoreReaderState.noteDataChanged()
                            onDismiss()
                        }
                    }
                },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
            GooseDoseLoggerMode.SCHEDULE -> LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(16.dp),
            ) {
                item(key = "sched_builder") {
                    PkScheduleBuilderPanel(
                        selectedDate = selectedDate,
                        zone = zone,
                        allCompounds = controller.loaded.allCompounds,
                        initialCompoundId = controller.selectedSpec.id,
                        recentCompoundIds = controller.loaded.recentCompoundIds,
                        onSaveSchedule = { sched ->
                            if (onDirectSaveSchedule != null) {
                                onDirectSaveSchedule(sched)
                            } else {
                                scope.launch {
                                    withContext(Dispatchers.IO) { BiohackStoreProvider.get(context).upsertSchedule(sched) }
                                    controller.revision++
                                    controller.mode = GooseDoseLoggerMode.STACK_AND_CABINET
                                    CoreReaderState.noteDataChanged()
                                }
                            }
                        },
                    )
                }
            }
            GooseDoseLoggerMode.CUSTOM -> LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(16.dp),
            ) {
                item(key = "custom_builder") {
                    PkCustomCompoundPanel(
                        onSaveCustomCompound = { spec ->
                            if (onDirectSaveCustomCompound != null) {
                                onDirectSaveCustomCompound(spec)
                            } else {
                                scope.launch {
                                    withContext(Dispatchers.IO) { BiohackStoreProvider.get(context).upsertCustomCompound(spec) }
                                    controller.revision++
                                    controller.selectedSpec = spec
                                    controller.mode = GooseDoseLoggerMode.STACK_AND_CABINET
                                    CoreReaderState.noteDataChanged()
                                }
                            }
                        },
                    )
                }
            }
            GooseDoseLoggerMode.SUPPLY_AND_VIAL -> LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(16.dp),
            ) {
                item(key = "inline_supply_vial") {
                    PkInlineSupplyAndVialSection(
                        allCompounds = controller.loaded.allCompounds,
                        savedPresets = controller.loaded.savedPresets,
                        inventoryByCompoundId = controller.loaded.inventoryByCompoundId,
                        initialCompoundId = controller.selectedSpec.id,
                        initialTab = controller.supplyTab,
                        onSavePreset = { preset ->
                            scope.launch {
                                withContext(Dispatchers.IO) { BiohackStoreProvider.get(context).upsertPreset(preset) }
                                controller.revision++
                                CoreReaderState.noteDataChanged()
                            }
                        },
                        onDeletePreset = { id ->
                            scope.launch {
                                withContext(Dispatchers.IO) { BiohackStoreProvider.get(context).deletePreset(id) }
                                controller.revision++
                                CoreReaderState.noteDataChanged()
                            }
                        },
                        onApplyPresetDose = { cid, qty, label ->
                            controller.loaded.allCompounds.firstOrNull { it.id.equals(cid, true) }?.let { spec ->
                                controller.selectedSpec = spec
                                controller.amountText = formatCompactDecimal(qty.amount, 2)
                                controller.unit = qty.unit
                                controller.noteText = label
                                controller.mode = GooseDoseLoggerMode.STACK_AND_CABINET
                            }
                        },
                        onSaveInventory = { item ->
                            scope.launch {
                                withContext(Dispatchers.IO) { BiohackStoreProvider.get(context).upsertInventory(item) }
                                controller.revision++
                                CoreReaderState.noteDataChanged()
                            }
                        },
                        onDeleteInventory = { cid ->
                            scope.launch {
                                withContext(Dispatchers.IO) { BiohackStoreProvider.get(context).deleteInventory(cid) }
                                controller.revision++
                                CoreReaderState.noteDataChanged()
                            }
                        },
                    )
                }
            }
            GooseDoseLoggerMode.HALF_LIFE_OVERRIDE -> LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(16.dp),
            ) {
                item(key = "override_panel") {
                    PkHalfLifeOverridePanel(
                        allCompounds = controller.loaded.allCompounds,
                        overrides = controller.loaded.overrides,
                        initialCompoundId = controller.selectedSpec.id,
                        onSaveOverride = { ov ->
                            if (onDirectSaveOverride != null) {
                                onDirectSaveOverride(ov)
                            } else {
                                scope.launch {
                                    withContext(Dispatchers.IO) { BiohackStoreProvider.get(context).upsertCompoundOverride(ov) }
                                    controller.revision++
                                    controller.mode = GooseDoseLoggerMode.STACK_AND_CABINET
                                    CoreReaderState.noteDataChanged()
                                }
                            }
                        },
                        onDeleteOverride = { cid ->
                            if (onDirectDeleteOverride != null) {
                                onDirectDeleteOverride(cid)
                            } else {
                                scope.launch {
                                    withContext(Dispatchers.IO) { BiohackStoreProvider.get(context).deleteCompoundOverride(cid) }
                                    controller.revision++
                                    CoreReaderState.noteDataChanged()
                                }
                            }
                        },
                    )
                }
            }
        }

        if (showTopChrome && activeStaging.stagedItems.isNotEmpty()) {
            DoseStickyStagingFooter(
                stagingState = activeStaging,
                inspectedDoseKey = controller.inspectedDoseKey,
                saveStackExpanded = controller.saveStackExpanded,
                saveStackName = controller.saveStackName,
                onStepCount = { key, delta ->
                    updateStaging(IntakeStagingReducer.stepItemCount(activeStaging, key, delta))
                },
                onToggleInspect = { key ->
                    controller.inspectedDoseKey = if (controller.inspectedDoseKey == key) null else key
                },
                onToggleSaveStack = { controller.saveStackExpanded = !controller.saveStackExpanded },
                onSaveStackNameChange = { controller.saveStackName = it },
                onClear = {
                    controller.inspectedDoseKey = null
                    updateStaging(IntakeStagingState.Empty)
                },
                onCommit = {
                    commitStagedItems(activeStaging.stagedItems, effectiveTakenAtEpochSec)
                },
            )
        }
    }
}

@Composable
private fun DoseLoggerTopBar(
    dayKey: String,
    editing: Boolean,
    mode: GooseDoseLoggerMode,
    discardConfirmOpen: Boolean,
    stagedCount: Int,
    onSelectMode: (GooseDoseLoggerMode) -> Unit,
    onOpenAnalytics: (() -> Unit)?,
    onKeepEditing: () -> Unit,
    onConfirmDiscard: () -> Unit,
    onClose: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (editing) "EDIT LOGGED DOSE · $dayKey" else "DOSE & STACK LOGGER · $dayKey",
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                )
                Text(
                    text = if (editing) "Adjust quantity, route or timestamp" else "Stacks · Clinical & DoseWiki Catalog",
                    style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                )
            }
            if (onOpenAnalytics != null) {
                PkSmallOptionChip(label = "BODY LOAD ›", selected = false, onClick = onOpenAnalytics)
                Spacer(Modifier.width(6.dp))
            }
            IconButton(onClick = onClose, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Rounded.Close, contentDescription = "Close", tint = tokens.contentSecondary)
            }
        }
        if (!editing) {
            DoseModeSubStrip(selected = mode, onSelect = onSelectMode, onOpenAnalytics = null)
        }
        if (discardConfirmOpen) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(GooseShapes.Card)
                    .background(tokens.surfaceSlab)
                    .border(0.5.dp, tokens.signalWarning, GooseShapes.Card)
                    .padding(10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Discard $stagedCount staged?",
                    style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                    modifier = Modifier.weight(1f),
                )
                PkSmallOptionChip("Keep", true, onKeepEditing)
                PkSmallOptionChip("Discard", false, onConfirmDiscard)
            }
        }
    }
}

@Composable
private fun DoseModeSubStrip(
    selected: GooseDoseLoggerMode,
    onSelect: (GooseDoseLoggerMode) -> Unit,
    onOpenAnalytics: (() -> Unit)?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 4.dp)
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        GooseDoseLoggerMode.entries.forEach { m ->
            PkSmallOptionChip(label = m.label, selected = m == selected, onClick = { onSelect(m) })
        }
        if (onOpenAnalytics != null) {
            PkSmallOptionChip(label = "BODY LOAD ›", selected = false, onClick = onOpenAnalytics)
        }
    }
}

@Composable
private fun DoseStackAndCabinetBody(
    controller: DoseLoggerController,
    selectedDate: LocalDate,
    dayKey: String,
    zone: ZoneId,
    effectiveTakenAtEpochSec: Long,
    showTopChrome: Boolean,
    editingDose: DoseEvent?,
    activeStaging: IntakeStagingState,
    isSharedTray: Boolean,
    onUpdateStaging: (IntakeStagingState) -> Unit,
    onTakenAtChange: (Long) -> Unit,
    onCommitItems: (List<StagedIntakeItem>, Long) -> Unit,
    onSaveEditedDose: (DoseEvent) -> Unit,
    onDeleteEditedDose: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val ld = controller.loaded
    val stagedKeys = remember(activeStaging.stagedItems) { activeStaging.stagedItems.map { it.key }.toSet() }
    val bundles = remember(ld.stackItems, ld.savedPresets, ld.todayDoses, ld.allCompounds, ld.lastDoseMemory) {
        PkStackBundleResolver.resolveBundles(
            stackItems = ld.stackItems,
            savedPresets = ld.savedPresets,
            todayDoses = ld.todayDoses,
            allCompounds = ld.allCompounds,
            lastDoseMemory = ld.lastDoseMemory,
        )
    }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (!controller.statusNotice.isNullOrBlank()) {
            item(key = "dose_notice") {
                Text(text = controller.statusNotice!!, style = GooseType.MonoCaption.copy(color = tokens.signalWarning))
            }
        }

        if (editingDose == null && controller.searchQuery.isBlank() && bundles.isNotEmpty()) {
            item(key = "stacks_hdr") {
                Text("1-TAP STACK CHECKOFF", style = GooseType.MonoLabel.copy(color = tokens.signalLabActive))
            }
            itemsIndexed(
                items = bundles,
                key = { idx, b -> "${b.bundleId}_$idx" },
                contentType = { _, _ -> "stack_card" },
            ) { _, bundle ->
                DoseStackCheckoffCard(
                    bundle = bundle,
                    uncheckedKeys = controller.uncheckedStackItemKeys,
                    isSharedTray = isSharedTray,
                    submitting = controller.submitting,
                    onToggleCheck = { itemKey ->
                        controller.uncheckedStackItemKeys = if (itemKey in controller.uncheckedStackItemKeys) {
                            controller.uncheckedStackItemKeys - itemKey
                        } else {
                            controller.uncheckedStackItemKeys + itemKey
                        }
                    },
                    onLogRemainingNow = { itemsToLog ->
                        if (isSharedTray) {
                            onUpdateStaging(IntakeStagingReducer.stageAll(activeStaging, itemsToLog, effectiveTakenAtEpochSec))
                        } else {
                            onCommitItems(itemsToLog, effectiveTakenAtEpochSec)
                        }
                    },
                    onStageRemaining = { itemsToStage ->
                        onUpdateStaging(IntakeStagingReducer.stageAll(activeStaging, itemsToStage, effectiveTakenAtEpochSec))
                    },
                )
            }
        }

        if (editingDose == null && controller.searchQuery.isBlank() && ld.dueSchedules.isNotEmpty()) {
            item(key = "due_sched_hdr") {
                Text("DUE TITRATION / SCHEDULE", style = GooseType.MonoLabel.copy(color = tokens.signalLabActive))
            }
            itemsIndexed(
                items = ld.dueSchedules,
                key = { idx, s -> "due_${s.scheduleId}_$idx" },
                contentType = { _, _ -> "due_row" },
            ) { _, sug ->
                val spec = ld.allCompounds.firstOrNull { it.id.equals(sug.compoundId, true) }
                if (spec != null) {
                    val slotKey = "sched:${sug.scheduleId}:$dayKey"
                    val doseKey = "dose:$slotKey"
                    val staged = StagedIntakeItem.Dose(
                        key = doseKey,
                        compoundSpec = spec,
                        label = formatPkChipLabel(spec),
                        quantity = sug.quantity,
                        route = sug.route,
                        formulation = sug.formulation,
                        note = sug.stepLabel,
                        scheduleId = sug.scheduleId,
                        scheduleSlotKey = slotKey,
                        sourceKind = DoseSourceKind.SCHEDULE,
                        isInjectableOrVial = isInjectableOrVialCompound(spec, ld.savedPresets),
                    )
                    DoseDueScheduleRow(
                        suggestion = sug,
                        isStaged = doseKey in stagedKeys,
                        onConfirmOrStage = {
                            if (isSharedTray) {
                                onUpdateStaging(IntakeStagingReducer.toggleStage(activeStaging, staged, effectiveTakenAtEpochSec))
                            } else {
                                onCommitItems(listOf(staged), effectiveTakenAtEpochSec)
                            }
                        },
                    )
                }
            }
        }

        if (editingDose == null) {
            item(key = "compound_search_picker") {
                DoseCompoundSearchAndCabinetSection(
                    controller = controller,
                    stagedKeys = stagedKeys,
                    onSelectSpec = { spec -> controller.applyCompoundSelection(spec, ld.lastDoseMemory) },
                    onToggleStageCabinet = { option ->
                        controller.applyCompoundSelection(option.spec, ld.lastDoseMemory)
                        onUpdateStaging(IntakeStagingReducer.toggleStage(activeStaging, option.stagedDose, effectiveTakenAtEpochSec))
                    },
                )
            }
        }

        item(key = "dose_stepper_card") {
            GooseDoseStepperCard(
                controller = controller,
                selectedDate = selectedDate,
                zone = zone,
                effectiveTakenAtEpochSec = effectiveTakenAtEpochSec,
                showTimeStrip = showTopChrome || editingDose != null,
                editingDose = editingDose,
                isSharedTray = isSharedTray,
                onTakenAtChange = onTakenAtChange,
                onStageToTray = { stagedDose ->
                    onUpdateStaging(IntakeStagingReducer.stageAll(activeStaging, listOf(stagedDose), effectiveTakenAtEpochSec))
                },
                onLogSingleImmediate = { stagedDose ->
                    onCommitItems(listOf(stagedDose), effectiveTakenAtEpochSec)
                },
                onSaveEditedDose = onSaveEditedDose,
                onDeleteEditedDose = onDeleteEditedDose,
                onOpenSupplyTab = { tab ->
                    controller.supplyTab = tab
                    controller.mode = GooseDoseLoggerMode.SUPPLY_AND_VIAL
                },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DoseStackCheckoffCard(
    bundle: PkStackBundle,
    uncheckedKeys: Set<String>,
    isSharedTray: Boolean,
    submitting: Boolean,
    onToggleCheck: (String) -> Unit,
    onLogRemainingNow: (List<StagedIntakeItem.Dose>) -> Unit,
    onStageRemaining: (List<StagedIntakeItem.Dose>) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val activeRemaining = remember(bundle.items, uncheckedKeys) {
        bundle.items.filter { !it.takenToday && it.itemKey !in uncheckedKeys }.map { it.stagedDose }
    }
    val progressLabel = if (bundle.isComplete) {
        "${bundle.totalCount}/${bundle.totalCount} COMPLETE"
    } else {
        "${bundle.takenCount}/${bundle.totalCount} TAKEN"
    }
    val accent = if (bundle.isComplete) tokens.signalRecoveryHigh else tokens.signalLabActive

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, if (bundle.isComplete) tokens.signalRecoveryHigh.copy(alpha = 0.45f) else tokens.borderGridRule, GooseShapes.Card)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = bundle.title, style = GooseType.CardTitle.copy(color = tokens.contentPrimary))
            Text(text = progressLabel, style = GooseType.MonoLabel.copy(color = accent))
        }
        GooseMicroTickBar(
            fraction = bundle.progressFraction,
            accent = accent,
            segments = bundle.totalCount.coerceIn(4, 16),
            height = 10.dp,
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            bundle.items.forEach { item ->
                val checked = item.takenToday || item.itemKey !in uncheckedKeys
                Row(
                    modifier = Modifier
                        .clip(GooseShapes.Control)
                        .background(if (checked) tokens.surfaceElevated else tokens.surfaceInstrument)
                        .border(
                            0.5.dp,
                            when {
                                item.takenToday -> tokens.signalRecoveryHigh.copy(alpha = 0.6f)
                                checked -> tokens.contentPrimary
                                else -> tokens.borderHairline
                            },
                            GooseShapes.Control,
                        )
                        .goosePressable(
                            enabled = !item.takenToday,
                            pressedScale = 0.96f,
                            role = Role.Checkbox,
                            onClick = { onToggleCheck(item.itemKey) },
                        )
                        .padding(horizontal = 9.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (checked) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = null,
                            tint = if (item.takenToday) tokens.signalRecoveryHigh else tokens.contentPrimary,
                            modifier = Modifier.size(13.dp),
                        )
                    }
                    Text(
                        text = "${item.displayLabel} ${item.quantity.formatCompact()}",
                        style = GooseType.MonoCaption.copy(
                            color = if (checked) tokens.contentPrimary else tokens.contentTertiary,
                        ),
                    )
                }
            }
        }
        if (!bundle.isComplete && activeRemaining.isNotEmpty()) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!isSharedTray) {
                    PkSmallOptionChip(
                        label = "+ STAGE (${activeRemaining.size})",
                        selected = false,
                        onClick = { onStageRemaining(activeRemaining) },
                    )
                }
                GoosePrimaryButton(
                    text = if (isSharedTray) {
                        "Stage ${bundle.title} (${activeRemaining.size})"
                    } else if (activeRemaining.size == bundle.totalCount) {
                        "Log All (${activeRemaining.size})"
                    } else {
                        "Log Remaining (${activeRemaining.size})"
                    },
                    enabled = !submitting,
                    onClick = { onLogRemainingNow(activeRemaining) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun DoseDueScheduleRow(
    suggestion: PkScheduledDoseSuggestion,
    isStaged: Boolean,
    onConfirmOrStage: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.signalLabActive.copy(alpha = 0.45f), GooseShapes.Card)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "${suggestion.compoundName} · ${suggestion.quantity.formatCompact()}",
                style = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(text = suggestion.dueLabel, style = GooseType.MonoCaption.copy(color = tokens.contentSecondary), maxLines = 1)
        }
        PkSmallOptionChip(
            label = if (isStaged) "STAGED" else "LOG SCHEDULED",
            selected = isStaged,
            onClick = onConfirmOrStage,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DoseCompoundSearchAndCabinetSection(
    controller: DoseLoggerController,
    stagedKeys: Set<String>,
    onSelectSpec: (PkCompoundSpec) -> Unit,
    onToggleStageCabinet: (IntakeCabinetDoseOption) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val ld = controller.loaded
    val trimmed = controller.searchQuery.trim()
    val matches = remember(ld.allCompounds, trimmed, ld.recentCompoundIds, controller.selectedSpec.id) {
        filterCompoundsForPicker(
            allCompounds = ld.allCompounds,
            query = trimmed,
            recentlyLoggedIds = ld.recentCompoundIds,
            selectedCompoundId = controller.selectedSpec.id,
            maxResults = 40,
        )
    }
    val (clinicalMatches, refMatches) = remember(matches) { splitLedgerCompounds(matches) }
    val cabinetOptions = remember(ld.allCompounds, ld.savedPresets, ld.recentCompoundIds, ld.inventoryByCompoundId, ld.lastDoseMemory) {
        buildMyCabinetDoseOptionsWithMemory(
            allCompounds = ld.allCompounds,
            savedPresets = ld.savedPresets.filterNot { it.label.startsWith("Stack:", true) },
            recentCompoundIds = ld.recentCompoundIds,
            inventoryByCompoundId = ld.inventoryByCompoundId,
            lastDoseMemory = ld.lastDoseMemory,
            maxItems = 8,
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PkMonoTextField(
            value = controller.searchQuery,
            onValueChange = { controller.searchQuery = it },
            label = "Search ${ld.allCompounds.size} compounds (clinical & DoseWiki CC0)",
            numeric = false,
            modifier = Modifier.fillMaxWidth(),
        )
        if (trimmed.isNotEmpty()) {
            if (clinicalMatches.isNotEmpty()) {
                Text("CLINICAL & CUSTOM (${clinicalMatches.size})", style = GooseType.MonoLabel.copy(color = tokens.contentTertiary))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    itemsIndexed(items = clinicalMatches, key = { idx, c -> "clin_${c.id}_$idx" }) { idx, spec ->
                        PkFilterChip(
                            label = formatPkChipLabel(spec),
                            selected = spec.id == controller.selectedSpec.id,
                            dotColor = resolvePkSeriesColor(pkSeriesColorRoleFor(spec.id, idx), tokens),
                            onClick = { onSelectSpec(spec) },
                        )
                    }
                }
            }
            if (refMatches.isNotEmpty()) {
                Text("DOSE.WIKI REFERENCE (${refMatches.size})", style = GooseType.MonoLabel.copy(color = tokens.contentTertiary))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    itemsIndexed(items = refMatches, key = { idx, c -> "ref_${c.id}_$idx" }) { idx, spec ->
                        PkFilterChip(
                            label = formatPkChipLabel(spec),
                            selected = spec.id == controller.selectedSpec.id,
                            dotColor = resolvePkSeriesColor(pkSeriesColorRoleFor(spec.id, idx), tokens),
                            onClick = { onSelectSpec(spec) },
                        )
                    }
                }
            }
            if (clinicalMatches.isEmpty() && refMatches.isEmpty()) {
                Text("No matching compounds for \"$trimmed\".", style = GooseType.Caption.copy(color = tokens.contentSecondary))
            }
        } else {
            Text("MY CABINET (REMEMBERED DOSES)", style = GooseType.MonoLabel.copy(color = tokens.contentTertiary))
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                cabinetOptions.forEach { option ->
                    val selected = option.key in stagedKeys || option.spec.id == controller.selectedSpec.id
                    Column(
                        modifier = Modifier
                            .clip(GooseShapes.Card)
                            .background(if (selected) tokens.surfaceElevated else tokens.surfaceSlab)
                            .border(0.5.dp, if (selected) tokens.contentPrimary else tokens.borderHairline, GooseShapes.Card)
                            .goosePressable(pressedScale = 0.96f, role = Role.Button) { onToggleStageCabinet(option) }
                            .padding(horizontal = 11.dp, vertical = 7.dp),
                    ) {
                        Text(option.label, style = GooseType.TabularSmall.copy(color = tokens.contentPrimary), maxLines = 1)
                        Text(option.subtitle, style = GooseType.MonoCaption.copy(color = tokens.contentSecondary), maxLines = 1)
                    }
                }
            }
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                itemsIndexed(items = matches, key = { idx, c -> "all_pick_${c.id}_$idx" }) { idx, spec ->
                    PkFilterChip(
                        label = formatPkChipLabel(spec),
                        selected = spec.id == controller.selectedSpec.id,
                        dotColor = resolvePkSeriesColor(pkSeriesColorRoleFor(spec.id, idx), tokens),
                        onClick = { onSelectSpec(spec) },
                    )
                }
            }
        }
    }
}

@Composable
private fun GooseDoseStepperCard(
    controller: DoseLoggerController,
    selectedDate: LocalDate,
    zone: ZoneId,
    effectiveTakenAtEpochSec: Long,
    showTimeStrip: Boolean,
    editingDose: DoseEvent?,
    isSharedTray: Boolean,
    onTakenAtChange: (Long) -> Unit,
    onStageToTray: (StagedIntakeItem.Dose) -> Unit,
    onLogSingleImmediate: (StagedIntakeItem.Dose) -> Unit,
    onSaveEditedDose: (DoseEvent) -> Unit,
    onDeleteEditedDose: (String) -> Unit,
    onOpenSupplyTab: (PkReconstitutionSheetTab) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val haptics = LocalHapticFeedback.current
    val spec = controller.selectedSpec
    val ld = controller.loaded
    val inventoryItem = ld.inventoryByCompoundId[spec.id.lowercase(Locale.US)]
    val (parsedAmt, effectiveQty) = resolveStepperPreviewQuantity(controller.amountText, controller.unit)
    val smartStep = remember(spec.id, controller.unit) {
        PkLastDoseMemoryResolver.resolveSmartDoseStep(spec, controller.unit)
    }
    val overrideHl = controller.overrideHalfLifeText.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.05..1_000.0 }
    val injectable = isInjectableOrVialCompound(spec, ld.savedPresets)

    val preview = remember(
        spec, effectiveQty, effectiveTakenAtEpochSec, controller.route, controller.formulation,
        controller.fedState, controller.doseUnknown, overrideHl, ld.todayDoses, ld.plannedBedtimeEpochSec,
        ld.savedPresets, inventoryItem, controller.inlineVialExpanded, controller.inlineVialMgText, controller.inlineDiluentMlText,
    ) {
        LiveDosePreviewMath.compute(
            spec = spec,
            quantity = effectiveQty,
            takenAtEpochSec = effectiveTakenAtEpochSec,
            route = controller.route,
            formulation = controller.formulation,
            fedState = controller.fedState,
            doseUnknown = controller.doseUnknown,
            overrideHalfLifeHours = overrideHl,
            existingDoses = ld.todayDoses.filterNot { it.id == editingDose?.id },
            plannedBedtimeEpochSec = ld.plannedBedtimeEpochSec,
            bodyContext = ld.bodyContext,
            mealEpochsSec = ld.mealEpochsSec,
            savedPresets = ld.savedPresets,
            inventoryItem = inventoryItem,
            vialMgOverride = if (controller.inlineVialExpanded) controller.inlineVialMgText.toDoubleOrNull() else null,
            diluentMlOverride = if (controller.inlineVialExpanded) controller.inlineDiluentMlText.toDoubleOrNull() else null,
            zone = zone,
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderDockActive, GooseShapes.Card)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = spec.name, style = GooseType.CardTitle.copy(color = tokens.contentPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(text = "${formatHalfLifeSummary(spec)} · ${formatTmaxSummary(spec)}", style = GooseType.MonoCaption.copy(color = tokens.contentSecondary), maxLines = 1)
            }
            if (inventoryItem != null) {
                GoosePkSupplyBadge(item = inventoryItem, onClick = { onOpenSupplyTab(PkReconstitutionSheetTab.SUPPLY) })
            } else {
                PkSmallOptionChip(label = "SUPPLY", selected = false, onClick = { onOpenSupplyTab(PkReconstitutionSheetTab.SUPPLY) })
            }
        }

        if (!controller.doseUnknown) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PkSmallOptionChip(
                    label = "−",
                    selected = false,
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        val cur = parsedAmt ?: spec.defaultDose.amount
                        val next = (cur - smartStep).coerceAtLeast(smartStep * 0.25)
                        controller.amountText = formatCompactDecimal(next, 2)
                    },
                )
                PkMonoTextField(
                    value = controller.amountText,
                    onValueChange = { controller.amountText = it; controller.statusNotice = null },
                    label = "Dose (${controller.unit.symbol})",
                    numeric = true,
                    modifier = Modifier.weight(1f),
                )
                PkSmallOptionChip(
                    label = "+",
                    selected = false,
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        val cur = parsedAmt ?: 0.0
                        controller.amountText = formatCompactDecimal(cur + smartStep, 2)
                    },
                )
                allowedUnitsForFamily(spec.unitFamily).forEach { u ->
                    PkSmallOptionChip(label = u.symbol, selected = controller.unit == u, onClick = { controller.unit = u })
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(0.5 to "0.5×", 1.0 to "1×", 1.5 to "1.5×", 2.0 to "2×").forEach { (mult, lbl) ->
                    val targetAmt = spec.defaultDose.amount * mult
                    PkSmallOptionChip(
                        label = lbl,
                        selected = parsedAmt != null && kotlin.math.abs(parsedAmt - targetAmt) < 0.01 && controller.unit == spec.defaultDose.unit,
                        onClick = {
                            controller.unit = spec.defaultDose.unit
                            controller.amountText = formatCompactDecimal(targetAmt, 2)
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            val routes = (listOf(spec.defaultRoute) + COMMON_ROUTES).distinct()
            itemsIndexed(items = routes, key = { idx, r -> "rt_${r.name}_$idx" }) { _, r ->
                PkSmallOptionChip(label = r.label.uppercase(Locale.US), selected = controller.route == r, onClick = { controller.route = r })
            }
        }

        if (showTimeStrip) {
            DoseQuickTimeStrip(
                epochSec = effectiveTakenAtEpochSec,
                selectedDate = selectedDate,
                zone = zone,
                onChange = onTakenAtChange,
            )
        }

        LiveDosePreviewStrip(
            preview = preview,
            injectable = injectable,
            inlineVialExpanded = controller.inlineVialExpanded,
            vialMgText = controller.inlineVialMgText,
            diluentMlText = controller.inlineDiluentMlText,
            onToggleVialMath = { controller.inlineVialExpanded = !controller.inlineVialExpanded },
            onVialMgChange = { controller.inlineVialMgText = it },
            onDiluentMlChange = { controller.inlineDiluentMlText = it },
        )

        PkDoseOptionsAccordion(
            expanded = controller.optionsExpanded,
            onToggle = { controller.optionsExpanded = !controller.optionsExpanded },
            doseUnknown = controller.doseUnknown,
            onDoseUnknownChange = { controller.doseUnknown = it },
            fedState = controller.fedState,
            onFedStateChange = { controller.fedState = it },
            noteText = controller.noteText,
            onNoteChange = { controller.noteText = it },
            hasHalfLife = spec.halfLifeHours != null,
            overrideHalfLifeText = controller.overrideHalfLifeText,
            onOverrideHalfLifeChange = { controller.overrideHalfLifeText = it },
        )

        DoseStepperActionButtons(
            controller = controller,
            editingDose = editingDose,
            parsedAmt = parsedAmt,
            overrideHl = overrideHl,
            injectable = injectable,
            isSharedTray = isSharedTray,
            onStageToTray = onStageToTray,
            onLogSingleImmediate = onLogSingleImmediate,
            onSaveEditedDose = onSaveEditedDose,
            onDeleteEditedDose = onDeleteEditedDose,
        )
    }
}

@Composable
private fun DoseQuickTimeStrip(
    epochSec: Long,
    selectedDate: LocalDate,
    zone: ZoneId,
    onChange: (Long) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("TIME TAKEN", style = GooseType.MonoLabel.copy(color = tokens.contentTertiary))
            Text(formatEpochHm(epochSec, zone), style = GooseType.MonoValue.copy(color = tokens.contentPrimary))
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PkSmallOptionChip("NOW", false, { onChange(resolveDefaultCaptureEpochSec(selectedDate, Instant.now(), zone)) }, Modifier.weight(1f))
            PkSmallOptionChip("-15M", false, { onChange(stepCaptureEpochSec(epochSec, -900L, selectedDate, zone)) }, Modifier.weight(1f))
            PkSmallOptionChip("-30M", false, { onChange(stepCaptureEpochSec(epochSec, -1_800L, selectedDate, zone)) }, Modifier.weight(1f))
            PkSmallOptionChip("-1H", false, { onChange(stepCaptureEpochSec(epochSec, -3_600L, selectedDate, zone)) }, Modifier.weight(1f))
            PkSmallOptionChip("+15M", false, { onChange(stepCaptureEpochSec(epochSec, +900L, selectedDate, zone)) }, Modifier.weight(1f))
        }
    }
}

@Composable
internal fun LiveDosePreviewStrip(
    preview: LiveDosePreviewSummary,
    injectable: Boolean,
    inlineVialExpanded: Boolean,
    vialMgText: String,
    diluentMlText: String,
    onToggleVialMath: () -> Unit,
    onVialMgChange: (String) -> Unit,
    onDiluentMlChange: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val primaryLine = buildList {
        preview.peakLabel?.let { add(it) }
        preview.ethanolClearedByLabel?.let { add(it) }
        if (preview.creatineProjectedPct != null) {
            add("Saturation ${preview.creatineCurrentPct?.toInt() ?: 0}% → ${preview.creatineProjectedPct.toInt()}%")
        }
        preview.inventoryPreviewLabel?.let { add(it) }
    }.joinToString(" · ")

    if (primaryLine.isEmpty() && preview.bedtimeWarningLabel == null && !injectable && preview.u100SummaryLabel == null) return

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Control)
            .background(tokens.surfaceInstrument)
            .border(0.5.dp, if (preview.exceedsCaffeineWiredThreshold) tokens.signalWarning else tokens.borderHairline, GooseShapes.Control)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (primaryLine.isNotEmpty()) {
            Text(text = primaryLine, style = GooseType.MonoCaption.copy(color = tokens.signalLabActive))
        }
        preview.bedtimeWarningLabel?.let { warn ->
            Text(text = "Bedtime caution: $warn", style = GooseType.MonoCaption.copy(color = tokens.signalWarning))
        }
        preview.ethanolDisclaimer?.let { disc ->
            Text(text = disc, style = GooseType.Caption.copy(color = tokens.contentTertiary))
        }
        if (injectable) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = preview.u100SummaryLabel ?: "Vial U-100 syringe conversion",
                    style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
                    modifier = Modifier.weight(1f),
                )
                PkSmallOptionChip(
                    label = if (inlineVialExpanded) "HIDE VIAL" else "VIAL U-100",
                    selected = inlineVialExpanded,
                    onClick = onToggleVialMath,
                )
            }
            if (inlineVialExpanded) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    PkMonoTextField(vialMgText, onVialMgChange, "Vial (mg)", true, Modifier.weight(1f))
                    PkMonoTextField(diluentMlText, onDiluentMlChange, "Diluent (mL)", true, Modifier.weight(1f))
                }
            }
            Text(
                text = preview.u100Disclaimer ?: PkReconstitutionMath.ARITHMETIC_DISCLAIMER,
                style = GooseType.Caption.copy(color = tokens.contentTertiary),
            )
        }
    }
}

@Composable
private fun DoseStepperActionButtons(
    controller: DoseLoggerController,
    editingDose: DoseEvent?,
    parsedAmt: Double?,
    overrideHl: Double?,
    injectable: Boolean,
    isSharedTray: Boolean,
    onStageToTray: (StagedIntakeItem.Dose) -> Unit,
    onLogSingleImmediate: (StagedIntakeItem.Dose) -> Unit,
    onSaveEditedDose: (DoseEvent) -> Unit,
    onDeleteEditedDose: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val spec = controller.selectedSpec
    val valid = controller.doseUnknown || (parsedAmt != null && parsedAmt > 0.0)
    val qty = DoseQuantity(if (controller.doseUnknown) 0.0 else (parsedAmt ?: 0.0), controller.unit)

    fun buildStaged(): StagedIntakeItem.Dose = StagedIntakeItem.Dose(
        key = "dose:manual:${spec.id}:${controller.route.name}",
        compoundSpec = spec,
        label = formatPkChipLabel(spec),
        quantity = qty,
        route = controller.route,
        formulation = controller.formulation,
        fedState = controller.fedState,
        doseUnknown = controller.doseUnknown,
        note = controller.noteText,
        overrideHalfLifeHours = overrideHl,
        isInjectableOrVial = injectable,
    )

    if (editingDose != null) {
        GoosePrimaryButton(
            text = "Save Dose Changes",
            enabled = valid && !controller.submitting,
            onClick = {
                if (!valid) return@GoosePrimaryButton
                val sameSpec = resolveCanonicalPkCompoundId(editingDose.compoundId).equals(spec.id, true)
                val updated = createDoseEventForSpec(
                    id = editingDose.id,
                    spec = spec,
                    quantity = qty,
                    takenAtEpochSec = controller.takenAtEpochSec,
                    route = controller.route,
                    formulation = controller.formulation,
                    fedState = controller.fedState,
                    scheduleId = if (sameSpec) editingDose.scheduleId else null,
                    doseUnknown = controller.doseUnknown,
                    note = controller.noteText,
                    overrideHalfLifeHours = overrideHl ?: if (sameSpec) editingDose.overrideHalfLifeHours else null,
                )
                onSaveEditedDose(updated)
            },
            modifier = Modifier.fillMaxWidth(),
        )
        GooseGhostButton(
            text = "DELETE LOGGED DOSE",
            onClick = { onDeleteEditedDose(editingDose.id) },
            accent = tokens.signalWarning,
            containerColor = tokens.surfaceInstrument,
            borderColor = tokens.signalWarning.copy(alpha = 0.5f),
            modifier = Modifier.fillMaxWidth(),
        )
    } else {
        val amtTag = if (controller.doseUnknown) " · unrecorded" else " · ${qty.formatCompact()}"
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!isSharedTray) {
                GooseGhostButton(
                    text = "+ Stage",
                    enabled = valid && !controller.submitting,
                    onClick = { if (valid) onStageToTray(buildStaged()) },
                    accent = tokens.contentPrimary,
                    containerColor = tokens.surfaceInstrument,
                    borderColor = tokens.borderGridRule,
                    modifier = Modifier.weight(0.8f),
                )
            }
            GoosePrimaryButton(
                text = if (isSharedTray) {
                    "Stage ${formatPkChipLabel(spec)}$amtTag"
                } else {
                    "Log ${formatPkChipLabel(spec)}$amtTag"
                },
                enabled = valid && !controller.submitting,
                onClick = {
                    if (!valid) return@GoosePrimaryButton
                    if (isSharedTray) onStageToTray(buildStaged()) else onLogSingleImmediate(buildStaged())
                },
                modifier = Modifier.weight(1.4f),
            )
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
    val tokens = GooseTheme.tokens
    val doseCount = stagingState.stagedItems.count { it is StagedIntakeItem.Dose }
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (doseCount >= 2) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                Text(
                    text = if (saveStackExpanded) "HIDE SAVE STACK" else "SAVE STAGED AS STACK",
                    style = GooseType.MonoLabel.copy(color = tokens.signalLabActive),
                    modifier = Modifier.goosePressable(pressedScale = 0.96f, role = Role.Button, onClick = onToggleSaveStack),
                )
            }
            if (saveStackExpanded) {
                PkMonoTextField(
                    value = saveStackName,
                    onValueChange = onSaveStackNameChange,
                    label = "Custom Stack name (e.g. Pre-Race Stack)",
                    numeric = false,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        IntakeStagingTray(
            state = stagingState,
            inspectedDoseKey = inspectedDoseKey,
            onStepCount = onStepCount,
            onToggleInspectDose = onToggleInspect,
            onClear = onClear,
            onCommit = onCommit,
        )
    }
}

internal fun buildMyCabinetDoseOptionsWithMemory(
    allCompounds: List<PkCompoundSpec>,
    savedPresets: List<PkPreset>,
    recentCompoundIds: Set<String>,
    inventoryByCompoundId: Map<String, PkInventoryItem>,
    lastDoseMemory: Map<String, PkLastDoseMemory>,
    maxItems: Int = 6,
): List<IntakeCabinetDoseOption> = buildMyCabinetDoseOptions(
    allCompounds = allCompounds,
    savedPresets = savedPresets,
    recentCompoundIds = recentCompoundIds,
    inventoryByCompoundId = inventoryByCompoundId,
    maxItems = maxItems,
    lastDoseMemory = lastDoseMemory,
)

private fun loadDoseLoggerSnapshotOffMain(
    context: Context,
    selectedDate: LocalDate,
    dayKey: String,
    zone: ZoneId,
): DoseLoggerLoadedSnapshot {
    runCatchingCancellable { CoreRead.open(context) }
    val bioStore = BiohackStoreProvider.get(context)
    BiohackStoreProvider.ensureDefaultStack(bioStore)
    val baseCatalog = PkCatalogRegistry.loadAll(context)
    val custom = bioStore.listCustomCompounds()
    val allCompounds = (baseCatalog + custom).distinctBy { it.id.lowercase(Locale.US) }
    val dayStart = selectedDate.atStartOfDay(zone).toEpochSecond()
    val dayEnd = selectedDate.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1L
    val todayDoses = bioStore.dosesForWindow(dayStart, dayEnd)
    val recent60 = bioStore.recentDoses(60)
    val recentIds = recent60.map { it.compoundId.lowercase(Locale.US) }.toSet()
    val memory = PkLastDoseMemoryResolver.resolveMap(recent60, allCompounds)
    val nowSec = Instant.now().epochSecond
    val lookbackDoses = bioStore.dosesForWindow(nowSec - 45L * 86_400L, nowSec + 86_400L)
    val due = bioStore.activeSchedules().mapNotNull { sched ->
        val spec = allCompounds.firstOrNull { it.id.equals(sched.compoundId, true) }
        resolveNextScheduledDose(sched, spec?.name ?: sched.compoundId, lookbackDoses, nowSec)
    }
    val profile = runCatchingCancellable { ProfileStore.from(context) }.getOrNull()
    val mealEpochs = runCatchingCancellable {
        CoreFood.day(dayKey)?.meals?.map { it.start }
    }.getOrNull().orEmpty()
    val bedtime = bioStore.metabolicLog(dayKey)?.bedtimeEpochSec ?: selectedDate.atTime(23, 0).atZone(zone).toEpochSecond()

    return DoseLoggerLoadedSnapshot(
        initialized = true,
        allCompounds = allCompounds,
        stackItems = bioStore.listStack(),
        savedPresets = bioStore.listPresets(),
        inventoryByCompoundId = bioStore.listInventory().associateBy { it.compoundId.lowercase(Locale.US) },
        overrides = bioStore.listCompoundOverrides().associateBy { it.compoundId.lowercase(Locale.US) },
        dueSchedules = due,
        todayDoses = todayDoses,
        recentCompoundIds = recentIds,
        lastDoseMemory = memory,
        plannedBedtimeEpochSec = bedtime,
        bodyContext = PkBodyContext(weightKg = profile?.weightKg ?: 75.0, sex = profile?.sex ?: "male"),
        mealEpochsSec = mealEpochs,
    )
}
