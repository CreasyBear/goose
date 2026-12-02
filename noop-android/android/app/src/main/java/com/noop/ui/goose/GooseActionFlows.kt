package com.noop.ui.goose

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DirectionsRun
import androidx.compose.material.icons.rounded.Air
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Biotech
import androidx.compose.material.icons.rounded.EditCalendar
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.Restaurant
import androidx.compose.material.icons.rounded.SelfImprovement
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.noop.BuildConfig
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.JournalImpactEngine
import com.noop.biohack.JournalProposal
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreUserInputs
import com.noop.core.DayKey
import com.noop.core.runCatchingCancellable
import com.noop.data.JournalEntry
import com.noop.prefs.NoopPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.JOURNAL_DEVICE_ID
import com.noop.ui.JournalAnswer
import com.noop.ui.JournalCatalogItem
import com.noop.ui.JournalCheckInDay
import com.noop.ui.JournalCheckInState
import com.noop.ui.JournalIsolation
import com.noop.ui.JournalRecurringDefaults
import com.noop.ui.isDailyNoteQuestion
import com.noop.ui.loadStrictJournalCatalogItems
import com.noop.ui.logicalDayNow
import com.noop.ui.normJournalKey
import com.noop.ui.resolveJournalItems
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import androidx.lifecycle.viewmodel.compose.viewModel as screenViewModel
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class GooseQuickAction {
    StartActivity,
    LogMeal,
    LogDoseBodyLoad,
    AddPastActivity,
    AddNap,
    DailyJournal,
    PrivateCoach,
    LiveHrStress,
}

/**
 * Pure routing disposition for `+` quick-log actions (`INV-INT-01`).
 * Capture verbs (`LogDoseBodyLoad`, `LogMeal`) open [GooseIntakeCaptureSheet] in-place with
 * route stack depth `0` instead of pushing a full analytics screen.
 */
internal sealed interface GooseQuickActionDisposition {
    data class OpenInPlaceIntakeCapture(val tab: GooseIntakeCaptureTab) : GooseQuickActionDisposition
    data class DelegateToHost(val action: GooseQuickAction) : GooseQuickActionDisposition
}

internal fun resolveGooseQuickActionDisposition(
    action: GooseQuickAction,
): GooseQuickActionDisposition = when (action) {
    GooseQuickAction.LogDoseBodyLoad ->
        GooseQuickActionDisposition.OpenInPlaceIntakeCapture(GooseIntakeCaptureTab.DOSE_AND_STACK)
    GooseQuickAction.LogMeal ->
        GooseQuickActionDisposition.OpenInPlaceIntakeCapture(GooseIntakeCaptureTab.FOOD_AND_DRINK)
    GooseQuickAction.StartActivity,
    GooseQuickAction.AddPastActivity,
    GooseQuickAction.AddNap,
    GooseQuickAction.DailyJournal,
    GooseQuickAction.PrivateCoach,
    GooseQuickAction.LiveHrStress,
    -> GooseQuickActionDisposition.DelegateToHost(action)
}

private enum class JournalTab(val label: String) {
    CheckIn("Check-In"),
    Impact("Impact"),
}

private val JOURNAL_TAB_ITEMS: List<Pair<JournalTab, String>> = JournalTab.entries.map { it to it.label }

/** Pre-indexes canonical & alias keys in O(C) preserving first-match precedence for O(1) lookup. */
internal fun buildJournalCatalogAliasIndex(catalog: List<JournalCatalogItem>): Map<String, String> =
    buildMap(catalog.size * 2) {
        for (item in catalog) {
            val canonicalNorm = normJournalKey(item.canonical)
            putIfAbsent(canonicalNorm, canonicalNorm)
            for (alias in item.aliases) {
                putIfAbsent(normJournalKey(alias), canonicalNorm)
            }
        }
    }

/** Maps raw day answers onto normalized canonical keys in O(A) using [aliasIndex]. */
internal fun mapJournalAnswersById(
    answers: Map<String, JournalAnswer>,
    aliasIndex: Map<String, String>,
): Map<String, JournalAnswer> = buildMap(answers.size) {
    for ((question, answer) in answers) {
        if (isDailyNoteQuestion(question)) continue
        val norm = normJournalKey(question)
        put(aliasIndex[norm] ?: norm, answer)
    }
}

internal class ActionSheetUndoViewModel : TransientUndoReceiptViewModel()

