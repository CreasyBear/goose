package com.noop.ui.trends

import com.noop.corebridge.DoseWeekQuery
import com.noop.corebridge.ExposureQuery
import com.noop.corebridge.NightComparisonQuery
import com.noop.corebridge.TrendsAdapter
import com.noop.corebridge.TrendsQuery
import com.noop.corebridge.WakeReading
import java.time.LocalDate
import java.time.ZoneId
import com.noop.data.GoldenSnapshotContract
import com.noop.data.TrendLane
import com.noop.data.TrendMetric
import com.noop.ui.designsystem.CompositeLaneSpec
import com.noop.ui.designsystem.GooseDarkTokens
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.designsystem.Signal
import com.noop.ui.designsystem.laneY
import com.noop.ui.designsystem.layoutComposite
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Trends plot labels as pure geometry over the engine's own lane frames (`layoutComposite`): the scale column at
 * 360, 393 and 412 dp phones. Text is measured by a fixed advance per character, so the numbers are the geometry's.
 */
class ExposurePhysiologyPlotLabelsTest {
    @Test fun calendarWindowsPreserveIdentityAndRejectInterchangedSpans() {
        val end = LocalDate.of(2026, 3, 8)
        val short = TrendsQuery(end, ZoneId.of("Australia/Perth"), 21, "melatonin_ir")
        val long = short.copy(days = 90)
        val levels = ExposureQuery(end, short.zone, 30, requireNotNull(short.compoundId))
        assertEquals(end.minusDays(20), short.first)
        assertEquals(end.minusDays(89), long.first)
        assertEquals(long.compoundId, levels.copy(days = 90).compoundId)
        assertTrue(runCatching { short.copy(days = 30) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { levels.copy(days = 21) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { DoseWeekQuery(end, 21) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun missingOpenExcludedAndUnreadNightsStayGapsWhileZeroIsMeasured() {
        val end = LocalDate.of(2026, 3, 8)
        val window = TrendsQuery(end, ZoneId.of("UTC"), 21, null)
        val query = NightComparisonQuery(window, setOf(end.minusDays(1)), setOf(end))
        val values = List<Double?>(21) { if (it == 1) null else it.toDouble() }
        val compared = TrendsAdapter.nightComparisons(query, values)
        assertEquals(21, compared.size)
        assertEquals(0.0, requireNotNull(compared[0]), 0.0)
        assertNull(compared[1])
        assertNull(compared[19])
        assertNull(compared[20])
        assertTrue(TrendsAdapter.nightComparisons(query.copy(excluded = null), values).all { it == null })
        assertTrue(runCatching { TrendsAdapter.nightComparisons(query, values.drop(1)) }.isFailure)
        val history = TrendsHistory.live(listOf("melatonin_ir" to 1L), emptyList(), window.zone, emptyMap(), nightsUnavailable = true)
        assertTrue(history.nightDays("melatonin_ir")?.notLoaded == true)
        assertTrue(AlignedNightsReading(history, "melatonin_ir").status is AlignedNightsReading.Status.NotLoaded)
    }

    @Test fun aDoseUsesTheNextMorningWithoutLookingBeyondTheAnchor() {
        val end = LocalDate.of(2026, 3, 8)
        val mornings = mapOf(
            end to WakeReading(true, 54.0),
            end.minusDays(1) to WakeReading(true, Double.NaN),
            end.minusDays(2) to WakeReading(true, 0.0),
            end.minusDays(3) to WakeReading(true, null),
            end.plusDays(1) to WakeReading(true, 99.0),
        )
        for (span in listOf(7, 30)) {
            val entries = TrendsAdapter.nightsAfterDoses(DoseWeekQuery(end, span), mornings)
            assertEquals(span, entries.size)
            assertTrue(entries[span - 6].pending)
            assertFalse(entries[span - 5].pending)
            assertNull(entries[span - 5].restingHrBpm)
            assertEquals(0.0, requireNotNull(entries[span - 4].restingHrBpm), 0.0)
            assertNull(entries[span - 3].restingHrBpm)
            assertEquals(end, entries[span - 2].wake)
            assertEquals(54.0, requireNotNull(entries[span - 2].restingHrBpm), 0.0)
            assertTrue(entries.last().pending)
            assertNull(entries.last().restingHrBpm)
        }
    }

    private val density = 2.625f
    private fun dp(v: Float) = v * density

    /** 7 dp a character: wider than the 12 sp axis face's digits, so the bounds below hold for the real face too. */
    private val advance: (String) -> Float = { dp(7f) * it.length }
    private val lineHeight = dp(16f)
    private val spacing = maxOf(lineHeight, dp(12f))
    private val gap = dp(4f)

    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir.parentFile != null && !File(dir, "spec/golden-snapshots").isDirectory) dir = dir.parentFile
        return dir
    }

    private fun model(id: String, days: Int): ExposurePhysiologyModel {
        val s = GoldenSnapshotContract.decode(File(repoRoot(), "spec/golden-snapshots/$id.json").readText())
        val history = TrendsHistory.fromGolden(s)
        return ExposurePhysiologyModel.fromGolden(s.trends, days, history.compounds, history.calibration.isCalibrated)
    }

    private val twelve by lazy { model("01_twelve_simultaneous_multi_route", 21) }

    /** The instrument's content width on a phone: page edges 2 x 16 dp, the slab's padding 2 x 12 dp. */
    private fun fullWidth(phoneDp: Int) = dp(phoneDp - 32f - 24f)

    // ---- T2: each lane shows its scale ---------------------------------------------------------------------------

    @Test
    fun eachLaneScaleIsTheWindowsHighAndLowInTheLanesWords() {
        val scales = twelve.laneScales
        assertEquals(
            mapOf(
                TrendLane.HRV.name to ("56" to "46"),
                TrendLane.RESTING_HR.name to ("59" to "55"),
                TrendLane.SLEEP.name to ("7.2h" to "6.8h"),
                TrendLane.RECOVERY.name to ("81" to "61"),
                TrendMetric.STRAIN.name to ("15.0" to "9.0"),
                TrendLane.SPO2.name to ("98" to "95"),
            ),
            scales.mapValues { it.value.highText to it.value.lowText },
        )
        assertFalse("the exposure lane has no scale", scales.containsKey(ExposurePhysiologyModel.EXPOSURE_ID))
        assertEquals("10.5h", PhysioSeries.scaleText(TrendLane.SLEEP.name, 630.0))
        val empty = PhysioSeries(TrendLane.HRV.name, "HRV", "ms", com.noop.ui.designsystem.Signal.Neutral, listOf(null, null))
        assertEquals(null, empty.scale())
    }

    @Test
    fun theGutterIsTheWidestLabelPlusTheGapAndNeverUnderTheMinimum() {
        val minimum = dp(40f)
        assertEquals(minimum, CompositeLabelLayout.gutterPx(listOf(dp(12f), dp(20f)), gap, minimum), 0f)
        assertEquals(minimum, CompositeLabelLayout.gutterPx(emptyList(), gap, minimum), 0f)
        // A `10.5h` high, wider than the minimum allows, widens the column instead of being cut.
        val wide = advance("10.5h") + dp(10f)
        val gutter = CompositeLabelLayout.gutterPx(listOf(wide, dp(8f)), gap, minimum)
        assertTrue(gutter >= wide + gap)
        assertEquals("whole pixels", gutter, kotlin.math.ceil(gutter), 0f)
    }

    @Test
    fun scaleLabelsSitInTheGutterInsideTheirLaneAndApart() {
        val spec = twelve.spec()
        val scales = twelve.laneScales
        val gutter = CompositeLabelLayout.gutterPx(
            scales.values.flatMap { listOf(it.highText, it.lowText) }.map(advance), gap, dp(40f),
        )
        for (phone in listOf(360, 393, 412)) {
            val full = fullWidth(phone)
            val plot = full - gutter
            val layout = layoutComposite(spec, plot, density)
            val marks = CompositeLabelLayout.scaleMarks(spec, layout, scales, full, lineHeight, spacing, advance)
            assertEquals("$phone: a high and a low on each of the six physiology lanes", 12, marks.size)
            assertTrue(marks.none { it.laneId == ExposurePhysiologyModel.EXPOSURE_ID })
            for (mark in marks) {
                val frame = layout.lanes.first { spec.lanes[it.index].id == mark.laneId }
                assertTrue("$phone ${mark.text}: starts right of the plot, past the gap", mark.left >= plot + gap - 0.5f)
                assertTrue("$phone ${mark.text}: ends at the card's edge", mark.left + advance(mark.text) <= full + 0.5f)
                assertTrue("$phone ${mark.text}: inside its lane", mark.y - lineHeight / 2 >= frame.top - 0.5f && mark.y + lineHeight / 2 <= frame.bottom + 0.5f)
            }
            marks.groupBy { it.laneId }.values.forEach { pair ->
                assertEquals(2, pair.size)
                assertTrue("$phone: high above low, at least 12 dp apart", pair[1].y - pair[0].y >= spacing - 0.5f)
                assertTrue(pair[1].y - pair[0].y >= dp(12f))
            }
            val ordered = marks.sortedBy { it.y }
            ordered.zipWithNext().forEach { (a, b) -> assertTrue("$phone: ${a.text} and ${b.text} never touch", b.y - a.y >= lineHeight - 0.5f) }
        }
    }

    @Test
    fun aFlatLaneOrAShortRectPrintsTheHighAlone() {
        val spec = twelve.spec()
        val layout = layoutComposite(spec, dp(260f), density)
        val flat = mapOf(TrendLane.HRV.name to LaneScale(50.0, 50.0, "50", "50"))
        assertEquals(listOf("50"), CompositeLabelLayout.scaleMarks(spec, layout, flat, dp(300f), lineHeight, spacing, advance).map { it.text })
        val tall = dp(30f)
        val short = CompositeLabelLayout.scaleMarks(spec, layout, twelve.laneScales, dp(300f), tall, tall, advance)
        assertTrue("a 48 dp lane cannot hold two 30 dp lines apart", short.groupBy { it.laneId }.values.all { it.size == 1 })
    }

    // ---- T4 with T-ink: the exposure lane is honest -------------------------------------------------------------

    private val metrics = CompositeLabelLayout.NameMetrics(pillHeight = dp(16f), inset = dp(4f), spacing = dp(8f), clearance = dp(4f))

    @Test
    fun theExposureLaneIsLinesInEachCompoundsChipInkOverItsPeakSpan() {
        val lane = twelve.exposureLane(emptySet(), GooseDarkTokens)!!
        assertEquals(CompositeLaneSpec.Kind.Line, lane.kind)
        val chips = TrendsCompounds.hues(twelve.compounds, GooseDarkTokens)
        lane.series.forEach { assertEquals("${it.id}: series fill is the chip's dot", chips[TrendsCompounds.key(it.id)], it.colorOverride) }
        val tallest = CompositeLabelLayout.stackTops(lane, twelve.domain).values.max()
        assertEquals(0.0, lane.values.start, 0.0)
        assertTrue("the lane spans at least the tallest day ($tallest)", lane.values.endInclusive >= tallest)
        assertNull("nothing drawn, no lane", twelve.exposureLane(twelve.exposure.map { it.compoundId }.toSet(), GooseDarkTokens))
    }

    @Test
    fun theLeadersAreTheThreeLargestSummedSharesNeverAZeroOneTiesById() {
        assertEquals(
            listOf("testosterone_cyp_im", "semaglutide_sc", "tirzepatide_sc"),
            twelve.exposureLeaders(emptySet()).map { it.compoundId },
        )
        val leaders = twelve.exposureLeaders(emptySet())
        leaders.forEach { assertEquals(TrendsCompounds.name(it.compoundId), it.name) }
        assertEquals("testosterone peaks on day 19", twelve.ms(19), leaders.first().peakMs)
        assertEquals(
            "a hidden compound is never named",
            listOf("semaglutide_sc", "tirzepatide_sc", "estradiol_td"),
            twelve.exposureLeaders(setOf("testosterone_cyp_im")).map { it.compoundId },
        )
        assertEquals(1, twelve.exposureLeaders(emptySet(), limit = 1).size)
        assertTrue(twelve.exposureLeaders(emptySet(), limit = 0).isEmpty())

        val start = java.time.LocalDate.parse("2026-03-01")
        fun series(id: String, shares: List<Double?>) = ExposureSeries(id, shares, emptySet())
        val physio = listOf(PhysioSeries(TrendLane.HRV.name, "HRV", "ms", Signal.Neutral, List(3) { 50.0 }))
        val model = ExposurePhysiologyModel(
            3, start, physio,
            listOf(series("b_compound", listOf(50.0, 50.0, null)), series("a_compound", listOf(100.0, 0.0, 0.0)), series("zero", listOf(0.0, 0.0, 0.0))),
            emptyList(), showsBands = false,
        )
        assertEquals("ties by id, a zero total never named", listOf("a_compound", "b_compound"), model.exposureLeaders(emptySet()).map { it.compoundId })
        assertEquals(model.ms(0), model.exposureLeaders(emptySet()).first { it.compoundId == "b_compound" }.peakMs)
    }

    private fun names(phone: Int, spec: com.noop.ui.designsystem.CompositePlotSpec = twelve.spec()): Pair<com.noop.ui.designsystem.CompositeLayout, List<CompositeLabelLayout.NameMark>> {
        val gutter = CompositeLabelLayout.gutterPx(
            twelve.laneScales.values.flatMap { listOf(it.highText, it.lowText) }.map(advance), gap, dp(40f),
        )
        val layout = layoutComposite(spec, fullWidth(phone) - gutter, density)
        val marks = CompositeLabelLayout.nameMarks(spec, layout, twelve.exposureLeaders(emptySet()), metrics, advance("Exposure"), width = advance)
        return layout to marks
    }

    private fun overlaps(a: CompositeLabelLayout.NameMark, b: CompositeLabelLayout.NameMark) =
        a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom

    @Test
    fun threeNamesAreNamedOnTheLaneAndNoneCoversABarACaptionOrAnotherName() {
        val spec = twelve.spec()
        val lane = spec.lanes.first { it.id == ExposurePhysiologyModel.EXPOSURE_ID }
        for (phone in listOf(360, 393, 412)) {
            val (layout, marks) = names(phone, spec)
            val frame = layout.lanes.first { spec.lanes[it.index].id == ExposurePhysiologyModel.EXPOSURE_ID }
            assertEquals("$phone: the three leaders are named", listOf("testosterone_cyp_im", "semaglutide_sc", "tirzepatide_sc"), marks.map { it.leader.compoundId })
            val halfDay = layout.width / (twelve.count - 1) / 2
            val tops = CompositeLabelLayout.stackTops(lane, spec.domain)
            for (mark in marks) {
                assertTrue("$phone ${mark.leader.name}: inside the plot", mark.left >= -0.5f && mark.right <= layout.width + 0.5f)
                assertTrue("$phone ${mark.leader.name}: inside the lane and its strip", mark.top >= frame.labelTop - 0.5f && mark.bottom <= frame.bottom + 0.5f)
                assertTrue("$phone: wide enough for the name", mark.right - mark.left >= advance(mark.leader.name) + 2 * metrics.inset - 0.5f)
                if (mark.bottom <= frame.top + 0.5f) {
                    assertTrue("$phone ${mark.leader.name}: clear of the lane's caption", mark.left >= advance("Exposure") + metrics.spacing - 0.5f)
                } else {
                    tops.forEach { (epochMs, total) ->
                        if (laneY(total, lane.values, frame) < mark.bottom + 1) {
                            val x = layout.width * (epochMs - spec.domain.first).toFloat() / (spec.domain.last - spec.domain.first)
                            assertTrue("$phone ${mark.leader.name}: over the bar at $x", mark.right <= x - halfDay + 0.5f || mark.left >= x + halfDay - 0.5f)
                        }
                    }
                }
            }
            for (i in marks.indices) for (j in i + 1 until marks.size) assertFalse("$phone: two names overlap", overlaps(marks[i], marks[j]))
        }
    }

    @Test
    fun theStripHoldsANameLineOneDevicePixelTallerAndNoTaller() {
        val spec = twelve.spec()
        val layout = layoutComposite(spec, dp(264f), density)
        val frame = layout.lanes.first { spec.lanes[it.index].id == ExposurePhysiologyModel.EXPOSURE_ID }
        val header = frame.top - frame.labelTop
        fun inStrip(pill: Float) = CompositeLabelLayout.nameMarks(
            spec, layout, twelve.exposureLeaders(emptySet()), metrics.copy(pillHeight = pill), advance("Exposure"), width = advance,
        ).count { (it.top + it.bottom) / 2 < frame.top }
        val exact = inStrip(header)
        assertTrue("a measured line exactly the strip's height is named in the strip", exact >= 1)
        assertEquals("one device pixel of rounding still fits", exact, inStrip(header + 1f))
        assertEquals("two pixels taller does not", 0, inStrip(header + 2f))
    }

    @Test
    fun noNameSitsOnAMarkerLineOrAHatchAndNamesStepAsideWhileScrubbing() {
        val peak = twelve.exposureLeaders(emptySet()).first().peakMs
        val marker = PlotSpec.VerticalMarker(peak, "Shift +8 ms", Signal.Warning, dashed = true, pillAtTop = true)
        val hole = twelve.ms(2)..twelve.ms(9)
        val spec = twelve.spec().copy(markers = listOf(marker), gaps = listOf(hole))
        for (phone in listOf(360, 393, 412)) {
            val (layout, marks) = names(phone, spec)
            val x = layout.width * (peak - spec.domain.first).toFloat() / (spec.domain.last - spec.domain.first)
            val holeLeft = layout.width * (hole.first - spec.domain.first).toFloat() / (spec.domain.last - spec.domain.first)
            val holeRight = layout.width * (hole.last - spec.domain.first).toFloat() / (spec.domain.last - spec.domain.first)
            assertTrue("$phone: names still placed", marks.isNotEmpty())
            marks.forEach { mark ->
                assertTrue("$phone ${mark.leader.name}: on the marker line", mark.right <= x - metrics.clearance + 0.5f || mark.left >= x + metrics.clearance - 0.5f)
                if (mark.top >= layout.lanes.first().top - 0.5f) {
                    assertTrue("$phone ${mark.leader.name}: over the hatch", mark.right <= holeLeft + 0.5f || mark.left >= holeRight - 0.5f)
                }
            }
        }
        val leaders = twelve.exposureLeaders(emptySet())
        assertEquals(leaders, CompositeLabelLayout.shownLeaders(leaders, scrubbing = false))
        assertTrue(CompositeLabelLayout.shownLeaders(leaders, scrubbing = true).isEmpty())
    }

    @Test
    fun theNearestFreeSpanAvoidsEveryBlockAndTouchingIsClear() {
        val free = CompositeLabelLayout.nearestFree(10f, 50f, 0f, 100f, listOf(40f..60f))!!
        assertTrue(free.endInclusive <= 40f || free.start >= 60f)
        assertEquals(30f, free.start, 1e-3f)
        assertEquals(40f, free.endInclusive, 1e-3f)
        assertEquals(0f..10f, CompositeLabelLayout.nearestFree(10f, -20f, 0f, 100f, emptyList()))
        assertNull(CompositeLabelLayout.nearestFree(10f, 50f, 0f, 100f, listOf(0f..45f, 50f..100f)))
        assertNull(CompositeLabelLayout.nearestFree(120f, 50f, 0f, 100f, emptyList()))
    }

    @Test
    fun usesHeaderLegendIsFalseWhenAllThreeFitAndTrueWhenMarkersSliceNarrow1Point3xPlot() {
        val (_, fittingMarks) = names(412)
        assertFalse(CompositeLabelLayout.usesHeaderLegend(twelve.exposureLeaders(emptySet()), fittingMarks))

        val spec = twelve.spec().copy(
            markers = listOf(
                PlotSpec.VerticalMarker(twelve.ms(7), "Shift 1", Signal.Warning, dashed = true, pillAtTop = true),
                PlotSpec.VerticalMarker(twelve.ms(14), "Shift 2", Signal.Warning, dashed = true, pillAtTop = true),
            ),
        )
        val scaledAdvance: (String) -> Float = { dp(9.5f) * it.length }
        val gutter = CompositeLabelLayout.gutterPx(
            twelve.laneScales.values.flatMap { listOf(it.highText, it.lowText) }.map(scaledAdvance), gap, dp(40f),
        )
        val layout = layoutComposite(spec, fullWidth(412) - gutter, density, fontScale = 1.3f)
        val leaders = listOf(
            ExposureLeader("magnesium_l_threonate", "Mg Threonate", twelve.ms(10)),
            ExposureLeader("tirzepatide_sc", "Tirzepatide", twelve.ms(4)),
            ExposureLeader("caffeine", "Caffeine", twelve.ms(18)),
        )
        val scaledMetrics = CompositeLabelLayout.NameMetrics(
            pillHeight = dp(21f), inset = dp(4f), spacing = dp(8f), clearance = dp(4f),
        )
        val placed = CompositeLabelLayout.nameMarks(
            spec, layout, leaders, scaledMetrics, scaledAdvance("Exposure"), width = scaledAdvance,
        )
        assertTrue(
            "expected Mg Threonate to drop out when 2 markers slice a 412 dp 1.3x plot, placed=${placed.map { it.leader.name }}",
            CompositeLabelLayout.usesHeaderLegend(leaders, placed),
        )
    }
}
