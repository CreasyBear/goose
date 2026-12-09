package com.noop.ui.strain

import com.noop.analytics.RouteMath
import com.noop.location.RoutePoint
import com.noop.location.RoutePointStore
import com.noop.prefs.UnitSystem
import com.noop.ui.goose.TimedDatum
import com.noop.ui.strain.GooseWorkoutHrMath.ZoneModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** R5-05 splits on synthetic routes: due north along a meridian, so every fix-to-fix step is the same length. */
class WorkoutSplitMathTest {

    private val t0Ms = 1_796_000_000_000L
    private val stepDeg = 0.00005 // ~5.56 m per fix

    /** [n] fixes every [dtMs] ms heading north from the equator, starting at fix [fromIndex]'s position. */
    private fun northRun(n: Int, dtMs: Long, startMs: Long = t0Ms, fromIndex: Int = 0, resumedFirst: Boolean = false) =
        (0 until n).map { i ->
            RoutePoint(lat = (fromIndex + i) * stepDeg, lon = 0.0, tMs = startMs + i * dtMs, resumed = resumedFirst && i == 0)
        }

    private val stepM = RouteMath.haversineMeters(RouteMath.LatLng(0.0, 0.0), RouteMath.LatLng(stepDeg, 0.0))

    private fun hr(fromS: Long, toS: Long, bpm: (Long) -> Double) =
        (fromS..toS step 5L).map { TimedDatum(it, bpm(it)) }

    @Test
    fun `constant speed boundary crossings are interpolated to within a second`() {
        val dtMs = 2000L
        val points = northRun(1200, dtMs) // ~6.7 km at ~2.78 m/s
        val speed = stepM / (dtMs / 1000.0)
        val r = WorkoutSplitMath.compute(points, WorkoutSplitMath.METERS_PER_KM, emptyList(), null)!!

        val expectedKmS = 1000.0 / speed
        r.splits.filter { it.full }.forEach { s ->
            assertEquals("split ${s.index} distance", 1000.0, s.distanceM, 1e-6)
            assertEquals("split ${s.index} time", expectedKmS, s.durationS, 1.0)
        }
        assertEquals(6, r.splits.count { it.full })
        val last = r.splits.last()
        assertTrue(!last.full && last.distanceM > 0.0 && last.distanceM < 1000.0)
    }

    @Test
    fun `split distances and times add up to the total distance and active time`() {
        val r = WorkoutSplitMath.compute(northRun(1000, 3000L), WorkoutSplitMath.METERS_PER_KM, emptyList(), null)!!
        assertEquals(999 * stepM, r.totalDistanceM, 1e-6)
        assertEquals(999 * 3.0, r.activeSeconds, 1e-6)
        assertEquals(r.totalDistanceM, r.splits.sumOf { it.distanceM }, 1e-6)
        assertEquals(r.activeSeconds, r.splits.sumOf { it.durationS }, 1.0)
    }

    @Test
    fun `a paused stretch counts toward neither distance nor time`() {
        val before = northRun(300, 2000L)
        // Paused for 10 minutes and carried 100 fixes north (a lift home, say) before resuming.
        val resumeMs = before.last().tMs + 600_000L
        val after = northRun(300, 2000L, startMs = resumeMs, fromIndex = 399, resumedFirst = true)
        val r = WorkoutSplitMath.compute(before + after, WorkoutSplitMath.METERS_PER_KM, emptyList(), null)!!

        assertEquals(2 * 299 * stepM, r.totalDistanceM, 1e-6)
        assertEquals(2 * 299 * 2.0, r.activeSeconds, 1e-6)
        assertEquals(r.activeSeconds, r.splits.sumOf { it.durationS }, 1.0)
        // The second kilometre spans the pause (the first leg ends at ~1.66 km) and still takes only its moving time.
        val speed = stepM / 2.0
        assertTrue(299 * stepM in 1000.0..2000.0)
        assertEquals(1000.0, r.splits[1].distanceM, 1e-6)
        assertEquals(1000.0 / speed, r.splits[1].durationS, 1.0)
    }

    @Test
    fun `the pause marker survives the route file round trip`() {
        val points = northRun(3, 2000L) + northRun(2, 2000L, startMs = t0Ms + 60_000L, fromIndex = 5, resumedFirst = true)
        val decoded = RoutePointStore.decode(RoutePointStore.encode(points))
        assertEquals(points, decoded)
        // A file written before the marker existed still reads.
        assertEquals(listOf(RoutePoint(1.0, 2.0, 3L, null)), RoutePointStore.decode("3,1.0,2.0,\n"))
    }

    @Test
    fun `metric and imperial splits describe the same run`() {
        val points = northRun(1500, 2000L)
        val km = WorkoutSplitMath.compute(points, WorkoutSplitMath.unitMeters(UnitSystem.METRIC), emptyList(), null)!!
        val mi = WorkoutSplitMath.compute(points, WorkoutSplitMath.unitMeters(UnitSystem.IMPERIAL), emptyList(), null)!!

        assertEquals(km.totalDistanceM, mi.totalDistanceM, 1e-9)
        assertEquals(km.activeSeconds, mi.activeSeconds, 1e-9)
        assertEquals(km.totalDistanceM, mi.splits.sumOf { it.distanceM }, 1e-6)
        assertEquals(kotlin.math.ceil(mi.totalDistanceM / WorkoutSplitMath.METERS_PER_MILE).toInt(), mi.splits.size)
        // Constant speed: every full split's pace is the same pace, per km or per mile.
        assertEquals(km.splits.first().paceSecPerKm!!, mi.splits.first().paceSecPerKm!!, 0.01)
        assertEquals(1609.344 / (stepM / 2.0), mi.splits.first().durationS, 1.0)
    }