/**
 * Calm Layer C obsidian quick-action sheet (launched from top header `+`).
 * Bare monochrome icons + 0.5dp hairlines — zero boxed cards, zero neon blobs.
 *
 * Enforces `INV-INT-01`: `"Log Dose / Stack"` and `"Log Meal"` open [GooseIntakeCaptureSheet]
 * in-place (route stack depth `0`) and surface a 5-second [IntakeUndoSnackbar] after commit
 * instead of pushing a full analytics screen.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GooseActionSheet(
    onDismiss: () -> Unit,
    onAction: (GooseQuickAction) -> Unit,
    selectedDate: LocalDate = logicalDayNow(),
    onOpenIntakeCapture: ((GooseIntakeCaptureTab) -> Unit)? = null,
    reopenNonce: Int = 0,
    initialCaptureTab: GooseIntakeCaptureTab? = null,
) {
    val context = LocalContext.current
    val coachEnabled = remember(context) { NoopPrefs.coachEnabled(context) }
    val undoVm = screenViewModel<ActionSheetUndoViewModel>()
    var activeCaptureTabName by rememberSaveable { mutableStateOf(initialCaptureTab?.name) }
    val activeCaptureTab = activeCaptureTabName?.let { raw ->
        GooseIntakeCaptureTab.entries.firstOrNull { it.name == raw }
    }
    var waitingUndoFinish by rememberSaveable { mutableStateOf(false) }
    var handledReopenNonce by rememberSaveable { mutableIntStateOf(reopenNonce) }

    val (undoDisposition, activeUndoReceipt) = resolvePostCommitOverlayDisposition(
        waitingUndoFinish = waitingUndoFinish,
        pendingReceipt = undoVm.pendingReceipt,
        activeDayKey = selectedDate.toString(),
        undoInFlight = undoVm.undoInFlight,
        reopenNonce = reopenNonce,
        lastHandledReopenNonce = handledReopenNonce,
    )

    LaunchedEffect(waitingUndoFinish, undoVm.pendingReceipt) {
        undoVm.pruneIfOrphanedOrExpired(waitingUndoFinish = waitingUndoFinish)
    }

    DisposableEffect(undoVm, context) {
        val hostActivity = context.findHostActivity()
        onDispose {
            undoVm.onDisposedFromComposition(
                isChangingConfigurations = hostActivity?.isChangingConfigurations == true,
            )
        }
    }

    LaunchedEffect(reopenNonce) {
        if (reopenNonce > handledReopenNonce) {
            handledReopenNonce = reopenNonce
            undoVm.clearReceipt()
            waitingUndoFinish = false
        }
    }

    LaunchedEffect(activeCaptureTab, undoDisposition) {
        if (activeCaptureTab == null && undoDisposition == PostCommitOverlayDisposition.FINISH_IMMEDIATELY) {
            undoVm.clearReceipt()
            waitingUndoFinish = false
            onDismiss()
        }
    }

    fun handleQuickAction(action: GooseQuickAction) {
        when (val disp = resolveGooseQuickActionDisposition(action)) {
            is GooseQuickActionDisposition.OpenInPlaceIntakeCapture -> {
                if (onOpenIntakeCapture != null) {
                    onDismiss()
                    onOpenIntakeCapture(disp.tab)
                } else {
                    activeCaptureTabName = disp.tab.name
                }
            }
            is GooseQuickActionDisposition.DelegateToHost -> onAction(disp.action)
        }
    }

    when {
        activeCaptureTab != null -> {
            GooseIntakeCaptureSheet(
                selectedDate = selectedDate,
                initialTab = activeCaptureTab,
                onDismiss = {
                    activeCaptureTabName = null
                    onDismiss()
                },
                onCommitted = { receipt ->
                    activeCaptureTabName = null
                    undoVm.publishReceipt(receipt)
                    waitingUndoFinish = true
                },
                onOpenAnalytics = {
                    activeCaptureTabName = null
                    onAction(GooseQuickAction.LogDoseBodyLoad)
                },
                onOpenFullFoodScanner = {
                    activeCaptureTabName = null
                    onAction(GooseQuickAction.LogMeal)
                },
            )
        }
        undoDisposition == PostCommitOverlayDisposition.FINISH_IMMEDIATELY -> Unit
        undoDisposition == PostCommitOverlayDisposition.SHOW_UNDO && activeUndoReceipt != null -> {
            GooseActionUndoOverlay(
                receipt = activeUndoReceipt,
                undoInFlight = undoVm.undoInFlight,
                onUndo = { undoVm.performUndo(activeUndoReceipt) },
                onReopenMenu = {
                    undoVm.clearReceipt()
                    waitingUndoFinish = false
                },
                onFinished = {
                    undoVm.clearReceipt()
                    waitingUndoFinish = false
                    onDismiss()
                },
            )
        }
        else -> {
            val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
            ModalBottomSheet(
                onDismissRequest = onDismiss,
                sheetState = sheetState,
                containerColor = GooseColors.Slab,
                contentColor = GooseColors.Bone,
            ) {
                GooseActionSheetMenuContent(
                    coachEnabled = coachEnabled,
                    onSelect = ::handleQuickAction,
                )
            }
        }
    }
}

@Composable
private fun GooseActionSheetMenuContent(
    coachEnabled: Boolean,
    onSelect: (GooseQuickAction) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 4.dp),
    ) {
        Text(
            text = "QUICK LOG",
            style = GooseType.MonoLabel.copy(color = GooseColors.Tertiary),
            modifier = Modifier.padding(bottom = 6.dp),
        )
        GooseHairlineRow(
            icon = Icons.AutoMirrored.Rounded.DirectionsRun,
            iconTint = GooseColors.Bone,
            title = "Start Activity",
            subtitle = "Record live HR, strain, zones & optional GPS",
            onClick = { onSelect(GooseQuickAction.StartActivity) },
        )
        GooseHairlineDivider()
        GooseHairlineRow(
            icon = Icons.Rounded.Restaurant,
            iconTint = GooseColors.Bone,
            title = "Log Meal",
            subtitle = "Stage meals, drinks or quick kcal",
            onClick = { onSelect(GooseQuickAction.LogMeal) },
        )
        GooseHairlineDivider()
        GooseHairlineRow(
            icon = Icons.Rounded.Biotech,
            iconTint = GooseColors.Bone,
            title = "Log Dose / Stack",
            subtitle = "Stage caffeine, GLP-1, alcohol & supplements",
            onClick = { onSelect(GooseQuickAction.LogDoseBodyLoad) },
        )
        GooseHairlineDivider()
        GooseHairlineRow(
            icon = Icons.Rounded.EditCalendar,
            iconTint = GooseColors.Muted,
            title = "Add Past Activity",
            subtitle = "Log a workout with optional strength RPE",
            onClick = { onSelect(GooseQuickAction.AddPastActivity) },
        )
        GooseHairlineDivider()
        GooseHairlineRow(
            icon = Icons.Rounded.Bedtime,
            iconTint = GooseColors.Muted,
            title = "Add Nap",
            subtitle = "Log a daytime nap and rescore sleep credit",
            onClick = { onSelect(GooseQuickAction.AddNap) },
        )
        GooseHairlineDivider()
        GooseHairlineRow(
            icon = Icons.Rounded.EditNote,
            iconTint = GooseColors.Muted,
            title = "Daily Journal",
            subtitle = "Voice or sentence check-in & impact",
            onClick = { onSelect(GooseQuickAction.DailyJournal) },
        )
        GooseHairlineDivider()
        if (coachEnabled) {
            GooseHairlineRow(
                icon = Icons.Rounded.AutoAwesome,
                iconTint = GooseTheme.tokens.contentSecondary,
                title = "Private Coach",
                subtitle = "Grounded readiness & recovery assistant",
                onClick = { onSelect(GooseQuickAction.PrivateCoach) },
            )
            GooseHairlineDivider()
        }
        GooseHairlineRow(
            icon = Icons.Rounded.MonitorHeart,
            iconTint = GooseColors.Muted,
            title = "Live HR & Stress Monitor",
            subtitle = "Real-time heart rate, R-R intervals & breathwork",
            onClick = { onSelect(GooseQuickAction.LiveHrStress) },
        )
        Spacer(Modifier.height(18.dp))
    }
}

@Composable
private fun GooseActionUndoOverlay(
    receipt: UndoableCommitReceipt,
    undoInFlight: Boolean,
    onUndo: () -> Unit,
    onReopenMenu: () -> Unit,
    onFinished: () -> Unit,
) {
    Popup(
        alignment = Alignment.BottomCenter,
        properties = PopupProperties(focusable = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 88.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                PkSmallOptionChip(
                    label = "+ QUICK LOG",
                    selected = false,
                    onClick = onReopenMenu,
                )
            }
            IntakeUndoSnackbar(
                receipt = receipt,
                undoInFlight = undoInFlight,
                onUndo = onUndo,
                onExpired = onFinished,
            )
        }
    }
}

/**
 * Conversational Daily Journal (`SM-20`) with Check-In and 3-tier Honest Impact tabs.
 *
 * - Check-In leads with a 10-second on-device voice/sentence bar, 1-tap Confirm Sheet, atomic
 *   `"noop-journal"` + `BiohackStore` persistence, re-homed Caffeine & Meal Timing ribbon, and
 *   collapsed Manual Toggles accordion (`Skip` removes only the native override).
 * - Impact evaluates [JournalImpactEngine] with fever-day exclusion, trailing-median detrending,
 *   3-day block bootstrap 95% CI, and Benjamini–Yekutieli FDR gating partitioned into 3 honest tiers:
 *   `VERIFIED SIGNALS`, collapsed `NO CLEAR EFFECT`, and silent 10-tick `BUILDING SAMPLE SIZE`.
 */
