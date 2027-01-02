package com.noop.ui.designsystem

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The live traces as GoosePlot lines on a rolling domain, and what a new sample batch recomposes. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class GooseLiveWaveformTest {
    @get:Rule val compose = createComposeRule()

    private val ink = Color(0xFF59D2C4)

    @Test
    fun theNewestSampleIsAlwaysAtTheRightEdgeOfTheWindow() {
        val short = liveWaveformPlotSpec(listOf(1f, 2f, 3f), capacity = 5, range = null, color = ink, height = 96.dp, spoken = "Trace")
        assertEquals(PlotSpec.Mode.Line, short.mode)
        assertEquals(0L..4L, short.domain)
        val lane = short.lanes.single()
        assertEquals(listOf(2L, 3L, 4L), lane.samples.map { it.epochMs })
        assertEquals(listOf(1.0, 2.0, 3.0), lane.samples.map { it.value })
        assertEquals(ink, lane.colorOverride)
        assertEquals(1.0..3.0, short.values)
        assertEquals(96.dp, short.height)
        assertFalse(short.scrubEnabled)
        assertFalse(short.axisLabels)
        assertEquals("Trace", short.spoken)
        // A longer history rolls: only the last five are shown, the newest at instant 4.
        val rolled = liveWaveformPlotSpec((1..7).map { it.toFloat() }, 5, null, ink, 96.dp, "Trace")
        assertEquals((0L..4L).toList(), rolled.lanes.single().samples.map { it.epochMs })
        assertEquals(listOf(3.0, 4.0, 5.0, 6.0, 7.0), rolled.lanes.single().samples.map { it.value })
    }

    @Test
    fun theScaleIsTheGivenRangeOrTheWindowsOwnAndANonFiniteSampleIsABreak() {
        assertEquals(0.0..1.0, liveWaveformPlotSpec(listOf(.2f, .4f), 21, 0f..1f, ink, 32.dp, "Voice level").values)
        assertEquals(2.0..3.0, liveWaveformPlotSpec(listOf(2f, 2f), 4, null, ink, 96.dp, "Trace").values)
        assertEquals(0.0..1.0, liveWaveformPlotSpec(emptyList(), 4, null, ink, 96.dp, "Trace").values)
        val broken = liveWaveformPlotSpec(listOf(1f, Float.NaN, 3f), 3, null, ink, 96.dp, "Trace")
        assertEquals(1.0..3.0, broken.values)
        assertNull(broken.lanes.single().samples[1].value)
        assertEquals(listOf(0L, 1L, 2L), broken.lanes.single().samples.map { it.epochMs })
        // The engine draws it as one line lane with no ruler and no scrub, in the trace's own ink.
        val composite = broken.toCompositePlotSpec(preparePlot(broken, 300))
        assertFalse(composite.showsRuler || composite.scrubEnabled)
        assertEquals(ink, composite.lanes.single().series.single().colorOverride)
    }

    @Test
    fun aNewBatchRecomposesTheTraceAndNothingAboveIt() {
        val trace = mutableStateOf(listOf(1f, 2f))
        var hostCompositions = 0
        compose.setContent {
            GooseTheme {
                hostCompositions++
                GooseLiveWaveform(samples = { trace.value }, color = ink, spoken = "Trace", capacity = 10)
            }
        }
        compose.onNodeWithTag(LIVE_WAVEFORM_TAG, useUnmergedTree = true).assertExists()
        val settled = hostCompositions
        assertTrue(settled >= 1)
        compose.runOnIdle { trace.value = listOf(1f, 2f, 3f) }
        compose.waitForIdle()
        compose.runOnIdle { trace.value = listOf(1f, 2f, 3f, 4f) }
        compose.waitForIdle()
        assertEquals("a sample batch must not recompose the screen above the trace", settled, hostCompositions)
    }
}
