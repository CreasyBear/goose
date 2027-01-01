package com.noop.ui.designsystem

import com.noop.biohack.format.GooseMissing
import com.noop.ui.designsystem.components.GooseBeam
import com.noop.ui.designsystem.components.GooseChartAxis
import com.noop.ui.designsystem.components.GooseColorRole
import com.noop.ui.designsystem.components.GooseDayLineReading
import com.noop.ui.designsystem.components.GooseDayLineSeries
import com.noop.ui.designsystem.components.GooseDayLineStretches
import com.noop.ui.designsystem.components.GooseLevelMath
import com.noop.ui.designsystem.components.GooseLevelPoint
import com.noop.ui.designsystem.components.GooseNightGap
import com.noop.ui.designsystem.components.GoosePlotChoice
import com.noop.ui.designsystem.components.GoosePlotCursor
import com.noop.ui.designsystem.components.GoosePlotPart
import com.noop.ui.designsystem.components.GoosePlotPoint
import com.noop.ui.designsystem.components.GoosePlotPosition
import com.noop.ui.designsystem.components.GoosePlotReading
import com.noop.ui.designsystem.components.GoosePlotSpan
import com.noop.ui.designsystem.components.GoosePlotSpot
import com.noop.ui.designsystem.components.GoosePlotStops
import com.noop.ui.designsystem.components.GoosePlotTouch
import com.noop.ui.designsystem.components.GooseStretches
import com.noop.ui.designsystem.components.fraction
import com.noop.ui.designsystem.components.holds
import com.noop.ui.designsystem.components.onPlot
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a plot must never do: draw a line where nothing was measured, lose what was, or mark now on a day that is over. */
class GooseChartFrameTest {
    private val zone = ZoneId.of("Australia/Perth")

    private fun moment(local: String): Long = LocalDateTime.parse(local).atZone(zone).toEpochSecond()

    private fun day(iso: String): GooseChartAxis = moment("${iso}T04:00").let { GooseChartAxis.Clock(it, it + 86_400L, zone) }

    private fun samplePerson(): JSONObject {
        var dir = File("").absoluteFile
        while (dir.parentFile != null && !File(dir, "spec/sample-person.json").isFile) dir = dir.parentFile
        return JSONObject(File(dir, "spec/sample-person.json").readText())
    }

    @Test
    fun aGapInTheReadingsIsNeverJoined() {
        val heart = samplePerson().getJSONObject("heartRate")
        val gap = heart.getJSONArray("notWorn").getJSONObject(0)
        val off = moment(gap.getString("from"))
        val on = moment(gap.getString("to"))
        assertEquals(78 * 60L, on - off)
        val readings = heart.getJSONArray("readings")
        val points = (0 until readings.length()).flatMap { index ->
            val stretch = readings.getJSONObject(index)
            val from = moment(stretch.getString("from"))
            val bpm = stretch.getJSONArray("bpm")
            (0 until bpm.length()).map {
                GoosePlotPoint(GoosePlotPosition.Moment(from + it * stretch.getLong("everySec")), bpm.getInt(it) / 200f)
            }
        }
        fun GoosePlotPoint.sec() = (at as GoosePlotPosition.Moment).sec
        for (stretch in GooseStretches.of(points, longestStep = 15 * 60L)) {
            assertFalse("a line runs over the gap", stretch.first().sec() < on && stretch.last().sec() > off)
        }

        // The same for a level that is missing, with no length of gap given.
        val missing = listOf(0.5f, null, 0.4f).mapIndexed { index, share -> GoosePlotPoint(GoosePlotPosition.Moment(off + index * 60L), share) }
        assertEquals(listOf(1, 1), GooseStretches.of(missing).map { it.size })
        val levels = listOf(GooseLevelPoint(off, 5.0), GooseLevelPoint(off + 60, null), GooseLevelPoint(off + 120, 4.0))
        assertNull(GooseLevelMath.level(levels, off + 90))
    }

