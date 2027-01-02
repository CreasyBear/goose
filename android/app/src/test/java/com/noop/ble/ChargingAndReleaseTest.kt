package com.noop.ble

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.os.Handler
import android.os.Looper
import com.noop.ble.gatt.GattOps
import com.noop.protocol.BatteryPackInfo
import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper

/**
 * Behavioral tests for charging-event edges, device-remove release, repeating 5/MG pack-info SoC events,
 * and family-specific keep-alive battery polling.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ChargingAndReleaseTest {
    private val clients = mutableListOf<WhoopBleClient>()

    @org.junit.After fun shutdown() = clients.forEach { it.shutdown() }

    // --- PR #568: charging-from-battery-event gate -----------------------------------------------------

    @Test fun liveBatteryEvent_appliesCharging() {
        assertTrue(shouldApplyChargingFromBatteryEvent(replayedOffload = false))
    }

    @Test fun replayedHistoricalBatteryEvent_doesNotApplyCharging() {
        assertFalse(shouldApplyChargingFromBatteryEvent(replayedOffload = true))
    }

    // --- H3 / #520: released LiveState -----------------------------------------------------------------

    @Test fun releasedState_dropsTheLinkAndClearsLiveReadouts() {
        val live = LiveState(
            connected = true, bonded = true, encryptedBond = true,
            rr = listOf(800, 810),
            charging = true, pairingHint = "still bonded to the official app",
            strapFirmware = "41.17.6.0", historyLayoutVersion = 25,
            scanning = true, statusNote = "Searching…",
        )
        val released = releasedLiveState(live)
        assertFalse(released.connected)
        assertFalse(released.bonded)
        assertFalse(released.encryptedBond)
        assertTrue(released.rr.isEmpty())
        assertNull(released.charging)
        assertNull(released.strapFirmware)
        assertNull(released.historyLayoutVersion)
        assertNull(released.pairingHint)
        assertFalse(released.scanning)
        assertNull(released.statusNote)
    }

    @Test fun releasedState_isIdempotentFromAnAlreadyDownState() {
        val down = LiveState()
        val released = releasedLiveState(down)
        assertFalse(released.connected)
        assertNull(released.charging)
    }

    private class RecordingGattOps(
        private val gatt: BluetoothGatt,
        private val callback: BluetoothGattCallback,
        val writes: MutableList<ByteArray>,
    ) : GattOps {
        private val handler = Handler(Looper.getMainLooper())

        override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Boolean {
            writes += value.copyOf()
            handler.post { callback.onCharacteristicWrite(gatt, ch, BluetoothGatt.GATT_SUCCESS) }
            return true
        }
        override fun writeDescriptorCompat(descriptor: BluetoothGattDescriptor, value: ByteArray): Boolean {
            handler.post { callback.onDescriptorWrite(gatt, descriptor, BluetoothGatt.GATT_SUCCESS) }
            return true
        }
        override fun readCharacteristicCompat(ch: BluetoothGattCharacteristic) = true
        override fun setCharacteristicNotificationCompat(ch: BluetoothGattCharacteristic, enable: Boolean) = true
        override fun requestMtuCompat(mtu: Int): Boolean =
            handler.post { callback.onMtuChanged(gatt, mtu, BluetoothGatt.GATT_SUCCESS) }
        override fun readRemoteRssiCompat(): Boolean =
            handler.post { callback.onReadRemoteRssi(gatt, -55, BluetoothGatt.GATT_SUCCESS) }
        override fun discoverServicesCompat(): Boolean {
            gatt.discoverServices()
            return handler.post { callback.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS) }
        }
        override fun requestConnectionPriorityCompat(priority: Int) = true
        override fun setPreferredPhyCompat(txPhy: Int, rxPhy: Int, phyOptions: Int) {}
    }

    private fun newConnectedClient(
        family: DeviceFamily,
        writes: MutableList<ByteArray>,
    ): Triple<WhoopBleClient, BluetoothGatt, BluetoothGattCharacteristic> {
        val ctx = RuntimeEnvironment.getApplication()
        val client = WhoopBleClient(
            ctx,
            SyntheticStrapHistory.inMemoryWhoopRepository(),
            deviceId = "synthetic-charging-$family",
            bleLooper = Looper.getMainLooper(),
            writerAdmission = com.noop.ProcessWriterAdmission(),
        ).also { clients += it }
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:11")
        shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
        client.assembly.connectToDevice(device, autoConnect = false, alreadyAuthorised = true)
        val gatt = checkNotNull(client.assembly.link.gatt)
        val callback = shadowOf(gatt).gattCallback
        val cccdUuid = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        lateinit var notifyChar: BluetoothGattCharacteristic
        if (family == DeviceFamily.WHOOP5) {
            val svc = BluetoothGattService(WHOOP5_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            svc.addCharacteristic(BluetoothGattCharacteristic(WHOOP5_CMD_WRITE_CHAR, BluetoothGattCharacteristic.PROPERTY_WRITE, 0))
            for (u in WHOOP5_NOTIFY_CHARS) {
                val ch = BluetoothGattCharacteristic(u, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
                ch.addDescriptor(BluetoothGattDescriptor(cccdUuid, 0))
                svc.addCharacteristic(ch)
                if (u == SyntheticStrap.WHOOP5_RESPONSE_CHAR) notifyChar = ch
            }
            shadowOf(gatt).addDiscoverableService(svc)
        } else {
            val svc = BluetoothGattService(WHOOP4_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            svc.addCharacteristic(BluetoothGattCharacteristic(CMD_WRITE_CHAR, BluetoothGattCharacteristic.PROPERTY_WRITE, 0))
            for (u in listOf(CMD_NOTIFY_CHAR, EVENT_NOTIFY_CHAR, DATA_NOTIFY_CHAR)) {
                val ch = BluetoothGattCharacteristic(u, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
                ch.addDescriptor(BluetoothGattDescriptor(cccdUuid, 0))
                svc.addCharacteristic(ch)
                if (u == EVENT_NOTIFY_CHAR) notifyChar = ch
            }
            shadowOf(gatt).addDiscoverableService(svc)
        }
        client.assembly.link.gattOps = RecordingGattOps(gatt, callback, writes)
        callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        callback.onMtuChanged(gatt, GATT_MTU, BluetoothGatt.GATT_SUCCESS)
        ShadowLooper.idleMainLooper()
        assertEquals(family, client.assembly.link.connectedFamily)
        assertTrue(client.assembly.link.connectHandshakeDone)
        assertFalse(client.assembly.commands.writeInFlight)
        assertTrue(client.state.value.connected)
        assertTrue(client.state.value.bonded)
        assertTrue(client.state.value.encryptedBond)
        assertTrue(client.state.value.linkEstablished)
        client.assembly.livePersistence.lastDataAtMs = client.assembly.diagnostics.diagnosticElapsedClock()
        client.assembly.livePersistence.lastLiveHrAtMs = client.assembly.diagnostics.diagnosticElapsedClock()
        if (family == DeviceFamily.WHOOP5) {
            callback.onCharacteristicChanged(gatt, notifyChar, whoop5ChargeEdgeFrame(22))
        } else {
            client.assembly.projection._state.value = client.state.value.copy(charging = false, packSocPct = null)
        }
        writes.clear()
        return Triple(client, gatt, notifyChar)
    }

    private fun whoop5PackInfoEventFrame(socTenths: Int): ByteArray {
        val record = ByteArray(25)
        record[0] = 1 // present = true
        for (i in 0 until 6) record[1 + i] = (0xA0 + i).toByte()
        "WBB5AP0000001".toByteArray(Charsets.US_ASCII).copyInto(record, 7)
        record[23] = (socTenths and 0xFF).toByte()
        record[24] = ((socTenths shr 8) and 0xFF).toByte()
        val payload = ByteArray(BatteryPackInfo.EVENT_RECORD_BASE) + record
        val header = byteArrayOf(
            48, 1, BatteryPackInfo.PACK_INFO_EVENT.toByte(), 0,
            0, 0, 0, 0,
        )
        return SyntheticStrap.sealInner(header + payload)
    }

    private fun whoop5ChargeEdgeFrame(eventCode: Int): ByteArray =
        SyntheticStrap.sealInner(byteArrayOf(48, 2, eventCode.toByte(), 0, 0, 0, 0, 0))

    @Test
    fun `the repeating pack-info event publishes SoC without touching the charging flag`() {
        val writes = mutableListOf<ByteArray>()
        val (client, gatt, notifyChar) = newConnectedClient(DeviceFamily.WHOOP5, writes)
        val callback = client.assembly.decoder.gattCallback
        assertEquals(false, client.state.value.charging)
        assertNull(client.state.value.packSocPct)

        // Positive: decode a repeating pack-info event (109) with 57.1% SoC and charging=false.
        // SoC updates to 57.1 while charging remains false.
        val packFrame = whoop5PackInfoEventFrame(socTenths = 571)
        callback.onCharacteristicChanged(gatt, notifyChar, packFrame)
        assertEquals(57.1, client.state.value.packSocPct!!, 0.001)
        assertEquals("pack-info event 109 must not clobber charging", false, client.state.value.charging)

        // Negative control: decode a charge-transition edge event (BATTERY_PACK_CONNECTED = 21, then REMOVED = 22).
        // The charging flag changes on the edge, proving the test detects charging mutations.
        callback.onCharacteristicChanged(gatt, notifyChar, whoop5ChargeEdgeFrame(21))
        assertEquals(true, client.state.value.charging)
        callback.onCharacteristicChanged(gatt, notifyChar, whoop5PackInfoEventFrame(socTenths = 569))
        assertEquals(56.9, client.state.value.packSocPct!!, 0.001)
        assertEquals(true, client.state.value.charging)

        callback.onCharacteristicChanged(gatt, notifyChar, whoop5ChargeEdgeFrame(22))
        assertEquals(false, client.state.value.charging)
        assertNull(client.state.value.packSocPct)
    }

    @Test
    fun `the 5MG keepalive does not poll a pack opcode the allowlist refuses`() {
        // Positive: advance keepAliveFire on a live WHOOP5 link at a battery-poll tick (`charging = true`, tick 3 -> 4).
        // Link stays connected and records zero refused GET_BATTERY_PACK_INFO(151) or GET_BATTERY_LEVEL(26) commands.
        val writes5Mg = mutableListOf<ByteArray>()
        val (client5Mg, gatt5Mg, notify5Mg) = newConnectedClient(DeviceFamily.WHOOP5, writes5Mg)
        client5Mg.assembly.decoder.gattCallback.onCharacteristicChanged(gatt5Mg, notify5Mg, whoop5ChargeEdgeFrame(21))
        assertEquals(true, client5Mg.state.value.charging)
        writes5Mg.clear()
        client5Mg.assembly.livePersistence.keepAliveTick = 3 // next tick = 4 (batteryPollDue when charging)
        client5Mg.assembly.keepAliveFire()
        ShadowLooper.idleMainLooper()
        assertEquals(4, client5Mg.assembly.livePersistence.keepAliveTick)
        assertTrue(client5Mg.state.value.connected)
        assertFalse(
            "5/MG keep-alive must not poll GET_BATTERY_PACK_INFO(151)",
            writes5Mg.any { it.size > 10 && (it[10].toInt() and 0xFF) == CommandNumber.GET_BATTERY_PACK_INFO.rawValue },
        )
        assertFalse(
            "5/MG keep-alive must not poll WHOOP4 GET_BATTERY_LEVEL(26)",
            writes5Mg.any { it.size > 10 && (it[10].toInt() and 0xFF) == CommandNumber.GET_BATTERY_LEVEL.rawValue },
        )

        // Negative control: exercise WHOOP4 (documented poll support) under the exact same keep-alive tick and charging state.
        // The write recorder observes the permitted GET_BATTERY_LEVEL(26) command frame.
        val writes4 = mutableListOf<ByteArray>()
        val (client4, _, _) = newConnectedClient(DeviceFamily.WHOOP4, writes4)
        client4.assembly.projection._state.value = client4.state.value.copy(charging = true)
        client4.assembly.livePersistence.keepAliveTick = 3
        client4.assembly.keepAliveFire()
        ShadowLooper.idleMainLooper()
        assertEquals(4, client4.assembly.livePersistence.keepAliveTick)
        assertTrue(
            "WHOOP4 keep-alive must emit permitted GET_BATTERY_LEVEL(26) poll",
            writes4.any { it.size > 6 && (it[6].toInt() and 0xFF) == CommandNumber.GET_BATTERY_LEVEL.rawValue },
        )
    }
}
