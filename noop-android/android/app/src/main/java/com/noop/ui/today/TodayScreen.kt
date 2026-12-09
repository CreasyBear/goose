package com.noop.ui.today

import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.res.Configuration
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.BuildConfig
import com.noop.CrashCapture
import com.noop.biohack.BiohackStore
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.PkPendingScheduleItem
import com.noop.ble.BackgroundHealth
import com.noop.concierge.ConciergeActionCard
import com.noop.concierge.ConciergeNavTarget
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.runCatchingCancellable
import com.noop.data.WorkoutRow
import com.noop.prefs.NoopPrefs
import com.noop.prefs.UnitPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseEmptyState
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSectionLabel
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.glossary.GooseSourceLabel
import com.noop.ui.goose.DatasetKey
import com.noop.ui.nutrition.FoodCaptureSubView
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.GooseLogic
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.LocalGooseLandscapeFullScreenActive
import com.noop.ui.RecoveryUiState
import com.noop.ui.RegisterGooseLandscapeBlocker
import com.noop.ui.biohack.deleteDose
import com.noop.ui.device.exitGooseSafeMode
import com.noop.ui.device.openOsReadinessFix
import com.noop.ui.rememberTodaySnapshotKey
import com.noop.ui.device.GooseActiveCaptureStatus
import com.noop.ui.device.GooseSafeModeStatus
import com.noop.ui.nutrition.ConciergeActionReviewSheet
import com.noop.ui.recovery.TodayVitalsAlert
import com.noop.ui.recovery.rememberTodayDeviationRadarModel
import com.noop.ui.strain.ActivityConfirmation
import com.noop.ui.logicalDayNow
import com.noop.analytics.CyclePhaseEngine
import com.noop.core.CoreMomentum
import com.noop.ui.BiofeedbackPrefs
import com.noop.ui.StressNudgeCenter
import com.noop.ui.biohack.DoseTakenUndo
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.goals.MomentumSlot
import com.noop.ui.sleep.GooseSleepPlannerLogic
import kotlin.math.roundToInt
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@Composable
fun GooseTodayScreen(
    selectedDate: LocalDate, viewModel: AppViewModel, listState: LazyListState = rememberLazyListState(),
    onOpenSleep: () -> Unit, onOpenRecovery: () -> Unit, onOpenStrain: () -> Unit, onOpenTimeline: () -> Unit,
    onOpenTelemetryGrid: () -> Unit, onOpenJournal: () -> Unit, onOpenHealthMonitor: () -> Unit,
    onOpenLiveWorkout: () -> Unit, onOpenWorkout: (WorkoutRow) -> Unit = {}, onStartActivity: () -> Unit,
    onAddPastActivity: () -> Unit = {}, onOpenStrapHub: () -> Unit, onOpenLocalBackup: () -> Unit = {},
    onOpenSettings: () -> Unit = {}, onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit = { _, _ -> },
    onOpenStress: () -> Unit = {}, onOpenFoodEnergy: () -> Unit = {}, onOpenCoach: () -> Unit = {},
    onOpenConciergeNav: (ConciergeNavTarget) -> Unit = {}, onOpenFoodCapture: (FoodCaptureSubView) -> Unit = {},
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit = { _, _ -> },
    onOpenStack: (String) -> Unit = {}, onOpenBodyLoadPk: () -> Unit = {},
    onOpenSleepPlanner: () -> Unit = {}, onOpenMomentum: (destination: String?) -> Unit = {}, onOpenBreathe: () -> Unit = {},
    activeCaptureSlot: @Composable () -> Unit = { GooseActiveCaptureStatus(viewModel.ble) },
    anomalySlot: @Composable (RecoveryUiState, Map<String, Double>) -> Unit = { state, hcSpo2 ->
        TodayVitalsAlert(
            viewModel = viewModel, selectedDate = selectedDate, recoveryState = state,
            isToday = selectedDate == logicalDayNow(), onOpenRecovery = onOpenRecovery, preloadedHcSpo2ByDay = hcSpo2,
        )
    },
    activityConfirmationSlot: @Composable () -> Unit = { ActivityConfirmation(viewModel, selectedDate, "today") },
    safeModeSlot: (@Composable (onExit: () -> Unit, onCrashLog: () -> Unit) -> Unit)? = { onExit, onCrashLog ->
        GooseSafeModeStatus(onOpenBackup = onOpenLocalBackup, onViewCrashLog = onCrashLog, onExitSafeMode = onExit)
    },
    conciergeReviewSlot: (@Composable (
        cards: List<ConciergeActionCard>, confidences: Map<String, Map<Int, Double>>, committingId: String?,
        statusMessage: String?, onConfirm: (ConciergeActionCard) -> Unit, onDiscard: (ConciergeActionCard) -> Unit,
        onNavigate: (ConciergeNavTarget) -> Unit, onFallback: (ConciergeActionCard.MealCard, String) -> Unit, onClose: () -> Unit,
    ) -> Unit)? = { cards, confs, committingId, statusMsg, onConfirm, onDiscard, onNav, onFallback, onClose ->
        ConciergeActionReviewSheet(
            cards = cards, itemConfidencesByCardId = confs, committingCardId = committingId,
            statusMessage = statusMsg, onConfirmCard = onConfirm, onDiscardCard = onDiscard,
            onNavigate = onNav, onFallbackAction = onFallback, onClose = onClose,
        )
    },
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    var safeModeActive by remember { mutableStateOf(CrashCapture.isSafeMode(context)) }
    var crashLogDialogText by remember { mutableStateOf<String?>(null) }
    val conciergeComposerEnabled by remember(context) {
        NoopPrefs.conciergeComposerEnabledFlow(context)
    }.collectAsStateWithLifecycle(initialValue = false)
    val days by viewModel.recentDays.collectAsStateWithLifecycle()
    val workouts by viewModel.workouts.collectAsStateWithLifecycle()
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val activeStrapId by viewModel.authoritativeDeviceIdFlow.collectAsStateWithLifecycle()

    var symbioteCoachOpen by remember { mutableStateOf(false) }
    var dismissedScheduleSlots by remember(selectedDate) { mutableStateOf<Set<String>>(emptySet()) }
    var loggedSlots by remember(selectedDate) { mutableStateOf<Set<String>>(emptySet()) }
    var loggedDue by remember(selectedDate) { mutableStateOf<List<PkPendingScheduleItem>>(emptyList()) }
    var skippedDue by remember(selectedDate) { mutableStateOf<PkPendingScheduleItem?>(null) }
    var stripClosedAtMs by remember { mutableLongStateOf(-UNDO_STRIP_TAP_GUARD_MS) }
    var streamStickyDue by remember(selectedDate) { mutableStateOf<PkPendingScheduleItem?>(null) }
    var streamUndoSlotKey by remember(selectedDate) { mutableStateOf<String?>(null) }
    var streamPulseTick by remember(selectedDate) { mutableIntStateOf(0) }
    var streamPulseActive by remember(selectedDate) { mutableStateOf(false) }
    var streamFocusActive by remember(selectedDate) { mutableStateOf(false) }

    val zone = rememberTodayZone(coreRevision)
    val today = logicalDayNow()
    val isToday = selectedDate == today
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val cache = viewModel.gooseSnapshots
    val key = rememberTodaySnapshotKey(viewModel, selectedDate, today, zone, activeStrapId)
    val expectedKey = remember(selectedDate, zone.id, key.coreRevision, activeStrapId) {
        DatasetKey(activeStrapId.ifBlank { "core" }, "today", selectedDate.toString(), zone.id, key.coreRevision)
    }
    val (snapshot, seededFromHeld) = rememberTodaySnapshot(viewModel, selectedDate, today, isToday, zone, activeStrapId, isLandscape, key, expectedKey)
    val matchedSnapshot = resolveMatchedTodaySnapshot(snapshot, selectedDate, expectedKey)
    val snapshotReady = matchedSnapshot != null
    val rowsLive = snapshotReady && !seededFromHeld

    if (crashLogDialogText != null || symbioteCoachOpen) RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    if (LocalGooseLandscapeFullScreenActive.current) return

    val dayWorkouts = remember(workouts, selectedDate, zone) {
        workouts.filter { Instant.ofEpochSecond(it.startTs).atZone(zone).toLocalDate() == selectedDate }.sortedByDescending { it.startTs }
    }
    fun gated(action: () -> Unit): () -> Unit = { if (snapshotReady) action() }

    val day = matchedSnapshot?.day
    val baselines = matchedSnapshot?.baselines.orEmpty()
    val currentHour = remember(selectedDate, coreRevision) { LocalTime.now().hour }
    val temp = remember { UnitPrefs.temperature(context) }
    val recoveryState = remember(matchedSnapshot, temp) { resolveTodayHeroRecoveryState(matchedSnapshot, temp) }
    val chargeAwaitsSleep = recoveryState is RecoveryUiState.Settling
    val (vitalsModel, hcSpo2ByDay) = rememberTodayDeviationRadarModel(
        viewModel = viewModel,
        selectedDate = selectedDate,
        recoveryState = recoveryState,
        isToday = isToday,
        skinTempDevOverride = day?.skinTempDev,
    )

    LaunchedEffect(selectedDate) {
        val persisted = withContext(todayIoDispatcher) {
            runCatchingCancellable {
                BiohackStoreProvider.get(context).listFoodSuppressions().filter { it.reason == SLOT_SKIPPED }.map { it.externalRefId }.toSet()
            }.getOrNull()
        }
        if (persisted != null) dismissedScheduleSlots = dismissedScheduleSlots + persisted
    }

    val undoReceipt = remember(loggedDue, skippedDue) { buildDueUndoReceipt(selectedDate, loggedDue, skippedDue) }
    val storeLock = remember { Mutex() }
    val storeAction: ((BiohackStore) -> Unit) -> Unit = { block ->
        scope.launch(NonCancellable) {
            storeLock.withLock { withContext(todayIoDispatcher) { try { block(BiohackStoreProvider.get(context)) } catch (ce: CancellationException) { throw ce } catch (_: Exception) { Unit } } }
        }
    }
    fun afterStrip(open: () -> Unit) { if (rowsLive && SystemClock.elapsedRealtime() - stripClosedAtMs >= UNDO_STRIP_TAP_GUARD_MS) open() }

    val activePendingSchedules = remember(matchedSnapshot?.pendingSchedules, dismissedScheduleSlots) {
        matchedSnapshot?.pendingSchedules.orEmpty().filter { it.slotKey !in dismissedScheduleSlots }
    }
    val nextPendingStreamDue = remember(activePendingSchedules, loggedSlots) {
        activePendingSchedules.firstOrNull { it.slotKey !in loggedSlots }
    }
    LaunchedEffect(activePendingSchedules, dismissedScheduleSlots, loggedSlots, streamUndoSlotKey) {
        val current = streamStickyDue
        if (current == null || current.slotKey in dismissedScheduleSlots) {
            streamStickyDue = nextPendingStreamDue
        } else if (current.slotKey in loggedSlots && streamUndoSlotKey != current.slotKey && nextPendingStreamDue != null) {
            streamStickyDue = nextPendingStreamDue
        }
    }
    LaunchedEffect(streamPulseTick) {
        if (streamPulseTick > 0) {
            streamPulseActive = true
            kotlinx.coroutines.delay(600L)
            streamPulseActive = false
        }
    }
    LaunchedEffect(streamUndoSlotKey) {
        if (streamUndoSlotKey != null) {
            kotlinx.coroutines.delay(4_000L)
            streamUndoSlotKey = null
        }
    }

    val targetBand = remember(day?.charge) { GooseLogic.strainTargetBand(day?.charge) }
    val meterDeltas = remember(day, baselines, dayWorkouts.size) {
        formatTodayQuietMeterDeltas(day, baselines, dayWorkouts.size)
    }
    val vitalCells = rememberVitalCells(day, baselines, snapshotReady, onOpenMetric)
    val foodEnergyLine = rememberFoodEnergyLine(matchedSnapshot, selectedDate, zone, isToday, currentHour)
    val daySectionTitle = remember(selectedDate, today) { GooseLogic.formatDaySectionTitle(selectedDate, today) }
    val stressValText = remember(matchedSnapshot?.daytimeStressMean) {
        matchedSnapshot?.daytimeStressMean?.let { String.format(Locale.US, "%.1f / 3.0", it) } ?: "—"
    }
    // §7.1: from 18:00 the Sleep row's door and the Charge readout carry tonight's bed-by, the planner's own (B10).
    val dates = rememberGooseDateFormats()
    val tonightBed = remember(coreRevision, currentHour) {
        runCatching { GooseSleepPlannerLogic.tonight(context, System.currentTimeMillis()) }.getOrNull()?.bedBy
    }
    val evening = isToday && bedByDoorOpen(ZonedDateTime.now(), tonightBed)
    val bedBy = tonightBed?.let { dates.time(it.toLocalTime()) }
    val healthAlert by viewModel.healthAlert.collectAsStateWithLifecycle()
    val v5 by viewModel.v5Signals.collectAsStateWithLifecycle()
    val cycleTracking by viewModel.cycleTrackingEnabled.collectAsStateWithLifecycle()
    val momentumLive = remember(healthAlert, v5?.cycle, cycleTracking) { momentumLive(healthAlert, v5?.cycle?.takeIf { cycleTracking }) }

    Box(modifier = Modifier.fillMaxSize().background(tokens.surfaceCanvas)) {
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(top = GooseSpacing.S4, bottom = GooseSpacing.DockClearance),
            modifier = Modifier.fillMaxSize(),
        ) {
            item(key = "active_capture", contentType = "capture_banner") { activeCaptureSlot() }
            item(key = "behavioral_banner", contentType = "status_strip") {
                Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
                    TodayBehavioralBannerItem(
                        viewModel = viewModel, daysCount = days.size, coreRevision = coreRevision,
                        safeModeActive = safeModeActive, onExitSafeMode = { safeModeActive = false },
                        onViewCrashLog = { scope.launch { crashLogDialogText = withContext(todayIoDispatcher) { CrashCapture.lastCrash(context) ?: "No crash trace recorded." } } },
                        onOpenLocalBackup = onOpenLocalBackup, onOpenSettings = onOpenSettings,
                        onOpenStrapHub = onOpenStrapHub, safeModeSlot = safeModeSlot,
                    )
                }
            }
            item(key = "stress_check_in", contentType = "status_strip") {
                Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) { TodayStressCheckInItem(onOpenBreathe = onOpenBreathe) }
            }
            item(key = "active_workout", contentType = "live_slab") {
                Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) { TodayActiveWorkoutItem(viewModel = viewModel, onOpenLiveWorkout = onOpenLiveWorkout) }
            }
            item(key = "hero_dial", contentType = "hero") {
                TodayHeroContent(
                    viewModel = viewModel, listState = listState, selectedDate = selectedDate,
                    matchedSnapshot = matchedSnapshot, day = day, dayWorkouts = dayWorkouts,
                    isToday = isToday, symbioteCoachOpen = symbioteCoachOpen, hcSpo2ByDay = hcSpo2ByDay,
                    onToggleSymbioteCoach = { symbioteCoachOpen = !symbioteCoachOpen },
                    onCloseSymbioteCoach = { symbioteCoachOpen = false },
                    onOpenRecovery = onOpenRecovery, onOpenCoach = onOpenCoach,
                    comparison = listOfNotNull(
                        chargeComparisonLine(matchedSnapshot?.yesterdayCharge, baselines[CoreRead.Metric.Charge]),
                        bedBy?.takeIf { evening }?.let { "bed by $it" },
                    ).joinToString(" · ").ifEmpty { null },
                    processWakeGroup = if (isToday && chargeAwaitsSleep) matchedSnapshot?.wakeGroup else null,
                    side = {
                        TodayInstrumentSide(
                            matchedSnapshot = matchedSnapshot,
                            day = day,
                            targetBand = targetBand,
                            meterDeltas = meterDeltas,
                            onOpenSleep = gated(onOpenSleep),
                            sleepDoor = todaySleepDoor(evening, bedBy),
                            onOpenSleepDoor = if (evening && bedBy != null) onOpenSleepPlanner else gated(onOpenSleep),
                            onOpenStrain = gated(onOpenStrain),
                            dayWorkoutsCount = dayWorkouts.size,
                        )
                    },
                    vitals = vitalCells,
                    anomalySlot = { state -> Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) { anomalySlot(state, hcSpo2ByDay) } },
                    zone = zone,
                    coreRevision = coreRevision,
                    streamDueItem = if (isToday) streamStickyDue else null,
                    isStreamDueLogged = streamStickyDue?.slotKey in loggedSlots,
                    canUndoStreamDue = streamStickyDue?.slotKey != null && streamUndoSlotKey == streamStickyDue?.slotKey,
                    showStreamDuePulse = streamPulseActive,
                    onConfirmStreamDue = { item ->
                        if (rowsLive) {
                            loggedSlots = loggedSlots + item.slotKey
                            streamUndoSlotKey = item.slotKey
                            streamPulseTick++
                            storeAction { store ->
                                store.confirmScheduledDose(item.scheduleId, item.slotKey, item.toConfirmDoseEvent(Instant.now().epochSecond))
                            }
                        }
                    },
                    onUndoStreamDue = { item ->
                        streamUndoSlotKey = null
                        streamPulseActive = false
                        loggedSlots = loggedSlots - item.slotKey
                        stripClosedAtMs = SystemClock.elapsedRealtime()
                        storeAction { store -> store.deleteDose(item.slotKey) }
                    },
                    showVitals = false,
                    onFocusActiveChange = { streamFocusActive = it },
                )
            }
            item(key = "hero_vitals", contentType = "vitals") {
                TodayVitalsSummary(
                    vitals = vitalCells,
                    recoveryState = recoveryState,
                    focusActive = streamFocusActive,
                    anomalySlot = { state -> Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) { anomalySlot(state, hcSpo2ByDay) } },
                )
            }
            if (isToday) item(key = "momentum", contentType = "momentum") {
                // MomentumMessage pads its own text to the page edge; its divider runs edge to edge (B-R2-01).
                MomentumSlot(onAction = onOpenMomentum, live = momentumLive)
            }
            if (!symbioteCoachOpen) {
                item(key = "coach_strip", contentType = "coach_strip") { Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) { TodayCoachBrief(onOpenCoach = onOpenCoach) } }
            }
            if (conciergeComposerEnabled) {
                item(key = "concierge", contentType = "composer") {
                    Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
                        Spacer(Modifier.height(GooseSpacing.S8))
                        ConciergeComposer(selectedDate, matchedSnapshot, viewModel.repo, onOpenConciergeNav, onOpenFoodCapture, { cache.noteLocalMutation() }, reviewSheetSlot = conciergeReviewSlot)
                    }
                }
            }
            item(key = "day_header", contentType = "section_header") {
                Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
                    Spacer(Modifier.height(GooseSpacing.S4))
                    GooseSectionLabel(title = daySectionTitle, trailing = "+ Activity", onTrailingClick = if (isToday) onStartActivity else onAddPastActivity)
                    Spacer(Modifier.height(GooseSpacing.S4))
                    if (isToday) activityConfirmationSlot()
                }
            }
            val activityPendingSchedules = activePendingSchedules
                .distinctBy { it.slotKey }
                .let { list ->
                    val heroDueSlot = if (isToday) streamStickyDue?.slotKey else null
                    if (heroDueSlot != null) list.filterNot { it.slotKey == heroDueSlot } else list
                }
            renderTodayDayActivities(
                isToday = isToday, dayWorkouts = dayWorkouts,
                todayPkActivities = matchedSnapshot?.todayPkActivities.orEmpty(),
                pendingSchedules = activityPendingSchedules,
                sleepMinutes = day?.sleepMinutes, snapshotReady = snapshotReady,
                onStartActivity = onStartActivity, onAddPastActivity = onAddPastActivity,
                onOpenSleep = gated(onOpenSleep), onOpenWorkout = { w -> afterStrip { onOpenWorkout(w) } },
                onOpenDose = { id -> afterStrip { onOpenDoseDetail(id, selectedDate.toEpochDay()) } },
                onOpenStack = { id -> afterStrip { onOpenStack(id) } }, onOpenDue = gated(onOpenBodyLoadPk),
                onConfirmScheduleItem = { item -> afterStrip {
                    loggedDue = listOf(item); skippedDue = null; loggedSlots = loggedSlots + item.slotKey
                    if (item.slotKey == streamStickyDue?.slotKey) {
                        streamUndoSlotKey = item.slotKey
                        streamPulseTick++
                    }
                    storeAction { store -> store.confirmScheduledDose(item.scheduleId, item.slotKey, item.toConfirmDoseEvent(Instant.now().epochSecond)) }
                } },
                onConfirmScheduleStack = { items -> afterStrip {
                    loggedDue = items; skippedDue = null; loggedSlots = loggedSlots + items.map { it.slotKey }
                    if (items.any { it.slotKey == streamStickyDue?.slotKey }) {
                        streamUndoSlotKey = streamStickyDue?.slotKey
                        streamPulseTick++
                    }
                    storeAction { store -> val nowSec = Instant.now().epochSecond; store.confirmScheduledStack(items.map { it.toConfirmation(nowSec) }) }
                } },
                onSkipScheduleItem = { item -> afterStrip {
                    dismissedScheduleSlots = dismissedScheduleSlots + item.slotKey; skippedDue = item; loggedDue = emptyList()
                    storeAction { store -> store.suppressExternalRef(item.slotKey, SLOT_SKIPPED) }
                } },
                loggedSlots = loggedSlots,
            )
            renderTodayLogsAndChecks(
                matchedSnapshot = matchedSnapshot, foodEnergyLine = foodEnergyLine, vitalsModel = vitalsModel,
                stressValText = stressValText, onOpenJournal = gated(onOpenJournal),
                onOpenFoodEnergy = gated(onOpenFoodEnergy), onOpenHealthMonitor = gated(onOpenHealthMonitor),
                onOpenStress = gated(onOpenStress), onOpenBodyLoadPk = gated(onOpenBodyLoadPk),
                onOpenTimeline = gated(onOpenTimeline),
            )
        }

        if (undoReceipt != null) {
            UndoReceiptPrompt(
                receipt = undoReceipt, undoInFlight = false,
                onUndo = {
                    val undoLogged = loggedDue; val undoSkipped = skippedDue
                    loggedDue = emptyList(); skippedDue = null; stripClosedAtMs = SystemClock.elapsedRealtime()
                    loggedSlots = loggedSlots - undoLogged.map { it.slotKey }.toSet()
                    dismissedScheduleSlots = dismissedScheduleSlots - setOfNotNull(undoSkipped?.slotKey)
                    storeAction { store ->
                        undoLogged.forEach { store.deleteDose(it.slotKey) }
                        undoSkipped?.let { store.suppressExternalRef(it.slotKey, SLOT_SKIP_UNDONE) }
                    }
                },
                onExpired = { loggedDue = emptyList(); skippedDue = null; stripClosedAtMs = SystemClock.elapsedRealtime() },
                modifier = Modifier.align(Alignment.BottomCenter).padding(start = GooseSpacing.S16, end = GooseSpacing.S16, bottom = GooseSpacing.DockClearance),
            )
        } else if (isToday) {
            DoseTakenUndo(Modifier.align(Alignment.BottomCenter).padding(start = GooseSpacing.S16, end = GooseSpacing.S16, bottom = GooseSpacing.DockClearance))
        }
    }

    crashLogDialogText?.let { rawCrash ->
        GooseConfirmDialog(onDismissRequest = { crashLogDialogText = null }, title = { Text("Last crash trace", style = GooseType.CardTitle) }, text = { Text(rawCrash, style = GooseType.Caption) }, confirmButton = { TextButton(onClick = { crashLogDialogText = null }) { Text("Close") } })
    }
}

