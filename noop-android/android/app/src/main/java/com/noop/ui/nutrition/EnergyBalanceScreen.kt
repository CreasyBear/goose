package com.noop.ui.nutrition

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Tune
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
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.PendingFoodWrite
import com.noop.biohack.PkFoodSyncEngine
import com.noop.core.CoreBody
import com.noop.core.CoreDietPlan
import com.noop.core.CoreEnergyPlan
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.DayKey
import com.noop.core.runCatchingCancellable
import com.noop.ingest.FoodHealthConnect
import com.noop.prefs.NoopPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.biohack.CoreFoodIntakeBackend
import com.noop.ui.biohack.IntakeCommitExecutor
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.biohack.journalReason
import com.noop.ui.biohack.resolveActiveDayUndoReceipt
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseOdometer
import com.noop.ui.designsystem.GoosePageHeader
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.designsystem.gooseDockClearance
import com.noop.ui.designsystem.field.PulseDock
import com.noop.ui.designsystem.field.ThermalFluxField
import com.noop.core.CoreEnergyDetail
import kotlin.math.roundToLong
import com.noop.ui.goose.DatasetKey
import com.noop.ui.today.DayClockProfile
import com.noop.ui.today.PreparedUnifiedDayProfile
import com.noop.ui.today.UnifiedDayLens
import kotlin.math.roundToInt
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val ACTIVITY_LEVELS = listOf(
    "sedentary" to "Sedentary",
    "light" to "Light",
    "moderate" to "Moderate",
    "high" to "High",
    "veryHigh" to "Very high",
)

private suspend fun copyMealEntriesToDay(
    context: Context,
    entryIds: List<String>,
    targetDay: String,
    zone: ZoneId,
): Pair<Boolean, Boolean> = withContext(Dispatchers.IO) {
    CoreRead.open(context)
    val store = BiohackStoreProvider.get(context)
    var ok = false
    val rec = runCatchingCancellable {
        PendingFoodWrite.track(store, listOf(targetDay)) {
            val rows = CoreFood.copy(entryIds, listOf(targetDay))
            if (rows.isNotEmpty()) {
                ok = true
                FoodHealthConnect.wrote(context, rows)
                PkFoodSyncEngine.reconcileDay(targetDay, store, zone) {
                    CoreFood.day(targetDay)?.meals?.flatMap { it.entries }
                }
            }
        }
    }.isSuccess
    ok to rec
}

