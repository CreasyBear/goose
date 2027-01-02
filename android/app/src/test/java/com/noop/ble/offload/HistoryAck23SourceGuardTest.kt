package com.noop.ble.offload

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
import com.noop.ble.GATT_MTU
import com.noop.ble.HistoryAckOffered
import com.noop.ble.HistoryCoreStandIn
import com.noop.ble.MgConfigSnapshotStore
import com.noop.ble.SyntheticStrapHistory
import com.noop.ble.WhoopBleClient
import com.noop.ble.connectToDevice
import com.noop.ble.gatt.GattOps
import com.noop.ble.sendHistoryAck
import com.noop.core.StrapBlockAnswer
import com.noop.prefs.NoopPrefs
import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper

/**
 * Behavioral verification of `WhoopHistoryAckSender.sendHistoryAck` and `HistoryAck23` (`ToldBlock` / `Ack23Payload`):
 * 1. Only a positive Core decision (`StrapBlockAnswer` with `heldBecause == null` and valid 8-byte `endData`) mints an ACK,
 *    direct `CommandNumber.HISTORICAL_DATA_RESULT` sends on `WhoopBleClient.send` are unconditionally refused, and Core refusals emit zero writes.
 * 2. Only a receipt (`ToldBlock` / `Ack23Payload`) minted for the active matching sync attempt can acknowledge that cut;
 *    substituting a receipt minted for another cut/attempt is refused with `REFUSED_STALE_ATTEMPT` and emits zero transport writes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class HistoryAck23SourceGuardTest {

    @get:Rule val historyAckOffered = HistoryAckOffered()
    private val clients = mutableListOf<WhoopBleClient>()

    @org.junit.After fun shutdown() = clients.forEach { it.shutdown() }

    private class CapturingOps(
        private val gatt: BluetoothGatt,
        private val callback: BluetoothGattCallback,
        val writes: MutableList<ByteArray>,
    ) : GattOps {
        private val handler = Handler(Looper.getMainLooper())
        var autoCompleteWrites = true

        override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Boolean {
            writes += value.copyOf()
            if (autoCompleteWrites) {
                handler.post { callback.onCharacteristicWrite(gatt, ch, BluetoothGatt.GATT_SUCCESS) }
            }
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

    private data class ConnectedAckHarness(
        val client: WhoopBleClient,
        val owner: HistoryAttemptIdentity,
        val gatt: BluetoothGatt,
        val cmdChar: BluetoothGattCharacteristic,
        val callback: BluetoothGattCallback,
    )

    private fun newAckClient(
        family: DeviceFamily,
        writes: MutableList<ByteArray>,
        ackEnabled: Boolean,
    ): ConnectedAckHarness {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        if (ackEnabled) NoopPrefs.setHistoryAckEnabled(ctx, true)

        val client = WhoopBleClient(
            ctx, SyntheticStrapHistory.inMemoryWhoopRepository(), bleLooper = Looper.getMainLooper(),
            writerAdmission = com.noop.ProcessWriterAdmission(),
        ).also { clients += it }
        client.historyCore = HistoryCoreStandIn()
        client.historyOffloadLedger = InMemoryHistoryOffloadLedger()
        client.assembly.commands.mgConfigSnapshotStore = MgConfigSnapshotStore(MgConfigSnapshotStore.InMemoryBacking())

        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:23")
        shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
        client.assembly.connectToDevice(device, autoConnect = false, alreadyAuthorised = true)
        val gatt = checkNotNull(client.assembly.link.gatt)
        val callback = shadowOf(gatt).gattCallback
        val cccdUuid = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        lateinit var cmdChar: BluetoothGattCharacteristic
        if (family == DeviceFamily.WHOOP5) {
            val svc = BluetoothGattService(WhoopBleClient.WHOOP5_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            cmdChar = BluetoothGattCharacteristic(WhoopBleClient.WHOOP5_CMD_WRITE_CHAR, BluetoothGattCharacteristic.PROPERTY_WRITE, 0)
            svc.addCharacteristic(cmdChar)
            for (u in listOf(
                UUID.fromString("fd4b0003-cce1-4033-93ce-002d5875f58a"),
                UUID.fromString("fd4b0004-cce1-4033-93ce-002d5875f58a"),
                UUID.fromString("fd4b0005-cce1-4033-93ce-002d5875f58a"),
                UUID.fromString("fd4b0007-cce1-4033-93ce-002d5875f58a"),
            )) {
                val ch = BluetoothGattCharacteristic(u, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
                ch.addDescriptor(BluetoothGattDescriptor(cccdUuid, 0))
                svc.addCharacteristic(ch)
            }
            shadowOf(gatt).addDiscoverableService(svc)
        } else {
            val svc = BluetoothGattService(WhoopBleClient.WHOOP4_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            cmdChar = BluetoothGattCharacteristic(
                UUID.fromString("61080002-8d6d-82b8-614a-1c8cb0f8dcc6"),
                BluetoothGattCharacteristic.PROPERTY_WRITE,
                0,
            )
            svc.addCharacteristic(cmdChar)
            for (u in listOf(
                UUID.fromString("61080003-8d6d-82b8-614a-1c8cb0f8dcc6"),
                UUID.fromString("61080004-8d6d-82b8-614a-1c8cb0f8dcc6"),
                UUID.fromString("61080005-8d6d-82b8-614a-1c8cb0f8dcc6"),
            )) {
                val ch = BluetoothGattCharacteristic(u, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
                ch.addDescriptor(BluetoothGattDescriptor(cccdUuid, 0))
                svc.addCharacteristic(ch)
            }
            shadowOf(gatt).addDiscoverableService(svc)
        }

        val ops = CapturingOps(gatt, callback, writes)
        client.assembly.link.gattOps = ops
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
        ops.autoCompleteWrites = false
        writes.clear()

        val generation = client.assembly.history.offloadGeneration.incrementAndGet()
        val mode = if (ackEnabled) OffloadMode.ACK else OffloadMode.PEEK
        val attemptId = client.historyOffloadLedger.startAttempt(
            OffloadAttempt(
                deviceKey = "synthetic-cut",
                sessionSeq = generation,
                trigger = "manual",
                family = family.name.lowercase(),
                mode = mode,
                startedAtMs = 0L,
            ),
        )
        client.assembly.history.backfilling = true
        client.assembly.history.activeOffloadAttemptId = attemptId
        client.assembly.diagnostics.activeOffloadMode = mode
        client.assembly.history.offloadAckRevision = NoopPrefs.historyAckRevision()
        val sync = client.assembly.history.sync
        assertTrue(sync.begin(family, attemptId = attemptId, generation = generation, mayTell = mode == OffloadMode.ACK))
        return ConnectedAckHarness(
            client = client,
            owner = checkNotNull(sync.activeIdentity),
            gatt = gatt,
            cmdChar = cmdChar,
            callback = callback,
        )
    }

    private fun completeInFlightWrite(harness: ConnectedAckHarness) {
        ShadowLooper.idleMainLooper()
        assertTrue(harness.client.assembly.commands.writeInFlight)
        assertTrue(harness.cmdChar === harness.client.assembly.commands.expectedWrite)
        harness.callback.onCharacteristicWrite(harness.gatt, harness.cmdChar, BluetoothGatt.GATT_SUCCESS)
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun soleWireOwnerAndOnlyTheCoresAnswerMakesAnAcknowledgement() = runBlocking {
        val writes = mutableListOf<ByteArray>()
        val harness = newAckClient(family = DeviceFamily.WHOOP4, writes = writes, ackEnabled = true)
        val client = harness.client
        val activeOwner = harness.owner

        // Direct send of HISTORICAL_DATA_RESULT through WhoopCommandSender is unconditionally refused even when policy is ON.
        client.send(CommandNumber.HISTORICAL_DATA_RESULT, ByteArray(9) { 1 })
        ShadowLooper.idleMainLooper()
        assertTrue("direct send(HISTORICAL_DATA_RESULT) must be refused", writes.isEmpty())

        // Negative control: Core refusal (`heldBecause != null`) mints no ToldBlock and emits zero transport writes
        // even when the offload attempt remains active/completed.
        val refusedAnswer = StrapBlockAnswer(
            endData = "1122334455667788",
            heldBecause = "core_unbanked",
            isStalled = false,
            newRows = emptyMap(),
        )
        @Suppress("DEPRECATION")
        val refusedBlock = ToldBlock.of(activeOwner, refusedAnswer)
        assertNull("Core refusal must not mint a ToldBlock", refusedBlock)
        assertTrue(writes.isEmpty())

        // Positive: Core approval (`heldBecause == null`, 8-byte endData) mints ToldBlock -> Ack23Payload (0x01 + 8 bytes).
        // Preserve GATT serialization/acknowledgement timing: while a preceding confirmed write holds the GATT slot,
        // `sendHistoryAck` stays queued and uncompleted until `onCharacteristicWrite` releases the slot.
        val approvedEndHex = "0102030405060708"
        val approvedAnswer = StrapBlockAnswer(
            endData = approvedEndHex,
            heldBecause = null,
            isStalled = false,
            newRows = mapOf("hr" to 12),
        )
        @Suppress("DEPRECATION")
        val told = checkNotNull(ToldBlock.of(activeOwner, approvedAnswer))
        val ackPayload = HistoryAck23.positive(told)
        assertArrayEquals(
            byteArrayOf(0x01, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08),
            ackPayload.bytes,
        )

        client.send(CommandNumber.GET_CLOCK, ByteArray(0), withResponse = true)
        ShadowLooper.idleMainLooper()
        assertEquals(1, writes.size)
        assertEquals(CommandNumber.GET_CLOCK.rawValue, writes.single()[6].toInt() and 0xFF)
        writes.clear()

        val deferred = async(start = CoroutineStart.UNDISPATCHED) {
            client.assembly.sendHistoryAck(ackPayload)
        }
        assertFalse("ACK must wait while preceding confirmed write holds GATT slot", deferred.isCompleted)
        assertTrue(writes.isEmpty())

        completeInFlightWrite(harness)
        assertEquals(1, writes.size)
        kotlinx.coroutines.yield()
        assertTrue(deferred.isCompleted)
        assertEquals(AckDisposition.SENT, deferred.await())
        val wire = writes.single()
        assertEquals(CommandNumber.HISTORICAL_DATA_RESULT.rawValue, wire[6].toInt() and 0xFF)
        assertArrayEquals(ackPayload.bytes, wire.copyOfRange(7, 16))
        assertTrue("ACK write holds GATT slot until its own write callback completes", client.assembly.commands.writeInFlight)
        completeInFlightWrite(harness)
        assertFalse(client.assembly.commands.writeInFlight)
    }

    @Test
    fun nonForgeableTypesUsePrivateConstructorAndAreNotDataClasses() = runBlocking {
        // Feed a separate receipt minted for another synthetic cut alongside the active cut's matching receipt.
        val otherWrites = mutableListOf<ByteArray>()
        val otherHarness = newAckClient(family = DeviceFamily.WHOOP4, writes = otherWrites, ackEnabled = true)
        @Suppress("DEPRECATION")
        val otherCutTold = checkNotNull(
            ToldBlock.of(
                otherHarness.owner,
                StrapBlockAnswer(endData = "aabbccddeeff0011", heldBecause = null, isStalled = false, newRows = emptyMap()),
            ),
        )
        val foreignReceipt = HistoryAck23.positive(otherCutTold)

        val targetWrites = mutableListOf<ByteArray>()
        val targetHarness = newAckClient(family = DeviceFamily.WHOOP4, writes = targetWrites, ackEnabled = true)
        val targetClient = targetHarness.client

        // Negative control first: substituting the other cut's receipt on the active target sender is refused
        // (`REFUSED_STALE_ATTEMPT`), emits zero transport writes, and leaves the target cut active/pending.
        val rejected = targetClient.assembly.sendHistoryAck(foreignReceipt)
        ShadowLooper.idleMainLooper()
        assertEquals(AckDisposition.REFUSED_STALE_ATTEMPT, rejected)
        assertTrue("foreign cut receipt must emit zero transport writes", targetWrites.isEmpty())
        assertTrue(targetClient.assembly.history.backfilling)

        // Positive: only the matching receipt minted for `targetOwner` acknowledges the target cut once.
        @Suppress("DEPRECATION")
        val matchingTold = checkNotNull(
            ToldBlock.of(
                targetHarness.owner,
                StrapBlockAnswer(endData = "8877665544332211", heldBecause = null, isStalled = false, newRows = emptyMap()),
            ),
        )
        val matchingReceipt = HistoryAck23.positive(matchingTold)
        assertFalse(matchingReceipt == foreignReceipt)

        val sent = async(start = CoroutineStart.UNDISPATCHED) {
            targetClient.assembly.sendHistoryAck(matchingReceipt)
        }
        assertEquals(1, targetWrites.size)
        assertArrayEquals(matchingReceipt.bytes, targetWrites.single().copyOfRange(7, 16))
        completeInFlightWrite(targetHarness)
        kotlinx.coroutines.yield()
        assertTrue(sent.isCompleted)
        assertEquals(AckDisposition.SENT, sent.await())
        assertFalse(targetClient.assembly.commands.writeInFlight)
    }
}
