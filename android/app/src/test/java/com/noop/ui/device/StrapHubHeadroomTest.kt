package com.noop.ui.device

import com.noop.ble.ledger.ClockOffsetReason
import com.noop.ble.ledger.LinkLedgerRecord
import com.noop.ble.offload.OffloadAttempt
import com.noop.ble.offload.OffloadMode
import com.noop.ble.offload.RangeSnapshot
import com.noop.protocol.DataRangeReply
import com.noop.protocol.EcgRawDataGateReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** C14 headroom, the clock offset change and the ladder's Unsupported state: Strap Hub readouts from stored facts only. */
class StrapHubHeadroomTest {

    private fun range(trim: Long, write: Long, cap: Long, fault: String? = null) = RangeSnapshot(
        parseMode = DataRangeReply.MODE_STRUCTURED, revision = 1, trimPage = trim, writePage = write, capacityPages = cap,
        backlogPages = if (write >= trim) write - trim else cap - trim + write, ringFault = fault,
    )

    private fun attempt(before: RangeSnapshot?, after: RangeSnapshot?) = OffloadAttempt(
        deviceKey = "k", sessionSeq = 1, trigger = "t", family = "whoop5", mode = OffloadMode.PEEK,
        startedAtMs = 0L, rangeBefore = before, rangeAfter = after,
    )

    @Test fun headroomComesFromTheLatestValidRangeAndWarnsNearWrap() {
        val h = strapMemoryHeadroom(attempt(range(0, 100, 1000), range(0, 850, 1000)))!!
        assertEquals(850L, h.usedPages)
        assertEquals(1000L, h.capacityPages)
        assertTrue(h.nearWrap)
        // A wrapped ring still counts its backlog across the end.
        val wrapped = strapMemoryHeadroom(attempt(range(900, 100, 1000), null))!!
        assertEquals(200L, wrapped.usedPages)
        assertFalse(wrapped.nearWrap)
    }

    @Test fun noValidRangeClaimsNoHeadroom() {
        assertNull(strapMemoryHeadroom(null))
        assertNull(strapMemoryHeadroom(attempt(range(0, 100, 1000, fault = "x"), null)))
        // A faulted after-read falls back to the valid before-read rather than guessing.
        assertEquals(100L, strapMemoryHeadroom(attempt(range(0, 100, 1000), range(0, 900, 1000, fault = "x")))!!.usedPages)
    }

    private fun link(at: Long, offsetMs: Long?, status: ClockOffsetReason? = null) =
        LinkLedgerRecord(linkId = "l$at", startedAtMs = at, redactedDeviceId = "d", clockOffsetMs = offsetMs, clockStatus = status)

    @Test fun clockOffsetChangeComparesTheLastTwoConnects() {
        val h = 3_600_000L
        val links = listOf(link(0, 1_000), link(10 * h, 2_200))
        assertEquals("+1.2 s" to "over 10 h", strapClockOffsetChange(links))
        // "Since the previous connect" is about the last two. A connect that read no clock leaves nothing to compare.
        assertNull(strapClockOffsetChange(links + link(12 * h, null)))
        assertNull(strapClockOffsetChange(links + link(14 * h, 99_000, ClockOffsetReason.EXCESSIVE_RTT)))
        assertNull(strapClockOffsetChange(listOf(link(0, 1_000))))
    }

    @Test fun anUnsupportedAckMarksTheEcgStageUnsupported() {
        val report = EcgRawDataGateReport(true).apply { noteWriteAck(3) }
        assertTrue(ecgAckUnsupported(report))
        assertFalse(ecgAckUnsupported(EcgRawDataGateReport(true).apply { noteWriteAck(1) }))
        assertFalse(ecgAckUnsupported(null))
        assertEquals(
            LadderStageState.UNSUPPORTED,
            resolveLadderStageState(1, ReconSnapshotState.NONE, ecgRunning = false, ecgStopPending = false,
                imuActive = false, imuPending = false, ecgUnsupported = true),
        )
        // A capture that may still be running keeps its Stop door, whatever the ack said.
        assertEquals(
            LadderStageState.STOP_PENDING,
            resolveLadderStageState(1, ReconSnapshotState.NONE, ecgRunning = false, ecgStopPending = true,
                imuActive = false, imuPending = false, ecgUnsupported = true),
        )
    }
}
