package com.noop.ui.strain

import com.noop.analytics.RouteMath
import com.noop.location.RoutePoint
import com.noop.prefs.UnitSystem
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.goose.DatasetKey
import com.noop.ui.goose.EpochWindow
import com.noop.ui.goose.TimedDatum
import com.noop.ui.strain.GooseWorkoutHrMath.ZoneModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

/** DESIGN-SPEC-R5 §6.2a / §6.2 / §6.3 goldens on synthetic fixtures (no device data). */
class WorkoutR5RedesignGoldenTest {

    private val startS = 1_796_000_000L
    private val dates = GooseDateFormats(is24Hour = true, locale = Locale.US)
    private val key = DatasetKey("strap", "workout_hr", "golden", "UTC", 1L)

    private fun hrSeries(samples: List<TimedDatum>, endS: Long) = workoutHrSeries(
        key = key, samples = samples, viewport = EpochWindow(startS, endS + 120L), workoutEndTs = endS,
        zoneModel = ZoneModel(maxHr = 190.0), recovery = null, doseEpochs = emptyList(), zone = ZoneOffset.UTC, dates = dates,
    )

    // ---- §6.2a A8: the peak is the argmax of the series the chart draws ----

    @Test
    fun `the peak call-out sits on the highest point of the drawn series`() {
        // 50 min at 1 Hz: a slow wave plus one sharp spike that falls between the thinning stride's kept samples.
        val samples = (0L until 3000L).map { i -> TimedDatum(startS + i, 140.0 + 12.0 * sin(i / 300.0) + if (i == 2833L) 25.0 else 0.0) }
        val series = hrSeries(samples, startS + 3000L)
        val points = series.points
        val peak = peakIndex(points)!!
        val drawnMax = points.maxOf { it.value!! }

        assertEquals("peak is argmax of the chart series", drawnMax, points[peak].value!!, 0.0)
        assertEquals("monotone smoothing never overshoots, and thinning keeps the real peak", samples.maxOf { it.value!! }, drawnMax, 1e-9)
        val marker = series.markers.single { it.label == "Peak" }
        assertEquals("the call-out's x is x(peakIndex)", points[peak].xFraction, marker.fraction, 0.0)
        assertEquals(points[peak].value, marker.value)
        assertEquals("Peak ${drawnMax.roundToInt()} bpm", series.restSummaryValue)
        assertEquals("at ${GooseWorkoutHrMath.formatElapsed(2833L)}", series.restSummaryTag)
        assertTrue("the trace is smoothed between kept readings", points.size > 360)
    }

    @Test
    fun `the smoothed trace stays between its neighbouring readings and does not bridge a gap`() {
        val raw = listOf(0L to 120.0, 5L to 150.0, 10L to 150.0, 15L to 130.0, 400L to 160.0, 405L to 158.0)
            .map { (dt, v) -> TimedDatum(startS + dt, v) }
        val trace = smoothHrTrace(raw)
        for (i in 0 until raw.lastIndex) {
            val a = raw[i]; val b = raw[i + 1]
            val inside = trace.filter { it.first > a.ts && it.first < b.ts }
            inside.forEach { (_, v) -> assertTrue("$v between ${a.value} and ${b.value}", v >= minOf(a.value!!, b.value!!) - 1e-9 && v <= maxOf(a.value!!, b.value!!) + 1e-9) }
            if (b.ts - a.ts > 120L) assertTrue("no curve drawn across a ${b.ts - a.ts} s gap", inside.isEmpty())
        }
        assertEquals(raw.map { it.ts.toDouble() to it.value!! }, trace.filter { p -> raw.any { it.ts.toDouble() == p.first } })
    }

    // ---- §6.2 06h: imperial split pace and per-mile BPM from the same HR series ----

    private val stepDeg = 0.00005
    private val stepM = RouteMath.haversineMeters(RouteMath.LatLng(0.0, 0.0), RouteMath.LatLng(stepDeg, 0.0))