@Composable
internal fun EnergyBalanceScreen(
    viewModel: AppViewModel,
    selectedDate: LocalDate = LocalDate.now(),
    initialSegment: FoodEnergySegment = FoodEnergySegment.LOG,
    onBack: () -> Unit,
    onSegmentChanged: ((FoodEnergySegment) -> Unit)? = null,
    planTabContent: (@Composable (dayKey: String, onMutated: () -> Unit) -> Unit)? = null,
    unifiedDayProfileSlot: (@Composable (FoodEnergySnapshot, PreparedUnifiedDayProfile) -> Unit)? = null,
    zone: ZoneId = ZoneId.systemDefault(),
    asTab: Boolean = false,
    reselectSignal: Int = 0,
) {
    val effectiveProfileSlot: @Composable (FoodEnergySnapshot, PreparedUnifiedDayProfile) -> Unit = unifiedDayProfileSlot ?: { snap, profile ->
        val restVal = snap.energyDetail?.selected?.total?.let { "${GooseFoodEnergyModels.formatKcalRounded(it)} kcal" } ?: "—"
        val restLegend = buildList {
            if (profile.meals.isNotEmpty()) add("${profile.meals.size} meals")
            profile.nadirPoint?.let { np -> add("${np.bpm.roundToInt()} bpm (+${String.format(Locale.US, "%.1fh", np.offsetHours)})") }
        }.joinToString(" · ")
        DayClockProfile(
            prepared = profile,
            datasetKey = DatasetKey("unified_burn", snap.dayKey, "24h", zone.id, 0L),
            title = "Burn & Meals",
            kicker = "24h burn · meals · HR",
            restValue = restVal,
            restTag = "Burn",
            restLegend = restLegend,
            initialLens = UnifiedDayLens.BURN,
        )
    }
    BindNutritionClock()
    val tokens = GooseTheme.tokens
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var frameStack by rememberSaveable(selectedDate) { mutableStateOf(listOf(FoodFrame(DayKey.format(selectedDate)).encode())) }
    val frames = remember(frameStack) { frameStack.map(FoodFrame::decode) }
    val frame = frames.last()
    val activeDayKey = frame.day
    var segment by rememberSaveable(initialSegment) { mutableStateOf(initialSegment) }
    var segmentStack by rememberSaveable(selectedDate) { mutableStateOf(listOf<String>()) }
    fun pushFrame(next: FoodFrame) {
        segmentStack = segmentStack + segment.name
        frameStack = frameStack + next.encode()
    }
    fun popFrame() {
        segmentStack.lastOrNull()?.let { name -> FoodEnergySegment.entries.firstOrNull { it.name == name }?.let { segment = it } }
        segmentStack = segmentStack.dropLast(1)
        frameStack = frameStack.dropLast(1)
    }
    fun replaceTop(next: FoodFrame) { frameStack = frameStack.dropLast(1) + next.encode() }
    BackHandler(enabled = frames.size > 1) { popFrame() }
    // The lit dock door tapped again: back to the day's root frame; the new scroll key below puts it at the top.
    val handledReselect = remember { reselectSignal }
    LaunchedEffect(reselectSignal) {
        if (reselectSignal == handledReselect) return@LaunchedEffect
        segmentStack.firstOrNull()?.let { name -> FoodEnergySegment.entries.firstOrNull { it.name == name }?.let { segment = it } }
        segmentStack = emptyList()
        frameStack = frameStack.take(1)
    }
    val frameScrollHolder = rememberSaveableStateHolder()
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val snapshot by rememberFoodEnergySnapshot(viewModel, activeDayKey, segment, zone)
    val loading = snapshot == null

    var captureRequest by rememberSaveable(stateSaver = FoodCaptureLaunchRequest.Saver) { mutableStateOf<FoodCaptureLaunchRequest?>(null) }
    var editingEntry by rememberSaveable(stateSaver = FoodEnergyOverlayPersistence.EntrySaver) { mutableStateOf<CoreFood.Entry?>(null) }
    var recipeSourceMeal by rememberSaveable(stateSaver = FoodEnergyOverlayPersistence.MealSaver) { mutableStateOf<CoreFood.Meal?>(null) }
    var weighInOpen by rememberSaveable { mutableStateOf(false) }
    var foodSettingsOpen by rememberSaveable { mutableStateOf(false) }
    var statusNotice by remember { mutableStateOf<String?>(null) }
    var pendingUndoReceipt by remember(activeDayKey) { mutableStateOf<UndoableCommitReceipt?>(null) }
    var swipingOutIds by remember(activeDayKey) { mutableStateOf<Set<String>>(emptySet()) }
    var repeatingMeal by remember(activeDayKey) { mutableStateOf(false) }

    val activeDate = remember(activeDayKey) { DayKey.parseOrNull(activeDayKey) ?: selectedDate }

    fun selectFoodDay(nextDay: String) {
        if (nextDay != activeDayKey && frames.size == 1) {
            frameStack = listOf(FoodFrame(nextDay).encode())
            statusNotice = null
            pendingUndoReceipt = null
        }
    }

    suspend fun mutate(noticeOnSuccess: String? = null, block: suspend () -> Boolean): Boolean {
        val ok = withContext(Dispatchers.IO) {
            CoreRead.open(context)
            runCatchingCancellable { block() }.getOrDefault(false)
        }
        if (ok) {
            CoreReaderState.noteDataChanged()
            if (noticeOnSuccess != null) statusNotice = noticeOnSuccess
        }
        return ok
    }

    fun mutateAsync(noticeOnSuccess: String? = null, block: suspend () -> Boolean) {
        scope.launch { mutate(noticeOnSuccess, block) }
    }

    LaunchedEffect(snapshot) {
        val loadedIds = snapshot?.foodDay?.meals?.flatMap { m -> m.entries.map { it.id } }.orEmpty().toSet()
        swipingOutIds = OptimisticFoodSwipeTracker.reconcileWithLoadedEntries(swipingOutIds, loadedIds)
    }

    fun removeRows(entries: List<CoreFood.Entry>, label: String? = null, swipe: String? = null) {
        scope.launch {
            submitFoodDayRemoval(
                remove = {
                    withContext(Dispatchers.IO) {
                        CoreRead.open(context)
                        IntakeCommitExecutor.commitDeleteFoodEntries(
                            entries, activeDayKey, BiohackStoreProvider.get(context),
                            CoreFoodIntakeBackend(context.applicationContext), zone, summaryLabel = label,
                        )
                    }
                },
                committed = { receipt ->
                    statusNotice = null
                    if (receipt.dayKey == activeDayKey) pendingUndoReceipt = receipt
                    CoreReaderState.noteDataChanged()
                },
                failed = { failure ->
                    if (swipe != null) swipingOutIds = OptimisticFoodSwipeTracker.restoreAfterFailure(swipingOutIds, swipe)
                    when (failure) {
                        is FoodRemovalIncomplete -> if (failure.receipt.dayKey == activeDayKey) pendingUndoReceipt = failure.receipt
                        is FoodRemovalRefused -> statusNotice = failure.message
                        else -> statusNotice = failure.journalReason("The meal was kept. Try removing it again.")
                    }
                },
            )
        }
    }

    val dayLabel = formatFoodDay(activeDayKey, snapshot?.todayKey)
    val headerMeal = frame.meal?.let { k -> snapshot?.foodDay?.meals?.let { findFoodMeal(it, k) } }

    Box(modifier = Modifier.fillMaxSize().background(tokens.surfaceInstrument)) {
        Column(modifier = Modifier.fillMaxSize().gooseDockClearance(asTab)) {
            GoosePageHeader(
                title = when {
                    frame.week -> "Food week"
                    frame.item != null -> headerMeal?.entries?.let { foodFrameEntry(it, frame.item) }?.name ?: "Item"
                    frame.meal != null -> mealKindName(frame.meal.substringBefore('@'))
                    else -> "Food"
                },
                subtitle = when {
                    frame.week -> foodWeekSubtitle(foodWeekMonday(activeDate))
                    frame.item != null -> "Every time · from $dayLabel"
                    frame.meal != null -> headerMeal?.let { "$dayLabel · ${formatMealClock(it.start, zone)}" } ?: dayLabel
                    else -> "${segment.label} · $dayLabel"
                },
                onBack = if (asTab && frames.size == 1) null else ({ if (frames.size > 1) popFrame() else onBack() }),
                trailing = if (frame.week) ({
                    val today = DayKey.parseOrNull(snapshot?.todayKey ?: DayKey.today(zone)) ?: activeDate
                    val monday = foodWeekMonday(activeDate)
                    IconButton(onClick = { replaceTop(FoodFrame(DayKey.format(monday.minusWeeks(1)), week = true)) }) {
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, "Previous week", tint = tokens.contentPrimary)
                    }
                    val canAdvance = monday.plusDays(6) < today
                    IconButton(enabled = canAdvance, onClick = { replaceTop(FoodFrame(DayKey.format(monday.plusWeeks(1)), week = true)) }) {
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, "Next week", tint = if (canAdvance) tokens.contentPrimary else tokens.contentTertiary)
                    }
                }) else if (frames.size > 1) null else ({
                    val today = snapshot?.todayKey ?: DayKey.today(zone)
                    IconButton(onClick = { DayKey.parseOrNull(activeDayKey)?.minusDays(1)?.let { selectFoodDay(DayKey.format(it)) } }) {
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, "Previous day", tint = tokens.contentPrimary)
                    }
                    val canAdvance = activeDayKey < today
                    IconButton(enabled = canAdvance, onClick = { DayKey.parseOrNull(activeDayKey)?.plusDays(1)?.let { selectFoodDay(DayKey.format(it)) } }) {
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, "Next day", tint = if (canAdvance) tokens.contentPrimary else tokens.contentTertiary)
                    }
                    val loaded = snapshot
                    val logsFood = loaded?.let { foodSnapshotLogsFood(it) } ?: false
                    if (loaded != null && logsFood) {
                        IconButton(onClick = { captureRequest = FoodCaptureLaunchRequest(null, null) }) {
                            Icon(Icons.Rounded.Add, "Log food", tint = tokens.contentPrimary)
                        }
                    }
                    if (loaded != null && (segment != FoodEnergySegment.LOG || !logsFood)) {
                        IconButton(onClick = { foodSettingsOpen = true }) {
                            Icon(Icons.Rounded.Tune, "Food settings", tint = tokens.contentSecondary)
                        }
                    }
                }),
            )

            statusNotice?.takeIf { it.isNotBlank() }?.let { notice ->
                GooseStatusStrip(title = notice, dotColor = tokens.signalRecoveryHigh)
            }

            val snap = snapshot
            if (snap == null && loading) {
                Box(Modifier.fillMaxWidth().weight(1f).padding(GooseSpacing.PageEdge)) {
                    GooseStatusStrip(title = "Loading food & energy telemetry", detail = activeDayKey, dotColor = tokens.contentTertiary)
                }
            } else if (snap != null) {
                val activeUndo = resolveActiveDayUndoReceipt(pendingUndoReceipt, activeDayKey)
                val logsFood = foodSnapshotLogsFood(snap)
                val showPulseDock = logsFood &&
                    segment == FoodEnergySegment.LOG &&
                    frame.meal == null &&
                    frame.item == null &&
                    !frame.week &&
                    activeUndo == null

                frameScrollHolder.SaveableStateProvider("${frameStack.lastOrNull()}|${segment.name}|$reselectSignal") {
                    Box(Modifier.fillMaxWidth().weight(1f)) {
                        when {
                            frame.week -> FoodWeekContent(snap, foodWeekMonday(activeDate), zone, coreRevision, onOpenDay = { day ->
                                pushFrame(FoodFrame(day)); segment = FoodEnergySegment.LOG
                            })
                            frame.meal != null -> FoodMealDrilldownView(
                                snap = snap, frame = frame, zone = zone, swipingOutIds = swipingOutIds,
                                onPushFrame = ::pushFrame, onEditEntry = { editingEntry = it },
                                onAddIntoMeal = { m ->
                                    val slot = m.kind.lowercase(Locale.US).takeIf { it in setOf("breakfast", "lunch", "dinner", "snack") }
                                    captureRequest = FoodCaptureLaunchRequest(slot, m.start.takeIf { it > 0L })
                                },
                                onDeleteEntry = { removeRows(listOf(it), swipe = it.id) },
                                onCopyMealToDay = { meal, targetDay, label ->
                                    val ids = meal.entries.map { it.id }
                                    if (ids.isNotEmpty()) {
                                        scope.launch {
                                            val (copied, reconciled) = copyMealEntriesToDay(context, ids, targetDay, zone)
                                            if (copied) CoreReaderState.noteDataChanged()
                                            statusNotice = when {
                                                !copied -> "The meal could not be copied. Your original meal was kept."
                                                reconciled -> "Copied to $label"
                                                else -> "Meal copied. Reopen the day to refresh its doses."
                                            }
                                        }
                                    }
                                },
                                onSaveMealAsRecipe = { recipeSourceMeal = it },
                                onDeleteMeal = { m -> if (m.entries.isNotEmpty()) removeRows(m.entries, "Removed ${formatMealKindLabel(m.kind).lowercase(Locale.US)}") },
                            )
                            segment == FoodEnergySegment.LOG -> FoodLogTabView(
                                snap = snap, zone = zone, swipingOutIds = swipingOutIds, onSelectDay = ::selectFoodDay,
                                onSegment = { segment = it; onSegmentChanged?.invoke(it) },
                                onOpenMeal = { meal -> pushFrame(FoodFrame(snap.dayKey, foodMealKey(meal))) },
                                onToggleDayComplete = { next -> mutateAsync(null) { CoreDietPlan.setDayComplete(activeDayKey, next); true } },
                                onOpenCapture = { captureRequest = FoodCaptureLaunchRequest(null, null) },
                                onOpenFoodSettings = { foodSettingsOpen = true },
                                onOpenWeek = { pushFrame(FoodFrame(snap.dayKey, week = true)) },
                            )
                            segment == FoodEnergySegment.ENERGY -> EnergyTabBody(
                                snap = snap, zone = zone, unifiedDayProfileSlot = effectiveProfileSlot, onSelectDay = ::selectFoodDay,
                                onSegment = { segment = it; onSegmentChanged?.invoke(it) },
                                onOpenDay = { day -> pushFrame(FoodFrame(day)); segment = FoodEnergySegment.LOG },
                                onSelectFormula = { f -> mutateAsync("Basal formula updated") { CoreEnergyPlan.switchFormula(context, f) } },
                                onSelectActivity = { l -> mutateAsync("Activity level updated") { CoreEnergyPlan.setActivity(context, l); true } },
                            )
                            else -> Column(Modifier.fillMaxSize()) {
                                if (planTabContent != null) {
                                    FoodSegmentNav(segment) { segment = it; onSegmentChanged?.invoke(it) }
                                    planTabContent(activeDayKey) { CoreReaderState.noteDataChanged() }
                                } else {
                                    val weighInsEmpty = planWeighIns(snap.bodySnapshot, snap.todayKey).isEmpty()
                                    DietPlanTabView(
                                        dayKey = activeDayKey, onMutated = { CoreReaderState.noteDataChanged() },
                                        onOpenFoodSettings = { foodSettingsOpen = true }, onOpenWeighIn = { weighInOpen = true },
                                        onOpenLogMeal = { captureRequest = FoodCaptureLaunchRequest(null, null) }, zone = zone,
                                        major = { FoodPlanMajor(snap, segment) { segment = it; onSegmentChanged?.invoke(it) } },
                                        weightRow = if (weighInsEmpty) ({ PlanNoWeighInsItem(snap) }) else null,
                                        majorRendersDietQuality = weighInsEmpty,
                                    )
                                }
                            }
                        }

                        if (activeUndo != null) {
                            FoodUndoOverlay(receipt = activeUndo, onClear = { pendingUndoReceipt = null }, modifier = Modifier.align(Alignment.BottomCenter))
                        }
                    }
                    // The footer sits below the list, never over it: no row is hidden behind it at any font scale.
                    if (activeUndo == null && showPulseDock) {
                        val repeatMeal = snap.repeatableMeal
                        PulseDock(
                            onSnap = {
                                val sub = if (NoopPrefs.coachEnabled(context)) {
                                    FoodCaptureSubView.CoachDescribe
                                } else {
                                    FoodCaptureSubView.Barcode
                                }
                                captureRequest = FoodCaptureLaunchRequest(initialSubView = sub)
                            },
                            onSpeak = {
                                captureRequest = FoodCaptureLaunchRequest(initialVoiceStart = true)
                            },
                            onRepeat = {
                                val targetMeal = repeatMeal ?: return@PulseDock
                                val ids = targetMeal.entries.map { it.id }
                                if (ids.isEmpty() || repeatingMeal) return@PulseDock
                                repeatingMeal = true
                                scope.launch {
                                    try {
                                        val (copied, reconciled) = copyMealEntriesToDay(context, ids, activeDayKey, zone)
                                        if (copied) CoreReaderState.noteDataChanged()
                                        val kindWord = mealKindName(targetMeal.kind).lowercase(Locale.US)
                                        statusNotice = when {
                                            !copied -> "The meal could not be repeated."
                                            reconciled -> "Repeated $kindWord"
                                            else -> "Meal repeated. Reopen the day to refresh its doses."
                                        }
                                    } finally {
                                        repeatingMeal = false
                                    }
                                }
                            },
                            repeatEnabled = repeatMeal != null && !repeatingMeal,
                        )
                    }
                }
            }
        }

        captureRequest?.let { req ->
            FoodCaptureSheet(
                selectedDate = activeDate, onDismiss = { captureRequest = null }, onLogged = { captureRequest = null },
                zone = zone, initialSubView = req.initialSubView, initialMealSlot = req.mealSlot,
                initialAtEpochSec = req.atEpochSec, initialVoiceStart = req.initialVoiceStart,
                onCommittedReceipt = { receipt ->
                    statusNotice = null
                    if (receipt.dayKey == activeDayKey) pendingUndoReceipt = receipt
                },
            )
        }
    }

    FoodEnergyModalOverlays(
        context = context, zone = zone, editingEntry = editingEntry, recipeSourceMeal = recipeSourceMeal,
        weighInOpen = weighInOpen, latestWeightKg = snapshot?.latestWeightKg ?: 75.0, foodSettingsOpen = foodSettingsOpen,
        onDismissEdit = { editingEntry = null }, onDismissRecipe = { recipeSourceMeal = null },
        onDismissWeighIn = { weighInOpen = false }, onDismissSettings = { foodSettingsOpen = false },
        onEmitUndoReceipt = { receipt ->
            statusNotice = null
            if (receipt.dayKey == activeDayKey) pendingUndoReceipt = receipt
            CoreReaderState.noteDataChanged()
        },
        onMutateAsync = ::mutateAsync,
        onLogWeight = { kg -> mutate(String.format(Locale.US, "Logged %.1f kg", kg)) { CoreBody.logWeight(kg) } },
    )
}

