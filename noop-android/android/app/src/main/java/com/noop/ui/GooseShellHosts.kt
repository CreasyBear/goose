package com.noop.ui

import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import android.content.Context
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.BehavioursJournalHost
import com.noop.BuildConfig
import com.noop.CrashCapture
import com.noop.CrashLog
import com.noop.FoodDayJournalHost
import com.noop.QuickNoteSlotHost
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseStrapState
import com.noop.core.runCatchingCancellable
import com.noop.data.LocalBiometricHistoryProvenance
import com.noop.data.WorkoutRow
import com.noop.domain.GooseChartRange
import com.noop.domain.GooseLogic
import com.noop.domain.GooseSessionClocks
import com.noop.domain.TrendsSegment
import com.noop.sample.inSample
import com.noop.ui.biohack.DosePageLinks
import com.noop.ui.biohack.GoosePkTab
import com.noop.ui.biohack.IntakeUndoHost
import com.noop.ui.biohack.IntakeUndoResult
import com.noop.ui.biohack.SubstancesScreen
import com.noop.ui.biohack.SupplyPage
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.biohack.encodeSupplyRoute
import com.noop.ui.capture.GooseCaptureDeck
import com.noop.ui.designsystem.Core14Type
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseCoreActionPill
import com.noop.ui.designsystem.GooseMotion
import com.noop.ui.designsystem.GoosePageTopBar
import com.noop.ui.designsystem.GooseSheet
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStrapStatusDot
import com.noop.ui.designsystem.GooseStrapWording
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTopBar
import com.noop.ui.designsystem.Level
import com.noop.ui.designsystem.LocalGooseDoorIsActive
import com.noop.ui.designsystem.LocalGooseReducedMotion
import com.noop.ui.designsystem.SheetSpec
import com.noop.ui.designsystem.WEEK_DAY_LABEL_FORMAT
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseButton
import com.noop.ui.designsystem.components.GooseButtonKind
import com.noop.ui.designsystem.components.GooseDock
import com.noop.ui.designsystem.components.GooseDockFade
import com.noop.ui.designsystem.components.GooseDockSize
import com.noop.ui.designsystem.components.GooseDockTab
import com.noop.ui.designsystem.components.GooseMonth
import com.noop.ui.designsystem.components.GooseNotice
import com.noop.ui.designsystem.components.GoosePageSize
import com.noop.ui.designsystem.components.GooseSheet
import com.noop.ui.designsystem.formatFallbackTimeLabel
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.designsystem.resolve
import com.noop.ui.device.GooseActiveCaptureStatus
import com.noop.ui.device.GooseCrashLogSheet
import com.noop.ui.device.GooseEcgCaptureSheet
import com.noop.ui.device.GooseMoreActions
import com.noop.ui.device.GooseMoreScreen
import com.noop.ui.device.findComponentActivity
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.ui.journal.JournalCanBeUndone
import com.noop.ui.journal.JournalHost
import com.noop.ui.journal.rememberJournalRevision
import com.noop.ui.presenter.CaptureMode
import com.noop.ui.presenter.DateScope
import com.noop.ui.presenter.FoodChild
import com.noop.ui.presenter.GooseDockCapture
import com.noop.ui.presenter.GooseDockDestination
import com.noop.ui.presenter.GooseDoor
import com.noop.ui.presenter.GooseIntakeGateway
import com.noop.ui.presenter.GooseModal
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.presenter.JournalSegment
import com.noop.ui.presenter.LogicalDay
import com.noop.ui.presenter.RouteOrigin
import com.noop.ui.presenter.TodayEvent
import com.noop.ui.presenter.dispatchConciergeNavTarget
import com.noop.ui.presenter.gooseDockCapture
import com.noop.ui.presenter.rememberTodayPresenter
import com.noop.ui.presenter.workoutHistoryTarget
import com.noop.ui.sleep.GooseAddNapSheet
import com.noop.ui.sleep.GooseSleepScreen
import com.noop.ui.sleep.SleepNightSection
import com.noop.ui.strain.ActivityConfirmation
import com.noop.ui.strain.LogActivitySheet
import com.noop.ui.strain.rememberActivityEntry
import com.noop.ui.strain.WorkoutDetailScreen
import com.noop.ui.strain.WorkoutReferenceStatus
import com.noop.ui.strain.WorkoutResolution
import com.noop.ui.strain.GooseSession
import com.noop.ui.strain.canBeChanged
import com.noop.ui.strain.matches
import com.noop.ui.strain.strainDayOf
import com.noop.ui.strain.findIn
import com.noop.ui.strain.resolveWorkout
import com.noop.ui.today.GooseTodayScreen
import com.noop.ui.today.LocalGooseDueChoices
import com.noop.ui.today.TodayPondScene
import com.noop.ui.today.TodayScreenSlots
import com.noop.ui.today.rememberTodayTwin
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.trends.GooseTrendsHealthScreen
import com.noop.ui.trends.chartRange
import com.noop.ui.twin.GoosePocketPondHost
import com.noop.ui.twin.TodayHeroTwinHost
import java.time.LocalDate
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * System Back, progress-driven (Android 14+ predictive back): forwards gesture progress to
 * [onProgress] and invokes [onBack] on completion.
 */
@Composable
internal fun GoosePredictiveBack(enabled: Boolean, onProgress: (Float) -> Unit, onBack: () -> Unit) {
    val currentProgress by rememberUpdatedState(onProgress)
    val currentBack by rememberUpdatedState(onBack)
    val callback = remember {
        object : OnBackPressedCallback(enabled) {
            override fun handleOnBackStarted(backEvent: BackEventCompat) = currentProgress(backEvent.progress)
            override fun handleOnBackProgressed(backEvent: BackEventCompat) = currentProgress(backEvent.progress)
            override fun handleOnBackCancelled() = currentProgress(0f)
            override fun handleOnBackPressed() {
                currentProgress(0f)
                currentBack()
            }
        }
    }
    SideEffect { callback.isEnabled = enabled }
    val dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current) {
        "No OnBackPressedDispatcherOwner was provided via LocalOnBackPressedDispatcherOwner"
    }.onBackPressedDispatcher
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, dispatcher) {
        dispatcher.addCallback(lifecycleOwner, callback)
        onDispose { callback.remove() }
    }
}

