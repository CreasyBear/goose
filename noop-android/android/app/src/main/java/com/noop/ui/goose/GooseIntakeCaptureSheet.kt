package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.BiohackJsonCodec
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.PkCatalogRegistry
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.PkPreset
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkReconstitutionMath
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.UnitFamily
import com.noop.core.CoreFood
import com.noop.core.CoreReaderState
import com.noop.core.DayKey
import com.noop.core.runCatchingCancellable
import com.noop.food.FoodDataPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/**
 * Top-level segmented capture tabs inside [GooseIntakeCaptureSheet].
 */
enum class GooseIntakeCaptureTab(val label: String) {
    FOOD_AND_DRINK("FOOD & DRINK"),
    DOSE_AND_STACK("DOSE & STACK"),
}

/**
 * Calm default density contract constants (`INV-INT-08`).
 * Initial capture open budgets at most [MAX_DEFAULT_OPEN_CONTROLS] (`12`) top-level summary controls.
 */
object IntakeCaptureDensityContract {
    const val MAX_DEFAULT_OPEN_CONTROLS: Int = 12
    const val HEADER_SEGMENT_CONTROLS: Int = 2
    const val HEADER_TIME_PILL_CONTROLS: Int = 1
    const val SEARCH_INPUT_CONTROLS: Int = 1
    const val MAX_DEFAULT_DUE_SCHEDULES: Int = 2
    const val MAX_DEFAULT_CABINET_ITEMS: Int = 6
    const val MAX_DEFAULT_FOOD_RECENTS: Int = 5
    const val USDA_FOOD_CATALOG_LABEL_COUNT: String = "11,842"
}

/**
 * Pure summary of default interactive controls budgeted on initial open (`INV-INT-08`).
 */
data class IntakeDefaultControlBudget(
    val tab: GooseIntakeCaptureTab,
    val headerControls: Int,
    val searchControls: Int,
    val secondaryActionControls: Int,
    val dueScheduleControls: Int,
    val primaryOptionControls: Int,
) {
    val totalVisibleControls: Int
        get() = headerControls + searchControls + secondaryActionControls +
            dueScheduleControls + primaryOptionControls
}

internal fun computeDefaultControlBudget(
    tab: GooseIntakeCaptureTab,
    dueScheduleCount: Int,
    cabinetItemCount: Int,
    foodRecentCount: Int,
    hasAsUsualHabit: Boolean,
    hasAnalyticsLink: Boolean,
): IntakeDefaultControlBudget {
    val header = IntakeCaptureDensityContract.HEADER_SEGMENT_CONTROLS +
        IntakeCaptureDensityContract.HEADER_TIME_PILL_CONTROLS
    val search = IntakeCaptureDensityContract.SEARCH_INPUT_CONTROLS
    return when (tab) {
        GooseIntakeCaptureTab.DOSE_AND_STACK -> {
            val secondary = if (hasAnalyticsLink) 1 else 0
            val due = dueScheduleCount.coerceIn(0, IntakeCaptureDensityContract.MAX_DEFAULT_DUE_SCHEDULES)
            val remainingForCabinet = (IntakeCaptureDensityContract.MAX_DEFAULT_OPEN_CONTROLS - header - search - secondary - due)
                .coerceAtLeast(0)
                .coerceAtMost(IntakeCaptureDensityContract.MAX_DEFAULT_CABINET_ITEMS)
            val cabinet = cabinetItemCount.coerceIn(0, remainingForCabinet)
            IntakeDefaultControlBudget(
                tab = tab,
                headerControls = header,
                searchControls = search,
                secondaryActionControls = secondary,
                dueScheduleControls = due,
                primaryOptionControls = cabinet,
            )
        }
        GooseIntakeCaptureTab.FOOD_AND_DRINK -> {
            val secondary = 1 + (if (hasAsUsualHabit) 1 else 0) + (if (hasAnalyticsLink) 1 else 0)
            val remainingForRecents = (IntakeCaptureDensityContract.MAX_DEFAULT_OPEN_CONTROLS - header - search - secondary)
                .coerceAtLeast(0)
                .coerceAtMost(IntakeCaptureDensityContract.MAX_DEFAULT_FOOD_RECENTS)
            val recents = foodRecentCount.coerceIn(0, remainingForRecents)
            IntakeDefaultControlBudget(
                tab = tab,
                headerControls = header,
                searchControls = search,
                secondaryActionControls = secondary,
                dueScheduleControls = 0,
                primaryOptionControls = recents,
            )
        }
    }
}

/**
 * Single cabinet shelf candidate presented in `My Cabinet` on the `DOSE & STACK` tab.
 */
internal data class IntakeCabinetDoseOption(
    val key: String,
    val label: String,
    val subtitle: String,
    val spec: PkCompoundSpec,
    val stagedDose: StagedIntakeItem.Dose,
)

