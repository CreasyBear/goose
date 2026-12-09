package com.noop.ui.nutrition

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import com.noop.biohack.BiohackStoreProvider
import com.noop.core.CoreDietPlan
import com.noop.core.CoreEnergyPlan
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.core.runCatchingCancellable
import com.noop.food.FoodDataPrefs
import com.noop.food.FoodVoiceIntent
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.prefs.dismissedTrainingWorkouts
import com.noop.ui.today.FrequentFoodCandidate
import com.noop.ui.today.FrequentFoodRanker
import com.noop.ui.biohack.StagedIntakeItem
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONObject

enum class FoodFastTab(val label: String) {
    RECENTS("Recents"),
    FREQUENT("Frequent"),
    FAVORITES("Favorites"),
    SAVED_MEALS("Saved meals"),
}

internal data class FoodLoggerLoadedSnapshot(
    val prepared: Boolean = false,
    val recents: List<Pair<CoreFood.Item, Double?>> = emptyList(),
    val frequent: List<FrequentFoodCandidate> = emptyList(),
    val favourites: List<CoreFood.Item> = emptyList(),
    val savedMeals: List<CoreFood.Item> = emptyList(),
    val customFoods: List<CoreFood.Item> = emptyList(),
    val habit: CoreFood.Habit? = null,
    val yesterdayMeals: List<CoreFood.Meal> = emptyList(),
    val eatenKcal: Double = 0.0,
    val eatenProteinG: Double = 0.0,
    val eatenCarbsG: Double = 0.0,
    val eatenFatG: Double = 0.0,
    val targetKcal: Double? = null,
    val targetProteinG: Double? = null,
    val targetCarbsG: Double? = null,
    val targetFatG: Double? = null,
    val isTrainingDay: Boolean = false,
    val activeBonusKcal: Double? = null,
    val plannedBedtimeEpochSec: Long? = null,
    val coachReadsPhotos: Boolean = false,
) {
    val catalogById: Map<String, CoreFood.Item>
        get() = buildMap {
            recents.forEach { put(it.first.id, it.first) }
            frequent.forEach { put(it.item.id, it.item) }
            favourites.forEach { put(it.id, it) }
            savedMeals.forEach { put(it.id, it) }
            customFoods.forEach { put(it.id, it) }
        }
}

internal data class FoodLoggerDayBaseCache(
    val dayKey: String,
    val coreRevision: Long,
    val prepared: Boolean = false,
    val habit: CoreFood.Habit? = null,
    val yesterdayMeals: List<CoreFood.Meal> = emptyList(),
    val history14d: List<CoreFood.Entry> = emptyList(),
    val eatenKcal: Double = 0.0,
    val eatenProteinG: Double = 0.0,
    val eatenCarbsG: Double = 0.0,
    val eatenFatG: Double = 0.0,
    val targetKcal: Double? = null,
    val targetProteinG: Double? = null,
    val targetCarbsG: Double? = null,
    val targetFatG: Double? = null,
    val isTrainingDay: Boolean = false,
    val activeBonusKcal: Double? = null,
    val plannedBedtimeEpochSec: Long? = null,
    val coachReadsPhotos: Boolean = false,
)

internal data class FoodLoggerCatalogBundle(
    val recents: List<Pair<CoreFood.Item, Double?>> = emptyList(),
    val favourites: List<CoreFood.Item> = emptyList(),
    val ownAll: List<CoreFood.Item> = emptyList(),
)

