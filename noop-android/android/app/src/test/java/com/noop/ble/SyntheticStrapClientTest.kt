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

/**
 * The real [WhoopBleClient] against a [SyntheticStrap] through [SyntheticStrapGattOps]: the client writes the
 * CLIENT_HELLO and subscribes 0x2A37 through its own code; the strap's answers reach its own
 * BluetoothGattCallback under the main looper's virtual clock.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class SyntheticStrapClientTest {

    private fun field(client: WhoopBleClient, name: String) =
        BleTestAccess.getField<Any?>(client, name)

    private fun set(client: WhoopBleClient, name: String, value: Any?) =
        BleTestAccess.setField(client, name, value)

    @Test
    fun `client writes hello, counts the refusal, and receives 60 live HR readings with ms R-R in 60 virtual seconds`() {
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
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

        ShadowLooper.idleMainLooper(60, TimeUnit.SECONDS)

        assertEquals(1, ops.writes.size)
        assertTrue(ops.writes.single().contentEquals(DeviceFamily.WHOOP5.clientHello))
        assertTrue(strap.helloAccepted)
        assertTrue("client recorded no bond refusal", (field(client, "bondRefusalStreak") as Int) >= 1)
        assertEquals(60, field(client, "inboundFrames"))
        val st = client.state.value
        assertTrue(st.heartRate!! in 46..62)
        assertEquals(60, st.rrRecent.size)   // the rolling buffer's cap; 3 R-R per notification
        // Milliseconds: rate in 46..62 bpm (54 +-6 swing +-2 noise) is 968..1304 ms, spread +-25.
        st.rrRecent.forEach { ms -> assertTrue("rr $ms", ms in 943..1329) }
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
        val client = WhoopBleClient(ctx, bleLooper = Looper.getMainLooper())
        val ledger = com.noop.ble.ledger.InMemoryLinkLedger()
        val caps = com.noop.ble.ledger.InMemoryFirmwareCapabilityStore(ledger)
        client.diagnosticLinkLedger = ledger
        client.firmwareCapabilityStore = caps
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
        client.linkEvent(LinkInput.DirectConnect(false))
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
        set(link.client, "reassembler", com.noop.protocol.Reassembler(DeviceFamily.WHOOP5))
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
        val backfiller: Backfiller,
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
        val client = if (repository == null) WhoopBleClient(ctx, bleLooper = Looper.getMainLooper()) else WhoopBleClient(ctx, repository, bleLooper = Looper.getMainLooper())
        client.historyOffloadLedger = com.noop.ble.offload.InMemoryHistoryOffloadLedger()
        client.rawOutbox = com.noop.data.raw.InMemoryRawOutbox()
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
        set(client, "reassembler", com.noop.protocol.Reassembler(DeviceFamily.WHOOP5))
        @Suppress("UNCHECKED_CAST")
        val stateFlow = field(client, "_state") as kotlinx.coroutines.flow.MutableStateFlow<LiveState>
        stateFlow.value = stateFlow.value.copy(connected = true, bonded = true, encryptedBond = true, historyReady = true)

        val backfiller = field(client, "backfiller") as Backfiller
        return DataRangeLink(client, strap, ops, gatt, callback, resp, ev, backfiller)
    }

    private fun DataRangeLink.beginBackfill() {
        BleTestAccess.invokeMethod(client, "beginBackfill", emptyArray())
    }

    private fun DataRangeLink.deliverNotification(char: BluetoothGattCharacteristic, frame: ByteArray) {
        callback.onCharacteristicChanged(gatt, char, frame)
    }

    @Test
    fun distinctBatterySourcesReachTheStoreTwoMinutesApartWithoutGattWrites() {
        val inserted = LinkedBlockingQueue<BatterySample>()
        val dao = Proxy.newProxyInstance(WhoopDao::class.java.classLoader, arrayOf(WhoopDao::class.java)) { _, method, args ->
            when (method.name) {
                "insertEvents" -> listOf(1L)
                "insertBattery" -> (args[0] as List<*>).map {
                    inserted.add(it as BatterySample)
                    1L
                }
                else -> error("Unexpected call: ${method.name}")
            }
        } as WhoopDao
        val nowSec = System.currentTimeMillis() / 1000L
        val t = nowSec - 120L
        val link = dataRangeLink(null, WhoopRepository(dao))
        val generator = SyntheticStrap(wallStartUnix = t)
        set(link.client, "batchStartedAtMs", android.os.SystemClock.elapsedRealtime() - 60_000L)
        val event = generator.batteryEvent(873, 4012, true).first() as SyntheticStrap.StrapEvent.Notification
        link.deliverNotification(link.eventChar, event.value)
        val eventRow = checkNotNull(inserted.poll(5, TimeUnit.SECONDS))
        assertEquals(BatterySample(eventRow.deviceId, t, 87.3, 4012, charging = true,
            source = BatteryProvenance.EVENT, normalizedPct = 87.3), eventRow)

        val batteryChar = BluetoothGattCharacteristic(SyntheticStrap.BATTERY_LEVEL_CHAR,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        val before2a19 = System.currentTimeMillis() / 1000L
        val standard = generator.batteryEvent(820, 3950, false).last() as SyntheticStrap.StrapEvent.Notification
        link.deliverNotification(batteryChar, standard.value)
        val after2a19 = System.currentTimeMillis() / 1000L
        val standardRow = checkNotNull(inserted.poll(5, TimeUnit.SECONDS))
        assertTrue("2A19 timestamp ${standardRow.ts} outside [$before2a19, $after2a19]",
            standardRow.ts in before2a19..after2a19 && standardRow.ts - eventRow.ts >= 120L)
        assertEquals(BatterySample(eventRow.deviceId, standardRow.ts, 82.0,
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
        assertEquals(null, link.client.lastStructuredRange)
        assertEquals(null, link.backfiller.sessionRangeAtStart)

        // Adversarial crafted PENDING carrying full 65-byte body B must still stay Pending!
        val craftedPending = SyntheticStrap.sealWhoop5Response(0x50, 34, 1, 2, baseRangeBody(), pad4 = true)
        link.deliverNotification(link.respChar, craftedPending)
        ShadowLooper.idleMainLooper(250, TimeUnit.MILLISECONDS)
        assertEquals(listOf(34), whoop5WriteSummary(link.ops).map { it.first })
        assertEquals(null, link.client.state.value.backlogAtConnect)

        // t=500ms: padded SUCCESS arrives -> publishes Structured, clears sessionOldestUnix, kicks cmd 22 ONCE.
        link.backfiller.sessionOldestUnix = 1_750_000_000L // seed stale bound to verify atomic clear
        ShadowLooper.idleMainLooper(250, TimeUnit.MILLISECONDS)
        val readout = link.client.state.value.backlogAtConnect!!
        assertTrue(!readout.heuristic)
        assertEquals(300L, readout.backlogPages)
        assertEquals(78L, readout.estimatedMinutes)
        assertEquals(0x6B49_C400L, readout.newestUnix)
        assertEquals(300, link.client.state.value.pagesBehindAtConnect)
        assertEquals(300L, link.client.lastStructuredRange?.backlogPages)
        assertEquals(300L, link.backfiller.sessionRangeAtStart?.backlogPages)
        assertEquals(null, link.backfiller.sessionOldestUnix)
        assertEquals(listOf(34, 22), whoop5WriteSummary(link.ops).map { it.first })

        // A later valid range may refresh the link readout, not the start-of-attempt snapshot.
        val dupSuccess = SyntheticStrap.sealWhoop5Response(0x52, 34, 1, 1, baseRangeBody(writePage = 600L), pad4 = true)
        link.deliverNotification(link.respChar, dupSuccess)
        ShadowLooper.idleMainLooper(2500, TimeUnit.MILLISECONDS)
        assertEquals(listOf(34, 22), whoop5WriteSummary(link.ops).map { it.first })
        assertEquals(400L, link.client.lastStructuredRange?.backlogPages)
        assertEquals(300L, link.backfiller.sessionRangeAtStart?.backlogPages)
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
    fun `R07 and R08 failure shapes and malformed frames incl EVENT 34 never overwrite a prior good sample, while rev-2 uses HEURISTIC`() {
        android.os.SystemClock.setCurrentTimeMillis(1_800_000_000_000L)
        val link = dataRangeLink(scenario = null)
        // Establish prior good Structured sample first
        val good = SyntheticStrap.sealWhoop5Response(0x10, 34, 1, 1, baseRangeBody(), pad4 = true)
        link.deliverNotification(link.respChar, good)
        assertEquals(null, link.backfiller.sessionRangeAtStart)
        assertTrue(logLines(link.client).none { it.contains("backlog at session start:") })
        assertEquals(300L, link.client.state.value.backlogAtConnect?.backlogPages)
        assertEquals(300, link.client.state.value.pagesBehindAtConnect)
        assertEquals(0x6B49_C400L, field(link.client, "strapNewestTs"))
        val goodStructured = link.client.lastStructuredRange!!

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
            assertEquals("lastStructuredRange must not be overwritten", goodStructured, link.client.lastStructuredRange)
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
        assertEquals(0x6800_0000L, link.backfiller.sessionOldestUnix)
        assertEquals(null, link.client.state.value.pagesBehindAtConnect)
        assertTrue(logLines(link.client).any { it.contains("HEURISTIC") })

        val noTimestamps = ByteArray(69).also { it[0] = 2 }
        link.deliverNotification(link.respChar, SyntheticStrap.sealWhoop5Response(0x1A, 34, 10, 1, noTimestamps))
        assertEquals(null, link.client.state.value.backlogAtConnect?.newestUnix)
        assertEquals(null, link.backfiller.sessionOldestUnix)
    }

    @Test
    fun `WHOOP4 exposes a high-bit newest clock without narrowing it into the offload correlation`() {
        val link = dataRangeLink(scenario = null)
        set(link.client, "connectedFamily", DeviceFamily.WHOOP4)
        set(link.client, "reassembler", com.noop.protocol.Reassembler(DeviceFamily.WHOOP4))
        val response = BluetoothGattCharacteristic(
            UUID.fromString("61080003-8d6d-82b8-614a-1c8cb0f8dcc6"), BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0,
        )
        val body = baseRangeBody().also { putU32LE(it, 57, 0x8000_0001L) }
        val frame = SyntheticStrap.sealWhoop4Response(1, 34, 1, 1, body, trailingPadZeroBytes = 2)
        link.deliverNotification(response, frame)
        assertEquals(0x8000_0001L, link.client.state.value.backlogAtConnect?.newestUnix)

        val previousRef = link.backfiller.clockRef
        link.beginBackfill()
        assertEquals(previousRef, link.backfiller.clockRef)
        assertEquals(300L, link.backfiller.sessionRangeAtStart?.backlogPages)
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
        assertEquals(null, link.client.lastStructuredRange)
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

        // Exercise the real ACK guard by replaying a complete WHOOP 5 history chunk through Backfiller.ingest
        val histStart = SyntheticStrap.sealWhoop5Frame(56, 0x30, com.noop.protocol.MetadataType.HISTORY_START.rawValue, ByteArray(18))
        val histRec = SyntheticStrap.sealWhoop5Frame(47, 1, 0, ByteArray(25))
        val histEndPayload = ByteArray(18).also { p ->
            putU32LE(p, 0, 1_784_867_838L) // unix at frame[11]
            putU32LE(p, 10, 42L)           // trim at frame[21]
        }
        val histEnd = SyntheticStrap.sealWhoop5Frame(56, 0x31, com.noop.protocol.MetadataType.HISTORY_END.rawValue, histEndPayload)
        for (link in listOf(baseline, structured)) {
            link.client.coreBankedForAck = { true }
            kotlinx.coroutines.runBlocking {
                link.backfiller.ingest(histStart)
                link.backfiller.ingest(histRec)
                link.backfiller.ingest(histEnd)
            }
            assertTrue(
                "replay must reach the default-off ACK guard after the durable barriers",
                logLines(link.client).any { it.contains("history acknowledgement is off, not acking trim=42") },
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
        ctx.getSharedPreferences("noop_backfill_cursors", android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()
        com.noop.prefs.NoopPrefs.setHistoryAckEnabled(ctx, ackEnabled)

        val client = WhoopBleClient(ctx, SyntheticStrapHistory.inMemoryWhoopRepository(), bleLooper = Looper.getMainLooper())
        client.rawOutbox = com.noop.data.raw.InMemoryRawOutbox()
        client.historyOffloadLedger = com.noop.ble.offload.InMemoryHistoryOffloadLedger()
        client.coreBankedForAck = { true }

        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(ADDR)
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }.set(gatt, device)

        val cmd = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_CMD_CHAR, BluetoothGattCharacteristic.PROPERTY_WRITE, 0)
        val resp = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_RESPONSE_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        val ev = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_EVENT_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        val data = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_DATA_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)

        val strap = SyntheticStrap(history = history)
        val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        val ops = SyntheticStrapGattOps(strap, gatt, callback, listOf(cmd, resp, ev, data).associateBy { it.uuid })

        set(client, "gatt", gatt)
        set(client, "gattOps", ops)
        set(client, "cmdCharacteristic", cmd)
        set(client, "lastDevice", device)
        set(client, "connectedFamily", DeviceFamily.WHOOP5)
        set(client, "familyEstablished", true)
        set(client, "connectHandshakeDone", true)
        set(client, "sessionStarted", true)
        set(client, "reassembler", com.noop.protocol.Reassembler(DeviceFamily.WHOOP5))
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

    @Test
    fun `W3_3 shutdown closes lazy SqliteHistoryOffloadLedger cleanly`() {
        val ctx = RuntimeEnvironment.getApplication()
        val client = WhoopBleClient(ctx, SyntheticStrapHistory.inMemoryWhoopRepository(), bleLooper = Looper.getMainLooper())
        // Force lazy initialization of default SqliteHistoryOffloadLedger.
        client.historyOffloadLedgerReader().latestAttempt()
        // Must close cleanly and be idempotent.
        client.shutdown()
        client.shutdown()
    }
}