@Composable
private fun EnergyTabBody(
    snap: FoodEnergySnapshot,
    zone: ZoneId,
    unifiedDayProfileSlot: (@Composable (FoodEnergySnapshot, PreparedUnifiedDayProfile) -> Unit)?,
    onSelectDay: (String) -> Unit,
    onSegment: (FoodEnergySegment) -> Unit,
    onOpenDay: (String) -> Unit,
    onSelectFormula: (String) -> Unit,
    onSelectActivity: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val canonical = remember(snap) { snap.canonicalEnergy() }
    val split = remember(snap.energyDetail?.selected, snap.energyDetail?.movementKcal, snap.energyDetail?.trainingKcal) {
        GooseFoodEnergyModels.buildEnergySplitCells(
            total = snap.energyDetail?.selected?.total, basal = snap.energyDetail?.selected?.basal,
            movement = snap.energyDetail?.movementKcal, training = snap.energyDetail?.trainingKcal,
            basalFallback = snap.energyDetail?.selected?.bmr24h,
        )
    }
    val corridor = remember(snap.energyPlan, snap.dietPlanDay) { GooseFoodEnergyModels.buildTdeeCorridorSummary(snap.energyPlan, snap.dietPlanDay) }
    val rail = remember(corridor) { GooseFoodEnergyModels.computeTdeeCalibrationRailGeometry(corridor) }

    GoosePageShell(
        showHeader = false,
        listState = rememberLazyListState(),
        major = { FoodEnergyMajor(snap.energyDetail, snap.bodySnapshot, snap.dayKey, canonical.intakeKcal, FoodEnergySegment.ENERGY, onSegment, onSelectDay, onOpenDay) },
    ) {
        val fluxBurn = canonical.effectiveBurnKcal
        if ((canonical.intakeKcal != null || foodSnapshotLogsFood(snap)) && fluxBurn != null) {
            item(key = "energy_balance", contentType = "minor") {
                val intakeKcal = canonical.intakeKcal ?: 0.0
                val isProjected = canonical.isProjectedBurn
                val intakeSeries = remember(snap.foodDay?.meals, snap.dayKey, zone, intakeKcal) {
                    buildEnergyIntakeSeries(
                        meals = snap.foodDay?.meals.orEmpty(),
                        dayKey = snap.dayKey,
                        zone = zone,
                        totalIntakeKcal = intakeKcal.toFloat(),
                    )
                }
                val burnSeries = remember(snap.energyDetail?.points, snap.energyDetail?.selected?.total, snap.dayKey, zone, fluxBurn, isProjected) {
                    val anchorBurn = if (isProjected) {
                        snap.energyDetail?.selected?.total?.takeIf { it.isFinite() && it > 0.0 } ?: fluxBurn
                    } else {
                        fluxBurn
                    }
                    buildEnergyBurnSeries(
                        points = snap.energyDetail?.points.orEmpty(),
                        dayKey = snap.dayKey,
                        zone = zone,
                        targetTotalBurnKcal = anchorBurn.toFloat(),
                    )
                }
                val balanceText = GooseFoodEnergyModels.formatSignedBalanceKcal(intakeKcal - fluxBurn)
                val whisper = GooseFoodEnergyModels.formatThermalFluxWhisper(intakeKcal, fluxBurn, isProjected)
                GooseSection(title = "Energy balance") {
                    Row(verticalAlignment = Alignment.Bottom) {
                        GooseOdometer(
                            text = balanceText,
                            style = GooseType.Monument,
                            color = tokens.contentPrimary,
                        )
                        Spacer(Modifier.width(GooseSpacing.S8))
                        Text(
                            text = "kcal",
                            style = GooseType.MonumentUnit.copy(color = tokens.contentSecondary),
                            modifier = Modifier.padding(bottom = GooseSpacing.S4),
                            maxLines = 1,
                        )
                    }
                    Spacer(Modifier.height(GooseSpacing.S4))
                    Text(
                        text = whisper,
                        style = GooseType.Coordinate.copy(color = tokens.contentSecondary),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(GooseSpacing.S8))
                    ThermalFluxField(
                        intakeKcal = intakeKcal.toFloat(),
                        burnKcal = fluxBurn.toFloat(),
                        intakeSeries = intakeSeries,
                        burnSeries = burnSeries,
                        isProjectedBurn = isProjected,
                    )
                }
            }
        }
        item(key = "energy_split", contentType = "minor") {
            GooseStatStrip(split.map { GooseStatCell(it.label, it.kcalText, it.shareText) })
        }
        if (snap.unifiedDayProfile != null && unifiedDayProfileSlot != null) {
            item(key = "unified_profile", contentType = "minor") {
                unifiedDayProfileSlot(snap, snap.unifiedDayProfile)
            }
        }
        item(key = "tdee_corridor", contentType = "minor") {
            GooseSection(title = "Expenditure corridor", trailingDoor = corridor.spreadLine) {
                listOf(corridor.formulaRow, corridor.strapRow, corridor.adaptiveRow).forEach { r ->
                    GooseKeyValueRow(key = "${r.label} · ${r.detail}", value = r.valueText)
                }
                if (rail != null) {
                    Spacer(Modifier.height(GooseSpacing.S8))
                    GooseProportionTrack(
                        shares = listOf(GooseProportionShare(0f, Color.Transparent)),
                        band = if (rail.adaptiveLowFrac != null && rail.adaptiveHighFrac != null) rail.adaptiveLowFrac..rail.adaptiveHighFrac else null,
                        marker = rail.adaptiveCenterFrac ?: rail.strapFrac ?: rail.formulaFrac,
                        markerColor = tokens.signalLabActive,
                    )
                }
                corridor.strapBiasLine?.let { Text(it, style = GooseType.Caption.copy(color = tokens.contentSecondary)) }
                val activeFormula = snap.energyPlan?.currentFormula ?: "mifflinStJeor"
                GooseUnderlineTabs(
                    items = listOf("mifflinStJeor" to "Mifflin", "revisedHarrisBenedict" to "Harris", "katchMcArdle" to "Katch"),
                    selected = activeFormula,
                    onSelect = onSelectFormula,
                )
                val activeAct = snap.energyPlan?.activity ?: "light"
                GooseUnderlineTabs(items = ACTIVITY_LEVELS, selected = activeAct, onSelect = onSelectActivity)
            }
        }
    }
}

