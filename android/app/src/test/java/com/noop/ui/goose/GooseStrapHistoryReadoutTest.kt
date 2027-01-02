package com.noop.ui.goose


import com.noop.ui.device.GooseStrapHistory
import com.noop.ble.offload.HistoryServedLatchState
import com.noop.ble.offload.HistoryServedVerdict
import com.noop.ble.offload.OffloadAttempt
import com.noop.ble.offload.OffloadEnd
import com.noop.ble.offload.OffloadMode
import com.noop.ble.offload.OffloadSummary
import com.noop.ble.offload.RangeSnapshot
import com.noop.protocol.DataRangeReply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class GooseStrapHistoryReadoutTest {

    private fun structured(trim: Long, write: Long, estMin: Long) = RangeSnapshot(
        parseMode = DataRangeReply.MODE_STRUCTURED,
        revision = 1,
        readPage = trim,
        writePage = write,
        trimPage = trim,
        wrapState = 0L,
        capacityPages = 131_072L,
        recordEstimate = estMin * 60L,
        backlogPages = write - trim,
        estMin = estMin,
    )

    @Test
    fun idleReadoutUsesCleanDashesAndNoPeekFooter() {
        val unreadable = GooseStrapHistory.readout(attempt = null, latch = null, unreadable = true)
        assertEquals("CANNOT BE READ NOW", unreadable.trailing)
        assertEquals("a record that cannot be read is not zero", "Cannot be read now", unreadable.decoded.sub)

        val r = GooseStrapHistory.readout(attempt = null, latch = null)
        assertEquals("NO ATTEMPT", r.trailing)
        assertEquals("—", r.mode.value)
        assertEquals("—", r.decoded.value)
        assertEquals("—", r.backlog.value)
        assertEquals("—", r.served.value)
        assertEquals("—", r.trim.value)
        assertEquals("—", r.end.value)
        assertNull(r.peekFooter)
    }

    @Test
    fun peekReadoutFormatsAllSixCellsAndExactPeekFooter() {
        val range = structured(1000L, 1120L, 18L)
        val summary = OffloadSummary.format(OffloadMode.PEEK, 50, 0, range, range)
        val attempt = OffloadAttempt(
            id = 1L,
            deviceKey = "dev_abc",
            sessionSeq = 1,
            trigger = "manual",
            family = "whoop5",
            firmware = "50.41.1.0",
            mode = OffloadMode.PEEK,
            startedAtMs = 1_760_000_000_000L,
            endedAtMs = 1_760_000_068_000L,
            end = OffloadEnd.STRAP_ENDED,
            rangeBefore = range,
            rangeAfter = range,
            backlogPagesBefore = 120L,
            backlogPagesAfter = 120L,
            estMinBefore = 18L,
            estMinAfter = 18L,
            recordsDecoded = 50,
            chunks = 1,
            endRepeats = 4,
            acksSent = 0,
            summary = summary,
        )
        val latch = HistoryServedLatchState("dev_abc", "50.41.1.0", HistoryServedVerdict.YES, 1_760_000_068_000L, 0)
        val r = GooseStrapHistory.readout(attempt, latch)

        assertEquals("PEEK", r.mode.value)
        assertEquals("50", r.decoded.value)
        assertEquals("120 PG", r.backlog.value)
        assertEquals("YES", r.served.value)
        assertEquals("HELD", r.trim.value)
        assertEquals("STRAP ENDED", r.end.value)
        assertEquals(summary, r.peekFooter)
    }

    @Test
    fun ackReadoutAndExternalTrimDeltaFormatCorrectlyWithNullPeekFooter() {
        val before = structured(1000L, 1030L, 6L)
        val after = structured(1030L, 1030L, 0L)
        val ackAttempt = OffloadAttempt(
            id = 2L,
            deviceKey = "dev_abc",
            sessionSeq = 2,
            trigger = "manual",
            family = "whoop5",
            mode = OffloadMode.ACK,
            startedAtMs = 1_760_000_000_000L,
            endedAtMs = 1_760_000_010_000L,
            end = OffloadEnd.HISTORY_COMPLETE,
            rangeBefore = before,
            rangeAfter = after,
            backlogPagesBefore = 30L,
            backlogPagesAfter = 0L,
            estMinBefore = 6L,
            estMinAfter = 0L,
            recordsDecoded = 1500,
            chunks = 3,
            acksSent = 3,
        )
        val rAck = GooseStrapHistory.readout(ackAttempt, null)
        assertEquals("ACK", rAck.mode.value)
        assertEquals("1,500", rAck.decoded.value)
        assertEquals("0 PG", rAck.backlog.value)
        assertEquals("+30 PG", rAck.trim.value)
        assertEquals("COMPLETE", rAck.end.value)
        assertNull(rAck.peekFooter)

        val externalMoved = ackAttempt.copy(
            mode = OffloadMode.PEEK,
            acksSent = 0,
            externalTrimDeltaPages = 42L,
        )
        val rExt = GooseStrapHistory.readout(externalMoved, null)
        assertEquals("MOVED +42 PG", rExt.trim.value)
        assertNotNull(rExt.peekFooter)
    }

    @Test
    fun historyServedNoDisplaysFirmwareAndUtcDate() {
        // 1_760_000_000_000 ms = 2025-10-09T08:53:20Z
        val latch = HistoryServedLatchState(
            deviceKey = "dev_abc",
            firmware = "50.41.1.0",
            verdict = HistoryServedVerdict.NO,
            sinceMs = 1_760_000_000_000L,
            qualifyingAttempts = 3,
        )
        val r = GooseStrapHistory.readout(attempt = null, latch = latch)
        assertEquals("NO", r.served.value)
        assertEquals("50.41.1.0 · 2025-10-09", r.served.sub)
    }
}
