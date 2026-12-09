package com.noop.ui.goose


import com.noop.ui.trends.GooseMetricKey
import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.lazy.LazyListState
import com.noop.ui.designsystem.GooseMajorChartReadout
import com.noop.ui.designsystem.GoosePlotHeight
import com.noop.ui.designsystem.GooseScrubbableChart
import com.noop.ui.designsystem.rememberGooseScrubState
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.trends.TRENDS_MAJOR_TAG
import com.noop.ui.trends.TrendsDoor
import com.noop.ui.trends.TrendsRowView
import com.noop.ui.trends.TrendsTabContent
import com.noop.ui.trends.trendsFigureCells
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate

/**
 * The Trends tab, rendered at 1500 px by density 280 (411 x 857 dp): one major at about three fifths of the first
 * screen, nothing ellipsized above the fold at font scale 1.0 and 1.3, no text under 12 sp, all 14 metrics as rows
 * with their sparklines and no "Other metrics" closet, a page of at most 2.6 screens (the multi-domain hub's limit),
 * and every clickable node at least 48 dp.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp-280dpi")
class TrendsPageLayoutTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val day = LocalDate.of(2026, 12, 5)
    private val values = listOf(31.0, 52.0, 44.0, 38.0, 41.0, 58.0, 64.0)

    private val series = GooseChartSeries(
        datasetKey = DatasetKey("core", "charge", "7d", "UTC", 1L),
        kicker = "CHARGE", title = "", unit = "%",
        markStyle = ChartMarkStyle.BAR, colorRole = GooseChartColorRole.RECOVERY,
        points = values.mapIndexed { i, v ->
            ChartPoint(xKey = "d$i", xFraction = (i + 0.5) / 7.0, day = day.minusDays((6 - i).toLong()), value = v, startFraction = 0.0, endFraction = 0.0)
        },
        secondaryLabel = "HRV", baselineBand = ChartBand(33.0, 55.0, "usual"),
        restSummaryValue = "29 Nov – 5 Dec", restSummaryTag = "",
        restLegendText = "Recovery %, with HRV line",
    )

    private val metrics = GooseMetricKey.trendsSwitcherMetrics
    private val rows = metrics.map { m ->
        TrendsRowView(m, "64%  +23 points vs 7d", Color.Gray, onChart = m == GooseMetricKey.Charge, onOpen = { opened += m }, sparkValues = values)
    }
    private val opened = ArrayList<GooseMetricKey>()
    private val picked = ArrayList<GooseMetricKey>()

    private fun show(fontScale: Float, state: LazyListState? = null) {
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, fontScale)) {
                GooseTheme {
                    Column(Modifier.fillMaxSize()) {
                        Spacer(Modifier.height(GooseHeader.Height))
                        val scrubHolder = rememberGooseScrubState(series.datasetKey)
                        TrendsTabContent(
                            listState = state ?: rememberLazyListState(),
                            metricKicker = GooseGlossary.RECOVERY, headline = "46%", headlineUnit = "avg", windowCaption = "This week",
                            isZoomed = false, onReset = {}, onSelectMetric = { picked += it },
                            ranges = GooseChartRange.entries.toList(), selectedRange = GooseChartRange.D7, onSelectRange = {},
                            chart = { modifier ->
                                GooseScrubbableChart(
                                    series = series, modifier = modifier, scrubHolder = scrubHolder,
                                    showReadout = false, showRangeStrip = false, expandToFillParent = true,
                                    plotHeight = GoosePlotHeight.Standard,
                                )
                            },
                            chartReadout = { GooseMajorChartReadout(series = series, scrubHolder = scrubHolder) },
                            figures = trendsFigureCells(GooseMetricKey.Charge, series, com.noop.prefs.UnitSystem.METRIC, com.noop.prefs.TemperatureUnit.CELSIUS),
                            rows = rows,
                            more = listOf(TrendsDoor("Health Monitor", "4 of 5 in range", onClick = {}), TrendsDoor("Daily Journal", "12 of 30 days", onClick = {}), TrendsDoor("Bloodwork Vault", null, onClick = {})),
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun textNodesAboveTheFold(density: Float) =
        compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult))
            .fetchSemanticsNodes().filter { it.boundsInRoot.top / density < 857f - 96f }

    private fun layoutOf(node: androidx.compose.ui.semantics.SemanticsNode): TextLayoutResult {
        val out = ArrayList<TextLayoutResult>()
        node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(out)
        return out.first()
    }

    private fun checkTheFirstScreen(scale: Float) {
        show(scale)
        val density = compose.activity.resources.displayMetrics.density
        val major = compose.onNodeWithTag(TRENDS_MAJOR_TAG).fetchSemanticsNode().boundsInRoot
        val share = major.height / density / 857f
        println("TRENDS major at font scale $scale: ${major.height / density} dp = $share of 857 dp, top ${major.top / density} dp")
        assertTrue("major is 0.55 to 0.65 of the first screen at scale $scale, was $share", share in 0.55f..0.65f)
        for (node in textNodesAboveTheFold(density)) {
            val layout = layoutOf(node)
            val text = node.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }
            assertTrue("'$text' is ellipsized at scale $scale", (0 until layout.lineCount).none { layout.isLineEllipsized(it) })
            val sp = layout.layoutInput.style.fontSize.value
            assertTrue("'$text' is $sp sp, under 12", sp >= 12f)
        }
    }

    @Test
    fun theChartIsTheMajorAtAboutThreeFifthsAndNothingAboveTheFoldTruncatesAtScale1() = checkTheFirstScreen(1.0f)

    @Test
    fun theChartIsTheMajorAtAboutThreeFifthsAndNothingAboveTheFoldTruncatesAtScale1Point3() = checkTheFirstScreen(1.3f)

    @Test
    fun allFourteenMetricsAreRowsWithSparklinesAndNothingHidesBehindOtherMetrics() {
        show(1.0f)
        assertEquals(14, metrics.size)
        // Four groups; the one that holds Strain and Stress is labelled "Load".
        assertEquals(listOf("Recovery", "Sleep", "Load", "Vitals"), metrics.map { it.group.label }.distinct())
        val list = compose.onNode(androidx.compose.ui.test.hasScrollToNodeAction())
        for (m in metrics) {
            list.performScrollToNode(hasText(m.shortLabel))
            val row = compose.onNode(hasText(m.shortLabel) and hasClickAction()).fetchSemanticsNode().boundsInRoot
            // The sparkline sits inside the clickable row, so it is read from the unmerged tree.
            val sparks = compose.onAllNodes(hasTestTag(GOOSE_SPARKLINE_TAG), useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot }
            assertTrue("${m.shortLabel} has no sparkline on its row", sparks.any { it.center.y in row.top..row.bottom })
            assertEquals("Other metrics", 0, compose.onAllNodes(hasText("Other metrics", substring = true)).fetchSemanticsNodes().size)
            assertEquals("Metric ›", 0, compose.onAllNodes(hasText("Metric ›")).fetchSemanticsNodes().size)
        }
    }

    @Test
    fun aRowPutsItsMetricOnTheChartAndTheActiveRowOrAnyChevronOpensItsHistory() {
        show(1.0f)
        compose.onNode(androidx.compose.ui.test.hasScrollToNodeAction()).performScrollToNode(hasText("HRV"))
        compose.onNode(hasText("HRV") and hasClickAction()).performClick()
        assertEquals(listOf(GooseMetricKey.Hrv), picked)
        assertTrue(opened.isEmpty())
        compose.onNode(hasContentDescription("Open HRV")).performClick()
        compose.onNode(hasText(GooseGlossary.RECOVERY) and hasClickAction()).performClick()
        assertEquals(listOf(GooseMetricKey.Hrv, GooseMetricKey.Charge), opened)
        assertEquals(listOf(GooseMetricKey.Hrv), picked)
    }

    @Test
    fun theTabIsAtMostTwoPointSixScreensAndEveryTapTargetIs48Dp() {
        val state = LazyListState()
        show(1.0f, state)
        val density = compose.activity.resources.displayMetrics.density
        compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().forEach {
            // A row cut by the bottom of the screen reports its visible part; only whole nodes are measured.
            if (it.boundsInRoot.bottom >= 857f * density - 1f) return@forEach
            val w = it.boundsInRoot.width / density
            val h = it.boundsInRoot.height / density
            assertTrue("clickable node is ${w} x ${h} dp, under 48: ${it.config}", w >= 47.9f && h >= 47.9f)
        }
        var range = 0f
        compose.runOnIdle {
            runBlocking {
                while (true) {
                    val consumed = state.scrollBy(500f)
                    if (consumed == 0f) break
                    range += consumed
                }
            }
        }
        val screens = (range / density + 857f) / 857f
        println("TRENDS scroll range ${range / density} dp = ${range / density / 857f} viewports; whole page $screens screens of 857 dp")
        assertTrue("the whole page is at most 2.6 screens, was $screens", range / density + 857f <= 2.6f * 857f)
    }
}
