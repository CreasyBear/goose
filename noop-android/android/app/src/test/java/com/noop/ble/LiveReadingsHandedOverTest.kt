package com.noop.ble

import android.app.Application
import android.os.Looper
import com.noop.core.CoreRecord
import com.noop.core.StorePort
import com.noop.protocol.DeviceFamily
import com.noop.protocol.StandardHrContact
import com.noop.protocol.StandardHrContact.SUPPORTED_DETECTED
import com.noop.protocol.StandardHrContact.SUPPORTED_NOT_DETECTED
import com.noop.protocol.StandardHrContact.UNSUPPORTED
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

private const val STRAP = "strap-a"
private const val T0 = 1_766_530_000_123L

/**
 * Android gives the core each live reading as it came, with what the strap said about skin contact, and judges none of them
 * (strap-70, strap-71).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LiveReadingsHandedOverTest {
    private val core = LiveStoreStandIn()
    private val previous = CoreRecord.callSeam
    private lateinit var client: WhoopBleClient

    @Before fun start() {
        CoreRecord.callSeam = core::answer
        client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
    }

    @After fun stop() {
        try {
            if (::client.isInitialized) {
                // A refused reading can still have a five-second retry. Keep this client's
                // stand-in installed until every store call and timer has stopped.
                client.shutdown()
                runBlocking { client.assembly.ioScope.coroutineContext.job.cancelAndJoin() }
            }
        } finally {
            CoreRecord.callSeam = previous
            StorePort.detach(RuntimeEnvironment.getApplication())
        }
    }

    private fun came(second: Int, bpm: Int, contact: StandardHrContact, rr: List<Int> = emptyList(), owner: String = STRAP) =
        client.assembly.ingestStandardHr(bpm, rr, contact, T0 + second * 1_000L, DeviceFamily.WHOOP5, owner)

    @Test fun aReadingGoesAsItCameAlsoOneThatIsNoHeartRate() {
        came(0, bpm = 64, SUPPORTED_DETECTED, rr = listOf(900, 940))
        waitUntil("the first reading is at the core") { core.readings().size == 1 }
        val batch = core.asked.single()
        assertEquals(setOf("deviceId", "family", "connected", "readings"), batch.keys().asSequence().toSet())
        assertEquals(STRAP, batch.getString("deviceId"))
        assertEquals("whoop5", batch.getString("family"))
        assertTrue("the first reading of a link", batch.getBoolean("connected"))
        val reading = core.readings().single()
        assertEquals(setOf("recvMs", "bpm", "rr", "contact"), reading.keys().asSequence().toSet())
        assertEquals(T0, reading.getLong("recvMs"))
        assertEquals(64, reading.getInt("bpm"))
        assertEquals(listOf(900, 940), reading.getJSONArray("rr").ints())
        assertEquals("supported_detected", reading.getString("contact"))

        // The light of a table, a number nobody can have, and a beat that is none.
        came(1, bpm = 61, SUPPORTED_NOT_DETECTED, rr = listOf(980))
        came(2, bpm = 0, SUPPORTED_NOT_DETECTED, rr = listOf(12))
        runBlocking { client.assembly.flushStandardHr() }
        waitUntil("both are at the core") { core.readings().size == 3 }
        assertEquals(listOf(64, 61, 0), core.bpm())
        assertEquals(listOf(12), core.readings().last().getJSONArray("rr").ints())
        assertEquals("supported_not_detected", core.readings().last().getString("contact"))
    }

    @Test fun aNewWordAboutSkinDoesNotWaitAndTheOthersComeInFives() {
        came(0, 60, SUPPORTED_DETECTED)
        waitUntil("the first word") { core.readings().size == 1 }
        for (second in 1..4) came(second, 60, SUPPORTED_DETECTED)
        letItSettle()
        assertEquals("nothing new was said, and five have not come", 1, core.readings().size)
        came(5, 60, SUPPORTED_DETECTED)
        waitUntil("five readings") { core.readings().size == 6 }
        came(6, 60, SUPPORTED_NOT_DETECTED)
        waitUntil("off the skin") { core.readings().size == 7 }
        came(7, 60, SUPPORTED_DETECTED)
        waitUntil("on the skin again") { core.readings().size == 8 }
        assertEquals(listOf(true, false, false, false), core.asked.map { it.getBoolean("connected") })
    }

    /** strap-80: what waits in memory is gone with the app, so it does not wait for the strap to send more. */
    @Test fun aReadingThatNothingFollowsIsStoredWithinSeconds() {
        // A retry from another fixture must still fail the exact, unfiltered assertion.
        val owner = "strap-timer"
        val expected = listOf(60, 61)
        try {
            came(0, 60, SUPPORTED_DETECTED, owner = owner)
            waitUntil("the first word") { core.readings().size == 1 }
            came(1, 61, SUPPORTED_DETECTED, owner = owner)
            waitUntil("the last one") { core.bpm() == expected }
        } catch (timeout: IllegalStateException) {
            val live = client.assembly.livePersistence
            val pending = synchronized(live.collectorLock) { live.standardReadings.sumOf { it.readings.size } }
            val all = core.bpm()
            val own = core.bpm(owner)
            throw AssertionError(
                "${timeout.message}. Calls=${core.asked.size}, rows=${all.size}, otherOwner=${all.size - own.size}, " +
                    "inOrder=${all == expected}, ownInOrder=${own == expected}, pending=$pending, " +
                    "timer=${live.retryPending.get()}, storing=${live.storing.isLocked}, refusals=${live.standard.refusals.get()}",
                timeout,
            )
        }
        assertEquals(expected, core.bpm(owner))
        assertTrue(FLUSH_MAX_INTERVAL_MS <= 5_000L)
    }

    @Test fun theFirstReadingAfterEachConnectionSaysSo() {
        came(0, 60, UNSUPPORTED)
        waitUntil("the first link") { core.readings().size == 1 }
        client.assembly.livePersistence.contactThisLink = null   // as WhoopLinkConnection does when a link ends
        came(100, 61, UNSUPPORTED)
        waitUntil("the second link") { core.readings().size == 2 }
        assertEquals(listOf(true, true), core.asked.map { it.getBoolean("connected") })
    }

    @Test fun whatTheCoreDidNotStoreIsAskedAgainInItsOrder() = runBlocking {
        core.refuses = true
        came(0, 60, SUPPORTED_DETECTED)
        waitUntil("the refusal") { core.asked.size == 1 && client.waitingReadings().size == 1 }
        came(1, 61, SUPPORTED_DETECTED)
        client.assembly.flushStandardHr()
        assertEquals("nothing is lost, and nothing changed place", listOf(60, 61),
            client.waitingReadings().flatMap { it.readings }.map { it.bpm })
        assertTrue(core.readings().isEmpty())

        core.refuses = false
        client.assembly.flushStandardHr()
        assertEquals(listOf(60, 61), core.bpm())
        assertEquals(listOf(T0, T0 + 1_000L), core.readings().map { it.getLong("recvMs") })
        assertTrue(client.waitingReadings().isEmpty())
        client.assembly.flushStandardHr()
        assertEquals("and not once more", 2, core.readings().size)
    }

    /** A live frame has no word about skin. The core gets the last one of its connection, and the frame as it came (strap-73). */
    @Test fun aFrameGoesAsItCameWithTheLastWord() = runBlocking {
        client.assembly.diagnostics.diagnosticElapsedClock = { 0L }
        client.assembly.livePersistence.batchStartedAtMs = 0L
        fun frameCame(frame: ByteArray) = client.assembly.ingestLiveFrame(frame, 1_766_530_000, STRAP)
        val before = byteArrayOf(0xAA.toByte(), 1)
        val after = byteArrayOf(0xAA.toByte(), 2)
        frameCame(before)
        came(0, 60, SUPPORTED_NOT_DETECTED)
        frameCame(after)

        core.refuses = true
        client.assembly.flushLive()
        assertTrue("nothing stored", core.frames().isEmpty())
        core.refuses = false
        client.assembly.flushLive()
        assertEquals("each once, in its order", listOf("aa01", "aa02"), core.frames().map { it.getString("hex") })
        assertEquals(listOf(1_766_530_000, 1_766_530_000), core.frames().map { it.getInt("receivedAtSec") })
        assertFalse("the strap had said nothing yet", core.frames().first().has("contact"))
        assertEquals("supported_not_detected", core.frames().last().getString("contact"))
        val asked = core.asked.last { it.has("frames") }
        assertEquals(setOf("deviceId", "family", "frames"), asked.keys().asSequence().toSet())
        client.assembly.flushLive()
        assertEquals("and not once more", 2, core.frames().size)

        // The strap's clock, as it is known when the frame comes: what the core dates it by has to be in its line.
        assertFalse("the strap had not said its time", core.frames().last().has("clockBehindSec"))
        client.assembly.commands.strapClock.settle(7_200, isKnown = true)
        frameCame(byteArrayOf(0xAA.toByte(), 4))
        client.assembly.commands.strapClock.settle(0, isKnown = true)
        client.assembly.flushLive()
        assertEquals("not what is known when it is stored", 7_200, core.frames().last().getInt("clockBehindSec"))

        // The standard service is switched off, so its "no skin" is not about the frames that come from now on.
        client.assembly.onHrProfileSaid(false)
        frameCame(byteArrayOf(0xAA.toByte(), 3))
        client.assembly.flushLive()
        assertFalse(core.frames().last().has("contact"))
    }

    private val enqueue = StandardHrSource::class.java.getDeclaredMethod(
        "enqueue", Int::class.javaPrimitiveType, List::class.java, StandardHrContact::class.java, Long::class.javaPrimitiveType,
    ).apply { isAccessible = true }

    /**
     * The log of another make's strap counts what came and what waits. The phone refuses no number any more, so each one that
     * came is counted as taken, also one that is no heart rate, and thirty that came make a batch (#1770).
     */
    @Test fun theLogOfAnotherMakesStrapCountsWhatCameAndWhatWaits() {
        val handed = ArrayList<com.noop.core.StrapReadings>()
        val log = ArrayList<String>()
        val strap = StandardHrSource(RuntimeEnvironment.getApplication(), "polar-h10", { _, _, _ -> }, { batch, _ -> handed += batch },
            log = { log += it }, hostReceivedDetail = { true })
        enqueue.invoke(strap, 71, listOf(845), SUPPORTED_DETECTED, T0)
        enqueue.invoke(strap, 72, listOf(830, 840), SUPPORTED_DETECTED, T0 + 1_000L)
        enqueue.invoke(strap, 240, listOf(3_500), SUPPORTED_DETECTED, T0 + 2_000L)
        fun line(second: Int, beats: Int, waiting: Int, waitingBeats: Int) = standardHrHostReceivedLine(
            hostUnixSeconds = (T0 / 1000L).toInt() + second, acceptedHrRows = 1, acceptedRrRows = beats,
            rejectedHrRows = 0, rejectedRrRows = 0, pendingHrRows = waiting, pendingRrRows = waitingBeats,
        )
        assertEquals(
            listOf(line(0, beats = 1, waiting = 1, waitingBeats = 1), line(1, beats = 2, waiting = 1, waitingBeats = 2),
                line(2, beats = 1, waiting = 2, waitingBeats = 3)),
            log.filter { "host-received hostUnixSec" in it },
        )
        assertEquals("the first word about skin went at once", listOf(1), handed.map { it.readings.size })
        for (second in 3..29) enqueue.invoke(strap, 240, emptyList<Int>(), SUPPORTED_DETECTED, T0 + second * 1_000L)
        assertEquals("twenty-nine wait", 1, handed.size)
        enqueue.invoke(strap, 240, emptyList<Int>(), SUPPORTED_DETECTED, T0 + 30_000L)
        assertEquals(listOf(1, 30), handed.map { it.readings.size })
    }

    @Test fun anotherMakesStrapSaysNoFamilyAndItsNumbersAreNotJudgedEither() {
        val handed = ArrayList<com.noop.core.StrapReadings>()
        val strap = StandardHrSource(RuntimeEnvironment.getApplication(), "polar-h10", { _, _, _ -> }, { batch, _ -> handed += batch })
        enqueue.invoke(strap, 71, listOf(845), SUPPORTED_DETECTED, T0)
        enqueue.invoke(strap, 240, listOf(3_500), SUPPORTED_NOT_DETECTED, T0 + 1_000L)
        assertEquals("each new word at once", 2, handed.size)
        assertEquals(listOf(true, false), handed.map { it.connected })
        assertEquals(listOf(null, null), handed.map { it.family })
        assertEquals(listOf(71, 240), handed.flatMap { it.readings }.map { it.bpm })
        assertEquals(listOf(3_500), handed.last().readings.single().rr)

        strap.stop()
        enqueue.invoke(strap, 72, emptyList<Int>(), SUPPORTED_NOT_DETECTED, T0 + 60_000L)
        assertEquals("a new connection says its first word", 3, handed.size)
        assertTrue(handed.last().connected)
        assertFalse(handed.any { it.readings.isEmpty() })
    }
}
