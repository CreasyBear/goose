package com.noop.ui.goose

import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.biohack.twin.QuipPortal
import com.noop.concierge.ConciergeNavTarget
import com.noop.core.CoreReaderState
import com.noop.data.WorkoutRow
import com.noop.ui.AppViewModel
import com.noop.ui.CoachHandoff
import com.noop.ui.goose.twin.TwinPortalNavBus
import com.noop.ui.logicalDayNow
import kotlinx.coroutines.launch
import java.time.LocalDate

internal sealed interface GooseRoute {
    data class Drilldown(
        val target: GooseDrilldownRoute,
        val workoutSnapshot: WorkoutRow? = null,
        val journalSelectionId: String? = null,
    ) : GooseRoute
    data object StrainDetail : GooseRoute
    data object Ecg : GooseRoute
    data object LocalBackupExport : GooseRoute
    data object Journal : GooseRoute
    data object LiveHrStress : GooseRoute
    data object StrapHub : GooseRoute
    data object SleepPlanner : GooseRoute
    data object Settings : GooseRoute
    data object Stress : GooseRoute
    data object Breathe : GooseRoute
    data object LiveWorkout : GooseRoute
    data object BiohackLab : GooseRoute
    data class BodyLoadPk(
        val initialTab: GoosePkTab = GoosePkTab.BODY_LOAD_24H,
        val initialEpochDay: Long? = null,
        val initialCompoundId: String? = null,
    ) : GooseRoute
    data class DoseDetail(
        val doseId: String,
        val epochDay: Long,
    ) : GooseRoute
    data object Coach : GooseRoute
    data object CoachSettings : GooseRoute
    data class FoodEnergy(
        val initialSegment: FoodEnergySegment = FoodEnergySegment.LOG,
    ) : GooseRoute
    data class SailingBiomarkers(
        val initialSegment: SailingBiomarkerSegment = SailingBiomarkerSegment.SAILING,
    ) : GooseRoute
    data object Devices : GooseRoute
    data object DataSources : GooseRoute
    data object HardwareLab : GooseRoute
}

private data class GooseStackEntry(
    val entryId: Long,
    val route: GooseRoute,
)

private data class GooseNavSnapshot(
    val depth: Int,
    val entryId: Long?,
    val route: GooseRoute?,
)

private const val ROUTE_SEP = "\u001F"

private fun encodeEntry(entry: GooseStackEntry): String? {
    val encodedRoute = encodeRoute(entry.route) ?: return null
    return "${entry.entryId}$ROUTE_SEP$encodedRoute"
}

private fun decodeEntry(raw: String, workouts: List<WorkoutRow>): GooseStackEntry? {
    val sepIdx = raw.indexOf(ROUTE_SEP)
    if (sepIdx <= 0) return null
    val id = raw.substring(0, sepIdx).toLongOrNull() ?: return null
    val route = decodeRoute(raw.substring(sepIdx + 1), workouts) ?: return null
    return GooseStackEntry(id, route)
}

internal fun encodeRoute(route: GooseRoute): String? = when (route) {
    is GooseRoute.Drilldown -> {
        val payload = GooseDrilldownRouter.serializeRoute(route.target)
        if (route.journalSelectionId != null) "journal_selection$ROUTE_SEP${route.journalSelectionId}$ROUTE_SEP$payload"
        else "drilldown$ROUTE_SEP$payload"
    }
    GooseRoute.StrainDetail -> "strain_detail"
    GooseRoute.Ecg -> "ecg"
    GooseRoute.LocalBackupExport -> "local_backup"
    GooseRoute.Journal -> "journal"
    GooseRoute.LiveHrStress -> "live_hr_stress"
    GooseRoute.StrapHub -> "strap_hub"
    GooseRoute.SleepPlanner -> "sleep_planner"
    GooseRoute.Settings -> "settings"
    GooseRoute.Stress -> "stress"
    GooseRoute.Breathe -> "breathe"
    GooseRoute.LiveWorkout -> "live_workout"
    GooseRoute.BiohackLab -> "biohack_lab"
    is GooseRoute.BodyLoadPk -> if (route.initialEpochDay == null && route.initialCompoundId.isNullOrBlank()) {
        "body_load_pk$ROUTE_SEP${route.initialTab.name}"
    } else {
        "body_load_pk$ROUTE_SEP${route.initialTab.name}$ROUTE_SEP${route.initialEpochDay?.toString().orEmpty()}$ROUTE_SEP${route.initialCompoundId.orEmpty()}"
    }
    is GooseRoute.DoseDetail -> "dose_detail|${route.doseId}|${route.epochDay}"
    GooseRoute.Coach -> "coach"
    GooseRoute.CoachSettings -> "coach_settings"
    is GooseRoute.FoodEnergy -> "food_energy$ROUTE_SEP${route.initialSegment.name}"
    is GooseRoute.SailingBiomarkers -> "sailing$ROUTE_SEP${route.initialSegment.name}"
    GooseRoute.Devices -> "devices"
    GooseRoute.DataSources -> "data_sources"
    GooseRoute.HardwareLab -> "hardware_lab"
}