@Stable
internal class FoodLoggerController(
    initialSubView: FoodCaptureSubView,
    initialMealSlot: String?,
    initialEpochSec: Long,
    initialHabitDismissed: Boolean,
) {
    var subView by mutableStateOf(initialSubView)
    var pendingLabelBarcode by mutableStateOf<String?>(null)
    var mealSlot by mutableStateOf(initialMealSlot)
    var takenAtEpochSec by mutableLongStateOf(initialEpochSec)
    var timeAdjustOpen by mutableStateOf(false)
    var discardConfirmOpen by mutableStateOf(false)

    var query by mutableStateOf("")
    var voiceQueryActive by mutableStateOf(false)
    var voicePreFillGrams by mutableStateOf<Double?>(null)
    var voiceStatus by mutableStateOf<String?>(null)
    var isListening by mutableStateOf(false)
    var quickPrefill by mutableStateOf<FoodVoiceIntent.QuickMacroIntent?>(null)

    var activeTab by mutableStateOf(FoodFastTab.RECENTS)
    var expandedItemId by mutableStateOf<String?>(null)
    var selectedPlateKey by mutableStateOf<String?>(null)
    var saveMealExpanded by mutableStateOf(false)
    var saveMealName by mutableStateOf("")
    var submitting by mutableStateOf(false)
    var statusNotice by mutableStateOf<String?>(null)
    var habitDismissed by mutableStateOf(initialHabitDismissed)
    var listRevision by mutableIntStateOf(0)

    var loaded by mutableStateOf(FoodLoggerLoadedSnapshot())
    var dayBaseCache: FoodLoggerDayBaseCache? = null
    var loadedDayKey: String? = null
    var loadedCoreRevision: Long = -1L
    var loadedListRevision: Int = -1

    var searchResults by mutableStateOf<List<CoreFood.Item>>(emptyList())
    var searchCombo by mutableStateOf<CoreFood.ComboSuggestion?>(null)
    var onlineResults by mutableStateOf<List<CoreFood.Item>>(emptyList())
    var onlineFailed by mutableStateOf(false)

    companion object {
        fun encodeState(controller: FoodLoggerController): String = JSONObject().apply {
            put("subView", controller.subView.name)
            controller.pendingLabelBarcode?.let { put("pendingLabelBarcode", it) }
            controller.mealSlot?.let { put("mealSlot", it) }
            put("takenAtSec", controller.takenAtEpochSec)
            put("timeAdjustOpen", controller.timeAdjustOpen)
            put("discardConfirmOpen", controller.discardConfirmOpen)
            put("query", controller.query)
            put("voiceQueryActive", controller.voiceQueryActive)
            controller.voicePreFillGrams?.let { put("voicePreFillGrams", it) }
            controller.quickPrefill?.let { pf ->
                put(
                    "quickPrefill",
                    JSONObject().apply {
                        put("name", pf.name)
                        put("kcal", pf.kcal)
                        pf.proteinG?.let { put("proteinG", it) }
                        pf.carbsG?.let { put("carbsG", it) }
                        pf.fatG?.let { put("fatG", it) }
                    },
                )
            }
            put("activeTab", controller.activeTab.name)
            controller.expandedItemId?.let { put("expandedItemId", it) }
            controller.selectedPlateKey?.let { put("selectedPlateKey", it) }
            put("saveMealExpanded", controller.saveMealExpanded)
            put("saveMealName", controller.saveMealName)
            put("habitDismissed", controller.habitDismissed)
        }.toString()

        fun decodeState(
            raw: String,
            fallbackEpochSec: Long,
            fallbackHabitDismissed: Boolean,
        ): FoodLoggerController {
            val o = try {
                JSONObject(raw)
            } catch (_: Exception) {
                return FoodLoggerController(FoodCaptureSubView.Main, null, fallbackEpochSec, fallbackHabitDismissed)
            }
            val subView = FoodCaptureSubView.entries.firstOrNull { it.name == o.optString("subView") } ?: FoodCaptureSubView.Main
            val tab = FoodFastTab.entries.firstOrNull { it.name == o.optString("activeTab") } ?: FoodFastTab.RECENTS
            return FoodLoggerController(
                initialSubView = subView,
                initialMealSlot = o.optString("mealSlot", "").ifEmpty { null },
                initialEpochSec = o.optLong("takenAtSec", fallbackEpochSec),
                initialHabitDismissed = o.optBoolean("habitDismissed", fallbackHabitDismissed),
            ).also { c ->
                c.pendingLabelBarcode = o.optString("pendingLabelBarcode", "").ifEmpty { null }
                c.timeAdjustOpen = o.optBoolean("timeAdjustOpen", false)
                c.discardConfirmOpen = o.optBoolean("discardConfirmOpen", false)
                c.query = o.optString("query", "")
                c.voiceQueryActive = o.optBoolean("voiceQueryActive", false)
                c.voicePreFillGrams = if (o.has("voicePreFillGrams")) o.optDouble("voicePreFillGrams").takeIf { it.isFinite() } else null
                o.optJSONObject("quickPrefill")?.let { pf ->
                    val kcal = pf.optDouble("kcal", Double.NaN)
                    if (kcal.isFinite() && kcal > 0.0) {
                        c.quickPrefill = FoodVoiceIntent.QuickMacroIntent(
                            name = pf.optString("name", ""),
                            kcal = kcal,
                            proteinG = if (pf.has("proteinG")) pf.optDouble("proteinG").takeIf { it.isFinite() } else null,
                            carbsG = if (pf.has("carbsG")) pf.optDouble("carbsG").takeIf { it.isFinite() } else null,
                            fatG = if (pf.has("fatG")) pf.optDouble("fatG").takeIf { it.isFinite() } else null,
                        )
                    }
                }
                c.activeTab = tab
                c.expandedItemId = o.optString("expandedItemId", "").ifEmpty { null }
                c.selectedPlateKey = o.optString("selectedPlateKey", "").ifEmpty { null }
                c.saveMealExpanded = o.optBoolean("saveMealExpanded", false)
                c.saveMealName = o.optString("saveMealName", "")
            }
        }

        fun saver(
            fallbackEpochSec: Long,
            fallbackHabitDismissed: Boolean,
        ): Saver<FoodLoggerController, String> = Saver(
            save = { encodeState(it) },
            restore = { raw -> decodeState(raw, fallbackEpochSec, fallbackHabitDismissed) },
        )
    }
}