@Composable
private fun TodayBehavioralBannerItem(
    viewModel: AppViewModel, daysCount: Int, coreRevision: Long, safeModeActive: Boolean,
    onExitSafeMode: () -> Unit, onViewCrashLog: () -> Unit, onOpenLocalBackup: () -> Unit,
    onOpenSettings: () -> Unit, onOpenStrapHub: () -> Unit,
    safeModeSlot: (@Composable (onExit: () -> Unit, onCrashLog: () -> Unit) -> Unit)? = null,
) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val strapChrome by viewModel.strapStatusChrome.collectAsStateWithLifecycle()
    val truth by viewModel.strapOperationalTruth.collectAsStateWithLifecycle()
    val bluetoothOff = remember(strapChrome.connected, strapChrome.scanning, strapChrome.statusNote) {
        val adapter = runCatching { (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter }.getOrNull()
        adapter != null && !adapter.isEnabled
    }
    val hasPairedStrap = remember(strapChrome.connected, strapChrome.advertisingName, coreRevision) {
        strapChrome.connected || !strapChrome.advertisingName.isNullOrBlank() || NoopPrefs.lastDevice(context) != null
    }
    // B2/B3 (R5-06): every limit that can pause the strap, not only the battery exemption.
    val batteryRestricted = remember(coreRevision) { runCatching { BackgroundHealth.restrictions(context).needsAttention }.getOrDefault(false) }
    val nowSec = System.currentTimeMillis() / 1000L
    val state = remember(safeModeActive, daysCount, hasPairedStrap, bluetoothOff, strapChrome.syncAtForStatus, batteryRestricted) {
        resolveTodayStatusState(safeModeActive, daysCount, hasPairedStrap, BuildConfig.ENABLE_DEMO, bluetoothOff, strapChrome.syncAtForStatus, nowSec, batteryRestricted)
    }
    if (hasPairedStrap && !BuildConfig.ENABLE_DEMO && truth.action != null && state != TodayStatusState.SafeMode && state != TodayStatusState.DayZero) {
        Column {
            GooseStatusStrip(title = truth.badge, detail = truth.reason, dotColor = tokens.signalWarning, actionLabel = truth.action?.label.orEmpty(), onAction = { truth.action?.let(viewModel::performOperationalAction) })
            GooseHairlineDivider(); Spacer(Modifier.height(GooseSpacing.S8))
        }
    } else when (state) {
        TodayStatusState.SafeMode -> Column {
            val exit = { exitGooseSafeMode(context); onExitSafeMode() }
            if (safeModeSlot != null) safeModeSlot(exit, onViewCrashLog) else GooseStatusStrip(title = "Safe mode active", detail = "Recovery mode after startup crash", dotColor = tokens.signalWarning, actionLabel = "Exit", onAction = exit)
            Spacer(Modifier.height(GooseSpacing.S16))
        }
        TodayStatusState.DayZero -> Column {
            GooseEmptyState(title = "Welcome to goose", reason = "Import your WHOOP export locally or pair your WHOOP MG strap to start building baselines.", actionLabel = "Import WHOOP Export", onAction = onOpenSettings, secondaryActionLabel = "Pair WHOOP MG", onSecondaryAction = onOpenStrapHub)
            Spacer(Modifier.height(GooseSpacing.S16))
        }
        TodayStatusState.BluetoothOff -> Column {
            GooseStatusStrip(title = "Bluetooth is off", detail = GooseSourceLabel.formatSyncRecency(strapChrome.syncAtForStatus, nowSec, null), dotColor = tokens.signalWarning, actionLabel = "Strap Hub", onAction = onOpenStrapHub)
            GooseHairlineDivider(); Spacer(Modifier.height(GooseSpacing.S8))
        }
        is TodayStatusState.StaleSync -> Column {
            GooseStatusStrip(title = GooseSourceLabel.formatSyncRecency(strapChrome.syncAtForStatus, nowSec, null), detail = "Pull overnight sleep & HRV from your strap", dotColor = tokens.signalRecoveryMid, actionLabel = "Sync now", onAction = { viewModel.syncNow() })
            GooseHairlineDivider(); Spacer(Modifier.height(GooseSpacing.S8))
        }
        TodayStatusState.BatteryRestricted -> Column {
            GooseStatusStrip(title = "Background sync restricted", detail = "Android battery limits may pause your strap", dotColor = tokens.signalWarning, actionLabel = "Allow", onAction = {
                openOsReadinessFix(context)
            })
            GooseHairlineDivider(); Spacer(Modifier.height(GooseSpacing.S8))
        }
        TodayStatusState.Healthy -> if (strapChrome.backfilling || strapChrome.analyzingHistory) Column {
            GooseStatusStrip(
                title = when { strapChrome.backfilling && strapChrome.peekingHistory -> "Peeking at strap history"; strapChrome.backfilling -> "Syncing strap history"; else -> "Scoring overnight recovery" },
                detail = if (strapChrome.backfilling) GooseBacklogText.syncStripDetail(strapChrome.syncChunksThisSession, strapChrome.backlogAtConnect) else "Updating HRV, RHR & sleep baselines",
                dotColor = tokens.signalStrain, detailMaxLines = if (strapChrome.backfilling && strapChrome.backlogAtConnect != null) Int.MAX_VALUE else 1,
                actionLabel = "Strap", onAction = onOpenStrapHub,
            )
            GooseHairlineDivider(); Spacer(Modifier.height(GooseSpacing.S8))
        }
    }
}

