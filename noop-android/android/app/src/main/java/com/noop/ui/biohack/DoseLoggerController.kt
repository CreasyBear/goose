package com.noop.ui.biohack


import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import com.noop.biohack.BiohackJsonCodec
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.PkPreset
import com.noop.biohack.StackCompound
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.Route
import com.noop.core.CoreBiohack
import com.noop.core.takesSite
import com.noop.ui.capture.PkLastDoseMemory
import com.noop.ui.capture.PkLastDoseMemoryResolver
import com.noop.ui.capture.PkStackBundleResolver
import com.noop.ui.capture.exactAmountText
import java.time.Instant
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal enum class GooseDoseLoggerMode(val label: String) {
    STACK_AND_CABINET("Log"),
    SCHEDULE("Schedule"),
    CUSTOM("New"),
    SUPPLY_AND_VIAL("Supply"),
    HALF_LIFE_OVERRIDE("Half-life"),
}

internal enum class PkSheetMode(val label: String) {
    LOG_DOSE("Log"),
    SCHEDULE("Schedule"),
    CUSTOM("New"),
    HALF_LIFE_OVERRIDE("Half-life"),
}

internal enum class PkReconstitutionSheetTab(val label: String) {
    VIAL_U100("Vial + U-100"),
    CAPSULE_PEN("Capsule / pen"),
    SUPPLY("Supply"),
}

internal fun PkSheetMode.toDoseLoggerMode(supplyTab: PkReconstitutionSheetTab? = null): GooseDoseLoggerMode = when {
    supplyTab != null -> GooseDoseLoggerMode.SUPPLY_AND_VIAL
    this == PkSheetMode.LOG_DOSE -> GooseDoseLoggerMode.STACK_AND_CABINET
    this == PkSheetMode.SCHEDULE -> GooseDoseLoggerMode.SCHEDULE
    this == PkSheetMode.CUSTOM -> GooseDoseLoggerMode.CUSTOM
    this == PkSheetMode.HALF_LIFE_OVERRIDE -> GooseDoseLoggerMode.HALF_LIFE_OVERRIDE
    else -> GooseDoseLoggerMode.STACK_AND_CABINET
}