private val STARTER_CABINET_PRESET_IDS: List<String> = listOf(
    "preset_espresso",
    "preset_matcha",
    "preset_l_theanine",
    "preset_mg_glycinate",
    "preset_creatine",
    "preset_electrolytes",
)

/**
 * Builds the calm personal `My Cabinet` shelf (`INV-INT-07`, `INV-INT-08`).
 * Prioritizes wearer's saved presets, recently logged compounds (preserving last-dose memory when
 * provided), and tracked inventory; falls back to a 6-item starter shelf when empty.
 */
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

    // 1. Saved user presets first (vial/capsule/pen)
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
                key = key,
                compoundSpec = spec,
                label = formatPkChipLabel(spec),
                quantity = qty,
                note = preset.label,
                isInjectableOrVial = isInjectableOrVialCompound(spec, savedPresets),
            ),
        )
    }

    // 2. Recently logged compounds + tracked inventory compounds (using remembered dose/unit/route)
    val personalIds = (recentCompoundIds + inventoryByCompoundId.keys)
        .map { it.lowercase(Locale.US) }
        .distinct()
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
            key = key,
            label = formatPkChipLabel(spec),
            subtitle = subtitle,
            spec = spec,
            stagedDose = StagedIntakeItem.Dose(
                key = key,
                compoundSpec = spec,
                label = formatPkChipLabel(spec),
                quantity = qty,
                route = route,
                formulation = form,
                fedState = fed,
                isInjectableOrVial = isInjectableOrVialCompound(spec, savedPresets),
            ),
        )
    }

    // 3. Calm 6-item starter shelf when personal cabinet is empty
    if (out.isEmpty()) {
        val starterPresets = STARTER_CABINET_PRESET_IDS.mapNotNull { pid ->
            PK_QUICK_PRESETS.firstOrNull { it.id == pid }
        }
        for (preset in starterPresets) {
            if (out.size >= maxItems) break
            val spec = byId[preset.compoundId.lowercase(Locale.US)] ?: continue
            val key = "dose:${preset.id}"
            out[key] = IntakeCabinetDoseOption(
                key = key,
                label = preset.label,
                subtitle = preset.subtitle,
                spec = spec,
                stagedDose = StagedIntakeItem.Dose(
                    key = key,
                    compoundSpec = spec,
                    label = preset.label,
                    quantity = preset.quantity,
                    route = preset.route,
                    formulation = preset.formulation,
                    isInjectableOrVial = isInjectableOrVialCompound(spec, savedPresets),
                ),
            )
        }
    }
    return out.values.toList()
}

/**
 * Pure-JVM `Saver` preserving cross-domain [IntakeStagingState] (`StagedIntakeItem.Food` and
 * `StagedIntakeItem.Dose`, `takenAtEpochSec`, and `mealSlot`) across `MainActivity` orientation
 * changes and process recreation (`P0-4`).
 */
internal object IntakeStagingPersistence {

    val Saver: Saver<IntakeStagingState, String> = Saver(
        save = { encode(it) },
        restore = { decode(it) },
    )

    fun encode(state: IntakeStagingState): String {
        val (items, epochSec, mealSlot) = when (state) {
            is IntakeStagingState.Staging -> Triple(state.items, state.takenAtEpochSec, state.mealSlot)
            is IntakeStagingState.Committing -> Triple(state.items, state.takenAtEpochSec, state.mealSlot)
            else -> return ""
        }
        if (items.isEmpty()) return ""
        val arr = JSONArray()
        for (item in items) {
            when (item) {
                is StagedIntakeItem.Food -> {
                    val obj = JSONObject().apply {
                        put("kind", "food")
                        put("key", item.key)
                        put("label", item.label)
                        put("grams", item.grams)
                        item.portionLabel?.let { put("portionLabel", it) }
                        put("origin", item.origin)
                        item.quickKcal?.let { put("quickKcal", it) }
                        item.quickProteinG?.let { put("quickProteinG", it) }
                        item.quickCarbsG?.let { put("quickCarbsG", it) }
                        item.quickFatG?.let { put("quickFatG", it) }
                        put("count", item.count)
                        item.item?.let { foodItem ->
                            put("foodItem", encodeCoreFoodItem(foodItem))
                        }
                    }
                    arr.put(obj)
                }
                is StagedIntakeItem.Dose -> {
                    val obj = JSONObject().apply {
                        put("kind", "dose")
                        put("key", item.key)
                        put("label", item.label)
                        put("specJson", BiohackJsonCodec.encodeCustomCompound(item.compoundSpec))
                        put("amount", item.quantity.amount)
                        put("unit", item.quantity.unit.name)
                        put("route", item.route.name)
                        put("formulation", item.formulation.name)
                        put("fedState", item.fedState.name)
                        put("doseUnknown", item.doseUnknown)
                        put("note", item.note)
                        item.overrideHalfLifeHours?.let { put("overrideHalfLifeHours", it) }
                        item.scheduleId?.let { put("scheduleId", it) }
                        item.scheduleSlotKey?.let { put("scheduleSlotKey", it) }
                        put("sourceKind", item.sourceKind.name)
                        put("isInjectableOrVial", item.isInjectableOrVial)
                        put("count", item.count)
                    }
                    arr.put(obj)
                }
            }
        }
        return JSONObject().apply {
            put("takenAtEpochSec", epochSec)
            mealSlot?.let { put("mealSlot", it) }
            put("items", arr)
        }.toString()
    }

