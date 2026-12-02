package com.noop.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryProvenanceTest {

    @Test
    fun normalizedPctHandlesNullNonFiniteNegativeAndClampingEdges() {
        assertNull(BatteryProvenance.normalizedPct(null))
        assertNull(BatteryProvenance.normalizedPct(Double.NaN))
        assertNull(BatteryProvenance.normalizedPct(Double.POSITIVE_INFINITY))
        assertNull(BatteryProvenance.normalizedPct(Double.NEGATIVE_INFINITY))
        assertNull(BatteryProvenance.normalizedPct(-1.0))
        assertNull(BatteryProvenance.normalizedPct(-0.0001))

        assertEquals(0.0, BatteryProvenance.normalizedPct(0.0)!!, 0.0)
        assertEquals(39.2, BatteryProvenance.normalizedPct(39.2)!!, 1e-9)
        assertEquals(100.0, BatteryProvenance.normalizedPct(100.0)!!, 0.0)
        assertEquals(100.0, BatteryProvenance.normalizedPct(110.0)!!, 0.0)
    }

    @Test
    fun shouldBank2a19EnforcesBoundsAndChangeOnlyGate() {
        // First valid reading on link
        assertTrue(BatteryProvenance.shouldBank2a19(null, 0))
        assertTrue(BatteryProvenance.shouldBank2a19(null, 85))
        assertTrue(BatteryProvenance.shouldBank2a19(null, 100))

        // Identical whole-% suppressed; change allowed
        assertFalse(BatteryProvenance.shouldBank2a19(85, 85))
        assertTrue(BatteryProvenance.shouldBank2a19(85, 84))
        assertTrue(BatteryProvenance.shouldBank2a19(84, 85))

        // Out-of-range rejected
        assertFalse(BatteryProvenance.shouldBank2a19(null, -1))
        assertFalse(BatteryProvenance.shouldBank2a19(null, 101))
        assertFalse(BatteryProvenance.shouldBank2a19(85, 255))
    }
}
