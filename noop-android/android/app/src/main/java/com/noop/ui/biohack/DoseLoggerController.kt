package com.noop.ui.biohack

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import com.noop.biohack.AndroidPkTelemetrySource
import com.noop.biohack.BiohackJsonCodec
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkCatalogRegistry
import com.noop.biohack.PkCompoundOverride
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.PkPreset
import com.noop.biohack.StackCompound
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkBodyContext
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkPresetMode
import com.noop.biohack.pk.PkReconstitutionMath
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.UnitFamily
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.core.runCatchingCancellable
import com.noop.prefs.ProfileStore
import com.noop.ui.today.PkLastDoseMemory
import com.noop.ui.today.PkLastDoseMemoryResolver
import com.noop.ui.today.captureWindowSec
import com.noop.ui.today.formatCompactDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal fun resolvePresetDoseQuantity(preset: PkPreset): DoseQuantity =
    when (preset.mode) {
        PkPresetMode.VIAL_RECONSTITUTION -> DoseQuantity(preset.defaultCountOrDose, DoseUnit.MG)
        PkPresetMode.CAPSULE_TABLET,
        PkPresetMode.CLICK_PEN,
        -> {
            val strength = preset.unitStrengthMg
            val conv = if (strength != null) {
                PkReconstitutionMath.computeUnitPresetTotalOrNull(strength, preset.defaultCountOrDose)
            } else null
            if (conv != null && preset.unit.family == UnitFamily.MASS) {
                conv.toCanonicalQuantity(preset.unit)
            } else {
                DoseQuantity(preset.defaultCountOrDose, preset.unit)
            }
        }
    }

enum class GooseIntakeCaptureTab(val label: String) {
    FOOD_AND_DRINK("Food & drink"),
    DOSE_AND_STACK("Dose & stack"),
}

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

object IntakeCaptureDensityContract {
    const val MAX_DEFAULT_OPEN_CONTROLS: Int = 12
    const val HEADER_SEGMENT_CONTROLS: Int = 2
    const val HEADER_TIME_PILL_CONTROLS: Int = 1
    const val SEARCH_INPUT_CONTROLS: Int = 1
    const val MAX_DEFAULT_DUE_SCHEDULES: Int = 2
    const val MAX_DEFAULT_CABINET_ITEMS: Int = 6
    const val MAX_DEFAULT_FOOD_RECENTS: Int = 5
}

data class IntakeDefaultControlBudget(
    val tab: GooseIntakeCaptureTab,
    val headerControls: Int,
    val searchControls: Int,
    val secondaryActionControls: Int,
    val dueScheduleControls: Int,
    val primaryOptionControls: Int,
) {
    val totalVisibleControls: Int
        get() = headerControls + searchControls + secondaryActionControls + dueScheduleControls + primaryOptionControls
}

internal fun computeDefaultControlBudget(
    tab: GooseIntakeCaptureTab,
    dueScheduleCount: Int,
    cabinetItemCount: Int,
    foodRecentCount: Int,
    hasAsUsualHabit: Boolean,
    hasAnalyticsLink: Boolean,
): IntakeDefaultControlBudget {
    val header = IntakeCaptureDensityContract.HEADER_SEGMENT_CONTROLS + IntakeCaptureDensityContract.HEADER_TIME_PILL_CONTROLS
    val search = IntakeCaptureDensityContract.SEARCH_INPUT_CONTROLS
    return when (tab) {
        GooseIntakeCaptureTab.DOSE_AND_STACK -> {
            val secondary = if (hasAnalyticsLink) 1 else 0
            val due = dueScheduleCount.coerceIn(0, IntakeCaptureDensityContract.MAX_DEFAULT_DUE_SCHEDULES)
            val remaining = (IntakeCaptureDensityContract.MAX_DEFAULT_OPEN_CONTROLS - header - search - secondary - due)
                .coerceIn(0, IntakeCaptureDensityContract.MAX_DEFAULT_CABINET_ITEMS)
            IntakeDefaultControlBudget(tab, header, search, secondary, due, cabinetItemCount.coerceIn(0, remaining))
        }
        GooseIntakeCaptureTab.FOOD_AND_DRINK -> {
            val secondary = 1 + (if (hasAsUsualHabit) 1 else 0) + (if (hasAnalyticsLink) 1 else 0)
            val remaining = (IntakeCaptureDensityContract.MAX_DEFAULT_OPEN_CONTROLS - header - search - secondary)
                .coerceIn(0, IntakeCaptureDensityContract.MAX_DEFAULT_FOOD_RECENTS)
            IntakeDefaultControlBudget(tab, header, search, secondary, 0, foodRecentCount.coerceIn(0, remaining))
        }
    }
}

