package com.noop.ui.goose

import com.noop.domain.GooseChartRange
import com.noop.data.GoldenSnapshotContract
import com.noop.ui.cutsText
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.rememberGooseDateFormats
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.trends.AlignedNightsInstrument
import com.noop.ui.trends.AlignedNightPlot
import com.noop.ui.designsystem.goosePlotProjection
import com.noop.ui.trends.BloodworkExposureInstrument
import com.noop.ui.trends.BloodworkReading
import com.noop.ui.trends.ExposurePhysiologyInstrument
import com.noop.ui.trends.MatchedNightsInstrument
import com.noop.ui.trends.MatchedNightsReading
import com.noop.ui.trends.ProgramRollupReading
import com.noop.ui.trends.ProgramRollupsInstrument
import com.noop.ui.trends.ExposurePhysiologyModel
import com.noop.ui.trends.TrendsHistory
import com.noop.ui.trends.AlignedNightsReading
import com.noop.ui.trends.DOOR3_ALIGNED_TAG
import com.noop.ui.trends.DOOR3_INSTRUMENT_TAG
import com.noop.ui.trends.TRENDS_WINDOW_SWITCH_TAG
import com.noop.ui.designsystem.GOOSE_COMPACT_SWITCH_SEGMENT_TAG
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.LegibleInk
import java.io.File


import com.noop.ui.trends.GooseMetricKey
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.lazy.LazyListState
import com.noop.ui.designsystem.GOOSE_SPARKLINE_TAG
import com.noop.ui.glossary.GooseGlossary
import com.noop.ui.trends.TRENDS_MAJOR_TAG
import com.noop.ui.trends.TrendsDoor
import com.noop.ui.trends.TrendsNightDays
import com.noop.ui.trends.TrendsRowView
import com.noop.ui.trends.TrendsTabContent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.roundToInt

