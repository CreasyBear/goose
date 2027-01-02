package com.noop.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The day Swift scores (`CoreStressTests`): Kotlin maps it onto the existing stress result the screen draws. */
class CoreStressTest {
    @Test fun theSwiftDayMapsOntoTheStressResult() {
        val json = javaClass.getResource("/stress/day.json")!!.readText()
        val day = CoreStress.parse(json)!!
        assertFalse(day.usesPersonalBaseline)
        assertTrue(day.result.hours.any { it.level != null })
        assertTrue(day.result.timeline.size >= day.result.hours.size)
        assertEquals(day.result.hours.count { it.maskedForActivity }, day.result.activityMaskedHours)
        val wire = org.json.JSONObject(json)
        assertEquals(wire.getLong("windowStartTs"), day.windowStartTs)
        assertEquals(wire.getLong("windowEndTs"), day.windowEndTs)
        assertEquals(wire.getString("windowSource"), day.windowSource)
        assertEquals(wire.getString("densityMode"), day.densityMode)
    }

    /** A day with nothing measured has no minutes and a reason; one that was read has the core's minutes. */
    @Test fun nothingMeasuredIsNotZeroMinutes() {
        assertNull(CoreStress.parse("""{"hours":[],"highStressMinutes":0,"missingReason":"not_worn"}""")!!.minutes)
        val day = CoreStress.parse(
            """{"hours":[],"minutes":{"low":95,"medium":20,"high":15,"total":130,"mediumFrom":1.0,"highFrom":2.0}}""")!!
        assertEquals(95, day.minutes!!.low)
        assertNull(day.missingReason)
    }

    @Test fun anErrorIsNoDay() {
        assertNull(CoreStress.parse("""{"error":"x"}"""))
    }
}
