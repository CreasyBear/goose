package com.noop.ui.sleep

import com.noop.core.CoreSleepDebt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

/** The planner's sleep coach: bed-by tiers are `wake − need × {1, .85, .70}` across midnight, from the ledger alone. */
class SleepCoachTest {

    /** A wake on a day with no clock change, so minute arithmetic and timeline arithmetic agree. */
    private fun wakeAt(minuteOfDay: Int, zone: ZoneId = ZoneOffset.UTC, date: LocalDate = LocalDate.of(2026, 6, 15)) =
        date.atTime(minuteOfDay / 60, minuteOfDay % 60).atZone(zone)

    private fun bedBy(wakeMinutes: Int, needMinutes: Int) =
        GooseSleepPlannerLogic.bedByTiers(wakeAt(wakeMinutes), needMinutes)

    private fun ledger(needMin: Double, balanceMin: Double, onTarget: Boolean = false, nights: Int = 7) = CoreSleepDebt.Ledger(
        nightCount = nights, onTarget = onTarget, isDebt = balanceMin < 0, deltas = emptyList(), headline = "", tag = "",
        read = "", balanceText = "", needText = "", tone = "", balanceMin = balanceMin, needMin = needMin,
    )

    @Test fun tiersCrossMidnightOntoTheEveningBefore() {
        // Wake 06:30, need 8 h: 22:30 and 23:42 the evening before, 00:54 the same day.
        val tiers = bedBy(wakeMinutes = 6 * 60 + 30, needMinutes = 480)
        assertEquals(
            listOf(GooseBedByTier(100, 22 * 60 + 30, -1), GooseBedByTier(85, 23 * 60 + 42, -1), GooseBedByTier(70, 54, 0)),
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

    @Test fun theBreakdownWordsTheLedgersNeedDebtAndTonight() {
        val b = GooseSleepPlannerLogic.sleepNeedBreakdown(ledger(needMin = 480.0, balanceMin = -80.0))!!
        assertEquals(480, b.needMinutes)
        assertEquals(80, b.debtMinutes)
        assertEquals(560, b.tonightMinutes)
        assertEquals(7, b.nights)
    }

    @Test fun withDebtTheFullTierIsWakeMinusTonightNotTheBaseline() {
        val b = GooseSleepPlannerLogic.sleepNeedBreakdown(ledger(needMin = 480.0, balanceMin = -80.0))!!
        // Wake 06:30, tonight 9h 20m: the full tier is 21:10 the evening before, where the 8 h baseline would say 22:30.
        val full = bedBy(wakeMinutes = 6 * 60 + 30, needMinutes = b.tonightMinutes).first()
        assertEquals(GooseBedByTier(100, 21 * 60 + 10, -1), full)
    }

    @Test fun aSpringForwardNightStillGivesTheFullNeed() {
        // New York, 8 Mar 2026: 02:00 jumps to 03:00. Eight real hours before 07:00 EDT is 22:00 EST, not 23:00.
        val ny = ZoneId.of("America/New_York")
        val wake = ZonedDateTime.of(2026, 3, 8, 7, 0, 0, 0, ny)
        val full = GooseSleepPlannerLogic.bedByTiers(wake, 480).first()
        assertEquals(GooseBedByTier(100, 22 * 60, -1), full)
        assertEquals(480L, java.time.Duration.between(wake.minusMinutes(480), wake).toMinutes())
    }

    @Test fun aFallBackNightStillGivesTheFullNeed() {
        // New York, 1 Nov 2026: 02:00 repeats. Eight real hours before 07:00 EST is 00:00 EDT the same day, not 23:00.
        val ny = ZoneId.of("America/New_York")
        val full = GooseSleepPlannerLogic.bedByTiers(ZonedDateTime.of(2026, 11, 1, 7, 0, 0, 0, ny), 480).first()
        assertEquals(GooseBedByTier(100, 0, 0), full)
    }

    @Test fun theNextWakeIsTheNextTimeTheClockReadsIt() {
        val zone = ZoneOffset.UTC
        val now = wakeAt(23 * 60).toInstant().toEpochMilli()
        assertEquals(wakeAt(6 * 60 + 30, date = LocalDate.of(2026, 6, 16)), GooseSleepPlannerLogic.nextWakeAt(now, 6 * 60 + 30, zone))
        assertEquals(wakeAt(23 * 60 + 30), GooseSleepPlannerLogic.nextWakeAt(now, 23 * 60 + 30, zone))
    }

    @Test fun anOnTargetOrSurplusLedgerCarriesNoDebtIntoTonight() {
        val onTarget = GooseSleepPlannerLogic.sleepNeedBreakdown(ledger(needMin = 450.0, balanceMin = -10.0, onTarget = true))!!
        assertEquals(0, onTarget.debtMinutes)
        assertEquals(450, onTarget.tonightMinutes)
        val surplus = GooseSleepPlannerLogic.sleepNeedBreakdown(ledger(needMin = 450.0, balanceMin = 40.0))!!
        assertEquals(0, surplus.debtMinutes)
        assertEquals(450, surplus.tonightMinutes)
    }

    @Test fun noLedgerOrNoNeedShowsNoNumber() {
        assertNull(GooseSleepPlannerLogic.sleepNeedBreakdown(null))
        assertNull(GooseSleepPlannerLogic.sleepNeedBreakdown(ledger(needMin = 0.0, balanceMin = -60.0)))
    }
}
