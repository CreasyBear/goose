package com.noop.ui.goose


import com.noop.ui.GooseDrilldownRoute
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.GooseLandscapeContext
import com.noop.ui.GooseLandscapeStateMachine
import com.noop.ui.GooseLandscapeTriggerOrigin
import com.noop.ui.GooseOverlayBlockerRegistry
import com.noop.ui.GoosePortraitSnapState
import com.noop.ui.GooseRoute
import com.noop.ui.GooseTab
import com.noop.ui.UnifiedDayProfileSessionHolder
import com.noop.ui.today.GooseUnifiedDayProfileMath
import com.noop.ui.today.UnifiedDayLens
import com.noop.ui.trends.GooseMetricKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import com.noop.ui.today.UNIFIED_LOWER_HEIGHT_DP
import com.noop.ui.today.UNIFIED_SEAM_HEIGHT_DP
import com.noop.ui.today.UNIFIED_UPPER_HEIGHT_DP

class GooseLandscapeFullscreenTest {

    private val dec2 = LocalDate.of(2026, 12, 2).toEpochDay()
    private val nov28 = LocalDate.of(2026, 11, 28).toEpochDay()

    private fun locateAppDir(): File {
        val candidates = listOf(
            File("."),
            File("app"),
            File("android/app"),
            File("noop-android/android/app"),
        )
        return requireNotNull(candidates.firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }) {
            "Unable to locate noop-android/android/app directory"
        }
    }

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
                activeRoute = GooseRoute.Drilldown(GooseDrilldownRoute.DayTimeline(nov28)),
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

        // Ineligible root tabs: Doses, Food, Trends and More must not be hijacked
        for (tab in listOf(GooseTab.Doses, GooseTab.Food, GooseTab.Trends, GooseTab.More)) {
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
                activeRoute = GooseRoute.Drilldown(GooseDrilldownRoute.DayTimeline(nov28, "heartRate")),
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
                activeRoute = GooseRoute.Drilldown(GooseDrilldownRoute.SleepNight(nov28)),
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
            GooseRoute.Coach,
            GooseRoute.CoachSettings,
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
            GooseRoute.Goals,
            GooseRoute.Healthspan,
            GooseRoute.WristAlerts,
            GooseRoute.Profile,
            GooseRoute.About,
            GooseRoute.Drilldown(GooseDrilldownRoute.RecoveryDetail()),
            GooseRoute.Drilldown(GooseDrilldownRoute.MetricHistory(GooseMetricKey.Hrv, GooseChartRange.D30, dec2)),
            GooseRoute.Drilldown(GooseDrilldownRoute.BloodworkVault()),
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
                    activeRoute = GooseRoute.Drilldown(GooseDrilldownRoute.DayTimeline(dec2)),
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
        var portraitSnap = GoosePortraitSnapState(
            selectedTab = GooseTab.Today,
            activeRoute = GooseRoute.Drilldown(GooseDrilldownRoute.SleepNight(nov28)),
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
        assertEquals(GooseRoute.Drilldown(GooseDrilldownRoute.SleepNight(nov28)), portraitSnap.activeRoute)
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
            landLogged.crownHeightPx + landLogged.pkStripHeightPx + landLogged.mealStripHeightPx + 2 * landLogged.rowGapPx,
            1e-2f,
        )
        assertTrue(
            landLogged.topPadPx + landLogged.upperHeightPx + landLogged.seamHeightPx + landLogged.lowerHeightPx <= 660.1f,
        )
    }

    @Test
    fun sourceGuardsVerifyImmersiveDisposableEffectZeroChromeAndCaptureBlockerWiring() {
        val appDir = locateAppDir()
        val gooseDir = File(appDir, "src/main/java/com/noop/ui/goose")
        val manifestSrc = File(appDir, "src/main/AndroidManifest.xml").readText(Charsets.UTF_8)
        assertTrue(
            "MainActivity must handle orientation|screenSize|screenLayout|smallestScreenSize without destroying state",
            manifestSrc.contains("orientation|screenSize|screenLayout|smallestScreenSize"),
        )

        val barsSrc = File(gooseDir.parentFile, "GooseLandscapeSystemBars.kt").readText(Charsets.UTF_8)
        assertTrue("Must use DisposableEffect for system bars", barsSrc.contains("DisposableEffect("))
        assertTrue(
            "Must configure BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE",
            barsSrc.contains("BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE"),
        )
        assertTrue("Must hide WindowInsetsCompat.Type.systemBars()", barsSrc.contains("hide(WindowInsetsCompat.Type.systemBars())"))
        assertTrue(
            "onDispose must unconditionally show(WindowInsetsCompat.Type.systemBars())",
            barsSrc.substringAfter("onDispose").contains("show(WindowInsetsCompat.Type.systemBars())"),
        )

        val rootSrc = File(gooseDir.parentFile, "GooseRoot.kt").readText(Charsets.UTF_8)
        assertTrue("GooseRoot must invoke GooseImmersiveSystemBarsEffect", rootSrc.contains("GooseImmersiveSystemBarsEffect("))
        assertTrue("GooseRoot must evaluate GooseLandscapeStateMachine", rootSrc.contains("GooseLandscapeStateMachine.evaluate("))
        assertTrue("GooseRoot must gate top bar on hideTopBarAndDateHeader", rootSrc.contains("hideTopBarAndDateHeader"))
        assertTrue("GooseRoot must gate bottom dock on hideBottomNavigationDock", rootSrc.contains("hideBottomNavigationDock"))

        val foodLoggerSrc = waveDSource(gooseDir, "GooseFoodLoggerScreen.kt")
        val doseLoggerSrc = waveDSource(gooseDir, "GooseDoseLoggerScreen.kt")
        val ecgSheetSrc = File(gooseDir.parentFile, "device/EcgCaptureSheet.kt").readText(Charsets.UTF_8)
        assertTrue("GooseFoodLoggerScreen must register FOOD_LOGGER blocker", foodLoggerSrc.contains("RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.FOOD_LOGGER)"))
        assertTrue("GooseDoseLoggerScreen must register DOSE_LOGGER blocker", doseLoggerSrc.contains("RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.DOSE_LOGGER)"))
        assertTrue("GooseEcgCaptureSheet must register ECG_CAPTURE blocker", ecgSheetSrc.contains("RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.ECG_CAPTURE)"))
    }

    @Test
    fun m1NestedWorkoutSheetsAndConciergeOverlaysRegisterBlockersAndPinLazyItems() {
        val registry = GooseOverlayBlockerRegistry()
        assertTrue(registry.activeBlockers.isEmpty())

        // Opening GooseManualWorkoutSheet (via GooseActivityConfirmation) acquires MODAL_OR_DIALOG
        registry.acquire(GooseLandscapeBlocker.MODAL_OR_DIALOG)
        for (route in listOf<GooseRoute?>(null, GooseRoute.StrainDetail())) {
            val d = GooseLandscapeStateMachine.evaluate(
                GooseLandscapeContext(
                    isLandscape = true,
                    selectedTab = GooseTab.Today,
                    activeRoute = route,
                    selectedEpochDay = dec2,
                    activeBlockers = registry.activeBlockers,
                ),
            )
            assertFalse("Active workout editor must suppress landscape takeover on route=$route", d.fullScreenDailyProfileActive)
            assertTrue(d.suppressedByBlockers)
        }

        // Overlapping Concierge overlay + sheet keeps MODAL_OR_DIALOG active until both release
        registry.acquire(GooseLandscapeBlocker.MODAL_OR_DIALOG)
        registry.release(GooseLandscapeBlocker.MODAL_OR_DIALOG)
        assertEquals(setOf(GooseLandscapeBlocker.MODAL_OR_DIALOG), registry.activeBlockers)
        registry.release(GooseLandscapeBlocker.MODAL_OR_DIALOG)
        assertTrue(registry.activeBlockers.isEmpty())

        val appDir = locateAppDir()
        val gooseDir = File(appDir, "src/main/java/com/noop/ui/goose")

        val barsSrc = File(gooseDir.parentFile, "GooseLandscapeSystemBars.kt").readText(Charsets.UTF_8)
        assertTrue(
            "RegisterGooseLandscapeBlocker must pin LocalPinnableContainer so LazyColumn items stay composed on rotation",
            barsSrc.contains("LocalPinnableContainer.current") && barsSrc.contains(".pin()"),
        )

        val strainDir = File(appDir, "src/main/java/com/noop/ui/strain")
        val manualSheetSrc = File(strainDir, "ManualWorkoutSheet.kt").readText(Charsets.UTF_8)
        val manualSheetBody = manualSheetSrc.substringAfter("fun ManualWorkoutSheet(").substringBefore("GooseModalSheet(")
        assertTrue(
            "ManualWorkoutSheet must register MODAL_OR_DIALOG blocker before GooseModalSheet",
            manualSheetBody.contains("RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)"),
        )
        val startSheetSrc = File(strainDir, "StartWorkoutSheet.kt").readText(Charsets.UTF_8)
        val startSheetBody = startSheetSrc.substringAfter("fun StartWorkoutSheet(").substringBefore("GooseModalSheet(")
        assertTrue(
            "StartWorkoutSheet must register MODAL_OR_DIALOG blocker before GooseModalSheet",
            startSheetBody.contains("RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)"),
        )

        val uiDir = requireNotNull(gooseDir.parentFile)
        val sleepSrc = File(uiDir, "sleep/SleepSheets.kt").readText(Charsets.UTF_8)
        val sleepEditBody = sleepSrc.substringAfter("fun SleepEditSheet(").substringBefore("GooseModalSheet(")
        assertTrue(
            "SleepEditSheet must register MODAL_OR_DIALOG blocker",
            sleepEditBody.contains("RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)"),
        )
        val addNapBody = sleepSrc.substringAfter("fun GooseAddNapSheet(").substringBefore("GooseModalSheet(")
        assertTrue(
            "GooseAddNapSheet must register MODAL_OR_DIALOG blocker",
            addNapBody.contains("RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)"),
        )

        val conciergeSrc = File(uiDir, "today/ConciergeComposerUi.kt").readText(Charsets.UTF_8)
        val overlaysBody = conciergeSrc.substringAfter("private fun ConciergeComposerOverlays(").substringBefore("// Camera / Capture Picker Overlay")
        assertTrue(
            "ConciergeComposerOverlays must register MODAL_OR_DIALOG blocker for camera, pendingBatch, recording, and staged drafts",
            overlaysBody.contains("RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)") &&
                overlaysBody.contains("state.cameraPickerOpen") &&
                overlaysBody.contains("state.pendingBatch != null") &&
                overlaysBody.contains("isRecordingAny") &&
                overlaysBody.contains("state.stagedPhoto != null"),
        )
    }

    @Test
    fun m2LandscapeOverlayConsumesPointersIsolatesBackgroundChromeAndPreservesStrengthProgression() {
        val registry = GooseOverlayBlockerRegistry()

        // Multi-week Strength Progression sub-view on StrainDetail suppresses 24h Daily Profile hijack
        registry.acquire(GooseLandscapeBlocker.MODAL_OR_DIALOG)
        val progressionDecision = GooseLandscapeStateMachine.evaluate(
            GooseLandscapeContext(
                isLandscape = true,
                selectedTab = GooseTab.Today,
                activeRoute = GooseRoute.StrainDetail(),
                selectedEpochDay = dec2,
                activeBlockers = registry.activeBlockers,
            ),
        )
        assertFalse(progressionDecision.fullScreenDailyProfileActive)
        assertFalse(progressionDecision.renderRootLandscapeOverlay)
        assertTrue(progressionDecision.suppressedByBlockers)

        registry.release(GooseLandscapeBlocker.MODAL_OR_DIALOG)
        val strainDailyDecision = GooseLandscapeStateMachine.evaluate(
            GooseLandscapeContext(
                isLandscape = true,
                selectedTab = GooseTab.Today,
                activeRoute = GooseRoute.StrainDetail(),
                selectedEpochDay = dec2,
                activeBlockers = registry.activeBlockers,
            ),
        )
        assertTrue(strainDailyDecision.fullScreenDailyProfileActive)
        assertTrue(strainDailyDecision.renderRootLandscapeOverlay)

        val appDir = locateAppDir()
        val gooseDir = File(appDir, "src/main/java/com/noop/ui/goose")

        val timelineSrc = File(appDir, "src/main/java/com/noop/ui/today/DayClockScreen.kt").readText(Charsets.UTF_8)
        val fullScreenBoxBlock = timelineSrc.substringAfter("if (fullScreenLandscape) {").substringBefore("val unified = preparedUnified")
        val pointerIdx = fullScreenBoxBlock.indexOf("consumeLandscapeBackdropPointers()")
        val cutoutIdx = fullScreenBoxBlock.indexOf("displayCutoutPadding()")
        assertTrue(
            "fullScreenLandscape Box must consume backdrop pointers BEFORE displayCutoutPadding()",
            pointerIdx >= 0 && cutoutIdx > pointerIdx,
        )
        assertTrue(
            "consumeLandscapeBackdropPointers must consume unconsumed events in PointerEventPass.Final",
            timelineSrc.contains("PointerEventPass.Final") && timelineSrc.contains("change.consume()"),
        )

        val rootSrc = File(gooseDir.parentFile, "GooseRoot.kt").readText(Charsets.UTF_8)
        val sleepNightBlock = rootSrc.substringAfter("is GooseDrilldownRoute.SleepNight ->").substringBefore("is GooseDrilldownRoute.Workout ->")
        assertTrue(
            "SleepNight route must hide GooseSubpageHeader when fullScreenDailyProfileActive is true",
            sleepNightBlock.contains("if (!landscapeDecision.fullScreenDailyProfileActive)") &&
                sleepNightBlock.contains("GooseSubpageHeader("),
        )

        val strainTop = File(appDir, "src/main/java/com/noop/ui/strain/StrainDayScreen.kt").readText(Charsets.UTF_8)
            .substringAfter("fun StrainDayScreen(")
        assertTrue(
            "StrainDayScreen must register MODAL_OR_DIALOG blocker while showProgressionView is open",
            strainTop.contains("showProgressionView") &&
                strainTop.contains("RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)"),
        )
        val strainScaffoldHead = File(appDir, "src/main/java/com/noop/ui/strain/StrainDayContent.kt").readText(Charsets.UTF_8)
            .substringAfter("fun StrainDayContent(").substringBefore("GoosePageShell(")
        val strainScrollIdx = strainScaffoldHead.indexOf("rememberLazyListState()")
        val strainReturnIdx = strainScaffoldHead.indexOf("LocalGooseLandscapeFullScreenActive.current")
        assertTrue(
            "StrainDayContent must hoist rememberLazyListState() above LocalGooseLandscapeFullScreenActive early return",
            strainScrollIdx >= 0 && strainReturnIdx > strainScrollIdx,
        )

        val stressSrc = File(appDir, "src/main/java/com/noop/ui/recovery/StressScreen.kt").readText(Charsets.UTF_8)
        val stressHead = stressSrc.substringAfter("fun StressScreen(").substringBefore("GoosePageShell(")
        val stressScrollIdx = stressHead.indexOf("rememberLazyListState()")
        val stressReturnIdx = stressHead.indexOf("LocalGooseLandscapeFullScreenActive.current")
        assertTrue(
            "StressScreen must hoist rememberLazyListState() above LocalGooseLandscapeFullScreenActive early return",
            stressScrollIdx >= 0 && stressReturnIdx > stressScrollIdx,
        )
    }

    @Test
    fun l1RootBackPopsPushedRouteInLandscapeAndIsPlatformAtRoot() {
        // Portrait Today at root: system Back is NOT intercepted by GooseRoot (normal Activity back)
        val portraitToday = GooseLandscapeStateMachine.evaluate(
            GooseLandscapeContext(false, GooseTab.Today, null, dec2),
        )
        assertFalse(portraitToday.shouldInterceptRootBack(hasBackStack = false, selectedTab = GooseTab.Today))
        assertFalse(portraitToday.shouldMutateNavOnRootBack(hasBackStack = false, selectedTab = GooseTab.Today))

        // Portrait non-Today root tab (the docked Doses and Food included) or pushed route: intercepted, back to Today
        for (tab in listOf(GooseTab.Doses, GooseTab.Food, GooseTab.Trends, GooseTab.More)) {
            val portrait = GooseLandscapeStateMachine.evaluate(GooseLandscapeContext(false, tab, null, dec2))
            assertTrue(portrait.shouldInterceptRootBack(hasBackStack = false, selectedTab = tab))
            assertTrue(portrait.shouldMutateNavOnRootBack(hasBackStack = false, selectedTab = tab))
        }

        // Full-screen landscape: with a route pushed Back pops it (never exits the app); at the root tab Back is the platform's.
        val landscapeSurfaces = listOf(
            GooseLandscapeContext(true, GooseTab.Today, null, dec2) to false,
            GooseLandscapeContext(true, GooseTab.Today, GooseRoute.Drilldown(GooseDrilldownRoute.DayTimeline(dec2)), dec2) to true,
            GooseLandscapeContext(true, GooseTab.Today, GooseRoute.Drilldown(GooseDrilldownRoute.SleepNight(dec2)), dec2) to true,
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