internal fun stopVoiceInputOnLifecycleStop(
    event: Lifecycle.Event,
    isListening: Boolean,
    stopVoice: () -> Unit,
    clearListening: () -> Unit,
): Boolean {
    if (event == Lifecycle.Event.ON_STOP && isListening) {
        stopVoice()
        clearListening()
        return true
    }
    return false
}

internal fun consumeScannerNonceIfPending(
    nonce: Int,
    onOpenBarcode: () -> Unit,
    onConsumed: (() -> Unit)?,
): Boolean {
    if (nonce <= 0) return false
    onOpenBarcode()
    onConsumed?.invoke()
    return true
}

internal fun prepareStagedItemsForCommit(
    items: List<StagedIntakeItem>,
    estimateMissing: Boolean,
    coachEnabled: Boolean,
    saveOwnOnline: (CoreFood.Item) -> CoreFood.Item?,
    enrichItem: (CoreFood.Item) -> CoreFood.Item?,
): List<StagedIntakeItem> = items.map { st ->
    if (st is StagedIntakeItem.Food && st.item?.source == "online") {
        val savedOwn = saveOwnOnline(st.item)
        if (savedOwn != null) st.copy(item = savedOwn) else st
    } else if (st is StagedIntakeItem.Food && st.item != null && estimateMissing && coachEnabled) {
        val enriched = enrichItem(st.item)
        if (enriched != null) st.copy(item = enriched) else st
    } else {
        st
    }
}

internal fun prepareStagedItemsForCommitOffMain(
    context: Context,
    items: List<StagedIntakeItem>,
    prefs: FoodDataPrefs = FoodDataPrefs(context),
    coachEnabled: Boolean = NoopPrefs.coachEnabled(context),
): List<StagedIntakeItem> = prepareStagedItemsForCommit(
    items = items,
    estimateMissing = prefs.estimateMissing,
    coachEnabled = coachEnabled,
    saveOwnOnline = { onlineItem -> CoreFood.saveOwn(onlineItem, "online") },
    enrichItem = { rawItem -> CoreFood.coachEnrich(listOf(rawItem))?.firstOrNull() },
)

