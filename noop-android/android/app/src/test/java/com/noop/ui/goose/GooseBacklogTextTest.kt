package com.noop.ui.goose

import com.noop.ble.offload.OffloadAttempt
import com.noop.ble.offload.OffloadEnd
import com.noop.ble.offload.OffloadMode
import com.noop.ble.offload.RangeSnapshot
import com.noop.domain.StrapIdentityValue
import com.noop.protocol.DataRangeReply
import com.noop.ui.device.GooseStrapHistory
import com.noop.ui.device.StrapHistoryReadout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** Pure JVM tests for [GooseStrapHistory.readout] chunk, backlog and estimate cells (W3.2, R-D5 / R10). */
class GooseBacklogTextTest {

    private fun structuredRange(
        backlogPages: Long?,
        estMin: Long?,
        ringFault: DataRangeReply.RingFault? = null,
        capacityPages: Long = 131_072L,
        trimPage: Long = 1_000L,
    ) = RangeSnapshot(
        parseMode = DataRangeReply.MODE_STRUCTURED,
        revision = 1,
        readPage = trimPage,
        writePage = backlogPages?.let { trimPage + it } ?: trimPage,
        trimPage = trimPage,
        wrapState = 0L,
        capacityPages = capacityPages,
        recordEstimate = estMin?.let { it * 60L },
        backlogPages = backlogPages,
        estMin = estMin,
        ringFault = ringFault?.name,
        newestUnix = 1_800_000_000L,
        newestValidity = DataRangeReply.ClockValidity.VALID.name,
    )

    private fun attempt(chunks: Int, rangeBefore: RangeSnapshot?) = OffloadAttempt(
        id = 1L,
        deviceKey = "dev_abc",
        sessionSeq = 1,
        trigger = "connect",
        family = "whoop5",
        mode = OffloadMode.PEEK,
        startedAtMs = 1_760_000_000_000L,
        endedAtMs = 1_760_000_010_000L,
        end = OffloadEnd.STRAP_ENDED,
        rangeBefore = rangeBefore,
        chunks = chunks,
    )

    private fun assertNeverSaysHistorySynced(readout: StrapHistoryReadout) {
        val cells = listOf(
            readout.trailing,
            readout.mode.value,
            readout.mode.sub,
            readout.decoded.value,
            readout.decoded.sub,
            readout.backlog.value,
            readout.backlog.sub,
            readout.served.value,
            readout.served.sub,
            readout.trim.value,
            readout.trim.sub,
            readout.end.value,
            readout.end.sub,
            readout.peekFooter.orEmpty(),
        )
        for (cell in cells) {
            assertFalse("Unexpected synced label in '$cell'", cell.contains("History synced", ignoreCase = true))
        }
    }

    @Test
    fun `null range keeps chunks cell and marks backlog unavailable`() {
        val r = GooseStrapHistory.readout(attempt(chunks = 3, rangeBefore = null), latch = null)
        assertEquals(StrapIdentityValue("0", "3 ch"), r.decoded)
        assertEquals(StrapIdentityValue("—", "Unavailable"), r.backlog)
        assertNeverSaysHistorySynced(r)
    }

    @Test
    fun `structured readout formats pages and explicit estimate cell`() {
        val range = structuredRange(backlogPages = 494L, estMin = 119L)
            .copy(newestUnix = 1_780_926_332L)
        val r = GooseStrapHistory.readout(attempt(chunks = 5, rangeBefore = range), latch = null)
        assertEquals("5 ch", r.decoded.sub)
        assertEquals(StrapIdentityValue("494 PG", "~119 min"), r.backlog)
        assertNeverSaysHistorySynced(r)
    }

    @Test
    fun `structured zero backlog distinguishes 0 pages from unavailable`() {
        val range = structuredRange(backlogPages = 0L, estMin = 0L)
        val r = GooseStrapHistory.readout(attempt(chunks = 0, rangeBefore = range), latch = null)
        assertEquals("0 ch", r.decoded.sub)
        assertEquals(StrapIdentityValue("0 PG", "~0 min"), r.backlog)
        assertNeverSaysHistorySynced(r)
    }

    @Test
    fun `structured readout with nonzero pages and null minutes omits duration cleanly`() {
        val range = structuredRange(backlogPages = 12L, estMin = null)
        val r = GooseStrapHistory.readout(attempt(chunks = 2, rangeBefore = range), latch = null)
        assertEquals("2 ch", r.decoded.sub)
        assertEquals(StrapIdentityValue("12 PG", "Estimate n/a"), r.backlog)
        assertNeverSaysHistorySynced(r)
    }

    @Test
    fun `structured readout with ringFault and null pages keeps unavailable without fabricating zero`() {
        val faultNullPages = structuredRange(
            backlogPages = null,
            estMin = null,
            ringFault = DataRangeReply.RingFault.CAPACITY_ZERO,
            capacityPages = 0L,
        )
        val rNull = GooseStrapHistory.readout(attempt(chunks = 1, rangeBefore = faultNullPages), latch = null)
        assertEquals("1 ch", rNull.decoded.sub)
        assertEquals(StrapIdentityValue("—", "Unavailable"), rNull.backlog)
        assertNeverSaysHistorySynced(rNull)

        val faultZeroPages = faultNullPages.copy(backlogPages = 0L, estMin = 0L)
        val rZero = GooseStrapHistory.readout(attempt(chunks = 1, rangeBefore = faultZeroPages), latch = null)
        assertEquals(StrapIdentityValue("—", "Unavailable"), rZero.backlog)
        assertNeverSaysHistorySynced(rZero)
    }

    @Test
    fun `heuristic readout suppresses counts and estimate cells`() {
        val fallback = DataRangeReply.Result.HeuristicFallback(
            reason = DataRangeReply.FallbackReason.UNKNOWN_REVISION,
            revision = 2,
            originSeq = 1,
            bodyLength = 57,
            newestUnix = 1_761_607_680L,
            oldestUnix = 1_744_830_464L,
            backlogPages = 494L,
            estimatedMinutes = 119L,
        )
        val range = RangeSnapshot.from(fallback)!!
        assertNull(range.backlogPages)
        assertNull(range.estMin)

        val r = GooseStrapHistory.readout(attempt(chunks = 4, rangeBefore = range), latch = null)
        assertEquals("4 ch", r.decoded.sub)
        assertEquals(StrapIdentityValue("—", "Unavailable"), r.backlog)
        assertNeverSaysHistorySynced(r)
        assertEquals(
            r,
            GooseStrapHistory.readout(
                attempt(chunks = 4, rangeBefore = range.copy(backlogPages = 494L, estMin = 119L)),
                latch = null,
            ),
        )
    }
}
