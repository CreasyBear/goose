package com.noop.ui.trends

import com.noop.data.CalibrationDto
import com.noop.data.CalibrationStage
import com.noop.data.DailyMetric
import com.noop.data.TrendMetric
import com.noop.ui.designsystem.SpacetimeTrendWindow
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The live strain lane, through the function the Trends screen builds its model with: the store keeps a day's load as
 * the 0 to 100 Effort, and the lane, its caption and its scale read it once as the 0 to 21 Strain.
 */
class ExposurePhysiologyLiveStrainTest {
    private val anchor = LocalDate.parse("2026-03-08")
    private val analysis = TrendsAnalysis.pending(anchor, SpacetimeTrendWindow.D21)
    private val history = TrendsHistory(
        emptyList(), emptyList(), emptyMap(), ZoneOffset.UTC,
        CalibrationDto(90, 4, 14, true, CalibrationStage.CALIBRATED, "Baseline calibrated · 90 nights"),
        emptyList(), emptyList(),
    )

    private fun live(effort: (Int) -> Double?): ExposurePhysiologyModel = door3FallbackModel(
        analysis,
        analysis.axis.mapIndexed { i, day -> DailyMetric(deviceId = "strap", day = day.toString(), strain = effort(i)) },
        history,
    )

    private fun ExposurePhysiologyModel.strain(): PhysioSeries = physiology.first { it.key == TrendMetric.STRAIN.name }

    /** Effort 100 on the first day, 30 on the second, nothing stored on the sixth, 60 on the last, 50 elsewhere. */
    private val week: (Int) -> Double? = { i ->
        when (i) {
            0 -> 100.0
            1 -> 30.0
            5 -> null
            20 -> 60.0
            else -> 50.0
        }
    }

    @Test
    fun aStoredEffortOf60ReadsStrain12Point6OnTheLaneInTheCaptionAndInTheScale() {
        val model = live(week)
        val strain = model.strain()
        assertEquals(21, strain.values.size)
        assertEquals(12.6, strain.values[20]!!, 1e-9)
        assertEquals(10.5, strain.values[2]!!, 1e-9)
        assertEquals("Strain · 12.6/21", model.lane(strain).caption)
        val scale = model.laneScales.getValue(TrendMetric.STRAIN.name)
        assertEquals("21.0" to "6.3", scale.highText to scale.lowText)
        val drawn = model.spec().lanes.first { it.id == TrendMetric.STRAIN.name }
        assertEquals(12.6, drawn.series.single().samples[20].value!!, 1e-9)
    }

    @Test
    fun aWindowOfStoredEffortsAbove21IsDrawnAndNeverCollapses() {
        val model = live { 40.0 + it }
        assertTrue("every stored Effort is a reading", model.strain().values.all { it != null })
        assertTrue(model.strain().hasData)
        assertTrue(model.spec().lanes.any { it.id == TrendMetric.STRAIN.name })
        assertFalse(model.collapsedLanes.any { it.key == TrendMetric.STRAIN.name })
        assertEquals(60.0 * 0.21, model.strain().values.last()!!, 1e-9)
    }

    @Test
    fun aDayWithNoStoredValueIsStillAGap() {
        val model = live(week)
        assertNull(model.strain().values[5])
        val samples = model.spec().lanes.first { it.id == TrendMetric.STRAIN.name }.series.single().samples
        assertNull("a missing day is a null sample, never a zero", samples[5].value)
        assertNull(live { if (it == 3) Double.NaN else 50.0 }.strain().values[3])
    }
}