internal suspend fun resolveFoodLoggerSnapshot(
    controller: FoodLoggerController,
    dayKey: String,
    coreRevision: Long,
    listRevision: Int,
    loadDayBase: suspend () -> FoodLoggerDayBaseCache,
    loadCatalog: suspend () -> FoodLoggerCatalogBundle,
): FoodLoggerLoadedSnapshot {
    if (controller.loadedDayKey == dayKey &&
        controller.loadedCoreRevision == coreRevision &&
        controller.loadedListRevision == listRevision &&
        controller.loaded.prepared
    ) {
        return controller.loaded
    }
    val existingBase = controller.dayBaseCache
    val base = if (existingBase != null && existingBase.dayKey == dayKey && existingBase.coreRevision == coreRevision) {
        existingBase
    } else {
        loadDayBase().also { controller.dayBaseCache = it }
    }
    val catalog = loadCatalog()
    val savedMeals = catalog.ownAll.filter { it.source == "recipe" }
    val customFoods = catalog.ownAll.filter { it.source != "recipe" }
    val frequent = FrequentFoodRanker.rank(base.history14d, catalog.recents, catalog.favourites + catalog.ownAll, maxResults = 30)
    controller.loadedDayKey = dayKey
    controller.loadedCoreRevision = coreRevision
    controller.loadedListRevision = listRevision
    return FoodLoggerLoadedSnapshot(
        prepared = base.prepared,
        recents = catalog.recents,
        frequent = frequent,
        favourites = catalog.favourites,
        savedMeals = savedMeals,
        customFoods = customFoods,
        habit = base.habit,
        yesterdayMeals = base.yesterdayMeals,
        eatenKcal = base.eatenKcal,
        eatenProteinG = base.eatenProteinG,
        eatenCarbsG = base.eatenCarbsG,
        eatenFatG = base.eatenFatG,
        targetKcal = base.targetKcal,
        targetProteinG = base.targetProteinG,
        targetCarbsG = base.targetCarbsG,
        targetFatG = base.targetFatG,
        isTrainingDay = base.isTrainingDay,
        activeBonusKcal = base.activeBonusKcal,
        plannedBedtimeEpochSec = base.plannedBedtimeEpochSec,
        coachReadsPhotos = base.coachReadsPhotos,
    )
}

internal fun loadFoodLoggerCatalogBundleOffMain(context: Context): FoodLoggerCatalogBundle {
    runCatchingCancellable { CoreRead.open(context) }
    runCatchingCancellable { CoreFood.prepare() }
    val recents = runCatchingCancellable { CoreFood.recents() }.getOrDefault(emptyList()).distinctBy { it.first.id }
    val favourites = runCatchingCancellable { CoreFood.favourites() }.getOrDefault(emptyList()).distinctBy { it.id }
    val ownAll = runCatchingCancellable { CoreFood.own() }.getOrDefault(emptyList()).distinctBy { it.id }
    return FoodLoggerCatalogBundle(recents = recents, favourites = favourites, ownAll = ownAll)
}