internal fun decodeRoute(raw: String, workouts: List<WorkoutRow>): GooseRoute? {
    if (raw.startsWith("dose_detail|")) {
        val rest = raw.removePrefix("dose_detail|")
        val lastPipe = rest.lastIndexOf('|')
        if (lastPipe <= 0) return null
        val doseId = rest.substring(0, lastPipe).takeIf { it.isNotBlank() } ?: return null
        val epochDay = rest.substring(lastPipe + 1).toLongOrNull() ?: return null
        return GooseRoute.DoseDetail(doseId = doseId, epochDay = epochDay)
    }
    val parts = raw.split(ROUTE_SEP, limit = 3)
    return when (parts.firstOrNull()) {
        "journal_selection" -> {
            val id = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
            val payload = parts.getOrNull(2) ?: return null
            val target = GooseDrilldownRouter.deserializeRoute(payload) as? GooseDrilldownRoute.JournalEvidence ?: return null
            GooseRoute.Drilldown(target, journalSelectionId = id)
        }
        "drilldown" -> {
            val payload = raw.substringAfter(ROUTE_SEP, "")
            val target = GooseDrilldownRouter.deserializeRoute(payload) ?: return null
            val matchedWorkout = (target as? GooseDrilldownRoute.Workout)?.let { w ->
                workouts.firstOrNull {
                    it.deviceId == w.deviceId && it.source == w.source &&
                        it.sport == w.sport && it.startTs == w.startTs && it.endTs == w.endTs
                } ?: WorkoutRow(
                    deviceId = w.deviceId,
                    startTs = w.startTs,
                    endTs = w.endTs,
                    sport = w.sport,
                    source = w.source,
                )
            }
            GooseRoute.Drilldown(target = target, workoutSnapshot = matchedWorkout)
        }
        "telemetry_grid" -> GooseRoute.Drilldown(GooseDrilldownRoute.DayTimeline(logicalDayNow().toEpochDay()))
        "strain_detail" -> GooseRoute.StrainDetail
        "ecg" -> GooseRoute.Ecg
        "local_backup" -> GooseRoute.LocalBackupExport
        "journal" -> GooseRoute.Journal
        "live_hr_stress" -> GooseRoute.LiveHrStress
        "strap_hub" -> GooseRoute.StrapHub
        "sleep_planner" -> GooseRoute.SleepPlanner
        "settings" -> GooseRoute.Settings
        "stress" -> GooseRoute.Stress
        "breathe" -> GooseRoute.Breathe
        "live_workout" -> GooseRoute.LiveWorkout
        "biohack_lab" -> GooseRoute.BiohackLab
        "body_load_pk" -> {
            val sub = raw.split(ROUTE_SEP)
            GooseRoute.BodyLoadPk(
                initialTab = GoosePkTab.entries.firstOrNull { it.name == sub.getOrNull(1) }
                    ?: GoosePkTab.BODY_LOAD_24H,
                initialEpochDay = sub.getOrNull(2)?.takeIf { it.isNotEmpty() }?.toLongOrNull(),
                initialCompoundId = sub.getOrNull(3)?.takeIf { it.isNotBlank() },
            )
        }
        "dose_detail" -> {
            val doseId = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
            val epochDay = parts.getOrNull(2)?.toLongOrNull() ?: return null
            GooseRoute.DoseDetail(doseId = doseId, epochDay = epochDay)
        }
        "coach" -> GooseRoute.Coach
        "coach_settings" -> GooseRoute.CoachSettings
        "food_energy" -> GooseRoute.FoodEnergy(
            FoodEnergySegment.entries.firstOrNull { it.name == parts.getOrNull(1) }
                ?: FoodEnergySegment.LOG,
        )
        "sailing" -> {
            val seg = SailingBiomarkerSegment.entries.firstOrNull { it.name == parts.getOrNull(1) }
                ?: SailingBiomarkerSegment.SAILING
            if (seg == SailingBiomarkerSegment.BIOMARKERS) {
                GooseRoute.Drilldown(GooseDrilldownRoute.BloodworkVault())
            } else {
                GooseRoute.SailingBiomarkers(SailingBiomarkerSegment.SAILING)
            }
        }
        "devices" -> GooseRoute.Devices
        "data_sources" -> GooseRoute.DataSources
        "hardware_lab" -> GooseRoute.HardwareLab
        else -> null
    }
}

private fun workoutToDrilldown(w: WorkoutRow): GooseRoute.Drilldown = GooseRoute.Drilldown(
    target = GooseDrilldownRoute.Workout(
        deviceId = w.deviceId,
        source = w.source,
        sport = w.sport,
        startTs = w.startTs,
        endTs = w.endTs,
    ),
    workoutSnapshot = w,
)

