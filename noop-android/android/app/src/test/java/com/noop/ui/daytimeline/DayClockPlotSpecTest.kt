package com.noop.ui.daytimeline

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.noop.domain.ChartEntryMark
import com.noop.domain.ChartMarkStyle
import com.noop.domain.ChartMarker
import com.noop.domain.ChartOverlaySeries
import com.noop.domain.ChartPoint
import com.noop.domain.DatasetKey
import com.noop.domain.GooseChartColorRole
import com.noop.domain.GooseChartSeries
import com.noop.domain.YAxisDomain
import com.noop.ui.designsystem.CompositeLaneSpec
import com.noop.ui.designsystem.GoosePlotHeight
import com.noop.ui.designsystem.PlotEntryMark
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.ScrubFeel
import com.noop.ui.designsystem.compositeReading
import com.noop.ui.designsystem.layoutComposite
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.preparePlot
import com.noop.ui.designsystem.toCompositePlotSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Day timeline's day profile as a GoosePlot spec, built by a pure function from the series the screen builds. */
class DayClockPlotSpecTest {
    private val startS = 1_764_547_200L // 2025-12-01 00:00 UTC
    private val endS = startS + 86_400L
    private val lensInk = Color(0xC7FFFFFF)

    private fun point(i: Int, value: Double?) = ChartPoint(xKey = "p$i", xFraction = i / 4.0, epochS = startS + i * 21_600L, value = value)

    private fun series() = GooseChartSeries(
        datasetKey = DatasetKey("core", "day", "2025-12-01", "UTC", 1L),
        kicker = "Day clock",
        title = "Day clock",
        unit = "bpm",
        markStyle = ChartMarkStyle.LINE,
        colorRole = GooseChartColorRole.PRIMARY,
        points = listOf(point(0, 60.0), point(1, null), point(2, 80.0), point(3, 72.0), point(4, 64.0)),
        explicitYDomain = YAxisDomain(40.0, 160.0),
        explicitYTicks = listOf(40.0, 80.0, 120.0, 160.0),
        secondaryPoints = listOf(point(0, 20.0), point(2, 40.0), point(3, 60.0)),
        secondaryLabel = "Stress",
        secondaryUnit = "",
        overlaySeries = listOf(
            ChartOverlaySeries("caffeine", "Caffeine", GooseChartColorRole.LAB, listOf(point(1, 50.0), point(2, 70.0)), dashed = true),
        ),
        markers = listOf(
            ChartMarker(fraction = .5, instantS = startS + 43_200L, label = ""),
            ChartMarker(fraction = .9, instantS = startS + 77_760L, label = "", isWarning = true),
        ),
        entryMarks = listOf(ChartEntryMark(fraction = .25, tapKey = "0", description = "Caffeine 80 mg at 06:00", entryIds = listOf("caffeine"))),
        restSummaryValue = "70 bpm",
        restSummaryTag = "Average",
    )

