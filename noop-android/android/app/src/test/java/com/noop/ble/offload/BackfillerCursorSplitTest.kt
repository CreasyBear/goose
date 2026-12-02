package com.noop.ble.offload

import android.app.Application
import android.content.Context
import com.noop.ble.Backfiller
import com.noop.ble.PrefsTrimCursorStore
import com.noop.ble.SyntheticStrapHistory
import com.noop.ble.WhoopBleClient
import com.noop.data.WhoopRepository
import com.noop.protocol.DeviceFamily
import com.noop.protocol.MetadataType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class BackfillerCursorSplitTest {

    private fun testRepo(): WhoopRepository = SyntheticStrapHistory.inMemoryWhoopRepository()

    @Test
    fun legacyStrapTrimMigratesOnceToLastEndSeenOnlyAndNeverSeedsLastAckSent() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences("cursor_split_migration_test", Context.MODE_PRIVATE)
        prefs.edit().clear().putLong(Backfiller.STRAP_TRIM_CURSOR, 77_777L).commit()

        val store = PrefsTrimCursorStore(prefs)
        assertEquals(77_777L, store.get(Backfiller.LAST_END_SEEN_CURSOR))
        assertNull("Legacy strap_trim must NEVER seed last_ack_sent", store.get(Backfiller.LAST_ACK_SENT_CURSOR))
        assertNull("Legacy strap_trim removed after one-shot migration", store.get(Backfiller.STRAP_TRIM_CURSOR))
    }

    @Test
    fun peekModeWritesLastEndSeenOnlyAndLeavesLastAckSentUnsetWhileAckModeUpdatesBothOnSent() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences("cursor_split_peek_vs_ack", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val store = PrefsTrimCursorStore(prefs)
        val archive = InMemoryRawChunkArchive()
        val ledger = InMemoryHistoryOffloadLedger()
        var ackEnabled = false
        var ackDisposition = AckDisposition.SENT
        val acks = mutableListOf<CommittedChunk>()

        val backfiller = Backfiller(
            repository = testRepo(),
            deviceId = "test-strap",
            cursorStore = store,
            ackSink = { chunk ->
                acks += chunk
                ackDisposition
            },
            rawArchiveSink = archive,
            ack23Enabled = { ackEnabled },
            offloadLedgerProvider = { ledger },
            wallClockMs = { 1_760_001_000_000L },
        )

        val token1 = SyntheticStrapHistory.buildNonDerivableToken(1010L)
        val rec1 = SyntheticStrapHistory.buildR18HistoricalRecord(1L, 1_760_000_010L, 60)
        val start = SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_START, 1, 1_760_000_000L, ByteArray(8))
        val end1 = SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_END, 2, 1_760_000_010L, token1)

        // 1. Peek mode (ACK off): last_end_seen advances, last_ack_sent stays null, 0 ACKs.
        backfiller.begin(DeviceFamily.WHOOP5)
        backfiller.ingest(start)
        backfiller.ingest(rec1)
        backfiller.ingest(end1)

        assertEquals(0, acks.size)
        assertEquals(1010L, store.get(Backfiller.LAST_END_SEEN_CURSOR))
        assertNull(store.get(Backfiller.LAST_ACK_SENT_CURSOR))
        assertNull(backfiller.lastAckedTrim)

        // 2. ACK ON, but ackSink returns HELD_CORE_NOT_BANKED: last_ack_sent MUST NOT advance.
        ackEnabled = true
        ackDisposition = AckDisposition.HELD_CORE_NOT_BANKED
        // Turning ACK on does not upgrade a peek attempt that is already running.
        backfiller.ingest(end1)
        assertEquals(0, acks.size)
        backfiller.begin(DeviceFamily.WHOOP5)
        val token2 = SyntheticStrapHistory.buildNonDerivableToken(1020L)
        val rec2 = SyntheticStrapHistory.buildR18HistoricalRecord(2L, 1_760_000_020L, 61)
        val end2 = SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_END, 3, 1_760_000_020L, token2)
        backfiller.ingest(rec2)
        backfiller.ingest(end2)

        assertEquals(1, acks.size)
        assertEquals(1020L, store.get(Backfiller.LAST_END_SEEN_CURSOR))
        assertNull("HELD_CORE_NOT_BANKED must not advance last_ack_sent", store.get(Backfiller.LAST_ACK_SENT_CURSOR))
        assertNull(backfiller.lastAckedTrim)

        // 3. ACK ON, ackSink returns SENT: last_ack_sent and lastAckedTrim advance.
        ackDisposition = AckDisposition.SENT
        backfiller.begin(DeviceFamily.WHOOP5)
        val token3 = SyntheticStrapHistory.buildNonDerivableToken(1030L)
        val rec3 = SyntheticStrapHistory.buildR18HistoricalRecord(3L, 1_760_000_030L, 62)
        val end3 = SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_END, 4, 1_760_000_030L, token3)
        backfiller.ingest(rec3)
        backfiller.ingest(end3)

        assertEquals(2, acks.size)
        assertEquals(1030L, store.get(Backfiller.LAST_END_SEEN_CURSOR))
        assertEquals(1030L, store.get(Backfiller.LAST_ACK_SENT_CURSOR))
        assertEquals(1030L, backfiller.lastAckedTrim)
    }
}