    /** The day of the sample person: off the wrist from 14:12 to 15:30, the last sync at 20:40, and now is 21:00. */
    @Test
    fun aDayLineBreaksWhereNothingWasMeasuredAndATotalStands() {
        val sample = samplePerson()
        val start = moment("2026-12-22T04:00")
        val now = moment(sample.getString("asOf"))
        val lastSync = moment(sample.getString("lastSync"))
        val gap = sample.getJSONObject("heartRate").getJSONArray("notWorn").getJSONObject(0)
        val off = moment(gap.getString("from"))
        val on = moment(gap.getString("to"))
        val middle = (off + on) / 2
        fun line(
            readings: List<GooseDayLineReading>, inSteps: Boolean = false, estimatedFrom: Long? = null, silence: Long = 900,
            reason: GooseMissing = GooseMissing.NotWorn, from: Long = start, to: Long = start + 86_400,
        ) = GooseDayLineStretches(
            GooseDayLineSeries(null, readings, GooseColorRole.TextPrimary, inSteps, estimatedFrom),
            gaps = listOf(GooseNightGap(off, on, reason)), longestSilence = silence, axis = GooseChartAxis.Clock(from, to, zone), now = now,
        )
        val stretches = sample.getJSONObject("heartRate").getJSONArray("readings")
        val beats = (0 until stretches.length()).flatMap { index ->
            val stretch = stretches.getJSONObject(index)
            val first = moment(stretch.getString("from"))
            val bpm = stretch.getJSONArray("bpm")
            (0 until bpm.length()).map { GooseDayLineReading(first + it * stretch.getLong("everySec"), bpm.getDouble(it)) }
        }
        val heart = line(beats + GooseDayLineReading(now + 60, 64.0))
        assertNotNull(heart.value(off - 60))
        assertNull(heart.value(middle))
        assertEquals(64.0, heart.value(lastSync)!!, 0.0)
        // The last reading is not now, however near it stands on a small plot. And nothing is drawn after now.
        assertNull(heart.value(now))
        assertEquals(lastSync, heart.all.last().last().at)

        // What was eaten is known with the strap off, and stands until now. A gap in the food itself breaks it.
        var total = 0.0
        val eaten = sample.getJSONObject("food").getJSONArray("meals")
        val meals = listOf(GooseDayLineReading(start, 0.0)) + (0 until eaten.length()).map {
            total += eaten.getJSONObject(it).getDouble("kcal")
            GooseDayLineReading(moment(eaten.getJSONObject(it).getString("at")), total)
        }
        assertEquals(1_000.0, line(meals, inSteps = true).value(middle)!!, 0.0)
        assertEquals(total, line(meals, inSteps = true).value(now)!!, 0.0)
        assertNull(line(meals, inSteps = true).value(now + 1))
        assertNull(line(meals, inSteps = true, reason = GooseMissing.NotRecorded).value(middle))
        assertEquals(1_000.0, line(meals, inSteps = true, reason = GooseMissing.NotRecorded).value(off - 60)!!, 0.0)
        // Nor is it known at the moment itself from which it is missing.
        assertNull(line(meals, inSteps = true, reason = GooseMissing.NotRecorded).value(off))
        assertNull(line(meals + GooseDayLineReading(now, null), inSteps = true).value(now))
        assertEquals(total, line(meals + GooseDayLineReading(now, null), inSteps = true).value(now - 60)!!, 0.0)

        // A clock that ends at now, with a gap in the food from there on.
        val live = GooseDayLineStretches(
            GooseDayLineSeries(null, meals, GooseColorRole.TextPrimary, inSteps = true),
            gaps = listOf(GooseNightGap(now, now + 600, GooseMissing.NotRecorded)), longestSilence = 900,
            axis = GooseChartAxis.Clock(start, now, zone), now = now,
        )
        assertEquals(total, live.value(now - 60)!!, 0.0)
        assertNull(live.value(now))
        // Also when a value was given for that very moment.
        assertNull(line(meals + GooseDayLineReading(now, 1_200.0) + GooseDayLineReading(now, null), inSteps = true).value(now))
        val atTheGap = (meals + GooseDayLineReading(off, 1_010.0)).sortedBy { it.at }
        assertNull(line(atTheGap, inSteps = true, reason = GooseMissing.NotRecorded).value(off))

        // Beats count in thousandths: 2.8 seconds are more than 2, and a beat within the second of now is after it.
        val two = listOf(GooseDayLineReading(now - 60, 800.0, 100), GooseDayLineReading(now - 58, 810.0, 900))
        assertEquals(2, line(two, silence = 2).all.size)
        assertEquals(1, line(two, silence = 3).all.size)
        assertTrue(line(listOf(GooseDayLineReading(now, 800.0, 450))).all.isEmpty())

        // What is worked out goes on from the moment the page says, and fills nothing before it.
        val charge = sample.getJSONObject("strap").getJSONObject("charge")
        val since = moment(charge.getString("at"))
        val until = now + 4 * 86_400
        val measured = charge.getJSONArray("readings")
        val percent = (0 until measured.length()).map {
            GooseDayLineReading(moment(measured.getJSONArray(it).getString(0)), measured.getJSONArray(it).getDouble(1))
        }
        fun battery(from: Long, silence: Long) = line(
            percent + GooseDayLineReading(until, 58.0), estimatedFrom = from, silence = silence, reason = GooseMissing.NotRecorded,
            from = since, to = until,
        )
        val halfDay = 13 * 3_600L
        assertNotNull(battery(from = lastSync, silence = halfDay).value(now))
        assertNull(battery(from = now, silence = 900).value(now))
        assertNull(battery(from = now + 3_600, silence = 10 * 86_400).value(now + 1_800))
    }

