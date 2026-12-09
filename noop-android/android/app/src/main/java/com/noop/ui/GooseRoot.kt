package com.noop.ui

import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.Popup
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.BiohackStoreProvider
import com.noop.core.CoreReaderState
import com.noop.data.WorkoutRow
import com.noop.prefs.NoopPrefs
import com.noop.ui.biohack.CoreFoodIntakeBackend
import com.noop.ui.biohack.GooseIntakeCaptureTab
import com.noop.ui.biohack.GoosePkTab
import com.noop.ui.biohack.SubstancesUndoFooter
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.biohack.pendingIntakeReceipts
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.designsystem.weekDayLabel
import com.noop.ui.device.GooseEcgCaptureSheet
import com.noop.ui.device.LocalBiometricHistoryProvenance
import com.noop.ui.device.readLocalBiometricHistoryProvenance
import com.noop.ui.goose.ChartDoseMarkTarget
import com.noop.ui.goose.GooseMotion
import com.noop.ui.goose.GooseSubpageHeader
import com.noop.ui.goose.GooseTopBar
import com.noop.ui.nutrition.FoodCaptureSheet
import com.noop.ui.nutrition.FoodCaptureSubView
import com.noop.ui.sleep.GooseAddNapSheet
import com.noop.ui.sleep.GooseSleepScreen
import com.noop.ui.sleep.NAP_NOT_SAVED
import com.noop.ui.strain.ManualWorkoutSheet
import com.noop.ui.strain.StartWorkoutSheet
import com.noop.ui.today.GooseActionSheet
import com.noop.ui.today.GooseDayTimelineScreen
import com.noop.ui.twin.TwinPortalNavBus
import kotlinx.coroutines.launch
import java.time.LocalDate

