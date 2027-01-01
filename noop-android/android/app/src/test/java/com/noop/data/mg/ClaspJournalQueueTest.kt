package com.noop.data.mg

import android.app.Application
import com.noop.ble.ClaspEcgController
import com.noop.ble.ClaspStartSender
import com.noop.ble.EcgCaptureStopLatch
import com.noop.ble.SyntheticStrap
import com.noop.core.CoreEcg
import com.noop.core.CoreRuntime
import com.noop.core.StrapNativeSession
import com.noop.mgcore.CapturePhase
import com.noop.mgcore.CaptureTransferLease
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], manifest = Config.NONE)
class ClaspJournalQueueTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private fun entry() = JournalEntry(UUID.randomUUID().toString(), "A", 1000L)
    private fun queue(entry: JournalEntry) = ClaspJournalQueue(entry, CaptureJournalAdmission { 0L })
    private fun file(entry: JournalEntry) = File(app.filesDir, "clasp-ecg/${entry.id}.r17")

    // Same contact flags and zero-sample terminal as ClaspClosureTest.
    private fun frame(terminal: Boolean = false, sequence: Int = if (terminal) 2 else 1): ByteArray {
        val inner = SyntheticStrap.r17Inner(samples = if (terminal) 0 else 100)
        val data = ByteBuffer.wrap(inner).order(ByteOrder.LITTLE_ENDIAN)
        data.putInt(3, sequence).putInt(7, 99 + sequence)
        data.put(13, 2).put(14, 10).put(15, 1).put(16, 1)
        data.put(17, (if (terminal) 100 else 90).toByte()).put(19, 70).put(20, 70).putShort(21, 600)
        if (!terminal) data.putShort(26 + 40 * 2, 1200)
        return SyntheticStrap.sealInner(inner)
    }

    private enum class Scenario { SLOW, SWITCH, REFUSE, REVOKE, RETRY }

    @Test fun stalledSyncDrainsPastStopWithTerminalBehindMoreThan64Frames() = stalledCapture(Scenario.SLOW)

    @Test fun ownerSwitchBeforeVerificationKeepsOnlyOriginalFramesAndWaitsOnReturn() =
        stalledCapture(Scenario.SWITCH)

    @Test fun refusalAfterVerificationIsVisibleAndReopenKeepsOnlyTheVerifiedPrefix() =
        stalledCapture(Scenario.REFUSE)

    @Test fun revocationClosesIngressWithoutDroppingPriorFramesOrAcceptingTheTerminal() =
        stalledCapture(Scenario.REVOKE)

    @Test fun verificationResumesRefusedHeadWithoutBlockingStopOrLosingTerminal() =
        stalledCapture(Scenario.RETRY)

    private fun stalledCapture(scenario: Scenario) {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { actor ->
            val scope = CoroutineScope(SupervisorJob() + actor)
            val release = CountDownLatch(1)
            val blocked = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            val saved = mutableListOf<JSONObject>()
            var selected = "A"
            var consent = true
            var latch = EcgCaptureStopLatch(EcgCaptureStopLatch.InMemoryBacking())
            var firstAttempts = 0
            val archive = ClaspEcgArchive(app, MgWaveIndexStore(app), openCore = {}, slot = ClaspEcgArchive.JournalSlot(),
                saveReading = { saved.add(it) }, writeRecord = { journal, offset, record ->
                    if (offset == 0L) {
                        blocked.complete(Unit)
                        check(release.await(20, TimeUnit.SECONDS))
                        if (scenario == Scenario.RETRY && ++firstAttempts <= 2) throw IOException("temporary refusal")
                    } else if (scenario == Scenario.REFUSE) throw IOException("synthetic disk refusal")
                    journal.appendAt(offset, record)
                })
            val controller = ClaspEcgController(app, scope, { selected }, { 1 }, { latch },
                CaptureTransferLease(), { false }, { true }, ClaspStartSender({ true }) { started.complete(Unit) },
                { stopped.complete(Unit) }, archive, bleDispatcher = actor, consent = { consent })
            try {
                runBlocking {
                    withTimeout(20_000) {
                        StrapNativeSession.followActive(selected)
                        controller.start()
                        started.await()
                        val original = archive.index.unfinished("A").single()
                        val raw = frame()
                        withContext(actor) { controller.packet(raw, 0) }
                        blocked.await()
                        raw.fill(0) // BLE may reuse the transport buffer.
                        controller.stop()
                        stopped.await()
                        withContext(actor) {
                            repeat(65) { controller.packet(frame(), it + 1L) }
                            if (scenario == Scenario.REVOKE) consent = false
                            controller.packet(frame(terminal = true), 67L)
                        }
                        ShadowSystemClock.advanceBy(Duration.ofSeconds(6))
                        assertTrue(controller.blocksHistory)
                        if (scenario == Scenario.SWITCH) {
                            withContext(actor) {
                                selected = "B"
                                StrapNativeSession.followActive(selected)
                                controller.reflectLatch()
                            }
                            withContext(actor) {
                                controller.packet(frame(), 7000L)
                                assertTrue(controller.trace.value.isEmpty())
                                assertFalse(controller.blocksHistory)
                                selected = "A"
                                StrapNativeSession.followActive(selected)
                                controller.reflectLatch()
                            }
                            assertTrue(archive.index.unfinished("B").isEmpty())
                        }
                        withContext(actor) {
                            assertTrue(controller.blocksHistory)
                            controller.packet(frame(), 8000L)
                            // Model the verified cessation used by ClaspClosureTest.
                            latch = EcgCaptureStopLatch(EcgCaptureStopLatch.InMemoryBacking())
                            controller.verified("A")
                            assertEquals(CapturePhase.Persisting, controller.state.value.phase)
                            assertTrue(saved.isEmpty())
                        }
                        release.countDown()
                        val phase = controller.state.first {
                            it.phase == CapturePhase.Completed || it.phase == CapturePhase.Failed
                        }.phase
                        // Simulate a new process with only the on-disk prefix available.
                        val reopened = ClaspEcgArchive(app, MgWaveIndexStore(app), openCore = {},
                            saveReading = { error("a prefix must never be saved") })
                        val records = reopened.journal(original).replay()
                        assertArrayEquals(frame(), records.first().raw)
                        if (scenario == Scenario.REFUSE) {
                            assertEquals(CapturePhase.Failed, phase)
                            assertTrue(controller.status.value!!.contains("Could not write ECG data"))
                            assertTrue(saved.isEmpty())
                            assertEquals(1, records.size)
                            try { archive.commit(original); fail("disk still refusing writes") }
                            catch (e: IOException) { assertTrue(e.message!!.contains("Could not write ECG data")) }
                            assertTrue(saved.isEmpty())
                            assertEquals(original, reopened.index.unfinished("A").single())
                            try { reopened.commit(original); fail("missing terminal") }
                            catch (e: IOException) { assertTrue(e.message!!.contains("incomplete")) }
                            assertEquals("incomplete", readFacts(File(file(original).parentFile, "${original.id}.json"))!!.getString("state"))
                            assertArrayEquals(frame(), reopened.journal(original).replay().single().raw)
                        } else if (scenario == Scenario.REVOKE) {
                            assertEquals(CapturePhase.Failed, phase)
                            assertTrue(controller.status.value!!.contains("incomplete"))
                            assertTrue(saved.isEmpty())
                            assertEquals(66, records.size)
                            assertTrue(records.all { it.raw.contentEquals(frame()) })
                        } else {
                            assertEquals(CapturePhase.Completed, phase)
                            if (scenario == Scenario.RETRY) assertEquals(3, firstAttempts)
                            assertEquals(67, records.size)
                            assertArrayEquals(frame(true), records.last().raw)
                            assertEquals(original.id, saved.single().getString("id"))
                            assertEquals("A", saved.single().getString("deviceId"))
                            assertEquals(1, saved.single().getJSONArray("packets").length())
                        }
                        assertTrue(reopened.index.unfinished("A").isEmpty())
                    }
                }
            } finally {
                release.countDown()
                runBlocking { scope.coroutineContext.job.cancelAndJoin() }
                CoreRuntime.resetScopeForTest()
            }
        }
    }

    @Test fun reopenAfterTwoRefusalsBeforeFirstByteRecoversBothSamplesAndTerminal() = runBlocking {
        val original = entry()
        val saved = mutableListOf<JSONObject>()
        val attempts = mutableListOf<Long>()
        var writable = false
        fun archive() = ClaspEcgArchive(app, MgWaveIndexStore(app), openCore = {},
            saveReading = { saved.add(it) }, writeRecord = { journal, offset, record ->
                attempts += offset
                if (!writable) throw IOException("synthetic refusal before first byte")
                journal.appendAt(offset, record)
            })
        val first = archive()
        first.prepare(original)
        val queue = queue(original)
        val frames = listOf(frame(), frame(sequence = 2), frame(terminal = true, sequence = 3))
        frames.forEachIndexed { i, raw -> assertTrue(queue.offer(1000L + i, raw)) }
        queue.close()
        first.write(queue)
        assertEquals(listOf(0L, 0L), attempts)
        assertNotNull(queue.failure)
        assertEquals(0L, file(original).length())
        assertTrue(saved.isEmpty())

        writable = true
        val reopened = archive()
        assertTrue(reopened.index.unfinished("B").isEmpty())
        try { reopened.commit(original.copy(device = "B")); fail("wrong owner") }
        catch (e: IOException) { assertTrue(e.message!!.contains("owner")) }
        assertEquals(listOf(0L, 0L), attempts)
        assertTrue(saved.isEmpty())
        assertTrue(reopened.commit(reopened.index.unfinished("A").single()))
        val size = frames.first().size + ClaspEcgRawJournal.OVERHEAD.toLong()
        assertEquals(listOf(0L, 0L, 0L, size, 2 * size), attempts)
        val records = reopened.journal(original).replay()
        assertEquals(listOf(1000L, 1001L, 1002L), records.map { it.receivedMs })
        frames.forEachIndexed { i, raw -> assertArrayEquals(raw, records[i].raw) }
        val strip = saved.single()
        assertEquals(original.id, strip.getString("id"))
        assertEquals(original.device, strip.getString("deviceId"))
        val packets = strip.getJSONArray("packets")
        assertEquals(listOf(1L, 2L), List(packets.length()) { packets.getJSONObject(it).getLong("sequence") })
        assertTrue(reopened.index.unfinished("A").isEmpty())
    }

    @Test fun anotherOwnerCannotReplaceARefusedQueueOrPublishItsStrip() = runBlocking {
        val original = entry()
        val next = entry().copy(device = "B")
        var writable = false
        val saved = mutableListOf<String>()
        val archive = ClaspEcgArchive(app, MgWaveIndexStore(app), openCore = {},
            saveReading = { saved.add(it.getString("deviceId")) }, writeRecord = { journal, offset, record ->
                if (!writable) throw IOException("full")
                journal.appendAt(offset, record)
            })
        archive.prepare(original)
        val capture = queue(original)
        assertTrue(capture.offer(1, frame()))
        assertTrue(capture.offer(2, frame(true)))
        capture.close()
        archive.write(capture)
        try { archive.prepare(next); fail("unwritten queue replaced") }
        catch (e: IOException) { assertTrue(e.message!!.contains("incomplete")) }
        assertTrue(capture.hasPending)
        assertFalse(file(next).exists())
        writable = true
        archive.prepare(next)
        assertFalse(capture.hasPending)
        assertFalse(capture.accepts)
        assertTrue(saved.isEmpty())
        assertEquals(listOf(1L, 2L), archive.journal(original).replay().map { it.receivedMs })
        assertEquals(0L, file(next).length())
        assertEquals(listOf(next), archive.index.unfinished("B"))
        assertTrue(archive.commit(archive.index.unfinished("A").single()))
        assertEquals(listOf("A"), saved)
    }

    @Test fun partialTerminalAndLostForceReplyStayAtOneOffsetUntilReopen() = runBlocking {
        val original = entry()
        val attempts = mutableListOf<Long>()
        val saved = mutableListOf<String>()
        val archive = ClaspEcgArchive(app, MgWaveIndexStore(app), openCore = {},
            saveReading = { saved.add(it.getString("id")) }, writeRecord = { journal, offset, record ->
                attempts += offset
                when (attempts.size) {
                    2 -> {
                        journal.appendAt(offset, record)
                        RandomAccessFile(file(original), "rw").use { it.setLength(it.length() - 2) }
                        throw IOException("partial terminal")
                    }
                    3 -> throw IOException("still full")
                    4, 5 -> {
                        journal.appendAt(offset, record)
                        throw IOException("force reply lost")
                    }
                    else -> journal.appendAt(offset, record)
                }
            })
        archive.prepare(original)
        val capture = queue(original)
        assertTrue(capture.offer(1, frame()))
        assertTrue(capture.offer(2, frame(true)))
        capture.close()
        archive.write(capture)
        assertEquals(listOf(1L), archive.journal(original).replay().map { it.receivedMs })
        try { archive.commit(original); fail("force still uncertain") }
        catch (e: IOException) { assertTrue(e.message!!.contains("incomplete")) }
        assertTrue(saved.isEmpty())
        assertEquals(listOf(1L, 2L), archive.journal(original).replay().map { it.receivedMs })
        assertTrue(archive.commit(archive.index.unfinished("A").single()))
        val offset = frame().size + ClaspEcgRawJournal.OVERHEAD.toLong()
        assertEquals(listOf(0L) + List(5) { offset }, attempts)
        assertEquals(listOf(original.id), saved)
        assertEquals(listOf(1L, 2L), archive.journal(original).replay().map { it.receivedMs })
    }

    @Test fun deletionDiscardsRefusedCancellationDrainBeforeAnyLaterRecovery() = runBlocking {
        val original = entry()
        val calls = mutableListOf<Long>()
        val archive = ClaspEcgArchive(app, MgWaveIndexStore(app), openCore = {},
            writeRecord = { _, offset, _ -> calls += offset; throw IOException("full") })
        archive.prepare(original)
        val capture = queue(original)
        val writer = launch(start = CoroutineStart.UNDISPATCHED) { archive.write(capture) }
        // The writer cannot resume on this dispatcher until both frames and cancellation are queued.
        assertTrue(capture.offer(1, frame()))
        assertTrue(capture.offer(2, frame(true)))
        writer.cancelAndJoin()
        assertFalse(capture.accepts)
        assertEquals(listOf(0L, 0L), calls)
        val reopened = ClaspEcgArchive(app, MgWaveIndexStore(app), openCore = {},
            saveReading = { error("purged strip") }, deleteReading = { emptyList() },
            finishDelete = { CoreEcg.Files.GONE }, writeRecord = { _, _, _ -> error("late append") })
        reopened.delete(original.id)
        assertFalse(file(original).exists())
        assertFalse(capture.hasPending)
        assertFalse(reopened.commit(original))
        assertFalse(file(original).exists())
        assertTrue(reopened.index.isDeleted(original.id))
    }

    @Test fun shortWriteAndLostSyncReplyRetryOnlyTheSameRecord() = runBlocking {
        val entry = entry()
        val attempts = mutableListOf<Long>()
        val archive = ClaspEcgArchive(app, MgWaveIndexStore(app), openCore = {}, saveReading = { true },
            writeRecord = { journal, offset, record ->
                attempts += offset
                journal.appendAt(offset, record)
                if (attempts.size == 1) {
                    RandomAccessFile(file(entry), "rw").use { it.setLength(it.length() - 2) }
                    throw IOException("short write")
                }
                if (attempts.size == 3) throw IOException("sync result lost")
            })
        archive.prepare(entry)
        val queue = queue(entry)
        assertTrue(queue.offer(1, frame()))
        assertTrue(queue.offer(2, frame(true)))
        queue.close()
        archive.write(queue)
        val second = frame().size + ClaspEcgRawJournal.OVERHEAD.toLong()
        assertEquals(listOf(0L, 0L, second, second), attempts)
        assertNull(queue.failure)
        assertEquals(listOf(1L, 2L), archive.journal(entry).replay().map { it.receivedMs })
        assertTrue(archive.commit(entry))
    }

    @Test fun repeatedStopCannotAdmitALateTerminalOrExpireTheAcceptedOne() = runBlocking {
        var now = 0L
        val capture = ClaspJournalQueue(entry(), CaptureJournalAdmission { now })
        capture.stop()
        assertTrue(capture.offer(1, frame()))
        now = 4_999L
        capture.stop()
        assertTrue(capture.offer(2, frame(true)))
        now = 5_000L
        assertFalse(capture.offer(3, frame(true)))
        capture.close()
        val received = mutableListOf<Long>()
        capture.writeTo { _, record -> received += record.receivedMs }
        assertEquals(listOf(1L, 2L), received)
    }

    @Test fun diskBoundClosesIngressAndDrainsEveryAcceptedFrame() = runBlocking {
        val queue = queue(entry())
        val raw = frame()
        val count = (ClaspEcgRawJournal.MAX_BYTES / (raw.size + ClaspEcgRawJournal.OVERHEAD)).toInt()
        repeat(count) { assertTrue(queue.offer(it.toLong(), raw)) }
        assertFalse(queue.offer(count.toLong(), frame(true)))
        assertFalse(queue.offer(count + 1L, raw))
        assertNotNull(queue.failure)
        val received = mutableListOf<Long>()
        queue.writeTo { _, record -> received += record.receivedMs }
        assertEquals(List(count) { it.toLong() }, received)
    }

    @Test fun completeJournalRemainsRecoverableWhenSavingTheStripIsRefused() = runBlocking {
        val entry = entry()
        val archive = ClaspEcgArchive(app, MgWaveIndexStore(app), openCore = {}, saveReading = { false })
        archive.prepare(entry)
        val capture = queue(entry)
        assertTrue(capture.offer(1, frame()))
        assertTrue(capture.offer(2, frame(true)))
        capture.close()
        archive.write(capture)
        try { archive.commit(entry); fail("save refused") }
        catch (e: IOException) { assertEquals("Could not save ECG reading", e.message) }
        val saved = mutableListOf<String>()
        val reopened = ClaspEcgArchive(app, MgWaveIndexStore(app), openCore = {},
            saveReading = { saved.add(it.getString("id")) })
        assertTrue(reopened.index.unfinished("B").isEmpty())
        assertTrue(reopened.commit(reopened.index.unfinished("A").single()))
        assertEquals(listOf(entry.id), saved)
        assertTrue(reopened.index.unfinished("A").isEmpty())
    }

    @Test fun cancelledClientDrainsBeforeReplacementReadsAndDeletionCannotBeUndoneByLateWrite() = runBlocking {
        val entry = entry()
        val blocked = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val archive = ClaspEcgArchive(app, MgWaveIndexStore(app), openCore = {}, writeRecord = { journal, offset, record ->
            if (offset == 0L) {
                blocked.complete(Unit)
                check(release.await(20, TimeUnit.SECONDS))
            }
            journal.appendAt(offset, record)
        })
        archive.prepare(entry)
        val capture = queue(entry)
        val writer = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { archive.write(capture) }
        assertTrue(capture.offer(1, frame()))
        withTimeout(20_000) { blocked.await() }
        val reopened = ClaspEcgArchive(app, MgWaveIndexStore(app), openCore = {}, saveReading = { true },
            deleteReading = { emptyList() }, finishDelete = { CoreEcg.Files.GONE })
        val recovery = try {
            assertTrue(capture.offer(2, frame(true)))
            writer.cancel()
            async(start = CoroutineStart.UNDISPATCHED) { reopened.commit(entry) }.also { assertFalse(it.isCompleted) }
        } finally { release.countDown() }
        assertTrue(withTimeout(20_000) { recovery.await() })
        assertEquals(2, reopened.journal(entry).replay().size)
        reopened.delete(entry.id)
        assertFalse(file(entry).exists())
        val late = queue(entry)
        assertTrue(late.offer(3, frame()))
        late.close()
        archive.write(late)
        assertNotNull(late.failure)
        assertThrows(IOException::class.java) { archive.journal(entry).append(4, frame()) }
        assertFalse(file(entry).exists())
        assertTrue(archive.index.isDeleted(entry.id))
    }
}
