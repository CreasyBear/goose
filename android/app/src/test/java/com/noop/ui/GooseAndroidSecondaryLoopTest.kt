package com.noop.ui

import android.annotation.SuppressLint
import com.noop.analytics.spacetime.MicroRrBeat
import com.noop.analytics.spacetime.GooseSpacetimeMicroEngine
import com.noop.analytics.spacetime.RrTraceSegment
import com.noop.analytics.spacetime.RrTrace
import com.noop.domain.GooseSleepSummary
import com.noop.domain.GooseSessionClocks

import android.app.Application
import android.app.Instrumentation
import android.media.AudioManager
import android.os.Looper
import android.os.Vibrator
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.noop.TestBleApplication
import com.noop.core.CoreRead
import com.noop.data.DailyMetric
import com.noop.data.RrTimedRow
import com.noop.data.TrendLane
import com.noop.prefs.NoopPrefs
import com.noop.prefs.TemperatureUnit
import com.noop.domain.GooseChartRange
import com.noop.ui.designsystem.GoosePlaybackOutputStore
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.PhaseAudioMode
import com.noop.ui.designsystem.PhaseLockNight
import com.noop.ui.designsystem.PhaseLockTrigger
import com.noop.ui.designsystem.RR_COMPARE_TAG
import com.noop.ui.designsystem.RR_OUTPUT_TAG
import com.noop.ui.designsystem.RR_PLAY_LABEL
import com.noop.ui.designsystem.RR_PLAY_TAG
import com.noop.ui.designsystem.RR_V2_PLOT_TAG
import com.noop.ui.designsystem.RR_PROVENANCE_TAG
import com.noop.ui.designsystem.RR_STOP_LABEL
import com.noop.ui.designsystem.RR_TRUNCATION_TAG
import com.noop.ui.designsystem.RrPaginatedRead
import com.noop.ui.designsystem.RrPlayback
import com.noop.ui.designsystem.RrPlaybackOutput
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.SpacetimeTrendWindow
import com.noop.ui.presenter.TrendsPresenter
import com.noop.ui.trends.alignedTriggerAvailability
import com.noop.ui.designsystem.buildRrIntervalsModel
import com.noop.ui.designsystem.rrTruncationNotice
import com.noop.readmodel.FoodDayState
import com.noop.readmodel.FoodMealSummary
import com.noop.ui.device.SPO2_CANDIDATE_SWITCH_TITLE
import com.noop.ui.device.healthspanDoorVisible
import com.noop.ui.device.latestSpo2Candidate
import com.noop.ui.device.spo2CandidateSwitchSubtitle
import com.noop.ui.sleep.HypnogramStage
import com.noop.ui.sleep.resolveHypnogramStage
import com.noop.ui.today.GooseMetricKind
import com.noop.ui.today.GooseMetricSourceKind
import com.noop.ui.today.MetricProvenance
import com.noop.ui.today.MetricSample
import com.noop.ui.today.PaginatedRrResult
import com.noop.ui.today.SourceMergePolicy
import com.noop.ui.today.readRrTimedPaginated
import com.noop.ui.trends.AlignedMeal
import com.noop.ui.trends.AlignedNightSpan
import com.noop.ui.trends.AlignedNightsRules
import com.noop.ui.trends.AlignedStageSpan
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.trends.TrendsDoor
import com.noop.ui.trends.TrendsTabContent
import com.noop.ui.trends.buildAlignedNightInputsFromCoreRead
import com.noop.ui.trends.chartRange
import com.noop.core.CoreHydratedStore
import com.noop.ProcessWriterAdmission
import com.noop.ui.today.GooseSampleSandbox
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.presenter.RrOscilloscopePreviewHost
import com.noop.ui.presenter.SandboxRrNights
import com.noop.ui.presenter.rememberRrOscilloscopePresenter
import com.noop.ui.presenter.rememberTimeline36hPresenter
import com.noop.ui.presenter.rememberTodayPresenter
import com.noop.ui.instruments.RrOscilloscopeScreen
import com.noop.ui.instruments.Timeline36hScreen
import com.noop.ui.today.GooseTodayScreen
import org.json.JSONObject
import com.noop.ui.trends.alignNights
import com.noop.ui.trends.alignedNightsReadout
import com.noop.ui.trends.buildAlignedNights
import com.noop.ui.trends.caffeineOverlayAmounts
import com.noop.ui.trends.ExposurePhysiologyModel
import com.noop.ui.trends.TrendsAnalysisKey
import com.noop.ui.trends.analyseTrends
import com.noop.ui.trends.healthspanDoor
import com.noop.ui.trends.openTrendsMetric
import com.noop.ui.trends.resolveHealthMonitorVitalDisplay
import com.noop.ui.recovery.sourceLabelledHealthModel
import com.noop.ui.recovery.spo2EstimateTagVisible
import com.noop.ui.trends.trendsDoors
import androidx.compose.foundation.layout.width
import com.noop.ui.device.DiagnosticReports
import com.noop.ui.device.DiagnosticsSession
import com.noop.ui.device.PacketLogs
import com.noop.ui.device.SensorTools
import com.noop.ui.glossary.GooseGlossaryBoundaryTest
import com.noop.ui.trends.ALIGNED_DETAIL_CLOSE_TAG
import com.noop.ui.trends.ALIGNED_DETAIL_FACTS_TAG
import com.noop.ui.trends.ALIGNED_DETAIL_READOUT_TAG
import com.noop.ui.trends.AlignedNightsDetail
import com.noop.ui.twin.GoosePiezoPatch
import com.noop.ui.twin.GoosePiezoSynth
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.cos
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowVibrator
import org.json.JSONArray