/** Root navigation shell for Goose's C -> A -> B Progressive Precision interface. */
@Composable
internal fun GooseRoot(
    viewModel: AppViewModel,
    deepLinks: GooseDeepLinkBus,
    externalModalOpen: Boolean = false,
) {
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    LaunchedEffect(coreRevision) { viewModel.loadWorkouts() }

    var deletedDose by remember { mutableStateOf<UndoableCommitReceipt?>(null) }
    val scope = rememberCoroutineScope()
    val workouts by viewModel.workouts.collectAsStateWithLifecycle()
    val presentWorkout by viewModel.presentActiveWorkout.collectAsStateWithLifecycle()

    var selectedTab by rememberSaveable { mutableStateOf(GooseTab.Today) }
    var trendsSegment by rememberSaveable { mutableStateOf(TrendsSegment.Trends) }
    var selectedEpochDay by rememberSaveable { mutableStateOf(logicalDayNow().toEpochDay()) }
    var nextEntryId by rememberSaveable { mutableStateOf(1L) }
    var actionSheetOpen by rememberSaveable { mutableStateOf(false) }
    var startWorkoutOpen by rememberSaveable { mutableStateOf(false) }
    var logMealOpen by rememberSaveable { mutableStateOf(false) }
    var logMealInitialSubView by rememberSaveable { mutableStateOf(FoodCaptureSubView.Main) }
    var manualWorkoutOpen by rememberSaveable { mutableStateOf(false) }
    var addNapOpen by rememberSaveable { mutableStateOf(false) }
    var addNapError by remember { mutableStateOf<String?>(null) }
    var actionSheetInitialTab by rememberSaveable { mutableStateOf<GooseIntakeCaptureTab?>(null) }
    var ecgSheetOpen by rememberSaveable { mutableStateOf(false) }

    val todayListState = rememberLazyListState()
    val trendsListState = rememberLazyListState()
    val healthMonitorListState = rememberLazyListState()
    val moreListState = rememberLazyListState()
    val saveableStateHolder = rememberSaveableStateHolder()

    val stack = rememberSaveable(
        saver = listSaver(
            save = { list -> list.mapNotNull(::encodeEntry) },
            restore = { saved ->
                mutableStateListOf<GooseStackEntry>().apply {
                    saved.mapNotNull { decodeEntry(it, workouts) }.forEach(::add)
                }
            },
        ),
    ) { mutableStateListOf<GooseStackEntry>() }

    fun push(route: GooseRoute) = pushStackRoute(stack, { nextEntryId++ }, route)
    fun pushDrilldown(target: GooseDrilldownRoute, workoutSnapshot: WorkoutRow? = null) {
        val current = stack.mapNotNull { (it.second as? GooseRoute.Drilldown)?.target }
        val next = GooseDrilldownRouter.navigate(current, GooseNavEvent.Push(target))
        if (next.size > current.size || stack.lastOrNull()?.second !is GooseRoute.Drilldown) {
            push(GooseRoute.Drilldown(target = target, workoutSnapshot = workoutSnapshot))
        }
    }
    fun updateEntryDrilldown(entryId: Long, transform: (GooseDrilldownRoute) -> GooseDrilldownRoute) {
        val idx = stack.indexOfFirst { it.first == entryId }
        val existing = stack.getOrNull(idx)?.second as? GooseRoute.Drilldown ?: return
        val updated = GooseDrilldownRouter.navigate(listOf(existing.target), GooseNavEvent.UpdateTop(transform)).lastOrNull() ?: return
        if (updated != existing.target) stack[idx] = stack[idx].first to existing.copy(target = updated)
    }
    fun pop() = popStackEntry(stack, saveableStateHolder)
    fun openDoseMark(target: ChartDoseMarkTarget) {
        push(when (target) {
            is ChartDoseMarkTarget.Dose -> GooseRoute.DoseDetail(target.doseId, target.epochDay)
            is ChartDoseMarkTarget.Day -> GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, target.epochDay)
        })
    }
    fun jumpToDay(date: LocalDate) { selectedEpochDay = date.toEpochDay(); clearNavStack(stack, saveableStateHolder); selectedTab = GooseTab.Today }
    /** Go to day from a chart: push a dated Day visit above the chart so Back returns to it with its pin. */
    fun openDayVisit(date: LocalDate) {
        pushDrilldown(GooseDrilldownRoute.DayTimeline(date.toEpochDay()))
    }
    fun askCoach(title: String, summary: String) { CoachHandoff.pendingCard = title to summary; push(GooseRoute.Coach) }

    LaunchedEffect(presentWorkout) { if (presentWorkout && viewModel.consumeActiveWorkoutRequest()) push(GooseRoute.LiveWorkout) }
    val pendingTwinPortal by TwinPortalNavBus.pendingPortal.collectAsStateWithLifecycle()
    LaunchedEffect(pendingTwinPortal) {
        val portal = TwinPortalNavBus.consume() ?: return@LaunchedEffect
        val (route, drilldown) = resolveTwinPortalTarget(portal, selectedEpochDay)
        if (route != null) push(route) else if (drilldown != null) pushDrilldown(drilldown)
    }

    val overlayRegistry = remember { GooseOverlayBlockerRegistry() }
    val profileSessionHolder = rememberSaveable(saver = UnifiedDayProfileSessionHolder.Saver) { UnifiedDayProfileSessionHolder() }
    var todayEpochDay by remember { mutableLongStateOf(logicalDayNow().toEpochDay()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        val now = logicalDayNow().toEpochDay()
        selectedEpochDay = followToday(selectedEpochDay, todayEpochDay, now)
        todayEpochDay = now
    }
    val today = LocalDate.ofEpochDay(todayEpochDay)
    val selectedDate = LocalDate.ofEpochDay(selectedEpochDay)
    val topEntry = stack.lastOrNull()
    val navSnapshot = GooseNavSnapshot(stack.size, topEntry?.first, topEntry?.second)
    val activeBlockers = buildRootLandscapeBlockers(
        overlayRegistry.activeBlockers, actionSheetOpen, startWorkoutOpen, manualWorkoutOpen,
        logMealOpen, addNapOpen, ecgSheetOpen, externalModalOpen,
    )
    val pendingShortcut by deepLinks.pending.collectAsStateWithLifecycle()
    val shortcutCanOpen = activeBlockers.isEmpty()
    LaunchedEffect(pendingShortcut, shortcutCanOpen) {
        val shortcut = pendingShortcut ?: return@LaunchedEffect
        if (!shortcutCanOpen || !deepLinks.consume(shortcut)) return@LaunchedEffect
        jumpToDay(logicalDayNow())
        when (shortcut) {
            GooseShortcut.Food -> logMealOpen = true
            GooseShortcut.Dose -> { actionSheetInitialTab = GooseIntakeCaptureTab.DOSE_AND_STACK; actionSheetOpen = true }
            GooseShortcut.Ecg -> ecgSheetOpen = true
            GooseShortcut.Today -> Unit
        }
    }
    // A widget or notification link: Today underneath, the linked page on top. An unknown or forged route opens Today.
    val pendingRoute by deepLinks.pendingRoute.collectAsStateWithLifecycle()
    LaunchedEffect(pendingRoute, shortcutCanOpen) {
        val raw = pendingRoute ?: return@LaunchedEffect
        if (!shortcutCanOpen || !deepLinks.consumeRoute(raw)) return@LaunchedEffect
        jumpToDay(logicalDayNow())
        runCatching { decodeRoute(raw, workouts) }.getOrNull()?.takeIf { it.isLinkable() }?.let { route ->
            route.dockedTab()?.let { selectedTab = it } ?: push(route)
        }
    }
    val landscapeDecision = GooseLandscapeStateMachine.evaluate(
        GooseLandscapeContext(
            LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE,
            selectedTab, topEntry?.second, selectedEpochDay, activeBlockers,
        ),
    )
    val recoveryContext = LocalContext.current.applicationContext
    val pureOled by NoopPrefs.pureOledFlow(recoveryContext).collectAsStateWithLifecycle(NoopPrefs.pureOled(recoveryContext))
    val highContrast by NoopPrefs.highContrastFlow(recoveryContext).collectAsStateWithLifecycle(NoopPrefs.highContrast(recoveryContext))
    var restoredReceipts by remember { mutableStateOf(emptyList<UndoableCommitReceipt>()) }
    LaunchedEffect(recoveryContext) {
        restoredReceipts = BiohackStoreProvider.readPendingRecovery(recoveryContext) { store, io ->
            pendingIntakeReceipts(store, CoreFoodIntakeBackend(recoveryContext), System.currentTimeMillis(), io = io)
        }
    }
    (deletedDose ?: restoredReceipts.firstOrNull())?.let { receipt ->
        val dismiss: () -> Unit = { deletedDose = null; restoredReceipts = restoredReceipts.filterNot { it.receiptId == receipt.receiptId } }
        Popup(alignment = Alignment.BottomCenter) { SubstancesUndoFooter(receipt, onUndone = dismiss, onExpired = dismiss) }
    }

    BackHandler(enabled = landscapeDecision.shouldInterceptRootBack(stack.isNotEmpty(), selectedTab)) {
        if (landscapeDecision.shouldMutateNavOnRootBack(stack.isNotEmpty(), selectedTab)) {
            if (stack.isNotEmpty()) pop() else selectedTab = GooseTab.Today
        }
    }
    GooseSnapshotPrewarmEffect(
        viewModel = viewModel, selectedDate = selectedDate,
        enabled = selectedTab == GooseTab.Today && stack.isEmpty() && activeBlockers.isEmpty() &&
            !landscapeDecision.fullScreenDailyProfileActive,
    )
    GooseImmersiveSystemBarsEffect(immersiveActive = landscapeDecision.hideSystemBars)

    GooseTheme(pureOled = pureOled, highContrast = highContrast) {
        val tokens = GooseTheme.tokens
        CompositionLocalProvider(
            LocalGooseOverlayBlockerRegistry provides overlayRegistry,
            LocalGooseLandscapeFullScreenActive provides landscapeDecision.fullScreenDailyProfileActive,
        ) {
            Box(
                modifier = Modifier.fillMaxSize().background(
                    if (landscapeDecision.fullScreenDailyProfileActive) tokens.surfaceInstrument else tokens.surfaceCanvas,
                ),
            ) {
                AnimatedContent(
                    targetState = navSnapshot, contentKey = { it.second ?: -1L },
                    transitionSpec = { GooseMotion.drillTransition(isPush = targetState.first > initialState.first) },
                    label = "goose_route_transition",
                ) { snap ->
                    val activeRoute = snap.third
                    val activeEntryId = snap.second
                    if (activeRoute == null || activeEntryId == null) {
                        saveableStateHolder.SaveableStateProvider(key = ROOT_TABS_STATE_KEY) {
                            Column(modifier = Modifier.fillMaxSize()) {
                                // Doses and Food draw their own page header, status-bar inset included.
                                if (!landscapeDecision.hideTopBarAndDateHeader && selectedTab != GooseTab.Doses && selectedTab != GooseTab.Food) {
                                    GooseTabTopBar(
                                        viewModel, selectedTab, selectedDate, today, todayListState, moreListState,
                                        onPrevDay = { selectedEpochDay -= 1L },
                                        onNextDay = { if (selectedDate.isBefore(today)) selectedEpochDay += 1L },
                                        onResetToday = { selectedEpochDay = today.toEpochDay() },
                                        onOpenSettings = { push(GooseRoute.Settings) }, onOpenStrapHub = { push(GooseRoute.StrapHub) },
                                        onActionClick = { actionSheetOpen = true },
                                        onOpenTelemetryGrid = if (selectedTab != GooseTab.More) {
                                            { pushDrilldown(GooseDrilldownRoute.DayTimeline(selectedEpochDay)) }
                                        } else null,
                                    )
                                }
                                GooseRootTabsSection(
                                    viewModel, selectedTab, { selectedTab = it }, trendsSegment, { trendsSegment = it },
                                    selectedDate, selectedEpochDay,
                                    todayListState, trendsListState, healthMonitorListState, moreListState,
                                    scope, landscapeDecision.hideBottomNavigationDock,
                                    ::push, { pushDrilldown(it) }, onJumpToDay = ::openDayVisit, onAskCoach = ::askCoach,
                                    onOpenConciergeNav = { t -> dispatchConciergeNavTarget(t, selectedEpochDay, ::push, { pushDrilldown(it) }) { sub -> logMealInitialSubView = sub; logMealOpen = true } },
                                    onOpenDoseMark = ::openDoseMark, onStartActivity = { startWorkoutOpen = true }, onAddPastActivity = { manualWorkoutOpen = true },
                                    onOpenFoodCapture = { sub -> logMealInitialSubView = sub; logMealOpen = true }, modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    } else {
                        saveableStateHolder.SaveableStateProvider(key = activeEntryId) {
                            when (val target = (activeRoute as? GooseRoute.Drilldown)?.target) {
                                is GooseDrilldownRoute.SleepNight -> Column(
                                    modifier = Modifier.fillMaxSize().background(
                                        if (landscapeDecision.fullScreenDailyProfileActive) tokens.surfaceInstrument else tokens.surfaceCanvas,
                                    ).navigationBarsPadding(),
                                ) {
                                    val routeDate = LocalDate.ofEpochDay(target.epochDay)
                                    if (!landscapeDecision.fullScreenDailyProfileActive) {
                                        GooseSubpageHeader(target.section.title, routeDate.format(weekDayLabel), ::pop, false)
                                    }
                                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                                        GooseSleepScreen(
                                            selectedDate = routeDate, viewModel = viewModel, interval = target.interval, section = target.section,
                                            onOpenSection = { pushDrilldown(target.copy(section = it)) }, onOpenHistory = { push(GooseRoute.SleepHistory(target.epochDay)) },
                                            onOpenWorkout = { push(workoutToDrilldown(it)) }, onOpenSleepPlanner = { push(GooseRoute.SleepPlanner) },
                                            onOpenMetric = { m, r -> pushDrilldown(GooseDrilldownRoute.MetricHistory(m, r, target.epochDay)) },
                                            initialViewMode = target.mode,
                                            onViewModeChanged = { newMode -> updateEntryDrilldown(activeEntryId) { prev -> (prev as? GooseDrilldownRoute.SleepNight)?.copy(mode = newMode) ?: prev } },
                                            onAskCoach = ::askCoach, onOpenDoseDetail = { id, ep -> push(GooseRoute.DoseDetail(id, ep)) },
                                            onOpenBodyLoadPk = { ep -> push(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, ep)) },
                                            onOpenNightOn = { pushDrilldown(GooseDrilldownRoute.SleepNight(it.toEpochDay())) },
                                        )
                                    }
                                }
                                else -> GooseRootRouteBody(
                                    activeRoute, activeEntryId, stack, workouts, selectedDate, selectedEpochDay, viewModel,
                                    landscapeDecision.inPlaceDayTimelineFullScreen, profileSessionHolder, ::pop, ::push, { pushDrilldown(it) },
                                    ::updateEntryDrilldown, onJumpToDay = ::openDayVisit, onAskCoach = ::askCoach, onOpenDoseMark = ::openDoseMark,
                                    onOpenStartWorkout = { startWorkoutOpen = true }, onOpenManualWorkout = { manualWorkoutOpen = true },
                                    onOpenLogMeal = { logMealOpen = true }, onDeletedDose = { deletedDose = it },
                                )
                            }
                        }
                    }
                }

                if (landscapeDecision.renderRootLandscapeOverlay) {
                    GooseDayTimelineScreen(
                        selectedDate = LocalDate.ofEpochDay(landscapeDecision.targetEpochDay), viewModel = viewModel, onBack = {},
                        onOpenSleep = { pushDrilldown(GooseDrilldownRoute.SleepNight(landscapeDecision.targetEpochDay)) },
                        onOpenWorkout = { push(workoutToDrilldown(it)) }, onOpenJournal = { push(GooseRoute.Journal) },
                        onOpenDoseDetail = { id, ep -> push(GooseRoute.DoseDetail(id, ep)) },
                        onOpenBodyLoadPk = { ep -> push(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, ep)) },
                        showHeader = false, fullScreenLandscape = true, sessionHolder = profileSessionHolder,
                    )
                }
                if (actionSheetOpen) {
                    GooseActionSheet(
                        selectedDate = selectedDate, initialCaptureTab = actionSheetInitialTab,
                        onOpenDose = { id, epochDay -> push(GooseRoute.DoseDetail(id, epochDay)) },
                        onDismiss = { actionSheetOpen = false; actionSheetInitialTab = null },
                        onAction = { action ->
                            actionSheetOpen = false; actionSheetInitialTab = null
                            dispatchQuickAction(action, { startWorkoutOpen = true }, { logMealOpen = true }, { manualWorkoutOpen = true }, { addNapOpen = true }, ::push)
                        },
                    )
                }
                if (startWorkoutOpen) StartWorkoutSheet(viewModel, onDismiss = { startWorkoutOpen = false }, onStarted = { startWorkoutOpen = false; push(GooseRoute.LiveWorkout) })
                if (manualWorkoutOpen) ManualWorkoutSheet((topEntry?.second as? GooseRoute.StrainDetail)?.epochDay?.let(LocalDate::ofEpochDay) ?: selectedDate, null, viewModel) { manualWorkoutOpen = false }
                if (logMealOpen) FoodCaptureSheet(selectedDate = selectedDate, initialSubView = logMealInitialSubView, onDismiss = { logMealOpen = false; logMealInitialSubView = FoodCaptureSubView.Main }, onLogged = { logMealOpen = false; logMealInitialSubView = FoodCaptureSubView.Main })
                if (ecgSheetOpen) GooseEcgCaptureSheet(viewModel.ble) { ecgSheetOpen = false }
                if (addNapOpen) GooseAddNapSheet(selectedDate, error = addNapError, onSave = { s, e ->
                    scope.launch { if (viewModel.addManualNap(s, e)) { addNapOpen = false; addNapError = null } else addNapError = NAP_NOT_SAVED }
                }, onDismiss = { addNapOpen = false; addNapError = null })
            }
        }
    }
}

