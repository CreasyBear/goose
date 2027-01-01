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
import com.noop.prefs.NoopPrefs
import com.noop.protocol.CommandNames
import com.noop.protocol.CommandNumber
import com.noop.protocol.Crc
import com.noop.protocol.DeviceFamily
import com.noop.testcentre.TestCentre
import com.noop.testcentre.TestDomain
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
 * #2338: the read-only GET_ADVERTISING_NAME(141) probe and confirmed SET_ADVERTISING_NAME_5MG(140) rename gate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class AdvertisingNameProbeTest {
    private val clients = mutableListOf<WhoopBleClient>()

    @org.junit.After fun shutdown() = clients.forEach { it.shutdown() }

    /** WHOOP5 length includes the inner block and its four-byte trailer. */
    private fun whoop5Response(payload: ByteArray, seq: Int = 1): ByteArray {
        val head = ByteArray(13)
        val length = 5 + payload.size + 4
        head[0] = 0xAA.toByte()
        head[1] = 1
        head[2] = length.toByte()
        head[3] = (length ushr 8).toByte()
        val headerCrc = Crc.crc16Modbus(head, 0, 6)
        head[6] = (headerCrc and 0xFF).toByte()
        head[7] = ((headerCrc shr 8) and 0xFF).toByte()
        head[8] = 0x24 // COMMAND_RESPONSE (36)
        head[9] = (seq and 0xFF).toByte()
        head[10] = 141.toByte()
        head[11] = (seq and 0xFF).toByte()
        head[12] = 1
        val frame = head + payload + ByteArray(4)
        val bodyCrc = Crc.crc32(frame, 8, frame.size - 4)
        val off = frame.size - 4
        frame[off] = (bodyCrc and 0xFF).toByte()
        frame[off + 1] = ((bodyCrc shr 8) and 0xFF).toByte()
        frame[off + 2] = ((bodyCrc shr 16) and 0xFF).toByte()
        frame[off + 3] = ((bodyCrc shr 24) and 0xFF).toByte()
        return frame
    }

    private class CapturingGattOps(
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

    private fun newLinkClient(
        family: DeviceFamily,
        writes: MutableList<ByteArray>,
        settingWritesAllowed: Boolean,
        testCentreConnection: Boolean,
        connected: Boolean = true,
    ): Triple<WhoopBleClient, BluetoothGatt, BluetoothGattCharacteristic> {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        NoopPrefs.setStrapSettingWritesEnabled(ctx, settingWritesAllowed)
        val tc = TestCentre.from(ctx)
        if (testCentreConnection) tc.activate(TestDomain.CONNECTION) else tc.deactivate(TestDomain.CONNECTION)

        val client = WhoopBleClient(
            ctx,
            SyntheticStrapHistory.inMemoryWhoopRepository(),
            deviceId = "synthetic-adv-probe",
            bleLooper = Looper.getMainLooper(),
            writerAdmission = com.noop.ProcessWriterAdmission(),
        ).also { clients += it }
        client.assembly.commands.mgConfigSnapshotStore = MgConfigSnapshotStore(MgConfigSnapshotStore.InMemoryBacking())
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:99")
        shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
        client.assembly.connectToDevice(device, autoConnect = false, alreadyAuthorised = true)
        val gatt = checkNotNull(client.assembly.link.gatt)
        val callback = shadowOf(gatt).gattCallback
        val cccdUuid = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        lateinit var respChar: BluetoothGattCharacteristic
        if (family == DeviceFamily.WHOOP5) {
            val svc = BluetoothGattService(WHOOP5_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            svc.addCharacteristic(BluetoothGattCharacteristic(WHOOP5_CMD_WRITE_CHAR, BluetoothGattCharacteristic.PROPERTY_WRITE, 0))
            for (u in WHOOP5_NOTIFY_CHARS) {
                val ch = BluetoothGattCharacteristic(u, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
                ch.addDescriptor(BluetoothGattDescriptor(cccdUuid, 0))
                svc.addCharacteristic(ch)
                if (u == SyntheticStrap.WHOOP5_RESPONSE_CHAR) respChar = ch
            }
            shadowOf(gatt).addDiscoverableService(svc)
        } else {
            val svc = BluetoothGattService(WHOOP4_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            svc.addCharacteristic(BluetoothGattCharacteristic(CMD_WRITE_CHAR, BluetoothGattCharacteristic.PROPERTY_WRITE, 0))
            for (u in listOf(CMD_NOTIFY_CHAR, EVENT_NOTIFY_CHAR, DATA_NOTIFY_CHAR)) {
                val ch = BluetoothGattCharacteristic(u, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
                ch.addDescriptor(BluetoothGattDescriptor(cccdUuid, 0))
                svc.addCharacteristic(ch)
                if (u == CMD_NOTIFY_CHAR) respChar = ch
            }
            shadowOf(gatt).addDiscoverableService(svc)
        }
        client.assembly.link.gattOps = CapturingGattOps(gatt, callback, writes)
        if (connected) {
            callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
            // The stack reports an adequate connection MTU before the queued discovery can run.
            callback.onMtuChanged(gatt, GATT_MTU, BluetoothGatt.GATT_SUCCESS)
            ShadowLooper.idleMainLooper()
            assertEquals(family, client.assembly.link.connectedFamily)
            assertTrue(client.assembly.link.connectHandshakeDone)
            assertFalse(client.assembly.commands.writeInFlight)
            assertTrue(client.state.value.connected)
            assertTrue(client.state.value.bonded)
            assertTrue(client.state.value.encryptedBond)
            assertTrue(client.state.value.linkEstablished)
            writes.clear()
        }
        return Triple(client, gatt, respChar)
    }

    @Test fun decodesAPrintableNameFromTheFiveMgEnvelope() {
        val frame = whoop5Response("Whoop von Beispiel".toByteArray(Charsets.UTF_8))
        assertEquals("Whoop von Beispiel", advertisingNameFromWhoop5Response(frame))
    }

    @Test fun stripsNonPrintableBytesAndTrims() {
        // A NUL-terminated, space-padded name is the 4.0 payload shape; if the 5/MG echoes anything
        // similar the decode must not carry the padding into a device name.
        val frame = whoop5Response(byteArrayOf(0, 0) + "  WHOOP 4.0  ".toByteArray() + byteArrayOf(0))
        assertEquals("WHOOP 4.0", advertisingNameFromWhoop5Response(frame))
    }

    @Test fun aPayloadWithNoPrintableBytesIsNotAName() {
        // The answer to "the strap replied with something that is not a name". An empty string here
        // would read as "the strap says its name is blank", which this cannot support.
        assertNull(advertisingNameFromWhoop5Response(whoop5Response(byteArrayOf(0, 1, 2, 3))))
    }

    @Test fun aTooShortFrameIsNull() {
        assertNull(advertisingNameFromWhoop5Response(byteArrayOf()))
        assertNull(advertisingNameFromWhoop5Response(byteArrayOf(0xAA.toByte(), 2)))
        // Length pointing at or before the payload start carries nothing.
        assertNull(advertisingNameFromWhoop5Response(byteArrayOf(0xAA.toByte(), 13, 0) + ByteArray(20)))
    }

    /**
     * The decode must read the 5/MG envelope, NOT the 4.0 one. Reading a 5/MG frame with the 4.0 helper
     * does not fail, it returns four bytes of envelope dressed as payload, which is exactly the mistake
     * bhelm/noop#4 was. A frame whose envelope bytes are printable would decode differently under each.
     */
    @Test fun readsTheFiveMgOffsetNotTheFourPointZeroOne() {
        val frame = whoop5Response("NAME".toByteArray())
        // Bytes 9..12 are envelope on a 5/MG and would be payload under the 4.0 helper. Make them
        // printable so the two offsets cannot agree by accident.
        frame[9] = 'X'.code.toByte(); frame[10] = 'X'.code.toByte()
        frame[11] = 'X'.code.toByte(); frame[12] = 'X'.code.toByte()
        assertEquals("NAME", advertisingNameFromWhoop5Response(frame))
        assertEquals("XXXXNAME", frame.copyOfRange(9, frame.size - 4).toString(Charsets.UTF_8))
    }

    @Test fun theReadOpcodeIsKnownAndLabelled() {
        assertEquals(141, CommandNumber.GET_ADVERTISING_NAME.rawValue)
        assertEquals("GET_ADVERTISING_NAME(141)", CommandNames.label(141))
    }

    @Test fun theWriteIsAdmittedOnlyWhileAConfirmedRenameIsInFlight() {
        // Positive: after establishing the pre-write baseline via opcode 141, confirmed 5/MG rename with
        // user setting-write consent and Test Centre Connection active arms the one-shot WriteArmingGate
        // and emits SET_ADVERTISING_NAME_5MG(140) exactly once.
        val confirmedWrites = mutableListOf<ByteArray>()
        val (confirmedClient, confirmedGatt, confirmedResp) = newLinkClient(
            family = DeviceFamily.WHOOP5,
            writes = confirmedWrites,
            settingWritesAllowed = true,
            testCentreConnection = true,
        )
        confirmedClient.probeAdvertisingName()
        ShadowLooper.idleMainLooper()
        val baselineSeq = checkNotNull(confirmedClient.assembly.probes.advertisingNameProbeSeq)
        confirmedClient.assembly.decoder.gattCallback.onCharacteristicChanged(
            confirmedGatt,
            confirmedResp,
            whoop5Response("WHOOP 5.0".toByteArray(Charsets.UTF_8), seq = baselineSeq),
        )
        ShadowLooper.idleMainLooper()
        confirmedWrites.clear()

        confirmedClient.renameStrap("Goose 5MG")
        ShadowLooper.idleMainLooper()
        val renameFrames = confirmedWrites.filter {
            it.size > 10 && (it[10].toInt() and 0xFF) == CommandNumber.SET_ADVERTISING_NAME_5MG.rawValue
        }
        assertEquals(1, renameFrames.size)
        assertTrue(renameFrames.single().toString(Charsets.UTF_8).contains("Goose 5MG"))
        assertFalse("one-shot rename arm must be consumed after the write", confirmedClient.assembly.probes.advertisingNameWriteArmed)
        assertNull(confirmedClient.assembly.claimRenameArmForQueue())

        // A second unconfirmed direct send of opcode 140 on the same session is refused before transport.
        confirmedClient.send(CommandNumber.SET_ADVERTISING_NAME_5MG, byteArrayOf(0, 0) + "Rogue".toByteArray() + byteArrayOf(0))
        ShadowLooper.idleMainLooper()
        assertEquals(1, confirmedWrites.size)

        // Negative control: cancel/withhold setting-write confirmation with all else equal -> zero peripheral rename writes.
        val cancelledWrites = mutableListOf<ByteArray>()
        val (cancelledClient, cancelledGatt, cancelledResp) = newLinkClient(
            family = DeviceFamily.WHOOP5,
            writes = cancelledWrites,
            settingWritesAllowed = false,
            testCentreConnection = true,
        )
        cancelledClient.probeAdvertisingName()
        ShadowLooper.idleMainLooper()
        val cancelledSeq = checkNotNull(cancelledClient.assembly.probes.advertisingNameProbeSeq)
        cancelledClient.assembly.decoder.gattCallback.onCharacteristicChanged(
            cancelledGatt,
            cancelledResp,
            whoop5Response("WHOOP 5.0".toByteArray(Charsets.UTF_8), seq = cancelledSeq),
        )
        ShadowLooper.idleMainLooper()
        cancelledWrites.clear()

        cancelledClient.renameStrap("Goose 5MG")
        ShadowLooper.idleMainLooper()
        assertTrue(cancelledWrites.isEmpty())
    }

    @Test fun theProbeClearsTheRenameStatusAndIsFiveMgOnly() {
        // Positive: preload a previous synthetic rename status on a connected 5/MG link and run probeAdvertisingName()
        // through to its terminal reply. The prior renameStatus clears immediately while pending, then the new name publishes.
        val writes5Mg = mutableListOf<ByteArray>()
        val (client5Mg, gatt5Mg, resp5Mg) = newLinkClient(
            family = DeviceFamily.WHOOP5,
            writes = writes5Mg,
            settingWritesAllowed = false,
            testCentreConnection = false,
        )
        client5Mg.assembly.projection._state.value = client5Mg.state.value.copy(
            renameStatus = "Renamed — use Check current name to see whether it took",
        )
        client5Mg.probeAdvertisingName()
        ShadowLooper.idleMainLooper()
        assertNull("probe must clear stale renameStatus while pending", client5Mg.state.value.renameStatus)
        assertEquals(1, writes5Mg.count { it.size > 10 && (it[10].toInt() and 0xFF) == CommandNumber.GET_ADVERTISING_NAME.rawValue })
        val probeSeq = checkNotNull(client5Mg.assembly.probes.advertisingNameProbeSeq)
        client5Mg.assembly.decoder.gattCallback.onCharacteristicChanged(
            gatt5Mg,
            resp5Mg,
            whoop5Response("WHOOP 5.0".toByteArray(Charsets.UTF_8), seq = probeSeq),
        )
        ShadowLooper.idleMainLooper()
        assertTrue(client5Mg.advertisingNameProbe.value.orEmpty().contains("WHOOP 5.0"))

        // Negative control: switch only to an unsupported strap family (WHOOP 4.0).
        // The probe reports unavailable and emits zero peripheral writes.
        val writes4 = mutableListOf<ByteArray>()
        val (client4, _, _) = newLinkClient(
            family = DeviceFamily.WHOOP4,
            writes = writes4,
            settingWritesAllowed = false,
            testCentreConnection = false,
        )
        client4.probeAdvertisingName()
        ShadowLooper.idleMainLooper()
        assertTrue(writes4.isEmpty())
        assertTrue(client4.advertisingNameProbe.value.orEmpty().contains("WHOOP 5.0/MG only"))
    }

    @Test fun theHardwareLabWiresAdvertisingNameProbe() {
        // Exercise the hardware lab's advertising-name probe pipeline (`ble.probeAdvertisingName()`)
        // on a supported 5/MG link vs an unsupported family / offline link.
        val supportedWrites = mutableListOf<ByteArray>()
        val (supportedBle, supportedGatt, supportedResp) = newLinkClient(
            family = DeviceFamily.WHOOP5,
            writes = supportedWrites,
            settingWritesAllowed = false,
            testCentreConnection = true,
        )
        supportedBle.probeAdvertisingName()
        ShadowLooper.idleMainLooper()
        val seq = checkNotNull(supportedBle.assembly.probes.advertisingNameProbeSeq)
        supportedBle.assembly.decoder.gattCallback.onCharacteristicChanged(
            supportedGatt,
            supportedResp,
            whoop5Response("WHOOP MG".toByteArray(Charsets.UTF_8), seq = seq),
        )
        ShadowLooper.idleMainLooper()
        assertEquals(1, supportedWrites.count { it.size > 10 && (it[10].toInt() and 0xFF) == CommandNumber.GET_ADVERTISING_NAME.rawValue })
        assertTrue(supportedBle.advertisingNameProbe.value.orEmpty().contains("WHOOP MG"))

        // Negative control: unsupported family (WHOOP 4.0) refuses without peripheral traffic.
        val unsupportedWrites = mutableListOf<ByteArray>()
        val (unsupportedBle, _, _) = newLinkClient(
            family = DeviceFamily.WHOOP4,
            writes = unsupportedWrites,
            settingWritesAllowed = false,
            testCentreConnection = true,
        )
        unsupportedBle.probeAdvertisingName()
        ShadowLooper.idleMainLooper()
        assertTrue(unsupportedWrites.isEmpty())
        assertTrue(unsupportedBle.advertisingNameProbe.value.orEmpty().contains("WHOOP 5.0/MG only"))
    }

    @Test fun theHarvardSetKeepsItsOwnIdentity() {
        // 77 is the HARVARD set, WHOOP 4.0 only, and keeps its own name in the log.
        assertTrue(CommandNumber.entries.any { it.rawValue == 77 })
        assertEquals("SET_ADVERTISING_NAME_HARVARD(77)", CommandNames.label(77))
    }
}
