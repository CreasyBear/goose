package com.noop.ui.goose


import com.noop.ui.designsystem.NamedWeek
import com.noop.ui.designsystem.WeekNightComparison
import com.noop.ui.designsystem.buildNamedWeek
import com.noop.biohack.DoseEvent
import com.noop.biohack.InMemoryBiohackStore
import com.noop.core.CoreRead
import com.noop.data.NamedWeekRange
import com.noop.data.WorkoutRow
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class NamedWeekTest {
    private val zone = ZoneId.of("America/New_York")
    private fun midnight(date: String) = LocalDate.parse(date).atStartOfDay(zone).toEpochSecond()
    private fun dose(id: String, ts: Long) = DoseEvent(id, "coffee", "Coffee", 80.0, ts, 5.0)

    @Test fun localWeeksKeepBothMidnightEntriesAndRefillAfterAMove() {
        val store = InMemoryBiohackStore()
        val monday = LocalDate.parse("2026-12-28")
        val next = monday.plusWeeks(1)
        val start = midnight("2026-12-28")
        val boundary = midnight("2027-01-04")
        val moving = dose("moved", boundary - 1)
        listOf(dose("a", start), dose("b", start), moving).forEach { store.logDose(it) }
        val workouts = listOf(WorkoutRow("s", midnight("2026-12-29"), midnight("2026-12-29") + 600, "Lift", "manual"))
        val night = CoreRead.Night(boundary - 3600, boundary + 3600, null, 51, null, false, emptyList())
        fun read(day: LocalDate): NamedWeek {
            val range = NamedWeekRange.containing(day, zone)
            val doses = store.dosesForWindow(range.startSec, range.endExclusiveSec - 1)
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
        store.updateDose(moving.copy(takenAtEpochSec = boundary))
        assertTrue(read(monday).days.last().doses.isEmpty())
        assertEquals(listOf("moved"), read(next).days.first().doses.map { it.id })
        assertEquals(before.days.map { it.strain }, read(monday).days.map { it.strain })
    }

    @Test fun tiedAndCoLoggedDosesCountOneMeasuredNightAndUseTheNextWakeDate() {
        val thursday = LocalDate.parse("2026-12-03")
        val range = NamedWeekRange.containing(thursday, zone)
        val past = midnight("2026-11-23")
        val events = listOf(dose("a", past), dose("b", past), dose("m", past).copy(compoundId = "magnesium"),
            dose("this-week", midnight("2026-12-03")))
        fun night(wake: String, bpm: Int) = CoreRead.Night(midnight(wake) - 3600, midnight(wake) + 3600, null, bpm, null, false, emptyList())
        val week = buildNamedWeek(range, thursday, emptyList(), emptyList(), events,
            listOf(night("2026-11-24", 52), night("2026-11-25", 59), night("2026-12-03", 99)))
        assertEquals(WeekNightComparison(52.0, 1, 59.0, 1, 1), week.nightComparisons.getValue("coffee"))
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
        assertEquals(1.05, week.history.last().averageStrain!!, 0.00001)
        assertNull(week.days[4].strain)
    }
}