internal data class DoseLoggerLoadedSnapshot(
    val initialized: Boolean = false,
    val allCompounds: List<PkCompoundSpec> = ClinicalCatalog.ALL,
    /** Those in [allCompounds] that were deleted and stay only for the doses that name them. */
    val deletedCompoundIds: Set<String> = emptySet(),
    val stackItems: List<StackCompound> = emptyList(),
    val savedPresets: List<PkPreset> = emptyList(),
    val inventoryByCompoundId: Map<String, PkInventoryItem> = emptyMap(),
    val overrides: Map<String, PkCompoundOverride> = emptyMap(),
    val dueSchedules: List<PkScheduledDoseSuggestion> = emptyList(),
    val activeScheduleCompoundIds: Set<String> = emptySet(),
    val todayDoses: List<DoseEvent> = emptyList(),
    val recentCompoundIds: Set<String> = emptySet(),
    val lastDoseMemory: Map<String, PkLastDoseMemory> = emptyMap(),
    val plannedBedtimeEpochSec: Long? = null,
    val bodyContext: PkBodyContext = PkBodyContext(),
    val mealEpochsSec: List<Long> = emptyList(),
    val lookbackDoses: List<DoseEvent> = emptyList(),
    val measuredOnsetEpochSec: Long? = null,
    val lastMealEpochSec: Long? = null,
)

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
    initialCompoundChosen: Boolean = true,
) {
    var immediateOccurrenceId = "dose_${UUID.randomUUID()}"
    var slot by mutableStateOf<CoreBiohack.DoseSlotRefWire?>(null)
    var mode by mutableStateOf(initialMode)
    var supplyTab by mutableStateOf(initialSupplyTab)
    var selectedSpec by mutableStateOf(initialSpec)

    /** False until a compound is asked for or picked. [selectedSpec] is then only a placeholder and nothing may save. */
    var compoundChosen by mutableStateOf(initialCompoundChosen)
    var searchQuery by mutableStateOf("")
    var journalName by mutableStateOf<String?>(null)
    var selectedAlias by mutableStateOf<String?>(null)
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
    var methodWorkingExpanded by mutableStateOf(false)
    var inlineVialExpanded by mutableStateOf(false)
    var inlineVialMgText by mutableStateOf("")
    var inlineDiluentMlText by mutableStateOf("")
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
    var selectedSiteCode by mutableStateOf<String?>(null)
    var selectedSiteSource by mutableStateOf<String?>(null)
    var selectedLotId by mutableStateOf<String?>(null)
    var selectedLotPresetId by mutableStateOf<String?>(null)
    /** The saved capsules or pen preset picked on the form. It says how many a dose from no vial takes. */
    var pickedPresetId by mutableStateOf<String?>(null)
    /** The preset the dose is saved with: its vial's, else the one picked, else the one a dose being edited came with. */
    val dosePresetId: String? get() = if (selectedLotId == null) pickedPresetId ?: selectedLotPresetId else selectedLotPresetId
    var selectedLotLabel by mutableStateOf<String?>(null)
    var selectedLotSource by mutableStateOf<String?>(null)
    var activeBenchLots by mutableStateOf<List<com.noop.data.VialBenchLotCardDto>>(emptyList())

    /** The name of vial [lotId] among the open ones, with what is left when two share a name. Null when it was not read. */
    fun benchVialName(lotId: String): String? = activeBenchLots.firstOrNull { it.id == lotId }?.let { lot ->
        vialName(lot.label, lot.remainingAmount, lot.unitLabel, activeBenchLots.filter { it.isActiveDraw || it.id == lotId }.map { it.label })
    }?.ifBlank { null }

    /** The picked vial's name, for every place on the sheet that names it. */
    val selectedLotName: String? get() = selectedLotId?.let(::benchVialName) ?: selectedLotLabel?.takeIf { it.isNotBlank() }

    /** The wearer picked a vial, or no vial. The sheet then offers none of its own. */
    var lotTouched by mutableStateOf(false)

    /** The vials the core says the dose on the form can be drawn from. Null until it has answered. */
    var usableLots by mutableStateOf<List<com.noop.core.CoreBiohack.DueDoseLotWire>?>(null)

    /** What was about to be saved and is far above the usual. The sheet asks about it, and saves only on the answer. */
    var largeAmounts by mutableStateOf<List<LargeAmount>>(emptyList())

    /** The wearer's vial cannot give the dose on the form. */
    val pickedLotUnusable: Boolean
        get() = lotTouched && selectedLotId != null && usableLots?.none { it.lotId == selectedLotId } == true
    var loadedDayKey: String? = null
    var loadedCoreRevision: Long = -1L
    var loadedRevision: Int = -1

    fun selectSite(siteCode: String, source: String = "userPicked") {
        selectedSiteCode = siteCode
        selectedSiteSource = source
    }

    fun clearSite() {
        selectedSiteCode = null
        selectedSiteSource = null
    }

    fun selectLot(lot: com.noop.data.VialBenchLotCardDto, source: String = "userPicked") {
        selectedLotId = lot.id
        selectedLotPresetId = lot.presetId
        selectedLotLabel = lot.label.ifBlank { lot.id }
        selectedLotSource = source
        lotTouched = true
    }

    /** The wearer wants this dose drawn from no vial. */
    fun chooseNoLot() {
        clearLot()
        lotTouched = true
    }

    /**
     * The core's answer for the dose on the form. With one usable vial and nothing picked, that vial is picked and named.
     * A vial the wearer picked stays.
     */
    fun applyUsableLots(answer: com.noop.core.CoreBiohack.UsableLotsResponse?) {
        usableLots = answer?.usableLots
        if (lotTouched) return
        val offer = answer?.drawLot
        selectedLotId = offer?.lotId
        selectedLotPresetId = offer?.presetId
        selectedLotLabel = offer?.label
        selectedLotSource = offer?.let { "acceptedSuggestion" }
    }

    fun clearLot() {
        selectedLotId = null
        selectedLotPresetId = null
        selectedLotLabel = null
        selectedLotSource = null
    }

    fun siteDecisionWire(): com.noop.core.CoreBiohack.SiteDecisionWire =
        selectedSiteCode?.takeIf { it.isNotBlank() }?.let {
            com.noop.core.CoreBiohack.SiteDecisionWire.Confirmed(it, selectedSiteSource ?: "userPicked")
        } ?: com.noop.core.CoreBiohack.SiteDecisionWire.NotRecorded

    fun lotDecisionWire(): com.noop.core.CoreBiohack.LotDecisionWire =
        selectedLotId?.takeIf { it.isNotBlank() }?.let {
            com.noop.core.CoreBiohack.LotDecisionWire.Confirmed(it, selectedLotPresetId, selectedLotSource ?: "userPicked")
        } ?: com.noop.core.CoreBiohack.LotDecisionWire.NotRecorded

    fun applyCompoundSelection(spec: PkCompoundSpec, memoryMap: Map<String, PkLastDoseMemory>) {
        slot = null
        val mem = PkLastDoseMemoryResolver.resolveDefaultForSpec(spec, memoryMap)
        // Lots already read for this compound still stand; another compound's do not.
        if (!spec.id.equals(selectedSpec.id, ignoreCase = true)) activeBenchLots = emptyList()
        journalName = null
        selectedAlias = null
        selectedSpec = spec
        amountText = mem.quantity.amount.takeIf { it > 0.0 }?.let(::exactAmountText).orEmpty()
        unit = mem.quantity.unit
        route = mem.route
        formulation = mem.formulation
        fedState = mem.fedState
        doseUnknown = false
        statusNotice = null
        clearSite()
        resetLot()
        pickedPresetId = null
        compoundChosen = true
        memorySeeded = true
    }

    /** Back to no compound, so what was just staged is not also waiting on the form. */
    fun clearCompound() {
        slot = null
        journalName = null
        selectedAlias = null
        amountText = ""
        doseUnknown = false
        noteText = ""
        overrideHalfLifeText = ""
        statusNotice = null
        clearSite()
        resetLot()
        pickedPresetId = null
        activeBenchLots = emptyList()
        compoundChosen = false
        immediateOccurrenceId = "dose_${UUID.randomUUID()}"
    }

    private fun resetLot() {
        clearLot()
        lotTouched = false
        usableLots = null
    }

    /**
     * Changes the route. A route that is not an injection has no site and no vial, so both go, from an edited dose too: the core
     * refuses a dose that keeps them. "No vial" stays the wearer's choice.
     */
    fun selectRoute(next: Route) {
        if (next == route) return
        route = next
        if (!next.takesSite) {
            clearSite()
            if (selectedLotId != null) resetLot()
        }
        usableLots = null
    }

    /**
     * Puts a saved preset's or stack item's amount on the form. Refused, with nothing changed, when its unit does not
     * measure this compound: 2000 IU of vitamin D3 must never become 2000 mg.
     */
    fun applyPresetDose(
        spec: PkCompoundSpec, quantity: DoseQuantity, memoryMap: Map<String, PkLastDoseMemory>, presetId: String? = null,
    ): Boolean {
        if (quantity.family != spec.unitFamily) return false
        if (!compoundChosen || !spec.id.equals(selectedSpec.id, ignoreCase = true)) applyCompoundSelection(spec, memoryMap)
        amountText = exactAmountText(quantity.amount)
        unit = quantity.unit
        doseUnknown = false
        pickedPresetId = presetId
        return true
    }

    /** The form's unit does not measure its compound, so it takes [own]. The amount was typed in the other unit, so it goes. */
    fun replaceUnit(own: DoseUnit) {
        unit = own
        amountText = ""
    }

    /** One stack item on the form, at its own amount and in the compound's own kind of unit. Blank when it was saved with none. */
    fun applyStackItem(item: StackCompound, spec: PkCompoundSpec, memoryMap: Map<String, PkLastDoseMemory>) {
        applyCompoundSelection(spec, memoryMap)
        val saved = PkStackBundleResolver.resolveStackQuantity(item, spec)
        if (saved == null) amountText = "" else applyPresetDose(spec, saved, memoryMap)
    }

    companion object {
        fun encodeState(controller: DoseLoggerController): String = JSONObject().apply {
            put("mode", controller.mode.name)
            put("immediateOccurrenceId", controller.immediateOccurrenceId)
            controller.slot?.let { put("slot", it.toJson()) }
            put("supplyTab", controller.supplyTab.name)
            put("specJson", BiohackJsonCodec.encodeCustomCompound(controller.selectedSpec))
            put("searchQuery", controller.searchQuery)
            controller.journalName?.let { put("journalName", it) }
            controller.selectedAlias?.let { put("selectedAlias", it) }
            put("amountText", controller.amountText)
            put("unit", controller.unit.name)
            put("route", controller.route.name)
            put("formulation", controller.formulation.name)
            put("fedState", controller.fedState.name)
            put("doseUnknown", controller.doseUnknown)
            put("noteText", controller.noteText)
            put("overrideHalfLifeText", controller.overrideHalfLifeText)
            put("takenAtSec", controller.takenAtEpochSec)
            put("optionsExpanded", controller.optionsExpanded)
            put("inlineVialExpanded", controller.inlineVialExpanded)
            put("inlineVialMgText", controller.inlineVialMgText)
            put("inlineDiluentMlText", controller.inlineDiluentMlText)
            put("uncheckedKeys", JSONArray(controller.uncheckedStackItemKeys.sorted()))
            put("saveStackExpanded", controller.saveStackExpanded)
            put("saveStackName", controller.saveStackName)
            controller.inspectedDoseKey?.let { put("inspectedDoseKey", it) }
            controller.selectedSiteCode?.let { put("selectedSiteCode", it) }
            controller.selectedSiteSource?.let { put("selectedSiteSource", it) }
            controller.selectedLotId?.let { put("selectedLotId", it) }
            put("lotTouched", controller.lotTouched)
            controller.selectedLotPresetId?.let { put("selectedLotPresetId", it) }
            controller.pickedPresetId?.let { put("pickedPresetId", it) }
            controller.selectedLotLabel?.let { put("selectedLotLabel", it) }
            controller.selectedLotSource?.let { put("selectedLotSource", it) }
            put("discardConfirmOpen", controller.discardConfirmOpen)
            put("memorySeeded", controller.memorySeeded)
            put("compoundChosen", controller.compoundChosen)
        }.toString()

        fun decodeState(raw: String, fallbackSpec: PkCompoundSpec, fallbackEpochSec: Long): DoseLoggerController {
            val o = try {
                JSONObject(raw)
            } catch (_: Throwable) {
                return DoseLoggerController(
                    GooseDoseLoggerMode.STACK_AND_CABINET, PkReconstitutionSheetTab.VIAL_U100, fallbackSpec,
                    "", fallbackSpec.defaultDose.unit,
                    fallbackSpec.defaultRoute, fallbackSpec.defaultFormulation, FedState.AUTO, false, "", "", fallbackEpochSec, false,
                    initialCompoundChosen = false,
                )
            }
            val spec = try { BiohackJsonCodec.decodeCustomCompound(o.optString("specJson", "")) } catch (_: Throwable) { fallbackSpec }
            val mode = GooseDoseLoggerMode.entries.firstOrNull { it.name == o.optString("mode") } ?: GooseDoseLoggerMode.STACK_AND_CABINET
            val supplyTab = PkReconstitutionSheetTab.entries.firstOrNull { it.name == o.optString("supplyTab") } ?: PkReconstitutionSheetTab.VIAL_U100
            // The unit the amount was typed in, whatever the compound's own is: a draw in mL stays in mL.
            val unit = DoseUnit.entries.firstOrNull { it.name == o.optString("unit") } ?: spec.defaultDose.unit
            val uncheckedArr = o.optJSONArray("uncheckedKeys")
            val unchecked = buildSet {
                if (uncheckedArr != null) for (i in 0 until uncheckedArr.length()) uncheckedArr.optString(i, "").takeIf { it.isNotEmpty() }?.let(::add)
            }
            return DoseLoggerController(
                initialMode = mode,
                initialSupplyTab = supplyTab,
                initialSpec = spec,
                initialAmountText = o.optString("amountText", ""),
                initialUnit = unit,
                initialRoute = Route.entries.firstOrNull { it.name == o.optString("route") } ?: spec.defaultRoute,
                initialFormulation = Formulation.entries.firstOrNull { it.name == o.optString("formulation") } ?: spec.defaultFormulation,
                initialFedState = FedState.entries.firstOrNull { it.name == o.optString("fedState") } ?: FedState.AUTO,
                initialDoseUnknown = o.optBoolean("doseUnknown", false),
                initialNoteText = o.optString("noteText", ""),
                initialOverrideText = o.optString("overrideHalfLifeText", ""),
                initialEpochSec = o.optLong("takenAtSec", fallbackEpochSec),
                initialOptionsExpanded = o.optBoolean("optionsExpanded", false),
                initialMemorySeeded = o.optBoolean("memorySeeded", false),
                initialCompoundChosen = o.optBoolean("compoundChosen", false),
            ).also { c ->
                c.searchQuery = o.optString("searchQuery", "")
                c.journalName = o.optString("journalName").ifEmpty { null }
                c.selectedAlias = o.optString("selectedAlias").ifEmpty { null }
                c.immediateOccurrenceId = o.optString("immediateOccurrenceId", c.immediateOccurrenceId)
                c.slot = o.optJSONObject("slot")?.let {
                    CoreBiohack.DoseSlotRefWire(it.getString("scheduleId"), it.getString("slotKey"),
                        it.getString("programId"), it.getInt("scheduleStepIndex"))
                }
                c.inlineVialExpanded = o.optBoolean("inlineVialExpanded", false)
                c.inlineVialMgText = o.optString("inlineVialMgText", "")
                c.inlineDiluentMlText = o.optString("inlineDiluentMlText", "")
                c.uncheckedStackItemKeys = unchecked
                c.saveStackExpanded = o.optBoolean("saveStackExpanded", false)
                c.saveStackName = o.optString("saveStackName", "")
                c.inspectedDoseKey = o.optString("inspectedDoseKey", "").ifEmpty { null }
                c.selectedSiteCode = o.optString("selectedSiteCode", "").ifEmpty { null }
                c.selectedSiteSource = o.optString("selectedSiteSource", "").ifEmpty { null }
                c.selectedLotId = o.optString("selectedLotId", "").ifEmpty { null }
                c.lotTouched = o.optBoolean("lotTouched", c.selectedLotId != null)
                c.selectedLotPresetId = o.optString("selectedLotPresetId", "").ifEmpty { null }
                c.pickedPresetId = o.optString("pickedPresetId", "").ifEmpty { null }
                c.selectedLotLabel = o.optString("selectedLotLabel", "").ifEmpty { null }
                c.selectedLotSource = o.optString("selectedLotSource", "").ifEmpty { null }
                c.discardConfirmOpen = o.optBoolean("discardConfirmOpen", false)
            }
        }

        fun saver(fallbackSpec: PkCompoundSpec, fallbackEpochSec: Long): Saver<DoseLoggerController, String> =
            Saver(save = { encodeState(it) }, restore = { raw -> decodeState(raw, fallbackSpec, fallbackEpochSec) })
    }
}

internal suspend fun resolveDoseLoggerSnapshot(
    controller: DoseLoggerController,
    dayKey: String,
    coreRevision: Long,
    revision: Int,
    load: suspend () -> DoseLoggerLoadedSnapshot?,
): DoseLoggerLoadedSnapshot? {
    if (controller.loadedDayKey == dayKey && controller.loadedCoreRevision == coreRevision &&
        controller.loadedRevision == revision && controller.loaded.initialized
    ) return controller.loaded
    val snap = load() ?: return null
    controller.loadedDayKey = dayKey
    controller.loadedCoreRevision = coreRevision
    controller.loadedRevision = revision
    return snap
}