    /** A level on a clock over a measurement over days, in one stack. And two beats in one second. */
    @Test
    fun aFingerReadsEachPlotOnItsOwnAxisAndEachBeat() {
        val first = LocalDate.of(2026, 12, 16)
        val start = moment("2026-12-16T04:00")
        val evening = moment("2026-12-19T17:30")
        val days = GooseChartAxis.Days(first, first.plusDays(6))
        val clock = GooseChartAxis.Clock(start, start + 7 * 86_400, zone)
        // A finger on the one is somewhere on the other, without a point of the screen between them.
        val onTheClock = GoosePlotSpan(clock).spot(clock.fraction(GoosePlotPosition.Moment(evening))!!)
        assertEquals(GoosePlotPosition.Moment(evening), GoosePlotSpan(clock).position(onTheClock))
        assertEquals(GoosePlotPosition.Day(first.plusDays(3)), GoosePlotSpan(days, clock).position(onTheClock))
        val there = GoosePlotSpan(clock, days).position(GoosePlotSpot.Day(first.plusDays(3))) as GoosePlotPosition.Moment
        assertTrue(there.sec >= start + 3 * 86_400 && there.sec < start + 4 * 86_400)

        val hour = GooseChartAxis.Clock(start, start + 3_600, zone)
        fun cursor(beats: List<Long>, reach: Long = 2_500, gaps: List<LongRange> = emptyList()): GoosePlotCursor {
            val from = start * 1_000
            val stops = GoosePlotStops(beats.map { from + it }, reach, gaps.map { from + it.first..from + it.last }) { GoosePlotReading("beat $it", emptyList()) }
            return GoosePlotCursor(GoosePlotSpan(hour), null, GoosePlotPart.Plot, stops = stops)
        }
        fun GoosePlotCursor.title(choice: GoosePlotChoice): String? = reading(choice)?.title
        fun GoosePlotCursor.touch(second: Double): GoosePlotChoice = choice(spot(second / 3_600))
        fun GoosePlotCursor.walk(from: GoosePlotChoice): List<String?> =
            generateSequence(from) { step(spotOf(it), it, null, 1) }.take(3).map { title(it) }.toList()
        val three = cursor(listOf(25_100L, 25_450L, 26_000L))
        assertEquals("beat 1", three.title(three.touch(25.4)))
        assertEquals("beat 0", three.title(three.touch(24.0)))
        // What TalkBack does: one step is one beat.
        assertEquals(listOf("beat 0", "beat 1", "beat 2"), three.walk(three.touch(24.0)))
        assertNull(three.title(three.touch(60.0)))

        // Two at one moment each have their turn, and one beat alone in an hour is found from the edge.
        assertEquals(listOf("beat 0", "beat 1", "beat 2"), cursor(listOf(25_100L, 25_100L, 26_000L)).walk(GoosePlotChoice.Stop(0)))
        val one = cursor(listOf(25_100L))
        assertEquals("beat 0", one.title(one.step(null, null, null, -1)))
        // Too far is too far, also when the finger is asked again where it stayed.
        val near = cursor(listOf(25_100L), reach = 2_000)
        assertNull(near.title(near.touch(27.8)))
        // A gap is not reached over, and nothing is read in it.
        val gap = cursor(listOf(25_100L, 26_000L), gaps = listOf(25_200L until 25_900L))
        assertNull(gap.title(gap.touch(25.5)))
        assertEquals("beat 1", gap.title(gap.touch(25.95)))

        // 4,500 beats in an hour on 390 points. A slow finger goes from one to the next, a quick one to where it is.
        val dense = cursor((0 until 4_500).map { it * 800L })
        assertEquals(GoosePlotChoice.Stop(1_155), dense.slowStep(GoosePlotChoice.Stop(1_154), 1, 390.0))
        assertEquals(GoosePlotChoice.Stop(1), three.slowStep(GoosePlotChoice.Stop(2), -1, 390.0))
        assertNull(one.slowStep(GoosePlotChoice.Stop(0), 1, 390.0))
        // The run ends where the next beat is more than a point away, and at a gap. Then the finger reads where it is: nothing.
        val ends = cursor(listOf(99_200L, 100_000L, 400_000L), reach = 2_000)
        assertNull(ends.slowStep(GoosePlotChoice.Stop(1), 1, 360.0))
        assertNull(ends.title(ends.touch(110.0)))
        assertNull(gap.slowStep(GoosePlotChoice.Stop(0), 1, 390.0))

        // Slow from the first moment, one step for a point, never two at once. A quick one is known at once.
        val finger = GoosePlotTouch(100.0, 0.0)
        assertEquals(0, finger.step(100.5, 0.05))
        assertEquals(1, finger.step(101.0, 0.1))
        assertEquals(1, finger.step(104.0, 0.3))
        assertEquals(1, finger.step(104.0, 0.4))
        assertNull(finger.step(200.0, 0.45))
    }

