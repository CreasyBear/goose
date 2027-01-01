package com.noop.ui.designsystem

import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Slice 1 geometry engine on the host JVM: polar angle mapping, Cartesian lane layout, ruler label collision,
 * honest gaps, concentric radii and the delta spectrum's active tick.
 */
class GeometryEngineTest {
    private val hour = 3_600_000L
    private val newYork = ZoneId.of("America/New_York")

    // ---- GoosePolarDial: (r, theta) ----------------------------------------------------------------------------

    @Test
    fun polarDayStartsAtTopAndRunsClockwise() {
        val day = PolarDialSpec.biologicalDay(LocalDate.of(2026, 12, 18), newYork)
        assertEquals(24 * hour, day.last - day.first)
        assertEquals(-90.0, polarAngleDeg(day.first, day.first, day.last), 1e-9)
        assertEquals(0.0, polarAngleDeg(day.first + 6 * hour, day.first, day.last), 1e-9)
        assertEquals(90.0, polarAngleDeg(day.first + 12 * hour, day.first, day.last), 1e-9)
        assertEquals(180.0, polarAngleDeg(day.first + 18 * hour, day.first, day.last), 1e-9)
        assertEquals(270.0, polarAngleDeg(day.last, day.first, day.last), 1e-9)
        // Screen y grows downward: top is (0, -r), right (r, 0), bottom (0, r), left (-r, 0).
        assertEquals(day.first, polarEpochAt(0f, -100f, day.first, day.last))
        assertEquals(day.first + 6 * hour, polarEpochAt(100f, 0f, day.first, day.last))
        assertEquals(day.first + 12 * hour, polarEpochAt(0f, 100f, day.first, day.last))
        assertEquals(day.first + 18 * hour, polarEpochAt(-100f, 0f, day.first, day.last))
    }

    @Test
    fun polarDialSpansTheRealLengthOfADstBiologicalDay() {
        val spring = PolarDialSpec.biologicalDay(LocalDate.of(2026, 3, 8), newYork)
        val fall = PolarDialSpec.biologicalDay(LocalDate.of(2026, 11, 1), newYork)
        assertEquals(23 * hour, spring.last - spring.first)
        assertEquals(25 * hour, fall.last - fall.first)
        // Noon wall clock is 11 elapsed hours into the short day and 13 into the long one; each maps by real time.
        val springNoon = ZonedDateTime.of(2026, 3, 8, 12, 0, 0, 0, newYork).toInstant().toEpochMilli()
        assertEquals(-90.0 + 11.0 / 23 * 360, polarAngleDeg(springNoon, spring.first, spring.last), 1e-9)
        val fallNoon = ZonedDateTime.of(2026, 11, 1, 12, 0, 0, 0, newYork).toInstant().toEpochMilli()
        assertEquals(-90.0 + 13.0 / 25 * 360, polarAngleDeg(fallNoon, fall.first, fall.last), 1e-9)
        assertEquals(23, polarHourTicks(spring.first, spring.last, newYork).size)
        assertEquals(25, polarHourTicks(fall.first, fall.last, newYork).size)
        val ordinary = PolarDialSpec.biologicalDay(LocalDate.of(2026, 12, 18), newYork)
        val labels = polarHourTicks(ordinary.first, ordinary.last, newYork).mapNotNull { it.label }
        assertEquals((0..22 step 2).map { "%02d".format(it) }, labels)
        // The repeated 01:00 of the long day never labels twice; every label appears at most once.
        val fallLabels = polarHourTicks(fall.first, fall.last, newYork).mapNotNull { it.label }
        assertEquals(fallLabels.distinct(), fallLabels)
        assertEquals("00", fallLabels.first())
    }

    @Test
    fun polarAdapterTurnsLaneRunsIntoArcsAndNeverBridgesANull() {
        val model = PlotSpec(
            PlotSpec.Mode.Circular24h, 0L..24 * hour,
            listOf(PlotSpec.Lane("sleep", Signal.Sleep, listOf(0L, 2L, 3L, 5L).map { PlotSpec.Sample(it * hour, if (it == 3L) null else 1.0) })),
            spoken = "Dial",
        )
        val arcs = model.toPolarDialSpec(preparePlot(model, 96)).arcs
        assertEquals(listOf(PolarArc(0L, 2 * hour, Signal.Sleep, 0)), arcs)
    }

    // ---- GooseCartesianPlot: (x, y) ----------------------------------------------------------------------------

