package com.noop.protocol

import com.noop.ble.decodeStandardBatteryPct
import com.noop.data.BatteryProvenance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BatterySourceTagTest {

    private fun putU32LE(dst: ByteArray, offset: Int, value: Long) {
        dst[offset] = (value and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        dst[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        dst[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun whoop4Frame(inner: ByteArray): ByteArray {
        val length = inner.size + 4
        val out = ByteArray(inner.size + 8)
        out[0] = 0xAA.toByte()
        out[1] = (length and 0xFF).toByte()
        out[2] = ((length shr 8) and 0xFF).toByte()
        out[3] = Crc.crc8(byteArrayOf(out[1], out[2])).toByte()
        inner.copyInto(out, 4)
        putU32LE(out, length, Crc.crc32(inner))
        return out
    }

    private fun whoop5Frame(payload: ByteArray): ByteArray {
        val declLen = payload.size + 4
        val out = ByteArray(payload.size + 12)
        out[0] = 0xAA.toByte()
        out[1] = 0x01
        out[2] = (declLen and 0xFF).toByte()
        out[3] = ((declLen shr 8) and 0xFF).toByte()
        out[4] = 0x00
        out[5] = 0x01
        val c16 = Crc.crc16Modbus(out, 0, 6)
        out[6] = (c16 and 0xFF).toByte()
        out[7] = ((c16 shr 8) and 0xFF).toByte()
        payload.copyInto(out, 8)
        putU32LE(out, 8 + payload.size, Crc.crc32(out, 8, 8 + payload.size))
        return out
    }

    /** WHOOP 5/MG COMMAND_RESPONSE(26) GET_BATTERY_LEVEL: type@8, seq@9, cmd@10, resp_seq@11, result@12, pct@13. */
    private fun whoop5Cmd26(pct: Int, result: Int = 1): ByteArray {
        val payload = byteArrayOf(
            PacketType.COMMAND_RESPONSE.rawValue.toByte(),
            1,
            CommandNumber.GET_BATTERY_LEVEL.rawValue.toByte(),
            1,
            result.toByte(),
            pct.toByte(),
        )
        return whoop5Frame(payload)
    }

    /** WHOOP 4.0 COMMAND_RESPONSE(26): inner[0]=type36, inner[1]=seq, inner[2]=cmd26, pay[0]=respSeq, pay[1]=result, pay[2..3]=socTenths LE. */
    private fun whoop4Cmd26(socTenths: Int, result: Int): ByteArray {
        val inner = byteArrayOf(
            PacketType.COMMAND_RESPONSE.rawValue.toByte(),
            1,
            CommandNumber.GET_BATTERY_LEVEL.rawValue.toByte(),
            1,
            result.toByte(),
            (socTenths and 0xFF).toByte(),
            ((socTenths shr 8) and 0xFF).toByte(),
        )
        return whoop4Frame(inner)
    }

    @Test
    fun whoop4Cmd26PreservesFailureResultAndRejectsOutOfRangeRaw() {
        // Real WHOOP 4.0 FAILURE(0) reply with valid 39.2% SoC MUST be preserved
        val validFailure = Framing.parseFrame(whoop4Cmd26(socTenths = 392, result = 0), DeviceFamily.WHOOP4)
        assertEquals(39.2, validFailure.parsed["battery_pct"] as Double, 1e-6)

        // Upper boundary 1100 (110.0%) accepted at decode and clamped by normalizedPct to 100.0
        val boundary = Framing.parseFrame(whoop4Cmd26(socTenths = 1100, result = 1), DeviceFamily.WHOOP4)
        assertEquals(110.0, boundary.parsed["battery_pct"] as Double, 1e-6)
        assertEquals(100.0, BatteryProvenance.normalizedPct(boundary.parsed["battery_pct"] as Double)!!, 0.0)

        // Wild value > 1100 rejected at decode
        val wild = Framing.parseFrame(whoop4Cmd26(socTenths = 1101, result = 1), DeviceFamily.WHOOP4)
        assertNull(wild.parsed["battery_pct"])
    }

    @Test
    fun whoop5Cmd26RejectsPercentAbove100() {
        val valid = Framing.parseFrame(whoop5Cmd26(100), DeviceFamily.WHOOP5)
        assertEquals(100.0, valid.parsed["battery_pct"] as Double, 0.0)

        val wild = Framing.parseFrame(whoop5Cmd26(101), DeviceFamily.WHOOP5)
        assertNull(wild.parsed["battery_pct"])
    }

    @Test
    fun std2a19GatedStrictlyOnStandardCharAndRange() {
        // WHOOP 5/MG established -> valid 0..100 allowed
        assertEquals(0, decodeStandardBatteryPct(byteArrayOf(0), familyEstablished = true, DeviceFamily.WHOOP5))
        assertEquals(85, decodeStandardBatteryPct(byteArrayOf(85), familyEstablished = true, DeviceFamily.WHOOP5))
        assertEquals(100, decodeStandardBatteryPct(byteArrayOf(100), familyEstablished = true, DeviceFamily.WHOOP5))

        // Out-of-range / empty rejected
        assertNull(decodeStandardBatteryPct(byteArrayOf(), familyEstablished = true, DeviceFamily.WHOOP5))
        assertNull(decodeStandardBatteryPct(byteArrayOf(101), familyEstablished = true, DeviceFamily.WHOOP5))
        assertNull(decodeStandardBatteryPct(byteArrayOf(0xFF.toByte()), familyEstablished = true, DeviceFamily.WHOOP5))

        // WHOOP 4.0 stub HARD-BLOCKED even with plausible byte (e.g. 81%)
        assertNull(decodeStandardBatteryPct(byteArrayOf(81), familyEstablished = true, DeviceFamily.WHOOP4))
        // Pre-discovery DEFER HARD-BLOCKED
        assertNull(decodeStandardBatteryPct(byteArrayOf(81), familyEstablished = false, DeviceFamily.WHOOP5))
    }
}
