package com.noop.ble

import android.os.Looper
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import com.noop.ble.ledger.LinkClock
import com.noop.core.CoreRecord
import com.noop.core.LiveRows
import com.noop.core.StrapReading
import com.noop.core.StrapReadings
import com.noop.protocol.DeviceFamily
import kotlinx.coroutines.runBlocking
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
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LiveWriterTsSourceTest {
    /** What the client hands the core of the standard heart-rate service. */
    private val core = LiveStoreStandIn()

    @Before
    fun takeReadings() {
        CoreRecord.callSeam = core::answer
    }

    @After
    fun stop() {
        CoreRecord.callSeam = null
    }

    @Test
    fun sixtySecondsOfStandardHrReachTheCoreOnceEachWithTheTimeTheyCame() = runBlocking {
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }
            .set(gatt, BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:FF"))

        val hr = BluetoothGattCharacteristic(SyntheticStrap.HR_MEASUREMENT_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)

        // Inject a deterministic boundary-straddling clock (every tick lands at .997 ms of its second).
        val baseWallMs = 1_736_500_000_997L
        var wallMs = baseWallMs
        var monoMs = 10_000L
        val expectedRecvMs = LinkedHashSet<Long>()
        client.assembly.diagnostics.linkClock = object : LinkClock {
            override fun wallMs(): Long = wallMs
            override fun monoMs(): Long = monoMs
        }

        val strap = SyntheticStrap(restingHr = 60, rrRatio = 1.0).apply { enableHeartRate() }
        val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback

        set(client, "gatt", gatt)
        set(client, "connectedFamily", DeviceFamily.WHOOP5)
        set(client, "sessionStarted", true)

        // Advance virtual time 1 second at a time across 60 seconds, moving linkClock cleanly per second.
        for (sec in 0 until 60) {
            wallMs = baseWallMs + sec * 1000L
            monoMs = 10_000L + sec * 1000L
            expectedRecvMs += wallMs
            val event = strap.advance(1_000L).single() as SyntheticStrap.StrapEvent.Notification
            assertEquals(hr.uuid, event.charUuid)
            callback.onCharacteristicChanged(gatt, hr, event.value)
        }

        // Drain all async cadence flushes launched on ioScope, then flush any remaining tail rows.
        val ioScope = field(client, "ioScope") as kotlinx.coroutines.CoroutineScope
        ioScope.coroutineContext[kotlinx.coroutines.Job]?.children?.toList()?.forEach { it.join() }
        flushStandardHr(client)
        ioScope.coroutineContext[kotlinx.coroutines.Job]?.children?.toList()?.forEach { it.join() }

        val readings = core.readings()
        assertEquals("one reading for each second, and none twice", expectedRecvMs.toList(), readings.map { it.getLong("recvMs") })
        for (reading in readings) {
            assertEquals("WHOOP5 standard R-R is already milliseconds", listOf(1000), reading.getJSONArray("rr").ints())
            assertEquals("unsupported", reading.getString("contact"))
        }
        assertEquals("only the first batch opens the link", listOf(true) + List(core.asked.size - 1) { false },
            core.asked.map { it.getBoolean("connected") })
        assertTrue(core.asked.all { it.getString("family") == "whoop5" })
    }

    @Test
    fun rrOnlyNotificationRetainsReceiptAcrossGattHandlerHandoff() = runBlocking {
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        set(client, "connectedFamily", DeviceFamily.WHOOP5)
        val exactMs = 1_736_700_001_997L
        var wallMs = exactMs
        client.assembly.diagnostics.linkClock = object : LinkClock {
            override fun wallMs(): Long = wallMs
            override fun monoMs(): Long = 70_000L
        }

        // 0x2A37 payload: flags=0x10 (8-bit HR + RR present), hr=0 (off-wrist/rejected), rr=850 ms (WHOOP5 raw ms).
        val packet = byteArrayOf(0x10, 0x00, (850 and 0xFF).toByte(), ((850 ushr 8) and 0xFF).toByte())
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        set(client, "gatt", gatt)
        val hr = BluetoothGattCharacteristic(SyntheticStrap.HR_MEASUREMENT_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        Thread { callback.onCharacteristicChanged(gatt, hr, packet) }.apply { start(); join() }
        wallMs = exactMs + 10
        ShadowLooper.runUiThreadTasks()
        flushStandardHr(client)

        val reading = core.readings().single()
        assertEquals("no heart rate, and Android does not say so: the core does", 0, reading.getInt("bpm"))
        assertEquals(listOf(850), reading.getJSONArray("rr").ints())
        assertEquals(exactMs, reading.getLong("recvMs"))
    }

    @Test
    fun standardHrSourceAndHuamiHrSourcePropagateRecvMsAndPreserveAcrossRetry() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val offered = ArrayList<StrapReadings>()
        val readings = SourceReadings(
            insert = { batch ->
                offered += batch
                if (offered.size == 1) throw RuntimeException("simulated transient write failure")
                LiveRows(mapOf("hr" to 1), mapOf("hr" to 1))
            },
            log = {},
            retryMs = 1L,
        )
        val stdSource = StandardHrSource(
            context = app,
            deviceId = "polar-h10",
            liveSink = { _, _, _ -> },
            persist = { batch, done -> done(runBlocking { readings.store(batch) }) },
        )
        val received = System.currentTimeMillis()
        // The first word about skin goes at once: refused once, then stored with its own time, though the source never
        // offers it again.
        StandardHrSource::class.java.getDeclaredMethod(
            "enqueue", Int::class.javaPrimitiveType, List::class.java, com.noop.protocol.StandardHrContact::class.java,
            Long::class.javaPrimitiveType,
        ).apply { isAccessible = true }
            .invoke(stdSource, 72, listOf(830), com.noop.protocol.StandardHrContact.SUPPORTED_DETECTED, received)
        val expected = StrapReading(received, 72, listOf(830), com.noop.protocol.StandardHrContact.SUPPORTED_DETECTED)
        assertEquals(listOf(expected, expected), offered.map { it.readings.single() })
        assertEquals(listOf("polar-h10", "polar-h10"), offered.map { it.deviceId })

        val band = ArrayList<StrapReadings>()
        val huamiSource = HuamiHrSource(context = app, deviceId = "huami-band", liveSink = { _, _ -> }, persist = { band += it })
        HuamiHrSource::class.java.getDeclaredMethod("enqueue", StrapReading::class.java)
            .apply { isAccessible = true }.invoke(huamiSource, StrapReading(received, 64, emptyList(), contact = null))
        HuamiHrSource::class.java.getDeclaredMethod("flush", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(huamiSource, true)
        assertEquals(StrapReading(received, 64, emptyList(), contact = null), band.single().readings.single())
        assertEquals("huami-band", band.single().deviceId)
    }

    private fun field(client: WhoopBleClient, name: String) =
        BleTestAccess.getField<Any?>(client, name)

    private fun set(client: WhoopBleClient, name: String, value: Any?) =
        BleTestAccess.setField(client, name, value)

    private suspend fun flushStandardHr(client: WhoopBleClient) {
        client.assembly.flushStandardHr()
    }
}
