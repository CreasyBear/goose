package com.noop.ble
import com.noop.protocol.BatteryPackInfo
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Test Centre event census must not publish the pack's BT address.
 *
 * It logs `payload=<event_payload_hex>` for every pushed event, and event 109 — the pack record the
 * readout reads — carries the pack's address at payload offset 5..10. [redactStrapLogPii] lifts an
 * ASCII serial out of a hex run but has no rule that can reach a colon-less address, so the census
 * line shipped it in every shared strap log. A present pack's complete address must be masked
 * even when the charge field is truncated.
 */
class EventCensusPackAddressRedactionTest {

    /** A 5/MG event frame: event byte at 10, payload from 16; payload is the 32-byte pack record. */
    private fun eventFrame(event: Int, payload: ByteArray): ByteArray =
        Framing.puffinCommandFrame(event, 0, ByteArray(5) + payload, type = 48)

    /** A pack record with a known address, an ASCII serial and an in-range SoC, present = true. */
    private fun packRecord(present: Boolean): ByteArray {
        val p = ByteArray(32)
        p[4] = if (present) 1 else 0
        byteArrayOf(0xC4.toByte(), 0x9D.toByte(), 0xED.toByte(), 0x11, 0x22, 0x33).copyInto(p, 5)
        "WBB5AP0000001".toByteArray(Charsets.US_ASCII).copyInto(p, 11)
        p[27] = 0x39; p[28] = 0x02   // SoC word 569 -> 56.9 %
        return p
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test fun packEventPayloadHasItsAddressMaskedAndNothingElse() {
        val rec = packRecord(present = true)
        val out = maskPackAddrInEventPayload(hex(rec), eventFrame(109, rec))
        assertFalse("the pack address must not survive into the census", out.contains("c49ded112233"))
        assertTrue("exactly the six address bytes are blanked", out.contains("••••••••••••"))
        assertEquals("every byte before the address is untouched", hex(rec).substring(0, 10), out.substring(0, 10))
        assertEquals("every byte after the address is untouched", hex(rec).substring(22), out.substring(22))
        // The SoC word — the finding the census produced — must survive.
        assertTrue(out.contains("3902"))
    }

    @Test fun partialChargeDoesNotUnmaskACompleteAddress() {
        val rec = packRecord(present = true).copyOf(28) // only the low byte of SoC
        val frame = eventFrame(109, rec)
        assertTrue(Framing.verifyFrame(frame, DeviceFamily.WHOOP5).ok)
        assertNull(BatteryPackInfo.decodeEventFrame(frame))
        val hex = hex(rec)
        assertEquals(hex.take(10) + "••••••••••••" + hex.drop(22),
            maskPackAddrInEventPayload(hex, frame))
    }

    @Test fun otherEventsKeepTheirPayloadWhole() {
        val rec = packRecord(present = true)
        val out = maskPackAddrInEventPayload(hex(rec), eventFrame(21, rec))
        assertEquals("a non-109 event is never touched, whatever its bytes look like", hex(rec), out)
    }

    @Test fun anAbsentPackKeepsItsBytes() {
        val rec = packRecord(present = false)
        val out = maskPackAddrInEventPayload(hex(rec), eventFrame(109, rec))
        assertEquals("present=false is not a confirmed layout, so nothing is blanked", hex(rec), out)
    }

    @Test fun aShortOrMalformedFrameIsLeftAlone() {
        assertEquals("abcd", maskPackAddrInEventPayload("abcd", ByteArray(4)))
        val rec = packRecord(present = true)
        val short = hex(rec).substring(0, 16)   // payload hex too short to hold the address span
        assertEquals(short, maskPackAddrInEventPayload(short, eventFrame(109, rec)))
    }
}
