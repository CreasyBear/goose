package com.noop.ui.designsystem.components

import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

/** The two phones' dials agree. `GooseDialTests.swift` has the same five moments and the same five angles. */
class GooseDialTest {
    @Test fun fiveTimesOfOneDayStandAtTheSameAnglesAsOnTheOtherPhone() {
        val perth = ZoneId.of("Australia/Perth")
        // Tue 22 December 2026 in Perth. Degrees clockwise from the top.
        val angles = listOf(
            1_797_868_800L to 180.0, // 00:00
            1_797_890_400L to 270.0, // 06:00
            1_797_912_000L to 0.0, // 12:00
            1_797_933_600L to 90.0, // 18:00
            1_797_944_400L to 135.0, // 21:00
        )
        for ((moment, angle) in angles) assertEquals("at $moment", angle, GooseDialClock.angle(moment, perth), 1e-6)
    }
}
