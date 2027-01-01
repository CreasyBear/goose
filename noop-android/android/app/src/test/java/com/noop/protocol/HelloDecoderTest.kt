package com.noop.protocol

import com.noop.ble.SyntheticStrap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HelloDecoderTest {
    @Test
    fun `rev3 hello decodes lock flags and unsigned counter`() {
        val body = planted(107, revision = 3).copyOf(111)
        body[5] = 0x07
        body[102] = 1
        body[107] = 0x78
        body[108] = 0x56
        body[109] = 0x34
        body[110] = 0xF2.toByte()
        for ((flag, state) in listOf(0x80 to HelloLockState.NOT_INITIALISED, 0x40 to HelloLockState.LOCKED,
                                    0 to HelloLockState.UNLOCKED, 0xC0 to HelloLockState.NOT_INITIALISED)) {
            body[103] = flag.toByte()
            val hello = HelloDecoder.decode(body) as HelloDecoder.Hello.Decoded
            assertEquals(state, hello.lockState)
            assertEquals(0xF2345678L, hello.lockCounter)
            assertEquals(hello.batteryTenthsPercent / 10.0, hello.batteryPercent, 0.0001)
            assertTrue(hello.charging)
            assertTrue(hello.onWrist)
        }
        val pending = Framing.puffinCommandFrame(0x91, 7, byteArrayOf(6, 2) + body, type = 0x26)
        assertEquals(128, pending.size)
        val parsed = Framing.parseFrame(pending, DeviceFamily.WHOOP5)
        assertTrue(parsed.ok)
        assertEquals("pending", parsed.parsed["hello_state"])
        assertNull(parsed.parsed["fw_version"])
        assertNull(parsed.parsed["hello_lock_counter"])
    }


    private fun body(length: Int): ByteArray {
        val cmd = Framing.puffinCommandFrame(SyntheticStrap.CMD_GET_HELLO, seq = 9, payload = byteArrayOf(0, 0, 0, 0))
        val frame = SyntheticStrap(helloLength = length).onWrite(SyntheticStrap.WHOOP5_CMD_CHAR, cmd)
            .filterIsInstance<SyntheticStrap.StrapEvent.Notification>().single().value
        return frame.copyOfRange(13, frame.size - 4)   // 8 header + 3 inner head + 2 echo/result, then 4 CRC
    }

    private fun planted(len: Int, revision: Int = 1): ByteArray {
        val b = body(len)
        b[0] = revision.toByte()
        "5AM1234567".toByteArray().copyInto(b, 14)
        byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66).copyInto(b, 25)
        "SESSIONTOKEN".toByteArray().copyInto(b, 49)
        return b
    }

    @Test
    fun `107 bytes decode to named fields with synthetic values`() {
        val h = HelloDecoder.decode(body(107)) as HelloDecoder.Hello.Decoded
        assertFalse(h.unknown)
        assertEquals(107, h.length)
        assertEquals(1, h.revision)
        assertEquals(850L, h.batteryTenthsPercent)
        assertEquals(SyntheticStrap.DEFAULT_WALL_START_UNIX, h.unixSeconds)
        assertEquals(HelloDecoder.Firmware.Readable(50, 0, 0, 1L), h.firmware)
    }

    @Test
    fun `offsets are exact for time, build and preparation bits`() {
        val b = body(107)
        b[102] = 0x7F
        byteArrayOf(0x01, 0x02, 0x03, 0x04).copyInto(b, 94)     // build 0x04030201
        byteArrayOf(0x11, 0x22, 0x33, 0x44).copyInto(b, 103)    // preparation 0x44332211
        b[6] = 0x05; b[7] = 0x06; b[8] = 0x07; b[9] = 0x08; b[5] = 0x7E   // unix 0x08070605
        val h = HelloDecoder.decode(b) as HelloDecoder.Hello.Decoded
        assertEquals(0x08070605L, h.unixSeconds)
        assertEquals(0x44332211L, h.preparationBits)
        assertEquals(0x04030201L, h.firmware.build)
    }

    @Test
    fun `109 bytes are unknown with length and a window, nothing interpreted, no identity text`() {
        val h = HelloDecoder.decode(planted(109)) as HelloDecoder.Hello.Unknown
        assertTrue(h.unknown)
        assertEquals(109, h.length)
        assertEquals(HelloDecoder.IDENTITY_START * 2, h.hexWindow.length)
        assertEquals(HelloDecoder.Firmware.Unreadable(109, h.hexWindow), h.firmware)
        val out = h.toString() + h.firmware.toString()
        for (secret in listOf("5AM1234567", "SESSIONTOKEN", "112233445566")) {
            assertFalse(out.contains(secret))
            assertFalse(out.contains(secret.toByteArray().joinToString("") { "%02x".format(it) }))
        }
    }

    @Test
    fun `decoded 107 output carries no identity text`() {
        val out = HelloDecoder.decode(planted(107)).toString()
        assertFalse(out.contains("5AM1234567"))
        assertFalse(out.contains("SESSIONTOKEN"))
    }

    @Test
    fun `pending reply (revision 1 or 3, rest zero) is Pending and carries nothing`() {
        for (rev in intArrayOf(1, 3)) {
            val h = HelloDecoder.decode(ByteArray(107).also { it[0] = rev.toByte() })
            assertEquals(HelloDecoder.Hello.Pending(107), h)
            assertFalse("pending is a wait state, not an unknown shape", h.unknown)
            assertEquals(HelloDecoder.Firmware.Unreadable(107, ""), h.firmware)
        }
        // A zero revision is not a pending reply: it is a shape nobody documents.
        val zeroRev = HelloDecoder.decode(ByteArray(107)) as HelloDecoder.Hello.Unknown
        assertEquals(107, zeroRev.length)
    }

    @Test
    fun `identity bytes alone never turn a pending body into decoded zero firmware`() {
        val pending = ByteArray(107).also { it[0] = 3 }
        val withIdentity = pending.copyOf().also { it.fill(0x5A, fromIndex = 14, toIndex = 91) }
        assertEquals(HelloDecoder.Hello.Pending(107), HelloDecoder.decode(withIdentity))
    }

    @Test
    fun `unknown revision, short and empty bodies are unknown`() {
        assertTrue(HelloDecoder.decode(planted(107, revision = 2)).unknown)
        val short = HelloDecoder.decode(ByteArray(5) { 1 }) as HelloDecoder.Hello.Unknown
        assertEquals(5, short.length)
        assertEquals("0101010101", short.hexWindow)
        assertEquals(0, HelloDecoder.decode(ByteArray(0)).length)
    }

    @Test
    fun `firmware string carries the full unsigned 32-bit build`() {
        val b = body(107)
        b[91] = 50; b[92] = 41; b[93] = 1
        byteArrayOf(0x01, 0x02, 0x03, 0x04).copyInto(b, 94)
        assertEquals("50.41.1.67305985", (HelloDecoder.decode(b) as HelloDecoder.Hello.Decoded).firmwareString)
        byteArrayOf(-1, -1, -1, -1).copyInto(b, 94)
        assertEquals("50.41.1.4294967295", (HelloDecoder.decode(b) as HelloDecoder.Hello.Decoded).firmwareString)
        // Battery and clock stay exposed on the decode result, unrouted, for the battery-slope work.
        val h = HelloDecoder.decode(body(107)) as HelloDecoder.Hello.Decoded
        assertEquals(850L, h.batteryTenthsPercent)
        assertEquals(SyntheticStrap.DEFAULT_WALL_START_UNIX, h.unixSeconds)
    }

    @Test
    fun `decode is total and never emits the identity blocks, for every length and arbitrary bytes`() {
        val rnd = java.util.Random(0x5EED)
        val sentinel = "5AM1234567".toByteArray()
        val sentinelHex = sentinel.joinToString("") { "%02x".format(it) }
        for (len in 0..160) {
            repeat(8) { round ->
                val b = ByteArray(len).also { rnd.nextBytes(it) }
                if (round % 2 == 0 && len > 0) b[0] = if (round % 4 == 0) 1 else 3
                // Fill the whole identity region [14, 91) with a repeating sentinel.
                for (i in 14 until minOf(len, 91)) b[i] = sentinel[(i - 14) % sentinel.size]
                val h = HelloDecoder.decode(b)   // must not throw
                assertEquals(len, h.length)
                val out = h.toString() + h.firmware.toString()
                assertFalse("len=$len leaked identity text", out.contains("5AM1234567"))
                assertFalse("len=$len leaked identity hex", out.contains(sentinelHex.take(12)))
                if (h is HelloDecoder.Hello.Unknown) assertTrue(h.hexWindow.length <= HelloDecoder.IDENTITY_START * 2)
                if (h is HelloDecoder.Hello.Decoded) assertTrue(len >= 107 && len != 109)
            }
        }
    }

    @Test
    fun `capture hex cuts a GET_HELLO response before the identity blocks and leaves other frames whole`() {
        val cmd = Framing.puffinCommandFrame(SyntheticStrap.CMD_GET_HELLO, seq = 9, payload = byteArrayOf(0, 0, 0, 0))
        for (len in intArrayOf(107, 109)) {
            val frame = SyntheticStrap(helloLength = len).onWrite(SyntheticStrap.WHOOP5_CMD_CHAR, cmd)
                .filterIsInstance<SyntheticStrap.StrapEvent.Notification>().single().value
            "5AM1234567".toByteArray().copyInto(frame, 13 + 14)
            "SESSIONTOKEN".toByteArray().copyInto(frame, 13 + 49)
            val hex = HelloDecoder.captureHex(frame)
            assertTrue(hex, hex.startsWith(frame.copyOfRange(0, 27).joinToString("") { "%02x".format(it) }))
            assertTrue(hex, hex.endsWith("..(${frame.size - 27} bytes withheld)"))
            for (secret in listOf("5AM1234567", "SESSIONTOKEN")) {
                assertFalse(hex.contains(secret.toByteArray().joinToString("") { "%02x".format(it) }))
            }
            // A damaged copy (payload CRC broken) is cut the same way: the cut does not wait for a verdict.
            val damaged = frame.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
            assertTrue(HelloDecoder.captureHex(damaged).contains("bytes withheld"))
        }
        val clock = Framing.puffinCommandFrame(SyntheticStrap.CMD_GET_CLOCK, seq = 2, payload = byteArrayOf(1, 2, 3, 4), type = 36)
        assertEquals(clock.joinToString("") { "%02x".format(it) }, HelloDecoder.captureHex(clock))
        assertEquals("", HelloDecoder.captureHex(ByteArray(0)))
    }
}