    fun decode(raw: String): IntakeStagingState {
        if (raw.isBlank()) return IntakeStagingState.Empty
        return try {
            val root = JSONObject(raw)
            val epochSec = root.getLong("takenAtEpochSec")
            val mealSlot = root.optString("mealSlot", "").ifEmpty { null }
            val arr = root.optJSONArray("items") ?: return IntakeStagingState.Empty
            val items = ArrayList<StagedIntakeItem>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                when (obj.optString("kind")) {
                    "food" -> decodeFoodItem(obj)?.let(items::add)
                    "dose" -> decodeDoseItem(obj)?.let(items::add)
                }
            }
            if (items.isEmpty()) {
                IntakeStagingState.Empty
            } else {
                IntakeStagingState.Staging(
                    items = items,
                    takenAtEpochSec = epochSec,
                    mealSlot = mealSlot,
                )
            }
        } catch (_: Exception) {
            IntakeStagingState.Empty
        }
    }

    private fun encodeCoreFoodItem(item: CoreFood.Item): JSONObject = JSONObject().apply {
        put("rawJson", item.json.toString())
        put("id", item.id)
        put("source", item.source)
        put("name", item.name)
        item.brand?.let { put("brand", it) }
        item.servingG?.let { put("servingG", it) }
        item.servingLabel?.let { put("servingLabel", it) }
        put("per100g", JSONObject(item.per100g))
        item.barcode?.let { put("barcode", it) }
        item.estimatedFrom?.let { put("estimatedFrom", it) }
        put("estimatedCount", item.estimatedCount)
        item.nameEn?.let { put("nameEn", it) }
    }

    private fun decodeCoreFoodItem(obj: JSONObject): CoreFood.Item {
        val rawJson = try {
            JSONObject(obj.optString("rawJson", "{}"))
        } catch (_: Exception) {
            JSONObject()
        }
        val per100Obj = obj.optJSONObject("per100g")
        val per100Map = buildMap {
            if (per100Obj != null) {
                val keys = per100Obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = per100Obj.optDouble(k)
                    if (v.isFinite()) put(k, v)
                }
            }
        }
        return CoreFood.Item(
            json = rawJson,
            id = obj.optString("id", ""),
            source = obj.optString("source", "search"),
            name = obj.optString("name", ""),
            brand = obj.optString("brand", "").ifEmpty { null },
            servingG = if (obj.has("servingG")) obj.optDouble("servingG").takeIf { it.isFinite() } else null,
            servingLabel = obj.optString("servingLabel", "").ifEmpty { null },
            per100g = per100Map,
            barcode = obj.optString("barcode", "").ifEmpty { null },
            estimatedFrom = obj.optString("estimatedFrom", "").ifEmpty { null },
            estimatedCount = obj.optInt("estimatedCount", 0),
            nameEn = obj.optString("nameEn", "").ifEmpty { null },
        )
    }

    private fun decodeFoodItem(obj: JSONObject): StagedIntakeItem.Food? {
        val key = obj.optString("key", "").trim()
        if (key.isEmpty()) return null
        val foodObj = obj.optJSONObject("foodItem")
        return StagedIntakeItem.Food(
            key = key,
            label = obj.optString("label", key),
            item = foodObj?.let(::decodeCoreFoodItem),
            grams = obj.optDouble("grams", 100.0).takeIf { it.isFinite() && it > 0.0 } ?: 100.0,
            portionLabel = obj.optString("portionLabel", "").ifEmpty { null },
            origin = obj.optString("origin", "search"),
            quickKcal = if (obj.has("quickKcal")) obj.optDouble("quickKcal").takeIf { it.isFinite() } else null,
            quickProteinG = if (obj.has("quickProteinG")) obj.optDouble("quickProteinG").takeIf { it.isFinite() } else null,
            quickCarbsG = if (obj.has("quickCarbsG")) obj.optDouble("quickCarbsG").takeIf { it.isFinite() } else null,
            quickFatG = if (obj.has("quickFatG")) obj.optDouble("quickFatG").takeIf { it.isFinite() } else null,
            count = obj.optInt("count", 1).coerceAtLeast(1),
        )
    }

    private fun decodeDoseItem(obj: JSONObject): StagedIntakeItem.Dose? {
        val key = obj.optString("key", "").trim()
        if (key.isEmpty()) return null
        val spec = BiohackJsonCodec.decodeCustomCompound(obj.getString("specJson"))
        val unit = DoseUnit.entries.firstOrNull { it.name == obj.optString("unit") }
            ?.takeIf { it.family == spec.unitFamily }
            ?: spec.defaultDose.unit
        val amount = obj.optDouble("amount", spec.defaultDose.amount).takeIf { it.isFinite() && it >= 0.0 }
            ?: spec.defaultDose.amount
        val route = Route.entries.firstOrNull { it.name == obj.optString("route") } ?: spec.defaultRoute
        val formulation = Formulation.entries.firstOrNull { it.name == obj.optString("formulation") }
            ?: spec.defaultFormulation
        val fedState = FedState.entries.firstOrNull { it.name == obj.optString("fedState") } ?: FedState.AUTO
        val sourceKind = DoseSourceKind.entries.firstOrNull { it.name == obj.optString("sourceKind") }
            ?: DoseSourceKind.MANUAL
        return StagedIntakeItem.Dose(
            key = key,
            compoundSpec = spec,
            label = obj.optString("label", spec.name),
            quantity = DoseQuantity(amount, unit),
            route = route,
            formulation = formulation,
            fedState = fedState,
            doseUnknown = obj.optBoolean("doseUnknown", false),
            note = obj.optString("note", ""),
            overrideHalfLifeHours = if (obj.has("overrideHalfLifeHours")) {
                obj.optDouble("overrideHalfLifeHours").takeIf { it.isFinite() && it > 0.0 }
            } else {
                null
            },
            scheduleId = obj.optString("scheduleId", "").ifEmpty { null },
            scheduleSlotKey = obj.optString("scheduleSlotKey", "").ifEmpty { null },
            sourceKind = sourceKind,
            isInjectableOrVial = obj.optBoolean("isInjectableOrVial", isInjectableOrVialCompound(spec)),
            count = obj.optInt("count", 1).coerceAtLeast(1),
        )
    }
}

