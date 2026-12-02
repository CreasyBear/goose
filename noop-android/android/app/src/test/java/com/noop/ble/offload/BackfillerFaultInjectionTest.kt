package com.noop.ble.offload

import android.app.Application
import com.noop.ble.Backfiller
import com.noop.ble.SyntheticStrapHistory
import com.noop.ble.TrimCursorStore
import com.noop.data.InsertCounts
import com.noop.data.StreamBatch
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import com.noop.protocol.DeviceFamily
import com.noop.protocol.MetadataType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.lang.reflect.Proxy

/**
 * Fault-injection proof across all 4 durability barriers:
 * 1. Decoded repository insert failure
 * 2. Raw archive failure
 * 3. Ledger append failure
 * 4. Cursor store (`last_end_seen`) failure
 *
 * Each barrier MUST withhold ACK 23 (0 ACKs), leave `last_ack_sent` unset, latch `persistStalled`,
 * and leave idempotent identical rows when the same chunk is replayed cleanly on the next session.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class BackfillerFaultInjectionTest {

    private class ScriptedDao(var failInsert: Boolean = false) {
        val hrByTs = LinkedHashMap<Long, Int>()
        val proxy: WhoopDao = Proxy.newProxyInstance(
            WhoopDao::class.java.classLoader,
            arrayOf(WhoopDao::class.java),
        ) { _, method, args ->
            when (method.name) {
                "insertHr" -> {
                    if (failInsert) throw IOException("simulated decoded DB write failure")
                    @Suppress("UNCHECKED_CAST")
                    val rows = args?.get(0) as? List<com.noop.data.HrSample> ?: emptyList()
                    var inserted = 0L
                    for (r in rows) {
                        if (!hrByTs.containsKey(r.ts)) {
                            hrByTs[r.ts] = r.bpm
                            inserted++
                        }
                    }
                    List(rows.size) { 1L }
                }
                "insertRr", "insertSpo2", "insertSkinTemp", "insertResp", "insertGravity",
                "insertSteps", "insertSleepStates", "insertEvents", "insertBattery",
                "insertPpgHr", "insertPpgWaveform", "insertEcgWaveform", "insertV18Aux",
                -> {
                    if (failInsert) throw IOException("simulated decoded DB write failure")
                    val list = args?.get(0) as? List<*> ?: emptyList<Any>()
                    List(list.size) { 1L }
                }
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Double::class.javaPrimitiveType -> 0.0
                    Float::class.javaPrimitiveType -> 0f
                    List::class.java -> emptyList<Any>()
                    else -> null
                }
            }
        } as WhoopDao
    }

    private fun chunkFrames(trim: Long = 1010L): List<ByteArray> {
        val tok = SyntheticStrapHistory.buildNonDerivableToken(trim)
        return listOf(
            SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_START, 1, 1_760_000_000L, ByteArray(8)),
            SyntheticStrapHistory.buildR18HistoricalRecord(1L, 1_760_000_010L, 62),
            SyntheticStrapHistory.buildR18HistoricalRecord(2L, 1_760_000_016L, 64),
            SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_END, 2, 1_760_000_016L, tok),
        )
    }

    private enum class Barrier(val step: DurabilityStep, val reason: String) {
        DECODED_INSERT(DurabilityStep.DECODED_ROWS, "decoded-insert-failed"),
        CORE_CONFIRMATION(DurabilityStep.DECODED_ROWS, "core-not-banked"),
        REJECTED_ARCHIVE(DurabilityStep.REJECTED_ARCHIVE, "rejected-archive-failed"),
        RAW_ARCHIVE(DurabilityStep.RAW_ARCHIVE, "raw-outbox-fsync-failed"),
        RAW_RECEIPT(DurabilityStep.RAW_ARCHIVE, "raw-archive-receipt-invalid"),
        LEDGER_APPEND(DurabilityStep.LEDGER_ROW, "ledger-append-failed"),
        CURSOR_WRITE(DurabilityStep.END_CURSOR, "cursor-store-failed"),
    }

    @Test
    fun allFiveBarriersHoldAck23AndReplayIdempotently() = runBlocking {
        for (barrier in Barrier.entries) {
            val dao = ScriptedDao(failInsert = barrier == Barrier.DECODED_INSERT)
            val repo = WhoopRepository(dao.proxy)
            val cursors = LinkedHashMap<String, Long>()
            var failCursor = barrier == Barrier.CURSOR_WRITE
            var failRejected = barrier == Barrier.REJECTED_ARCHIVE
            var failReceipt = barrier == Barrier.RAW_RECEIPT
            var failCore = barrier == Barrier.CORE_CONFIRMATION
            val rejectArchive = com.noop.ble.RawHistoryArchive(org.robolectric.RuntimeEnvironment.getApplication())
            val cursorStore = object : TrimCursorStore {
                override suspend fun set(name: String, value: Long) {
                    if (failCursor) throw IOException("simulated cursor failure")
                    cursors[name] = value
                }
                override suspend fun get(name: String): Long? = cursors[name]
            }
            val archive = InMemoryRawChunkArchive().apply {
                if (barrier == Barrier.RAW_ARCHIVE) failNext = "simulated-raw-disk-full"
            }
            val ledger = InMemoryHistoryOffloadLedger().apply {
                if (barrier == Barrier.LEDGER_APPEND) failNextAppend = true
            }
            val acks = mutableListOf<CommittedChunk>()
            val backfiller = Backfiller(
                repository = repo,
                deviceId = "test-strap",
                cursorStore = cursorStore,
                ackSink = { chunk ->
                    acks += chunk
                    AckDisposition.SENT
                },
                rejectedSink = { rejected, trim, _ ->
                    if (failRejected) throw IOException("simulated reject archive failure")
                    rejectArchive.append(rejected, trim, DeviceFamily.WHOOP5).written
                },
                confirmDecodedDurability = { _, _, _, _, _, _ ->
                    if (failCore) throw IOException("simulated native banking failure")
                    true
                },
                rawArchiveSink = RawChunkArchiveSink { meta, frames ->
                    val result = archive.archive(meta, frames)
                    if (failReceipt && result is RawArchiveResult.Durable) {
                        RawArchiveResult.Durable(result.receipt.copy(frames = frames.size + 1))
                    } else result
                },
                ack23Enabled = { true },
                offloadLedgerProvider = { ledger },
                wallClockMs = { 1_760_001_000_000L },
            )

            // Faulted session: MUST yield 0 ACK 23s, unset last_ack_sent, persistStalled = true.
            val valid = chunkFrames(1010L)
            val corrupt = valid[1].copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
            val frames = valid.dropLast(1) + listOf(corrupt, valid.last())
            backfiller.begin(DeviceFamily.WHOOP5)
            for (f in frames) backfiller.ingest(f)

            assertEquals("Barrier $barrier must withhold ACK 23", 0, acks.size)
            assertNull("Barrier $barrier must leave last_ack_sent unset", cursors[Backfiller.LAST_ACK_SENT_CURSOR])
            assertNull("Barrier $barrier must leave last_end_seen unset", cursors[Backfiller.LAST_END_SEEN_CURSOR])
            val failed = ledger.latestAttempt()!!.chunkRows.single()
            backfiller.ingest(frames.last())
            assertEquals(barrier.step, backfiller.withheldStep)
            assertEquals(barrier.reason, backfiller.withheldReason)
            assertEquals(barrier.step.name, failed.withheldStep)
            assertEquals(barrier.reason, failed.withheldReason)
            assertTrue("Barrier $barrier must latch persistStalled", backfiller.persistStalled)

            // Heal the fault and replay the exact same chunk twice: first succeeds cleanly with 1 ACK,
            // raw outbox stays deduplicated to 1 batch (content-hashed batchId), and HR rows stay identical.
            dao.failInsert = false
            failCursor = false
            failRejected = false
            failCore = false
            failReceipt = false
            backfiller.begin(DeviceFamily.WHOOP5)
            for (f in frames) backfiller.ingest(f)

            assertEquals("Recovered replay after $barrier must send 1 ACK", 1, acks.size)
            assertEquals(1010L, cursors[Backfiller.LAST_ACK_SENT_CURSOR])
            assertEquals(1010L, cursors[Backfiller.LAST_END_SEEN_CURSOR])
            assertEquals("Raw outbox must deduplicate identical replayed chunk ($barrier)", 1, archive.outbox.allBatches().size)
            assertEquals("HR rows must be idempotent across fault + replay ($barrier)", mapOf(1_760_000_010L to 62, 1_760_000_016L to 64), dao.hrByTs)

            // Replay exact same chunk a second time -> still 1 raw outbox batch and identical HR rows.
            backfiller.begin(DeviceFamily.WHOOP5)
            for (f in frames) backfiller.ingest(f)
            assertEquals(1, archive.outbox.allBatches().size)
            assertEquals(mapOf(1_760_000_010L to 62, 1_760_000_016L to 64), dao.hrByTs)
        }
    }

    @Test
    fun resealedShortHistoryEndRetainsRowsButCannotAdvanceACursorOrAcknowledge() = runBlocking {
        val dao = ScriptedDao()
        val repo = WhoopRepository(dao.proxy)
        val cursors = LinkedHashMap<String, Long>()
        val cursorStore = object : TrimCursorStore {
            override suspend fun set(name: String, value: Long) { cursors[name] = value }
            override suspend fun get(name: String): Long? = cursors[name]
        }
        val ledger = InMemoryHistoryOffloadLedger()
        val acks = mutableListOf<CommittedChunk>()
        val backfiller = Backfiller(
            repository = repo,
            deviceId = "test-strap",
            cursorStore = cursorStore,
            ackSink = { chunk -> acks += chunk; AckDisposition.SENT },
            rawArchiveSink = InMemoryRawChunkArchive(),
            ack23Enabled = { true },
            offloadLedgerProvider = { ledger },
            wallClockMs = { 1_760_001_000_000L },
        )

        // Checksum-valid 28-byte truncated WHOOP 5 HISTORY_END whose payloadLimit = 24 < 21 + 4 = 25
        // (cannot hold even the 4-byte trim_cursor without reading into the CRC32 trailer).
        val shortEnd = ByteArray(28)
        shortEnd[0] = 0xAA.toByte()
        shortEnd[1] = 0x01
        val declLen = shortEnd.size - 8 // 20 -> payloadLimit = 24, CRC32 at 24..27
        shortEnd[2] = (declLen and 0xFF).toByte()
        shortEnd[3] = ((declLen ushr 8) and 0xFF).toByte()
        shortEnd[4] = 0x01
        shortEnd[5] = 0x00
        val h16 = com.noop.protocol.Crc.crc16Modbus(shortEnd, 0, 6)
        shortEnd[6] = (h16 and 0xFF).toByte()
        shortEnd[7] = ((h16 ushr 8) and 0xFF).toByte()
        shortEnd[8] = 56
        shortEnd[9] = 2
        shortEnd[10] = MetadataType.HISTORY_END.rawValue.toByte()
        val unix = 1_760_000_016L
        shortEnd[11] = (unix and 0xFF).toByte()
        shortEnd[12] = ((unix shr 8) and 0xFF).toByte()
        shortEnd[13] = ((unix shr 16) and 0xFF).toByte()
        shortEnd[14] = ((unix shr 24) and 0xFF).toByte()
        val trim = 1010L
        shortEnd[21] = (trim and 0xFF).toByte()
        shortEnd[22] = ((trim shr 8) and 0xFF).toByte()
        shortEnd[23] = ((trim shr 16) and 0xFF).toByte()
        val c32 = com.noop.protocol.Crc.crc32(shortEnd, 8, shortEnd.size - 4)
        shortEnd[24] = (c32 and 0xFF).toByte()
        shortEnd[25] = ((c32 shr 8) and 0xFF).toByte()
        shortEnd[26] = ((c32 shr 16) and 0xFF).toByte()
        shortEnd[27] = ((c32 shr 24) and 0xFF).toByte()
        assertNull("Precondition: EndToken.parse must reject truncated END frame (limit=24)", EndToken.parse(shortEnd, DeviceFamily.WHOOP5))

        backfiller.begin(DeviceFamily.WHOOP5)
        backfiller.ingest(SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_START, 1, 1_760_000_000L, ByteArray(8)))
        backfiller.ingest(SyntheticStrapHistory.buildR18HistoricalRecord(1L, 1_760_000_010L, 62))
        backfiller.ingest(SyntheticStrapHistory.buildR18HistoricalRecord(2L, 1_760_000_016L, 64))
        backfiller.ingest(shortEnd)

        assertEquals("Truncated END must send 0 ACKs", 0, acks.size)
        assertNull("Truncated END must not advance last_end_seen", cursors[Backfiller.LAST_END_SEEN_CURSOR])
        assertNull("Truncated END must not advance last_ack_sent", cursors[Backfiller.LAST_ACK_SENT_CURSOR])
        // P0 #2: raw outbox fsync succeeded, so a protocol-truncated END must NOT falsely latch persistStalled.
        assertTrue("Truncated END with healthy fsync must NOT latch persistStalled", !backfiller.persistStalled)

        val attempt = ledger.latestAttempt()!!
        assertEquals(1, attempt.chunkRows.size)
        assertEquals("invalid-end-token", attempt.chunkRows[0].withheldReason)
        assertEquals(2, attempt.chunkRows[0].frames)
        assertEquals(mapOf(1_760_000_010L to 62, 1_760_000_016L to 64), dao.hrByTs)

        // A later full END remains locally durable. Only a new attempt restores the trim boundary.
        val validTok = SyntheticStrapHistory.buildNonDerivableToken(1020L)
        backfiller.ingest(SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_END, 3, 1_760_000_020L, validTok))
        assertTrue(acks.isEmpty())
        assertEquals(1020L, cursors[Backfiller.LAST_END_SEEN_CURSOR])
        assertNull(cursors[Backfiller.LAST_ACK_SENT_CURSOR])
        backfiller.begin(DeviceFamily.WHOOP5)
        backfiller.ingest(SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_END, 4, 1_760_000_020L, validTok))
        assertEquals(1, acks.size)
        assertEquals(1020L, cursors[Backfiller.LAST_ACK_SENT_CURSOR])
    }

    @Test
    fun expectedCountShortfallWithholdsAckWithinBudgetAndAcceptsAfterBudgetSpent() = runBlocking {
        val dao = ScriptedDao()
        val repo = WhoopRepository(dao.proxy)
        val cursors = LinkedHashMap<String, Long>()
        val cursorStore = object : TrimCursorStore {
            override suspend fun set(name: String, value: Long) { cursors[name] = value }
            override suspend fun get(name: String): Long? = cursors[name]
        }
        val ledger = InMemoryHistoryOffloadLedger()
        val acks = mutableListOf<CommittedChunk>()
        val backfiller = Backfiller(
            repository = repo,
            deviceId = "test-strap",
            cursorStore = cursorStore,
            ackSink = { chunk -> acks += chunk; AckDisposition.SENT },
            rawArchiveSink = InMemoryRawChunkArchive(),
            ack23Enabled = { true },
            offloadLedgerProvider = { ledger },
            endTokenLayout = EndTokenLayoutRegistry.u16At(29),
            wallClockMs = { 1_760_001_000_000L },
        )

        val tok = SyntheticStrapHistory.buildNonDerivableToken(2010L)
        val endWithExpected5 = SyntheticStrapHistory.buildMetadataFrame(
            type = MetadataType.HISTORY_END,
            strapSeq = 2,
            unix = 1_760_000_020L,
            token = tok,
            expectedCountOffset = 29,
            expectedCount = 5,
        )
        val r1 = SyntheticStrapHistory.buildR18HistoricalRecord(1L, 1_760_000_010L, 60)
        val r2 = SyntheticStrapHistory.buildR18HistoricalRecord(2L, 1_760_000_016L, 61)
        val r3 = SyntheticStrapHistory.buildR18HistoricalRecord(3L, 1_760_000_020L, 62)

        backfiller.begin(DeviceFamily.WHOOP5)
        backfiller.ingest(SyntheticStrapHistory.buildMetadataFrame(MetadataType.HISTORY_START, 1, 1_760_000_000L, ByteArray(8)))

        // Shortfall 1/2 (3 received vs 5 expected): withheld, 0 ACKs, not persistStalled.
        for (f in listOf(r1, r2, r3, endWithExpected5)) backfiller.ingest(f)
        assertEquals(0, acks.size)
        assertNull(cursors[Backfiller.LAST_ACK_SENT_CURSOR])
        assertTrue(!backfiller.persistStalled)
        assertTrue(ledger.latestAttempt()!!.chunkRows.last().withheldReason!!.contains("expected-count-shortfall"))

        // Shortfall 2/2: still withheld, 0 ACKs.
        for (f in listOf(r1, r2, r3, endWithExpected5)) backfiller.ingest(f)
        assertEquals(0, acks.size)
        assertNull(cursors[Backfiller.LAST_ACK_SENT_CURSOR])

        // Retry 3 (budget=2 spent -> ShortfallAccepted): ACK 23 sent and last_ack_sent advanced!
        for (f in listOf(r1, r2, r3, endWithExpected5)) backfiller.ingest(f)
        assertEquals(1, acks.size)
        assertEquals(2010L, cursors[Backfiller.LAST_ACK_SENT_CURSOR])
    }
}