/**
 * The Trends tab, rendered at 1500 px by density 280 (411 x 857 dp), mounted as production mounts it: the exposure and
 * physiology instrument as the major, the four instruments under it, then all 14 metrics as rows with their sparklines
 * and no "Other metrics" closet. Nothing above the fold is ellipsized at font scale 1.0 or 1.3, no text is under 12 sp,
 * the page does not grow past its recorded length, and every clickable node is at least 48 dp.
 *
 * The first-screen bound: from 5 Dec (`37073643b`) it kept a one-chart major at about three fifths of the first screen,
 * so the metric rows began above the fold. Since 16 Dec (`a6029ec0e`, `6ea45373b` on 18 Dec) the major is the exposure
 * and physiology instrument on both phones; the bound now guards that the whole instrument fits the first screen.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp-280dpi")
class TrendsPageLayoutTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val values = listOf(31.0, 52.0, 44.0, 38.0, 41.0, 58.0, 64.0)

    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir.parentFile != null && !File(dir, "spec/golden-snapshots").isDirectory) dir = dir.parentFile
        return dir
    }

    /**
     * The major exactly as the production Trends tab fills it (`TrendsExplorerCoreContent`): no chart, no figures, no
     * range pills, and the Exposure × physiology instrument in the instrument slot, over a golden 21-day window.
     */
    private val golden = GoldenSnapshotContract.decode(File(repoRoot(), "spec/golden-snapshots/05_late_night_0215_log.json").readText())
    private val history = TrendsHistory.fromGolden(golden)
    private val model = ExposurePhysiologyModel.fromGolden(golden.trends, 21, history.compounds, history.calibration.isCalibrated)

    private val compound = history.compounds.firstOrNull()
    private val matched = MatchedNightsReading(model, compound, history.calibration, TrendsNightDays(emptySet(), emptySet()))
    private val rollups = history.programRollups.map(::ProgramRollupReading)
    private val bloodwork = history.biomarkerDeltas.map { BloodworkReading(it, history) }

    private val metrics = GooseMetricKey.trendsSwitcherMetrics
    private val rowValue = "64%  +23 points vs 7d"
    private val rows = metrics.map { m ->
        TrendsRowView(m, rowValue, Color.Gray, onChart = m == GooseMetricKey.Charge, onOpen = { opened += m }, sparkValues = values)
    }

    /** A metric row (its label and its value): the instruments above it print the same metric names on their own rows. */
    private fun metricRow(label: String) = hasText(label) and hasText(rowValue)
    private val opened = ArrayList<GooseMetricKey>()
    /** The tokens the page was drawn with, read inside the theme. */
    private var inks: GooseTokens? = null
    private val picked = ArrayList<GooseMetricKey>()

    private fun show(fontScale: Float, state: LazyListState? = null) {
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, fontScale)) {
                GooseTheme {
                    inks = GooseTheme.tokens
                    Column(Modifier.fillMaxSize()) {
                        Spacer(Modifier.height(56.dp))
                        val dates = rememberGooseDateFormats()
                        TrendsTabContent(
                            listState = state ?: rememberLazyListState(),
                            metricKicker = "", headline = "", headlineUnit = null, windowCaption = "",
                            isZoomed = false, onReset = {}, onSelectMetric = { picked += it },
                            ranges = emptyList(), selectedRange = GooseChartRange.D30, onSelectRange = {},
                            chart = {},
                            figures = emptyList(),
                            instrument = {
                                ExposurePhysiologyInstrument(
                                    model = model, dates = dates, onSelectWindow = {},
                                    shiftNote = null, onOpenShift = {}, onOpenDeltas = {},
                                )
                            },
                            // The four instruments under the major, as TrendsExplorerCoreContent passes them.
                            belowMajor = {
                                Column(
                                    Modifier.fillMaxWidth().padding(start = GooseSpacing.PageEdge, end = GooseSpacing.PageEdge, top = GooseSpacing.S8),
                                    verticalArrangement = Arrangement.spacedBy(GooseSpacing.S24),
                                ) {
                                    AlignedNightsInstrument(history = history, selected = compound, onSelect = {}, dates = dates, onOpenHeartRateTiming = {})
                                    MatchedNightsInstrument(matched)
                                    ProgramRollupsInstrument(rollups, dates)
                                    BloodworkExposureInstrument(bloodwork, dates, onOpenVault = {})
                                }
                            },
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

    /** The words on a laid-out text's last line. */
    private fun lastLineWords(layout: TextLayoutResult): List<String> {
        val last = layout.lineCount - 1
        return layout.layoutInput.text.text.substring(layout.getLineStart(last), layout.getLineEnd(last)).trim().split(' ').filter { it.isNotBlank() }
    }

    /**
     * At font scale 1.0 the whole major fits the first screen: a share of 0.30 to 0.85. Golden 05, 21 days, at 411 dp
     * (widths from the repo's `inter.ttf` at its default optical size, kerning ignored):
     * - the composite: rail 18 + exposure (16 + 64) + five physiology lanes 5 × (16 + 48) + five 6 dp gaps + ruler 30
     *   = 478 dp (SpO2 collapses: the golden has no SpO2 lane);
     * - the title row: the window switch is 4 + 48 + 48 + 4 = 104 dp wide (`21d` 19.8 dp and `90d` 22.7 dp in Coordinate,
     *   each under the 48 dp target) and 48 dp tall; the title `Exposure × physiology · last 21 days` in CardTitle
     *   semibold is 262.6 dp against the 355 − 8 − 104 = 243 dp it is left, so it takes two 20 dp lines (40 < 48);
     * - its surface: padding 12 + title row 48 + 8 + two-line caption 32 + 8 + 478 + 8 + collapse note 16 + 12 = 622 dp;
     * - the column: 622 + 12 + the legend row 48 (the chips, then `7d deltas`, 94.9 dp, at its end) = 682 dp = 0.80 of
     *   857. (Before the switch moved into the card: window pill 56 + 12 + 591 + 12 + legend 48 + 12 + deltas 48 = 779.)
     * At 1.3 the text grows: what is guaranteed there is that the composite itself, down to its ruler, is above the fold.
     * The switch is 4 + 49.7 + 53.5 + 4 = 111.3 dp, the title 341.4 dp in 235.7 dp: two 26 dp lines. The composite's
     * bottom sits at about 56 (top bar) + 4 + 12 + title row 52 + 8 + hint slot 41.6 + 8 + composite 482.8 = 664 dp,
     * against 857 (it was 703 with the pill row above the card). The caption slot reserves only the resting hint's height
     * (0 dp blank space at rest), while multi-line scrub readouts float as an overlay so a scrub never moves the plot.
     */
    private fun checkTheFirstScreen(scale: Float) {
        show(scale)
        val density = compose.activity.resources.displayMetrics.density
        val major = compose.onNodeWithTag(TRENDS_MAJOR_TAG).getUnclippedBoundsInRoot()
        val share = (major.bottom - major.top).value / 857f
        println("TRENDS major at font scale $scale: ${(major.bottom - major.top).value} dp = $share of 857 dp, top ${major.top.value} dp")
        if (scale == 1.0f) {
            assertTrue("the major is 0.30 to 0.85 of the first screen at scale 1.0, was $share", share in 0.30f..0.85f)
        } else {
            val plot = compose.onNodeWithContentDescription("Exposure and physiology, last 21 days", useUnmergedTree = true).getUnclippedBoundsInRoot()
            println("TRENDS composite at font scale $scale ends at ${plot.bottom.value} dp of 857")
            assertTrue("the composite ends above the fold at scale $scale, at ${plot.bottom.value} dp", plot.bottom.value <= 857f)
        }
        for (node in textNodesAboveTheFold(density)) {
            val layout = layoutOf(node)
            val text = node.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }
            assertTrue("'$text' is ellipsized at scale $scale", (0 until layout.lineCount).none { layout.isLineEllipsized(it) })
            val sp = layout.layoutInput.style.fontSize.value
            assertTrue("'$text' is $sp sp, under 12", sp >= 12f)
        }
    }

    @Test
    fun theWholeInstrumentIsTheMajorOnTheFirstScreenAndNothingAboveTheFoldTruncatesAtScale1() = checkTheFirstScreen(1.0f)

    @Test
    fun theCompositeEndsAboveTheFoldAndNothingAboveTheFoldTruncatesAtScale1Point3() = checkTheFirstScreen(1.3f)

    @Test
    fun allFourteenMetricsAreRowsWithSparklinesAndNothingHidesBehindOtherMetrics() {
        show(1.0f)
        assertEquals(14, metrics.size)
        // Four groups; the one that holds Strain and Stress is labelled "Load".
        assertEquals(listOf("Recovery", "Sleep", "Load", "Vitals"), metrics.map { it.group.label }.distinct())
        val list = compose.onNode(androidx.compose.ui.test.hasScrollToNodeAction())
        for (m in metrics) {
            list.performScrollToNode(metricRow(m.shortLabel))
            val row = compose.onNode(metricRow(m.shortLabel) and hasClickAction()).fetchSemanticsNode().boundsInRoot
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
        compose.onNode(androidx.compose.ui.test.hasScrollToNodeAction()).performScrollToNode(metricRow("HRV"))
        compose.onNode(metricRow("HRV") and hasClickAction()).performClick()
        assertEquals(listOf(GooseMetricKey.Hrv), picked)
        assertTrue(opened.isEmpty())
        compose.onNode(hasContentDescription("Open HRV")).performClick()
        compose.onNode(metricRow(GooseGlossary.RECOVERY) and hasClickAction()).performClick()
        assertEquals(listOf(GooseMetricKey.Hrv, GooseMetricKey.Charge), opened)
        assertEquals(listOf(GooseMetricKey.Hrv), picked)
    }

    /**
     * The window switch is in the card's title row and `7d deltas` at the end of the compound chips' row: neither control
     * has a row of its own above or below the card. Fails on the old layout, where a full-width pill row stood above the
     * card (its `21d` had no switch around it and the title sat under it) and `7d deltas` had its own row under the chips.
     */
    @Test
    fun theWindowSwitchSitsInTheCardTitleRowAndTheDeltasShareTheLegendRow() {
        show(1.0f)
        val instrument = compose.onNodeWithTag(DOOR3_INSTRUMENT_TAG).getUnclippedBoundsInRoot()
        val switch = compose.onNodeWithTag(TRENDS_WINDOW_SWITCH_TAG, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val title = compose.onNodeWithText("Exposure × physiology · last 21 days", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val plot = compose.onNodeWithContentDescription("Exposure and physiology, last 21 days", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue("the switch starts inside the instrument (${switch.top} vs ${instrument.top})", switch.top >= instrument.top)
        val titleMiddle = (title.top + title.bottom) / 2
        assertTrue("the title ($titleMiddle) is on the switch's row (${switch.top}..${switch.bottom})", titleMiddle in switch.top..switch.bottom)
        assertTrue("the title ends before the switch (${title.right} vs ${switch.left})", title.right <= switch.left)
        // Balanced breaking: greedy wrapping in the 243 dp left here leaves `days` alone on the second line.
        val titleLayout = layoutOf(compose.onNodeWithText("Exposure × physiology · last 21 days", useUnmergedTree = true).fetchSemanticsNode())
        assertTrue("the title's last line is one word: ${lastLineWords(titleLayout)}", lastLineWords(titleLayout).size >= 2)
        assertTrue("the switch is above the plot (${switch.bottom} vs ${plot.top})", switch.bottom <= plot.top)
        // One `21d` on the page, and it is the switch's.
        assertEquals(1, compose.onAllNodes(hasText("21d")).fetchSemanticsNodes().size)
        compose.onNode(hasText("21d") and hasAnyAncestor(hasTestTag(TRENDS_WINDOW_SWITCH_TAG))).assertExists()
        // `7d deltas` is on the chips' row, after the first chip.
        // The hero's chip: Aligned Nights further down the page has its own picker chip for the same compound, under
        // the same tag (gate 2: two nodes tagged `door3_compound_caffeine`). Fails if the hero's chip row loses it.
        val chip = compose.onNode(
            hasTestTag("door3_compound_${model.compounds.first()}") and !hasAnyAncestor(hasTestTag(com.noop.ui.trends.DOOR3_ALIGNED_TAG)),
        ).getUnclippedBoundsInRoot()
        val deltas = compose.onNodeWithText("7d deltas").getUnclippedBoundsInRoot()
        val deltasMiddle = (deltas.top + deltas.bottom) / 2
        assertTrue("7d deltas ($deltasMiddle) is on the chips' row (${chip.top}..${chip.bottom})", deltasMiddle in chip.top..chip.bottom)
        assertTrue("7d deltas comes after the chip (${deltas.left} vs ${chip.right})", deltas.left >= chip.right)
    }

    /**
     * At 360 dp and font scale 1.3 the title wraps beside the whole switch and is never cut: the switch is 111.3 dp, the
     * title 341.4 dp in the 184.7 dp it is left, so three 26 dp lines, balanced (`Exposure ×` / `physiology ·` /
     * `last 21 days`), never a word alone on the last. Fails if the title is ellipsised, or if the switch
     * does not end at the card's inner edge or is squeezed under its two 48 dp targets.
     */
    @Test
    @Config(qualifiers = "w360dp-h800dp-280dpi")
    fun atFontScale1Point3At360TheTitleWrapsBesideTheWholeSwitch() {
        show(1.3f)
        val titleNode = compose.onNodeWithText("Exposure × physiology · last 21 days", useUnmergedTree = true)
        val layout = layoutOf(titleNode.fetchSemanticsNode())
        assertTrue("the title is ellipsized", (0 until layout.lineCount).none { layout.isLineEllipsized(it) })
        assertTrue("the title takes ${layout.lineCount} lines, over 3", layout.lineCount <= 3)
        // Balanced breaking: greedy wrapping in 184.7 dp gives `Exposure ×` / `physiology · last 21` / `days`.
        assertTrue("the title's last line is one word: ${lastLineWords(layout)}", lastLineWords(layout).size >= 2)
        val title = titleNode.getUnclippedBoundsInRoot()
        val instrument = compose.onNodeWithTag(DOOR3_INSTRUMENT_TAG).getUnclippedBoundsInRoot()
        val switch = compose.onNodeWithTag(TRENDS_WINDOW_SWITCH_TAG, useUnmergedTree = true).getUnclippedBoundsInRoot()
        // The instrument's bounds are inside its page-edge padding; the card adds 12 dp, and the switch ends the title row.
        val inner = instrument.right - GooseSpacing.S12
        assertTrue("the switch ends at the card's inner edge (${switch.right} vs $inner)", (switch.right - inner).value in -0.5f..0.5f)
        assertTrue("the title ends before the switch (${title.right} vs ${switch.left})", title.right <= switch.left)
        for (days in listOf(21, 90)) {
            val segment = compose.onNodeWithTag("$GOOSE_COMPACT_SWITCH_SEGMENT_TAG.door3_window_$days", useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertTrue("the ${days}d segment is inside the switch", segment.left >= switch.left && segment.right <= switch.right)
            assertTrue("the ${days}d segment is ${segment.right - segment.left} wide, under 48", segment.right - segment.left >= 47.9.dp)
        }
    }

    /**
     * A scrub never moves the plot: while a finger reads a day, the title (2 or 3 lines at rest, the day on one) and the
     * caption (the hint, or a day's readings) keep the height of the tallest thing each can show. At 360 dp and 1.3 the
     * scrub is driven day by day across the whole window through the plot's own `Previous time` / `Next time` actions,
     * which move the needle exactly as a held finger does (no release), and the plot's top is read after every step.
     * Fails on a title or caption that takes its own height: the one-line day lifted the plot 30 dp here, and a
     * two-compound day's readings (4 lines against the hint's 2) pushed it 41.6 dp down.
     */
    @Test
    @Config(qualifiers = "w360dp-h800dp-280dpi")
    fun aScrubNeverMovesThePlotAt360AndFontScale1Point3() {
        show(1.3f)
        val plot = compose.onNodeWithContentDescription("Exposure and physiology, last 21 days", useUnmergedTree = true)
        val rest = plot.getUnclippedBoundsInRoot().top
        fun step(label: String) {
            val action = plot.fetchSemanticsNode().config[SemanticsActions.CustomActions].first { it.label == label }
            compose.runOnIdle { action.action() }
            compose.waitForIdle()
            val top = plot.getUnclippedBoundsInRoot().top
            assertTrue("the plot moved from $rest to $top on a scrub", (top - rest).value in -0.5f..0.5f)
        }
        repeat(12) { step("Previous time") }
        // The scrub is live: the resting title has given way to the day.
        assertEquals(0, compose.onAllNodes(hasText("Exposure × physiology · last 21 days")).fetchSemanticsNodes().size)
        repeat(24) { step("Next time") }
    }

    /**
     * Every quiet line (tertiary, secondary or meta ink) drawn under [tag], with the drawn pixels of the row just under its
     * text box. A wash only rises toward a card's foot, so that row is at least as bright as any ground behind the words:
     * for light ink on a dark card it is the worst ground the line meets.
     */
    private fun quietLinesOnTheirGrounds(tag: String): List<Triple<String, Color, List<Color>>> {
        val tokens = requireNotNull(inks)
        val quiet = setOf(tokens.contentTertiary, tokens.contentSecondary, tokens.coreMeta)
        val root = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        compose.runOnIdle { root.draw(Canvas(bitmap)) }
        try {
            val texts = androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult) and hasAnyAncestor(hasTestTag(tag))
            return compose.onAllNodes(texts, useUnmergedTree = true).fetchSemanticsNodes().mapNotNull { node ->
                val ink = layoutOf(node).layoutInput.style.color
                val box = node.boundsInWindow
                val y = box.bottom.roundToInt() + 2
                if (ink !in quiet || y >= bitmap.height) return@mapNotNull null
                val xs = box.left.roundToInt().coerceAtLeast(0) until box.right.roundToInt().coerceAtMost(bitmap.width)
                val text = node.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }.orEmpty()
                Triple(text, ink, xs.map { Color(bitmap.getPixel(it, y)) })
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun assertEveryQuietLineReads(lines: List<Triple<String, Color, List<Color>>>) {
        assertTrue("no quiet line was sampled", lines.isNotEmpty())
        for ((text, ink, grounds) in lines) {
            val worst = grounds.minOf { LegibleInk.contrast(ink, it) }
            assertTrue("'$text' reads $worst:1 on its washed ground, under 4.5", worst >= LegibleInk.MINIMUM_CONTRAST)
        }
    }

    /**
     * The major is the instrument tier with a recovery wash at its foot (the iPhone's card), and its quietest words still
     * read: the collapse note (tertiary ink) sits lowest, where the wash is strongest. The wash's peak is capped by
     * `safeWashOpacity` at 0.193 for this card (it keeps coreTitleTail at 4.51:1), where tertiary ink reads 5.22:1, meta
     * 6.14:1 and secondary 6.51:1, so the note keeps its ink. Fails if the wash brightens past its cap or the note takes a
     * darker ink; and fails on the unwashed slab, whose foot carries no green (green − red = 4 of 255 there; about 16 to
     * 23 under the note with the wash).
     */
    @Test
    fun washedTextKeepsContrast() {
        show(1.0f)
        val tokens = requireNotNull(inks)
        val lines = quietLinesOnTheirGrounds(DOOR3_INSTRUMENT_TAG)
        assertEveryQuietLineReads(lines)
        val note = lines.single { it.first == requireNotNull(model.collapseNote) }
        assertEquals(tokens.contentTertiary, note.second)
        // Wave P1-A moved the directional Slava recovery wash to the upper-right ellipse (77% x 108% at 102%, 0%),
        // matching Doop goose-v03-core21.css; verify the card still carries a real recovery wash at its lit grounds.
        val green = lines.maxOf { (_, _, samples) -> samples.maxOf { ((it.green - it.red) * 255f).roundToInt() } }
        assertTrue("the card carries no recovery wash (green − red $green)", green >= 8)
    }

    @Test
    fun compoundAndComparisonActionsAcceptTouchesAcrossTheirTargets() {
        val actions = mutableListOf<String>()
        compose.setContent {
            GooseTheme {
                ExposurePhysiologyInstrument(
                    model = model, dates = rememberGooseDateFormats(), onSelectWindow = {},
                    onFocusCompound = { actions += requireNotNull(it) },
                    onOpenDeltas = { actions += "week" }, onOpenShift = { actions += "changes" },
                    onOpenLongDeltas = { actions += "month" }, onLevels = { actions += "levels" },
                )
            }
        }
        val chip = compose.onNodeWithTag("door3_compound_" + model.compounds.first())
        chip.performTouchInput { click(center.copy(y = 2f)) }
        compose.onNodeWithText("7d deltas").performTouchInput { click(center) }
        compose.onNodeWithText("Levels against measurements  ›").performTouchInput { click(center) }
        compose.onNodeWithText("Changes and coverage").performTouchInput { click(center) }
        compose.onNodeWithText("30-day changes  ›").performTouchInput { click(center) }
        compose.runOnIdle {
            assertEquals(listOf(model.compounds.first(), "week", "levels", "changes", "month"), actions)
        }
    }

    @Test
    fun alignedTicksFollowTheCurveAndNightZeroAtLargeType() {
        val sample = GoldenSnapshotContract.decode(File(repoRoot(), "spec/golden-snapshots/03_dst_transition_week.json").readText())
        val spec = requireNotNull(AlignedNightsReading(TrendsHistory.fromGolden(sample), "caffeine").plotSpec())
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                GooseTheme {
                    Column(Modifier.width(260.dp)) { AlignedNightPlot(spec) }
                }
            }
        }
        val plot = compose.onNodeWithTag("aligned.plot", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val axis = with(Density(compose.activity.resources.displayMetrics.density, 2f)) { goosePlotProjection(spec.domain, plot.width) }
        val samples = spec.lanes.first().samples
        assertEquals(5, samples.size)
        assertEquals(spec.markers.single().epochMs, samples[2].epochMs)
        val ticks = (-2..2).map { offset ->
            val node = compose.onNodeWithTag("aligned.tick.$offset", useUnmergedTree = true).fetchSemanticsNode()
            val text = layoutOf(node)
            assertEquals(listOf("−2", "−1", "0", "+1", "+2")[offset + 2], text.layoutInput.text.text)
            assertEquals(1, text.lineCount)
            // A one-line paragraph can span the entire constraint even when the glyphs take less room.
            val run = text.getLineRight(0) - text.getLineLeft(0)
            assertTrue("tick $offset run=$run size=${text.size} paragraph=${text.multiParagraph.width}", !text.cutsText())
            val bounds = node.boundsInRoot
            assertEquals("tick $offset clipped horizontally", text.size.width.toFloat(), bounds.width, 1f)
            assertEquals("tick $offset clipped vertically", text.size.height.toFloat(), bounds.height, 1f)
            assertTrue("tick $offset has no drawn width", run > 0f)
            assertTrue("tick $offset overlays the curve", bounds.top >= plot.bottom)
            assertEquals(plot.left + axis.x(samples[offset + 2].epochMs), bounds.center.x, 1f)
            bounds
        }
        assertEquals(plot.center.x, ticks[2].center.x, 1f)
        assertTrue(ticks.zipWithNext().all { (a, b) -> a.right < b.left })
    }

    /**
     * Aligned Nights carries the sleep wash of an active card (0.14, under the cap: coreTitleTail 4.80:1); its quiet lines
     * read at least 4.5:1 on it (tertiary 5.56:1, meta 6.55:1, secondary 6.94:1 at the peak). Fails if the wash brightens
     * past that or a quiet line takes a darker ink.
     */
    @Test
    fun theAlignedNightsWashKeepsItsQuietLinesReadable() {
        compose.setContent {
            GooseTheme {
                inks = GooseTheme.tokens
                val dates = rememberGooseDateFormats()
                // The page's own canvas behind the card, as the Trends screen draws it (the heading sits on it).
                Column(Modifier.fillMaxSize().background(GooseTheme.tokens.surfaceCanvas).padding(horizontal = GooseSpacing.PageEdge)) {
                    AlignedNightsInstrument(history = history, selected = compound, onSelect = {}, dates = dates, onOpenHeartRateTiming = {})
                }
            }
        }
        compose.waitForIdle()
        assertEveryQuietLineReads(quietLinesOnTheirGrounds(DOOR3_ALIGNED_TAG))
    }

    /**
     * The words under the major speak in the iPhone's roles: a slab instrument's heading is the iPhone's `GooseSlabHeader`
     * title, Coordinate in primary ink (12 sp medium on a 16 sp line, was 17 semibold on 21); Aligned Nights' is its
     * LabelMedium (15 sp medium on 21); its `n = …` count is TabularSmall in secondary ink (13 sp medium on 18, was 13
     * semibold primary on 17), Matched Nights' cohorts the same role in primary ink; a metric group's header is
     * TabularSmall (13 on 18, was on 17). Fails on the literal sizes they had, or on SectionHeading (16 semibold on 22).
     */
    @Test
    fun theInstrumentsUnderTheMajorSpeakInTheirRoles() {
        show(1.0f)
        val tokens = requireNotNull(inks)
        val list = compose.onNode(androidx.compose.ui.test.hasScrollToNodeAction())
        fun styleOf(text: String) = layoutOf(compose.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode()).layoutInput.style
        list.performScrollToNode(hasText("Aligned Nights"))
        styleOf("Aligned Nights").let {
            assertEquals(15.sp, it.fontSize)
            assertEquals(21.sp, it.lineHeight)
            assertEquals(FontWeight.Medium, it.fontWeight)
            assertEquals(tokens.contentPrimary, it.color)
        }
        list.performScrollToNode(hasText("Matched Nights"))
        styleOf("Matched Nights").let {
            assertEquals(12.sp, it.fontSize)
            assertEquals(16.sp, it.lineHeight)
            assertEquals(FontWeight.Medium, it.fontWeight)
            assertEquals(tokens.contentPrimary, it.color)
        }
        // Matched Nights' cohorts are TabularSmall in primary ink, as the iPhone prints them (`MatchedNightsCard.swift:98`).
        list.performScrollToNode(hasText(matched.cohortText))
        styleOf(matched.cohortText).let {
            assertEquals(13.sp, it.fontSize)
            assertEquals(18.sp, it.lineHeight)
            assertEquals(tokens.contentPrimary, it.color)
        }
        val count = AlignedNightsReading(history, requireNotNull(compound)).countText
        list.performScrollToNode(hasText(count))
        styleOf(count).let {
            assertEquals(13.sp, it.fontSize)
            assertEquals(18.sp, it.lineHeight)
            assertEquals(FontWeight.Medium, it.fontWeight)
            assertEquals(tokens.contentSecondary, it.color)
        }
        // "Load" (Strain and Stress): the one group label no row or instrument also prints as its own title.
        val group = "Load"
        list.performScrollToNode(hasText(group))
        styleOf(group).let {
            assertEquals(13.sp, it.fontSize)
            assertEquals(18.sp, it.lineHeight)
        }
    }

    /**
     * The page-length limit: from 6 Dec (`1cf7c5e85`) it held the tab to 2.6 screens, a major and the metric rows. Since
     * 16 Dec (`767107d98`) four deep instruments sit under the major; the limit now keeps that page from growing unnoticed.
     */
    @Test
    fun thePageDoesNotGrowPastItsRecordedLengthAndEveryTapTargetIs48Dp() {
        val state = LazyListState()
        show(1.0f, state)
        val density = compose.activity.resources.displayMetrics.density
        compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().forEach {
            // A row cut by the bottom of the screen reports its visible part; only whole nodes are measured.
            if (it.boundsInRoot.bottom >= 857f * density - 1f) return@forEach
            val w = it.boundsInRoot.width / density
            val h = it.boundsInRoot.height / density
            if (w <= 0f || h <= 0f) return@forEach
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
        // The page of record, golden 05 at font scale 1.0, in dp (the scroll range plus the 857 dp screen is the 56 dp
        // top bar plus the list's content):
        // - top bar 56 + list top padding 4;
        // - the major 682: surface 622 (title row 48 beside the window switch, composite 478) + 12 + the legend row 48
        //   (the chips, then `7d deltas` at its end);
        // - under it, top padding 8, then four instruments 24 apart (72):
        //   Aligned Nights 283 (heading 41: LabelMedium 21 + 4 + note 16; + 8 + surface 234: legend 48, count 18,
        //   two-line status 32, night-0 line 16, heart-rate timing row 56, four 8 gaps, padding 32; golden 05 abstains,
        //   so no plot and no table);
        //   Matched Nights 394 (heading 36: Coordinate 16 + 4 + note 16; + 8 + surface 350: cohorts 18, two-line status
        //   32, four rows of 47, two-line footer 32, six 8 gaps, padding 32); Program Rollups 112 (heading 36 + 8 + the
        //   no-program note 68: two TabularSmall lines of 18, the note 548.1 dp in 347, + padding 32; golden 05 has no
        //   program, so no card);
        //   Bloodwork 172 (heading 36 + 8 + surface 128: two-line note 36 (444.6 dp in 347) + 12 + Open Bloodwork pill
        //   48 + padding 32);
        // - the metric rows: four group headers of 38 (padding 8 + TabularSmall 18 + 4 + 8; 152) and 14 rows of 56 (784);
        // - the More doors 206 (padding 16 + label 18 + 4 + three rows of 56); the dock clearance 136.
        // Total 3061 dp = 3.57 screens of 857 (3162 before the window switch and `7d deltas` left their own rows, −97;
        // the type roles grew the lines under the major, +15; the instrument headings took the iPhone's slab-header roles,
        // −19); rounded up to 3.6, plus 0.2 screen of room: 3.8.
        val screens = (range / density + 857f) / 857f
        println("TRENDS scroll range ${range / density} dp = ${range / density / 857f} viewports; whole page $screens screens of 857 dp")
        assertTrue("the page grew past its recorded 3.8 screens, was $screens", screens <= 3.8f)
    }
}
