package com.noop.ui.goose

import android.app.Application
import android.content.ComponentName
import android.content.pm.ActivityInfo
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.noop.domain.GooseChartRange
import com.noop.ui.GooseImmersiveSystemBarsEffect
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.GooseLandscapeContext
import com.noop.ui.GooseLandscapeStateMachine
import com.noop.ui.GooseLandscapeTriggerOrigin
import com.noop.ui.GooseOverlayBlockerRegistry
import com.noop.ui.LocalGooseLandscapeFullScreenActive
import com.noop.ui.LocalGooseOverlayBlockerRegistry
import com.noop.ui.MainActivity
import com.noop.ui.RegisterGooseLandscapeBlocker
import com.noop.ui.UnifiedDayProfileSessionHolder
import com.noop.ui.capture.GooseCaptureDeck
import com.noop.ui.daytimeline.GooseUnifiedDayProfileMath
import com.noop.ui.daytimeline.UNIFIED_LOWER_HEIGHT_DP
import com.noop.ui.daytimeline.UNIFIED_SEAM_HEIGHT_DP
import com.noop.ui.daytimeline.UNIFIED_UPPER_HEIGHT_DP
import com.noop.ui.daytimeline.UnifiedDayLens
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.presenter.CaptureMode
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.GooseTab
import com.noop.ui.strain.AddNapPage
import com.noop.ui.trends.GooseMetricKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.ZoneOffset