/** Keeps all visited root doors alive via [SaveableStateHolder] so scroll & ephemeral state survive door hops. */
@Composable
internal fun RetainedDoorHost(selected: GooseDoor, content: @Composable (GooseDoor) -> Unit) {
    val saved = rememberSaveableStateHolder()
    var visited by rememberSaveable { mutableStateOf(arrayListOf(selected.name)) }
    val doors = if (selected.name in visited) visited else visited + selected.name
    SideEffect { if (selected.name !in visited) visited = ArrayList(doors) }
    val reduced = LocalGooseReducedMotion.current
    val duration = GooseMotion.resolve(Level.L0, reduced).durationMs ?: 0
    val fade = remember { Animatable(1f) }
    var lastDoor by remember { mutableStateOf(selected) }
    var outgoing by remember { mutableStateOf<GooseDoor?>(null) }
    LaunchedEffect(selected, duration) {
        if (lastDoor != selected) {
            outgoing = lastDoor.takeIf { duration > 0 }
            lastDoor = selected
            fade.snapTo(if (duration == 0) 1f else 0f)
            fade.animateTo(1f, tween(duration))
        } else fade.snapTo(1f)
        outgoing = null
    }
    Layout(
        content = {
            for (name in doors) key(name) {
                val door = GooseDoor.valueOf(name)
                saved.SaveableStateProvider(name) {
                    val active = door == selected
                    val invisible = if (active) Modifier else Modifier.clearAndSetSemantics {}.pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                        }
                    }
                    RetainedDoorLifecycle(active) { Box(Modifier.fillMaxSize().then(invisible)) { content(door) } }
                }
            }
        },
        modifier = Modifier.fillMaxSize(),
    ) { children, constraints ->
        val pages = children.map { it.measure(constraints) }
        val page = pages[doors.indexOf(selected.name)]
        layout(page.width, page.height) {
            outgoing?.takeIf { it != selected }?.let { previous ->
                pages.getOrNull(doors.indexOf(previous.name))?.placeRelative(0, 0)
            }
            page.placeRelativeWithLayer(0, 0, zIndex = 1f) { alpha = fade.value }
        }
    }
}

/**
 * The lifecycle of a page that stays mounted while it is not the one shown: a hidden tab, a page that slides out, or the tabs
 * under a page that was pushed.
 *
 * It keeps the order Android has between two activities: the page that comes is started, and one frame later the page that goes
 * is stopped. So what both of them hold, such as the strap's live heart rate, is never let go in between.
 *
 * The frame holds nothing up. When [LocalLifecycleOwner] around it stops, it stops with it at once and does not start again
 * unless it is shown. When it is removed first, it is stopped before anything in it is disposed.
 */
@Composable
internal fun RetainedDoorLifecycle(active: Boolean, content: @Composable () -> Unit) {
    val parent = LocalLifecycleOwner.current
    val owner = remember { RetainedLifecycleOwner() }
    // Effects are disposed from the last to the first, so this one comes after everything in the page.
    DisposableEffect(owner) {
        onDispose { owner.destroy() }
    }
    DisposableEffect(parent, owner) {
        val mirror = LifecycleEventObserver { _, _ -> owner.follow(parent.lifecycle.currentState) }
        parent.lifecycle.addObserver(mirror)
        onDispose { parent.lifecycle.removeObserver(mirror) }
    }
    DisposableEffect(owner, active) {
        if (active) owner.come() else owner.go()
        onDispose {}
    }
    LaunchedEffect(owner, active) {
        if (active) return@LaunchedEffect
        // The effects of the page that comes have run by the next frame.
        withFrameNanos {}
        owner.gone()
    }
    // A tab is not active either while the tabs around it are not.
    val isActive = active && LocalGooseDoorIsActive.current
    CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalGooseDoorIsActive provides isActive, content = content)
    // And this one before everything in the page, so that the page still hears that it stops.
    DisposableEffect(owner) {
        onDispose { owner.stop() }
    }
}

/** Never further than its parent, and no further than created while it is not shown. */
private class RetainedLifecycleOwner : LifecycleOwner {
    override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.CREATED }
    private var parent = Lifecycle.State.CREATED
    private var active = false
    private var shown = false

    fun follow(state: Lifecycle.State) {
        parent = state
        // A page that goes does not wait for its frame when the app is left, and is not started again by coming back.
        if (!active && !state.isAtLeast(Lifecycle.State.STARTED)) shown = false
        settle()
    }

    fun come() {
        active = true
        shown = true
        settle()
    }

    /** Still shown for the one frame, unless the parent has stopped already. */
    fun go() {
        active = false
        if (!parent.isAtLeast(Lifecycle.State.STARTED)) shown = false
        settle()
    }

    fun gone() {
        if (active) return
        shown = false
        settle()
    }

    fun stop() {
        active = false
        gone()
    }

    fun destroy() {
        lifecycle.currentState = Lifecycle.State.DESTROYED
    }

    private fun settle() {
        if (lifecycle.currentState == Lifecycle.State.DESTROYED) return
        lifecycle.currentState = if (shown || parent == Lifecycle.State.DESTROYED) parent else minOf(parent, Lifecycle.State.CREATED)
    }
}

