package com.noop.ble

import com.noop.ble.link.LinkInput

import com.noop.ble.gatt.GattOps

import android.os.Looper
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import com.noop.ble.ledger.ArmStream
import com.noop.ble.ledger.ArmedIntervals
import com.noop.ble.ledger.InMemoryFirmwareCapabilityStore
import com.noop.ble.ledger.InMemoryLinkLedger
import com.noop.ble.ledger.LinkIdentity
import com.noop.ble.ledger.LinkLedgerExport
import com.noop.ble.ledger.LinkLedgerRecord
import com.noop.ble.ledger.LinkLedgerRedactor
import com.noop.ble.ledger.LinkLedgerStore
import com.noop.ble.ledger.SleepWindow
import com.noop.ble.ledger.SqliteFirmwareCapabilityStore
import com.noop.ble.ledger.SqliteLinkLedger
import com.noop.ble.ledger.StreamArm
import com.noop.ble.ledger.StreamArmLog
import com.noop.protocol.CommandNumber
import com.noop.protocol.CommandSendPolicy
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Reassembler
import com.noop.stability.DbMaintenanceResult
import com.noop.prefs.NoopPrefs
import org.junit.Assert.assertArrayEquals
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
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLooper
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * End-to-end Robolectric verification of `#104` selective stream re-arm & post-arm packet rate
 * recording and `#105` realtime-armed intervals beside sleep through the real [WhoopBleClient],
 * [SyntheticStrap], and [SqliteLinkLedger] (`L01`–`L07`, `L09`–`L10`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class ReArmRecordClientTest {

    private val addrA = "AA:BB:CC:DD:EE:FF"
    private val epoch = 1_800_000_000_000L
    private val cccdUuid = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private val whoop5ServiceUuid = UUID.fromString("fd4b0001-cce1-4033-93ce-002d5875f58a")
    private val whoop4CmdUuid = UUID.fromString("61080002-8d6d-82b8-614a-1c8cb0f8dcc6")

    private fun puffinOpcode(frame: ByteArray): Int? =
        if (frame.size > 10 && frame[0] == 0xAA.toByte() && frame[1] == 0x01.toByte()) frame[10].toInt() and 0xFF else null

    private fun whoop4Opcode(frame: ByteArray): Int? =
        if (frame.size > 6 && frame[0] == 0xAA.toByte() && frame[4] == 35.toByte()) frame[6].toInt() and 0xFF else null

    private fun anyCommandOpcode(frame: ByteArray): Int? = puffinOpcode(frame) ?: whoop4Opcode(frame)

    private fun makeChar(uuid: UUID, props: Int, withCccd: Boolean = false): BluetoothGattCharacteristic =
        BluetoothGattCharacteristic(uuid, props, 0).apply {
            if (withCccd) addDescriptor(BluetoothGattDescriptor(cccdUuid, 0))
        }

    private fun makeWhoop5Chars(): Map<UUID, BluetoothGattCharacteristic> {
        val list = listOf(
            makeChar(SyntheticStrap.WHOOP5_CMD_CHAR, BluetoothGattCharacteristic.PROPERTY_WRITE),
            makeChar(SyntheticStrap.WHOOP5_RESPONSE_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, withCccd = true),
            makeChar(SyntheticStrap.WHOOP5_EVENT_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, withCccd = true),
            makeChar(SyntheticStrap.WHOOP5_DATA_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, withCccd = true),
            makeChar(SyntheticStrap.WHOOP5_AUX_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, withCccd = true),
            makeChar(SyntheticStrap.HR_MEASUREMENT_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, withCccd = true),
            makeChar(SyntheticStrap.BATTERY_LEVEL_CHAR, BluetoothGattCharacteristic.PROPERTY_READ),
        )
        return list.associateBy { it.uuid }
    }

    private inner class ClientRig(
        val ledger: LinkLedgerStore = InMemoryLinkLedger(),
        sqliteCaps: Boolean = false,
        private val simulateStreams: Boolean = false,
        private val withheldDescriptors: Set<UUID> = emptySet(),
    ) {
        var wall = epoch
        var elapsed = 10_000L
        val ctx: Application = RuntimeEnvironment.getApplication()
        val chars = makeWhoop5Chars()
        val client: WhoopBleClient
        lateinit var gatt: BluetoothGatt
        lateinit var ops: SyntheticStrapGattOps
        val callback: BluetoothGattCallback

        init {
            NoopPrefs.of(ctx).edit().clear().commit()
            client = WhoopBleClient(
                ctx,
                gattOpsFactory = { g ->
                    val strap = SyntheticStrap(bondRefused = false, simulateStreams = simulateStreams)
                    SyntheticStrapGattOps(
                        strap,
                        g,
                        field("gattCallback") as BluetoothGattCallback,
                        chars,
                    ).also {
                        it.withheldDescriptors = withheldDescriptors
                        ops = it
                    }
                },
                bleLooper = Looper.getMainLooper(),
            )
            client.diagnosticLinkLedger = ledger
            client.firmwareCapabilityStore =
                if (sqliteCaps) SqliteFirmwareCapabilityStore(ledger as SqliteLinkLedger) else InMemoryFirmwareCapabilityStore(ledger)
            client.diagnosticWallClock = { wall }
            client.diagnosticElapsedClock = { elapsed }
            callback = field("gattCallback") as BluetoothGattCallback
        }

        fun field(name: String): Any? = BleTestAccess.getField<Any?>(client, name)
        fun set(name: String, v: Any?) = BleTestAccess.setField(client, name, v)
        fun priv(name: String, types: Array<Class<*>>, args: Array<Any?>): Any? =
            BleTestAccess.invokeMethod(client, name, types, *args)

        fun connectBondedWhoop5(
            address: String = addrA,
            withServiceCccds: Boolean = false,
            beforeConnected: () -> Unit = {},
        ): Pair<BluetoothGatt, SyntheticStrapGattOps> {
            val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address)
            shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
            priv("startScan", arrayOf(WhoopModel::class.java, Boolean::class.java), arrayOf(WhoopModel.WHOOP5_MG, false))
            priv("connectToDevice", arrayOf(BluetoothDevice::class.java, Boolean::class.java, Boolean::class.java), arrayOf(device, false, true))
            gatt = field("gatt") as BluetoothGatt
            if (withServiceCccds) {
                val svc = BluetoothGattService(whoop5ServiceUuid, BluetoothGattService.SERVICE_TYPE_PRIMARY)
                for (u in listOf(
                    SyntheticStrap.WHOOP5_CMD_CHAR,
                    SyntheticStrap.WHOOP5_RESPONSE_CHAR,
                    SyntheticStrap.WHOOP5_EVENT_CHAR,
                    SyntheticStrap.WHOOP5_DATA_CHAR,
                    SyntheticStrap.WHOOP5_AUX_CHAR,
                )) {
                    svc.addCharacteristic(chars.getValue(u))
                }
                val shadow = Shadow.extract<org.robolectric.shadows.ShadowBluetoothGatt>(gatt)
                @Suppress("UNCHECKED_CAST")
                (org.robolectric.shadows.ShadowBluetoothGatt::class.java.getDeclaredField("services").apply { isAccessible = true }
                    .get(shadow) as java.util.ArrayList<BluetoothGattService>).add(svc)
            }
            beforeConnected()
            callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
            set("cmdCharacteristic", chars.getValue(SyntheticStrap.WHOOP5_CMD_CHAR))
            set("connectedFamily", DeviceFamily.WHOOP5)
            set("reassembler", Reassembler(DeviceFamily.WHOOP5))
            set("sessionStarted", true)
            client.onBondStateChanged(BluetoothDevice.BOND_BONDING, BluetoothDevice.BOND_BONDED, address)
            priv(
                "writeClientHello",
                arrayOf(BluetoothGatt::class.java, BluetoothGattCharacteristic::class.java),
                arrayOf(gatt, chars.getValue(SyntheticStrap.WHOOP5_CMD_CHAR)),
            )
            ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
            return gatt to ops
        }

        fun disconnect(targetGatt: BluetoothGatt = gatt, targetOps: SyntheticStrapGattOps = ops) {
            targetOps.stop()
            callback.onConnectionStateChange(targetGatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
            ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
            client.awaitDiagnosticWrites()
        }

        fun notify(uuid: UUID, bytes: ByteArray, on: BluetoothGatt = gatt) {
            callback.onCharacteristicChanged(on, chars.getValue(uuid), bytes)
        }
    }

    /** L01 (#104 exact done-when): selective reconnect re-arm, zero forbidden/setting/ACK23, exact SQLite pps. */
    @Test
    fun l01SelectiveReconnectReArmAndExactObservedPpsPersistedAcrossSqliteReopen() {
        val ctx = RuntimeEnvironment.getApplication()
        val dbName = "w24_l01_${UUID.randomUUID()}.db"
        val sqlite = SqliteLinkLedger(ctx, dbName)
        val rig = ClientRig(ledger = sqlite, sqliteCaps = true)

        // Link A: bonded 5/MG arms BOTH REALTIME_HR (3 [1]) and REALTIME_IMU (81 [1] + 106 [1,1]).
        rig.client.startRealtime()
        val (gattA, opsA) = rig.connectBondedWhoop5()
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS)
        assertTrue("bonded 5/MG starts ground-truth IMU", rig.client.startGroundTruthImuCapture("gt-session-1"))
        ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)

        val opcodesA = opsA.writes.mapNotNull(::puffinOpcode)
        assertEquals(1, opcodesA.count { it == CommandNumber.TOGGLE_REALTIME_HR.rawValue })
        assertEquals(1, opcodesA.count { it == CommandNumber.START_RAW_DATA.rawValue })
        assertEquals(1, opcodesA.count { it == CommandNumber.TOGGLE_IMU_MODE.rawValue })
        rig.elapsed += 1_000L
        rig.notify(SyntheticStrap.WHOOP5_DATA_CHAR, SyntheticStrap.realtimeHrFrame(), on = gattA)
        rig.notify(SyntheticStrap.WHOOP5_DATA_CHAR, SyntheticStrap.sealInner(SyntheticStrap.r17Inner()), on = gattA)
        rig.notify(SyntheticStrap.WHOOP5_DATA_CHAR, SyntheticStrap.sealInner(byteArrayOf(43, 17, 0, 0)), on = gattA)
        rig.notify(SyntheticStrap.WHOOP5_DATA_CHAR, SyntheticStrap.realtimeImuFrame(), on = gattA)
        assertEquals(
            mapOf(ArmStream.REALTIME_HR to 1L, ArmStream.REALTIME_IMU to 1L),
            rig.client.activeLinkLedgerSnapshot()!!.streamArm.requests.associate { it.stream to it.packets },
        )

        // Disconnect Link A; stop IMU want while disconnected; keep HR wanted.
        rig.elapsed += 5_000L
        rig.disconnect(gattA, opsA)
        rig.client.stopGroundTruthImuCapture("gt-session-1")
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)

        // Link B: reconnect same device -> ONLY HR re-armed (1 write: 3 [1]), ZERO IMU writes.
        rig.wall = epoch + 60_000L
        rig.elapsed = 100_000L
        val (gattB, opsB) = rig.connectBondedWhoop5()
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS)

        val opcodesB = opsB.writes.mapNotNull(::anyCommandOpcode)
        val hrWritesB = opsB.writes.filter { puffinOpcode(it) == CommandNumber.TOGGLE_REALTIME_HR.rawValue }
        assertEquals("exactly 1 HR arm write on reconnect", 1, hrWritesB.size)
        assertEquals("HR arm payload byte = 1", 1, hrWritesB.single()[11].toInt() and 0xFF)
        assertFalse("zero START_RAW_DATA on Link B", CommandNumber.START_RAW_DATA.rawValue in opcodesB)
        assertFalse("zero TOGGLE_IMU_MODE on Link B", CommandNumber.TOGGLE_IMU_MODE.rawValue in opcodesB)
        assertFalse("zero STOP_RAW_DATA on Link B", CommandNumber.STOP_RAW_DATA.rawValue in opcodesB)
        assertTrue("zero FORBIDDEN opcodes", opcodesB.none { CommandSendPolicy.isForbidden(it) })
        assertTrue("zero PERSISTENT_SETTING_WRITES", opcodesB.none { CommandSendPolicy.isPersistentSettingWrite(it) })
        assertFalse("zero ACK 23", CommandNumber.HISTORICAL_DATA_RESULT.rawValue in opcodesB)

        // Deliver 20 verified live type-40 frames + corrupt CRC + 0x2A37 + replayed offload controls.
        val acceptElapsed = rig.elapsed
        val validHr40 = SyntheticStrap.realtimeHrFrame(unixSec = (epoch + 60_000L) / 1_000L, bpm = 62)
        // Corrupt CRC type-40 -> rejected.
        rig.elapsed = acceptElapsed + 100L
        rig.notify(SyntheticStrap.WHOOP5_DATA_CHAR, SyntheticStrap.corruptPayloadCrc(validHr40), on = gattB)
        // 0x2A37 standard HR -> not a type-40 frame.
        rig.elapsed = acceptElapsed + 200L
        rig.notify(SyntheticStrap.HR_MEASUREMENT_CHAR, byteArrayOf(0x10, 62, 0xE8.toByte(), 0x03), on = gattB)
        // Replayed offload type-40 -> excluded from #104 pps.
        rig.elapsed = acceptElapsed + 300L
        rig.priv("handleFrame", arrayOf(ByteArray::class.java, Boolean::class.java), arrayOf(validHr40, true))
        // A previous link's intact frame and completion cannot enter Link B.
        rig.notify(SyntheticStrap.WHOOP5_DATA_CHAR, validHr40, on = gattA)
        rig.callback.onCharacteristicWrite(gattA, rig.chars.getValue(SyntheticStrap.WHOOP5_CMD_CHAR), BluetoothGatt.GATT_SUCCESS)

        for (i in 0 until 20) {
            rig.elapsed = acceptElapsed + 500L + i * 500L // +500 .. +10_000 ms
            rig.notify(SyntheticStrap.WHOOP5_DATA_CHAR, SyntheticStrap.realtimeHrFrame(bpm = 60 + (i % 5), seq = i), on = gattB)
        }
        // Frame at +10_001 ms closes the 10 s window without counting itself.
        rig.elapsed = acceptElapsed + 10_001L
        rig.notify(SyntheticStrap.WHOOP5_DATA_CHAR, SyntheticStrap.realtimeHrFrame(bpm = 61, seq = 99), on = gattB)

        rig.elapsed = acceptElapsed + 15_000L
        rig.disconnect(gattB, opsB)
        sqlite.close()

        // Reopen SQLite from disk and assert exact persistence.
        SqliteLinkLedger(ctx, dbName).use { reopened ->
            val rows = reopened.all()
            assertEquals(2, rows.size)
            val linkB = rows[1]
            assertEquals(setOf(ArmStream.REALTIME_HR, ArmStream.REALTIME_IMU), linkB.streamArm.previouslyArmed)
            val diff = linkB.streamArm.reArmDiff()
            assertEquals(setOf(ArmStream.REALTIME_HR), diff.rearmed)
            assertEquals(setOf(ArmStream.REALTIME_IMU), diff.skipped)
            assertTrue(diff.fresh.isEmpty())

            val req = linkB.streamArm.requests.single()
            assertEquals(ArmStream.REALTIME_HR, req.stream)
            assertEquals(20L, req.packets)
            assertEquals(10_000L, req.durationMs)
            assertEquals(StreamArm.CLOSE_WINDOW, req.closeReason)
            assertEquals(2.0, req.ratePerSec()!!, 1e-12)
        }

        // Unbonded 5/MG refuses startGroundTruthImuCapture with zero writes.
        val unbondedRig = ClientRig()
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(addrA)
        shadowOf(device).setBondState(BluetoothDevice.BOND_NONE)
        unbondedRig.priv("connectToDevice", arrayOf(BluetoothDevice::class.java, Boolean::class.java, Boolean::class.java), arrayOf(device, false, true))
        val gattU = unbondedRig.field("gatt") as BluetoothGatt
        unbondedRig.callback.onConnectionStateChange(gattU, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        unbondedRig.set("cmdCharacteristic", unbondedRig.chars.getValue(SyntheticStrap.WHOOP5_CMD_CHAR))
        unbondedRig.set("connectedFamily", DeviceFamily.WHOOP5)
        assertFalse("unbonded 5/MG must refuse IMU capture", unbondedRig.client.startGroundTruthImuCapture("unbonded-gt"))
        assertTrue(unbondedRig.ops.writes.isEmpty())
        unbondedRig.disconnect(gattU, unbondedRig.ops)
    }

    /** L02: 5/MG stale queued ON withdrawn before puffin CCCD drains; 4.0 no double-ON; BUSY drop = zero record. */
    @Test
    fun l02StaleQueuedOnCollapsesWhoop4NoDoubleOnAndBusyFailureCreatesZeroRecord() {
        // 1) 5/MG stale queued ON withdrawn while puffin CCCD blocks the write queue -> ZERO accepted ONs.
        val puffinNotifyUuids = setOf(
            SyntheticStrap.WHOOP5_RESPONSE_CHAR,
            SyntheticStrap.WHOOP5_EVENT_CHAR,
            SyntheticStrap.WHOOP5_DATA_CHAR,
            SyntheticStrap.WHOOP5_AUX_CHAR,
        )
        val rig = ClientRig(withheldDescriptors = puffinNotifyUuids)
        rig.client.startRealtime()
        val (gatt, ops) = rig.connectBondedWhoop5(withServiceCccds = true)
        // Puffin CCCD is currently in flight, holding TOGGLE_REALTIME_HR [1] unsent in writeQueue.
        assertEquals(listOf(SyntheticStrap.WHOOP5_RESPONSE_CHAR), ops.descriptorWrites)
        assertEquals(0, ops.writes.count { puffinOpcode(it) == CommandNumber.TOGGLE_REALTIME_HR.rawValue })
        // User withdraws realtime intent BEFORE CCCDs finish draining!
        rig.client.stopRealtime()
        ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
        // Now complete all withheld puffin CCCD writes.
        for (u in listOf(
            SyntheticStrap.WHOOP5_RESPONSE_CHAR,
            SyntheticStrap.WHOOP5_EVENT_CHAR,
            SyntheticStrap.WHOOP5_DATA_CHAR,
            SyntheticStrap.WHOOP5_AUX_CHAR,
        )) {
            val desc = rig.chars.getValue(u).getDescriptor(cccdUuid)
            rig.callback.onDescriptorWrite(gatt, desc, BluetoothGatt.GATT_SUCCESS)
            ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
        }
        ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS)
        assertEquals(puffinNotifyUuids, ops.descriptorWrites.toSet())
        assertEquals(
            "zero TOGGLE_REALTIME_HR writes hit wire after stale ON was cancelled",
            0,
            ops.writes.count { puffinOpcode(it) == CommandNumber.TOGGLE_REALTIME_HR.rawValue },
        )
        assertTrue(rig.client.activeLinkLedgerSnapshot()!!.streamArm.requests.isEmpty())
        assertTrue(rig.client.activeLinkLedgerSnapshot()!!.streamArm.intervals.isEmpty())
        rig.disconnect(gatt, ops)

        // WHOOP 4: demand before discovery survives through the confirmed bond, then refreshes on maintenance.
        val w4Rig = ClientRig()
        val w4Cmd = makeChar(whoop4CmdUuid, BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)
        val w4Writes = mutableListOf<ByteArray>()
        val w4Gatt: BluetoothGatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }
            .set(w4Gatt, BluetoothAdapter.getDefaultAdapter().getRemoteDevice(addrA))
        val w4Ops = object : GattOps {
            override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Boolean {
                w4Writes += value.copyOf()
                if (writeType == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        w4Rig.callback.onCharacteristicWrite(w4Gatt, ch, BluetoothGatt.GATT_SUCCESS)
                    }
                return true
            }
            override fun writeDescriptorCompat(descriptor: BluetoothGattDescriptor, value: ByteArray) = true
            override fun readCharacteristicCompat(ch: BluetoothGattCharacteristic) = true
            override fun setCharacteristicNotificationCompat(ch: BluetoothGattCharacteristic, enable: Boolean) = true
            override fun requestMtuCompat(mtu: Int) = true
            override fun readRemoteRssiCompat() = android.os.Handler(android.os.Looper.getMainLooper()).post {
                w4Rig.callback.onReadRemoteRssi(w4Gatt, -55, BluetoothGatt.GATT_SUCCESS)
            }
            override fun discoverServicesCompat() = true
            override fun requestConnectionPriorityCompat(priority: Int) = true
            override fun setPreferredPhyCompat(txPhy: Int, rxPhy: Int, phyOptions: Int) {}
        }
        w4Rig.set("gatt", w4Gatt)
        w4Rig.set("gattOps", w4Ops)
        w4Rig.set("connectedFamily", DeviceFamily.WHOOP4)
        shadowOf(w4Gatt.device).setBondState(BluetoothDevice.BOND_BONDED)
        w4Rig.client.linkEvent(LinkInput.DirectConnect(false))
        w4Rig.callback.onConnectionStateChange(w4Gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        w4Rig.callback.onMtuChanged(w4Gatt, 247, BluetoothGatt.GATT_SUCCESS)
        ShadowLooper.idleMainLooper()
        w4Rig.callback.onServicesDiscovered(w4Gatt, BluetoothGatt.GATT_SUCCESS)
        w4Rig.client.startRealtime()
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
        w4Rig.set("cmdCharacteristic", w4Cmd)
        w4Rig.priv("writeBondFrame", arrayOf(BluetoothGatt::class.java, BluetoothGattCharacteristic::class.java), arrayOf(w4Gatt, w4Cmd))
        w4Rig.callback.onCharacteristicWrite(w4Gatt, w4Cmd, BluetoothGatt.GATT_SUCCESS)
        ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
        assertEquals(
            listOf(1.toByte()),
            w4Writes.filter { whoop4Opcode(it) == CommandNumber.TOGGLE_REALTIME_HR.rawValue }.map { it[7] },
        )
        w4Rig.set("lastDataAtMs", w4Rig.elapsed)
        w4Rig.priv("keepAliveFire", emptyArray(), emptyArray())
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
        assertEquals(
            listOf(1.toByte(), 1.toByte()),
            w4Writes.filter { whoop4Opcode(it) == CommandNumber.TOGGLE_REALTIME_HR.rawValue }.map { it[7] },
        )
        assertTrue(w4Writes.mapNotNull(::whoop4Opcode).none {
            CommandSendPolicy.isForbidden(it) || CommandSendPolicy.isPersistentSettingWrite(it) || it == 23
        })
        w4Rig.callback.onConnectionStateChange(w4Gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        w4Rig.client.awaitDiagnosticWrites()

        // 3) BUSY write refusal across full retry budget -> ZERO #104 request records and ZERO #105 intervals.
        val busyRig = ClientRig()
        val busyGatt: BluetoothGatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }
            .set(busyGatt, BluetoothAdapter.getDefaultAdapter().getRemoteDevice(addrA))
        var busyAttempts = 0
        val alwaysBusyOps = object : GattOps {
            override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Boolean {
                busyAttempts += 1
                return false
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
        busyRig.set("gatt", busyGatt)
        busyRig.set("gattOps", alwaysBusyOps)
        busyRig.set("connectedFamily", DeviceFamily.WHOOP5)
        busyRig.client.linkEvent(LinkInput.DirectConnect(false))
        busyRig.callback.onConnectionStateChange(busyGatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        busyRig.callback.onMtuChanged(busyGatt, 247, BluetoothGatt.GATT_SUCCESS)
        ShadowLooper.idleMainLooper()
        busyRig.callback.onServicesDiscovered(busyGatt, BluetoothGatt.GATT_SUCCESS)
        busyRig.set("cmdCharacteristic", busyRig.chars.getValue(SyntheticStrap.WHOOP5_CMD_CHAR))
        busyRig.client.send(CommandNumber.TOGGLE_REALTIME_HR, byteArrayOf(1))
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
        assertTrue("retries were attempted", busyAttempts >= 2)
        val busySnap = busyRig.client.activeLinkLedgerSnapshot()!!
        assertTrue("BUSY drop creates zero request records", busySnap.streamArm.requests.isEmpty())
        assertTrue("BUSY drop creates zero armed intervals", busySnap.streamArm.intervals.isEmpty())
        busyRig.callback.onConnectionStateChange(busyGatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        busyRig.client.awaitDiagnosticWrites()
    }

    @Test
    fun withdrawingAnOnHeldForBusyDoesNotWriteItWhenTheStackRecovers() {
        val rig = ClientRig()
        val (gatt, ops) = rig.connectBondedWhoop5()
        var refused = 0
        ops.refuseWrite = {
            (puffinOpcode(it) == 3 && it[11] == 1.toByte()).also { on -> if (on) refused++ }
        }
        rig.client.startRealtime()
        assertEquals(1, refused)
        assertTrue(rig.client.activeLinkLedgerSnapshot()!!.streamArm.isEmpty())
        rig.client.stopRealtime()
        ops.refuseWrite = null
        ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
        assertTrue(ops.writes.none { puffinOpcode(it) == 3 })
        assertTrue(rig.client.activeLinkLedgerSnapshot()!!.streamArm.isEmpty())

        rig.client.startRealtime()
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
        ops.refuseWrite = { puffinOpcode(it) == 3 && it[11] == 0.toByte() }
        rig.client.stopRealtime()
        assertNull(rig.client.activeLinkLedgerSnapshot()!!.streamArm.intervals.single().endMs)
        ops.refuseWrite = null
        ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
        assertEquals(listOf(1.toByte(), 0.toByte()), ops.writes.filter { puffinOpcode(it) == 3 }.map { it[11] })
        assertEquals(StreamArm.CLOSE_DISARM, rig.client.activeLinkLedgerSnapshot()!!.streamArm.intervals.single().closeReason)
        rig.disconnect(gatt, ops)
    }

    /** L03-L04: pre-arm split fragment excluded; wall jump immune; silent window = 0.0; repeat refresh doesn't split interval. */
    @Test
    fun l03L04PreArmSplitWallClockJumpSilentWindowAndUnbrokenRepeatRefresh() {
        val rig = ClientRig()
        val (gatt, ops) = rig.connectBondedWhoop5()

        // First fragment precedes acceptance but shares its monotonic millisecond.
        val preArmFrame = SyntheticStrap.realtimeHrFrame(bpm = 65, seq = 1)
        val splitIdx = 10
        rig.elapsed = 10_500L
        rig.notify(SyntheticStrap.WHOOP5_DATA_CHAR, preArmFrame.copyOfRange(0, splitIdx), on = gatt)

        // Arm HR at elapsed = 10_500.
        rig.client.send(CommandNumber.TOGGLE_REALTIME_HR, byteArrayOf(1))
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)

        // Second half of the pre-arm frame arrives AFTER arm acceptance (elapsed = 10_600) -> MUST be excluded!
        rig.elapsed = 10_600L
        rig.notify(SyntheticStrap.WHOOP5_DATA_CHAR, preArmFrame.copyOfRange(splitIdx, preArmFrame.size), on = gatt)

        // Wall-clock jumps +24h forward and -2h backward while 10 valid frames arrive over 10 s.
        for (i in 0 until 10) {
            rig.wall = if (i % 2 == 0) epoch + 86_400_000L else epoch - 7_200_000L
            rig.elapsed = 11_000L + i * 1_000L // 11_000 .. 20_000 (all <= 10_500 + 10_000)
            rig.notify(SyntheticStrap.WHOOP5_DATA_CHAR, SyntheticStrap.realtimeHrFrame(bpm = 64, seq = 10 + i), on = gatt)
        }
        // Frame at 20_501 closes request #1 cleanly at exact 10_000 ms.
        rig.elapsed = 20_501L
        rig.notify(SyntheticStrap.WHOOP5_DATA_CHAR, SyntheticStrap.realtimeHrFrame(bpm = 64, seq = 30), on = gatt)

        // Repeat refresh ON at 40_000 ms (e.g. keep-alive / stall recovery) followed by silent 10 s window -> 0.0 pps,
        // and STILL a single unbroken #105 interval!
        rig.elapsed = 40_000L
        rig.client.send(CommandNumber.TOGGLE_REALTIME_HR, byteArrayOf(1))
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)

        // Disconnect at 55_000 ms with ZERO frames after the second ON.
        rig.elapsed = 55_000L
        rig.disconnect(gatt, ops)

        val row = rig.ledger.all().single()
        assertEquals(2, row.streamArm.requests.size)
        val req1 = row.streamArm.requests[0]
        assertEquals("pre-arm split fragment excluded; exactly 10 post-arm frames", 10L, req1.packets)
        assertEquals(10_000L, req1.durationMs)
        assertEquals(1.0, req1.ratePerSec()!!, 1e-12)
        assertEquals(StreamArm.CLOSE_WINDOW, req1.closeReason)

        val req2 = row.streamArm.requests[1]
        assertEquals(0L, req2.packets)
        assertEquals(10_000L, req2.durationMs)
        assertEquals(0.0, req2.ratePerSec()!!, 1e-12)
        assertEquals(StreamArm.CLOSE_DISCONNECT, req2.closeReason)

        // Single unbroken #105 interval across both ONs, anchored monotonically (immune to wall jumps!).
        val iv = row.streamArm.intervals.single()
        assertEquals(epoch + 500L, iv.startMs)
        assertEquals(epoch + 45_000L, iv.endMs)
        assertEquals(StreamArm.CLOSE_DISCONNECT, iv.closeReason)
    }

    /** L06-L07: interval close reasons (disarm/disconnect/superseded) + SQLite orphan process-death censoring. */
    @Test
    fun l06L07IntervalLifecycleAndSqliteOrphanProcessDeathRecovery() {
        val ctx = RuntimeEnvironment.getApplication()
        val dbName = "w24_l07_${UUID.randomUUID()}.db"
        val sqlite1 = SqliteLinkLedger(ctx, dbName)
        val rig1 = ClientRig(ledger = sqlite1, sqliteCaps = true)
        rig1.client.diagnosticInventoryCheckpointMs = 1_000L

        val (gatt1, ops1) = rig1.connectBondedWhoop5()
        // Arm HR at +1_000 ms -> disarm at +5_000 ms ("disarm").
        rig1.elapsed = 11_000L
        rig1.client.send(CommandNumber.TOGGLE_REALTIME_HR, byteArrayOf(1))
        ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
        rig1.elapsed = 15_000L
        rig1.client.send(CommandNumber.TOGGLE_REALTIME_HR, byteArrayOf(0))
        ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)

        // Arm HR again at +10_000 ms; live type-40 frames arrive up to +18_000 ms; unrelated EVENT arrives at +50_000 ms.
        rig1.elapsed = 20_000L
        rig1.client.send(CommandNumber.TOGGLE_REALTIME_HR, byteArrayOf(1))
        ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
        rig1.elapsed = 28_000L
        rig1.notify(SyntheticStrap.WHOOP5_DATA_CHAR, SyntheticStrap.realtimeHrFrame(bpm = 58, seq = 7), on = gatt1)
        rig1.elapsed = 60_000L
        rig1.notify(SyntheticStrap.WHOOP5_EVENT_CHAR, SyntheticStrap.sealInner(byteArrayOf(48, 1, 9, 0, 0, 0, 0, 0)), on = gatt1)
        rig1.client.awaitDiagnosticWrites()
        ops1.stop()
        sqlite1.close() // Leave the row open; no disconnect callback.

        // Hours later, a new client opens the same SQLite file and connects a fresh link.
        val rig2 = ClientRig(ledger = SqliteLinkLedger(ctx, dbName), sqliteCaps = true)
        rig2.wall = epoch + 10_800_000L // +3 hours later
        rig2.elapsed = 5_000L
        val (_, ops2) = rig2.connectBondedWhoop5()
        rig2.client.awaitDiagnosticWrites()
        assertTrue("orphan recovery sends no stream command", ops2.writes.none { puffinOpcode(it) in setOf(3, 81, 82, 106) })

        // Supersede Link 2 without disconnecting it -> Link 2 interval closes as "superseded".
        rig2.elapsed = 7_000L
        rig2.client.send(CommandNumber.TOGGLE_REALTIME_HR, byteArrayOf(1))
        ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS)
        rig2.elapsed = 9_000L
        val (gatt3, ops3) = rig2.connectBondedWhoop5 { rig2.elapsed = 19_000L }
        rig2.disconnect(gatt3, ops3)
        ops2.stop()

        val rows = SqliteLinkLedger(ctx, dbName).use { it.all() }
        assertEquals(3, rows.size)

        // Row 0 (process-death orphan): interval 1 kept exact "disarm", interval 2 censored at lastObsMs (+18_000 ms), NOT +50_000 or +3h!
        val orphan = rows[0]
        assertEquals(LinkIdentity.DISCONNECT_PROCESS_DEATH, orphan.disconnectReason)
        assertEquals(2, orphan.streamArm.intervals.size)
        assertEquals(StreamArm.CLOSE_DISARM, orphan.streamArm.intervals[0].closeReason)
        assertEquals(epoch + 5_000L, orphan.streamArm.intervals[0].endMs)
        assertEquals(StreamArm.CLOSE_PROCESS_DEATH, orphan.streamArm.intervals[1].closeReason)
        assertEquals("censored at last eligible HR frame, never unrelated traffic or restart time", epoch + 18_000L, orphan.streamArm.intervals[1].endMs)

        // Row 1 (superseded): open interval closed as "superseded".
        assertEquals(StreamArm.CLOSE_SUPERSEDED, rows[1].disconnectReason)
        val superseded = rows[1].streamArm.intervals.single()
        assertEquals(StreamArm.CLOSE_SUPERSEDED, superseded.closeReason)
        assertEquals(rig2.wall + 4_000L, superseded.endMs)
        (rig2.ledger as SqliteLinkLedger).close()
    }

    /** L09 (#105 exact zero-send-change proof): byte-for-byte identical wire transcript across normal, throwing ledger, and sleep overlap. */
    @Test
    fun l09ByteForByteIdenticalWireTranscriptAcrossNormalThrowingLedgerAndSleepOverlap() {
        class ThrowingLedger : LinkLedgerStore {
            override fun upsert(record: LinkLedgerRecord): LinkLedgerRecord = throw IllegalStateException("ledger disk full")
            override fun findById(linkId: String): LinkLedgerRecord? = throw IllegalStateException("ledger disk full")
            override fun all(): List<LinkLedgerRecord> = throw IllegalStateException("ledger disk full")
            override fun recent(limit: Int): List<LinkLedgerRecord> = throw IllegalStateException("ledger disk full")
            override fun latestForDevice(deviceKey: String): LinkLedgerRecord? = throw IllegalStateException("ledger disk full")
            override fun count(): Int = throw IllegalStateException("ledger disk full")
            override fun setFirmwareChangedFromOnce(linkId: String, previousFirmware: String): Boolean = throw IllegalStateException("ledger disk full")
            override fun closeOrphans(): Int = throw IllegalStateException("ledger disk full")
            override fun pruneOldRecords(nowMs: Long, maxRecords: Int, maxAgeMs: Long): Int = throw IllegalStateException("ledger disk full")
            override fun runMaintenance(): DbMaintenanceResult = throw IllegalStateException("ledger disk full")
        }

        fun runScript(ledger: LinkLedgerStore, evaluateSleep: Boolean): Pair<List<Pair<ByteArray, Int>>, List<Pair<UUID, List<Byte>>>> {
            android.os.SystemClock.setCurrentTimeMillis(epoch)
            val rig = ClientRig(ledger = ledger, simulateStreams = true)
            rig.client.startRealtime()
            val (g1, o1) = rig.connectBondedWhoop5(withServiceCccds = false)
            @Suppress("UNCHECKED_CAST")
            (rig.field("cccdQueue") as java.util.Queue<BluetoothGattCharacteristic>)
                .add(rig.chars.getValue(SyntheticStrap.HR_MEASUREMENT_CHAR))
            rig.priv("drainCccdQueue", arrayOf(BluetoothGatt::class.java), arrayOf(g1))
            ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
            rig.elapsed += 2_000L
            rig.notify(SyntheticStrap.WHOOP5_DATA_CHAR, SyntheticStrap.realtimeHrFrame(bpm = 60, seq = 1), on = g1)
            rig.elapsed += 5_000L
            rig.client.stopRealtime()
            ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
            rig.elapsed += 3_000L
            rig.client.startRealtime()
            rig.client.startGroundTruthImuCapture("l09-imu")
            ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
            rig.elapsed += 2_000L
            rig.client.stopGroundTruthImuCapture("l09-imu")
            rig.client.send(CommandNumber.GET_CLOCK, byteArrayOf(), withResponse = true)
            rig.client.send(CommandNumber.GET_DATA_RANGE, byteArrayOf(), withResponse = true)
            ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
            rig.disconnect(g1, o1)
            if (evaluateSleep) {
                val intervals = ArmedIntervals.fromLedgerRecords(ledger.all())
                val sleeps = listOf(SleepWindow(epoch, epoch + 9_000L), SleepWindow(epoch + 5_000L, epoch + 15_000L))
                assertEquals(9_000L, ArmedIntervals.evaluateAgainstSleep(intervals, sleeps).totalOverlapMs)
            }
            return o1.writesWithType.toList() to o1.descriptorWriteValues.toList()
        }

        val (writesNormal, descNormal) = runScript(InMemoryLinkLedger(), evaluateSleep = false)
        val (writesThrowing, descThrowing) = runScript(ThrowingLedger(), evaluateSleep = false)
        val (writesWithSleep, descWithSleep) = runScript(InMemoryLinkLedger(), evaluateSleep = true)

        assertEquals(listOf(1.toByte(), 0.toByte(), 1.toByte()), writesNormal.map { it.first }.filter { puffinOpcode(it) == 3 }.map { it[11] })
        assertEquals(listOf(SyntheticStrap.HR_MEASUREMENT_CHAR to BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE.toList()), descNormal)
        assertEquals(writesNormal.size, writesThrowing.size)
        assertEquals(writesNormal.size, writesWithSleep.size)
        for (i in writesNormal.indices) {
            assertEquals(writesNormal[i].second, writesThrowing[i].second)
            assertEquals(writesNormal[i].second, writesWithSleep[i].second)
            assertArrayEquals("normal vs throwing write[$i]", writesNormal[i].first, writesThrowing[i].first)
            assertArrayEquals("normal vs sleep-eval write[$i]", writesNormal[i].first, writesWithSleep[i].first)
        }
        assertEquals(descNormal, descThrowing)
        assertEquals(descNormal, descWithSleep)
    }

    /** L10: pruneOldRecords cleans v5 rows and redacted share JSON stays unchanged with zero interval/sleep leak. */
    @Test
    fun l10PruneOldRecordsAndRedactedExportPrivacyFirewall() {
        val ctx = RuntimeEnvironment.getApplication()
        val dbName = "w24_l10_${UUID.randomUUID()}.db"
        val sqlite = SqliteLinkLedger(ctx, dbName)
        try {
            val rig = ClientRig(ledger = sqlite, sqliteCaps = true)
            rig.client.startRealtime()
            val (g1, o1) = rig.connectBondedWhoop5()
            rig.elapsed += 65_000L
            rig.client.stopRealtime()
            ShadowLooper.idleMainLooper(200, TimeUnit.MILLISECONDS)
            rig.disconnect(g1, o1)

            val saved = sqlite.all().single()
            assertFalse("streamArm persisted privately in SQLite", saved.streamArm.isEmpty())
            val intervals = ArmedIntervals.fromLedgerRecords(listOf(saved))
            assertEquals(1, intervals.size)
            val sleep = SleepWindow(epoch - 10_000L, epoch + 120_000L)
            assertEquals(1L, ArmedIntervals.overlapMinutes(intervals, sleep))

            // Redacted export omits streamArm completely and matches baseline record with StreamArmLog.EMPTY byte-for-byte.
            val exported = rig.client.exportLinkLedgerJson()
            val baselineExport = LinkLedgerExport.toRedactedJson(listOf(saved.copy(streamArm = StreamArmLog.EMPTY)))
            assertEquals(baselineExport, exported)
            assertTrue(LinkLedgerRedactor.findPiiLeaks(exported).isEmpty())
            assertFalse(exported.contains("stream_arm"))
            assertFalse(exported.contains("streamArm"))
            assertFalse(exported.contains("overlap"))

            // Once exported, pruneOldRecords removes aged v5 rows cleanly with durable coverage.
            sqlite.recordExportReceipts(listOf(saved.toExportReceipt(exportedAtMs = epoch + 70_000L, exportId = "exp-rearm")))
            val pruned = sqlite.pruneOldRecords(nowMs = epoch + 100L * 86_400_000L)
            assertEquals(1, pruned)
            assertEquals(0, sqlite.count())
        } finally {
            sqlite.close()
        }
    }
}
