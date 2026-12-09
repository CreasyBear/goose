package com.noop.ui.nutrition

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.BiohackStoreProvider
import com.noop.core.CoreFood
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.food.FoodDataPrefs
import com.noop.food.FoodVoiceIntent
import com.noop.food.FoodVoiceParser
import com.noop.prefs.NoopPrefs
import com.noop.ui.CoachVoiceInput
import com.noop.ui.biohack.CoreFoodIntakeBackend
import com.noop.ui.biohack.IntakeCommitExecutor
import com.noop.ui.biohack.IntakeStagingPersistence
import com.noop.ui.biohack.IntakeStagingReducer
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseSearchField
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.biohack.IntakeStagingState
import com.noop.ui.today.LivePlateTargetMath
import com.noop.ui.RegisterGooseLandscapeBlocker
import com.noop.ui.biohack.StagedIntakeItem
import com.noop.ui.today.resolveDefaultCaptureEpochSec
import com.noop.ui.today.resolveEffectiveCaptureEpochSec
import com.noop.ui.today.stepCaptureEpochSec
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val FOOD_LOGGER_MEAL_SLOTS: List<Pair<String?, String>> = listOf(
    null to "Auto",
    "breakfast" to "Breakfast",
    "lunch" to "Lunch",
    "dinner" to "Dinner",
    "snack" to "Snack",
)

private enum class FoodCaptureRailMode(val label: String) {
    SEARCH("Search"),
    BARCODE("Barcode"),
    LABEL("Label"),
    VOICE("Voice"),
    QUICK("Quick"),
    PHOTO("Photo"),
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FoodLoggerScreen(
    selectedDate: LocalDate,
    onDismiss: () -> Unit,
    onCommitted: (UndoableCommitReceipt) -> Unit,
    zone: ZoneId = ZoneId.systemDefault(),
    initialSubView: FoodCaptureSubView = FoodCaptureSubView.Main,
    initialMealSlot: String? = null,
    initialAtEpochSec: Long? = null,
    initialVoiceStart: Boolean = false,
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
    val dates = BindNutritionClock()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val searchFocusRequester = remember { FocusRequester() }
    val prefs = remember(context) { FoodDataPrefs(context) }
    val coachEnabled = remember(context) { NoopPrefs.coachEnabled(context) }
    val dayKey = remember(selectedDate) { selectedDate.toString() }
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()

    val defaultEpoch = remember(selectedDate, initialAtEpochSec, zone) {
        initialAtEpochSec ?: resolveDefaultCaptureEpochSec(selectedDate, Instant.now(), zone, logical = false)
    }
    val controller = externalController ?: rememberSaveable(
        dayKey,
        saver = FoodLoggerController.saver(defaultEpoch, prefs.isHabitDismissed(dayKey)),
    ) {
        FoodLoggerController(initialSubView, initialMealSlot, defaultEpoch, prefs.isHabitDismissed(dayKey))
    }

    var localStagingState by rememberSaveable(dayKey, stateSaver = IntakeStagingPersistence.Saver) {
        mutableStateOf<IntakeStagingState>(IntakeStagingState.Empty)
    }
    val activeStagingState = sharedStagingState ?: localStagingState
    fun updateStaging(next: IntakeStagingState) {
        if (onSharedStagingChange != null) onSharedStagingChange(next) else localStagingState = next
    }
    val stagedItems = activeStagingState.stagedItems
    val stagedFoods = remember(stagedItems) { stagedItems.filterIsInstance<StagedIntakeItem.Food>() }
    val effectiveTakenAtSec = resolveEffectiveCaptureEpochSec(
        stagingState = activeStagingState,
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
        } else controller.voiceStatus = "Microphone permission required"
    }