/** Isolated leaf wrapper for [GooseTopBar] so scroll-offset divider transitions (`derivedStateOf`) recompose ONLY the top bar. */
@Composable
private fun GooseTabTopBar(
    viewModel: AppViewModel, selectedTab: GooseTab, selectedDate: LocalDate, today: LocalDate,
    todayListState: LazyListState, moreListState: LazyListState,
    onPrevDay: () -> Unit, onNextDay: () -> Unit, onResetToday: () -> Unit, onOpenSettings: () -> Unit,
    onOpenStrapHub: () -> Unit, onActionClick: () -> Unit, onOpenTelemetryGrid: (() -> Unit)?,
) {
    val context = LocalContext.current
    val dates = rememberGooseDateFormats()
    val strapChrome by viewModel.strapStatusChrome.collectAsStateWithLifecycle()
    val recentDays by viewModel.recentDays.collectAsStateWithLifecycle()
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    var localProvenance by remember { mutableStateOf(LocalBiometricHistoryProvenance()) }
    LaunchedEffect(strapChrome.syncAtForStatus, coreRevision, recentDays) {
        localProvenance = if (strapChrome.syncAtForStatus != null && strapChrome.syncAtForStatus!! > 0L) {
            LocalBiometricHistoryProvenance()
        } else {
            readLocalBiometricHistoryProvenance(context, viewModel, recentDays)
        }
    }
    val provenanceNote = remember(strapChrome.syncAtForStatus, localProvenance, dates) {
        when {
            strapChrome.syncAtForStatus != null && strapChrome.syncAtForStatus!! > 0L -> null
            !localProvenance.hasLocalHistory -> null
            localProvenance.isImported -> "Offline · imported"
            else -> localProvenance.latestDay?.let { "Offline · ${dates.dayMonth(it)}" } ?: "Offline · local"
        }
    }
    val dateLabel = remember(selectedDate, today) { GooseLogic.formatEditorialDate(selectedDate, today) }
    val showDivider by remember(selectedTab, todayListState, moreListState) {
        derivedStateOf {
            when (selectedTab) {
                GooseTab.Today -> todayListState.firstVisibleItemIndex > 0 || todayListState.firstVisibleItemScrollOffset > 0
                GooseTab.Doses, GooseTab.Food, GooseTab.Trends -> false
                GooseTab.More -> moreListState.firstVisibleItemIndex > 0 || moreListState.firstVisibleItemScrollOffset > 0
            }
        }
    }
    GooseTopBar(
        chrome = strapChrome, titleOverride = if (selectedTab == GooseTab.More) "More" else null,
        dateLabel = dateLabel, canGoNextDay = selectedDate.isBefore(today), showDivider = showDivider,
        onPrevDay = onPrevDay, onNextDay = onNextDay, onResetToday = onResetToday,
        onOpenSettings = onOpenSettings, onOpenStrapHub = onOpenStrapHub,
        onActionClick = onActionClick, onOpenTelemetryGrid = onOpenTelemetryGrid,
        provenanceNote = provenanceNote,
    )
}