@Composable
internal fun GooseRootDoors(
    router: GooseRouter,
    viewModel: AppViewModel,
    saveableStateHolder: SaveableStateHolder,
    today: LocalDate,
    sampleActive: Boolean,
    hideBottomDock: Boolean,
    strapChrome: StrapStatusChrome,
    onClosedInSample: () -> Unit,
    onEnterSample: () -> Unit,
    onExitSample: () -> Unit,
    onJumpToDay: (LocalDate) -> Unit = { router.jumpToDay(it, saveableStateHolder) },
    onOpenDoseMark: (com.noop.domain.ChartDoseMarkTarget) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val isSample = sampleActive || inSample()
    val healthMonitorListState = rememberLazyListState()
    var dosesSubpageShown by remember { mutableStateOf(false) }
    val pushRoute: (GooseRoute) -> Unit = { route -> router.push(route, sampleActive, onClosedInSample) }
    // Journal's date bars read the strap words from this one state: a battery or sync change never rebuilds Journal's pages.
    val strapWords = rememberUpdatedState(GooseStrapWording.of(strapChrome, isSample = isSample))
    fun openPage(route: GooseRoute) = route.dockDestination()?.let { router.selectDestination(it, saveableStateHolder) } ?: pushRoute(route)
    val selectedDate = router.selectedDate
    val selectedEpochDay = router.selectedEpochDay
    // Named for the page in view. The dock is drawn on the root pages only, so there is always one.
    val capture = gooseDockCapture(router.dock, hasPushedRoute = false) ?: GooseDockCapture.Today
    val captureDay = LocalDate.ofEpochDay(router.dockEpochDay)

    val moreActions = remember(isSample, onEnterSample, onExitSample) {
        GooseMoreActions(
            onOpenDataSources = { pushRoute(GooseRoute.DataSources) },
            onOpenDevices = { pushRoute(GooseRoute.Devices) },
            onOpenStrapHub = { pushRoute(GooseRoute.StrapHub) },
            onOpenSleepPlanner = { pushRoute(GooseRoute.SleepPlanner) },
            onOpenWristAlerts = { pushRoute(GooseRoute.WristAlerts) },
            onOpenLocalBackup = { pushRoute(GooseRoute.LocalBackupExport) },
            onOpenProfile = { pushRoute(GooseRoute.Profile) },
            onOpenHealthMonitor = { pushRoute(GooseRoute.Health) },
            onOpenBehaviours = {
                router.journalActiveDays = router.journalActiveDays.with(JournalSegment.Behaviours, selectedEpochDay)
                pushRoute(GooseRoute.Journal)
            },
            onOpenBloodworkVault = { pushRoute(GooseRoute.BloodworkVault()) },
            onOpenLab = { pushRoute(GooseRoute.BiohackLab) },
            onOpenHealthspan = { pushRoute(GooseRoute.Healthspan) },
            onOpenSettings = { pushRoute(GooseRoute.Settings) },
            onOpenAbout = { pushRoute(GooseRoute.About) },
            // The one row that turns sample data on, and in the sample off.
            onTrySampleData = onEnterSample.takeUnless { isSample },
            onExitSampleData = onExitSample.takeIf { isSample },
            onOpenEcg = { pushRoute(GooseRoute.Ecg) },
            onOpenDiagnostics = { pushRoute(GooseRoute.Diagnostics) },
            onOpenAllCompounds = {
                pushRoute(GooseRoute.BodyLoadPk(initialCompoundId = encodeSupplyRoute(listOf(SupplyPage.Compounds.name))))
            },
        )
    }

    Box(modifier = modifier.fillMaxWidth().clipToBounds()) {
        RetainedDoorHost(router.door) { door ->
            when (door) {
                GooseDoor.Today -> {
                    val (todayModel, onTodayEvent) = rememberTodayPresenter(
                        selectedDate = selectedDate,
                        today = today,
                        viewModel = viewModel,
                        isSample = sampleActive,
                        router = router,
                        choices = LocalGooseDueChoices.current,
                        push = { route ->
                            if (route == GooseRoute.Journal) {
                                router.journalActiveDays = router.journalActiveDays.with(JournalSegment.Behaviours, selectedEpochDay)
                                router.selectDestination(GooseDockDestination.journal(JournalSegment.Behaviours), saveableStateHolder)
                            } else {
                                pushRoute(route)
                            }
                        },
                        openDoses = { openPage(GooseRoute.BodyLoadPk()) },
                        openFood = { openPage(GooseRoute.FoodEnergy()) },
                        openConcierge = { target ->
                            dispatchConciergeNavTarget(
                                target = target,
                                selectedEpochDay = selectedEpochDay,
                                onPush = pushRoute,
                                onOpenFood = { mode -> router.openCapture(CaptureMode.Food, selectedEpochDay, initialFoodMode = mode) },
                                sessionTag = viewModel.activeStrapId,
                            )
                        },
                    )
                    // The page has its own header and keeps the status bar free itself.
                    GooseTodayScreen(
                        model = todayModel,
                        listState = router.todayListState,
                        onEvent = onTodayEvent,
                        slots = rememberTodayScreenSlots(viewModel),
                    )
                }
                GooseDoor.Journal -> JournalHost(
                    segment = router.journalSegment,
                    onSelectSegment = { router.selectJournalSegment(it) },
                    onActiveDayChanged = { seg, day -> router.journalActiveDays = router.journalActiveDays.with(seg, day.toEpochDay()) },
                ) { segment, onActiveDateChanged ->
                    when (segment) {
                        JournalSegment.Doses -> SubstancesScreen(
                            selectedDate = selectedDate,
                            asTab = true,
                            reselectSignal = router.reselectSignal,
                            onActiveDateChanged = onActiveDateChanged,
                            listState = router.journalDosesListState,
                            onSelectDate = { router.selectDate(it) },
                            onShowUndo = { router.showUndo(it) },
                            onBack = { router.selectDoor(GooseDoor.Today, saveableStateHolder) },
                            onOpenWeek = { day -> pushRoute(GooseRoute.StrainDetail(day.toEpochDay(), substances = true)) },
                            onOpenBiomarkers = { pushRoute(GooseRoute.BloodworkVault()) },
                            onOpenDoseDetail = { id, ep -> pushRoute(GooseRoute.DoseDetail(id, ep)) },
                            // Today's strap words; the date bar alone reads them.
                            strap = { strapWords.value },
                            onOpenStrapHub = { pushRoute(GooseRoute.StrapHub) },
                            links = dosePageLinks(pushRoute),
                            onOpenSupply = { trail ->
                                val day = router.journalActiveDays[JournalSegment.Doses] ?: selectedEpochDay
                                pushRoute(GooseRoute.BodyLoadPk(initialEpochDay = day, initialCompoundId = encodeSupplyRoute(trail)))
                            },
                            onSubpageShown = { dosesSubpageShown = it },
                        )
                        JournalSegment.Food -> FoodDayJournalHost(
                            allowLocalBack = router.modal == null,
                            viewModel = viewModel,
                            selectedDate = router.selectedDate,
                            today = today,
                            reselectSignal = router.reselectSignal,
                            onActiveDateChanged = onActiveDateChanged,
                            listState = router.journalFoodListState,
                            onSelectDate = { router.selectDate(it) },
                            onShowUndo = { router.showUndo(it) },
                            onOpenCalendar = { router.openModal(GooseModal.DatePicker(DateScope.Shared)) },
                            onOpenStrapHub = { pushRoute(GooseRoute.StrapHub) },
                            onOpenChild = { day, child -> pushRoute(GooseRoute.FoodEnergy(LogicalDay(day.toString()), child)) },
                            onOpenCapture = { day, mode, req ->
                                router.openCapture(CaptureMode.Food, day.toEpochDay(), initialFoodMode = mode, foodRequest = req)
                            },
                        )
                        JournalSegment.Behaviours -> BehavioursJournalHost(
                            viewModel = viewModel,
                            selectedDate = router.journalActiveDays[JournalSegment.Behaviours]?.let(LocalDate::ofEpochDay) ?: selectedDate,
                            reselectSignal = router.reselectSignal,
                            onActiveDateChanged = onActiveDateChanged,
                            onListBound = { router.journalBehavioursListState = it },
                            onSelectDate = { router.selectDate(it) },
                            onOpenCalendar = { router.openModal(GooseModal.DatePicker(DateScope.Shared)) },
                            onOpenStrapHub = { pushRoute(GooseRoute.StrapHub) },
                            onOpenImpactDetail = { canonical, outcome, sel, day ->
                                pushRoute(
                                    GooseRoute.JournalEvidence(
                                        canonical = canonical,
                                        outcome = outcome,
                                        journalSelectionId = sel,
                                        anchorEpochDay = day.toEpochDay(),
                                        sessionTag = viewModel.activeStrapId,
                                    ),
                                )
                            },
                            onOpenTrials = { pushRoute(GooseRoute.BiohackLab) },
                            onOpenTimeline = router::openBehaviourTimeline,
                        )
                    }
                }
                GooseDoor.Trends -> GooseTrendsHealthScreen(
                    initialWindow = router.trendsWindow,
                    onOpenMetricWindow = { metric, window ->
                        pushRoute(GooseRoute.MetricHistory(metric, window.chartRange, selectedEpochDay))
                    },
                    selectedDate = selectedDate,
                    segment = router.trendsSegment,
                    onSelectSegment = {
                        if (it == TrendsSegment.HealthMonitor) pushRoute(GooseRoute.Health) else router.trendsSegment = it
                    },
                    viewModel = viewModel,
                    trendsListState = router.trendsListState,
                    healthListState = healthMonitorListState,
                    onOpenJournal = { pushRoute(GooseRoute.Journal) },
                    onOpenLiveHrStress = { pushRoute(GooseRoute.LiveHrStress) },
                    onOpenEcg = { pushRoute(GooseRoute.Ecg) },
                    onOpenBackupExport = { pushRoute(GooseRoute.LocalBackupExport) },
                    onOpenBloodworkVault = { pushRoute(GooseRoute.BloodworkVault()) },
                    onOpenBodyLoadPkOverlay = { pushRoute(GooseRoute.BodyLoadPk(GoosePkTab.MG_OVERLAY_30_90, selectedEpochDay, router.focus.value.focusedCompoundId)) },
                    onOpenStrapHub = { pushRoute(GooseRoute.StrapHub) },
                    onOpenMetric = { m, r -> pushRoute(GooseRoute.MetricHistory(m, r, selectedEpochDay)) },
                    onJumpToDay = onJumpToDay,
                    onOpenDoseMark = onOpenDoseMark,
                    onOpenHealthspan = { pushRoute(GooseRoute.Healthspan) },
                    onOpenDeltas = { pushRoute(GooseRoute.DeltasDetail) },
                )
                GooseDoor.More -> GooseMoreScreen(
                    viewModel = viewModel,
                    actions = moreActions,
                    listState = router.moreListState,
                    sampleActive = sampleActive,
                    strapChromeOverride = strapChrome,
                )
            }
        }

        val showsDosesSubpage = router.door == GooseDoor.Journal && router.journalSegment == JournalSegment.Doses && dosesSubpageShown
        if (!hideBottomDock && !showsDosesSubpage) {
            GooseDockFade(Modifier.align(Alignment.BottomCenter))
            GooseDock(
                selected = GooseDockTab.valueOf(router.door.name),
                select = { tab ->
                    val targetDoor = GooseDoor.valueOf(tab.name)
                    val switched = router.selectDoor(targetDoor, saveableStateHolder)
                    if (!switched) {
                        scope.launch {
                            val listState = if (targetDoor == GooseDoor.Trends && router.trendsSegment != TrendsSegment.Trends) {
                                healthMonitorListState
                            } else {
                                router.listStateFor(targetDoor)
                            }
                            listState.animateScrollToItem(0)
                        }
                    }
                },
                // It says which day it logs to when that is not today.
                add = GooseAction(
                    label = capture.label,
                    spoken = if (captureDay == today) capture.label else "${capture.label}, ${GooseFormatter.longDate(captureDay)}",
                    // A page is on its way over this one: the button is still drawn, and does nothing.
                    run = { if (router.stack.isEmpty()) router.openDockCapture(capture) },
                ),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal))
                    .widthIn(max = GoosePageSize.Column)
                    .padding(horizontal = GooseDockSize.Side)
                    .padding(bottom = GooseDockSize.bottom),
            )
        }
    }
}