    @Test
    fun heartRateAndTheEstimatesShareTheLaneAndTheLensHasItsOwnUnderIt() {
        val spec = dayClockPlotSpec(series(), startS, endS, 148.dp, pinnedEpochMs = null, pins = true, lensInk = lensInk)
        assertEquals(PlotSpec.Mode.Line, spec.mode)
        assertEquals((startS * 1000L)..(endS * 1000L), spec.domain)
        assertEquals(40.0..160.0, spec.values)
        assertEquals(148.dp, spec.height)
        assertEquals(PlotSpec.AxisFormat.Clock24h, spec.axisFormat)
        assertTrue("the hour ruler replaces the five time labels", spec.axisLabels)
        assertTrue(spec.scrubEnabled && spec.pinCursorOnRelease)
        assertNull(spec.cursor)
        assertEquals(UNIFIED_PLOT_TAG, spec.id)
        assertEquals("Day clock, Average 70 bpm, range 60 to 80", spec.spoken)
        assertEquals("a scrub ticks on each 5-minute grid point, as the old chart did", ScrubFeel(slots = DAY_GRID_POINTS, haptics = true, holdToScrub = true, tapAgainUnpins = true, slotSteps = true), spec.scrubFeel)
        val (heart, lens, caffeine) = spec.lanes
        // Heart rate first, so the needle's callout reads it in bpm; a missing reading stays a break.
        assertEquals(listOf(60.0, null, 80.0, 72.0, 64.0), heart.samples.map { it.value })
        assertEquals((0..4).map { (startS + it * 21_600L) * 1000L }, heart.samples.map { it.epochMs })
        assertTrue(heart.samples.all { it.unit == "bpm" })
        assertNull(heart.colorOverride)
        assertTrue(!heart.dashed && !heart.endpoint)
        // The lens keeps its own values and draws in the lower lane: stress 20..60 on its snapped 0..120 scale (three
        // intervals of 40), captioned with its name and scale, so no one reads it against heart rate.
        assertEquals(listOf(20.0, 40.0, 60.0), lens.samples.map { it.value })
        assertEquals(lensInk, lens.colorOverride)
        assertTrue(lens.lower && !heart.lower && !caffeine.lower)
        assertEquals(PlotSpec.LowerLane("Stress", 0.0..120.0, GoosePlotHeight.Lens.dp, "", "Stress · 0–120"), spec.lowerLane)
        // The on-board share keeps its place on the heart-rate scale and stays a dashed estimate.
        assertEquals(listOf(50.0, 70.0), caffeine.samples.map { it.value })
        assertTrue(caffeine.dashed)
        assertEquals(
            listOf(
                PlotSpec.VerticalMarker((startS + 43_200L) * 1000L, null, Signal.Neutral, dashed = true),
                PlotSpec.VerticalMarker((startS + 77_760L) * 1000L, null, Signal.Warning, dashed = true),
            ),
            spec.markers,
        )
        // Pinned, the needle stands where the screen pinned it; the compact strip does not pin.
        assertEquals(startS * 1000L, dayClockPlotSpec(series(), startS, endS, 148.dp, startS * 1000L, pins = true, lensInk = lensInk).cursor)
        assertTrue(!dayClockPlotSpec(series(), startS, endS, 120.dp, null, pins = false, lensInk = lensInk).pinCursorOnRelease)
    }

    @Test
    fun withoutALensReadingThereIsNoLensTrace() {
        val bare = series().copy(secondaryPoints = emptyList(), secondaryLabel = null, overlaySeries = emptyList())
        val spec = dayClockPlotSpec(bare, startS, endS, 120.dp, null, pins = false, lensInk = lensInk)
        assertEquals(listOf("hr"), spec.lanes.map { it.id })
        assertNull("no lens, no lower lane", spec.lowerLane)
        assertEquals(1, spec.toCompositePlotSpec(preparePlot(spec, 400)).lanes.size)
    }

    @Test
    fun theLandscapeChartKeepsItsHeightWhenTheLensLaneJoins() {
        assertEquals(70.dp, dayClockLensLaneRoom)
        // Portrait and Energy balance scroll: the heart-rate lane stays 148 dp and the lens lane adds 70 dp.
        assertEquals(148.dp, dayClockHeartRateLaneHeight(landscape = false, hasLens = true))
        assertEquals(148.dp, dayClockHeartRateLaneHeight(landscape = false, hasLens = false))
        assertEquals(148.dp, dayClockHeartRateLaneHeight(landscape = true, hasLens = false))
        // The full-screen landscape column does not scroll: the heart-rate lane gives the lens lane its 70 dp.
        assertEquals(78.dp, dayClockHeartRateLaneHeight(landscape = true, hasLens = true))
        assertTrue(dayClockHasLens(series()))
        assertTrue(!dayClockHasLens(series().copy(secondaryPoints = listOf(point(0, null)))))
        assertTrue(!dayClockHasLens(series().copy(secondaryLabel = null)))
        // The landscape chart with a lens lays out exactly as tall as it is without one: 148 + 30 = 178 dp.
        val withLens = dayClockPlotSpec(series(), startS, endS, dayClockHeartRateLaneHeight(true, true), null, pins = true, lensInk = lensInk)
        val bare = series().copy(secondaryPoints = emptyList(), secondaryLabel = null)
        val without = dayClockPlotSpec(bare, startS, endS, dayClockHeartRateLaneHeight(true, false), null, pins = true, lensInk = lensInk)
        assertEquals(178f, layoutComposite(withLens.toCompositePlotSpec(preparePlot(withLens, 400)), 400f, 1f).height, 0.001f)
        assertEquals(178f, layoutComposite(without.toCompositePlotSpec(preparePlot(without, 400)), 400f, 1f).height, 0.001f)
    }

