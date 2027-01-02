package com.noop.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import com.noop.prefs.NoopPrefs

/**
 * Bucket 1 hard-pin for the risky GATT idle-throttle threshold:
 * LOW_POWER lengthens the connection interval and can drop the link outright, so Phase A2 hard-pins
 * `idleThrottleBatteryPct` / `clampIdleThrottlePct` to `0` (permanently disabled) for every input.
 */
class IdleThrottlePrefTest {

    @Test fun allValuesAreHardPinnedToOff() {
        for (pct in listOf(Int.MIN_VALUE, -1, 0, 5, 9, 10, 11, 15, 20, 25, 29, 30, 31, 95, 100)) {
            assertEquals("Idle throttle must stay hard-pinned OFF (0) for raw=$pct", 0, NoopPrefs.clampIdleThrottlePct(pct))
        }
    }
}