/**
 * The strap for every header. The shell reads it once and hands it down, so no page works out the state itself:
 * `GooseHeaderTrailing.Strap(strap.state, strap.open)`. [syncedAt] is when data was last saved on this phone, in seconds, for
 * `GooseHeaderDay.of`.
 */
@Immutable
internal class GooseStrapNow(val state: GooseStrapState, val syncedAt: Long?, val open: () -> Unit)

/** Null only where there is no shell, as in a preview. */
internal val LocalGooseStrapNow = compositionLocalOf<GooseStrapNow?> { null }

/**
 * What just happened, for the shell to say. The shell shows it and not the page, so it stays when the page closes. It stands
 * for 5 seconds, for every kind of thing and on every page. One at a time: a new one takes the last one's place.
 *
 * ```
 * val notices = LocalGooseNotices.current
 * notices?.show(title = "Deleted Vial B", detail = "5 logged doses still name it. Undo here, or in …") {
 *     // Put everything back. Null when it worked, else the words that say why not.
 * }
 * ```
 *
 * A dose, a stack or a meal that has an [UndoableCommitReceipt] goes through `router.showUndo` as before.
 */
@Stable
internal class GooseNoticeBoard {
    /**
     * [undo] puts back everything one tap did. It gives null when that worked. When it did not, it gives what to say: `Not
     * undone. Vial A was changed again at 21:12. Undo that first`. That stands as a notice with no Undo.
     */
    @Immutable
    class Notice(val id: String, val title: String, val detail: String?, val undo: (suspend () -> String?)?)

    var notice by mutableStateOf<Notice?>(null)
        private set

    /** The notice whose Undo runs now. It stays until that is done. */
    private var undoing: String? = null

    /** [id] names the tap. */
    fun show(title: String, detail: String? = null, id: String = UUID.randomUUID().toString(), undo: (suspend () -> String?)? = null) {
        notice = Notice(id, title, detail, undo)
    }

