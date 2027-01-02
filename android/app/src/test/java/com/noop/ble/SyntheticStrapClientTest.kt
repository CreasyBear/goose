package com.noop.ble

import com.noop.ble.link.LinkInput

import com.noop.ble.gatt.GattOps

import android.os.Looper
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import com.noop.data.BatteryProvenance
import com.noop.data.BatterySample
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import com.noop.protocol.DeviceFamily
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
import org.robolectric.shadows.ShadowLooper
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.LinkedBlockingQueue
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The real [WhoopBleClient] against a [SyntheticStrap] through [SyntheticStrapGattOps]: the client writes the
 * CLIENT_HELLO and subscribes 0x2A37 through its own code; the strap's answers reach its own
 * BluetoothGattCallback under the main looper's virtual clock.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class SyntheticStrapClientTest {
    @get:org.junit.Rule val historyAckOffered = HistoryAckOffered()

    private val clients = mutableListOf<WhoopBleClient>()
    private fun track(client: WhoopBleClient): WhoopBleClient = client.also { clients += it }

    private fun shutdownAndDrainClient(client: WhoopBleClient) {
        runCatching { client.shutdown() }
        kotlinx.coroutines.runBlocking {
            withTimeoutOrNull(5_000L) {
                client.assembly.ioScope.coroutineContext[Job]?.cancelAndJoin()
            }
        }
    }

    @org.junit.Before
    fun setUp() {
        java.io.File(RuntimeEnvironment.getApplication().filesDir, "live-waiting").deleteRecursively()
    }

    @org.junit.After
    fun tearDown() {
        try {
            clients.forEach(::shutdownAndDrainClient)
        } finally {
            clients.clear()
            com.noop.core.CoreRecord.callSeam = null
            java.io.File(RuntimeEnvironment.getApplication().filesDir, "live-waiting").deleteRecursively()
        }
    }

    private fun field(client: WhoopBleClient, name: String) =
        BleTestAccess.getField<Any?>(client, name)

    private fun set(client: WhoopBleClient, name: String, value: Any?) =
        BleTestAccess.setField(client, name, value)

    @Test
    fun `client writes hello, counts the refusal, and receives 60 live HR readings with ms R-R in 60 virtual seconds`() {
        val client = track(WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper()))
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        // A synthetic address; the refusal path reads it.
        BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }
            .set(gatt, BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:FF"))

        val cmd = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_CMD_CHAR, BluetoothGattCharacteristic.PROPERTY_WRITE, 0)
        val hr = BluetoothGattCharacteristic(SyntheticStrap.HR_MEASUREMENT_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        hr.addDescriptor(BluetoothGattDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"), 0))

        val strap = SyntheticStrap()
        val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        val ops = SyntheticStrapGattOps(strap, gatt, callback, listOf(cmd, hr).associateBy { it.uuid })

        set(client, "gatt", gatt)
        set(client, "gattOps", ops)
        set(client, "cmdCharacteristic", cmd)
        set(client, "connectedFamily", DeviceFamily.WHOOP5)
        set(client, "sessionStarted", true)   // skip the OS pairing/hello decision tree; the hello is written below

        // The client's own hello write, then its own 0x2A37 subscription.
        BleTestAccess.invokeMethod(client, "writeClientHello", arrayOf(BluetoothGatt::class.java, BluetoothGattCharacteristic::class.java), gatt, cmd)
        (field(client, "cccdQueue") as java.util.Queue<BluetoothGattCharacteristic>).add(hr)
        BleTestAccess.invokeMethod(client, "drainCccdQueue", arrayOf(BluetoothGatt::class.java), gatt)

        val seen = arrivalsOf(client)
        ShadowLooper.idleMainLooper(60, TimeUnit.SECONDS)

        assertEquals(1, ops.writes.size)
        assertTrue(ops.writes.single().contentEquals(DeviceFamily.WHOOP5.clientHello))
        assertTrue(strap.helloAccepted)
        assertTrue("client recorded no bond refusal", (field(client, "bondRefusalStreak") as Int) >= 1)
        assertEquals(60, field(client, "inboundFrames"))
        assertTrue(seen.isNotEmpty())
        seen.forEach { packet ->
            assertTrue("${packet.bpm} bpm", packet.bpm!! in 46..62)
            assertEquals("R-R in one notification", 3, packet.rr.size)
            // Milliseconds: rate in 46..62 bpm (54 +-6 swing +-2 noise) is 968..1304 ms, spread +-25.
            packet.rr.forEach { ms -> assertTrue("rr $ms", ms in 943..1329) }
        }
    }

    // ── DIS identity through the client's own GATT callbacks ─────────────────────────────────────────

    private val ADDR = "AA:BB:CC:DD:EE:FF"
    private fun dis(short: String) = UUID.fromString("0000$short-0000-1000-8000-00805f9b34fb")
    private val SERIAL = dis("2a25"); private val HW = dis("2a27"); private val FW = dis("2a26")
    private val MAKER = dis("2a29"); private val MODEL = dis("2a24"); private val SW = dis("2a28")

    private class DisLink(
        val client: WhoopBleClient,
        val ops: SyntheticStrapGattOps,
        val ledger: com.noop.ble.ledger.InMemoryLinkLedger,
        val caps: com.noop.ble.ledger.InMemoryFirmwareCapabilityStore,
        val gatt: BluetoothGatt,
        val callback: android.bluetooth.BluetoothGattCallback,
    )

    /** A connected, unbonded 5/MG link whose DIS service offers exactly [offered]. */
    private fun disLink(offered: List<UUID>, reads: Map<UUID, SyntheticStrapGattOps.Read>): DisLink {
        val ctx = RuntimeEnvironment.getApplication()
        com.noop.prefs.NoopPrefs.of(ctx).edit().clear().commit()
        val client = track(WhoopBleClient(ctx, bleLooper = Looper.getMainLooper()))
        val ledger = com.noop.ble.ledger.InMemoryLinkLedger()
        val caps = com.noop.ble.ledger.InMemoryFirmwareCapabilityStore(ledger)
        client.diagnosticLinkLedger = ledger
        client.assembly.diagnostics.firmwareCapabilityStore = caps
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(ADDR)
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }.set(gatt, device)
        val service = android.bluetooth.BluetoothGattService(dis("180a"), android.bluetooth.BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val chars = offered.map { BluetoothGattCharacteristic(it, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ) }
        chars.forEach { service.addCharacteristic(it) }
        // The discovered tree, placed directly: no discovery callback is wanted here.
        val shadow = Shadow.extract<org.robolectric.shadows.ShadowBluetoothGatt>(gatt)
        @Suppress("UNCHECKED_CAST")
        (org.robolectric.shadows.ShadowBluetoothGatt::class.java.getDeclaredField("services").apply { isAccessible = true }
            .get(shadow) as java.util.ArrayList<android.bluetooth.BluetoothGattService>).add(service)

        val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        val ops = SyntheticStrapGattOps(SyntheticStrap(), gatt, callback, chars.associateBy { it.uuid })
        ops.reads = reads
        set(client, "gatt", gatt)
        set(client, "gattOps", ops)
        set(client, "lastDevice", device)
        client.assembly.linkEvent(LinkInput.DirectConnect(false))
        callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, android.bluetooth.BluetoothProfile.STATE_CONNECTED)
        ShadowLooper.idleMainLooper()
        set(client, "connectedFamily", DeviceFamily.WHOOP5)
        return DisLink(client, ops, ledger, caps, gatt, callback)
    }

    private fun DisLink.readAndDisconnect(): com.noop.ble.ledger.LinkLedgerRecord {
        assertTrue("a read was issued", client.readDisIdentity())
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
        callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, android.bluetooth.BluetoothProfile.STATE_DISCONNECTED)
        client.awaitDiagnosticWrites()
        return ledger.all().single()
    }

    private fun refusalLatched(): Boolean = com.noop.prefs.NoopPrefs.of(RuntimeEnvironment.getApplication())
        .getBoolean(disRefusedPrefKey(ADDR)!!, false)

    private fun text(v: String) = SyntheticStrapGattOps.Read.Value(v)

    @Test
    fun `unbonded ambiguous DIS is recorded with a three-character serial prefix and the variant unresolved`() {
        val link = disLink(
            offered = listOf(SERIAL, HW, FW, MAKER, MODEL, SW),
            reads = mapOf(SERIAL to text("MGB7654321"), HW to text("WS50_r03"), FW to text("50.41.1.0"),
                MAKER to text("WHOOP"), MODEL to text("ambiguous"), SW to text("1.0")),
        )
        val row = link.readAndDisconnect()
        assertEquals(listOf(SERIAL, HW, FW, MAKER, MODEL, SW), link.ops.readAttempts)
        assertEquals("complete", row.disState)
        assertEquals("unbonded", row.disReadBond)
        assertEquals("ambiguous", row.disModel)
        assertEquals("WS50_r03", row.disHwRev)
        assertEquals("50.41.1.0", row.disFwRev)
        assertEquals("MGB", row.disSerialPrefix)
        assertEquals("unresolved", row.variant)
        // The only firmware this link has is the DIS string, and it is tagged as such.
        assertEquals("50.41.1.0", row.firmwareVersion)
        assertEquals("dis", row.fwSource)
        assertEquals("none", row.helloState)
        val cap = link.caps.find(row.deviceKey, "dis", "50.41.1.0")!!
        assertEquals(1, cap.observedLinkCount)
        assertEquals(com.noop.ble.ledger.TriState.UNKNOWN, cap.helloDecoded)
        // The full serial is in no ledger row and no export.
        assertTrue(!link.ledger.exportRedactedJson().contains("MGB7654321"))
        assertTrue(!link.caps.exportRedactedJson().contains("MGB7654321"))
    }

    @Test
    fun `the same strings with model MG resolve the variant`() {
        val link = disLink(
            offered = listOf(SERIAL, HW, FW, MODEL),
            reads = mapOf(SERIAL to text("MGB7654321"), HW to text("WS50_r03"), FW to text("50.41.1.0"), MODEL to text("MG")),
        )
        val row = link.readAndDisconnect()
        assertEquals("MG", row.variant)
        assertEquals("complete", row.disState)
    }

    @Test
    fun `DIS-only identity revisions refresh the live snapshot without changing firmware or pairing`() {
        val link = disLink(offered = listOf(MODEL), reads = mapOf(MODEL to text("MG")))
        val revision = link.client.linkIdentityRevision.value
        assertTrue(link.client.readDisIdentity())
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertTrue(link.client.linkIdentityRevision.value > revision)
        assertEquals(null, link.client.state.value.strapFirmware)
        assertEquals("MG", link.client.linkIdentitySnapshot()!!.row.variant)
    }

    @Test
    fun `firmware change and link count belong to the source that wins at disconnect`() {
        val link = disLink(offered = listOf(FW), reads = mapOf(FW to text("DIS-new")))
        val key = link.client.activeLinkLedgerSnapshot()!!.deviceKey
        for ((source, previous) in listOf("dis" to "DIS-old", "hello" to "49.3.0.1")) {
            link.caps.recordObservation(com.noop.ble.ledger.FirmwareCapabilityObservation(
                key, "AA:XX:XX:XX:XX:FF", source, previous, "whoop5", 1L, endOfLink = true,
            ))
        }
        assertTrue(link.client.readDisIdentity())
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertEquals("dis", link.client.linkIdentitySnapshot()!!.row.fwSource)
        val cmd = com.noop.protocol.Framing.puffinCommandFrame(SyntheticStrap.CMD_GET_HELLO, 4, ByteArray(4))
        val hello = SyntheticStrap(helloLength = 107).onWrite(SyntheticStrap.WHOOP5_CMD_CHAR, cmd)
            .filterIsInstance<SyntheticStrap.StrapEvent.Notification>().single()
        val response = BluetoothGattCharacteristic(hello.charUuid, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        link.callback.onCharacteristicChanged(link.gatt, response, hello.value)
        repeat(2) {
            link.callback.onConnectionStateChange(link.gatt, BluetoothGatt.GATT_SUCCESS, android.bluetooth.BluetoothProfile.STATE_DISCONNECTED)
        }
        link.client.awaitDiagnosticWrites()
        val closed = link.ledger.all().single()
        assertEquals("DIS-new", closed.disFwRev)
        assertEquals("hello", closed.fwSource)
        assertEquals("50.0.0.1", closed.firmwareVersion)
        assertEquals("49.3.0.1", closed.firmwareChangedFrom)
        assertEquals(1, link.caps.find(key, "hello", "50.0.0.1")!!.observedLinkCount)
        assertEquals(null, link.caps.find(key, "dis", "DIS-new"))
    }

    @Test
    fun `an absent serial and hardware revision still yield the model and firmware`() {
        val link = disLink(
            offered = listOf(FW, MODEL),   // no 0x2A25, no 0x2A27
            reads = mapOf(FW to text("50.41.1.0"), MODEL to text("MG")),
        )
        val row = link.readAndDisconnect()
        assertEquals(listOf(FW, MODEL), link.ops.readAttempts)
        assertEquals("partial", row.disState)
        assertEquals(null, row.disSerialPrefix)
        assertEquals(null, row.disHwRev)
        assertEquals("MG", row.disModel)
        assertEquals("50.41.1.0", row.disFwRev)
        assertEquals("MG", row.variant)
        assertEquals("dis", row.fwSource)
        assertEquals(false, field(link.client, "disChainInFlight"))
    }

    @Test
    fun `a transient read failure is skipped, the rest is read, and no refusal is latched`() {
        val link = disLink(
            offered = listOf(SERIAL, HW, FW, MODEL),
            reads = mapOf(SERIAL to SyntheticStrapGattOps.Read.Fail(133), HW to text("WS50_r03"),
                FW to text("50.41.1.0"), MODEL to text("MG")),
        )
        val row = link.readAndDisconnect()
        assertEquals(listOf(SERIAL, HW, FW, MODEL), link.ops.readAttempts)
        assertEquals("partial", row.disState)
        assertEquals("MG", row.disModel)
        assertEquals("50.41.1.0", row.disFwRev)
        assertTrue("a transport error is not the strap's refusal", !refusalLatched())
    }

    @Test
    fun `an authentication refusal ends the read, is recorded as refused, and is latched`() {
        for (status in intArrayOf(5, 15, 137)) {
            val link = disLink(
                offered = listOf(SERIAL, HW, FW, MODEL),
                reads = mapOf(SERIAL to SyntheticStrapGattOps.Read.Fail(status)),
            )
            val row = link.readAndDisconnect()
            assertEquals("status $status ends the walk", listOf(SERIAL), link.ops.readAttempts)
            assertEquals("refused", row.disState)
            assertEquals(null, row.disModel)
            assertTrue("status $status latches", refusalLatched())
        }
    }

    @Test
    fun `a read the stack does not accept leaves nothing in flight and does not claim DIS was read`() {
        val link = disLink(
            offered = listOf(SERIAL, HW, FW, MODEL),
            reads = mapOf(SERIAL to SyntheticStrapGattOps.Read.Rejected),
        )
        assertTrue("no read was issued", !link.client.readDisIdentity())
        assertEquals(false, field(link.client, "disRead"))
        assertEquals(false, field(link.client, "disChainInFlight"))
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
        link.callback.onConnectionStateChange(link.gatt, BluetoothGatt.GATT_SUCCESS, android.bluetooth.BluetoothProfile.STATE_DISCONNECTED)
        link.client.awaitDiagnosticWrites()
        assertEquals("not_attempted", link.ledger.all().single().disState)
        assertTrue(!refusalLatched())
    }

    @Test
    fun `an accepted read that is never answered leaves the link's row partial, not complete`() {
        val link = disLink(offered = listOf(SERIAL, HW), reads = mapOf(SERIAL to SyntheticStrapGattOps.Read.Silent))
        val row = link.readAndDisconnect()
        assertEquals(listOf(SERIAL), link.ops.readAttempts)
        assertEquals("partial", row.disState)
        assertEquals("unbonded", row.disReadBond)
    }

    @Test
    fun `a strap with no DIS service says so`() {
        val link = disLink(offered = emptyList(), reads = emptyMap())
        // Drop the (empty) service altogether.
        val shadow = Shadow.extract<org.robolectric.shadows.ShadowBluetoothGatt>(link.gatt)
        (org.robolectric.shadows.ShadowBluetoothGatt::class.java.getDeclaredField("services").apply { isAccessible = true }
            .get(shadow) as java.util.ArrayList<*>).clear()
        assertTrue(!link.client.readDisIdentity())
        link.callback.onConnectionStateChange(link.gatt, BluetoothGatt.GATT_SUCCESS, android.bluetooth.BluetoothProfile.STATE_DISCONNECTED)
        link.client.awaitDiagnosticWrites()
        assertEquals("no_service", link.ledger.all().single().disState)
    }

    // ── W3.2 GET_DATA_RANGE end-to-end wiring (R06, R07, R08, R09, R10) ────────────────────────────

    private class DataRangeLink(
        val client: WhoopBleClient,
        val strap: SyntheticStrap,
        val ops: SyntheticStrapGattOps,
        val gatt: BluetoothGatt,
        val callback: android.bluetooth.BluetoothGattCallback,
        val respChar: BluetoothGattCharacteristic,
        val eventChar: BluetoothGattCharacteristic,
        val sync: HistorySync,
    )

    private fun baseRangeBody(
        writePage: Long = 500L,
        trimPage: Long = 200L,
        capacityPages: Long = 1024L,
        recordEstimate: Long = 4660L,
    ): ByteArray = SyntheticStrap.dataRangeBody(
        boundaryPage = 18L,
        readPage = 352L,
        writePage = writePage,
        trimPage = trimPage,
        wrapState = 17L,
        capacityPages = capacityPages,
        recordEstimate = recordEstimate,
        derivedWord = 0x6B49_D100L,
        clocks = listOf(
            0x6B49_C100L to 1L,
            0x6B49_C200L to 8_192L,
            0x6B49_C300L to 16_384L,
            0x6B49_C400L to 32_767L,
        ),
    )

    /** A connected, established WHOOP 5/MG link wired to [SyntheticStrap] with fd4b0002/0003/0004. */
    private fun dataRangeLink(
        scenario: SyntheticStrap.DataRangeScenario?,
        repository: WhoopRepository? = null,
    ): DataRangeLink {
        val ctx = RuntimeEnvironment.getApplication()
        com.noop.prefs.NoopPrefs.of(ctx).edit().clear().commit()
        java.io.File(ctx.filesDir, "live-waiting").deleteRecursively()
        val client = track(if (repository == null) WhoopBleClient(ctx, bleLooper = Looper.getMainLooper()) else WhoopBleClient(ctx, repository, bleLooper = Looper.getMainLooper()))
        client.historyOffloadLedger = com.noop.ble.offload.InMemoryHistoryOffloadLedger()
        client.rawOutbox = com.noop.data.raw.InMemoryRawOutbox()
        client.historyCore = HistoryCoreStandIn()
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(ADDR)
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }.set(gatt, device)

        val cmd = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_CMD_CHAR, BluetoothGattCharacteristic.PROPERTY_WRITE, 0)
        val resp = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_RESPONSE_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        val ev = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_EVENT_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)

        val strap = SyntheticStrap(dataRange = scenario)
        val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        val ops = SyntheticStrapGattOps(strap, gatt, callback, listOf(cmd, resp, ev).associateBy { it.uuid })

        set(client, "gatt", gatt)
        set(client, "gattOps", ops)
        set(client, "cmdCharacteristic", cmd)
        set(client, "lastDevice", device)
        set(client, "connectedFamily", DeviceFamily.WHOOP5)
        set(client, "familyEstablished", true)
        set(client, "connectHandshakeDone", true)
        set(client, "sessionStarted", true)
        @Suppress("UNCHECKED_CAST")
        val stateFlow = field(client, "_state") as kotlinx.coroutines.flow.MutableStateFlow<LiveState>
        stateFlow.value = stateFlow.value.copy(connected = true, bonded = true, encryptedBond = true, historyReady = true)

        val sync = field(client, "sync") as HistorySync
        return DataRangeLink(client, strap, ops, gatt, callback, resp, ev, sync)
    }

    private fun DataRangeLink.beginBackfill() {
        BleTestAccess.invokeMethod(client, "beginBackfill", emptyArray())
    }

    private fun DataRangeLink.deliverNotification(char: BluetoothGattCharacteristic, frame: ByteArray) {
        callback.onCharacteristicChanged(gatt, char, frame)
    }

    /**
     * Mirrors Swift `CoreDataOps.storeFrames` -> `Streams.extractStreams` / `holdsLiveReading`:
     * Android's `WhoopFrameDecoder` hands non-offload frames through `liveBuffer` with their receipt
     * owner intact, and the Swift core stores rows only for intact `REALTIME_DATA`, `EVENT`, and
     * `COMMAND_RESPONSE` `GET_BATTERY_LEVEL(26)` frames (ignoring non-live `COMMAND_RESPONSE` replies
     * such as `GET_DATA_RANGE(34)`, `SEND_HISTORICAL_DATA(22)`, and `HISTORICAL_DATA_RESULT(23)`).
     */
    private class LiveReadingStoreStandIn(private val delegate: LiveStoreStandIn = LiveStoreStandIn()) {
        var refuses: Boolean
            get() = delegate.refuses
            set(value) { delegate.refuses = value }

        val asked get() = delegate.asked

        fun frames(strap: String? = null): List<org.json.JSONObject> = delegate.frames(strap)

        fun answer(op: String, args: String): String? {
            if (op != "live.storeFrames") return delegate.answer(op, args)
            val batch = org.json.JSONObject(args)
            val family = when (batch.optString("family")) {
                "whoop4" -> DeviceFamily.WHOOP4
                "whoop5" -> DeviceFamily.WHOOP5
                else -> return delegate.answer(op, args)
            }
            val incoming = batch.optJSONArray("frames") ?: return delegate.answer(op, args)
            val kept = org.json.JSONArray()
            for (i in 0 until incoming.length()) {
                val entry = incoming.getJSONObject(i)
                val bytes = decodeHex(entry.getString("hex"))
                if (bytes != null && holdsLiveReading(com.noop.protocol.Framing.parseFrame(bytes, family))) {
                    kept.put(entry)
                }
            }
            if (kept.length() == 0) return """{"readRows":{},"newRows":{}}"""
            val filtered = org.json.JSONObject(args).put("frames", kept)
            return delegate.answer(op, filtered.toString())
        }

        private fun decodeHex(hex: String): ByteArray? {
            if (hex.isEmpty() || hex.length % 2 != 0) return null
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                val hi = Character.digit(hex[2 * i], 16)
                val lo = Character.digit(hex[2 * i + 1], 16)
                if (hi < 0 || lo < 0) return null
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }

        private fun holdsLiveReading(parsed: com.noop.protocol.ParsedFrame): Boolean {
            if (!parsed.ok || parsed.crcOk == false) return false
            return when (parsed.typeName) {
                "REALTIME_DATA", "EVENT" -> true
                "COMMAND_RESPONSE" -> parsed.parsed["resp_cmd"] == "GET_BATTERY_LEVEL(26)"
                else -> false
            }
        }
    }

    /**
     * The strap says its battery in two ways. Its event is a live frame: the core reads it and stores the level with the
     * strap's own time (`testABatteryEventOfALiveFrameIsStoredWithTheStrapsOwnTime`). The standard 0x2A19 says a level and no
     * time, and Android stores that itself.
     */
    @Test
    fun distinctBatterySourcesReachTheStoreTwoMinutesApartWithoutGattWrites() {
        val inserted = LinkedBlockingQueue<BatterySample>()
        val dao = Proxy.newProxyInstance(WhoopDao::class.java.classLoader, arrayOf(WhoopDao::class.java)) { _, method, args ->
            when (method.name) {
                "insertBattery" -> (args[0] as List<*>).map {
                    inserted.add(it as BatterySample)
                    1L
                }
                else -> error("Unexpected call: ${method.name}")
            }
        } as WhoopDao
        val core = LiveReadingStoreStandIn()
        com.noop.core.CoreRecord.callSeam = core::answer
        var activeClient: WhoopBleClient? = null
        try {
            val link = dataRangeLink(null, WhoopRepository(dao))
            activeClient = link.client
            batteryFromBothSources(link, core, inserted)
        } finally {
            activeClient?.let(::shutdownAndDrainClient)
            com.noop.core.CoreRecord.callSeam = null
        }
    }

    /** strap-89: while a sync runs the strap goes on sending live. That is in no history on a strap that keeps none. */
    @Test
    fun aLiveFrameThatComesDuringASyncIsStoredToo() {
        val core = LiveReadingStoreStandIn()
        com.noop.core.CoreRecord.callSeam = core::answer
        var activeClient: WhoopBleClient? = null
        try {
            val link = dataRangeLink(null, SyntheticStrapHistory.inMemoryWhoopRepository())
            activeClient = link.client
            set(link.client, "backfilling", true)
            val frame = SyntheticStrap.realtimeHrFrame(unixSec = System.currentTimeMillis() / 1000L, bpm = 62)
            link.deliverNotification(BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_DATA_CHAR,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0), frame)
            ShadowLooper.runUiThreadTasks()
            kotlinx.coroutines.runBlocking { link.client.assembly.flushLive() }
            assertEquals(frame.joinToString("") { "%02x".format(it) }, core.frames().single().getString("hex"))
        } finally {
            activeClient?.let(::shutdownAndDrainClient)
            com.noop.core.CoreRecord.callSeam = null
        }
    }

    /** strap-94: an event of this moment and one of the history look the same, and a block is gone with the link. */
    @Test
    fun `an event that comes during a sync outlives the link`() = anEventOfASyncOutlivesTheLink(isThrownOn = false)

    @Test
    fun `and also when something throws on it`() = anEventOfASyncOutlivesTheLink(isThrownOn = true)

    private fun anEventOfASyncOutlivesTheLink(isThrownOn: Boolean) {
        val core = LiveReadingStoreStandIn()
        com.noop.core.CoreRecord.callSeam = core::answer
        var activeClient: WhoopBleClient? = null
        try {
            // The strap says nothing to the request, so the first block stays open.
            val (client, strap, ops) = historyLink(HistoryScenario(silentNoStart = true, baseUnix = System.currentTimeMillis() / 1000L - 3_600L), ackEnabled = true)
            activeClient = client
            BleTestAccess.invokeMethod(client, "beginBackfill", emptyArray())
            ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
            assertTrue(client.assembly.history.backfilling)
            if (isThrownOn) client.assembly.history.let { history ->
                history.javaClass.getDeclaredField("logUnexpectedMetadata").apply { isAccessible = true }
                    .set(history, { _: ByteArray -> error("a decoder threw") })
            }
            val event = strap.batteryEvent(873, 4012, true).first() as SyntheticStrap.StrapEvent.Notification
            val gatt = field(client, "gatt") as BluetoothGatt
            (field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback).onCharacteristicChanged(gatt,
                BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_EVENT_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0), event.value)
            ShadowLooper.runUiThreadTasks()
            awaitDrain(client)

            client.assembly.history.sync.linkEnded()
            client.assembly.reset()
            kotlinx.coroutines.runBlocking { client.assembly.flushLive() }
            assertEquals("once, as it came", event.value.joinToString("") { "%02x".format(it) }, core.frames().single().getString("hex"))
            assertEquals("the strap was told nothing", 0, whoop5WriteSummary(ops).count { it.first == 23 })
        } finally {
            activeClient?.let(::shutdownAndDrainClient)
            com.noop.core.CoreRecord.callSeam = null
        }
    }

    /** The live way and the block are two ways. A store that refuses the one must not keep the strap from being told of the other. */
    @Test
    fun `an event that the live way refuses does not hold its block back`() {
        val core = LiveReadingStoreStandIn().apply { refuses = true }
        com.noop.core.CoreRecord.callSeam = core::answer
        var activeClient: WhoopBleClient? = null
        try {
            val (client, strap, ops) = historyLink(HistoryScenario(initialTrimPage = 1_000L, initialWritePage = 1_020L, pagesPerChunk = 10L,
                recordsPerChunk = 3, completeFloorPages = 6L, baseUnix = System.currentTimeMillis() / 1000L - 3_600L), ackEnabled = true)
            activeClient = client
            BleTestAccess.invokeMethod(client, "beginBackfill", emptyArray())
            assertTrue(client.assembly.history.backfilling)
            val event = strap.batteryEvent(873, 4012, true).first() as SyntheticStrap.StrapEvent.Notification
            (field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback).onCharacteristicChanged(field(client, "gatt") as BluetoothGatt,
                BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_EVENT_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0), event.value)
            for (i in 0 until 10) {
                ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
                awaitDrain(client)
            }
            assertEquals("both blocks", 2, whoop5WriteSummary(ops).count { it.first == 23 })
            assertEquals(1_020L, strap.historyModel!!.trimPage)
            kotlinx.coroutines.runBlocking { client.assembly.flushLive() }
            assertTrue("the store has refused it", core.asked.isNotEmpty() && core.frames().isEmpty())
            core.refuses = false
            kotlinx.coroutines.runBlocking { client.assembly.flushLive() }
            assertEquals("and it waited", 1, core.frames().size)
        } finally {
            activeClient?.let(::shutdownAndDrainClient)
            com.noop.core.CoreRecord.callSeam = null
        }
    }

    /** strap-80: the strap says its level once, when it changes. One that the store refuses waits, however long that is. */
    @Test
    fun aBatteryLevelThatTheStoreRefusesIsKeptUntilItIsStored() {
        var refuses = true
        val link = dataRangeLink(null, SyntheticStrapHistory.inMemoryWhoopRepository(shouldFailInsert = { refuses }))
        val level = SyntheticStrap(wallStartUnix = 1_760_000_000L).batteryEvent(820, 3950, false).last() as SyntheticStrap.StrapEvent.Notification
        link.deliverNotification(BluetoothGattCharacteristic(SyntheticStrap.BATTERY_LEVEL_CHAR,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0), level.value)
        ShadowLooper.runUiThreadTasks()
        val rows = link.client.assembly.livePersistence
        kotlinx.coroutines.runBlocking {
            checkNotNull(rows.batteryBankJob).join()
            repeat(3) { link.client.assembly.flushBattery() }
            assertEquals("refused, and still there", listOf<Double?>(82.0), rows.batteryRows.map { it.row.soc })
            refuses = false
            link.client.assembly.flushBattery()
        }
        assertTrue(rows.batteryRows.isEmpty())
    }

    private fun batteryFromBothSources(link: DataRangeLink, core: LiveReadingStoreStandIn, inserted: LinkedBlockingQueue<BatterySample>) {
        val t = System.currentTimeMillis() / 1000L - 120L
        val generator = SyntheticStrap(wallStartUnix = t)
        set(link.client, "batchStartedAtMs", android.os.SystemClock.elapsedRealtime() - 60_000L)
        val event = generator.batteryEvent(873, 4012, true).first() as SyntheticStrap.StrapEvent.Notification
        link.deliverNotification(link.eventChar, event.value)
        waitUntil("the event is at the core") { core.frames().size == 1 }
        val handed = core.asked.single()
        assertEquals("whoop5", handed.getString("family"))
        assertEquals("the frame as it came, with the strap's time in it",
            event.value.joinToString("") { "%02x".format(it) }, core.frames().single().getString("hex"))
        assertTrue("and Android makes no second row of it", inserted.isEmpty())

        val batteryChar = BluetoothGattCharacteristic(SyntheticStrap.BATTERY_LEVEL_CHAR,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        val before2a19 = System.currentTimeMillis() / 1000L
        val standard = generator.batteryEvent(820, 3950, false).last() as SyntheticStrap.StrapEvent.Notification
        link.deliverNotification(batteryChar, standard.value)
        val standardRow = checkNotNull(inserted.poll(5, TimeUnit.SECONDS))
        val after2a19 = System.currentTimeMillis() / 1000L
        assertTrue("2A19 timestamp ${standardRow.ts} outside [$before2a19, $after2a19]",
            standardRow.ts in before2a19..after2a19 && standardRow.ts - t >= 120L)
        assertEquals("both are of the same strap", BatterySample(handed.getString("deviceId"), standardRow.ts, 82.0,
            source = BatteryProvenance.STD_2A19, normalizedPct = 82.0), standardRow)
        link.deliverNotification(batteryChar, standard.value)
        kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(5_000L) { (field(link.client, "batteryBankJob") as kotlinx.coroutines.Job).join() }
        }
        assertTrue("Unchanged 2A19 value banked again", inserted.isEmpty())
        assertTrue("Battery ingress must not initiate GATT traffic",
            link.ops.writes.isEmpty() && link.ops.descriptorWrites.isEmpty() && link.ops.readAttempts.isEmpty())
    }

    private fun whoop5WriteSummary(ops: SyntheticStrapGattOps): List<Triple<Int, String, Int>> =
        ops.writesWithType.map { (bytes, writeType) ->
            val opcode = bytes[10].toInt() and 0xFF
            val payloadHex = bytes.copyOfRange(11, bytes.size - 4).joinToString("") { "%02x".format(it) }
            Triple(opcode, payloadHex, writeType)
        }

    private fun putU32LE(dst: ByteArray, offset: Int, value: Long) {
        for (k in 0..3) dst[offset + k] = ((value shr (8 * k)) and 0xFFL).toByte()
    }

    @Suppress("UNCHECKED_CAST")
    private fun logLines(client: WhoopBleClient): List<String> {
        val buf = field(client, "logBuffer") as ArrayDeque<String>
        return synchronized(buf) { buf.toList() }
    }

    @Test
    fun `R06 two-stage PENDING waits without kicking cmd 22 or resending 34, then SUCCESS publishes structured range and kicks once`() {
        val link = dataRangeLink(
            SyntheticStrap.DataRangeScenario.Answer(baseRangeBody(), responseType = SyntheticStrap.TYPE_PUFFIN_COMMAND_RESPONSE),
        )
        link.beginBackfill()

        // t=0: cmd 34 written, PENDING(2) delivered. Must wait — no cmd 22, no extra cmd 34, no state mutation.
        ShadowLooper.runUiThreadTasks()
        assertEquals(listOf(34), whoop5WriteSummary(link.ops).map { it.first })
        assertEquals(null, link.client.state.value.backlogAtConnect)
        assertEquals(null, link.client.state.value.pagesBehindAtConnect)
        assertEquals(null, link.client.assembly.diagnostics.lastStructuredRange)
        assertEquals(null, link.sync.rangeAtStart)

        // Adversarial crafted PENDING carrying full 65-byte body B must still stay Pending!
        val craftedPending = SyntheticStrap.sealWhoop5Response(0x50, 34, 1, 2, baseRangeBody(), pad4 = true)
        link.deliverNotification(link.respChar, craftedPending)
        ShadowLooper.idleMainLooper(250, TimeUnit.MILLISECONDS)
        assertEquals(listOf(34), whoop5WriteSummary(link.ops).map { it.first })
        assertEquals(null, link.client.state.value.backlogAtConnect)

        // t=500ms: padded SUCCESS arrives -> publishes Structured, clears sessionOldestUnix, kicks cmd 22 ONCE.
        link.sync.oldestUnix = 1_750_000_000L // seed stale bound to verify atomic clear
        ShadowLooper.idleMainLooper(250, TimeUnit.MILLISECONDS)
        val readout = link.client.state.value.backlogAtConnect!!
        assertTrue(!readout.heuristic)
        assertEquals(300L, readout.backlogPages)
        assertEquals(78L, readout.estimatedMinutes)
        assertEquals(0x6B49_C400L, readout.newestUnix)
        assertEquals(300, link.client.state.value.pagesBehindAtConnect)
        assertEquals(300L, link.client.assembly.diagnostics.lastStructuredRange?.backlogPages)
        assertEquals(300L, link.sync.rangeAtStart?.backlogPages)
        assertEquals(null, link.sync.oldestUnix)
        assertEquals(listOf(34, 22), whoop5WriteSummary(link.ops).map { it.first })

        // A later valid range may refresh the link readout, not the start-of-attempt snapshot.
        val dupSuccess = SyntheticStrap.sealWhoop5Response(0x52, 34, 1, 1, baseRangeBody(writePage = 600L), pad4 = true)
        link.deliverNotification(link.respChar, dupSuccess)
        ShadowLooper.idleMainLooper(2500, TimeUnit.MILLISECONDS)
        assertEquals(listOf(34, 22), whoop5WriteSummary(link.ops).map { it.first })
        assertEquals(400L, link.client.assembly.diagnostics.lastStructuredRange?.backlogPages)
        assertEquals(300L, link.sync.rangeAtStart?.backlogPages)
        assertTrue(logLines(link.client).any { it.contains("GET_DATA_RANGE [STRUCTURED]") })
        val snapshots = logLines(link.client).filter { it.contains("backlog at session start:") }
        assertEquals(1, snapshots.size)
        assertTrue(snapshots.single().contains("300 pages (about 78 min, estimate)"))
    }

    @Test
    fun `R06 PendingOnly holds off until 2000ms fail-open, fires single cmd 22, and late final does not double kick`() {
        val link = dataRangeLink(SyntheticStrap.DataRangeScenario.PendingOnly(pad4 = true))
        link.beginBackfill()

        ShadowLooper.runUiThreadTasks()
        ShadowLooper.idleMainLooper(1999, TimeUnit.MILLISECONDS)
        assertEquals("no cmd 22 before 2000ms", listOf(34), whoop5WriteSummary(link.ops).map { it.first })
        assertEquals(null, link.client.state.value.backlogAtConnect)

        ShadowLooper.idleMainLooper(5, TimeUnit.MILLISECONDS)
        assertEquals("single fail-open cmd 22 at 2000ms", listOf(34, 22), whoop5WriteSummary(link.ops).map { it.first })

        // Late final SUCCESS publishes range without kicking a second cmd 22.
        val lateSuccess = SyntheticStrap.sealWhoop5Response(0x60, 34, 1, 1, baseRangeBody(), pad4 = true)
        link.deliverNotification(link.respChar, lateSuccess)
        ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
        assertEquals(300L, link.client.state.value.backlogAtConnect?.backlogPages)
        assertEquals(listOf(34, 22), whoop5WriteSummary(link.ops).map { it.first })
    }

    @Test
    fun `Blocker 9 late correlated GET_DATA_RANGE after 2s fallback forwards trimPage without double kick or backdating telemetry`() {
        val link = dataRangeLink(SyntheticStrap.DataRangeScenario.PendingOnly(pad4 = true))
        val standIn = link.client.historyCore as HistoryCoreStandIn
        link.beginBackfill()

        // 2s fallback fires SEND_HISTORICAL_DATA once; pre-range stays unavailable.
        ShadowLooper.runUiThreadTasks()
        ShadowLooper.idleMainLooper(2005, TimeUnit.MILLISECONDS)
        assertEquals("single cmd 22 on 2s fallback", listOf(34, 22), whoop5WriteSummary(link.ops).map { it.first })
        assertEquals("no external range forwarded yet (only begin's -1 reset)", listOf(Triple(-1L, -1L, -1L)), standIn.externalRanges)
        assertEquals(null, link.client.assembly.diagnostics.activeOffloadRangeBefore)
        assertEquals(null, link.sync.rangeAtStart)

        // Uncorrelated reply (wrong originSeq = 99) MUST be ignored by setExternalRange and leave correlation armed.
        val wrongSeq = SyntheticStrap.sealWhoop5Response(
            0x61, 34, 99, 1, baseRangeBody(trimPage = 100L, writePage = 400L, capacityPages = 1024L), pad4 = true,
        )
        link.deliverNotification(link.respChar, wrongSeq)
        assertEquals("uncorrelated reply must NOT forward to setExternalRange", listOf(Triple(-1L, -1L, -1L)), standIn.externalRanges)

        // Matching correlated SUCCESS(1) (originSeq = 1) arrives after fallback kick:
        // forwards trimPage=200 (NEVER readPage=352), writePage=500, cap=1024 WITHOUT double-kicking or backdating pre-range!
        val matchedLate = SyntheticStrap.sealWhoop5Response(
            0x62, 34, 1, 1, baseRangeBody(trimPage = 200L, writePage = 500L, capacityPages = 1024L), pad4 = true,
        )
        link.deliverNotification(link.respChar, matchedLate)
        ShadowLooper.idleMainLooper(250, TimeUnit.MILLISECONDS)
        assertEquals("must NOT kick cmd 22 a second time", listOf(34, 22), whoop5WriteSummary(link.ops).map { it.first })
        assertEquals(
            "late correlated range MUST forward trimPage (200), never readPage (352)",
            listOf(Triple(-1L, -1L, -1L), Triple(200L, 500L, 1024L)),
            standIn.externalRanges,
        )
        assertEquals("pre-range telemetry MUST NOT be backdated after fallback kick", null, link.client.assembly.diagnostics.activeOffloadRangeBefore)
        assertEquals("rangeAtStart MUST remain null after fallback kick", null, link.sync.rangeAtStart)

        // A second duplicate reply with originSeq = 1 is ignored once the correlated request was consumed.
        val duplicateLate = SyntheticStrap.sealWhoop5Response(
            0x63, 34, 1, 1, baseRangeBody(trimPage = 210L, writePage = 600L, capacityPages = 1024L), pad4 = true,
        )
        link.deliverNotification(link.respChar, duplicateLate)
        assertEquals(
            "duplicate late reply must NOT overwrite forwarded external range",
            listOf(Triple(-1L, -1L, -1L), Triple(200L, 500L, 1024L)),
            standIn.externalRanges,
        )

        // Stale-generation reply after offload generation advances MUST be ignored.
        val staleSeq = 1
        link.client.assembly.diagnostics.offloadRangeBeforeSeq = staleSeq
        link.client.assembly.diagnostics.offloadRangeBeforeGeneration = link.client.assembly.history.offloadGeneration.get() - 1
        standIn.externalRanges.clear()
        val staleGenReply = SyntheticStrap.sealWhoop5Response(
            0x64, 34, staleSeq, 1, baseRangeBody(trimPage = 220L, writePage = 650L, capacityPages = 1024L), pad4 = true,
        )
        link.deliverNotification(link.respChar, staleGenReply)
        assertEquals("stale-generation reply must NOT forward to setExternalRange", emptyList<Triple<Long, Long, Long>>(), standIn.externalRanges)
    }

    @Test
    fun `R07 and R08 failure shapes and malformed frames incl EVENT 34 never overwrite a prior good sample, while rev-2 uses HEURISTIC`() {
        android.os.SystemClock.setCurrentTimeMillis(1_800_000_000_000L)
        val link = dataRangeLink(scenario = null)
        // Establish prior good Structured sample first
        val good = SyntheticStrap.sealWhoop5Response(0x10, 34, 1, 1, baseRangeBody(), pad4 = true)
        link.deliverNotification(link.respChar, good)
        assertEquals(null, link.sync.rangeAtStart)
        assertTrue(logLines(link.client).none { it.contains("backlog at session start:") })
        assertEquals(300L, link.client.state.value.backlogAtConnect?.backlogPages)
        assertEquals(300, link.client.state.value.pagesBehindAtConnect)
        assertEquals(0x6B49_C400L, field(link.client, "strapNewestTs"))
        val goodStructured = link.client.assembly.diagnostics.lastStructuredRange!!

        // R07 failures: status=0, status=3, status=0xEE + full B, status=1 + rev-1 zero body
        val failures = listOf(
            SyntheticStrap.sealWhoop5Response(0x11, 34, 2, 0, ByteArray(65).also { it[0] = 1 }, pad4 = true),
            SyntheticStrap.sealWhoop5Response(0x12, 34, 3, 3, ByteArray(0), pad4 = true),
            SyntheticStrap.sealWhoop5Response(0x13, 34, 4, 0xEE, baseRangeBody(writePage = 900L), pad4 = true),
            SyntheticStrap.sealWhoop5Response(0x14, 34, 5, 1, ByteArray(65).also { it[0] = 1 }, pad4 = true),
        )
        // R08 malformed negative controls: rev-1 64B, rev-1 nonzero pad, bad CRC32, bad CRC16, EVENT(0x30) 34
        val corruptSample = SyntheticStrap.sealWhoop5Response(
            0x19, 34, 10, 1, baseRangeBody(writePage = 900L).also { putU32LE(it, 57, 0x6900_0000L) }, pad4 = true,
        )
        val badCrc32 = corruptSample.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0xFF).toByte() }
        val badCrc16 = corruptSample.copyOf().also { it[6] = (it[6].toInt() xor 0xFF).toByte() }
        val event34 = SyntheticStrap.sealWhoop5Response(
            0x15, 34, 6, 1, baseRangeBody(writePage = 900L), pad4 = true, type = SyntheticStrap.TYPE_EVENT,
        )
        val malformed = listOf(
            SyntheticStrap.sealWhoop5Response(0x16, 34, 7, 1, baseRangeBody(writePage = 900L).copyOf(64), pad4 = false),
            SyntheticStrap.sealWhoop5Response(0x17, 34, 8, 1, baseRangeBody(writePage = 900L) + byteArrayOf(0, 9), pad4 = false),
            badCrc32,
            badCrc16,
        )

        for (frame in failures + malformed) {
            link.deliverNotification(link.respChar, frame)
            assertEquals("backlogAtConnect must not be overwritten", 300L, link.client.state.value.backlogAtConnect?.backlogPages)
            assertEquals("pagesBehindAtConnect must not be overwritten", 300, link.client.state.value.pagesBehindAtConnect)
            assertEquals("strapNewestTs must not be overwritten", 0x6B49_C400L, field(link.client, "strapNewestTs"))
            assertEquals("lastStructuredRange must not be overwritten", goodStructured, link.client.assembly.diagnostics.lastStructuredRange)
        }

        // EVENT(0x30) BLE_REALTIME_HR_OFF(34) must be blocked at outer gate (not even dumped as Get Data Range!)
        val rawDumpCountBefore = logLines(link.client).count { it.contains("Get Data Range raw frame") }
        link.deliverNotification(link.eventChar, event34)
        link.deliverNotification(link.respChar, event34)
        val rawDumpCountAfter = logLines(link.client).count { it.contains("Get Data Range raw frame") }
        assertEquals("EVENT(0x30) 34 must never enter GET_DATA_RANGE branch", rawDumpCountBefore, rawDumpCountAfter)
        assertEquals(300L, link.client.state.value.backlogAtConnect?.backlogPages)

        // R08 positive control: unknown rev-2 69B body -> HeuristicFallback with backlogPages=null and HEURISTIC log
        val rev2Body = ByteArray(69).also { b ->
            b[0] = 2
            putU32LE(b, 5, 352L); putU32LE(b, 9, 500L); putU32LE(b, 13, 200L); putU32LE(b, 21, 1024L)
            putU32LE(b, 33, 0x6800_0000L); putU32LE(b, 57, 0x6900_0000L)
            b[65] = 5; b[66] = 6; b[67] = 7; b[68] = 8
        }
        val rev2Frame = SyntheticStrap.sealWhoop5Response(0x18, 34, 9, 1, rev2Body, pad4 = false)
        link.deliverNotification(link.respChar, rev2Frame)
        val hReadout = link.client.state.value.backlogAtConnect!!
        assertTrue("rev-2 must be labelled heuristic", hReadout.heuristic)
        assertEquals(null, hReadout.backlogPages)
        assertEquals(null, hReadout.estimatedMinutes)
        assertEquals(0x6900_0000L, hReadout.newestUnix)
        assertEquals(0x6800_0000L, hReadout.oldestUnix)
        assertEquals(0x6800_0000L, link.sync.oldestUnix)
        assertEquals(null, link.client.state.value.pagesBehindAtConnect)
        assertTrue(logLines(link.client).any { it.contains("HEURISTIC") })

        val noTimestamps = ByteArray(69).also { it[0] = 2 }
        link.deliverNotification(link.respChar, SyntheticStrap.sealWhoop5Response(0x1A, 34, 10, 1, noTimestamps))
        assertEquals(null, link.client.state.value.backlogAtConnect?.newestUnix)
        assertEquals(null, link.sync.oldestUnix)
    }

    @Test
    fun `WHOOP4 exposes a high-bit newest clock without narrowing it into the offload correlation`() {
        val link = dataRangeLink(scenario = null)
        set(link.client, "connectedFamily", DeviceFamily.WHOOP4)
        val response = BluetoothGattCharacteristic(
            UUID.fromString("61080003-8d6d-82b8-614a-1c8cb0f8dcc6"), BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0,
        )
        val body = baseRangeBody().also { putU32LE(it, 57, 0x8000_0001L) }
        val frame = SyntheticStrap.sealWhoop4Response(1, 34, 1, 1, body, trailingPadZeroBytes = 2)
        link.deliverNotification(response, frame)
        assertEquals(0x8000_0001L, link.client.state.value.backlogAtConnect?.newestUnix)

        link.beginBackfill()
        assertEquals(300L, link.sync.rangeAtStart?.backlogPages)
    }

    @Test
    fun `R09 ring fault reports unavailable backlog without exception, recovers on valid successor, and clears on disconnect`() {
        val link = dataRangeLink(scenario = null)
        val capZero = SyntheticStrap.sealWhoop5Response(0x20, 34, 1, 1, baseRangeBody(capacityPages = 0L), pad4 = true)
        link.deliverNotification(link.respChar, capZero)

        val faultReadout = link.client.state.value.backlogAtConnect!!
        assertTrue(!faultReadout.heuristic)
        assertEquals(null, faultReadout.backlogPages)
        assertEquals(com.noop.protocol.DataRangeReply.RingFault.CAPACITY_ZERO, faultReadout.ringFault)
        assertEquals(null, link.client.state.value.pagesBehindAtConnect)

        // Valid successor recovers cleanly to 300 pages
        val valid = SyntheticStrap.sealWhoop5Response(0x21, 34, 2, 1, baseRangeBody(), pad4 = true)
        link.deliverNotification(link.respChar, valid)
        assertEquals(300L, link.client.state.value.backlogAtConnect?.backlogPages)
        assertEquals(null, link.client.state.value.backlogAtConnect?.ringFault)
        assertEquals(300, link.client.state.value.pagesBehindAtConnect)

        // Disconnect clears backlogAtConnect, pagesBehindAtConnect, and lastStructuredRange
        link.callback.onConnectionStateChange(
            link.gatt, BluetoothGatt.GATT_SUCCESS, android.bluetooth.BluetoothProfile.STATE_DISCONNECTED,
        )
        assertEquals(null, link.client.state.value.backlogAtConnect)
        assertEquals(null, link.client.state.value.pagesBehindAtConnect)
        assertEquals(null, link.client.assembly.diagnostics.lastStructuredRange)
    }

    @Test
    fun `R10 default-off ACK and exact BLE write parity through a synthetic history chunk`() {
        // Baseline run: dataRange = null (cmd 34 unanswered -> 2s fail-open kicks cmd 22)
        val baseline = dataRangeLink(scenario = null)
        baseline.beginBackfill()
        ShadowLooper.idleMainLooper(2500, TimeUnit.MILLISECONDS)

        // Structured run: two-stage PENDING -> +500ms SUCCESS -> kicks cmd 22
        val structured = dataRangeLink(
            SyntheticStrap.DataRangeScenario.Answer(baseRangeBody(), pad4 = true, pendingDelayMs = 500L),
        )
        structured.beginBackfill()
        ShadowLooper.idleMainLooper(2500, TimeUnit.MILLISECONDS)

        // Exercise the real ACK guard by replaying a complete WHOOP 5 history chunk through [HistorySync.ingest]
        val histStart = SyntheticStrap.sealWhoop5Frame(56, 0x30, com.noop.protocol.MetadataType.HISTORY_START.rawValue, ByteArray(18))
        val histRec = SyntheticStrap.sealWhoop5Frame(47, 1, 0, ByteArray(25))
        val histEndPayload = ByteArray(18).also { p ->
            putU32LE(p, 0, 1_784_867_838L) // unix at frame[11]
            putU32LE(p, 10, 42L)           // trim at frame[21]
        }
        val histEnd = SyntheticStrap.sealWhoop5Frame(56, 0x31, com.noop.protocol.MetadataType.HISTORY_END.rawValue, histEndPayload)
        for (link in listOf(baseline, structured)) {
            kotlinx.coroutines.runBlocking {
                link.sync.give(histStart)
                link.sync.give(histRec)
                link.sync.give(histEnd)
            }
            assertTrue(
                "replay must reach the default-off ACK guard after the durable barriers",
                logLines(link.client).any { it.contains("(trim=42)") && it.contains("not told, because acknowledgement is off") },
            )
        }
        ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)

        // Exact ordered (opcode, payload, ATT write type) parity through chunk END.
        val trace = whoop5WriteSummary(structured.ops)
        assertEquals(whoop5WriteSummary(baseline.ops), trace)
        assertEquals(listOf(34, 22), trace.map { it.first })
    }

    // ── W3.3 end-to-end Peek Mode vs Opt-In ACK 23 Drain + Abort Fencing ──────────────────────────

    private fun historyLink(
        history: HistoryScenario,
        ackEnabled: Boolean,
    ): Triple<WhoopBleClient, SyntheticStrap, SyntheticStrapGattOps> {
        val ctx = RuntimeEnvironment.getApplication()
        com.noop.prefs.NoopPrefs.of(ctx).edit().clear().commit()
        com.noop.prefs.NoopPrefs.setHistoryAckEnabled(ctx, ackEnabled)
        java.io.File(ctx.filesDir, "live-waiting").deleteRecursively()

        val client = track(WhoopBleClient(ctx, SyntheticStrapHistory.inMemoryWhoopRepository(), bleLooper = Looper.getMainLooper()))
        client.rawOutbox = com.noop.data.raw.InMemoryRawOutbox()
        client.historyOffloadLedger = com.noop.ble.offload.InMemoryHistoryOffloadLedger()
        client.historyCore = HistoryCoreStandIn()

        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(ADDR)
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }.set(gatt, device)

        val cmd = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_CMD_CHAR, BluetoothGattCharacteristic.PROPERTY_WRITE, 0)
        val resp = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_RESPONSE_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        val ev = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_EVENT_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        val data = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_DATA_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        val aux = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_AUX_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)

        val strap = SyntheticStrap(history = history)
        val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        val ops = SyntheticStrapGattOps(strap, gatt, callback, listOf(cmd, resp, ev, data, aux).associateBy { it.uuid })

        set(client, "gatt", gatt)
        set(client, "gattOps", ops)
        set(client, "cmdCharacteristic", cmd)
        set(client, "lastDevice", device)
        set(client, "connectedFamily", DeviceFamily.WHOOP5)
        set(client, "familyEstablished", true)
        set(client, "connectHandshakeDone", true)
        set(client, "sessionStarted", true)
        @Suppress("UNCHECKED_CAST")
        val stateFlow = field(client, "_state") as kotlinx.coroutines.flow.MutableStateFlow<LiveState>
        stateFlow.value = stateFlow.value.copy(
            connected = true,
            bonded = true,
            encryptedBond = true,
            historyReady = true,
            strapFirmware = "50.41.1.0",
        )
        return Triple(client, strap, ops)
    }

    private fun awaitDrain(client: WhoopBleClient) {
        val job = field(client, "lastBackfillDrainJob") as? kotlinx.coroutines.Job
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (job?.isCompleted == false && System.nanoTime() < deadline) {
            ShadowLooper.runUiThreadTasks()
            Thread.yield()
        }
        assertTrue("offload drain did not settle", job?.isCompleted != false)
        ShadowLooper.runUiThreadTasks()
    }

    @Test
    fun `W3_3 end-to-end peek sends zero cmd 23 leaves lastSyncAt null stamps lastPeekAt and logs local repeat limit with range_after`() {
        val (client, strap, ops) = historyLink(
            history = HistoryScenario(
                initialTrimPage = 1_000L,
                initialWritePage = 1_020L,
                pagesPerChunk = 10L,
                recordsPerChunk = 3,
                baseUnix = (System.currentTimeMillis() / 1000L) - 3600L,
            ),
            ackEnabled = false,
        )
        BleTestAccess.invokeMethod(client, "beginBackfill", emptyArray())
        // Drive GET_DATA_RANGE (100ms), START+records+END, 4 END resends (8s), local quiet window and post-range.
        for (i in 0 until 18) {
            ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
            awaitDrain(client)
        }

        val opcodes = whoop5WriteSummary(ops).map { it.first }
        assertTrue("Peek must send ZERO opcode 23, saw $opcodes", 23 !in opcodes)
        assertTrue("Peek must query GET_DATA_RANGE before & after", opcodes.count { it == 34 } >= 2)
        assertEquals(1_000L, strap.historyModel!!.trimPage)
        assertEquals("Peek must NEVER stamp lastSyncAt", null, client.state.value.lastSyncAt)
        assertTrue("Peek must stamp lastPeekAt", client.state.value.lastPeekAt != null)

        val attempt = client.historyOffloadLedger.latestAttempt()!!
        assertEquals(com.noop.ble.offload.OffloadMode.PEEK, attempt.mode)
        assertEquals(com.noop.ble.offload.OffloadEnd.PEEK_REPEAT_LIMIT, attempt.end)
        assertEquals(0, attempt.acksSent)
        assertEquals(20L, attempt.backlogPagesBefore)
        assertEquals(20L, attempt.backlogPagesAfter)
        assertTrue(attempt.summary!!.startsWith("peek: acknowledgement off, "))
        assertTrue(attempt.summary!!.contains("before and after"))
        assertTrue(!attempt.summary!!.contains("History synced", ignoreCase = true))
    }

    /** strap-51: a 5/MG that stays connected and sends nothing. It was not read, and the page says what is missing. */
    @Test
    fun `a WHOOP 5 that sends no history is not called read and the page says so`() {
        val (client, _, _) = historyLink(
            history = HistoryScenario(initialTrimPage = 1_000L, initialWritePage = 1_020L, pagesPerChunk = 10L, recordsPerChunk = 3,
                baseUnix = (System.currentTimeMillis() / 1000L) - 3600L),
            ackEnabled = false,
        )
        @Suppress("UNCHECKED_CAST")
        (field(client, "confirmedNotifyChars") as MutableSet<java.util.UUID>).addAll(WHOOP5_NOTIFY_CHARS)
        fun silentSync() {
            client.assembly.history.backfilling = true
            client.assembly.exitBackfilling("timeout")
        }
        silentSync()
        assertEquals("one quiet sync is no news", null, client.state.value.lastSyncError)
        assertEquals("nothing came, so nothing was read", null, client.state.value.lastPeekAt)
        silentSync()
        assertEquals("The strap is connected and sent no history. Goose asks for it again.", client.state.value.lastSyncError)
        assertEquals(null, client.state.value.lastPeekAt)

        client.assembly.history.offloadFramesThisSession = 2
        silentSync()
        assertEquals("a START without a record is no history",
            "The strap is connected and sent no history. Goose asks for it again.", client.state.value.lastSyncError)
        assertEquals("and nothing was read", null, client.state.value.lastPeekAt)

        client.assembly.history.backfilling = true
        client.assembly.history.recordFramesThisSession = 12
        client.assembly.exitBackfilling("timeout")
        assertEquals("records came, so the line goes", null, client.state.value.lastSyncError)
    }

    /** strap-127: history stands still when the phone cannot store, and the page looked as after any other sync. */
    @Test
    fun `the page says when a sync could not be stored, and when it did not arrive whole`() {
        val (client, _, _) = historyLink(
            history = HistoryScenario(initialTrimPage = 1_000L, initialWritePage = 1_020L, pagesPerChunk = 10L, recordsPerChunk = 3,
                baseUnix = (System.currentTimeMillis() / 1000L) - 3600L),
            ackEnabled = false,
        )
        val totals = client.assembly.history.sync.totals
        fun endsWith(reason: String): String? {
            client.assembly.history.backfilling = true
            client.assembly.exitBackfilling(reason)
            return client.state.value.lastSyncError
        }
        totals.holdsBack = true
        assertEquals("the strap still has a part of it", SYNC_NOT_WHOLE, endsWith("HISTORY_COMPLETE"))
        totals.cannotStore = true
        for (reason in listOf("HISTORY_COMPLETE", "timeout", "aborted by user")) assertEquals(reason, SYNC_NOT_STORED, endsWith(reason))
        totals.cannotStore = false
        totals.holdsBack = false
        assertEquals("a whole sync takes the line away", null, endsWith("HISTORY_COMPLETE"))
    }

    /** The register's worst case here: a record that something throws on, and a strap that is told it may free it. The record gets there. */
    @Test
    fun `a throw on a history frame loses nothing, because the frame is handed over all the same`() {
        val (client, strap, ops) = historyLink(
            history = HistoryScenario(initialTrimPage = 1_000L, initialWritePage = 1_020L, pagesPerChunk = 10L, recordsPerChunk = 3,
                completeFloorPages = 6L, baseUnix = (System.currentTimeMillis() / 1000L) - 3600L),
            ackEnabled = true,
        )
        // The first thing that the decoder does with a frame, long before the sync has it.
        var records = 0
        val history = client.assembly.history
        history.javaClass.getDeclaredField("logUnexpectedMetadata").apply { isAccessible = true }.set(history, { frame: ByteArray ->
            if (com.noop.protocol.HistoryMetadata.rawType(frame, DeviceFamily.WHOOP5) == 47 && ++records == 2) error("a decoder threw")
        })
        BleTestAccess.invokeMethod(client, "beginBackfill", emptyArray())
        for (i in 0 until 10) {
            ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
            awaitDrain(client)
        }
        assertTrue("the strap sent its records", records >= 3)
        val block = chunkRowsOf(client).first()
        assertEquals("the core has the record that threw", 3, block.receivedCount)
        assertEquals(null, block.withheldReason)
        assertTrue("so the strap may free it", whoop5WriteSummary(ops).count { it.first == 23 } > 0)
        assertTrue(strap.historyModel!!.trimPage > 1_000L)
    }

    /** strap-98: the rest of the record holds no start of a frame, so it came to nobody, and its block was acknowledged. */
    @Test
    fun `a record that lost its first piece tells the strap nothing`() {
        val (client, strap, ops) = historyLink(
            history = HistoryScenario(initialTrimPage = 1_000L, initialWritePage = 1_020L, pagesPerChunk = 10L, recordsPerChunk = 3,
                completeFloorPages = 6L, baseUnix = (System.currentTimeMillis() / 1000L) - 3600L, firstPieceLostAt = setOf(1)),
            ackEnabled = true,
        )
        BleTestAccess.invokeMethod(client, "beginBackfill", emptyArray())
        for (i in 0 until 10) {
            ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
            awaitDrain(client)
        }
        assertEquals("no acknowledgement", 0, whoop5WriteSummary(ops).count { it.first == 23 })
        assertEquals("so the strap keeps the block", 1_000L, strap.historyModel!!.trimPage)
        assertEquals(null, client.state.value.lastSyncAt)
        val block = chunkRowsOf(client).first()
        assertEquals("frameMissed", block.withheldReason)
        assertEquals("the two whole ones", 2, block.receivedCount)
    }

    private fun chunkRowsOf(client: WhoopBleClient): List<com.noop.ble.offload.OffloadChunkRow> =
        client.historyOffloadLedger.recentAttempts(limit = 10)
            .mapNotNull { client.historyOffloadLedger.attemptWithChunks(it.id) }
            .flatMap { it.chunkRows }

    private class Synced(val strap: SyntheticStrap, val acknowledged: Int, val blocks: List<com.noop.ble.offload.OffloadChunkRow>)

    /** A sync of two blocks with three records each. */
    private fun syncOf(besides: List<Pair<UUID, ByteArray>> = emptyList(), typeDamagedAt: Map<Int, Int> = emptyMap()): Synced {
        com.noop.core.CoreRecord.callSeam = LiveReadingStoreStandIn()::answer
        var activeClient: WhoopBleClient? = null
        try {
            val (client, strap, ops) = historyLink(
                history = HistoryScenario(initialTrimPage = 1_000L, initialWritePage = 1_020L, pagesPerChunk = 10L, recordsPerChunk = 3,
                    completeFloorPages = 6L, baseUnix = (System.currentTimeMillis() / 1000L) - 3600L,
                    besidesTheRecords = besides, typeDamagedAt = typeDamagedAt),
                ackEnabled = true,
            )
            activeClient = client
            BleTestAccess.invokeMethod(client, "beginBackfill", emptyArray())
            for (i in 0 until 10) {
                ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
                awaitDrain(client)
            }
            return Synced(strap, whoop5WriteSummary(ops).count { it.first == 23 }, chunkRowsOf(client))
        } finally {
            activeClient?.let(::shutdownAndDrainClient)
            com.noop.core.CoreRecord.callSeam = null
        }
    }

    private fun event(): ByteArray =
        (SyntheticStrap().batteryEvent(873, 4012, true).first() as SyntheticStrap.StrapEvent.Notification).value

    /** Build 10 V2 Fix 3: stray bytes or lost first piece on EVENT_04 must NOT hold a clean DATA_05 block. */
    @Test
    fun `an event that lost its first piece on its own channel tells the strap nothing`() {
        val whole = event()
        val rest = whole.copyOfRange(maxOf(12, whole.indexOfLast { it == 0xAA.toByte() } + 1), whole.size)
        val sync = syncOf(besides = listOf(SyntheticStrap.WHOOP5_EVENT_CHAR to rest))
        assertEquals("non-DATA_05 stray must not hold DATA_05 blocks", 2, sync.acknowledged)
        assertEquals(1_020L, sync.strap.historyModel!!.trimPage)
        assertEquals(null, sync.blocks.first().withheldReason)
    }

    /** Build 10 V2 Fix 3: mid-fragment half-frame on EVENT_04 at HISTORY_END must NOT poison a clean DATA_05 block. */
    @Test
    fun `an event that lost its last piece on its own channel tells the strap nothing`() {
        val sync = syncOf(besides = listOf(SyntheticStrap.WHOOP5_EVENT_CHAR to event().copyOfRange(0, 20)))
        assertEquals("non-DATA_05 half-frame at END must not hold DATA_05 blocks", 2, sync.acknowledged)
        assertEquals(1_020L, sync.strap.historyModel!!.trimPage)
        assertEquals(null, sync.blocks.first().withheldReason)
    }

    @Test
    fun `an event in two pieces that both come does not hold its block back`() {
        val whole = event()
        val sync = syncOf(besides = listOf(SyntheticStrap.WHOOP5_EVENT_CHAR to whole.copyOfRange(0, 20),
            SyntheticStrap.WHOOP5_EVENT_CHAR to whole.copyOfRange(20, whole.size)))
        assertEquals("both blocks", 2, sync.acknowledged)
        assertEquals("three historical records; live EVENT_04 excluded from historical block count", 3, sync.blocks.first().frames)
    }

    /** The number in the END counts them, so DATA_05 console/unmapped frames belong to their block; non-DATA_05 live traffic does not. */
    @Test
    fun `the strap's text and an unmapped frame are frames of their block`() {
        for (type in listOf(50, 54)) {
            val frame = SyntheticStrap.sealInner(byteArrayOf(type.toByte(), 1, 0) + ByteArray(16))
            val sync = syncOf(besides = listOf(SyntheticStrap.WHOOP5_DATA_CHAR to frame))
            assertEquals("type $type on DATA_05: three records and this", 4, sync.blocks.first().frames)
            assertEquals("type $type on DATA_05: and nothing is held for it", 2, sync.acknowledged)
        }
        // Non-DATA_05 live packets (EVENT_04 / AUX_07 / CMD_03) never inflate DATA_05 block counts.
        val liveConsole = SyntheticStrap.sealInner(byteArrayOf(50, 1, 0) + ByteArray(16))
        val livePuffin = SyntheticStrap.sealInner(byteArrayOf(54, 1, 0) + ByteArray(16))
        val isolated = syncOf(besides = listOf(
            SyntheticStrap.WHOOP5_EVENT_CHAR to liveConsole,
            SyntheticStrap.WHOOP5_AUX_CHAR to livePuffin,
            SyntheticStrap.WHOOP5_RESPONSE_CHAR to liveConsole,
        ))
        assertEquals("non-DATA_05 live packets must not inject into DATA_05 block frames", 3, isolated.blocks.first().frames)
        assertEquals("both blocks ACK cleanly", 2, isolated.acknowledged)
    }

    /** 50 is console text, which was only counted, and 40 is a live reading, which is no part of a sync. */
    @Test
    fun `a record whose type is damaged stays in its block, which is asked for once more`() {
        for (type in listOf(50, 40)) {
            val block = syncOf(typeDamagedAt = mapOf(1 to type)).blocks.first()
            assertEquals("type $type", "frameBroken", block.withheldReason)
            assertEquals("type $type is kept as it came", 3, block.frames)
        }
    }

    /** Nobody has said what comes on the fourth channel. Bytes there that are no frame must not stop every sync. */
    @Test
    fun `what is no frame on the unnamed channel does not hold a block back`() {
        val sync = syncOf(besides = listOf(SyntheticStrap.WHOOP5_AUX_CHAR to byteArrayOf(1, 2, 3, 0xAA.toByte(), 1)))
        assertEquals("both blocks", 2, sync.acknowledged)
        assertEquals(1_020L, sync.strap.historyModel!!.trimPage)
    }

    /** Build 10 V2 Fix 3: losses or CRC errors on UNNAMED_07 (fd4b0007) must NEVER poison a DATA_05 history block. */
    @Test
    fun `a loss on the unnamed channel is heard when that channel brings a frame`() {
        val whole = event()
        val sync = syncOf(besides = listOf(SyntheticStrap.WHOOP5_AUX_CHAR to whole.copyOfRange(20, whole.size),
            SyntheticStrap.WHOOP5_AUX_CHAR to whole))
        assertEquals("non-DATA_05 AUX loss must not hold DATA_05 blocks", 2, sync.acknowledged)
        assertEquals(null, sync.blocks.first().withheldReason)
    }

    @Test
    fun `W3_3 end-to-end ack-on drains multi-chunk ring to HISTORY_COMPLETE and stamps lastSyncAt`() {
        val (client, strap, ops) = historyLink(
            history = HistoryScenario(
                initialTrimPage = 1_000L,
                initialWritePage = 1_020L,
                pagesPerChunk = 10L,
                recordsPerChunk = 3,
                completeFloorPages = 6L,
                baseUnix = (System.currentTimeMillis() / 1000L) - 3600L,
            ),
            ackEnabled = true,
        )
        BleTestAccess.invokeMethod(client, "beginBackfill", emptyArray())
        for (i in 0 until 10) {
            ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
            awaitDrain(client)
        }

        val opcodes = whoop5WriteSummary(ops).map { it.first }
        assertEquals("ACK-on drain of 2 chunks must send 2 opcode-23 ACKs, saw $opcodes", 2, opcodes.count { it == 23 })
        assertEquals(1_020L, strap.historyModel!!.trimPage)
        assertTrue("ACK-on COMPLETE must stamp lastSyncAt", client.state.value.lastSyncAt != null)

        val attempts = client.historyOffloadLedger.recentAttempts(limit = 10)
        val drainAttempt = attempts.first { it.chunks > 0 }
        assertEquals(com.noop.ble.offload.OffloadMode.ACK, drainAttempt.mode)
        assertEquals(com.noop.ble.offload.OffloadEnd.HISTORY_COMPLETE, drainAttempt.end)
        assertEquals(2, drainAttempt.acksSent)
        assertEquals(20L, drainAttempt.backlogPagesBefore)
        assertEquals(0L, drainAttempt.backlogPagesAfter)
        assertEquals(6, drainAttempt.recordsDecoded)
        val latest = client.historyOffloadLedger.latestAttempt()!!
        assertEquals(com.noop.ble.offload.OffloadEnd.HISTORY_COMPLETE, latest.end)
        assertEquals(0L, latest.backlogPagesAfter)
    }

    @Test
    fun `W3_3 abortBackfill sends ABORT_HISTORICAL_TRANSMITS 20 fences generation and records aborted`() {
        val (client, strap, ops) = historyLink(
            history = HistoryScenario(
                initialTrimPage = 1_000L,
                initialWritePage = 1_030L,
                pagesPerChunk = 10L,
                recordsPerChunk = 3,
                baseUnix = (System.currentTimeMillis() / 1000L) - 3600L,
            ),
            ackEnabled = false,
        )
        BleTestAccess.invokeMethod(client, "beginBackfill", emptyArray())
        ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
        awaitDrain(client)

        client.abortBackfill()
        ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)

        val opcodes = whoop5WriteSummary(ops).map { it.first }
        assertTrue("abortBackfill must send best-effort ABORT_HISTORICAL_TRANSMITS (20), saw $opcodes", 20 in opcodes)
        assertEquals(SyntheticStrapHistory.State.IDLE, strap.historyModel!!.currentState)
        assertEquals(1_000L, strap.historyModel.trimPage)
        val attempt = client.historyOffloadLedger.latestAttempt()!!
        assertEquals(com.noop.ble.offload.OffloadEnd.ABORTED, attempt.end)
    }

    @Test
    fun `W3_3 disconnect during post-attempt GET_DATA_RANGE window finalizes without triggering auto-continue`() {
        val (client, _, ops) = historyLink(
            history = HistoryScenario(
                initialTrimPage = 1_000L,
                initialWritePage = 1_020L,
                pagesPerChunk = 10L,
                recordsPerChunk = 3,
                completeFloorPages = 6L,
                baseUnix = (System.currentTimeMillis() / 1000L) - 3600L,
                // Slow enough that we can call disconnect() while pendingPostAttemptRange is in flight.
                dataRangePendingDelayMs = 1_500L,
            ),
            ackEnabled = true,
        )
        BleTestAccess.invokeMethod(client, "beginBackfill", emptyArray())
        // Wait for pre-attempt GET_DATA_RANGE + 2 ACKed chunks + HISTORY_COMPLETE, stopping while post-range is pending.
        var sawPending = false
        for (i in 0 until 40) {
            ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
            awaitDrain(client)
            if (field(client, "pendingPostAttemptRange") != null) {
                sawPending = true
                break
            }
        }
        assertTrue("Expected pendingPostAttemptRange to be active after HISTORY_COMPLETE", sawPending)

        val kicksBeforeDisconnect = whoop5WriteSummary(ops).count { it.first == 22 }
        client.disconnect()
        ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
        awaitDrain(client)

        val kicksAfterDisconnect = whoop5WriteSummary(ops).count { it.first == 22 }
        assertEquals("disconnect() during post-range MUST NOT trigger auto-continue backfill", kicksBeforeDisconnect, kicksAfterDisconnect)
        assertEquals("Only the single completed attempt should exist in ledger", 1, client.historyOffloadLedger.recentAttempts(limit = 10).size)
        val attempt = client.historyOffloadLedger.latestAttempt()!!
        assertEquals(com.noop.ble.offload.OffloadEnd.HISTORY_COMPLETE, attempt.end)
        assertEquals(null, attempt.rangeAfter)
    }

    @Test
    fun `W3_3 external trim movement is detected even after an ACK-on attempt with valid range_after`() {
        val (client, strap, _) = historyLink(
            history = HistoryScenario(
                initialTrimPage = 1_000L,
                initialWritePage = 1_020L,
                pagesPerChunk = 10L,
                recordsPerChunk = 3,
                completeFloorPages = 6L,
                // Recent timestamps (within AUTO_CONTINUE_BEHIND_GAP_SECONDS) so Attempt 1 ends cleanly
                // with no empty auto-continue attempt between Attempt 1 (acksSent=2) and Attempt 2.
                baseUnix = (System.currentTimeMillis() / 1000L) - 120L,
            ),
            ackEnabled = true,
        )
        // Suppress auto-continue so Attempt 1 (acksSent=2, valid rangeAfter) is directly `previous` for Attempt 2.
        set(client, "consecutiveAutoContinues", 100)
        // Attempt 1 (ACK mode): drains 2 chunks to HISTORY_COMPLETE (trim advances 1000 -> 1020) with valid range_after.
        BleTestAccess.invokeMethod(client, "beginBackfill", emptyArray())
        for (i in 0 until 10) {
            ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)
            awaitDrain(client)
        }
        val attemptsAfterFirst = client.historyOffloadLedger.recentAttempts(limit = 10)
        assertEquals("Expected exactly 1 attempt before external trim jump", 1, attemptsAfterFirst.size)
        val firstAttempt = attemptsAfterFirst.first()
        assertEquals(2, firstAttempt.acksSent)
        assertTrue("First attempt must have valid rangeAfter", firstAttempt.rangeAfter?.isValidStructuredRing() == true)
        val trimAfterFirst = firstAttempt.rangeAfter!!.trimPage!!

        // Switch to peek mode; strap banks +50 pages and another central drains +30 pages externally.
        com.noop.prefs.NoopPrefs.setHistoryAckEnabled(RuntimeEnvironment.getApplication(), false)
        strap.historyModel!!.advanceWritePages(50L)
        strap.historyModel.advanceTrimExternally(30L)
        assertEquals(trimAfterFirst + 30L, strap.historyModel.trimPage)

        // Attempt 2 (peek mode): must detect externalTrimDeltaPages == 30 even though Attempt 1 had acksSent == 2!
        BleTestAccess.invokeMethod(client, "beginBackfill", emptyArray())
        for (i in 0 until 80) {
            ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
            awaitDrain(client)
        }
        val secondAttempt = client.historyOffloadLedger.latestAttempt()!!
        assertEquals(
            "External trim jump after ACK attempt with valid rangeAfter must be detected",
            30L,
            secondAttempt.externalTrimDeltaPages,
        )
    }

    /**
     * Build 9 Blocker 3 regression:
     * An intact `W5_DATA_05` type-48 EVENT arriving after `beginBackfill()` opens the attempt but BEFORE
     * opcode 22 (`SEND_HISTORICAL_DATA`) is accepted must NEVER enter `HistorySync` / `HistoryAdmission` / JNI
     * counters (while still reaching live event delivery). Even when `HISTORY_START` is absent and 4 subsequent
     * type-47 records (newest >= event) + `HISTORY_END` declaring 5 arrive after opcode 22 acceptance, the block
     * MUST hold `frameMissed` with 0 ACKs.
     */
    @Test
    fun `pre-acceptance intact DATA_05 event before opcode 22 never credits missing record when START is absent`() {
        val liveStore = LiveReadingStoreStandIn()
        com.noop.core.CoreRecord.callSeam = liveStore::answer
        var activeClient: WhoopBleClient? = null
        try {
            val baseUnix = (System.currentTimeMillis() / 1000L) - 3_600L
            val (client, _, ops) = historyLink(HistoryScenario(silentNoStart = true, baseUnix = baseUnix), ackEnabled = true)
            activeClient = client
            val gatt = field(client, "gatt") as BluetoothGatt
            val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
            val dataChar = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_DATA_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
            val standIn = client.historyCore as HistoryCoreStandIn

            // Attempt is open (`backfilling == true`), GET_DATA_RANGE is in flight, opcode 22 NOT accepted yet.
            BleTestAccess.invokeMethod(client, "beginBackfill", emptyArray())
            assertTrue(client.assembly.history.backfilling)
            assertFalse(client.assembly.history.activeHistoryWriteAccepted)

            // Deliver intact W5_DATA_05 type-48 EVENT (eventTime <= newest record) BEFORE opcode 22 acceptance.
            val preEvent = SyntheticStrap.sealInner(ByteArray(16).apply {
                this[0] = 48
                this[1] = 1
                this[2] = 123
                val evUnix = baseUnix + 2L
                for (i in 0..3) this[4 + i] = ((evUnix ushr (8 * i)) and 0xFFL).toByte()
            })
            callback.onCharacteristicChanged(gatt, dataChar, preEvent)
            ShadowLooper.runUiThreadTasks()
            awaitDrain(client)

            assertEquals("pre-acceptance event must NOT enter HistorySync / JNI counters", 0, standIn.frames.size)
            kotlinx.coroutines.runBlocking { client.assembly.flushLive() }
            assertEquals(
                "pre-acceptance event must still reach live delivery exactly once",
                preEvent.joinToString("") { "%02x".format(it) },
                liveStore.frames().single().getString("hex"),
            )

            // Let GET_DATA_RANGE complete and accept opcode 22 (SEND_HISTORICAL_DATA).
            ShadowLooper.idleMainLooper(2_500, TimeUnit.MILLISECONDS)
            awaitDrain(client)
            assertTrue("opcode 22 must be accepted before historical records arrive", client.assembly.history.activeHistoryWriteAccepted)

            // Omit HISTORY_START (absent/lost) and deliver 4 type-47 records (newest >= preEvent) + END declaring 5.
            val fourRecords = (1L..4L).map { i -> SyntheticStrapHistory.buildR18HistoricalRecord(i, baseUnix + i, 64) }
            val endDeclaring5 = SyntheticStrapHistory.buildMetadataFrame(
                com.noop.protocol.MetadataType.HISTORY_END,
                strapSeq = 1,
                unix = baseUnix + 100L,
                token = SyntheticStrapHistory.buildNonDerivableToken(99L),
            ).also { end ->
                for (i in 0..3) end[17 + i] = ((5 ushr (8 * i)) and 0xFF).toByte()
                val crc = com.noop.protocol.Crc.crc32(end, 8, end.size - 4)
                for (i in 0..3) end[end.size - 4 + i] = ((crc ushr (8 * i)) and 0xFFL).toByte()
            }
            fourRecords.forEach { callback.onCharacteristicChanged(gatt, dataChar, it) }
            callback.onCharacteristicChanged(gatt, dataChar, endDeclaring5)
            ShadowLooper.runUiThreadTasks()
            awaitDrain(client)

            assertEquals("0 ACKs (opcode 23) when pre-acceptance event cannot fill missing 5th frame", 0, whoop5WriteSummary(ops).count { it.first == 23 })
            assertEquals("frameMissed", client.assembly.history.sync.totals.firstHeldBecause)
            assertEquals(listOf("frameMissed"), chunkRowsOf(client).map { it.withheldReason })
        } finally {
            activeClient?.let(::shutdownAndDrainClient)
            com.noop.core.CoreRecord.callSeam = null
        }
    }

    /**
     * Build 10 full `WhoopFrameDecoder` end-to-end regression:
     * - Wire-valid WHOOP 5/MG Puffin wrappers (`53`/`54`/`55`) with unfamiliar offset-4 routing
     *   (`0x0102`, `0x0405`) delivered on `WHOOP5_DATA_CHAR` (`W5_DATA_05`) during accepted offload
     *   are NOT rejected as `invalidRouting` (`rejectTally.count(INVALID_ROUTING) == 0`, zero
     *   `frameReject reason=invalidRouting` lines), log an informational routing note once per link,
     *   and drain cleanly with 1 opcode-23 ACK.
     * - Negative controls through `WhoopFrameDecoder`:
     *   (1) Pre-acceptance unfamiliar-routing type-54 before opcode 22 does NOT enter `HistorySync`
     *       and IS rejected as `invalidRouting`;
     *   (2) Unfamiliar-routing type-54 on `WHOOP5_EVENT_CHAR` (`W5_EVENT_04`) IS rejected as
     *       `invalidRouting` and holds `frameBroken` (0 ACKs);
     *   (3) Corrupted CRC-32 type-54 on `WHOOP5_DATA_CHAR` holds `frameBroken` (0 ACKs).
     */
    @Test
    fun `whoopFrameDecoder admits wire-valid unfamiliar-routing puffin wrappers on W5_DATA_05 and rejects controls`() {
        fun sealWhoop5WithRouting(inner: ByteArray, routing: Int): ByteArray {
            val declLen = inner.size + 4
            val out = ByteArray(inner.size + 12)
            out[0] = 0xAA.toByte()
            out[1] = 0x01
            out[2] = (declLen and 0xFF).toByte()
            out[3] = ((declLen ushr 8) and 0xFF).toByte()
            out[4] = (routing and 0xFF).toByte()
            out[5] = ((routing ushr 8) and 0xFF).toByte()
            val c16 = com.noop.protocol.Crc.crc16Modbus(out, 0, 6)
            out[6] = (c16 and 0xFF).toByte()
            out[7] = ((c16 ushr 8) and 0xFF).toByte()
            inner.copyInto(out, 8)
            val c32 = com.noop.protocol.Crc.crc32(out, 8, 8 + inner.size)
            for (i in 0..3) out[8 + inner.size + i] = ((c32 ushr (8 * i)) and 0xFFL).toByte()
            return out
        }
        fun puffinWrapper(type: Int, routing: Int, seq: Int, baseUnix: Long): ByteArray =
            sealWhoop5WithRouting(
                inner = ByteArray(16).apply {
                    this[0] = type.toByte()
                    this[1] = (seq and 0xFF).toByte()
                    this[2] = 0x2A
                    putU32LE(this, 4, baseUnix + seq)
                },
                routing = routing,
            )
        fun endDeclaring(declared: Int, trim: Long, unix: Long): ByteArray =
            SyntheticStrapHistory.buildMetadataFrame(
                com.noop.protocol.MetadataType.HISTORY_END,
                strapSeq = 1,
                unix = unix,
                token = SyntheticStrapHistory.buildNonDerivableToken(trim),
            ).also { end ->
                for (i in 0..3) end[17 + i] = ((declared ushr (8 * i)) and 0xFF).toByte()
                val crc = com.noop.protocol.Crc.crc32(end, 8, end.size - 4)
                for (i in 0..3) end[end.size - 4 + i] = ((crc ushr (8 * i)) and 0xFFL).toByte()
            }

        val liveStore = LiveReadingStoreStandIn()
        com.noop.core.CoreRecord.callSeam = liveStore::answer
        var activeClient: WhoopBleClient? = null
        try {
            val baseUnix = (System.currentTimeMillis() / 1000L) - 3_600L

            // 1. Positive + pre-acceptance control:
            //    Before opcode 22 is accepted, an unfamiliar-routing type-54 is NOT admitted into HistorySync
            //    and IS counted as INVALID_ROUTING. After opcode 22 is accepted, unfamiliar-routing type-54/53/55
            //    wrappers on W5_DATA_05 do NOT increment INVALID_ROUTING and drain cleanly with 1 opcode-23 ACK.
            val (client, _, ops) = historyLink(HistoryScenario(silentNoStart = true, baseUnix = baseUnix), ackEnabled = true)
            activeClient = client
            val gatt = field(client, "gatt") as BluetoothGatt
            val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
            val dataChar = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_DATA_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
            val standIn = client.historyCore as HistoryCoreStandIn
            val tally = field(client, "rejectTally") as FrameRejectTally

            BleTestAccess.invokeMethod(client, "beginBackfill", emptyArray())
            assertTrue(client.assembly.history.backfilling)
            assertFalse(client.assembly.history.activeHistoryWriteAccepted)

            // Pre-acceptance unfamiliar-routing type-54 must stay out of HistorySync and reject as INVALID_ROUTING.
            val preWrapper = puffinWrapper(type = 54, routing = 0x0909, seq = 0, baseUnix = baseUnix)
            callback.onCharacteristicChanged(gatt, dataChar, preWrapper)
            ShadowLooper.runUiThreadTasks()
            awaitDrain(client)
            assertEquals("pre-acceptance wrapper must NOT enter HistorySync", 0, standIn.frames.size)
            assertEquals(1, tally.count(com.noop.protocol.FrameRejectReason.INVALID_ROUTING))
            tally.reset()

            // Let GET_DATA_RANGE complete and accept opcode 22.
            ShadowLooper.idleMainLooper(2_500, TimeUnit.MILLISECONDS)
            awaitDrain(client)
            assertTrue(client.assembly.history.activeHistoryWriteAccepted)

            val startFrame = SyntheticStrapHistory.buildMetadataFrame(
                com.noop.protocol.MetadataType.HISTORY_START, strapSeq = 0, unix = baseUnix, token = ByteArray(8),
            )
            val recs = (1L..2L).map { i -> SyntheticStrapHistory.buildR18HistoricalRecord(i, baseUnix + i, 64) }
            val w54a = puffinWrapper(type = 54, routing = 0x0102, seq = 1, baseUnix = baseUnix)
            val w54b = puffinWrapper(type = 54, routing = 0x0405, seq = 2, baseUnix = baseUnix)
            val w53 = puffinWrapper(type = 53, routing = 0x0102, seq = 3, baseUnix = baseUnix)
            val w55 = puffinWrapper(type = 55, routing = 0x0405, seq = 4, baseUnix = baseUnix)
            val w60 = puffinWrapper(type = 60, routing = 0x0708, seq = 5, baseUnix = baseUnix)
            val end7 = endDeclaring(declared = 7, trim = 56L, unix = baseUnix + 100L)

            listOf(startFrame, recs[0], recs[1], w54a, w54b, w53, w55, w60, end7).forEach {
                callback.onCharacteristicChanged(gatt, dataChar, it)
            }
            for (i in 0 until 4) {
                ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
                awaitDrain(client)
            }

            assertEquals("accepted W5_DATA_05 history body frames must NOT trip INVALID_ROUTING", 0, tally.count(com.noop.protocol.FrameRejectReason.INVALID_ROUTING))
            assertEquals("must emit exact 1 opcode-23 ACK", 1, whoop5WriteSummary(ops).count { it.first == 23 })
            assertEquals(null, client.assembly.history.sync.totals.firstHeldBecause)
            assertEquals(7, client.assembly.history.sync.totals.framesInRawCopy)
            val logs = logLines(client)
            assertTrue("informational routing note logged for 0x0102", logs.any { it.contains("admitted wire-valid WHOOP 5 history body frame") && it.contains("routing=0x0102") })
            assertTrue("informational routing note logged for 0x0405", logs.any { it.contains("admitted wire-valid WHOOP 5 history body frame") && it.contains("routing=0x0405") })
            assertTrue("informational routing note logged for unknown type 60 routing 0x0708", logs.any { it.contains("admitted wire-valid WHOOP 5 history body frame") && it.contains("routing=0x0708") })
            shutdownAndDrainClient(client)
            activeClient = null

            // 2. Control (Fix 3): unfamiliar-routing type-54 on W5_EVENT_04 -> rejected as INVALID_ROUTING on live path,
            //    isolated from DATA_05 history so it NEVER injects broken/excess into DATA_05 blocks!
            val (evClient, _, evOps) = historyLink(HistoryScenario(silentNoStart = true, baseUnix = baseUnix), ackEnabled = true)
            activeClient = evClient
            val evGatt = field(evClient, "gatt") as BluetoothGatt
            val evCallback = field(evClient, "gattCallback") as android.bluetooth.BluetoothGattCallback
            val evDataChar = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_DATA_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
            val evEventChar = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_EVENT_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
            val evTally = field(evClient, "rejectTally") as FrameRejectTally

            BleTestAccess.invokeMethod(evClient, "beginBackfill", emptyArray())
            ShadowLooper.idleMainLooper(2_500, TimeUnit.MILLISECONDS)
            awaitDrain(evClient)
            assertTrue(evClient.assembly.history.activeHistoryWriteAccepted)

            evCallback.onCharacteristicChanged(evGatt, evDataChar, startFrame)
            evCallback.onCharacteristicChanged(evGatt, evDataChar, recs[0])
            evCallback.onCharacteristicChanged(evGatt, evEventChar, w54a)
            evCallback.onCharacteristicChanged(evGatt, evDataChar, endDeclaring(declared = 1, trim = 57L, unix = baseUnix + 100L))
            for (i in 0 until 4) {
                ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
                awaitDrain(evClient)
            }

            assertEquals("unfamiliar-routing type-54 on EVENT_04 must still reject as INVALID_ROUTING", 1, evTally.count(com.noop.protocol.FrameRejectReason.INVALID_ROUTING))
            assertEquals("non-DATA_05 EVENT_04 traffic must NOT poison clean DATA_05 block", 1, whoop5WriteSummary(evOps).count { it.first == 23 })
            assertEquals(null, evClient.assembly.history.sync.totals.firstHeldBecause)
            shutdownAndDrainClient(evClient)
            activeClient = null

            // 3. Control: corrupted CRC-32 type-54 on W5_DATA_05 -> holds frameBroken, 0 ACKs.
            val (badClient, _, badOps) = historyLink(HistoryScenario(silentNoStart = true, baseUnix = baseUnix), ackEnabled = true)
            activeClient = badClient
            val badGatt = field(badClient, "gatt") as BluetoothGatt
            val badCallback = field(badClient, "gattCallback") as android.bluetooth.BluetoothGattCallback
            val badDataChar = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_DATA_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)

            BleTestAccess.invokeMethod(badClient, "beginBackfill", emptyArray())
            ShadowLooper.idleMainLooper(2_500, TimeUnit.MILLISECONDS)
            awaitDrain(badClient)
            assertTrue(badClient.assembly.history.activeHistoryWriteAccepted)

            val corruptW54 = w54a.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0xFF).toByte() }
            badCallback.onCharacteristicChanged(badGatt, badDataChar, startFrame)
            badCallback.onCharacteristicChanged(badGatt, badDataChar, recs[0])
            badCallback.onCharacteristicChanged(badGatt, badDataChar, corruptW54)
            badCallback.onCharacteristicChanged(badGatt, badDataChar, endDeclaring(declared = 2, trim = 58L, unix = baseUnix + 100L))
            ShadowLooper.runUiThreadTasks()
            awaitDrain(badClient)

            assertEquals("0 ACKs on corrupted CRC-32 type-54", 0, whoop5WriteSummary(badOps).count { it.first == 23 })
            assertEquals("frameBroken", badClient.assembly.history.sync.totals.firstHeldBecause)
        } finally {
            activeClient?.let(::shutdownAndDrainClient)
            com.noop.core.CoreRecord.callSeam = null
        }
    }

    /**
     * Build 10 V3 Blocker 2A & 2B decoder regressions:
     * 1. `CMD_03` admits strictly verified `METADATA` (`49`/`56`), NEVER historical records (`47`/`52`):
     *    4 `DATA_05` records + 1 distinct `CMD_03` type-47 record + END declaring `5` holds `frameMissed` (`0` ACKs).
     * 2. Unfamiliar-routing `DATA_05` type `36` (command) with valid CRCs on an otherwise complete block
     *    routes to `BROKEN` before raw-type exclusion (`0` ACKs).
     */
    @Test
    fun `cmd03 rejects historical records and unfamiliar-routing data05 command routes to broken`() {
        val baseUnix = (System.currentTimeMillis() / 1000L) - 3_600L

        // 1. 4 DATA_05 records + 1 CMD_03 record + END declaring 5 -> holds frameMissed (0 ACKs).
        val (c1, _, ops1) = historyLink(HistoryScenario(silentNoStart = true, baseUnix = baseUnix), ackEnabled = true)
        val g1 = field(c1, "gatt") as BluetoothGatt
        val cb1 = field(c1, "gattCallback") as android.bluetooth.BluetoothGattCallback
        val data1 = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_DATA_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        val cmd1 = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_RESPONSE_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)

        BleTestAccess.invokeMethod(c1, "beginBackfill", emptyArray())
        ShadowLooper.idleMainLooper(2_500, TimeUnit.MILLISECONDS)
        awaitDrain(c1)
        val start1 = SyntheticStrapHistory.buildMetadataFrame(
            com.noop.protocol.MetadataType.HISTORY_START, strapSeq = 0, unix = baseUnix, token = ByteArray(8),
        )
        cb1.onCharacteristicChanged(g1, data1, start1)
        for (i in 1L..4L) {
            cb1.onCharacteristicChanged(g1, data1, SyntheticStrapHistory.buildR18HistoricalRecord(i, baseUnix + i, 64))
        }
        // 5th record arrives on CMD_03 — MUST NOT satisfy declared 5!
        cb1.onCharacteristicChanged(g1, cmd1, SyntheticStrapHistory.buildR18HistoricalRecord(5L, baseUnix + 5L, 65))
        val end5 = SyntheticStrapHistory.buildMetadataFrame(
            com.noop.protocol.MetadataType.HISTORY_END,
            strapSeq = 1,
            unix = baseUnix + 20L,
            token = SyntheticStrapHistory.buildNonDerivableToken(2_001L),
        ).also { f ->
            for (i in 0..3) f[17 + i] = ((5 ushr (8 * i)) and 0xFF).toByte()
            val crc = com.noop.protocol.Crc.crc32(f, 8, f.size - 4)
            for (i in 0..3) f[f.size - 4 + i] = ((crc ushr (8 * i)) and 0xFFL).toByte()
        }
        cb1.onCharacteristicChanged(g1, data1, end5)
        for (i in 0 until 4) {
            ShadowLooper.idleMainLooper(10, TimeUnit.MILLISECONDS)
            awaitDrain(c1)
        }
        assertEquals("CMD_03 record must not satisfy declared 5", 0, whoop5WriteSummary(ops1).count { it.first == 23 })
        assertEquals("frameMissed", c1.assembly.history.sync.totals.firstHeldBecause)

        // 2. Unfamiliar-routing DATA_05 type-36 command with valid CRCs on an otherwise complete block -> BROKEN (0 ACKs).
        val (c2, _, ops2) = historyLink(HistoryScenario(silentNoStart = true, baseUnix = baseUnix), ackEnabled = true)
        val g2 = field(c2, "gatt") as BluetoothGatt
        val cb2 = field(c2, "gattCallback") as android.bluetooth.BluetoothGattCallback
        val data2 = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_DATA_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)

        BleTestAccess.invokeMethod(c2, "beginBackfill", emptyArray())
        ShadowLooper.idleMainLooper(2_500, TimeUnit.MILLISECONDS)
        awaitDrain(c2)
        cb2.onCharacteristicChanged(g2, data2, start1)
        cb2.onCharacteristicChanged(g2, data2, SyntheticStrapHistory.buildR18HistoricalRecord(1L, baseUnix + 1L, 64))
        // Unfamiliar routing 0x0102 command response (type 36) with valid CRC-16 and CRC-32 on DATA_05.
        val badRoutingCmd36 = run {
            val inner = byteArrayOf(36, 1, 34, 1, 1, 0, 0, 0)
            val len = inner.size + 4
            val head = byteArrayOf(0xAA.toByte(), 1, (len and 0xFF).toByte(), ((len ushr 8) and 0xFF).toByte(), 0x02, 0x01)
            val crc16 = com.noop.protocol.Crc.crc16Modbus(head, 0, 6)
            ByteArray(8 + inner.size + 4).also { out ->
                head.copyInto(out, 0)
                out[6] = (crc16 and 0xFF).toByte()
                out[7] = ((crc16 ushr 8) and 0xFF).toByte()
                inner.copyInto(out, 8)
                val crc32 = com.noop.protocol.Crc.crc32(out, 8, 8 + inner.size)
                for (i in 0..3) out[8 + inner.size + i] = ((crc32 ushr (8 * i)) and 0xFFL).toByte()
            }
        }
        cb2.onCharacteristicChanged(g2, data2, badRoutingCmd36)
        val end1 = SyntheticStrapHistory.buildMetadataFrame(
            com.noop.protocol.MetadataType.HISTORY_END,
            strapSeq = 2,
            unix = baseUnix + 20L,
            token = SyntheticStrapHistory.buildNonDerivableToken(2_002L),
        ).also { f ->
            for (i in 0..3) f[17 + i] = ((1 ushr (8 * i)) and 0xFF).toByte()
            val crc = com.noop.protocol.Crc.crc32(f, 8, f.size - 4)
            for (i in 0..3) f[f.size - 4 + i] = ((crc ushr (8 * i)) and 0xFFL).toByte()
        }
        cb2.onCharacteristicChanged(g2, data2, end1)
        for (i in 0 until 4) {
            ShadowLooper.idleMainLooper(10, TimeUnit.MILLISECONDS)
            awaitDrain(c2)
        }
        assertEquals("unfamiliar-routing DATA_05 type-36 must route to BROKEN and emit 0 ACKs", 0, whoop5WriteSummary(ops2).count { it.first == 23 })
        assertEquals("frameBroken", c2.assembly.history.sync.totals.firstHeldBecause)
    }

    /**
     * Build 10 V3 Blocker 7 regression:
     * Exercise >= 300 consecutive opcode-23 ACK submissions in one connection generation while
     * 10 earlier sequence slots have permanently missed/dropped command responses and expire past
     * `ACK_RESPONSE_RECLAIM_MS` mid-run:
     * - Confirmed slots wrap cleanly across >300 blocks (`0` `frameLost` collisions).
     * - Expired unanswered slots are QUARANTINED for the lifetime of the link generation (NEVER
     *   reused on the same link even after >15s).
     * - A delayed response for a quarantined slot NEVER frees any other active slot in `submittedAcks`.
     */
    @Test
    fun `ack23 sequence wraparound survives 300 plus blocks with dropped responses and zero frameLost collisions`() {
        val baseUnix = (System.currentTimeMillis() / 1000L) - 3_600L
        val (client, _, ops) = historyLink(HistoryScenario(silentNoStart = true, baseUnix = baseUnix), ackEnabled = true)
        val gatt = field(client, "gatt") as BluetoothGatt
        val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        val dataChar = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_DATA_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        val respChar = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_RESPONSE_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)

        var fakeElapsedMs = 1_000L
        client.assembly.diagnostics.diagnosticElapsedClock = { fakeElapsedMs }

        BleTestAccess.invokeMethod(client, "beginBackfill", emptyArray())
        ShadowLooper.idleMainLooper(2_500, TimeUnit.MILLISECONDS)
        awaitDrain(client)
        assertTrue(client.assembly.history.activeHistoryWriteAccepted)

        val startFrame = SyntheticStrapHistory.buildMetadataFrame(
            com.noop.protocol.MetadataType.HISTORY_START, strapSeq = 0, unix = baseUnix, token = ByteArray(8),
        )
        callback.onCharacteristicChanged(gatt, dataChar, startFrame)
        ShadowLooper.runUiThreadTasks()
        awaitDrain(client)

        // Seed 10 unconfirmed earlier sequence slots (simulating missed/dropped command responses on this link gen).
        val droppedSeqs = setOf(2, 7, 15, 31, 63, 99, 128, 177, 210, 250)
        val linkGen = client.assembly.history.connectGeneration
        client.assembly.commands.ackGeneration = linkGen
        for (seq in droppedSeqs) {
            client.assembly.commands.submittedAcks[seq] = PendingWrite(
                frame = ByteArray(0),
                withResponse = true,
                cmd = com.noop.protocol.CommandNumber.HISTORICAL_DATA_RESULT,
            ).apply {
                ownerGatt = gatt
                linkGeneration = linkGen
                positiveAck = true
                commandSeq = seq
            }
            client.assembly.commands.submittedAckDeadlineMs[seq] = fakeElapsedMs + ACK_RESPONSE_RECLAIM_MS
        }

        val totalBlocks = 310
        var prevAckWrites = whoop5WriteSummary(ops).count { it.first == 23 }

        for (blockIdx in 1..totalBlocks) {
            // 310 * 60ms = 18.6s (> 15s ACK_RESPONSE_RECLAIM_MS), so dropped slots expire into quarantine MID-LOOP.
            fakeElapsedMs += 60L
            val rec = SyntheticStrapHistory.buildR18HistoricalRecord(blockIdx.toLong(), baseUnix + blockIdx, 64)
            val end = SyntheticStrapHistory.buildMetadataFrame(
                com.noop.protocol.MetadataType.HISTORY_END,
                strapSeq = blockIdx and 0xFF,
                unix = baseUnix + blockIdx + 10L,
                token = SyntheticStrapHistory.buildNonDerivableToken(1_000L + blockIdx),
            ).also { f ->
                for (i in 0..3) f[17 + i] = ((1 ushr (8 * i)) and 0xFF).toByte()
                val crc = com.noop.protocol.Crc.crc32(f, 8, f.size - 4)
                for (i in 0..3) f[f.size - 4 + i] = ((crc ushr (8 * i)) and 0xFFL).toByte()
            }
            callback.onCharacteristicChanged(gatt, dataChar, rec)
            callback.onCharacteristicChanged(gatt, dataChar, end)
            for (i in 0 until 4) {
                ShadowLooper.idleMainLooper(10, TimeUnit.MILLISECONDS)
                awaitDrain(client)
            }
            val currentAckWrites = whoop5WriteSummary(ops).count { it.first == 23 }
            assertEquals("block $blockIdx must emit 1 opcode-23 ACK without sequence collision", prevAckWrites + 1, currentAckWrites)
            prevAckWrites = currentAckWrites

            val lastAckFrame = ops.writesWithType.last { (bytes, _) -> (bytes[10].toInt() and 0xFF) == 23 }.first
            val sentSeq = lastAckFrame[9].toInt() and 0xFF
            assertFalse("block $blockIdx must NEVER reuse dropped/quarantined seq $sentSeq", sentSeq in droppedSeqs)
        }

        assertEquals("all 310 consecutive blocks must emit opcode-23 ACKs across 8-bit wraparound", totalBlocks, prevAckWrites)
        assertEquals("zero holds across 310-block wraparound", null, client.assembly.history.sync.totals.firstHeldBecause)
        assertEquals("expired dropped slots must leave submittedAcks", 0, client.assembly.commands.submittedAcks.size)
        assertEquals("all 10 expired dropped slots must remain quarantined on this link", droppedSeqs, client.assembly.commands.quarantinedAckSeqs)

        // A delayed SUCCESS response for a quarantined seq (2) must NEVER free another active live slot (55)
        // and must NEVER remove 2 from quarantine on the same link.
        val liveSeq = 55
        client.assembly.commands.submittedAcks[liveSeq] = PendingWrite(
            frame = ByteArray(4),
            withResponse = true,
            cmd = com.noop.protocol.CommandNumber.HISTORICAL_DATA_RESULT,
        ).apply {
            ownerGatt = gatt
            linkGeneration = linkGen
            positiveAck = true
            commandSeq = liveSeq
        }
        client.assembly.commands.submittedAckDeadlineMs[liveSeq] = fakeElapsedMs + ACK_RESPONSE_RECLAIM_MS
        val delayedQuarantinedReply = SyntheticStrap.sealInner(byteArrayOf(36, 9, 23, 2, 1, 0, 0, 0))
        callback.onCharacteristicChanged(gatt, respChar, delayedQuarantinedReply)
        ShadowLooper.runUiThreadTasks()
        assertTrue("quarantined seq 2 stays quarantined after late reply", 2 in client.assembly.commands.quarantinedAckSeqs)
        assertTrue("live active slot 55 remains intact after late reply for quarantined seq 2", liveSeq in client.assembly.commands.submittedAcks)
        repeat(245) {
            val nextSeq = client.assembly.allocateHistoryAckSeq(linkGen, fakeElapsedMs)
            assertTrue("allocator must still find free non-quarantined seq", nextSeq != null && nextSeq !in droppedSeqs && nextSeq != liveSeq)
        }
    }

    /**
     * Build 10 V3 Blocker 8 regression:
     * When all 256 opcode-23 sequence slots are occupied/quarantined on the active link, `sendHistoryAck`
     * cleanly closes backfill and releases `transferLease` BEFORE invoking `replaceFencedLink`, so
     * replacement succeeds (`capturePriority.reserved == true`, NOT declined) with `0` `frameLost` calls
     * and preserved prior trim progress.
     */
    @Test
    fun `all 256 busy ack sequence slots closes backfill and releases lease before replaceFencedLink succeeds`() {
        val baseUnix = (System.currentTimeMillis() / 1000L) - 3_600L
        val (client, _, ops) = historyLink(HistoryScenario(silentNoStart = true, baseUnix = baseUnix), ackEnabled = true)
        val gatt = field(client, "gatt") as BluetoothGatt
        val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        val dataChar = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_DATA_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)

        BleTestAccess.invokeMethod(client, "beginBackfill", emptyArray())
        ShadowLooper.idleMainLooper(2_500, TimeUnit.MILLISECONDS)
        awaitDrain(client)
        assertTrue(client.state.value.backfilling)
        assertTrue(client.assembly.projection.transferLease.owner != null)

        val startFrame = SyntheticStrapHistory.buildMetadataFrame(
            com.noop.protocol.MetadataType.HISTORY_START, strapSeq = 0, unix = baseUnix, token = ByteArray(8),
        )
        callback.onCharacteristicChanged(gatt, dataChar, startFrame)
        ShadowLooper.runUiThreadTasks()
        awaitDrain(client)

        fun blockEnd(seq: Int, trim: Long): ByteArray = SyntheticStrapHistory.buildMetadataFrame(
            com.noop.protocol.MetadataType.HISTORY_END,
            strapSeq = seq,
            unix = baseUnix + 20L + seq,
            token = SyntheticStrapHistory.buildNonDerivableToken(trim),
        ).also { f ->
            for (i in 0..3) f[17 + i] = ((1 ushr (8 * i)) and 0xFF).toByte()
            val crc = com.noop.protocol.Crc.crc32(f, 8, f.size - 4)
            for (i in 0..3) f[f.size - 4 + i] = ((crc ushr (8 * i)) and 0xFFL).toByte()
        }

        // Block 1 ACKs cleanly, establishing trim progress 3001.
        callback.onCharacteristicChanged(gatt, dataChar, SyntheticStrapHistory.buildR18HistoricalRecord(1L, baseUnix + 1L, 64))
        callback.onCharacteristicChanged(gatt, dataChar, blockEnd(1, 3_001L))
        for (i in 0 until 4) {
            ShadowLooper.idleMainLooper(10, TimeUnit.MILLISECONDS)
            awaitDrain(client)
        }
        assertEquals(1, whoop5WriteSummary(ops).count { it.first == 23 })
        assertEquals(3_001L, client.assembly.history.sync.totals.lastToldTrim)

        // Saturate all 256 opcode-23 sequence slots on this link generation.
        val linkGen = client.assembly.history.connectGeneration
        client.assembly.commands.ackGeneration = linkGen
        client.assembly.commands.quarantinedAckSeqs.addAll(0..255)

        // Block 2 hits all-256 exhaustion inside sendHistoryAck -> closes backfill, releases lease, replaces link!
        callback.onCharacteristicChanged(gatt, dataChar, SyntheticStrapHistory.buildR18HistoricalRecord(2L, baseUnix + 2L, 64))
        callback.onCharacteristicChanged(gatt, dataChar, blockEnd(2, 3_002L))
        for (i in 0 until 4) {
            ShadowLooper.idleMainLooper(10, TimeUnit.MILLISECONDS)
            awaitDrain(client)
        }

        assertFalse("backfill must close before replaceFencedLink", client.state.value.backfilling)
        assertEquals("transferLease must be released before replaceFencedLink", null, client.assembly.projection.transferLease.owner)
        assertTrue("replaceFencedLink must succeed (reserve replacement)", client.assembly.history.capturePriority.reserved.value)
        assertTrue("link replacement disconnect must be armed", client.assembly.link.intentionalDisconnect)
        assertTrue("SYNC FENCED latched for replacement", client.state.value.historyCaptureBlocked)
        assertEquals("prior trim progress must be preserved", 3_001L, client.assembly.diagnostics.lastSessionEndTrim)
        assertEquals("no frameLost hold on clean exhaustion", null, client.assembly.history.sync.totals.firstHeldBecause)
        assertEquals("no second opcode-23 emitted after exhaustion", 1, whoop5WriteSummary(ops).count { it.first == 23 })
        @Suppress("UNCHECKED_CAST")
        val logs = (field(client, "logBuffer") as Iterable<*>).map(Any?::toString)
        assertTrue("log must confirm replaceFencedLink accepted=true", logs.any { it.contains("replaceFencedLink accepted=true") })
    }

    @Test
    fun `W3_3 shutdown closes lazy SqliteHistoryOffloadLedger cleanly`() {
        val ctx = RuntimeEnvironment.getApplication()
        val client = track(WhoopBleClient(ctx, SyntheticStrapHistory.inMemoryWhoopRepository(), bleLooper = Looper.getMainLooper()))
        // Force lazy initialization of default SqliteHistoryOffloadLedger.
        client.historyOffloadLedgerReader().latestAttempt()
        // Must close cleanly and be idempotent.
        client.shutdown()
        client.shutdown()
    }
}
