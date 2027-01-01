package com.noop.ui.designsystem

import android.app.Application
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * GoosePlot as a dispatcher (iOS `CompositePlotSpec(legacy:)`): every legacy field lands where the composite reads it,
 * the one lane keeps the plot's height, and the frame around it follows iOS.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class GoosePlotDispatchTest {
    private val hour = 3_600_000L

    private val band = PlotSpec.EnvelopeBand(listOf(PlotSpec.BandPoint(0L, .1, .4), PlotSpec.BandPoint(4 * hour, .2, .6)), Signal.Recovery, .18f)

    private fun model(mode: PlotSpec.Mode = PlotSpec.Mode.Line) = PlotSpec(
        mode = mode,
        domain = 0L..4 * hour,
        lanes = listOf(
            PlotSpec.Lane("hr", Signal.Strain, (0..4).map { PlotSpec.Sample(it * hour, 60.0 + it, unit = "bpm") }, endpoint = true),
            PlotSpec.Lane("typical", Signal.Neutral, (0..4).map { PlotSpec.Sample(it * hour, 58.0) }, dashed = true,
                ramp = listOf(Signal.Warning, Signal.Sleep), highMarkerFloor = 59.0),
        ),
        quartiles = 59.0..62.0,
        gaps = listOf((2 * hour + 1)..(3 * hour - 1)),
        cursor = hour,
        spoken = "Plot",
        id = "plot-id",
        values = 40.0..80.0,
        height = 120.dp,
        maskedWindows = listOf(hour..2 * hour),
        markers = listOf(PlotSpec.VerticalMarker(hour, "Dose", Signal.Caffeine, pillAtTop = false)),
        bands = listOf(band),
        axisFormat = PlotSpec.AxisFormat.MinutesSeconds,
        pinCursorOnRelease = true,
    )

    @Test
    fun everyLegacyFieldLandsWhereTheCompositeReadsIt() {
        val legacy = model()
        val prepared = preparePlot(legacy, 400)
        val spec = legacy.toCompositePlotSpec(prepared)
        val lane = spec.lanes.single()
        assertEquals("plot-id", spec.id)
        assertEquals(legacy.domain, spec.domain)
        assertEquals("Plot", spec.spoken)
        assertEquals(hour, spec.cursor)
        assertEquals(prepared.gaps, spec.gaps)
        assertEquals(legacy.markers, spec.markers)
        assertEquals(PlotSpec.AxisFormat.MinutesSeconds, spec.axisFormat)
        assertTrue(spec.scrubEnabled && spec.showsRuler && spec.pinCursorOnRelease && spec.keepsEmptyHeight)
        assertFalse(spec.reservesRail)
        assertEquals(0L, spec.snapMs)
        assertEquals("plot", lane.id)
        assertEquals("", lane.label)
        assertEquals(CompositeLaneSpec.Kind.Line, lane.kind)
        assertEquals(legacy.values, lane.values)
        assertEquals(120.dp, lane.height)
        assertEquals(listOf(band), lane.bands)
        assertEquals(59.0..62.0, lane.quartiles)
        assertEquals(legacy.maskedWindows, lane.maskedWindows)
        assertEquals("bpm", lane.unit)
        assertTrue(lane.reticleEverySeries)
        assertEquals(prepared.lanes, lane.series.map { it.samples })
        val (hr, typical) = lane.series
        assertTrue(hr.endpoint && !hr.dashed)
        assertTrue(typical.dashed && !typical.endpoint)
        assertEquals(listOf(Signal.Warning, Signal.Sleep), typical.ramp)
        assertEquals(59.0, typical.highMarkerFloor)
    }

    @Test
    fun eachLegacyModeMapsOntoAKindOfLane() {
        val prepared = { m: PlotSpec -> preparePlot(m, 400) }
        fun kind(mode: PlotSpec.Mode) = model(mode).let { it.toCompositePlotSpec(prepared(it)).lanes.single().kind }
        assertEquals(CompositeLaneSpec.Kind.StageSteps, kind(PlotSpec.Mode.Stage))
        assertEquals(CompositeLaneSpec.Kind.StackedBars, kind(PlotSpec.Mode.StackedBars))
        assertEquals(CompositeLaneSpec.Kind.Bars, kind(PlotSpec.Mode.Distribution))
        assertEquals(CompositeLaneSpec.Kind.Line, kind(PlotSpec.Mode.Line))
    }

    @Test
    fun aDistributionDrawsEachBarOnItsOwnBaseline() {
        // ECG Poincare: x is the R-R interval, so two beat pairs at 800 ms share an instant.
        val poincare = PlotSpec(
            PlotSpec.Mode.Distribution, 300L..1_500L,
            listOf(PlotSpec.Lane("poincare", Signal.Recovery, listOf(PlotSpec.Sample(800L, 790.0), PlotSpec.Sample(800L, 812.0)))),
            spoken = "Poincare", values = 300.0..1_500.0, axisLabels = false, scrubEnabled = false,
        )
        assertEquals(CompositeLaneSpec.Kind.Bars, poincare.toCompositePlotSpec(preparePlot(poincare, 200)).lanes.single().kind)
        // Drawn through the engine at density 1: no rail or ruler, so the lane fills the 120 px and y(v) = 120 - (v - 300) / 10.
        val bitmap = ImageBitmap(200, 120)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap), Size(200f, 120f)) {
            drawCorePlot(poincare, preparePlot(poincare, 200), GooseDarkTokens)
        }
        val pixels = bitmap.toPixelMap()
        // The bars stand at x = 4 + 0.4167 x 192 = 84. Unstacked, the taller one tops out at y(812) = 68.8.
        assertTrue("the bar is drawn", pixels[84, 100].alpha > .5f)
        assertTrue("the bar reaches its own top", pixels[84, 70].alpha > .5f)
        // Stacked, 790 + 812 would run to the 1500 ceiling at y = 0. Rows 10, 45 and 65 sit between the grid lines.
        listOf(10, 45, 65).forEach { row -> assertEquals("row $row above the taller bar", 0f, pixels[84, row].alpha, 0f) }
    }

    @Test
    fun aClockSpanUnderThreeHoursShowsClockTimesNotDates() {
        // A 45-minute workout: iOS lays a clock span under 3 h on 21 even ticks with HH:mm ends, never the day ruler.
        val start = java.time.ZonedDateTime.of(2026, 12, 19, 10, 0, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli()
        val ticks = layoutAxisRuler(start..(start + 45 * 60_000L), PlotSpec.AxisFormat.Clock24h, 400f, ZoneId.of("UTC"), 8f, 4f) { it.length * 7f }
        assertEquals(21, ticks.count { it.mark })
        val labels = ticks.mapNotNull { it.label }
        assertTrue(labels.toString(), "10:00" in labels && "10:45" in labels)
        assertTrue(labels.toString(), labels.none { it.startsWith("Dec") })
    }

    @Test
    fun theOneLaneKeepsItsHeightUnderARailOnlyForAPillAndAboveARulerOnlyForLabels() {
        val legacy = model()
        val spec = legacy.toCompositePlotSpec(preparePlot(legacy, 400))
        // No pill: no rail. Axis labels: the 30 dp ruler under the 120 dp lane.
        val plain = layoutComposite(spec, 400f, 2f)
        assertEquals(0f, plain.railBottom)
        assertEquals(0f, plain.lanes.single().top)
        assertEquals(240f, plain.rulerTop)
        assertEquals(300f, plain.height)
        // At font scale 2 the 16 sp label line is 16 dp taller, and so is the ruler: 30 + 16 dp.
        assertEquals(240f + 92f, layoutComposite(spec, 400f, 2f, fontScale = 2f).height)
        val pill = spec.copy(markers = listOf(PlotSpec.VerticalMarker(hour, "Bedtime", pillAtTop = true)))
        assertEquals(36f, layoutComposite(pill, 400f, 2f).lanes.single().top)
        val bare = legacy.copy(axisLabels = false).let { it.toCompositePlotSpec(preparePlot(it, 400)) }
        assertFalse(bare.showsRuler)
        assertEquals(240f, layoutComposite(bare, 400f, 2f).height)
    }

    @Test
    fun aPlotWithNoReadingKeepsItsRoomAndItsRulerInsteadOfCollapsing() {
        val empty = model().copy(lanes = emptyList(), bands = emptyList())
        val layout = layoutComposite(empty.toCompositePlotSpec(preparePlot(empty, 400)), 400f, 2f)
        assertTrue(layout.lanes.isEmpty())
        assertFalse(layout.collapsed)
        assertEquals(300f, layout.height)
        // A band alone is data: the sleep planner's window lane draws.
        val window = model().copy(lanes = emptyList())
        assertEquals(1, layoutComposite(window.toCompositePlotSpec(preparePlot(window, 400)), 400f, 2f).lanes.size)
        // An empty domain neither scrubs nor rules.
        val nowhere = model().copy(domain = 10L..0L)
        val spec = nowhere.toCompositePlotSpec(preparePlot(nowhere, 400))
        assertFalse(spec.scrubEnabled || spec.showsRuler)
    }

    @Test
    fun aLegacyScrubReadsTheExactInstantInItsOwnFormat() {
        // snapMs = 0: no detent lattice, so a scrub at a fraction sends that exact instant, as the legacy plot did.
        assertEquals(1_234_567L, snapEpoch(1_234_567L, 0L, 0L))
        val legacy = model().copy(lanes = model().lanes.take(1), gaps = emptyList())
        val spec = legacy.toCompositePlotSpec(preparePlot(legacy, 400)).copy(zone = ZoneId.of("UTC"))
        assertEquals("60:00 · 61 bpm", compositeReading(spec, hour))
    }

    @Test
    fun theCalloutReadsTheSeriesTheScreenRingsAtItsEnd() {
        // Aligned nights: historical nights first, the latest last with its endpoint ring; the screen's text reads the latest.
        fun night(id: String, bpm: Double, endpoint: Boolean = false) =
            PlotSpec.Lane(id, if (endpoint) Signal.Recovery else Signal.Neutral, (0..4).map { PlotSpec.Sample(it * hour, bpm, unit = "bpm") }, endpoint = endpoint)
        val aligned = model().copy(lanes = listOf(night("hist_0", 50.0), night("hist_1", 52.0), night("latest", 61.0, endpoint = true)), gaps = emptyList())
        val spec = aligned.toCompositePlotSpec(preparePlot(aligned, 400)).copy(zone = ZoneId.of("UTC"))
        assertEquals(2, spec.lanes.single().readSeries)
        assertEquals("60:00 · 61 bpm", compositeReading(spec, hour))
        // With no endpoint the first series is read, as before.
        val plain = aligned.copy(lanes = aligned.lanes.map { it.copy(endpoint = false) })
        assertEquals(0, plain.toCompositePlotSpec(preparePlot(plain, 400)).lanes.single().readSeries)
    }

    @Test
    fun aSourceChangeOrANullIsABreakAndOnlyTheGapsAreHatched() {
        val day = 86_400_000L
        // Food week labels every bar with its own day as `source`, so `preparePlot` breaks the lane before every bar.
        val week = PlotSpec(
            PlotSpec.Mode.StackedBars, 0L..6 * day,
            listOf(PlotSpec.Lane("kcal", Signal.Strain, (0..6).map { PlotSpec.Sample(it * day, 1_800.0 + it, source = "Day $it", unit = "kcal") })),
            spoken = "Week",
        )
        val spec = week.toCompositePlotSpec(preparePlot(week, 400))
        val lane = spec.lanes.single()
        assertTrue("the prepared lane carries its breaks as nulls", lane.series.single().samples.any { it.value == null })
        assertFalse(lane.hatchesMissingReadings)
        assertEquals(emptyList<LongRange>(), hatchSpans(lane, spec.domain, spec.gaps))
        // A cohort split (journal impact: a null on every day of the other cohort) is a break too.
        val cohort = model().copy(lanes = listOf(PlotSpec.Lane("with", Signal.Recovery, (0..4).map { PlotSpec.Sample(it * hour, if (it % 2 == 0) 1.0 else null) })), gaps = emptyList())
        val split = cohort.toCompositePlotSpec(preparePlot(cohort, 400))
        assertEquals(emptyList<LongRange>(), hatchSpans(split.lanes.single(), split.domain, split.gaps))
        // The plot's own gaps are hatched, exactly.
        val gapped = week.copy(gaps = listOf((2 * day + 1)..(3 * day - 1)))
        val withGap = gapped.toCompositePlotSpec(preparePlot(gapped, 400))
        assertEquals(listOf((2 * day + 1)..(3 * day - 1)), hatchSpans(withGap.lanes.single(), withGap.domain, withGap.gaps))
    }

    @Test
    fun theWidgetPathDrawsThroughTheEngineWithNoTextMeasurer() {
        val flat = PlotSpec(
            PlotSpec.Mode.Line, 0L..4 * hour,
            listOf(PlotSpec.Lane("hr", Signal.Strain, (0..4).map { PlotSpec.Sample(it * hour, 0.375) })),
            spoken = "Widget", axisLabels = false, scrubEnabled = false,
        )
        fun draw(width: Int, height: Int): ImageBitmap {
            val bitmap = ImageBitmap(width, height)
            CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap), Size(width.toFloat(), height.toFloat())) {
                drawCorePlot(flat, preparePlot(flat, width), GooseDarkTokens)
            }
            return bitmap
        }
        val pixels = draw(200, 80).toPixelMap()
        // Values 0..1 and no rail or ruler, so the lane fills the 80 px: 0.375 is the row at y = 50.
        assertTrue("the line is drawn", pixels[100, 50].alpha > .5f)
        assertEquals("nothing between the grid lines", 0f, pixels[100, 45].alpha, 0f)
        assertEquals("the plot is inset 4 px a side", 0f, pixels[1, 50].alpha, 0f)
        // Narrower than the two insets: nothing is drawn and nothing throws.
        val tiny = draw(6, 6).toPixelMap()
        assertEquals(0f, tiny[3, 3].alpha, 0f)
    }
}
