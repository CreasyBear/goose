package com.noop.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.noop.NoopApplication
import com.noop.data.WorkoutRow
import com.noop.ui.biohack.BloodworkScreen
import com.noop.ui.biohack.DoseDetailScreen
import com.noop.ui.biohack.ExperimentsScreen
import com.noop.ui.biohack.GooseJournalImpactDetailScreen
import com.noop.ui.biohack.GoosePkTab
import com.noop.ui.biohack.StackDetailScreen
import com.noop.ui.biohack.SubstancesScreen
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.device.DiagnosticsScreen
import com.noop.ui.device.GooseCoachScreen
import com.noop.ui.device.GooseCoachSettingsScreen
import com.noop.ui.device.GooseDataSourcesScreen
import com.noop.ui.device.GooseDevicesScreen
import com.noop.ui.device.GooseEcgScreen
import com.noop.ui.device.GooseLocalBackupScreen
import com.noop.ui.device.GooseSettingsScreen
import com.noop.ui.device.GooseStrapHubScreen
import com.noop.ui.device.GooseAboutScreen
import com.noop.ui.device.GooseProfileScreen
import com.noop.ui.device.SettingsWristAlertsScreen
import com.noop.ui.goals.GoalsScreen
import com.noop.ui.healthspan.HealthspanScreen
import com.noop.ui.goose.ChartDoseMarkTarget
import com.noop.ui.goose.EpochWindow
import com.noop.ui.nutrition.EnergyBalanceScreen
import com.noop.ui.nutrition.NutritionSummaryView
import com.noop.ui.recovery.BreatheScreen
import com.noop.ui.recovery.HealthScreen
import com.noop.ui.recovery.RecoveryScreen
import com.noop.ui.recovery.StressScreen
import com.noop.ui.sleep.GooseSleepHistoryScreen
import com.noop.ui.sleep.GooseSleepPlannerScreen
import com.noop.ui.strain.LiveWorkoutScreen
import com.noop.ui.strain.PreviousDosesScreen
import com.noop.ui.strain.PreviousSessionsScreen
import com.noop.ui.strain.SailingScreen
import com.noop.ui.strain.StrainDayScreen
import com.noop.ui.strain.WorkoutDetailScreen
import com.noop.ui.strain.WorkoutReferenceStatus
import com.noop.ui.strain.WorkoutResolution
import com.noop.ui.strain.findIn
import com.noop.ui.strain.resolveWorkout
import com.noop.ui.today.GooseDayTimelineScreen
import com.noop.ui.today.GooseJournalScreen
import com.noop.ui.today.GooseLiveHrStressScreen
import com.noop.ui.trends.GooseMetricDrilldownScreen
import com.noop.ui.trends.GooseMetricKey
import java.time.LocalDate

