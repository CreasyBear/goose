package com.noop.ble

import android.os.Looper
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import com.noop.ble.gatt.GattOps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/**
 * The real [WhoopBleClient] disconnect path (wo-reconnect-policy): drops are fed to the client's own
 * handleDisconnect and the delay of the reconnect it actually scheduled is measured on the looper clock,
 * with the attempt counter read beside it. Pins that the policy is wired in with the old delays.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ReconnectWiringTest {

    private fun client() = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())

    private fun field(c: WhoopBleClient, name: String) =
        BleTestAccess.getField<Any?>(c, name)

    private fun set(c: WhoopBleClient, name: String, v: Any?) =
        BleTestAccess.setField(c, name, v)

    private fun drop(c: WhoopBleClient) {
        BleTestAccess.invokeMethod(c, "handleDisconnect", arrayOf(Int::class.java), 8)
    }

    private fun attempts(c: WhoopBleClient) = field(c, "failedReconnectAttempts") as Int

    /** Delay in ms of the scheduled reconnect: the timer still pends 1 ms early and is gone at the delay. */
    private fun scheduledDelayMs(c: WhoopBleClient, expectedMs: Long): Long {
        assertNotNull("a reconnect is scheduled", field(c, "pendingReconnectRunnable"))
        ShadowLooper.idleMainLooper(expectedMs - 1, TimeUnit.MILLISECONDS)
        assertNotNull("not fired before $expectedMs ms", field(c, "pendingReconnectRunnable"))
        set(c, "autoReconnectPausedForBondLoop", true)   // the timer fires as a no-op instead of reconnecting
        ShadowLooper.idleMainLooper(1, TimeUnit.MILLISECONDS)
        assertNull("fired at $expectedMs ms", field(c, "pendingReconnectRunnable"))
        set(c, "autoReconnectPausedForBondLoop", false)
        return expectedMs
    }

    private val schedule = listOf(3_000L, 6_000L, 12_000L, 24_000L, 48_000L, 60_000L, 60_000L)

    @Test
    fun `known strap backs off 3 6 12 24 48 60 60 and counts each drop`() {
        val c = client()
        set(c, "lastDevice", BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:FF"))
        schedule.forEachIndexed { i, ms ->
            drop(c)
            assertEquals("attempt after drop ${i + 1}", i + 1, attempts(c))
            assertEquals(ms, scheduledDelayMs(c, ms))
        }
    }

    @Test
    fun `no known strap rescans on the same schedule and counts each drop`() {
        val c = client()
        set(c, "lastDevice", null)
        schedule.forEachIndexed { i, ms ->
            drop(c)
            assertEquals("attempt after drop ${i + 1}", i + 1, attempts(c))
            assertEquals(ms, scheduledDelayMs(c, ms))
        }
    }

    @Test
    fun `stale bond rescans at a fixed 3s and counts nothing`() {
        val c = client()
        set(c, "lastDevice", BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:FF"))
        repeat(4) {
            linkOpened(c)
            set(c, "bondedDirectAttempt", true)
            drop(c)
            assertEquals("stale drop does not count", 0, attempts(c))
            assertEquals(3_000L, scheduledDelayMs(c, 3_000L))
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun linkOpened(c: WhoopBleClient) {
        val state = field(c, "_state") as kotlinx.coroutines.flow.MutableStateFlow<LiveState>
        state.value = state.value.copy(connected = true)
    }

    /** Out of range or flat: every try ends without a link. The pairing is fine, and nobody is told to redo it. */
    @Test
    fun `a bonded strap whose link never opened backs off like any known strap`() {
        val c = client()
        set(c, "lastDevice", BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:FF"))
        schedule.forEachIndexed { i, ms ->
            set(c, "bondedDirectAttempt", true)
            drop(c)
            assertEquals(i + 1, attempts(c))
            assertEquals(ms, scheduledDelayMs(c, ms))
        }
        assertNull(c.state.value.reconnectGuide)
        assertTrue(c.exportLogLines().none { it.contains("stale OS bond") })
    }

    @Test
    fun `status 8 escalates to passive reconnect on second drop when not ACL-held`() {
        val c = client()
        set(c, "lastDevice", BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:FF"))

        drop(c)
        assertEquals(1, attempts(c))
        assertTrue(
            "first status=8 drop must use 1 fast direct attempt",
            c.exportLogLines().any { it.contains("reconnecting directly in 3s (attempt 1") },
        )
        assertEquals(3_000L, scheduledDelayMs(c, 3_000L))

        drop(c)
        assertEquals(2, attempts(c))
        assertTrue(
            "second status=8 drop must escalate straight to passive autoConnect",
            c.exportLogLines().any { it.contains("reconnecting passively in 6s (attempt 2") },
        )
        assertEquals(6_000L, scheduledDelayMs(c, 6_000L))
    }

    private fun stubOps(): GattOps = object : GattOps {
        override fun requestMtuCompat(mtu: Int) = true
        override fun readRemoteRssiCompat() = true
        override fun discoverServicesCompat() = true
        override fun requestConnectionPriorityCompat(priority: Int) = true
        override fun setPreferredPhyCompat(txPhy: Int, rxPhy: Int, phyOptions: Int) = Unit
        override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int) = true
        override fun writeDescriptorCompat(descriptor: BluetoothGattDescriptor, value: ByteArray) = true
        override fun readCharacteristicCompat(ch: BluetoothGattCharacteristic) = true
        override fun setCharacteristicNotificationCompat(ch: BluetoothGattCharacteristic, enable: Boolean) = true
    }

    private fun connectHealthyLink(
        c: WhoopBleClient,
        device: android.bluetooth.BluetoothDevice,
    ): Pair<BluetoothGatt, BluetoothGattCallback> {
        val callback = field(c, "gattCallback") as BluetoothGattCallback
        c.assembly.connectToDevice(device, autoConnect = false, alreadyAuthorised = true)
        val gatt = field(c, "gatt") as BluetoothGatt
        val svc = BluetoothGattService(WhoopBleClient.WHOOP5_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        org.robolectric.Shadows.shadowOf(gatt).addDiscoverableService(svc)
        gatt.discoverServices()
        callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        callback.onMtuChanged(gatt, 247, BluetoothGatt.GATT_SUCCESS)
        ShadowLooper.idleMainLooper(1_500L, TimeUnit.MILLISECONDS)
        callback.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS)
        c.assembly.cancelBondWatchdog()
        return gatt to callback
    }

    @Test
    fun `non-ACL-held link resets backoff only after 30s survival dwell`() {
        val c = WhoopBleClient(RuntimeEnvironment.getApplication(), gattOpsFactory = { stubOps() }, bleLooper = Looper.getMainLooper())
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:FF")
        set(c, "failedReconnectAttempts", 2)

        connectHealthyLink(c, device)

        // Before 30s survival dwell on a non-ACL-held link: backoff MUST still be held.
        assertEquals("non-ACL-held link must hold backoff before 30s dwell", 2, attempts(c))
        ShadowLooper.idleMainLooper(27_500L, TimeUnit.MILLISECONDS) // 1.5s + 27.5s = 29s total
        assertEquals("backoff must still be held at 29s", 2, attempts(c))

        // After 30s survival dwell: backoff resets cleanly to 0.
        ShadowLooper.idleMainLooper(1_000L, TimeUnit.MILLISECONDS) // 30s total
        assertEquals("backoff must reset after 30s survival dwell", 0, attempts(c))
    }

    @Test
    fun `short flap under 30s does not reset backoff on non-ACL-held link`() {
        val c = WhoopBleClient(RuntimeEnvironment.getApplication(), gattOpsFactory = { stubOps() }, bleLooper = Looper.getMainLooper())
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:FF")
        set(c, "failedReconnectAttempts", 1)

        val (gatt, callback) = connectHealthyLink(c, device)

        // Survives 15s (> PostBondTimeoutLoopDetector 8s window, < 30s dwell), then drops with status=8.
        ShadowLooper.idleMainLooper(13_500L, TimeUnit.MILLISECONDS)
        assertEquals(1, attempts(c))
        callback.onConnectionStateChange(gatt, 8, BluetoothProfile.STATE_DISCONNECTED)
        assertEquals("backoff must climb to 2 rather than resetting on short flap", 2, attempts(c))
        assertTrue(
            "short-flap drop must escalate straight to passive autoConnect",
            c.exportLogLines().any { it.contains("reconnecting passively in 6s (attempt 2") },
        )
    }

    @Test
    fun `ACL-held link resets backoff immediately on STATE_CONNECTED`() {
        val c = client()
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:FF")
        val callback = field(c, "gattCallback") as BluetoothGattCallback
        set(c, "failedReconnectAttempts", 2)
        set(c, "lastDisconnectWasAclHeld", true)

        c.assembly.connectToDevice(device, autoConnect = false, alreadyAuthorised = true)
        val gatt = field(c, "gatt") as BluetoothGatt
        callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)

        assertEquals("ACL-held link must reset backoff immediately on STATE_CONNECTED", 0, attempts(c))
    }
}
