package com.noop.ui.device

import com.noop.ble.offload.OffloadAttempt
import com.noop.ble.offload.OffloadEnd
import com.noop.ble.offload.OffloadMode
import com.noop.ui.glossary.GooseSourceLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The page says that a sync worked only when records came, and that the strap was cleared only when it was. */
class StrapSyncStatusTest {
    private fun attempt(mode: OffloadMode, records: Int, before: Long?, after: Long?, end: OffloadEnd? = OffloadEnd.HISTORY_COMPLETE) =
        OffloadAttempt(
            deviceKey = "d", sessionSeq = 1, trigger = "connect", family = "whoop5", mode = mode, startedAtMs = 0L,
            end = end, backlogPagesBefore = before, backlogPagesAfter = after, recordsDecoded = records,
        )

    private fun status(attempt: OffloadAttempt?, failed: Boolean = false, backfilling: Boolean = false) =
        strapSyncStatus(attempt, failed, backfilling, syncChunks = 0, decodedChunks = 3, recency = "Synced 20:40")

    @Test fun aLookHasNoPercentageAndIsNotCalledSynced() {
        val look = status(attempt(OffloadMode.PEEK, records = 50, before = 80, after = 80))
        assertNull(look.fraction)
        assertFalse(look.label.contains("sync", ignoreCase = true))
        assertFalse(look.label.contains("%"))
    }

    @Test fun anAttemptThatBroughtNothingSaysSo() {
        for (mode in OffloadMode.entries) {
            val nothing = status(attempt(mode, records = 0, before = null, after = null))
            assertEquals("Nothing came", nothing.label)
            assertNull(nothing.fraction)
        }
        val row = GooseStrapHistory.lastSyncOrPeekRow(
            attempt(OffloadMode.PEEK, records = 0, before = null, after = null, end = OffloadEnd.APP_TIMEOUT),
            lastSyncAt = null, lastPeekAt = 1_000L, ackEnabled = false, syncChunks = 0, decodedChunks = 0, nowSec = 1_010L,
        )
        assertTrue(row.delta.contains("nothing"))
    }

    @Test fun aSyncThatClearedTheStrapSaysHowMuch() {
        val half = status(attempt(OffloadMode.ACK, records = 50, before = 100, after = 50))
        assertEquals("50% cleared", half.label)
        assertEquals(0.5f, half.fraction!!, 1e-6f)
        assertEquals("Synced 20:40", status(null).label)
        assertEquals("Interrupted", status(attempt(OffloadMode.ACK, 50, 100, 50), failed = true).label)
        assertEquals("3 ch", status(attempt(OffloadMode.PEEK, 0, 80, null, end = null), backfilling = true).label)
    }

    /** strap-127: also after a restart, when the record of the sync is all that is left of it. */
    @Test fun aSyncThatThePhoneCouldNotStoreIsNotCalledRead() {
        for (mode in OffloadMode.entries) for (failed in listOf(true, false)) {
            assertEquals("Not all stored", status(attempt(mode, 50, 100, 50, end = OffloadEnd.STORE_FAILURE), failed).label)
        }
        assertEquals("a new sync runs", "3 ch",
            status(attempt(OffloadMode.PEEK, 50, 80, 80, end = OffloadEnd.STORE_FAILURE), failed = true, backfilling = true).label)
    }

    @Test fun theNewerOfALookAndASyncIsNamedForWhatItWas() {
        assertTrue(GooseSourceLabel.formatHistoryRecency(1_000L, 2_000L, 2_060L).startsWith("Peeked"))
        assertTrue(GooseSourceLabel.formatHistoryRecency(2_000L, 1_000L, 2_060L).startsWith("Synced"))
        assertEquals("not read is not never", "Reading the last sync", GooseSourceLabel.formatHistoryRecency(null, null, 2_060L, isRead = false))
        assertEquals("Not synced yet", GooseSourceLabel.formatHistoryRecency(null, null, 2_060L, isRead = true))
        assertTrue("a sync since the start is known", GooseSourceLabel.formatHistoryRecency(1_000L, null, 2_060L, isRead = false).startsWith("Synced"))
        assertTrue(GooseSourceLabel.formatHistoryRecency(null, 1_000L, 2_060L).startsWith("Peeked"))
    }
}