@Composable
internal fun GooseRootRouteBody(
    activeRoute: GooseRoute,
    activeEntryId: Long,
    stack: MutableList<GooseStackEntry>,
    workouts: List<WorkoutRow>,
    selectedDate: LocalDate,
    selectedEpochDay: Long,
    viewModel: AppViewModel,
    inPlaceDayTimelineFullScreen: Boolean,
    profileSessionHolder: UnifiedDayProfileSessionHolder,
    onPop: () -> Unit,
    onPush: (GooseRoute) -> Unit,
    onPushDrilldown: (GooseDrilldownRoute) -> Unit,
    onUpdateEntryDrilldown: (Long, (GooseDrilldownRoute) -> GooseDrilldownRoute) -> Unit,
    onJumpToDay: (LocalDate) -> Unit,
    onAskCoach: (String, String) -> Unit,
    onOpenDoseMark: (ChartDoseMarkTarget) -> Unit,
    onOpenStartWorkout: () -> Unit,
    onOpenManualWorkout: () -> Unit,
    onOpenLogMeal: () -> Unit,
    onDeletedDose: (UndoableCommitReceipt) -> Unit,
) {
    when (activeRoute) {
        is GooseRoute.Drilldown -> when (val target = activeRoute.target) {
            is GooseDrilldownRoute.SleepNight -> Unit
            is GooseDrilldownRoute.RecoveryDetail -> RecoveryScreen(
                selectedDate = target.anchorEpochDay?.let { LocalDate.ofEpochDay(it) } ?: selectedDate,
                viewModel = viewModel, onBack = onPop,
                onOpenMetric = { m, r, day -> onPushDrilldown(GooseDrilldownRoute.MetricHistory(m, r, day.toEpochDay())) },
                onJumpToDay = onJumpToDay, initialRange = target.range,
                onRangeChanged = { r -> onUpdateEntryDrilldown(activeEntryId) { (it as? GooseDrilldownRoute.RecoveryDetail)?.copy(range = r) ?: it } },
                onAskCoach = onAskCoach, onOpenDoseDetail = { id, ep -> onPush(GooseRoute.DoseDetail(id, ep)) },
                onOpenBodyLoadPk = { ep -> onPush(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, ep)) },
            )
            is GooseDrilldownRoute.Workout -> {
                val context = LocalContext.current
                var attempt by rememberSaveable(target) { mutableIntStateOf(0) }
                val known = activeRoute.workoutSnapshot ?: target.findIn(workouts)
                var resolution by remember(target, known, attempt) {
                    mutableStateOf<WorkoutResolution>(known?.let(WorkoutResolution::Found) ?: WorkoutResolution.Loading)
                }
                LaunchedEffect(target, known, attempt) {
                    if (known == null) resolution = resolveWorkout(target) {
                        val app = context.applicationContext as NoopApplication
                        val local = app.repository.workouts(target.deviceId, target.startTs, target.startTs, Int.MAX_VALUE)
                        if (target.findIn(local) == null && target.deviceId == target.source) viewModel.readWorkoutHistory() else local
                    }
                }
                val row = (resolution as? WorkoutResolution.Found)?.row
                if (row != null) {
                    WorkoutDetailScreen(
                        workout = row, viewModel = viewModel, onBack = onPop,
                        onPreviousSessions = { onPush(GooseRoute.PreviousSessions(workoutHistoryTarget(it))) },
                        onOpenDoseDetail = { id, ep -> onPush(GooseRoute.DoseDetail(id, ep)) },
                        onOpenBodyLoadPk = { ep -> onPush(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, ep)) },
                        onWorkoutSaved = { replaceWorkoutStackEntry(stack, activeEntryId, it) },
                    )
                } else {
                    WorkoutReferenceStatus(resolution, target, onRetry = { attempt++ }, onBack = onPop)
                }
            }
            is GooseDrilldownRoute.MetricHistory -> GooseMetricDrilldownScreen(
                initialMetric = target.metric, initialRange = target.range,
                anchorDate = target.anchorEpochDay?.let { LocalDate.ofEpochDay(it) } ?: selectedDate,
                viewModel = viewModel, onBack = onPop, onJumpToDay = onJumpToDay,
                onOpenMetric = { m: GooseMetricKey, r: GooseChartRange ->
                    onPushDrilldown(GooseDrilldownRoute.MetricHistory(m, r, target.anchorEpochDay ?: selectedEpochDay))
                },
                initialShowShadow = target.showShadow, initialShowStackedStages = target.showStackedStages,
                onStateChanged = { m, r, anchor, shadow, stacked ->
                    onUpdateEntryDrilldown(activeEntryId) { prev ->
                        (prev as? GooseDrilldownRoute.MetricHistory)?.copy(
                            metric = m, range = r, anchorEpochDay = anchor.toEpochDay(),
                            showShadow = shadow, showStackedStages = stacked,
                        ) ?: prev
                    }
                },
                onAskCoach = onAskCoach, onOpenDoseMark = onOpenDoseMark,
                onOpenTrendsOverlay = { cid -> onPush(GooseRoute.BodyLoadPk(GoosePkTab.MG_OVERLAY_30_90, initialCompoundId = cid)) },
            )
            is GooseDrilldownRoute.JournalEvidence -> GooseJournalImpactDetailScreen(
                selectionId = activeRoute.journalSelectionId, canonical = target.canonical,
                outcome = target.outcome, anchorDate = selectedDate, viewModel = viewModel,
                onBack = onPop, onJumpToDay = onJumpToDay, initialViewMode = target.cohort,
                onViewModeChanged = { mode ->
                    onUpdateEntryDrilldown(activeEntryId) { (it as? GooseDrilldownRoute.JournalEvidence)?.copy(cohort = mode) ?: it }
                },
                onAskCoach = onAskCoach,
                onTestThis = { onPush(GooseRoute.BiohackLab) },
            )
            is GooseDrilldownRoute.DayTimeline -> GooseDayTimelineScreen(
                selectedDate = LocalDate.ofEpochDay(target.epochDay), viewModel = viewModel, onBack = onPop,
                onOpenSleep = { onPushDrilldown(GooseDrilldownRoute.SleepNight(target.epochDay)) },
                onOpenWorkout = { onPush(workoutToDrilldown(it)) }, onOpenJournal = { onPush(GooseRoute.Journal) },
                onOpenDoseDetail = { id, ep -> onPush(GooseRoute.DoseDetail(id, ep)) },
                onOpenBodyLoadPk = { ep -> onPush(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, ep)) },
                fullScreenLandscape = inPlaceDayTimelineFullScreen, sessionHolder = profileSessionHolder,
            )
            is GooseDrilldownRoute.BloodworkVault -> BloodworkScreen(
                viewModel = viewModel, selectedDate = selectedDate,
                initialMarkerKey = target.initialMarkerKey, onBack = onPop,
            )
        }
        is GooseRoute.SleepHistory -> GooseSleepHistoryScreen(
            LocalDate.ofEpochDay(activeRoute.epochDay), viewModel, onPop,
            onOpenNight = { date, night ->
                onPushDrilldown(GooseDrilldownRoute.SleepNight(date.toEpochDay(), interval = night?.let { EpochWindow(it.startTs, it.endTs) }))
            },
        )
        is GooseRoute.StrainDetail -> StrainDayScreen(
            selectedDate = activeRoute.epochDay?.let(LocalDate::ofEpochDay) ?: selectedDate,
            substances = activeRoute.substances, viewModel = viewModel, onBack = onPop,
            onSelectDate = { day ->
                val idx = stack.indexOfFirst { it.first == activeEntryId }
                if (idx >= 0) stack[idx] = stack[idx].first to activeRoute.copy(epochDay = day.toEpochDay())
            },
            onOpenSubstancesWeek = { day -> onPush(GooseRoute.StrainDetail(day.toEpochDay(), substances = true)) },
            onStartActivity = onOpenStartWorkout, onAddPastActivity = onOpenManualWorkout,
            onOpenWorkout = { onPush(workoutToDrilldown(it)) },
            onOpenTimeline = { day -> onPushDrilldown(GooseDrilldownRoute.DayTimeline(day.toEpochDay())) },
            onOpenMetric = { metric, day -> onPushDrilldown(GooseDrilldownRoute.MetricHistory(metric, GooseChartRange.D7, day.toEpochDay())) },
            onOpenDoseDetail = { id, ep -> onPush(GooseRoute.DoseDetail(id, ep)) },
            onOpenBodyLoadPk = { ep -> onPush(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, ep)) },
        )
        GooseRoute.Health -> HealthScreen(
            selectedDate = selectedDate, viewModel = viewModel, onBack = onPop,
            onOpenMetric = { m, r -> onPushDrilldown(GooseDrilldownRoute.MetricHistory(m, r, selectedEpochDay)) },
            onOpenLiveHrStress = { onPush(GooseRoute.LiveHrStress) }, onOpenEcg = { onPush(GooseRoute.Ecg) },
            onOpenBackupExport = { onPush(GooseRoute.LocalBackupExport) },
            onOpenBloodworkVault = { onPushDrilldown(GooseDrilldownRoute.BloodworkVault()) },
            onOpenBodyLoadPkOverlay = { onPush(GooseRoute.BodyLoadPk(GoosePkTab.MG_OVERLAY_30_90, selectedEpochDay)) },
            onOpenStrapHub = { onPush(GooseRoute.StrapHub) },
        )
        GooseRoute.Ecg -> GooseEcgScreen(viewModel = viewModel, onBack = onPop, onOpenLocalBackup = { onPush(GooseRoute.LocalBackupExport) })
        GooseRoute.LocalBackupExport -> GooseLocalBackupScreen(viewModel = viewModel, onBack = onPop)
        GooseRoute.Journal -> GooseJournalScreen(
            selectedDate = selectedDate, viewModel = viewModel, onBack = onPop,
            onOpenImpactDetail = { canonical, outcome, select ->
                if (stack.lastOrNull()?.first == activeEntryId) {
                    select()?.let { id ->
                        onPush(GooseRoute.Drilldown(GooseDrilldownRoute.JournalEvidence(canonical, outcome), journalSelectionId = id))
                    }
                }
            },
        )
        GooseRoute.LiveHrStress -> GooseLiveHrStressScreen(
            viewModel = viewModel, onBack = onPop, onOpenStress = { onPush(GooseRoute.Stress) },
            onOpenBreathe = { onPush(GooseRoute.Breathe) }, onOpenStrapHub = { onPush(GooseRoute.StrapHub) },
        )
        GooseRoute.StrapHub -> GooseStrapHubScreen(
            viewModel = viewModel, onBack = onPop, onOpenDevices = { onPush(GooseRoute.Devices) },
            onOpenWristAlerts = { onPush(GooseRoute.WristAlerts) }, onOpenDiagnostics = { onPush(GooseRoute.Diagnostics) },
        )
        GooseRoute.SleepPlanner -> GooseSleepPlannerScreen(viewModel = viewModel, onBack = onPop)
        GooseRoute.Settings -> GooseSettingsScreen(
            viewModel = viewModel, onBack = onPop, onOpenStrapHub = { onPush(GooseRoute.StrapHub) },
            onOpenSleepPlanner = { onPush(GooseRoute.SleepPlanner) }, onOpenCoachSettings = { onPush(GooseRoute.CoachSettings) },
            onOpenDataSources = { onPush(GooseRoute.DataSources) }, onOpenBackupSync = { onPush(GooseRoute.LocalBackupExport) },
            onOpenWristAlerts = { onPush(GooseRoute.WristAlerts) },
        )
        GooseRoute.WristAlerts -> SettingsWristAlertsScreen(onBack = onPop, viewModel = viewModel, onOpenStress = { onPush(GooseRoute.Stress) })
        GooseRoute.Goals -> GoalsScreen(onBack = onPop)
        GooseRoute.Healthspan -> HealthspanScreen(
            onBack = onPop,
            onOpenMetric = { m, r -> onPushDrilldown(GooseDrilldownRoute.MetricHistory(m, r, selectedEpochDay)) },
        )
        GooseRoute.Profile -> GooseProfileScreen(viewModel = viewModel, onBack = onPop)
        GooseRoute.About -> GooseAboutScreen(onBack = onPop)
        GooseRoute.LiveWorkout -> LiveWorkoutScreen(viewModel = viewModel, onClose = onPop)
        GooseRoute.Stress -> StressScreen(
            selectedDate = selectedDate, viewModel = viewModel, onBack = onPop, onOpenBreathe = { onPush(GooseRoute.Breathe) },
            onOpenSleep = { onPushDrilldown(GooseDrilldownRoute.SleepNight(selectedEpochDay)) },
            onOpenWorkout = { onPush(workoutToDrilldown(it)) },
        )
        GooseRoute.Breathe -> BreatheScreen(viewModel = viewModel, onBack = onPop)
        GooseRoute.BiohackLab -> ExperimentsScreen(
            selectedDate = selectedDate, onBack = onPop,
            onOpenSailingBiomarkers = { onPush(GooseRoute.SailingBiomarkers()) },
            onOpenSubstances = { onPush(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H)) },
            nutrition = { summary, mealTiming, zone ->
                NutritionSummaryView(
                    selectedDate = selectedDate, summary = summary, resolvedMealTiming = mealTiming, zone = zone,
                    onOpenFullFoodEnergy = { onPush(GooseRoute.FoodEnergy()) }, onOpenFullCapture = onOpenLogMeal,
                )
            },
        )
        is GooseRoute.BodyLoadPk -> SubstancesScreen(
            selectedDate = activeRoute.initialEpochDay?.let { LocalDate.ofEpochDay(it) } ?: selectedDate,
            initialTab = activeRoute.initialTab, initialCompoundId = activeRoute.initialCompoundId,
            onOpenWeek = { day -> onPush(GooseRoute.StrainDetail(day.toEpochDay(), substances = true)) }, onBack = onPop,
            onOpenBiomarkers = { onPushDrilldown(GooseDrilldownRoute.BloodworkVault()) },
            onOpenDoseDetail = { id, ep -> onPush(GooseRoute.DoseDetail(id, ep)) },
        )
        is GooseRoute.PreviousDoses -> PreviousDosesScreen(activeRoute.doseId, onBack = onPop, onOpen = onPush)
        is GooseRoute.PreviousSessions -> PreviousSessionsScreen(activeRoute.workout, viewModel, onBack = onPop, onOpen = onPush)
        is GooseRoute.StackDetail -> StackDetailScreen(
            activeRoute.id, onPop, onStack = { onPush(GooseRoute.StackDetail(it)) },
            onDose = { id, day -> onPush(GooseRoute.DoseDetail(id, day)) },
        )
        is GooseRoute.DoseDetail -> DoseDetailScreen(
            doseId = activeRoute.doseId, epochDay = activeRoute.epochDay, onBack = onPop, onDeleted = onDeletedDose,
            onOpenWorkout = { onPushDrilldown(workoutHistoryTarget(it)) },
            onOpenSleepNight = { ep -> onPushDrilldown(GooseDrilldownRoute.SleepNight(ep)) },
            onOpenRecoveryDetail = { ep -> onPushDrilldown(GooseDrilldownRoute.RecoveryDetail(anchorEpochDay = ep)) },
            onOpenMetricHistory = { m, ep -> onPushDrilldown(GooseDrilldownRoute.MetricHistory(m, GooseChartRange.D30, ep)) },
            onPreviousDoses = { onPush(GooseRoute.PreviousDoses(it)) },
            onOpenDoseDetail = { id, ep -> onPush(GooseRoute.DoseDetail(id, ep)) },
            onOpenStack = { onPush(GooseRoute.StackDetail(it)) },
            onOpenTrendsOverlay = { cid -> onPush(GooseRoute.BodyLoadPk(GoosePkTab.MG_OVERLAY_30_90, initialCompoundId = cid)) },
        )
        GooseRoute.Coach -> GooseCoachScreen(onBack = onPop, onOpenSettings = { onPush(GooseRoute.CoachSettings) })
        GooseRoute.CoachSettings -> GooseCoachSettingsScreen(onBack = onPop)
        is GooseRoute.FoodEnergy -> EnergyBalanceScreen(
            viewModel = viewModel, selectedDate = selectedDate, initialSegment = activeRoute.initialSegment, onBack = onPop,
        )
        is GooseRoute.SailingBiomarkers -> SailingScreen(
            viewModel = viewModel, selectedDate = selectedDate, initialSegment = activeRoute.initialSegment, onBack = onPop,
        )
        GooseRoute.Devices -> GooseDevicesScreen(
            viewModel = viewModel, onBack = onPop, onOpenDataSources = { onPush(GooseRoute.DataSources) },
        )
        GooseRoute.DataSources -> GooseDataSourcesScreen(viewModel = viewModel, onBack = onPop)
        GooseRoute.Diagnostics -> DiagnosticsScreen(viewModel = viewModel, onBack = onPop)
    }
}