    @Test
    fun `every full imperial mile is a full split however far the run goes`() {
        // ~12.4 mi: past miles 7, 10 and 11, where k * 1609.344 subtractions fall a hair short of a mile.
        val points = (0 until 900).map { RoutePoint(it * 0.0002, 0.0, t0Ms + it * 5_000L) }
        val r = WorkoutSplitMath.compute(points, WorkoutSplitMath.unitMeters(UnitSystem.IMPERIAL), emptyList(), null)!!

        val fullMiles = kotlin.math.floor(r.totalDistanceM / WorkoutSplitMath.METERS_PER_MILE).toInt()
        assertEquals(12, fullMiles)
        val full = r.splits.filter { it.full }
        assertEquals(fullMiles, full.size)
        full.forEachIndexed { i, s ->
            assertEquals(i + 1, s.index)
            assertEquals("Mi ${i + 1}", splitLabel(s, UnitSystem.IMPERIAL))
            assertEquals(WorkoutSplitMath.METERS_PER_MILE, s.distanceM, 1e-6)
        }
        assertEquals(false, r.splits.last().full)
        assertEquals("12", WorkoutSplitMath.lastSplitLine(r, UnitSystem.IMPERIAL)!!.substringBefore(" ·"))
    }

    @Test
    fun `heart rate per split is read over that split's active time and sorted into zones`() {
        val points = northRun(800, 2000L) // ~4.4 km
        val startS = t0Ms / 1000
        val kmS = 1000.0 / (stepM / 2.0)
        // 120 bpm through the first kilometre, 160 after it.
        val trace = hr(startS, startS + 1600) { ts -> if (ts < startS + kmS) 120.0 else 160.0 }
        val model = ZoneModel(maxHr = 200.0)
        val r = WorkoutSplitMath.compute(points, WorkoutSplitMath.METERS_PER_KM, trace, model)!!

        assertEquals(120.0, r.splits[0].avgHr!!, 1.0)
        assertEquals(160.0, r.splits[2].avgHr!!, 1e-9)
        r.splits.forEach { s -> assertTrue(s.zoneSeconds.sum() <= s.durationS + 1e-6) }
        val z160 = GooseWorkoutHrMath.zoneForBpm(160.0, model)!!
        assertEquals(r.splits[2].durationS, r.splits[2].zoneSeconds[z160 - 1], 1e-6)
    }

    @Test
    fun `a split with too little heart rate has no average rather than a guess`() {
        val points = northRun(800, 2000L)
        val startS = t0Ms / 1000
        val r = WorkoutSplitMath.compute(points, WorkoutSplitMath.METERS_PER_KM, hr(startS, startS + 60) { 150.0 }, null)!!
        assertNull(r.splits[0].avgHr)
    }

    @Test
    fun `aerobic decoupling compares speed per beat across the two halves`() {
        val points = northRun(1000, 2000L) // ~33 min, steady
        val startS = t0Ms / 1000
        val halfS = startS + 999
        val trace = hr(startS, startS + 1998) { ts -> if (ts < halfS) 140.0 else 147.0 }
        val d = WorkoutSplitMath.compute(points, WorkoutSplitMath.METERS_PER_KM, trace, null)!!.decoupling
        assertNotNull(d)
        // Same speed both halves: the drift is the heart rate's alone, 1 - 140/147.
        assertEquals((1 - 140.0 / 147.0) * 100.0, d!!.percent!!, 0.3)
        assertEquals("+4.8 %", WorkoutSplitMath.decouplingText(d))
    }

    @Test
    fun `decoupling stays out of short efforts`() {
        val points = northRun(300, 2000L) // 10 min
        val startS = t0Ms / 1000
        assertNull(WorkoutSplitMath.compute(points, WorkoutSplitMath.METERS_PER_KM, hr(startS, startS + 600) { 140.0 }, null)!!.decoupling)
    }

    @Test
    fun `no timed fixes means no splits`() {
        assertNull(WorkoutSplitMath.compute(null, WorkoutSplitMath.METERS_PER_KM, emptyList(), null))
        assertNull(WorkoutSplitMath.compute(northRun(1, 2000L), WorkoutSplitMath.METERS_PER_KM, emptyList(), null))
        // Two fixes at the same instant, or a phone standing still the whole time: nothing to split.
        assertNull(WorkoutSplitMath.compute(listOf(RoutePoint(0.0, 0.0, t0Ms), RoutePoint(0.001, 0.0, t0Ms)), 1000.0, emptyList(), null))
        assertNull(WorkoutSplitMath.compute(List(10) { RoutePoint(0.0, 0.0, t0Ms + it * 1000L) }, 1000.0, emptyList(), null))
        assertNull(WorkoutSplitMath.lastSplitLine(null, UnitSystem.METRIC))
    }
}
