package com.noop.ui.recovery

import com.noop.core.CoreRead
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MonitorOxygenSourceTest {
    @Test fun theOxygenSourceWinsEvenWhenOtherMeasurementsCameFromTheStrap() {
        for ((wire, label) in listOf(
            "my-whoop" to "WHOOP",
            "health-connect" to "Health Connect",
            "apple-health" to "Apple Health",
        )) {
            val day = requireNotNull(CoreRead.parseDay(
                """{"day":"2026-12-22","chargeSource":"strap","spo2":97.5,"spo2Source":"$wire"}""",
            ))
            assertEquals(97.5, day.spo2!!, 0.0)
            assertEquals(wire, day.spo2Source)
            assertEquals(label, monitorOxygenSource(day))
        }
    }

    @Test fun anUnidentifiedSourceOrMissingPercentageDoesNotNameADevice() {
        for (source in listOf(null, JSONObject.NULL, "  ", 42)) {
            val wire = JSONObject().put("day", "2026-12-22").put("chargeSource", "strap")
                .put("spo2", 97).put("spo2Source", source)
            val day = requireNotNull(CoreRead.parseDay(wire.toString()))
            assertNull(day.spo2Source)
            assertNull(monitorOxygenSource(day))
        }
        val unknown = requireNotNull(CoreRead.parseDay(
            """{"day":"2026-12-22","spo2":97,"spo2Source":"new-provider"}""",
        ))
        assertEquals("new-provider", unknown.spo2Source)
        assertNull(monitorOxygenSource(unknown))
        for (value in listOf(null, 0.0, 101.0, Double.NaN)) {
            assertNull(monitorOxygenSource(unknown.copy(spo2 = value, spo2Source = "my-whoop")))
        }
    }
}
