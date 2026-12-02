package com.noop.ble.offload

import com.noop.protocol.Crc
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import com.noop.protocol.MetadataType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EndTokenTest {

    private fun putU32Le(dst: ByteArray, off: Int, v: Long) {
        for (k in 0..3) dst[off + k] = ((v shr (8 * k)) and 0xFFL).toByte()
    }

    private fun resealWhoop5(innerLen: Int, fillInner: (ByteArray) -> Unit): ByteArray {
        val frame = ByteArray(8 + innerLen + 4)
        frame[0] = 0xAA.toByte()
        frame[1] = 0x01
        val decl = innerLen + 4
        frame[2] = (decl and 0xFF).toByte()
        frame[3] = ((decl ushr 8) and 0xFF).toByte()
        val c16 = Crc.crc16Modbus(frame, 0, 6)
        frame[6] = (c16 and 0xFF).toByte()
        frame[7] = ((c16 ushr 8) and 0xFF).toByte()
        fillInner(frame)
        putU32Le(frame, frame.size - 4, Crc.crc32(frame, 8, frame.size - 4))
        return frame
    }

    private fun resealWhoop4(innerLen: Int, fillInner: (ByteArray) -> Unit): ByteArray {
        val frame = ByteArray(4 + innerLen + 4)
        frame[0] = 0xAA.toByte()
        val len = innerLen + 4
        frame[1] = (len and 0xFF).toByte()
        frame[2] = ((len ushr 8) and 0xFF).toByte()
        frame[3] = Crc.crc8(byteArrayOf(frame[1], frame[2])).toByte()
        fillInner(frame)
        putU32Le(frame, len, Crc.crc32(frame, 4, len))
        return frame
    }

    @Test
    fun shortResealedWhoop5EndFrameDoesNotSliceCrcTrailerIntoToken() {
        // Real 50.38.1.0 MG 4-byte HISTORY_END: total size = 29 bytes (8 hdr + 17 inner + 4 CRC32),
        // Framing.payloadLimit == 25. Must parse ONLY the 4-byte trim_cursor at bytes 21..24
        // (wireTokenBytes = 4, hasSecondWord = false) without leaking any CRC32 trailer byte (25..28).
        val fourByteEnd = resealWhoop5(innerLen = 17) { f ->
            f[8] = 56
            f[10] = MetadataType.HISTORY_END.rawValue.toByte()
            putU32Le(f, 11, 1_760_000_000L)
            putU32Le(f, 21, 12_345L)
        }
        assertTrue("4-byte MG END frame must have valid CRC", Framing.verifyFrame(fourByteEnd, DeviceFamily.WHOOP5).ok)
        assertEquals(29, fourByteEnd.size)
        assertEquals(25, Framing.payloadLimit(fourByteEnd, DeviceFamily.WHOOP5))
        val parsed4 = EndToken.parse(fourByteEnd, DeviceFamily.WHOOP5)
        assertNotNull("Valid 4-byte WHOOP 5/MG HISTORY_END must parse", parsed4)
        assertEquals(4, parsed4!!.wireTokenBytes)
        assertEquals(false, parsed4.hasSecondWord)
        assertEquals(12_345L, parsed4.trim)
        assertEquals(0L, parsed4.secondWord)
        assertArrayEquals(fourByteEnd.copyOfRange(21, 25), parsed4.rawBytes)

        // Truly truncated WHOOP 5 HISTORY_END: total size = 28 bytes (8 hdr + 16 inner + 4 CRC32),
        // Framing.payloadLimit == 24 < 25. Must return null so CRC32 trailer bytes never leak into trim.
        val truncatedEnd = resealWhoop5(innerLen = 16) { f ->
            f[8] = 56
            f[10] = MetadataType.HISTORY_END.rawValue.toByte()
            putU32Le(f, 11, 1_760_000_000L)
            f[21] = 0x39
            f[22] = 0x30
            f[23] = 0x00
        }
        assertTrue("truncated resealed frame must have valid CRC", Framing.verifyFrame(truncatedEnd, DeviceFamily.WHOOP5).ok)
        assertEquals(28, truncatedEnd.size)
        assertEquals(24, Framing.payloadLimit(truncatedEnd, DeviceFamily.WHOOP5))
        assertNull("Truncated WHOOP 5 END (limit=24 < 25) must return null", EndToken.parse(truncatedEnd, DeviceFamily.WHOOP5))
    }

    @Test
    fun shortResealedWhoop4EndFrameDoesNotSliceCrcTrailerIntoToken() {
        // Total size = 25 bytes (4 hdr + 17 inner + 4 CRC32): payloadLimit = 21 < 17 + 8 = 25.
        val shortResealed = resealWhoop4(innerLen = 17) { f ->
            f[4] = 49
            f[6] = MetadataType.HISTORY_END.rawValue.toByte()
            putU32Le(f, 7, 1_760_000_000L)
            putU32Le(f, 17, 999L)
        }
        assertTrue("short resealed 4.0 frame must have valid CRC", Framing.verifyFrame(shortResealed, DeviceFamily.WHOOP4).ok)
        assertEquals(25, shortResealed.size)
        assertEquals(21, Framing.payloadLimit(shortResealed, DeviceFamily.WHOOP4))
        assertNull(EndToken.parse(shortResealed, DeviceFamily.WHOOP4))
    }

    @Test
    fun validWhoop5AndWhoop4EndFramesPreserveVerbatimEightByteTokenAndUnsignedWords() {
        val expectedBytes = byteArrayOf(
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x7F,
            0x12, 0x34, 0x56, 0x80.toByte(),
        )
        val w5 = resealWhoop5(innerLen = 24) { f ->
            f[8] = 56
            f[10] = MetadataType.HISTORY_END.rawValue.toByte()
            putU32Le(f, 11, 1_760_000_000L)
            expectedBytes.copyInto(f, 21)
        }
        val tok5 = EndToken.parse(w5, DeviceFamily.WHOOP5)
        assertNotNull(tok5)
        assertArrayEquals(expectedBytes, tok5!!.rawBytes)
        assertEquals("ffffff7f12345680", tok5.hex)
        assertEquals(0x7FFF_FFFFL, tok5.trim)
        assertEquals(0x8056_3412L, tok5.secondWord)
        val w4 = resealWhoop4(innerLen = 21) { f ->
            f[4] = 49
            f[6] = MetadataType.HISTORY_END.rawValue.toByte()
            putU32Le(f, 7, 1_760_000_000L)
            expectedBytes.copyInto(f, 17)
        }
        assertEquals(tok5, EndToken.parse(w4, DeviceFamily.WHOOP4))
        w4[w4.lastIndex] = (w4.last().toInt() xor 1).toByte()
        assertNull(EndToken.parse(w4, DeviceFamily.WHOOP4))

        // Mutating returned rawBytes copy must not mutate token internals.
        val copy = tok5.rawBytes
        copy[0] = 0x00
        assertEquals("ffffff7f12345680", tok5.hex)
        assertArrayEquals(expectedBytes, tok5.rawBytes)

        // Production EndTokenLayoutRegistry is empty -> null ("unavailable" in JSON).
        assertNull(EndTokenLayoutRegistry.EMPTY.expectedCount(w5, DeviceFamily.WHOOP5, Framing.payloadLimit(w5, DeviceFamily.WHOOP5)))
    }
}
