package com.noop.data.raw

import com.noop.ble.gatt.GattOps

import android.os.Looper
import android.app.Application
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import com.noop.ble.Backfiller
import com.noop.ble.WhoopBleClient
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
 * Verifies the fsync-before-ACK durability contract in [WhoopBleClient] / [Backfiller] (issue #65):
 * 1. With ACK 23 OFF (fresh install default): raw chunks ARE durably persisted to [RawOutboxStore]
 *    and ZERO opcode-23 frames are sent on the wire.
 * 2. With ACK 23 ON (owner-enabled): raw chunks MUST be durably committed to [RawOutboxStore]
 *    STRICTLY BEFORE any opcode-23 ACK frame is written to the GATT transport.
 * 3. If [RawOutboxStore.enqueueRawBatch] fails (e.g. I/O error): `persistStalled` latches and ZERO
 *    opcode-23 frames are sent (even for subsequent empty HISTORY_END chunks), so the strap retains
 *    the data.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class RawOutboxDurabilityAckTest {

    private class RecordingOps(
        private val family: DeviceFamily,
        val writes: MutableList<ByteArray>,
        val timeline: MutableList<String>,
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
        setField(c, "gatt", Shadow.newInstanceOf(BluetoothGatt::class.java))
        setField(c, "gattOps", RecordingOps(family, writes, timeline))
        setField(c, "cmdCharacteristic", BluetoothGattCharacteristic(UUID.randomUUID(), 0, 0))
        setField(c, "connectedFamily", family)
        c.coreBankedForAck = { true }
        c.historyOffloadLedger = InMemoryHistoryOffloadLedger()
        c.rawOutbox = outbox
        return c
    }

    private fun beginAttempt(client: WhoopBleClient, backfiller: Backfiller, family: DeviceFamily) {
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
        backfiller.begin(family, attemptId = attempt, generation = generation)
    }

    private fun completeAllWrites(c: WhoopBleClient) {
        val queue = getField(c, "writeQueue") as java.util.Queue<*>
        var guard = 0
        while ((queue.isNotEmpty() || getField(c, "pendingRetry") != null) && guard++ < 1000) {
            setField(c, "writeInFlight", false)
            com.noop.ble.BleTestAccess.invokeMethod(c, "drainWriteQueue", emptyArray())
        }
        setField(c, "writeInFlight", false)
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
            val backfiller = getField(client, "backfiller") as Backfiller

            try {
                // Phase 1: ACK 23 default OFF -> raw frames durably stored, ZERO ACK 23 writes.
                beginAttempt(client, backfiller, family)
                val chunk1 = syntheticChunk(family, 501L)
                val expectedId1 = "hist-my-whoop-501-${RawOutboxCodec.sha256Hex(chunk1[1]).take(8)}"
                for (f in chunk1) backfiller.ingest(f)
                completeAllWrites(client)
                assertEquals("zero ACKs while default-off ($family)", 0, ackCount(writes, family))
                assertEquals(listOf("RAW_COMMIT:$expectedId1"), timeline)
                val saved1 = backing.rawFrames(expectedId1)
                assertEquals(1, saved1.size)
                assertArrayEquals(chunk1[1], saved1[0])
                assertTrue(
                    "Backfiller must stamp syncedAt once decoded rows and raw batch commit durably ($family)",
                    backing.batchMeta(expectedId1)?.syncedAt != null,
                )

                // Phase 2: Owner enables ACK 23 -> RAW_COMMIT must precede ACK_23 on every chunk.
                timeline.clear()
                NoopPrefs.setHistoryAckEnabled(ctx, true)
                beginAttempt(client, backfiller, family)
                val chunk2 = syntheticChunk(family, 502L)
                val expectedId2 = "hist-my-whoop-502-${RawOutboxCodec.sha256Hex(chunk2[1]).take(8)}"
                for (f in chunk2) backfiller.ingest(f)
                completeAllWrites(client)
                assertEquals("one ACK when owner-enabled ($family)", 1, ackCount(writes, family))
                assertEquals(
                    listOf("RAW_COMMIT:$expectedId2", "ACK_23"),
                    timeline,
                )
            } finally {
                backing.close()
            }
        }
    }

    @Test
    fun rawOutboxCommitFailureHoldsAck23EvenWhenOwnerEnabled() = runBlocking {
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
            val backfiller = getField(client, "backfiller") as Backfiller

            beginAttempt(client, backfiller, family)
            for (f in syntheticChunk(family, 601L)) backfiller.ingest(f)
            // Even a subsequent empty metadata-only END must stay blocked once persistStalled latches.
            backfiller.ingest(emptyEndFrame(family, 602L))
            completeAllWrites(client)

            assertTrue("persistStalled must latch on raw outbox failure ($family)", backfiller.persistStalled)
            assertEquals("zero ACK 23 writes allowed after raw outbox failure ($family)", 0, ackCount(writes, family))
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
