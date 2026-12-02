package com.noop.ble

import com.noop.protocol.DeviceFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyntheticStrapTest {

    private fun session(seed: Long): List<SyntheticStrap.StrapEvent> {
        val s = SyntheticStrap(seed)
        val out = ArrayList<SyntheticStrap.StrapEvent>()
        out += s.onWrite(SyntheticStrap.WHOOP5_CMD_CHAR, DeviceFamily.WHOOP5.clientHello!!)
        s.enableHeartRate()
        repeat(60) { out += s.advance(1000) }
        return out
    }

    private fun stream(events: List<SyntheticStrap.StrapEvent>): List<String> = events.map {
        when (it) {
            is SyntheticStrap.StrapEvent.Notification -> "N@${it.atMs}:" + it.value.joinToString("") { b -> "%02x".format(b) }
            is SyntheticStrap.StrapEvent.WriteCompleted -> "W@${it.atMs}:${it.status}"
        }
    }

    @Test
    fun `same seed gives identical byte streams and another seed differs`() {
        assertEquals(stream(session(7)), stream(session(7)))
        assertTrue(stream(session(7)) != stream(session(8)))
    }

    @Test
    fun `hello accepted and its bond request refused with authentication status`() {
        val s = SyntheticStrap()
        val w = s.onWrite(SyntheticStrap.WHOOP5_CMD_CHAR, DeviceFamily.WHOOP5.clientHello!!).single()
        assertEquals(SyntheticStrap.GATT_INSUFFICIENT_AUTHENTICATION, (w as SyntheticStrap.StrapEvent.WriteCompleted).status)
        assertEquals("status=GATT_INSUFFICIENT_AUTHENTICATION(5)", gattStatusLabel(w.status))
        assertTrue(s.helloAccepted)
        assertFalse(s.bonded)
    }

    @Test
    fun `a strap that does not refuse the bond completes the hello write successfully`() {
        val w = SyntheticStrap(bondRefused = false)
            .onWrite(SyntheticStrap.WHOOP5_CMD_CHAR, DeviceFamily.WHOOP5.clientHello!!).single()
        assertEquals(SyntheticStrap.GATT_SUCCESS, (w as SyntheticStrap.StrapEvent.WriteCompleted).status)
    }

    @Test
    fun `no notification before enabled, then exactly 60 in 60 s at 1 Hz`() {
        val s = SyntheticStrap()
        assertTrue(s.advance(5000).isEmpty())
        s.enableHeartRate()
        val n = s.advance(60_000).filterIsInstance<SyntheticStrap.StrapEvent.Notification>()
        assertEquals(60, n.size)
        assertEquals((1..60).map { 5000L + it * 1000L }, n.map { it.atMs })
        assertTrue(n.all { it.charUuid == SyntheticStrap.HR_MEASUREMENT_CHAR })
    }

    @Test
    fun `notifications parse as plausible HR with millisecond R-R`() {
        val s = SyntheticStrap()
        s.enableHeartRate()
        for (e in s.advance(60_000).filterIsInstance<SyntheticStrap.StrapEvent.Notification>()) {
            val r = StandardHeartRate.parse(e.value)!!
            assertTrue(r.hr in 40..70)
            assertEquals(3, r.rrRawTicks.size)
            // raw field carries milliseconds, consistent with the rate (within the donor's +-25 ms spread)
            r.rrRawTicks.forEach { ms -> assertTrue(Math.abs(ms - 60_000 / r.hr) <= 25) }
        }
    }

    @Test
    fun `a write to another characteristic is not accepted as hello`() {
        val s = SyntheticStrap()
        val w = s.onWrite(SyntheticStrap.HR_MEASUREMENT_CHAR, DeviceFamily.WHOOP5.clientHello!!).single()
        assertEquals(SyntheticStrap.GATT_WRITE_NOT_PERMITTED, (w as SyntheticStrap.StrapEvent.WriteCompleted).status)
        assertFalse(s.helloAccepted)
    }

    // ---- wo-sim-scenarios -------------------------------------------------------------------------------

    private fun cmdFrame(cmd: Int) = com.noop.protocol.Framing.puffinCommandFrame(cmd, seq = 9, payload = byteArrayOf(0, 0, 0, 0))

    private fun reply(s: SyntheticStrap, cmd: Int) =
        s.onWrite(SyntheticStrap.WHOOP5_CMD_CHAR, cmdFrame(cmd)).filterIsInstance<SyntheticStrap.StrapEvent.Notification>()

    /** Body bytes after the host-seq echo and result byte: frame = 8 header + 3 inner head + 2 + body + 4 CRC. */
    private fun bodyLength(frame: ByteArray) = frame.size - 8 - 3 - 2 - 4

    private fun u32(b: ByteArray, at: Int) =
        (0..3).fold(0L) { acc, i -> acc or ((b[at + i].toLong() and 0xFF) shl (8 * i)) }

    @Test
    fun `hello scenarios emit 107 and 109 byte bodies that parse as sealed responses`() {
        for (len in intArrayOf(107, 109)) {
            val frame = reply(SyntheticStrap(helloLength = len), SyntheticStrap.CMD_GET_HELLO).single().value
            assertEquals(len, bodyLength(frame))
            val p = com.noop.protocol.Framing.parseFrame(frame, DeviceFamily.WHOOP5)
            assertTrue(p.ok)
            assertEquals("GET_HELLO(145)", p.parsed["resp_cmd"])
            assertEquals(9, p.parsed["resp_seq"])
            // body offsets 91..93 (F05) land where the app's decoder reads firmware, and only the 107-byte
            // shape is decoded: 109 bytes keep their length and yield no version (F09).
            assertEquals(if (len == 107) "50.0.0.1" else null, p.parsed["fw_version"])
            assertEquals(if (len == 107) "decoded" else "unknown_shape", p.parsed["hello_state"])
            assertEquals(len, p.parsed["hello_len"])
            // identity text is only the placeholder, and none of it is parsed
            assertTrue(String(frame, 13 + 14, 8) == "REDACTED")
            assertTrue(!p.parsed.toString().contains("REDACTED"))
        }
    }

    @Test
    fun `no hello reply unless the scenario is on, and only 107 or 109 are accepted`() {
        assertTrue(reply(SyntheticStrap(), SyntheticStrap.CMD_GET_HELLO).isEmpty())
        try { SyntheticStrap(helloLength = 108); org.junit.Assert.fail() } catch (_: IllegalArgumentException) {}
    }

    @Test
    fun `battery event arrives from two sources and the app decodes the event`() {
        val ev = SyntheticStrap().batteryEvent(percentTenths = 873, millivolts = 4012, charging = true)
        assertEquals(listOf(SyntheticStrap.WHOOP5_EVENT_CHAR, SyntheticStrap.BATTERY_LEVEL_CHAR),
            ev.map { (it as SyntheticStrap.StrapEvent.Notification).charUuid })
        val p = com.noop.protocol.Framing.parseFrame((ev[0] as SyntheticStrap.StrapEvent.Notification).value, DeviceFamily.WHOOP5)
        assertTrue(p.ok)
        assertEquals(87.3, p.parsed["battery_pct"] as Double, 1e-9)
        assertEquals(4012, p.parsed["battery_mV"])
        assertEquals(1, p.parsed["battery_charging"])
        assertEquals(87, (ev[1] as SyntheticStrap.StrapEvent.Notification).value.single().toInt())
    }

    @Test
    fun `silent history gives zero history frames and 60 HR frames per minute`() {
        val s = SyntheticStrap(silentHistory = true)
        s.enableHeartRate()
        val out = ArrayList<SyntheticStrap.StrapEvent>()
        out += s.onWrite(SyntheticStrap.WHOOP5_CMD_CHAR, cmdFrame(SyntheticStrap.CMD_SEND_HISTORICAL))
        out += s.advance(60_000)
        val notes = out.filterIsInstance<SyntheticStrap.StrapEvent.Notification>()
        assertEquals(60, notes.count { it.charUuid == SyntheticStrap.HR_MEASUREMENT_CHAR })
        assertEquals(60, notes.size)   // nothing else, in particular no history frame
        assertEquals(SyntheticStrap.GATT_SUCCESS, out.filterIsInstance<SyntheticStrap.StrapEvent.WriteCompleted>().single().status)
    }

    @Test
    fun `without the flag a history request gets a bare success reply and still no history frames`() {
        val r = reply(SyntheticStrap(), SyntheticStrap.CMD_SEND_HISTORICAL).single().value
        val p = com.noop.protocol.Framing.parseFrame(r, DeviceFamily.WHOOP5)
        assertEquals("SEND_HISTORICAL_DATA(22)", p.parsed["resp_cmd"])
        assertEquals("COMMAND_RESPONSE", p.typeName)
    }

    @Test
    fun `GET_CLOCK reports virtual wall time minus the configured lag, and zero in the zero variant`() {
        val s = SyntheticStrap(clockLagSeconds = 300)
        s.advance(10_000)
        val f = reply(s, SyntheticStrap.CMD_GET_CLOCK).single().value
        assertTrue(com.noop.protocol.Framing.parseFrame(f, DeviceFamily.WHOOP5).ok)
        assertEquals(SyntheticStrap.DEFAULT_WALL_START_UNIX + 10 - 300, u32(f, 13))
        val z = reply(SyntheticStrap(clockSecondsZero = true), SyntheticStrap.CMD_GET_CLOCK).single().value
        assertEquals(0L, u32(z, 13))
    }

    @Test
    fun `clockLagMs shifts GET_CLOCK by exact milliseconds with optional subsecond encoding`() {
        val whole = SyntheticStrap(clockLagMs = 1_700L)
        whole.advance(1_700L)
        val wf = reply(whole, SyntheticStrap.CMD_GET_CLOCK).single().value
        val wp = com.noop.protocol.Framing.parseFrame(wf, DeviceFamily.WHOOP5)
        assertTrue(wp.ok)
        assertEquals(SyntheticStrap.DEFAULT_WALL_START_UNIX, u32(wf, 13))

        val sub = SyntheticStrap(clockLagMs = 1_700L, clockSubseconds = true)
        sub.advance(2_200L) // strap clock = wallStart + 500 ms => subsec = 16384 ticks
        val sf = reply(sub, SyntheticStrap.CMD_GET_CLOCK).single().value
        val sp = com.noop.protocol.Framing.parseFrame(sf, DeviceFamily.WHOOP5)
        assertTrue(sp.ok)
        val decoded = com.noop.ble.ledger.ClockOffsetCalculator.extractGetClockReply(sf, sp, DeviceFamily.WHOOP5)!!
        assertEquals(SyntheticStrap.DEFAULT_WALL_START_UNIX, decoded.strapClockSec)
        assertEquals(16_384, decoded.subsecTicks32768)
        assertEquals(
            SyntheticStrap.DEFAULT_WALL_START_UNIX * 1_000L + 500L,
            com.noop.ble.ledger.ClockOffsetCalculator.strapSecondsToMs(decoded.strapClockSec, decoded.subsecTicks32768),
        )
    }

    @Test
    fun `rrRatio paces beat-accurate 1 Hz HR stream converging on target over 300 s`() {
        for (target in listOf(1.000, 0.976, 1.024)) {
            val s = SyntheticStrap(restingHr = 54, rrRatio = target)
            s.enableHeartRate()
            val notes = s.advance(301_000L).filterIsInstance<SyntheticStrap.StrapEvent.Notification>()
            assertEquals(301, notes.size)
            val elapsedMs = notes.last().atMs - notes.first().atMs
            assertEquals(300_000L, elapsedMs)
            val sumRaw = notes.drop(1).sumOf { StandardHeartRate.parse(it.value)!!.rrRawTicks.sumOf { v -> v.toLong() } }
            val observedRatio = sumRaw.toDouble() / elapsedMs.toDouble()
            assertEquals("ratio for target=$target", target, observedRatio, 0.002)
        }
    }
}