    /** Runs the Undo on show, once. A second tap finds it running and does nothing. */
    suspend fun undo() {
        val shown = notice ?: return
        val run = shown.undo ?: return
        if (undoing == shown.id) return
        undoing = shown.id
        val problem = try {
            runCatchingCancellable { run() }.getOrElse { "Not undone" }
        } finally {
            if (undoing == shown.id) undoing = null
        }
        clear(shown.id)
        if (problem != null) show(problem)
    }

    /** Its time is over. */
    fun expire(id: String) {
        if (undoing != id) clear(id)
    }

    fun clear(id: String) {
        if (notice?.id == id) notice = null
    }
}

/** The shell's one notice, for a page or a sheet that has something to say. */
internal val LocalGooseNotices = staticCompositionLocalOf<GooseNoticeBoard?> { null }

/**
 * The notice, 16 above the dock, or 24 above the bottom of the screen where there is none. [GooseNotice] brings the 16 under
 * it. The keyboard lifts it. [receipt] is the last write that can be taken back, or one that a restart left unfinished.
 */
@Composable
internal fun BoxScope.GooseShellNotice(
    board: GooseNoticeBoard,
    receipt: UndoableCommitReceipt?,
    hasDock: Boolean,
    onReceiptGone: (String) -> Unit,
) {
    // The shell's own scope: an Undo runs to its end, also when another notice takes this one's place.
    val scope = rememberCoroutineScope()
    val latestGone by rememberUpdatedState(onReceiptGone)
    LaunchedEffect(receipt?.receiptId) { if (receipt != null) board.notice?.let { board.clear(it.id) } }
    val shown = board.notice
    if (shown == null && receipt == null) return
    Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().imePadding()) {
        if (shown != null) {
            key(shown.id) {
                GooseNotice(
                    title = shown.title,
                    detail = shown.detail,
                    gone = { board.expire(shown.id) },
                    undo = shown.undo?.let { GooseAction(label = "Undo", spoken = "Undo, ${shown.title}") { scope.launch { board.undo() } } },
                )
            }
        } else if (receipt != null) {
            key(receipt.receiptId) {
                var undoing by remember { mutableStateOf(false) }
                IntakeUndoHost(
                    receipt = receipt,
                    undoInFlight = undoing,
                    onUndo = {
                        if (!undoing) {
                            undoing = true
                            scope.launch {
                                val outcome = runCatchingCancellable {
                                    if (receipt.needsFinish) receipt.finish() else receipt.undo(enforceWindow = false)
                                }.getOrNull()
                                undoing = false
                                // One that failed stays, and says how to finish it.
                                if (outcome !is IntakeUndoResult.Failed) latestGone(receipt.receiptId)
                            }
                        }
                    },
                    onExpired = { latestGone(receipt.receiptId) },
                    // What an Undo left unfinished is not a notice, and has no margins of its own.
                    modifier = if (receipt.recoveryMessage == null) Modifier else {
                        Modifier.padding(start = GooseSpacing.S16, end = GooseSpacing.S16, bottom = GooseSpacing.S16)
                    },
                )
            }
        }
        val under = if (hasDock) GooseDockSize.top else GooseDockSize.bottom - GooseSpacing.S16
        Spacer(Modifier.fillMaxWidth().height(under).then(if (hasDock) Modifier else Modifier.background(GooseTheme.tokens.page)))
    }
}

/** The bar over the one tab that has no header of its own yet: Trends. */
@Composable
internal fun GooseTabTop(
    viewModel: AppViewModel,
    strapChrome: StrapStatusChrome,
    selectedDate: LocalDate,
    today: LocalDate,
    onPrevDay: () -> Unit,
    onNextDay: () -> Unit,
    onResetToday: () -> Unit,
    onOpenStrapHub: () -> Unit,
    isSample: Boolean = false,
) {
    val context = LocalContext.current
    val dates = rememberGooseDateFormats()
    val zone = GooseSessionClocks.current().zone
    val recentDays by viewModel.recentDays.collectAsStateWithLifecycle()
    val coreRevision by com.noop.core.CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    var localProvenance by remember { mutableStateOf(LocalBiometricHistoryProvenance()) }
    LaunchedEffect(strapChrome.syncAtForStatus, coreRevision, recentDays) {
        val syncAt = strapChrome.syncAtForStatus
        localProvenance = if (syncAt != null && syncAt > 0L) {
            LocalBiometricHistoryProvenance()
        } else {
            GooseIntakeGateway.readLocalHistoryProvenance(context, viewModel, recentDays)
        }
    }
    val provenanceNote = remember(strapChrome.syncAtForStatus, localProvenance, dates, zone) {
        GooseSourceLabel.formatLocalHistoryOfflineNote(
            lastSyncEpochSec = strapChrome.syncAtForStatus,
            hasLocalHistory = localProvenance.hasLocalHistory,
            isImported = localProvenance.isImported,
            latestDayLabel = localProvenance.formatFallbackTimeLabel(dates, zone),
        )
    }
    val dateLabel = remember(selectedDate, today) { GooseLogic.formatEditorialDate(selectedDate, today) }
    GooseTopBar(
        chrome = strapChrome,
        titleOverride = null,
        dateLabel = dateLabel,
        canGoNextDay = selectedDate.isBefore(today),
        showDivider = false,
        onPrevDay = onPrevDay,
        onNextDay = onNextDay,
        onResetToday = onResetToday,
        onOpenStrapHub = onOpenStrapHub,
        provenanceNote = provenanceNote,
        isSample = isSample,
    )
}