    @Test
    fun `imperial splits golden - pace per mile and each mile's BPM is the series mean over its time`() {
        val dtS = 2L
        val points = (0 until 2200).map { RoutePoint(it * stepDeg, 0.0, (startS + it * dtS) * 1000L) } // ~12.2 km, ~7.6 mi
        fun bpm(ts: Long) = 120.0 + (ts - startS) / 37.0 // a steady climb: every mile's mean differs
        val samples = (startS..startS + 2200 * dtS).map { TimedDatum(it, bpm(it)) }
        val model = ZoneModel(maxHr = 200.0)
        val r = WorkoutSplitMath.compute(points, WorkoutSplitMath.unitMeters(UnitSystem.IMPERIAL), samples, model)!!

        val speed = stepM / dtS
        val mileS = WorkoutSplitMath.METERS_PER_MILE / speed
        val full = r.splits.filter { it.full }
        assertEquals(floor(r.totalDistanceM / WorkoutSplitMath.METERS_PER_MILE).toInt(), full.size)
        assertEquals("MI · PACE /mi · BPM · ZONE", splitColumnHeader(UnitSystem.IMPERIAL))
        full.forEach { s ->
            // Pace: an independent mm:ss of seconds per mile at the fixture's constant speed.
            val secs = mileS.roundToInt()
            assertEquals("${secs / 60}:${(secs % 60).toString().padStart(2, '0')} /mi", com.noop.ui.UnitFormatter.paceFromSecPerKm(s.paceSecPerKm, UnitSystem.IMPERIAL))
            // BPM: the hold-value mean of the 1 Hz series over the mile's own active span, integrated at 10 ms.
            val a = startS + (s.index - 1) * mileS
            val b = a + mileS
            var t = a
            var sum = 0.0
            while (t < b) { sum += bpm(floor(t).toLong()) * 0.01; t += 0.01 }
            val expected = (sum / (b - a)).roundToInt()
            assertEquals("mile ${s.index} BPM", expected, WorkoutSplitMath.splitBpm(s))
            assertTrue(splitHrText(s).startsWith("$expected"))
        }
        // Live and detail round the same split the same way (B7 parity).
        val last = full.last()
        assertTrue(WorkoutSplitMath.lastSplitLine(r, UnitSystem.IMPERIAL)!!.endsWith(" · ${WorkoutSplitMath.splitBpm(last)} bpm"))
        assertEquals("${last.index}", WorkoutSplitMath.lastSplitLine(r, UnitSystem.IMPERIAL)!!.substringBefore(" ·"))
        // The closing part mile is a row labelled with its own distance in miles.
        val part = r.splits.last()
        assertFalse(part.full)
        assertEquals(String.format(Locale.US, "%.2f", part.distanceM / WorkoutSplitMath.METERS_PER_MILE), splitIndexText(part, UnitSystem.IMPERIAL))
    }

    // ---- §6.2 A11: marathon collapse, and the < 100 m tail ----

    private fun split(i: Int, paceS: Double = 300.0, full: Boolean = true, distanceM: Double = 1000.0, hr: Double? = 150.0) =
        WorkoutSplitMath.Split(i, distanceM, paceS * distanceM / 1000.0, full, hr, listOf(0.0, 0.0, paceS, 0.0, 0.0))

    private fun result(splits: List<WorkoutSplitMath.Split>, decoupling: WorkoutSplitMath.Decoupling? = null) =
        WorkoutSplitMath.Result(splits, splits.sumOf { it.distanceM }, splits.sumOf { it.durationS }, decoupling)

    @Test
    fun `a marathon shows the first 3, one cut row and the last 10`() {
        val rows = (1..42).map { split(it, paceS = if (it == 18) 288.0 else 300.0) } + split(43, full = false, distanceM = 195.0)
        val lines = splitLines(rows, expanded = false)
        assertEquals(14, lines.size)
        assertEquals(listOf(1, 2, 3), lines.take(3).map { (it as SplitLine.One).split.index })
        val cut = lines[3] as SplitLine.Cut
        assertEquals(30, cut.hidden.size)
        assertEquals((34..43).toList(), lines.takeLast(10).map { (it as SplitLine.One).split.index })
        assertEquals("… 30 middle splits ›" to "km 4–33 · fastest 4:48 at km 18", splitCutText(cut.hidden, UnitSystem.METRIC))
        assertEquals(43, splitLines(rows, expanded = true).size)
    }

