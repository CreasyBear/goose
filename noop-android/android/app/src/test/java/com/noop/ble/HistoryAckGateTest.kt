package com.noop.ble

import com.noop.ble.gatt.GattOps

import android.os.Looper
import android.app.Application
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import com.noop.ble.offload.OffloadAttempt
import com.noop.ble.offload.OffloadMode
import com.noop.ble.offload.InMemoryHistoryOffloadLedger
import com.noop.ble.offload.AckDisposition
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import com.noop.protocol.CommandNumber
import com.noop.protocol.Crc
import com.noop.protocol.MetadataType
import kotlinx.coroutines.runBlocking
import com.noop.protocol.DeviceFamily
import com.noop.prefs.NoopPrefs
import org.junit.Assert.assertEquals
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
 * History acknowledgement (HISTORICAL_DATA_RESULT, 23) is off in a fresh install. A fake GATT transport sees a
 * synthetic HISTORY_START / data record / HISTORY_END sequence fed through Backfiller.ingest: zero 23 frames by default, exactly one per chunk once the owner's
 * setting (the same call the confirmed Test Centre action makes) is on, and zero again once it is turned off.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class HistoryAckGateTest {

    private class CapturingOps(val writes: MutableList<ByteArray>) : GattOps {
        var accept = true
        override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Boolean {
            writes += value.copyOf()
            return accept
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

    private fun client(family: DeviceFamily, writes: MutableList<ByteArray>): WhoopBleClient {
        val c = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        set(c, "gatt", Shadow.newInstanceOf(BluetoothGatt::class.java))
        set(c, "gattOps", CapturingOps(writes))
        set(c, "cmdCharacteristic", BluetoothGattCharacteristic(UUID.randomUUID(), 0, 0))
        set(c, "connectedFamily", family)
        c.coreBankedForAck = { true }
        c.historyOffloadLedger = InMemoryHistoryOffloadLedger()
        return c
    }

    private fun ackFrames(writes: List<ByteArray>, family: DeviceFamily): Int {
        val idx = if (family == DeviceFamily.WHOOP5) 10 else 6
        return writes.count { it.size > idx && (it[idx].toInt() and 0xFF) == CommandNumber.HISTORICAL_DATA_RESULT.rawValue }
    }

    private fun putU32(f: ByteArray, off: Int, v: Long) {
        for (k in 0..3) f[off + k] = ((v shr (8 * k)) and 0xFF).toByte()
    }

    private fun whoop4Frame(inner: ByteArray): ByteArray {
        val len = inner.size + 4
        val out = ByteArray(inner.size + 8)
        out[0] = 0xAA.toByte()
        out[1] = (len and 0xFF).toByte()
        out[2] = ((len shr 8) and 0xFF).toByte()
        out[3] = Crc.crc8(byteArrayOf(out[1], out[2])).toByte()
        inner.copyInto(out, 4)
        putU32(out, len, Crc.crc32(inner))
        return out
    }

    private fun whoop5Frame(size: Int, fill: (ByteArray) -> Unit): ByteArray {
        val f = ByteArray(size)
        fill(f)
        f[0] = 0xAA.toByte(); f[1] = 0x01
        val decl = size - 8
        f[2] = (decl and 0xFF).toByte(); f[3] = ((decl shr 8) and 0xFF).toByte()
        val h = Crc.crc16Modbus(f, 0, 6)
        f[6] = (h and 0xFF).toByte(); f[7] = ((h shr 8) and 0xFF).toByte()
        putU32(f, size - 4, Crc.crc32(f, 8, size - 4))
        return f
    }

    /** HISTORY_START, one data record, HISTORY_END (trim [trim]) as the strap frames them for [family]. */
    private fun chunk(family: DeviceFamily, trim: Long): List<ByteArray> {
        val unix = 1_700_000_000L + trim
        return if (family == DeviceFamily.WHOOP5) listOf(
            whoop5Frame(33) { it[8] = 56; it[10] = MetadataType.HISTORY_START.rawValue.toByte() },
            whoop5Frame(40) { it[8] = 47; it[9] = 1 },
            whoop5Frame(33) { it[8] = 56; it[10] = MetadataType.HISTORY_END.rawValue.toByte(); putU32(it, 11, unix); putU32(it, 21, trim) },
        ) else listOf(
            whoop4Frame(ByteArray(3 + 14).also { it[0] = 49; it[2] = MetadataType.HISTORY_START.rawValue.toByte() }),
            whoop4Frame(ByteArray(3 + 20).also { it[0] = 47; it[1] = 1 }),
            whoop4Frame(ByteArray(3 + 18).also {
                it[0] = 49; it[2] = MetadataType.HISTORY_END.rawValue.toByte()
                putU32(it, 3, unix); putU32(it, 3 + 10, trim)
            }),
        )
    }

    private fun openAttempt(client: WhoopBleClient, family: DeviceFamily): com.noop.ble.offload.HistoryAttemptIdentity {
        val ctx = RuntimeEnvironment.getApplication()
        val generation = (field(client, "offloadGeneration") as java.util.concurrent.atomic.AtomicInteger).incrementAndGet()
        val mode = if (NoopPrefs.historyAckEnabled(ctx)) OffloadMode.ACK else OffloadMode.PEEK
        val id = client.historyOffloadLedger.startAttempt(
            OffloadAttempt(deviceKey = "synthetic", sessionSeq = generation, trigger = "manual",
                family = family.name.lowercase(), mode = mode, startedAtMs = 0L),
        )
        set(client, "backfilling", true)
        set(client, "activeOffloadAttemptId", id)
        set(client, "activeOffloadMode", mode)
        set(client, "offloadAckRevision", NoopPrefs.historyAckRevision())
        val backfiller = field(client, "backfiller") as Backfiller
        backfiller.begin(family, attemptId = id, generation = generation)
        return checkNotNull(backfiller.activeIdentity)
    }

    /** Replay [chunks] synthetic chunks through the client's real offload path (Backfiller.ingest -> ackTrim -> send). */
    private fun replay(c: WhoopBleClient, family: DeviceFamily, chunks: Int, firstTrim: Long) {
        val backfiller: Backfiller = BleTestAccess.getField(c, "backfiller")
        openAttempt(c, family)
        runBlocking {
            for (i in 0 until chunks) {
                for (frame in chunk(family, firstTrim + i)) backfiller.ingest(frame)
                completeAllWrites(c)
            }
        }
    }

    private fun field(c: WhoopBleClient, name: String): Any? =
        BleTestAccess.getField<Any?>(c, name)

    /**
     * Stand in for the stack's write-completion callback: free the slot and drain until nothing is queued, so every
     * frame the client enqueued reaches the transport and is counted (a duplicate ack cannot hide in the queue).
     */
    private fun completeAllWrites(c: WhoopBleClient) {
        val queue = field(c, "writeQueue") as java.util.Queue<*>
        var guard = 0
        while ((queue.isNotEmpty() || field(c, "pendingRetry") != null) && guard++ < 1000) {
            set(c, "writeInFlight", false)
            c.assembly.drainWriteQueue()
        }
        set(c, "writeInFlight", false)
        assertTrue("write queue not drained", queue.isEmpty() && field(c, "pendingRetry") == null)
    }

    @Test
    fun freshInstallWritesNoAckAndOwnerActionWritesOnePerChunk() {
        val ctx = RuntimeEnvironment.getApplication()
        for (family in DeviceFamily.entries) {
            NoopPrefs.of(ctx).edit().clear().commit()
            assertFalse(NoopPrefs.historyAckEnabled(ctx))
            val writes = mutableListOf<ByteArray>()
            val c = client(family, writes)

            replay(c, family, 5, 100)
            // The gate is in send() too: a direct 23 is refused while off.
            c.send(CommandNumber.HISTORICAL_DATA_RESULT, byteArrayOf(1), withResponse = true)
            completeAllWrites(c)
            assertEquals("acks written by default on $family", 0, ackFrames(writes, family))

            NoopPrefs.setHistoryAckEnabled(ctx, true)
            replay(c, family, 5, 200)
            assertEquals("acks with the setting on, $family", 5, ackFrames(writes, family))

            NoopPrefs.setHistoryAckEnabled(ctx, false)
            replay(c, family, 3, 300)
            assertEquals("acks after turning it off, $family", 5, ackFrames(writes, family))
        }
    }

    @Test
    fun declinedTransportLeavesOnlyTheLocalCursorAndDoesNotRetry() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.setHistoryAckEnabled(ctx, true)
        val cursors = ctx.getSharedPreferences("noop_backfill_cursors", android.content.Context.MODE_PRIVATE)
        cursors.edit().clear().commit()
        val writes = mutableListOf<ByteArray>()
        val c = client(DeviceFamily.WHOOP5, writes)
        (field(c, "gattOps") as CapturingOps).accept = false
        replay(c, DeviceFamily.WHOOP5, 1, 400L)
        assertEquals(1, ackFrames(writes, DeviceFamily.WHOOP5))
        assertEquals(400L, cursors.getLong(Backfiller.LAST_END_SEEN_CURSOR, -1))
        assertFalse(cursors.contains(Backfiller.LAST_ACK_SENT_CURSOR))
        assertEquals("transport_declined", c.historyOffloadLedger.latestAttempt()!!.chunkRows.single().ackDisposition)
    }

    @Test
    fun directSendHistoricalDataResultRefusedEvenWhenAckOnAndFailureAckUsesSameGate() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        for (family in DeviceFamily.entries) {
            NoopPrefs.of(ctx).edit().clear().commit()
            NoopPrefs.setHistoryAckEnabled(ctx, true)
            val writes = mutableListOf<ByteArray>()
            val c = client(family, writes)
            val owner = openAttempt(c, family)

            // Direct send(23, ...) MUST be refused even when ACK 23 is ON!
            c.send(CommandNumber.HISTORICAL_DATA_RESULT, byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9), withResponse = true)
            completeAllWrites(c)
            assertEquals("direct send(23) must be refused even when ACK ON ($family)", 0, ackFrames(writes, family))

            // Build a WithheldChunk and failure ACK [0x00, 0x00] behind the exact same gate.
            val withheld = com.noop.ble.offload.ChunkCommitter.commit(
                owner = owner, activeOwner = owner, activeGeneration = owner.generation,
                chunkIndex = 1,
                token = null,
                frameCount = 1,
                rejectedCount = 0,
                receipts = com.noop.ble.offload.DurabilityReceipts(emptyMap()),
            ) as com.noop.ble.offload.WithheldChunk
            val failPayload = com.noop.ble.offload.HistoryAck23.failure(withheld)

            // Gate OFF -> failure ACK refused (0 writes).
            NoopPrefs.setHistoryAckEnabled(ctx, false)
            assertEquals(com.noop.ble.offload.AckDisposition.REFUSED_GATE_OFF, c.sendHistoryAck(failPayload))
            completeAllWrites(c)
            assertEquals("failure ACK must be refused when gate OFF ($family)", 0, ackFrames(writes, family))

            // Gate ON -> failure ACK [00 00] admitted through sendHistoryAck.
            NoopPrefs.setHistoryAckEnabled(ctx, true)
            val confirmed = openAttempt(c, family)
            val confirmedPayload = com.noop.ble.offload.HistoryAck23.failure(
                com.noop.ble.offload.ChunkCommitter.commit(
                    confirmed, confirmed, confirmed.generation,
                    1, null, 0, 0, com.noop.ble.offload.DurabilityReceipts(emptyMap()),
                ) as com.noop.ble.offload.WithheldChunk,
            )
            assertEquals(AckDisposition.SENT, c.sendHistoryAck(confirmedPayload))
            completeAllWrites(c)
            assertEquals("failure ACK admitted when gate ON ($family)", 1, ackFrames(writes, family))
            val wire = writes.single()
            val paramStart = if (family == DeviceFamily.WHOOP5) 11 else 7
            assertEquals(listOf<Byte>(0, 0), wire.copyOfRange(paramStart, paramStart + 2).toList())

            // Stale generation -> refused before enqueue.
            assertEquals(AckDisposition.REFUSED_STALE_ATTEMPT, c.sendHistoryAck(failPayload))

            val originalGatt = field(c, "gatt")
            set(c, "writeInFlight", true)
            val staleLink = async(start = CoroutineStart.UNDISPATCHED) { c.sendHistoryAck(confirmedPayload) }
            try {
                assertFalse(staleLink.isCompleted)
                set(c, "gatt", Shadow.newInstanceOf(BluetoothGatt::class.java))
                completeAllWrites(c)
                assertEquals(AckDisposition.REFUSED_STALE_ATTEMPT, staleLink.await())
                assertEquals(1, ackFrames(writes, family))
            } finally {
                staleLink.cancel()
                set(c, "gatt", originalGatt)
            }

            // Queue-time revocation: enqueue while writeInFlight=true, then disable ACK before drain -> dropped!
            set(c, "writeInFlight", true)
            val queued = async(start = CoroutineStart.UNDISPATCHED) { c.sendHistoryAck(confirmedPayload) }
            try {
                assertFalse("enqueue is not SENT", queued.isCompleted)
                NoopPrefs.setHistoryAckEnabled(ctx, false)
                NoopPrefs.setHistoryAckEnabled(ctx, true)
                completeAllWrites(c)
                assertEquals(AckDisposition.REFUSED_GATE_OFF, queued.await())
                assertEquals("revoked ACK must stay dropped after re-enabling ($family)", 1, ackFrames(writes, family))
            } finally {
                queued.cancel()
            }
        }
    }
}
