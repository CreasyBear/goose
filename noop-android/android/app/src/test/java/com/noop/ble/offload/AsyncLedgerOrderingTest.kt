package com.noop.ble.offload

import android.app.Application
import com.noop.ble.ledger.FirmwareCapabilityObservation
import com.noop.ble.ledger.LinkDeviceKey
import com.noop.ble.ledger.LinkIdentity
import com.noop.ble.ledger.LinkLedgerRecord
import com.noop.ble.ledger.SqliteFirmwareCapabilityStore
import com.noop.ble.ledger.SqliteLinkLedger
import com.noop.protocol.DataRangeReply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * RC-H6 T3-2 verification tests for off-`goose-ble-gatt` ordered SQLite ledger queues:
 * - [SqliteHistoryOffloadLedger] (`asyncWrites = true`): strict FIFO ordering, monotonic
 *   collision-free `attemptId` assignment across attempts & reopens, zero caller-thread SQLite I/O,
 *   synchronous `appendChunk` durability barrier before ACK 23, and clean `flush()` / `close()`.
 * - [SqliteLinkLedger] (`asyncWrites = true`): off-caller-thread FIFO `upsert` / orphan-close
 *   and clean `flush()` before reads/export/disconnect.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class AsyncLedgerOrderingTest {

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
    fun offloadLedgerAsyncWritesPreserveFifoOrderingOffCallerThreadAndMonotonicIds() {
        val ctx = RuntimeEnvironment.getApplication()
        val dbName = "async_offload_ledger_${UUID.randomUUID()}.db"
        var nowMs = 1_760_000_000_000L
        val ledger = SqliteHistoryOffloadLedger(ctx, dbName, clockMs = { nowMs }, asyncWrites = true)
        try {
            val devKey = LinkDeviceKey.of("AA:BB:CC:DD:EE:FF")
            val callerThreadName = Thread.currentThread().name
            val writerThreadName = AtomicReference<String>()
            val gateEntered = CountDownLatch(1)
            val releaseGate = CountDownLatch(1)
            val order = CopyOnWriteArrayList<String>()

            // Block the single-thread writer to prove caller-thread calls never block on SQLite.
            ledger.enqueueOrdered {
                writerThreadName.set(Thread.currentThread().name)
                order.add("gate")
                gateEntered.countDown()
                releaseGate.await(5, TimeUnit.SECONDS)
            }
            assertTrue("writer thread should start immediately", gateEntered.await(5, TimeUnit.SECONDS))
            assertTrue(
                "writer must run off caller thread ($callerThreadName), saw ${writerThreadName.get()}",
                writerThreadName.get() != callerThreadName && writerThreadName.get() == "goose-offload-ledger-io",
            )

            // Queue orphan close + startAttempt + updateRangeBefore while the writer thread is stalled.
            // None of these may block the caller thread.
            ledger.enqueueCloseOrphans(nowMs)
            val id1 = ledger.startAttempt(
                OffloadAttempt(
                    deviceKey = devKey,
                    linkId = "link-async-1",
                    sessionSeq = 1,
                    trigger = "manual",
                    family = "whoop5",
                    firmware = "50.41.1.0",
                    fwSource = "hello",
                    mode = OffloadMode.ACK,
                    startedAtMs = nowMs,
                ),
            )
            val rBefore = sampleRange(1000L, 1020L)
            ledger.updateRangeBefore(id1, rBefore)
            ledger.enqueueOrdered { order.add("after-update-range") }

            // Release the writer and invoke appendChunk (the durability barrier called from ioScope before ACK 23).
            releaseGate.countDown()
            val appended = ledger.appendChunk(
                OffloadChunkRow(
                    attemptId = id1,
                    idx = 1,
                    endTokenHex = "0102030405060708",
                    trim = 1010L,
                    secondWord = 0x11223344L,
                    endUnix = 1_760_000_030L,
                    frames = 4,
                    bytes = 480,
                    recordsByType = mapOf("HISTORICAL_DATA" to 4),
                    recordsByLayout = mapOf("v18" to 4),
                    receivedCount = 4,
                    firstUnix = 1_760_000_005L,
                    lastUnix = 1_760_000_030L,
                ),
            )
            assertTrue("appendChunk must succeed strictly after startAttempt commits", appended)
            ledger.markChunkAck(id1, 1, AckDisposition.SENT)

            val rAfter = sampleRange(1010L, 1020L)
            ledger.enqueueOrdered {
                order.add("finalize-start")
                ledger.finishAttempt(
                    id1,
                    OffloadAttemptFinish(
                        endedAtMs = nowMs + 5_000L,
                        end = OffloadEnd.HISTORY_COMPLETE,
                        rangeAfter = rAfter,
                        recordsDecoded = 4,
                        frames = 4,
                        bytes = 480,
                        chunks = 1,
                        acksSent = 1,
                        summary = "ack: 4 records",
                    ),
                )
                ledger.upsertHistoryServedLatch(
                    HistoryServedLatchState(
                        deviceKey = devKey,
                        firmware = "50.41.1.0",
                        verdict = HistoryServedVerdict.YES,
                        sinceMs = nowMs + 5_000L,
                        qualifyingAttempts = 0,
                    ),
                )
                order.add("finalize-done")
            }

            // Second attempt must get a strictly larger monotonic ID even when wall clock steps BACKWARD (RC-H6 L5).
            nowMs -= 3_600_000L
            val id2 = ledger.startAttempt(
                OffloadAttempt(
                    deviceKey = devKey,
                    linkId = "link-async-2",
                    sessionSeq = 2,
                    trigger = "periodic",
                    family = "whoop5",
                    mode = OffloadMode.PEEK,
                    startedAtMs = nowMs + 3_610_000L,
                ),
            )
            assertTrue("attemptIds must stay strictly monotonic across backward clock jump ($id2 > $id1 > 0)", id1 > 0L && id2 > id1)
            nowMs += 3_600_000L

            // Verify flush(timeoutMs) honors its bounded wait timeout while writer is stalled (RC-H6 L5).
            val stallEntered = CountDownLatch(1)
            val stallRelease = CountDownLatch(1)
            ledger.enqueueOrdered {
                stallEntered.countDown()
                stallRelease.await(5, TimeUnit.SECONDS)
            }
            assertTrue(stallEntered.await(5, TimeUnit.SECONDS))
            assertFalse("flush(timeoutMs) must return false when writer exceeds timeoutMs", ledger.flush(timeoutMs = 50L))
            stallRelease.countDown()

            // Flush before export/disconnect and verify every FIFO write persisted cleanly.
            assertTrue(ledger.flush())
            assertEquals(listOf("gate", "after-update-range", "finalize-start", "finalize-done"), order.toList())

            val loaded1 = ledger.attemptWithChunks(id1)
            assertNotNull(loaded1)
            assertEquals(20L, loaded1!!.backlogPagesBefore)
            assertEquals(10L, loaded1.backlogPagesAfter)
            assertEquals(OffloadEnd.HISTORY_COMPLETE, loaded1.end)
            assertEquals(1, loaded1.acksSent)
            assertEquals(1, loaded1.chunkRows.size)
            assertEquals(AckDisposition.SENT.wireName, loaded1.chunkRows.single().ackDisposition)
            assertEquals(HistoryServedVerdict.YES, ledger.historyServedLatch(devKey)?.verdict)

            // Appending to an already-closed attempt must fail closed (durability barrier).
            assertFalse(
                ledger.appendChunk(
                    OffloadChunkRow(
                        attemptId = id1,
                        idx = 2,
                        endTokenHex = "090a0b0c0d0e0f10",
                        trim = 1020L,
                        secondWord = 0x55667788L,
                        endUnix = 1_760_000_060L,
                        frames = 1,
                        bytes = 120,
                    ),
                ),
            )

            // Close drains queued writes cleanly; reopen must close the open id2 orphan and allocate a non-colliding id3.
            ledger.close()
        } finally {
            ledger.close()
        }

        val reopened = SqliteHistoryOffloadLedger(ctx, dbName, clockMs = { nowMs }, asyncWrites = true)
        try {
            reopened.enqueueCloseOrphans(nowMs + 20_000L)
            val id3 = reopened.startAttempt(
                OffloadAttempt(
                    deviceKey = LinkDeviceKey.of("AA:BB:CC:DD:EE:FF"),
                    sessionSeq = 3,
                    trigger = "connect",
                    family = "whoop5",
                    mode = OffloadMode.PEEK,
                    startedAtMs = nowMs + 20_000L,
                ),
            )
            assertTrue(reopened.flush())
            val all = reopened.recentAttempts(limit = 10)
            assertEquals("Expected 3 distinct attempts across reopen", 3, all.size)
            val orphaned = all.first { it.sessionSeq == 2 }
            assertEquals(OffloadEnd.ORPHANED, orphaned.end)
            val openNew = reopened.attemptWithChunks(id3)
            assertNotNull(openNew)
            assertEquals("New attempt started after enqueueCloseOrphans must stay open", null, openNew!!.end)
        } finally {
            reopened.close()
        }
    }

    @Test
    fun linkLedgerAsyncWritesPreserveFifoOrderingOffCallerThreadAndFlushCleanly() {
        val ctx = RuntimeEnvironment.getApplication()
        val dbName = "async_link_ledger_${UUID.randomUUID()}.db"
        val ledger = SqliteLinkLedger(ctx, dbName, asyncWrites = true)
        try {
            val open = LinkLedgerRecord(
                linkId = "link-open-1",
                startedAtMs = 1_800_000_000_000L,
                endedAtMs = null,
                redactedDeviceId = "AA:BB:CC:DD:EE:FF",
                hardwareFamily = "whoop5",
            )
            val openSaved = ledger.upsert(open)
            assertEquals("AA:XX:XX:XX:XX:FF", openSaved.redactedDeviceId)
            // Enqueue orphan close strictly after the open row, then open a fresh link row strictly after.
            ledger.enqueueCloseOrphans()
            val fresh = LinkLedgerRecord(
                linkId = "link-fresh-2",
                startedAtMs = 1_800_000_050_000L,
                endedAtMs = null,
                redactedDeviceId = "AA:BB:CC:DD:EE:FF",
                hardwareFamily = "whoop5",
            )
            ledger.upsert(fresh)

            assertTrue(ledger.flush())
            val closedOrphan = ledger.findById("link-open-1")
            assertNotNull(closedOrphan)
            assertEquals(LinkIdentity.DISCONNECT_PROCESS_DEATH, closedOrphan!!.disconnectReason)
            assertNotNull(closedOrphan.endedAtMs)

            val activeRow = ledger.findById("link-fresh-2")
            assertNotNull(activeRow)
            assertEquals(null, activeRow!!.endedAtMs)

            // RC-H6 L3: SqliteFirmwareCapabilityStore.finishLink stays atomic inside its transaction
            // even when paired with SqliteLinkLedger(asyncWrites = true).
            val capStore = SqliteFirmwareCapabilityStore(ledger)
            val fw1Obs = FirmwareCapabilityObservation(
                deviceKey = fresh.deviceKey,
                fwSource = LinkIdentity.FW_SOURCE_HELLO,
                firmwareVersion = "50.40.0.0",
                redactedDeviceId = fresh.redactedDeviceId,
                hardwareFamily = "whoop5",
                observedAtMs = 1_800_000_055_000L,
                linkId = "link-fresh-2",
                endOfLink = true,
            )
            capStore.finishLink(fresh.copy(endedAtMs = 1_800_000_055_000L, firmwareVersion = "50.40.0.0", fwSource = LinkIdentity.FW_SOURCE_HELLO), fw1Obs)
            val link3 = LinkLedgerRecord(
                linkId = "link-fw-bump-3",
                startedAtMs = 1_800_000_060_000L,
                endedAtMs = 1_800_000_070_000L,
                redactedDeviceId = "AA:BB:CC:DD:EE:FF",
                firmwareVersion = "50.41.1.0",
                fwSource = LinkIdentity.FW_SOURCE_HELLO,
                hardwareFamily = "whoop5",
            )
            val fw2Obs = FirmwareCapabilityObservation(
                deviceKey = link3.deviceKey,
                fwSource = LinkIdentity.FW_SOURCE_HELLO,
                firmwareVersion = "50.41.1.0",
                redactedDeviceId = link3.redactedDeviceId,
                hardwareFamily = "whoop5",
                observedAtMs = 1_800_000_070_000L,
                linkId = "link-fw-bump-3",
                endOfLink = true,
            )
            capStore.finishLink(link3, fw2Obs)
            val bumped = ledger.findById("link-fw-bump-3")
            assertNotNull(bumped)
            assertEquals(
                "firmwareChangedFrom must be stamped atomically inside finishLink even with asyncWrites = true",
                "50.40.0.0",
                bumped!!.firmwareChangedFrom,
            )
        } finally {
            ledger.close()
        }
    }
}
