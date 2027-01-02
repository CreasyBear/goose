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
 * synthetic HISTORY_START / data record / HISTORY_END sequence fed through [HistorySync.ingest]: zero 23 frames by default, exactly one per chunk once the owner's
 * setting is on, zero again once it is turned off, and zero while the choice is not offered.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class HistoryAckGateTest {
    @get:org.junit.Rule val historyAckOffered = HistoryAckOffered()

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

    private fun client(
        family: DeviceFamily,
        writes: MutableList<ByteArray>,
        admission: com.noop.ProcessWriterAdmission? = null,
        core: HistoryCoreStandIn = HistoryCoreStandIn(),
    ): WhoopBleClient {
        val c = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper(), writerAdmission = admission)
        set(c, "gatt", Shadow.newInstanceOf(BluetoothGatt::class.java))
        set(c, "gattOps", CapturingOps(writes))
        set(c, "cmdCharacteristic", BluetoothGattCharacteristic(UUID.randomUUID(), 0, 0))
        set(c, "connectedFamily", family)
        c.historyCore = core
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
        val sync = field(client, "sync") as HistorySync
        sync.begin(family, attemptId = id, generation = generation, mayTell = mode == OffloadMode.ACK)
        return checkNotNull(sync.activeIdentity)
    }

    /** Replay [chunks] synthetic chunks through the client's real offload path ([HistorySync.ingest], [sendHistoryAck], the queue of writes). */
    private fun replay(c: WhoopBleClient, family: DeviceFamily, chunks: Int, firstTrim: Long) {
        val sync: HistorySync = BleTestAccess.getField(c, "sync")
        openAttempt(c, family)
        runBlocking {
            for (i in 0 until chunks) {
                for (frame in chunk(family, firstTrim + i)) sync.give(frame)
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

    /** The choice is not offered, and an older build stored a yes. It is kept, and it sends nothing, by either way out. */
    @Test
    fun aStoredYesSendsNothingWhileTheChoiceIsNotOffered() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.historyAckOffered = false
        for (family in DeviceFamily.entries) {
            NoopPrefs.of(ctx).edit().clear().commit()
            NoopPrefs.setHistoryAckEnabled(ctx, true)
            val writes = mutableListOf<ByteArray>()
            val c = client(family, writes)
            replay(c, family, 5, 100)
            c.send(CommandNumber.HISTORICAL_DATA_RESULT, byteArrayOf(1), withResponse = true)
            completeAllWrites(c)
            assertEquals("$family", 0, ackFrames(writes, family))
            assertEquals("$family", com.noop.prefs.StrapMemoryChoice.ON, NoopPrefs.strapMemoryChoice(ctx))
        }
        NoopPrefs.historyAckOffered = true
        assertTrue("and it counts again once the choice is offered", NoopPrefs.historyAckEnabled(ctx))
    }

    /**
     * After the core's store was replaced (CoreStoreLatch) a history chunk is refused at admission, as the app wires it
     * (NoopApplication: the latch counts as a quarantine): it is aborted before any sink and no 23 leaves, so the strap keeps
     * the chunk and sends it again after the restart.
     */
    @Test
    fun aChunkRefusedByTheStoreLatchIsNeverAcknowledged() {
        val ctx = RuntimeEnvironment.getApplication()
        for (family in DeviceFamily.entries) {
            NoopPrefs.of(ctx).edit().clear().commit()
            NoopPrefs.setHistoryAckEnabled(ctx, true)
            val latch = com.noop.core.CoreStoreLatch()
            val admission = com.noop.ProcessWriterAdmission(isRecoveryQuarantined = { latch.refusesWrites })
            val writes = mutableListOf<ByteArray>()
            val c = client(family, writes, admission)
            replay(c, family, 1, 500)
            assertEquals("open latch: the chunk is acknowledged, $family", 1, ackFrames(writes, family))
            latch.replacing()
            replay(c, family, 2, 600)
            assertEquals("latched: no acknowledgement, $family", 1, ackFrames(writes, family))
        }
    }

    /** The latch refuses live heart rate as well. Those readings were out of the buffer by then, and nobody had them. */
    @Test
    fun liveHeartRateTheStoreRefusesGoesBackToItsBuffer() {
        val latch = com.noop.core.CoreStoreLatch()
        val admission = com.noop.ProcessWriterAdmission(isRecoveryQuarantined = { latch.refusesWrites })
        val c = client(DeviceFamily.WHOOP5, mutableListOf(), admission)
        val core = LiveStoreStandIn()
        com.noop.core.CoreRecord.callSeam = core::answer
        try {
            latch.replacing()
            c.assembly.ingestStandardHr(72, emptyList(), com.noop.protocol.StandardHrContact.SUPPORTED_DETECTED,
                1_760_000_010_000L, DeviceFamily.WHOOP5, "strap")
            runBlocking { c.assembly.flushStandardHr() }
            waitUntil("the reading is back") { c.waitingReadings().flatMap { it.readings }.map { it.bpm } == listOf(72) }
            assertTrue("the core was not asked to write", core.asked.isEmpty())
        } finally {
            com.noop.core.CoreRecord.callSeam = null
        }
    }

    /** The core holds these blocks, and nothing here answers in its place. */
    @Test
    fun aChunkTheCoreDidNotTakeIsNeverAcknowledged() {
        val ctx = RuntimeEnvironment.getApplication()
        for (family in DeviceFamily.entries) {
            NoopPrefs.of(ctx).edit().clear().commit()
            NoopPrefs.setHistoryAckEnabled(ctx, true)
            val writes = mutableListOf<ByteArray>()
            val core = HistoryCoreStandIn().apply { holds += listOf("cursorNotStored", "earlierBlockHeld") }
            replay(client(family, writes, core = core), family, 2, 700)
            assertEquals("acknowledged without the core, $family", 0, ackFrames(writes, family))
        }
    }

    @Test
    fun aDeclinedTransportIsNotCountedAndNotTriedAgain() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.setHistoryAckEnabled(ctx, true)
        val writes = mutableListOf<ByteArray>()
        val c = client(DeviceFamily.WHOOP5, writes)
        (field(c, "gattOps") as CapturingOps).accept = false
        replay(c, DeviceFamily.WHOOP5, 1, 400L)
        assertEquals(1, ackFrames(writes, DeviceFamily.WHOOP5))
        assertEquals(0, (field(c, "sync") as HistorySync).totals.told)
        assertEquals("transport_declined", c.historyOffloadLedger.latestAttempt()!!.chunkRows.single().ackDisposition)
    }

    @Test
    fun aDirectSendIsRefusedAndAnAcknowledgementIsAskedAboutAtEachStepOfItsWay() = runBlocking {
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

            fun ackFor(owner: com.noop.ble.offload.HistoryAttemptIdentity) = com.noop.ble.offload.HistoryAck23.positive(checkNotNull(
                com.noop.ble.offload.ToldBlock.of(owner, com.noop.core.StrapBlockAnswer(endData = "0102030405060708", heldBecause = null))))
            val stale = ackFor(owner)

            NoopPrefs.setHistoryAckEnabled(ctx, false)
            assertEquals(com.noop.ble.offload.AckDisposition.REFUSED_GATE_OFF, c.sendHistoryAck(stale))
            completeAllWrites(c)
            assertEquals("refused when the gate is off ($family)", 0, ackFrames(writes, family))

            NoopPrefs.setHistoryAckEnabled(ctx, true)
            val confirmedPayload = ackFor(openAttempt(c, family))
            assertEquals(AckDisposition.SENT, c.sendHistoryAck(confirmedPayload))
            completeAllWrites(c)
            assertEquals("sent when the gate is on ($family)", 1, ackFrames(writes, family))
            val wire = writes.single()
            val paramStart = if (family == DeviceFamily.WHOOP5) 11 else 7
            assertEquals(listOf<Byte>(1, 1, 2, 3, 4, 5, 6, 7, 8), wire.copyOfRange(paramStart, paramStart + 9).toList())

            // Stale generation -> refused before enqueue.
            assertEquals(AckDisposition.REFUSED_STALE_ATTEMPT, c.sendHistoryAck(stale))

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

    /** B1: Production offers the choice (`historyAckOffered == true`), while default `historyAckEnabled` stays `false` (`NOT_ASKED`). */
    @Test
    fun historyAckIsOfferedByDefaultWhileFreshPreferenceStaysFalse() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        assertTrue("Production offers history ACK choice by default", NoopPrefs.historyAckOffered)
        assertEquals(com.noop.prefs.StrapMemoryChoice.NOT_ASKED, NoopPrefs.strapMemoryChoice(ctx))
        assertFalse("Default historyAckEnabled must remain false until wearer opts in", NoopPrefs.historyAckEnabled(ctx))

        NoopPrefs.setHistoryAckEnabled(ctx, false)
        assertEquals(com.noop.prefs.StrapMemoryChoice.OFF, NoopPrefs.strapMemoryChoice(ctx))
        assertFalse(NoopPrefs.historyAckEnabled(ctx))

        NoopPrefs.setHistoryAckEnabled(ctx, true)
        assertEquals(com.noop.prefs.StrapMemoryChoice.ON, NoopPrefs.strapMemoryChoice(ctx))
        assertTrue(NoopPrefs.historyAckEnabled(ctx))
    }

    /** B1: Sample mode never mutates live `NoopPrefs` and never emits opcode 23 (`WhoopHistoryAckSender`). */
    @Test
    fun sampleModeNeverMutatesPreferenceOrSendsHistoryAck() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()

        // 1. SampleContext & Sample process override cannot mutate live prefs or read historyAckEnabled = true.
        val sampleCtx = com.noop.sample.SampleContext.of(ctx)
        NoopPrefs.setHistoryAckEnabled(sampleCtx, true)
        assertEquals(com.noop.prefs.StrapMemoryChoice.NOT_ASKED, NoopPrefs.strapMemoryChoice(ctx))
        assertFalse(NoopPrefs.historyAckEnabled(sampleCtx))
        assertFalse(NoopPrefs.historyAckEnabled(ctx))

        NoopPrefs.setHistoryAckEnabled(ctx, true)
        assertTrue("live control enabled", NoopPrefs.historyAckEnabled(ctx))

        com.noop.data.GoldenFixtureBoot.processNameOverride = "com.noop" + com.noop.sample.SampleContext.PROCESS_SUFFIX
        try {
            assertFalse("sample process fences historyAckEnabled off", NoopPrefs.historyAckEnabled(ctx))
            NoopPrefs.setHistoryAckEnabled(ctx, false)
        } finally {
            com.noop.data.GoldenFixtureBoot.processNameOverride = null
        }
        assertTrue("sample process did not overwrite live ON preference", NoopPrefs.historyAckEnabled(ctx))

        // 2. Ephemeral Sample session in ProcessWriterAdmission refuses WhoopHistoryAckSender on an open attempt
        //    even when live pref is ON, and blocks HistorySync.begin from opening any new sync.
        for (family in DeviceFamily.entries) {
            val admission = com.noop.ProcessWriterAdmission()
            val writes = mutableListOf<ByteArray>()
            val c = client(family, writes, admission = admission)
            val owner = openAttempt(c, family)
            val payload = com.noop.ble.offload.HistoryAck23.positive(
                checkNotNull(
                    com.noop.ble.offload.ToldBlock.of(
                        owner,
                        com.noop.core.StrapBlockAnswer(endData = "0102030405060708", heldBecause = null),
                    ),
                ),
            )
            admission.enterSampleMode(java.time.LocalDate.of(2026, 12, 30))
            assertTrue(admission.isSampleMode)
            assertEquals(AckDisposition.REFUSED_GATE_OFF, c.sendHistoryAck(payload))
            completeAllWrites(c)
            assertEquals("sample mode must emit 0 opcode-23 frames ($family)", 0, ackFrames(writes, family))

            val sync = field(c, "sync") as HistorySync
            assertFalse(
                "HistorySync.begin must refuse a new sync while Sample mode is active ($family)",
                sync.begin(family, attemptId = owner.id + 1L, generation = owner.generation + 1, mayTell = true),
            )
        }
    }
}
