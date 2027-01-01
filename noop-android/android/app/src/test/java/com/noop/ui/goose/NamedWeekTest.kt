package com.noop.ui.goose

import com.noop.biohack.DoseEvent
import com.noop.biohack.InMemoryBiohackStore
import com.noop.core.CoreRead
import com.noop.corebridge.DoseWeekQuery
import com.noop.corebridge.TrendsAdapter
import com.noop.data.NamedWeek
import com.noop.data.NamedWeekRange
import com.noop.data.WeekNightComparison
import com.noop.data.WorkoutRow
import com.noop.data.buildNamedWeek
import com.noop.domain.LogicalDay
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test

class NamedWeekTest {
    private val zone = ZoneId.of("America/New_York")
    private fun midnight(date: String) = LocalDate.parse(date).atStartOfDay(zone).toEpochSecond()
    private fun dose(id: String, ts: Long) = DoseEvent(id, "coffee", "Coffee", 80.0, ts, 5.0,
        utcOffsetSeconds = zone.rules.getOffset(Instant.ofEpochSecond(ts)).totalSeconds)

    @Test fun localWeeksKeepBothRolloverEntriesAndRefillAfterAMove() {
        val store = InMemoryBiohackStore()
        val monday = LocalDate.parse("2026-12-28")
        val next = monday.plusWeeks(1)
        val start = LogicalDay.start(monday, zone)
        val boundary = LogicalDay.start(next, zone)
        val moving = dose("moved", boundary - 1)
        listOf(dose("a", start), dose("b", start), moving).forEach { store.logDose(it) }
        val workouts = listOf(WorkoutRow("s", midnight("2026-12-29"), midnight("2026-12-29") + 600, "Lift", "manual"))
        val night = CoreRead.Night(boundary - 3600, boundary + 3600, null, 51, null, false, emptyList())
        fun read(day: LocalDate): NamedWeek {
            val range = NamedWeekRange.containing(day, zone)
            val bounds = range.doseWindow(next.plusDays(4), midnight("2027-01-09"))
            val doses = store.dosesForWindow(bounds.first, bounds.last)
            return buildNamedWeek(range, next.plusDays(4), listOf(CoreRead.Point("2026-12-28", 0.0)),
                workouts, doses, listOf(night))
        }
        val before = read(monday)
        assertEquals(listOf("a", "b"), before.days.first().doses.map { it.id })
        assertEquals(0.0, before.days.first().strain!!, 0.0)
        assertNull(before.days[1].strain)
        assertEquals("Lift", before.days[1].workouts.single().sport)
        assertEquals(listOf("moved"), before.days.last().doses.map { it.id })
        assertNull(before.days.last().nightRhr)
        assertEquals(51, read(next).days.first().nightRhr)
        store.updateDose(dose(moving.id, boundary))
        assertTrue(read(monday).days.last().doses.isEmpty())
        assertEquals(listOf("moved"), read(next).days.first().doses.map { it.id })
        assertEquals(before.days.map { it.strain }, read(monday).days.map { it.strain })
    }

    @Test fun tiedAndCoLoggedDosesCountOneMeasuredNightAndUseTheNextWakeDate() {
        val thursday = LocalDate.parse("2026-12-03")
        val range = NamedWeekRange.containing(thursday, zone)
        val past = LocalDate.parse("2026-11-24").atTime(2, 15).atZone(zone).toEpochSecond()
        val events = listOf(dose("a", past), dose("b", past), dose("m", past).copy(compoundId = "magnesium"),
            dose("this-week", midnight("2026-12-03")))
        fun night(wake: String, bpm: Int) = CoreRead.Night(midnight(wake) - 3600, midnight(wake) + 3600, null, bpm, null, false, emptyList())
        val week = buildNamedWeek(range, thursday, emptyList(), emptyList(), events,
            listOf(night("2026-11-24", 52), night("2026-11-25", 59), night("2026-12-03", 99)))
        assertEquals(WeekNightComparison(52.0, 1, 59.0, 1, 1), week.nightComparisons.getValue("coffee"))
    }

    private fun night(day: LocalDate, bpm: Int?, settled: Boolean = true): CoreRead.Night {
        val wake = day.atTime(7, 0).atZone(zone).toEpochSecond()
        return CoreRead.Night(wake - 8 * 3600, wake, null, bpm, null, false, emptyList(),
            dayIso = day.toString(), settled = settled)
    }

    @Test fun sundayIncludesTheFollowingMondayBeforeFourAcrossBothClockChanges() {
        for (sunday in listOf(LocalDate.of(2026, 3, 8), LocalDate.of(2026, 11, 1))) {
            val monday = sunday.plusDays(1)
            val range = NamedWeekRange.containing(sunday, zone)
            val before = monday.atTime(2, 15).atZone(zone).toEpochSecond()
            val after = monday.atTime(4, 0).atZone(zone).toEpochSecond()
            val store = InMemoryBiohackStore()
            store.logDose(dose("late", before))
            store.logDose(dose("next", after))
            val today = monday.plusDays(2)
            val bounds = range.doseWindow(today, today.atStartOfDay(zone).toEpochSecond())
            assertTrue(before in bounds)
            val week = buildNamedWeek(range, today, emptyList(), emptyList(),
                store.dosesForWindow(bounds.first, bounds.last), listOf(night(monday, 52), night(monday.plusDays(1), 91)))
            assertEquals(listOf("late"), week.days.last().doses.map { it.id })
            assertEquals(week.days.last().doses, week.dosesByDay[sunday])
            assertFalse(week.dosesByDay.containsKey(monday))
            assertEquals(52, week.followingNightRhr)
            for (span in listOf(7, 30)) {
                val last = TrendsAdapter.nightsAfterDoses(DoseWeekQuery(sunday, span, today), week.morningsByWake).last()
                assertEquals(monday, last.wake)
                assertFalse(last.pending)
                assertEquals(52.0, requireNotNull(last.restingHrBpm), 0.0)
            }
            val next = buildNamedWeek(NamedWeekRange.containing(monday, zone), today, emptyList(), emptyList(),
                store.dosesForWindow(bounds.first, bounds.last), listOf(night(monday, 52), night(monday.plusDays(1), 91)))
            assertEquals(WeekNightComparison(52.0, 1, null, 0, 0), next.nightComparisons.getValue("coffee"))
        }
    }

