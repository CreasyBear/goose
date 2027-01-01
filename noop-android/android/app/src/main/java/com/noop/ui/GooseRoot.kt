package com.noop.ui

import com.noop.core.DoseArchive
import com.noop.core.runCatchingCancellable
import com.noop.sample.NOT_IN_SAMPLE
import com.noop.sample.inSample
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.noop.biohack.JournalResult
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.restoreTakenBackTitle
import com.noop.biohack.format.restoreTakenBack
import com.noop.biohack.format.journalNotRead
import com.noop.domain.logicalDayNow
import com.noop.ui.designsystem.components.LocalGooseSampleData
import com.noop.ui.presenter.GooseIntakeGateway
import com.noop.ui.presenter.GooseSnapshotPrewarmEffect

import com.noop.domain.ChartDoseMarkTarget
import com.noop.domain.GooseChartRange

import android.content.res.Configuration
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.BehaviourImpactRouteHost
import com.noop.BehavioursRouteHost
import com.noop.FoodRouteHost
import com.noop.TrialsRouteHost
import com.noop.prefs.NoopPrefs
import com.noop.ui.biohack.MarkerLibraryRoute
import com.noop.ui.biohack.DoseDetailScreen
import com.noop.ui.device.GooseArchiveCopy
import com.noop.ui.biohack.GoosePkTab
import com.noop.ui.strain.PreviousDosesScreen
import com.noop.ui.biohack.rememberLogicalToday
import com.noop.ui.biohack.StackDetailScreen
import com.noop.ui.biohack.SubstancesScreen
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.designsystem.*
import com.noop.ui.device.*
import com.noop.ui.designsystem.GooseMotion
import com.noop.ui.healthspan.HealthspanScreen
import com.noop.ui.presenter.*
import com.noop.ui.recovery.*
import com.noop.ui.sleep.GooseSleepHistoryScreen
import com.noop.ui.sleep.GooseSleepPlannerScreen
import com.noop.ui.sleep.SleepCaffeine
import com.noop.ui.strain.*
import com.noop.ui.today.*
import com.noop.ui.trends.GooseMetricDrilldownScreen
import com.noop.ui.trends.TrendsDeltasDetailScreen
import com.noop.ui.twin.TwinPortalNavBus
import java.time.LocalDate
import com.noop.ui.daytimeline.GooseDayTimelineScreen
import com.noop.ui.instruments.RrOscilloscopeScreen
import com.noop.ui.instruments.Timeline36hScreen
import com.noop.ui.recovery.GooseLiveHrStressScreen

/** Where the shell opens when it is first composed: Today, More, or the strap pairing page. */
internal enum class GooseShellStart { Today, More, Pairing }

internal data class GooseShellEntry(
    val sampleActive: Boolean = false,
    val start: GooseShellStart = GooseShellStart.Today,
    val holdLinks: Boolean = false,
    val onEnterSample: (() -> Unit)? = null,
    val onExitSample: (() -> Unit)? = null,
)

/** A day chosen on a page or in the calendar over it. The app's day goes there, and the page that is open goes with it. */
internal fun GooseRouter.showDay(date: LocalDate) {
    val day = date.toEpochDay()
    selectDate(date)
    updateTop { top ->
        when (top) {
            is GooseRoute.RecoveryDetail -> if (top.anchorEpochDay == null) top else top.copy(anchorEpochDay = day)
            is GooseRoute.MetricHistory -> top.copy(anchorEpochDay = day)
            is GooseRoute.StrainDetail -> top.copy(epochDay = day)
            is GooseRoute.SleepNight -> top.copy(epochDay = day)
            is GooseRoute.FoodEnergy -> when (top.child) {
                FoodChild.LOG, FoodChild.WEEK -> top.copy(day = LogicalDay(date.toString()), child = FoodChild.LOG)
                else -> top
            }
            else -> top
        }
    }
}