/** Today's Sleep row door (§7.1): `Bed by 21:10` in the evening, `Last night` otherwise. */
internal fun todaySleepDoor(evening: Boolean, bedBy: String?): String = if (evening && bedBy != null) "Bed by $bedBy" else "Last night"

/**
 * §7.1 "from 18:00 until bed": the bed-by door and readout show from 18:00 on the evening of [bedBy] until [bedBy]
 * itself; past it (01:30 against a 22:40 bed-by) the row is back to `Last night`, never a bed-by already gone.
 * Only a bed-by before 06:00 belongs to the evening before; a daytime one (17:00) never opens the door.
 */
internal fun bedByDoorOpen(now: ZonedDateTime, bedBy: ZonedDateTime?): Boolean {
    if (bedBy == null) return false
    val evening = bedBy.toLocalDate().let { if (bedBy.hour >= 6) it else it.minusDays(1) }.atTime(18, 0).atZone(bedBy.zone)
    return !now.isBefore(evening) && now.isBefore(bedBy)
}

/** What the Momentum feed knows live: the health alert, and the cycle phase while cycle tracking reads one. */
internal fun momentumLive(healthAlert: String?, cycle: CyclePhaseEngine.Result?): CoreMomentum.Live {
    val phase = cycle?.phase?.takeIf { it != CyclePhaseEngine.Phase.UNKNOWN && it != CyclePhaseEngine.Phase.LEARNING }
    return CoreMomentum.Live(
        healthAlert = healthAlert,
        cyclePhase = phase?.raw,
        cycleDayLow = cycle?.cycleDayLow.takeIf { phase != null },
        cycleDayHigh = cycle?.cycleDayHigh.takeIf { phase != null },
    )
}

