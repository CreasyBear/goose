package com.noop.ble

import com.noop.ble.gatt.GattOps

import android.os.Looper
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothProfile
import com.noop.ble.ledger.InMemoryFirmwareCapabilityStore
import com.noop.ble.ledger.InMemoryLinkLedger
import com.noop.ble.ledger.LinkIdentity
import com.noop.ble.ledger.LinkLedgerExport
import com.noop.ble.ledger.LinkLedgerRecord
import com.noop.ble.ledger.LinkLedgerRedactor
import com.noop.ble.ledger.LinkLedgerStore
import com.noop.ble.ledger.LinkSessionAccumulator
import com.noop.ble.ledger.PacketInventory
import com.noop.ble.ledger.PacketSeen
import com.noop.ble.ledger.PacketSensorMap
import com.noop.ble.ledger.SqliteFirmwareCapabilityStore
import com.noop.ble.ledger.SqliteLinkLedger
import com.noop.protocol.DeviceFamily
import com.noop.protocol.FrameRejectReason
import com.noop.protocol.PacketStreamKey
import com.noop.protocol.Reassembler
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowLooper
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The per-link packet inventory (#100) through the real [WhoopBleClient]: synthetic frames delivered to
 * its own `BluetoothGattCallback` over a fake GATT, with both ledger clocks injected. Nothing sleeps and no
 * assertion reads the real wall clock.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class PacketInventoryClientTest {

    private val epoch = 1_800_000_000_000L
    private val addrA = "AA:BB:CC:DD:EE:FF"
    private val addrB = "AA:11:22:33:44:FF"

    private fun std(short: String) = UUID.fromString("0000$short-0000-1000-8000-00805f9b34fb")
    private val notifyChars = listOf(
        SyntheticStrap.WHOOP5_RESPONSE_CHAR, SyntheticStrap.WHOOP5_EVENT_CHAR,
        SyntheticStrap.WHOOP5_DATA_CHAR, SyntheticStrap.WHOOP5_AUX_CHAR,
    )

    private inner class Rig(val ledger: LinkLedgerStore = InMemoryLinkLedger(), sqliteCaps: Boolean = false) {
        var wall = epoch
        var elapsed = 1_000L
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        val callback = field("gattCallback") as BluetoothGattCallback
        val chars = (notifyChars + listOf(SyntheticStrap.WHOOP5_CMD_CHAR, SyntheticStrap.HR_MEASUREMENT_CHAR, SyntheticStrap.BATTERY_LEVEL_CHAR, std("2a24")))
            .associateWith { BluetoothGattCharacteristic(it, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0) }
        lateinit var gatt: BluetoothGatt
        lateinit var ops: SyntheticStrapGattOps
        private var frameIndex = 0

        init {
            com.noop.prefs.NoopPrefs.of(RuntimeEnvironment.getApplication()).edit().clear().commit()
            client.diagnosticLinkLedger = ledger
            client.assembly.diagnostics.firmwareCapabilityStore =
                if (sqliteCaps) SqliteFirmwareCapabilityStore(ledger as SqliteLinkLedger) else InMemoryFirmwareCapabilityStore(ledger)
            client.assembly.diagnostics.diagnosticWallClock = { wall }
            client.assembly.diagnostics.diagnosticElapsedClock = { elapsed }
        }

        fun field(name: String): Any? = BleTestAccess.getField<Any?>(client, name)
        fun set(name: String, value: Any?) = BleTestAccess.setField(client, name, value)

        /** A connected 5/MG link. With [commandChar] the client is able to write; without, it cannot. */
        fun connect(address: String = addrA, commandChar: Boolean = false): BluetoothGatt {
            val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address)
            client.assembly.link.platformGatt = { remote, _ ->
                Shadow.newInstanceOf(BluetoothGatt::class.java).also {
                    BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }.set(it, remote)
                }
            }
            BleTestAccess.invokeMethod(client, "connectToDevice", arrayOf(android.bluetooth.BluetoothDevice::class.java, Boolean::class.java, Boolean::class.java), device, false, true)
            gatt = field("gatt") as BluetoothGatt
            ops = SyntheticStrapGattOps(SyntheticStrap(), gatt, callback, chars)
            set("gattOps", ops)
            callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
            ShadowLooper.idleMainLooper(1500, TimeUnit.MILLISECONDS)
            set("connectedFamily", DeviceFamily.WHOOP5)
            if (commandChar) set("cmdCharacteristic", chars.getValue(SyntheticStrap.WHOOP5_CMD_CHAR))
            return gatt
        }

        fun notify(uuid: UUID, bytes: ByteArray, on: BluetoothGatt = gatt) =
            callback.onCharacteristicChanged(on, chars.getValue(uuid), bytes)

        /** One framed packet at monotonic time [atElapsed], rotating through the four notify characteristics. */
        fun frame(type: Int, atElapsed: Long = elapsed, rev: Int = 0, body: ByteArray = ByteArray(8)) {
            elapsed = atElapsed
            notify(notifyChars[frameIndex++ % notifyChars.size], SyntheticStrap.sealInner(byteArrayOf(type.toByte(), rev.toByte()) + body))
        }

        fun inner(inner: ByteArray, atElapsed: Long = elapsed) {
            elapsed = atElapsed
            notify(notifyChars[frameIndex++ % notifyChars.size], SyntheticStrap.sealInner(inner))
        }

        fun disconnect(atElapsed: Long = elapsed) {
            elapsed = atElapsed
            callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
            client.awaitDiagnosticWrites()
        }

        fun open(): LinkLedgerRecord = client.activeLinkLedgerSnapshot()!!
        fun inventory(): PacketInventory = open().packetInventory
        fun rejects(reason: FrameRejectReason): Int = (field("rejectTally") as FrameRejectTally).count(reason)
    }

    private fun freshSqlite(name: String = "packet_inventory_${UUID.randomUUID()}.db") =
        name to SqliteLinkLedger(RuntimeEnvironment.getApplication(), name)

    private val listed = listOf(40, 43, 48, 49, 50, 51, 52, 99)

    /** F01: #100's seven types plus an unknown 99, exact counts and times on every surface. */
    @Test
    fun `seven listed types and unknown 99 are counted with first and last receipt on open closed reopened and exported rows`() {
        val (dbName, sqlite) = freshSqlite()
        val rig = Rig(sqlite, sqliteCaps = true)
        rig.connect()
        listed.forEachIndexed { i, type -> rig.frame(type, atElapsed = 1_100L + i * 10L) }
        listed.reversed().forEachIndexed { j, type -> rig.frame(type, atElapsed = 1_300L + j * 10L) }

        val want = listed.withIndex().associate { (i, type) ->
            type to PacketSeen(2L, epoch + 100L + 10L * i, epoch + 370L - 10L * i)
        }
        fun check(where: String, inv: PacketInventory) {
            assertEquals("$where: exactly the eight observed types, no invented zero rows", want, inv.types)
            assertEquals("$where: unknown", listOf(99), inv.unknownTypes)
            assertTrue("$where: no stream on plain frames", inv.streams.isEmpty())
            assertNull("$where: no overflow", inv.overflow)
            assertEquals(16L, inv.totalFrames)
        }
        check("open", rig.inventory())
        assertNull(rig.open().endedAtMs)
        // The first 99 put the open row on disk at once.
        rig.client.awaitDiagnosticWrites()
        assertTrue(sqlite.all().single().let { it.endedAtMs == null && 99 in it.packetInventory.types })

        val liveExport = rig.client.exportLinkLedgerJson()
        check("exported while open", LinkLedgerExport.fromJson(liveExport).single().packetInventory)

        rig.disconnect(atElapsed = 1_500L)
        val closed = sqlite.all().single()
        check("closed", closed.packetInventory)
        assertEquals(epoch, closed.startedAtMs)
        assertEquals(epoch + 500L, closed.endedAtMs)
        for (seen in closed.packetInventory.types.values) {
            assertTrue(closed.startedAtMs <= seen.firstSeenMs && seen.firstSeenMs <= seen.lastSeenMs && seen.lastSeenMs <= closed.endedAtMs!!)
        }

        val exported = rig.client.exportLinkLedgerJson()
        assertTrue(exported.contains("\"unknown_types\":[99]"))
        assertTrue(exported.contains("{\"class\":\"unknown\",\"count\":2,\"domain\":\"unknown\",\"evidence\":\"unknown\",\"first_seen_ms\":${epoch + 170L},\"last_seen_ms\":${epoch + 300L},\"name\":\"UNKNOWN\",\"type\":99}"))
        assertTrue(exported.contains("{\"class\":\"inventory\",\"count\":2,\"domain\":\"heart\",\"evidence\":\"decoded\",\"first_seen_ms\":${epoch + 100L},\"last_seen_ms\":${epoch + 370L},\"name\":\"REALTIME_DATA\",\"type\":40}"))
        assertTrue(LinkLedgerRedactor.findPiiLeaks(exported).isEmpty())
        check("exported", LinkLedgerExport.fromJson(exported).single().packetInventory)
        assertEquals("the export is stable through a parse", exported, LinkLedgerExport.toRedactedJson(LinkLedgerExport.fromJson(exported)))

        sqlite.close()
        SqliteLinkLedger(RuntimeEnvironment.getApplication(), dbName).use { reopened ->
            check("reopened", reopened.all().single().packetInventory)
            assertEquals(closed, reopened.all().single())
        }
        assertTrue("an observer writes nothing", rig.ops.writes.isEmpty())
    }

    /** F02: raw wire identity, with the W1.2 name counters and 0x2A37 left exactly where they were. */
    @Test
    fun `aliased type bytes stay separate while legacy name counters and 2A37 are untouched`() {
        val rig = Rig()
        rig.connect()
        for (type in intArrayOf(36, 38, 49, 56)) rig.frame(type, atElapsed = rig.elapsed + 10L)
        val before = rig.inventory()
        assertEquals(setOf(36, 38, 49, 56), before.types.keys)
        assertTrue(before.types.values.all { it.count == 1L })
        assertTrue("named, not unknown", before.unknownTypes.isEmpty())

        // Standard profiles and DIS are not framed packets.
        rig.notify(SyntheticStrap.HR_MEASUREMENT_CHAR, byteArrayOf(0x10, 60, 0xE8.toByte(), 0x03))
        rig.notify(SyntheticStrap.BATTERY_LEVEL_CHAR, byteArrayOf(80))
        rig.notify(std("2a24"), "MG".toByteArray())
        rig.callback.onCharacteristicRead(rig.gatt, rig.chars.getValue(std("2a24")), "MG".toByteArray(), BluetoothGatt.GATT_SUCCESS)
        val row = rig.open()
        assertEquals(before, row.packetInventory)
        // The W1.2 counters keep their aliased names and their Int shape; the capability verdict reads them.
        assertEquals(2, row.packetTypeCounts["COMMAND_RESPONSE"])
        assertEquals(2, row.packetTypeCounts["METADATA"])
        assertEquals(1, row.packetTypeCounts["STD_HR_2A37"])
        assertFalse(row.packetTypeCounts.keys.any { it.all(Char::isDigit) })
        val session = rig.field("activeLinkSession") as LinkSessionAccumulator
        session.setFirmware("50.41.1.0", LinkIdentity.FW_SOURCE_DIS)
        assertEquals(com.noop.ble.ledger.TriState.YES, session.capabilityObservation(epoch, endOfLink = false)!!.liveHrServed)
    }

    /** F03: only a complete, integrity-verified frame is counted, once, when its last byte arrives. */
    @Test
    fun `interleaved history and event notifications keep their framing`() {
        val history = SyntheticStrap.sealInner(byteArrayOf(0x2F, 18) + ByteArray(110) { 0x55 })
        val event = SyntheticStrap.sealInner(byteArrayOf(0x30, 7, 3) + ByteArray(21))
        val first = history.copyOfRange(0, 64)
        val second = history.copyOfRange(64, history.size)

        val shared = Reassembler(DeviceFamily.WHOOP5)
        val spliced = (shared.feed(first) + shared.feed(event) + shared.feed(second))
        assertTrue(spliced.any { !com.noop.protocol.Framing.verifyFrame(it, DeviceFamily.WHOOP5).ok })
        assertTrue(spliced.none { it.contentEquals(history) || it.contentEquals(event) })

        val rig = Rig()
        rig.connect()
        rig.notify(SyntheticStrap.WHOOP5_DATA_CHAR, first)
        rig.notify(SyntheticStrap.WHOOP5_EVENT_CHAR, event)
        assertEquals(setOf(0x30), rig.inventory().types.keys)
        rig.notify(SyntheticStrap.WHOOP5_DATA_CHAR, second)
        assertEquals(setOf(0x2F, 0x30), rig.inventory().types.keys)
        assertEquals(2L, rig.inventory().totalFrames)
        assertEquals(0, rig.rejects(FrameRejectReason.PAYLOAD_CRC_MISMATCH))
    }

    @Test
    fun `fragments coalesced frames and every kind of broken frame`() {
        val rig = Rig()
        rig.connect()
        val a = SyntheticStrap.sealInner(byteArrayOf(99, 0, 1, 2, 3, 4, 5, 6))
        rig.elapsed = 1_100L
        rig.notify(SyntheticStrap.WHOOP5_DATA_CHAR, a.copyOfRange(0, 8))
        assertTrue("half a frame is nothing", rig.inventory().isEmpty)
        rig.elapsed = 1_200L
        rig.notify(SyntheticStrap.WHOOP5_DATA_CHAR, a.copyOfRange(8, a.size))
        assertEquals(mapOf(99 to PacketSeen(1L, epoch + 200L, epoch + 200L)), rig.inventory().types)

        rig.elapsed = 1_300L
        rig.notify(SyntheticStrap.WHOOP5_DATA_CHAR, a + a)
        assertEquals(mapOf(99 to PacketSeen(3L, epoch + 200L, epoch + 300L)), rig.inventory().types)
        val settled = rig.inventory()

        rig.elapsed = 1_400L
        val forty = SyntheticStrap.sealInner(byteArrayOf(40, 0, 1, 2, 3, 4, 5, 6))
        rig.notify(SyntheticStrap.WHOOP5_RESPONSE_CHAR, SyntheticStrap.corruptPayloadCrc(forty))
        rig.notify(SyntheticStrap.WHOOP5_RESPONSE_CHAR, SyntheticStrap.corruptPayloadCrc(a))
        assertEquals(2, rig.rejects(FrameRejectReason.PAYLOAD_CRC_MISMATCH))
        assertEquals(settled, rig.inventory())

        rig.notify(SyntheticStrap.WHOOP5_RESPONSE_CHAR, SyntheticStrap.corruptHeaderCrc(a))
        assertTrue(rig.rejects(FrameRejectReason.HEADER_CHECKSUM_MISMATCH) >= 1)
        assertEquals(settled, rig.inventory())

        // Declared total of 12 bytes: under the 13-byte floor.
        (rig.field("reassemblers") as Map<*, *>).values.forEach { (it as Reassembler).reset() }
        val tiny = byteArrayOf(0xAA.toByte(), 1, 4, 0, 0, 1).let { head ->
            val c = com.noop.protocol.Crc.crc16Modbus(head)
            head + byteArrayOf((c and 0xFF).toByte(), (c ushr 8).toByte()) + ByteArray(4)
        }
        rig.notify(SyntheticStrap.WHOOP5_RESPONSE_CHAR, tiny)
        assertTrue(rig.rejects(FrameRejectReason.BELOW_MINIMUM_LENGTH) >= 1)
        assertEquals(settled, rig.inventory())

        (rig.field("reassemblers") as Map<*, *>).values.forEach { (it as Reassembler).reset() }
        rig.notify(SyntheticStrap.WHOOP5_RESPONSE_CHAR, ByteArray(40) { 0x55 })
        assertEquals(1, rig.rejects(FrameRejectReason.NO_START_OF_FRAME))
        assertEquals(settled, rig.inventory())

        // And the link still counts: a good frame after all of that lands.
        rig.elapsed = 1_500L
        rig.notify(SyntheticStrap.WHOOP5_RESPONSE_CHAR, forty)
        assertEquals(PacketSeen(1L, epoch + 500L, epoch + 500L), rig.inventory().types[40])
        assertEquals(4L, rig.inventory().totalFrames)
    }

    /** F04: a wall-clock step in either direction mid-link moves nothing. */
    @Test
    fun `wall clock jumps do not move receipt times and an old strap timestamp is not a receipt time`() {
        val rig = Rig()
        rig.connect()
        rig.frame(40, atElapsed = 1_000L)
        rig.wall = epoch - 60_000L
        rig.frame(40, atElapsed = 1_010L)
        rig.wall = epoch + 86_400_000L
        rig.frame(40, atElapsed = 1_020L)
        assertEquals(PacketSeen(3L, epoch, epoch + 20L), rig.inventory().types[40])

        // A stored R18 whose own timestamp is a week old is stamped when the phone received it.
        val weekAgo = epoch / 1000L - 7L * 86_400L
        val body = ByteArray(64).also { b -> for (i in 0..3) b[2 + i] = ((weekAgo shr (8 * i)) and 0xFF).toByte() }
        rig.frame(47, atElapsed = 1_030L, rev = 18, body = body)
        assertEquals(PacketSeen(1L, epoch + 30L, epoch + 30L), rig.inventory().types[47])
        assertEquals(PacketSeen(1L, epoch + 30L, epoch + 30L), rig.inventory().streams[PacketStreamKey(47, 18)])

        rig.wall = epoch - 3_600_000L
        rig.disconnect(atElapsed = 1_040L)
        val closed = rig.ledger.all().single()
        assertEquals(epoch, closed.startedAtMs)
        assertEquals("the end is the start anchor plus monotonic time", epoch + 40L, closed.endedAtMs)
    }

    /** F05: a frame for a link that has ended, or from a handle that is no longer current, counts nowhere. */
    @Test
    fun `late and stale callbacks cannot change a closed link or leak into the next one`() {
        val rig = Rig()
        val gattA = rig.connect(addrA)
        rig.frame(40, atElapsed = 1_100L)
        val sessionA = rig.field("activeLinkSession") as LinkSessionAccumulator
        rig.disconnect(atElapsed = 1_200L)
        val closedA = rig.ledger.all().single()
        assertEquals(mapOf(40 to PacketSeen(1L, epoch + 100L, epoch + 100L)), closedA.packetInventory.types)

        // A callback for the dead link, before any new link exists.
        rig.elapsed = 1_300L
        rig.notify(SyntheticStrap.WHOOP5_RESPONSE_CHAR, SyntheticStrap.sealInner(byteArrayOf(99, 0, 0)), on = gattA)
        assertNull(rig.client.activeLinkLedgerSnapshot())
        assertFalse("the closed accumulator refuses directly, too", sessionA.recordFramedPacket(99, null, epoch + 300L, 1_300L))

        // Link B: its own anchor, and it starts empty.
        rig.wall = epoch + 5_000_000L
        rig.elapsed = 9_000L
        rig.connect(addrB)
        assertTrue(rig.inventory().isEmpty)
        assertEquals(epoch + 5_000_000L, rig.open().startedAtMs)
        // The old handle delivers into B's lifetime: dropped as stale.
        rig.notify(SyntheticStrap.WHOOP5_RESPONSE_CHAR, SyntheticStrap.sealInner(byteArrayOf(99, 0, 0)), on = gattA)
        assertTrue(rig.inventory().isEmpty)
        rig.frame(48, atElapsed = 9_050L)
        assertEquals(mapOf(48 to PacketSeen(1L, epoch + 5_000_050L, epoch + 5_000_050L)), rig.inventory().types)

        // A link replaced without a disconnect is closed as superseded and frozen.
        val sessionB = rig.field("activeLinkSession") as LinkSessionAccumulator
        rig.wall = epoch + 6_000_000L
        rig.connect(addrA)
        assertTrue(sessionB.isFinished())
        assertFalse(sessionB.recordFramedPacket(40, null, epoch, 9_999L))
        rig.disconnect()
        val rows = rig.ledger.all()
        assertEquals(3, rows.size)
        assertEquals(closedA, rows[0])
        assertEquals("superseded", rows[1].disconnectReason)
        assertEquals(setOf(48), rows[1].packetInventory.types.keys)
        assertTrue(rows[2].packetInventory.isEmpty)
    }

    /** F06: a checkpoint is on disk while the link is open, and survives the process that wrote it. */
    @Test
    fun `checkpointed inventory survives an abandoned client as a process-death row`() {
        val ctx = RuntimeEnvironment.getApplication()
        val (dbName, sqlite) = freshSqlite()
        val rig = Rig(sqlite, sqliteCaps = true)
        rig.client.assembly.diagnostics.diagnosticInventoryCheckpointMs = 500L
        rig.connect()
        rig.frame(40, atElapsed = 1_100L)
        rig.frame(40, atElapsed = 1_499L)
        rig.client.awaitDiagnosticWrites()
        fun onDisk() = SqliteLinkLedger(ctx, dbName).use { it.all() }
        assertTrue("under the interval: only the opening row", onDisk().single().packetInventory.isEmpty)

        rig.frame(48, atElapsed = 1_500L)   // the interval has passed
        rig.client.awaitDiagnosticWrites()
        val first = onDisk().single()
        assertNull("still open", first.endedAtMs)
        assertEquals(setOf(40, 48), first.packetInventory.types.keys)
        assertEquals(2L, first.packetInventory.types[40]!!.count)

        rig.frame(99, atElapsed = 1_510L)   // a first unknown type does not wait for the interval
        rig.client.awaitDiagnosticWrites()
        val committed = onDisk().single()
        assertEquals(listOf(99), committed.packetInventory.unknownTypes)

        rig.frame(99, atElapsed = 1_520L)   // counted in memory, not yet due
        rig.frame(40, atElapsed = 1_530L)
        rig.client.awaitDiagnosticWrites()
        assertEquals(committed, onDisk().single())
        assertEquals(2L, rig.inventory().types[99]!!.count)

        // The process dies here: no disconnect, no flush. A new process opens the same file and links.
        val next = Rig(SqliteLinkLedger(ctx, dbName), sqliteCaps = true)
        next.wall = epoch + 10_000_000L
        next.connect(addrB)
        next.client.awaitDiagnosticWrites()
        val rows = onDisk()
        assertEquals(2, rows.size)
        val orphan = rows[0]
        assertEquals(LinkIdentity.DISCONNECT_PROCESS_DEATH, orphan.disconnectReason)
        assertEquals("process death ends at the latest durable receipt, not at restart", epoch + 510L, orphan.endedAtMs)
        assertEquals("the committed inventory, verbatim", committed.packetInventory, orphan.packetInventory)
        assertTrue(rows[1].packetInventory.isEmpty)
        assertNull(rows[1].endedAtMs)
        sqlite.close()
    }

    private class CountingLedger(val backing: LinkLedgerStore = InMemoryLinkLedger()) : LinkLedgerStore by backing {
        val upserts = CopyOnWriteArrayList<LinkLedgerRecord>()
        @Volatile var gate: CountDownLatch? = null
        @Volatile var entered: CountDownLatch? = null
        override fun upsert(record: LinkLedgerRecord): LinkLedgerRecord {
            entered?.countDown()
            gate?.await(10, TimeUnit.SECONDS)
            upserts += record
            return backing.upsert(record)
        }
    }

    /** F06: the write budget. A short ordinary link writes its start and its end and nothing between. */
    @Test
    fun `a short ordinary link adds no write and a burst of unknown types is coalesced`() {
        val ordinary = CountingLedger()
        val rig = Rig(ordinary)
        rig.connect()
        repeat(200) { i -> rig.frame(listOf(40, 48, 36, 47, 50)[i % 5], atElapsed = 1_000L + i * 100L) }   // 20 s of traffic
        rig.disconnect()
        assertEquals("start and end only", 2, ordinary.upserts.size)
        assertEquals(200L, ordinary.upserts.last().packetInventory.totalFrames)

        // Five unknown types while the writer is held inside the first checkpoint: one more write, not four.
        val burst = CountingLedger()
        val rig2 = Rig(burst)
        rig2.connect()
        rig2.client.awaitDiagnosticWrites()
        burst.gate = CountDownLatch(1)
        burst.entered = CountDownLatch(1)
        rig2.frame(200, atElapsed = 1_010L)
        assertTrue(burst.entered!!.await(10, TimeUnit.SECONDS))
        for (type in 201..204) rig2.frame(type, atElapsed = 1_020L)
        burst.gate!!.countDown()
        burst.gate = null
        rig2.client.awaitDiagnosticWrites()
        assertEquals("start, the held checkpoint, one coalesced checkpoint", 3, burst.upserts.size)
        assertEquals(listOf(200, 201, 202, 203, 204), burst.upserts.last().packetInventory.unknownTypes)
    }

    @Test
    fun `an identity write cannot roll back a newer queued packet checkpoint`() {
        val ledger = CountingLedger()
        val rig = Rig(ledger)
        val release = CountDownLatch(1)
        ledger.gate = release
        ledger.entered = CountDownLatch(1)
        rig.connect()
        try {
            assertTrue(ledger.entered!!.await(10, TimeUnit.SECONDS))
            rig.frame(99, atElapsed = 1_100L)
            val cmd = com.noop.protocol.Framing.puffinCommandFrame(SyntheticStrap.CMD_GET_HELLO, seq = 4, payload = ByteArray(4))
            val reply = SyntheticStrap(helloLength = 107).onWrite(SyntheticStrap.WHOOP5_CMD_CHAR, cmd)
                .filterIsInstance<SyntheticStrap.StrapEvent.Notification>().single()
            rig.notify(reply.charUuid, reply.value)
            rig.frame(200, atElapsed = 1_120L)
        } finally {
            release.countDown()
        }
        rig.client.awaitDiagnosticWrites()
        val durable = ledger.all().single()
        assertEquals(listOf(99, 200), durable.packetInventory.unknownTypes)
        assertEquals(LinkIdentity.HELLO_DECODED, durable.helloState)
    }

    /** F06: a checkpoint queued behind the closing write finds the link finished and writes nothing. */
    @Test
    fun `a late checkpoint cannot overwrite the closed row`() {
        val ledger = CountingLedger()
        val rig = Rig(ledger)
        ledger.gate = CountDownLatch(1)
        ledger.entered = CountDownLatch(1)
        rig.connect()                          // the opening write is now held on the writer thread
        assertTrue(ledger.entered!!.await(10, TimeUnit.SECONDS))
        rig.frame(99, atElapsed = 1_100L)      // queues a checkpoint behind it
        rig.elapsed = 1_200L
        rig.callback.onConnectionStateChange(rig.gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        ledger.gate!!.countDown()
        ledger.gate = null
        rig.client.awaitDiagnosticWrites()
        assertEquals("the opening row and the closing row; the checkpoint was skipped", 2, ledger.upserts.size)
        val closed = ledger.backing.all().single()
        assertEquals(epoch + 200L, closed.endedAtMs)
        assertEquals(listOf(99), closed.packetInventory.unknownTypes)
        assertEquals(closed, ledger.upserts.last())
    }

    /** F08, at the callback: every u8 type byte, twice. */
    @Test
    fun `a flood of all 256 type bytes stays bounded`() {
        val ledger = CountingLedger()
        val rig = Rig(ledger)
        rig.connect()
        for (round in 0..1) for (type in 0..255) rig.frame(type, atElapsed = 2_000L + round * 1_000L + type)
        val inv = rig.inventory()
        assertTrue(inv.types.keys.containsAll(PacketSensorMap.KNOWN_TYPES))
        assertEquals(PacketInventory.MAX_UNKNOWN_TYPES, inv.unknownTypes.size)
        assertEquals(49, inv.types.size)
        assertTrue(inv.types.keys.all { it in 0..255 })
        assertEquals(2L * (256 - 49), inv.overflow!!.count)
        assertEquals(512L, inv.totalFrames)
        rig.disconnect()
        assertTrue("writes follow checkpoints, not frames: ${ledger.upserts.size}", ledger.upserts.size <= 2 + 33)
        assertEquals(inv, ledger.backing.all().single().packetInventory)
        assertTrue(rig.ops.writes.isEmpty())
    }

    /** F09: the passive ECG seam, with the probe off throughout. */
    @Test
    fun `R17 and R16 are named by structure only and nothing reaches the ECG probe`() {
        val rig = Rig()
        rig.connect()
        assertEquals(false, rig.field("ecgProbeListening"))
        rig.inner(SyntheticStrap.r17Inner(43, samples = 10), atElapsed = 1_100L)              // structural R17
        rig.inner(SyntheticStrap.r17Inner(43, samples = 10).also { it[1] = 16 }, atElapsed = 1_110L)   // wrong revision
        rig.inner(SyntheticStrap.r17Inner(43, samples = 50, present = 10), atElapsed = 1_120L) // declares more than it holds
        rig.notify(SyntheticStrap.WHOOP5_DATA_CHAR, SyntheticStrap.corruptPayloadCrc(SyntheticStrap.sealInner(SyntheticStrap.r17Inner(43, 10))))
        rig.inner(SyntheticStrap.r16Inner(500), atElapsed = 1_130L)                           // structural R16
        rig.inner(SyntheticStrap.r16Inner(500).copyOf(1_000), atElapsed = 1_140L)             // rev 16, wrong length
        rig.frame(47, atElapsed = 1_150L, rev = 18, body = ByteArray(80))                     // R18: history, not ECG

        val inv = rig.inventory()
        assertEquals(
            mapOf(
                PacketStreamKey(43, 17) to PacketSeen(1L, epoch + 100L, epoch + 100L),
                PacketStreamKey(47, 16) to PacketSeen(1L, epoch + 130L, epoch + 130L),
                PacketStreamKey(47, 18) to PacketSeen(1L, epoch + 150L, epoch + 150L),
            ),
            inv.streams,
        )
        // A valid envelope with a wrong inner layout is still one outer packet.
        assertEquals(PacketSeen(3L, epoch + 100L, epoch + 120L), inv.types[43])
        assertEquals(PacketSeen(3L, epoch + 130L, epoch + 150L), inv.types[47])
        assertEquals(1, rig.rejects(FrameRejectReason.PAYLOAD_CRC_MISMATCH))
        val ecg = inv.streams.keys.filter { PacketSensorMap.describeStream(it).domain == com.noop.ble.ledger.SensorDomain.ECG }
        assertEquals(listOf(PacketStreamKey(43, 17), PacketStreamKey(47, 16)), ecg)

        assertEquals(false, rig.field("ecgProbeListening"))
        assertEquals(0, rig.field("ecgProbePacketsSeen"))
        assertTrue((rig.field("ecgProbeCandidates") as List<*>).isEmpty())
        assertTrue(rig.ops.writes.isEmpty())
        val exported = rig.client.exportLinkLedgerJson()
        assertTrue(exported.contains("{\"count\":1,\"domain\":\"ecg\",\"evidence\":\"shape\",\"first_seen_ms\":${epoch + 100L},\"last_seen_ms\":${epoch + 100L},\"name\":\"R17\",\"rev\":17,\"type\":43}"))
        for (claim in listOf("afib", "fibrillation", "arrhythmi", "sinus", "hz", "µv", "microvolt", "bpm")) {
            assertFalse("no clinical, rate or unit word: $claim", exported.lowercase().contains(claim))
        }
    }

    @Test
    fun `revision-only historic observations never claim payload decoding`() {
        val rig = Rig()
        rig.connect()
        for (rev in listOf(18, 20, 21, 26)) rig.inner(byteArrayOf(47, rev.toByte()))

        val exported = JSONObject(rig.client.exportLinkLedgerJson())
            .getJSONArray("records").getJSONObject(0).getJSONObject("packet_inventory").getJSONArray("streams")
        assertEquals(4, exported.length())
        for ((i, rev) in listOf(18, 20, 21, 26).withIndex()) {
            val stream = exported.getJSONObject(i)
            assertEquals(rev, stream.getInt("rev"))
            assertEquals("named", stream.getString("evidence"))
            assertEquals(1L, stream.getLong("count"))
        }
    }

    /** F10: payload text and identity bytes never reach the inventory or its export, and nothing new is written. */
    @Test
    fun `payload markers and identity sentinels stay out and no new BLE write is made`() {
        val (_, sqlite) = freshSqlite()
        val rig = Rig(sqlite, sqliteCaps = true)
        rig.connect(commandChar = true)
        val outboundBefore = Triple(rig.ops.writes.size, rig.ops.descriptorWrites.size, rig.ops.notificationChanges.size)
        val console = "ZQX-CON 5AM1234567 DE:AD:BE:EF:12:34".toByteArray()
        val unknownPayload = "ZQX-UNK WHOOP 4A7654321".toByteArray()
        val packMac = "ZQX-PACK 11:22:33:44:55:66 serial=5AP9988776".toByteArray()
        val rawHelloPrefix = "ZQX-HDR".toByteArray()
        fun hello(type: Int): ByteArray {
            val body = ByteArray(109)
            body[0] = 1
            rawHelloPrefix.copyInto(body, 1)
            for (off in intArrayOf(14, 25, 49)) "5AM7654321Z".toByteArray().copyInto(body, off)
            body[91] = 50
            return byteArrayOf(type.toByte(), 7, 145.toByte(), 4, 1) + body
        }
        rig.frame(50, atElapsed = 1_100L, body = console)
        rig.inner(hello(36), atElapsed = 1_110L)
        rig.inner(hello(38), atElapsed = 1_120L)
        rig.inner(byteArrayOf(48, 0, 109) + ByteArray(5) + packMac, atElapsed = 1_130L)
        rig.frame(99, atElapsed = 1_140L, body = unknownPayload)
        // A real structural R17 is exempt from the existing stray-IMU fail-safe.
        rig.inner(SyntheticStrap.r17Inner(43, samples = 10), atElapsed = 1_150L)
        rig.frame(52, atElapsed = 1_170L)

        val row = rig.open()
        assertEquals(setOf(36, 38, 43, 48, 50, 52, 99), row.packetInventory.types.keys)
        assertEquals(1L, row.packetInventory.types.getValue(36).count)
        assertEquals(1L, row.packetInventory.types.getValue(38).count)
        assertEquals(LinkIdentity.HELLO_UNKNOWN_SHAPE, row.helloState)
        assertNotNull("the unsupported hello populated the on-device window", row.helloHexWindow)
        assertEquals(1L, row.packetInventory.streams.getValue(PacketStreamKey(43, 17)).count)
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
        assertEquals("all outbound characteristic writes, CCCD writes and subscriptions", outboundBefore,
            Triple(rig.ops.writes.size, rig.ops.descriptorWrites.size, rig.ops.notificationChanges.size))
        assertTrue("no commands waiting behind the GATT slot", (rig.field("writeQueue") as Collection<*>).isEmpty())
        assertTrue("no CCCDs waiting behind the GATT slot", (rig.field("cccdQueue") as Collection<*>).isEmpty())
        assertNull(rig.field("pendingRetry"))
        rig.disconnect(atElapsed = 1_200L)
        val cell = sqlite.db.readableDatabase.rawQuery("SELECT packetInventoryJson FROM linkLedger", null).use {
            assertTrue(it.moveToFirst())
            it.getString(0)
        }
        assertTrue("integers and fixed keys only: $cell", cell.matches(Regex("""[{}":,.0-9nflost]*""")))
        val exported = rig.client.exportLinkLedgerJson()
        assertTrue(LinkLedgerRedactor.findPiiLeaks(exported).isEmpty())
        assertTrue(LinkLedgerRedactor.findPiiLeaks(cell).isEmpty())
        val inventoryJson = Regex("\"packet_inventory\": (.*),\n").find(exported)!!.groupValues[1]
        assertTrue(inventoryJson.matches(Regex("""[\[\]{}":,_a-zA-Z0-9]*""")))
        fun hexPrefix(bytes: ByteArray) = bytes.take(8).joinToString("") { "%02x".format(it) }
        for (marker in listOf(
            "ZQX", "5AM1234567", "5AM7654321", "4A7654321", "5AP9988776",
            "DE:AD:BE:EF:12:34", "11:22:33:44:55:66", addrA,
            hexPrefix(console), hexPrefix(unknownPayload), hexPrefix(packMac), hexPrefix(rawHelloPrefix),
            hexPrefix("5AM7654321Z".toByteArray()),
        )) {
            assertFalse("export holds '$marker'", exported.contains(marker, ignoreCase = true))
            assertFalse("cell holds '$marker'", cell.contains(marker, ignoreCase = true))
        }

        assertNull("raw hello window is not shareable", LinkLedgerExport.fromJson(exported).single().helloHexWindow)
        assertEquals(false, rig.field("ecgProbeListening"))
        assertEquals(0, rig.field("ecgProbePacketsSeen"))
        assertEquals(outboundBefore, Triple(rig.ops.writes.size, rig.ops.descriptorWrites.size, rig.ops.notificationChanges.size))
        assertFalse(com.noop.prefs.NoopPrefs.historyAckEnabled(RuntimeEnvironment.getApplication()))
        sqlite.close()
    }

    /** F07: one damaged inventory cell costs that row its inventory and nothing else. */
    @Test
    fun `a corrupt inventory cell reads as empty without hiding the Strap Hub snapshot`() {
        val (_, sqlite) = freshSqlite()
        val rig = Rig(sqlite, sqliteCaps = true)
        rig.connect()
        rig.frame(40, atElapsed = 1_100L)
        rig.disconnect(atElapsed = 1_200L)
        rig.wall = epoch + 1_000_000L
        rig.connect()
        rig.frame(48, atElapsed = 2_000L)
        rig.disconnect(atElapsed = 2_100L)
        val (older, newer) = sqlite.all().let { it[0] to it[1] }
        sqlite.db.writableDatabase.execSQL(
            "UPDATE linkLedger SET packetInventoryJson = '{\"t\":{\"48\":oops' WHERE linkId = ?", arrayOf(newer.linkId),
        )
        val recent = sqlite.recent(10)
        assertEquals(listOf(newer.linkId, older.linkId), recent.map { it.linkId })
        assertEquals(PacketInventory.EMPTY, recent[0].packetInventory)
        assertEquals(newer.copy(packetInventory = PacketInventory.EMPTY), recent[0])
        assertEquals(older, recent[1])
        val snapshot = rig.client.linkIdentitySnapshot()
        assertNotNull("the identity panel still has its row", snapshot)
        assertEquals(newer.linkId, snapshot!!.row.linkId)
        assertTrue(rig.client.exportLinkLedgerJson().contains("\"record_count\": 2"))
        sqlite.close()
    }

    /** D8: the disconnected panel reads the selected strap's own last link, never another strap's. */
    @Test
    fun `the last link shown for the selected strap is never another strap's row`() {
        val rig = Rig()
        rig.connect(addrA)
        rig.frame(40, atElapsed = 1_100L)
        rig.disconnect(atElapsed = 1_200L)
        rig.wall = epoch + 1_000_000L
        rig.connect(addrB)
        rig.frame(99, atElapsed = 2_000L)
        rig.disconnect(atElapsed = 2_100L)
        val b = rig.ledger.all().last()
        repeat(201) { i -> rig.ledger.upsert(b.copy(linkId = "newer-b-$i")) }
        assertEquals("A's own link, beyond the global recent window", setOf(40),
            rig.client.selectedStrapLastLink(addrA)!!.packetInventory.types.keys)
        assertEquals(setOf(99), rig.client.selectedStrapLastLink(addrB)!!.packetInventory.types.keys)
        assertNull(rig.client.selectedStrapLastLink("AA:99:99:99:99:FF")) // same display mask, different strap
        assertNull("no selected strap, no row", rig.client.selectedStrapLastLink(null))
    }
}