@Composable
fun GooseJournalScreen(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenImpactDetail: (canonical: String, outcome: String, select: () -> String?) -> Unit = { _, _, _ -> },
    onRefineWithCoach: ((String, List<String>, (List<JournalProposal>) -> Unit) -> Unit)? = null,
) {
    val context = LocalContext.current
    val today = remember { logicalDayNow() }
    val zone = remember { ZoneId.systemDefault() }
    var activeDate by remember(selectedDate) { mutableStateOf(selectedDate) }
    val revision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val strapId by viewModel.authoritativeDeviceIdFlow.collectAsStateWithLifecycle()
    val impactKey = rememberJournalImpactRevision(activeDate, strapId, revision)
    suspend fun currentImpactKey() = JournalImpactRevision.capture(activeDate, viewModel.authoritativeDeviceIdFlow.value)
    val selection = screenViewModel<JournalImpactSelection>()
    val store = remember(context) { CoreUserInputs(context.applicationContext) }
    val metabolicMutex = remember { Mutex() }

    suspend fun readCatalog(): List<JournalCatalogItem> {
        val sourceIds = viewModel.repo.importedSourceIds(strapId)
        val imported = com.noop.core.CoreJournal.distinctQuestions(sourceIds) ?: run {
            val fallbackFrom = DayKey.format(activeDate.minusDays(com.noop.core.CoreJournal.CATALOG_FALLBACK_WINDOW_DAYS))
            val fallbackTo = DayKey.format(maxOf(activeDate, today.plusDays(1)))
            sourceIds.flatMap { id ->
                store.journal(id, fallbackFrom, fallbackTo).map { it.question }
            }.distinct()
        }
        return filterStructuredJournalCatalog(resolveJournalItems(imported, loadStrictJournalCatalogItems(context)))
    }

    val dayKey = DayKey.format(activeDate)
    val dayStartSec = remember(activeDate, zone) { activeDate.atStartOfDay(zone).toEpochSecond() }
    val dayEndSec = remember(activeDate, zone) { activeDate.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1L }
    val plannedBedtimeSec = remember(activeDate, zone) { activeDate.atTime(23, 0).atZone(zone).toEpochSecond() }

    val checkIn = remember(dayKey, strapId, store, context) {
        JournalCheckInDay(
            dayKey,
            read = { day ->
                val merged = JournalIsolation.readMerged(strapId, day, day, store::journal)
                resolveJournalSpellings(merged, loadStrictJournalCatalogItems(context))
                    .filterNot { isDailyNoteQuestion(it.question) }
                    .associate { it.question to JournalAnswer(it.answeredYes, it.numericValue) }
            },
            insert = { day, item, answer -> store.insertDefaultIfAbsent(JOURNAL_DEVICE_ID, day, item, answer, expectedOwner = strapId) },
            write = { day, question, answer ->
                if (answer == null) delete(store, JOURNAL_DEVICE_ID, day, question)
                else write(store, listOf(JournalEntry(JOURNAL_DEVICE_ID, day, question, answer)))
            },
        )
    }
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    var activeTab by remember { mutableStateOf(JournalTab.CheckIn) }
    var checkInState by remember(impactKey) { mutableStateOf<JournalCheckInState>(JournalCheckInState.Loading) }
    var dailyNoteText by remember(dayKey, strapId) { mutableStateOf<String?>(null) }
    var timingState by remember(dayKey) { mutableStateOf(JournalCheckInTimingState()) }
    var timingRefreshTick by remember { mutableIntStateOf(0) }
    var defaults by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    LaunchedEffect(context) {
        defaults = withContext(Dispatchers.IO) { JournalRecurringDefaults.load(context) }
    }
    var busy by remember(dayKey) { mutableStateOf(false) }
    var writeFailed by remember(dayKey, strapId) { mutableStateOf(false) }
    var evaluation by remember(impactKey, activeTab) { mutableStateOf<JournalImpactEvaluation?>(null) }
    var impactFailed by remember(impactKey, activeTab) { mutableStateOf(false) }

    suspend fun loadTimingContext(): JournalCheckInTimingState = withContext(Dispatchers.IO) {
        val coreReady = runCatchingCancellable {
            CoreRead.open(context)
            true
        }.getOrDefault(false)
        val foodLastMeal = if (coreReady) {
            runCatchingCancellable {
                extractNutritionDaySummary(CoreFood.day(dayKey), dayKey, zone).latestMealEpochSec
            }.getOrNull()
        } else null
        val biohackTiming = runCatchingCancellable {
            val bioStore = BiohackStoreProvider.get(context)
            if (BuildConfig.ENABLE_DEMO) {
                BiohackStoreProvider.seedSyntheticDemoIfEmpty(bioStore, activeDate)
            }
            val doses = bioStore.dosesForWindow(dayStartSec, dayEndSec)
            val metabolic = bioStore.metabolicLog(dayKey)
            doses to metabolic
        }.getOrNull()
        JournalCheckInTimingState(
            todayDoses = biohackTiming?.first.orEmpty(),
            metabolicLog = biohackTiming?.second,
            nutritionLastMealEpochSec = foodLastMeal,
        )
    }

    suspend fun refresh(operation: suspend JournalCheckInDay.Edit.() -> Unit = {}) {
        var loadedNote: String? = dailyNoteText
        val loaded = JournalCheckInState.load {
            val (readyState, note) = withContext(Dispatchers.IO) {
                CoreRead.open(context)
                viewModel.repo.ensureSharedJournalHydration()
                val snapshot = checkIn.update(operation)
                val merged = runCatchingCancellable {
                    JournalIsolation.readMerged(strapId, dayKey, dayKey, store::journal)
                }.getOrDefault(emptyList())
                JournalCheckInState.Ready(snapshot, readCatalog()) to extractDailyNoteText(merged)
            }
            loadedNote = note
            readyState
        }
        checkInState = loaded
        if (loaded is JournalCheckInState.Ready) {
            dailyNoteText = loadedNote
            if (loaded.snapshot.writeFailed) writeFailed = true
        }
    }

    LaunchedEffect(impactKey) {
        if (impactKey != null) refresh()
    }
    LaunchedEffect(dayKey, revision, timingRefreshTick) {
        timingState = loadTimingContext()
    }
    LaunchedEffect(activeTab, impactKey) {
        if (activeTab != JournalTab.Impact || impactKey == null) return@LaunchedEffect
        try {
            val loaded = withContext(Dispatchers.IO) {
                impactKey.evaluateIfCurrent(::currentImpactKey) { GooseJournalImpactInputs.load(context, impactKey, viewModel) }
            }
            if (impactKey.matches(currentImpactKey())) evaluation = loaded
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            impactFailed = true
        }
    }

    val loadedDay = checkInState as? JournalCheckInState.Ready
    val catalog = remember(loadedDay) { filterStructuredJournalCatalog(loadedDay?.catalog.orEmpty()) }
    val catalogAliasIndex = remember(catalog) { buildJournalCatalogAliasIndex(catalog) }
    val answers = loadedDay?.snapshot?.answers.orEmpty()
    val loadError = (checkInState as? JournalCheckInState.Failed)?.message
    val pending = remember(defaults, catalog, answers) {
        JournalRecurringDefaults.pending(defaults, catalog, answers.keys)
    }
    val ready = loadedDay != null && !busy

    fun submit(operation: suspend JournalCheckInDay.Edit.() -> Unit) {
        if (!ready || busy) return
        busy = true
        writeFailed = false
        scope.launch {
            try {
                refresh(operation)
            } finally {
                busy = false
            }
        }
    }

    val answersById = remember(answers, catalogAliasIndex) {
        mapJournalAnswersById(answers, catalogAliasIndex)
    }
    val loggedCount = remember(catalog, answersById) {
        countLoggedBehaviorsExcludingDailyNote(catalog, answersById)
    }
    val totalCount = catalog.size

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument)
            .navigationBarsPadding(),
    ) {
        GooseSubpageHeader(
            title = "Daily Journal",
            subtitle = "$dayKey · $loggedCount OF $totalCount LOGGED",
            onBack = onBack,
            instrumentMode = true,
        )
        GooseUnderlineTabs(
            items = JOURNAL_TAB_ITEMS,
            selected = activeTab,
            onSelect = { activeTab = it },
            backgroundColor = tokens.surfaceInstrument,
        )
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (activeTab) {
                JournalTab.CheckIn -> GooseJournalCheckIn(
                    activeDate = activeDate,
                    today = today,
                    onSelectDate = { activeDate = it },
                    catalog = catalog,
                    answersById = answersById,
                    dailyNoteText = dailyNoteText,
                    defaults = defaults,
                    pendingDefaults = pending,
                    timingState = timingState,
                    ready = ready,
                    loadError = loadError,
                    writeFailed = writeFailed,
                    onConfirmDraft = { confirmedProposals, caffeineDoses, mealTiming, noteText, saveNote, onFinished ->
                        if (!ready || busy) {
                            onFinished(false)
                            return@GooseJournalCheckIn
                        }
                        busy = true
                        writeFailed = false
                        scope.launch {
                            var succeeded = false
                            try {
                                val res = saveCheckInDraft(
                                    context = context,
                                    store = store,
                                    dayKey = dayKey,
                                    plannedBedtimeSec = timingState.metabolicLog?.bedtimeEpochSec ?: plannedBedtimeSec,
                                    confirmedProposals = confirmedProposals,
                                    caffeineDoses = caffeineDoses,
                                    mealTiming = mealTiming,
                                    dailyNoteText = noteText,
                                    saveDailyNote = saveNote,
                                    metabolicMutex = metabolicMutex,
                                )
                                succeeded = res.isSuccess
                                if (!succeeded) writeFailed = true
                                refresh()
                                timingRefreshTick++
                            } finally {
                                busy = false
                                onFinished(succeeded)
                            }
                        }
                    },
                    onApplyNormalDay = {
                        submit {
                            applyDefaults(pending, JournalRecurringDefaults.load(context), readCatalog())
                        }
                    },
                    onSetBooleanAnswer = { question, value ->
                        submit { setBooleanAnswer(question, value, readCatalog()) }
                    },
                    onSetNumericAnswer = { question, value ->
                        if (!ready || busy) return@GooseJournalCheckIn
                        busy = true
                        writeFailed = false
                        scope.launch {
                            try {
                                val result = withContext(Dispatchers.IO) {
                                    runCatchingCancellable {
                                        if (value == null) {
                                            store.deleteJournal(JOURNAL_DEVICE_ID, dayKey, question)
                                        } else {
                                            store.writeJournal(
                                                listOf(
                                                    JournalEntry(
                                                        deviceId = JOURNAL_DEVICE_ID,
                                                        day = dayKey,
                                                        question = question,
                                                        answeredYes = true,
                                                        numericValue = value,
                                                    ),
                                                ),
                                            )
                                        }
                                    }
                                }
                                if (result.isFailure) writeFailed = true
                                refresh()
                            } finally {
                                busy = false
                            }
                        }
                    },
                    onSetRecurringDefault = { question, value ->
                        defaults = JournalRecurringDefaults.set(context, question, value)
                    },
                    onRefineWithCoach = onRefineWithCoach,
                )
                JournalTab.Impact -> {
                    if (impactFailed) {
                        GooseStatusStrip(title = "Couldn’t load journal impact", detail = "Reopen Impact to try again.")
                    } else JournalImpactTabBody(
                        items = evaluation?.items,
                        onOpenCheckIn = { activeTab = JournalTab.CheckIn },
                        onOpenImpactDetail = { canonical, outcome ->
                            val shown = evaluation
                            if (shown != null) scope.launch {
                                val current = currentImpactKey()
                                onOpenImpactDetail(canonical, outcome) { selection.select(shown, current, canonical, outcome) }
                            }
                        },
                    )
                }
            }
            GooseBottomEdgeScrim(modifier = Modifier.align(Alignment.BottomCenter))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun JournalImpactTabBody(
    items: List<JournalImpactItemUi>?,
    onOpenCheckIn: () -> Unit,
    onOpenImpactDetail: (canonical: String, outcome: String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    var selectedOutcome by rememberSaveable { mutableStateOf(JournalImpactOutcomeFilter.ALL) }
    var noClearExpanded by rememberSaveable { mutableStateOf(false) }
    var showAllBuilding by rememberSaveable { mutableStateOf(false) }

    val partition = remember(items, selectedOutcome) {
        if (items.isNullOrEmpty()) null else partitionJournalImpactTiers(items, selectedOutcome)
    }
    val verifiedMaxAbs = remember(partition) {
        partition?.verifiedSignals
            ?.takeIf { it.isNotEmpty() }
            ?.maxOf { maxOf(abs(it.ciLow), abs(it.ciHigh), abs(it.effectDelta)) }
            ?.coerceAtLeast(1.0)
            ?: 1.0
    }
    val noClearMaxAbs = remember(partition) {
        partition?.noClearEffect
            ?.takeIf { it.isNotEmpty() }
            ?.maxOf { maxOf(abs(it.ciLow), abs(it.ciHigh), abs(it.effectDelta)) }
            ?.coerceAtLeast(1.0)
            ?: 1.0
    }
    val visibleBuilding = remember(partition, showAllBuilding) {
        val list = partition?.building.orEmpty()
        if (showAllBuilding || list.size <= 5) list else list.take(5)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 32.dp),
    ) {
        when {
            items == null -> {
                item(key = "impact_loading", contentType = "status") {
                    Column(modifier = Modifier.padding(16.dp)) {
                        GooseStatusStrip(
                            title = "Computing behavior impact",
                            detail = "Detrended 30d baseline · 95% block bootstrap CI",
                        )
                    }
                }
            }
            items.isEmpty() -> {
                item(key = "impact_empty", contentType = "empty") {
                    Column(modifier = Modifier.padding(16.dp)) {
                        GooseEmptyState(
                            title = "No impact data yet",
                            reason = "Log Yes and No days in Check-In to measure personal recovery associations.",
                            actionLabel = "CHECK-IN",
                            onAction = onOpenCheckIn,
                        )
                    }
                }
            }
            partition != null -> {
                // Outcome filter strip (ALL | HRV | RHR | SLEEP | RECOVERY)
                item(key = "impact_outcome_filters", contentType = "filter_strip") {
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        JournalImpactOutcomeFilter.entries.forEach { filter ->
                            val active = filter == selectedOutcome
                            val bg by animateColorAsState(
                                targetValue = if (active) tokens.contentPrimary else tokens.surfaceElevated,
                                animationSpec = GooseMotion.ColorTween,
                                label = "impact_filter_bg_${filter.name}",
                            )
                            val fg by animateColorAsState(
                                targetValue = if (active) tokens.contentOnPrimarySurface else tokens.contentSecondary,
                                animationSpec = GooseMotion.ColorTween,
                                label = "impact_filter_fg_${filter.name}",
                            )
                            Box(
                                modifier = Modifier
                                    .heightIn(min = 34.dp)
                                    .clip(GooseShapes.Pill)
                                    .background(bg)
                                    .border(
                                        width = 0.5.dp,
                                        color = if (active) tokens.contentPrimary else tokens.borderHairline,
                                        shape = GooseShapes.Pill,
                                    )
                                    .goosePressable(pressedScale = 0.96f, role = Role.Tab) {
                                        selectedOutcome = filter
                                    }
                                    .padding(horizontal = 12.dp, vertical = 7.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = filter.label,
                                    style = GooseType.MonoLabel.copy(
                                        color = fg,
                                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                    ),
                                )
                            }
                        }
                    }
                }

                // Tier 1: VERIFIED SIGNALS (fdrSignificant && excludesZero)
                item(key = "verified_header", contentType = "panel_header") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(tokens.surfaceInstrument),
                    ) {
                        GooseGridRule()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "VERIFIED SIGNALS",
                                style = GooseType.MonoLabel.copy(color = GooseColors.Muted),
                                maxLines = 1,
                            )
                            Text(
                                text = "${partition.verifiedSignals.size} FDR",
                                style = GooseType.MonoLabel.copy(
                                    color = if (partition.verifiedSignals.isNotEmpty()) tokens.signalRecoveryHigh else tokens.contentTertiary,
                                ),
                                maxLines = 1,
                            )
                        }
                    }
                }
                if (partition.verifiedSignals.isEmpty()) {
                    item(key = "verified_empty", contentType = "empty_text") {
                        val scopeText = if (selectedOutcome == JournalImpactOutcomeFilter.ALL) {
                            "No pairs pass BY-FDR with 95% CI excluding zero yet."
                        } else {
                            "No ${selectedOutcome.label} pairs pass BY-FDR with 95% CI excluding zero yet."
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(tokens.surfaceInstrument)
                                .padding(horizontal = 16.dp),
                        ) {
                            Text(
                                text = scopeText,
                                style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                            )
                        }
                    }
                } else {
                    itemsIndexed(
                        items = partition.verifiedSignals,
                        key = { idx, row -> "verified_${row.canonical}|${row.outcome}|${row.lagLabel}_$idx" },
                        contentType = { _, _ -> "impact_ranked" },
                    ) { idx, row ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(tokens.surfaceInstrument)
                                .padding(horizontal = 16.dp),
                        ) {
                            JournalImpactRankedRow(
                                row = row,
                                maxAbs = verifiedMaxAbs,
                                onClick = { onOpenImpactDetail(row.canonical, row.outcome) },
                            )
                            if (idx < partition.verifiedSignals.lastIndex) {
                                Spacer(Modifier.height(12.dp))
                                GooseGridRule()
                                Spacer(Modifier.height(12.dp))
                            }
                        }
                    }
                }
                item(key = "verified_footer", contentType = "panel_footer") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(tokens.surfaceInstrument),
                    ) {
                        Spacer(Modifier.height(14.dp))
                        GooseGridRule()
                    }
                    Spacer(Modifier.height(12.dp))
                }

                // Tier 2: NO CLEAR EFFECT (collapsed accordion; virtualized on expand!)
                if (partition.noClearEffect.isNotEmpty()) {
                    item(key = "noclear_header", contentType = "accordion_header") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(tokens.surfaceInstrument),
                        ) {
                            GooseGridRule()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .goosePressable(pressedScale = 0.985f, role = Role.Button) {
                                        noClearExpanded = !noClearExpanded
                                    }
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "NO CLEAR EFFECT (${partition.noClearEffect.size} PAIRS) · CI SPANS 0 OR FAILS FDR",
                                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(Modifier.width(8.dp))
                                Icon(
                                    imageVector = if (noClearExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                    contentDescription = if (noClearExpanded) "Collapse no clear effect pairs" else "Expand no clear effect pairs",
                                    tint = tokens.contentTertiary,
                                )
                            }
                        }
                    }
                    if (noClearExpanded) {
                        itemsIndexed(
                            items = partition.noClearEffect,
                            key = { idx, row -> "noclear_${row.canonical}|${row.outcome}|${row.lagLabel}_$idx" },
                            contentType = { _, _ -> "impact_ranked" },
                        ) { idx, row ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(tokens.surfaceInstrument)
                                    .padding(
                                        start = 16.dp,
                                        end = 16.dp,
                                        top = if (idx == 0) 8.dp else 0.dp,
                                        bottom = if (idx == partition.noClearEffect.lastIndex) 8.dp else 0.dp,
                                    ),
                            ) {
                                JournalImpactRankedRow(
                                    row = row,
                                    maxAbs = noClearMaxAbs,
                                    onClick = { onOpenImpactDetail(row.canonical, row.outcome) },
                                )
                                if (idx < partition.noClearEffect.lastIndex) {
                                    Spacer(Modifier.height(12.dp))
                                    GooseGridRule()
                                    Spacer(Modifier.height(12.dp))
                                }
                            }
                        }
                    }
                    item(key = "noclear_footer", contentType = "panel_footer") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(tokens.surfaceInstrument),
                        ) {
                            GooseGridRule()
                        }
                        Spacer(Modifier.height(12.dp))
                    }
                }

                // Tier 3: BUILDING SAMPLE SIZE (virtualized silent 10-tick rails)
                if (partition.building.isNotEmpty()) {
                    item(key = "building_header", contentType = "panel_header") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(tokens.surfaceInstrument),
                        ) {
                            GooseGridRule()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "BUILDING SAMPLE SIZE",
                                    style = GooseType.MonoLabel.copy(color = GooseColors.Muted),
                                    maxLines = 1,
                                )
                                Text(
                                    text = "${partition.building.size} TRACKED",
                                    style = GooseType.MonoLabel.copy(color = GooseColors.Muted),
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    itemsIndexed(
                        items = visibleBuilding,
                        key = { idx, row -> "building_${row.canonical}|${row.outcome}_$idx" },
                        contentType = { _, _ -> "impact_building" },
                    ) { idx, row ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(tokens.surfaceInstrument)
                                .padding(horizontal = 16.dp),
                        ) {
                            JournalImpactBuildingRow(
                                row = row,
                                onClick = { onOpenImpactDetail(row.canonical, row.outcome) },
                            )
                            if (idx < visibleBuilding.lastIndex) {
                                Spacer(Modifier.height(10.dp))
                                GooseGridRule()
                                Spacer(Modifier.height(10.dp))
                            }
                        }
                    }
                    if (partition.building.size > 5) {
                        item(key = "building_toggle", contentType = "toggle_button") {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(tokens.surfaceInstrument)
                                    .padding(horizontal = 16.dp),
                            ) {
                                Spacer(Modifier.height(12.dp))
                                GooseGridRule()
                                Spacer(Modifier.height(8.dp))
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 44.dp)
                                        .goosePressable(pressedScale = 0.985f, role = Role.Button) {
                                            showAllBuilding = !showAllBuilding
                                        },
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = if (showAllBuilding) "SHOW TOP 5" else "SHOW ALL ${partition.building.size} TRACKED",
                                        style = GooseType.MonoLabel.copy(color = tokens.contentSecondary),
                                    )
                                }
                            }
                        }
                    }
                    item(key = "building_footer", contentType = "panel_footer") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(tokens.surfaceInstrument),
                        ) {
                            Spacer(Modifier.height(14.dp))
                            GooseGridRule()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun JournalImpactRankedRow(
    row: JournalImpactItemUi.ImpactRanked,
    maxAbs: Double,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val barColor = when {
        !row.excludesZero || !row.fdrSignificant -> tokens.contentTertiary
        row.isPositiveForOutcome -> tokens.signalRecoveryHigh
        else -> tokens.signalRecoveryLow
    }
    val deltaText = remember(row.outcome, row.effectDelta) {
        formatImpactDeltaWithUnit(row.outcome, row.effectDelta)
    }
    val metaLine = remember(row.ciLow, row.ciHigh, row.nYes, row.nNo, row.fdrSignificant) {
        val ciText = String.format(Locale.US, "95%% CI [%+.1f, %+.1f]", row.ciLow, row.ciHigh)
        val fdrSummary = if (row.fdrSignificant) "BY-FDR" else null
        listOfNotNull(ciText, "${row.nYes}Y / ${row.nNo}N", fdrSummary).joinToString(" · ")
    }
    val borderGridRule = tokens.borderGridRule
    val contentTertiary = tokens.contentTertiary
    val contentPrimary = tokens.contentPrimary
    val barModifier = remember(
        row.effectDelta,
        row.ciLow,
        row.ciHigh,
        maxAbs,
        barColor,
        borderGridRule,
        contentTertiary,
        contentPrimary,
    ) {
        Modifier.drawWithCache {
            val midX = size.width / 2f
            val midY = size.height / 2f
            val halfW = (size.width / 2f) - 4.dp.toPx()
            val ruleStroke = 1.dp.toPx()
            val whiskerStroke = 1.2.dp.toPx()
            val tickInset = 1.dp.toPx()
            val barHalfH = 3.dp.toPx()
            val barH = 6.dp.toPx()
            val barCorner = CornerRadius(2.dp.toPx(), 2.dp.toPx())
            val deltaX = midX + ((row.effectDelta / maxAbs).coerceIn(-1.0, 1.0).toFloat() * halfW)
            val left = minOf(midX, deltaX)
            val barW = abs(deltaX - midX).coerceAtLeast(2.dp.toPx())
            val barTopLeft = Offset(left, midY - barHalfH)
            val barSize = Size(barW, barH)
            val ciLoX = midX + ((row.ciLow / maxAbs).coerceIn(-1.0, 1.0).toFloat() * halfW)
            val ciHiX = midX + ((row.ciHigh / maxAbs).coerceIn(-1.0, 1.0).toFloat() * halfW)
            val ciColor = contentPrimary.copy(alpha = 0.7f)
            onDrawBehind {
                drawLine(
                    color = borderGridRule,
                    start = Offset(0f, midY),
                    end = Offset(size.width, midY),
                    strokeWidth = ruleStroke,
                )
                drawLine(
                    color = contentTertiary,
                    start = Offset(midX, tickInset),
                    end = Offset(midX, size.height - tickInset),
                    strokeWidth = ruleStroke,
                )
                drawRoundRect(
                    color = barColor,
                    topLeft = barTopLeft,
                    size = barSize,
                    cornerRadius = barCorner,
                )
                drawLine(
                    color = ciColor,
                    start = Offset(ciLoX, midY),
                    end = Offset(ciHiX, midY),
                    strokeWidth = whiskerStroke,
                )
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .goosePressable(pressedScale = 0.985f, onClick = onClick)
            .padding(vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(row.displayName, style = GooseType.CardTitle.copy(color = tokens.contentPrimary))
                Text(
                    text = "${row.outcome.uppercase(Locale.US)} · ${row.lagLabel.uppercase(Locale.US)}",
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                )
            }
            Text(
                text = deltaText,
                style = GooseType.MonoValue.copy(color = barColor),
            )
        }
        Spacer(Modifier.height(8.dp))
        row.balanceBadge?.let { Text(it, style = GooseType.MonoCaption.copy(color = tokens.contentSecondary)) }
        // Diverging horizontal bar centered at 0 with 95% CI whisker (cached draw phase)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(14.dp)
                .then(barModifier),
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = metaLine,
            style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
        )
        row.correction?.let { Text(it, style = GooseType.MonoCaption.copy(color = tokens.contentTertiary)) }
    }
}

/** Silent 10-tick progress row for `min(nYes, nNo) in 1..9`: zero delta, zero CI, zero prose. */
@Composable
private fun JournalImpactBuildingRow(
    row: JournalImpactItemUi.ImpactBuilding,
    onClick: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .goosePressable(pressedScale = 0.985f, onClick = onClick)
            .padding(vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(row.displayName, style = GooseType.TabularSmall.copy(color = tokens.contentPrimary))
                Text(
                    text = row.outcome.uppercase(Locale.US),
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                )
            }
            Text(
                text = "${row.minGroupCount}/${row.target}",
                style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
            )
        }
        Spacer(Modifier.height(6.dp))
        GooseMicroTickBar(
            fraction = row.minGroupCount.toFloat() / row.target.toFloat(),
            accent = tokens.contentSecondary,
            segments = row.target,
            height = 8.dp,
        )
    }
}

