package com.noop.ui.strain

import com.noop.domain.TimedDatum

import com.noop.analytics.RouteMath
import com.noop.location.RoutePoint
import com.noop.prefs.UnitSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.floor
import kotlin.math.roundToInt

/** DESIGN-SPEC-R5 §6.2a / §6.2 / §6.3 goldens on synthetic fixtures (no device data). */
class WorkoutDetailGoldenTest {

    private val startS = 1_796_000_000L

    // ---- §6.2 06h: imperial split pace and per-mile BPM from the same HR series ----

    private val stepDeg = 0.00005
    private val stepM = RouteMath.haversineMeters(RouteMath.LatLng(0.0, 0.0), RouteMath.LatLng(stepDeg, 0.0))

    @Test
    fun `imperial splits golden - pace per mile and each mile's BPM is the series mean over its time`() {
        val dtS = 2L
        val points = (0 until 2200).map { RoutePoint(it * stepDeg, 0.0, (startS + it * dtS) * 1000L) } // ~12.2 km, ~7.6 mi
        fun bpm(ts: Long) = 120.0 + (ts - startS) / 37.0 // a steady climb: every mile's mean differs
        val samples = (startS..startS + 2200 * dtS).map { TimedDatum(it, bpm(it)) }
        val model = CannedZones.OF_200
        val r = WorkoutSplitMath.compute(points, WorkoutSplitMath.unitMeters(UnitSystem.IMPERIAL), samples, model)!!

        val speed = stepM / dtS
        val mileS = WorkoutSplitMath.METERS_PER_MILE / speed
        val full = r.splits.filter { it.full }
        assertEquals(floor(r.totalDistanceM / WorkoutSplitMath.METERS_PER_MILE).toInt(), full.size)
        full.forEach { s ->
            // Pace: an independent mm:ss of seconds per mile at the fixture's constant speed.
            val secs = mileS.roundToInt()
            assertEquals("${secs / 60}:${(secs % 60).toString().padStart(2, '0')} /mi", com.noop.domain.UnitFormatter.paceFromSecPerKm(s.paceSecPerKm, UnitSystem.IMPERIAL))
            // BPM: the hold-value mean of the 1 Hz series over the mile's own active span, integrated at 10 ms.
            val a = startS + (s.index - 1) * mileS
            val b = a + mileS
            var t = a
            var sum = 0.0
            while (t < b) { sum += bpm(floor(t).toLong()) * 0.01; t += 0.01 }
            val expected = (sum / (b - a)).roundToInt()
            assertEquals("mile ${s.index} BPM", expected, WorkoutSplitMath.splitBpm(s))
        }
        // Live and detail round the same split the same way (B7 parity).
        val last = full.last()
        assertTrue(WorkoutSplitMath.lastSplitLine(r, UnitSystem.IMPERIAL)!!.endsWith(" · ${WorkoutSplitMath.splitBpm(last)} bpm"))
        assertEquals("${last.index}", WorkoutSplitMath.lastSplitLine(r, UnitSystem.IMPERIAL)!!.substringBefore(" ·"))
        // The closing part mile is a row of its own.
        val part = r.splits.last()
        assertFalse(part.full)
    }

    // ---- §6.2 A11: marathon collapse, and the < 100 m tail ----

    private fun split(i: Int, paceS: Double = 300.0, full: Boolean = true, distanceM: Double = 1000.0, hr: Double? = 150.0) =
        WorkoutSplitMath.Split(i, distanceM, paceS * distanceM / 1000.0, full, hr, listOf(0.0, 0.0, paceS, 0.0, 0.0))

    private fun result(splits: List<WorkoutSplitMath.Split>, decoupling: WorkoutSplitMath.Decoupling? = null) =
        WorkoutSplitMath.Result(splits, splits.sumOf { it.distanceM }, splits.sumOf { it.durationS }, decoupling)

    // ---- R4 A1: a short phone-recorded route is never called untimed ----

    @Test
    fun `a closing part split under 100 m is not a row but stays in the total`() {
        val r = result((1..5).map { split(it) } + split(6, full = false, distanceM = 60.0))
        assertEquals(5, shownSplits(r).size)
        assertEquals(5_060.0, r.totalDistanceM, 1e-6)
        assertEquals(6, shownSplits(result((1..5).map { split(it) } + split(6, full = false, distanceM = 230.0))).size)
    }

    // ---- §6.2 B6 b and B7 ----

    @Test
    fun `decoupling guards its own divide`() {
        val zeroFirst = WorkoutSplitMath.Decoupling(0.0, 0.02)
        assertNull(zeroFirst.percent)
        assertNull(WorkoutSplitMath.decouplingText(zeroFirst))
    }



}
