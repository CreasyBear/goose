package com.noop.ble

import android.app.Application
import com.noop.core.CoreLiveStore
import com.noop.core.CoreRecord
import com.noop.core.LiveWaiting
import com.noop.core.StrapFrame
import com.noop.core.StrapReading
import com.noop.core.StrapReadings
import com.noop.data.mg.directorySync
import com.noop.protocol.DeviceFamily
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], manifest = Config.NONE)
class LiveWaitingSyncTest {
    private val folder get() = File(RuntimeEnvironment.getApplication().filesDir, "synthetic-live")
    private val work = ArrayDeque<Runnable>()
    private val scope = CoroutineScope(object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) { work.addLast(block) }
    })
    private fun releaseWork() { while (work.isNotEmpty()) work.removeFirst().run() }
    private fun lines() = folder.listFiles().orEmpty().sortedBy { it.name }
        .flatMap { it.readLines() }.map { JSONObject(it).getJSONObject("args") }

    private fun unconfirmed(waiting: LiveWaiting) = waiting.unsynced

    private fun keep(waiting: LiveWaiting, bpm: Int, owner: String = "strap") {
        val row = StrapReading(1000L + bpm, bpm, emptyList(), null)
        CoreLiveStore.keep(StrapReadings(owner, null, false, listOf(row)), waiting)
        assertNotNull(row.kept)
    }

    private suspend fun reopen(): LiveStoreStandIn {
        val process = LiveWaiting.process
        val nextScope = CoroutineScope(Dispatchers.IO)
        try {
            LiveWaiting.process = "reopened"
            val next = LiveWaiting(folder, nextScope, {})
            val replay = LiveStoreStandIn()
            assertTrue(next.offerLeft { op, args -> replay.answer(op, args.toString()) != null })
            assertTrue(next.offerLeft { _, _ -> error("already replayed") })
            return replay
        } finally {
            LiveWaiting.process = process
            nextScope.cancel()
        }
    }

    @Test fun blockedStoreKeepsSixAcrossRestartAndRecoversAnOverdueForceWithoutAnotherArrival() = runBlocking {
        val waiting = LiveWaiting(folder, scope, {})
        val batch = StrapReadings("strap", DeviceFamily.WHOOP5, true,
            List(5) { StrapReading(1000L + it, 60 + it, emptyList(), null) })
        val entered = CountDownLatch(1)
        val releaseStore = CountDownLatch(1)
        val previous = CoreRecord.callSeam
        val core = LiveStoreStandIn()
        CoreRecord.callSeam = { op, args ->
            entered.countDown()
            check(releaseStore.await(10, TimeUnit.SECONDS))
            core.answer(op, args)
        }
        try {
            CoreLiveStore.keep(batch, waiting)
            assertEquals("the fifth arrival schedules sync", 1, work.size)
            val store = async(Dispatchers.IO) { CoreLiveStore.store(batch, null) }
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                val frame = StrapFrame(byteArrayOf(0xAA.toByte(), 1), 2, null)
                CoreLiveStore.keep("strap", DeviceFamily.WHOOP5, frame, waiting)
                assertFalse(store.isCompleted)
                // Restart can see even the sixth line before any force. This cannot simulate power loss.
                val written = lines()
                assertEquals(6, written.size)
                assertEquals((60..64).toList(), written.take(5).map { it.getJSONArray("readings").getJSONObject(0).getInt("bpm") })
                assertEquals("aa01", written.last().getJSONArray("frames").getJSONObject(0).getString("hex"))
                assertNotNull(frame.kept)
                val replay = reopen()
                assertEquals((60..64).toList(), replay.bpm("strap"))
                assertEquals("aa01", replay.frames("strap").single().getString("hex"))
                assertEquals(listOf(true, false), replay.asked.map { it.has("readings") })
                val overdue = unconfirmed(waiting)
                releaseWork()
                assertEquals("a pending force confirms nothing", 6, overdue)
                assertEquals("no seventh arrival", 0, unconfirmed(waiting))
            } finally {
                releaseStore.countDown()
            }
            store.await()
            assertEquals((60..64).toList(), core.bpm())
        } finally {
            CoreRecord.callSeam = previous
            scope.cancel()
            waiting.boundary()
            releaseWork()
        }
    }

    @Test fun aRefusedFirstDirectoryForceIsRetriedWithoutAnotherArrival() {
        val real = directorySync
        var attempts = 0
        var completed = 0
        val waiting = LiveWaiting(folder, scope, {})
        try {
            directorySync = { dir ->
                if (dir == folder && ++attempts == 1) throw IOException("temporary refusal")
                real(dir)
                if (dir == folder) completed++
            }
            repeat(5) { assertNotNull(waiting.add("test", JSONObject().put("n", it))) }
            releaseWork()
            assertEquals(2, attempts)
            assertEquals(1, completed)
            assertEquals(0, unconfirmed(waiting))
        } finally {
            directorySync = real
            waiting.boundary()
            scope.cancel()
            releaseWork()
        }
    }

    @Test fun stalledForcesCoalesceAndCancellationClosesTheDescriptor() {
        val waiting = LiveWaiting(folder, scope, {})
        repeat(4) { assertNotNull(waiting.add("test", JSONObject())) }
        assertTrue(work.isEmpty())
        repeat(11) { assertNotNull(waiting.add("test", JSONObject())) }
        val descriptor = BleTestAccess.getField<FileOutputStream>(waiting, "out").fd
        val queued = work.size
        scope.cancel()
        releaseWork()
        assertFalse("the writer was closed", descriptor.valid())
        assertEquals(1, queued)
        assertEquals(0, unconfirmed(waiting))
        assertEquals(15, lines().size)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aRealFileForceRecoversAfterRefusalWithoutASeventhReading() = runTest {
        val collector = CoroutineScope(StandardTestDispatcher(testScheduler))
        var writable = false
        var attempts = 0
        var completed = 0
        val waiting = LiveWaiting(folder, collector, {}, forceFile = { file, stream ->
            attempts++
            if (!writable) throw IOException("refused")
            LiveWaiting.syncFile(file, stream)
            completed++
        })
        try {
            (60..65).forEach { keep(waiting, it) }
            testScheduler.runCurrent()
            assertEquals(2, attempts)
            assertEquals(0, completed)
            assertEquals(6, waiting.unsynced)
            assertEquals(0L, waiting.refusedAppends)
            writable = true
            testScheduler.advanceTimeBy(30_001L)
            assertEquals(1, completed)
            assertEquals(0, waiting.unsynced)
            assertEquals((60..65).toList(), reopen().bpm())
        } finally {
            collector.cancel()
            testScheduler.runCurrent()
        }
    }

    @Test fun aWriteDuringForceNeedsItsOwnCompletedPass() {
        lateinit var waiting: LiveWaiting
        var completed = 0
        waiting = LiveWaiting(folder, scope, {}, forceFile = { file, stream ->
            LiveWaiting.syncFile(file, stream)
            if (++completed == 1) keep(waiting, 65)
        })
        (60..64).forEach { keep(waiting, it) }
        work.removeFirst().run()
        assertEquals(1, waiting.unsynced)
        assertEquals(1, work.size)
        releaseWork()
        assertEquals(2, completed)
        assertEquals(0, waiting.unsynced)
        scope.cancel()
    }

    @Test fun rotationAndErasureKeepOnlyTheRightRowsWhenForceIsParked() = runBlocking {
        var clock = 100_000L
        val waiting = LiveWaiting(folder, scope, {}, now = { clock })
        keep(waiting, 60, "other")
        keep(waiting, 61)
        clock += 60_000L
        keep(waiting, 62)
        val before = waiting.boundary().second
        val drop = checkNotNull(waiting.prepareDrop(before) { it == "strap" })
        clock -= 60_000L
        keep(waiting, 63)
        assertEquals(listOf(60, 61, 62, 63), reopen().bpm())
        drop.finish()
        scope.cancel()
        assertEquals(1, work.size)
        assertEquals(listOf(60, 63), reopen().bpm())
        releaseWork()
        assertEquals(0, waiting.unsynced)
        assertEquals(2, folder.listFiles()!!.size)
        assertEquals(listOf(60, 63), reopen().bpm())
    }

    @Test fun cancellationCannotTurnARefusedFinalForceIntoConfirmation() = runBlocking {
        var attempts = 0
        val waiting = LiveWaiting(folder, scope, {}, forceFile = { _, _ ->
            attempts++
            throw IOException("still refused")
        })
        keep(waiting, 60)
        val descriptor = BleTestAccess.getField<FileOutputStream>(waiting, "out").fd
        scope.cancel()
        assertEquals(listOf(60), reopen().bpm())
        releaseWork()
        assertEquals(2, attempts)
        assertFalse(descriptor.valid())
        assertEquals(1, waiting.unsynced)
        assertNull(waiting.add("test", JSONObject()))
        assertEquals(1L, waiting.refusedAppends)
        assertTrue(work.isEmpty())
        assertEquals(listOf(60), reopen().bpm())
    }
}