@Composable
internal fun SleepNightRouteBody(
    route: GooseRoute.SleepNight,
    viewModel: AppViewModel,
    fullScreenLandscape: Boolean,
    strapChrome: StrapStatusChrome,
    onPop: () -> Unit,
    onPush: (GooseRoute) -> Unit,
    onSelectDay: (LocalDate) -> Unit,
    onOpenCalendar: () -> Unit,
) {
    val routeDate = LocalDate.ofEpochDay(route.epochDay)
    val page: @Composable () -> Unit = {
        GooseSleepScreen(
            selectedDate = routeDate,
            viewModel = viewModel,
            section = route.section,
            onOpenSection = { onPush(route.copy(section = it)) },
            onOpenHistory = { onPush(GooseRoute.SleepHistory(route.epochDay)) },
            onOpenWorkout = { onPush(workoutHistoryTarget(it)) },
            onOpenSleepPlanner = { onPush(GooseRoute.SleepPlanner) },
            onOpenMetric = { m, r -> onPush(GooseRoute.MetricHistory(m, r, route.epochDay)) },
            onOpenBodyLoadPk = { ep -> onPush(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, ep)) },
            onBack = onPop,
            onSelectDay = onSelectDay,
            onOpenCalendar = onOpenCalendar,
            onOpenCompound = { id -> onPush(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, route.epochDay, id)) },
            onOpenTimeline = { day -> onPush(GooseRoute.DayTimeline(day.toEpochDay())) },
        )
    }
    // The night and its naps bring their own header. The page of the times of sleep has none yet.
    if (route.section != SleepNightSection.TIMING) {
        page()
        return
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .let { mod ->
                if (fullScreenLandscape) mod else mod.navigationBarsPadding()
            },
    ) {
        if (!fullScreenLandscape) {
            GoosePageTopBar(
                title = route.section.title,
                subtitleDoor = routeDate.format(WEEK_DAY_LABEL_FORMAT),
                onBack = onPop,
                trailing = {
                    GooseStrapStatusDot(
                        chrome = strapChrome,
                        onClick = { onPush(GooseRoute.StrapHub) },
                    )
                },
            )
        }
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) { page() }
    }
}

@Composable
private fun rememberWorkoutResolution(
    route: GooseRoute.Workout,
    workouts: List<WorkoutRow>,
    viewModel: AppViewModel,
    attempt: Int = 0,
): WorkoutResolution {
    val known = route.workoutSnapshot?.takeIf(route::matches) ?: route.findIn(workouts)
    if (known != null) return WorkoutResolution.Found(known)
    var resolution by remember(route, attempt) { mutableStateOf<WorkoutResolution>(WorkoutResolution.Loading) }
    LaunchedEffect(route, attempt) {
        resolution = resolveWorkout(route) { viewModel.workoutCandidates(route) }
    }
    return resolution
}

@Composable
internal fun WorkoutRouteBody(
    route: GooseRoute.Workout,
    activeEntryId: Long,
    workouts: List<WorkoutRow>,
    viewModel: AppViewModel,
    onPop: () -> Unit,
    onPush: (GooseRoute) -> Unit,
    onWorkoutSaved: (Long, WorkoutRow) -> Unit,
    router: GooseRouter,
    chosenDay: LocalDate? = null,
    onOpenCalendar: () -> Unit = {},
) {
    var attempt by rememberSaveable(route) { mutableIntStateOf(0) }
    val resolution = rememberWorkoutResolution(route, workouts, viewModel, attempt)
    val row = (resolution as? WorkoutResolution.Found)?.row
    if (row != null) {
        WorkoutDetailScreen(
            workout = row,
            viewModel = viewModel,
            onBack = onPop,
            onPreviousSessions = { session ->
                if (router.stack.getOrNull(router.stack.lastIndex - 1)?.second is GooseRoute.PreviousSessions) {
                    onPop()
                } else {
                    onPush(GooseRoute.PreviousSessions(workoutHistoryTarget(session)))
                }
            },
            onEdit = {
                if (router.topEntry == (activeEntryId to route) && router.modal == null) {
                    if (route.workoutSnapshot != row) onWorkoutSaved(activeEntryId, row)
                    router.openModal(GooseModal.EditWorkout(activeEntryId))
                }
            },
            onOpenStrain = { onPush(GooseRoute.StrainDetail(it.toEpochDay())) },
            onOpenCalendar = onOpenCalendar,
            onOpenProfile = { onPush(GooseRoute.Profile) },
            chosenDay = chosenDay,
        )
    } else {
        WorkoutReferenceStatus(resolution, route, onRetry = { attempt++ }, onBack = onPop)
    }
}