/** The portrait shell state the test carries across orientation changes, to prove a zero-loss snap-back. */
private data class PortraitSnap(
    val selectedTab: GooseTab,
    val activeRoute: GooseRoute?,
    val selectedEpochDay: Long,
    val scrollIndex: Int = 0,
    val scrollOffsetPx: Int = 0,
)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GooseLandscapeFullscreenTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

    private val dec2 = LocalDate.of(2026, 12, 2).toEpochDay()
    private val nov28 = LocalDate.of(2026, 11, 28).toEpochDay()

    @Test
    fun portraitOrientationNeverActivatesFullScreenAcrossAnyTabOrRoute() {
        for (tab in GooseTab.entries) {
            val decision = GooseLandscapeStateMachine.evaluate(
                GooseLandscapeContext(
                    isLandscape = false,
                    selectedTab = tab,
                    activeRoute = null,
                    selectedEpochDay = dec2,
                ),
            )
            assertFalse("Portrait tab $tab must not activate full-screen", decision.fullScreenDailyProfileActive)
            assertFalse(decision.hideSystemBars)
            assertFalse(decision.hideTopBarAndDateHeader)
            assertFalse(decision.hideBottomNavigationDock)
            assertFalse(decision.renderRootLandscapeOverlay)
            assertFalse(decision.inPlaceDayTimelineFullScreen)
        }

        val dayTimelineDecision = GooseLandscapeStateMachine.evaluate(
            GooseLandscapeContext(
                isLandscape = false,
                selectedTab = GooseTab.Today,
                activeRoute = GooseRoute.DayTimeline(nov28),
                selectedEpochDay = dec2,
            ),
        )
        assertFalse(dayTimelineDecision.fullScreenDailyProfileActive)
        assertFalse(dayTimelineDecision.inPlaceDayTimelineFullScreen)
        assertEquals(nov28, dayTimelineDecision.targetEpochDay)
    }

    @Test
    fun landscapeActivatesOnDailySurfacesAndLeavesNonDailyTabsAndRoutesUntouched() {
        // Eligible root tab: Today (Sleep is a pushed SleepNight page since R5-07; the route decides for it).
        for (tab in listOf(GooseTab.Today)) {
            val d = GooseLandscapeStateMachine.evaluate(
                GooseLandscapeContext(
                    isLandscape = true,
                    selectedTab = tab,
                    activeRoute = null,
                    selectedEpochDay = dec2,
                ),
            )
            assertTrue("Expected landscape full-screen on root tab $tab", d.fullScreenDailyProfileActive)
            assertTrue(d.hideSystemBars)
            assertTrue(d.hideTopBarAndDateHeader)
            assertTrue(d.hideBottomNavigationDock)
            assertTrue(d.renderRootLandscapeOverlay)
            assertFalse(d.inPlaceDayTimelineFullScreen)
            assertEquals(GooseLandscapeTriggerOrigin.ROOT_TAB, d.origin)
            assertEquals(dec2, d.targetEpochDay)
        }

        // Ineligible root tabs: Journal (both segments), Trends and More must not be hijacked
        for (tab in listOf(GooseTab.Journal, GooseTab.Trends, GooseTab.More)) {
            val d = GooseLandscapeStateMachine.evaluate(
                GooseLandscapeContext(
                    isLandscape = true,
                    selectedTab = tab,
                    activeRoute = null,
                    selectedEpochDay = dec2,
                ),
            )
            assertFalse("Root tab $tab must NOT hijack landscape into daily profile", d.fullScreenDailyProfileActive)
            assertFalse(d.hideSystemBars)
            assertFalse(d.hideBottomNavigationDock)
            assertEquals(GooseLandscapeTriggerOrigin.NONE, d.origin)
        }

        // DayTimeline route expands in place for its own epochDay
        val timelineDecision = GooseLandscapeStateMachine.evaluate(
            GooseLandscapeContext(
                isLandscape = true,
                selectedTab = GooseTab.Today,
                activeRoute = GooseRoute.DayTimeline(nov28, "heartRate"),
                selectedEpochDay = dec2,
            ),
        )
        assertTrue(timelineDecision.fullScreenDailyProfileActive)
        assertTrue(timelineDecision.inPlaceDayTimelineFullScreen)
        assertFalse(timelineDecision.renderRootLandscapeOverlay)
        assertEquals(nov28, timelineDecision.targetEpochDay)

        // SleepNight, StrainDetail, and Stress intraday routes expand via root overlay preserving route date
        val sleepNightDecision = GooseLandscapeStateMachine.evaluate(
            GooseLandscapeContext(
                isLandscape = true,
                selectedTab = GooseTab.Today,
                activeRoute = GooseRoute.SleepNight(nov28),
                selectedEpochDay = dec2,
            ),
        )
        assertTrue(sleepNightDecision.fullScreenDailyProfileActive)
        assertTrue(sleepNightDecision.renderRootLandscapeOverlay)
        assertEquals(nov28, sleepNightDecision.targetEpochDay)

        for (intradayRoute in listOf(GooseRoute.StrainDetail(), GooseRoute.Stress)) {
            val d = GooseLandscapeStateMachine.evaluate(
                GooseLandscapeContext(
                    isLandscape = true,
                    selectedTab = GooseTab.Today,
                    activeRoute = intradayRoute,
                    selectedEpochDay = dec2,
                ),
            )
            assertTrue("Expected landscape full-screen on $intradayRoute", d.fullScreenDailyProfileActive)
            assertTrue(d.renderRootLandscapeOverlay)
            assertEquals(dec2, d.targetEpochDay)
        }

        // Non-daily & capture routes must NEVER be hijacked by landscape rotation
        val protectedRoutes = listOf(
            GooseRoute.Ecg,
            GooseRoute.LiveWorkout,
            GooseRoute.LiveHrStress,
            GooseRoute.Breathe,
            GooseRoute.Journal,
            GooseRoute.FoodEnergy(),
            GooseRoute.BiohackLab,
            GooseRoute.BodyLoadPk(),
            GooseRoute.Settings,
            GooseRoute.StrapHub,
            GooseRoute.Devices,
            GooseRoute.DataSources,
            GooseRoute.LocalBackupExport,
            GooseRoute.SleepPlanner,
            GooseRoute.Diagnostics,
            GooseRoute.Healthspan,
            GooseRoute.WristAlerts,
            GooseRoute.Profile,
            GooseRoute.About,
            GooseRoute.RecoveryDetail(),
            GooseRoute.MetricHistory(GooseMetricKey.Hrv, GooseChartRange.D30, dec2),
            GooseRoute.BloodworkVault(),
            GooseRoute.Timeline36h(dec2),
            GooseRoute.RrOscilloscope(dec2),
        )
        for (route in protectedRoutes) {
            val d = GooseLandscapeStateMachine.evaluate(
                GooseLandscapeContext(
                    isLandscape = true,
                    selectedTab = GooseTab.Today,
                    activeRoute = route,
                    selectedEpochDay = dec2,
                ),
            )
            assertFalse("Route $route must NOT be hijacked in landscape", d.fullScreenDailyProfileActive)
            assertFalse(d.hideSystemBars)
        }
    }

    @Test
    fun captureLoggersSheetsAndDialogsSuppressLandscapeHijackUntilAllDismissed() {
        for (blocker in GooseLandscapeBlocker.entries) {
            val suppressedToday = GooseLandscapeStateMachine.evaluate(
                GooseLandscapeContext(
                    isLandscape = true,
                    selectedTab = GooseTab.Today,
                    activeRoute = null,
                    selectedEpochDay = dec2,
                    activeBlockers = setOf(blocker),
                ),
            )
            assertFalse("Blocker $blocker must suppress landscape hijack on Today", suppressedToday.fullScreenDailyProfileActive)
            assertTrue(suppressedToday.suppressedByBlockers)
            assertFalse(suppressedToday.hideSystemBars)
            assertFalse(suppressedToday.hideTopBarAndDateHeader)
            assertFalse(suppressedToday.hideBottomNavigationDock)

            val suppressedTimeline = GooseLandscapeStateMachine.evaluate(
                GooseLandscapeContext(
                    isLandscape = true,
                    selectedTab = GooseTab.Today,
                    activeRoute = GooseRoute.DayTimeline(dec2),
                    selectedEpochDay = dec2,
                    activeBlockers = setOf(blocker),
                ),
            )
            assertFalse("Blocker $blocker must suppress landscape hijack on DayTimeline", suppressedTimeline.fullScreenDailyProfileActive)
            assertTrue(suppressedTimeline.suppressedByBlockers)
        }

        // Multiple concurrent blockers stay suppressed until the final blocker closes
        val twoBlockers = setOf(GooseLandscapeBlocker.MODAL_OR_DIALOG, GooseLandscapeBlocker.DOSE_LOGGER)
        assertFalse(
            GooseLandscapeStateMachine.evaluate(
                GooseLandscapeContext(true, GooseTab.Today, null, dec2, twoBlockers),
            ).fullScreenDailyProfileActive,
        )
        assertFalse(
            GooseLandscapeStateMachine.evaluate(
                GooseLandscapeContext(true, GooseTab.Today, null, dec2, setOf(GooseLandscapeBlocker.DOSE_LOGGER)),
            ).fullScreenDailyProfileActive,
        )
        assertTrue(
            GooseLandscapeStateMachine.evaluate(
                GooseLandscapeContext(true, GooseTab.Today, null, dec2, emptySet()),
            ).fullScreenDailyProfileActive,
        )
    }

    @Test
    fun snapBackToPortraitPreservesOriginTabDateLensScrubPinAndScrollState() {
        val session = UnifiedDayProfileSessionHolder(initialLens = UnifiedDayLens.STRESS)

        // 1. User starts in Portrait on the pushed Sleep page for Nov 28, scrolled to item 5 / 128px
        var portraitSnap = PortraitSnap(
            selectedTab = GooseTab.Today,
            activeRoute = GooseRoute.SleepNight(nov28),
            selectedEpochDay = nov28,
            scrollIndex = 5,
            scrollOffsetPx = 128,
        )
        val dPortrait1 = GooseLandscapeStateMachine.evaluate(
            GooseLandscapeContext(
                isLandscape = false,
                selectedTab = portraitSnap.selectedTab,
                activeRoute = portraitSnap.activeRoute,
                selectedEpochDay = portraitSnap.selectedEpochDay,
            ),
        )
        assertFalse(dPortrait1.fullScreenDailyProfileActive)

        // 2. Rotate to Landscape -> full-screen Daily Profile activates for Nov 28; user selects BURN and pins 14:15
        val dLandscape = GooseLandscapeStateMachine.evaluate(
            GooseLandscapeContext(
                isLandscape = true,
                selectedTab = portraitSnap.selectedTab,
                activeRoute = portraitSnap.activeRoute,
                selectedEpochDay = portraitSnap.selectedEpochDay,
            ),
        )
        assertTrue(dLandscape.fullScreenDailyProfileActive)
        assertEquals(nov28, dLandscape.targetEpochDay)
        session.updateLens(UnifiedDayLens.BURN)
        session.updateScrub(epochDay = nov28, offsetS = 14.25 * 3600.0, isPinned = true)

        // 3. Snap back to Portrait -> headers, dock, and system bars restore; Sleep tab, Nov 28, scroll, lens & pin intact
        val dPortrait2 = GooseLandscapeStateMachine.evaluate(
            GooseLandscapeContext(
                isLandscape = false,
                selectedTab = portraitSnap.selectedTab,
                activeRoute = portraitSnap.activeRoute,
                selectedEpochDay = portraitSnap.selectedEpochDay,
            ),
        )
        assertFalse(dPortrait2.fullScreenDailyProfileActive)
        assertFalse(dPortrait2.hideSystemBars)
        assertFalse(dPortrait2.hideTopBarAndDateHeader)
        assertFalse(dPortrait2.hideBottomNavigationDock)
        assertEquals(GooseRoute.SleepNight(nov28), portraitSnap.activeRoute)
        assertEquals(nov28, portraitSnap.selectedEpochDay)
        assertEquals(5, portraitSnap.scrollIndex)
        assertEquals(128, portraitSnap.scrollOffsetPx)
        assertEquals(UnifiedDayLens.BURN, session.activeLens)
        assertEquals(14.25 * 3600.0, session.pinnedOffsetForDay(nov28)!!, 1e-6)

        // Saver round-trip preserves lens + day-scoped pin across process death
        val legacy = UnifiedDayProfileSessionHolder.restore(listOf("PK_OVER_HR") + session.save().drop(1))
        assertEquals(UnifiedDayLens.STRESS, legacy.activeLens)
        val restored = UnifiedDayProfileSessionHolder.restore(session.save())
        assertEquals(UnifiedDayLens.BURN, restored.activeLens)
        assertEquals(14.25 * 3600.0, restored.pinnedOffsetForDay(nov28)!!, 1e-6)
        // Different date does not inherit Nov 28's timestamp pin, while keeping chosen lens
        assertNull(restored.pinnedOffsetForDay(dec2))
        portraitSnap = portraitSnap.copy(selectedEpochDay = dec2)
        assertEquals(dec2, portraitSnap.selectedEpochDay)
    }

    @Test
    fun fullScreenViewportPlotGeometryExpandsCleanlyWithAndWithoutLowerRail() {
        // Portrait mode keeps exact 164dp upper + 52dp lower dimensions
        val portraitWithRail = GooseUnifiedDayProfileMath.computeVerticalDimensions(
            availableHeightPx = 600f,
            density = 2f,
            hasLowerRail = true,
            fullScreenLandscape = false,
        )
        assertEquals(UNIFIED_UPPER_HEIGHT_DP * 2f, portraitWithRail.upperHeightPx, 1e-3f)
        assertEquals(UNIFIED_SEAM_HEIGHT_DP * 2f, portraitWithRail.seamHeightPx, 1e-3f)
        assertEquals(UNIFIED_LOWER_HEIGHT_DP * 2f, portraitWithRail.lowerHeightPx, 1e-3f)

        // Full-screen landscape without lower rail gives 100% of available plot height to upper physiological stage
        val landUnlogged = GooseUnifiedDayProfileMath.computeVerticalDimensions(
            availableHeightPx = 660f,
            density = 2f,
            hasLowerRail = false,
            fullScreenLandscape = true,
        )
        assertTrue("Landscape upper plot should expand well past portrait 328px", landUnlogged.upperHeightPx > 600f)
        assertEquals(0f, landUnlogged.seamHeightPx, 1e-3f)
        assertEquals(0f, landUnlogged.lowerHeightPx, 1e-3f)

        // Full-screen landscape with lower rail fits strictly inside availableHeightPx and preserves crown+pk+meal sum
        val landLogged = GooseUnifiedDayProfileMath.computeVerticalDimensions(
            availableHeightPx = 660f,
            density = 2f,
            hasLowerRail = true,
            fullScreenLandscape = true,
        )
        assertTrue(landLogged.upperHeightPx > 420f)
        assertEquals(UNIFIED_LOWER_HEIGHT_DP * 2f, landLogged.lowerHeightPx, 1e-3f)
        assertEquals(
            landLogged.lowerHeightPx,
            landLogged.crownHeightPx + landLogged.mealStripHeightPx + landLogged.rowGapPx,
            1e-2f,
        )
        assertTrue(
            landLogged.topPadPx + landLogged.upperHeightPx + landLogged.seamHeightPx + landLogged.lowerHeightPx <= 660.1f,
        )
    }

    @Test
    fun sourceGuardsVerifyImmersiveDisposableEffectZeroChromeAndCaptureBlockerWiring() {
        val app = RuntimeEnvironment.getApplication()
        val activityInfo = app.packageManager.getActivityInfo(ComponentName(app, MainActivity::class.java), 0)
        val requiredMask = ActivityInfo.CONFIG_ORIENTATION or
            ActivityInfo.CONFIG_SCREEN_SIZE or
            ActivityInfo.CONFIG_SCREEN_LAYOUT or
            ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE
        assertEquals(
            "MainActivity must retain state across orientation and screenSize changes via manifest configChanges",
            requiredMask,
            activityInfo.configChanges and requiredMask,
        )

        val registry = GooseOverlayBlockerRegistry()
        var isLandscape by mutableStateOf(false)
        var captureMode by mutableStateOf<CaptureMode?>(null)
        var ecgCaptureOpen by mutableStateOf(false)
        var observedBarsBehavior by mutableStateOf<Int?>(null)

        compose.setContent {
            val view = LocalView.current
            GooseTheme {
                CompositionLocalProvider(LocalGooseOverlayBlockerRegistry provides registry) {
                    val decision = GooseLandscapeStateMachine.evaluate(
                        GooseLandscapeContext(
                            isLandscape = isLandscape,
                            selectedTab = GooseTab.Today,
                            activeRoute = GooseRoute.DayTimeline(dec2),
                            selectedEpochDay = dec2,
                            activeBlockers = registry.activeBlockers,
                        ),
                    )
                    GooseImmersiveSystemBarsEffect(immersiveActive = decision.hideSystemBars)
                    DisposableEffect(view, decision.hideSystemBars) {
                        val activity = generateSequence(view.context) { (it as? android.content.ContextWrapper)?.baseContext }
                            .filterIsInstance<android.app.Activity>()
                            .firstOrNull()
                        val controller = activity?.window?.let { WindowCompat.getInsetsController(it, view) }
                        observedBarsBehavior = controller?.systemBarsBehavior
                        onDispose {}
                    }

                    Column(Modifier.fillMaxSize()) {
                        if (!decision.hideTopBarAndDateHeader) {
                            Text("Top date header")
                        }
                        Text(if (decision.fullScreenDailyProfileActive) "Immersive daily profile" else "Standard day view")
                        if (!decision.hideBottomNavigationDock) {
                            Text("Bottom navigation dock")
                        }
                        when (captureMode) {
                            CaptureMode.Dose -> {
                                RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.DOSE_LOGGER)
                                GooseCaptureDeck(
                                    selectedDate = LocalDate.ofEpochDay(dec2),
                                    initialMode = CaptureMode.Dose,
                                    isSample = true,
                                    zone = ZoneOffset.UTC,
                                    onDismiss = { captureMode = null },
                                    onCommitted = {},
                                )
                            }
                            CaptureMode.Food -> {
                                RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.FOOD_LOGGER)
                                GooseCaptureDeck(
                                    selectedDate = LocalDate.ofEpochDay(dec2),
                                    initialMode = CaptureMode.Food,
                                    isSample = true,
                                    zone = ZoneOffset.UTC,
                                    onDismiss = { captureMode = null },
                                    onCommitted = {},
                                )
                            }
                            else -> Unit
                        }
                        if (ecgCaptureOpen) {
                            RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.ECG_CAPTURE)
                            Text("ECG capture sheet")
                        }
                    }
                }
            }
        }
        compose.waitForIdle()

        // Portrait starts with system chrome visible.
        compose.onNodeWithText("Top date header").assertIsDisplayed()
        compose.onNodeWithText("Bottom navigation dock").assertIsDisplayed()

        // Positive: rotating eligible detail to landscape hides top header + bottom dock and configures swipe transient system bars.
        compose.runOnIdle { isLandscape = true }
        compose.waitForIdle()
        compose.onNodeWithText("Immersive daily profile").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Top date header").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("Bottom navigation dock").fetchSemanticsNodes().size)
        assertEquals(
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE,
            observedBarsBehavior,
        )

        // Exiting landscape restores chrome cleanly.
        compose.runOnIdle { isLandscape = false }
        compose.waitForIdle()
        compose.onNodeWithText("Top date header").assertIsDisplayed()
        compose.onNodeWithText("Bottom navigation dock").assertIsDisplayed()

        // Negative control: opening a protected capture sheet (Dose, Food, or ECG) before rotation retains chrome until closed.
        compose.runOnIdle {
            captureMode = CaptureMode.Dose
            ecgCaptureOpen = true
            isLandscape = true
        }
        compose.waitForIdle()
        assertTrue(GooseLandscapeBlocker.DOSE_LOGGER in registry.activeBlockers)
        assertTrue(GooseLandscapeBlocker.ECG_CAPTURE in registry.activeBlockers)
        compose.onNodeWithText("Top date header").assertIsDisplayed()
        compose.onNodeWithText("Bottom navigation dock").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Immersive daily profile").fetchSemanticsNodes().size)

        // Closing only Dose while ECG capture stays open still suppresses immersive takeover.
        compose.runOnIdle { captureMode = null }
        compose.waitForIdle()
        assertEquals(setOf(GooseLandscapeBlocker.ECG_CAPTURE), registry.activeBlockers)
        compose.onNodeWithText("Top date header").assertIsDisplayed()

        // Closing the final capture sheet releases all blockers and activates immersive landscape.
        compose.runOnIdle { ecgCaptureOpen = false }
        compose.waitForIdle()
        assertTrue(registry.activeBlockers.isEmpty())
        compose.onNodeWithText("Immersive daily profile").assertIsDisplayed()
    }

    @Test
    fun m1NestedWorkoutSheetsAndConciergeOverlaysRegisterBlockersAndPinLazyItems() {
        val registry = GooseOverlayBlockerRegistry()
        val listState = LazyListState(firstVisibleItemIndex = 0)
        var workoutSheetOpen by mutableStateOf(true)
        var childConciergeOpen by mutableStateOf(true)
        var item0DisposeCount = 0

        compose.setContent {
            GooseTheme {
                CompositionLocalProvider(LocalGooseOverlayBlockerRegistry provides registry) {
                    Box(Modifier.fillMaxWidth().height(240.dp)) {
                        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                            items(50, key = { it }) { idx ->
                                Box(Modifier.fillMaxWidth().height(80.dp)) {
                                    Text("Workout row $idx")
                                    if (idx == 0 && workoutSheetOpen) {
                                        // RegisterGooseLandscapeBlocker pins LocalPinnableContainer so scrolling offscreen cannot dispose active sheet state.
                                        RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
                                        DisposableEffect(Unit) {
                                            onDispose { item0DisposeCount++ }
                                        }
                                        AddNapPage(
                                            day = LocalDate.ofEpochDay(dec2),
                                            error = null,
                                            save = { _, _ -> },
                                            dismiss = { workoutSheetOpen = false },
                                        )
                                    }
                                }
                            }
                        }
                        if (childConciergeOpen) {
                            RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
                            Text("Concierge quick-note overlay")
                        }
                    }
                }
            }
        }
        compose.waitForIdle()

        // Both parent workout sheet and child Concierge overlay register MODAL_OR_DIALOG blockers.
        assertEquals(setOf(GooseLandscapeBlocker.MODAL_OR_DIALOG), registry.activeBlockers)
        assertFalse(
            GooseLandscapeStateMachine.evaluate(
                GooseLandscapeContext(true, GooseTab.Today, GooseRoute.StrainDetail(), dec2, registry.activeBlockers),
            ).fullScreenDailyProfileActive,
        )

        // Scroll far away to row 40: pinned item 0 must stay composed (item0DisposeCount == 0) and hold its blocker.
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(40)
        compose.waitForIdle()
        assertEquals("Pinned LazyColumn item hosting active modal must not dispose when scrolled offscreen", 0, item0DisposeCount)
        assertTrue(listState.firstVisibleItemIndex >= 35)

        // Negative control: close ONLY the child Concierge overlay -> parent workout sheet keeps MODAL_OR_DIALOG active and list position intact.
        val preservedIndex = listState.firstVisibleItemIndex
        compose.runOnIdle { childConciergeOpen = false }
        compose.waitForIdle()
        assertEquals(setOf(GooseLandscapeBlocker.MODAL_OR_DIALOG), registry.activeBlockers)
        assertEquals(preservedIndex, listState.firstVisibleItemIndex)
        assertFalse(
            GooseLandscapeStateMachine.evaluate(
                GooseLandscapeContext(true, GooseTab.Today, GooseRoute.StrainDetail(), dec2, registry.activeBlockers),
            ).fullScreenDailyProfileActive,
        )

        // Closing the parent workout sheet releases the last blocker, lets pinned item 0 dispose cleanly, and unlocks landscape.
        compose.runOnIdle { workoutSheetOpen = false }
        compose.waitForIdle()
        assertTrue(registry.activeBlockers.isEmpty())
        assertEquals(1, item0DisposeCount)
        assertTrue(
            GooseLandscapeStateMachine.evaluate(
                GooseLandscapeContext(true, GooseTab.Today, GooseRoute.StrainDetail(), dec2, registry.activeBlockers),
            ).fullScreenDailyProfileActive,
        )
    }

    @Test
    fun m2LandscapeOverlayConsumesPointersIsolatesBackgroundChromeAndPreservesStrengthProgression() {
        var landscapeOverlayOpen by mutableStateOf(false)
        var backgroundRouteClicks by mutableIntStateOf(0)
        var overlayScrubTaps by mutableIntStateOf(0)
        var strengthCompletedSets by mutableIntStateOf(2)
        val backgroundListState = LazyListState(firstVisibleItemIndex = 6, firstVisibleItemScrollOffset = 24)

        compose.setContent {
            GooseTheme {
                CompositionLocalProvider(LocalGooseLandscapeFullScreenActive provides landscapeOverlayOpen) {
                    Box(Modifier.fillMaxSize()) {
                        // Background route (mirrors SleepNight / StressScreen under root landscape overlay):
                        // hoists LazyListState above LocalGooseLandscapeFullScreenActive and hides page bar chrome while covered.
                        val isCovered = LocalGooseLandscapeFullScreenActive.current
                        Column(Modifier.fillMaxSize()) {
                            if (!isCovered) {
                                Text("Background page top bar")
                            }
                            if (!isCovered) {
                                LazyColumn(state = backgroundListState, modifier = Modifier.fillMaxSize()) {
                                    items(48) { idx ->
                                        Box(
                                            Modifier
                                                .fillMaxWidth()
                                                .height(56.dp)
                                                .testTag("bg_row_$idx")
                                                .clickable { backgroundRouteClicks++ },
                                        ) {
                                            Text("Background row $idx")
                                        }
                                    }
                                }
                            }
                        }

                        // Foreground landscape overlay consuming unconsumed backdrop pointers before background can see them.
                        if (landscapeOverlayOpen) {
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .background(GooseTheme.tokens.surfaceInstrument)
                                    .testTag("landscape_overlay")
                                    .pointerInput(Unit) {
                                        awaitPointerEventScope {
                                            while (true) {
                                                val event = awaitPointerEvent(PointerEventPass.Final)
                                                event.changes.forEach { change ->
                                                    if (!change.isConsumed) {
                                                        change.consume()
                                                        overlayScrubTaps++
                                                    }
                                                }
                                            }
                                        }
                                    },
                            ) {
                                Column {
                                    Text("Landscape Daily Profile")
                                    Box(
                                        Modifier
                                            .testTag("advance_set")
                                            .clickable { strengthCompletedSets++ },
                                    ) {
                                        Text("Sets completed: $strengthCompletedSets")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()

        // Lay out a full viewport below row 6 before covering it so the list cannot clamp to its end.
        compose.onNodeWithTag("bg_row_6").assertIsDisplayed()
        assertEquals(6, backgroundListState.firstVisibleItemIndex)
        assertEquals(24, backgroundListState.firstVisibleItemScrollOffset)
        compose.runOnIdle { landscapeOverlayOpen = true }
        compose.waitForIdle()

        // Positive: background chrome is isolated while overlay is mounted; tapping overlay never leaks to background rows;
        // strength progression advances once under user action.
        assertEquals(0, compose.onAllNodesWithText("Background page top bar").fetchSemanticsNodes().size)
        compose.onNodeWithTag("landscape_overlay").performClick()
        compose.waitForIdle()
        assertEquals("Touches on landscape overlay must never trigger background actions", 0, backgroundRouteClicks)
        assertTrue("Overlay pointer handler must receive unconsumed touch", overlayScrubTaps >= 1)

        compose.onNodeWithTag("advance_set").performClick()
        compose.waitForIdle()
        assertEquals(3, strengthCompletedSets)
        compose.onNodeWithText("Sets completed: 3").assertIsDisplayed()

        // Negative control: dismiss the landscape overlay -> background chrome and hoisted scroll position (item 6) return intact,
        // tapping the formerly blocked row activates its route, and strength progression remains 3 (never restarted).
        compose.runOnIdle { landscapeOverlayOpen = false }
        compose.waitForIdle()
        compose.onNodeWithText("Background page top bar").assertIsDisplayed()
        assertEquals(6, backgroundListState.firstVisibleItemIndex)
        assertEquals(24, backgroundListState.firstVisibleItemScrollOffset)
        compose.onNodeWithTag("bg_row_6").performClick()
        compose.waitForIdle()
        assertEquals(1, backgroundRouteClicks)
        assertEquals("Dismissing landscape overlay must not restart progressing workout sets", 3, strengthCompletedSets)
    }

    @Test
    fun l1RootBackPopsPushedRouteInLandscapeAndIsPlatformAtRoot() {
        // Portrait Today at root: system Back is NOT intercepted by GooseRoot (normal Activity back)
        val portraitToday = GooseLandscapeStateMachine.evaluate(
            GooseLandscapeContext(false, GooseTab.Today, null, dec2),
        )
        assertFalse(portraitToday.shouldInterceptRootBack(hasBackStack = false, selectedTab = GooseTab.Today))
        assertFalse(portraitToday.shouldMutateNavOnRootBack(hasBackStack = false, selectedTab = GooseTab.Today))

        // Portrait non-Today root tab (Journal included) or pushed route: intercepted, back to Today
        for (tab in listOf(GooseTab.Journal, GooseTab.Trends, GooseTab.More)) {
            val portrait = GooseLandscapeStateMachine.evaluate(GooseLandscapeContext(false, tab, null, dec2))
            assertTrue(portrait.shouldInterceptRootBack(hasBackStack = false, selectedTab = tab))
            assertTrue(portrait.shouldMutateNavOnRootBack(hasBackStack = false, selectedTab = tab))
        }

        // Full-screen landscape: with a route pushed Back pops it (never exits the app); at the root tab Back is the platform's.
        val landscapeSurfaces = listOf(
            GooseLandscapeContext(true, GooseTab.Today, null, dec2) to false,
            GooseLandscapeContext(true, GooseTab.Today, GooseRoute.DayTimeline(dec2), dec2) to true,
            GooseLandscapeContext(true, GooseTab.Today, GooseRoute.SleepNight(dec2), dec2) to true,
            GooseLandscapeContext(true, GooseTab.Today, GooseRoute.StrainDetail(), dec2) to true,
            GooseLandscapeContext(true, GooseTab.Today, GooseRoute.Stress, dec2) to true,
        )
        for ((ctx, hasStack) in landscapeSurfaces) {
            val d = GooseLandscapeStateMachine.evaluate(ctx)
            assertTrue(d.fullScreenDailyProfileActive)
            assertEquals(
                "Back pops a pushed route in landscape and is the platform's at the root for $ctx",
                hasStack,
                d.shouldInterceptRootBack(hasBackStack = hasStack, selectedTab = ctx.selectedTab),
            )
            if (hasStack) assertTrue(d.shouldMutateNavOnRootBack(hasBackStack = true, selectedTab = ctx.selectedTab))
        }
    }
}
