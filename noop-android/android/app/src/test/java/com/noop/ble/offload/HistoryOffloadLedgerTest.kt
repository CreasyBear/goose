package com.noop.ble.offload

import android.app.Application
import com.noop.ble.ledger.LinkDeviceKey
import com.noop.ble.ledger.LinkLedgerRedactor
import com.noop.protocol.DataRangeReply
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class HistoryOffloadLedgerTest {

    private fun sampleRange(trim: Long, write: Long) = RangeSnapshot(
        parseMode = DataRangeReply.MODE_STRUCTURED,
        revision = 1,
        readPage = trim,
        writePage = write,
        trimPage = trim,
        wrapState = 0L,
        capacityPages = 131_072L,
        recordEstimate = (write - trim) * 60L,
        backlogPages = write - trim,
        estMin = write - trim,
        newestUnix = 1_760_000_000L,
        newestValidity = "VALID",
    )

    @Test
    fun sqliteRoundTripOrphanClosePruneFoldCapAndZeroPii() {
        val ctx = RuntimeEnvironment.getApplication()
        val dbName = "offload_ledger_test_${UUID.randomUUID()}.db"
        val ledger = SqliteHistoryOffloadLedger(ctx, dbName)
        try {
            assertEquals("synchronous must be NORMAL (1) under WAL", 1, ledger.activeSynchronousMode())
            val devKey = LinkDeviceKey.of("AA:BB:CC:DD:EE:FF")
            val rBefore = sampleRange(1000L, 1040L)
            val rAfter = sampleRange(1000L, 1040L)

            val id1 = ledger.startAttempt(
                OffloadAttempt(
                    deviceKey = devKey,
                    linkId = "link-1",
                    sessionSeq = 1,
                    trigger = "manual",
                    family = "whoop5",
                    firmware = "50.41.1.0",
                    fwSource = "hello",
                    mode = OffloadMode.PEEK,
                    startedAtMs = 1_760_000_000_000L,
                    rangeBefore = rBefore,
                    backlogPagesBefore = 40L,
                    estMinBefore = 40L,
                ),
            )
            assertTrue(
                ledger.appendChunk(
                    OffloadChunkRow(
                        attemptId = id1,
                        idx = 1,
                        endTokenHex = "f20300001000a5a5",
                        trim = 1010L,
                        secondWord = 0xA5A50010L,
                        endUnix = 1_760_000_030L,
                        frames = 5,
                        bytes = 620,
                        recordsByType = mapOf("HISTORICAL_DATA" to 5),
                        recordsByLayout = mapOf("v18" to 5),
                        expectedCount = null,
                        receivedCount = 5,
                        firstUnix = 1_760_000_006L,
                        lastUnix = 1_760_000_030L,
                        rawBatchId = "hist-my-whoop-1010-12345678",
                        rawSha256 = "12345678".repeat(8),
                    ),
                ),
            )
            val summary = OffloadSummary.format(OffloadMode.PEEK, 5, 0, rBefore, rAfter)
            ledger.finishAttempt(
                id1,
                OffloadAttemptFinish(
                    endedAtMs = 1_760_000_010_000L,
                    end = OffloadEnd.STRAP_ENDED,
                    rangeAfter = rAfter,
                    recordsDecoded = 5,
                    frames = 5,
                    bytes = 620,
                    chunks = 1,
                    endRepeats = 4,
                    msSinceLastEnd = 60_000L,
                    acksSent = 0,
                    recordsPerSec = 0.5,
                    connPriority = "BALANCED",
                    phy = "LE_1M",
                    summary = summary,
                ),
            )
            ledger.upsertHistoryServedLatch(
                HistoryServedLatchState(
                    deviceKey = devKey,
                    firmware = "50.41.1.0",
                    verdict = HistoryServedVerdict.YES,
                    sinceMs = 1_760_000_010_000L,
                    qualifyingAttempts = 0,
                ),
            )

            // Round-trip verification
            val loaded = ledger.attemptWithChunks(id1)
            assertNotNull(loaded)
            assertEquals(OffloadMode.PEEK, loaded!!.mode)
            assertEquals(OffloadEnd.STRAP_ENDED, loaded.end)
            assertEquals(1, loaded.chunkRows.size)
            assertEquals(null, loaded.chunkRows.single().expectedCount)
            assertEquals(summary, loaded.summary)
            assertEquals(HistoryServedVerdict.YES, ledger.historyServedLatch(devKey)?.verdict)

            // Redacted JSON export: expected_count == "unavailable", zero PII leaks!
            val json = ledger.exportRedactedJson()
            assertEquals(emptyList<String>(), LinkLedgerRedactor.findPiiLeaks(json))
            val parsed = JSONObject(json)
            assertEquals(HistoryOffloadLedgerExport.FORMAT_ID, parsed.getString("format"))
            val chunkObj = parsed.getJSONArray("attempts").getJSONObject(0)
                .getJSONArray("chunk_rows").getJSONObject(0)
            assertEquals("unavailable", chunkObj.getString("expected_count"))

            // Orphan close
            val orphanId = ledger.startAttempt(
                OffloadAttempt(
                    deviceKey = devKey,
                    sessionSeq = 2,
                    trigger = "periodic",
                    family = "whoop5",
                    mode = OffloadMode.PEEK,
                    startedAtMs = 1_760_000_100_000L,
                ),
            )
            assertEquals(1, ledger.closeOrphans(1_760_000_200_000L))
            assertEquals(OffloadEnd.ORPHANED, ledger.attemptWithChunks(orphanId)?.end)

            // Grant legitimate export receipts for closed attempts before ordinary prune (W6.3 L03/L04).
            val exportedReceipts = listOfNotNull(
                ledger.attemptWithChunks(id1),
                ledger.attemptWithChunks(orphanId),
            ).flatMap { it.toExportReceipts(exportedAtMs = 1_760_000_200_000L, exportId = "exp-offload") }
            ledger.recordExportReceipts(exportedReceipts)

            // Prune by maxAgeMs and maxAttempts
            val pruned = ledger.prune(nowMs = 1_760_000_200_000L, maxAttempts = 1, maxAgeMs = 90L * 86_400_000L)
            assertEquals(1, pruned)
            assertEquals(1, ledger.recentAttempts(limit = 10).size)
            assertEquals(2, ledger.pruningCoverage().size) // 1 attempt + 1 chunk coverage record

            // Maintenance runs cleanly
            val maint = ledger.runMaintenance()
            assertTrue(maint.quickCheckOk)
            assertTrue(maint.walCheckpointed)
        } finally {
            ledger.close()
        }
    }

    @Test
    fun exportDoesNotPublishFreeTextOrReversibleDeviceKeys() {
        val marker = "Owner-Custom-Strap-Name"
        val rawAddress = "AA:BB:CC:DD:EE:FF"
        val deviceKey = LinkDeviceKey.of(rawAddress)
        val row = OffloadChunkRow(
            attemptId = 1, idx = 1, endTokenHex = "0102030405060708",
            trim = 1, secondWord = 2, endUnix = 1, frames = 1, bytes = 1,
            withheldReason = marker, rawBatchId = "$rawAddress-$marker", rawSha256 = "a".repeat(64),
            recordsByType = mapOf(marker to 1, "HISTORICAL_DATA" to 1),
        )
        val attempt = OffloadAttempt(
            id = 1, deviceKey = deviceKey, linkId = marker, firmware = marker,
            sessionSeq = 1, trigger = marker, family = "whoop5", startedAtMs = 1,
            mode = OffloadMode.PEEK, summary = marker, chunkRows = listOf(row),
        )
        val json = HistoryOffloadLedgerExport.toRedactedJson(listOf(attempt))
        assertTrue(marker !in json && rawAddress !in json && deviceKey !in json)
        assertEquals(emptyList<String>(), LinkLedgerRedactor.findPiiLeaks(json))
        val exported = JSONObject(json).getJSONArray("attempts").getJSONObject(0)
        assertEquals("device-1", exported.getString("device_key"))
        assertEquals(1, exported.getJSONArray("chunk_rows").getJSONObject(0)
            .getJSONObject("records_by_type").getInt("HISTORICAL_DATA"))
    }

    @Test
    fun chunkFoldCapBoundsStoredRowsAt4096WhilePreservingTotals() = SqliteHistoryOffloadLedger(
        RuntimeEnvironment.getApplication(), "fold_${UUID.randomUUID()}.db",
    ).use { ledger ->
        val id = ledger.startAttempt(
            OffloadAttempt(
                deviceKey = "dev_fold",
                sessionSeq = 1,
                trigger = "manual",
                family = "whoop5",
                mode = OffloadMode.ACK,
                startedAtMs = 1_760_000_000_000L,
            ),
        )
        for (i in 1..(HistoryOffloadLedger.MAX_CHUNK_ROWS_PER_ATTEMPT + 5)) {
            assertTrue(
                ledger.appendChunk(
                    OffloadChunkRow(
                        attemptId = id,
                        idx = i,
                        endTokenHex = "%016x".format(i.toLong()),
                        trim = i.toLong(),
                        secondWord = 0L,
                        endUnix = 1_760_000_000L + i,
                        frames = 1,
                        bytes = 124,
                    ),
                ),
            )
        }
        ledger.finishAttempt(id, OffloadAttemptFinish(
            endedAtMs = 1_760_010_000_000L, end = OffloadEnd.HISTORY_COMPLETE,
            recordsDecoded = 0, frames = 0, bytes = 0, chunks = 0,
        ))
        val attempt = ledger.attemptWithChunks(id)!!
        assertEquals(HistoryOffloadLedger.MAX_CHUNK_ROWS_PER_ATTEMPT, attempt.chunkRows.size)
        assertEquals(HistoryOffloadLedger.MAX_CHUNK_ROWS_PER_ATTEMPT + 5, attempt.chunks)
        assertEquals(5, attempt.chunksFolded)
        assertEquals(attempt.chunks, attempt.frames)
        assertEquals(attempt.chunks * 124, attempt.bytes)
        assertEquals(false, ledger.appendChunk(attempt.chunkRows.first().copy(attemptId = Long.MAX_VALUE)))
        // Folded 5 details must also record 5 unexported chunk_detail_fold coverage entries (W6.3 P2-02, L10).
        val foldCoverage = ledger.pruningCoverage()
        assertEquals(5, foldCoverage.size)
        assertEquals(5L, foldCoverage.sumOf { it.count })
        assertTrue(foldCoverage.all { it.reason == com.noop.data.PruningReason.CHUNK_DETAIL_FOLD && it.exportedThroughMs == null })
    }
}