    @Test
    fun `up to 14 rows nothing is hidden, and a cut never hides a single split`() {
        for (n in listOf(1, 10, 11, 13, 14)) {
            val lines = splitLines((1..n).map { split(it) }, expanded = false)
            assertEquals(n, lines.size)
            assertTrue("n = $n", lines.none { it is SplitLine.Cut })
        }
        val fifteen = splitLines((1..15).map { split(it) }, expanded = false)
        assertEquals(14, fifteen.size)
        val cut = fifteen[3] as SplitLine.Cut
        assertEquals("… 2 middle splits ›", splitCutText(cut.hidden, UnitSystem.METRIC).first)
    }

    // ---- R4 A1: a short phone-recorded route is never called untimed ----

    @Test
    fun `a timed route under 100 m is too short, not untimed`() {
        val points = (0 until 12).map { RoutePoint(it * stepDeg, 0.0, (startS + it * 2L) * 1000L) } // ~61 m
        val r = WorkoutSplitMath.compute(points, WorkoutSplitMath.METERS_PER_KM, emptyList(), null)!!
        assertTrue(shownSplits(r).isEmpty())
        val track = resolveRouteTrackPoints(points, null, startS, startS + 22L)
        assertFalse(isUntimedRoute(points, track))
        assertNull(untimedRouteSource(isUntimedRoute(points, track), hasHr = true, hrGrain = "1 s average"))
        assertEquals("Under 100 m · too short to split", splitsEmptyCaption(r, untimedRoute = false))
        // Every fix at one point: compute has nothing to split, and the route still had its times.
        val still = List(5) { RoutePoint(0.0, 0.0, (startS + it) * 1000L) }
        assertNull(WorkoutSplitMath.compute(still, WorkoutSplitMath.METERS_PER_KM, emptyList(), null))
        assertEquals("Too short to split", splitsEmptyCaption(null, untimedRoute = isUntimedRoute(still, resolveRouteTrackPoints(still, null, startS, startS + 4L))))
    }

    @Test
    fun `an imported polyline without times still says so, with an HR grain only when there is HR (06e, B3)`() {
        val track = listOf(TimedRoutePoint(0.0, 0.0, startS), TimedRoutePoint(0.01, 0.0, startS + 600L))
        assertTrue(isUntimedRoute(null, track))
        assertFalse(isUntimedRoute(null, track.take(1)))
        assertEquals("1 s average · imported route, timestamps unavailable", untimedRouteSource(true, hasHr = true, hrGrain = "1 s average"))
        assertEquals("imported route, timestamps unavailable", untimedRouteSource(true, hasHr = false, hrGrain = "5 min average"))
        assertEquals("This route came without times, so it can’t be split", splitsEmptyCaption(null, untimedRoute = true))
    }

    @Test
    fun `a closing part split under 100 m is not a row but stays in the total`() {
        val r = result((1..5).map { split(it) } + split(6, full = false, distanceM = 60.0))
        assertEquals(5, shownSplits(r).size)
        assertEquals("Moving distance" to "5.1 km", splitFooterRows(r, null, UnitSystem.METRIC).first().let { it.first to it.second })
        assertEquals(6, shownSplits(result((1..5).map { split(it) } + split(6, full = false, distanceM = 230.0))).size)
    }

    // ---- §6.2 B6 b and B7 ----

    @Test
    fun `distance moved while paused is named once it passes 10 m`() {
        val r = result((1..10).map { split(it) } + split(11, full = false, distanceM = 20.0)) // 10.02 km moving
        val rows = splitFooterRows(r, workoutDistanceM = 10_160.0, system = UnitSystem.METRIC)
        assertEquals(Triple("Moved while paused", "140 m", "not in splits"), rows[1])
        assertTrue(splitFooterRows(r, workoutDistanceM = 10_028.0, system = UnitSystem.METRIC).none { it.first == "Moved while paused" })
        assertTrue(splitFooterRows(r, workoutDistanceM = null, system = UnitSystem.METRIC).none { it.first == "Moved while paused" })
    }