    /** New York, from 04:00 on 31 October to 04:00 on 2 November 2026: the first day has 25 hours. */
    @Test
    fun aClockAndDaysAgreeWhereTheClocksChange() {
        val newYork = ZoneId.of("America/New_York")
        val first = LocalDate.of(2026, 10, 31)
        val days = GooseChartAxis.Days(first, first.plusDays(1))
        val start = first.atTime(4, 0).atZone(newYork).toEpochSecond()
        val turn = start + 25 * 3_600
        val clock = GooseChartAxis.Clock(start, turn + 24 * 3_600, newYork)
        // Days among a clock.
        val lane = GoosePlotSpan(days, clock)
        assertEquals(GoosePlotPosition.Day(first), lane.position(24.75 / 49))
        assertEquals(GoosePlotPosition.Day(first.plusDays(1)), lane.position(25.25 / 49))
        assertEquals(GoosePlotPosition.Day(first.plusDays(1)), lane.position(1.0))
        // The last moment of the stack is the first of the next day, so both read the minute before it.
        assertEquals(GoosePlotPosition.Moment(turn + 24 * 3_600 - 60), GoosePlotSpan(clock).position(1.0))
        // A clock among days.
        val level = GoosePlotSpan(clock, days)
        assertEquals(GoosePlotPosition.Moment(turn), level.position(0.5))
        assertTrue(level.place(GoosePlotPosition.Moment(turn - 900))!! < 0.5)

        // 30 days with a change after the third: 04:00 on the fourth is the fourth day on every plot.
        val march = LocalDate.of(2026, 3, 5)
        fun opens(day: LocalDate) = day.atTime(4, 0).atZone(newYork).toEpochSecond()
        val month = GooseChartAxis.Clock(opens(march), opens(march.plusDays(30)), newYork)
        val fourth = GoosePlotPosition.Moment(opens(march.plusDays(3)))
        val spot = GoosePlotSpan(month).spot(month.fraction(fourth)!!)
        assertEquals(fourth, GoosePlotSpan(month).position(spot))
        assertEquals(
            GoosePlotPosition.Day(march.plusDays(3)),
            GoosePlotSpan(GooseChartAxis.Days(march, march.plusDays(29)), month).position(spot),
        )
    }

    /** A plot from 09:00 to 10:00 in a stack from 08:00 to 12:00 has its own hours and no others. */
    @Test
    fun aPlotInAStackKeepsToItsOwnHours() {
        val eight = moment("2026-12-22T08:00")
        val stack = GooseChartAxis.Clock(eight, eight + 4 * 3_600, zone)
        val span = GoosePlotSpan(GooseChartAxis.Clock(eight + 3_600, eight + 2 * 3_600, zone), stack)
        assertEquals(0.25 to 0.5, span.extent)
        assertNull(span.position(0.2))
        assertEquals(GoosePlotPosition.Moment(eight + 5_400), span.position(0.375))
        assertEquals(eight + 5_400, span.onPlot(eight + 5_400))
        assertNull(span.onPlot(eight + 3 * 3_600))

        // Two whole days end where the next one begins. A plot in them that ends there has no now either.
        val four = moment("2026-12-22T04:00")
        val days = GooseChartAxis.Clock(four - 2 * 86_400, four, zone)
        assertNull(days.onPlot(four))
        assertNull(GoosePlotSpan(GooseChartAxis.Clock(four - 3_600, four, zone), days).onPlot(four))
    }

    @Test
    fun aPastDayHasNoNowBeam() {
        val now = GooseBeam.now(moment("2026-12-22T21:00"))
        val monday = day("2026-12-21")
        assertTrue(day("2026-12-22").holds(now))
        assertFalse(monday.holds(now))
        assertTrue(monday.holds(GooseBeam.bed(moment("2026-12-21T23:00"), zone)))
        // But a clock of 24 hours that is no Goose day, such as since a charge, ends at now.
        val evening = moment("2026-12-22T21:00")
        assertTrue(GooseChartAxis.Clock(evening - 86_400, evening, zone).holds(now))
        // The first moment of the next day is not on the day before.
        assertFalse(monday.holds(GooseBeam.now(moment("2026-12-22T04:00"))))
    }
}
