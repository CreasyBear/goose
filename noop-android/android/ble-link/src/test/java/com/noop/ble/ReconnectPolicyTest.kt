package com.noop.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconnectPolicyTest {
    private data class Row(
        val name: String, val status: Int, val bond: ReconnectBond, val silenceMs: Long, val attempt: Int,
        val action: ReconnectAction, val delayMs: Long, val counts: Boolean,
        val aclHeld: Boolean = false, val passive: Boolean = false,
    )

    private val rows = listOf(
        Row("first status=8 drop, known strap: 1 fast direct attempt (3s)", 8, ReconnectBond.KNOWN, 0, 0, ReconnectAction.DIRECT, 3_000, true, aclHeld = false, passive = false),
        Row("second status=8 drop escalates straight to passive when not ACL-held", 8, ReconnectBond.KNOWN, 0, 1, ReconnectAction.DIRECT, 6_000, true, aclHeld = false, passive = true),
        Row("third status=8 stays passive", 8, ReconnectBond.KNOWN, 0, 2, ReconnectAction.DIRECT, 12_000, true, aclHeld = false, passive = true),
        Row("fourth", 8, ReconnectBond.KNOWN, 0, 3, ReconnectAction.DIRECT, 24_000, true, aclHeld = false, passive = true),
        Row("fifth", 8, ReconnectBond.KNOWN, 0, 4, ReconnectAction.DIRECT, 48_000, true, aclHeld = false, passive = true),
        Row("sixth reaches the cap", 8, ReconnectBond.KNOWN, 0, 5, ReconnectAction.DIRECT, 60_000, true, aclHeld = false, passive = true),
        Row("far past the cap", 8, ReconnectBond.KNOWN, 0, 500, ReconnectAction.DIRECT, 60_000, true, aclHeld = false, passive = true),
        Row("negative counter reads as first", 8, ReconnectBond.KNOWN, 0, -3, ReconnectAction.DIRECT, 3_000, true, aclHeld = false, passive = false),
        Row("status=8 with ACL held stays direct forever", 8, ReconnectBond.KNOWN, 0, 5, ReconnectAction.DIRECT, 60_000, true, aclHeld = true, passive = false),
        Row("non-8 status stays direct on second attempt", 19, ReconnectBond.KNOWN, 0, 1, ReconnectAction.DIRECT, 6_000, true, aclHeld = false, passive = false),
        Row("non-8 status escalates to passive on third attempt", 19, ReconnectBond.KNOWN, 0, 2, ReconnectAction.DIRECT, 12_000, true, aclHeld = false, passive = true),
        Row("no known strap rescans on the same schedule", 133, ReconnectBond.UNKNOWN, 0, 0, ReconnectAction.RESCAN, 3_000, true, aclHeld = false, passive = false),
        Row("no known strap, fourth", 133, ReconnectBond.UNKNOWN, 0, 3, ReconnectAction.RESCAN, 24_000, true, aclHeld = false, passive = false),
        Row("stale bond rescans at the fixed delay", 8, ReconnectBond.STALE, 0, 0, ReconnectAction.RESCAN, 3_000, false, aclHeld = false, passive = false),
        Row("stale bond ignores the attempt count", 8, ReconnectBond.STALE, 0, 9, ReconnectAction.RESCAN, 3_000, false, aclHeld = false, passive = false),
        Row("long silence does not change delay on known strap", 8, ReconnectBond.KNOWN, 600_000, 1, ReconnectAction.DIRECT, 6_000, true, aclHeld = false, passive = true),
        Row("bond refusal status waits 3 attempts before passive", 5, ReconnectBond.KNOWN, 0, 1, ReconnectAction.DIRECT, 6_000, true, aclHeld = false, passive = false),
    )

    @Test
    fun everyRowReturnsItsStatedDecision() {
        for (r in rows) {
            val d = ReconnectPolicy.decide(r.status, r.bond, r.silenceMs, r.attempt, r.aclHeld)
            assertEquals(r.name, ReconnectDecision(r.action, r.delayMs, r.counts, r.passive), d)
        }
    }

    /** The client's old path: counter++ then ReconnectBackoff.nextDelayMs(counter). */
    @Test
    fun matchesTheOldIncrementThenBackoffSequence() {
        var counter = 0
        repeat(12) {
            counter++
            val old = ReconnectBackoff.nextDelayMs(counter)
            val d = ReconnectPolicy.decide(8, ReconnectBond.KNOWN, 0, counter - 1)
            assertEquals(old, d.delayMs)
        }
    }

    @Test
    fun status8FastEscalationPreservesAclHeldDirectPath() {
        // Non-ACL-held status=8: attempt 0 -> 3s direct, attempt 1 -> passive.
        val first = ReconnectPolicy.decide(8, ReconnectBond.KNOWN, 0, attempt = 0, aclHeld = false)
        assertEquals(3_000L, first.delayMs)
        assertFalse("attempt 1 on status=8 is 1 fast direct attempt", first.passive)
        val second = ReconnectPolicy.decide(8, ReconnectBond.KNOWN, 0, attempt = 1, aclHeld = false)
        assertTrue("attempt 2 on status=8 escalates straight to passive", second.passive)

        // ACL-held co-resident strap NEVER goes passive regardless of status or attempt count.
        for (attempt in 0..20) {
            val d = ReconnectPolicy.decide(8, ReconnectBond.KNOWN, 0, attempt = attempt, aclHeld = true)
            assertFalse("ACL-held attempt=$attempt must remain direct", d.passive)
        }
    }
}