    @Test
    fun `decoupling guards its own divide and only a guarded drift reaches the footer`() {
        val zeroFirst = WorkoutSplitMath.Decoupling(0.0, 0.02)
        assertNull(zeroFirst.percent)
        assertNull(WorkoutSplitMath.decouplingText(zeroFirst))
        val rows = (1..10).map { split(it) }
        assertTrue(splitFooterRows(result(rows, zeroFirst), null, UnitSystem.METRIC).none { it.first == "Pa:HR drift" })
        val drift = splitFooterRows(result(rows, WorkoutSplitMath.Decoupling(0.0200, 0.0194)), null, UnitSystem.METRIC).last()
        assertEquals(Triple("Pa:HR drift", "+3.0 %", "first half vs second half"), drift)
    }

    @Test
    fun `a split without heart rate reads a dash and no zone`() {
        assertEquals("—", splitHrText(split(1, hr = null)))
        assertEquals("148 · Z3", splitHrText(split(1, hr = 147.5)))
    }

    // ---- §6.2 A10: the neutral speed bar ----

    @Test
    fun `the speed bar maps vmin to vmax onto a floor of 0_7 vmin, clamped`() {
        assertEquals(1f, splitSpeedFraction(3.0, 2.0, 3.0), 1e-6f)
        assertEquals((0.6 / 1.6).toFloat(), splitSpeedFraction(2.0, 2.0, 3.0), 1e-6f)
        assertEquals(0.05f, splitSpeedFraction(0.5, 2.0, 3.0), 1e-6f)
        assertEquals("one pace for every split", 1f, splitSpeedFraction(2.5, 2.5, 2.5), 1e-6f)
        assertEquals("no speed at all", 1f, splitSpeedFraction(0.0, 0.0, 0.0), 1e-6f)
    }

    // ---- §6.2a no-HR and 06e: which views the session major offers ----

    @Test
    fun `no heart rate opens on Pace, and a route without times offers no Pace`() {
        assertEquals(listOf(WorkoutMajorView.PACE), workoutMajorViews(hasTrace = false, hasPace = true))
        assertEquals(listOf(WorkoutMajorView.HEART_RATE, WorkoutMajorView.PACE), workoutMajorViews(hasTrace = true, hasPace = true))
        assertEquals(listOf(WorkoutMajorView.HEART_RATE), workoutMajorViews(hasTrace = true, hasPace = false))
        assertEquals("52 min · 10.0 km moving · avg 147 bpm", sessionRouteContext("52 min", "10.0 km", moving = true, avgHr = 147))
        assertEquals("52 min · 10.0 km · avg 147 bpm", sessionRouteContext("52 min", "10.0 km", moving = false, avgHr = 147))
        assertEquals("52 min · 10.0 km moving · strain needs heart rate", sessionRouteContext("52 min", "10.0 km", moving = true, avgHr = null))
        assertNull(sessionRouteContext("52 min", null, moving = false, avgHr = 147))
    }

    @Test
    fun `the pace plot is drawn from the same splits as the table`() {
        val rows = (1..10).map { split(it, paceS = if (it == 10) 301.0 - 0.5 * it else 316.0) } + split(11, full = false, distanceM = 20.0)
        val r = result(rows)
        val pace = workoutPaceSeries(key, r, UnitSystem.METRIC)!!
        assertEquals(10, pace.points.size)
        assertEquals(shownSplits(r).map { it.paceSecPerKm }, pace.points.map { it.value })
        assertEquals("Fastest km 10", pace.restSummaryValue)
        assertEquals("4:56 /km", pace.restSummaryTag)
        assertTrue(pace.overlaySeries.single().dashed)
    }

    // ---- R2 B3: the cache counts the splits it holds ----

    @Test
    fun `the snapshot's size counts its splits`() {
        val bare = WorkoutDetailSnapshot()
        val withSplits = WorkoutDetailSnapshot(loaded = WorkoutDetailLoaded(splits = result((1..42).map { split(it) })))
        assertTrue(withSplits.approxBytes() > bare.approxBytes())
    }
}
