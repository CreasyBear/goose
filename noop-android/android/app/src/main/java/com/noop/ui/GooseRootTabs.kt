package com.noop.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import com.noop.concierge.ConciergeNavTarget
import com.noop.ui.biohack.GoosePkTab
import com.noop.ui.biohack.SubstancesScreen
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.device.GooseMoreScreen
import com.noop.ui.goose.ChartDoseMarkTarget
import com.noop.ui.goose.GooseFloatingPillDock
import com.noop.ui.goose.GooseMotion
import com.noop.ui.nutrition.EnergyBalanceScreen
import com.noop.ui.nutrition.FoodCaptureSubView
import com.noop.ui.strain.SailingBiomarkerSegment
import com.noop.ui.today.GooseTodayScreen
import com.noop.ui.trends.GooseTrendsHealthScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.time.LocalDate

@Composable
internal fun GooseRootTabsSection(
    viewModel: AppViewModel,
    selectedTab: GooseTab,
    onSelectTab: (GooseTab) -> Unit,
    trendsSegment: TrendsSegment,
    onSelectTrendsSegment: (TrendsSegment) -> Unit,
    selectedDate: LocalDate,
    selectedEpochDay: Long,
    todayListState: LazyListState,
    trendsListState: LazyListState,
    healthMonitorListState: LazyListState,
    moreListState: LazyListState,
    scope: CoroutineScope,
    hideBottomDock: Boolean,
    onPush: (GooseRoute) -> Unit,
    onPushDrilldown: (GooseDrilldownRoute) -> Unit,
    onJumpToDay: (LocalDate) -> Unit,
    onAskCoach: (String, String) -> Unit,
    onOpenConciergeNav: (ConciergeNavTarget) -> Unit,
    onOpenDoseMark: (ChartDoseMarkTarget) -> Unit,
    onStartActivity: () -> Unit,
    onAddPastActivity: () -> Unit,
    onOpenFoodCapture: (FoodCaptureSubView) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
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

    // A door to Doses' or Food's default page selects its docked tab rather than pushing a copy over this one.
    fun openPage(route: GooseRoute) = route.dockedTab()?.let(onSelectTab) ?: onPush(route)
    // Bumped when the lit Doses or Food door is tapped again: that tab returns to its root page and top.
    var reselectSignal by remember { mutableIntStateOf(0) }

    Box(modifier = modifier.fillMaxWidth().clipToBounds()) {
        AnimatedContent(
            targetState = selectedTab,
            transitionSpec = { GooseMotion.tabTransition() },
            label = "goose_tab_transition",
        ) { tab ->
            when (tab) {
                GooseTab.Today -> GooseTodayScreen(
                    onOpenStack = { onPush(GooseRoute.StackDetail(it)) },
                    selectedDate = selectedDate, viewModel = viewModel, listState = todayListState,
                    onOpenSleep = { onPushDrilldown(GooseDrilldownRoute.SleepNight(selectedEpochDay)) },
                    onOpenSleepPlanner = { onPush(GooseRoute.SleepPlanner) },
                    onOpenMomentum = { d -> momentumDestinationRoute(d, selectedEpochDay)?.let(onPush) },
                    onOpenBreathe = { onPush(GooseRoute.Breathe) },
                    onOpenRecovery = { onPushDrilldown(GooseDrilldownRoute.RecoveryDetail()) },
                    onOpenStrain = { onPush(GooseRoute.StrainDetail(selectedEpochDay)) },
                    onOpenTimeline = { onPushDrilldown(GooseDrilldownRoute.DayTimeline(selectedEpochDay)) },
                    onOpenTelemetryGrid = { onPushDrilldown(GooseDrilldownRoute.DayTimeline(selectedEpochDay)) },
                    onOpenJournal = { onPush(GooseRoute.Journal) },
                    onOpenHealthMonitor = { onPush(GooseRoute.Health) },
                    onOpenLiveWorkout = { onPush(GooseRoute.LiveWorkout) },
                    onOpenWorkout = { onPush(workoutToDrilldown(it)) },
                    onStartActivity = onStartActivity, onAddPastActivity = onAddPastActivity,
                    onOpenStrapHub = { onPush(GooseRoute.StrapHub) },
                    onOpenLocalBackup = { onPush(GooseRoute.LocalBackupExport) },
                    onOpenSettings = { onPush(GooseRoute.Settings) },
                    onOpenMetric = { m, r -> onPushDrilldown(GooseDrilldownRoute.MetricHistory(m, r, selectedEpochDay)) },
                    onOpenStress = { onPush(GooseRoute.Stress) },
                    onOpenFoodEnergy = { openPage(GooseRoute.FoodEnergy()) },
                    onOpenCoach = { onPush(GooseRoute.Coach) },
                    onOpenConciergeNav = onOpenConciergeNav, onOpenFoodCapture = onOpenFoodCapture,
                    onOpenDoseDetail = { doseId, epDay -> onPush(GooseRoute.DoseDetail(doseId, epDay)) },
                    onOpenBodyLoadPk = { openPage(GooseRoute.BodyLoadPk()) },
                )
                GooseTab.Doses -> SubstancesScreen(
                    selectedDate = selectedDate, asTab = true, reselectSignal = reselectSignal,
                    onBack = { onSelectTab(GooseTab.Today) },
                    onOpenWeek = { day -> onPush(GooseRoute.StrainDetail(day.toEpochDay(), substances = true)) },
                    onOpenBiomarkers = { onPushDrilldown(GooseDrilldownRoute.BloodworkVault()) },
                    onOpenDoseDetail = { id, ep -> onPush(GooseRoute.DoseDetail(id, ep)) },
                )
                GooseTab.Food -> EnergyBalanceScreen(
                    viewModel = viewModel, selectedDate = selectedDate, asTab = true, reselectSignal = reselectSignal,
                    onBack = { onSelectTab(GooseTab.Today) },
                )
                GooseTab.Trends -> GooseTrendsHealthScreen(
                    selectedDate = selectedDate, segment = trendsSegment,
                    onSelectSegment = {
                        if (it == TrendsSegment.HealthMonitor) onPush(GooseRoute.Health) else onSelectTrendsSegment(it)
                    },
                    viewModel = viewModel, trendsListState = trendsListState, healthListState = healthMonitorListState,
                    onOpenJournal = { onPush(GooseRoute.Journal) },
                    onOpenLiveHrStress = { onPush(GooseRoute.LiveHrStress) },
                    onOpenEcg = { onPush(GooseRoute.Ecg) },
                    onOpenBackupExport = { onPush(GooseRoute.LocalBackupExport) },
                    onOpenBloodworkVault = { onPushDrilldown(GooseDrilldownRoute.BloodworkVault()) },
                    onOpenSailingBiomarkers = { seg ->
                        if (seg == SailingBiomarkerSegment.BIOMARKERS) {
                            onPushDrilldown(GooseDrilldownRoute.BloodworkVault())
                        } else {
                            onPush(GooseRoute.SailingBiomarkers(SailingBiomarkerSegment.SAILING))
                        }
                    },
                    onOpenBodyLoadPkOverlay = { onPush(GooseRoute.BodyLoadPk(GoosePkTab.MG_OVERLAY_30_90, selectedEpochDay)) },
                    onOpenStrapHub = { onPush(GooseRoute.StrapHub) },
                    onOpenMetric = { m, r -> onPushDrilldown(GooseDrilldownRoute.MetricHistory(m, r, selectedEpochDay)) },
                    onJumpToDay = onJumpToDay, onOpenDoseMark = onOpenDoseMark,
                    onOpenHealthspan = { onPush(GooseRoute.Healthspan) },
                )
                GooseTab.More -> GooseMoreScreen(
                    viewModel = viewModel, listState = moreListState,
                    onOpenSleepPlanner = { onPush(GooseRoute.SleepPlanner) },
                    onOpenGoals = { onPush(GooseRoute.Goals) },
                    onOpenHealthspan = { onPush(GooseRoute.Healthspan) },
                    onOpenLab = { onPush(GooseRoute.BiohackLab) },
                    onOpenJournal = { onPush(GooseRoute.Journal) },
                    onOpenBloodworkVault = { onPushDrilldown(GooseDrilldownRoute.BloodworkVault()) },
                    onOpenStrapHub = { onPush(GooseRoute.StrapHub) },
                    onOpenLocalBackup = { onPush(GooseRoute.LocalBackupExport) },
                    onOpenProfile = { onPush(GooseRoute.Profile) },
                    onOpenSettings = { onPush(GooseRoute.Settings) },
                    onOpenAbout = { onPush(GooseRoute.About) },
                )
            }
        }

        if (!hideBottomDock) {
            Column(modifier = Modifier.fillMaxWidth().align(Alignment.BottomCenter).background(bottomScrimBrush)) {
                Spacer(Modifier.height(GooseSpacing.DockClearance))
                Spacer(Modifier.navigationBarsPadding())
            }

            GooseFloatingPillDock(
                selected = selectedTab,
                onSelect = { item ->
                    val tab = item.tab
                    if (tab == selectedTab) {
                        scope.launch {
                            when (tab) {
                                GooseTab.Today -> todayListState.animateScrollToItem(0)
                                GooseTab.Doses, GooseTab.Food -> reselectSignal++
                                GooseTab.Trends -> if (trendsSegment == TrendsSegment.Trends) {
                                    trendsListState.animateScrollToItem(0)
                                } else {
                                    healthMonitorListState.animateScrollToItem(0)
                                }
                                GooseTab.More -> moreListState.animateScrollToItem(0)
                            }
                        }
                    } else {
                        if (tab == GooseTab.Trends) onSelectTrendsSegment(TrendsSegment.Trends)
                        onSelectTab(tab)
                    }
                },
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }
}