private fun buildRootLandscapeBlockers(
    registryBlockers: Set<GooseLandscapeBlocker>,
    actionSheetOpen: Boolean,
    startWorkoutOpen: Boolean,
    manualWorkoutOpen: Boolean,
    logMealOpen: Boolean,
    addNapOpen: Boolean,
    ecgSheetOpen: Boolean,
    externalModalOpen: Boolean,
): Set<GooseLandscapeBlocker> {
    val rootModal = actionSheetOpen || startWorkoutOpen || manualWorkoutOpen || addNapOpen || externalModalOpen
    if (registryBlockers.isEmpty() && !rootModal && !logMealOpen && !ecgSheetOpen) return emptySet()
    return buildSet(registryBlockers.size + 3) {
        addAll(registryBlockers)
        if (logMealOpen) add(GooseLandscapeBlocker.FOOD_LOGGER)
        if (ecgSheetOpen) add(GooseLandscapeBlocker.ECG_CAPTURE)
        if (rootModal) add(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    }
}

/**
 * Root navigation shell for Goose's C -> A -> B Progressive Precision interface.
 *
 * Every Core-6 screen, chart drilldown, workout flow, stress curve, breathwork pacer, journal,
 * and backup flow renders natively in Goose with zero Forge/Classic bounces.
 */
@Composable
internal fun GooseRoot(
    viewModel: AppViewModel,
    deepLinks: GooseDeepLinkBus,
    externalModalOpen: Boolean = false,
) {
    val tokens = GooseTheme.tokens
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    LaunchedEffect(coreRevision) { viewModel.loadWorkouts() }

    val scope = rememberCoroutineScope()
    val workouts by viewModel.workouts.collectAsStateWithLifecycle()
    val presentWorkout by viewModel.presentActiveWorkout.collectAsStateWithLifecycle()

    var selectedTab by rememberSaveable { mutableStateOf(GooseTab.Today) }
    var trendsSegment by rememberSaveable { mutableStateOf(TrendsSegment.Trends) }
    var sleepTabMode by rememberSaveable { mutableStateOf(SleepChartViewMode.STAGES) }
    var selectedEpochDay by rememberSaveable { mutableStateOf(logicalDayNow().toEpochDay()) }
    var nextEntryId by rememberSaveable { mutableStateOf(1L) }
    var actionSheetOpen by rememberSaveable { mutableStateOf(false) }
    var startWorkoutOpen by rememberSaveable { mutableStateOf(false) }
    var logMealOpen by rememberSaveable { mutableStateOf(false) }
    var logMealInitialSubView by rememberSaveable { mutableStateOf(FoodCaptureSubView.Main) }
    var manualWorkoutOpen by rememberSaveable { mutableStateOf(false) }
    var addNapOpen by rememberSaveable { mutableStateOf(false) }
    var actionSheetInitialTab by rememberSaveable { mutableStateOf<GooseIntakeCaptureTab?>(null) }
    var ecgSheetOpen by rememberSaveable { mutableStateOf(false) }

    val todayListState = rememberLazyListState()
    val sleepListState = rememberLazyListState()
    val trendsListState = rememberLazyListState()
    val healthMonitorListState = rememberLazyListState()
    val moreListState = rememberLazyListState()
    val saveableStateHolder = rememberSaveableStateHolder()

    // Persist typed navigation stack + per-entry drilldown state across rotation & recreation (`F15`, `C15`)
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

    fun push(route: GooseRoute) {
        if (stack.lastOrNull()?.route != route) {
            val id = nextEntryId++
            stack.add(GooseStackEntry(id, route))
        }
    }
    fun pushDrilldown(target: GooseDrilldownRoute, workoutSnapshot: WorkoutRow? = null) {
        val currentDrilldowns = stack.mapNotNull { (it.route as? GooseRoute.Drilldown)?.target }
        val next = GooseDrilldownRouter.navigate(currentDrilldowns, GooseNavEvent.Push(target))
        if (next.size > currentDrilldowns.size || stack.lastOrNull()?.route !is GooseRoute.Drilldown) {
            push(GooseRoute.Drilldown(target = target, workoutSnapshot = workoutSnapshot))
        }
    }
    fun updateEntryDrilldown(entryId: Long, transform: (GooseDrilldownRoute) -> GooseDrilldownRoute) {
        val idx = stack.indexOfFirst { it.entryId == entryId }
        if (idx < 0) return
        val existing = stack[idx].route as? GooseRoute.Drilldown ?: return
        val updated = GooseDrilldownRouter.navigate(listOf(existing.target), GooseNavEvent.UpdateTop(transform)).lastOrNull()
            ?: return
        if (updated != existing.target) {
            stack[idx] = stack[idx].copy(route = existing.copy(target = updated))
        }
    }
    fun pop() {
        if (stack.isNotEmpty()) {
            val removed = stack.removeAt(stack.lastIndex)
            saveableStateHolder.removeState(removed.entryId)
        }
    }
    fun clearStack() {
        val ids = stack.map { it.entryId }
        stack.clear()
        ids.forEach { saveableStateHolder.removeState(it) }
    }
    fun jumpToDay(date: LocalDate) {
        selectedEpochDay = date.toEpochDay()
        clearStack()
        selectedTab = GooseTab.Today
    }
    fun askCoach(title: String, summary: String) {
        CoachHandoff.pendingCard = title to summary
        push(GooseRoute.Coach)
    }
    fun openConciergeNav(target: ConciergeNavTarget) {
        when (target) {
            is ConciergeNavTarget.RecoveryDetail -> {
                pushDrilldown(GooseDrilldownRoute.RecoveryDetail(GooseChartRange.fromWire(target.range.wire)))
            }
            is ConciergeNavTarget.MetricHistory -> {
                pushDrilldown(
                    GooseDrilldownRoute.MetricHistory(
                        metric = GooseMetricKey.fromWire(target.metricWireKey),
                        range = GooseChartRange.fromWire(target.range.wire),
                        anchorEpochDay = selectedEpochDay,
                    ),
                )
            }
            is ConciergeNavTarget.SleepNight -> {
                val epochDay = runCatching { LocalDate.parse(target.dayKey).toEpochDay() }.getOrDefault(selectedEpochDay)
                pushDrilldown(GooseDrilldownRoute.SleepNight(epochDay))
            }
            is ConciergeNavTarget.DayTimeline -> {
                val epochDay = runCatching { LocalDate.parse(target.dayKey).toEpochDay() }.getOrDefault(selectedEpochDay)
                pushDrilldown(GooseDrilldownRoute.DayTimeline(epochDay, target.metricKey))
            }
            is ConciergeNavTarget.JournalEvidence -> {
                pushDrilldown(GooseDrilldownRoute.JournalEvidence(target.canonical, target.outcome))
            }
            ConciergeNavTarget.FoodCapture -> {
                logMealInitialSubView = FoodCaptureSubView.Main
                logMealOpen = true
            }
            ConciergeNavTarget.FoodLabelOcr -> {
                logMealInitialSubView = FoodCaptureSubView.LabelOcr
                logMealOpen = true
            }
            ConciergeNavTarget.JournalCheckIn -> push(GooseRoute.Journal)
            ConciergeNavTarget.CoachSettings -> push(GooseRoute.CoachSettings)
        }
    }

    LaunchedEffect(presentWorkout) {
        if (presentWorkout && viewModel.consumeActiveWorkoutRequest()) {
            push(GooseRoute.LiveWorkout)
        }
    }

    TwinPortalNavObserver(
        selectedEpochDay = selectedEpochDay,
        onPush = ::push,
        onPushDrilldown = { pushDrilldown(it) },
    )

    val overlayRegistry = remember { GooseOverlayBlockerRegistry() }
    val profileSessionHolder = rememberSaveable(saver = UnifiedDayProfileSessionHolder.Saver) {
        UnifiedDayProfileSessionHolder()
    }
    val today = logicalDayNow()
    val selectedDate = LocalDate.ofEpochDay(selectedEpochDay)
    val topEntry = stack.lastOrNull()
    val navSnapshot = GooseNavSnapshot(depth = stack.size, entryId = topEntry?.entryId, route = topEntry?.route)
    val activeBlockers = buildRootLandscapeBlockers(
        registryBlockers = overlayRegistry.activeBlockers,
        actionSheetOpen = actionSheetOpen,
        startWorkoutOpen = startWorkoutOpen,
        manualWorkoutOpen = manualWorkoutOpen,
        logMealOpen = logMealOpen,
        addNapOpen = addNapOpen,
        ecgSheetOpen = ecgSheetOpen,
        externalModalOpen = externalModalOpen,
    )
    val pendingShortcut by deepLinks.pending.collectAsStateWithLifecycle()
    val shortcutCanOpen = activeBlockers.isEmpty()
    LaunchedEffect(pendingShortcut, shortcutCanOpen) {
        val shortcut = pendingShortcut ?: return@LaunchedEffect
        // An existing capture or dialog keeps its draft and date until the user closes it.
        if (!shortcutCanOpen || !deepLinks.consume(shortcut)) return@LaunchedEffect
        jumpToDay(logicalDayNow())
        when (shortcut) {
            GooseShortcut.Food -> logMealOpen = true
            GooseShortcut.Dose -> {
                actionSheetInitialTab = GooseIntakeCaptureTab.DOSE_AND_STACK
                actionSheetOpen = true
            }
            GooseShortcut.Ecg -> ecgSheetOpen = true
            GooseShortcut.Today -> Unit
        }
    }
    val landscapeDecision = GooseLandscapeStateMachine.evaluate(
        GooseLandscapeContext(
            isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE,
            selectedTab = selectedTab,
            activeRoute = topEntry?.route,
            selectedEpochDay = selectedEpochDay,
            activeBlockers = activeBlockers,
        ),
    )

    BackHandler(
        enabled = landscapeDecision.shouldInterceptRootBack(
            hasBackStack = stack.isNotEmpty(),
            selectedTab = selectedTab,
        ),
    ) {
        if (landscapeDecision.shouldMutateNavOnRootBack(
                hasBackStack = stack.isNotEmpty(),
                selectedTab = selectedTab,
            )
        ) {
            if (stack.isNotEmpty()) pop() else selectedTab = GooseTab.Today
        }
    }

    GooseSnapshotPrewarmEffect(
        viewModel = viewModel,
        selectedDate = selectedDate,
        enabled = selectedTab == GooseTab.Today && stack.isEmpty() && activeBlockers.isEmpty() &&
            !landscapeDecision.fullScreenDailyProfileActive,
    )
    GooseImmersiveSystemBarsEffect(immersiveActive = landscapeDecision.hideSystemBars)

    CompositionLocalProvider(
        LocalGooseOverlayBlockerRegistry provides overlayRegistry,
        LocalGooseLandscapeFullScreenActive provides landscapeDecision.fullScreenDailyProfileActive,
    ) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                if (landscapeDecision.fullScreenDailyProfileActive) tokens.surfaceInstrument else tokens.surfaceCanvas,
            ),
    ) {
        AnimatedContent(
            targetState = navSnapshot,
            contentKey = { it.entryId ?: -1L },
            transitionSpec = {
                GooseMotion.drillTransition(isPush = targetState.depth > initialState.depth)
            },
            label = "goose_route_transition",
        ) { snap ->
            val activeRoute = snap.route
            val activeEntryId = snap.entryId
            if (activeRoute == null || activeEntryId == null) {
                val bottomScrimBrush = remember(tokens.surfaceCanvas) {
                    Brush.verticalGradient(
                        colorStops = arrayOf(
                            0.0f to Color.Transparent,
                            0.22f to tokens.surfaceCanvas.copy(alpha = 0.68f),
                            0.38f to tokens.surfaceCanvas,
                            1.0f to tokens.surfaceCanvas,
                        ),
                    )
                }
                Column(modifier = Modifier.fillMaxSize()) {
                    if (!landscapeDecision.hideTopBarAndDateHeader) {
                        GooseTabTopBar(
                            viewModel = viewModel,
                            selectedTab = selectedTab,
                            selectedDate = selectedDate,
                            today = today,
                            todayListState = todayListState,
                            sleepListState = sleepListState,
                            moreListState = moreListState,
                            onPrevDay = { selectedEpochDay -= 1L },
                            onNextDay = { if (selectedDate.isBefore(today)) selectedEpochDay += 1L },
                            onResetToday = { selectedEpochDay = today.toEpochDay() },
                            onOpenSettings = { push(GooseRoute.Settings) },
                            onOpenStrapHub = { push(GooseRoute.StrapHub) },
                            onActionClick = { actionSheetOpen = true },
                            onOpenTelemetryGrid = if (selectedTab == GooseTab.Today) {
                                { pushDrilldown(GooseDrilldownRoute.DayTimeline(selectedEpochDay)) }
                            } else null,
                        )
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .clipToBounds(),
                    ) {
                        AnimatedContent(
                            targetState = selectedTab,
                            transitionSpec = { GooseMotion.tabTransition() },
                            label = "goose_tab_transition",
                        ) { tab ->
                            when (tab) {
                                GooseTab.Today -> GooseTodayScreen(
                                    selectedDate = selectedDate,
                                    viewModel = viewModel,
                                    listState = todayListState,
                                    onOpenSleep = { selectedTab = GooseTab.Sleep },
                                    onOpenRecovery = { pushDrilldown(GooseDrilldownRoute.RecoveryDetail()) },
                                    onOpenStrain = { push(GooseRoute.StrainDetail) },
                                    onOpenTimeline = { pushDrilldown(GooseDrilldownRoute.DayTimeline(selectedEpochDay)) },
                                    onOpenTelemetryGrid = { pushDrilldown(GooseDrilldownRoute.DayTimeline(selectedEpochDay)) },
                                    onOpenJournal = { push(GooseRoute.Journal) },
                                    onOpenHealthMonitor = {
                                        trendsSegment = TrendsSegment.HealthMonitor
                                        selectedTab = GooseTab.Trends
                                    },
                                    onOpenLiveWorkout = { push(GooseRoute.LiveWorkout) },
                                    onOpenWorkout = { push(workoutToDrilldown(it)) },
                                    onStartActivity = { startWorkoutOpen = true },
                                    onAddPastActivity = { manualWorkoutOpen = true },
                                    onOpenStrapHub = { push(GooseRoute.StrapHub) },
                                    onOpenLocalBackup = { push(GooseRoute.LocalBackupExport) },
                                    onOpenSettings = { push(GooseRoute.Settings) },
                                    onOpenMetric = { m, r -> pushDrilldown(GooseDrilldownRoute.MetricHistory(m, r, selectedEpochDay)) },
                                    onOpenStress = { push(GooseRoute.Stress) },
                                    onOpenFoodEnergy = { push(GooseRoute.FoodEnergy()) },
                                    onOpenCoach = { push(GooseRoute.Coach) },
                                    onOpenConciergeNav = ::openConciergeNav,
                                    onOpenFoodCapture = { sub ->
                                        logMealInitialSubView = sub
                                        logMealOpen = true
                                    },
                                    onOpenDoseDetail = { doseId, epDay -> push(GooseRoute.DoseDetail(doseId, epDay)) },
                                    onOpenBodyLoadPk = { push(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H)) },
                                )
                                GooseTab.Sleep -> GooseSleepScreen(
                                    selectedDate = selectedDate,
                                    viewModel = viewModel,
                                    listState = sleepListState,
                                    onOpenSleepPlanner = { push(GooseRoute.SleepPlanner) },
                                    onOpenMetric = { m, r -> pushDrilldown(GooseDrilldownRoute.MetricHistory(m, r, selectedEpochDay)) },
                                    initialViewMode = sleepTabMode,
                                    onViewModeChanged = { sleepTabMode = it },
                                    onAskCoach = ::askCoach,
                                    onOpenDoseDetail = { doseId, epDay -> push(GooseRoute.DoseDetail(doseId, epDay)) },
                                    onOpenBodyLoadPk = { epDay -> push(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, epDay)) },
                                )
                                GooseTab.Trends -> GooseTrendsHealthScreen(
                                    selectedDate = selectedDate,
                                    segment = trendsSegment,
                                    onSelectSegment = { trendsSegment = it },
                                    viewModel = viewModel,
                                    trendsListState = trendsListState,
                                    healthListState = healthMonitorListState,
                                    onOpenJournal = { push(GooseRoute.Journal) },
                                    onOpenLiveHrStress = { push(GooseRoute.LiveHrStress) },
                                    onOpenEcg = { push(GooseRoute.Ecg) },
                                    onOpenBackupExport = { push(GooseRoute.LocalBackupExport) },
                                    onOpenBloodworkVault = { pushDrilldown(GooseDrilldownRoute.BloodworkVault()) },
                                    onOpenSailingBiomarkers = { seg ->
                                        if (seg == SailingBiomarkerSegment.BIOMARKERS) {
                                            pushDrilldown(GooseDrilldownRoute.BloodworkVault())
                                        } else {
                                            push(GooseRoute.SailingBiomarkers(SailingBiomarkerSegment.SAILING))
                                        }
                                    },
                                    onOpenBodyLoadPkOverlay = { push(GooseRoute.BodyLoadPk(GoosePkTab.MG_OVERLAY_30_90)) },
                                    onOpenStrapHub = { push(GooseRoute.StrapHub) },
                                    onOpenMetric = { m, r -> pushDrilldown(GooseDrilldownRoute.MetricHistory(m, r, selectedEpochDay)) },
                                    onJumpToDay = ::jumpToDay,
                                )
                                GooseTab.More -> GooseMoreScreen(
                                    viewModel = viewModel,
                                    listState = moreListState,
                                    onOpenStrapHub = { push(GooseRoute.StrapHub) },
                                    onOpenJournal = { push(GooseRoute.Journal) },
                                    onOpenFoodEnergy = { push(GooseRoute.FoodEnergy()) },
                                    onOpenCoach = { push(GooseRoute.Coach) },
                                    onOpenSleepPlanner = { push(GooseRoute.SleepPlanner) },
                                    onOpenDataExports = { push(GooseRoute.LocalBackupExport) },
                                    onOpenSettings = { push(GooseRoute.Settings) },
                                    onOpenBloodworkVault = { pushDrilldown(GooseDrilldownRoute.BloodworkVault()) },
                                    onOpenSailingBiomarkers = { push(GooseRoute.SailingBiomarkers(SailingBiomarkerSegment.SAILING)) },
                                )
                            }
                        }

                        if (!landscapeDecision.hideBottomNavigationDock) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .align(Alignment.BottomCenter)
                                    .background(bottomScrimBrush),
                            ) {
                                Spacer(Modifier.height(128.dp))
                                Spacer(Modifier.navigationBarsPadding())
                            }

                            GooseFloatingPillDock(
                                selected = selectedTab,
                                onSelect = { tab ->
                                    if (tab == selectedTab) {
                                        scope.launch {
                                            when (tab) {
                                                GooseTab.Today -> todayListState.animateScrollToItem(0)
                                                GooseTab.Sleep -> sleepListState.animateScrollToItem(0)
                                                GooseTab.Trends -> if (trendsSegment == TrendsSegment.Trends) {
                                                    trendsListState.animateScrollToItem(0)
                                                } else {
                                                    healthMonitorListState.animateScrollToItem(0)
                                                }
                                                GooseTab.More -> moreListState.animateScrollToItem(0)
                                            }
                                        }
                                    } else {
                                        if (tab == GooseTab.Trends) {
                                            trendsSegment = TrendsSegment.Trends
                                        }
                                        selectedTab = tab
                                    }
                                },
                                modifier = Modifier.align(Alignment.BottomCenter),
                            )
                        }
                    }
                }
            } else {
                saveableStateHolder.SaveableStateProvider(key = activeEntryId) {
                    when (activeRoute) {
                        is GooseRoute.Drilldown -> when (val target = activeRoute.target) {
                            is GooseDrilldownRoute.RecoveryDetail -> GooseRecoveryDetailScreen(
                                selectedDate = target.anchorEpochDay?.let { LocalDate.ofEpochDay(it) } ?: selectedDate,
                                viewModel = viewModel,
                                onBack = ::pop,
                                onOpenMetric = { m, r ->
                                    pushDrilldown(GooseDrilldownRoute.MetricHistory(m, r, target.anchorEpochDay ?: selectedEpochDay))
                                },
                                onJumpToDay = ::jumpToDay,
                                initialRange = target.range,
                                onRangeChanged = { newRange ->
                                    updateEntryDrilldown(activeEntryId) { prev ->
                                        (prev as? GooseDrilldownRoute.RecoveryDetail)?.copy(range = newRange) ?: prev
                                    }
                                },
                                onAskCoach = ::askCoach,
                                onOpenDoseDetail = { doseId, epDay -> push(GooseRoute.DoseDetail(doseId, epDay)) },
                                onOpenBodyLoadPk = { epDay -> push(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, epDay)) },
                            )
                            is GooseDrilldownRoute.SleepNight -> Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(
                                        if (landscapeDecision.fullScreenDailyProfileActive) tokens.surfaceInstrument else tokens.surfaceCanvas,
                                    )
                                    .navigationBarsPadding(),
                            ) {
                                val routeDate = LocalDate.ofEpochDay(target.epochDay)
                                if (!landscapeDecision.fullScreenDailyProfileActive) {
                                    GooseSubpageHeader(
                                        title = "Sleep",
                                        subtitle = "$routeDate · SLEEP",
                                        onBack = ::pop,
                                        instrumentMode = false,
                                    )
                                }
                                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                                    GooseSleepScreen(
                                        selectedDate = routeDate,
                                        viewModel = viewModel,
                                        onOpenSleepPlanner = { push(GooseRoute.SleepPlanner) },
                                        onOpenMetric = { m, r -> pushDrilldown(GooseDrilldownRoute.MetricHistory(m, r, target.epochDay)) },
                                        initialViewMode = target.mode,
                                        onViewModeChanged = { newMode ->
                                            updateEntryDrilldown(activeEntryId) { prev ->
                                                (prev as? GooseDrilldownRoute.SleepNight)?.copy(mode = newMode) ?: prev
                                            }
                                        },
                                        onAskCoach = ::askCoach,
                                        onOpenDoseDetail = { doseId, epDay -> push(GooseRoute.DoseDetail(doseId, epDay)) },
                                        onOpenBodyLoadPk = { epDay -> push(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, epDay)) },
                                    )
                                }
                            }
                            is GooseDrilldownRoute.Workout -> {
                                val workoutRow = activeRoute.workoutSnapshot ?: workouts.firstOrNull {
                                    it.deviceId == target.deviceId && it.source == target.source &&
                                        it.sport == target.sport && it.startTs == target.startTs && it.endTs == target.endTs
                                } ?: WorkoutRow(
                                    deviceId = target.deviceId,
                                    startTs = target.startTs,
                                    endTs = target.endTs,
                                    sport = target.sport,
                                    source = target.source,
                                )
                                GooseWorkoutDetailScreen(
                                    workout = workoutRow,
                                    viewModel = viewModel,
                                    onBack = ::pop,
                                    onOpenDoseDetail = { doseId, epDay -> push(GooseRoute.DoseDetail(doseId, epDay)) },
                                    onOpenBodyLoadPk = { epDay -> push(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, epDay)) },
                                )
                            }
                            is GooseDrilldownRoute.MetricHistory -> GooseMetricDrilldownScreen(
                                initialMetric = target.metric,
                                initialRange = target.range,
                                anchorDate = target.anchorEpochDay?.let { LocalDate.ofEpochDay(it) } ?: selectedDate,
                                viewModel = viewModel,
                                onBack = ::pop,
                                onJumpToDay = ::jumpToDay,
                                onOpenMetric = { m, r ->
                                    pushDrilldown(GooseDrilldownRoute.MetricHistory(m, r, target.anchorEpochDay ?: selectedEpochDay))
                                },
                                initialShowShadow = target.showShadow,
                                initialShowStackedStages = target.showStackedStages,
                                onStateChanged = { m, r, anchor, shadow, stacked ->
                                    updateEntryDrilldown(activeEntryId) { prev ->
                                        (prev as? GooseDrilldownRoute.MetricHistory)?.copy(
                                            metric = m,
                                            range = r,
                                            anchorEpochDay = anchor.toEpochDay(),
                                            showShadow = shadow,
                                            showStackedStages = stacked,
                                        ) ?: prev
                                    }
                                },
                                onAskCoach = ::askCoach,
                                onOpenTrendsOverlay = { compoundId ->
                                    push(
                                        GooseRoute.BodyLoadPk(
                                            initialTab = GoosePkTab.MG_OVERLAY_30_90,
                                            initialCompoundId = compoundId,
                                        ),
                                    )
                                },
                            )
                            is GooseDrilldownRoute.JournalEvidence -> GooseJournalImpactDetailScreen(
                                selectionId = activeRoute.journalSelectionId,
                                canonical = target.canonical,
                                outcome = target.outcome,
                                anchorDate = selectedDate,
                                viewModel = viewModel,
                                onBack = ::pop,
                                onJumpToDay = ::jumpToDay,
                                initialViewMode = target.cohort,
                                onViewModeChanged = { mode ->
                                    updateEntryDrilldown(activeEntryId) { prev ->
                                        (prev as? GooseDrilldownRoute.JournalEvidence)?.copy(cohort = mode) ?: prev
                                    }
                                },
                                onAskCoach = ::askCoach,
                            )
                            is GooseDrilldownRoute.DayTimeline -> GooseDayTimelineScreen(
                                selectedDate = LocalDate.ofEpochDay(target.epochDay),
                                viewModel = viewModel,
                                onBack = ::pop,
                                onOpenSleep = { pushDrilldown(GooseDrilldownRoute.SleepNight(target.epochDay)) },
                                onOpenWorkout = { push(workoutToDrilldown(it)) },
                                onOpenJournal = { push(GooseRoute.Journal) },
                                onOpenDoseDetail = { doseId, epDay -> push(GooseRoute.DoseDetail(doseId, epDay)) },
                                onOpenBodyLoadPk = { epDay -> push(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, epDay)) },
                                fullScreenLandscape = landscapeDecision.inPlaceDayTimelineFullScreen,
                                sessionHolder = profileSessionHolder,
                            )
                            is GooseDrilldownRoute.BloodworkVault -> GooseBloodworkScreen(
                                viewModel = viewModel,
                                selectedDate = selectedDate,
                                initialMarkerKey = target.initialMarkerKey,
                                onBack = ::pop,
                            )
                        }
                        GooseRoute.StrainDetail -> GooseStrainDetailScreen(
                            selectedDate = selectedDate,
                            viewModel = viewModel,
                            onBack = ::pop,
                            onStartActivity = { startWorkoutOpen = true },
                            onAddPastActivity = { manualWorkoutOpen = true },
                            onOpenWorkout = { push(workoutToDrilldown(it)) },
                            onOpenTimeline = { pushDrilldown(GooseDrilldownRoute.DayTimeline(selectedEpochDay)) },
                            onOpenDoseDetail = { doseId, epDay -> push(GooseRoute.DoseDetail(doseId, epDay)) },
                            onOpenBodyLoadPk = { epDay -> push(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, epDay)) },
                        )
                        GooseRoute.Ecg -> GooseEcgScreen(
                            viewModel = viewModel,
                            onBack = ::pop,
                            onOpenLocalBackup = { push(GooseRoute.LocalBackupExport) },
                        )
                        GooseRoute.LocalBackupExport -> GooseLocalBackupScreen(
                            viewModel = viewModel,
                            onBack = ::pop,
                        )
                        GooseRoute.Journal -> GooseJournalScreen(
                            selectedDate = selectedDate,
                            viewModel = viewModel,
                            onBack = ::pop,
                            onOpenImpactDetail = { canonical, outcome, select ->
                                // The outgoing list remains composed during the navigation animation.
                                if (stack.lastOrNull()?.entryId == activeEntryId) {
                                    select()?.let { id ->
                                        push(GooseRoute.Drilldown(GooseDrilldownRoute.JournalEvidence(canonical, outcome),
                                            journalSelectionId = id))
                                    }
                                }
                            },
                        )
                        GooseRoute.LiveHrStress -> GooseLiveHrStressScreen(
                            viewModel = viewModel,
                            onBack = ::pop,
                            onOpenStress = { push(GooseRoute.Stress) },
                            onOpenBreathe = { push(GooseRoute.Breathe) },
                            onOpenStrapHub = { push(GooseRoute.StrapHub) },
                        )
                        GooseRoute.StrapHub -> GooseStrapHubScreen(
                            viewModel = viewModel,
                            onBack = ::pop,
                            onOpenDevices = { push(GooseRoute.Devices) },
                        )
                        GooseRoute.SleepPlanner -> GooseSleepPlannerScreen(
                            viewModel = viewModel,
                            onBack = ::pop,
                        )
                        GooseRoute.Settings -> GooseSettingsScreen(
                            viewModel = viewModel,
                            onBack = ::pop,
                            onOpenStrapHub = { push(GooseRoute.StrapHub) },
                            onOpenSleepPlanner = { push(GooseRoute.SleepPlanner) },
                            onOpenCoachSettings = { push(GooseRoute.CoachSettings) },
                            onOpenDataSources = { push(GooseRoute.DataSources) },
                            onOpenBackupSync = { push(GooseRoute.LocalBackupExport) },
                            onOpenTestCentre = { push(GooseRoute.HardwareLab) },
                            onOpenBiohackLab = { push(GooseRoute.BiohackLab) },
                        )
                        GooseRoute.LiveWorkout -> GooseLiveWorkoutScreen(
                            viewModel = viewModel,
                            onClose = ::pop,
                        )
                        GooseRoute.Stress -> GooseStressScreen(
                            selectedDate = selectedDate,
                            viewModel = viewModel,
                            onBack = ::pop,
                            onOpenBreathe = { push(GooseRoute.Breathe) },
                            onOpenSleep = { pushDrilldown(GooseDrilldownRoute.SleepNight(selectedEpochDay)) },
                            onOpenWorkout = { push(workoutToDrilldown(it)) },
                        )
                        GooseRoute.Breathe -> GooseBreatheScreen(
                            viewModel = viewModel,
                            onBack = ::pop,
                        )
                        GooseRoute.BiohackLab -> GooseLabScreen(
                            selectedDate = selectedDate,
                            onBack = ::pop,
                            onOpenSailingBiomarkers = { push(GooseRoute.SailingBiomarkers()) },
                            onOpenFullFoodEnergy = { push(GooseRoute.FoodEnergy()) },
                            onOpenFullCapture = { logMealOpen = true },
                            onOpenBodyLoadPk = { push(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H)) },
                        )
                        is GooseRoute.BodyLoadPk -> GoosePkScreen(
                            selectedDate = activeRoute.initialEpochDay?.let { LocalDate.ofEpochDay(it) } ?: selectedDate,
                            initialTab = activeRoute.initialTab,
                            initialCompoundId = activeRoute.initialCompoundId,
                            onBack = ::pop,
                            onOpenBiomarkers = { pushDrilldown(GooseDrilldownRoute.BloodworkVault()) },
                            onOpenDoseDetail = { doseId, epDay -> push(GooseRoute.DoseDetail(doseId, epDay)) },
                        )
                        is GooseRoute.DoseDetail -> GoosePkDoseDetailScreen(
                            doseId = activeRoute.doseId,
                            epochDay = activeRoute.epochDay,
                            onBack = ::pop,
                            onOpenWorkout = { wid ->
                                workouts.firstOrNull { "workout:${it.deviceId}:${it.startTs}:${it.sport}" == wid }
                                    ?.let { push(workoutToDrilldown(it)) }
                            },
                            onOpenSleepNight = { epDay -> pushDrilldown(GooseDrilldownRoute.SleepNight(epDay)) },
                            onOpenRecoveryDetail = { epDay ->
                                pushDrilldown(GooseDrilldownRoute.RecoveryDetail(anchorEpochDay = epDay))
                            },
                            onOpenMetricHistory = { m, epDay ->
                                pushDrilldown(GooseDrilldownRoute.MetricHistory(m, GooseChartRange.D30, epDay))
                            },
                            onOpenDoseDetail = { doseId, epDay -> push(GooseRoute.DoseDetail(doseId, epDay)) },
                            onOpenTrendsOverlay = { compoundId ->
                                push(
                                    GooseRoute.BodyLoadPk(
                                        initialTab = GoosePkTab.MG_OVERLAY_30_90,
                                        initialCompoundId = compoundId,
                                    ),
                                )
                            },
                        )
                        GooseRoute.Coach -> GooseCoachScreen(
                            onBack = ::pop,
                            onOpenSettings = { push(GooseRoute.CoachSettings) },
                        )
                        GooseRoute.CoachSettings -> GooseCoachSettingsScreen(
                            onBack = ::pop,
                        )
                        is GooseRoute.FoodEnergy -> GooseFoodEnergyScreen(
                            viewModel = viewModel,
                            selectedDate = selectedDate,
                            initialSegment = activeRoute.initialSegment,
                            onBack = ::pop,
                        )
                        is GooseRoute.SailingBiomarkers -> GooseSailingBiomarkersScreen(
                            viewModel = viewModel,
                            selectedDate = selectedDate,
                            initialSegment = activeRoute.initialSegment,
                            onBack = ::pop,
                        )
                        GooseRoute.Devices -> GooseDevicesScreen(
                            viewModel = viewModel,
                            onBack = ::pop,
                            onOpenDataSources = { push(GooseRoute.DataSources) },
                        )
                        GooseRoute.DataSources -> GooseDataSourcesScreen(
                            viewModel = viewModel,
                            onBack = ::pop,
                        )
                        GooseRoute.HardwareLab -> GooseHardwareLabScreen(
                            viewModel = viewModel,
                            onBack = ::pop,
                        )
                    }
                }
            }
        }

        if (landscapeDecision.renderRootLandscapeOverlay) {
            val targetDate = LocalDate.ofEpochDay(landscapeDecision.targetEpochDay)
            GooseDayTimelineScreen(
                selectedDate = targetDate,
                viewModel = viewModel,
                onBack = {},
                onOpenSleep = { pushDrilldown(GooseDrilldownRoute.SleepNight(landscapeDecision.targetEpochDay)) },
                onOpenWorkout = { push(workoutToDrilldown(it)) },
                onOpenJournal = { push(GooseRoute.Journal) },
                onOpenDoseDetail = { doseId, epDay -> push(GooseRoute.DoseDetail(doseId, epDay)) },
                onOpenBodyLoadPk = { epDay -> push(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, epDay)) },
                showHeader = false,
                fullScreenLandscape = true,
                sessionHolder = profileSessionHolder,
            )
        }

        if (actionSheetOpen) {
            GooseActionSheet(
                selectedDate = selectedDate,
                initialCaptureTab = actionSheetInitialTab,
                onDismiss = {
                    actionSheetOpen = false
                    actionSheetInitialTab = null
                },
                onAction = { action ->
                    actionSheetOpen = false
                    actionSheetInitialTab = null
                    when (action) {
                        GooseQuickAction.StartActivity -> startWorkoutOpen = true
                        GooseQuickAction.LogMeal -> logMealOpen = true
                        GooseQuickAction.LogDoseBodyLoad -> push(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H))
                        GooseQuickAction.AddPastActivity -> manualWorkoutOpen = true
                        GooseQuickAction.AddNap -> addNapOpen = true
                        GooseQuickAction.DailyJournal -> push(GooseRoute.Journal)
                        GooseQuickAction.PrivateCoach -> push(GooseRoute.Coach)
                        GooseQuickAction.LiveHrStress -> push(GooseRoute.LiveHrStress)
                    }
                },
            )
        }

        if (startWorkoutOpen) {
            GooseStartWorkoutSheet(
                viewModel = viewModel,
                onDismiss = { startWorkoutOpen = false },
                onStarted = {
                    startWorkoutOpen = false
                    push(GooseRoute.LiveWorkout)
                },
            )
        }

        if (manualWorkoutOpen) {
            GooseManualWorkoutSheet(
                selectedDate = selectedDate,
                editing = null,
                viewModel = viewModel,
                onDismiss = { manualWorkoutOpen = false },
            )
        }

        if (logMealOpen) {
            GooseFoodCaptureSheet(
                selectedDate = selectedDate,
                initialSubView = logMealInitialSubView,
                onDismiss = {
                    logMealOpen = false
                    logMealInitialSubView = FoodCaptureSubView.Main
                },
                onLogged = {
                    logMealOpen = false
                    logMealInitialSubView = FoodCaptureSubView.Main
                },
            )
        }

        if (ecgSheetOpen) {
            GooseEcgCaptureSheet(viewModel.ble) { ecgSheetOpen = false }
        }

        if (addNapOpen) {
            GooseAddNapSheet(
                selectedDate = selectedDate,
                onSave = { startSec, endSec ->
                    addNapOpen = false
                    scope.launch { viewModel.addManualNap(startSec, endSec) }
                },
                onDismiss = { addNapOpen = false },
            )
        }
    }
    }
}

