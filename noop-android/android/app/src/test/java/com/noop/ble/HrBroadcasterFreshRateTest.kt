package com.noop.ble

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothStatusCodes
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.noop.NoopApplication
import com.noop.TestBleApplication
import com.noop.core.CoreRecord
import com.noop.protocol.DeviceFamily
import com.noop.ui.AppViewModel
import com.noop.ui.ViewModelStoreRule
import kotlinx.coroutines.flow.update
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBluetoothGattServer
import org.robolectric.shadows.ShadowLooper
import java.util.UUID

/** Android's side of the broadcast: it keeps what goes out to each device. */
@Implements(BluetoothGattServer::class)
class RecordingGattServer : ShadowBluetoothGattServer() {
    /** The address of the device and the heart rate it was sent. */
    val sent = mutableListOf<Pair<String, Int>>()

    @Implementation
    fun notifyCharacteristicChanged(
        device: BluetoothDevice, characteristic: BluetoothGattCharacteristic, confirm: Boolean, value: ByteArray,
    ): Int {
        sent += device.address to (value[1].toInt() and 0xFF)
        return BluetoothStatusCodes.SUCCESS
    }
}

private const val FIRST = "AA:BB:CC:DD:EE:01"
private const val SECOND = "AA:BB:CC:DD:EE:02"

private fun radioOn() = shadowOf(BluetoothAdapter.getDefaultAdapter()).setState(BluetoothAdapter.STATE_ON)

private fun serverOf(broadcaster: HrBroadcaster): RecordingGattServer {
    val server = HrBroadcaster::class.java.getDeclaredField("gattServer").apply { isAccessible = true }.get(broadcaster)
    return Shadow.extract(checkNotNull(server) { "the broadcast did not start: ${broadcaster.statusNote.value}" })
}

/** The device at [address] asks for the heart rate, as a treadmill does. */
private fun RecordingGattServer.subscribe(address: String) {
    val switch = BluetoothGattDescriptor(
        UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"), BluetoothGattDescriptor.PERMISSION_WRITE,
    )
    gattServerCallback.onDescriptorWriteRequest(
        BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address), 1, switch, false, true, 0,
        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE,
    )
    ShadowLooper.idleMainLooper()
}

/** The broadcaster hands on a heart rate only while it is live. A device cannot see how old the number is. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class, shadows = [RecordingGattServer::class])
@LooperMode(LooperMode.Mode.PAUSED)
class HrBroadcasterFreshRateTest {
    private val core = LiveCoreStandIn()
    private lateinit var client: WhoopBleClient
    private lateinit var broadcaster: HrBroadcaster

    @Before fun start() {
        radioOn()
        CoreRecord.callSeam = core::answer
        client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        BleTestAccess.setField(client, "connectedFamily", DeviceFamily.WHOOP5)
        broadcaster = HrBroadcaster(RuntimeEnvironment.getApplication(), freshBpm = client::liveBpm)
        broadcaster.start()
    }

    @After fun stop() {
        broadcaster.stop()
        CoreRecord.callSeam = null
    }

    /** A reading of the strap's heart-rate service: 60 bpm and one beat. */
    private fun reading() = BleTestAccess.invokeMethod(
        client, "parseStandardHr", arrayOf(ByteArray::class.java, Long::class.javaPrimitiveType!!),
        byteArrayOf(0x10, 0x3C, 0xB0.toByte(), 0x04), 1_750_000_000_997L,
    )

    @Test fun aDeviceThatSubscribesAfterTheReadingsStoppedIsSentNothing() {
        val server = serverOf(broadcaster)
        reading()
        server.subscribe(FIRST)
        assertEquals("while readings come, a new device has the number at once", listOf(FIRST to 60), server.sent)

        core.live = false
        server.subscribe(SECOND)
        assertEquals("nothing more goes out", listOf(FIRST to 60), server.sent)

        core.live = true
        reading()
        server.subscribe(SECOND)
        assertEquals("the next reading is live again", listOf(FIRST to 60, SECOND to 60), server.sent)
    }
}

/** The same with the app's own broadcaster, as [AppViewModel] joins it to the strap. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestBleApplication::class, shadows = [RecordingGattServer::class])
class AppHrBroadcastTest {
    @get:Rule val viewModels = ViewModelStoreRule()

    @After fun clear() { CoreRecord.callSeam = null }

    @Test fun neitherANewDeviceNorOneThatIsThereIsSentAnOldRate() {
        radioOn()
        val core = LiveCoreStandIn()
        CoreRecord.callSeam = core::answer
        val app = RuntimeEnvironment.getApplication() as NoopApplication
        val vm = ViewModelProvider(
            viewModels.newStore(),
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
            },
        )[AppViewModel::class.java]
        vm.setHrBroadcast(true)
        val server = serverOf(vm.broadcaster)
        server.subscribe(FIRST)
        for (n in 1..2) {
            vm.ble.assembly.publishExternalLiveHr(62, emptyList())
            waitUntil("reading $n goes out") { server.sent.size >= n }
        }
        assertEquals("a steady heart is sent with each reading", listOf(FIRST to 62, FIRST to 62), server.sent.toList())

        core.live = false
        server.sent.clear()
        server.subscribe(SECOND)
        // Anything else changes in the state: that is no new heart rate.
        vm.ble.assembly.projection._state.update { it.copy(batteryPct = 51.0) }
        // And a reading that was old by the time the core was asked.
        vm.ble.assembly.publishExternalLiveHr(62, emptyList())
        letItSettle()
        assertEquals(emptyList<Pair<String, Int>>(), server.sent.toList())
        vm.setHrBroadcast(false)
    }
}
