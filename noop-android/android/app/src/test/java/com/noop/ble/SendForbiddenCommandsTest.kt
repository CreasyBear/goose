package com.noop.ble

import com.noop.ble.gatt.GattOps

import android.os.Looper
import android.app.Application
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import com.noop.protocol.CommandNumber
import com.noop.protocol.CommandSendPolicy
import com.noop.protocol.DeviceFamily
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import java.util.UUID

/**
 * A fake GATT transport captures every write `send()` produces. Every command the app can name is sent on both
 * device families with permissive opt-ins absent; no captured frame may carry a forbidden opcode, and the
 * capture itself is proven live by at least one permitted write per family.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class SendForbiddenCommandsTest {

    private class CapturingOps(val writes: MutableList<ByteArray>) : GattOps {
        override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Boolean {
            writes += value.copyOf()
            return true
        }
        override fun writeDescriptorCompat(descriptor: BluetoothGattDescriptor, value: ByteArray) = true
        override fun readCharacteristicCompat(ch: BluetoothGattCharacteristic) = true
        override fun setCharacteristicNotificationCompat(ch: BluetoothGattCharacteristic, enable: Boolean) = true
        override fun requestMtuCompat(mtu: Int) = true
        override fun readRemoteRssiCompat() = true
        override fun discoverServicesCompat() = true
        override fun requestConnectionPriorityCompat(priority: Int) = true
        override fun setPreferredPhyCompat(txPhy: Int, rxPhy: Int, phyOptions: Int) {}
    }

    private fun set(client: WhoopBleClient, name: String, value: Any?) {
        BleTestAccess.setField(client, name, value)
    }

    private fun writesFor(family: DeviceFamily): List<ByteArray> {
        val writes = mutableListOf<ByteArray>()
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        set(client, "gatt", Shadow.newInstanceOf(BluetoothGatt::class.java))
        set(client, "gattOps", CapturingOps(writes))
        set(client, "cmdCharacteristic", BluetoothGattCharacteristic(UUID.randomUUID(), 0, 0))
        set(client, "connectedFamily", family)
        for (cmd in CommandNumber.entries) {
            client.send(cmd, byteArrayOf(0), withResponse = true)
            // One write is in flight at a time; free the slot as the stack's write callback would.
            set(client, "writeInFlight", false)
        }
        return writes
    }

    private fun opcode(frame: ByteArray, family: DeviceFamily): Int =
        frame[if (family == DeviceFamily.WHOOP5) 10 else 6].toInt() and 0xFF

    @Test
    fun noForbiddenOpcodeReachesTheTransportOnAnyFamily() {
        for (family in DeviceFamily.entries) {
            val writes = writesFor(family)
            assertTrue("capture saw no write on $family", writes.isNotEmpty())
            for (frame in writes) {
                val op = opcode(frame, family)
                assertFalse("forbidden opcode $op written on $family", CommandSendPolicy.isForbidden(op))
            }
        }
    }
}
