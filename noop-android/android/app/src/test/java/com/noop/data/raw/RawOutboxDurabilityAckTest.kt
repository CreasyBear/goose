package com.noop.data.raw

import com.noop.ble.gatt.GattOps

import android.os.Looper
import android.app.Application
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import com.noop.ble.HistoryCoreStandIn
import com.noop.ble.HistorySync
import com.noop.ble.WhoopBleClient
import com.noop.ble.give
import com.noop.ble.ClockRef
import com.noop.ble.offload.InMemoryHistoryOffloadLedger
import com.noop.ble.offload.OffloadAttempt
import com.noop.ble.offload.OffloadMode
import com.noop.ble.offload.RawArchiveResult
import com.noop.ble.offload.RawOutboxChunkArchive
import com.noop.protocol.CommandNumber
import com.noop.protocol.Crc
import com.noop.protocol.DeviceFamily
import com.noop.protocol.MetadataType
import com.noop.prefs.NoopPrefs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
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
import java.io.IOException
import java.util.UUID

/**
 * Verifies the fsync-before-ACK durability contract in [WhoopBleClient] / [HistorySync] (issue #65):
 * 1. With ACK 23 OFF (fresh install default): raw chunks ARE durably persisted to [RawOutboxStore]
 *    and ZERO opcode-23 frames are sent on the wire.
 * 2. With ACK 23 ON (owner-enabled): raw chunks MUST be durably committed to [RawOutboxStore]
 *    STRICTLY BEFORE any opcode-23 ACK frame is written to the GATT transport.
 * 3. Any raw archive write failure (disk full, I/O error, content conflict) AND any mandatory
 *    core archive failure MUST withhold ACK and latch across all later ENDs, including empty ones.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class RawOutboxDurabilityAckTest {
    @get:org.junit.Rule val historyAckOffered = com.noop.ble.HistoryAckOffered()

    private class RecordingOps(
        private val family: DeviceFamily,
        val writes: MutableList<ByteArray>,
        val timeline: MutableList<String>,
        val complete: (BluetoothGattCharacteristic) -> Unit,
    ) : GattOps {
        override fun writeCharacteristicCompat(
            ch: BluetoothGattCharacteristic,
            value: ByteArray,
            writeType: Int,
        ): Boolean {
            writes += value.copyOf()
            val idx = if (family == DeviceFamily.WHOOP5) 10 else 6
            if (value.size > idx && (value[idx].toInt() and 0xFF) == CommandNumber.HISTORICAL_DATA_RESULT.rawValue) {
                timeline += "ACK_23"
            }
            android.os.Handler(Looper.getMainLooper()).post { complete(ch) }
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

    private fun setField(client: WhoopBleClient, name: String, value: Any?) {
        com.noop.ble.BleTestAccess.setField(client, name, value)
    }

    private fun getField(client: WhoopBleClient, name: String): Any? =
        com.noop.ble.BleTestAccess.getField<Any?>(client, name)

    private fun buildClient(
        family: DeviceFamily,
        writes: MutableList<ByteArray>,
        timeline: MutableList<String>,
        outbox: RawOutboxStore,
    ): WhoopBleClient {
        val c = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        setField(c, "gatt", gatt)
        setField(c, "gattOps", RecordingOps(family, writes, timeline) { ch ->
            c.assembly.decoder.gattCallback.onCharacteristicWrite(gatt, ch, BluetoothGatt.GATT_SUCCESS)
        })
        setField(c, "cmdCharacteristic", BluetoothGattCharacteristic(UUID.randomUUID(), 0, 0))
        setField(c, "connectedFamily", family)
        c.historyCore = HistoryCoreStandIn()
        c.historyOffloadLedger = InMemoryHistoryOffloadLedger()
        c.rawOutbox = outbox
        return c
    }

    private fun beginAttempt(client: WhoopBleClient, sync: HistorySync, family: DeviceFamily) {
        val ctx = RuntimeEnvironment.getApplication()
        val generation = (getField(client, "offloadGeneration") as java.util.concurrent.atomic.AtomicInteger).incrementAndGet()
        val mode = if (NoopPrefs.historyAckEnabled(ctx)) OffloadMode.ACK else OffloadMode.PEEK
        val attempt = client.historyOffloadLedger.startAttempt(
            OffloadAttempt(deviceKey = "synthetic", sessionSeq = generation, trigger = "manual",
                family = family.name.lowercase(), mode = mode, startedAtMs = 0L),
        )
        setField(client, "backfilling", true)
        setField(client, "activeOffloadAttemptId", attempt)
        setField(client, "activeOffloadMode", mode)
        setField(client, "offloadAckRevision", NoopPrefs.historyAckRevision())
        sync.begin(family, attemptId = attempt, generation = generation, mayTell = mode == OffloadMode.ACK)
    }

    private fun completeAllWrites(c: WhoopBleClient) {
        val queue = getField(c, "writeQueue") as java.util.Queue<*>
        val scheduler = org.robolectric.Shadows.shadowOf(Looper.getMainLooper())
        repeat(32) {
            scheduler.idleFor(5, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (queue.isEmpty() && getField(c, "pendingRetry") == null && getField(c, "writeInFlight") == false) return
        }
        throw AssertionError("BLE writes did not settle after 32 scheduler ticks")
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
        f[0] = 0xAA.toByte()
        f[1] = 0x01
        val decl = size - 8
        f[2] = (decl and 0xFF).toByte()
        f[3] = ((decl shr 8) and 0xFF).toByte()
        val h = Crc.crc16Modbus(f, 0, 6)
        f[6] = (h and 0xFF).toByte()
        f[7] = ((h shr 8) and 0xFF).toByte()
        putU32(f, size - 4, Crc.crc32(f, 8, size - 4))
        return f
    }

    private fun syntheticChunk(family: DeviceFamily, trim: Long): List<ByteArray> {
        val unix = 1_700_000_000L + trim
        return if (family == DeviceFamily.WHOOP5) {
            listOf(
                whoop5Frame(33) { it[8] = 56; it[10] = MetadataType.HISTORY_START.rawValue.toByte() },
                whoop5Frame(40) { it[8] = 47; it[9] = 1; it[11] = (trim and 0xFF).toByte() },
                whoop5Frame(33) {
                    it[8] = 56
                    it[10] = MetadataType.HISTORY_END.rawValue.toByte()
                    putU32(it, 11, unix)
                    putU32(it, 21, trim)
                },
            )
        } else {
            listOf(
                whoop4Frame(ByteArray(3 + 14).also { it[0] = 49; it[2] = MetadataType.HISTORY_START.rawValue.toByte() }),
                whoop4Frame(ByteArray(3 + 20).also { it[0] = 47; it[1] = 1; it[3] = (trim and 0xFF).toByte() }),
                whoop4Frame(
                    ByteArray(3 + 18).also {
                        it[0] = 49
                        it[2] = MetadataType.HISTORY_END.rawValue.toByte()
                        putU32(it, 3, unix)
                        putU32(it, 3 + 10, trim)
                    },
                ),
            )
        }
    }

    private fun emptyEndFrame(family: DeviceFamily, trim: Long): ByteArray {
        val unix = 1_700_000_000L + trim
        return if (family == DeviceFamily.WHOOP5) {
            whoop5Frame(33) {
                it[8] = 56
                it[10] = MetadataType.HISTORY_END.rawValue.toByte()
                putU32(it, 11, unix)
                putU32(it, 21, trim)
            }
        } else {
            whoop4Frame(
                ByteArray(3 + 18).also {
                    it[0] = 49
                    it[2] = MetadataType.HISTORY_END.rawValue.toByte()
                    putU32(it, 3, unix)
                    putU32(it, 3 + 10, trim)
                },
            )
        }
    }

    private fun ackCount(writes: List<ByteArray>, family: DeviceFamily): Int {
        val idx = if (family == DeviceFamily.WHOOP5) 10 else 6
        return writes.count {
            it.size > idx && (it[idx].toInt() and 0xFF) == CommandNumber.HISTORICAL_DATA_RESULT.rawValue
        }
    }

    @Test
    fun rawOutboxCommitsBeforeAck23AndPreservesDefaultOffGate() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        for (family in DeviceFamily.entries) {
            NoopPrefs.of(ctx).edit().clear().commit()
            assertFalse("ACK 23 must stay off by default", NoopPrefs.historyAckEnabled(ctx))

            val dbName = "durability_ack_${family.name}_${UUID.randomUUID()}.db"
            val backing = SqliteRawOutbox(ctx, dbName)
            val timeline = mutableListOf<String>()
            val trackedOutbox = object : RawOutboxStore by backing {
                override suspend fun enqueueRawBatch(meta: RawBatchMeta, frames: List<ByteArray>): RawBatchMeta {
                    val saved = backing.enqueueRawBatch(meta, frames)
                    timeline += "RAW_COMMIT:${saved.batchId}"
                    return saved
                }
            }
            val writes = mutableListOf<ByteArray>()
            val client = buildClient(family, writes, timeline, trackedOutbox)
            val sync = getField(client, "sync") as HistorySync

            try {
                // Phase 1: ACK 23 default OFF -> raw frames durably stored, ZERO ACK 23 writes.
                beginAttempt(client, sync, family)
                val chunk1 = syntheticChunk(family, 501L)
                val expectedId1 = "hist-my-whoop-501-${RawOutboxCodec.sha256Hex(chunk1[1]).take(8)}"
                for (f in chunk1) sync.give(f)
                completeAllWrites(client)
                assertEquals("zero ACKs while default-off ($family)", 0, ackCount(writes, family))
                assertEquals(listOf("RAW_COMMIT:$expectedId1"), timeline)
                val saved1 = backing.rawFrames(expectedId1)
                assertEquals(1, saved1.size)
                assertArrayEquals(chunk1[1], saved1[0])
                assertTrue(
                    "the raw copy may be thinned out once the rows are stored as well ($family)",
                    backing.batchMeta(expectedId1)?.syncedAt != null,
                )

                // Phase 2: Owner enables ACK 23 -> RAW_COMMIT must precede ACK_23 on every chunk.
                timeline.clear()
                NoopPrefs.setHistoryAckEnabled(ctx, true)
                beginAttempt(client, sync, family)
                val chunk2 = syntheticChunk(family, 502L)
                val expectedId2 = "hist-my-whoop-502-${RawOutboxCodec.sha256Hex(chunk2[1]).take(8)}"
                for (f in chunk2) sync.give(f)
                completeAllWrites(client)
                assertEquals("one ACK when owner-enabled ($family)", 1, ackCount(writes, family))
                assertEquals(
                    listOf("RAW_COMMIT:$expectedId2", "ACK_23"),
                    timeline,
                )
            } finally {
                client.shutdown()
                backing.close()
            }
        }
    }

    @Test
    fun aRawCopyThatCannotBeWrittenWithholdsAckAndLatchesLaterEmptyEnds() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        for (family in DeviceFamily.entries) {
            NoopPrefs.of(ctx).edit().clear().commit()
            NoopPrefs.setHistoryAckEnabled(ctx, true)

            val failingOutbox = object : RawOutboxStore by InMemoryRawOutbox() {
                override suspend fun enqueueRawBatch(meta: RawBatchMeta, frames: List<ByteArray>): RawBatchMeta {
                    throw IOException("simulated disk full during fsync")
                }
            }
            val writes = mutableListOf<ByteArray>()
            val timeline = mutableListOf<String>()
            val client = buildClient(family, writes, timeline, failingOutbox)
            val sync = getField(client, "sync") as HistorySync

            try {
                beginAttempt(client, sync, family)
                for (f in syntheticChunk(family, 601L)) sync.give(f)
                completeAllWrites(client)
                sync.give(emptyEndFrame(family, 602L))
                completeAllWrites(client)

                // A non-empty block whose raw copy failed to persist MUST hold ACK and latch across later ENDs.
                assertTrue("raw archive failure must stall the sync ($family)", sync.totals.isStalled)
                assertEquals("rawNotStored", sync.totals.heldBecause)
                assertEquals("zero ACKs when raw block could not be persisted ($family)", 0, ackCount(writes, family))
                assertEquals(0, sync.totals.framesInRawCopy)
            } finally {
                client.shutdown()
            }
        }
    }

    @Test
    fun mandatoryArchiveFailureHoldsTheNextEmptyEnd() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        for (family in DeviceFamily.entries) {
            NoopPrefs.of(context).edit().clear().commit()
            NoopPrefs.setHistoryAckEnabled(context, true)
            val writes = mutableListOf<ByteArray>()
            val client = buildClient(family, writes, mutableListOf(), InMemoryRawOutbox())
            try {
                client.historyCore = HistoryCoreStandIn().apply { holds += "notArchived" }
                val sync = client.assembly.history.sync
                beginAttempt(client, sync, family)
                for (frame in syntheticChunk(family, 701L)) sync.give(frame)
                completeAllWrites(client)
                assertEquals("notArchived", sync.totals.heldBecause)
                assertEquals(0, ackCount(writes, family))
                sync.give(emptyEndFrame(family, 702L))
                completeAllWrites(client)
                assertEquals(0, ackCount(writes, family))
            } finally {
                client.shutdown()
            }
        }
    }

    @Test
    fun sameShortBatchKeyWithDifferentFrameBoundariesIsNotAReceipt() = runBlocking {
        val backing = InMemoryRawOutbox()
        val archive = RawOutboxChunkArchive(backing)
        val meta = RawBatchMeta(
            batchId = "hist-synthetic-42", deviceId = "synthetic", clockRef = ClockRef(1, 1),
            capturedAt = 1L, startTs = 1L, endTs = 1L, frameCount = 2, byteSize = 3,
        )
        val first = listOf(byteArrayOf(1, 2), byteArrayOf(3))
        val replay = archive.archive(meta, first) as RawArchiveResult.Durable
        assertEquals(replay, archive.archive(meta, first))
        val collision = listOf(byteArrayOf(1), byteArrayOf(2, 3))
        assertEquals(RawArchiveResult.Failed("raw-archive-content-conflict"), archive.archive(meta, collision))
        val retained = backing.rawFrames(replay.receipt.batchId)
        assertEquals(first.map { it.toList() }, retained.map { it.toList() })
    }
}