internal fun seedInitialCompoundOnce(
    alreadySeeded: Boolean,
    stagingState: IntakeStagingState,
    preSpec: PkCompoundSpec?,
    lastDoseMemory: Map<String, PkLastDoseMemory>,
    savedPresets: List<PkPreset>,
    takenAtEpochSec: Long,
): Pair<Boolean, IntakeStagingState> {
    if (alreadySeeded || preSpec == null || stagingState != IntakeStagingState.Empty) {
        return true to stagingState
    }
    val mem = PkLastDoseMemoryResolver.resolveDefaultForSpec(preSpec, lastDoseMemory)
    val nextState = IntakeStagingReducer.toggleStage(
        state = stagingState,
        item = StagedIntakeItem.Dose(
            key = "dose:initial:${preSpec.id}",
            compoundSpec = preSpec,
            label = formatPkChipLabel(preSpec),
            quantity = mem.quantity,
            route = mem.route,
            formulation = mem.formulation,
            fedState = mem.fedState,
            isInjectableOrVial = isInjectableOrVialCompound(preSpec, savedPresets),
        ),
        takenAtEpochSec = takenAtEpochSec,
    )
    return true to nextState
}

/**
 * Edge-to-edge full-screen unified capture dialog (`FOOD & DRINK` | `DOSE & STACK`) launched from
 * `+` Quick Log (`INV-INT-01..10`), replacing the cramped half-screen modal sheet:
 * - Hosts [GooseFoodLoggerScreen] (`FOOD & DRINK`) and [GooseDoseLoggerScreen] (`DOSE & STACK`)
 *   sharing a single cross-domain [IntakeStagingState] tray
 * - Preserves local wall-clock time on historical dates via [resolveDefaultCaptureEpochSec]
 *   (never clamping retro-logs to `23:59:59`)
 * - Shows [IntakeDiscardConfirmBanner] if closed while items are staged
 * - Commits atomically on `Dispatchers.IO` with eager `PkFoodSyncEngine.reconcileDay` + 5s `UNDO`.
 */