private fun energyAxisWindow(dayKey: String, zone: ZoneId): Triple<Long, Long, Long> {
    val date = DayKey.parseOrNull(dayKey) ?: LocalDate.now()
    val dayStartSec = date.atStartOfDay(zone).toEpochSecond()
    val axisStartSec = date.atTime(6, 0).atZone(zone).toEpochSecond()
    val axisEndSec = date.atTime(23, 0).atZone(zone).toEpochSecond()
    return Triple(dayStartSec, axisStartSec, axisEndSec)
}

internal fun buildEnergyIntakeSeries(
    meals: List<CoreFood.Meal>,
    dayKey: String,
    zone: ZoneId,
    totalIntakeKcal: Float? = null,
): List<Pair<Float, Float>> {
    val safeTotal = totalIntakeKcal?.takeIf { it.isFinite() && it >= 0f }
    val steps = foodDaySteps(meals)
    // Untimed day totals have no meal timestamps and must not pretend intake happened at 6 AM.
    if (steps.isEmpty()) return emptyList()
    val (_, axisStartSec, axisEndSec) = energyAxisWindow(dayKey, zone)
    val axisSpan = (axisEndSec - axisStartSec).coerceAtLeast(1L).toFloat()
    fun toAxisFrac(epochSec: Long): Float = ((epochSec - axisStartSec) / axisSpan).coerceIn(0f, 1f)

    val stepSum = steps.last().cumulative.toFloat().coerceAtLeast(0f)
    val untimed = safeTotal?.let { (it - stepSum).coerceAtLeast(0f) } ?: 0f
    val preAxisKcal = steps.lastOrNull { it.epochSec <= axisStartSec }?.cumulative?.toFloat() ?: 0f

    val out = ArrayList<Pair<Float, Float>>(steps.size + 2)
    out.add(0f to (untimed + preAxisKcal))
    for (step in steps) {
        if (step.epochSec <= axisStartSec) continue
        out.add(toAxisFrac(step.epochSec) to (untimed + step.cumulative.toFloat()))
    }
    val endKcal = safeTotal ?: (untimed + stepSum)
    if (out.last().first < 1f) {
        out.add(1f to maxOf(out.last().second, endKcal))
    }
    return out
}

