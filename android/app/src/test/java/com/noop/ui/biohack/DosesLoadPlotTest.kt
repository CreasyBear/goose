package com.noop.ui.biohack

import com.noop.ui.cutsText
import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.height
import com.noop.data.GoldenSnapshotContract
import com.noop.ui.designsystem.GOOSE_COMPACT_SWITCH_SEGMENT_TAG
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.laneLabel
import com.noop.ui.designsystem.layoutComposite
import com.noop.ui.journal.JournalPage
import com.noop.ui.journal.JournalSources
import java.io.File
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The Doses chart card as drawn: the peak names placed in the plot's own lane frames (above their peak, else below,
 * else beside, never over one another), kept while a reading is shown; the plot's height for one and four
 * compounds; and the header, its words then `Today | 7 d` on the card's trailing edge, at 360 dp.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class DosesLoadPlotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun source(id: String): JournalPage.JournalSource {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir.parentFile != null && !File(dir, "spec/golden-snapshots").isDirectory) dir = dir.parentFile
        return JournalSources.fromGolden(GoldenSnapshotContract.decode(File(dir, "spec/golden-snapshots/$id.json").readText()))
    }

    private val twelve by lazy { source("01_twelve_simultaneous_multi_route") }

    private fun withStreams(n: Int): JournalPage.JournalSource =
        twelve.copy(dayCore = twelve.dayCore!!.copy(channels = twelve.dayCore!!.channels.take(n)))

    private fun DpRect.overlaps(other: DpRect): Boolean =
        left < other.right && other.left < right && top < other.bottom && other.top < bottom

    @Test
    fun aNameGoesAboveItsPeakAndNeverOverAnotherOrOutOfItsLane() {
        val lane = DosesPeakLabelLayout.LabelBox(0f, 20f, 300f, 120f)
        val placed = ArrayList<DosesPeakLabelLayout.LabelBox>()
        repeat(4) {
            val box = DosesPeakLabelLayout.place(40f, 10f, 150f, 70f, lane, placed, gap = 3f, clearance = 2f)
            assertTrue("$box stays in its lane", box.left >= lane.left && box.right <= lane.right && box.top >= lane.top && box.bottom <= lane.bottom)
            placed.forEach { assertTrue("$box keeps clear of $it", !it.grown(2f).overlaps(box)) }
            placed += box
        }
        assertEquals("the first sits just above its peak", 70f - 3f, placed[0].bottom, 0.001f)
        assertEquals("the second just below it", 70f + 3f, placed[1].top, 0.001f)
        // A name wider than the lane is cut to the lane's width, never drawn past it.
        val wide = DosesPeakLabelLayout.place(400f, 10f, 150f, 70f, lane, emptyList(), gap = 3f, clearance = 2f)
        assertEquals(lane.width, wide.width, 0.001f)
    }

    @Test @Config(qualifiers = "w411dp-h891dp")
    fun theFourLargestAreNamedInsideThePlotAndStayUnderAReading() {
        val src = source("01_twelve_simultaneous_multi_route")
        val cursor = mutableStateOf<Long?>(null)
        lateinit var plot: JournalPage.LoadPlot
        compose.setContent {
            GooseTheme {
                plot = JournalPage.weekLoad(src, GooseTheme.tokens)!!
                DosesLoadPlot(plot, cursor = cursor.value, modifier = Modifier.testTag("plot"))
            }
        }
        compose.waitForIdle()
        assertEquals(4, plot.peaks.size)
        val area = compose.onNodeWithTag("plot").getUnclippedBoundsInRoot()
        val boxes = plot.peaks.map { compose.onNodeWithText(it.text, useUnmergedTree = true).getUnclippedBoundsInRoot() }
        boxes.forEach { box ->
            assertTrue("$box inside the plot $area", box.left.value >= area.left.value - 0.5f && box.right.value <= area.right.value + 0.5f)
            assertTrue("$box inside the plot $area", box.top.value >= area.top.value - 0.5f && box.bottom.value <= area.bottom.value + 0.5f)
        }
        for (i in boxes.indices) for (j in i + 1 until boxes.size) assertTrue("names $i and $j never overlap", !boxes[i].overlaps(boxes[j]))
        // The callout is drawn at the top of the 18 dp rail, one 16 sp line plus 2 dp: 18 dp at font scale 1. Every
        // name starts under it.
        boxes.forEach { assertTrue("$it starts under the callout's foot", it.top.value >= area.top.value + 18f - 0.5f) }
        // A pinned reading keeps every name where it was (the iPhone never hides them; nothing on the card unpins).
        compose.runOnIdle { cursor.value = (plot.spec.domain.first + plot.spec.domain.last) / 2 }
        compose.waitForIdle()
        plot.peaks.forEachIndexed { i, mark ->
            compose.onAllNodesWithText(mark.text, useUnmergedTree = true).assertCountEquals(1)
            val under = compose.onNodeWithText(mark.text, useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertEquals("${mark.text} stays put under a reading", boxes[i].top.value, under.top.value, 0.5f)
            assertEquals(boxes[i].left.value, under.left.value, 0.5f)
        }
    }

    @Test @Config(qualifiers = "w360dp-h800dp")
    fun atFontScaleOnePointThreeANameAtItsLanesTopStartsUnderTheCaption() {
        // Five streams: three route lanes, each with a line that peaks at its lane's top (a lane's range is its lowest to
        // its highest value), where a name's first try (just above the peak) is clamped to the lane's top.
        val spec = JournalPage.todayLoad(withStreams(5))!!.spec
        var heights: Map<Int, Float> = emptyMap()
        var px = 1f
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 1.3f)) {
                GooseTheme {
                    val measurer = rememberTextMeasurer()
                    val colors = GooseTheme.colors
                    px = LocalDensity.current.density
                    heights = spec.lanes.withIndex().mapNotNull { (i, lane) -> laneLabel(lane, measurer, colors)?.let { i to it.size.height.toFloat() } }.toMap()
                }
            }
        }
        compose.waitForIdle()
        assertEquals("every lane is captioned", spec.lanes.size, heights.size)
        val width = 296f * px
        val layout = layoutComposite(spec, width, px, 1.3f)
        val middle = (spec.domain.first + spec.domain.last) / 2
        val marks = layout.lanes.map { frame ->
            val lane = spec.lanes[frame.index]
            assertTrue("at 1.3 the caption reaches past the 16 dp strip", frame.labelTop + heights.getValue(frame.index) > frame.top + 0.5f)
            JournalPage.PeakMark(frame.index, lane.series.first().id, "Name ${frame.index}", middle, lane.values.endInclusive)
        }
        val sizes = marks.associate { it.text to IntSize((60 * px).toInt(), (16 * 1.3f * px).toInt()) }
        val boxes = DosesPeakLabelLayout.boxes(spec, layout, marks, sizes, heights, gap = 3 * px, clearance = 2 * px)
        assertEquals(marks.size, boxes.size)
        boxes.forEach { (mark, box) ->
            val frame = layout.lanes.first { it.index == mark.lane }
            // The caption's box, as wide as its strip.
            val caption = DosesPeakLabelLayout.LabelBox(0f, frame.labelTop, width, frame.labelTop + heights.getValue(mark.lane))
            assertFalse("${mark.text} $box never sits on its lane's caption $caption", box.overlaps(caption))
            assertTrue("${mark.text} stays in its lane", box.bottom <= frame.bottom + 0.5f)
        }
    }

    @Test @Config(qualifiers = "w411dp-h891dp")
    fun onePlotLaneIsOneTwentyDpAndFourAreThreeFiftyFour() {
        // The rail (18), each lane's caption strip (16) and curve (56), a 6 dp gap between lanes, the ruler (30).
        val streams = mutableStateOf(1)
        compose.setContent {
            GooseTheme { DosesLoadPlot(JournalPage.todayLoad(withStreams(streams.value))!!, cursor = null, modifier = Modifier.testTag("plot")) }
        }
        for ((n, expected) in listOf(1 to 120f, 4 to 354f)) {
            compose.runOnIdle { streams.value = n }
            compose.waitForIdle()
            assertEquals("$n lanes", expected, compose.onNodeWithTag("plot").getUnclippedBoundsInRoot().height.value, 0.5f)
        }
    }

    private val fontScale = mutableStateOf(1f)

    private fun showCard() {
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale.value)) {
                GooseTheme {
                    Column(Modifier.fillMaxWidth()) {
                        DosesActiveLoad(
                            src = twelve, day = LocalDate.parse("2026-03-08"), past = false,
                            range = JournalPage.LoadRange.Today, onRange = {},
                            chips = emptyList(), selectedCompoundIds = emptySet(), onToggleCompound = {},
                            meals = emptyList(),
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    /**
     * The chart's reading, as the header and the plot's callout print it (`compositeReading` over a Doses chart's
     * flags): each per-compound lane's level by the one level formatter beside its unit, one unbreakable clause each,
     * only the levels above zero, joined by Today's separator. A lane is built for each line, as `todayLoad` builds one.
     */
    @Test
    fun theReadingListsOnlyLevelsThatPrintAboveZeroInTheLanesOrder() {
        val levels = listOf(
            Triple("Caffeine", 83.2, "mg"),
            Triple("Melatonin IR", 0.0, "mg"),
            Triple("Semaglutide", 0.004, "mg"), // two significant figures, so it is printed and not hidden
            Triple("Alcohol", 0.031, "g/dL"),
            Triple("Envelope", 0.4, "%"), // a phase envelope's own `%`: the level rule and a space, `0.4 %`, as the iPhone
            Triple("Nicotine", 0.76, "mg"),
        )
        val utc = java.time.ZoneId.of("UTC")
        fun reading(lines: List<Triple<String, Double, String>>, at: Long = 14 * 3_600_000L): String {
            val lanes = lines.mapIndexed { i, (name, level, unit) ->
                com.noop.ui.designsystem.CompositeLaneSpec(
                    id = "c$i", kind = com.noop.ui.designsystem.CompositeLaneSpec.Kind.Line, label = name,
                    series = listOf(com.noop.ui.designsystem.CompositeLaneSpec.Series("c$i", Signal.Caffeine,
                        listOf(com.noop.ui.designsystem.PlotSpec.Sample(0L, level, "c$i", unit), com.noop.ui.designsystem.PlotSpec.Sample(86_400_000L, level, "c$i", unit)))),
                    unit = unit, valueFormat = com.noop.ui.designsystem.GooseLevelFormat.reading,
                    scrubReading = com.noop.ui.designsystem.CompositeLaneSpec.ScrubReading.Linear,
                )
            }
            val spec = com.noop.ui.designsystem.CompositePlotSpec(
                "doses.today", 0L..86_400_000L, lanes, "Doses", zone = utc, axisFormat = com.noop.ui.designsystem.PlotSpec.AxisFormat.Clock24h,
                readoutSeparator = com.noop.ui.today.TodayDialLogic.SEPARATOR, omitsZeroReadings = true, keepsClausesWhole = true,
            )
            return com.noop.ui.designsystem.compositeReading(spec, at)
        }
        // Every level above zero is printed, in the one shared format: the alcohol line reads `0.031`, not `0.03`,
        // and semaglutide's 0.004 mg is listed where the old two-decimal trim rounded it away to `0`.
        assertEquals(
            "14:00\u00A0· Caffeine\u00A083\u00A0mg\u00A0· Semaglutide\u00A00.004\u00A0mg\u00A0· Alcohol\u00A00.031\u00A0g/dL" +
                "\u00A0· Envelope\u00A00.4\u00A0%\u00A0· Nicotine\u00A00.76\u00A0mg",
            reading(levels),
        )
        // The `%` lane prints the iPhone's per-compound rule (`GooseFormat.level` beside its unit), never `62%` or `9%`.
        assertEquals("14:00\u00A0· Envelope\u00A062\u00A0%\u00A0· Envelope\u00A09.4\u00A0%",
            reading(listOf(Triple("Envelope", 62.456, "%"), Triple("Envelope", 9.4, "%"), Triple("Envelope", 0.0, "%"))))
        // A clause is one unbreakable run (gate 2's `Alcohol 0.017` with `g/dL` on the next line): no plain space in it.
        assertFalse(reading(levels).split("\u00A0· ").drop(1).any { it.contains(' ') })
        assertEquals("every line at zero leaves the time alone", "14:00", reading(levels.map { it.copy(second = 0.0) }))
    }

    @Test @Config(qualifiers = "w360dp-h800dp")
    fun aScrubReadingIsWholeAndKeepsClearOfTheSwitchOnTheCardsEdgeAt360() {
        showCard()
        val scales = listOf(1f, 1.3f)
        fun switchEndsOnTheEdge(scale: Float) {
            val card = compose.onNodeWithTag(DOSES_HERO_TAG).getUnclippedBoundsInRoot()
            val switch = compose.onNodeWithTag(DOSES_SPAN_TAG).getUnclippedBoundsInRoot()
            assertEquals("at $scale the switch ends on the card's inner edge", card.right.value - 16f, switch.right.value, 0.5f)
        }
        // At rest: the caption, then the switch on the edge, with both segments.
        for (scale in scales) {
            compose.runOnIdle { fontScale.value = scale }
            compose.waitForIdle()
            switchEndsOnTheEdge(scale)
            compose.onNodeWithText(JournalPage.todayLoad(twelve)!!.caption).assertExists()
            compose.onNodeWithTag("$GOOSE_COMPACT_SWITCH_SEGMENT_TAG.${JournalPage.LoadRange.Today.id}").assertExists()
            compose.onNodeWithTag("$GOOSE_COMPACT_SWITCH_SEGMENT_TAG.${JournalPage.LoadRange.Week.id}").assertExists()
        }
        // A tap on the plot pins a reading at its middle (fixture 01's now); it stays while the font scale changes.
        compose.onNode(hasContentDescription("compounds today", substring = true)).performTouchInput { click(center) }
        compose.waitForIdle()
        for (scale in scales) {
            compose.runOnIdle { fontScale.value = scale }
            compose.waitForIdle()
            val node = compose.onNodeWithTag(DOSES_READING_TAG, useUnmergedTree = true)
            val text = node.fetchSemanticsNode().config[SemanticsProperties.Text].joinToString("") { it.text }
            assertTrue("at $scale the reading lists the lines on board: $text", text.split("\u00A0· ").size >= 5)
            val layouts = ArrayList<TextLayoutResult>()
            node.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
            val layout = layouts.single()
            assertTrue("at $scale the reading wraps rather than being cut", layout.lineCount >= 2)
            assertFalse("at $scale every listed line is whole", layout.cutsText())
            for (line in 0 until layout.lineCount) assertFalse("at $scale line $line is not ellipsized", layout.isLineEllipsized(line))
            switchEndsOnTheEdge(scale)
            val switch = compose.onNodeWithTag(DOSES_SPAN_TAG).getUnclippedBoundsInRoot()
            val words = node.getUnclippedBoundsInRoot()
            assertTrue("at $scale the reading $words keeps clear of the switch $switch", !words.overlaps(switch))
        }
    }
}