internal fun computeRollingRmssdMs(rrIntervalsMs: List<Int>): Double? {
    if (rrIntervalsMs.size < 2) return null
    var sumSq = 0.0
    var count = 0
    for (i in 1 until rrIntervalsMs.size) {
        val diff = (rrIntervalsMs[i] - rrIntervalsMs[i - 1]).toDouble()
        sumSq += diff * diff
        count++
    }
    return if (count > 0) sqrt(sumSq / count.toDouble()) else null
}

/**
 * Layer B Live HR, R-R interval telemetry, and launchers for native Stress Monitor & Guided Breathwork.
 * Requests real-time HR on entry and releases cleanly on dispose.
 */
@Composable
fun GooseLiveHrStressScreen(
    viewModel: AppViewModel,
    onBack: () -> Unit,
    onOpenStress: () -> Unit,
    onOpenBreathe: () -> Unit,
    onOpenStrapHub: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val linkHeader by remember(viewModel) {
        viewModel.live.map { it.connected to it.linkState }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = viewModel.live.value.let { it.connected to it.linkState })
    val (connected, linkState) = linkHeader

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(viewModel, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.requestRealtimeHr()
            try {
                kotlinx.coroutines.awaitCancellation()
            } finally {
                viewModel.releaseRealtimeHr()
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument)
            .navigationBarsPadding(),
    ) {
        GooseSubpageHeader(
            title = "Live HR & Stress",
            subtitle = if (connected) "LINK: ${linkState.uppercase()}" else "STRAP OFFLINE",
            onBack = onBack,
            instrumentMode = true,
        )
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 32.dp),
            ) {
                item(key = "live_cardiac_panel", contentType = "panel") {
                    LiveCardiacStreamPanel(viewModel = viewModel)
                    Spacer(Modifier.height(10.dp))
                }
                item(key = "live_rr_panel", contentType = "panel") {
                    LiveRrOscilloscopePanel(
                        viewModel = viewModel,
                        onOpenStrapHub = onOpenStrapHub,
                    )
                    Spacer(Modifier.height(10.dp))
                }
                item(key = "stress_tools_section", contentType = "tools") {
                    Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                        GooseSectionHeader(title = "STRESS & RECOVERY TOOLS")
                        GooseHairlineRow(
                            icon = Icons.Rounded.SelfImprovement,
                            iconTint = tokens.contentSecondary,
                            title = "Daytime Stress Monitor",
                            subtitle = "Continuous HR + HRV stress curve across your day",
                            onClick = onOpenStress,
                        )
                        GooseHairlineDivider()
                        GooseHairlineRow(
                            icon = Icons.Rounded.Air,
                            iconTint = tokens.contentSecondary,
                            title = "Guided Breathwork",
                            subtitle = "Relax 4-6, Coherence 5.5, Box 4-4-4-4 & deep exhale",
                            onClick = onOpenBreathe,
                        )
                        GooseHairlineDivider()
                        if (!connected) {
                            GooseHairlineRow(
                                icon = Icons.Rounded.Watch,
                                iconTint = tokens.contentSecondary,
                                title = "Open MG Strap Hub",
                                subtitle = "Connect, inspect BLE bond state, or trigger Peek sync",
                                onClick = onOpenStrapHub,
                            )
                            GooseHairlineDivider()
                        }
                    }
                }
            }
            GooseBottomEdgeScrim(modifier = Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
private fun LiveCardiacStreamPanel(viewModel: AppViewModel) {
    val tokens = GooseTheme.tokens
    val live by viewModel.live.collectAsStateWithLifecycle()
    val bpm by viewModel.bpm.collectAsStateWithLifecycle()
    val currentBpm = bpm ?: live.heartRate
    val latestRrMs = live.rrRecent.lastOrNull()
    val linkStatusLabel = when {
        live.streamingLiveHR -> "STREAMING LIVE"
        live.connected -> "CONNECTED · AWAITING HR"
        else -> "STRAP OFFLINE"
    }
    val streamCellValue = when {
        live.streamingLiveHR -> "LIVE"
        live.connected && currentBpm != null -> "ACTIVE"
        live.connected -> "IDLE"
        else -> "OFF"
    }
    val linkStatusColor = when {
        live.streamingLiveHR || (live.connected && currentBpm != null) -> tokens.signalRecoveryHigh
        live.connected -> tokens.signalRecoveryMid
        else -> tokens.contentTertiary
    }
    val hairlineColor = tokens.borderHairline

    GooseInstrumentPanel(
        title = "REAL-TIME CARDIAC STREAM",
        trailing = linkStatusLabel,
        trailingColor = linkStatusColor,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = currentBpm?.toString() ?: "—",
                    style = GooseType.MonoHero.copy(fontSize = 54.sp, lineHeight = 58.sp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "BPM",
                    style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }
            Box(
                modifier = Modifier
                    .padding(bottom = 12.dp)
                    .size(9.dp)
                    .clip(CircleShape)
                    .background(if (currentBpm != null) tokens.signalRecoveryLow else tokens.contentTertiary),
            )
        }
        Spacer(Modifier.height(14.dp))
        GooseHairlineDivider()
        // 3-cell BPM | R-R ms | STREAM telemetry grid (drawBehind hairlines avoid IntrinsicSize.Min)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .drawBehind {
                    val stroke = 0.5.dp.toPx()
                    val x1 = size.width / 3f
                    val x2 = size.width * 2f / 3f
                    drawLine(hairlineColor, Offset(x1, 0f), Offset(x1, size.height), strokeWidth = stroke)
                    drawLine(hairlineColor, Offset(x2, 0f), Offset(x2, size.height), strokeWidth = stroke)
                },
        ) {
            LiveTelemetryCell(
                label = "BPM",
                value = currentBpm?.toString() ?: "—",
                valueColor = tokens.contentPrimary,
                modifier = Modifier.weight(1f),
            )
            LiveTelemetryCell(
                label = "R-R ms",
                value = latestRrMs?.toString() ?: "—",
                valueColor = tokens.contentPrimary,
                modifier = Modifier.weight(1f),
            )
            LiveTelemetryCell(
                label = "STREAM",
                value = streamCellValue,
                valueColor = linkStatusColor,
                modifier = Modifier.weight(1f),
            )
        }
        GooseHairlineDivider()
    }
}