@Composable
internal fun GooseModalHost(
    modal: GooseModal?,
    router: GooseRouter,
    viewModel: AppViewModel,
    sampleActive: Boolean,
    onClosedInSample: () -> Unit,
) {
    val activeModal = modal ?: return
    val scope = rememberCoroutineScope()
    var addNapError by remember(activeModal) { mutableStateOf<String?>(null) }
    val dismiss: () -> Unit = { if (router.modal === activeModal) router.dismissModal() }
    val pushRoute: (GooseRoute) -> Unit = { route -> router.push(route, sampleActive, onClosedInSample) }

    when (activeModal) {
        is GooseModal.Capture -> {
            val targetDate = LocalDate.ofEpochDay(activeModal.epochDay)
            val activityEntry = rememberActivityEntry(targetDate)
            val zone = com.noop.ui.biohack.rememberDeviceZone()
            GooseCaptureDeck(
                selectedDate = targetDate,
                initialMode = activeModal.mode,
                initialFoodMode = activeModal.initialFoodMode,
                initialMealSlot = activeModal.foodRequest?.mealSlot,
                initialAtEpochSec = activeModal.foodRequest?.atEpochSec,
                initialVoiceStart = activeModal.foodRequest?.autoStartVoice ?: false,
                initialCompoundId = activeModal.compoundId,
                isSample = sampleActive,
                zone = zone,
                onDismiss = dismiss,
                onCommitted = { receipt ->
                    receipt.originDayKey = targetDate.toString()
                    router.showUndo(receipt)
                    dismiss()
                },
                activity = { kinds ->
                    LogActivitySheet(viewModel, targetDate, onDismiss = dismiss, onOpenLive = { pushRoute(GooseRoute.LiveWorkout) }, held = activityEntry, kinds = kinds)
                },
            )
        }
        GooseModal.StartWorkout ->
            LogActivitySheet(viewModel, router.selectedDate, onDismiss = dismiss, onOpenLive = { pushRoute(GooseRoute.LiveWorkout) })
        GooseModal.ManualWorkout -> LogActivitySheet(
            viewModel, router.pageDate(router.topEntry?.first), onDismiss = dismiss,
            onOpenLive = { pushRoute(GooseRoute.LiveWorkout) },
        )
        is GooseModal.EditWorkout -> key<Unit>(activeModal.entryId) {
            val entry = router.topEntry
            val route = entry?.takeIf { it.first == activeModal.entryId }?.second as? GooseRoute.Workout
            val workouts by viewModel.workouts.collectAsStateWithLifecycle()
            val resolution = if (route == null) WorkoutResolution.Missing else rememberWorkoutResolution(route, workouts, viewModel)
            val row = (resolution as? WorkoutResolution.Found)?.row
            val notices = LocalGooseNotices.current
            if (row != null && GooseSession(row, null).canBeChanged) {
                LogActivitySheet(
                    viewModel, strainDayOf(row.startTs, GooseSessionClocks.current().zone), onDismiss = dismiss,
                    editing = row, editingId = activeModal.entryId,
                    onSaved = { saved ->
                        if (router.modal === activeModal && router.topEntry == entry) router.replaceWorkoutEntry(activeModal.entryId, saved)
                    },
                )
            } else if (resolution != WorkoutResolution.Loading) {
                LaunchedEffect(activeModal, resolution) {
                    if (router.modal === activeModal) {
                        dismiss()
                        notices?.show(if (resolution == WorkoutResolution.Failed) "This session did not load" else "This session cannot be edited here")
                    }
                }
            }
        }
        GooseModal.EcgCapture -> if (sampleActive || inSample()) {
            LaunchedEffect(activeModal) {
                dismiss()
                onClosedInSample()
            }
        } else {
            GooseEcgCaptureSheet(viewModel.ble) { dismiss() }
        }
        // The sheet that Settings shows. What leaves the phone from it is without the words of the error.
        is GooseModal.CrashLog -> {
            val context = LocalContext.current
            val log by produceState<CrashLog?>(null) { value = withContext(Dispatchers.IO) { CrashCapture.read(context) } }
            log?.let { GooseCrashLogSheet(it, dismiss) }
        }
        GooseModal.AddNap -> GooseAddNapSheet(
            router.selectedDate,
            error = addNapError,
            onSave = { s, e ->
                scope.launch {
                    addNapError = viewModel.addManualNap(s, e)
                    if (addNapError == null) dismiss()
                }
            },
            onDismiss = {
                addNapError = null
                dismiss()
            },
        )
        GooseModal.PocketPond -> {
            RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
            GoosePocketPondHost(
                viewModel = viewModel,
                selectedDate = router.selectedDate,
                onOpenRecovery = {
                    dismiss()
                    pushRoute(GooseRoute.RecoveryDetail(anchorEpochDay = router.selectedDate.toEpochDay()))
                },
                onDismiss = dismiss,
            )
        }
        is GooseModal.DatePicker -> {
            // The calendar behind every date line: one tap on a day goes there and closes. A day after today is off.
            val today = GooseSessionClocks.current().capture().logicalDay
            // The day of the page it was opened from.
            val shown = router.pageDate(router.stack.lastOrNull()?.first)
            var month by remember(activeModal) { mutableStateOf(shown.withDayOfMonth(1)) }
            GooseSheet(
                title = "Choose a day",
                dismiss = dismiss,
                footer = {
                    if (shown.isBefore(today)) {
                        GooseButton(label = "Go to today", kind = GooseButtonKind.Secondary, modifier = Modifier.fillMaxWidth()) {
                            router.showDay(today)
                            dismiss()
                        }
                    }
                },
            ) {
                GooseMonth(
                    month = month,
                    today = today,
                    choose = { picked ->
                        router.showDay(picked)
                        dismiss()
                    },
                    turn = { month = it },
                    chosen = shown,
                    latest = today,
                )
            }
        }
        is GooseModal.Confirm -> GooseSheet(
            SheetSpec(
                SheetSpec.Kind.Drawer, "confirm", listOf("confirm"), false, 0.dp, false,
                titles = mapOf("confirm" to Core14Type.Title(activeModal.title)),
            ),
            pane = {
                Column(Modifier.fillMaxWidth().padding(GooseSpacing.PageEdge)) {
                    CoreText(activeModal.message, size = 14, color = GooseTheme.colors.contentSecondary)
                    Spacer(Modifier.height(GooseSpacing.S16))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8, Alignment.End)) {
                        GooseCoreActionPill(label = "Cancel", onClick = dismiss)
                        GooseCoreActionPill(label = activeModal.confirmLabel, solid = true, onClick = { activeModal.onConfirm(); dismiss() })
                    }
                }
            },
            footer = {},
        ) { dismiss() }
    }
}

/** What the night after a dose, its stack and its program open, from every page of a compound. */
internal fun dosePageLinks(push: (GooseRoute) -> Unit) = DosePageLinks(
    openSleep = { push(GooseRoute.SleepNight(it.toEpochDay())) },
    openRecovery = { push(GooseRoute.RecoveryDetail(anchorEpochDay = it.toEpochDay())) },
    openHrv = { push(GooseRoute.MetricHistory(GooseMetricKey.Hrv, GooseChartRange.D30, it.toEpochDay())) },
    openStack = { push(GooseRoute.StackDetail(it)) },
    openProgram = { id -> push(GooseRoute.BodyLoadPk(initialCompoundId = encodeSupplyRoute(listOf(SupplyPage.Program.of(id))))) },
    openBedtime = { push(GooseRoute.SleepPlanner) },
)

@Composable
internal fun rememberTodayScreenSlots(
    viewModel: AppViewModel,
): TodayScreenSlots = remember(viewModel) {
    TodayScreenSlots(
        activeCapture = { GooseActiveCaptureStatus(viewModel.ble) },
        goose = { model, listState, onEvent, dial ->
            TodayHeroTwinHost(
                viewModel = viewModel,
                listState = listState,
                selectedDate = model.selectedDate,
                matchedSnapshot = model.snapshot,
                day = model.day,
                recoveryState = model.recoveryState,
                recoveryTierLabel = "",
                dayWorkouts = model.dayWorkouts,
                isToday = model.isToday,
                symbioteCoachOpen = model.symbioteCoachOpen,
                onToggleSymbioteCoach = { onEvent(TodayEvent.ToggleSymbioteCoach) },
                onCloseSymbioteCoach = { onEvent(TodayEvent.CloseSymbioteCoach) },
                onOpenRecovery = { onEvent(TodayEvent.OpenRecovery) },
                fieldSeries = model.activeProjection?.series,
                onOpenPondModal = { onEvent(TodayEvent.OpenPond) },
                nowEpochSec = model.nowEpochSec,
                readoutSlot = {},
                dialHost = { goose, _, _, extras -> dial(goose, extras) },
                pagePlacesWhisperAndCoach = true,
            )
        },
        twin = { model -> rememberTodayTwin(viewModel, model) },
        pond = { model, twin, alive, near -> TodayPondScene(viewModel, model, twin, alive, near) },
        activityConfirmation = { model -> ActivityConfirmation(viewModel, model.selectedDate, "today") },
        concierge = { model, onEvent ->
            QuickNoteSlotHost(
                selectedDate = model.selectedDate,
                origin = RouteOrigin.today,
                repo = viewModel.repo,
                onNavigate = { onEvent(TodayEvent.OpenConciergeNav(it)) },
                onOpenFoodCapture = { mode -> onEvent(TodayEvent.OpenFoodCapture(mode)) },
                onDataMutated = { onEvent(TodayEvent.NoteLocalMutation) },
            )
        },
        // Journal's own list, so a tap is said and taken back in one way on both pages.
        undo = { model -> JournalCanBeUndone(rememberJournalRevision(), model.nowEpochSec, model.zone) },
    )
}

