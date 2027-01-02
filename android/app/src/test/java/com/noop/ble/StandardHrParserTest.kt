package com.noop.ble

import com.noop.protocol.StandardHrContact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Table test for the one 0x2A37 parser shared by [WhoopBleClient] and [StandardHrSource]. Synthetic hex only. */
class StandardHrParserTest {

    private fun hex(s: String): ByteArray = s.split(" ").filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()

    private data class Row(val hex: String, val bpm: Int, val rr: List<Int>, val ticks: List<Int>, val contact: StandardHrContact)

    @Test
    fun validFrames() {
        val rows = listOf(
            Row("00 48", 72, emptyList(), emptyList(), StandardHrContact.UNSUPPORTED),
            Row("01 40 01", 320, emptyList(), emptyList(), StandardHrContact.UNSUPPORTED),
            Row("10 3C 00 04", 60, listOf(1000), listOf(1024), StandardHrContact.UNSUPPORTED),
            Row("11 3C 00 00 02", 60, listOf(500), listOf(512), StandardHrContact.UNSUPPORTED),
            Row("14 50", 80, emptyList(), emptyList(), StandardHrContact.SUPPORTED_NOT_DETECTED),
            Row("16 50 00 02 00 04", 80, listOf(500, 1000), listOf(512, 1024), StandardHrContact.SUPPORTED_DETECTED),
            Row("18 41 FF 00 00 04", 65, listOf(1000), listOf(1024), StandardHrContact.UNSUPPORTED),
        )
        for (r in rows) {
            val p = StandardHeartRate.parse(hex(r.hex)) ?: error("rejected ${r.hex}")
            assertEquals(r.hex, r.bpm, p.hr)
            assertEquals(r.hex, r.rr, p.rr)
            assertEquals(r.hex, r.ticks, p.rrRawTicks)
            assertEquals(r.hex, r.contact, p.contact)
        }
    }

    @Test
    fun truncatedFramesAreRejected() {
        for (h in listOf("", "00", "01", "01 40", "18 41", "18 41 FF", "10 3C 00", "10 3C 00 04 05"))
            assertNull(h, StandardHeartRate.parse(hex(h)))
    }
}
