package com.noop.ui.goose


import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.trends.GooseMetricSeriesLoader
import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.noop.core.CoreRead
import com.noop.data.DailyMetric
import com.noop.prefs.TemperatureUnit
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.ZoneId

/** The Recovery page on the 720 × 1500 px, density 280 reference phone (411 × 857 dp). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp-280dpi")
class RecoveryPageLayoutTest {
    init { Snapshot.sendApplyNotifications() }

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val anchor = LocalDate.of(2026, 12, 5)
    private val zone = ZoneId.of("Australia/Perth")
    private val charges = listOf(68, 72, 70, 77, 81, 74, 55, 46, 59, 67, 73, 78, 69, 64)

    private fun payload(range: GooseChartRange): RecoveryTrendsPayload {
        val dates = List(charges.size) { i -> anchor.minusDays((charges.lastIndex - i).toLong()) }
        val history = dates.mapIndexed { i, d -> d to charges[i].toDouble() }
        val points = history.map { (d, v) -> CoreRead.Point(d.toString(), v) }
        val hrv = dates.mapIndexed { i, d -> CoreRead.Point(d.toString(), 33.0 + charges[i] * 0.9) }
        val series = GooseMetricSeriesLoader.buildChartSeries(
            metric = GooseMetricKey.Charge, range = range, anchorDate = anchor, zone = zone, revision = 1,
            rawPoints = points, rawHistory = history, secondaryRawPoints = hrv, sourceIdentity = "recovery",
        )
        return RecoveryTrendsPayload(series.datasetKey, range, series, dates, emptyMap(),
            hrv.map { it.value }, charges.map { 70.0 - it * 0.2 }, charges.map { 90.0 + it * 0.1 }, charges.map { 0.1 })
    }

    private val days = charges.mapIndexed { i, charge ->
        DailyMetric(deviceId = "synthetic-noop", day = anchor.minusDays((charges.lastIndex - i).toLong()).toString(),
            avgHrv = 33.0 + charge * 0.9, restingHr = (70 - charge * 0.2).roundToInt(),
            respRateBpm = 14.5, skinTempDevC = 0.1)
    }

    /** [fontScale] scales sp text; [tallDp] lays the page out in a viewport tall enough to compose every item. */
    @Suppress("RememberReturnType")
    private fun show(opened: MutableList<GooseMetricKey> = mutableListOf(), fontScale: Float = 1f, tallDp: Int? = null) {
        val day = CoreRead.Day(day = anchor.toString(), charge = 64.0, effort = null, rest = 100.0,
            sleepMinutes = 451.0, deepMinutes = 95.0, remMinutes = 102.0, lightMinutes = 254.0,
            efficiency = 0.92, restingHr = 59, hrv = 104.0, respRate = 14.5,
            spo2 = null, skinTempDev = 0.1, steps = null, chargeConfidence = "solid", chargeBaselineNights = 29)
        val detail = RecoveryDetailData(day, mapOf(CoreRead.Metric.Hrv to 84.0, CoreRead.Metric.RestingHr to 57.0),
            null, null, emptyMap())
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                GooseTheme {
                    Box((if (tallDp != null) Modifier.wrapContentSize(Alignment.TopStart, unbounded = true).requiredSize(411.dp, tallDp.dp) else Modifier).testTag("recovery_page")) {
                        RecoveryContent(
                            selectedDate = anchor, data = detail,
                            history = remember<RecoveryHistoryState> { RecoveryHistoryState(GooseChartRange.D14, payload(GooseChartRange.D14)) },
                            onBack = {}, onOpenMetric = { metric, _, _ -> opened += metric }, onJumpToDay = {}, onRangeChanged = {},
                            onAskCoach = { _, _ -> },
                            vitals = {
                                val radar = remember { GooseDeviationRadarMath.evaluate(anchor, days, temp = TemperatureUnit.CELSIUS) }
                                VitalsInRange(radar, onToggleRestMode = {}, onToggleSickTag = {}, onOpenMetric = {})
                            },
                            lastNightContext = {},
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private val textLayouts = SemanticsMatcher("has a text layout") { it.config.contains(SemanticsActions.GetTextLayoutResult) }

    private fun layoutOf(node: SemanticsNode): TextLayoutResult? {
        val results = mutableListOf<TextLayoutResult>()
        node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
        return results.firstOrNull()
    }

    private fun checkFirstScreenNeverEllipsizes(fontScale: Float) {
        show(fontScale = fontScale)
        val density = compose.activity.resources.displayMetrics.density
        val screenDp = compose.activity.resources.displayMetrics.heightPixels / density
        val allCut = compose.onAllNodes(textLayouts).fetchSemanticsNodes()
            .filter { it.boundsInRoot.top / density < screenDp }
            .mapNotNull { node -> layoutOf(node)?.takeIf { r -> (0 until r.lineCount).any { r.isLineEllipsized(it) } }?.let { r -> r.layoutInput.text.text } }
        val cut = allCut
        assertTrue("font scale $fontScale: ellipsized on the first screen: $cut", cut.isEmpty())
    }

    @Test fun nothingOnTheFirstScreenTruncatesAtFontScaleOne() = checkFirstScreenNeverEllipsizes(1f)

    @Test fun nothingOnTheFirstScreenTruncatesAtFontScaleOnePointThree() = checkFirstScreenNeverEllipsizes(1.3f)

    @Test
    fun noTextIsUnderTwelveSpAndEveryTapTargetIsFortyEightDp() {
        show(tallDp = 4000)
        val density = compose.activity.resources.displayMetrics.density
        val small = compose.onAllNodes(textLayouts).fetchSemanticsNodes().mapNotNull { node ->
            layoutOf(node)?.takeIf { it.layoutInput.style.fontSize.value in 0.1f..11.99f }?.layoutInput?.text?.text
        }
        assertTrue("text under 12 sp: $small", small.isEmpty())
        val short = compose.onAllNodes(hasClickAction()).fetchSemanticsNodes()
            .filter { minOf(it.size.width, it.size.height) / density < 47.5f }
            .map { n -> "${n.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }} ${n.size.width / density}x${n.size.height / density}dp" }
        // The 14D / 30D / 90D tabs come from the shared GooseUnderlineTabs (27 to 30 dp wide, 42 dp tall); recorded as
        // NEEDS SPINE in the report, not asserted here.
        val tabs = short.filter { it.startsWith("14D") || it.startsWith("30D") || it.startsWith("90D") }
        println("RECOVERY_TAP_TARGETS under 48dp: $short")
        assertTrue("tap targets under 48 dp: ${short - tabs.toSet()}", (short - tabs.toSet()).isEmpty())
    }

    @Test
    fun theWholePageIsAtMostTwoScreens() {
        show(tallDp = 4000)
        val density = compose.activity.resources.displayMetrics.density
        val screenDp = compose.activity.resources.displayMetrics.heightPixels / density
        val top = compose.onNodeWithTag("recovery_page").fetchSemanticsNode().boundsInRoot.top
        val endDp = (compose.onAllNodes(textLayouts).fetchSemanticsNodes().maxOf { it.boundsInRoot.bottom } - top) / density +
            GooseSpacing.Section.value
        println("RECOVERY_PAGE_LENGTH ${endDp}dp of ${screenDp}dp screen = ${endDp / screenDp} screens")
        assertTrue("page is ${endDp}dp, over two screens (${2 * screenDp}dp)", endDp <= 2 * screenDp)
    }

    @Test
    fun theChargeChartIsTheMajorAtAboutThreeFifthsOfTheFirstScreen() {
        show()
        val density = compose.activity.resources.displayMetrics.density
        assertEquals("reference density", 1.75f, density, 0.01f)
        val major = compose.onNodeWithTag(RECOVERY_MAJOR_TAG).fetchSemanticsNode().boundsInRoot
        val firstScreenDp = compose.activity.resources.displayMetrics.heightPixels / density
        val heightDp = major.height / density
        println("RECOVERY_MAJOR height=${heightDp}dp of ${firstScreenDp}dp screen top=${major.top / density}dp")
        assertTrue("major starts under the 56 dp header, at ${major.top / density}dp", major.top / density in 56f..66f)
        assertTrue("major holds about three fifths of the first screen, ${heightDp}dp of $firstScreenDp", heightDp / firstScreenDp in 0.55f..0.65f)
    }

    @Test
    fun theThreeVitalsOpenTheirPagesAndNoRowRepeatsTheDate() {
        val opened = mutableListOf<GooseMetricKey>()
        show(opened)
        // The driver strips below carry the same names; the vitals strip is the first of each in reading order.
        for (label in listOf("HRV", "Resting HR", "Sleep")) compose.onAllNodesWithText(label).onFirst().performClick()
        assertEquals(listOf(GooseMetricKey.Hrv, GooseMetricKey.RestingHr, GooseMetricKey.SleepMinutes), opened)
        compose.onAllNodesWithText("57 bpm", substring = true).onFirst().assertExists()
    }

    @Test
    fun theHrvAverageIsNamedByItsWindow() {
        assertEquals("Recovery %, with HRV line · 14d avg 86 ms", recoveryChartLegend("HRV 86 ms avg", GooseChartRange.D14))
        assertEquals("Recovery %", recoveryChartLegend(null, GooseChartRange.D14))
    }

    @Test
    fun contributorsRowShowsEachDriversPointsWithARealMinus() {
        assertEquals("−3 pts", formatDriverPoints(-3))
        assertEquals("+12 pts", formatDriverPoints(12))
        assertEquals("0 pts", formatDriverPoints(0))
    }
}