internal sealed interface ValidatedGooseLink {
    data class Shortcut(val shortcut: GooseShortcut) : ValidatedGooseLink
    data class DockTarget(val destination: GooseDockDestination) : ValidatedGooseLink
    data class Page(val route: GooseRoute, val generation: Long) : ValidatedGooseLink
}

internal fun resolveValidGooseLinkAction(
    action: GooseLinkAction,
    workouts: List<WorkoutRow>,
    generation: Long = 1L,
): ValidatedGooseLink? = when (action) {
    is GooseLinkAction.Shortcut -> ValidatedGooseLink.Shortcut(action.shortcut)
    is GooseLinkAction.DockTarget -> action.destination.takeIf {
        it == GooseDockDestination.journal(JournalSegment.Food) || it == GooseDockDestination.journal(JournalSegment.Doses)
    }?.let { ValidatedGooseLink.DockTarget(it) }
    is GooseLinkAction.Page -> runCatching {
        com.noop.ui.presenter.decodeRoute(action.encodedRoute, workouts)
    }.getOrNull()?.takeIf {
        it.isLinkable() && com.noop.ui.presenter.encodeRoute(it) == action.encodedRoute
    }?.let { ValidatedGooseLink.Page(it, generation) }
}

internal fun resume(link: ValidatedGooseLink, generation: Long): GooseRoute? =
    (link as? ValidatedGooseLink.Page)?.takeIf { generation > 0 && it.generation == generation }
        ?.route?.takeIf { it.isLinkable() }

@Composable
internal fun GooseShellDeepLinkEffect(
    deepLinks: GooseDeepLinkBus,
    router: GooseRouter,
    saveableStateHolder: SaveableStateHolder,
    workouts: List<WorkoutRow>,
    activeBlockers: Set<GooseLandscapeBlocker>,
    holdLinks: Boolean,
    sampleActive: Boolean,
    onBlockedInSample: () -> Unit,
) {
    val pendingLinks by deepLinks.pending.collectAsStateWithLifecycle()
    val unlocked by deepLinks.unlocked.collectAsStateWithLifecycle()
    val pushRoute: (GooseRoute) -> Unit = { route -> router.push(route, sampleActive, onBlockedInSample) }
    LaunchedEffect(pendingLinks, activeBlockers, holdLinks, unlocked, sampleActive) {
        if (!unlocked) return@LaunchedEffect
        val token = pendingLinks.firstOrNull() ?: return@LaunchedEffect
        val alreadyOpen = when ((deepLinks.peek(token) as? GooseLinkAction.Shortcut)?.shortcut) {
            GooseShortcut.Food -> (router.modal as? GooseModal.Capture)?.mode == CaptureMode.Food
            GooseShortcut.Dose -> (router.modal as? GooseModal.Capture)?.mode == CaptureMode.Dose
            GooseShortcut.Ecg -> router.modal is GooseModal.EcgCapture
            GooseShortcut.Today, null -> false
        }
        if (!com.noop.ui.presenter.gooseLinkMayBeTaken(holdLinks, shellFree = activeBlockers.isEmpty(), alreadyAnswered = alreadyOpen)) {
            return@LaunchedEffect
        }
        if (sampleActive || inSample() || !deepLinks.ready()) return@LaunchedEffect
        val generation = deepLinks.currentGeneration()
        val action = deepLinks.consume(token) ?: return@LaunchedEffect
        if (alreadyOpen) return@LaunchedEffect
        val validated = resolveValidGooseLinkAction(action, workouts, generation) ?: return@LaunchedEffect
        if (!deepLinks.ready() || generation != deepLinks.currentGeneration()) return@LaunchedEffect
        val page = resume(validated, generation)
        if (validated is ValidatedGooseLink.Page && page == null) return@LaunchedEffect
        val today = GooseSessionClocks.current().capture().logicalDay
        router.jumpToDay(today, saveableStateHolder)
        when (validated) {
            is ValidatedGooseLink.Shortcut -> when (validated.shortcut) {
                GooseShortcut.Food -> router.openCapture(CaptureMode.Food, today.toEpochDay())
                GooseShortcut.Dose -> router.openCapture(CaptureMode.Dose, today.toEpochDay())
                GooseShortcut.Ecg -> if (!sampleActive && !inSample()) router.openModal(GooseModal.EcgCapture) else onBlockedInSample()
                GooseShortcut.Today -> Unit
            }
            is ValidatedGooseLink.DockTarget -> router.selectDestination(validated.destination, saveableStateHolder)
            is ValidatedGooseLink.Page -> page?.let(pushRoute)
        }
    }
}

internal const val GATE_OPEN_ROUTE_EXTRA = "goose_open_route"
private const val GATE_OPEN_ROUTE_ALT_EXTRA = "goose.open_route"

/**
 * Debug/sample Gate entry extra (`--es goose_open_route live-workout`) so the Gate can open an allowlisted screen
 * (such as Design B [com.noop.ui.strain.LiveWorkoutScreen] in its empty sample state) without mutating sample store data.
 * Consumed once from the hosting Activity's Intent so pressing Back or rotating never re-triggers it.
 */
internal fun consumeGateOpenRoute(context: Context): GooseRoute? {
    if (!BuildConfig.DEBUG) return null
    val intent = context.findComponentActivity()?.intent ?: return null
    val raw = (intent.getStringExtra(GATE_OPEN_ROUTE_EXTRA) ?: intent.getStringExtra(GATE_OPEN_ROUTE_ALT_EXTRA))
        ?.trim()?.lowercase(Locale.ROOT) ?: return null
    intent.removeExtra(GATE_OPEN_ROUTE_EXTRA)
    intent.removeExtra(GATE_OPEN_ROUTE_ALT_EXTRA)
    return when (raw) {
        "live-workout", "live_workout", "liveworkout" -> GooseRoute.LiveWorkout
        else -> null
    }
}