    @Test
    fun theLensCaptionNamesItsScaleAndUnit() {
        assertEquals("Burn · 0–15 kcal/m", dayClockLensCaption("Burn", YAxisDomain(0.0, 15.0), "kcal/m"))
        assertEquals("Stress · 0–120", dayClockLensCaption("Stress", YAxisDomain(0.0, 120.0), ""))
    }

    @Test
    fun theEngineDrawsHeartRateOverTheLensLaneAndReadsBoth() {
        val spec = dayClockPlotSpec(series(), startS, endS, 148.dp, null, pins = true, lensInk = lensInk)
        val composite = spec.toCompositePlotSpec(preparePlot(spec, 400))
        val (lane, lens) = composite.lanes
        assertEquals(listOf("plot", "lower"), composite.lanes.map { it.id })
        assertEquals(CompositeLaneSpec.Kind.Line, lane.kind)
        assertEquals(listOf("hr", "caffeine"), lane.series.map { it.id })
        assertEquals(0, lane.readSeries)
        assertEquals("bpm", lane.unit)
        assertEquals(40.0..160.0, lane.values)
        assertTrue(composite.showsRuler)
        // The lens lane: its own scale, its caption in the header strip, its ink.
        assertEquals(CompositeLaneSpec.Kind.Line, lens.kind)
        assertEquals(listOf("lens"), lens.series.map { it.id })
        assertEquals("Stress", lens.label)
        assertEquals("Stress · 0–120", lens.caption)
        assertEquals(0.0..120.0, lens.values)
        assertEquals(GoosePlotHeight.Lens.dp, lens.height)
        assertEquals(lensInk, lens.series.single().colorOverride)
        // The callout reads heart rate in bpm and the lens in its own numbers.
        assertTrue(compositeReading(composite, startS * 1000L).endsWith(" · 60 bpm · Stress 20"))
        // The chart grows by the lane gap, the lens header strip and the lens lane: 148 + 6 + 16 + 48 + 30 ruler = 248 dp.
        assertEquals(248f, layoutComposite(composite, 400f, 1f).height, 0.001f)
        assertEquals(178f, layoutComposite(composite.copy(lanes = listOf(lane)), 400f, 1f).height, 0.001f)
    }

    @Test
    fun aScrubReadsTheGridPointWhoseColumnItFallsIn() {
        val domain = (startS * 1000L)..(endS * 1000L)
        assertEquals(0, dayClockGridIndexAt(domain.first, domain))
        assertEquals(0, dayClockGridIndexAt(domain.first - 1_000L, domain))
        assertEquals(144, dayClockGridIndexAt(domain.first + 43_200_000L, domain))
        assertEquals(DAY_GRID_POINTS - 1, dayClockGridIndexAt(domain.last, domain))
    }

    @Test
    fun eachDoseClusterIsMarkedAtItsFirstDose() {
        val cluster = listOf(OnBoardDoseMark("A", "caffeine", "Caffeine", "80 mg", startS + 21_600L, "06:00"))
        assertEquals(
            listOf(PlotEntryMark((startS + 21_600L) * 1000L, "0", "Caffeine 80 mg at 06:00", listOf("caffeine"))),
            dayClockEntryMarks(series(), listOf(cluster)),
        )
        assertEquals(emptyList<PlotEntryMark>(), dayClockEntryMarks(series(), emptyList()))
    }
}
