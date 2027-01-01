package com.noop.alarm

import com.noop.biohack.Bedtime
import com.noop.core.CoreRecord
import com.noop.ui.sleep.GooseSleepPlannerLogic
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.LocalDate
import java.time.ZoneOffset

/** A planned bedtime is one the wearer planned: the factory wake time is not a plan, and only tonight has one. */
@RunWith(RobolectricTestRunner::class)
class PlannedBedtimeTest {
    private val context = RuntimeEnvironment.getApplication()
    private val zone = ZoneOffset.UTC
    private val day = LocalDate.of(2026, 12, 22)
    private val evening = day.atTime(21, 0).toInstant(zone)

    @After fun clear() { CoreRecord.callSeam = null }

    /** Every figure at bedtime takes the core's answer. The core is told what was logged and what is planned, and decides. */
    @Test fun theCoreDecidesTheBedtimeOfAFigure() {
        var sent: JSONObject? = null
        val usual = day.atTime(22, 30).toEpochSecond(zone)
        CoreRecord.callSeam = { op, args ->
            assertEquals("sleep.bedtime", op)
            sent = JSONObject(args)
            """{"epochSec":$usual,"source":"usual","words":"Usual bedtime, from 14 nights"}"""
        }
        val logged = day.atTime(21, 0).toEpochSecond(zone)
        assertEquals(Bedtime(usual, Bedtime.Source.Usual, "Usual bedtime, from 14 nights"), PlannedBedtime.of(context, day, zone, logged))
        assertEquals(logged, sent?.getLong("loggedEpochSec"))
        assertEquals("2026-12-22", sent?.getString("dayIso"))
        assertEquals("a usual one is never stored", logged, PlannedBedtime.given(context, day, zone, logged))
        assertNull(PlannedBedtime.given(context, day, zone, null))
        // The core cannot be asked: what was set stands, and without that 23:00 is said to be assumed.
        CoreRecord.callSeam = { _, _ -> null }
        assertEquals(logged, PlannedBedtime.of(context, day, zone, logged).known)
        assertEquals("23:00 assumed", PlannedBedtime.of(context, day, zone, null).words)
    }

    @Test fun onlyAChosenWakeTimeGivesOne() {
        assertNull(PlannedBedtime.on(context, day, zone, evening))
        SmartAlarmStore.from(context).targetMinutes = 7 * 60
        assertEquals(day.atTime(23, 0).toEpochSecond(zone), PlannedBedtime.on(context, day, zone, evening))
        assertNull(PlannedBedtime.on(context, day.minusDays(1), zone, evening))
    }

    /** The planner's own time, which is not the 23:00 that stands in for none. The alarm's days change nothing for the wind-down. */
    @Test fun itIsThePlannersBedByOnADayTheAlarmDoesNotRing() {
        val friday = LocalDate.of(2026, 12, 25)
        val noon = friday.atTime(12, 0).toInstant(zone)
        SmartAlarmStore.from(context).apply { targetMinutes = 6 * 60 + 30; weekdays = setOf(2, 3, 4, 5, 6); enabled = true }
        WindDownStore.from(context).enabled = true
        val planner = GooseSleepPlannerLogic.tonight(context, noon.toEpochMilli(), zone).bedBy.toEpochSecond()
        assertEquals(friday.atTime(22, 30).toEpochSecond(zone), planner)
        assertEquals(planner, PlannedBedtime.on(context, friday, zone, noon))
    }

    /** A wake window that opens before midnight opens on the evening before its deadline. */
    @Test fun aWindowThatCrossesMidnightKeepsThePlannersDay() {
        val sunday = LocalDate.of(2026, 12, 27)
        val noon = sunday.atTime(12, 0).toInstant(zone)
        SmartAlarmStore.from(context).apply { targetMinutes = 23 * 60 + 45; windowMinutes = 30 }
        val wind = WindDownStore.from(context)
        wind.sleepNeedMinutes = 7 * 60
        assertEquals(sunday.atTime(16, 45).toEpochSecond(zone), PlannedBedtime.on(context, sunday, zone, noon))
        // 15:45 is before the evening opens: the core puts it aside, and so does every figure of the phone.
        wind.sleepNeedMinutes = 8 * 60
        assertNull(PlannedBedtime.on(context, sunday, zone, noon))
    }
}