    @Test fun fourIsALocalBoundaryEvenOnShortAndLongSundays() {
        for (sunday in listOf(LocalDate.of(2026, 3, 8), LocalDate.of(2026, 11, 1))) {
            val range = NamedWeekRange.containing(sunday, zone)
            val start = sunday.atTime(4, 0).atZone(zone).toEpochSecond()
            val week = buildNamedWeek(range, sunday, emptyList(), emptyList(),
                listOf(dose("sat", start - 1), dose("sun", start)), listOf(night(sunday, 53)))
            assertEquals("sat", week.days[5].doses.single().id)
            assertEquals("sun", week.days[6].doses.single().id)
            val rows = TrendsAdapter.nightsAfterDoses(DoseWeekQuery(sunday, 7), week.morningsByWake)
            assertEquals(53.0, requireNotNull(rows[5].restingHrBpm), 0.0)
            assertTrue(rows[6].pending)
        }
    }

    @Test fun captureOffsetWinsWhenTheReaderAndDoseDisagreeOnTheWeek() {
        val monday = LocalDate.of(2026, 12, 7)
        val sunday = monday.minusDays(1)
        val range = NamedWeekRange.containing(sunday, zone)
        val capture = ZoneOffset.ofHours(-10)
        val taken = monday.atTime(2, 15).toEpochSecond(capture)
        assertEquals(monday, LogicalDay.of(Instant.ofEpochSecond(taken), zone))
        val event = dose("travel", taken).copy(utcOffsetSeconds = capture.totalSeconds)
        assertTrue(taken in range.doseWindow(monday, taken))
        assertFalse(taken in range.doseWindow(monday, taken - 1))
        val week = buildNamedWeek(range, monday, emptyList(), emptyList(), listOf(event), listOf(night(monday, 49)))
        assertEquals(listOf(event), week.days.last().doses)
        assertEquals(49, week.followingNightRhr)
    }

    @Test fun provisionalMorningsArePendingAndNeverReachWeeklyOrComparisonMeans() {
        val today = LocalDate.of(2026, 12, 8)
        val range = NamedWeekRange.containing(today, zone)
        val lastTuesday = today.minusWeeks(1)
        fun early(date: LocalDate) = dose(date.toString(), date.atTime(2, 15).atZone(zone).toEpochSecond())
        val events = listOf(early(lastTuesday), early(today))
        fun read(settled: Boolean) = buildNamedWeek(range, today, emptyList(), emptyList(), events,
            listOf(night(lastTuesday, 95, settled), night(lastTuesday.plusDays(2), 58), night(today, 51, settled)))
        val open = read(false)
        assertEquals(events.last(), open.days.first().doses.single())
        assertNull(open.days[1].nightRhr)
        assertTrue(open.history.last().rhrByDay.isEmpty())
        assertEquals(WeekNightComparison(null, 0, 58.0, 1, 0), open.nightComparisons.getValue("coffee"))
        val closed = read(true)
        assertEquals(listOf(today to 51.0), closed.history.last().rhrByDay)
        assertEquals(WeekNightComparison(95.0, 1, 58.0, 1, 0), closed.nightComparisons.getValue("coffee"))
        for (span in listOf(7, 30)) {
            val query = DoseWeekQuery(today, span)
            val rows = TrendsAdapter.nightsAfterDoses(query, open.morningsByWake)
            assertTrue(rows[span - 2].pending)
            assertNull(rows[span - 2].restingHrBpm)
            assertEquals(listOf(58.0), rows.mapNotNull { it.restingHrBpm })
            val finished = TrendsAdapter.nightsAfterDoses(query, closed.morningsByWake)
            assertFalse(finished[span - 2].pending)
            assertEquals(51.0, requireNotNull(finished[span - 2].restingHrBpm), 0.0)
        }
    }

    @Test fun dstWeekLengthsAndCountsComeFromSevenCivilDates() {
        for ((date, hours) in listOf("2026-03-08" to 167, "2026-11-01" to 169)) {
            val range = NamedWeekRange.containing(LocalDate.parse(date), zone)
            assertEquals(hours * 3600L, range.endExclusiveSec - range.startSec)
        }
        val today = LocalDate.parse("2026-12-03")
        val range = NamedWeekRange.containing(today, zone)
        val points = listOf(CoreRead.Point("2026-11-17", 20.0), CoreRead.Point("2026-11-18", 40.0),
            CoreRead.Point("2026-12-01", 10.0), CoreRead.Point("2026-12-02", 0.0), CoreRead.Point("2026-12-04", 90.0))
        val week = buildNamedWeek(range, today, points, emptyList(), emptyList(), emptyList())
        assertEquals(2, week.days.count { it.strain != null })
        assertEquals(2, week.referenceCount)
        assertEquals(2, week.history.last().measuredDays)
        assertNull(week.days[4].strain)
    }
}
