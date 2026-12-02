package com.noop.ble

import com.noop.ble.gatt.GattOps

import android.os.Looper
import android.app.Application
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import com.noop.prefs.NoopPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import java.util.UUID

/**
 * Persistent setting writes (SET_DEVICE_CONFIG 119, SET_CONFIG 120, rename 77 and 140) are off in a fresh install.
 * A fake GATT transport sees none of them on a synthetic connect handshake (even with the Broadcast HR opt-in stored)
 * or from the explicit actions while the setting is off; with the owner's setting on, an explicit rename writes its frame.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class StrapSettingWritesGateTest {

    private class CapturingOps(val writes: MutableList<ByteArray>, val gatt: BluetoothGatt,
        val callback: android.bluetooth.BluetoothGattCallback) : GattOps {
        private val main = android.os.Handler(android.os.Looper.getMainLooper())
        override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Boolean {
            writes += value.copyOf()
            main.post { callback.onCharacteristicWrite(gatt, ch, BluetoothGatt.GATT_SUCCESS) }
            return true
        }
        override fun writeDescriptorCompat(descriptor: BluetoothGattDescriptor, value: ByteArray) = true
        override fun readCharacteristicCompat(ch: BluetoothGattCharacteristic) = true
        override fun setCharacteristicNotificationCompat(ch: BluetoothGattCharacteristic, enable: Boolean) = true
        override fun requestMtuCompat(mtu: Int) = true
        override fun readRemoteRssiCompat() = main.post { callback.onReadRemoteRssi(gatt, -55, BluetoothGatt.GATT_SUCCESS) }
        override fun discoverServicesCompat() = true
        override fun requestConnectionPriorityCompat(priority: Int) = true
        override fun setPreferredPhyCompat(txPhy: Int, rxPhy: Int, phyOptions: Int) {}
    }

    private fun set(client: WhoopBleClient, name: String, value: Any?) {
        BleTestAccess.setField(client, name, value)
    }

    private fun field(c: WhoopBleClient, name: String): Any? =
        BleTestAccess.getField<Any?>(c, name)

    private fun client(family: DeviceFamily, writes: MutableList<ByteArray>): WhoopBleClient {
        val c = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        val device = android.bluetooth.BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:11")
        BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }.set(gatt, device)
        set(c, "gatt", gatt)
        set(c, "gattOps", CapturingOps(writes, gatt, field(c, "gattCallback") as android.bluetooth.BluetoothGattCallback))
        set(c, "cmdCharacteristic", BluetoothGattCharacteristic(UUID.randomUUID(), 0, 0))
        set(c, "connectedFamily", family)
        return c
    }

    private fun drain() {
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
    }

    private fun count(writes: List<ByteArray>, family: DeviceFamily, cmd: CommandNumber): Int {
        val idx = if (family == DeviceFamily.WHOOP5) 10 else 6
        return writes.count { it.size > idx && (it[idx].toInt() and 0xFF) == cmd.rawValue }
    }

    private val persistent = listOf(
        CommandNumber.SET_DEVICE_CONFIG, CommandNumber.SET_CONFIG,
        CommandNumber.SET_ADVERTISING_NAME, CommandNumber.SET_ADVERTISING_NAME_5MG,
    )

    private fun total(writes: List<ByteArray>, family: DeviceFamily) = persistent.sumOf { count(writes, family, it) }

    /**
     * Put the client where every connect-time write would actually go out: connected, bonded and encrypted, a stored
     * Broadcast HR opt-in, and a pending sharing-OFF wish for this device. Then run the handshake and the backfill
     * kick, and let the handler's delayed work run.
     */
    private fun connect(c: WhoopBleClient) {
        val ctx = RuntimeEnvironment.getApplication()
        PuffinExperiment.from(ctx).broadcastHr = true
        NoopPrefs.of(ctx).edit().putString("ble.sharingPendingOffDeviceId", field(c, "deviceId") as String).commit()
        @Suppress("UNCHECKED_CAST")
        val state = field(c, "_state") as kotlinx.coroutines.flow.MutableStateFlow<LiveState>
        state.value = state.value.copy(connected = true, bonded = true, encryptedBond = true)
        val handshake = { c: WhoopBleClient -> c.assembly.runConnectHandshake() }
        val backfill = { c: WhoopBleClient -> c.assembly.beginBackfill() }
        handshake.invoke(c)
        set(c, "connectHandshakeDone", true)
        set(c, "backfilling", false)
        backfill.invoke(c)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(30))
        drain()
    }

    /** Frames the owner did not ask for on connect: the four persistent writes and the Broadcast HR toggle (14). */
    private fun connectWrites(writes: List<ByteArray>, family: DeviceFamily) =
        total(writes, family) + count(writes, family, CommandNumber.TOGGLE_GENERIC_HR_PROFILE)

    @Test
    fun freshInstallWritesNoPersistentSettingAndOwnerActionWritesRename() {
        val ctx = RuntimeEnvironment.getApplication()
        for (family in DeviceFamily.entries) {
            NoopPrefs.of(ctx).edit().clear().commit()
            assertFalse(NoopPrefs.strapSettingWritesEnabled(ctx))
            // A stored Broadcast HR opt-in used to re-write the device config on every connect.
            PuffinExperiment.from(ctx).broadcastHr = true
            val writes = mutableListOf<ByteArray>()
            val c = client(family, writes)

            connect(c)
            assertEquals("setting writes on connect, $family", 0, connectWrites(writes, family))

            for (cmd in persistent) c.send(cmd, byteArrayOf(0, 0, 0x41, 0), withResponse = true)
            drain()
            assertEquals("direct persistent writes by default, $family", 0, total(writes, family))

            NoopPrefs.setStrapSettingWritesEnabled(ctx, true)
            connect(c)
            assertEquals("setting writes on connect with the setting on, $family", 0, connectWrites(writes, family))

            val rename = if (family == DeviceFamily.WHOOP5) CommandNumber.SET_ADVERTISING_NAME_5MG else CommandNumber.SET_ADVERTISING_NAME
            if (family == DeviceFamily.WHOOP4) {
                @Suppress("UNCHECKED_CAST")
                val state = field(c, "_state") as kotlinx.coroutines.flow.MutableStateFlow<LiveState>
                state.value = state.value.copy(connected = true, bonded = true)
                c.renameStrap("synthetic")
                drain()
                assertEquals("rename through the explicit action, $family", 1, count(writes, family, rename))
            }
            c.send(rename, byteArrayOf(0, 0, 0x41, 0), withResponse = true)
            drain()
            assertEquals("setting on admits the write, $family", if (family == DeviceFamily.WHOOP4) 2 else 0, count(writes, family, rename))

            NoopPrefs.setStrapSettingWritesEnabled(ctx, false)
            val before = total(writes, family)
            c.send(CommandNumber.SET_DEVICE_CONFIG, byteArrayOf(0, 0, 0x41, 0), withResponse = true)
            drain()
            assertEquals("after turning it off, $family", before, total(writes, family))
        }
    }
}