@Composable
private fun LiveRrOscilloscopePanel(
    viewModel: AppViewModel,
    onOpenStrapHub: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val rrSlice by remember(viewModel) {
        viewModel.live.map { Triple(it.connected, it.streamingLiveHR, it.rrRecent) }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = viewModel.live.value.let { Triple(it.connected, it.streamingLiveHR, it.rrRecent) })
    val (connected, streamingLiveHR, rrRecent) = rrSlice
    val scopeWindow = remember(rrRecent) { rrRecent.takeLast(24) }
    val recentStrip = remember(scopeWindow) { scopeWindow.takeLast(6) }
    val rollingRmssd = remember(scopeWindow) { computeRollingRmssdMs(scopeWindow) }

    GooseInstrumentPanel(
        title = "R-R BEAT OSCILLOSCOPE",
        trailing = rollingRmssd?.let { "RMSSD ${it.roundToInt()} ms" } ?: "LOCAL BLE",
        trailingColor = if (rollingRmssd != null) tokens.signalLabActive else tokens.contentTertiary,
    ) {
        if (scopeWindow.isEmpty()) {
            GooseStatusStrip(
                title = if (connected) "Awaiting live R-R beats" else "Strap offline",
                detail = if (connected) "No beat intervals received on this link yet"
                else "Connect WHOOP strap in MG Strap Hub to stream",
                actionLabel = if (!connected) "STRAP" else null,
                onAction = if (!connected) onOpenStrapHub else null,
            )
        } else {
            LiveRrOscilloscopeFrame(
                samplesMs = scopeWindow,
                traceColor = if (streamingLiveHR) tokens.signalRecoveryHigh else tokens.signalStrain,
            )
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = recentStrip.joinToString(" · ") { "$it" } + " ms",
                    style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentSecondary),
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "${scopeWindow.size} BEATS",
                    style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = tokens.contentTertiary),
                )
            }
        }
    }
}

