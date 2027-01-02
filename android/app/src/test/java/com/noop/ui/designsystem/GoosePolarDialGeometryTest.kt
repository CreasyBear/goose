package com.noop.ui.designsystem

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

/** The polar dial's pure geometry: where a radial mark may run, and where the face's time pill sits. */
class GoosePolarDialGeometryTest {
    private val hour = 3_600_000L
    private val start = LocalDate.of(2026, 12, 18).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    private val end = start + 24 * hour
    private val labelAngles = polarHourTicks(start, end, ZoneOffset.UTC).filter { it.label != null }.map { it.angleDeg }
    private val numeralInner = 100f
    private val tickInner = 130f
    private val halfTurn = 5.0

    private fun spans(atHour: Double, inner: Float = 60f, outer: Float = 160f, angles: List<Double> = labelAngles) =
        polarRadialSpans(polarAngleDeg(start + (atHour * hour).toLong(), start, end), inner, outer, angles, numeralInner, tickInner, halfTurn)

    @Test
    fun aMarkBesideAnHourNumeralSkipsTheNumeralBand() {
        // 22:00 carries a numeral: the mark stops at the band and resumes at the ticks.
        val at22 = spans(22.0)
        assertEquals(listOf(60f..numeralInner, tickInner..160f), at22)
        assertEquals(numeralInner, at22[0].endInclusive, 0f)
        assertEquals(tickInner, at22[1].start, 0f)
        // 23:00 has no numeral (labels are on even hours), and 22:15 is within the numeral's half-width.
        assertEquals(listOf(60f..160f), spans(23.0))
        assertEquals(2, spans(22.25).size)
        // 00:00 sits at the top (-90°): the comparison wraps the turn.
        assertEquals(2, spans(0.0).size)
        assertEquals(2, polarRadialSpans(270.0, 60f, 160f, labelAngles, numeralInner, tickInner, halfTurn).size)
    }

    @Test
    fun aMarkThatNeverReachesTheBandOrAFaceWithoutNumeralsIsWhole() {
        assertEquals(listOf(60f..90f), spans(22.0, outer = 90f))
        assertEquals(listOf(140f..160f), spans(22.0, inner = 140f))
        assertEquals(listOf(60f..160f), spans(22.0, angles = emptyList()))
        // A mark inside the band only keeps its part past the ticks; an empty stretch draws nothing.
        assertEquals(listOf(tickInner..140f), spans(22.0, inner = 110f, outer = 140f))
        assertEquals(emptyList<ClosedFloatingPointRange<Float>>(), spans(22.0, inner = 160f, outer = 60f))
    }

    /**
     * The face's time pill sits midway between the well and the hour numerals, and when that band is too narrow it moves
     * toward the numerals, never into the well. Today at 360 dp with three rings: tick ring 135 dp, numerals at 118 dp
     * (16 dp tall, inner edge 110), well 92: the pill (16 dp) is centred at 101, 1 dp clear of the well.
     */
    @Test
    fun theTimePillNeverEntersTheWell() {
        assertEquals(101f, polarCalloutRadius(numeralInner = 110f, wellRadius = 92f, height = 16f), 1e-4f)
        assertEquals(1f, polarCalloutRadius(110f, 92f, 16f) - 16f / 2 - 92f, 1e-4f)
        // At font scale 1.3 the numerals and the pill are 20.8 dp: the band is 15.6 dp, so the pill sits on the well's edge.
        val tall = polarCalloutRadius(numeralInner = 118f - 10.4f, wellRadius = 92f, height = 20.8f)
        assertEquals(92f, tall - 20.8f / 2, 1e-3f)
        // The base's well (0.52 of the side) leaves a wide band: the midpoint, as before.
        assertEquals((110f + 83.2f) / 2, polarCalloutRadius(110f, 83.2f, 16f), 1e-4f)
    }
}
