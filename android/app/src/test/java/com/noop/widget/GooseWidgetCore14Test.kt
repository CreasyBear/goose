package com.noop.widget

import com.noop.design.WidgetRenderer
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.Signal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GooseWidgetCore14Test {
    @Test
    fun hrPlotIsOneCoreLineLaneOnTheDataSpanWithGapsLifted() {
        val t0 = 1_800_000_000L
        val series = listOf(HrPoint(t0, 60), HrPoint(t0 + 60, 72), HrPoint(t0 + 60 + HrTrace.GAP_SEC + 1, 84), HrPoint(t0 + 120 + HrTrace.GAP_SEC + 1, 66))
        val plot = HrTrace.hrPlot(series, "Heart rate")!!
        assertEquals(PlotSpec.Mode.Line, plot.mode)
        assertEquals(t0 * 1_000L..(t0 + 120 + HrTrace.GAP_SEC + 1) * 1_000L, plot.domain)
        assertEquals(60.0..84.0, plot.values)
        val lane = plot.lanes.single()
        assertEquals(Signal.Danger, lane.signal)
        assertEquals(series.map { it.ts * 1_000L to it.bpm.toDouble() }, lane.samples.map { it.epochMs to it.value })
        // Exactly the one stretch with nothing recorded for GAP_SEC is a gap, strictly between its two readings.
        val gap = plot.gaps.single()
        assertTrue(gap.first > (t0 + 60) * 1_000L && gap.last < (t0 + 60 + HrTrace.GAP_SEC + 1) * 1_000L)
        assertTrue("a widget plot is not scrubbed", !plot.scrubEnabled && !plot.axisLabels)
    }

    @Test
    fun emptyFlatAndSingleSeriesStayDrawable() {
        assertNull(HrTrace.hrPlot(emptyList(), ""))
        val flat = HrTrace.hrPlot(listOf(HrPoint(10, 58), HrPoint(70, 58)), "")!!
        assertEquals("a steady heart runs along the middle", 57.0..59.0, flat.values)
        val single = HrTrace.hrPlot(listOf(HrPoint(10, 58)), "")!!
        assertTrue("one reading still has a non-empty domain", single.domain.last > single.domain.first)
        assertTrue(single.gaps.isEmpty())
    }

    @Test fun aMovingHourIsMaskedAndAnEmptyStressSeriesHasNoPlot() {
        assertNull(StressTrace.stressPlot(emptyList(), ""))
        val plot = checkNotNull(StressTrace.stressPlot(listOf(
            StressPoint(100, 1.0), StressPoint(200, 2.0, moving = true), StressPoint(300, 0.5),
        ), "Stress"))
        assertNull(plot.lanes.single().samples[1].value)
        assertTrue(plot.maskedWindows.isNotEmpty())
        assertEquals(0f, WidgetRenderer.fitScale(Int.MAX_VALUE, 2), 0f)
    }

    @Test
    fun theBoxIsScaledEvenlyIntoThePayloadBudget() {
        assertEquals(1f, WidgetRenderer.fitScale(200, 100), 0f)
        assertEquals(0f, WidgetRenderer.fitScale(1, 100), 0f)
        val scale = WidgetRenderer.fitScale(1_036, 253)
        assertTrue(scale > 0f && scale < 1f)
        val bytes = (1_036 * scale).toLong() * (253 * scale).toLong() * WidgetRenderer.BYTES_PER_PIXEL
        assertTrue("$bytes fits ${HrTrace.MAX_BITMAP_BYTES}", bytes <= HrTrace.MAX_BITMAP_BYTES)
    }
}