    private fun lane(id: String, values: List<Double?>, height: Int = 64) = CompositeLaneSpec(
        id, CompositeLaneSpec.Kind.Line, id,
        listOf(CompositeLaneSpec.Series(id, Signal.Recovery, values.mapIndexed { i, v -> PlotSpec.Sample(i * hour, v) })),
        height = height.dp,
    )

    @Test
    fun lanesStackUnderThePillRailAndEmptyLanesCollapse() {
        val spec = CompositePlotSpec("p", 0L..36 * hour, listOf(lane("hr", listOf(1.0, 2.0)), lane("none", listOf(null, Double.NaN)), lane("load", listOf(.5), 40)), "Plot")
        val layout = layoutComposite(spec, 412f, 2f)
        assertEquals(listOf(0, 2), layout.lanes.map { it.index })
        assertEquals(36f, layout.railBottom)
        // Each labelled lane reserves a 16 dp header strip above its curve rect: no trace ever crosses its label.
        assertEquals(36f, layout.lanes[0].labelTop)
        assertEquals(36f + 32f, layout.lanes[0].top)
        assertEquals(36f + 32f + 128f, layout.lanes[0].bottom)
        assertEquals(layout.lanes[0].bottom + 12f, layout.lanes[1].labelTop)
        assertEquals(layout.lanes[1].labelTop + 32f, layout.lanes[1].top)
        assertEquals(layout.lanes[0].labelTop, layout.plotTop)
        assertEquals(80f, layout.lanes[1].height)
        assertEquals(layout.lanes[1].bottom, layout.rulerTop)
        assertEquals(layout.rulerTop + 60f, layout.height)
        assertFalse(spec.lanes[1].hasData)
        val empty = layoutComposite(spec.copy(lanes = listOf(spec.lanes[1])), 412f, 2f)
        assertTrue(empty.collapsed)
        assertEquals(0f, empty.height)
    }

    @Test
    fun projectionMapsTimeToXAndValueToLaneY() {
        val projection = CartesianProjection(0L..36 * hour, 0f, 360f)
        assertEquals(0f, projection.x(0L), 1e-4f)
        assertEquals(180f, projection.x(18 * hour), 1e-4f)
        assertEquals(18 * hour, projection.epochAt(180f))
        val frame = LaneFrame(0, 10f, 110f)
        assertEquals(110f, laneY(0.0, 0.0..1.0, frame))
        assertEquals(60f, laneY(.5, 0.0..1.0, frame))
        assertEquals(10f, laneY(2.0, 0.0..1.0, frame))
    }

    /** A tabular label's width at a 7 px advance per glyph: every glyph the same width. */
    private fun monospaceLabelWidth(label: String): Float = label.length * 7f

