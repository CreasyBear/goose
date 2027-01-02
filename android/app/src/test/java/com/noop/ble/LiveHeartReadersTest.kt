package com.noop.ble

import android.app.Application
import android.os.Looper
import com.noop.core.CoreRecord
import com.noop.core.HeartArrival
import com.noop.core.LiveHeartReadings
import com.noop.core.LiveReading
import com.noop.core.StorePort
import com.noop.prefs.BiofeedbackPrefs
import com.noop.prefs.NoopPrefs
import com.noop.protocol.DeviceFamily
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Answers `live.read` where there is no core. The test says whether what came is still [live]. How old a reading may be is
 * the core's rule and stands in no test here: `LiveHeartAgeTest` asks the packaged core on the emulator.
 */
internal class LiveCoreStandIn {
    @Volatile var live = true

    fun answer(op: String, args: String): String? {
        if (op != "live.read") return null
        val readings = JSONObject(args).getJSONArray("readings")
        val last = readings.getJSONObject(readings.length() - 1)
        val bpm = if (live && last.getBoolean("worn")) last.getInt("bpm").toString() else "null"
        val first = readings.getJSONObject(0)
        return """{"bpm":$bpm,"stretches":[[{"at":${first.getDouble("at")},"bpm":${first.getInt("bpm")}}]]}"""
    }
}

/** The last heart rate that came, whatever its age. No code of the app can read it like this. */
internal fun WhoopBleClient.keptHeart(): LiveReading? = BleTestAccess.getField<LiveHeartReadings>(this, "heart").last()

/** Every packet that reaches [client] from now on. */
internal fun arrivalsOf(client: WhoopBleClient): List<HeartArrival> = mutableListOf<HeartArrival>().also { seen ->
    CoroutineScope(Dispatchers.Unconfined).launch { client.heartArrivals.collect { seen += it } }
}

/** Lets the main looper run until [done]: the core is asked on another thread. */
internal fun waitUntil(what: String, done: () -> Boolean) {
    val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
    while (!done()) {
        check(System.nanoTime() < end) { "never happened: $what" }
        ShadowLooper.idleMainLooper()
        Thread.sleep(5)
    }
}

/** Long enough for a question to the core to come back, when nothing is expected of it. */
internal fun letItSettle() = repeat(40) {
    ShadowLooper.idleMainLooper()
    Thread.sleep(5)
}

/** What is no page gets the live heart rate from one place. When the core calls it old, each of them has none. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LiveHeartReadersTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private val core = LiveCoreStandIn()
    private lateinit var client: WhoopBleClient

    @Before fun start() {
        NoopPrefs.of(context).edit().clear().commit()
        CoreRecord.callSeam = core::answer
        client = WhoopBleClient(context, bleLooper = Looper.getMainLooper())
        BleTestAccess.setField(client, "connectedFamily", DeviceFamily.WHOOP5)
    }

    @After fun stop() {
        try {
            if (::client.isInitialized) client.shutdown()
        } finally {
            CoreRecord.callSeam = null
            // The client's default repository can register this plain Application on
            // first database access. It has no NoopApplication.onTerminate of its own.
            StorePort.detach(context)
        }
    }

    /** A reading of the strap's heart-rate service: 60 bpm and one beat of [rrMs]. */
    private fun reading(rrMs: Int = 1_000) = BleTestAccess.invokeMethod(
        client, "parseStandardHr", arrayOf(ByteArray::class.java, Long::class.javaPrimitiveType!!),
        byteArrayOf(0x10, 60, (rrMs and 0xFF).toByte(), (rrMs shr 8).toByte()), 1_750_000_000_997L,
    )

    @Test fun theStressCheckLearnsNothingFromBeatsThatAreOld() {
        BiofeedbackPrefs.setCheckInEnabled(context, true)
        repeat(40) { reading(rrMs = if (it % 2 == 0) 1_000 else 1_020) }
        fun baseline() = BiofeedbackPrefs.loadStressState(context).baselineRMSSD

        core.live = false
        client.assembly.maybeNudgeStress()
        letItSettle()
        assertEquals("the beats are still kept, and they are not used", 0.0, baseline(), 0.0)

        core.live = true
        client.assembly.maybeNudgeStress()
        waitUntil("the check reads the live beats") { baseline() > 0.0 }
        assertEquals(20.0, baseline(), 1.0)
    }

    /** The home-screen widget is drawn again only for a tick, so it needs one when a stream stops without a word. */
    @Test fun aHeartRateThatStopsBeingLiveGivesOneMoreTick() {
        val ticks = AtomicInteger()
        val listener = CoroutineScope(Dispatchers.Default).launch { client.assembly.projection.heartTicks.collect { ticks.incrementAndGet() } }
        waitUntil("the listener is there") { client.assembly.projection._heartArrivals.subscriptionCount.value > 0 }
        reading()
        waitUntil("a tick for the reading") { ticks.get() == 1 }
        core.live = false
        waitUntil("a tick for its end") { ticks.get() == 2 }
        listener.cancel()
    }

    /** The core would still call the last reading live for some seconds. The link it came on is gone. */
    @Test fun aHeartRateEndsWithItsLink() {
        reading()
        assertEquals(60, client.liveBpm())
        assertTrue(client.assembly.projection.liveHeart().beats.isNotEmpty())
        client.assembly.handleDisconnect(0)
        assertEquals(null, client.liveBpm())
        assertEquals(emptyList<Int>(), client.assembly.projection.liveHeart().beats)
    }
}
