package com.noop.ui.designsystem

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The two engine additions the last chart-engine users need, both off by default: a lane's exact ink
 * ([PlotSpec.Lane.colorOverride]) and the composite's projection across its full width ([compositeProjection]), which
 * the lanes under a GoosePlot place their marks with.
 */
class GoosePlotLaneInkAndProjectionTest {
    private val hour = 3_600_000L

    private fun model(lane: PlotSpec.Lane) = PlotSpec(PlotSpec.Mode.Line, 0L..4 * hour, listOf(lane), spoken = "Plot")

    @Test
    fun aLaneInkReachesItsSeriesAndNoInkKeepsTheSignal() {
        val samples = (0..4).map { PlotSpec.Sample(it * hour, 60.0 + it) }
        val strain = Color(0xFF64BCED)
        val inked = model(PlotSpec.Lane("hr", Signal.Strain, samples, colorOverride = strain))
        assertEquals(strain, inked.toCompositePlotSpec(preparePlot(inked, 400)).lanes.single().series.single().colorOverride)
        val plain = model(PlotSpec.Lane("hr", Signal.Strain, samples))
        assertNull(plain.lanes.single().colorOverride)
        assertNull(plain.toCompositePlotSpec(preparePlot(plain, 400)).lanes.single().series.single().colorOverride)
    }

    @Test
    fun withoutALowerLaneEveryLaneStaysInThePlotsOneLane() {
        val samples = (0..4).map { PlotSpec.Sample(it * hour, 60.0 + it) }
        val marked = PlotSpec(
            PlotSpec.Mode.Line, 0L..4 * hour,
            listOf(PlotSpec.Lane("hr", Signal.Neutral, samples), PlotSpec.Lane("lens", Signal.Neutral, samples, lower = true)),
            spoken = "Plot",
        )
        assertNull(marked.lowerLane)
        // A lane marked lower with no lower lane to go to is drawn in the plot's lane, as every lane was.
        val one = marked.toCompositePlotSpec(preparePlot(marked, 400)).lanes.single()
        assertEquals(listOf("hr", "lens"), one.series.map { it.id })
        assertNull("no caption: the lane label is printed", one.caption)
        assertNull(CompositeLaneSpec("l", CompositeLaneSpec.Kind.Line, "Label", emptyList()).caption)
        // With one, the marked lanes form a second lane on their own scale; the plot's lane keeps the rest and its scale.
        val two = marked.copy(lowerLane = PlotSpec.LowerLane("Lens", 0.0..10.0, 48.dp, "u", "Lens · 0–10 u"))
            .toCompositePlotSpec(preparePlot(marked, 400)).lanes
        assertEquals(listOf("hr"), two[0].series.map { it.id })
        assertEquals(0.0..1.0, two[0].values)
        assertEquals(listOf("lens"), two[1].series.map { it.id })
        assertEquals(0.0..10.0, two[1].values)
        assertEquals("Lens · 0–10 u", two[1].caption)
        assertEquals("u", two[1].unit)
    }

    @Test
    fun theProjectionAcrossTheFullWidthIsTheCompositesOwnAtItsInset() {
        val domain = 0L..24 * hour
        // 4 dp at density 2.625 is 10.5 px: whole pixels, as padding(sideInset) places the plot.
        val dense = with(Density(2.625f)) { compositeProjection(domain, 1000f, 4.dp) }
        assertEquals(11f, dense.left)
        assertEquals(989f, dense.right)
        assertEquals(11f, dense.x(domain.first), 1e-3f)
        assertEquals(500f, dense.x(12 * hour), 1e-3f)
        assertEquals(989f, dense.x(domain.last), 1e-3f)
        // GoosePlot's projection is that one at GoosePlot's inset; its lanes are as wide as the composite lays them out.
        val plot = with(Density(2f)) { goosePlotProjection(domain, 400f) }
        assertEquals(8f, plot.left)
        assertEquals(392f, plot.right)
        val spec = model(PlotSpec.Lane("hr", Signal.Strain, listOf(PlotSpec.Sample(0L, 1.0)))).toCompositePlotSpec(PreparedPlot(emptyList(), emptyList()))
        assertEquals(plot.right - plot.left, layoutComposite(spec, 400f - 2 * plot.left, 2f).width)
        // No inset: the projection spans the full width, as a composite without one draws.
        val bare = with(Density(2f)) { compositeProjection(domain, 400f, 0.dp) }
        assertEquals(0f, bare.left)
        assertEquals(400f, bare.right)
    }
}
