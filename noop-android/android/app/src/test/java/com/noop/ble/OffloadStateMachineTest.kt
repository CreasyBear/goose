package com.noop.ble

import android.app.Application
import android.os.Looper
import com.noop.ble.clock.LinkClock
import com.noop.ble.offload.HistoryController
import com.noop.ble.offload.HistoryOffloadActionKind
import com.noop.ble.offload.HistoryOffloadInput
import com.noop.data.WhoopRepository
import com.noop.data.raw.InMemoryRawOutbox
import com.noop.data.raw.RawBatchMeta
import com.noop.data.raw.RawOutboxStore
import com.noop.protocol.Crc
import com.noop.protocol.DeviceFamily
import com.noop.protocol.MetadataType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.IOException

/**
 * Exhaustive unit tests for the `:ble-offload` [HistoryController] contract (`SM-03`) and its real
 * wiring in [Backfiller] (`RC-H4 Wave 2`).
 *
 * Pure module-internal reducer proofs also live in `:ble-offload`'s `OffloadReducerInternalTest`.
 * This `:app` suite keeps every baseline test ID intact while exercising the public
 * [HistoryController] port and real [Backfiller] durability wiring.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class OffloadStateMachineTest {

    private fun newController(): HistoryController = HistoryController.create(LinkClock { 0L })

    // ---- Public HistoryController offload port happy paths ----

    @Test
    fun happyPath_ack23Off_peekOnlySingleChunkToCompleteAndIdle() {
        val controller = newController()

        val s1 = controller.stepOffload(HistoryOffloadInput.StartSession(session = 1, trigger = "connect"))
        assertNull(s1.refused)
        assertEquals(HistoryOffloadActionKind.NONE, s1.action)
        assertTrue(s1.snapshot.isDrainLeased)
        assertEquals(1, s1.snapshot.session)
        assertEquals("connect", s1.snapshot.trigger)
        assertEquals(0, s1.snapshot.chunksCompleted)

        val s2 = controller.stepOffload(HistoryOffloadInput.ChunkOpened)
        assertNull(s2.refused)
        assertEquals(HistoryOffloadActionKind.NONE, s2.action)
        assertTrue(s2.snapshot.isChunkOpen)
        assertEquals(1, s2.snapshot.chunkIndex)
        assertEquals(0, s2.snapshot.rawFramesBuffered)

        controller.stepOffload(HistoryOffloadInput.FrameBuffered)
        val s4 = controller.stepOffload(HistoryOffloadInput.FrameBuffered)
        assertNull(s4.refused)
        assertTrue(s4.snapshot.isChunkOpen)
        assertEquals(2, s4.snapshot.rawFramesBuffered)

        val s5 = controller.stepOffload(HistoryOffloadInput.ChunkEnded)
        assertNull(s5.refused)
        assertEquals(HistoryOffloadActionKind.PERSIST_RAW_OUTBOX, s5.action)
        assertTrue(s5.snapshot.isRawOutboxFsyncing)
        assertEquals(1, s5.snapshot.chunkIndex)

        val s6 = controller.stepOffload(HistoryOffloadInput.RawOutboxFsyncSucceeded)
        assertNull(s6.refused)
        assertEquals(HistoryOffloadActionKind.NONE, s6.action)
        assertTrue(s6.snapshot.isAck23Decision)
        assertEquals(true, s6.snapshot.fsyncVerified)

        val s7 = controller.stepOffload(HistoryOffloadInput.AckEvaluated(ackEnabled = false, hasMoreChunks = false))
        assertNull(s7.refused)
        assertEquals(HistoryOffloadActionKind.ADVANCE_PEEK_CURSOR_ONLY, s7.action)
        assertTrue(s7.snapshot.isComplete)
        assertEquals(1, s7.snapshot.chunksCompleted)
        assertEquals(true, s7.snapshot.peekOnly)

        val s8 = controller.stepOffload(HistoryOffloadInput.AbortOrReset("release-lease"))
        assertNull(s8.refused)
        assertEquals(HistoryOffloadActionKind.FINISH_SESSION, s8.action)
        assertTrue(s8.snapshot.isIdle)
    }

    @Test
    fun happyPath_ack23On_multiChunkDrainToComplete() {
        val events = listOf(
            HistoryOffloadInput.StartSession(session = 7, trigger = "manual"),
            HistoryOffloadInput.ChunkOpened,
            HistoryOffloadInput.FrameBuffered,
            HistoryOffloadInput.ChunkEnded,
            HistoryOffloadInput.RawOutboxFsyncSucceeded,
            HistoryOffloadInput.AckEvaluated(ackEnabled = true, hasMoreChunks = true),
            HistoryOffloadInput.NextChunkRequested,
            HistoryOffloadInput.FrameBuffered,
            HistoryOffloadInput.FrameBuffered,
            HistoryOffloadInput.ChunkEnded,
            HistoryOffloadInput.RawOutboxFsyncSucceeded,
            HistoryOffloadInput.AckEvaluated(ackEnabled = true, hasMoreChunks = false),
            HistoryOffloadInput.AbortOrReset("done"),
        )

        val ledger = HistoryController.runOffloadScript(events)
        assertEquals(events.size, ledger.size)
        assertTrue("every step in multi-chunk happy path must be accepted", ledger.all { it.refused == null })

        assertEquals(HistoryOffloadActionKind.PERSIST_RAW_OUTBOX, ledger[3].action)
        assertEquals(HistoryOffloadActionKind.SEND_ACK23_AND_ADVANCE_COMMITTED, ledger[5].action)
        assertTrue(ledger[5].snapshot.isPacingNextChunk)
        assertEquals(1, ledger[5].snapshot.chunksCompleted)

        assertEquals(HistoryOffloadActionKind.REQUEST_NEXT_CHUNK, ledger[6].action)
        assertTrue(ledger[6].snapshot.isChunkOpen)
        assertEquals(2, ledger[6].snapshot.chunkIndex)

        assertEquals(HistoryOffloadActionKind.SEND_ACK23_AND_ADVANCE_COMMITTED, ledger[11].action)
        assertTrue(ledger[11].snapshot.isComplete)
        assertEquals(2, ledger[11].snapshot.chunksCompleted)
        assertEquals(false, ledger[11].snapshot.peekOnly)

        assertEquals(HistoryOffloadActionKind.FINISH_SESSION, ledger[12].action)
        assertTrue(ledger[12].snapshot.isIdle)
    }

    // ---- Hard durability & safety invariants ----

    @Test
    fun fsyncFailure_transitionsToPersistStalledAndNeverEmitsAck23() {
        val controller = newController()
        controller.stepOffload(HistoryOffloadInput.StartSession(session = 3, trigger = "manual"))
        controller.stepOffload(HistoryOffloadInput.ChunkOpened)
        controller.stepOffload(HistoryOffloadInput.ChunkEnded)
        val fail = controller.stepOffload(HistoryOffloadInput.RawOutboxFsyncFailed("disk-full"))

        assertNull(fail.refused)
        assertEquals(HistoryOffloadActionKind.HALT_STALLED, fail.action)
        assertNotEquals(HistoryOffloadActionKind.SEND_ACK23_AND_ADVANCE_COMMITTED, fail.action)
        assertNotEquals(HistoryOffloadActionKind.ADVANCE_PEEK_CURSOR_ONLY, fail.action)
        assertTrue(fail.snapshot.isPersistStalled)
        assertEquals("disk-full", fail.snapshot.stallReason)

        val stalledSnap = fail.snapshot
        val blockedEvents = listOf(
            HistoryOffloadInput.StartSession(session = 4, trigger = "retry"),
            HistoryOffloadInput.ChunkOpened,
            HistoryOffloadInput.FrameBuffered,
            HistoryOffloadInput.ChunkEnded,
            HistoryOffloadInput.RawOutboxFsyncSucceeded,
            HistoryOffloadInput.RawOutboxFsyncFailed("again"),
            HistoryOffloadInput.AckEvaluated(ackEnabled = true, hasMoreChunks = true),
            HistoryOffloadInput.AckEvaluated(ackEnabled = true, hasMoreChunks = false),
            HistoryOffloadInput.AckEvaluated(ackEnabled = false, hasMoreChunks = false),
            HistoryOffloadInput.NextChunkRequested,
        )
        for (ev in blockedEvents) {
            val t = controller.stepOffload(ev)
            assertNotNull("PersistStalled must refuse $ev", t.refused)
            assertEquals("PersistStalled must stay unchanged on $ev", stalledSnap, t.snapshot)
            assertEquals("PersistStalled must emit NONE on $ev", HistoryOffloadActionKind.NONE, t.action)
        }

        val reset = controller.stepOffload(HistoryOffloadInput.AbortOrReset("new-session"))
        assertNull(reset.refused)
        assertEquals(HistoryOffloadActionKind.FINISH_SESSION, reset.action)
        assertTrue(reset.snapshot.isIdle)
    }

    @Test
    fun hardInvariant_sendAck23UnreachableUnlessAck23DecisionWithFsyncVerifiedAndAckEnabled() {
        val reachabilityPrefixes: List<Pair<String, List<HistoryOffloadInput>>> = listOf(
            "Idle" to emptyList(),
            "DrainLeased" to listOf(HistoryOffloadInput.StartSession(1, "manual")),
            "ChunkOpen" to listOf(
                HistoryOffloadInput.StartSession(1, "manual"),
                HistoryOffloadInput.ChunkOpened,
                HistoryOffloadInput.FrameBuffered,
            ),
            "RawOutboxFsyncing" to listOf(
                HistoryOffloadInput.StartSession(1, "manual"),
                HistoryOffloadInput.ChunkOpened,
                HistoryOffloadInput.ChunkEnded,
            ),
            "Ack23Decision(verified)" to listOf(
                HistoryOffloadInput.StartSession(1, "manual"),
                HistoryOffloadInput.ChunkOpened,
                HistoryOffloadInput.ChunkEnded,
                HistoryOffloadInput.RawOutboxFsyncSucceeded,
            ),
            "PacingNextChunk" to listOf(
                HistoryOffloadInput.StartSession(1, "manual"),
                HistoryOffloadInput.ChunkOpened,
                HistoryOffloadInput.ChunkEnded,
                HistoryOffloadInput.RawOutboxFsyncSucceeded,
                HistoryOffloadInput.AckEvaluated(ackEnabled = false, hasMoreChunks = true),
            ),
            "Complete(peek)" to listOf(
                HistoryOffloadInput.StartSession(1, "manual"),
                HistoryOffloadInput.ChunkOpened,
                HistoryOffloadInput.ChunkEnded,
                HistoryOffloadInput.RawOutboxFsyncSucceeded,
                HistoryOffloadInput.AckEvaluated(ackEnabled = false, hasMoreChunks = false),
            ),
            "Complete(ack)" to listOf(
                HistoryOffloadInput.StartSession(1, "manual"),
                HistoryOffloadInput.ChunkOpened,
                HistoryOffloadInput.ChunkEnded,
                HistoryOffloadInput.RawOutboxFsyncSucceeded,
                HistoryOffloadInput.AckEvaluated(ackEnabled = true, hasMoreChunks = false),
            ),
            "PersistStalled" to listOf(
                HistoryOffloadInput.StartSession(1, "manual"),
                HistoryOffloadInput.ChunkOpened,
                HistoryOffloadInput.ChunkEnded,
                HistoryOffloadInput.RawOutboxFsyncFailed("io"),
            ),
        )
        val allEvents: List<HistoryOffloadInput> = listOf(
            HistoryOffloadInput.StartSession(session = 2, trigger = "manual"),
            HistoryOffloadInput.ChunkOpened,
            HistoryOffloadInput.FrameBuffered,
            HistoryOffloadInput.ChunkEnded,
            HistoryOffloadInput.RawOutboxFsyncSucceeded,
            HistoryOffloadInput.RawOutboxFsyncFailed("err"),
            HistoryOffloadInput.AckEvaluated(ackEnabled = false, hasMoreChunks = false),
            HistoryOffloadInput.AckEvaluated(ackEnabled = false, hasMoreChunks = true),
            HistoryOffloadInput.AckEvaluated(ackEnabled = true, hasMoreChunks = false),
            HistoryOffloadInput.AckEvaluated(ackEnabled = true, hasMoreChunks = true),
            HistoryOffloadInput.NextChunkRequested,
            HistoryOffloadInput.AbortOrReset("reset"),
        )

        var ack23Transitions = 0
        for ((label, prefix) in reachabilityPrefixes) {
            for (event in allEvents) {
                val c = newController()
                prefix.forEach { c.stepOffload(it) }
                val before = c.offloadSnapshot
                val t = c.stepOffload(event)
                if (t.action == HistoryOffloadActionKind.SEND_ACK23_AND_ADVANCE_COMMITTED) {
                    ack23Transitions += 1
                    assertTrue(
                        "SEND_ACK23 must ONLY fire from Ack23Decision(fsyncVerified=true), got $label + $event",
                        before.isAck23Decision && before.fsyncVerified == true,
                    )
                    assertTrue(
                        "SEND_ACK23 must ONLY fire on AckEvaluated(ackEnabled=true), got $label + $event",
                        event is HistoryOffloadInput.AckEvaluated && event.ackEnabled,
                    )
                    assertNull("accepted ACK 23 transition must have null refusal", t.refused)
                }
            }
        }
        assertEquals(2, ack23Transitions)
    }

    @Test
    fun illegalTransitions_areRefusedWithZeroStateMutation() {
        fun checkIllegal(prefix: List<HistoryOffloadInput>, event: HistoryOffloadInput) {
            val c = newController()
            prefix.forEach { c.stepOffload(it) }
            val before = c.offloadSnapshot
            val t = c.stepOffload(event)
            assertNotNull("expected refusal for ${before.label} + $event", t.refused)
            assertFalse("accepted must be false for ${before.label} + $event", t.accepted)
            assertEquals("state must not mutate on refusal (${before.label} + $event)", before, t.snapshot)
            assertEquals("action must be NONE on refusal (${before.label} + $event)", HistoryOffloadActionKind.NONE, t.action)
        }

        val drain = listOf(HistoryOffloadInput.StartSession(1, "manual"))
        val chunkOpen = drain + HistoryOffloadInput.ChunkOpened
        val fsyncing = chunkOpen + HistoryOffloadInput.ChunkEnded
        val pacing = fsyncing + listOf(
            HistoryOffloadInput.RawOutboxFsyncSucceeded,
            HistoryOffloadInput.AckEvaluated(ackEnabled = false, hasMoreChunks = true),
        )
        val complete = fsyncing + listOf(
            HistoryOffloadInput.RawOutboxFsyncSucceeded,
            HistoryOffloadInput.AckEvaluated(ackEnabled = false, hasMoreChunks = false),
        )
        val stalled = fsyncing + HistoryOffloadInput.RawOutboxFsyncFailed("disk")

        checkIllegal(fsyncing, HistoryOffloadInput.AckEvaluated(ackEnabled = true, hasMoreChunks = true))
        checkIllegal(chunkOpen, HistoryOffloadInput.AckEvaluated(ackEnabled = true, hasMoreChunks = false))
        checkIllegal(emptyList(), HistoryOffloadInput.ChunkEnded)
        checkIllegal(drain, HistoryOffloadInput.ChunkEnded)
        checkIllegal(pacing, HistoryOffloadInput.ChunkEnded)
        checkIllegal(complete, HistoryOffloadInput.ChunkEnded)
        checkIllegal(chunkOpen, HistoryOffloadInput.StartSession(2, "manual"))
        checkIllegal(drain, HistoryOffloadInput.StartSession(2, "manual"))
        checkIllegal(fsyncing, HistoryOffloadInput.StartSession(2, "manual"))
        checkIllegal(stalled, HistoryOffloadInput.StartSession(2, "manual"))
        checkIllegal(emptyList(), HistoryOffloadInput.FrameBuffered)
        checkIllegal(drain, HistoryOffloadInput.FrameBuffered)
        checkIllegal(fsyncing, HistoryOffloadInput.FrameBuffered)
        checkIllegal(pacing, HistoryOffloadInput.FrameBuffered)
        checkIllegal(emptyList(), HistoryOffloadInput.NextChunkRequested)
        checkIllegal(chunkOpen, HistoryOffloadInput.NextChunkRequested)
        checkIllegal(complete, HistoryOffloadInput.NextChunkRequested)
        checkIllegal(emptyList(), HistoryOffloadInput.RawOutboxFsyncSucceeded)
        checkIllegal(chunkOpen, HistoryOffloadInput.RawOutboxFsyncSucceeded)
        checkIllegal(chunkOpen, HistoryOffloadInput.RawOutboxFsyncFailed("err"))
        checkIllegal(emptyList(), HistoryOffloadInput.AbortOrReset("noop"))
    }

    // ---- Real Backfiller wiring integration tests ----

    private fun putU32(f: ByteArray, off: Int, v: Long) {
        for (k in 0..3) f[off + k] = ((v shr (8 * k)) and 0xFF).toByte()
    }

    private fun whoop4Frame(inner: ByteArray): ByteArray {
        val len = inner.size + 4
        val out = ByteArray(inner.size + 8)
        out[0] = 0xAA.toByte()
        out[1] = (len and 0xFF).toByte()
        out[2] = ((len shr 8) and 0xFF).toByte()
        out[3] = Crc.crc8(byteArrayOf(out[1], out[2])).toByte()
        inner.copyInto(out, 4)
        putU32(out, len, Crc.crc32(inner))
        return out
    }

    private fun historyStart4(): ByteArray =
        whoop4Frame(ByteArray(3 + 14).also { it[0] = 49; it[2] = MetadataType.HISTORY_START.rawValue.toByte() })

    private fun historyData4(marker: Int): ByteArray =
        whoop4Frame(ByteArray(3 + 20).also { it[0] = 47; it[1] = 1; it[3] = (marker and 0xFF).toByte() })

    private fun historyEnd4(trim: Long): ByteArray =
        whoop4Frame(
            ByteArray(3 + 18).also {
                it[0] = 49
                it[2] = MetadataType.HISTORY_END.rawValue.toByte()
                putU32(it, 3, 1_700_000_000L + trim)
                putU32(it, 3 + 10, trim)
            },
        )

    private fun historyComplete4(): ByteArray =
        whoop4Frame(ByteArray(3 + 14).also { it[0] = 49; it[2] = MetadataType.HISTORY_COMPLETE.rawValue.toByte() })

    private fun backfillerFromClient(outbox: RawOutboxStore): Pair<WhoopBleClient, Backfiller> {
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        client.rawOutbox = outbox
        client.historyOffloadLedger = com.noop.ble.offload.InMemoryHistoryOffloadLedger()
        return client to BleTestAccess.getField(client, "backfiller")
    }

    @Test
    fun backfillerWiring_tracksTypedOffloadStateAcrossLifecycleAndResets() = runBlocking {
        val (_, backfiller) = backfillerFromClient(InMemoryRawOutbox())

        assertTrue(backfiller.currentOffloadState().isIdle)
        assertFalse(backfiller.isBackfilling)
        assertFalse(backfiller.persistStalled)

        backfiller.begin(DeviceFamily.WHOOP4)
        val afterBegin = backfiller.currentOffloadState()
        assertTrue("begin() should open chunk 1", afterBegin.isChunkOpen)
        assertEquals(1, afterBegin.chunkIndex)
        assertEquals(0, afterBegin.rawFramesBuffered)
        assertTrue(backfiller.isBackfilling)

        backfiller.ingest(historyStart4())
        backfiller.ingest(historyData4(1))
        backfiller.ingest(historyData4(2))
        val midChunk = backfiller.currentOffloadState()
        assertTrue(midChunk.isChunkOpen)
        assertEquals(2, midChunk.rawFramesBuffered)

        backfiller.ingest(historyEnd4(100L))
        val afterChunk1 = backfiller.currentOffloadState()
        assertTrue("chunk 2 should be open after chunk 1 completes", afterChunk1.isChunkOpen)
        assertEquals(2, afterChunk1.chunkIndex)
        assertEquals(0, afterChunk1.rawFramesBuffered)
        assertTrue(backfiller.isBackfilling)

        backfiller.ingest(historyComplete4())
        assertTrue(backfiller.currentOffloadState().isIdle)
        assertFalse(backfiller.isBackfilling)
    }

    @Test
    fun backfillerWiring_rawOutboxFailureLatchesPersistStalledAcrossEmptyEndAndTimeout() = runBlocking {
        val failingOutbox = object : RawOutboxStore by InMemoryRawOutbox() {
            override suspend fun enqueueRawBatch(meta: RawBatchMeta, frames: List<ByteArray>): RawBatchMeta {
                throw IOException("simulated fsync failure")
            }
        }
        val (_, backfiller) = backfillerFromClient(failingOutbox)

        backfiller.begin(DeviceFamily.WHOOP4)
        backfiller.ingest(historyStart4())
        backfiller.ingest(historyData4(9))
        backfiller.ingest(historyEnd4(201L))

        val stalled = backfiller.currentOffloadState()
        assertTrue("expected PersistStalled, got $stalled", stalled.isPersistStalled)
        assertTrue(backfiller.persistStalled)

        backfiller.ingest(historyStart4())
        backfiller.ingest(historyEnd4(202L))
        assertTrue("must stay PersistStalled after subsequent END", backfiller.currentOffloadState().isPersistStalled)
        assertTrue(backfiller.persistStalled)

        backfiller.timeoutFired()
        assertTrue("timeoutFired preserves PersistStalled for exit telemetry", backfiller.persistStalled)

        backfiller.begin(DeviceFamily.WHOOP4)
        assertFalse(backfiller.persistStalled)
        assertTrue(backfiller.currentOffloadState().isChunkOpen)

        backfiller.linkEnded()
        assertTrue(backfiller.currentOffloadState().isIdle)
        assertFalse(backfiller.isBackfilling)
    }

    @Test
    fun backfillerWiring_peekOnlyVsAck23OrderingAndFalseRawSinkStall() = runBlocking {
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        val repo: WhoopRepository = BleTestAccess.getField(client, "repository")

        val timeline = mutableListOf<String>()
        var ackEnabled = false
        var rawSinkResult = true
        var failCursor = false
        val cursors = mutableMapOf<String, Long>()
        val cursorStore = object : TrimCursorStore {
            override suspend fun set(name: String, value: Long) {
                if (failCursor) throw IOException("cursor commit failed")
                cursors[name] = value
                timeline += "CURSOR:$name:$value"
            }
            override suspend fun get(name: String): Long? = cursors[name]
        }

        val archive = com.noop.ble.offload.InMemoryRawChunkArchive()
        val rejects = RawHistoryArchive(RuntimeEnvironment.getApplication())
        val backfiller = Backfiller(
            repository = repo,
            deviceId = "test-strap",
            cursorStore = cursorStore,
            ackSink = { committed ->
                timeline += "ACK23:${committed.token.trim}"
                com.noop.ble.offload.AckDisposition.SENT
            },
            rejectedSink = { frames, trim, _ -> rejects.append(frames, trim, DeviceFamily.WHOOP4).written },
            rawArchiveSink = com.noop.ble.offload.RawChunkArchiveSink { meta, frames ->
                val trim = meta.batchId.substringAfterLast('-').toLong()
                val id = com.noop.ble.offload.RawChunkArchiveSink.contentHashedBatchId("test-strap", trim, frames).first
                timeline += "FSYNC:$id"
                if (rawSinkResult) archive.archive(meta, frames)
                else com.noop.ble.offload.RawArchiveResult.Failed("raw-outbox-fsync-failed")
            },
            ack23Enabled = { ackEnabled },
        )

        fun expectedBatchId(trim: Long, vararg frames: ByteArray): String =
            com.noop.ble.offload.RawChunkArchiveSink.contentHashedBatchId("test-strap", trim, frames.toList()).first

        backfiller.begin(DeviceFamily.WHOOP4)
        backfiller.ingest(historyStart4())
        val d1 = historyData4(1)
        backfiller.ingest(d1)
        backfiller.ingest(historyEnd4(401L))
        assertEquals(listOf("FSYNC:${expectedBatchId(401L, d1)}", "CURSOR:last_end_seen:401"), timeline)
        assertNull("peek-only must not advance lastAckedTrim", backfiller.lastAckedTrim)
        assertNull("peek-only must not write last_ack_sent", cursors[Backfiller.LAST_ACK_SENT_CURSOR])
        val after1 = backfiller.currentOffloadState()
        assertTrue(after1.isChunkOpen)
        assertEquals(1, after1.session)
        assertEquals(2, after1.chunkIndex)
        assertEquals(0, after1.rawFramesBuffered)

        timeline.clear()
        ackEnabled = true
        backfiller.begin(DeviceFamily.WHOOP4)
        val d2 = historyData4(2)
        backfiller.ingest(d2)
        backfiller.ingest(historyEnd4(402L))
        assertEquals(
            listOf(
                "FSYNC:${expectedBatchId(402L, d2)}",
                "CURSOR:last_end_seen:402",
                "ACK23:402",
                "CURSOR:last_ack_sent:402",
            ),
            timeline,
        )
        assertEquals(402L, backfiller.lastAckedTrim)
        val after2 = backfiller.currentOffloadState()
        assertTrue(after2.isChunkOpen)
        assertEquals(2, after2.session)
        assertEquals(2, after2.chunkIndex)
        assertEquals(0, after2.rawFramesBuffered)

        timeline.clear()
        rawSinkResult = false
        val d3 = historyData4(3)
        backfiller.ingest(d3)
        backfiller.ingest(historyEnd4(403L))
        backfiller.ingest(historyEnd4(404L))
        assertEquals(listOf("FSYNC:${expectedBatchId(403L, d3)}"), timeline)
        assertTrue(backfiller.persistStalled)
        val stalled1 = backfiller.currentOffloadState()
        assertTrue(stalled1.isPersistStalled)
        assertEquals(2, stalled1.session)
        assertEquals(2, stalled1.chunkIndex)
        assertEquals("raw-outbox-fsync-failed", stalled1.stallReason)
        assertEquals(402L, backfiller.lastAckedTrim)

        timeline.clear()
        rawSinkResult = true
        failCursor = true
        backfiller.begin(DeviceFamily.WHOOP4)
        val d4 = historyData4(4)
        backfiller.ingest(d4)
        backfiller.ingest(historyEnd4(405L))
        assertEquals(listOf("FSYNC:${expectedBatchId(405L, d4)}"), timeline)
        assertTrue(backfiller.persistStalled)
        val stalled2 = backfiller.currentOffloadState()
        assertTrue(stalled2.isPersistStalled)
        assertEquals(3, stalled2.session)
        assertEquals(1, stalled2.chunkIndex)
        assertEquals("cursor-store-failed", stalled2.stallReason)
        assertEquals(402L, backfiller.lastAckedTrim)
    }
}