internal data class IntakeCabinetDoseOption(
    val key: String,
    val label: String,
    val subtitle: String,
    val spec: PkCompoundSpec,
    val stagedDose: StagedIntakeItem.Dose,
)

private val STARTER_CABINET_PRESET_IDS: List<String> = listOf(
    "preset_espresso", "preset_matcha", "preset_l_theanine",
    "preset_mg_glycinate", "preset_creatine", "preset_electrolytes",
)

internal fun buildMyCabinetDoseOptions(
    allCompounds: List<PkCompoundSpec>,
    savedPresets: List<PkPreset>,
    recentCompoundIds: Set<String>,
    inventoryByCompoundId: Map<String, PkInventoryItem>,
    maxItems: Int = IntakeCaptureDensityContract.MAX_DEFAULT_CABINET_ITEMS,
    lastDoseMemory: Map<String, PkLastDoseMemory> = emptyMap(),
): List<IntakeCabinetDoseOption> {
    if (maxItems <= 0) return emptyList()
    val byId = allCompounds.associateBy { it.id.lowercase(Locale.US) }
    val out = LinkedHashMap<String, IntakeCabinetDoseOption>()

    for (preset in savedPresets) {
        if (out.size >= maxItems) break
        val spec = byId[preset.compoundId.lowercase(Locale.US)] ?: continue
        val qty = resolvePresetDoseQuantity(preset)
        val key = "dose:preset:${preset.id}"
        out[key] = IntakeCabinetDoseOption(
            key = key,
            label = preset.label,
            subtitle = "${formatPkChipLabel(spec)} · ${qty.formatCompact()}",
            spec = spec,
            stagedDose = StagedIntakeItem.Dose(
                key = key, compoundSpec = spec, label = formatPkChipLabel(spec),
                quantity = qty, note = preset.label, isInjectableOrVial = isInjectableOrVialCompound(spec, savedPresets),
            ),
        )
    }

    val personalIds = (recentCompoundIds + inventoryByCompoundId.keys).map { it.lowercase(Locale.US) }.distinct()
    for (cid in personalIds) {
        if (out.size >= maxItems) break
        val spec = byId[cid] ?: continue
        if (out.values.any { it.spec.id.equals(spec.id, ignoreCase = true) }) continue
        val key = "dose:cabinet:${spec.id}"
        val mem = lastDoseMemory[cid]
        val qty = mem?.quantity ?: spec.defaultDose
        val route = mem?.route ?: spec.defaultRoute
        val form = mem?.formulation ?: spec.defaultFormulation
        val fed = mem?.fedState ?: FedState.AUTO
        val inv = inventoryByCompoundId[cid]
        val subtitle = when {
            inv != null -> "${qty.formatCompact()} · ${formatCompactDecimal(inv.remainingAmount, 1)} ${inv.unitLabel} left"
            mem != null -> "${qty.formatCompact()} · ${route.label}"
            else -> qty.formatCompact()
        }
        out[key] = IntakeCabinetDoseOption(
            key = key, label = formatPkChipLabel(spec), subtitle = subtitle, spec = spec,
            stagedDose = StagedIntakeItem.Dose(
                key = key, compoundSpec = spec, label = formatPkChipLabel(spec),
                quantity = qty, route = route, formulation = form, fedState = fed,
                isInjectableOrVial = isInjectableOrVialCompound(spec, savedPresets),
            ),
        )
    }

    if (out.isEmpty()) {
        for (pid in STARTER_CABINET_PRESET_IDS) {
            if (out.size >= maxItems) break
            val preset = PK_QUICK_PRESETS.firstOrNull { it.id == pid } ?: continue
            val spec = byId[preset.compoundId.lowercase(Locale.US)] ?: continue
            val key = "dose:${preset.id}"
            out[key] = IntakeCabinetDoseOption(
                key = key, label = preset.label, subtitle = preset.subtitle, spec = spec,
                stagedDose = StagedIntakeItem.Dose(
                    key = key, compoundSpec = spec, label = preset.label, quantity = preset.quantity,
                    route = preset.route, formulation = preset.formulation,
                    isInjectableOrVial = isInjectableOrVialCompound(spec, savedPresets),
                ),
            )
        }
    }
    return out.values.toList()
}