@Composable
private fun LiveTelemetryCell(
    label: String,
    value: String,
    valueColor: Color,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = modifier.padding(vertical = 10.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = label,
            style = GooseType.MonoLabel.copy(fontSize = 8.5.sp, color = tokens.contentTertiary),
            maxLines = 1,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = value,
            style = GooseType.MonoMetric.copy(fontSize = 16.sp, color = valueColor),
            maxLines = 1,
        )
    }
}

@Composable
internal fun LiveRrOscilloscopeFrame(
    samplesMs: List<Int>,
    traceColor: Color,
) {
    val tokens = GooseTheme.tokens
    val textMeasurer = rememberTextMeasurer()
    val yLabelStyle = remember(tokens.contentTertiary) {
        GooseType.MonoCaption.copy(fontSize = 9.sp, color = tokens.contentTertiary)
    }
    val (lo, hi) = remember(samplesMs) {
        val minVal = ((samplesMs.minOrNull() ?: 600) - 40).coerceAtLeast(300).toDouble()
        val maxVal = ((samplesMs.maxOrNull() ?: 1000) + 40).coerceAtLeast(minVal.toInt() + 120).toDouble()
        minVal to maxVal
    }
    val mid = (lo + hi) * 0.5
    val span = (hi - lo).coerceAtLeast(1.0)
    val borderHairline = tokens.borderHairline
    val surfaceCanvas = tokens.surfaceCanvas
    val scopeModifier = remember(
        samplesMs,
        lo,
        hi,
        traceColor,
        borderHairline,
        surfaceCanvas,
        yLabelStyle,
        textMeasurer,
    ) {
        Modifier.drawWithCache {
            val rightLabelW = 34.dp.toPx()
            val w = (size.width - rightLabelW).coerceAtLeast(40f)
            val padY = 8.dp.toPx()
            val plotH = (size.height - padY * 2f).coerceAtLeast(24f)
            fun yFor(v: Double): Float = padY + plotH * (1f - ((v - lo) / span).toFloat().coerceIn(0f, 1f))

            val gridDash = PathEffect.dashPathEffect(floatArrayOf(4f, 6f))
            val gridStroke = 0.5.dp.toPx()
            val labelPadX = 6.dp.toPx()
            val gridLines = listOf(hi, mid, lo).map { tv ->
                val gy = yFor(tv)
                val measured = textMeasurer.measure("${tv.roundToInt()}", style = yLabelStyle)
                val topLeft = Offset(
                    x = w + labelPadX,
                    y = (gy - measured.size.height / 2f).coerceIn(0f, (size.height - measured.size.height).coerceAtLeast(0f)),
                )
                Triple(gy, tv != lo, measured to topLeft)
            }

            var singlePt: Offset? = null
            var linePath: Path? = null
            var fillPath: Path? = null
            var fillBrush: Brush? = null
            var lineStroke: Stroke? = null
            var endPt: Offset? = null
            val singleOuterR = 5.dp.toPx()
            val singleInnerR = 3.2.dp.toPx()
            val endOuterR = 4.5.dp.toPx()
            val endInnerR = 3.dp.toPx()

            if (samplesMs.size == 1) {
                singlePt = Offset(w * 0.5f, yFor(samplesMs.first().toDouble()))
            } else if (samplesMs.size > 1) {
                val pts = samplesMs.mapIndexed { idx, rr ->
                    val x = (idx.toFloat() / (samplesMs.size - 1).coerceAtLeast(1)) * w
                    Offset(x, yFor(rr.toDouble()))
                }
                linePath = Path().apply {
                    pts.forEachIndexed { idx, p -> if (idx == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y) }
                }
                fillPath = Path().apply {
                    moveTo(pts.first().x, padY + plotH)
                    pts.forEach { p -> lineTo(p.x, p.y) }
                    lineTo(pts.last().x, padY + plotH)
                    close()
                }
                fillBrush = Brush.verticalGradient(listOf(traceColor.copy(alpha = 0.16f), Color.Transparent))
                lineStroke = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round)
                endPt = pts.last()
            }

            onDrawBehind {
                for ((gy, dashed, labelPair) in gridLines) {
                    drawLine(
                        color = borderHairline,
                        start = Offset(0f, gy),
                        end = Offset(w, gy),
                        strokeWidth = gridStroke,
                        pathEffect = if (dashed) gridDash else null,
                    )
                    drawText(textLayoutResult = labelPair.first, topLeft = labelPair.second)
                }
                val sp = singlePt
                if (sp != null) {
                    drawCircle(color = surfaceCanvas, radius = singleOuterR, center = sp)
                    drawCircle(color = traceColor, radius = singleInnerR, center = sp)
                } else {
                    val lp = linePath
                    val fp = fillPath
                    val fb = fillBrush
                    val ls = lineStroke
                    val ep = endPt
                    if (lp != null && fp != null && fb != null && ls != null && ep != null) {
                        drawPath(path = fp, brush = fb)
                        drawPath(path = lp, color = traceColor, style = ls)
                        drawCircle(color = surfaceCanvas, radius = endOuterR, center = ep)
                        drawCircle(color = traceColor, radius = endInnerR, center = ep)
                    }
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(tokens.surfaceCanvas)
            .border(0.5.dp, tokens.borderGridRule, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(104.dp)
                .then(scopeModifier),
        )
    }
}
