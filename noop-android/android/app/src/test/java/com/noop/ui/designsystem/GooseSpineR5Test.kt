package com.noop.ui.designsystem

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.noop.ui.goose.GooseDarkTokens
import com.noop.ui.goose.LocalGooseMajorHeight
import com.noop.ui.goose.disabledInk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** The four R5 spine changes (S1–S4) and the switch row's disabled and enabled-off contrast (DESIGN-SPEC-R5 §2.3, §8). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp-xhdpi")
class GooseSpineR5Test {

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val tokens = GooseDarkTokens
    private val amber = tokens.signalWarning

    private var body by mutableStateOf<(@Composable () -> Unit)?>(null)
    private var scale by mutableStateOf(1f)
    private var started = false

    /** Shows [content]; a test may call it again (setContent runs once per test). */
    private fun show(fontScale: Float = 1f, content: @Composable () -> Unit) {
        compose.runOnIdle {
            scale = fontScale
            body = content
        }
        if (!started) {
            started = true
            compose.setContent {
                val base = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(base.density, scale)) {
                    GooseTheme { key(body) { body?.invoke() } }
                }
            }
        }
        compose.waitForIdle()
    }

    /** The node's pixels, drawn in software: PixelCopy (captureToImage) never returns under Robolectric. */
    private fun capture(node: SemanticsNodeInteraction): PixelMap {
        val root = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        compose.runOnIdle { root.draw(Canvas(bitmap)) }
        val bounds = node.fetchSemanticsNode().boundsInWindow
        return bitmap.asImageBitmap().toPixelMap(
            startX = bounds.left.roundToInt(),
            startY = bounds.top.roundToInt(),
            width = bounds.width.roundToInt(),
            height = bounds.height.roundToInt(),
        )
    }

    private fun heightOf(tag: String, index: Int = 0) =
        compose.onAllNodesWithTag(tag)[index].getUnclippedBoundsInRoot().let { (it.bottom - it.top).value }

    private fun topOf(tag: String) = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot().top.value

    private fun textColorOf(text: String): Color {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().config
            .getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
        return layouts.single().layoutInput.style.color
    }

    private fun near(a: Color, b: Color, tolerance: Float = 0.08f) =
        abs(a.red - b.red) <= tolerance && abs(a.green - b.green) <= tolerance && abs(a.blue - b.blue) <= tolerance

    /** A 200 dp track on the canvas colour, captured to pixels. */
    private fun trackPixels(track: @Composable () -> Unit): PixelMap {
        show { Box(Modifier.width(200.dp).background(GooseTheme.tokens.surfaceCanvas)) { track() } }
        return capture(compose.onNodeWithTag(PROPORTION_TRACK_TAG))
    }

    private val px get() = compose.activity.resources.displayMetrics.density

    // ---- S1: GooseProportionTrack ----------------------------------------------------------------------------

    @Test
    fun aTrackIs14DpByDefaultAndThicknessPlus10WhenThicker() {
        show {
            androidx.compose.foundation.layout.Column {
                GooseProportionTrack(shares = listOf(GooseProportionShare(0.5f, amber)))
                GooseProportionTrack(shares = listOf(GooseProportionShare(0.5f, amber)), thickness = 10.dp)
            }
        }
        assertEquals("every current caller keeps the 4 dp bar on a 14 dp canvas", 14f, heightOf(PROPORTION_TRACK_TAG, 0), 0.5f)
        assertEquals(20f, heightOf(PROPORTION_TRACK_TAG, 1), 0.5f)
    }

    @Test
    fun aThickerTrackFillsItsThickness() {
        val pixels = trackPixels { GooseProportionTrack(shares = listOf(GooseProportionShare(1f, amber)), thickness = 10.dp) }
        val x = pixels.width / 2
        val mid = pixels.height / 2
        assertTrue("4 dp off the middle is inside a 10 dp bar", near(amber, pixels[x, mid - (4 * px).toInt()]))
        assertFalse("6 dp off the middle is outside it", near(amber, pixels[x, mid - (6 * px).toInt()]))
    }

    @Test
    fun aCollapsedBandIsOnePaceTickAcrossTheTrackAndARangeKeepsItsShade() {
        val tick = trackPixels { GooseProportionTrack(band = 0.5f..0.5f) }
        val x = tick.width / 2
        val aboveTrack = (1 * px).toInt()
        assertTrue("the pace tick crosses the canvas above the bar", near(tokens.contentPrimary, tick[x, aboveTrack]))
        assertTrue("and below it", near(tokens.contentPrimary, tick[x, tick.height - 1 - aboveTrack]))
        assertFalse("a tick is not a wide fill", near(tokens.contentPrimary, tick[x + (6 * px).toInt(), aboveTrack]))

        val range = trackPixels { GooseProportionTrack(band = 0.4f..0.6f) }
        assertFalse("a range draws no tick in its middle", near(tokens.contentPrimary, range[x, aboveTrack]))
        assertNotEquals(
            "a range still shades the bar",
            trackPixels { GooseProportionTrack() }[x, range.height / 2],
            range[x, range.height / 2],
        )
    }

    @Test
    fun aHatchedShareStripesItsFillAndAPlainOneDoesNot() {
        fun stripes(pixels: PixelMap): Pair<Int, Int> {
            val y = pixels.height / 2
            val xs = (8 * px).toInt() until pixels.width - (8 * px).toInt()
            return xs.count { near(amber, pixels[it, y]) } to xs.count { !near(amber, pixels[it, y], 0.25f) }
        }
        val (plainAmber, plainDark) = stripes(trackPixels { GooseProportionTrack(shares = listOf(GooseProportionShare(1f, amber)), thickness = 10.dp) })
        assertEquals("a plain share is solid", 0, plainDark)
        assertTrue(plainAmber > 0)
        val (hatchAmber, hatchDark) = stripes(
            trackPixels { GooseProportionTrack(shares = listOf(GooseProportionShare(1f, amber, hatched = true)), thickness = 10.dp) },
        )
        assertTrue("a hatched share keeps its colour ($hatchAmber px)", hatchAmber > 20)
        assertTrue("and is striped with the canvas ($hatchDark px)", hatchDark > 20)
    }

    @Test
    fun anOutlinedShareIsA1DpOutlineWithNoFill() {
        val pixels = trackPixels { GooseProportionTrack(shares = listOf(GooseProportionShare(1f, amber, outlined = true)), thickness = 10.dp) }
        val x = pixels.width / 2
        val mid = pixels.height / 2
        assertFalse("no fill inside the outline", near(amber, pixels[x, mid]))
        assertTrue("the top edge is drawn", near(amber, pixels[x, mid - (4.5f * px).toInt()], 0.15f))
        assertTrue("the bottom edge is drawn", near(amber, pixels[x, mid + (4.5f * px).toInt() - 1], 0.15f))
    }

    @Test
    fun aDashedOutlineBreaksItsEdgeWhileASolidOneRunsUnbrokenAndDashedAloneIsAFill() {
        fun topEdge(share: GooseProportionShare): List<Boolean> {
            val pixels = trackPixels { GooseProportionTrack(shares = listOf(share), thickness = 10.dp) }
            val y = pixels.height / 2 - (4.5f * px).toInt()
            // Inside the 4 dp inset and clear of the corners.
            return ((8 * px).toInt() until pixels.width - (8 * px).toInt()).map { near(amber, pixels[it, y], 0.15f) }
        }
        val solid = topEdge(GooseProportionShare(1f, amber, outlined = true))
        assertTrue("a solid outline's top edge is unbroken", solid.all { it })
        val dashed = topEdge(GooseProportionShare(1f, amber, outlined = true, dashed = true))
        val gaps = dashed.zipWithNext().count { (a, b) -> a && !b }
        assertTrue("a dashed outline's top edge has dashes and gaps ($gaps breaks)", gaps >= 3 && dashed.count { it } in 1 until dashed.size)
        val pixels = trackPixels { GooseProportionTrack(shares = listOf(GooseProportionShare(1f, amber, dashed = true)), thickness = 10.dp) }
        assertTrue("dashed without outlined is the plain fill", near(amber, pixels[pixels.width / 2, pixels.height / 2]))
    }

    @Test
    fun highContrastLaysA1PxCoreLineOverAFillButNeverInsideAnOutline() {
        fun brightest(c: Color) = max(c.red, max(c.green, c.blue))
        val filled = trackPixels {
            CompositionLocalProvider(LocalGooseHighContrast provides true) {
                GooseProportionTrack(shares = listOf(GooseProportionShare(1f, amber)), thickness = 10.dp)
            }
        }
        val x = filled.width / 2
        val mid = filled.height / 2
        assertTrue("the core line runs along the fill's middle", near(tokens.contentPrimary, filled[x, mid]))
        assertTrue("it is one line, not a band", near(amber, filled[x, mid - 2]) && near(amber, filled[x, mid + 2]))
        val plain = trackPixels { GooseProportionTrack(shares = listOf(GooseProportionShare(1f, amber)), thickness = 10.dp) }
        assertTrue("without high contrast the fill is plain", near(amber, plain[x, mid]))

        val outlined = trackPixels {
            CompositionLocalProvider(LocalGooseHighContrast provides true) {
                GooseProportionTrack(shares = listOf(GooseProportionShare(1f, amber, outlined = true)), thickness = 10.dp)
            }
        }
        (mid - 2..mid + 2).forEach { y ->
            assertTrue("an outlined share stays hollow at row $y (${outlined[x, y]})", brightest(outlined[x, y]) < 0.2f)
        }

        val gapThenFill = trackPixels {
            CompositionLocalProvider(LocalGooseHighContrast provides true) {
                GooseProportionTrack(
                    shares = listOf(GooseProportionShare(0.5f, Color.Transparent), GooseProportionShare(0.5f, amber)),
                    thickness = 10.dp,
                )
            }
        }
        val quarter = gapThenFill.width / 4
        assertFalse("a transparent gap share stays bare", near(tokens.contentPrimary, gapThenFill[quarter, mid]))
        assertTrue("the fill after it still gets its core line", near(tokens.contentPrimary, gapThenFill[quarter * 3, mid]))
    }

    // ---- S2: GooseStepperRow ---------------------------------------------------------------------------------

    @Test
    fun aDisabledStepperDimsItsInkAndTurnsBothStepsOff() {
        var steps = 0
        show { GooseStepperRow("After", "Buzz after sitting still", "45 min", { steps-- }, { steps++ }, enabled = false) }
        listOf("Decrease After", "Increase After").forEach {
            compose.onNodeWithContentDescription(it).assertIsNotEnabled().performClick()
        }
        compose.waitForIdle()
        assertEquals("a disabled stepper never steps", 0, steps)
        val off = tokens.disabledInk()
        assertEquals(off, textColorOf("After"))
        assertEquals(off, textColorOf("45 min"))
        assertEquals(off, textColorOf("Buzz after sitting still"))
    }

    @Test
    fun anEnabledStepperStillSteps() {
        var steps = 0
        show { GooseStepperRow("After", null, "45 min", { steps-- }, { steps++ }) }
        compose.onNodeWithContentDescription("Increase After").assertIsEnabled().performClick()
        compose.waitForIdle()
        assertEquals(1, steps)
        assertEquals(tokens.contentPrimary, textColorOf("After"))
    }

    // ---- S3: GooseStatStrip ----------------------------------------------------------------------------------

    private fun labelTops(labels: List<String>) =
        labels.map { compose.onNodeWithText(it, useUnmergedTree = true).getUnclippedBoundsInRoot().top.value }

    @Test
    fun fiveZoneCellsStayOneRowAtLargeFont() {
        val zones = listOf("Z1", "Z2", "Z3", "Z4", "Z5")
        val minutes = listOf("2m", "5m", "12m", "4m", "1m")
        listOf(1.3f, 2.0f).forEach { scale ->
            show(fontScale = scale) { GooseStatStrip(zones.mapIndexed { i, z -> GooseStatCell(label = z, value = minutes[i]) }) }
            assertEquals("5 cells at ${scale}x stay one row", 1, labelTops(zones).distinct().size)
            minutes.forEach { m ->
                val layouts = mutableListOf<TextLayoutResult>()
                compose.onNodeWithText(m, useUnmergedTree = true).fetchSemanticsNode().config
                    .getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
                assertEquals("$m fits one line at ${scale}x", 1, layouts.single().lineCount)
            }
        }
    }

    @Test
    fun threeAndFourCellsStillReflowTwoByTwoAtLargeFont() {
        listOf(listOf("Aa", "Bb", "Cc"), listOf("Aa", "Bb", "Cc", "Dd")).forEach { labels ->
            show(fontScale = 1.3f) { GooseStatStrip(labels.map { GooseStatCell(label = it, value = "1") }) }
            val tops = labelTops(labels)
            assertEquals("${labels.size} cells reflow into two rows", 2, tops.distinct().size)
            assertTrue(tops[2] > tops[0])
            show(fontScale = 1.0f) { GooseStatStrip(labels.map { GooseStatCell(label = it, value = "1") }) }
            assertEquals("${labels.size} cells at 1.0x stay one row", 1, labelTops(labels).distinct().size)
        }
    }

    // ---- S4: GooseMajorInstrument ----------------------------------------------------------------------------

    @Test
    fun aMajorWithNoChoiceRowGivesItsHeightToThePlot() {
        show {
            CompositionLocalProvider(LocalGooseMajorHeight provides 440.dp) {
                GooseMajorInstrument(kicker = "Live · run", value = "24:10", plot = { Spacer(it) }, showChoiceRow = false)
            }
        }
        compose.onAllNodesWithTag(MAJOR_CHOICE_TAG).assertCountEquals(0)
        assertEquals("the plot starts where the choice row did", 88f, topOf(MAJOR_PLOT_TAG), 0.5f)
        assertEquals("and takes its 48 dp", 220f + 48f, heightOf(MAJOR_PLOT_TAG), 0.5f)
        assertEquals("the rows below do not move", 356f, topOf(MAJOR_READOUT_TAG), 0.5f)
    }

    // ---- GooseSwitchRow (§2.3) -------------------------------------------------------------------------------

    /** Brightest channel down the switch's middle column, where only the track border is drawn. */
    private fun switchBorderBrightness(): Float {
        val pixels = capture(compose.onNode(isToggleable()))
        val x = pixels.width / 2
        return (0 until pixels.height).maxOf { y -> pixels[x, y].let { max(it.red, max(it.green, it.blue)) } }
    }

    @Test
    fun aDisabledSwitchRowDropsToDimInkAndCannotToggle() {
        var toggles = 0
        show { GooseSwitchRow("Calls", "Buzz while the phone rings", checked = false, onCheckedChange = { toggles++ }, enabled = false) }
        compose.onNode(isToggleable()).assertIsNotEnabled().performClick()
        compose.waitForIdle()
        assertEquals(0, toggles)
        assertEquals(tokens.disabledInk(), textColorOf("Calls"))
        assertEquals(tokens.disabledInk(), textColorOf("Buzz while the phone rings"))
        assertTrue("a disabled switch is low emphasis", switchBorderBrightness() < 0.3f)
    }

    /** Brightest channel at the unchecked (left) and checked (right) thumb centres of a disabled switch. */
    private fun disabledThumbs(checked: Boolean): Pair<Float, Float> {
        show {
            Box(Modifier.background(GooseTheme.tokens.surfaceCanvas)) {
                GooseSwitchRow("Calls", null, checked = checked, onCheckedChange = {}, enabled = false)
            }
        }
        val pixels = capture(compose.onNode(isToggleable()))
        val y = pixels.height / 2
        // M3 track is 52 dp; the unchecked thumb centres 16 dp in, the checked one 16 dp from the end.
        fun at(dp: Float) = pixels[(pixels.width * dp / 52f).toInt(), y].let { max(it.red, max(it.green, it.blue)) }
        return at(16f) to at(36f)
    }

    @Test
    fun aDisabledCheckedSwitchKeepsItsValueVisibleAtLowEmphasis() {
        val (checkedTrack, checkedThumb) = disabledThumbs(checked = true)
        val (uncheckedThumb, uncheckedTrack) = disabledThumbs(checked = false)
        assertTrue("a disabled on track is lit at 0.18 ($checkedTrack)", checkedTrack in 0.12f..0.3f)
        assertTrue("its thumb is a dark knockout at the on end ($checkedThumb)", checkedThumb < 0.1f)
        assertTrue("a disabled off thumb is dim but there ($uncheckedThumb)", uncheckedThumb in 0.05f..0.3f)
        assertTrue("a disabled off track is unlit where the on thumb would be ($uncheckedTrack)", uncheckedTrack < 0.1f)
    }

    @Test
    fun anEnabledOffSwitchIsOutlinedInTertiaryInk() {
        show { GooseSwitchRow("Wrist alerts", "Off · nothing buzzes", checked = false, onCheckedChange = {}) }
        compose.onNode(isToggleable()).assertIsEnabled()
        assertEquals(tokens.contentPrimary, textColorOf("Wrist alerts"))
        // Ink500 is about 0.58 at its brightest channel; the old graticule outline was about 0.23.
        assertTrue("the off track's outline reads at full strength", switchBorderBrightness() > 0.5f)
    }
}
