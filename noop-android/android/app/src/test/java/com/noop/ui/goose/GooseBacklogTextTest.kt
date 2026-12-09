package com.noop.ui.goose


import com.noop.ui.today.GooseBacklogText
import com.noop.protocol.DataRangeReply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Pure JVM tests for [GooseBacklogText] (W3.2, R-D5 / R10). */
class GooseBacklogTextTest {

    @Test
    fun `null readout keeps existing chunks-only text`() {
        val text = GooseBacklogText.syncStripDetail(chunksReceived = 3, readout = null)
        assertEquals("3 chunks received locally", text)
        assertFalse(text.contains("History synced", ignoreCase = true))
    }

    @Test
    fun `structured readout formats pages and explicit estimate label`() {
        val readout = DataRangeReply.BacklogReadout(
            heuristic = false,
            backlogPages = 494L,
            estimatedMinutes = 119L,
            newestUnix = 1_780_926_332L,
            newestValidity = DataRangeReply.ClockValidity.VALID,
        )
        val text = GooseBacklogText.syncStripDetail(chunksReceived = 5, readout = readout)
        assertEquals("5 chunks received locally · backlog 494 pages (about 119 min, estimate)", text)
        assertFalse(text.contains("History synced", ignoreCase = true))
    }

    @Test
    fun `structured zero backlog distinguishes 0 pages from unavailable`() {
        val readout = DataRangeReply.BacklogReadout(
            heuristic = false,
            backlogPages = 0L,
            estimatedMinutes = 0L,
            newestUnix = 1_800_000_000L,
            newestValidity = DataRangeReply.ClockValidity.VALID,
        )
        val text = GooseBacklogText.syncStripDetail(chunksReceived = 0, readout = readout)
        assertEquals("0 chunks received locally · backlog 0 pages (about 0 min, estimate)", text)
        assertFalse(text.contains("History synced", ignoreCase = true))
    }

    @Test
    fun `structured readout with nonzero pages and null minutes omits duration cleanly`() {
        val readout = DataRangeReply.BacklogReadout(
            heuristic = false,
            backlogPages = 12L,
            estimatedMinutes = null,
            newestUnix = 1_800_000_000L,
            newestValidity = DataRangeReply.ClockValidity.VALID,
        )
        val text = GooseBacklogText.syncStripDetail(chunksReceived = 2, readout = readout)
        assertEquals("2 chunks received locally · backlog 12 pages", text)
    }

    @Test
    fun `structured readout with ringFault and null pages keeps base text without fabricating zero`() {
        val readout = DataRangeReply.BacklogReadout(
            heuristic = false,
            backlogPages = null,
            estimatedMinutes = null,
            newestUnix = 1_800_000_000L,
            newestValidity = DataRangeReply.ClockValidity.VALID,
            ringFault = DataRangeReply.RingFault.CAPACITY_ZERO,
        )
        val text = GooseBacklogText.syncStripDetail(chunksReceived = 1, readout = readout)
        assertEquals("1 chunks received locally", text)
    }

    @Test
    fun `heuristic readout labels the source and never renders a count or estimate`() {
        val readout = DataRangeReply.BacklogReadout(
            heuristic = true,
            backlogPages = null,
            estimatedMinutes = null,
            newestUnix = 1_761_607_680L,
            newestValidity = null,
            oldestUnix = 1_744_830_464L,
        )
        val text = GooseBacklogText.syncStripDetail(chunksReceived = 4, readout = readout)
        assertEquals("4 chunks received locally · backlog (heuristic)", text)
        assertFalse(text.contains("History synced", ignoreCase = true))
        assertEquals(text, GooseBacklogText.syncStripDetail(4, readout.copy(backlogPages = 494L, estimatedMinutes = 119L)))
    }
}