internal fun buildEnergyBurnSeries(
    points: List<CoreEnergyDetail.Point>,
    dayKey: String,
    zone: ZoneId,
    targetTotalBurnKcal: Float? = null,
): List<Pair<Float, Float>> {
    if (points.isEmpty()) return emptyList()
    val (dayStartSec, axisStartSec, axisEndSec) = energyAxisWindow(dayKey, zone)
    val axisSpan = (axisEndSec - axisStartSec).coerceAtLeast(1L).toFloat()
    fun toAxisFrac(epochSec: Long): Float = ((epochSec - axisStartSec) / axisSpan).coerceIn(0f, 1f)

    val sorted = points.filter { it.start.isFinite() && it.kcalPerMinute.isFinite() && it.kcalPerMinute >= 0.0 }
        .sortedBy { it.start }
    if (sorted.isEmpty()) return emptyList()

    val rawPoints = ArrayList<Pair<Long, Double>>(sorted.size)
    var rawCumulative = 0.0
    for (i in sorted.indices) {
        val pt = sorted[i]
        val startSec = if (pt.start > 1_000_000_000.0) pt.start.roundToLong() else dayStartSec + pt.start.roundToLong()
        val durationSec = if (pt.duration.isFinite() && pt.duration > 0.0) {
            pt.duration
        } else {
            val next = sorted.getOrNull(i + 1)
            val nextStartSec = if (next != null) {
                if (next.start > 1_000_000_000.0) next.start.roundToLong() else dayStartSec + next.start.roundToLong()
            } else startSec + 300L
            (nextStartSec - startSec).coerceIn(60L, 3600L).toDouble()
        }
        rawCumulative += pt.kcalPerMinute * (durationSec / 60.0)
        val endSec = startSec + durationSec.roundToLong()
        rawPoints.add(endSec to rawCumulative)
    }
    if (rawPoints.isEmpty()) return emptyList()

    val totalRaw = rawPoints.last().second
    val scale = if (targetTotalBurnKcal != null && targetTotalBurnKcal.isFinite() && targetTotalBurnKcal > 0f && totalRaw > 0.0) {
        targetTotalBurnKcal.toDouble() / totalRaw
    } else 1.0

    val preAxisBurn = rawPoints.lastOrNull { it.first <= axisStartSec }?.second ?: 0.0
    val out = ArrayList<Pair<Float, Float>>(rawPoints.size + 2)
    out.add(0f to (preAxisBurn * scale).toFloat())
    for ((epochSec, cum) in rawPoints) {
        if (epochSec <= axisStartSec) continue
        out.add(toAxisFrac(epochSec) to (cum * scale).toFloat())
    }
    return out
}
