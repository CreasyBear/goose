package com.noop.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The unbonded DIS attempt: once per device, never after a refusal. */
class DisUnbondedReadTest {
    private fun go(
        isWhoop5: Boolean = true,
        bonded: Boolean = false,
        already: Boolean = false,
        refused: Boolean = false,
    ) = shouldReadDisUnbonded(isWhoop5, bonded, already, refused)

    @Test
    fun `an unbonded 5-MG that has not been asked yet is tried once`() {
        assertTrue(go())
    }

    @Test
    fun `a strap that already refused is never asked again`() {
        // Self-limiting, like the hello suppression. "Keeps trying something that will never work" is the
        // failure this area keeps producing, and a refusal is a durable fact about the strap.
        assertFalse(go(refused = true))
    }

    @Test
    fun `a bonded link is left to the post-bond path`() {
        assertFalse(go(bonded = true))
    }

    @Test
    fun `never on a WHOOP 4, and never twice on one link`() {
        assertFalse(go(isWhoop5 = false))
        assertFalse(go(already = true))
    }

    @Test
    fun `the refusal key is per device and case-insensitive`() {
        assertEquals(disRefusedPrefKey("fd:d4:f7:24:53:4a"), disRefusedPrefKey("  FD:D4:F7:24:53:4A  "))
        assertEquals(null, disRefusedPrefKey("  "))
    }

    @Test
    fun `a failed read is no longer silent, and names the interesting statuses`() {
        // Both onCharacteristicRead overloads used to drop a non-success status on the floor, so a refusal
        // was indistinguishable from a read that never happened - the ambiguity that made the CLIENT_HELLO
        // failure unreadable for eleven weeks.
        val line = disReadFailureLine("00002a26-0000-1000-8000-00805f9b34fb", "status=GATT_INSUFFICIENT_AUTHENTICATION(5)")
        assertTrue(line.contains("GATT_INSUFFICIENT_AUTHENTICATION(5)"))
        assertTrue(line.contains("cannot be read without one"))
        assertTrue(line.contains("2a26"))
    }

    @Test
    fun `DIS firmware fills the gap for a strap that never bonds`() {
        // The screenshot case: a WHOOP 4.0 shows its firmware, the 5/MG beside it shows none - because the
        // only source NOOP read it from is a framed command that needs a bond the 5/MG never gets. DIS
        // 0x2A26 is readable unbonded, in the same service the serial already comes from.
        assertTrue(shouldPublishDisFirmware("1.2.3", alreadyDecoded = null))
        assertTrue(shouldPublishDisFirmware("1.2.3", alreadyDecoded = ""))
    }

    @Test
    fun `DIS never overrides a decoded firmware`() {
        // The two are not guaranteed to agree - one is the strap's own report, the other is whatever it
        // publishes in its standard profile. A value that appeared and then changed would be worse than
        // one that arrived once, so DIS yields rather than racing the decode that lands later.
        assertFalse(shouldPublishDisFirmware("1.2.3", alreadyDecoded = "41.17.6.0"))
    }

    @Test
    fun `a blank or absent DIS string publishes nothing`() {
        assertFalse(shouldPublishDisFirmware(null, alreadyDecoded = null))
        assertFalse(shouldPublishDisFirmware("   ", alreadyDecoded = null))
    }

    private val order = listOf("2A25", "2A27", "2A26", "2A29", "2A24", "2A28")
    private fun walk(present: Set<String>): List<String> {
        val read = ArrayList<String>()
        var at: String? = null
        while (true) {
            at = disNextReadable(order, at) { it in present } ?: break
            read += at
        }
        return read
    }

    @Test
    fun `an absent serial or hardware revision does not cost the model and firmware behind it`() {
        assertEquals(order, walk(order.toSet()))
        // No 0x2A25: the walk used to stop before it started.
        assertEquals(listOf("2A27", "2A26", "2A29", "2A24", "2A28"), walk(order.toSet() - "2A25"))
        // No 0x2A27: the chain used to end after the serial.
        assertEquals(listOf("2A25", "2A26", "2A29", "2A24", "2A28"), walk(order.toSet() - "2A27"))
        assertEquals(listOf("2A26", "2A24"), walk(setOf("2A24", "2A26")))
        assertEquals(emptyList<String>(), walk(emptySet()))
        assertEquals(null, disNextReadable(order, "not-in-the-order") { true })
    }

    @Test
    fun `only an authentication or encryption status is the strap refusing`() {
        for (status in intArrayOf(5, 15, 137)) assertTrue("status $status", disFailureIsAuthRefusal(status))
        // Transport: read not permitted, connection timeout, generic error, busy, connection congested.
        for (status in intArrayOf(2, 8, 133, 132, 143, 257)) assertFalse("status $status", disFailureIsAuthRefusal(status))
    }

    @Test
    fun `the permanent refusal latch takes an attributable auth refusal and nothing else`() {
        assertTrue(disFailureLatchesRefusal(5, explicitBondRequestedThisLink = false))
        assertTrue(disFailureLatchesRefusal(15, explicitBondRequestedThisLink = false))
        assertTrue(disFailureLatchesRefusal(137, explicitBondRequestedThisLink = false))
        // A transient failure never latches: one bad link must not disable the read for this strap for good.
        assertFalse(disFailureLatchesRefusal(133, explicitBondRequestedThisLink = false))
        assertFalse(disFailureLatchesRefusal(8, explicitBondRequestedThisLink = false))
        // And an auth failure while WE have a pairing in flight is ours, not the strap's.
        assertFalse(disFailureLatchesRefusal(5, explicitBondRequestedThisLink = true))
    }

    @Test
    fun `a walk ends refused, complete or partial`() {
        assertEquals("refused", disChainState(refused = true, identityComplete = false))
        assertEquals("refused", disChainState(refused = true, identityComplete = true))
        assertEquals("complete", disChainState(refused = false, identityComplete = true))
        assertEquals("partial", disChainState(refused = false, identityComplete = false))
    }
}
