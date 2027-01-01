package com.noop.ui.designsystem

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.noop.data.NamedWeek
import com.noop.data.NamedWeekDay
import com.noop.data.NamedWeekSummary
import com.noop.ui.journal.STRAIN_WEEK_CHART_TAG
import com.noop.ui.journal.strainWeekDayAt
import com.noop.ui.journal.strainWeekPinAt
import com.noop.ui.journal.strainWeekPlotSpec
import com.noop.ui.journal.weekTicksShowDate
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The strain week's PlotSpec, built by a pure function: the same days, values and bands the old chart drew. */
class StrainWeekPlotSpecTest {
    private val day = 86_400_000L
    private val monday = LocalDate.of(2026, 11, 30)
    private val strains = listOf(10.0, 8.4, null, 5.3, 12.0, null, null)
    private val ink = Color(0xFF64BCED)

    private fun week(start: LocalDate = monday) = NamedWeek(
        days = strains.mapIndexed { i, s -> NamedWeekDay(start.plusDays(i.toLong()), s, emptyList(), emptyList(), null) },
        history = listOf(NamedWeekSummary(start, 4, 0, 0, 0, averageStrain = 8.9)),
        reference = 6.0..11.0,
        referenceCount = 20,
        dosesReadable = true,
        followingNightRhr = null,
        nightComparisons = emptyMap(),
    )

    @Test
    fun oneBarPerDayInTheMiddleOfItsSlotOnTheStrainScale() {
        val tue = monday.plusDays(1)
        val spec = strainWeekPlotSpec(week(), tue, 9.0..13.0, pinned = false, ink = ink, zone = ZoneOffset.UTC)
        val start = monday.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        assertEquals(PlotSpec.Mode.StackedBars, spec.mode)
        assertEquals(start..(start + 7 * day), spec.domain)
        val lane = spec.lanes.single()
        assertEquals(ink, lane.colorOverride)
        assertEquals((0..6).map { start + it * day + day / 2 }, lane.samples.map { it.epochMs })
        assertEquals(strains, lane.samples.map { it.value })
        assertEquals(0.0..21.0, spec.values)
        assertEquals(114.dp, spec.height)
        assertFalse("the week labels are the day row's, not a ruler", spec.axisLabels)
        assertEquals(PlotSpec.AxisFormat.CalendarDays, spec.axisFormat)
        assertTrue(spec.scrubEnabled && spec.pinCursorOnRelease)
        assertEquals(STRAIN_WEEK_CHART_TAG, spec.id)
        assertEquals("Day strain, 8.9 average, range 5.3 to 12.0", spec.spoken)
        assertNull("no needle until a day is pinned", spec.cursor)
        assertEquals("a scrub ticks on each day, as the old chart did", ScrubFeel(slots = 7, haptics = true, holdToScrub = true, tapAgainUnpins = true, slotSteps = true), spec.scrubFeel)
        // The usual range across the week; the target over the selected day, 4 % to 96 % of its slot.
        val (usual, target) = spec.bands
        assertEquals(listOf(PlotSpec.BandPoint(start, 6.0, 11.0), PlotSpec.BandPoint(start + 7 * day, 6.0, 11.0)), usual.points)
        assertEquals(0.07f, usual.alpha)
        val tueStart = start + day
        assertEquals(
            listOf(PlotSpec.BandPoint(tueStart + (0.04 * day).toLong(), 9.0, 13.0), PlotSpec.BandPoint(tueStart + (0.96 * day).toLong(), 9.0, 13.0)),
            target.points,
        )
        // Pinned, the needle sits on the selected day's bar.
        assertEquals(tueStart + day / 2, strainWeekPlotSpec(week(), tue, null, pinned = true, ink = ink, zone = ZoneOffset.UTC).cursor)
        // No reference and no target: no band.
        assertTrue(strainWeekPlotSpec(week().copy(reference = null), tue, null, false, ink, ZoneOffset.UTC).bands.isEmpty())
    }

    @Test
    fun everyBarSurvivesTheEnginesPreparationInItsInk() {
        val spec = strainWeekPlotSpec(week(), monday, null, pinned = false, ink = ink, zone = ZoneOffset.UTC)
        val composite = spec.toCompositePlotSpec(preparePlot(spec, 400))
        val series = composite.lanes.single().series.single()
        // Seven samples, unmeasured days kept as nulls, so every bar keeps the same width (0.62 of a seventh).
        assertEquals(7, series.samples.size)
        assertEquals(strains, series.samples.map { it.value })
        assertEquals(ink, series.colorOverride)
        assertEquals(CompositeLaneSpec.Kind.StackedBars, composite.lanes.single().kind)
        assertFalse(composite.showsRuler)
    }

    @Test
    fun aScrubLandsOnTheDayWhoseSlotItIsIn() {
        val zone = ZoneOffset.UTC
        val start = monday.atStartOfDay(zone).toInstant().toEpochMilli()
        assertEquals(monday, strainWeekDayAt(week(), start - 1, zone))
        assertEquals(monday, strainWeekDayAt(week(), start, zone))
        assertEquals(monday.plusDays(1), strainWeekDayAt(week(), start + day + day / 2, zone))
        assertEquals(monday.plusDays(3), strainWeekDayAt(week(), start + 3 * day + 1, zone))
        assertEquals(monday.plusDays(6), strainWeekDayAt(week(), start + 7 * day, zone))
    }

    @Test
    fun aClearedCursorOrAFutureDayUnpinsAndAPastDayPinsItself() {
        val zone = ZoneOffset.UTC
        val start = monday.atStartOfDay(zone).toInstant().toEpochMilli()
        val thu = monday.plusDays(3)
        // TalkBack's Clear cursor sends a scrub with no instant: nothing stays pinned.
        assertNull(strainWeekPinAt(week(), null, thu, zone))
        assertEquals(monday.plusDays(1), strainWeekPinAt(week(), start + day + day / 2, thu, zone))
        assertEquals(thu, strainWeekPinAt(week(), start + 3 * day + day / 2, thu, zone))
        assertNull("a day after today is never pinned", strainWeekPinAt(week(), start + 4 * day + day / 2, thu, zone))
    }

    @Test
    fun theWeekLabelsAreWeekdayAndDateWhenTheyFitElseTheWeekdayAlone() {
        // A slot wider than the widest weekday-and-date label shows that form.
        assertTrue(weekTicksShowDate(139f, 104f, 66f))
        assertTrue("exactly as wide as the slot still fits", weekTicksShowDate(104f, 104f, 66f))
        // A slot narrower than it (360 dp at a large font): every day shows its weekday alone.
        assertFalse(weekTicksShowDate(120f, 135f, 86f))
        assertFalse("neither fits: the shorter form", weekTicksShowDate(60f, 135f, 86f))
    }

    @Test
    fun aWeekWithAClockChangeKeepsSevenEvenSlots() {
        // US clocks go forward on Sunday 8 March 2026.
        val zone = ZoneId.of("America/New_York")
        val dst = LocalDate.of(2026, 3, 2)
        val spec = strainWeekPlotSpec(week(dst), dst, null, pinned = false, ink = ink, zone = zone)
        assertEquals(7 * day, spec.domain.last - spec.domain.first)
        spec.lanes.single().samples.forEachIndexed { i, sample ->
            assertEquals(dst.plusDays(i.toLong()), strainWeekDayAt(week(dst), sample.epochMs, zone))
        }
    }
}