    @Test
    fun rulerLabelsNeverCollideAt360And412Dp() {
        val start = ZonedDateTime.of(2026, 12, 17, 6, 0, 0, 0, newYork).toInstant().toEpochMilli()
        val domains = mapOf(
            RulerScale.Hours36 to start..(start + 36 * hour),
            RulerScale.Days21 to start..(start + 21 * 24 * hour),
            RulerScale.Days90 to start..(start + 90 * 24 * hour),
        )
        for (width in listOf(360f, 412f)) for ((scale, domain) in domains) {
            val gap = 8f
            val ticks = layoutRulerTicks(domain, scale, 0f, width, newYork, gap, 4f) { monospaceLabelWidth(it) }
            assertTrue("$scale@$width has ticks", ticks.size > 3)
            assertTrue("$scale@$width ticks are ordered", ticks.zipWithNext().all { (a, b) -> a.x < b.x })
            val spans = ticks.filter { it.label != null }.map {
                val half = monospaceLabelWidth(it.label!!) / 2 + if (it.chip) 4f else 0f
                (it.x - half)..(it.x + half)
            }
            assertTrue("$scale@$width places labels", spans.isNotEmpty())
            spans.forEach { assertTrue("$scale@$width label inside ruler", it.start >= 0f && it.endInclusive <= width) }
            spans.zipWithNext().forEach { (a, b) -> assertTrue("$scale@$width labels collide: $a $b", b.start >= a.endInclusive + gap) }
        }
        val hours = layoutRulerTicks(domains.getValue(RulerScale.Hours36), RulerScale.Hours36, 0f, 412f, newYork, 8f, 4f) { monospaceLabelWidth(it) }
        assertEquals(37, hours.size)
        val midnight = hours.single { it.chip }
        assertEquals("Dec 18", midnight.label)
        assertEquals(ZonedDateTime.of(2026, 12, 18, 0, 0, 0, 0, newYork).toInstant().toEpochMilli(), midnight.epochMs)
        assertTrue(hours.filter { it.major }.all { ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(it.epochMs), newYork).hour % 6 == 0 })
    }

    @Test
    fun gapsSpanFromTheLastReadingToTheNextAndLinesNeverBridgeThem() {
        val samples = listOf(1.0, 2.0, null, null, 3.0, Double.NaN, 4.0).mapIndexed { i, v -> PlotSpec.Sample(i * hour, v) }
        // The lone reading at 04:00 stays visible between its two gaps: touching gaps are not merged over it.
        assertEquals(listOf(hour..4 * hour, 4 * hour..6 * hour), honestGapRanges(samples, 0L..6 * hour))
        assertEquals(listOf(hour..4 * hour), honestGapRanges(samples.take(5), 0L..6 * hour))
        assertEquals(listOf(listOf(0L, hour), listOf(4 * hour), listOf(6 * hour)), honestSegments(samples).map { run -> run.map { it.epochMs } })
        assertEquals(listOf(0L..hour, hour..4 * hour), honestGapRanges(samples.take(5), 0L..6 * hour, listOf(0L..hour)))
        assertEquals(listOf(0L..4 * hour), honestGapRanges(samples.take(5), 0L..6 * hour, listOf(0L..2 * hour)))
        val trailing = listOf(PlotSpec.Sample(0L, 1.0), PlotSpec.Sample(hour, null), PlotSpec.Sample(2 * hour, null))
        assertEquals(listOf(0L..2 * hour), honestGapRanges(trailing, 0L..3 * hour))
    }

    @Test
    fun snapAndReadingStayOnTheDetentLattice() {
        assertEquals(900_000L, snapEpoch(1_000_000L, 0L, 900_000L))
        assertEquals(1_000_000L, snapEpoch(1_000_000L, 0L, null))
        val spec = CompositePlotSpec("p", 0L..36 * hour, listOf(lane("HR", listOf(60.0, null, 64.0))), "Plot", zone = ZoneId.of("UTC"))
        assertEquals("00:00 · HR 60", compositeReading(spec, 0L))
        assertEquals("01:00 · HR —", compositeReading(spec, hour))
        // A chart of levels (the Doses charts) leaves a lane with no value at the needle out, as the iPhone does, rather
        // than printing `HR —`; its zero is left out too (round 9). Fails on a dash in that reading.
        val levels = spec.copy(omitsZeroReadings = true)
        assertEquals("00:00 · HR 60", compositeReading(levels, 0L))
        assertEquals("01:00", compositeReading(levels, hour))
        // The reading's time by the phone's clock where the plot asks for it (the Doses charts, whose header prints the
        // same string): a 12-hour phone reads `12:00 AM`, never `00:00` above it. Another plot keeps its `HH:mm`.
        val twelveHour: (Long) -> String = { "12:00 AM" }
        assertEquals("12:00 AM · HR 60", compositeReading(spec.copy(readingClockFollowsPhone = true), 0L, clock = twelveHour))
        assertEquals("00:00 · HR 60", compositeReading(spec, 0L, clock = twelveHour))
    }

    /**
     * The rail's pills never cover each other (gate 2's defect: on golden 06 `Bed`, 90 minutes after `Now`, covered it
     * and `Now` read `Nov` / `No`). At 360 and 412 dp, font scale 1.0 and 1.3, on a 24-hour day with `Now` at 21:30 and
     * `Bed` at 23:00, both pills keep their whole label, at least 2 dp apart, inside the rail. Fails on the old rule
     * (each pill centred on its own line), which the control shows overlapping in every case.
     */
    @Test
    fun railPillsNeverCoverEachOther() {
        for (screenDp in listOf(360f, 412f)) for (scale in listOf(1f, 1.3f)) {
            val density = if (screenDp == 360f) 3f else 2.625f
            val width = (screenDp - 64f) * density // page edge and card padding, 16 dp each side
            // `Now` and `Bed` in the tabular axis face (about 7.2 dp a character at 12 sp), 5 dp of padding each side.
            val pill = (3 * 7.2f * scale + 10f) * density
            val now = width * (17.5f / 24f)
            val bed = width * (19f / 24f)
            val gap = 2f * density
            val lefts = railPillLefts(listOf(now, bed), listOf(pill, pill), width, gap)
            val case = "$screenDp dp x $scale"
            assertTrue(case, lefts.all { it != null })
            val (a, b) = lefts.map { it!! }
            assertTrue("$case: apart", b >= a + pill + gap - 1e-3f)
            assertTrue("$case: inside", a >= 0f && b + pill <= width + 1e-3f)
            // In drawing order, the other way round, the same places.
            assertEquals(lefts.reversed(), railPillLefts(listOf(bed, now), listOf(pill, pill), width, gap))
            // The control: centred on their own lines, the two pills overlap.
            assertTrue("$case: the old rule overlaps", (bed - pill / 2f) < (now + pill / 2f))
        }
        // Near the right edge the run moves left as a block; three pills that cannot fit drop the latest one's label.
        val edge = railPillLefts(listOf(95f, 99f), listOf(20f, 20f), 100f, 2f)
        assertEquals(listOf(58f, 80f), edge)
        val crowded = railPillLefts(listOf(10f, 30f, 50f), listOf(40f, 40f, 40f), 100f, 2f)
        assertEquals(listOf(0f, 42f, null), crowded)
        // A pill wider than the rail (as `drawVerticalMarkers` never passes one) has no whole place: no label.
        assertEquals(listOf<Float?>(null), railPillLefts(listOf(5f), listOf(120f), 100f, 2f))
    }

    /**
     * A lane's own formatter and instant rule (the iPhone's `valueFormat` and `scrubReading`). The defaults read exactly
     * as before (the nearer sample, one decimal under 10). A PK lane that sets [GooseLevelFormat.reading] and
     * [CompositeLaneSpec.ScrubReading.Linear] prints `0.016`: fails on the old rule, which printed the nearer sample
     * at one decimal (`0.0`), and on a lane that ignores either setting.
     */
    @Test
    fun aLaneReadsByItsOwnFormatterAndInstantRuleAndTheDefaultsAreUnchanged() {
        val utc = ZoneId.of("UTC")
        val values = listOf(0.0166260, 0.0160849)
        val plain = lane("Alcohol", values).copy(unit = "g/dL")
        val level = plain.copy(valueFormat = GooseLevelFormat.reading, scrubReading = CompositeLaneSpec.ScrubReading.Linear)
        fun reading(l: CompositeLaneSpec, at: Long, separator: String = CompositePlotSpec.DEFAULT_READOUT_SEPARATOR) =
            compositeReading(CompositePlotSpec("p", 0L..36 * hour, listOf(l), "Plot", zone = utc, readoutSeparator = separator), at)
        // 00:40, nearer the second sample: the default prints it at one decimal.
        assertEquals("00:40 · Alcohol 0.0 g/dL", reading(plain, 40 * 60_000L))
        // Linear at 00:40: 0.0166260 + (0.0160849 - 0.0166260) * 2/3 = 0.0162653 -> `0.016`.
        assertEquals("00:40 · Alcohol 0.016 g/dL", reading(level, 40 * 60_000L))
        assertEquals(0.0166260 + (0.0160849 - 0.0166260) * 40.0 / 60.0,
            valueAtCursor(level.series.single().samples, 40 * 60_000L, emptyList(), CompositeLaneSpec.ScrubReading.Linear)!!, 1e-15)
        // An exact hit is the sample; a separator passed by the chart joins every clause.
        assertEquals("01:00\u00A0· Alcohol 0.016 g/dL", reading(level, hour, "\u00A0· "))
        // The same guards as the nearer sample: nothing across a missing reading, a gap, or another unit.
        val holed = lane("HR", listOf(60.0, null, 64.0)).copy(scrubReading = CompositeLaneSpec.ScrubReading.Linear)
        assertEquals("00:30 · HR —", reading(holed, 30 * 60_000L))
        val samples = listOf(PlotSpec.Sample(0L, 1.0), PlotSpec.Sample(hour, 3.0))
        assertNull(valueAtCursor(samples, hour / 2, listOf(10L..20L), CompositeLaneSpec.ScrubReading.Linear))
        assertNull(valueAtCursor(listOf(samples[0], PlotSpec.Sample(hour, 3.0, unit = "x")), hour / 2, emptyList(), CompositeLaneSpec.ScrubReading.Linear))
        assertEquals(2.0, valueAtCursor(samples, hour / 2, emptyList(), CompositeLaneSpec.ScrubReading.Linear)!!, 0.0)
        // The default rule: the nearer neighbour (a tie goes to the later one, as `sampleAtCursor` breaks it).
        assertEquals(3.0, valueAtCursor(samples, hour / 2, emptyList(), CompositeLaneSpec.ScrubReading.NearerSample)!!, 0.0)
        // Outside the samples there is no reading on either rule.
        assertNull(valueAtCursor(samples, 2 * hour, emptyList(), CompositeLaneSpec.ScrubReading.Linear))
        // The formatter is one value for the process, so a lane built twice is still equal (the plot keys on it).
        assertEquals(level, plain.copy(valueFormat = GooseLevelFormat.reading, scrubReading = CompositeLaneSpec.ScrubReading.Linear))
    }

    // ---- Core-14 primitives ------------------------------------------------------------------------------------

    @Test
    fun concentricInnerRadiusIsOuterMinusPadding() {
        assertEquals(16.dp, GooseConcentricRadius.inner(24.dp, 8.dp))
        assertEquals(8.dp, GooseConcentricRadius.inner(GooseRadius.coreSlab, GooseSpacing.S16))
        assertEquals(0.dp, GooseConcentricRadius.inner(12.dp, 16.dp))
        assertEquals(GooseRadius.coreSlab - GooseSpacing.S8, GooseConcentricRadius.plotWell)
    }

    @Test
    fun deltaSpectrumTracksTheValueAndLightsNothingAtZeroOrWithoutAReading() {
        assertEquals(0, deltaSpectrumActiveTick(-30, 30, -30))
        assertEquals(5, deltaSpectrumActiveTick(-30, 30, -20))
        assertEquals(15, deltaSpectrumActiveTick(-30, 30, 0))
        assertEquals(25, deltaSpectrumActiveTick(-30, 30, 20))
        assertEquals(30, deltaSpectrumActiveTick(-30, 30, 30))
        assertEquals(25, deltaSpectrumActiveTick(-3, 3, 2))
        assertNull(deltaSpectrumActiveTick(-30, 30, null))
        assertEquals(15, deltaSpectrumActiveTick(5, 5, 5))
        assertTrue(deltaSpectrumLitTicks(-30, 30, 0).isEmpty())
        assertTrue(deltaSpectrumLitTicks(-30, 30, null).isEmpty())
        assertEquals(16..25, deltaSpectrumLitTicks(-30, 30, 20))
        assertEquals(5..14, deltaSpectrumLitTicks(-30, 30, -20))
    }

    @Test
    fun exposureAxisFormatsValuesAndFocusedSeriesLeadsReadout() {
        val utc = ZoneId.of("UTC")
        assertEquals("25 mg", formatPlotAxisLabel(2500L, 0L..5000L, PlotSpec.AxisFormat.Exposure("mg", 0.01), utc))
        assertEquals("0.016 g/dL", formatPlotAxisLabel(16L, 0L..1000L, PlotSpec.AxisFormat.Exposure("g/dL", 0.001), utc))
        val ticks = layoutAxisRuler(0L..1000L, PlotSpec.AxisFormat.Exposure("mg", 0.1), 400f, utc, 8f, 4f) { monospaceLabelWidth(it) }
        assertTrue(ticks.any { it.label == "0 mg" })
        assertTrue(ticks.any { it.label == "100 mg" })

        val peerLane = CompositeLaneSpec(
            id = "peer",
            kind = CompositeLaneSpec.Kind.Line,
            label = "Peer",
            series = listOf(CompositeLaneSpec.Series("peer", Signal.Strain, listOf(PlotSpec.Sample(0L, 10.0)), seriesId = "peer")),
        )
        val focusLane = CompositeLaneSpec(
            id = "focus",
            kind = CompositeLaneSpec.Kind.Line,
            label = "Focus",
            series = listOf(CompositeLaneSpec.Series("focus", Signal.Caffeine, listOf(PlotSpec.Sample(0L, 42.0)), seriesId = "focus")),
        )
        val composite = CompositePlotSpec(
            id = "focused",
            domain = 0L..hour,
            lanes = listOf(peerLane, focusLane),
            spoken = "Focused",
            zone = utc,
            focusedSeriesId = "focus",
        )
        assertEquals("00:00 · Focus 42 · Peer 10", compositeReading(composite, 0L))

        val rawOnly = CompositeLaneSpec(
            id = "raw",
            kind = CompositeLaneSpec.Kind.Line,
            label = "HRV",
            series = listOf(CompositeLaneSpec.Series("hrv", Signal.Recovery, emptyList(), rawSamples = listOf(PlotSpec.Sample(0L, 55.0)))),
        )
        assertTrue(rawOnly.hasData)
        val scatter = PlotSpec(
            mode = PlotSpec.Mode.Scatter,
            domain = 0L..100L,
            lanes = listOf(PlotSpec.Lane("s", Signal.Recovery, listOf(PlotSpec.Sample(50L, 0.5)), seriesId = "s")),
            spoken = "Scatter",
        )
        assertEquals(CompositeLaneSpec.Kind.Scatter, scatter.toCompositePlotSpec(preparePlot(scatter, 100)).lanes.single().kind)
    }
}