internal suspend fun loadFoodLoggerDayBaseOffMain(
    context: Context,
    selectedDate: LocalDate,
    dayKey: String,
    coreRevision: Long,
    zone: ZoneId,
    coachEnabled: Boolean,
): FoodLoggerDayBaseCache {
    runCatchingCancellable { CoreRead.open(context) }
    val prepared = runCatchingCancellable { CoreFood.prepare() }.getOrDefault(false)
    val nowSec = Instant.now().epochSecond
    val habit = runCatchingCancellable { CoreFood.habit(dayKey, nowSec) }.getOrNull()
    val yesterdayMeals = runCatchingCancellable { CoreFood.day(selectedDate.minusDays(1).toString())?.meals }.getOrNull().orEmpty()
    val todayFood = runCatchingCancellable { CoreFood.day(dayKey) }.getOrNull()
    val history14d = (1..14).flatMap { offset ->
        runCatchingCancellable { CoreFood.day(selectedDate.minusDays(offset.toLong()).toString())?.meals?.flatMap { it.entries } }.getOrNull().orEmpty()
    }
    val profile = runCatchingCancellable { ProfileStore.from(context) }.getOrNull()
    val dismissed = runCatchingCancellable { dismissedTrainingWorkouts(context) }.getOrDefault(emptyList())
    val energyPlan = runCatchingCancellable { CoreEnergyPlan.plan(context, dismissed) }.getOrNull()
    val dietPlan = runCatchingCancellable { CoreDietPlan.load(context) }.getOrNull()
    val burnForPlan = energyPlan?.measuredMeanKcal ?: energyPlan?.allDaysMeanKcal ?: energyPlan?.formulaTdeeKcal
    val dietPlanDay = dietPlan?.let { p ->
        runCatchingCancellable {
            CoreDietPlan.day(
                plan = p,
                person = CoreDietPlan.Person(profile?.weightKg ?: 75.0, profile?.heightCm ?: 178.0, profile?.age ?: 30, profile?.sex ?: "male"),
                burnKcal = burnForPlan,
                kcalPerKg = energyPlan?.observedKcalPerKg,
                burnedByDay = energyPlan?.burnedByDay.orEmpty(),
                day = dayKey,
                dismissedWorkouts = dismissed,
            )
        }.getOrNull()
    }
    val prefs = NoopPrefs.of(context)
    val fixedKcal = prefs.getFloat("food.goal.kcal", 0f).toDouble().takeIf { it > 0.0 }
    fun pct(k: String): Double? = if (prefs.contains(k)) prefs.getFloat(k, 0f).toDouble() else null
    val goals = runCatchingCancellable {
        CoreFood.goals(
            measured = energyPlan?.measuredMeanKcal, allDays = energyPlan?.allDaysMeanKcal,
            formula = energyPlan?.formulaTdeeKcal, delta = energyPlan?.dailyDeltaKcal,
            fixedKcal = fixedKcal, protein = pct("food.goal.proteinPercent"),
            carbs = pct("food.goal.carbsPercent"), fat = pct("food.goal.fatPercent"),
        )
    }.getOrNull()
    val bioStore = runCatchingCancellable { BiohackStoreProvider.get(context) }.getOrNull()
    val plannedBedtime = bioStore?.metabolicLog(dayKey)?.bedtimeEpochSec ?: selectedDate.atTime(23, 0).atZone(zone).toEpochSecond()

    return FoodLoggerDayBaseCache(
        dayKey = dayKey,
        coreRevision = coreRevision,
        prepared = prepared,
        habit = habit,
        yesterdayMeals = yesterdayMeals,
        history14d = history14d,
        eatenKcal = todayFood?.totals?.get("energy_kcal") ?: 0.0,
        eatenProteinG = todayFood?.totals?.get("protein_g") ?: 0.0,
        eatenCarbsG = todayFood?.totals?.get("carbs_g") ?: 0.0,
        eatenFatG = todayFood?.totals?.get("fat_g") ?: 0.0,
        targetKcal = dietPlanDay?.dayKcal?.takeIf { it > 0.0 } ?: goals?.kcal?.takeIf { it > 0.0 },
        targetProteinG = dietPlanDay?.proteinG?.takeIf { it > 0.0 } ?: goals?.proteinG?.takeIf { it > 0.0 },
        targetCarbsG = dietPlanDay?.carbsG?.takeIf { it > 0.0 } ?: goals?.carbsG?.takeIf { it > 0.0 },
        targetFatG = dietPlanDay?.fatG?.takeIf { it > 0.0 } ?: goals?.fatG?.takeIf { it > 0.0 },
        isTrainingDay = dietPlanDay?.isTrainingDay == true,
        activeBonusKcal = dietPlanDay?.activeBonusKcal,
        plannedBedtimeEpochSec = plannedBedtime,
        coachReadsPhotos = if (coachEnabled) runCatchingCancellable { CoreFood.coachReadsPhotos() }.getOrDefault(false) else false,
    )
}
