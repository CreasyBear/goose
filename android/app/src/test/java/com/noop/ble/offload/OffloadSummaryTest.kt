package com.noop.ble.offload

import com.noop.protocol.DataRangeReply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class OffloadSummaryTest {

    @Test
    fun exactPeekSummaryVariantsMatchContractAndNeverSayHistorySynced() {
        val equal = OffloadSummary.formatPeek(
            recordsDecoded = 50,
            backlogPagesBefore = 120L,
            estMinBefore = 18L,
            backlogPagesAfter = 120L,
            estMinAfter = 18L,
        )
        assertEquals(
            "peek: acknowledgement off, 50 records decoded, backlog 120 pages (about 18 min) before and after",
            equal,
        )

        val different = OffloadSummary.formatPeek(
            recordsDecoded = 50,
            backlogPagesBefore = 120L,
            estMinBefore = 18L,
            backlogPagesAfter = 124L,
            estMinAfter = 19L,
        )
        assertEquals(
            "peek: acknowledgement off, 50 records decoded, backlog 120 pages (about 18 min) before, 124 pages (about 19 min) after",
            different,
        )

        val noMinutes = OffloadSummary.formatPeek(
            recordsDecoded = 12,
            backlogPagesBefore = 40L,
            estMinBefore = null,
            backlogPagesAfter = 40L,
            estMinAfter = null,
        )
        assertEquals(
            "peek: acknowledgement off, 12 records decoded, backlog 40 pages before and after",
            noMinutes,
        )

        val unavailable = OffloadSummary.format(
            mode = OffloadMode.PEEK,
            recordsDecoded = 12,
            acksSent = 0,
            rangeBefore = RangeSnapshot(parseMode = DataRangeReply.MODE_HEURISTIC),
            rangeAfter = null,
        )
        assertEquals(
            "peek: acknowledgement off, 12 records decoded, backlog unavailable",
            unavailable,
        )

        for (line in listOf(equal, different, noMinutes, unavailable)) {
            assertFalse("Peek summary must never say History synced: $line", line.contains("History synced", ignoreCase = true))
            assertFalse("Peek summary must never say Synced: $line", line.contains("Synced", ignoreCase = true))
        }
    }
}