/**
 * Isolated leaf wrapper for [GooseTopBar] so scroll-offset divider transitions (`derivedStateOf`)
 * and strap chrome updates recompose ONLY the top bar, never [GooseRoot] or the active tab body.
 */
@Composable
private fun GooseTabTopBar(
    viewModel: AppViewModel,
    selectedTab: GooseTab,
    selectedDate: LocalDate,
    today: LocalDate,
    todayListState: LazyListState,
    sleepListState: LazyListState,
    moreListState: LazyListState,
    onPrevDay: () -> Unit,
    onNextDay: () -> Unit,
    onResetToday: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenStrapHub: () -> Unit,
    onActionClick: () -> Unit,
    onOpenTelemetryGrid: (() -> Unit)?,
) {
    val strapChrome by viewModel.strapStatusChrome.collectAsStateWithLifecycle()
    val dateLabel = remember(selectedDate, today) {
        GooseLogic.formatEditorialDate(selectedDate, today)
    }
    val showDivider by remember(selectedTab, todayListState, sleepListState, moreListState) {
        derivedStateOf {
            when (selectedTab) {
                GooseTab.Today -> todayListState.firstVisibleItemIndex > 0 || todayListState.firstVisibleItemScrollOffset > 0
                GooseTab.Sleep -> sleepListState.firstVisibleItemIndex > 0 || sleepListState.firstVisibleItemScrollOffset > 0
                GooseTab.Trends -> false
                GooseTab.More -> moreListState.firstVisibleItemIndex > 0 || moreListState.firstVisibleItemScrollOffset > 0
            }
        }
    }
    GooseTopBar(
        chrome = strapChrome,
        titleOverride = if (selectedTab == GooseTab.More) "More" else null,
        dateLabel = dateLabel,
        canGoNextDay = selectedDate.isBefore(today),
        showDivider = showDivider,
        onPrevDay = onPrevDay,
        onNextDay = onNextDay,
        onResetToday = onResetToday,
        onOpenSettings = onOpenSettings,
        onOpenStrapHub = onOpenStrapHub,
        onActionClick = onActionClick,
        onOpenTelemetryGrid = onOpenTelemetryGrid,
    )
}

