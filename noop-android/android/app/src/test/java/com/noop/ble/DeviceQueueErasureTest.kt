package com.noop.ble

import android.app.Application
import android.os.Looper
import com.noop.ProcessWriterAdmission
import com.noop.core.CoreLiveStore
import com.noop.core.CoreRecord
import com.noop.core.LiveRows
import com.noop.core.LiveWaiting
import com.noop.core.StrapFrame
import com.noop.core.StrapReading
import com.noop.core.StrapReadings
import com.noop.data.BatteryRow
import com.noop.protocol.DeviceFamily
import com.noop.testcentre.ImuSessionFileStore
import com.noop.ui.DeviceErasure
import com.noop.ui.eraseRecordings
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class DeviceQueueErasureTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val process = LiveWaiting.process
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private lateinit var client: WhoopBleClient
    private val live get() = client.assembly.livePersistence
    private val address = "AA:BB:CC:DD:EE:77"
    private val ids = setOf("strap", "earlier")
    private val plainDir = "live-waiting-plain"
    private val whoopDir = "live-waiting"
    private val inserted = mutableListOf<Int>()
    private val plain by lazy {
        SourceReadings({
            inserted += it.readings.map { row -> row.bpm }
            LiveRows(emptyMap(), emptyMap())
        }, {}, waiting = queue(plainDir))
    }

    private fun files() = ImuSessionFileStore(app)
    private fun queue(name: String) = LiveWaiting(File(app.filesDir, name), scope, {}, heldFiles = { files().heldFiles(name) })
    private fun reading(id: String, bpm: Int) = StrapReadings(id, null, false, listOf(StrapReading(1000, bpm, emptyList(), null)))

    @Before fun setUp() {
        LiveWaiting.process = "original"
        CoreRecord.callSeam = LiveStoreStandIn()::answer
        client = WhoopBleClient(app, SyntheticStrapHistory.inMemoryWhoopRepository(), bleLooper = Looper.getMainLooper())
    }

    @After fun tearDown() {
        client.assembly.ioScope.cancel()
        scope.cancel()
        LiveWaiting.process = process
        CoreRecord.callSeam = null
    }

    /** Feed the actual buffers without scheduling their automatic flush. All four kinds
     * share a disk segment, and another notification extends the very same batch. */
    private fun arrive(): StrapReading = synchronized(live.collectorLock) {
        val batch = reading("strap", 62)
        CoreLiveStore.keep(batch, live.waiting)
        val row = batch.readings.single()
        val existing = live.standardReadings.firstOrNull { it.deviceId == "strap" }
        if (existing == null) live.standardReadings += batch else existing.readings += row
        val frame = StrapFrame(byteArrayOf(1), 1, null)
        CoreLiveStore.keep("earlier", DeviceFamily.WHOOP5, frame, live.waiting)
        live.liveBuffer += BufferedLiveFrame("earlier", DeviceFamily.WHOOP5, frame)
        val alias = waitingStrapId(address)
        val args = JSONObject().put("deviceId", alias)
        live.batteryRows += BufferedBattery(alias, BatteryRow(1, 70.0, null), live.waiting.add("battery", args))
        client.assembly.commands.strapClock.unnamed += UnnamedClock(alias, 1, 2, live.waiting.add(CLOCK_READING, args))
        row
    }

    private suspend fun replay(name: String, complete: Boolean = true): List<String> {
        LiveWaiting.process = "reopened"
        val seen = mutableListOf<String>()
        assertEquals(complete, queue(name).offerLeft { _, args ->
            val count = args.optJSONArray("readings")?.length() ?: args.optJSONArray("frames")?.length() ?: 1
            repeat(count) { seen += args.getString("deviceId") }
            true
        })
        return seen.sorted()
    }

    private suspend fun erase(write: suspend (LiveWaiting.Erasure) -> Unit) {
        val queues = LiveWaiting.Erasure()
        plain.deleting(ids, queues) {
            client.assembly.deletingLiveReadings(ids, address.lowercase(), queues) { write(queues) }
        }
    }

    @Test fun refusalKeepsBothQueuesAndConcurrentArrivals() = concurrent(refuse = true)
    @Test fun successRetiresOnlyEarlierRowsEvenWhenAnIdenticalReadingArrives() = concurrent(refuse = false)

    private fun concurrent(refuse: Boolean) = runBlocking {
        val first = arrive()
        val other = reading("other", 82)
        CoreLiveStore.keep(other, live.waiting)
        live.standardReadings += other
        val old = reading("earlier", 60).also(plain::keep)
        val foreign = reading("other", 80).also(plain::keep)
        val later = reading("earlier", 61) // constructed, not yet queued
        val answer = CompletableDeferred<Unit>()
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching {
                erase { queues ->
                    eraseRecordings(files(), ids, queues) {
                        answer.await()
                        if (refuse) throw IOException("registry refusal")
                    }
                }
            }
        }
        assertFalse(pending.isCompleted)
        assertEquals(5, first.kept!!.waiting)
        assertEquals(2, old.readings.single().kept!!.waiting)
        assertSame(first, live.standardReadings.first().readings.single())
        val second = arrive()
        plain.keep(later)
        answer.complete(Unit)
        val result = pending.await()
        if (refuse) assertTrue(result.exceptionOrNull() is IOException) else result.getOrThrow()
        assertEquals(if (refuse) 5 else 1, first.kept!!.waiting)
        assertEquals(4, second.kept!!.waiting)
        val count = if (refuse) 2 else 1
        val rows = live.standardReadings.first().readings
        assertEquals(count, rows.size)
        assertSame(second, rows.last())
        assertSame(other, live.standardReadings.last())
        assertEquals(count, live.liveBuffer.size)
        assertEquals(count, live.batteryRows.size)
        assertEquals(count, client.assembly.commands.strapClock.unnamed.size)
        plain.store(old)
        plain.store(foreign)
        plain.store(later)
        assertEquals(if (refuse) listOf(60, 80, 61) else listOf(80, 61), inserted)
        assertEquals(0, old.readings.single().kept!!.waiting)
        if (refuse) {
            val pending = checkNotNull(files().cleanup())
            assertFalse(pending.confirmed)
            files().resolveErasure(pending)
        }
        val alias = waitingStrapId(address)
        val group = listOf("strap", "earlier", alias, alias)
        assertEquals((listOf("other") + List(count) { group }.flatten()).sorted(), replay(whoopDir))
        assertEquals(List(count) { "earlier" } + "other", replay(plainDir))
    }

    @Test fun cancellationAndRejectedAdmissionLeaveEveryAcknowledgementOutstanding() = runBlocking {
        val first = arrive()
        val old = reading("strap", 60).also(plain::keep)
        val writer = ProcessWriterAdmission()
        val before = writer.currentGeneration()
        writer.advanceGeneration()
        val cancelled = runCatching { erase { throw CancellationException("before admission") } }
        assertTrue(cancelled.exceptionOrNull() is CancellationException)
        assertFalse(plain.deleting(ids) { false })
        assertNull(client.assembly.deletingLiveReadings<Unit?>(ids, address) { null })
        erase {
            val result = writer.admit(ProcessWriterAdmission.Kind.LIVE_MUTATION, before) { error("stale") }
            assertTrue(result is ProcessWriterAdmission.AdmissionResult.RejectedStaleGeneration)
        }
        assertNull(files().cleanup())
        assertEquals(4, first.kept!!.waiting)
        assertEquals(1, old.readings.single().kept!!.waiting)
        assertEquals(4, replay(whoopDir).size)
        assertEquals(listOf("strap"), replay(plainDir))
    }

    @Test fun interruptedMixedFileCannotReplayDeletedRowsAndResumesWithoutRegistry() = runBlocking {
        val archive = File(app.filesDir, "imu-capture/strap/session.imus").apply {
            check(parentFile!!.mkdirs())
            writeText("separate Motion authority")
        }
        val original = reading("strap", 60).also(plain::keep).readings.single().kept!!.file
        plain.keep(reading("other", 70))
        val blocked = File(original.parentFile, "${original.name}.next").apply { check(mkdir()) }
        var writes = 0
        erase { queues ->
            val result = eraseRecordings(files(), ids, queues) {
                writes++
                plain.keep(reading("strap", 61))
            }
            assertEquals(DeviceErasure.MotionPending, result)
        }
        val retry = checkNotNull(files().cleanup())
        assertTrue(retry.confirmed)
        assertEquals(listOf("strap"), replay(plainDir, complete = false)) // the later file
        assertTrue(blocked.delete())
        files().resolveErasure(retry)
        assertNull(files().cleanup())
        assertEquals(listOf("other", "strap"), replay(plainDir))
        assertEquals("separate Motion authority", archive.readText())
        assertEquals(1, writes)
    }

    @Test fun lostReplyHoldsOnlyTheOldFileUntilAnExplicitKeep() = runBlocking {
        plain.keep(reading("strap", 60))
        val lost = runCatching {
            erase { queues ->
                eraseRecordings(files(), ids, queues) {
                    plain.keep(reading("other", 80))
                    throw CancellationException("missing reply")
                }
            }
        }
        assertTrue(lost.exceptionOrNull() is CancellationException)
        assertEquals(listOf("other"), replay(plainDir, complete = false))
        val pending = checkNotNull(files().cleanup())
        assertFalse(pending.confirmed)
        files().resolveErasure(pending)
        assertEquals(listOf("other", "strap"), replay(plainDir))
    }
}
