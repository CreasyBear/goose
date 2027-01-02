package com.noop.ble.offload

import android.app.Application
import android.os.Looper
import com.noop.ble.WhoopBleClient
import com.noop.ble.finalizeOffloadAttempt
import com.noop.protocol.DataRangeReply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The end of a sync is saved with the verdict whether this strap hands over its history at all. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class EndOfSyncRecordTest {
    private val client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
    private val memory = InMemoryHistoryOffloadLedger()

    /** An empty sync of a strap that says it has forty pages: three of them mean that it hands over nothing. */
    private fun endEmptySync(id: Long) = client.assembly.finalizeOffloadAttempt(
        attemptId = id, deviceKey = "strap", firmware = "50.1", mode = OffloadMode.PEEK, end = OffloadEnd.HISTORY_COMPLETE,
        startedAtMs = 1_800_000_000_000L, endedAtMs = 1_800_000_060_000L,
        rangeBefore = RangeSnapshot(DataRangeReply.MODE_STRUCTURED, revision = 1, trimPage = 0, writePage = 40, capacityPages = 100, backlogPages = 40),
        rangeAfter = null, recordsDecoded = 0, frames = 1, bytes = 1, chunks = 1, endRepeats = 0, msSinceLastEnd = null, acksSent = 0,
        liveHrSeen = true, connPriority = null, phy = null,
    )

    private fun begin() = memory.startAttempt(OffloadAttempt(
        deviceKey = "strap", sessionSeq = 1, trigger = "manual", family = "whoop5", mode = OffloadMode.PEEK, startedAtMs = 1_800_000_000_000L,
    ))

    @Test
    fun aSyncCountsOnceHoweverOftenItsEndIsSaved() {
        client.historyOffloadLedger = memory
        val first = begin()
        repeat(3) { endEmptySync(first) }
        assertEquals(1, memory.historyServedLatch("strap")?.qualifyingAttempts)
        endEmptySync(begin())
        assertEquals("another one counts", 2, memory.historyServedLatch("strap")?.qualifyingAttempts)
    }

    /** The page would go on saying that the sync runs. */
    @Test
    fun thePagesReadAgainAlsoWhenTheEndCouldNotBeSaved() {
        client.historyOffloadLedger = object : HistoryOffloadLedger by memory {
            override fun enqueueOrdered(block: () -> Unit) = block()
            override fun recentAttempts(limit: Int, deviceKey: String?): List<OffloadAttempt> = error("disk full")
        }
        val before = client.historyOffloadRevision.value
        endEmptySync(begin())
        assertTrue(client.historyOffloadRevision.value > before)
    }
}