/**
 * R3-04 Android secondary loop (`KS-07`, `KS-08`, `KS-10`): the five-lane Trends instrument, R-R Intervals, the
 * night's Compare Prior Night gate, Aligned Nights on real events, and the honest SpO₂ switch and respiration
 * label. Every area carries a control that fails when the thing it guards is broken.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-xhdpi")
class GooseAndroidSecondaryLoopTest {
    init {
        // The Compose 1.6 test rule waits for pending global writes before installing its frame clock.
        Snapshot.sendApplyNotifications()
    }
    @org.junit.Before fun installFakeBiohackSeam() { com.noop.biohack.FakeCoreBiohackSeam.install() }
    @org.junit.After fun tearDownFakeBiohackSeam() { com.noop.biohack.FakeCoreBiohackSeam.uninstall() }

    @get:Rule val compose = createComposeRule()

    @org.junit.After
    fun drainMainLooper() {
        compose.mainClock.autoAdvance = true
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private val zone = ZoneOffset.UTC
    private val anchor = LocalDate.of(2026, 12, 14)

    private fun heightDp(tag: String): Float = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot().let { (it.bottom - it.top).value }
    private fun widthDp(tag: String): Float = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot().let { (it.right - it.left).value }

    // ---- 1. Trends: five lanes, 21d / 90d, Overlay, doors ----------------------------------------------------

    /** Ninety merged days: every metric scored except a few named holes, Recovery absent on the first four (calibration). */
    private fun dailyRows(): List<DailyMetric> = (0 until 90).map { back ->
        val day = anchor.minusDays(back.toLong())
        val i = 89 - back
        DailyMetric(
            deviceId = "my-whoop-noop",
            day = day.toString(),
            totalSleepMin = if (back == 3) null else 400.0 + (i % 5) * 12.0,
            restingHr = 52 + (i % 4),
            avgHrv = if (back == 1) null else 55.0 + (i % 7),
            recovery = if (i < 4) null else 60.0 + (i % 9),
            spo2Pct = if (back == 0 || back == 2) null else 96.0,
        )
    }

    /** The five lanes as the Trends screen analyses them: the live axis and lane series. */
    private fun lanes(rows: List<DailyMetric>, window: SpacetimeTrendWindow) =
        analyseTrends(TrendsAnalysisKey(rows, anchor, window, emptyList(), zone))

    @Test
    fun trendsLanesKeepHrvRhrAndSpo2InInkAndNeverInventARecoveryBeforeCalibration() {
        for (mono in listOf(TrendLane.HRV.name, TrendLane.RESTING_HR.name, TrendLane.SPO2.name)) {
            assertEquals("$mono draws in ink", Signal.Neutral, ExposurePhysiologyModel.physioSignal(mono))
        }
        assertNotEquals(Signal.Neutral, ExposurePhysiologyModel.physioSignal(TrendLane.RECOVERY.name))
        val model = lanes(dailyRows(), SpacetimeTrendWindow.D90)
        val byLabel = model.lanes.associateBy { it.label }
        // The first four days carry no Recovery in the rows (calibration): the lane leaves them empty.
        assertEquals(listOf<Double?>(null, null, null, null), byLabel.getValue("Recovery").values.take(4))
        assertTrue(byLabel.getValue("Recovery").values.drop(4).all { it != null })
        // A day that is not in the rows at all is a hole, not a zero and not a carried value.
        val sparse = lanes(dailyRows().filter { it.day != anchor.minusDays(5).toString() }, SpacetimeTrendWindow.D21)
        assertTrue(sparse.lanes.all { it.values[21 - 1 - 5] == null })
        // One shared axis: every lane has exactly one value slot per day, in the locked order.
        val d21 = lanes(dailyRows(), SpacetimeTrendWindow.D21)
        assertEquals(listOf("Recovery", "Sleep", "HRV", "RHR", "SpO₂"), d21.lanes.map { it.label })
        assertEquals(21, d21.axis.size)
        assertTrue(d21.lanes.all { it.values.size == d21.axis.size })
        assertEquals(anchor, d21.axis.last())
    }

    @Test
    fun trendsOffersOnlyTwentyOneAndNinetyDaysWithOverlayBesideThemEightDpUnderTheLanes() {
        assertEquals(listOf("21d", "90d"), SpacetimeTrendWindow.entries.map { it.label })
        assertEquals(listOf(21, 90), SpacetimeTrendWindow.entries.map { it.days })
        // A week is not a window: a request for seven days (or anything else) resolves to the 21-day one.
        assertEquals(SpacetimeTrendWindow.D21, SpacetimeTrendWindow.forDays(7))
        assertEquals(SpacetimeTrendWindow.D21, SpacetimeTrendWindow.forDays(14))
        assertEquals(SpacetimeTrendWindow.D90, SpacetimeTrendWindow.forDays(90))
    }

    private fun weekWindowNodes(): Int =
        listOf("7d", "7D", "7 d", "This week").sumOf { compose.onAllNodesWithText(it).fetchSemanticsNodes().size }

    @Test
    fun negativeControl_aWeekWindowOnTheControlsIsCaught() {
        compose.setContent { GooseTheme { Column { Text("7d"); Text("21d"); Text("90d") } } }
        assertEquals("the week check finds a 7d option when one is drawn", 1, weekWindowNodes())
    }

    @Test
    fun theOverlayIsLoggedCaffeinePerLogicalDayAndIsOffTheTableWhenNoneWasLogged() {
        val doses = listOf(
            anchor.atTime(9, 0).toEpochSecond(zone) to 180.0,
            anchor.atTime(13, 0).toEpochSecond(zone) to 95.0,
            // 02:30 is still the evening before on the 04:00 logical day.
            anchor.atTime(2, 30).toEpochSecond(zone) to 40.0,
            anchor.minusDays(40).atTime(9, 0).toEpochSecond(zone) to 200.0,
        )
        val amounts = requireNotNull(caffeineOverlayAmounts(doses, anchor, SpacetimeTrendWindow.D21, zone))
        assertEquals(21, amounts.size)
        assertEquals(275.0, amounts[20]!!, 1e-9)
        assertEquals(40.0, amounts[19]!!, 1e-9)
        assertEquals(19, amounts.count { it == null })
        assertNull("nothing logged in the window: no overlay to switch on", caffeineOverlayAmounts(doses.takeLast(1), anchor, SpacetimeTrendWindow.D21, zone))
    }

    private fun doors(healthspanVisible: Boolean) = trendsDoors(
        vitalsInRange = "4 of 5 in range", behaviourDays = 12, healthspanVisible = healthspanVisible,
        onOpenHealthMonitor = {}, onOpenBehaviours = {}, onOpenBloodworkVault = {}, onOpenHealthspan = {},
    )

    /** What the Trends doors may not carry: a dead Healthspan door, or a second thing called Journal. */
    private fun doorViolations(doors: List<TrendsDoor>, healthspanAllowed: Boolean): List<String> =
        doors.filter { it.title.contains("Journal", ignoreCase = true) }.map { "second Journal: ${it.title}" } +
            doors.filter { it.title == "Healthspan" && !healthspanAllowed }.map { "dead door: ${it.title}" }

    @Test
    fun trendsHidesHealthspanOnAFreshInstallAndCallsTheBehavioursRouteBehaviours() {
        // The same rule More uses: nothing switched on and no scored weeks means no door.
        val freshInstall = healthspanDoorVisible(featureEnabled = false, hasStoredWeeks = false)
        assertFalse(freshInstall)
        assertEquals(listOf("Health Monitor", "Behaviours", "Bloodwork Vault"), doors(freshInstall).map { it.title })
        assertEquals(emptyList<String>(), doorViolations(doors(freshInstall), healthspanAllowed = freshInstall))
        assertEquals("12 of 30 days", doors(freshInstall).first { it.title == "Behaviours" }.trailing)
        for (visible in listOf(healthspanDoorVisible(true, false), healthspanDoorVisible(false, true))) {
            assertTrue(visible)
            assertEquals(listOf("Health Monitor", "Behaviours", "Bloodwork Vault", "Healthspan"), doors(visible).map { it.title })
        }

        compose.setContent {
            GooseTheme {
                TrendsTabContent(
                    listState = rememberLazyListState(), metricKicker = "", headline = "", headlineUnit = null, windowCaption = "",
                    isZoomed = false, onReset = {}, onSelectMetric = {}, ranges = emptyList(), selectedRange = GooseChartRange.D30,
                    onSelectRange = {}, chart = {}, figures = emptyList(), rows = emptyList(), more = doors(freshInstall),
                    instrument = { Box(Modifier) },
                )
            }
        }
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Behaviours"))
        compose.onNodeWithText("Behaviours").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("Daily Journal").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("Healthspan").fetchSemanticsNodes().size)
    }

    @Test
    fun negativeControl_theOldUnconditionalDoorsAreCaught() {
        val before = listOf(
            TrendsDoor("Health Monitor", "—") {}, TrendsDoor("Daily Journal", "12 of 30 days") {},
            TrendsDoor("Bloodwork Vault", null) {}, healthspanDoor {},
        )
        assertEquals(listOf("second Journal: Daily Journal", "dead door: Healthspan"), doorViolations(before, healthspanAllowed = false))
    }

    // ---- 2. R-R Intervals: the whole hour, gaps, cadence, truncation, targets --------------------------------

    private val hourStart = 1_765_677_600L

    /** A store holding [rows], answering one page at a time the way `rrTimed` does: time order, at most `limit`. */
    private fun pagedRead(rows: List<RrTimedRow>, pageLimit: Int = 6_000, maxTotalRows: Int = 60_000): PaginatedRrResult = runBlocking {
        readRrTimedPaginated(hourStart, hourStart + 3_600L, pageLimit, maxTotalRows) { from, to, limit ->
            rows.filter { it.ts in from until to }.take(limit)
        }
    }

    /** Converts `PaginatedRrResult` across the design-system boundary without dropping any row or flag. */


    /** One hour at a steady [bpm]: whole-second timestamps, as the strap stores them. */
    private fun steadyHour(bpm: Int): List<RrTimedRow> {
        val rr = 60_000 / bpm
        return (0 until bpm * 60).map { i -> RrTimedRow(hourStart + (i.toLong() * rr) / 1_000L, rr, "strap-clock-raw", null) }
    }

    @Test
    fun aCompleteHourAtOneHundredTwentyBpmReachesThePlotWithItsTail() {
        val stored = steadyHour(120)
        assertEquals(7_200, stored.size)
        val result = pagedRead(stored)
        assertEquals(7_200, result.rows.size)
        assertFalse(result.truncated)
        assertTrue("more than one page was needed", result.pageCount >= 2)

        val model = buildRrIntervalsModel(result.toRrPaginatedRead(), title = "Tonight", sourceLabel = "Strap R-R", scoredDays = 12)
        assertEquals(7_200, model.trace.beats.size)
        assertEquals(3_599.0, model.trace.beats.last().offsetSec, 1e-9)
        assertEquals("the hour has no unmeasured stretch", emptyList<Any>(), RrTrace.unmeasuredRanges(model.trace))
        assertEquals(1, RrTrace.segments(model.trace.beats, 3_600.0).size)

        compose.setContent { GooseTheme { Column(Modifier.fillMaxSize()) { RrOscilloscopePreviewHost(result = result.toRrPaginatedRead(), sourceLabel = "Strap R-R", scoredDays = 12, zone = zone) } } }
        compose.waitForIdle()
        val provenance = compose.onNodeWithTag(RR_PROVENANCE_TAG).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }.orEmpty()
        assertEquals("Strap R-R · 7,200 beats · no gaps over 2.5 s · 12 scored days", provenance)
        compose.onNodeWithContentDescription("beats in 1 run", substring = true).assertIsDisplayed()
        assertEquals(0, compose.onAllNodes(hasTestTag(RR_TRUNCATION_TAG)).fetchSemanticsNodes().size)
    }

    @Test
    fun negativeControl_aSinglePageOfSixThousandRowsLosesTheLastTenMinutesAndIsSeen() {
        val clipped = PaginatedRrResult(steadyHour(120).take(6_000), truncated = false, pageCount = 1, fromEpochSec = hourStart, toEpochSec = hourStart + 3_600L)
        val model = buildRrIntervalsModel(clipped.toRrPaginatedRead(), title = "Tonight", sourceLabel = "Strap R-R")
        assertEquals(6_000, model.trace.beats.size)
        assertEquals(2_999.0, model.trace.beats.last().offsetSec, 1e-9)
        // The clipped tail is not silently blank: it is an unmeasured range the plot brackets.
        val tail = RrTrace.unmeasuredRanges(model.trace).single()
        assertEquals(2_999.0, tail.startOffsetSec, 1e-9)
        assertEquals(3_600.0, tail.endOffsetSec, 1e-9)
    }

    private fun beatsAt(vararg offsetsToRr: Pair<Double, Double>) = offsetsToRr.map { (off, rr) -> MicroRrBeat(off, rr, 0.0) }

    /** True when any drawn run joins two beats more than 2.5 s apart. */
    private fun bridgesAGap(beats: List<MicroRrBeat>, runs: List<RrTraceSegment>): Boolean = runs.any { run ->
        (run.firstBeatIndex until run.lastBeatIndex).any { beats[it + 1].offsetSec - beats[it].offsetSec > GooseSpacetimeMicroEngine.GAP_THRESHOLD_SEC }
    }

    @Test
    fun theMeasuredTraceBreaksAtEveryGapOverTwoPointFiveSeconds() {
        // Three runs: a 3 s gap (just over), a 20 s dropout; 2.5 s exactly is not a gap.
        val raw = ArrayList<Pair<Double, Double>>()
        var t = 0.0
        repeat(40) { raw += (hourStart + t) to 1_000.0; t += 1.0 }
        t += 2.0 // 3 s between neighbours
        repeat(40) { raw += (hourStart + t) to 1_000.0; t += 1.0 }
        t += 19.0 // 20 s dropout
        repeat(40) { raw += (hourStart + t) to 1_000.0; t += 2.5 } // spaced exactly 2.5 s: one run
        val trace = GooseSpacetimeMicroEngine.buildFromRaw("Tonight", "", hourStart, rawRr = raw)
        assertEquals(2, trace.gaps.size)
        val runs = RrTrace.segments(trace.beats, 3_600.0)
        assertEquals("one run per side of each gap", 3, runs.size)
        assertEquals(listOf(0 to 39, 40 to 79, 80 to 119), runs.map { it.firstBeatIndex to it.lastBeatIndex })
        assertFalse(bridgesAGap(trace.beats, runs))

        // Thinning to very few columns still never joins runs: a dense hour with one dropout stays two runs.
        val dense = steadyHour(120).filterNot { it.ts - hourStart in 1_800L until 1_830L }
        val denseTrace = GooseSpacetimeMicroEngine.buildFromRaw("Tonight", "", hourStart, rawRr = dense.map { it.ts.toDouble() to it.rrMs.toDouble() })
        for (columns in listOf(1, 8, 720)) {
            val thinned = RrTrace.segments(denseTrace.beats, 3_600.0, columns)
            assertEquals("columns=$columns", 2, thinned.size)
            assertFalse(bridgesAGap(denseTrace.beats, thinned))
            assertTrue("columns=$columns keeps one point a column", thinned.sumOf { it.pointCount } <= columns + thinned.size)
            assertTrue(thinned.all { run -> (0 until run.pointCount).all { k -> run.minMs[k] <= run.meanMs[k] && run.meanMs[k] <= run.maxMs[k] } })
        }
        // The dropout and nothing else is the unmeasured range.
        assertEquals(listOf(1_799.0 to 1_830.0), RrTrace.unmeasuredRanges(denseTrace).map { it.startOffsetSec to it.endOffsetSec })
    }

    @Test
    fun negativeControl_thinningBeforeSplittingBridgesADropoutAndIsCaught() {
        val dense = steadyHour(120).filterNot { it.ts - hourStart in 1_800L until 1_803L }
        val beats = GooseSpacetimeMicroEngine.buildFromRaw("Tonight", "", hourStart, rawRr = dense.map { it.ts.toDouble() to it.rrMs.toDouble() }).beats
        // The retired drawing rule: keep every 17th beat, and only break when the kept neighbours are far apart.
        val stride = beats.size / 420
        val kept = beats.indices.filter { it % stride == 0 }
        val bridged = ArrayList<RrTraceSegment>()
        var from = kept.first()
        for ((a, b) in kept.zipWithNext()) {
            if (beats[b].offsetSec - beats[a].offsetSec > GooseSpacetimeMicroEngine.GAP_THRESHOLD_SEC * stride * 1.4) {
                bridged += RrTraceSegment(from, a, FloatArray(0), FloatArray(0), FloatArray(0), FloatArray(0))
                from = b
            }
        }
        bridged += RrTraceSegment(from, kept.last(), FloatArray(0), FloatArray(0), FloatArray(0), FloatArray(0))
        assertEquals("the 3 s dropout went unnoticed", 1, bridged.size)
        assertTrue(bridgesAGap(beats, bridged))
        assertFalse(bridgesAGap(beats, RrTrace.segments(beats, 3_600.0)))
    }

    /** The cadence law: every beat after the first waits its own interval, bounded, and a dropout is a fixed pause. */
    private fun assertCadence(expectedWaits: List<Long>, actualWaits: List<Long>) = assertEquals(expectedWaits, actualWaits)

    @Test
    fun playbackWaitsEachBeatsOwnIntervalBoundedAndPausesAcrossADropout() {
        val beats = beatsAt(
            0.0 to 800.0, 1.0 to 500.0, 1.0 to 500.0, 2.0 to 1_000.0, 3.0 to 750.0,
            // A corrupt short and long interval are bounded; then a 10 s dropout.
            4.0 to 90.0, 6.0 to 9_000.0, 16.0 to 600.0, 17.0 to 610.0,
        )
        val schedule = RrPlayback.schedule(beats, startOffsetSec = 0.0)
        assertCadence(listOf(0L, 500L, 500L, 1_000L, 750L, 250L, 2_500L, RrPlayback.GAP_PAUSE_MS, 610L), schedule.map { it.waitMs })
        assertEquals(listOf(7), schedule.filter { it.afterGap }.map { it.beatIndex })
        // Starting mid-hour plays from the first beat at or after the cursor, with no lead-in wait.
        assertEquals(listOf(0L, 750L), RrPlayback.schedule(beats, startOffsetSec = 2.0, maxBeats = 2).map { it.waitMs })
        assertEquals(emptyList<Any>(), RrPlayback.schedule(beats, startOffsetSec = 100.0))
        // Whole-second timestamps are not the clock: two beats stamped in the same second still play 500 ms apart.
        assertEquals(500L, RrPlayback.waitBeforeMs(beats[1], beats[2]))
    }

    @Test
    fun negativeControl_aFixedCadenceFailsTheCadenceLaw() {
        val beats = beatsAt(0.0 to 800.0, 1.0 to 500.0, 2.0 to 1_000.0, 3.0 to 750.0)
        val real = RrPlayback.schedule(beats, 0.0).map { it.waitMs }
        // The retired scheduler: stamp-to-stamp seconds plus a fixed 45 ms per beat.
        val fixed = beats.indices.map { i -> if (i == 0) 0L else ((beats[i].offsetSec - beats[i - 1].offsetSec) * 1_000).toLong() + 45L }
        assertCadence(listOf(0L, 500L, 1_000L, 750L), real)
        assertThrows(AssertionError::class.java) { assertCadence(listOf(0L, 500L, 1_000L, 750L), fixed) }
    }

    private fun playedBeatsIn(bpm: Int, playMs: Long): Int {
        var played = 0
        val result = pagedRead(steadyHour(bpm))
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                GooseTheme {
                    Column(Modifier.fillMaxSize()) {
                        RrOscilloscopePreviewHost(
                            result = result.toRrPaginatedRead(),
                            sourceLabel = "Strap R-R",
                            zone = zone,
                            onPlayOutputBeat = { isPrimary, _, _ -> if (isPrimary) played++ },
                        )
                    }
                }
            }
            compose.mainClock.advanceTimeBy(64L)
            compose.onNodeWithTag(RR_PLAY_TAG).performClick()
            compose.mainClock.advanceTimeBy(playMs)
            compose.onNodeWithText(RR_STOP_LABEL).assertIsDisplayed()
            return played
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun thePinnedButtonPlaysTheHourAtItsOwnHeartRate_120bpm() {
        // Ten seconds of a 120 bpm hour is about twenty beats (the first plays at once).
        val played = playedBeatsIn(bpm = 120, playMs = 10_000L)
        assertTrue("120 bpm played $played beats in 10 s", played in 19..22)
    }

    @Test
    fun thePinnedButtonPlaysTheHourAtItsOwnHeartRate_60bpm() {
        // The same ten seconds at 60 bpm is about ten beats: a fixed cadence would play both hours alike.
        val played = playedBeatsIn(bpm = 60, playMs = 10_000L)
        assertTrue("60 bpm played $played beats in 10 s", played in 9..12)
    }

    @Test
    fun aTruncatedReadSaysSoWithWhereTheBeatsStopAndACompleteOneSaysNothing() {
        val capped = pagedRead(steadyHour(120), pageLimit = 1_000, maxTotalRows = 2_400)
        assertTrue(capped.truncated && capped.hitMaxRowsCap)
        compose.setContent { GooseTheme { Column(Modifier.fillMaxSize()) { RrOscilloscopePreviewHost(result = capped.toRrPaginatedRead(), sourceLabel = "Strap R-R", zone = zone) } } }
        compose.waitForIdle()
        // The notice sits in the facts, the screen's last lazy item, under the 248 dp plot and the transport: it is
        // brought into view first, as a wearer scrolls to it (gate 2: "not displayed" in the host's first screen).
        compose.onNode(androidx.compose.ui.test.hasScrollToKeyAction()).performScrollToKey("rr_facts")
        compose.waitForIdle()
        val notice = compose.onNodeWithTag(RR_TRUNCATION_TAG).assertIsDisplayed().fetchSemanticsNode()
        val text = compose.onAllNodes(hasText("Partial hour", substring = true)).fetchSemanticsNodes().single()
            .config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }.orEmpty()
        assertTrue(notice.boundsInRoot.height > 0f)
        assertTrue(text, text.contains("${capped.rows.size.let { String.format(java.util.Locale.US, "%,d", it) }} beats loaded") && text.contains("row limit") && text.contains("later beats are not shown"))

        val failedPage = PaginatedRrResult(steadyHour(120).take(1_200), truncated = true, pageCount = 1, fromEpochSec = hourStart, toEpochSec = hourStart + 3_600L)
        val model = buildRrIntervalsModel(failedPage.toRrPaginatedRead(), "Tonight", "Strap R-R")
        assertEquals(
            "Partial hour · 1,200 beats loaded to 10:09:59. The read stopped early; later beats are not shown.",
            rrTruncationNotice(model.provenance, model.trace.beats.size, "10:09:59"),
        )
        assertNull(rrTruncationNotice(buildRrIntervalsModel(pagedRead(steadyHour(60)).toRrPaginatedRead(), "Tonight", "Strap R-R").provenance, 3_600, "10:59:59"))
    }

    @Test
    fun theCloseTargetIsFortyEightDpAndThePlaybackButtonIsFiftyTwoDpPinnedUnderThePlot() {
        var closed = 0
        val (primary, compare) = GooseSpacetimeMicroEngine.buildDemoPair(hourStart)
        val read = RrPaginatedRead(
            rows = primary.beats.map { (hourStart + it.offsetSec.toLong()) to it.rrMs },
            fromEpochSec = hourStart,
            toEpochSec = hourStart + 3_600L,
            truncated = false,
        )
        compose.setContent {
            GooseTheme {
                Column(Modifier.fillMaxSize()) {
                    RrOscilloscopePreviewHost(result = read, sourceLabel = "Sample R-R", zone = zone, compare = compare, onClose = { closed++ }, onStepHour = {})
                }
            }
        }
        compose.waitForIdle()
        val backNode = compose.onNodeWithContentDescription("Back").getUnclippedBoundsInRoot()
        assertTrue("Back button >= 48dp touch target", (backNode.bottom - backNode.top) >= 48.dp)
        compose.onNodeWithContentDescription("Back").performClick()
        assertEquals(1, closed)
        val play = compose.onNodeWithTag(RR_PLAY_TAG).getUnclippedBoundsInRoot()
        val plot = compose.onNodeWithTag(RR_V2_PLOT_TAG).getUnclippedBoundsInRoot()
        assertTrue("the playback button is >= 48dp and under the plot", (play.bottom - play.top) >= 48.dp && play.top >= plot.bottom)
        compose.onNodeWithText(RR_PLAY_LABEL).assertIsDisplayed()
        assertEquals("Play R-R Rhythm", RR_PLAY_LABEL)
        for (step in listOf("Previous hour", "Next hour")) {
            val b = compose.onNode(androidx.compose.ui.test.hasContentDescription(step)).getUnclippedBoundsInRoot()
            assertTrue("$step is >= 48dp target", (b.right - b.left).value >= 48f && (b.bottom - b.top).value >= 48f)
        }
    }

    // ---- 3. The night: an unknown stage is no light sleep. The page itself is in `SleepNightPageTest` ----------

    @Test
    fun anUnknownStageIsNeverCountedOrPaintedAsLight() {
        for (raw in listOf("unknown", "", "unscored", "n1", "stage 00")) {
            assertEquals("\"$raw\"", HypnogramStage.UNKNOWN, resolveHypnogramStage(raw))
        }
        assertEquals(HypnogramStage.LIGHT, resolveHypnogramStage("Light"))
        assertNotEquals(HypnogramStage.LIGHT.lane, HypnogramStage.UNKNOWN.lane)
        // The night's own totals: 30 unknown minutes stay out of Light and out of time asleep.
        var t = anchor.atTime(23, 0).toEpochSecond(zone)
        val stages = listOf("deep" to 60, "unknown" to 30, "light" to 90, "rem" to 100, "wake" to 25).map { (name, minutes) ->
            CoreRead.Night.Stage(name, t, t + minutes * 60L).also { t = it.end }
        }
        val summary = GooseSleepSummary.of(CoreRead.Night(stages.first().start, t, null, null, null, false, stages))
        assertEquals(90.0, summary.minutesByStage.getValue("light"), 1e-9)
        assertEquals(30.0, summary.minutesByStage.getValue("unknown"), 1e-9)
        assertEquals(250.0, summary.asleepMin, 1e-9)
    }

    // ---- 4. Aligned Nights: five events, real Dinner -----------------------------------------------------------

    /** [count] nights from 23:00, 7.5 h long, heart rate every 15 minutes with its low about 3.5 h in. */
    private fun alignedFixture(count: Int = 10, dinnerAt: (Int) -> Pair<Int, Int>? = { 19 to 0 }): List<com.noop.ui.designsystem.PhaseLockNight> {
        val spans = ArrayList<AlignedNightSpan>()
        val hr = ArrayList<Pair<Long, Double>>()
        val meals = ArrayList<AlignedMeal>()
        val caffeine = ArrayList<Long>()
        for (i in 0 until count) {
            val day = anchor.minusDays((count - 1 - i).toLong())
            val onset = day.atTime(23, 0).toEpochSecond(zone)
            val wake = onset + 27_000L
            spans += AlignedNightSpan(
                onset, wake, stages = listOf(AlignedStageSpan("asleep", onset, wake)),
                lowest = com.noop.core.CoreRead.LowestHeartRate(50.0, onset + 12_600L),
            )
            var t = onset - 3 * 3_600L
            while (t <= wake + 3_600L) {
                val hoursIn = (t - onset) / 3_600.0
                // A dip two hours before bed that is lower than anything overnight: it must not become the nadir.
                val bpm = if (t == onset - 7_200L) 40.0 else 50.0 + 12.0 * (1.0 - cos((hoursIn - 3.5) / 5.0))
                hr += t to bpm
                t += 900L
            }
            dinnerAt(i)?.let { (h, m) -> meals += AlignedMeal("dinner", day.atTime(h, m).toEpochSecond(zone)) }
            meals += AlignedMeal("snack", day.atTime(22, 30).toEpochSecond(zone))
            meals += AlignedMeal("lunch", day.atTime(12, 30).toEpochSecond(zone))
            caffeine += day.atTime(14, 0).toEpochSecond(zone)
        }
        return buildAlignedNights(spans, hr, caffeine, meals, zone)
    }

    @Test
    fun alignedNightsOffersTheFiveLockedEventsOnFortyEightDpTargets() {
        assertEquals(listOf("Clock", "Sleep Onset", "Dinner", "Last Caffeine", "HR Nadir"), PhaseLockTrigger.entries.map { it.label })
        val nights = alignedFixture()
        assertEquals(PhaseLockTrigger.entries.associateWith { 10 }, alignedTriggerAvailability(nights))
        for (trigger in PhaseLockTrigger.entries) {
            val aligned = alignNights(nights, trigger)
            val plot = TrendsPresenter.buildAlignedNightsPlotSpec(trigger, aligned)
            assertEquals("10 nights aligned on ${trigger.label}, 3 hours before to 8 hours after", plot.spoken)
        }
    }

    @Test
    fun dinnerIsTheLoggedEveningMealAndMovingItMovesTheAlignment() {
        val onset = anchor.atTime(23, 0).toEpochSecond(zone)
        fun at(h: Int, m: Int, daysBack: Long = 0) = anchor.minusDays(daysBack).atTime(h, m).toEpochSecond(zone)
        val rules = AlignedNightsRules
        // The meal logged as dinner wins, even with a later snack; breakfast and a meal after bedtime never count.
        val logged = listOf(AlignedMeal("breakfast", at(8, 0)), AlignedMeal("dinner", at(19, 10)), AlignedMeal("snack", at(22, 0)), AlignedMeal("dinner", at(23, 30)))
        assertEquals(at(19, 10), rules.dinnerEpochSec(onset, logged, zone))
        // Nothing logged as dinner: the last main meal of the evening stands; a snack alone does not.
        assertEquals(at(18, 40), rules.dinnerEpochSec(onset, listOf(AlignedMeal("lunch", at(13, 0)), AlignedMeal("", at(18, 40)), AlignedMeal("snack", at(21, 0))), zone))
        assertNull(rules.dinnerEpochSec(onset, listOf(AlignedMeal("lunch", at(13, 30)), AlignedMeal("snack", at(21, 0))), zone))
        // Yesterday's dinner is not tonight's, and no meal at all is no Dinner: nothing is assumed.
        assertNull(rules.dinnerEpochSec(onset, listOf(AlignedMeal("dinner", at(19, 0, daysBack = 1))), zone))
        assertNull(rules.dinnerEpochSec(onset, emptyList(), zone))

        // The same nights with dinner at 19:00 and at 21:00: the lowest heart rate sits two hours closer to the later meal.
        val early = alignNights(alignedFixture(dinnerAt = { 19 to 0 }), PhaseLockTrigger.Dinner)
        val late = alignNights(alignedFixture(dinnerAt = { 21 to 0 }), PhaseLockTrigger.Dinner)
        assertEquals(10, early.validNightCount)
        assertEquals(120, early.latestNadirRelMin!! - late.latestNadirRelMin!!)
        // Dinner later on the latest night only: that night's low reads earlier against its dinner than usual.
        val shifted = alignNights(alignedFixture(dinnerAt = { i -> if (i == 9) 20 to 30 else 19 to 0 }), PhaseLockTrigger.Dinner)
        assertEquals(-90, shifted.nadirDeltaMin)
    }

    @Test
    fun aNightWithoutALoggedDinnerIsLeftOutAndNoDinnerIsEverMadeUp() {
        // Dinner logged on six of ten nights.
        val some = alignedFixture(dinnerAt = { i -> if (i % 5 < 3) 19 to 15 else null })
        assertEquals(6, alignedTriggerAvailability(some).getValue(PhaseLockTrigger.Dinner))
        val result = alignNights(some, PhaseLockTrigger.Dinner)
        assertEquals(6, result.validNightCount)
        assertEquals(10, result.totalNightCount)
        val readout = alignedNightsReadout(some, PhaseLockTrigger.Dinner, result)
        assertTrue(readout.facts.toString(), ("Nights aligned" to "6 of 10") in readout.facts && ("Without Dinner" to "4 left out") in readout.facts)

        // No dinner logged at all: zero nights, an empty picture and a plain reason. Sleep Onset still has all ten.
        val none = alignedFixture(dinnerAt = { null })
        assertTrue(none.none { PhaseLockTrigger.Dinner in it.triggerEpochs })
        val empty = alignNights(none, PhaseLockTrigger.Dinner)
        assertEquals(0, empty.validNightCount)
        assertTrue(empty.latestCurve.all { it.isNaN() } && empty.historicalCurves.isEmpty())
        assertNull(empty.latestNadirRelMin)
        assertEquals("No Dinner logged in these 10 nights", alignedNightsReadout(none, PhaseLockTrigger.Dinner, empty).focalCaption)
        assertNull(alignedNightsReadout(none, PhaseLockTrigger.Dinner, empty).focal)
        assertEquals(10, alignNights(none, PhaseLockTrigger.SleepOnset).validNightCount)
        val emptyPlot = TrendsPresenter.buildAlignedNightsPlotSpec(PhaseLockTrigger.Dinner, empty)
        assertEquals("No Dinner logged in these nights", emptyPlot.spoken)
    }

    @Test
    fun negativeControl_anAssumedDinnerTimeWouldAlignNightsThatLoggedNone() {
        val none = alignedFixture(dinnerAt = { null })
        // The fabrication this lane forbids: every night given a 19:00 dinner it never logged.
        val assumed = none.map { n ->
            val onset = n.triggerEpochs.getValue(PhaseLockTrigger.SleepOnset)
            n.copy(triggerEpochs = n.triggerEpochs + (PhaseLockTrigger.Dinner to onset - 4 * 3_600L))
        }
        assertEquals(10, alignNights(assumed, PhaseLockTrigger.Dinner).validNightCount)
        assertNotEquals(alignNights(assumed, PhaseLockTrigger.Dinner).validNightCount, alignNights(none, PhaseLockTrigger.Dinner).validNightCount)
    }

    // ---- 5. Honest SpO₂ switch and qualified respiration -------------------------------------------------------

    /** A switch may not say it shows, displays or reveals a reading on a screen that keeps it as a dash. */
    private fun promisesAReadoutElsewhere(copy: String): Boolean =
        Regex("""\b(shows?|displays?|reveals?|unlocks?) the\b""", RegexOption.IGNORE_CASE).containsMatchIn(copy)

    @Test
    fun theSpo2SwitchSaysWhatItDoesAndPrintsTheStoredCandidateWhereItIs() {
        assertEquals("Unverified SpO₂ candidate", SPO2_CANDIDATE_SWITCH_TITLE)
        val off = spo2CandidateSwitchSubtitle(enabled = false, latest = null)
        val onEmpty = spo2CandidateSwitchSubtitle(enabled = true, latest = null)
        val onWithValue = spo2CandidateSwitchSubtitle(enabled = true, latest = latestSpo2Candidate(mapOf("2026-12-12" to 95.0, "2026-12-13" to 97.4, "2026-12-11" to Double.NaN)))
        assertTrue(off, off.startsWith("Off.") && off.contains("is not kept"))
        assertTrue(onEmpty, onEmpty.startsWith("On. No candidate is stored yet."))
        assertTrue(onWithValue, onWithValue.contains("Latest candidate 97% on") && onWithValue.contains("uncalibrated and not displayed elsewhere"))
        for (copy in listOf(off, onEmpty, onWithValue)) {
            assertFalse(copy, promisesAReadoutElsewhere(copy))
            assertTrue(copy, copy.endsWith("Health Monitor shows Blood O₂ only from a calibrated or imported reading."))
            assertEquals(copy, emptyList<String>(), bannedGlossaryTokensIn(copy))
            assertFalse("no strap model jargon: $copy", Regex("""\bMG\b""").containsMatchIn(copy))
        }
        assertNull(latestSpo2Candidate(emptyMap()))
        assertEquals("2026-12-13" to 97.4, latestSpo2Candidate(mapOf("2026-12-12" to 95.0, "2026-12-13" to 97.4)))
    }

    @Test
    fun negativeControl_theOldSwitchCopyPromisedAReadoutTheScreenNeverGave() {
        assertTrue(promisesAReadoutElsewhere("Shows the uncalibrated WHOOP 5/MG estimate."))
    }

    private fun strapDays(respSource: String = "my-whoop-noop", resp: Double? = 14.2, spo2: Double? = null): List<DailyMetric> = (0 until 20).map { back ->
        DailyMetric(
            deviceId = respSource, day = anchor.minusDays(back.toLong()).toString(),
            restingHr = 52, avgHrv = 60.0, respRateBpm = resp?.plus(back % 2 * 0.2), spo2Pct = spo2, totalSleepMin = 420.0,
        )
    }

    private fun monitorModel(days: List<DailyMetric>, candidates: Map<String, Double> = emptyMap()): HealthMonitorUiModel {
        val vitals = latestVitals(days, TemperatureUnit.CELSIUS, spo2CandidateByDay = candidates, spo2ToggleOn = candidates.isNotEmpty(), asOfDay = anchor.toString())
            .filter { it.key != "spo2raw" }
        return HealthMonitorReducer.evaluate(
            anchor, days, vitals, spo2ToggleEnabled = true, hasRawSpo2Records = candidates[anchor.toString()] != null, temp = TemperatureUnit.CELSIUS,
        )
    }

    @Test
    @Config(sdk = [34], application = com.noop.TestBleApplication::class, qualifiers = "w360dp-h800dp-xhdpi")
    fun aCandidateOnlyNinetySevenStaysADashWithNoEstimatedTagOnHealthMonitor() {
        val model = monitorModel(strapDays(), candidates = mapOf(anchor.toString() to 97.0))
        val vital = model.vitals.first { it.key == "spo2" }
        assertEquals("the model does hold the candidate", 97.0, vital.value!!, 1e-9)
        val shown = resolveHealthMonitorVitalDisplay(vital, model.spo2Caption, model.spo2HonestyState.state)
        assertEquals("—", shown.valueText)
        assertFalse(shown.accessibilityDescription, shown.accessibilityDescription.contains("97"))
        // A dash carries no source tag, so the row is not headed "Estimated" over nothing.
        assertFalse(spo2EstimateTagVisible(model, hasRawSpo2 = true))
        assertFalse(spo2EstimateTagVisible(model, hasRawSpo2 = false))
    }

    @Test
    @Config(sdk = [34], application = com.noop.TestBleApplication::class, qualifiers = "w360dp-h800dp-xhdpi")
    fun aRespiratoryRateIsAlwaysTitledWithHowItWasObtained() {
        // The strap's figure is worked out from R-R, and its title says so on screen and to TalkBack.
        val strap = monitorModel(strapDays()).vitals.first { it.key == "resp" }
        assertTrue(strap.label, strap.label.endsWith(" · Est. from R-R"))
        val shown = resolveHealthMonitorVitalDisplay(strap, null, monitorModel(strapDays()).spo2HonestyState.state)
        assertTrue(shown.title, shown.title.endsWith(" · Est. from R-R"))
        assertTrue(shown.accessibilityDescription, shown.accessibilityDescription.contains("Est. from R-R") && shown.accessibilityDescription.contains("rpm"))
        assertEquals(GooseMetricKey.RespRate, GooseMetricKey.fromVitalKey(strap.key))

        // A value from elsewhere names where; no reading keeps the bare name.
        assertTrue(monitorModel(strapDays(respSource = "health-connect")).vitals.first { it.key == "resp" }.label.endsWith(" · Health Connect"))
        assertTrue(monitorModel(strapDays(respSource = "apple-health")).vitals.first { it.key == "resp" }.label.endsWith(" · Apple Health"))
        assertTrue(monitorModel(strapDays(respSource = "my-whoop")).vitals.first { it.key == "resp" }.label.endsWith(" · Imported"))
        val none = monitorModel(strapDays(resp = null)).vitals.first { it.key == "resp" }
        assertNull(none.value)
        assertFalse(none.label, none.label.contains("·"))

        // The per-metric merge overrides the row's source: a strap day whose respiration came from Health Connect.
        val merged = SourceMergePolicy.merge(
            listOf(
                MetricSample(
                    anchor.toString(), GooseMetricKind.RESP_RATE, 15.1,
                    MetricProvenance(GooseMetricSourceKind.HEALTH_CONNECT, "health-connect", GooseMetricKind.RESP_RATE.unit, null, 0L),
                ),
            ),
        )
        val relabelled = sourceLabelledHealthModel(monitorModel(strapDays()), merged).vitals.first { it.key == "resp" }
        assertTrue(relabelled.label, relabelled.label.endsWith(" · Health Connect") && !relabelled.label.contains("R-R"))

        // Every qualifier, as shown, clears the glossary; the banned shouted form is not what is printed.
        for (source in RespRateSource.entries) {
            val title = qualifiedRespLabel("Resp Rate", source)
            assertEquals(title, emptyList<String>(), bannedGlossaryTokensIn(title))
            assertEquals("Resp Rate · ${source.qualifier}", title)
            assertEquals("a second pass does not stack qualifiers", title, qualifiedRespLabel(title, source))
        }
        assertEquals(listOf("RESP ESTIMATED"), bannedGlossaryTokensIn("RESP ESTIMATED"))
    }

    @Test
    @Config(sdk = [34], application = com.noop.TestBleApplication::class, qualifiers = "w360dp-h800dp-xhdpi")
    fun negativeControl_anUnqualifiedStrapRespirationIsCaught() {
        val strap = monitorModel(strapDays()).vitals.first { it.key == "resp" }
        // The label as it was before: the bare name over a derived number.
        val bare = strap.copy(label = strap.label.substringBefore(" · "))
        fun unlabelledReadings(vitals: List<Vital>) = vitals.filter { it.key == "resp" && it.value != null && RespRateSource.entries.none { s -> it.label.endsWith(s.qualifier) } }
        assertEquals(1, unlabelledReadings(listOf(bare)).size)
        assertEquals(0, unlabelledReadings(listOf(strap)).size)
        // Qualifying touches only respiration with a reading.
        assertEquals(bare.copy(value = null), qualifyRespiratoryVital(bare.copy(value = null), RespRateSource.RR_ESTIMATE))
        val hrv = monitorModel(strapDays()).vitals.first { it.key == "hrv" }
        assertEquals(hrv.label, qualifyRespiratoryVital(hrv, RespRateSource.RR_ESTIMATE).label)
    }

    /** `GooseGlossaryBoundaryTest`'s own in-memory predicate, invoked directly without reading test source files. */
    private val bannedGlossaryPredicate: (String) -> List<String> = run {
        val companion = GooseGlossaryBoundaryTest::class.java.getDeclaredField("Companion").apply { isAccessible = true }.get(null)
        val method = companion.javaClass.getDeclaredMethod("bannedTokensIn", String::class.java).apply { isAccessible = true }
        return@run { text: String ->
            @Suppress("UNCHECKED_CAST")
            method.invoke(companion, text) as List<String>
        }
    }

    private fun bannedGlossaryTokensIn(text: String): List<String> = bannedGlossaryPredicate(text)

    // ---- 6. Journal polish and scaling ---------------------------------------------------------------------------

    private fun sampleFoodDayState(goalKcal: Double? = 2_300.0): FoodDayState = FoodDayState(
        generation = 1L,
        sourceRevision = 1L,
        dayISO = anchor.toString(),
        zoneID = "UTC",
        source = "core",
        missingReasons = emptyList(),
        mealIds = listOf("m1"),
        energyKcal = 1_840.4,
        proteinG = 112.4,
        goalKcal = goalKcal,
        mealTimesSec = listOf(anchor.atTime(12, 30).toEpochSecond(zone)),
        fedState = listOf(0.0, 0.5, 0.2),
        traceEpochSec = listOf(
            anchor.atTime(4, 0).toEpochSecond(zone),
            anchor.atTime(12, 30).toEpochSecond(zone),
            anchor.atTime(20, 0).toEpochSecond(zone),
        ),
        eatenKcal = listOf(0.0, 1_840.4, 1_840.4),
        burnedKcal = listOf(0.0, 1_200.0, 2_300.0),
        complete = false,
        undoTokens = emptyList(),
        meals = listOf(
            FoodMealSummary(
                id = "m1",
                title = "Lunch",
                epochSec = anchor.atTime(12, 30).toEpochSecond(zone),
                kcal = 1_840.4,
                proteinG = 112.4,
                carbsG = 201.6,
                fatG = 61.0,
                slot = "lunch",
            ),
        ),
    )

    private fun mountFoodDay(state: FoodDayState, fontScale: Float = 1f) {
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale)) {
                GooseTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        FoodDayPage(state = state, send = {})
                    }
                }
            }
        }
        compose.onNodeWithContentDescription("1,840 kcal").assertIsDisplayed()
    }

    private fun assertNutrientRows(fontScale: Float) {
        // The figure and unit have different type roles. Match each repeated g to its own figure by row.
        compose.onNodeWithText("61", useUnmergedTree = true).performScrollTo()
        val units = compose.onAllNodesWithText("g", useUnmergedTree = true).fetchSemanticsNodes()
        assertEquals(3, units.size)
        var previousBottom = 0f
        for ((name, grams) in listOf("Protein" to "112", "Carbs" to "202", "Fat" to "61")) {
            val label = compose.onNodeWithText(name, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val figure = compose.onNodeWithText(grams, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode()
            val bounds = figure.boundsInRoot
            val unit = units.single { it.boundsInRoot.center.y in bounds.top..bounds.bottom }.boundsInRoot
            assertTrue("$name must sit beside $grams g in its own row",
                label.top >= previousBottom && label.bottom > bounds.top && label.top < bounds.bottom &&
                    label.right <= bounds.left && bounds.right <= unit.left && unit.width > 0f && unit.height > 0f)
            previousBottom = bounds.bottom
            val layouts = mutableListOf<TextLayoutResult>()
            figure.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
            val layout = layouts.single()
            // GetTextLayoutResult may use the remaining row width for the paragraph even for three digits.
            val details = "$name $grams at $fontScale in ${layout.size}, visible=$bounds, constraints=${layout.layoutInput.constraints}, " +
                "paragraph=${layout.multiParagraph.width}, line=${layout.getLineLeft(0)}..${layout.getLineRight(0)}"
            assertEquals(details, fontScale, layout.layoutInput.density.fontScale, 0.01f)
            assertEquals(details, 1, layout.lineCount)
            assertEquals(details, grams.length, layout.getLineEnd(0, visibleEnd = true))
            assertFalse(details, layout.cutsText())
            assertTrue(details, bounds.width + 0.5f >= layout.size.width && bounds.height + 0.5f >= layout.size.height)
            assertEquals("$name must use tabular numerals", "tnum", layout.layoutInput.style.fontFeatureSettings)
        }
    }

    @Test
    fun foodDayShowsTheTargetAndTabularNutrientRows() {
        mountFoodDay(sampleFoodDayState())
        compose.onNodeWithText("Target 2,300 kcal", useUnmergedTree = true).assertIsDisplayed()
        assertNutrientRows(1f)
        compose.onNodeWithContentDescription("Protein 24 percent of energy").assertIsDisplayed()
    }

    @Test
    fun foodDayKeepsNutrientAmountsAndUnitsTogetherAtLargeFont() {
        mountFoodDay(sampleFoodDayState(), fontScale = 1.3f)
        val pageHeight = heightDp("food_day_page")
        assertNutrientRows(1.3f)
        assertTrue("FoodDayPage renders full body at 1.3x font scale, was $pageHeight dp", pageHeight >= 120f)
    }

    @Test
    fun foodDayKeepsTabularNutrientRowsWithoutATarget() {
        mountFoodDay(sampleFoodDayState(goalKcal = null))
        compose.onNodeWithText("No target set", useUnmergedTree = true).assertIsDisplayed()
        assertNutrientRows(1f)
    }

    /**
     * Gate-0 scaling: 8x the data may cost at most 9x the time. Both builders sort once and then walk, so they sit
     * near 8x; a per-night rescan of every meal or a per-beat rescan of every gap would be far over.
     */
    @Test
    fun traceAndAlignedNightBuildersScaleUnderNineTimesForEightTimesTheData() {
        fun makeBeats(beatCount: Int) = (0 until beatCount).map { MicroRrBeat(it * 0.5 + (it / 500) * 3.0, 500.0 + it % 7, 0.0) }
        fun runTrace(beats: List<MicroRrBeat>) {
            RrTrace.segments(beats, beats.size * 0.5 + beats.size / 500 * 3.0)
            RrPlayback.schedule(beats, 0.0)
        }
        data class AlignedFixture(
            val spans: List<AlignedNightSpan>,
            val hr: List<Pair<Long, Double>>,
            val doses: List<Long>,
            val meals: List<AlignedMeal>,
        )
        fun makeAligned(nightCount: Int): AlignedFixture {
            val spans = (0 until nightCount).map { i ->
                val onset = i * 86_400L + 82_800L
                val wake = onset + 27_000L
                AlignedNightSpan(onset, wake, stages = listOf(AlignedStageSpan("asleep", onset, wake)))
            }
            val hr = (0 until nightCount * 96).map { it * 900L to 55.0 + it % 9 }
            val meals = (0 until nightCount).flatMap { listOf(AlignedMeal("dinner", it * 86_400L + 68_400L), AlignedMeal("lunch", it * 86_400L + 45_000L)) }
            val doses = spans.map { it.startSec - 30_000L }
            return AlignedFixture(spans, hr, doses, meals)
        }
        val beats1x = makeBeats(14_400)
        val beats8x = makeBeats(115_200)
        val aligned1x = makeAligned(168)
        val aligned8x = makeAligned(1_344)

        val trace = scalingRatio({ runTrace(beats1x) }, { runTrace(beats8x) })
        val aligned = scalingRatio(
            { buildAlignedNights(aligned1x.spans, aligned1x.hr, aligned1x.doses, aligned1x.meals, zone) },
            { buildAlignedNights(aligned8x.spans, aligned8x.hr, aligned8x.doses, aligned8x.meals, zone) },
        )
        println("R3-04 scaling 1x -> 8x: R-R trace+schedule ${"%.2f".format(trace)}x (14,400 -> 115,200 beats), Aligned Nights ${"%.2f".format(aligned)}x (168 -> 1,344 nights)")
        assertTrue("R-R trace building grew ${trace}x for 8x the beats", trace <= 9.0)
        assertTrue("Aligned Nights grew ${aligned}x for 8x the nights", aligned <= 9.0)
    }

    /** Warms up both 1x and 8x before interleaving measurements, avoiding cold-JIT bias against the larger input. */
    private fun scalingRatio(small: () -> Unit, large: () -> Unit): Double {
        repeat(6) { small(); large() }
        var bestSmall = Long.MAX_VALUE
        var bestLarge = Long.MAX_VALUE
        repeat(15) {
            val s0 = System.nanoTime(); small(); val ds = System.nanoTime() - s0
            val l0 = System.nanoTime(); large(); val dl = System.nanoTime() - l0
            if (ds < bestSmall) bestSmall = ds
            if (dl < bestLarge) bestLarge = dl
        }
        return bestLarge.toDouble() / bestSmall.coerceAtLeast(1L).toDouble()
    }

    // ---- 7. Repair Round 1 regressions (Findings #6, #9-Trends, #10, #11) ------------------------------------

    private fun night(start: Long, vararg stages: Pair<String, Int>): CoreRead.Night {
        var t = start
        val timed = stages.map { (name, minutes) -> CoreRead.Night.Stage(name, t, t + minutes * 60L).also { t = it.end } }
        return CoreRead.Night(startTs = start, endTs = t, efficiency = null, restingHr = null, hrv = null, edited = false, stages = timed)
    }

    @Test
    fun coreReadEpochBucketsKeepMeasuredNightAndAllFiveTriggers() {
        val onset = 1797213600L
        val dinner = onset - 5_400L
        val caffeine = onset - 21_600L
        val night = night(onset, "light" to 120, "deep" to 300)
        val rows = (0..43).joinToString(",") { index ->
            val timestamp = onset - 2_700L + index * 900L
            val bpm = if (timestamp == onset + 3_600L) 48 else 58
            "[$timestamp,$bpm,$bpm,$bpm]"
        }
        val buckets = checkNotNull(CoreHydratedStore.parseHrBuckets(JSONObject("""{"rows":[$rows]}""")))
        assertEquals(onset, buckets[3].bucket)
        val measured = buildAlignedNightInputsFromCoreRead(
            listOf(night), buckets, listOf(caffeine), listOf(AlignedMeal("dinner", dinner)), zone,
            mapOf(onset to com.noop.core.CoreRead.LowestHeartRate(48.0, onset + 3_600L)),
        )
        assertEquals(1, measured.size)
        assertEquals(
            mapOf(
                PhaseLockTrigger.Chrono to (onset - 7_200L),
                PhaseLockTrigger.SleepOnset to onset,
                PhaseLockTrigger.HrNadir to (onset + 3_600L),
                PhaseLockTrigger.LastCaffeine to caffeine,
                PhaseLockTrigger.Dinner to dinner,
            ),
            measured.single().triggerEpochs,
        )
        val aligned = alignNights(measured, PhaseLockTrigger.SleepOnset)
        assertEquals(60, aligned.latestNadirRelMin)
        assertEquals(48.0, aligned.latestNadirBpm!!, 1e-6)
    }

    @Test
    fun alignedDetailsAddNoFeatureOwnedHeightLiterals() {
        val nights = alignedFixture()
        var scale by mutableStateOf(1f)
        var boxWidth by mutableStateOf(360.dp)
        var selectedTrigger by mutableStateOf(PhaseLockTrigger.SleepOnset)
        var closedCount = 0

        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, scale)) {
                GooseTheme {
                    Box(Modifier.width(boxWidth)) {
                        AlignedNightsDetail(
                            nights = nights,
                            trigger = selectedTrigger,
                            onSelectTrigger = { selectedTrigger = it },
                            onClose = { closedCount += 1 },
                            windowLabel = "Last 21 nights — extended sleep alignment comparison",
                        )
                    }
                }
            }
        }
        compose.waitForIdle()

        val readoutHeight1x = heightDp(ALIGNED_DETAIL_READOUT_TAG)
        val factsHeight1x = heightDp(ALIGNED_DETAIL_FACTS_TAG)
        val closeBounds1x = compose.onNodeWithTag(ALIGNED_DETAIL_CLOSE_TAG).getUnclippedBoundsInRoot()
        assertTrue("Close orb must preserve >= 44dp accessible target", (closeBounds1x.bottom - closeBounds1x.top).value >= 44f)

        // Positive: at 2.0x font scale in normal width, content expands vertically without clipping and controls stay reachable.
        scale = 2f
        compose.waitForIdle()
        val readoutHeight2x = heightDp(ALIGNED_DETAIL_READOUT_TAG)
        val factsHeight2x = heightDp(ALIGNED_DETAIL_FACTS_TAG)
        assertTrue("Readout must expand at 2.0x fontScale ($readoutHeight1x -> $readoutHeight2x)", readoutHeight2x > readoutHeight1x)
        assertTrue("Summary facts must expand at 2.0x fontScale ($factsHeight1x -> $factsHeight2x)", factsHeight2x > factsHeight1x)
        // The trigger strip scrolls horizontally inside the vertically scrolling detail.
        // Reveal the strip below the plot before moving Dinner into view within it.
        val dinner = hasText("Dinner") and hasClickAction()
        val strip = SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange) and hasAnyDescendant(dinner)
        compose.onNode(strip).performScrollTo().assertIsDisplayed()
        compose.onNode(dinner).performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        compose.waitForIdle()
        assertEquals(PhaseLockTrigger.Dinner, selectedTrigger)
        compose.onNodeWithTag(ALIGNED_DETAIL_CLOSE_TAG).assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(1, closedCount)

        // Negative control: reduce available width while keeping 2.0x text scale; fallback wraps and keeps complete accessible label.
        boxWidth = 260.dp
        compose.waitForIdle()
        compose.onNodeWithText("Aligned Nights").assertIsDisplayed()
        // Both the plot and the readout speak the interval from dinner at 19:00 to the low at 02:30.
        compose.onNode(
            hasAnyAncestor(hasTestTag(ALIGNED_DETAIL_READOUT_TAG)) and
                hasContentDescription("HR Nadir vs Dinner · latest night: 7h 30m after"),
            useUnmergedTree = true,
        ).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun alignedNightsWithholdsHrNadirOnAwakeOnlyNight() {
        val onset = anchor.atTime(23, 0).toEpochSecond(zone)
        val wake = onset + 6L * 3_600L
        val hr = (0..32).map { i -> (onset - 3_600L + i * 900L) to (if (i == 8) 44.0 else 58.0) }
        val awakeOnly = buildAlignedNights(
            nights = listOf(AlignedNightSpan(onset, wake, stages = listOf(AlignedStageSpan("wake", onset, wake)))),
            hrSamples = hr,
            caffeineDoseSecs = emptyList(),
            meals = emptyList(),
            zone = zone,
        )
        assertEquals(1, awakeOnly.size)
        assertNull("awake-only night has no asleep nadir", awakeOnly.single().nadirEpochSec)
        assertFalse(PhaseLockTrigger.HrNadir in awakeOnly.single().triggerEpochs)

        val aligned = alignNights(awakeOnly, PhaseLockTrigger.SleepOnset)
        assertNull("no asleep nadir BPM may be fabricated", aligned.latestNadirBpm)
        assertNull("no asleep nadir timing may be fabricated", aligned.latestNadirRelMin)
        assertNull(aligned.nadirDeltaMin)
        val readout = alignedNightsReadout(awakeOnly, PhaseLockTrigger.SleepOnset, aligned)
        assertNull(readout.focal)
        assertFalse("HR Nadir fact must be omitted on awake-only night", readout.facts.any { it.first == "HR Nadir" })
    }

    @Test
    fun midnightLunchIsNeverClassifiedAsDinnerWhileEveningOrLateDinnerIsAccepted() {
        val onset02 = anchor.atTime(2, 0).toEpochSecond(zone)
        val prevDay = anchor.minusDays(1L)
        val rules = AlignedNightsRules
        val midnightLunch = anchor.atTime(0, 30).toEpochSecond(zone)
        val eveningDinner = prevDay.atTime(20, 0).toEpochSecond(zone)
        val lateDinner = anchor.atTime(0, 30).toEpochSecond(zone)
        val untaggedLateMeal = anchor.atTime(0, 45).toEpochSecond(zone)

        assertNull("midnight lunch must never be treated as Dinner", rules.dinnerEpochSec(onset02, listOf(AlignedMeal("lunch", midnightLunch)), zone))
        assertNull("evening breakfast must never be treated as Dinner", rules.dinnerEpochSec(onset02, listOf(AlignedMeal("breakfast", eveningDinner)), zone))
        assertEquals(eveningDinner, rules.dinnerEpochSec(onset02, listOf(AlignedMeal("dinner", eveningDinner)), zone))
        assertEquals(lateDinner, rules.dinnerEpochSec(onset02, listOf(AlignedMeal("dinner", eveningDinner), AlignedMeal("dinner", lateDinner)), zone))
        assertEquals(untaggedLateMeal, rules.dinnerEpochSec(onset02, listOf(AlignedMeal("", untaggedLateMeal)), zone))
    }

    @Test
    fun rrPlaybackOutputRoundTripsAllThreeModesIncludingHapticAndPiezo() {
        assertEquals(
            listOf(RrPlaybackOutput.Haptic, RrPlaybackOutput.HapticAndPiezo, RrPlaybackOutput.Silent),
            RrPlaybackOutput.entries,
        )
        assertEquals(RrPlaybackOutput.HapticAndPiezo, RrPlaybackOutput.Haptic.next())
        assertEquals(RrPlaybackOutput.Silent, RrPlaybackOutput.HapticAndPiezo.next())
        assertEquals(RrPlaybackOutput.Haptic, RrPlaybackOutput.Silent.next())
        assertTrue(RrPlaybackOutput.HapticAndPiezo.soundEnabled && RrPlaybackOutput.HapticAndPiezo.hapticsEnabled)
        assertFalse(RrPlaybackOutput.Haptic.soundEnabled)
        assertTrue(RrPlaybackOutput.Haptic.hapticsEnabled)
        assertFalse(RrPlaybackOutput.Silent.soundEnabled || RrPlaybackOutput.Silent.hapticsEnabled)

        // Lossless round-trip with GooseSpacetimeInstrument's PhaseAudioMode and storage keys.
        for (mode in PhaseAudioMode.entries) {
            val mapped = RrPlaybackOutput.fromPhaseAudioMode(mode)
            assertEquals(mode, mapped.toPhaseAudioMode())
            assertEquals(mapped, RrPlaybackOutput.fromStorageKey(mapped.storageKey))
        }
    }

    private class PlaybackOutputProbe(val app: Application) {
        val audio: AudioManager = app.getSystemService(AudioManager::class.java)
        private val vibrator: ShadowVibrator = Shadow.extract(app.getSystemService(Vibrator::class.java))
        private val crankTimer = GoosePiezoSynth::class.java.getDeclaredField("lastFiredUptimeMs").let { field ->
            field.isAccessible = true
            field.get(GoosePiezoSynth) as AtomicLongArray
        }

        fun lastCrankClick(): Long = crankTimer.get(GoosePiezoPatch.CRANK_CLICK.ordinal)

        fun resetVibrations() {
            ShadowVibrator.reset()
            vibrator.setHasVibrator(true)
        }

        fun vibrated(): Boolean = vibrator.vibrationAttributesFromLastVibration != null

        fun beat(isPrimary: Boolean, soundEnabled: Boolean, hapticsEnabled: Boolean) {
            GoosePiezoSynth.playPhaseBeat(app, isPrimary, soundEnabled, hapticsEnabled)
        }
    }

    private fun withPlaybackOutputProbe(test: (PlaybackOutputProbe) -> Unit) {
        val probe = PlaybackOutputProbe(RuntimeEnvironment.getApplication())
        val prefs = NoopPrefs.of(probe.app)
        val key = GoosePlaybackOutputStore.KEY_RR_PLAYBACK_OUTPUT
        val original = prefs.getString(key, null)
        val ringer = probe.audio.ringerMode
        try {
            prefs.edit().remove(key).commit()
            GoosePlaybackOutputStore.clearEphemeralSample()
            probe.audio.ringerMode = AudioManager.RINGER_MODE_NORMAL
            probe.resetVibrations()
            test(probe)
        } finally {
            compose.mainClock.autoAdvance = true
            GoosePiezoSynth.stopAll()
            probe.audio.ringerMode = ringer
            ShadowVibrator.reset()
            GoosePlaybackOutputStore.clearEphemeralSample()
            prefs.edit().putString(key, original).commit()
        }
    }

    @Test
    fun liveRrSheetPlaysBothCadencesAndOnlyAllowsPiezoForComparisonInNormalRinger() = withPlaybackOutputProbe { probe ->
        // The intervals come from the real paginated read. Each stream also gets a different dropout.
        val primary = pagedRead(steadyHour(60).filterNot { it.ts - hourStart in 3L..6L }).toRrPaginatedRead()
        val comparison = pagedRead(steadyHour(120).filterNot { it.ts - hourStart in 2L..5L }).toRrPaginatedRead()
        val compare = buildRrIntervalsModel(comparison, "Prior night", "Measured R-R").trace
        data class Beat(val isPrimary: Boolean, val timeMs: Long, val sound: Boolean, val haptics: Boolean)
        val beats = mutableListOf<Beat>()

        compose.setContent {
            GooseTheme {
                Column(Modifier.fillMaxSize()) {
                    RrOscilloscopePreviewHost(
                        result = primary, sourceLabel = "Measured R-R", compare = compare, zone = zone,
                        onPlayOutputBeat = { isPrimary, sound, haptics ->
                            beats += Beat(isPrimary, compose.mainClock.currentTime, sound, haptics)
                            probe.beat(isPrimary, sound, haptics)
                        },
                    )
                }
            }
        }
        compose.onNodeWithText("Haptic").assertIsDisplayed()
        compose.onNodeWithTag(RR_OUTPUT_TAG).performClick()
        compose.onNodeWithText("Haptic + Piezo").assertIsDisplayed()
        compose.mainClock.autoAdvance = false

        fun stop() {
            compose.onNodeWithText(RR_STOP_LABEL).assertIsDisplayed()
            compose.onNodeWithTag(RR_PLAY_TAG).performClick()
            compose.mainClock.advanceTimeBy(64L)
        }
        fun playFor(timeMs: Long) {
            probe.resetVibrations()
            compose.runOnIdle { beats.clear() }
            compose.onNodeWithTag(RR_PLAY_TAG).performClick()
            compose.mainClock.advanceTimeBy(timeMs)
        }
        fun toggle(tag: String) {
            compose.onNodeWithTag(tag).performClick()
            compose.mainClock.advanceTimeBy(64L)
        }

        val initialClick = probe.lastCrankClick()
        toggle(RR_COMPARE_TAG)
        playFor(5_000L)
        val click = probe.lastCrankClick()
        assertTrue("Comparison must reach the synth's CRANK_CLICK", click > initialClick)
        assertTrue(beats.all { it.sound && it.haptics })
        assertTrue(beats.count { it.isPrimary } in 4..6)
        assertTrue(beats.count { !it.isPrimary } in 8..11)
        stop()

        assertTrue("Primary cadence", beats.filter { it.isPrimary }.zipWithNext().any { (a, b) -> b.timeMs - a.timeMs in 968L..1032L })
        assertTrue("Comparison cadence", beats.filterNot { it.isPrimary }.zipWithNext().any { (a, b) -> b.timeMs - a.timeMs in 468L..532L })
        for (isPrimary in listOf(true, false)) {
            assertTrue("Dropout jump for isPrimary=$isPrimary", beats.filter { it.isPrimary == isPrimary }.zipWithNext().any { (a, b) ->
                b.timeMs - a.timeMs in 1168L..1232L
            })
        }

        toggle(RR_COMPARE_TAG)
        playFor(1_500L)
        assertTrue(beats.isNotEmpty() && beats.all { it.isPrimary && it.sound && it.haptics })
        assertEquals("Compare off cannot play Piezo", click, probe.lastCrankClick())
        assertTrue("The real vibrator path must be observable", probe.vibrated())
        stop()
        toggle(RR_COMPARE_TAG)

        toggle(RR_OUTPUT_TAG)
        compose.onNodeWithText("Visual only").assertIsDisplayed()
        playFor(1_500L)
        assertTrue(beats.isNotEmpty() && beats.none { it.sound || it.haptics })
        assertEquals(click, probe.lastCrankClick())
        assertFalse(probe.vibrated())
        stop()

        toggle(RR_OUTPUT_TAG)
        compose.onNodeWithText("Haptic").assertIsDisplayed()
        playFor(1_500L)
        assertTrue(beats.any { !it.isPrimary } && beats.all { !it.sound && it.haptics })
        assertEquals(click, probe.lastCrankClick())
        assertTrue(probe.vibrated())
        stop()

        toggle(RR_OUTPUT_TAG)
        probe.audio.ringerMode = AudioManager.RINGER_MODE_VIBRATE
        playFor(1_500L)
        assertTrue(beats.any { !it.isPrimary && it.sound })
        assertEquals("Vibrate ringer must block Piezo", click, probe.lastCrankClick())
        assertTrue(probe.vibrated())
        stop()
    }

    @Test
    fun rrUninterruptedSixtyBpmPlaysFiveEvenlySpacedBeats() = assertRrBeatDeadlines(toggleCompare = false)

    @Test
    fun rrCompareTogglesLeavePrimaryBeatDeadlinesIntact() = assertRrBeatDeadlines(toggleCompare = true)

    @Test
    fun rrCompareAndOutputChangesPreserveDuplicateTimestampsAndDropoutTiming() =
        assertRrBeatDeadlines(toggleCompare = true, dropoutAndOutputCycle = true)

    private fun assertRrBeatDeadlines(toggleCompare: Boolean, dropoutAndOutputCycle: Boolean = false) = withPlaybackOutputProbe { probe ->
        data class Beat(val timeMs: Long, val sound: Boolean, val haptics: Boolean)
        val steady120 = steadyHour(120)
        val compare = buildRrIntervalsModel(pagedRead(steady120).toRrPaginatedRead(), "Prior night", "Measured R-R").trace
        val rows = if (dropoutAndOutputCycle) {
            steady120.filterNot { it.ts - hourStart in 1L..4L }.also { assertEquals(it[0].ts, it[1].ts) }
        } else {
            steadyHour(60)
        }
        val read = pagedRead(rows).toRrPaginatedRead()
        val primary = mutableListOf<Beat>()
        val comparison = mutableListOf<Long>()
        val clock = compose.mainClock
        clock.autoAdvance = false
        try {
            compose.setContent {
                GooseTheme {
                    Column(Modifier.fillMaxSize()) {
                        RrOscilloscopePreviewHost(
                            result = read, sourceLabel = "Measured R-R", compare = compare, zone = zone,
                            initialOutput = RrPlaybackOutput.HapticAndPiezo,
                            onPlayOutputBeat = { isPrimary, sound, haptics ->
                                val now = clock.currentTime
                                if (isPrimary) primary += Beat(now, sound, haptics) else comparison += now
                                probe.beat(isPrimary, sound, haptics)
                            },
                        )
                    }
                }
            }
            clock.advanceTimeBy(64L)
            val start = clock.currentTime
            compose.onNodeWithTag(RR_PLAY_TAG).performClick()
            if (toggleCompare) {
                clock.advanceTimeBy(1_220L)
                assertTrue("Compare starts Off", comparison.isEmpty())
                compose.onNodeWithTag(RR_COMPARE_TAG).performClick()
                if (dropoutAndOutputCycle) {
                    clock.advanceTimeBy(160L)
                    compose.onNodeWithTag(RR_OUTPUT_TAG).performClick()
                    clock.advanceTimeBy(1_100L)
                    compose.onNodeWithText("Visual only").assertIsDisplayed()
                } else {
                    // Step past the aligned 2,500 ms compare beat before toggling Compare off so tap duration does not cross it while still on.
                    clock.advanceTimeBy(1_300L)
                }
                assertTrue("Turning Compare on starts its stream", comparison.isNotEmpty())
                val comparisonCount = comparison.size
                probe.resetVibrations()
                compose.onNodeWithTag(RR_COMPARE_TAG).performClick()
                clock.advanceTimeBy(150L)
                assertFalse("Turning Compare off must not replay a beat", probe.vibrated())
                clock.advanceTimeBy(5_000L - (clock.currentTime - start))
                assertEquals("Turning Compare off stops its stream", comparisonCount, comparison.size)
            } else {
                clock.advanceTimeBy(5_000L)
                assertTrue(comparison.isEmpty())
            }
            compose.onNodeWithText(RR_STOP_LABEL).assertIsDisplayed()
            val offsets = primary.map { it.timeMs - primary.first().timeMs }
            if (dropoutAndOutputCycle) {
                assertEquals(listOf(0L, 500L, 1_700L, 2_200L, 2_700L, 3_200L, 3_700L, 4_200L, 4_700L), offsets)
                assertTrue(primary.take(2).all { it.sound && it.haptics })
                assertTrue(primary.drop(2).all { !it.sound && !it.haptics })
            } else {
                assertEquals(listOf(0L, 1_000L, 2_000L, 3_000L, 4_000L), offsets)
            }
            println("R-R cadence with toggle=$toggleCompare and dropout/output cycle=$dropoutAndOutputCycle: $offsets")
            compose.onNodeWithTag(RR_PLAY_TAG).performClick()
            clock.advanceTimeBy(64L)
            compose.onNodeWithTag(RR_PLAY_TAG).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Stopped"))
            val stoppedCount = primary.size
            clock.advanceTimeBy(1_500L)
            assertEquals("Stopping cancels pending primary beats", stoppedCount, primary.size)
        } finally {
            clock.autoAdvance = true
        }
    }

    @Test
    fun liveRrSheetRestoresVisualOnlyAfterBothDelayedHourSteps() = withPlaybackOutputProbe { probe ->
        val first = pagedRead(steadyHour(60)).toRrPaginatedRead()
        var hour by mutableStateOf(0)
        var emitted = 0
        compose.setContent {
            var read by remember(hour) { mutableStateOf<RrPaginatedRead?>(null) }
            LaunchedEffect(hour) {
                delay(500L)
                val offset = hour * 3_600L
                read = first.copy(
                    rows = first.rows.map { (stamp, rr) -> stamp + offset to rr },
                    fromEpochSec = first.fromEpochSec + offset,
                    toEpochSec = first.toEpochSec + offset,
                )
            }
            GooseTheme {
                Column(Modifier.fillMaxSize()) {
                    read?.let { active ->
                        RrOscilloscopePreviewHost(
                            result = active, sourceLabel = "Measured R-R", zone = zone,
                            onStepHour = { hour += it },
                            onPlayOutputBeat = { isPrimary, sound, haptics ->
                                emitted++
                                probe.beat(isPrimary, sound, haptics)
                            },
                        )
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(640L)
        compose.onNodeWithTag(RR_OUTPUT_TAG).performClick()
        compose.onNodeWithTag(RR_OUTPUT_TAG).performClick()
        compose.onNodeWithText("Visual only").assertIsDisplayed()
        compose.mainClock.autoAdvance = false

        val click = probe.lastCrankClick()
        for (direction in listOf("Next hour", "Previous hour")) {
            compose.onNodeWithContentDescription(direction).performClick()
            compose.mainClock.advanceTimeBy(64L)
            compose.onNodeWithTag(RR_OUTPUT_TAG).assertDoesNotExist()
            assertEquals(RrPlaybackOutput.Silent, GoosePlaybackOutputStore.load(probe.app))
            compose.mainClock.advanceTimeBy(640L)
            compose.onNodeWithText("Visual only").assertIsDisplayed()
            assertEquals(RrPlaybackOutput.Silent, GoosePlaybackOutputStore.load(probe.app))
            val before = emitted
            probe.resetVibrations()
            compose.onNodeWithTag(RR_PLAY_TAG).performClick()
            compose.mainClock.advanceTimeBy(1_500L)
            assertTrue(emitted > before)
            assertFalse(probe.vibrated())
            assertEquals(click, probe.lastCrankClick())
            compose.onNodeWithTag(RR_PLAY_TAG).performClick()
            compose.mainClock.advanceTimeBy(64L)
        }
    }

    private class PendingHourRead {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    @Test
    @Config(manifest = Config.NONE)
    fun sandboxComparisonUsesOnlyPriorRowsAtTheSameElapsedSleepTime() {
        val sample = GooseSampleSandbox.fixtureFor(RuntimeEnvironment.getApplication(), anchor, zone)
        val primary = sample.anchorRecord
        val prior = checkNotNull(sample.dayFor(anchor.minusDays(1)))
        val nights = SandboxRrNights(primary, prior)
        assertEquals(primary.sleepEndSec, nights.startSec + 3_600L)
        assertEquals(120, primary.rrPointsMs.count { it.first in nights.startSec until primary.sleepEndSec })
        val trace = checkNotNull(nights.comparison(nights.startSec, prior.dayIso))
        val priorStart = prior.sleepStartSec + (nights.startSec - primary.sleepStartSec)
        val expected = prior.rrPointsMs.filter { it.first in priorStart until priorStart + 3_600L }
        assertTrue(expected.size >= 16)
        assertEquals(nights.startSec, trace.windowStartSec)
        assertEquals(expected.map { (ts, ms) -> (ts - priorStart).toDouble() to ms },
            trace.beats.map { it.offsetSec to it.rrMs })
        assertNull(nights.copy(prior = null).comparison(nights.startSec, prior.dayIso))
        assertNull(nights.comparison(primary.sleepEndSec, prior.dayIso))
    }

    @Test
    @Config(manifest = Config.NONE)
    fun mountedSampleTodayPlaysComparisonAndKeepsVisualOnlyAcrossHours() {
        val noon = LocalDate.of(2026, 12, 22).atTime(12, 0).toInstant(zone)
        GooseSessionClocks.withScoped(GooseSessionClocks.fixed(noon, zone, isSample = true)) {
            mountedTodayPlayback(isSample = true)
        }
    }

    @Test
    @Config(manifest = Config.NONE, shadows = [RrPlaybackNativeReadShadow::class])
    fun mountedLiveTodayPlaysComparisonAndKeepsVisualOnlyAcrossDelayedHours() =
        GooseSessionClocks.withScoped(LiveRrFixture.clock) { mountedTodayPlayback(isSample = false) }

    @Test
    @Config(manifest = Config.NONE, shadows = [RrPlaybackNativeReadShadow::class])
    fun mountedLiveTodayCompareOffKeepsThePendingPrimaryPulse() =
        GooseSessionClocks.withScoped(LiveRrFixture.clock) { mountedTodayPlayback(isSample = false, compareDuringPlayback = true) }

    @Test
    @Config(manifest = Config.NONE, shadows = [RrPlaybackNativeReadShadow::class])
    fun mountedRrExplainsOnlyTheCrossedGapAndClearsOnStopAndHourChange() =
        GooseSessionClocks.withScoped(LiveRrFixture.clock) { mountedTodayPlayback(isSample = false, crossingGap = true) }

    private fun checkGapPlayback(probe: PlaybackOutputProbe) {
        val clock = compose.mainClock
        val play = compose.onNodeWithTag(RR_PLAY_TAG)
        val skipping = compose.onNodeWithText("Skipping 4 min 1 sec gap")
        clock.autoAdvance = false
        fun enterGap() {
            play.performClick()
            clock.advanceTimeBy(300L)
            compose.onNodeWithText("02:00:00").assertIsDisplayed()
            skipping.assertDoesNotExist()
            clock.advanceTimeBy(900L)
            compose.onNodeWithText("02:00:01").assertIsDisplayed()
            skipping.assertIsDisplayed().assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        }
        enterGap()
        probe.resetVibrations()
        clock.advanceTimeBy(800L)
        assertFalse("Missing primary beats cannot pulse", probe.vibrated())
        skipping.assertIsDisplayed()
        clock.advanceTimeBy(400L)
        assertTrue("First real beat after the pause", probe.vibrated())
        compose.onNodeWithText("02:04:02").assertIsDisplayed()
        skipping.assertDoesNotExist()
        play.performClick()
        clock.advanceTimeBy(64L)

        enterGap()
        play.performClick()
        clock.advanceTimeBy(64L)
        skipping.assertDoesNotExist()
        probe.resetVibrations()
        clock.advanceTimeBy(1_500L)
        assertFalse(probe.vibrated())

        enterGap()
        compose.onNodeWithContentDescription("Next hour").performClick()
        clock.advanceTimeBy(64L)
        skipping.assertDoesNotExist()
        clock.autoAdvance = true
        compose.waitUntil(15_000L) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodesWithTag(RR_PLAY_TAG).fetchSemanticsNodes().any {
                it.config.getOrNull(SemanticsProperties.StateDescription) == "Stopped"
            }
        }
        compose.onNodeWithText("03:00:00").assertIsDisplayed()
        skipping.assertDoesNotExist()
    }

    @Test
    @Config(manifest = Config.NONE, shadows = [RrPlaybackNativeReadShadow::class])
    fun liveRrNightReadsAgreeOnWakeDayAndInclusiveOnsetRange() {
        val current = LiveRrFixture.current
        val prior = LiveRrFixture.prior
        val day = checkNotNull(CoreRead.nightOfDay(current.dayIso))
        assertEquals(current, day.night)
        assertEquals(prior, day.nightBefore)
        assertNull(checkNotNull(CoreRead.nightOfDay(prior.dayIso)).nightBefore)
        assertEquals(listOf(prior, current), CoreRead.nights(prior.startTs, current.startTs))
        assertEquals(listOf(prior), CoreRead.nights(prior.startTs, current.startTs - 1))
        assertTrue(CoreRead.nights(prior.startTs + 1, current.startTs - 1).isEmpty())
        assertTrue(prior.endTs < current.startTs)
        assertEquals(LiveRrFixture.firstHour - current.startTs, LiveRrFixture.priorHour - prior.startTs)
    }

    // Lint cannot resolve app types from unit-test sources, so it reads this remember as returning Unit (a false positive).
    @SuppressLint("RememberReturnType")
    private fun mountedTodayPlayback(
        isSample: Boolean, compareDuringPlayback: Boolean = false, crossingGap: Boolean = false,
    ) = withPlaybackOutputProbe { probe ->
        val app = Instrumentation.newApplication(TestBleApplication::class.java, probe.app) as TestBleApplication
        val date = GooseSessionClocks.current().capture().logicalDay
        val pending = AtomicReference<PendingHourRead?>()
        val lastPrimaryHour = AtomicReference<Long>()
        val lastPriorHour = AtomicReference<Long>()
        val originalRpc = CoreHydratedStore.rpcOverride
        val store = ViewModelStore()
        if (!isSample) CoreHydratedStore.rpcOverride = rpc@{ op, args ->
            if (op != "store.timedSamples") return@rpc "{}"
            val request = JSONObject(args)
            if (request.optString("stream") != "rr") return@rpc "{\"rows\":[]}"
            val from = request.getLong("from")
            val to = request.getLong("to")
            if (to - from == 3_600L && from in LiveRrFixture.primaryStarts) {
                lastPrimaryHour.set(from)
                pending.get()?.let { gate ->
                    gate.entered.countDown()
                    check(gate.release.await(15, TimeUnit.SECONDS)) { "Test failed to deliver requested R-R hour" }
                }
            } else if (to - from == 3_600L && from in LiveRrFixture.priorStarts) {
                lastPriorHour.set(from)
            }
            val rows = JSONArray()
            // The unmeasured tail makes the hourly total different from this single crossing.
            val beats = if (crossingGap) LiveRrFixture.beats.map { (ts, ms) ->
                if (ts - LiveRrFixture.firstHour in 2L..59L) ts + 240L to ms else ts to ms
            } else LiveRrFixture.beats
            beats.asSequence()
                .filter { it.first in from until to }
                .take(request.getInt("limit"))
                .forEach { (ts, rrMs) ->
                    rows.put(JSONArray().put(ts).put(rrMs).put("strap-clock-raw").put(JSONObject.NULL))
                }
            JSONObject().put("rows", rows).toString()
        }
        try {
            val viewModel = ViewModelProvider(store, object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
            })[AppViewModel::class.java]
            compose.setContent {
                GooseTheme {
                    val router = androidx.compose.runtime.remember { GooseRouter() }
                    when (val top = router.topRoute) {
                        is GooseRoute.Timeline36h -> {
                            val (tModel, onTEvent) = rememberTimeline36hPresenter(
                                selectedDate = LocalDate.ofEpochDay(top.epochDay),
                                viewModel = viewModel,
                                isSample = isSample,
                                onClose = { router.pop() },
                                onOpenTrends = {},
                                onOpenMetric = { _, _ -> },
                                onOpenRrOscilloscope = { router.push(top.hour(null), isSample) {} },
                                onOpenStrapHub = {},
                            )
                            Timeline36hScreen(model = tModel, onEvent = onTEvent,
                                onOpenRrHour = { router.push(top.hour(it), isSample) {} })
                        }
                        is GooseRoute.RrOscilloscope -> {
                            val (rModel, onREvent) = rememberRrOscilloscopePresenter(
                                selectedDate = LocalDate.ofEpochDay(top.epochDay),
                                initialHourOffset = top.hourOffset,
                                initialWindowStartSec = top.anchorEpochSec,
                                viewModel = viewModel,
                                isSample = isSample,
                                onHourOffsetChanged = { h -> router.updateTop { (it as? GooseRoute.RrOscilloscope)?.copy(hourOffset = h) ?: it } },
                                onClose = { router.pop() },
                            )
                            RrOscilloscopeScreen(model = rModel, onEvent = onREvent)
                        }
                        else -> {
                            val (model, onEvent) = rememberTodayPresenter(
                                selectedDate = date, today = date, viewModel = viewModel, isSample = isSample, router = router, choices = null,
                                push = { router.push(it, isSample) {} }, openDoses = {}, openFood = {}, openConcierge = {},
                            )
                            GooseTodayScreen(model = model, onEvent = onEvent, slots = rememberTodayScreenSlots(viewModel))
                        }
                    }
                }
            }
            fun awaitTag(tag: String, enabled: Boolean = false) {
                compose.waitUntil(15_000L) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    compose.onAllNodesWithTag(tag).fetchSemanticsNodes().any {
                        !enabled || !it.config.contains(SemanticsProperties.Disabled)
                    }
                }
            }

            // The button at the dial's corner is Today's one way into the 36-hour timeline.
            awaitTag("today.dial")
            compose.onNodeWithText("Timeline").performClick()
            awaitTag("timeline_36h_screen")
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag("spacetime_scale_1h"))
            compose.onNodeWithTag("spacetime_scale_1h").performClick()
            // The first render can precede Today's asynchronous main-night enrichment.
            awaitTag(RR_COMPARE_TAG, enabled = !isSample)
            val firstHour = lastPrimaryHour.get()
            if (!isSample) {
                assertEquals(LiveRrFixture.firstHour, checkNotNull(firstHour))
                assertEquals(LiveRrFixture.priorHour, checkNotNull(lastPriorHour.get()))
            }
            compose.onNodeWithTag(RR_PLAY_TAG).assertIsEnabled()
            compose.onNodeWithTag(RR_COMPARE_TAG).assertIsEnabled()
            compose.onNodeWithText("Haptic").assertIsDisplayed()
            if (crossingGap) {
                checkGapPlayback(probe)
                return@withPlaybackOutputProbe
            }
            compose.onNodeWithTag(RR_OUTPUT_TAG).performClick()
            compose.onNodeWithText("Haptic + Piezo").assertIsDisplayed()
            compose.onNodeWithTag(RR_COMPARE_TAG).performClick()
            val before = probe.lastCrankClick()
            compose.mainClock.autoAdvance = false
            compose.onNodeWithTag(RR_PLAY_TAG).performClick()
            if (compareDuringPlayback) {
                val clock = compose.mainClock
                clock.advanceTimeBy(1_200L, ignoreFrameDuration = true)
                assertTrue("Comparison audio must reach the mounted synth", probe.lastCrankClick() > before)
                probe.resetVibrations()
                clock.advanceTimeBy(120L, ignoreFrameDuration = true)
                assertFalse("No measured beat between 1,200 and 1,320 ms", probe.vibrated())

                compose.onNodeWithTag(RR_COMPARE_TAG).performClick()
                clock.advanceTimeBy(100L, ignoreFrameDuration = true)
                assertFalse("Compare off must not cause a premature vibration", probe.vibrated())
                compose.onNodeWithTag(RR_COMPARE_TAG).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Off"))
                compose.onNodeWithTag(RR_PLAY_TAG).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Playing"))
                clock.advanceTimeBy(550L, ignoreFrameDuration = true)
                assertFalse("The third primary pulse must wait for its deadline", probe.vibrated())
                var thirdPulseMs = 1_970L
                while (!probe.vibrated() && thirdPulseMs < 2_140L) {
                    clock.advanceTimeBy(10L, ignoreFrameDuration = true)
                    thirdPulseMs += 10L
                }
                assertTrue("Third primary pulse at ${thirdPulseMs}ms", probe.vibrated() && thirdPulseMs in 1_980L..2_050L)
                compose.onNodeWithText(RR_STOP_LABEL).assertIsDisplayed()

                compose.onNodeWithTag(RR_PLAY_TAG).performClick()
                clock.advanceTimeBy(64L)
                probe.resetVibrations()
                clock.advanceTimeBy(1_200L)
                assertFalse("Stopping cancels the pending primary pulse", probe.vibrated())
                compose.onNodeWithTag(RR_PLAY_TAG).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Stopped"))
                println("Mounted live Compare Off at 1,320 ms: no early pulse, third primary pulse at ${thirdPulseMs}ms")
                return@withPlaybackOutputProbe
            }
            compose.mainClock.advanceTimeBy(5_000L)
            val click = probe.lastCrankClick()
            compose.onNodeWithText(RR_STOP_LABEL).assertIsDisplayed()
            assertTrue("Today must forward the comparison beat to CRANK_CLICK", click > before)

            compose.onNodeWithTag(RR_PLAY_TAG).performClick()
            compose.mainClock.autoAdvance = true
            compose.onNodeWithTag(RR_OUTPUT_TAG).performClick()
            compose.onNodeWithText("Visual only").assertIsDisplayed()

            // The sandbox has intervals only in the final half-hour of sleep. Check both
            // empty neighbours and play both traces again on each return to that hour.
            val steps = listOf("Next hour" to 3_600L, "Previous hour" to 0L) +
                if (isSample) listOf("Previous hour" to -3_600L, "Next hour" to 0L) else emptyList()
            for ((direction, offset) in steps) {
                val gate = PendingHourRead().takeUnless { isSample }
                pending.set(gate)
                compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasContentDescription(direction))
                compose.onNodeWithContentDescription(direction).performClick()
                if (gate != null) {
                    compose.waitUntil(15_000L) { gate.entered.count == 0L }
                    compose.onNodeWithTag(RR_OUTPUT_TAG).assertDoesNotExist()
                    assertEquals(RrPlaybackOutput.Silent, GoosePlaybackOutputStore.load(probe.app))
                    pending.set(null)
                    gate.release.countDown()
                }
                awaitTag(RR_COMPARE_TAG, enabled = !isSample)
                if (!isSample) {
                    assertEquals(checkNotNull(firstHour) + offset, lastPrimaryHour.get())
                    assertEquals(LiveRrFixture.priorHour + offset, checkNotNull(lastPriorHour.get()))
                }
                compose.onNodeWithTag(RR_COMPARE_TAG).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Off"))
                compose.onNodeWithText("Visual only").assertIsDisplayed()
                assertEquals(RrPlaybackOutput.Silent, GoosePlaybackOutputStore.load(probe.app, isSample))
                if (isSample) {
                    assertFalse(NoopPrefs.of(probe.app).contains(GoosePlaybackOutputStore.KEY_RR_PLAYBACK_OUTPUT))
                    if (offset != 0L) {
                        compose.onNodeWithTag(RR_PLAY_TAG).assertIsNotEnabled().assertTextContains("No beats in this hour")
                        compose.onNodeWithTag(RR_COMPARE_TAG).assertIsNotEnabled()
                        assertEquals(click, probe.lastCrankClick())
                        continue
                    }
                }

                // Compare is available on the fresh hour. Exercise both traces in the stored silent mode.
                compose.onNodeWithTag(RR_COMPARE_TAG).assertIsEnabled().performClick()
                compose.onNodeWithTag(RR_COMPARE_TAG).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "On"))
                probe.resetVibrations()
                compose.mainClock.autoAdvance = false
                compose.onNodeWithTag(RR_PLAY_TAG).performClick()
                compose.mainClock.advanceTimeBy(1_500L)
                compose.onNodeWithText(RR_STOP_LABEL).assertIsDisplayed()
                assertFalse(probe.vibrated())
                assertEquals(click, probe.lastCrankClick())
                compose.onNodeWithTag(RR_PLAY_TAG).performClick()
                compose.mainClock.autoAdvance = true
                compose.waitForIdle()
            }
        } finally {
            pending.getAndSet(null)?.release?.countDown()
            CoreHydratedStore.rpcOverride = originalRpc
            try {
                store.clear()
            } finally {
                // Robolectric terminates probe.app only, not this manually attached owner.
                app.onTerminate()
            }
            Snapshot.sendApplyNotifications()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun liveRrPlaybackOutputPersistsAcrossSheetDismissalAndFreshHost() {
        val app = RuntimeEnvironment.getApplication()
        NoopPrefs.of(app).edit().remove(GoosePlaybackOutputStore.KEY_RR_PLAYBACK_OUTPUT).commit()
        GoosePlaybackOutputStore.clearEphemeralSample()

        val result = pagedRead(steadyHour(60)).toRrPaginatedRead()
        var showSheet by mutableStateOf(true)
        var hostEpoch by mutableStateOf(0)
        compose.setContent {
            GooseTheme {
                Column(Modifier.fillMaxSize()) {
                    if (showSheet) {
                        key(hostEpoch) {
                            RrOscilloscopePreviewHost(result = result, sourceLabel = "Strap R-R", zone = zone, isSample = false)
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Haptic").assertIsDisplayed()

        // Cycle Haptic -> Haptic + Piezo -> Visual only.
        compose.onNodeWithTag(RR_OUTPUT_TAG).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Haptic + Piezo").assertIsDisplayed()
        assertEquals(RrPlaybackOutput.HapticAndPiezo, GoosePlaybackOutputStore.load(app, isSample = false))

        compose.onNodeWithTag(RR_OUTPUT_TAG).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Visual only").assertIsDisplayed()
        assertEquals(RrPlaybackOutput.Silent, GoosePlaybackOutputStore.load(app, isSample = false))

        // Dismiss sheet completely and mount a brand-new host with fresh state.
        showSheet = false
        compose.waitForIdle()
        hostEpoch += 1
        showSheet = true
        compose.waitForIdle()
        compose.onNodeWithText("Visual only").assertIsDisplayed()

        NoopPrefs.of(app).edit().remove(GoosePlaybackOutputStore.KEY_RR_PLAYBACK_OUTPUT).commit()
    }

    @Test
    fun sampleRrPlaybackOutputWritesZeroSharedPreferencesKeys() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = NoopPrefs.of(app)
        prefs.edit().remove(GoosePlaybackOutputStore.KEY_RR_PLAYBACK_OUTPUT).commit()
        GoosePlaybackOutputStore.clearEphemeralSample()

        val result = pagedRead(steadyHour(60)).toRrPaginatedRead()
        compose.setContent {
            GooseTheme {
                Column(Modifier.fillMaxSize()) {
                    RrOscilloscopePreviewHost(result = result, sourceLabel = "Sample R-R", zone = zone, isSample = true)
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag(RR_OUTPUT_TAG).performClick()
        compose.onNodeWithTag(RR_OUTPUT_TAG).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Visual only").assertIsDisplayed()
        assertFalse(
            "Sample mode MUST write zero SharedPreferences keys",
            prefs.contains(GoosePlaybackOutputStore.KEY_RR_PLAYBACK_OUTPUT),
        )

        // Existing live preference stays byte-for-byte untouched across Sample changes.
        GoosePlaybackOutputStore.save(app, RrPlaybackOutput.HapticAndPiezo, isSample = false)
        GoosePlaybackOutputStore.save(app, RrPlaybackOutput.Silent, isSample = true)
        assertEquals(
            RrPlaybackOutput.HapticAndPiezo.storageKey,
            prefs.getString(GoosePlaybackOutputStore.KEY_RR_PLAYBACK_OUTPUT, null),
        )
        GoosePlaybackOutputStore.clearEphemeralSample()
        prefs.edit().remove(GoosePlaybackOutputStore.KEY_RR_PLAYBACK_OUTPUT).commit()
    }

    @Test
    fun freshSampleSessionResetsPlaybackOutputWithoutChangingLiveChoice() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val key = GoosePlaybackOutputStore.KEY_RR_PLAYBACK_OUTPUT
        val prefs = NoopPrefs.of(app)
        val previous = prefs.getString(key, null)
        val sandbox = GooseSampleSandbox(ProcessWriterAdmission())
        try {
            GoosePlaybackOutputStore.save(app, RrPlaybackOutput.HapticAndPiezo)
            sandbox.enter(anchor)
            GoosePlaybackOutputStore.save(app, RrPlaybackOutput.Silent, isSample = sandbox.isActive)
            assertEquals(RrPlaybackOutput.Silent, GoosePlaybackOutputStore.load(app, isSample = sandbox.isActive))
            sandbox.exit()
            assertEquals(RrPlaybackOutput.Haptic, GoosePlaybackOutputStore.load(app, isSample = true))
            sandbox.enter(anchor)
            assertEquals(RrPlaybackOutput.Haptic, GoosePlaybackOutputStore.load(app, isSample = sandbox.isActive))
            assertEquals(RrPlaybackOutput.HapticAndPiezo.storageKey, prefs.getString(key, null))
        } finally {
            sandbox.exit()
            prefs.edit().putString(key, previous).commit()
        }
    }

    private fun PaginatedRrResult.toRrPaginatedRead(): RrPaginatedRead = RrPaginatedRead(
        rows = rows.map { it.ts to it.rrMs.toDouble() },
        fromEpochSec = fromEpochSec,
        toEpochSec = toEpochSec,
        truncated = truncated,
        hitMaxRowsCap = hitMaxRowsCap,
    )

    @Test
    @Config(sdk = [34], application = TestBleApplication::class, qualifiers = "w360dp-h800dp-xhdpi")
    fun diagnosticsSystemCarriesNoBannedKs09MgToken() {
        val host = RuntimeEnvironment.getApplication()
        val app = Instrumentation.newApplication(TestBleApplication::class.java, host) as TestBleApplication
        val store = ViewModelStore()
        try {
            val vm = ViewModelProvider(store, object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
            })[AppViewModel::class.java]
            val tc = com.noop.testcentre.TestCentre.from(app)
            val session = DiagnosticsSession(app, vm.ble)

            // 1. Positive: mount diagnostics views with a synthetic connected 5/MG status and one diagnostic error note.
            vm.ble.assembly.projection._state.value = vm.ble.state.value.copy(
                connected = true,
                bonded = true,
                encryptedBond = true,
                whoop5Detected = true,
                strapFirmware = "50.40.1.0",
                statusNote = "History sync stalled: clock unset",
            )

            var connectedPhase by mutableStateOf(true)
            compose.setContent {
                GooseTheme {
                    Column(Modifier.fillMaxSize()) {
                        key(connectedPhase) {
                            DiagnosticReports(vm, tc, session, confirm = {}, monitor = {})
                            PacketLogs(vm, session)
                            SensorTools(vm, session)
                        }
                    }
                }
            }
            compose.waitForIdle()

            fun visibleAndSpokenStrings(): List<String> =
                compose.onAllNodes(
                    SemanticsMatcher.keyIsDefined(SemanticsProperties.Text) or
                        SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription),
                    useUnmergedTree = true,
                ).fetchSemanticsNodes().flatMap { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                        node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                }

            val mgWord = Regex("\\bMG\\b")
            val activeStrings = visibleAndSpokenStrings()
            assertTrue(activeStrings.any { it.contains("Packets and logs") })
            assertEquals(
                "Mounted diagnostics views must expose zero banned KS-09 MG tokens",
                emptyList<String>(),
                activeStrings.filter { mgWord.containsMatchIn(it) },
            )

            // 2. Negative control: switch to an unknown/disconnected strap family; UI reports Not measured / unmeasured state
            //    without repeating prior family metadata or exposing internal MG tokens.
            vm.ble.assembly.projection._state.value = vm.ble.state.value.copy(
                connected = false,
                bonded = false,
                encryptedBond = false,
                whoop5Detected = false,
                strapFirmware = null,
                statusNote = null,
            )
            connectedPhase = false
            compose.waitForIdle()

            val unknownStrings = visibleAndSpokenStrings()
            assertTrue(unknownStrings.any { it == "Not measured" })
            assertFalse(unknownStrings.any { it.contains("50.40.1.0") })
            assertEquals(emptyList<String>(), unknownStrings.filter { mgWord.containsMatchIn(it) })
        } finally {
            store.clear()
            app.onTerminate()
        }
    }

    @Test
    fun trendsWindowContextPreservesExact21dAnd90dWithoutRounding21dTo30d() {
        assertEquals(21L, SpacetimeTrendWindow.D21.chartRange.days)
        assertEquals(90L, SpacetimeTrendWindow.D90.chartRange.days)

        val openedExact = ArrayList<Pair<GooseMetricKey, SpacetimeTrendWindow>>()
        val openedLegacy = ArrayList<Pair<GooseMetricKey, GooseChartRange>>()
        openTrendsMetric(
            metric = GooseMetricKey.Hrv,
            window = SpacetimeTrendWindow.D21,
            onOpenMetricWindow = { m, w -> openedExact += m to w },
            onOpenMetric = { m, r -> openedLegacy += m to r },
        )
        openTrendsMetric(
            metric = GooseMetricKey.Hrv,
            window = SpacetimeTrendWindow.D90,
            onOpenMetricWindow = { m, w -> openedExact += m to w },
            onOpenMetric = { m, r -> openedLegacy += m to r },
        )
        assertEquals(listOf(GooseMetricKey.Hrv to SpacetimeTrendWindow.D21, GooseMetricKey.Hrv to SpacetimeTrendWindow.D90), openedExact)
        assertEquals(listOf(21, 90), openedExact.map { it.second.days })
        assertTrue("exact window handler must bypass legacy 30d rounding", openedLegacy.isEmpty())
    }
}

/** Both read APIs and the timed-sample RPC describe the same two sleeps in the host zone.
 * Their onsets differ by an hour on the clock, so copying the primary wall hour is observable. */
private object LiveRrFixture {
    private val zone = ZoneId.systemDefault()
    private val day = LocalDate.of(2026, 12, 22)
    val clock = GooseSessionClocks.fixed(day.atTime(12, 0).atZone(zone).toInstant(), zone)

    private fun night(wake: LocalDate, bedtime: Int): CoreRead.Night {
        val start = wake.minusDays(1).atTime(bedtime, 0).atZone(zone).toEpochSecond()
        val end = start + 9 * 3_600L
        return CoreRead.Night(start, end, null, null, null, false,
            listOf(CoreRead.Night.Stage("light", start, end)), dayIso = wake.toString())
    }

    val current = night(day, 23)
    val prior = night(day.minusDays(1), 22)
    val nights = listOf(prior, current)
    val firstHour = day.atTime(2, 0).atZone(zone).toEpochSecond()
    val priorHour = day.minusDays(1).atTime(1, 0).atZone(zone).toEpochSecond()
    val primaryStarts = listOf(firstHour, firstHour + 3_600L)
    val priorStarts = listOf(priorHour, priorHour + 3_600L)

    // One minute per window, retaining both 500 ms intervals with the same second stamp.
    val beats = buildList<Pair<Long, Int>> {
        for (start in priorStarts) repeat(120) { add(start + it / 2 to 500) }
        for (start in primaryStarts) repeat(60) { add(start + it to 1_000) }
    }
}

@Implements(CoreRead::class, isInAndroidSdk = false)
class RrPlaybackNativeReadShadow {
    @Implementation
    fun nightOfDay(day: String): CoreRead.NightOfDay {
        val before = LocalDate.parse(day).minusDays(1).toString()
        return CoreRead.NightOfDay(
            LiveRrFixture.nights.singleOrNull { it.dayIso == day },
            LiveRrFixture.nights.singleOrNull { it.dayIso == before },
        )
    }

    // CoreRead.nightsChecked includes both onset endpoints. The presenter rejects
    // the current night by end time before asking for the earlier night's beats.
    @Implementation
    fun nights(from: Long, to: Long): List<CoreRead.Night> =
        LiveRrFixture.nights.filter { it.startTs in from..to }
}