@Composable
private fun TwinPortalNavObserver(
    selectedEpochDay: Long,
    onPush: (GooseRoute) -> Unit,
    onPushDrilldown: (GooseDrilldownRoute) -> Unit,
) {
    val pending by TwinPortalNavBus.pendingPortal.collectAsStateWithLifecycle()
    LaunchedEffect(pending) {
        val portal = TwinPortalNavBus.consume() ?: return@LaunchedEffect
        when (portal) {
            QuipPortal.NONE,
            QuipPortal.FLAG_TRIAL_CONFOUNDER,
            -> Unit
            QuipPortal.RECOVERY_DETAIL -> onPushDrilldown(GooseDrilldownRoute.RecoveryDetail())
            QuipPortal.SLEEP_DETAIL -> onPushDrilldown(GooseDrilldownRoute.SleepNight(selectedEpochDay))
            QuipPortal.STRAIN_DETAIL -> onPush(GooseRoute.StrainDetail)
            QuipPortal.PK_BODY_LOAD -> onPush(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, selectedEpochDay))
            QuipPortal.FOOD_ENERGY -> onPush(GooseRoute.FoodEnergy())
            QuipPortal.NOF1_LAB -> onPush(GooseRoute.BiohackLab)
            QuipPortal.SAILING_TELEMETRY -> onPush(GooseRoute.SailingBiomarkers(SailingBiomarkerSegment.SAILING))
            QuipPortal.PRIVATE_COACH -> onPush(GooseRoute.Coach)
        }
    }
}