    fun startVoiceInput() {
        if (!voiceAvailable) {
            controller.voiceStatus = "Voice input unavailable"
            return
        }
        if (controller.isListening) {
            voiceInput.stop()
            controller.isListening = false
            controller.voiceStatus = null
        } else if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            controller.isListening = true
            controller.voiceStatus = "Listening..."
            voiceInput.start()
        } else {
            askAudioPermission.launch(voiceInput.requiredPermission)
        }
    }

    var pendingVoiceStart by rememberSaveable(dayKey, initialVoiceStart) { mutableStateOf(initialVoiceStart) }
    LaunchedEffect(pendingVoiceStart, voiceAvailable) {
        if (pendingVoiceStart) {
            pendingVoiceStart = false
            if (!controller.isListening) startVoiceInput()
        }
    }

    DisposableEffect(lifecycleOwner, voiceInput, controller) {
        val observer = LifecycleEventObserver { _, event ->
            stopVoiceInputOnLifecycleStop(event, controller.isListening, { voiceInput.stop() }, { controller.isListening = false })
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            voiceInput.destroy()
        }
    }

    LaunchedEffect(openScannerNonce) {
        consumeScannerNonceIfPending(openScannerNonce, { controller.subView = FoodCaptureSubView.Barcode }, onConsumeScannerNonce)
    }

    LaunchedEffect(dayKey, coreRevision, controller.listRevision) {
        controller.loaded = resolveFoodLoggerSnapshot(
            controller = controller, dayKey = dayKey, coreRevision = coreRevision, listRevision = controller.listRevision,
            loadDayBase = { withContext(Dispatchers.IO) { loadFoodLoggerDayBaseOffMain(context, selectedDate, dayKey, coreRevision, zone, coachEnabled) } },
            loadCatalog = { withContext(Dispatchers.IO) { loadFoodLoggerCatalogBundleOffMain(context) } },
        )
    }

    LaunchedEffect(controller.query, controller.loaded.prepared) {
        val q = controller.query.trim()
        if (q.isEmpty()) {
            controller.searchResults = emptyList()
            controller.searchCombo = null
            controller.onlineResults = emptyList()
            controller.onlineFailed = false
            return@LaunchedEffect
        }
        delay(120L)
        val local = withContext(Dispatchers.IO) {
            runCatchingCancellable { CoreFood.searchWithCombo(q, limit = 40) }.getOrDefault(CoreFood.SearchResult(emptyList(), null))
        }
        controller.searchResults = local.items.distinctBy { it.id }
        controller.searchCombo = local.combo
        controller.onlineResults = emptyList()
        controller.onlineFailed = false
        if (prefs.mode == FoodDataPrefs.ONLINE && q.length >= 3) {
            delay(500L)
            val remote = withContext(Dispatchers.IO) { CoreFood.onlineSearch(q, prefs.countries, Locale.getDefault().language) }
            if (remote == null) controller.onlineFailed = true else {
                val localIds = local.items.map { it.id }.toSet()
                controller.onlineResults = remote.filter { it.id !in localIds }.distinctBy { it.id }
            }
        }
    }

    fun stageFoodItem(item: CoreFood.Item, grams: Double? = null, portionLabel: String? = null, origin: String? = null) {
        val defaultGrams = (grams ?: controller.voicePreFillGrams ?: item.servingG?.takeIf { it > 0.0 } ?: 100.0).coerceIn(1.0, 5_000.0)
        val effOrigin = origin ?: resolveFoodCaptureProvenanceOrigin(controller.subView, controller.voiceQueryActive, item.source == "online")
        val key = "food:plate:${item.id}:$effOrigin"
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        controller.discardConfirmOpen = false
        controller.statusNotice = null
        val existing = stagedFoods.firstOrNull { it.key == key }
        if (existing != null) {
            updateStaging(IntakeStagingReducer.stepItemCount(activeStagingState, key, +1))
        } else {
            val staged = StagedIntakeItem.Food(
                key = key, label = item.name, item = item, grams = defaultGrams,
                portionLabel = portionLabel ?: item.servingLabel, origin = effOrigin,
            )
            updateStaging(IntakeStagingReducer.stageAll(activeStagingState, listOf(staged), effectiveTakenAtSec, controller.mealSlot))
        }
        controller.expandedItemId = null
        controller.voicePreFillGrams = null
    }

    fun requestLeave() {
        if (controller.subView != FoodCaptureSubView.Main) controller.subView = FoodCaptureSubView.Main
        else if (showTopChrome && stagedItems.isNotEmpty()) controller.discardConfirmOpen = true
        else if (!controller.submitting) onDismiss()
    }

    BackHandler(enabled = showTopChrome || controller.subView != FoodCaptureSubView.Main) { requestLeave() }

    when (controller.subView) {
        FoodCaptureSubView.Barcode -> {
            FoodBarcodeCaptureSubView(
                prefs = prefs, onBack = { controller.subView = FoodCaptureSubView.Main },
                onFound = { item -> stageFoodItem(item, origin = "barcode"); controller.subView = FoodCaptureSubView.Main },
                onOpenLabelOcr = { code -> controller.pendingLabelBarcode = code; controller.subView = FoodCaptureSubView.LabelOcr },
            )
            return
        }
        FoodCaptureSubView.LabelOcr -> {
            FoodLabelOcrSubView(
                barcode = controller.pendingLabelBarcode, onBack = { controller.subView = FoodCaptureSubView.Main },
                onSaved = { item -> controller.listRevision++; stageFoodItem(item, origin = "label"); controller.subView = FoodCaptureSubView.Main },
            )
            return
        }
        FoodCaptureSubView.QuickMacro -> {
            FoodQuickMacroSubView(
                prefill = controller.quickPrefill, onBack = { controller.subView = FoodCaptureSubView.Main },
                onStageQuick = { name, kcal, p, c, f ->
                    val origin = resolveFoodCaptureProvenanceOrigin(FoodCaptureSubView.QuickMacro, controller.voiceQueryActive)
                    val staged = StagedIntakeItem.Food(
                        key = "quick:${System.currentTimeMillis()}", label = name, origin = origin,
                        quickKcal = kcal, quickProteinG = p, quickCarbsG = c, quickFatG = f,
                    )
                    updateStaging(IntakeStagingReducer.stageAll(activeStagingState, listOf(staged), effectiveTakenAtSec, controller.mealSlot))
                    controller.quickPrefill = null; controller.subView = FoodCaptureSubView.Main
                },
            )
            return
        }
        FoodCaptureSubView.CoachDescribe -> {
            FoodCoachPhotoSubView(
                readsPhotos = controller.loaded.coachReadsPhotos, onBack = { controller.subView = FoodCaptureSubView.Main },
                onAddLines = { lines ->
                    val batch = lines.map { line ->
                        StagedIntakeItem.Food(
                            key = "food:plate:${line.item.id}:coach", label = line.item.name, item = line.item, grams = line.grams,
                            portionLabel = line.portionLabel, origin = if (controller.loaded.coachReadsPhotos) "photo" else "coach",
                        )
                    }
                    updateStaging(IntakeStagingReducer.stageAll(activeStagingState, batch, effectiveTakenAtSec, controller.mealSlot))
                    controller.subView = FoodCaptureSubView.Main
                },
            )
            return
        }
        FoodCaptureSubView.Main -> Unit
    }

    val imeVisible = WindowInsets.isImeVisible
    val plateSnapshot = remember(controller.loaded, stagedFoods, effectiveTakenAtSec) {
        LivePlateTargetMath.compute(
            eatenKcal = controller.loaded.eatenKcal, eatenProteinG = controller.loaded.eatenProteinG,
            eatenCarbsG = controller.loaded.eatenCarbsG, eatenFatG = controller.loaded.eatenFatG,
            stagedFoods = stagedFoods,
            targetKcal = controller.loaded.targetKcal, targetProteinG = controller.loaded.targetProteinG,
            targetCarbsG = controller.loaded.targetCarbsG, targetFatG = controller.loaded.targetFatG,
            isTrainingDay = controller.loaded.isTrainingDay, activeBonusKcal = controller.loaded.activeBonusKcal,
            mealEpochSec = effectiveTakenAtSec, plannedBedtimeEpochSec = controller.loaded.plannedBedtimeEpochSec,
        )
    }

    val rootChromeMod = if (showTopChrome) { Modifier.statusBarsPadding().navigationBarsPadding().imePadding() } else Modifier

    Column(modifier = Modifier.fillMaxSize().background(tokens.surfaceCanvas).then(rootChromeMod)) {
        if (showTopChrome) {
            val clockText = dates.time(effectiveTakenAtSec, zone)
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
                horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically,
            ) {
                GooseTextDoor("Close", onClick = ::requestLeave)
                Text("Log food · $clockText", style = GooseType.Caption.copy(color = tokens.contentPrimary))
                Row(horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    GooseTextDoor("-15m", onClick = {
                        val next = stepCaptureEpochSec(effectiveTakenAtSec, -900L, selectedDate, zone, logical = false)
                        controller.takenAtEpochSec = next; onExternalTakenAtChange?.invoke(next)
                    })
                    GooseTextDoor("+15m", onClick = {
                        val next = stepCaptureEpochSec(effectiveTakenAtSec, +900L, selectedDate, zone, logical = false)
                        controller.takenAtEpochSec = next; onExternalTakenAtChange?.invoke(next)
                    })
                }
            }
            GooseUnderlineTabs(items = FOOD_LOGGER_MEAL_SLOTS, selected = controller.mealSlot, onSelect = { controller.mealSlot = it })
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8),
        ) {
            GooseSearchField(
                query = controller.query,
                onQueryChange = { controller.query = it; controller.voiceQueryActive = false },
                placeholder = "Search foods",
                modifier = Modifier.weight(1f).focusRequester(searchFocusRequester),
            )
            if (voiceAvailable) {
                IconButton(onClick = { startVoiceInput() }) {
                    Icon(
                        imageVector = if (controller.isListening) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                        contentDescription = if (controller.isListening) "Stop voice input" else "Voice input",
                        tint = if (controller.isListening) tokens.signalStrain else tokens.contentSecondary,
                    )
                }
            }
        }

        if (controller.query.isBlank()) {
            GooseUnderlineTabs(items = FoodFastTab.entries.map { it to it.label }, selected = controller.activeTab, onSelect = { controller.activeTab = it })
        }

        controller.voiceStatus?.let { msg -> GooseStatusStrip(title = msg, dotColor = tokens.signalStrain) }
        controller.statusNotice?.let { msg -> GooseStatusStrip(title = msg, dotColor = tokens.signalWarning) }

        FoodLoggerCatalogList(
            controller = controller, effectiveTakenAtSec = effectiveTakenAtSec,
            activeStagingState = activeStagingState, stagedItems = stagedItems,
            onUpdateStaging = ::updateStaging, onStageFoodItem = ::stageFoodItem,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )

        if (showTopChrome || stagedItems.isEmpty()) {
            FoodPlateSummaryView(
                snapshot = plateSnapshot, stagedItems = stagedItems, selectedPlateKey = controller.selectedPlateKey,
                saveMealExpanded = controller.saveMealExpanded, saveMealName = controller.saveMealName,
                submitting = controller.submitting, primaryCtaLabel = "Log meal (${stagedItems.size})",
                onSelectPlateChip = { key -> controller.selectedPlateKey = if (controller.selectedPlateKey == key) null else key },
                onStepPlateCount = { key, delta -> updateStaging(IntakeStagingReducer.stepItemCount(activeStagingState, key, delta)) },
                onRemovePlateItem = { key -> updateStaging(IntakeStagingReducer.removeItem(activeStagingState, key)) },
                onToggleSaveMeal = { controller.saveMealExpanded = !controller.saveMealExpanded },
                onSaveMealNameChange = { controller.saveMealName = it },
                compactForIme = shouldCollapsePlateMetersForIme(imeVisible),
                onCommit = {
                    if (controller.submitting || stagedItems.isEmpty()) return@FoodPlateSummaryView
                    controller.submitting = true
                    scope.launch {
                        val receipt = withContext(Dispatchers.IO) {
                            try {
                                val prepared = prepareStagedItemsForCommitOffMain(context, stagedItems, prefs, coachEnabled)
                                val committed = IntakeCommitExecutor.commit(
                                    items = prepared, takenAtEpochSec = effectiveTakenAtSec, dayKey = dayKey, mealSlot = controller.mealSlot,
                                    biohackStore = BiohackStoreProvider.get(context), foodBackend = CoreFoodIntakeBackend(context.applicationContext), zone = zone,
                                )
                                val mealName = controller.saveMealName.trim()
                                if (controller.saveMealExpanded && mealName.isNotEmpty() && committed.insertedFoodIds.isNotEmpty()) {
                                    runCatchingCancellable { CoreFood.makeRecipe(mealName, committed.insertedFoodIds, 1.0) }
                                }
                                committed
                            } catch (_: Exception) { null }
                        }
                        controller.submitting = false
                        if (receipt != null) {
                            CoreReaderState.noteDataChanged(); updateStaging(IntakeStagingState.Empty); onCommitted(receipt)
                        } else controller.statusNotice = "Could not save meal. Try again."
                    }
                },
            )
        }

        if (!imeVisible) {
            val railTabs = buildList {
                add(FoodCaptureRailMode.SEARCH to FoodCaptureRailMode.SEARCH.label)
                add(FoodCaptureRailMode.BARCODE to FoodCaptureRailMode.BARCODE.label)
                add(FoodCaptureRailMode.LABEL to FoodCaptureRailMode.LABEL.label)
                if (voiceAvailable) add(FoodCaptureRailMode.VOICE to FoodCaptureRailMode.VOICE.label)
                add(FoodCaptureRailMode.QUICK to FoodCaptureRailMode.QUICK.label)
                if (coachEnabled) add(FoodCaptureRailMode.PHOTO to FoodCaptureRailMode.PHOTO.label)
            }
            GooseUnderlineTabs(
                items = railTabs, selected = FoodCaptureRailMode.SEARCH,
                onSelect = { mode ->
                    when (mode) {
                        FoodCaptureRailMode.SEARCH -> runCatchingCancellable { searchFocusRequester.requestFocus(); keyboardController?.show() }
                        FoodCaptureRailMode.BARCODE -> controller.subView = FoodCaptureSubView.Barcode
                        FoodCaptureRailMode.LABEL -> controller.subView = FoodCaptureSubView.LabelOcr
                        FoodCaptureRailMode.VOICE -> startVoiceInput()
                        FoodCaptureRailMode.QUICK -> controller.subView = FoodCaptureSubView.QuickMacro
                        FoodCaptureRailMode.PHOTO -> controller.subView = FoodCaptureSubView.CoachDescribe
                    }
                },
                modifier = Modifier.navigationBarsPadding(),
            )
        }
    }

    if (controller.discardConfirmOpen) {
        GooseConfirmDialog(
            onDismissRequest = { controller.discardConfirmOpen = false },
            title = { Text("Discard staged meal?", style = GooseType.CardTitle) },
            text = { Text("Discard ${stagedItems.size} staged ${if (stagedItems.size == 1) "item" else "items"} without logging?", style = GooseType.Body) },
            confirmButton = {
                GooseTextDoor("Discard", onClick = {
                    controller.discardConfirmOpen = false; updateStaging(IntakeStagingState.Empty); onDismiss()
                })
            },
            dismissButton = { GooseTextDoor("Keep editing", onClick = { controller.discardConfirmOpen = false }) },
        )
    }
}
