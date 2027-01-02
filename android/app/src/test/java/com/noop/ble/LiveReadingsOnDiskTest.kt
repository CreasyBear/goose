package com.noop.ble

import android.app.Application
import android.bluetooth.BluetoothGatt
import android.os.Looper
import com.noop.core.CoreBle.ClockAnswer
import com.noop.core.CoreRecord
import com.noop.core.LiveRows
import com.noop.core.LiveWaiting
import com.noop.core.StrapReading
import com.noop.core.StrapReadings
import com.noop.protocol.DeviceFamily
import com.noop.protocol.StandardHrContact.SUPPORTED_DETECTED
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow

private const val T0 = 1_766_530_000_000L
private const val ADDRESS = "AA:BB:CC:DD:EE:77"

/** A live reading stands on the disk from the moment it comes until the store has it (strap-80, strap-86). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LiveReadingsOnDiskTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private val core = LiveStoreStandIn()
    private val process = LiveWaiting.process

    @Before fun start() { CoreRecord.callSeam = core::answer }

    @After fun stop() {
        CoreRecord.callSeam = null
        LiveWaiting.process = process
    }

    /** The app as it starts anew: what stood in memory is gone. */
    private fun start(name: String): WhoopBleClient {
        LiveWaiting.process = name
        return WhoopBleClient(context, SyntheticStrapHistory.inMemoryWhoopRepository(), bleLooper = Looper.getMainLooper())
    }

    private fun WhoopBleClient.killed() {
        letItSettle()
        assembly.ioScope.cancel()
    }

    private fun WhoopBleClient.came(second: Int, bpm: Int, strap: String = "a") =
        assembly.ingestStandardHr(bpm, listOf(900), SUPPORTED_DETECTED, T0 + second * 1_000L, DeviceFamily.WHOOP5, strap)

    private fun WhoopBleClient.frameCame(last: Byte, strap: String = "a") =
        assembly.ingestLiveFrame(byteArrayOf(0xAA.toByte(), last), (T0 / 1_000L).toInt(), strap)

    @Test fun whatWaitedWhenTheAppWasKilledIsStoredByTheNextStart() {
        core.refuses = true
        start("first").run {
            came(0, 60)
            came(1, 61)
            frameCame(1)
            killed()
        }
        core.refuses = false
        val next = start("second")
        waitUntil("the reading and the frame are at the core") { core.readings("a").size == 2 && core.frames("a").size == 1 }
        assertEquals(listOf(60, 61), core.bpm("a"))
        assertEquals(listOf(T0, T0 + 1_000L), core.readings("a").map { it.getLong("recvMs") })
        assertEquals("aa01", core.frames("a").single().getString("hex"))
        val batch = core.asked.last { it.has("readings") }
        assertTrue("the first reading of a connection still says so", batch.getBoolean("connected"))
        assertEquals("whoop5", batch.getString("family"))
        next.killed()
    }

    @Test fun whatIsDeletedDoesNotComeBack() {
        core.refuses = true
        start("first").run {
            came(0, 60, "a")
            came(1, 70, "b")
            came(2, 61, waitingStrapId(ADDRESS))
            came(3, 62, "a-before-its-serial")
            frameCame(1, "a")
            frameCame(3, "a-before-its-serial")
            frameCame(2, "b")
            waitUntil("the store refused") { core.asked.isNotEmpty() }
            var isDeleted = false
            runBlocking { assembly.deletingLiveReadings(setOf("a", "a-before-its-serial"), ADDRESS.lowercase()) { isDeleted = true } }
            assertTrue(isDeleted)
            core.refuses = false
            runBlocking { assembly.flushAllLive() }
            assertEquals("of the other strap, and of no other", setOf("b"), core.straps())
            killed()
        }
        val second = start("second")
        letItSettle()
        assertEquals("nor at the next start", setOf("b"), core.straps())
        second.killed()
    }

    /** A file that cannot be removed would bring the readings back at the next start. Then nothing is deleted, and the user hears of it. */
    @Test fun aDeletionThatCannotRemoveWhatWaitsDeletesNothing() {
        core.refuses = true
        val client = start("first")
        client.came(0, 60)
        waitUntil("the store refused") { core.asked.isNotEmpty() }
        val folder = checkNotNull(context.filesDir.walkTopDown().first { it.name.endsWith(".jsonl") }.parentFile)
        var isDeleted = false
        assertTrue(folder.setWritable(false))
        try {
            assertThrows(java.io.IOException::class.java) {
                runBlocking { client.assembly.deletingLiveReadings(setOf("a"), null) { isDeleted = true } }
            }
        } finally {
            folder.setWritable(true)
        }
        assertFalse(isDeleted)
        client.killed()
    }

    /** Goose sets the clock right after it was read, so a phone that dies before the strap has its name has the only word about the old one. */
    @Test fun whatAStrapWithoutANameSaidAboutItsClockIsToldByTheNextStart() {
        start("first").run {
            BleTestAccess.setField(this, "gatt", Shadow.newInstanceOf(BluetoothGatt::class.java))
            assembly.projection.waitingStrap = waitingStrapId(ADDRESS)
            assembly.commands.strapClock.awaited = Any()
            assembly.onStrapClockRead(50_000L, T0 / 1_000L)
            killed()
        }
        val folder = File(context.filesDir, "live-waiting")
        val scope = CoroutineScope(Dispatchers.IO)
        LiveWaiting.process = "second"
        val second = LiveWaiting(folder, scope, {})
        val left = ArrayList<Pair<String, JSONObject>>()
        assertFalse(runBlocking { second.offerLeft { op, args -> left += op to args; false } })
        val (op, args) = left.single()
        assertEquals(CLOCK_READING, op)
        assertEquals(waitingStrapId(ADDRESS), args.getString("deviceId"))
        assertEquals(50_000L to T0 / 1_000L, args.getLong("strapSec") to args.getLong("phoneSec"))

        // The same with an id: this test has no device list that could give the address one.
        second.add(op, args.put("deviceId", "a"))
        val told = CopyOnWriteArrayList<Triple<Long?, Long, String?>>()
        val third = start("third")
        third.assembly.commands.strapClock.askCore = { strapSec, phoneSec, strap, _ ->
            told += Triple(strapSec, phoneSec, strap)
            ClockAnswer.Leave
        }
        third.assembly.ioScope.launch { third.assembly.offerLeftLiveReadings() }
        waitUntil("the core has heard it") { told.isNotEmpty() }
        assertEquals("and nothing for a strap that nobody can name", listOf(Triple(50_000L, T0 / 1_000L, "a")), told.toList())
        third.killed()
        scope.cancel()
    }

    /** A store that is running when the user deletes would write behind it. */
    @Test fun nothingIsStoredWhileTheDataOfAStrapIsDeleted() {
        val isAsked = CountDownLatch(1)
        val mayAnswer = CountDownLatch(1)
        CoreRecord.callSeam = { op, args ->
            isAsked.countDown()
            mayAnswer.await(10, TimeUnit.SECONDS)
            core.answer(op, args)
        }
        val client = start("first")
        client.came(0, 60)
        assertTrue(isAsked.await(10, TimeUnit.SECONDS))
        runBlocking {
            val deleted = CompletableDeferred<Int>()
            val delete = async(Dispatchers.IO) { client.assembly.deletingLiveReadings(setOf("a"), null) { deleted.complete(core.readings("a").size) } }
            Thread.sleep(100)
            assertFalse("the store runs still", deleted.isCompleted)
            mayAnswer.countDown()
            delete.await()
            assertEquals("the reading was there to be deleted, and none follows", 1, deleted.await())
        }
        client.killed()
    }

    @Test fun aReadingOfAnotherMakesStrapStandsThereBeforeItsBatchIsFull() {
        val folder = File(context.filesDir, "plain")
        val scope = CoroutineScope(Dispatchers.IO)
        LiveWaiting.process = "first"
        val readings = SourceReadings({ error("no batch is full yet") }, {}, waiting = LiveWaiting(folder, scope, {}))
        val strap = StandardHrSource(context, "polar", { _, _, _ -> }, { _, _ -> }, keep = readings::keep)
        val enqueue = StandardHrSource::class.java.getDeclaredMethod(
            "enqueue", Int::class.javaPrimitiveType, List::class.java, com.noop.protocol.StandardHrContact::class.java, Long::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        for (second in 0..3) enqueue.invoke(strap, 60 + second, emptyList<Int>(), SUPPORTED_DETECTED, T0 + second * 1_000L)

        LiveWaiting.process = "second"
        val left = ArrayList<JSONObject>()
        val next = SourceReadings({ LiveRows(emptyMap(), emptyMap()) }, {}, waiting = LiveWaiting(folder, scope, {}))
        assertTrue(runBlocking { next.offerLeft { _, args -> left.add(args) } })
        assertEquals("one connection, asked for at once", 1, left.size)
        assertEquals(4, left.single().getJSONArray("readings").length())
        assertFalse("a strap that is no WHOOP has no family", left.single().has("family"))

        // The user deletes its data while a batch of it is refused and tried again.
        val stored = ArrayList<StrapReadings>()
        var isRefused = true
        val refusing = SourceReadings({
            stored += it
            if (isRefused) throw java.io.IOException("refused") else LiveRows(mapOf("hr" to it.readings.size), emptyMap())
        }, {}, retryMs = 5L)
        runBlocking {
            val batch = async(Dispatchers.IO) { refusing.store(StrapReadings("polar", null, true, listOf(StrapReading(T0, 60, emptyList(), null)))) }
            while (stored.isEmpty()) Thread.sleep(5)
            refusing.deleting(setOf("polar")) {}
            assertEquals("it ends, and stores nothing", LiveRows(emptyMap(), emptyMap()), batch.await())
            isRefused = false
            val early = StrapReadings("polar", null, false, listOf(StrapReading(T0 - 3_600_000L, 61, emptyList(), null)))
            assertEquals("what comes after it is stored, also when the phone's clock was set back", mapOf("hr" to 1), refusing.store(early).read)
        }
        scope.cancel()
    }

    /** A strap that had no entry yet is found by its address. An id that was written is left to the core, which knows its new one. */
    @Test fun onlyAnAddressIsLookedUpHere() {
        fun entry(id: String, address: String?) = com.noop.data.PairedDeviceRow(
            id = id, brand = "WHOOP", model = "5.0", nickname = null, peripheralId = address, sourceKind = "liveBLE",
            capabilities = "hr", status = "paired", addedAt = 1L, lastSeenAt = 1L,
        )
        val waiting = waitingStrapId(ADDRESS)
        assertEquals("whoop-serial", ownerOfWaitingStrap(waiting, listOf(entry("my-whoop", null), entry("whoop-serial", ADDRESS.lowercase()))))
        assertEquals("nobody guesses", null, ownerOfWaitingStrap(waiting, listOf(entry("my-whoop", null))))

        core.refuses = true
        start("first").run {
            came(0, 60, "whoop-old")
            killed()
        }
        core.refuses = false
        val next = start("second")
        waitUntil("the reading is at the core") { core.readings().isNotEmpty() }
        assertEquals("as it was written: the core asks where its rows are", setOf("whoop-old"), core.straps())
        next.killed()
    }

    // MARK: - The files

    private fun reading(strap: String, second: Int, connected: Boolean = false) = JSONObject().put("deviceId", strap)
        .put("connected", connected).put("readings", JSONArray().put(JSONObject().put("recvMs", T0 + second * 1_000L)))

    @Test fun aFileGoesOnceAllOfItIsStoredAndThePhoneHasWrittenTheStore() {
        var now = T0
        val folder = File(context.filesDir, "files")
        val scope = CoroutineScope(Dispatchers.IO)
        val waiting = LiveWaiting(folder, scope, {}, now = { now })
        val first = List(2) { checkNotNull(waiting.add("live.storeReadings", reading("a", it))) }
        assertEquals("one file for the minute", 1, folder.list()!!.size)
        first[0].stored()
        now += 200_000L
        waiting.add("live.storeReadings", reading("a", 200))
        assertEquals("one of the two waits still", 2, folder.list()!!.size)
        first[1].stored()
        now += 61_000L
        waiting.add("live.storeReadings", reading("a", 261))
        assertEquals("stored a minute ago, so it can still be lost with the store's own", 3, folder.list()!!.size)
        now += 61_000L
        waiting.add("live.storeReadings", reading("a", 322))
        assertEquals("the first is gone, and the others wait", 3, folder.list()!!.size)
        scope.cancel()
    }

    @Test fun whatTheCoreRefusesStaysAndTheRestIsAskedInItsOrder() {
        val folder = File(context.filesDir, "left")
        val scope = CoroutineScope(Dispatchers.IO)
        LiveWaiting.process = "first"
        LiveWaiting(folder, scope, {}).run {
            add("live.storeReadings", reading("a", 0, connected = true))
            add("live.storeReadings", reading("a", 1))
            add("live.storeReadings", reading("b", 2))
            add("live.storeReadings", reading("a", 3, connected = true))
        }
        folder.listFiles()!!.single().appendText("""{"op":"live.storeRe""")   // the phone died in this line

        LiveWaiting.process = "second"
        val next = LiveWaiting(folder, scope, {})
        fun offer(refused: String?): List<Pair<String, Int>> {
            val asked = ArrayList<Pair<String, Int>>()
            val isAll = runBlocking {
                next.offerLeft { _, args ->
                    asked += args.getString("deviceId") to args.getJSONArray("readings").length()
                    args.getString("deviceId") != refused
                }
            }
            assertEquals(refused == null, isAll)
            return asked
        }
        assertEquals(listOf("a" to 2, "b" to 1, "a" to 1), offer(refused = "b"))
        assertEquals("only what was refused", listOf("b" to 1), offer(refused = null))
        assertEquals("and nothing again", emptyList<Pair<String, Int>>(), offer(refused = null))
        scope.cancel()
    }
}
