package com.noop.ui.goose

import android.app.Application
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.noop.ui.cutsText
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.RrPaginatedRead
import com.noop.ui.designsystem.instruments.BeatLoomSample
import com.noop.ui.designsystem.instruments.BeatLoomSpec
import com.noop.ui.designsystem.instruments.GooseBeatLoomPlot
import com.noop.ui.presenter.RrOscilloscopePreviewHost
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-rUS-w320dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RrLayoutTest {
    init { Snapshot.sendApplyNotifications() }
    @get:Rule val ui = createComposeRule()

    private fun wholeLabel(label: String, scale: Float): Rect {
        val text = ui.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
        val results = mutableListOf<TextLayoutResult>()
        text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(results)) }
        val layout = results.single()
        assertEquals(label, 1, layout.lineCount)
        assertEquals(label, label.length, layout.getLineEnd(0, visibleEnd = true))
        assertFalse(label, layout.cutsText())
        assertEquals(scale, layout.layoutInput.density.fontScale, 0f)
        val bounds = text.fetchSemanticsNode().boundsInRoot
        assertTrue("$label clipped in $bounds", bounds.width >= layout.size.width && bounds.height >= layout.size.height)
        return bounds
    }

    @Test fun stageKeysStayWholeAtDoubleSize() {
        val start = 1_797_897_600L
        val read = RrPaginatedRead((0L..59L).map { start + it to 990.0 }, start, start + 3_600)
        ui.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                GooseTheme {
                    RrOscilloscopePreviewHost(result = read, sourceLabel = "Sample data", zone = ZoneId.of("Australia/Perth"))
                }
            }
        }
        ui.onNodeWithText("Light").performScrollTo()
        listOf("Deep", "REM", "Light").forEach { wholeLabel(it, 2f) }
    }

    @Test fun clocksAndScrubAtNormalSize() = checkClocks(1f)
    @Test fun clocksAndScrubAtDoubleSize() = checkClocks(2f)

    private fun checkClocks(scale: Float) {
        val clocks = listOf(0f to "08:00", 20f to "08:20", 40f to "08:40", 60f to "09:00")
        val spec = BeatLoomSpec(
            id = "rr", spoken = "Measured hour", axisLabels = clocks,
            samples = clocks.map { BeatLoomSample(it.first, 1010f) },
            minMs = 900f, maxMs = 1100f, yTicks = listOf(900, 1000, 1100),
            playheadMinute = 0f, playheadLabel = "1,010 ms",
        )
        val taps = mutableListOf<Float>()
        var tickWidth = 0
        ui.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                GooseTheme {
                    tickWidth = rememberTextMeasurer().measure("1100", GooseType.AxisTabular).size.width
                    GooseBeatLoomPlot(spec, Modifier.padding(horizontal = 28.dp).testTag("plot")) { taps.add(it) }
                }
            }
        }
        val plot = ui.onNodeWithTag("plot")
        val bounds = plot.fetchSemanticsNode().boundsInRoot
        // A touch in the scale gutter must still select the first beat.
        plot.performTouchInput { click(Offset(tickWidth.toFloat(), center.y)) }
        ui.runOnIdle { assertEquals(0f, taps.single(), 0.001f) }
        val labels = clocks.map { wholeLabel(it.second, scale) }
        val gap = with(ui.density) { 4.dp.toPx() }
        assertTrue(labels.first().left >= bounds.left + tickWidth + gap)
        labels.forEachIndexed { index, rect ->
            assertEquals(rect, rect.intersect(bounds))
            assertFalse("Crowded clocks $labels", labels.take(index).any { it.inflate(gap / 2).overlaps(rect) })
            val x = when (index) {
                0 -> rect.left
                labels.lastIndex -> rect.right
                else -> rect.center.x
            }
            plot.performTouchInput { click(Offset(x - bounds.left, center.y)) }
            ui.runOnIdle { assertEquals(clocks[index].first, taps.last(), 0.5f) }
        }
        if (scale == 1f) assertEquals(1, labels.map { it.top }.distinct().size)
    }
}
