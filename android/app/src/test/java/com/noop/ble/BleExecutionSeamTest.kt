package com.noop.ble

import com.noop.ble.gatt.GattOps
import com.noop.ble.gatt.GattQueue

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.os.Looper
import com.noop.NoopApplication
import com.noop.TestBleApplication
import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import java.time.Duration
import java.util.Queue
import java.util.UUID

/**
 * RC-H4 Wave 1 execution-seam falsifier on a distinct paused [android.os.HandlerThread] looper.
 *
 * Proves:
 *  (a) zero Main repost loops: `reconcileRealtime`, `drainWriteQueue`, and `drainCccdQueue` execute
 *      on the distinct injected actor looper, never Android Main;
 *  (b) draining Android Main alone never issues a BLE write or descriptor write;
 *  (c) one delayed command at the boundary fires exactly once on the actor looper at the exact
 *      deadline (never on Main and never at deadline - 1 ms);
 *  (d) [SyntheticStrapGattOps] bound to the injected looper delivers callbacks on that actor looper;
 *  (e) [NoopApplication.bleExecutionLooper] remains on Main in W1 and [TestBleApplication] pins Main.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class BleExecutionSeamTest {

    private class LooperRecordingOps(
        var refuseWrites: Boolean = false,
    ) : GattOps {
        val writeLoopers = mutableListOf<Looper?>()
        val descriptorLoopers = mutableListOf<Looper?>()
        val mtuLoopers = mutableListOf<Looper?>()

        override fun writeCharacteristicCompat(
            ch: BluetoothGattCharacteristic,
            value: ByteArray,
            writeType: Int,
        ): Boolean {
            writeLoopers += Looper.myLooper()
            return !refuseWrites
        }

        override fun writeDescriptorCompat(
            descriptor: BluetoothGattDescriptor,
            value: ByteArray,
        ): Boolean {
            descriptorLoopers += Looper.myLooper()
            return true
        }

        override fun readCharacteristicCompat(ch: BluetoothGattCharacteristic): Boolean = true
        override fun setCharacteristicNotificationCompat(ch: BluetoothGattCharacteristic, enable: Boolean): Boolean = true
        override fun requestMtuCompat(mtu: Int): Boolean {
            mtuLoopers += Looper.myLooper()
            return true
        }
        override fun readRemoteRssiCompat(): Boolean = true
        override fun discoverServicesCompat(): Boolean = true
        override fun requestConnectionPriorityCompat(priority: Int): Boolean = true
        override fun setPreferredPhyCompat(txPhy: Int, rxPhy: Int, phyOptions: Int) = Unit
    }

    private fun field(client: WhoopBleClient, name: String) = BleTestAccess.fieldHandle(client, name)

    private fun attachReadyWhoop5Link(
        client: WhoopBleClient,
        ops: GattOps,
    ): Pair<BluetoothGatt, BluetoothGattCharacteristic> {
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:41")
        BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }.set(gatt, device)
        val cmd = BluetoothGattCharacteristic(
            SyntheticStrap.WHOOP5_CMD_CHAR,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            0,
        )
        field(client, "gatt").set(client, gatt)
        field(client, "gattOps").set(client, ops)
        field(client, "cmdCharacteristic").set(client, cmd)
        field(client, "connectedFamily").set(client, DeviceFamily.WHOOP5)
        field(client, "familyEstablished").set(client, true)
        field(client, "sessionStarted").set(client, true)
        field(client, "didBond").set(client, true)
        @Suppress("UNCHECKED_CAST")
        val state = field(client, "_state").get(client) as MutableStateFlow<LiveState>
        state.value = state.value.copy(connected = true, bonded = true, encryptedBond = true)
        return gatt to cmd
    }

    @Test
    fun distinctPausedActorLooper_zeroMainRepostLoopsAndMainDrainAloneIssuesZeroWrites() {
        BleTestLoop.distinct("ble-seam-actor-a").use { loop ->
            assertNotSame(Looper.getMainLooper(), loop.looper)

            val ops = LooperRecordingOps()
            val client = WhoopBleClient(
                RuntimeEnvironment.getApplication(),
                gattOpsFactory = { ops },
                bleLooper = loop.looper,
            )
            // Drain the constructor's initial actor post before setting up the link.
            loop.idle()

            val (gatt, cmd) = attachReadyWhoop5Link(client, ops)
            val callback = field(client, "gattCallback").get(client) as BluetoothGattCallback

            // 1) reconcileRealtime called from Main: draining Main alone must NOT issue any write.
            client.startRealtime()
            loop.idleMain()
            assertEquals("draining Main alone must not issue a BLE write", 0, ops.writeLoopers.size)

            // Draining the distinct actor looper runs reconcileRealtime + drainWriteQueue once on loop.looper.
            loop.idle()
            assertEquals(1, ops.writeLoopers.size)
            assertSame("reconcileRealtime/drainWriteQueue must execute on actor looper", loop.looper, ops.writeLoopers[0])
            assertNotSame(Looper.getMainLooper(), ops.writeLoopers[0])
            assertTrue("realtimeArmed must latch on actor looper without repost loop", field(client, "realtimeArmed").getBoolean(client))

            // Complete the realtime write so the GATT slot is free for CCCD drain.
            callback.onCharacteristicWrite(gatt, cmd, BluetoothGatt.GATT_SUCCESS)
            loop.idle()

            // 2) drainCccdQueue called from Main: draining Main alone must NOT issue descriptor write.
            val hrUuid = SyntheticStrap.HR_MEASUREMENT_CHAR
            val cccdUuid = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
            val hrChar = BluetoothGattCharacteristic(hrUuid, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
            val cccd = BluetoothGattDescriptor(cccdUuid, 0)
            hrChar.addDescriptor(cccd)
            val service = BluetoothGattService(UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb"), BluetoothGattService.SERVICE_TYPE_PRIMARY)
            service.addCharacteristic(hrChar)
            Shadows.shadowOf(gatt).addDiscoverableService(service)
            gatt.discoverServices()

            @Suppress("UNCHECKED_CAST")
            val cccdQueue = field(client, "cccdQueue").get(client) as Queue<BluetoothGattCharacteristic>
            cccdQueue.add(hrChar)
            client.assembly.drainCccdQueue(gatt)

            loop.idleMain()
            assertEquals("draining Main alone must not issue a CCCD write", 0, ops.descriptorLoopers.size)

            loop.idle()
            assertEquals(1, ops.descriptorLoopers.size)
            assertSame("drainCccdQueue must execute on actor looper", loop.looper, ops.descriptorLoopers[0])
            assertNotSame(Looper.getMainLooper(), ops.descriptorLoopers[0])

            callback.onDescriptorWrite(gatt, cccd, BluetoothGatt.GATT_SUCCESS)
            loop.idle()

            // 3) Direct send from Main exercises drainWriteQueue again without any repost loop.
            val accepted = client.send(CommandNumber.GET_CLOCK, byteArrayOf())
            assertTrue(accepted)
            loop.idleMain()
            assertEquals("draining Main alone must not drain enqueued write", 1, ops.writeLoopers.size)

            loop.idle()
            assertEquals(2, ops.writeLoopers.size)
            assertSame(loop.looper, ops.writeLoopers[1])

            client.disconnect()
            loop.drainActorThenMain()
        }
    }

    @Test
    fun distinctPausedActorLooper_delayedCommandAtBoundaryFiresOnceOnActorLooper() {
        BleTestLoop.distinct("ble-seam-actor-b").use { loop ->
            val ops = LooperRecordingOps(refuseWrites = true)
            val client = WhoopBleClient(
                RuntimeEnvironment.getApplication(),
                gattOpsFactory = { ops },
                bleLooper = loop.looper,
            )
            loop.idle()

            attachReadyWhoop5Link(client, ops)

            // Enqueue a confirmed write whose initial submission returns BUSY (refuseWrites = true),
            // scheduling the 12 ms delayed retry on the injected actor handler.
            client.assembly.enqueueWrite(PendingWrite(Framing.puffinCommandFrame(63, 1), true, null))

            // Main alone must not fire the initial write.
            loop.idleMain()
            assertEquals(0, ops.writeLoopers.size)

            // Actor idle runs the initial attempt (refused -> schedules 12 ms delayed BUSY retry).
            loop.idle()
            assertEquals(1, ops.writeLoopers.size)
            assertSame(loop.looper, ops.writeLoopers[0])

            // Allow the retry to succeed once the 12 ms boundary is crossed.
            ops.refuseWrites = false

            // Advancing Main alone by 11 ms (deadline - 1 ms) must not fire the actor's delayed retry.
            loop.idleMainFor(Duration.ofMillis(11))
            assertEquals("Main clock advance must not fire actor retry before boundary", 1, ops.writeLoopers.size)

            // Draining actor at deadline - 1 ms still must not fire.
            loop.idle()
            assertEquals("actor must not fire delayed retry at deadline - 1 ms", 1, ops.writeLoopers.size)

            // Crossing the exact 12 ms boundary fires the delayed retry exactly once on the actor looper.
            loop.idleFor(Duration.ofMillis(1))
            assertEquals("delayed boundary command must fire exactly once", 2, ops.writeLoopers.size)
            assertSame(loop.looper, ops.writeLoopers[1])
            assertNotSame(Looper.getMainLooper(), ops.writeLoopers[1])

            // Extra idle at same instant must not re-fire.
            loop.idle()
            assertEquals(2, ops.writeLoopers.size)

            client.disconnect()
            loop.drainActorThenMain()
        }
    }

    @Test
    fun distinctPausedActorLooper_mtuSettleBoundaryFiresOnceOnActorLooper() {
        BleTestLoop.distinct("ble-seam-actor-mtu").use { loop ->
            val ops = LooperRecordingOps()
            val client = WhoopBleClient(
                RuntimeEnvironment.getApplication(),
                gattOpsFactory = { ops },
                bleLooper = loop.looper,
            )
            loop.idle()

            val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:42")
            val callback = field(client, "gattCallback").get(client) as BluetoothGattCallback
            client.assembly.connectToDevice(device, false, true)
            // connectToDevice marshals openGatt onto the actor looper: Main drain alone leaves gatt null.
            loop.idleMain()
            assertEquals(null, field(client, "gatt").get(client))
            loop.idle()
            val gatt = field(client, "gatt").get(client) as BluetoothGatt

            callback.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
            loop.idleMain()
            assertEquals(0, ops.mtuLoopers.size)

            // Actor runs onConnectionStateChange and schedules MTU_SETTLE_MS (1500 ms).
            loop.idle()
            assertEquals(0, ops.mtuLoopers.size)

            loop.idleFor(Duration.ofMillis(GattQueue.MTU_SETTLE_MS - 1))
            assertEquals("MTU request must not fire at boundary - 1 ms", 0, ops.mtuLoopers.size)

            loop.idleFor(Duration.ofMillis(1))
            assertEquals("MTU request must fire once at exact boundary", 1, ops.mtuLoopers.size)
            assertSame(loop.looper, ops.mtuLoopers[0])

            client.disconnect()
            loop.drainActorThenMain()
        }
    }

    @Test
    fun syntheticStrapGattOps_boundToInjectedLooperDeliversOnActorLooperOnly() {
        BleTestLoop.distinct("ble-seam-synthetic").use { loop ->
            val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
            val observedMtuLoopers = mutableListOf<Looper?>()
            val callback = object : BluetoothGattCallback() {
                override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                    observedMtuLoopers += Looper.myLooper()
                }
            }
            val ops = SyntheticStrapGattOps(
                strap = SyntheticStrap(),
                gatt = gatt,
                callback = callback,
                characteristics = emptyMap(),
                looper = loop.looper,
            )
            try {
                loop.idleMain()
                assertEquals("draining Main alone must not deliver SyntheticStrapGattOps callback", 0, observedMtuLoopers.size)

                loop.idle()
                assertEquals(1, observedMtuLoopers.size)
                assertSame(loop.looper, observedMtuLoopers[0])
            } finally {
                ops.stop()
            }
        }
    }

    @Test
    fun applicationSeam_staysOnMainInWave1AndTestBleApplicationOverridesToMain() {
        // RC-H4 Wave 3: production NoopApplication now owns a dedicated HandlerThread("goose-ble-gatt")
        // while TestBleApplication retains its Main-looper override for legacy UI tests.
        // Method name preserved verbatim for 632-ID Wave 1 baseline continuity.
        val prodApp = NoopApplication()
        try {
            val prodLooper = prodApp.bleExecutionLooper()
            assertNotSame(Looper.getMainLooper(), prodLooper)
            assertEquals("goose-ble-gatt", prodLooper.thread.name)
            assertSame("Repeated bleExecutionLooper() calls return the single process looper", prodLooper, prodApp.bleExecutionLooper())
        } finally {
            val t = Thread { prodApp.disposeBleExecutionOwner() }
            t.start()
            t.join(2_000)
        }

        val testApp = TestBleApplication()
        assertSame(Looper.getMainLooper(), testApp.bleExecutionLooper())
    }
}