@Composable
internal fun GooseRoot(
    viewModel: AppViewModel,
    deepLinks: GooseDeepLinkBus,
    onCloseToOnboarding: (() -> Unit)? = null,
    entry: GooseShellEntry = GooseShellEntry(),
    externalModalOpen: Boolean = false,
) {
    val workouts by viewModel.workouts.collectAsStateWithLifecycle()
    val uiContext = LocalContext.current
    val initialGateRoute = remember(uiContext) { consumeGateOpenRoute(uiContext) }
    val router = rememberSaveable(saver = GooseRouter.saver { workouts }) {
        val initialRoute = initialGateRoute ?: GooseRoute.Devices.takeIf { entry.start == GooseShellStart.Pairing }
        GooseRouter(
            initialDoor = if (entry.start == GooseShellStart.More) GooseDoor.More else GooseDoor.Today,
            initialEpochDay = logicalDayNow().toEpochDay(),
            initialNextEntryId = if (initialRoute != null) 2L else 1L,
            initialStack = if (initialRoute != null) listOf(1L to initialRoute) else emptyList(),
        )
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        consumeGateOpenRoute(uiContext)?.let { route -> router.push(route, sampleActive = false) }
    }
    val saveableStateHolder = rememberSaveableStateHolder()
    val isSample = entry.sampleActive || inSample()
    // Keep the shared focus alive while the tabs are off screen behind a detail.
    DisposableEffect(router) {
        GooseActiveFocus.bind(router)
        onDispose { GooseActiveFocus.unbind(router) }
    }
    LaunchedEffect(isSample) { router.clearFocus() }
    val notices = remember { GooseNoticeBoard() }
    val onBlocked = { notices.show(NOT_IN_SAMPLE) }
    fun push(route: GooseRoute) { router.push(route, entry.sampleActive, onBlocked) }
    fun pop() { router.pop(saveableStateHolder) }
    fun openDayVisit(date: LocalDate) { push(GooseRoute.DayTimeline(date.toEpochDay())) }
    fun openDoseMark(target: ChartDoseMarkTarget) {
        when (target) {
            is ChartDoseMarkTarget.Dose -> push(GooseRoute.DoseDetail(target.doseId, target.epochDay))
            is ChartDoseMarkTarget.Day -> push(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, target.epochDay))
        }
    }

    val pendingTwinPortal by TwinPortalNavBus.pendingPortal.collectAsStateWithLifecycle()
    LaunchedEffect(pendingTwinPortal) {
        TwinPortalNavBus.consume()?.let { resolveTwinPortalTarget(it, router.selectedEpochDay)?.let(::push) }
    }
    val overlayRegistry = remember { GooseOverlayBlockerRegistry() }
    val profileSessionHolder = rememberSaveable(saver = UnifiedDayProfileSessionHolder.Saver) { UnifiedDayProfileSessionHolder() }
    // Kept with the router: after the app was closed in the night, the day it was on is yesterday, and the page has to know that.
    var seenToday by rememberSaveable { mutableLongStateOf(logicalDayNow().toEpochDay()) }
    val todayEpochDay = rememberLogicalToday { held, now ->
        router.followTodayIfPinned(minOf(held, seenToday), now)
        seenToday = now
    }
    LaunchedEffect(todayEpochDay) {
        if (seenToday != todayEpochDay) {
            router.followTodayIfPinned(seenToday, todayEpochDay)
            seenToday = todayEpochDay
        }
    }
    val today = LocalDate.ofEpochDay(todayEpochDay)
    val selectedDate = router.selectedDate
    val activeBlockers = buildRootLandscapeBlockers(overlayRegistry.activeBlockers, router.modal, externalModalOpen)
    GooseShellDeepLinkEffect(deepLinks, router, saveableStateHolder, workouts, activeBlockers, entry.holdLinks, entry.sampleActive, onBlocked)

    val landscapeDecision = GooseLandscapeStateMachine.evaluate(
        GooseLandscapeContext(
            LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE,
            router.door, router.topRoute, router.selectedEpochDay, activeBlockers,
        ),
    )
    val appContext = LocalContext.current.applicationContext
    val pureOled by NoopPrefs.pureOledFlow(appContext).collectAsStateWithLifecycle(NoopPrefs.pureOled(appContext))
    val highContrast by NoopPrefs.highContrastFlow(appContext).collectAsStateWithLifecycle(NoopPrefs.highContrast(appContext))
    val numeralTabular by NoopPrefs.numeralStyleTabularFlow(appContext).collectAsStateWithLifecycle(NoopPrefs.numeralStyleTabular(appContext))
    val strapChrome by viewModel.strapStatusChrome.collectAsStateWithLifecycle()
    var restoredReceipts by remember { mutableStateOf(emptyList<UndoableCommitReceipt>()) }
    val shellScope = rememberCoroutineScope()
    // One choice of vials for Today and Journal, and the writes of the due card. New stores have other doses.
    val dueChoices = remember(appContext, viewModel, entry.sampleActive) {
        GooseDueChoices(appContext, shellScope, notices) { viewModel.gooseSnapshots.noteLocalMutation() }
    }
    LaunchedEffect(appContext, entry.sampleActive) {
        val read: JournalResult<List<UndoableCommitReceipt>> =
            if (entry.sampleActive) JournalResult.Done(emptyList()) else GooseIntakeGateway.readPendingRecoveryReceipts(appContext)
        restoredReceipts = read.orNull().orEmpty()
        // What could be undone before the app closed is not on offer now, and that is not "nothing to undo".
        if (read == JournalResult.Failed) notices.show("Undo", GooseFormatter.journalNotRead)
    }
    // Asked once a start. It stands until the user has answered it, so a start that is closed at once does not swallow it.
    var restoreTakenBack by remember { mutableStateOf(false) }
    LaunchedEffect(appContext, entry.sampleActive) {
        restoreTakenBack = !entry.sampleActive && withContext(Dispatchers.IO) { DoseArchive.wasTakenBack(appContext) }
    }
    // The sample person's strap has no link. Their device list says when it last synced.
    val sampleSyncedAt by produceState<Long?>(null, viewModel) {
        if (inSample()) value = withContext(Dispatchers.IO) {
            runCatchingCancellable { viewModel.repo.pairedDevices().firstOrNull { it.status == "active" }?.lastSeenAt }.getOrNull()
        }
    }
    // Where sample data is turned off. What was open over the page goes.
    val openSampleData = remember(isSample, router, saveableStateHolder) {
        val open: () -> Unit = {
            router.dismissModal()
            router.selectDoor(GooseDoor.More, saveableStateHolder)
        }
        open.takeIf { isSample }
    }
    val undoReceipt = router.activeUndo ?: restoredReceipts.firstOrNull()
    val strapNow = remember(strapChrome, isSample, sampleSyncedAt) {
        val state = strapChrome.state(sample = isSample)
        GooseStrapNow(state, if (isSample) sampleSyncedAt else strapChrome.syncAtForStatus) {
            viewModel.openStrap(
                state, strapPage = { push(GooseRoute.StrapHub) }, pairing = { push(GooseRoute.Devices) },
                more = { router.selectDoor(GooseDoor.More, saveableStateHolder) },
            )
        }
    }

    var backProgress by remember { mutableFloatStateOf(0f) }
    val backPreview = animateFloatAsState(
        targetValue = backProgress,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
        label = "goose_predictive_back",
    )
    GoosePredictiveBack(enabled = router.shouldInterceptBack(landscapeDecision.fullScreenDailyProfileActive), onProgress = { backProgress = it }) {
        router.handleBack(saveableStateHolder)
    }
    GooseSnapshotPrewarmEffect(
        viewModel = viewModel, selectedDate = selectedDate,
        enabled = router.door == GooseDoor.Today && router.stack.isEmpty() && activeBlockers.isEmpty() && !landscapeDecision.fullScreenDailyProfileActive,
    )
    GooseImmersiveSystemBarsEffect(immersiveActive = landscapeDecision.hideSystemBars)

    GooseTheme(pureOled = pureOled, highContrast = highContrast) {
        ProvideGooseNumeralStyle(if (numeralTabular) GooseNumeralStyle.TABULAR else GooseNumeralStyle.DOT_MATRIX) {
            val tokens = GooseTheme.tokens
            val navSnapshot = GooseNavSnapshot(router.stack.size, router.topEntry?.first, router.topRoute)
            CompositionLocalProvider(
                LocalGooseOverlayBlockerRegistry provides overlayRegistry,
                LocalGooseLandscapeFullScreenActive provides landscapeDecision.fullScreenDailyProfileActive,
                LocalGooseShowUndo provides { router.showUndo(it) },
                LocalGooseNotices provides notices,
                LocalGooseStrapNow provides strapNow,
                // The one mark of sample data. Every header draws it, over every page and sheet.
                LocalGooseSampleData provides openSampleData,
                LocalGooseDueChoices provides dueChoices,
            ) {
                Box(Modifier.fillMaxSize().background(if (landscapeDecision.fullScreenDailyProfileActive) tokens.surfaceInstrument else tokens.surfaceCanvas)) {
                    AnimatedContent(
                        targetState = navSnapshot, contentKey = { it.second ?: -1L },
                        modifier = if (LocalGooseReducedMotion.current) Modifier else Modifier.predictiveBackPreview { backPreview.value },
                        transitionSpec = { GooseMotion.drillTransition(isPush = targetState.first > initialState.first) },
                        label = "goose_route_transition",
                    ) { snap ->
                        val activeRoute = snap.third
                        val activeEntryId = snap.second
                        if (activeRoute == null || activeEntryId == null) {
                            // The tabs go like any other page when one is pushed over them.
                            RetainedDoorLifecycle(active = router.topEntry == null) { saveableStateHolder.SaveableStateProvider(key = ROOT_TABS_STATE_KEY) {
                                Column(Modifier.fillMaxSize()) {
                                    val hideTop = landscapeDecision.hideTopBarAndDateHeader || router.door != GooseDoor.Trends
                                    if (!hideTop) GooseTabTop(
                                        viewModel, strapChrome, selectedDate, today,
                                        onPrevDay = { router.selectDate(selectedDate.minusDays(1L)) },
                                        onNextDay = { if (selectedDate.isBefore(today)) router.selectDate(selectedDate.plusDays(1L)) },
                                        onResetToday = { router.selectDate(today) }, onOpenStrapHub = openSampleData ?: { push(GooseRoute.StrapHub) },
                                        isSample = isSample,
                                    )
                                    GooseRootDoors(
                                        router = router, viewModel = viewModel, saveableStateHolder = saveableStateHolder, today = today,
                                        sampleActive = entry.sampleActive, hideBottomDock = landscapeDecision.hideBottomNavigationDock,
                                        strapChrome = strapChrome, onClosedInSample = onBlocked, onEnterSample = { entry.onEnterSample?.invoke() },
                                        onExitSample = { entry.onExitSample?.invoke() ?: onCloseToOnboarding?.invoke() },
                                        onJumpToDay = ::openDayVisit,
                                        onOpenDoseMark = ::openDoseMark, modifier = Modifier.weight(1f),
                                    )
                                }
                            } }
                        } else {
                            // Kept while the page animates out, when its entry has already left the stack.
                            val pageDate = remember(activeEntryId, activeRoute, selectedDate) { router.pageDate(activeEntryId) }
                            // And stopped while it does, one frame after the page under it has started, see RetainedDoorLifecycle.
                            RetainedDoorLifecycle(active = activeEntryId == router.topEntry?.first) { saveableStateHolder.SaveableStateProvider(key = activeEntryId) {
                                when (activeRoute) {
                                    is GooseRoute.SleepNight -> SleepNightRouteBody(
                                        activeRoute, viewModel, landscapeDecision.fullScreenDailyProfileActive,
                                        strapChrome, ::pop, ::push, router::showDay, { router.openModal(GooseModal.DatePicker(DateScope.Shared)) },
                                    )
                                    is GooseRoute.RecoveryDetail -> RecoveryScreen(
                                        pageDate, viewModel, ::pop,
                                        onOpenMetric = { m, r, d -> push(GooseRoute.MetricHistory(m, r, d.toEpochDay())) },
                                        onRangeChanged = { r -> router.updateTop { (it as? GooseRoute.RecoveryDetail)?.copy(range = r) ?: it } },
                                        onSelectDay = router::showDay,
                                        onOpenCalendar = { router.openModal(GooseModal.DatePicker(DateScope.Shared)) },
                                        onOpenSleep = { d -> push(GooseRoute.SleepNight(d.toEpochDay())) },
                                        onOpenCompound = { id -> push(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, pageDate.toEpochDay(), id)) },
                                        onOpenBodyLoadPk = { push(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, it)) },
                                        onOpenHealthMonitor = { push(GooseRoute.Health) },
                                        onOpenBreatheStress = { push(GooseRoute.Stress) },
                                    )
                                    is GooseRoute.Workout -> WorkoutRouteBody(
                                        activeRoute, activeEntryId, workouts, viewModel, ::pop, ::push, router::replaceWorkoutEntry, chosenDay = selectedDate, router = router,
                                        onOpenCalendar = { router.openModal(GooseModal.DatePicker(DateScope.Shared)) },
                                    )
                                    is GooseRoute.MetricHistory -> GooseMetricDrilldownScreen(
                                        activeRoute.metric, activeRoute.range, pageDate,
                                        viewModel, ::pop, ::openDayVisit,
                                        onSelectDay = { day ->
                                            if (router.topEntry?.first == activeEntryId) router.showDay(day)
                                        },
                                        onOpenMetric = { m, r ->
                                            push(GooseRoute.MetricHistory(m, r, router.pageDate(activeEntryId).toEpochDay()))
                                        },
                                        initialShowShadow = activeRoute.showShadow, initialShowStackedStages = activeRoute.showStackedStages,
                                        onStateChanged = { m, r, anchor, sh, st ->
                                            if (router.topEntry?.first == activeEntryId) {
                                                router.updateTop {
                                                    activeRoute.copy(metric = m, range = r, anchorEpochDay = anchor.toEpochDay(),
                                                        showShadow = sh, showStackedStages = st)
                                                }
                                            }
                                        },
                                        onOpenDoseMark = ::openDoseMark,
                                        onOpenTrendsOverlay = { push(GooseRoute.BodyLoadPk(GoosePkTab.MG_OVERLAY_30_90, initialCompoundId = it)) },
                                    )
                                    is GooseRoute.JournalEvidence -> BehaviourImpactRouteHost(
                                        route = activeRoute,
                                        pageDate = pageDate,
                                        viewModel = viewModel,
                                        onBack = ::pop,
                                        onOpenDay = ::openDayVisit,
                                        onCohortChanged = { mode -> router.updateTop { (it as? GooseRoute.JournalEvidence)?.copy(cohort = mode) ?: it } },
                                        onOpenTrials = { push(GooseRoute.BiohackLab) },
                                    )
                                    is GooseRoute.DayTimeline -> GooseDayTimelineScreen(
                                        LocalDate.ofEpochDay(activeRoute.epochDay), viewModel, ::pop,
                                        onOpenSleep = { push(GooseRoute.SleepNight(activeRoute.epochDay)) }, onOpenWorkout = { push(workoutHistoryTarget(it)) },
                                        onOpenJournal = { push(GooseRoute.Journal) }, onOpenDoseDetail = { id, ep -> push(GooseRoute.DoseDetail(id, ep)) },
                                        onOpenBodyLoadPk = { push(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, it)) },
                                        fullScreenLandscape = landscapeDecision.inPlaceDayTimelineFullScreen, sessionHolder = profileSessionHolder,
                                    )
                                    is GooseRoute.BloodworkVault -> MarkerLibraryRoute(viewModel, pageDate, activeRoute.initialMarkerKey, ::pop)
                                    is GooseRoute.Timeline36h -> {
                                        val (timelineModel, onTimelineEvent) = rememberTimeline36hPresenter(
                                            selectedDate = LocalDate.ofEpochDay(activeRoute.epochDay),
                                            viewModel = viewModel,
                                            isSample = entry.sampleActive,
                                            onClose = ::pop,
                                            onOpenTrends = { window ->
                                                pop()
                                                router.openTrends(window, saveableStateHolder)
                                            },
                                            onOpenMetric = { m, r -> push(GooseRoute.MetricHistory(m, r, activeRoute.epochDay)) },
                                            onOpenRrOscilloscope = { push(activeRoute.hour(null)) },
                                            onOpenStrapHub = { push(GooseRoute.StrapHub) },
                                        )
                                        Timeline36hScreen(
                                            model = timelineModel,
                                            onEvent = onTimelineEvent,
                                            initialSelectedEpochSec = activeRoute.selectedEpochSec,
                                            onOpenRrHour = { push(activeRoute.hour(it)) },
                                            onOpenBehaviours = {
                                                if (activeRoute.fromBehaviours) pop() else push(GooseRoute.Journal)
                                            },
                                        )
                                    }
                                    is GooseRoute.RrOscilloscope -> {
                                        val (rrModel, onRrEvent) = rememberRrOscilloscopePresenter(
                                            selectedDate = LocalDate.ofEpochDay(activeRoute.epochDay),
                                            initialHourOffset = activeRoute.hourOffset,
                                            initialWindowStartSec = activeRoute.anchorEpochSec,
                                            viewModel = viewModel,
                                            isSample = entry.sampleActive,
                                            isModalOccluded = activeBlockers.isNotEmpty(),
                                            onHourOffsetChanged = { h ->
                                                router.updateTop { (it as? GooseRoute.RrOscilloscope)?.copy(hourOffset = h) ?: it }
                                            },
                                            onOpenSleepNight = { push(GooseRoute.SleepNight(activeRoute.epochDay)) },
                                            onClose = ::pop,
                                        )
                                        RrOscilloscopeScreen(model = rrModel, onEvent = onRrEvent)
                                    }
                                    is GooseRoute.SleepHistory -> GooseSleepHistoryScreen(
                                        LocalDate.ofEpochDay(activeRoute.epochDay), viewModel, ::pop, onOpenPlanner = { push(GooseRoute.SleepPlanner) },
                                        onOpenTrends = { router.openTrends(SpacetimeTrendWindow.D21, saveableStateHolder) },
                                    ) { day -> push(GooseRoute.SleepNight(day.toEpochDay())) }
                                    is GooseRoute.StrainDetail -> StrainDayScreen(
                                        selectedDate = pageDate,
                                        substances = activeRoute.substances,
                                        onSelectDate = { d -> router.updateTop { (it as? GooseRoute.StrainDetail)?.copy(epochDay = d.toEpochDay()) ?: it } },
                                        onOpenSubstancesWeek = { push(GooseRoute.StrainDetail(it.toEpochDay(), substances = true)) },
                                        viewModel = viewModel,
                                        onBack = ::pop,
                                        onStartActivity = { router.openModal(GooseModal.StartWorkout) },
                                        onAddPastActivity = { router.openModal(GooseModal.ManualWorkout) },
                                        onOpenWorkout = { push(workoutHistoryTarget(it)) },
                                        onOpenTimeline = { push(GooseRoute.DayTimeline(it.toEpochDay())) },
                                        onOpenMetric = { m, d -> push(GooseRoute.MetricHistory(m, GooseChartRange.D7, d.toEpochDay())) },
                                        onOpenDoseDetail = { id, ep -> push(GooseRoute.DoseDetail(id, ep)) },
                                        onOpenBodyLoadPk = { push(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, it)) },
                                        onOpenCalendar = { router.openModal(GooseModal.DatePicker(DateScope.Shared)) },
                                        onOpenLiveWorkout = { push(GooseRoute.LiveWorkout) },
                                        onOpenDoses = { push(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, pageDate.toEpochDay())) },
                                        onOpenAllSessions = { push(GooseRoute.PreviousSessions(workoutHistoryTarget(it))) },
                                        onOpenLiveHeartRate = { push(GooseRoute.LiveHrStress) },
                                        onOpenProfile = { push(GooseRoute.Profile) },
                                    )
                                    GooseRoute.Health -> HealthScreen(
                                        pageDate, viewModel, ::pop,
                                        onOpenMetric = { m, r -> push(GooseRoute.MetricHistory(m, r, pageDate.toEpochDay())) },
                                        onOpenLiveHrStress = { push(GooseRoute.LiveHrStress) },
                                        onOpenEcg = { push(GooseRoute.Ecg) },
                                        onOpenBackupExport = { push(GooseRoute.LocalBackupExport) },
                                        onOpenBloodworkVault = { push(GooseRoute.BloodworkVault()) },
                                        onOpenBodyLoadPkOverlay = {
                                            push(GooseRoute.BodyLoadPk(GoosePkTab.MG_OVERLAY_30_90, pageDate.toEpochDay(),
                                                router.focus.value.focusedCompoundId))
                                        },
                                        onOpenStrapHub = { push(GooseRoute.StrapHub) },
                                        onOpenStress = { push(GooseRoute.Stress) },
                                    )
                                    GooseRoute.Ecg -> {
                                        // AnimatedContent retains the departing route during the transition.
                                        // Dispose its capture owner as soon as this entry leaves the top.
                                        if (router.topEntry?.first == activeEntryId) {
                                            key(isSample, viewModel) {
                                                ECGArchiveRoute(viewModel, ::pop, onOpenLocalBackup = { push(GooseRoute.LocalBackupExport) })
                                            }
                                        }
                                    }
                                    GooseRoute.LocalBackupExport -> GooseLocalBackupScreen(viewModel, ::pop)
                                    GooseRoute.Journal -> BehavioursRouteHost(
                                        selectedDate = pageDate,
                                        viewModel = viewModel,
                                        onBack = ::pop,
                                        onOpenImpactDetail = { c, o, s ->
                                            if (router.topEntry?.first == activeEntryId) {
                                                push(
                                                    GooseRoute.JournalEvidence(
                                                        canonical = c,
                                                        outcome = o,
                                                        journalSelectionId = s,
                                                        anchorEpochDay = pageDate.toEpochDay(),
                                                        sessionTag = viewModel.activeStrapId,
                                                    ),
                                                )
                                            }
                                        },
                                        onOpenTrials = { push(GooseRoute.BiohackLab) },
                                        onOpenTimeline = router::openBehaviourTimeline,
                                        onSelectSegment = { seg -> router.selectJournalSegment(seg); pop() },
                                    )
                                    GooseRoute.LiveHrStress -> GooseLiveHrStressScreen(viewModel, ::pop, { push(GooseRoute.Stress) }, { push(GooseRoute.Breathe) }, { push(GooseRoute.StrapHub) })
                                    GooseRoute.StrapHub -> GooseStrapHubScreen(viewModel, ::pop, { push(GooseRoute.Devices) }, { push(GooseRoute.WristAlerts) }, { push(GooseRoute.Diagnostics) }, { push(GooseRoute.DataSources) }, onOpenEcg = { push(GooseRoute.Ecg) })
                                    GooseRoute.SleepPlanner -> GooseSleepPlannerScreen(
                                        viewModel, ::pop, onOpenSleep = { push(GooseRoute.SleepNight(today.toEpochDay())) },
                                        onOpenHistory = { push(GooseRoute.SleepHistory(today.toEpochDay())) },
                                        onOpenCaffeine = { push(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, today.toEpochDay(), SleepCaffeine.ID)) },
                                        onOpenAlarm = { push(GooseRoute.WristAlerts) },
                                    )
                                    GooseRoute.Settings -> GooseSettingsScreen(viewModel, ::pop, { push(GooseRoute.DataSources) }, { push(GooseRoute.LocalBackupExport) }, { push(GooseRoute.WristAlerts) }, { push(GooseRoute.Diagnostics) })
                                    GooseRoute.WristAlerts -> SettingsWristAlertsScreen(::pop, viewModel, { push(GooseRoute.SleepPlanner) }) { push(GooseRoute.Stress) }
                                    GooseRoute.Healthspan -> HealthspanScreen(
                                        onBack = ::pop,
                                        onOpenMetric = { m, r -> push(GooseRoute.MetricHistory(m, r, pageDate.toEpochDay())) },
                                        selectedDate = pageDate,
                                    )
                                    GooseRoute.DeltasDetail -> TrendsDeltasDetailScreen(
                                        anchorDate = pageDate,
                                        viewModel = viewModel,
                                        onBack = ::pop,
                                        onOpenMetric = { m -> push(GooseRoute.MetricHistory(m, GooseChartRange.D30, pageDate.toEpochDay())) },
                                    )
                                    GooseRoute.Profile -> GooseProfileScreen(viewModel, ::pop) { push(GooseRoute.Settings) }
                                    GooseRoute.About -> GooseAboutScreen(::pop)
                                    GooseRoute.LiveWorkout -> LiveWorkoutScreen(viewModel, ::pop, onStart = { pop(); router.openModal(GooseModal.StartWorkout) })
                                    GooseRoute.Stress -> StressScreen(
                                        pageDate, viewModel, ::pop,
                                        onOpenBreathe = { push(GooseRoute.Breathe) },
                                        onOpenSleep = { push(GooseRoute.SleepNight(pageDate.toEpochDay())) },
                                        onOpenWorkout = { push(workoutHistoryTarget(it)) },
                                        onOpenLiveHr = { push(GooseRoute.LiveHrStress) },
                                    )
                                    GooseRoute.Breathe -> BreatheScreen(viewModel, ::pop)
                                    GooseRoute.BiohackLab -> TrialsRouteHost(
                                        selectedDate = pageDate,
                                        viewModel = viewModel,
                                        onBack = ::pop,
                                        onOpenBloodwork = { push(GooseRoute.BloodworkVault()) },
                                        onOpenDoses = { push(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H)) },
                                        onOpenFoodEnergy = { day -> push(GooseRoute.FoodEnergy(LogicalDay(day.toString()), FoodChild.ENERGY)) },
                                        onOpenFoodCapture = { day -> router.openCapture(CaptureMode.Food, day.toEpochDay()) },
                                    )
                                    is GooseRoute.BodyLoadPk -> SubstancesScreen(activeRoute.initialEpochDay?.let(LocalDate::ofEpochDay) ?: selectedDate, activeRoute.initialTab, activeRoute.initialCompoundId, ::pop, { push(GooseRoute.BloodworkVault()) }, { id, ep -> push(GooseRoute.DoseDetail(id, ep)) }, { push(GooseRoute.StrainDetail(it.toEpochDay(), substances = true)) }, onSelectDate = { day ->
                                        router.selectDate(day)
                                        // The page names a day of its own: pages opened from it follow the one now chosen.
                                        router.updateTop { top -> (top as? GooseRoute.BodyLoadPk)?.takeIf { it.initialEpochDay != null }?.copy(initialEpochDay = day.toEpochDay()) ?: top }
                                    }, onShowUndo = { router.showUndo(it) }, links = dosePageLinks(::push), onOpenDosesDay = { day ->
                                        router.selectDate(day)
                                        router.journalActiveDays = router.journalActiveDays.with(JournalSegment.Doses, day.toEpochDay())
                                        router.selectDestination(GooseDockDestination.journal(JournalSegment.Doses), saveableStateHolder)
                                    })
                                    is GooseRoute.PreviousDoses -> PreviousDosesScreen(activeRoute.doseId, ::pop, ::push)
                                    is GooseRoute.PreviousSessions -> PreviousSessionsScreen(activeRoute.workout, viewModel, ::pop, ::push, onAddSession = { router.openModal(GooseModal.ManualWorkout) })
                                    is GooseRoute.StackDetail -> StackDetailScreen(activeRoute.id, ::pop, { push(GooseRoute.StackDetail(it)) }, { id, d -> push(GooseRoute.DoseDetail(id, d)) })
                                    is GooseRoute.DoseDetail -> DoseDetailScreen(activeRoute.doseId, activeRoute.epochDay, ::pop, { router.showUndo(it) }, { push(workoutHistoryTarget(it)) }, { push(GooseRoute.SleepNight(it)) }, { push(GooseRoute.RecoveryDetail(anchorEpochDay = it)) }, { m, ep -> push(GooseRoute.MetricHistory(m, GooseChartRange.D30, ep)) }, { push(GooseRoute.PreviousDoses(it)) }, { id, ep -> push(GooseRoute.DoseDetail(id, ep)) }, { push(GooseRoute.StackDetail(it)) }, onOpenProgram = dosePageLinks(::push).openProgram)
                                    is GooseRoute.FoodEnergy -> FoodRouteHost(
                                        allowLocalBack = router.modal == null,
                                        route = activeRoute,
                                        fallbackDate = selectedDate,
                                        viewModel = viewModel,
                                        onBack = ::pop,
                                        onSelectDate = router::showDay,
                                        onOpenCapture = { day, mode, req ->
                                            router.openCapture(CaptureMode.Food, day.toEpochDay(), initialFoodMode = mode, foodRequest = req)
                                        },
                                        onOpenChild = { day, child -> push(GooseRoute.FoodEnergy(LogicalDay(day.toString()), child)) },
                                        onOpenProfile = { push(GooseRoute.Profile) },
                                    )
                                    GooseRoute.Devices -> GooseDevicesScreen(viewModel, ::pop) { push(GooseRoute.DataSources) }
                                    GooseRoute.DataSources -> GooseDataSourcesScreen(viewModel, ::pop)
                                    GooseRoute.Diagnostics -> DiagnosticsRoute(viewModel, ::pop,
                                        { push(GooseRoute.StrapHub) }, { push(GooseRoute.LocalBackupExport) },
                                        { push(GooseRoute.Ecg) })
                                }
                            } }
                        }
                    }
                    if (landscapeDecision.renderRootLandscapeOverlay) {
                        GooseDayTimelineScreen(
                            LocalDate.ofEpochDay(landscapeDecision.targetEpochDay), viewModel, onBack = {},
                            onOpenSleep = { push(GooseRoute.SleepNight(landscapeDecision.targetEpochDay)) },
                            onOpenWorkout = { push(workoutHistoryTarget(it)) }, onOpenJournal = { push(GooseRoute.Journal) },
                            onOpenDoseDetail = { id, ep -> push(GooseRoute.DoseDetail(id, ep)) },
                            onOpenBodyLoadPk = { push(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, it)) },
                            showHeader = false, fullScreenLandscape = true, sessionHolder = profileSessionHolder,
                        )
                    }
                    // Drawn over every page and not by one, so it stays when a page closes.
                    GooseShellNotice(
                        board = notices, receipt = undoReceipt,
                        hasDock = router.stack.isEmpty() && !landscapeDecision.hideBottomNavigationDock,
                        onReceiptGone = { id ->
                            if (router.activeUndo?.receiptId == id) router.clearUndo()
                            restoredReceipts = restoredReceipts.filterNot { it.receiptId == id }
                        },
                    )
                    GooseModalHost(router.modal, router, viewModel, entry.sampleActive, onBlocked)
                    if (restoreTakenBack) {
                        val read = {
                            restoreTakenBack = false
                            DoseArchive.takenBackWasRead(appContext)
                        }
                        GooseConfirmModal(
                            title = GooseFormatter.restoreTakenBackTitle, message = GooseFormatter.restoreTakenBack,
                            confirmLabel = GooseArchiveCopy.OK, dismissLabel = "", onConfirm = read, onDismiss = read,
                        )
                    }
                }
            }
        }
    }
}
