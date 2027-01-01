package com.noop.ui.sleep

import com.noop.alarm.WindDownPlan
import com.noop.core.CoreTonightNeed
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/** The planner's sleep coach: bed-by tiers are `wake − need × {1, .85, .70}` across midnight, from the core's need. */
class SleepCoachTest {

    /** A wake on a day with no clock change, so minute arithmetic and timeline arithmetic agree. */
    private fun wakeAt(minuteOfDay: Int, zone: ZoneId = ZoneOffset.UTC, date: LocalDate = LocalDate.of(2026, 6, 15)) =
        date.atTime(minuteOfDay / 60, minuteOfDay % 60).atZone(zone)

    /** One target's bedtime: the minute of its day, and how many days before the wake that is. */
    private data class Tier(val percent: Int, val minuteOfDay: Int, val dayShift: Int)

    private fun tiers(wake: ZonedDateTime, needMinutes: Int) = WindDownPlan.TIERS.map { percent ->
        val bed = WindDownPlan.bedBy(wake, needMinutes, percent)
        Tier(percent, bed.hour * 60 + bed.minute, ChronoUnit.DAYS.between(wake.toLocalDate(), bed.toLocalDate()).toInt())
    }

    private fun bedBy(wakeMinutes: Int, needMinutes: Int) = tiers(wakeAt(wakeMinutes), needMinutes)

    @Test fun tiersCrossMidnightOntoTheEveningBefore() {
        // Wake 06:30, need 8 h: 22:30 and 23:42 the evening before, 00:54 the same day.
        val tiers = bedBy(wakeMinutes = 6 * 60 + 30, needMinutes = 480)
        assertEquals(
            listOf(Tier(100, 22 * 60 + 30, -1), Tier(85, 23 * 60 + 42, -1), Tier(70, 54, 0)),
            tiers,
        )
    }

    @Test fun tiersOnALateWakeStayOnTheSameDay() {
        val tiers = bedBy(wakeMinutes = 23 * 60, needMinutes = 480)
        assertEquals(listOf(15 * 60, 15 * 60 + 72, 15 * 60 + 144), tiers.map { it.minuteOfDay })
        assertEquals(listOf(0, 0, 0), tiers.map { it.dayShift })
    }

    @Test fun tiersRoundTheShareToTheNearestMinute() {
        // 485 × 0.85 = 412.25 → 412; 485 × 0.70 = 339.5 → 340.
        val tiers = bedBy(wakeMinutes = 7 * 60, needMinutes = 485)
        assertEquals(listOf(7 * 60 - 485 + 1440, 7 * 60 - 412, 7 * 60 - 340), tiers.map { it.minuteOfDay })
    }

    @Test fun aWakeAtMidnightPutsEveryTierOnTheEveningBefore() {
        val tiers = bedBy(wakeMinutes = 0, needMinutes = 420)
        assertEquals(listOf(-1, -1, -1), tiers.map { it.dayShift })
        assertEquals(1440 - 420, tiers.first().minuteOfDay)
    }

    /** The parts are the core's, and in whole minutes they still add up to its total. */
    @Test fun theCoresAnswerAddsUp() {
        val need = CoreTonightNeed.parse(JSONObject("""{"baseMinutes":479.6,"strainMinutes":null,"debtPartMinutes":29.6,
            "napMinutes":20.4,"totalMinutes":488.8,"baseIsDefault":false,"nights":12}"""))
        assertEquals(489, need.totalMinutes)
        assertEquals(need.totalMinutes, need.baseMinutes + need.debtMinutes!! - need.napMinutes)
        assertNull(need.strainMinutes)
    }

    /** Too few nights: the debt is not known, and that is not "no debt". */
    @Test fun anUnknownDebtIsNotNoDebt() {
        val need = CoreTonightNeed.parse(JSONObject("""{"baseMinutes":480,"strainMinutes":null,"debtPartMinutes":null,
            "napMinutes":0,"totalMinutes":480,"baseIsDefault":true,"nights":3}"""))
        assertNull(need.debtMinutes)
    }

    @Test fun theFullTierIsWakeMinusTonightNotTheBaseline() {
        // Wake 06:30, tonight 9h 20m: the full tier is 21:10 the evening before, where the 8 h baseline would say 22:30.
        val full = bedBy(wakeMinutes = 6 * 60 + 30, needMinutes = 560).first()
        assertEquals(Tier(100, 21 * 60 + 10, -1), full)
    }

    @Test fun aSpringForwardNightStillGivesTheFullNeed() {
        // New York, 8 Mar 2026: 02:00 jumps to 03:00. Eight real hours before 07:00 EDT is 22:00 EST, not 23:00.
        val ny = ZoneId.of("America/New_York")
        val wake = ZonedDateTime.of(2026, 3, 8, 7, 0, 0, 0, ny)
        val full = tiers(wake, 480).first()
        assertEquals(Tier(100, 22 * 60, -1), full)
        assertEquals(480L, java.time.Duration.between(wake.minusMinutes(480), wake).toMinutes())
    }

    @Test fun aFallBackNightStillGivesTheFullNeed() {
        // New York, 1 Nov 2026: 02:00 repeats. Eight real hours before 07:00 EST is 00:00 EDT the same day, not 23:00.
        val ny = ZoneId.of("America/New_York")
        val full = tiers(ZonedDateTime.of(2026, 11, 1, 7, 0, 0, 0, ny), 480).first()
        assertEquals(Tier(100, 0, 0), full)
    }

    @Test fun theNextWakeIsTheNextTimeTheClockReadsIt() {
        val zone = ZoneOffset.UTC
        val now = wakeAt(23 * 60).toInstant().toEpochMilli()
        assertEquals(wakeAt(6 * 60 + 30, date = LocalDate.of(2026, 6, 16)), GooseSleepPlannerLogic.nextWakeAt(now, 6 * 60 + 30, zone))
        assertEquals(wakeAt(23 * 60 + 30), GooseSleepPlannerLogic.nextWakeAt(now, 23 * 60 + 30, zone))
    }
}