@Composable
fun GooseIntakeCaptureSheet(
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
    val defaultEpoch = remember(selectedDate, zone) {
        resolveDefaultCaptureEpochSec(selectedDate, Instant.now(), zone)
    }

    var activeTab by rememberSaveable(initialTab) { mutableStateOf(initialTab) }
    RegisterGooseLandscapeBlocker(
        if (activeTab == GooseIntakeCaptureTab.FOOD_AND_DRINK) {
            GooseLandscapeBlocker.FOOD_LOGGER
        } else {
            GooseLandscapeBlocker.DOSE_LOGGER
        },
    )
    var takenAtEpochSec by rememberSaveable(selectedDate, zone) { mutableLongStateOf(defaultEpoch) }
    var timeExpanded by rememberSaveable { mutableStateOf(false) }
    var stagingState by rememberSaveable(
        dayKey,
        stateSaver = IntakeStagingPersistence.Saver,
    ) { mutableStateOf<IntakeStagingState>(IntakeStagingState.Empty) }
    var inspectedDoseKey by rememberSaveable { mutableStateOf<String?>(null) }
    var discardConfirmOpen by rememberSaveable { mutableStateOf(false) }
    var pendingLeaveAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var openScannerNonce by rememberSaveable { mutableIntStateOf(0) }
    var statusError by remember { mutableStateOf<String?>(null) }
    var savedPresets by remember { mutableStateOf<List<PkPreset>>(emptyList()) }
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    var initialCompoundSeeded by rememberSaveable(dayKey, initialCompoundId) { mutableStateOf(false) }

    val foodPrefs = remember(context) { FoodDataPrefs(context) }
    val foodController = rememberSaveable(
        dayKey,
        saver = FoodLoggerController.saver(takenAtEpochSec, foodPrefs.isHabitDismissed(dayKey)),
    ) {
        FoodLoggerController(
            initialSubView = FoodCaptureSubView.Main,
            initialMealSlot = null,
            initialEpochSec = takenAtEpochSec,
            initialHabitDismissed = foodPrefs.isHabitDismissed(dayKey),
        )
    }
    val seedDoseSpec = remember(initialCompoundId) {
        initialCompoundId?.let { PkCompoundCatalog.findByIdOrAlias(it) } ?: PkCompoundCatalog.CAFFEINE
    }
    val doseController = rememberSaveable(
        dayKey,
        initialCompoundId,
        saver = DoseLoggerController.saver(seedDoseSpec, takenAtEpochSec),
    ) {
        DoseLoggerController(
            initialMode = GooseDoseLoggerMode.STACK_AND_CABINET,
            initialSupplyTab = PkReconstitutionSheetTab.VIAL_U100,
            initialSpec = seedDoseSpec,
            initialAmountText = formatCompactDecimal(seedDoseSpec.defaultDose.amount, 2),
            initialUnit = seedDoseSpec.defaultDose.unit,
            initialRoute = seedDoseSpec.defaultRoute,
            initialFormulation = seedDoseSpec.defaultFormulation,
            initialFedState = FedState.AUTO,
            initialDoseUnknown = false,
            initialNoteText = "",
            initialOverrideText = "",
            initialEpochSec = takenAtEpochSec,
            initialOptionsExpanded = false,
        )
    }

    LaunchedEffect(dayKey, initialCompoundId, coreRevision, doseController.revision) {
        val shouldSeed = !initialCompoundSeeded && initialCompoundId != null
        val loaded = withContext(Dispatchers.IO) {
            val bioStore = BiohackStoreProvider.get(context)
            val presets = bioStore.listPresets()
            val spec = if (shouldSeed) {
                val all = (PkCatalogRegistry.loadAll(context) + bioStore.listCustomCompounds())
                    .distinctBy { it.id.lowercase(Locale.US) }
                val cid = resolveCanonicalPkCompoundId(initialCompoundId!!, all) ?: initialCompoundId
                all.firstOrNull { it.id.equals(cid, ignoreCase = true) }
            } else {
                null
            }
            val memory = if (spec != null) {
                PkLastDoseMemoryResolver.resolveMap(bioStore.recentDoses(60), listOf(spec))
            } else {
                emptyMap()
            }
            Triple(presets, spec, memory)
        }
        savedPresets = loaded.first
        if (!initialCompoundSeeded) {
            val (seeded, nextStaging) = seedInitialCompoundOnce(
                alreadySeeded = initialCompoundSeeded,
                stagingState = stagingState,
                preSpec = loaded.second,
                lastDoseMemory = loaded.third,
                savedPresets = loaded.first,
                takenAtEpochSec = takenAtEpochSec,
            )
            initialCompoundSeeded = seeded
            stagingState = nextStaging
        }
    }

    fun requestLeave(action: () -> Unit) {
        if (stagingState is IntakeStagingState.Staging) {
            pendingLeaveAction = action
            discardConfirmOpen = true
        } else if (stagingState !is IntakeStagingState.Committing) {
            action()
        }
    }

    fun requestClose() {
        requestLeave(onDismiss)
    }

    fun syncHeaderTakenAt(nextEpochSec: Long) {
        val (syncedEpoch, nextStaging) = applyCaptureTimestampEdit(stagingState, nextEpochSec)
        takenAtEpochSec = syncedEpoch
        stagingState = nextStaging
    }

    fun commitSharedTray() {
        val current = stagingState as? IntakeStagingState.Staging ?: return
        stagingState = IntakeStagingReducer.beginCommit(current)
        statusError = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingCancellable {
                    val preparedItems = prepareStagedItemsForCommitOffMain(context, current.items)
                    val bioStore = BiohackStoreProvider.get(context)
                    val foodBackend = CoreFoodIntakeBackend(context.applicationContext)
                    IntakeCommitExecutor.commit(
                        items = preparedItems,
                        takenAtEpochSec = current.takenAtEpochSec,
                        dayKey = dayKey,
                        mealSlot = current.mealSlot,
                        biohackStore = bioStore,
                        foodBackend = foodBackend,
                        zone = zone,
                    )
                }
            }
            result.onSuccess { receipt ->
                stagingState = IntakeStagingReducer.markCommitted(stagingState, receipt)
                CoreReaderState.noteDataChanged()
                onCommitted(receipt)
            }.onFailure {
                stagingState = IntakeStagingReducer.markCommitFailed(stagingState)
                statusError = "Unable to save intake entry. Check values and retry."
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
            IntakeUnifiedTopChrome(
                activeTab = activeTab,
                timeLabel = formatEpochHm(takenAtEpochSec, zone),
                timeExpanded = timeExpanded,
                onSelectTab = { activeTab = it },
                onToggleTime = { timeExpanded = !timeExpanded },
                onStepTime = { deltaSec ->
                    syncHeaderTakenAt(stepCaptureEpochSec(takenAtEpochSec, deltaSec, selectedDate, zone))
                },
                onResetNow = {
                    syncHeaderTakenAt(resolveDefaultCaptureEpochSec(selectedDate, Instant.now(), zone))
                },
                onOpenFullFoodScanner = if (activeTab == GooseIntakeCaptureTab.FOOD_AND_DRINK && onOpenFullFoodScanner != null) {
                    { openScannerNonce++ }
                } else {
                    null
                },
                onClose = ::requestClose,
            )

            if (discardConfirmOpen) {
                Box(modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)) {
                    IntakeDiscardConfirmBanner(
                        stagedCount = stagingState.stagedItems.size,
                        onKeepEditing = {
                            discardConfirmOpen = false
                            pendingLeaveAction = null
                        },
                        onDiscard = {
                            val leave = pendingLeaveAction ?: onDismiss
                            discardConfirmOpen = false
                            pendingLeaveAction = null
                            stagingState = IntakeStagingReducer.clear(stagingState)
                            leave()
                        },
                    )
                }
            }

            if (statusError != null) {
                Text(
                    text = statusError!!,
                    style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                )
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (activeTab) {
                    GooseIntakeCaptureTab.FOOD_AND_DRINK -> GooseFoodLoggerScreen(
                        selectedDate = selectedDate,
                        onDismiss = ::requestClose,
                        onCommitted = onCommitted,
                        zone = zone,
                        initialAtEpochSec = takenAtEpochSec,
                        sharedStagingState = stagingState,
                        onSharedStagingChange = { next ->
                            discardConfirmOpen = false
                            pendingLeaveAction = null
                            stagingState = next
                            if (next is IntakeStagingState.Staging) {
                                takenAtEpochSec = next.takenAtEpochSec
                            }
                        },
                        onExternalTakenAtChange = ::syncHeaderTakenAt,
                        openScannerNonce = openScannerNonce,
                        onConsumeScannerNonce = { openScannerNonce = 0 },
                        externalController = foodController,
                        showTopChrome = false,
                    )
                    GooseIntakeCaptureTab.DOSE_AND_STACK -> GooseDoseLoggerScreen(
                        selectedDate = selectedDate,
                        onDismiss = ::requestClose,
                        onCommitted = onCommitted,
                        zone = zone,
                        initialCompoundId = initialCompoundId,
                        initialAtEpochSec = takenAtEpochSec,
                        sharedStagingState = stagingState,
                        onSharedStagingChange = { next ->
                            discardConfirmOpen = false
                            pendingLeaveAction = null
                            stagingState = next
                            if (next is IntakeStagingState.Staging) {
                                takenAtEpochSec = next.takenAtEpochSec
                            }
                            if (next.stagedItems.none { it.key == inspectedDoseKey }) {
                                inspectedDoseKey = null
                            }
                        },
                        onExternalTakenAtChange = ::syncHeaderTakenAt,
                        onOpenAnalytics = onOpenAnalytics?.let { target -> { requestLeave(target) } },
                        externalController = doseController,
                        showTopChrome = false,
                    )
                }
            }

            if (activeTab == GooseIntakeCaptureTab.DOSE_AND_STACK && stagingState.stagedItems.isNotEmpty()) {
                val inspectedDose = stagingState.stagedItems
                    .filterIsInstance<StagedIntakeItem.Dose>()
                    .firstOrNull { it.key == inspectedDoseKey }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (inspectedDose != null) {
                        IntakeStagedDoseInspector(
                            dose = inspectedDose,
                            savedPresets = savedPresets,
                            onUpdate = { updated ->
                                stagingState = IntakeStagingReducer.updateDoseItem(
                                    state = stagingState,
                                    key = inspectedDose.key,
                                    transform = { updated },
                                )
                            },
                        )
                    }
                    IntakeStagingTray(
                        state = stagingState,
                        inspectedDoseKey = inspectedDoseKey,
                        onStepCount = { key, delta ->
                            stagingState = IntakeStagingReducer.stepItemCount(stagingState, key, delta)
                            if (stagingState.stagedItems.none { it.key == inspectedDoseKey }) {
                                inspectedDoseKey = null
                            }
                        },
                        onToggleInspectDose = { key ->
                            inspectedDoseKey = if (inspectedDoseKey == key) null else key
                        },
                        onClear = {
                            inspectedDoseKey = null
                            discardConfirmOpen = false
                            stagingState = IntakeStagingReducer.clear(stagingState)
                        },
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
    onStepTime: (Long) -> Unit,
    onResetNow: () -> Unit,
    onOpenFullFoodScanner: (() -> Unit)?,
    onClose: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GooseIntakeCaptureTab.entries.forEach { tab ->
                val selected = tab == activeTab
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 38.dp)
                        .clip(GooseShapes.Control)
                        .background(if (selected) tokens.surfaceElevated else tokens.surfaceSlab)
                        .border(
                            0.5.dp,
                            if (selected) tokens.contentPrimary else tokens.borderHairline,
                            GooseShapes.Control,
                        )
                        .goosePressable(pressedScale = 0.97f, role = Role.Tab) { onSelectTab(tab) }
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = tab.label,
                        style = GooseType.MonoLabel.copy(
                            color = if (selected) tokens.contentPrimary else tokens.contentSecondary,
                        ),
                        maxLines = 1,
                    )
                }
            }
            PkSmallOptionChip(label = "$timeLabel ▾", selected = timeExpanded, onClick = onToggleTime)
            IconButton(onClick = onClose, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Rounded.Close, contentDescription = "Close", tint = tokens.contentSecondary)
            }
        }

        if (timeExpanded) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PkSmallOptionChip("NOW", false, onResetNow, Modifier.weight(1f))
                PkSmallOptionChip("-1H", false, { onStepTime(-3_600L) }, Modifier.weight(1f))
                PkSmallOptionChip("-30M", false, { onStepTime(-1_800L) }, Modifier.weight(1f))
                PkSmallOptionChip("-15M", false, { onStepTime(-900L) }, Modifier.weight(1f))
                PkSmallOptionChip("+15M", false, { onStepTime(+900L) }, Modifier.weight(1f))
            }
        }

        if (onOpenFullFoodScanner != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                Text(
                    text = "SCAN / VOICE ›",
                    style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                    modifier = Modifier.goosePressable(
                        pressedScale = 0.96f,
                        role = Role.Button,
                        onClick = onOpenFullFoodScanner,
                    ),
                )
            }
        }
    }
}