/** How long a stress check-in waits on Today before it is stale. */
private const val STRESS_CHECK_IN_TTL_MS = 60L * 60_000L

/**
 * R5-02 B5: the in-app stress check-in. The strap hook posts it to [StressNudgeCenter]; it shows while the check-in is
 * on and the dip is under an hour old, with its honest numbers, and Breathe opens the guided breath.
 */
@Composable
private fun TodayStressCheckInItem(onOpenBreathe: () -> Unit) {
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val nudge by StressNudgeCenter.pending.collectAsStateWithLifecycle()
    val n = nudge ?: return
    if (!BiofeedbackPrefs.checkInEnabled(context) || System.currentTimeMillis() - n.firedAtMs > STRESS_CHECK_IN_TTL_MS) return
    val detail = listOfNotNull(
        n.fastRMSSD?.let { "HRV ${it.roundToInt()} ms" },
        n.baselineRMSSD?.let { "usual ${it.roundToInt()} ms" },
    ).joinToString(" · ").ifEmpty { "HRV dipped while you were still" }
    Column {
        GooseStatusStrip(title = "Stress check-in", detail = detail, dotColor = tokens.signalWarning, actionLabel = "Breathe", onAction = {
            StressNudgeCenter.dismiss()
            onOpenBreathe()
        })
        // A quiet way out: the card goes, nothing else happens.
        GooseTextDoor(text = "Not now", onClick = StressNudgeCenter::dismiss)
        GooseHairlineDivider(); Spacer(Modifier.height(GooseSpacing.S8))
    }
}

@Composable
private fun TodayActiveWorkoutItem(viewModel: AppViewModel, onOpenLiveWorkout: () -> Unit) {
    val activeWorkout by viewModel.activeWorkout.collectAsStateWithLifecycle()
    val workout = activeWorkout ?: return
    val tokens = GooseTheme.tokens
    Column {
        GooseRecordRow(leadingDotColor = tokens.signalLabActive, title = workout.sport.name, subtitle = "Live session", trailingText = "Open", onClick = onOpenLiveWorkout)
        GooseHairlineDivider()
        Spacer(Modifier.height(GooseSpacing.S16))
    }
}