internal fun buildMyCabinetDoseOptionsWithMemory(
    allCompounds: List<PkCompoundSpec>,
    savedPresets: List<PkPreset>,
    recentCompoundIds: Set<String>,
    inventoryByCompoundId: Map<String, PkInventoryItem>,
    lastDoseMemory: Map<String, PkLastDoseMemory>,
    maxItems: Int = 6,
): List<IntakeCabinetDoseOption> = buildMyCabinetDoseOptions(
    allCompounds, savedPresets, recentCompoundIds, inventoryByCompoundId, maxItems, lastDoseMemory,
)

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
) {
    var immediateOccurrenceId = "dose_${UUID.randomUUID()}"
    var mode by mutableStateOf(initialMode)
    var supplyTab by mutableStateOf(initialSupplyTab)
    var selectedSpec by mutableStateOf(initialSpec)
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
    var loadedDayKey: String? = null
    var loadedCoreRevision: Long = -1L
    var loadedRevision: Int = -1

    fun applyCompoundSelection(spec: PkCompoundSpec, memoryMap: Map<String, PkLastDoseMemory>) {
        val mem = PkLastDoseMemoryResolver.resolveDefaultForSpec(spec, memoryMap)
        journalName = null
        selectedAlias = null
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
            put("immediateOccurrenceId", controller.immediateOccurrenceId)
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
            put("discardConfirmOpen", controller.discardConfirmOpen)
            put("memorySeeded", controller.memorySeeded)
        }.toString()

        fun decodeState(raw: String, fallbackSpec: PkCompoundSpec, fallbackEpochSec: Long): DoseLoggerController {
            val o = try {
                JSONObject(raw)
            } catch (_: Throwable) {
                return DoseLoggerController(
                    GooseDoseLoggerMode.STACK_AND_CABINET, PkReconstitutionSheetTab.VIAL_U100, fallbackSpec,
                    formatCompactDecimal(fallbackSpec.defaultDose.amount, 2), fallbackSpec.defaultDose.unit,
                    fallbackSpec.defaultRoute, fallbackSpec.defaultFormulation, FedState.AUTO, false, "", "", fallbackEpochSec, false,
                )
            }
            val spec = try { BiohackJsonCodec.decodeCustomCompound(o.optString("specJson", "")) } catch (_: Throwable) { fallbackSpec }
            val mode = GooseDoseLoggerMode.entries.firstOrNull { it.name == o.optString("mode") } ?: GooseDoseLoggerMode.STACK_AND_CABINET
            val supplyTab = PkReconstitutionSheetTab.entries.firstOrNull { it.name == o.optString("supplyTab") } ?: PkReconstitutionSheetTab.VIAL_U100
            val unit = DoseUnit.entries.firstOrNull { it.name == o.optString("unit") }?.takeIf { it.family == spec.unitFamily } ?: spec.defaultDose.unit
            val uncheckedArr = o.optJSONArray("uncheckedKeys")
            val unchecked = buildSet {
                if (uncheckedArr != null) for (i in 0 until uncheckedArr.length()) uncheckedArr.optString(i, "").takeIf { it.isNotEmpty() }?.let(::add)
            }
            return DoseLoggerController(
                initialMode = mode,
                initialSupplyTab = supplyTab,
                initialSpec = spec,
                initialAmountText = o.optString("amountText", formatCompactDecimal(spec.defaultDose.amount, 2)),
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
            ).also { c ->
                c.searchQuery = o.optString("searchQuery", "")
                c.journalName = o.optString("journalName").ifEmpty { null }
                c.selectedAlias = o.optString("selectedAlias").ifEmpty { null }
                c.immediateOccurrenceId = o.optString("immediateOccurrenceId", c.immediateOccurrenceId)
                c.inlineVialExpanded = o.optBoolean("inlineVialExpanded", false)
                c.inlineVialMgText = o.optString("inlineVialMgText", "")
                c.inlineDiluentMlText = o.optString("inlineDiluentMlText", "")
                c.uncheckedStackItemKeys = unchecked
                c.saveStackExpanded = o.optBoolean("saveStackExpanded", false)
                c.saveStackName = o.optString("saveStackName", "")
                c.inspectedDoseKey = o.optString("inspectedDoseKey", "").ifEmpty { null }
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
    load: suspend () -> DoseLoggerLoadedSnapshot,
): DoseLoggerLoadedSnapshot {
    if (controller.loadedDayKey == dayKey && controller.loadedCoreRevision == coreRevision &&
        controller.loadedRevision == revision && controller.loaded.initialized
    ) return controller.loaded
    val snap = load()
    controller.loadedDayKey = dayKey
    controller.loadedCoreRevision = coreRevision
    controller.loadedRevision = revision
    return snap
}

internal fun loadDoseLoggerSnapshotOffMain(
    context: Context,
    selectedDate: LocalDate,
    dayKey: String,
    zone: ZoneId,
): DoseLoggerLoadedSnapshot {
    runCatchingCancellable { CoreRead.open(context) }
    val bioStore = BiohackStoreProvider.get(context)
    BiohackStoreProvider.ensureDefaultStack(bioStore)
    val allCompounds = (PkCatalogRegistry.loadAll(context) + bioStore.listCustomCompounds()).distinctBy { it.id.lowercase(Locale.US) }
    val dayWindow = captureWindowSec(selectedDate, zone)
    val todayDoses = bioStore.dosesForWindow(dayWindow.first, dayWindow.last)
    val recent60 = bioStore.recentDoses(60)
    val nowSec = Instant.now().epochSecond
    val lookbackDoses = bioStore.dosesForWindow(nowSec - 45L * 86_400L, nowSec + 86_400L)
    val due = bioStore.activeSchedules().mapNotNull { sched ->
        val spec = allCompounds.firstOrNull { it.id.equals(sched.compoundId, true) }
        resolveNextScheduledDose(sched, spec?.name ?: sched.compoundId, lookbackDoses, nowSec)
    }.filter { it.isDue }
    val profile = runCatchingCancellable { ProfileStore.from(context) }.getOrNull()
    val mealEpochs = runCatchingCancellable { CoreFood.day(dayKey)?.meals?.map { it.start } }.getOrNull().orEmpty()
    val metabolic = bioStore.metabolicLog(dayKey)
    val measuredOnset = runCatchingCancellable { AndroidPkTelemetrySource(context).readNocturnalSleepAndHr(selectedDate, zone)?.sleepStartEpochSec }.getOrNull()
    val bedtime = metabolic?.bedtimeEpochSec ?: selectedDate.atTime(23, 0).atZone(zone).toEpochSecond()

    return DoseLoggerLoadedSnapshot(
        initialized = true,
        allCompounds = allCompounds,
        stackItems = bioStore.listStack(),
        savedPresets = bioStore.listPresets(),
        inventoryByCompoundId = bioStore.listInventory().associateBy { it.compoundId.lowercase(Locale.US) },
        overrides = bioStore.listCompoundOverrides().associateBy { it.compoundId.lowercase(Locale.US) },
        dueSchedules = due,
        todayDoses = todayDoses,
        recentCompoundIds = recent60.map { it.compoundId.lowercase(Locale.US) }.toSet(),
        lastDoseMemory = PkLastDoseMemoryResolver.resolveMap(recent60, allCompounds),
        plannedBedtimeEpochSec = bedtime,
        bodyContext = PkBodyContext(weightKg = profile?.weightKg ?: 75.0, sex = profile?.sex ?: "male"),
        mealEpochsSec = mealEpochs,
        lookbackDoses = lookbackDoses,
        measuredOnsetEpochSec = measuredOnset,
        lastMealEpochSec = metabolic?.lastMealEpochSec?.takeIf { it > 0L },
    )
}