@Composable
private fun IntakeDiscardConfirmBanner(
    stagedCount: Int,
    onKeepEditing: () -> Unit,
    onDiscard: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.signalWarning, GooseShapes.Card)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "Discard $stagedCount staged ${if (stagedCount == 1) "item" else "items"} without logging?",
            style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PkSmallOptionChip("Keep Editing", selected = true, onClick = onKeepEditing, modifier = Modifier.weight(1f))
            PkSmallOptionChip("Discard", selected = false, onClick = onDiscard, modifier = Modifier.weight(1f))
        }
    }
}

/**
 * Progressive-disclosure inspector revealed ONLY when the wearer selects `More ▾` on a staged dose
 * chip (`INV-INT-08`). Houses Gastric State, Note, Dose Unrecorded, `t½ Override`, and conditional
 * Reconstitution Math (strictly for injectable/vial compounds).
 */
@Composable
private fun IntakeStagedDoseInspector(
    dose: StagedIntakeItem.Dose,
    savedPresets: List<PkPreset>,
    onUpdate: (StagedIntakeItem.Dose) -> Unit,
) {
    val tokens = GooseTheme.tokens
    var amountText by rememberSaveable(dose.key) { mutableStateOf(formatCompactDecimal(dose.quantity.amount, 2)) }
    var overrideText by rememberSaveable(dose.key) {
        mutableStateOf(dose.overrideHalfLifeHours?.let { formatCompactDecimal(it, 2) }.orEmpty())
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 200.dp)
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderDockActive, GooseShapes.Card)
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "DETAILS · ${dose.label.uppercase(Locale.US)}",
            style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
        )
        if (!dose.doseUnknown) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PkMonoTextField(
                    value = amountText,
                    onValueChange = { raw ->
                        amountText = raw
                        val parsed = raw.trim().toDoubleOrNull()
                        if (parsed != null && parsed.isFinite() && parsed > 0.0) {
                            onUpdate(dose.copy(quantity = DoseQuantity(parsed, dose.quantity.unit)))
                        }
                    },
                    label = "Unit dose (${dose.quantity.unit.symbol})",
                    numeric = true,
                    modifier = Modifier.weight(1f),
                )
                allowedUnitsForFamily(dose.compoundSpec.unitFamily).forEach { unit ->
                    PkSmallOptionChip(
                        label = unit.symbol,
                        selected = dose.quantity.unit == unit,
                        onClick = { onUpdate(dose.copy(quantity = DoseQuantity(dose.quantity.amount, unit))) },
                    )
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = "Dose unrecorded", style = GooseType.Body.copy(color = tokens.contentPrimary))
            Switch(
                checked = dose.doseUnknown,
                onCheckedChange = { onUpdate(dose.copy(doseUnknown = it)) },
            )
        }
        Text(text = "GASTRIC STATE", style = GooseType.MonoLabel.copy(color = tokens.contentTertiary))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FedState.entries.forEach { fs ->
                PkSmallOptionChip(
                    label = fs.label,
                    selected = dose.fedState == fs,
                    onClick = { onUpdate(dose.copy(fedState = fs)) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
        PkMonoTextField(
            value = dose.note,
            onValueChange = { onUpdate(dose.copy(note = it)) },
            label = "Optional note",
            numeric = false,
            modifier = Modifier.fillMaxWidth(),
        )
        if (dose.compoundSpec.halfLifeHours != null) {
            PkMonoTextField(
                value = overrideText,
                onValueChange = { raw ->
                    overrideText = raw
                    val parsed = raw.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.05..1000.0 }
                    onUpdate(dose.copy(overrideHalfLifeHours = parsed))
                },
                label = "Personal t½ override (h, optional)",
                numeric = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (dose.isInjectableOrVial && dose.totalQuantity.family == UnitFamily.MASS) {
            val matchingVialPreset = savedPresets.firstOrNull {
                it.compoundId.equals(dose.compoundSpec.id, ignoreCase = true) &&
                    it.vialMg != null && it.diluentMl != null
            }
            IntakeReconstitutionMiniCalc(
                doseKey = dose.key,
                targetDoseMg = dose.totalQuantity.toCanonical(),
                initialVialMg = matchingVialPreset?.vialMg ?: 10.0,
                initialDiluentMl = matchingVialPreset?.diluentMl ?: 2.0,
            )
        }
    }
}

@Composable
private fun IntakeReconstitutionMiniCalc(
    doseKey: String,
    targetDoseMg: Double,
    initialVialMg: Double,
    initialDiluentMl: Double,
) {
    val tokens = GooseTheme.tokens
    var vialText by remember(doseKey, initialVialMg) { mutableStateOf(formatCompactDecimal(initialVialMg, 2)) }
    var diluentText by remember(doseKey, initialDiluentMl) { mutableStateOf(formatCompactDecimal(initialDiluentMl, 2)) }
    val calc = PkReconstitutionMath.computeVialReconstitutionOrNull(
        vialTotalMg = vialText.trim().toDoubleOrNull(),
        diluentMl = diluentText.trim().toDoubleOrNull(),
        targetDoseMg = targetDoseMg,
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Control)
            .background(tokens.surfaceInstrument)
            .border(0.5.dp, tokens.borderHairline, GooseShapes.Control)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "VIAL RECONSTITUTION (U-100)",
            style = GooseType.MonoLabel.copy(color = tokens.signalLabActive),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PkMonoTextField(vialText, { vialText = it }, "Vial (mg)", true, Modifier.weight(1f))
            PkMonoTextField(diluentText, { diluentText = it }, "Diluent (mL)", true, Modifier.weight(1f))
        }
        if (calc != null) {
            Text(
                text = "${calc.formatConcentration()} · Draw ${calc.formatDrawMl()} (${calc.formatU100Units()}) · ${calc.formatDosesPerVial()}",
                style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
            )
        }
        Text(
            text = PkReconstitutionMath.ARITHMETIC_DISCLAIMER,
            style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
        )
    }
}
