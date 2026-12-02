package com.noop.ble

import com.noop.ble.gatt.GattOps

import android.os.Looper
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/** A with-response write whose ATT completion never arrives (63, 11, 98) must not stall the queue. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class WriteWatchdogTest {

    private class Rig(withheld: Set<Int>) {
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        val gatt: BluetoothGatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        val cmd = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_CMD_CHAR, BluetoothGattCharacteristic.PROPERTY_WRITE, 0)
        val resp = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_RESPONSE_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        val callback: BluetoothGattCallback
        val ops: SyntheticStrapGattOps

        init {
            BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }
                .set(gatt, BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:FF"))
            callback = field("gattCallback") as BluetoothGattCallback
            ops = SyntheticStrapGattOps(SyntheticStrap(bondRefused = false, withheldResponses = withheld), gatt, callback, listOf(cmd, resp).associateBy { it.uuid })
            set("gatt", gatt); set("gattOps", ops); set("cmdCharacteristic", cmd)
            set("connectedFamily", DeviceFamily.WHOOP5); set("sessionStarted", true)
            set("didBond", true)
        }

        fun field(n: String): Any? = BleTestAccess.getField(client, n)
        fun set(n: String, v: Any?) = BleTestAccess.setField(client, n, v)

        fun enqueue(opcode: Int, seq: Int) {
            val frame = Framing.puffinCommandFrame(opcode, seq)
            client.assembly.enqueueWrite(PendingWrite(frame, true, null))
        }

        fun replace(): SyntheticStrapGattOps {
            val oldGeneration = field("connectGeneration") as Int
            client.assembly.connectToDevice(gatt.device, false, true)
            val fresh = field("gatt") as BluetoothGatt
            org.junit.Assert.assertNotSame(gatt, fresh)
            val nextOps = SyntheticStrapGattOps(SyntheticStrap(bondRefused = false), fresh, callback,
                listOf(cmd, resp).associateBy { it.uuid })
            set("gattOps", nextOps)
            callback.onConnectionStateChange(fresh, BluetoothGatt.GATT_SUCCESS, android.bluetooth.BluetoothProfile.STATE_CONNECTED)
            assertEquals(oldGeneration + 1, field("connectGeneration"))
            ShadowLooper.idleMainLooper()
            set("cmdCharacteristic", cmd)
            set("connectedFamily", DeviceFamily.WHOOP5)
            set("didBond", true)
            set("sessionStarted", true)
            return nextOps
        }

        fun opcodes() = ops.writes.map { it[10].toInt() and 0xFF }
    }

    @Test
    fun `a withheld response for 63, 11 and 98 releases the next queued write within the bound, in order, once each`() {
        for (withheld in listOf(63, 11, 98)) {
            val rig = Rig(setOf(withheld))
            val others = listOf(63, 11, 98).filter { it != withheld }
            rig.enqueue(withheld, 1); rig.enqueue(others[0], 2); rig.enqueue(others[1], 3)
            ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
            assertEquals("held until the watchdog bound for $withheld", listOf(withheld), rig.opcodes())
            ShadowLooper.idleMainLooper(WhoopBleClient.WRITE_RESPONSE_WATCHDOG_MS + 100, TimeUnit.MILLISECONDS)
            assertEquals("retired handle", null, rig.field("gatt"))
            assertEquals(listOf(withheld), rig.opcodes())
            val nextOps = rig.replace()
            rig.callback.onCharacteristicWrite(rig.gatt, rig.cmd, BluetoothGatt.GATT_SUCCESS)
            rig.enqueue(others[0], 2)
            rig.enqueue(others[1], 3)
            ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
            assertEquals(listOf(withheld), rig.opcodes())
            assertEquals(others, nextOps.writes.map { it[10].toInt() and 0xff })
            assertEquals(3, (rig.ops.writes + nextOps.writes).map { it.toList() }.toSet().size)
        }
    }

    @Test
    fun `a late completion after the release sends no duplicate and keeps order`() {
        val rig = Rig(setOf(63))
        rig.enqueue(63, 1); rig.enqueue(11, 2)
        ShadowLooper.idleMainLooper(WhoopBleClient.WRITE_RESPONSE_WATCHDOG_MS + 100, TimeUnit.MILLISECONDS)
        assertEquals(null, rig.field("gatt"))
        val fresh = rig.replace()
        rig.enqueue(11, 2)
        rig.callback.onCharacteristicWrite(rig.gatt, rig.cmd, BluetoothGatt.GATT_SUCCESS)
        rig.enqueue(98, 3)
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
        assertEquals(listOf(63), rig.opcodes())
        assertEquals(listOf(11, 98), fresh.writes.map { it[10].toInt() and 0xff })
    }

    /** Android's GATT: one outstanding with-response op; a second write is refused (BUSY) until its completion. */
    private class BusyGattOps(
        private val gatt: BluetoothGatt,
        private val callback: BluetoothGattCallback,
        private val callbackLagMs: Long = 0L,
        private val delayMs: (Int) -> Long,
    ) : GattOps {
        private val handler = android.os.Handler(android.os.Looper.getMainLooper())
        var outstanding = false
        var refusals = 0
        val accepted = mutableListOf<ByteArray>()

        override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Boolean {
            if (outstanding) { refusals++; return false }
            outstanding = true
            accepted += value.copyOf()
            val d = delayMs(value[10].toInt() and 0xFF)
            handler.postDelayed({ outstanding = false }, d)
            handler.postDelayed({ callback.onCharacteristicWrite(gatt, ch, BluetoothGatt.GATT_SUCCESS) }, d + callbackLagMs)
            return true
        }

        override fun writeDescriptorCompat(descriptor: android.bluetooth.BluetoothGattDescriptor, value: ByteArray) = true
        override fun readCharacteristicCompat(ch: BluetoothGattCharacteristic) = true
        override fun setCharacteristicNotificationCompat(ch: BluetoothGattCharacteristic, enable: Boolean) = true
        override fun requestMtuCompat(mtu: Int) = true
        override fun readRemoteRssiCompat() = true
        override fun discoverServicesCompat() = true
        override fun requestConnectionPriorityCompat(priority: Int) = true
        override fun setPreferredPhyCompat(txPhy: Int, rxPhy: Int, phyOptions: Int) {}
    }

    @Test
    fun `a response delayed past the bound and the retry budget still gets every queued frame written once, in order`() {
        for (delay in listOf(3500L, 4000L, 10_000L)) {
            val rig = Rig(emptySet())
            val busy = BusyGattOps(rig.gatt, rig.callback) { if (it == 63) delay else 10L }
            rig.set("gattOps", busy)
            rig.enqueue(63, 1); rig.enqueue(11, 2); rig.enqueue(98, 3)
            ShadowLooper.idleMainLooper(delay + 5_000, TimeUnit.MILLISECONDS)
            assertEquals("delay $delay", listOf(63, 11, 98), busy.accepted.map { it[10].toInt() and 0xFF })
        }
    }

    @Test
    fun `a late callback after the stack freed up is not taken as the next frame's completion`() {
        val rig = Rig(emptySet())
        val busy = BusyGattOps(rig.gatt, rig.callback, callbackLagMs = 100L) { if (it == 63 || it == 11) 4000L else 10L }
        rig.set("gattOps", busy)
        rig.enqueue(63, 1); rig.enqueue(11, 2); rig.enqueue(98, 3)
        ShadowLooper.idleMainLooper(20_000, TimeUnit.MILLISECONDS)
        assertEquals(listOf(63, 11, 98), busy.accepted.map { it[10].toInt() and 0xFF })
    }

    @Test
    fun `a released write that finishes just before the bound does not eat the next frame`() {
        for (second in listOf(4000L, 1500L)) {
            val rig = Rig(emptySet())
            val busy = BusyGattOps(rig.gatt, rig.callback, callbackLagMs = 100L) { if (it == 63) 2950L else if (it == 11) second else 10L }
            rig.set("gattOps", busy)
            rig.enqueue(63, 1); rig.enqueue(11, 2); rig.enqueue(98, 3)
            ShadowLooper.idleMainLooper(20_000, TimeUnit.MILLISECONDS)
            assertEquals("11 takes $second", listOf(63, 11, 98), busy.accepted.map { it[10].toInt() and 0xFF })
        }
    }
}
