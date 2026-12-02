package com.noop.ui.goose

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarBorder
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.BiohackStoreProvider
import com.noop.core.CoreDietPlan
import com.noop.core.CoreEnergyPlan
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.food.FoodDataPrefs
import com.noop.food.FoodVoiceIntent
import com.noop.food.FoodVoiceParser
import com.noop.prefs.NoopPrefs
import com.noop.prefs.ProfileStore
import com.noop.prefs.dismissedTrainingWorkouts
import com.noop.ui.CoachVoiceInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

enum class FoodFastTab(val label: String) {
    RECENTS("RECENTS"),
    FREQUENT("FREQUENT"),
    FAVORITES("FAVORITES"),
    SAVED_MEALS("SAVED MEALS"),
}

private val FOOD_LOGGER_MEAL_SLOTS: List<Pair<String?, String>> = listOf(
    null to "AUTO",
    "breakfast" to "AM",
    "lunch" to "LUNCH",
    "dinner" to "DINNER",
    "snack" to "SNACK",
)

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

/**
 * Single-slot `@Stable` state holder for [GooseFoodLoggerScreen] keeping Compose bytecode `max locals`
 * far below the 200-local ART verification ceiling.
 */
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
            put("takenAtEpochSec", controller.takenAtEpochSec)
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
            val subView = FoodCaptureSubView.entries.firstOrNull { it.name == o.optString("subView") }
                ?: FoodCaptureSubView.Main
            val tab = FoodFastTab.entries.firstOrNull { it.name == o.optString("activeTab") }
                ?: FoodFastTab.RECENTS
            return FoodLoggerController(
                initialSubView = subView,
                initialMealSlot = o.optString("mealSlot", "").ifEmpty { null },
                initialEpochSec = o.optLong("takenAtEpochSec", fallbackEpochSec),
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

/**
 * Full-screen MacroFactor/NOOP-Forge-grade Nutrition Logger (`GooseFoodLoggerScreen`):
 * - Keyboard-first USDA + BLS + Custom + Recipe search with `ComboSuggestion` split staging
 * - Virtualized `RECENTS · FREQUENT · FAVORITES · SAVED MEALS` fast tabs + `"As Usual"` constituent staging
 * - Inline `GooseFoodPortionStepper` (serving/unit chips + `− / +` stepper)
 * - Sticky `GooseFoodPlateDock` (`Eaten + Plate` dual-tone macro lock-in bars + `Save as Meal` + 5s `UNDO`)
 * - Bottom capture rail (`Search · Barcode · Label OCR · Voice · Quick`) auto-hidden when IME is open.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GooseFoodLoggerScreen(
    selectedDate: LocalDate,
    onDismiss: () -> Unit,
    onCommitted: (UndoableCommitReceipt) -> Unit,
    zone: ZoneId = ZoneId.systemDefault(),
    initialSubView: FoodCaptureSubView = FoodCaptureSubView.Main,
    initialMealSlot: String? = null,
    initialAtEpochSec: Long? = null,
    sharedStagingState: IntakeStagingState? = null,
    onSharedStagingChange: ((IntakeStagingState) -> Unit)? = null,
    onExternalTakenAtChange: ((Long) -> Unit)? = null,
    openScannerNonce: Int = 0,
    onConsumeScannerNonce: (() -> Unit)? = null,
    externalController: FoodLoggerController? = null,
    showTopChrome: Boolean = true,
) {
    RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.FOOD_LOGGER)
    val tokens = GooseTheme.tokens
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val prefs = remember(context) { FoodDataPrefs(context) }
    val coachEnabled = remember(context) { NoopPrefs.coachEnabled(context) }
    val dayKey = remember(selectedDate) { selectedDate.toString() }
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()

    val defaultEpoch = remember(selectedDate, initialAtEpochSec, zone) {
        initialAtEpochSec ?: resolveDefaultCaptureEpochSec(selectedDate, Instant.now(), zone)
    }
    val controller = externalController ?: rememberSaveable(
        dayKey,
        saver = FoodLoggerController.saver(defaultEpoch, prefs.isHabitDismissed(dayKey)),
    ) {
        FoodLoggerController(
            initialSubView = initialSubView,
            initialMealSlot = initialMealSlot,
            initialEpochSec = defaultEpoch,
            initialHabitDismissed = prefs.isHabitDismissed(dayKey),
        )
    }

    var localStagingState by rememberSaveable(
        dayKey,
        stateSaver = IntakeStagingPersistence.Saver,
    ) { mutableStateOf<IntakeStagingState>(IntakeStagingState.Empty) }
    val activeStaging = sharedStagingState ?: localStagingState
    fun updateStaging(next: IntakeStagingState) {
        if (onSharedStagingChange != null) onSharedStagingChange(next) else localStagingState = next
    }

    LaunchedEffect(initialAtEpochSec) {
        if (initialAtEpochSec != null && controller.takenAtEpochSec != initialAtEpochSec) {
            controller.takenAtEpochSec = initialAtEpochSec
        }
    }
    LaunchedEffect(openScannerNonce) {
        consumeScannerNonceIfPending(
            nonce = openScannerNonce,
            onOpenBarcode = { controller.subView = FoodCaptureSubView.Barcode },
            onConsumed = onConsumeScannerNonce,
        )
    }

    val effectiveTakenAtEpochSec = resolveEffectiveCaptureEpochSec(
        stagingState = activeStaging,
        externalTakenAtEpochSec = if (!showTopChrome) initialAtEpochSec else null,
        controllerTakenAtEpochSec = controller.takenAtEpochSec,
    )

    val voiceInput = remember(context, controller) {
        CoachVoiceInput(
            context = context,
            onPartial = { controller.voiceStatus = it },
            onFinal = { finalText ->
                controller.isListening = false
                controller.voiceStatus = null
                when (val intent = FoodVoiceParser.parse(finalText)) {
                    is FoodVoiceIntent.SearchIntent -> {
                        controller.query = intent.query
                        controller.voicePreFillGrams = intent.grams
                        controller.voiceQueryActive = true
                    }
                    is FoodVoiceIntent.QuickMacroIntent -> {
                        controller.quickPrefill = intent
                        controller.voiceQueryActive = true
                        controller.subView = FoodCaptureSubView.QuickMacro
                    }
                    null -> if (finalText.isNotBlank()) {
                        controller.query = finalText.trim()
                        controller.voiceQueryActive = true
                    }
                }
            },
            onError = { err ->
                controller.isListening = false
                controller.voiceStatus = err
            },
        )
    }
    val voiceAvailable = remember(voiceInput) { voiceInput.isAvailable() }
    val askAudioPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            controller.isListening = true
            controller.voiceStatus = "Listening..."
            voiceInput.start()
        } else {
            controller.voiceStatus = "Microphone permission required"
        }
    }
    DisposableEffect(lifecycleOwner, voiceInput, controller) {
        val observer = LifecycleEventObserver { _, event ->
            stopVoiceInputOnLifecycleStop(
                event = event,
                isListening = controller.isListening,
                stopVoice = { voiceInput.stop() },
                clearListening = { controller.isListening = false },
            )
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            voiceInput.destroy()
        }
    }

    fun requestClose() {
        if (controller.subView != FoodCaptureSubView.Main) {
            controller.subView = FoodCaptureSubView.Main
        } else if (showTopChrome && activeStaging is IntakeStagingState.Staging) {
            controller.discardConfirmOpen = true
        } else if (!controller.submitting) {
            onDismiss()
        }
    }
    BackHandler(enabled = showTopChrome || controller.subView != FoodCaptureSubView.Main) { requestClose() }

    LaunchedEffect(coachEnabled, controller.subView) {
        if (!coachEnabled && controller.subView == FoodCaptureSubView.CoachDescribe) {
            controller.subView = FoodCaptureSubView.Main
        }
    }

    LaunchedEffect(dayKey, coreRevision, controller.listRevision) {
        controller.loaded = resolveFoodLoggerSnapshot(
            controller = controller,
            dayKey = dayKey,
            coreRevision = coreRevision,
            listRevision = controller.listRevision,
            loadDayBase = {
                withContext(Dispatchers.IO) {
                    loadFoodLoggerDayBaseOffMain(context, selectedDate, dayKey, coreRevision, zone, coachEnabled)
                }
            },
            loadCatalog = {
                withContext(Dispatchers.IO) {
                    loadFoodLoggerCatalogBundleOffMain(context)
                }
            },
        )
    }

    LaunchedEffect(controller.query, controller.loaded.prepared) {
        val trimmed = controller.query.trim()
        if (trimmed.isEmpty()) {
            controller.searchResults = emptyList()
            controller.searchCombo = null
            controller.onlineResults = emptyList()
            controller.onlineFailed = false
            return@LaunchedEffect
        }
        delay(120L)
        val local = withContext(Dispatchers.IO) {
            runCatchingCancellable { CoreFood.searchWithCombo(trimmed, limit = 40) }
                .getOrDefault(CoreFood.SearchResult(emptyList(), null))
        }
        controller.searchResults = local.items.distinctBy { it.id }
        controller.searchCombo = local.combo
        controller.onlineResults = emptyList()
        controller.onlineFailed = false
        if (prefs.mode == FoodDataPrefs.ONLINE && trimmed.length >= 3) {
            delay(500L)
            val remote = withContext(Dispatchers.IO) {
                CoreFood.onlineSearch(trimmed, prefs.countries, Locale.getDefault().language)
            }
            if (remote == null) {
                controller.onlineFailed = true
            } else {
                val localIds = local.items.map { it.id }.toSet()
                controller.onlineResults = remote.filter { it.id !in localIds }.distinctBy { it.id }
            }
        }
    }

    fun stageSingleFood(item: CoreFood.Item, grams: Double, portionLabel: String?, origin: String) {
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        controller.discardConfirmOpen = false
        controller.statusNotice = null
        val key = "food:plate:${item.id}:${origin}"
        val existing = activeStaging.stagedItems.filterIsInstance<StagedIntakeItem.Food>().firstOrNull { it.key == key }
        if (existing != null) {
            updateStaging(IntakeStagingReducer.stepItemCount(activeStaging, key, +1))
        } else {
            val staged = StagedIntakeItem.Food(
                key = key,
                label = item.name,
                item = item,
                grams = grams.coerceIn(1.0, 5_000.0),
                portionLabel = portionLabel,
                origin = origin,
            )
            updateStaging(IntakeStagingReducer.stageAll(activeStaging, listOf(staged), effectiveTakenAtEpochSec, controller.mealSlot))
        }
    }

    fun commitPlate(extraItems: List<StagedIntakeItem> = emptyList()) {
        val items = activeStaging.stagedItems + extraItems
        if (items.isEmpty() || controller.submitting) return
        controller.submitting = true
        controller.statusNotice = null
        val recipeName = controller.saveMealName.trim().takeIf { controller.saveMealExpanded && it.isNotEmpty() }
        val commitEpoch = effectiveTakenAtEpochSec
        val commitMeal = controller.mealSlot ?: (activeStaging as? IntakeStagingState.Staging)?.mealSlot
        scope.launch {
            val result = runCatchingCancellable {
                withContext(Dispatchers.IO) {
                    val preparedItems = prepareStagedItemsForCommitOffMain(context, items, prefs, coachEnabled)
                    val bioStore = BiohackStoreProvider.get(context)
                    val foodBackend = CoreFoodIntakeBackend(context.applicationContext)
                    val receipt = IntakeCommitExecutor.commit(
                        items = preparedItems,
                        takenAtEpochSec = commitEpoch,
                        dayKey = dayKey,
                        mealSlot = commitMeal,
                        biohackStore = bioStore,
                        foodBackend = foodBackend,
                        zone = zone,
                    )
                    if (recipeName != null && receipt.insertedFoodIds.isNotEmpty()) {
                        CoreFood.makeRecipe(recipeName, receipt.insertedFoodIds, 1.0)
                    }
                    receipt
                }
            }
            controller.submitting = false
            result.onSuccess { receipt ->
                updateStaging(IntakeStagingState.Empty)
                controller.selectedPlateKey = null
                controller.saveMealExpanded = false
                controller.saveMealName = ""
                CoreReaderState.noteDataChanged()
                onCommitted(receipt)
            }.onFailure {
                controller.statusNotice = "Unable to log meal. Check values and retry."
            }
        }
    }

    val imeVisible = WindowInsets.isImeVisible
    val formattedTime = remember(effectiveTakenAtEpochSec, zone) { formatEpochHm(effectiveTakenAtEpochSec, zone) }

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
        when (controller.subView) {
            FoodCaptureSubView.Barcode -> FoodBarcodeCaptureSubView(
                prefs = prefs,
                onBack = { controller.subView = FoodCaptureSubView.Main },
                onFound = { item ->
                    controller.subView = FoodCaptureSubView.Main
                    val recentG = controller.loaded.recents.firstOrNull { it.first.id == item.id }?.second
                    val barcodeOrigin = resolveFoodCaptureProvenanceOrigin(FoodCaptureSubView.Barcode)
                    stageSingleFood(item, recentG ?: item.servingG ?: 100.0, item.servingLabel, origin = barcodeOrigin)
                    controller.listRevision++
                },
                onOpenLabelOcr = { code ->
                    controller.pendingLabelBarcode = code
                    controller.subView = FoodCaptureSubView.LabelOcr
                },
            )
            FoodCaptureSubView.LabelOcr -> FoodLabelOcrSubView(
                barcode = controller.pendingLabelBarcode,
                onBack = { controller.subView = FoodCaptureSubView.Main },
                onSaved = { saved ->
                    controller.subView = FoodCaptureSubView.Main
                    val labelOrigin = resolveFoodCaptureProvenanceOrigin(FoodCaptureSubView.LabelOcr)
                    stageSingleFood(saved, saved.servingG ?: 100.0, saved.servingLabel, origin = labelOrigin)
                    CoreReaderState.noteDataChanged()
                    controller.listRevision++
                },
            )
            FoodCaptureSubView.QuickMacro -> FoodQuickMacroSubView(
                prefill = controller.quickPrefill,
                mealSlot = controller.mealSlot,
                formattedTime = formattedTime,
                submitting = controller.submitting,
                onBack = {
                    controller.quickPrefill = null
                    controller.subView = FoodCaptureSubView.Main
                },
                onStageToPlate = { quickFood ->
                    controller.quickPrefill = null
                    controller.subView = FoodCaptureSubView.Main
                    updateStaging(IntakeStagingReducer.stageAll(activeStaging, listOf(quickFood), effectiveTakenAtEpochSec, controller.mealSlot))
                },
                onLogImmediate = { name, kcal, p, c, f ->
                    val quickOrigin = resolveFoodCaptureProvenanceOrigin(
                        subView = FoodCaptureSubView.QuickMacro,
                        voiceQueryActive = controller.quickPrefill != null,
                    )
                    controller.quickPrefill = null
                    commitPlate(
                        extraItems = listOf(
                            StagedIntakeItem.Food(
                                key = "food:quick_imm:${System.nanoTime()}",
                                label = name,
                                origin = quickOrigin,
                                quickKcal = kcal,
                                quickProteinG = p,
                                quickCarbsG = c,
                                quickFatG = f,
                            ),
                        ),
                    )
                },
            )
            FoodCaptureSubView.CoachDescribe -> if (coachEnabled) {
                FoodCoachPhotoSubView(
                    readsPhotos = controller.loaded.coachReadsPhotos,
                    onBack = { controller.subView = FoodCaptureSubView.Main },
                    onAddLines = { lines ->
                        val staged = lines.mapIndexed { idx, line ->
                            StagedIntakeItem.Food(
                                key = "food:coach:${line.item.id}:$idx:${System.nanoTime()}",
                                label = line.item.name,
                                item = line.item,
                                grams = line.grams.coerceIn(1.0, 5_000.0),
                                portionLabel = line.portionLabel,
                                origin = line.origin ?: "coach",
                            )
                        }
                        updateStaging(IntakeStagingReducer.stageAll(activeStaging, staged, effectiveTakenAtEpochSec, controller.mealSlot))
                        controller.subView = FoodCaptureSubView.Main
                    },
                )
            }
            FoodCaptureSubView.Main -> FoodLoggerMainColumn(
                controller = controller,
                selectedDate = selectedDate,
                dayKey = dayKey,
                zone = zone,
                effectiveTakenAtEpochSec = effectiveTakenAtEpochSec,
                formattedTime = formattedTime,
                showTopChrome = showTopChrome,
                imeVisible = imeVisible,
                coachEnabled = coachEnabled,
                voiceAvailable = voiceAvailable,
                activeStaging = activeStaging,
                onRequestClose = ::requestClose,
                onUpdateStaging = ::updateStaging,
                onExternalTakenAtChange = onExternalTakenAtChange,
                onStageSingle = ::stageSingleFood,
                onToggleVoice = {
                    if (controller.isListening) {
                        voiceInput.stop()
                        controller.isListening = false
                    } else if (voiceInput.isPermissionGranted()) {
                        controller.isListening = true
                        controller.voiceStatus = "Listening..."
                        voiceInput.start()
                    } else {
                        askAudioPermission.launch(voiceInput.requiredPermission)
                    }
                },
                onToggleFavourite = { item ->
                    val isFav = controller.loaded.favourites.any { it.id == item.id }
                    scope.launch {
                        withContext(Dispatchers.IO) { CoreFood.setFavourite(item, !isFav) }
                        controller.listRevision++
                    }
                },
                onDeleteOwnOrRecipe = { item ->
                    scope.launch {
                        val ok = withContext(Dispatchers.IO) {
                            if (item.source == "recipe") CoreFood.deleteRecipe(item.id) else CoreFood.deleteOwn(item.id)
                        }
                        if (ok) {
                            CoreReaderState.noteDataChanged()
                            controller.listRevision++
                        }
                    }
                },
                onDismissHabit = {
                    prefs.dismissHabit(dayKey)
                    controller.habitDismissed = true
                },
                onCommit = { commitPlate() },
            )
        }
    }
}

@Composable
private fun ColumnScope.FoodLoggerMainColumn(
    controller: FoodLoggerController,
    selectedDate: LocalDate,
    dayKey: String,
    zone: ZoneId,
    effectiveTakenAtEpochSec: Long,
    formattedTime: String,
    showTopChrome: Boolean,
    imeVisible: Boolean,
    coachEnabled: Boolean,
    voiceAvailable: Boolean,
    activeStaging: IntakeStagingState,
    onRequestClose: () -> Unit,
    onUpdateStaging: (IntakeStagingState) -> Unit,
    onExternalTakenAtChange: ((Long) -> Unit)?,
    onStageSingle: (CoreFood.Item, Double, String?, String) -> Unit,
    onToggleVoice: () -> Unit,
    onToggleFavourite: (CoreFood.Item) -> Unit,
    onDeleteOwnOrRecipe: (CoreFood.Item) -> Unit,
    onDismissHabit: () -> Unit,
    onCommit: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val searchFocusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val stagedFoods = remember(activeStaging.stagedItems) {
        activeStaging.stagedItems.filterIsInstance<StagedIntakeItem.Food>()
    }
    val plateSnapshot = remember(controller.loaded, stagedFoods, effectiveTakenAtEpochSec) {
        val ld = controller.loaded
        LivePlateTargetMath.compute(
            eatenKcal = ld.eatenKcal,
            eatenProteinG = ld.eatenProteinG,
            eatenCarbsG = ld.eatenCarbsG,
            eatenFatG = ld.eatenFatG,
            stagedFoods = stagedFoods,
            targetKcal = ld.targetKcal,
            targetProteinG = ld.targetProteinG,
            targetCarbsG = ld.targetCarbsG,
            targetFatG = ld.targetFatG,
            isTrainingDay = ld.isTrainingDay,
            activeBonusKcal = ld.activeBonusKcal,
            mealEpochSec = effectiveTakenAtEpochSec,
            plannedBedtimeEpochSec = ld.plannedBedtimeEpochSec,
        )
    }

    if (showTopChrome) {
        FoodLoggerTopChrome(
            dayKey = dayKey,
            formattedTime = formattedTime,
            mealSlot = controller.mealSlot,
            timeAdjustOpen = controller.timeAdjustOpen,
            discardConfirmOpen = controller.discardConfirmOpen,
            stagedCount = activeStaging.stagedItems.size,
            onToggleTime = { controller.timeAdjustOpen = !controller.timeAdjustOpen },
            onStepTime = { deltaSec ->
                val next = stepCaptureEpochSec(effectiveTakenAtEpochSec, deltaSec, selectedDate, zone)
                val (syncedEpoch, nextStaging) = applyCaptureTimestampEdit(activeStaging, next)
                controller.takenAtEpochSec = syncedEpoch
                onExternalTakenAtChange?.invoke(syncedEpoch)
                onUpdateStaging(nextStaging)
            },
            onResetNow = {
                val nowSec = resolveDefaultCaptureEpochSec(selectedDate, Instant.now(), zone)
                val (syncedEpoch, nextStaging) = applyCaptureTimestampEdit(activeStaging, nowSec)
                controller.takenAtEpochSec = syncedEpoch
                onExternalTakenAtChange?.invoke(syncedEpoch)
                onUpdateStaging(nextStaging)
            },
            onSelectMealSlot = { slot ->
                controller.mealSlot = slot
                onUpdateStaging(IntakeStagingReducer.updateMealSlot(activeStaging, slot))
            },
            onKeepEditing = { controller.discardConfirmOpen = false },
            onConfirmDiscard = {
                controller.discardConfirmOpen = false
                onUpdateStaging(IntakeStagingReducer.clear(activeStaging))
                onRequestClose()
            },
            onClose = onRequestClose,
        )
    }

    FoodLoggerSearchAndTabsHeader(
        query = controller.query,
        activeTab = controller.activeTab,
        voiceStatus = controller.voiceStatus,
        statusNotice = controller.statusNotice,
        focusRequester = searchFocusRequester,
        onQueryChange = {
            controller.query = it
            controller.voiceQueryActive = false
            if (it.isBlank()) controller.voicePreFillGrams = null
        },
        onClearQuery = {
            controller.query = ""
            controller.voiceQueryActive = false
            controller.voicePreFillGrams = null
        },
        onSelectTab = {
            controller.activeTab = it
            controller.expandedItemId = null
        },
    )

    FoodLoggerResultsList(
        controller = controller,
        activeStaging = activeStaging,
        onStageSingle = onStageSingle,
        onStageBatch = { batch, slot ->
            controller.discardConfirmOpen = false
            onUpdateStaging(IntakeStagingReducer.stageAll(activeStaging, batch, effectiveTakenAtEpochSec, slot ?: controller.mealSlot))
        },
        onToggleFavourite = onToggleFavourite,
        onDeleteOwnOrRecipe = onDeleteOwnOrRecipe,
        onDismissHabit = onDismissHabit,
        modifier = Modifier.weight(1f).fillMaxWidth(),
    )

    val inspectedPlateFood = stagedFoods.firstOrNull { it.key == controller.selectedPlateKey }
    if (inspectedPlateFood != null && inspectedPlateFood.item != null) {
        Box(
            modifier = Modifier
                .padding(horizontal = 14.dp, vertical = 4.dp)
                .then(
                    if (imeVisible) {
                        Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState())
                    } else {
                        Modifier
                    },
                ),
        ) {
            GooseFoodPortionStepper(
                itemKey = inspectedPlateFood.key,
                foodName = inspectedPlateFood.label,
                per100g = inspectedPlateFood.item.per100g,
                servingG = inspectedPlateFood.item.servingG,
                servingLabel = inspectedPlateFood.item.servingLabel,
                lastGrams = controller.loaded.recents.firstOrNull { it.first.id == inspectedPlateFood.item.id }?.second,
                initialGrams = inspectedPlateFood.grams,
                initialPortionLabel = inspectedPlateFood.portionLabel,
                primaryActionLabel = "Update Portion",
                onConfirmPortion = { nextG, nextLbl ->
                    onUpdateStaging(
                        IntakeStagingReducer.updateFoodItem(activeStaging, inspectedPlateFood.key) {
                            it.copy(grams = nextG, portionLabel = nextLbl)
                        },
                    )
                    controller.selectedPlateKey = null
                },
                onRemove = {
                    onUpdateStaging(IntakeStagingReducer.removeItem(activeStaging, inspectedPlateFood.key))
                    controller.selectedPlateKey = null
                },
            )
        }
    }

    val ctaLabel = remember(activeStaging.stagedItems, plateSnapshot.plateKcal) {
        val base = IntakeStagingReducer.formatPrimaryCtaLabel(activeStaging.stagedItems)
        if (stagedFoods.isNotEmpty() && plateSnapshot.plateKcal > 0.5) {
            "$base · ${plateSnapshot.plateKcal.roundToInt()} kcal"
        } else {
            base
        }
    }

    GooseFoodPlateDock(
        snapshot = plateSnapshot,
        stagedItems = activeStaging.stagedItems,
        selectedPlateKey = controller.selectedPlateKey,
        saveMealExpanded = controller.saveMealExpanded,
        saveMealName = controller.saveMealName,
        submitting = controller.submitting,
        primaryCtaLabel = ctaLabel,
        compactForIme = shouldCollapsePlateMetersForIme(imeVisible),
        onSelectPlateChip = { key ->
            controller.selectedPlateKey = if (controller.selectedPlateKey == key) null else key
        },
        onStepPlateCount = { key, delta ->
            onUpdateStaging(IntakeStagingReducer.stepItemCount(activeStaging, key, delta))
            if (activeStaging.stagedItems.none { it.key == controller.selectedPlateKey }) {
                controller.selectedPlateKey = null
            }
        },
        onRemovePlateItem = { key ->
            onUpdateStaging(IntakeStagingReducer.removeItem(activeStaging, key))
            if (controller.selectedPlateKey == key) controller.selectedPlateKey = null
        },
        onToggleSaveMeal = { controller.saveMealExpanded = !controller.saveMealExpanded },
        onSaveMealNameChange = { controller.saveMealName = it },
        onCommit = onCommit,
    )

    if (!imeVisible) {
        GooseHairlineDivider(color = tokens.borderHairline)
        FoodCaptureBottomModeRail(
            voiceAvailable = voiceAvailable,
            isListening = controller.isListening,
            coachEnabled = coachEnabled,
            onFocusSearch = {
                controller.subView = FoodCaptureSubView.Main
                runCatchingCancellable { searchFocusRequester.requestFocus() }
                keyboardController?.show()
            },
            onOpenBarcode = { controller.subView = FoodCaptureSubView.Barcode },
            onOpenLabelOcr = {
                controller.pendingLabelBarcode = null
                controller.subView = FoodCaptureSubView.LabelOcr
            },
            onToggleVoice = onToggleVoice,
            onOpenQuickKcal = {
                controller.quickPrefill = null
                controller.subView = FoodCaptureSubView.QuickMacro
            },
            onOpenCoachPhoto = { controller.subView = FoodCaptureSubView.CoachDescribe },
        )
    }
}

@Composable
private fun FoodLoggerTopChrome(
    dayKey: String,
    formattedTime: String,
    mealSlot: String?,
    timeAdjustOpen: Boolean,
    discardConfirmOpen: Boolean,
    stagedCount: Int,
    onToggleTime: () -> Unit,
    onStepTime: (Long) -> Unit,
    onResetNow: () -> Unit,
    onSelectMealSlot: (String?) -> Unit,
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
                Text(text = "LOG NUTRITION · $dayKey", style = GooseType.MonoLabel.copy(color = tokens.contentTertiary))
                Text(text = "USDA · BLS · Custom & Saved Meals", style = GooseType.TabularSmall.copy(color = tokens.contentPrimary))
            }
            PkSmallOptionChip(label = "$formattedTime ▾", selected = timeAdjustOpen, onClick = onToggleTime)
            Spacer(Modifier.width(6.dp))
            IconButton(onClick = onClose, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Rounded.Close, contentDescription = "Close", tint = tokens.contentSecondary)
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FOOD_LOGGER_MEAL_SLOTS.forEach { (wire, label) ->
                PkSmallOptionChip(label = label, selected = mealSlot == wire, onClick = { onSelectMealSlot(wire) })
            }
        }
        if (timeAdjustOpen) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PkSmallOptionChip("NOW", false, onResetNow, Modifier.weight(1f))
                PkSmallOptionChip("-1H", false, { onStepTime(-3_600L) }, Modifier.weight(1f))
                PkSmallOptionChip("-30M", false, { onStepTime(-1_800L) }, Modifier.weight(1f))
                PkSmallOptionChip("-15M", false, { onStepTime(-900L) }, Modifier.weight(1f))
                PkSmallOptionChip("+15M", false, { onStepTime(+900L) }, Modifier.weight(1f))
            }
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
private fun FoodLoggerSearchAndTabsHeader(
    query: String,
    activeTab: FoodFastTab,
    voiceStatus: String?,
    statusNotice: String?,
    focusRequester: FocusRequester,
    onQueryChange: (String) -> Unit,
    onClearQuery: () -> Unit,
    onSelectTab: (FoodFastTab) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            singleLine = true,
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, tint = tokens.contentTertiary) },
            trailingIcon = if (query.isNotEmpty()) {
                {
                    IconButton(onClick = onClearQuery) {
                        Icon(Icons.Rounded.Close, contentDescription = "Clear search", tint = tokens.contentSecondary)
                    }
                }
            } else null,
            placeholder = {
                Text(
                    text = "Search 11,842 USDA + 7,140 BLS foods, meals...",
                    style = GooseType.Body.copy(color = tokens.contentTertiary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            textStyle = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
            shape = GooseShapes.Control,
            colors = foodLoggerFieldColors(),
            modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
        )
        if (!voiceStatus.isNullOrBlank()) {
            Text(text = voiceStatus, style = GooseType.MonoCaption.copy(color = tokens.signalLabActive))
        }
        if (!statusNotice.isNullOrBlank()) {
            Text(text = statusNotice, style = GooseType.MonoCaption.copy(color = tokens.signalWarning))
        }
        if (query.isBlank()) {
            GooseUnderlineTabs(
                items = FoodFastTab.entries.map { it to it.label },
                selected = activeTab,
                onSelect = onSelectTab,
                backgroundColor = tokens.surfaceInstrument,
            )
        }
    }
}

@Composable
private fun FoodLoggerResultsList(
    controller: FoodLoggerController,
    activeStaging: IntakeStagingState,
    onStageSingle: (CoreFood.Item, Double, String?, String) -> Unit,
    onStageBatch: (List<StagedIntakeItem>, String?) -> Unit,
    onToggleFavourite: (CoreFood.Item) -> Unit,
    onDeleteOwnOrRecipe: (CoreFood.Item) -> Unit,
    onDismissHabit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val trimmed = controller.query.trim()
    val favIds = remember(controller.loaded.favourites) { controller.loaded.favourites.map { it.id }.toSet() }
    val recentGramsById = remember(controller.loaded.recents) { controller.loaded.recents.associate { it.first.id to it.second } }
    val catalogById = remember(controller.loaded) { controller.loaded.catalogById }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (trimmed.isNotEmpty()) {
            val combo = controller.searchCombo
            if (combo != null && combo.parts.isNotEmpty()) {
                item(key = "search_combo", contentType = "combo_card") {
                    val comboOrigin = if (controller.voiceQueryActive) "voice" else "search"
                    FoodComboSuggestionBanner(
                        combo = combo,
                        onStageCombo = {
                            onStageBatch(FoodPortionPresetResolver.stageComboParts(combo, comboOrigin), null)
                        },
                    )
                }
            }
            val combinedHits = controller.searchResults + controller.onlineResults
            if (combinedHits.isEmpty()) {
                item(key = "search_empty", contentType = "empty") {
                    GooseStatusStrip(
                        title = "No catalog matches for \"$trimmed\"",
                        detail = if (controller.onlineFailed) "Online lookup unavailable" else "Try Nutrition Label OCR or Quick Calories below",
                        dotColor = tokens.contentTertiary,
                    )
                }
            } else {
                itemsIndexed(
                    items = combinedHits,
                    key = { idx, it -> "hit_${it.id}_$idx" },
                    contentType = { _, _ -> "food_row" },
                ) { _, item ->
                    val itemOrigin = resolveFoodCaptureProvenanceOrigin(
                        subView = FoodCaptureSubView.Main,
                        voiceQueryActive = controller.voiceQueryActive,
                        isOnlineHit = item.source == "online",
                    )
                    val rememberedG = controller.voicePreFillGrams ?: recentGramsById[item.id] ?: item.servingG ?: 100.0
                    FoodCandidateRowWithInlineStepper(
                        item = item,
                        defaultGrams = rememberedG,
                        lastGrams = recentGramsById[item.id],
                        badge = item.source.uppercase(Locale.US),
                        isFavourite = item.id in favIds,
                        expanded = controller.expandedItemId == item.id,
                        onToggleExpand = {
                            controller.expandedItemId = if (controller.expandedItemId == item.id) null else item.id
                        },
                        onQuickAdd = { onStageSingle(item, rememberedG, item.servingLabel, itemOrigin) },
                        onConfirmStepper = { g, lbl ->
                            onStageSingle(item, g, lbl, itemOrigin)
                            controller.expandedItemId = null
                        },
                        onToggleFavourite = { onToggleFavourite(item) },
                        onDeleteCustom = null,
                    )
                }
            }
            return@LazyColumn
        }

        val habit = controller.loaded.habit
        if (habit != null && habit.entries.isNotEmpty() && !controller.habitDismissed) {
            item(key = "as_usual_habit", contentType = "habit_card") {
                FoodHabitBannerCard(
                    habit = habit,
                    onStageHabit = {
                        val batch = FoodPortionPresetResolver.stageHabitEntries(habit, catalogById)
                        onStageBatch(batch, habit.kind)
                    },
                    onDismiss = onDismissHabit,
                )
            }
        }

        when (controller.activeTab) {
            FoodFastTab.RECENTS -> {
                if (controller.loaded.recents.isEmpty()) {
                    item(key = "recents_empty") {
                        GooseStatusStrip(
                            title = "No recent foods yet",
                            detail = "Search USDA/BLS above or scan a barcode below",
                            dotColor = tokens.contentTertiary,
                        )
                    }
                } else {
                    itemsIndexed(
                        items = controller.loaded.recents,
                        key = { idx, pair -> "rec_${pair.first.id}_$idx" },
                        contentType = { _, _ -> "food_row" },
                    ) { _, (item, lastG) ->
                        val grams = lastG?.takeIf { it > 0.0 } ?: item.servingG ?: 100.0
                        FoodCandidateRowWithInlineStepper(
                            item = item,
                            defaultGrams = grams,
                            lastGrams = lastG,
                            badge = "RECENT",
                            isFavourite = item.id in favIds,
                            expanded = controller.expandedItemId == item.id,
                            onToggleExpand = {
                                controller.expandedItemId = if (controller.expandedItemId == item.id) null else item.id
                            },
                            onQuickAdd = { onStageSingle(item, grams, item.servingLabel, "search") },
                            onConfirmStepper = { g, lbl ->
                                onStageSingle(item, g, lbl, "search")
                                controller.expandedItemId = null
                            },
                            onToggleFavourite = { onToggleFavourite(item) },
                            onDeleteCustom = null,
                        )
                    }
                }
            }
            FoodFastTab.FREQUENT -> {
                if (controller.loaded.frequent.isEmpty()) {
                    item(key = "freq_empty") {
                        GooseStatusStrip(
                            title = "Building frequent staples",
                            detail = "Foods logged across multiple days rank automatically here",
                            dotColor = tokens.contentTertiary,
                        )
                    }
                } else {
                    itemsIndexed(
                        items = controller.loaded.frequent,
                        key = { idx, cand -> "freq_${cand.item.id}_$idx" },
                        contentType = { _, _ -> "food_row" },
                    ) { _, cand ->
                        FoodCandidateRowWithInlineStepper(
                            item = cand.item,
                            defaultGrams = cand.rememberedGrams,
                            lastGrams = cand.rememberedGrams,
                            badge = "${cand.timesLogged}× LOGGED",
                            isFavourite = cand.item.id in favIds,
                            expanded = controller.expandedItemId == cand.item.id,
                            onToggleExpand = {
                                controller.expandedItemId = if (controller.expandedItemId == cand.item.id) null else cand.item.id
                            },
                            onQuickAdd = { onStageSingle(cand.item, cand.rememberedGrams, cand.rememberedPortionLabel, "search") },
                            onConfirmStepper = { g, lbl ->
                                onStageSingle(cand.item, g, lbl, "search")
                                controller.expandedItemId = null
                            },
                            onToggleFavourite = { onToggleFavourite(cand.item) },
                            onDeleteCustom = null,
                        )
                    }
                }
            }
            FoodFastTab.FAVORITES -> {
                if (controller.loaded.favourites.isEmpty()) {
                    item(key = "fav_empty") {
                        GooseStatusStrip(
                            title = "No starred favorites yet",
                            detail = "Star any food row for 1-tap access",
                            dotColor = tokens.contentTertiary,
                        )
                    }
                } else {
                    itemsIndexed(
                        items = controller.loaded.favourites,
                        key = { idx, it -> "fav_${it.id}_$idx" },
                        contentType = { _, _ -> "food_row" },
                    ) { _, item ->
                        val grams = recentGramsById[item.id] ?: item.servingG ?: 100.0
                        FoodCandidateRowWithInlineStepper(
                            item = item,
                            defaultGrams = grams,
                            lastGrams = recentGramsById[item.id],
                            badge = "FAV",
                            isFavourite = true,
                            expanded = controller.expandedItemId == item.id,
                            onToggleExpand = {
                                controller.expandedItemId = if (controller.expandedItemId == item.id) null else item.id
                            },
                            onQuickAdd = { onStageSingle(item, grams, item.servingLabel, "search") },
                            onConfirmStepper = { g, lbl ->
                                onStageSingle(item, g, lbl, "search")
                                controller.expandedItemId = null
                            },
                            onToggleFavourite = { onToggleFavourite(item) },
                            onDeleteCustom = null,
                        )
                    }
                }
            }
            FoodFastTab.SAVED_MEALS -> {
                if (controller.loaded.yesterdayMeals.isNotEmpty()) {
                    item(key = "yday_hdr") {
                        Text("YESTERDAY'S MEALS", style = GooseType.MonoLabel.copy(color = tokens.contentTertiary))
                    }
                    itemsIndexed(
                        items = controller.loaded.yesterdayMeals,
                        key = { idx, m -> "yday_${m.kind}_${m.start}_$idx" },
                        contentType = { _, _ -> "yesterday_meal" },
                    ) { _, meal ->
                        YesterdayMealCopyCard(
                            meal = meal,
                            onStageMeal = {
                                val batch = FoodPortionPresetResolver.stageMealEntries(meal, catalogById, origin = "copy")
                                onStageBatch(batch, meal.kind)
                            },
                        )
                    }
                }
                val savedAndCustom = controller.loaded.savedMeals + controller.loaded.customFoods
                if (savedAndCustom.isEmpty() && controller.loaded.yesterdayMeals.isEmpty()) {
                    item(key = "saved_empty") {
                        GooseStatusStrip(
                            title = "No saved meals or custom foods yet",
                            detail = "Stage items onto the Plate and select SAVE AS MEAL",
                            dotColor = tokens.contentTertiary,
                        )
                    }
                } else if (savedAndCustom.isNotEmpty()) {
                    item(key = "saved_hdr") {
                        Text("SAVED MEALS & CUSTOM FOODS", style = GooseType.MonoLabel.copy(color = tokens.contentTertiary))
                    }
                    itemsIndexed(
                        items = savedAndCustom,
                        key = { idx, it -> "own_${it.id}_$idx" },
                        contentType = { _, _ -> "food_row" },
                    ) { _, item ->
                        val grams = recentGramsById[item.id] ?: item.servingG ?: 100.0
                        val rowOrigin = if (item.source == "recipe") "recipe" else "search"
                        FoodCandidateRowWithInlineStepper(
                            item = item,
                            defaultGrams = grams,
                            lastGrams = recentGramsById[item.id],
                            badge = if (item.source == "recipe") "MEAL" else "CUSTOM",
                            isFavourite = item.id in favIds,
                            expanded = controller.expandedItemId == item.id,
                            onToggleExpand = {
                                controller.expandedItemId = if (controller.expandedItemId == item.id) null else item.id
                            },
                            onQuickAdd = { onStageSingle(item, grams, item.servingLabel, rowOrigin) },
                            onConfirmStepper = { g, lbl ->
                                onStageSingle(item, g, lbl, rowOrigin)
                                controller.expandedItemId = null
                            },
                            onToggleFavourite = { onToggleFavourite(item) },
                            onDeleteCustom = { onDeleteOwnOrRecipe(item) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FoodCandidateRowWithInlineStepper(
    item: CoreFood.Item,
    defaultGrams: Double,
    lastGrams: Double?,
    badge: String,
    isFavourite: Boolean,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onQuickAdd: () -> Unit,
    onConfirmStepper: (Double, String?) -> Unit,
    onToggleFavourite: () -> Unit,
    onDeleteCustom: (() -> Unit)?,
) {
    val tokens = GooseTheme.tokens
    val scaled = remember(item.per100g, defaultGrams) { item.scaled(defaultGrams) }
    val kcal = (scaled["energy_kcal"] ?: 0.0).roundToInt()
    val p = (scaled["protein_g"] ?: 0.0).roundToInt()
    val portionTag = item.servingLabel?.takeIf { defaultGrams == item.servingG }
        ?: "${formatCompactDecimal(defaultGrams, 0)}g"

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(GooseShapes.Card)
                .background(if (expanded) tokens.surfaceElevated else tokens.surfaceSlab)
                .border(0.5.dp, if (expanded) tokens.contentPrimary else tokens.borderHairline, GooseShapes.Card)
                .goosePressable(pressedScale = 0.99f, role = Role.Button, onClick = onToggleExpand)
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.name,
                    style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "$portionTag · $kcal kcal · ${p}g P · $badge",
                    style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = onToggleFavourite, modifier = Modifier.size(32.dp)) {
                Icon(
                    imageVector = if (isFavourite) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                    contentDescription = "Favorite",
                    tint = if (isFavourite) tokens.signalRecoveryMid else tokens.contentTertiary,
                    modifier = Modifier.size(16.dp),
                )
            }
            if (onDeleteCustom != null) {
                IconButton(onClick = onDeleteCustom, modifier = Modifier.size(32.dp)) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = "Delete",
                        tint = tokens.contentTertiary,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            Box(
                modifier = Modifier
                    .heightIn(min = 34.dp)
                    .clip(GooseShapes.Control)
                    .background(tokens.surfaceActionPrimary)
                    .goosePressable(pressedScale = 0.94f, role = Role.Button, onClick = onQuickAdd)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Add, contentDescription = "Stage on Plate", tint = tokens.contentOnActionPrimary, modifier = Modifier.size(16.dp))
            }
        }
        if (expanded) {
            GooseFoodPortionStepper(
                itemKey = item.id,
                foodName = item.name,
                per100g = item.per100g,
                servingG = item.servingG,
                servingLabel = item.servingLabel,
                lastGrams = lastGrams,
                initialGrams = defaultGrams,
                initialPortionLabel = item.servingLabel,
                primaryActionLabel = "Stage on Plate",
                onConfirmPortion = onConfirmStepper,
            )
        }
    }
}

@Composable
private fun FoodHabitBannerCard(
    habit: CoreFood.Habit,
    onStageHabit: () -> Unit,
    onDismiss: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val totalKcal = habit.entries.sumOf { it.totals["energy_kcal"] ?: 0.0 }.roundToInt()
    val totalP = habit.entries.sumOf { it.totals["protein_g"] ?: 0.0 }.roundToInt()
    val names = habit.entries.joinToString(" + ") { it.name }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.signalLabActive.copy(alpha = 0.5f), GooseShapes.Card)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "AS USUAL · ${habit.days} OF 7D · ${habit.kind.uppercase(Locale.US)}",
                style = GooseType.MonoLabel.copy(color = tokens.signalLabActive),
            )
            Text(
                text = "HIDE",
                style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                modifier = Modifier.goosePressable(pressedScale = 0.95f, role = Role.Button, onClick = onDismiss),
            )
        }
        Text(text = names, style = GooseType.TabularSmall.copy(color = tokens.contentPrimary), maxLines = 2, overflow = TextOverflow.Ellipsis)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = "${habit.entries.size} items · $totalKcal kcal · ${totalP}g P", style = GooseType.MonoCaption.copy(color = tokens.contentSecondary))
            PkSmallOptionChip(label = "+ STAGE ALL", selected = true, onClick = onStageHabit)
        }
    }
}

@Composable
private fun FoodComboSuggestionBanner(
    combo: CoreFood.ComboSuggestion,
    onStageCombo: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderDockActive, GooseShapes.Card)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = "COMBO SPLIT (${combo.parts.size} ITEMS)", style = GooseType.MonoLabel.copy(color = tokens.signalLabActive))
            Text(text = combo.label, style = GooseType.TabularSmall.copy(color = tokens.contentPrimary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        PkSmallOptionChip(label = "+ STAGE COMBO", selected = true, onClick = onStageCombo)
    }
}

@Composable
private fun YesterdayMealCopyCard(
    meal: CoreFood.Meal,
    onStageMeal: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val kcal = (meal.totals["energy_kcal"] ?: meal.entries.sumOf { it.totals["energy_kcal"] ?: 0.0 }).roundToInt()
    val p = (meal.totals["protein_g"] ?: meal.entries.sumOf { it.totals["protein_g"] ?: 0.0 }).roundToInt()
    val summary = meal.entries.joinToString(", ") { it.name }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderHairline, GooseShapes.Card)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = "${meal.kind.uppercase(Locale.US)} · $kcal KCAL · ${p}g P", style = GooseType.MonoLabel.copy(color = tokens.contentSecondary))
            Text(text = summary, style = GooseType.Caption.copy(color = tokens.contentTertiary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        PkSmallOptionChip(label = "+ PLATE", selected = false, onClick = onStageMeal)
    }
}

@Composable
private fun FoodCaptureBottomModeRail(
    voiceAvailable: Boolean,
    isListening: Boolean,
    coachEnabled: Boolean,
    onFocusSearch: () -> Unit,
    onOpenBarcode: () -> Unit,
    onOpenLabelOcr: () -> Unit,
    onToggleVoice: () -> Unit,
    onOpenQuickKcal: () -> Unit,
    onOpenCoachPhoto: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.fillMaxWidth().background(tokens.surfaceInstrument).padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        CaptureModePill(Icons.Rounded.Search, "SEARCH", true, onFocusSearch, Modifier.weight(1f))
        CaptureModePill(Icons.Rounded.QrCodeScanner, "BARCODE", false, onOpenBarcode, Modifier.weight(1f))
        CaptureModePill(Icons.Rounded.CameraAlt, "LABEL", false, onOpenLabelOcr, Modifier.weight(1f))
        if (voiceAvailable) {
            CaptureModePill(
                icon = if (isListening) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                label = if (isListening) "STOP" else "VOICE",
                active = isListening,
                onClick = onToggleVoice,
                modifier = Modifier.weight(1f),
            )
        }
        CaptureModePill(Icons.Rounded.Bolt, "QUICK", false, onOpenQuickKcal, Modifier.weight(1f))
        if (coachEnabled) {
            CaptureModePill(Icons.Rounded.CameraAlt, "PHOTO", false, onOpenCoachPhoto, Modifier.weight(1f))
        }
    }
}

@Composable
private fun CaptureModePill(
    icon: ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = modifier
            .clip(GooseShapes.Control)
            .background(if (active) tokens.surfaceElevated else tokens.surfaceSlab)
            .border(0.5.dp, if (active) tokens.contentPrimary else tokens.borderHairline, GooseShapes.Control)
            .goosePressable(pressedScale = 0.95f, role = Role.Button, onClick = onClick)
            .padding(vertical = 6.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Icon(icon, contentDescription = label, tint = if (active) tokens.contentPrimary else tokens.contentSecondary, modifier = Modifier.size(16.dp))
        Text(text = label, style = GooseType.MonoLabel.copy(color = if (active) tokens.contentPrimary else tokens.contentSecondary), maxLines = 1)
    }
}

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
    val base = if (existingBase != null &&
        existingBase.dayKey == dayKey &&
        existingBase.coreRevision == coreRevision
    ) {
        existingBase
    } else {
        loadDayBase().also { controller.dayBaseCache = it }
    }
    val catalog = loadCatalog()
    val savedMeals = catalog.ownAll.filter { it.source == "recipe" }
    val customFoods = catalog.ownAll.filter { it.source != "recipe" }
    val frequent = FrequentFoodRanker.rank(
        base.history14d,
        catalog.recents,
        catalog.favourites + catalog.ownAll,
        maxResults = 30,
    )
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

private fun loadFoodLoggerCatalogBundleOffMain(context: Context): FoodLoggerCatalogBundle {
    runCatchingCancellable { CoreRead.open(context) }
    runCatchingCancellable { CoreFood.prepare() }
    val recents = runCatchingCancellable { CoreFood.recents() }.getOrDefault(emptyList()).distinctBy { it.first.id }
    val favourites = runCatchingCancellable { CoreFood.favourites() }.getOrDefault(emptyList()).distinctBy { it.id }
    val ownAll = runCatchingCancellable { CoreFood.own() }.getOrDefault(emptyList()).distinctBy { it.id }
    return FoodLoggerCatalogBundle(recents = recents, favourites = favourites, ownAll = ownAll)
}

private suspend fun loadFoodLoggerDayBaseOffMain(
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
        runCatchingCancellable { CoreFood.day(selectedDate.minusDays(offset.toLong()).toString())?.meals?.flatMap { it.entries } }
            .getOrNull().orEmpty()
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
