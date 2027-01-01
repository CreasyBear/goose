package com.noop.ble

import com.noop.ble.link.LinkTransitionResult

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
import android.bluetooth.BluetoothProfile
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.noop.prefs.NoopPrefs
import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import com.noop.ui.AppViewModel
import com.noop.ui.ViewModelStoreRule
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
 * The real [WhoopBleClient] against a [SyntheticStrap], reporting its link through [LinkStateMachine]
 * (wo-link-wire). The ledger it keeps is compared with committed fixtures, and the bond is never inferred
 * from heart rate flowing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LinkWireTest {
    @get:org.junit.Rule val historyAckOffered = HistoryAckOffered()
    @get:org.junit.Rule val viewModels = ViewModelStoreRule()

    private val ADDR = "AA:BB:CC:DD:EE:FF"

    private fun fixture(name: String): String =
        checkNotNull(javaClass.getResourceAsStream("/linkstate/$name.json")) { "missing fixture $name" }
            .bufferedReader().readText()

    private fun field(client: WhoopBleClient, name: String) =
        BleTestAccess.getField<Any?>(client, name)

    private fun set(client: WhoopBleClient, name: String, value: Any?) =
        BleTestAccess.setField(client, name, value)

    /**
     * Drives the client's own entry points: startScan, connectToDevice, the GATT callback's connect and
     * disconnect, the OS bond-state broadcast handler, the hello write and its completion, 0x2A37 data.
     * Only the radio is the synthetic strap; no link event is fed by the test.
     */
    private var lastOps: SyntheticStrapGattOps? = null

    /** Opcode-3 (TOGGLE_REALTIME_HR) puffin frames the client actually wrote to the synthetic strap. */
    private fun realtimeToggles() = lastOps!!.writes.count {
        it.size > 10 && (it[10].toInt() and 0xFF) == CommandNumber.TOGGLE_REALTIME_HR.rawValue
    }

    private fun run(bondRefused: Boolean, osBonded: Boolean, beforeDisconnect: (WhoopBleClient) -> Unit): WhoopBleClient {
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(ADDR)
        val strap = SyntheticStrap(bondRefused = bondRefused)
        val cmd = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_CMD_CHAR, BluetoothGattCharacteristic.PROPERTY_WRITE, 0)
        val hr = BluetoothGattCharacteristic(SyntheticStrap.HR_MEASUREMENT_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        hr.addDescriptor(BluetoothGattDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"), 0))
        val resp = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_RESPONSE_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        lateinit var client: WhoopBleClient
        lateinit var ops: SyntheticStrapGattOps
        client = WhoopBleClient(
            RuntimeEnvironment.getApplication(),
            gattOpsFactory = { g ->
                SyntheticStrapGattOps(strap, g, field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback,
                    listOf(cmd, hr, resp).associateBy { it.uuid }).also { ops = it }
            },
            bleLooper = Looper.getMainLooper(),
        )
        client.historyCore = HistoryCoreStandIn()
        val priv = { name: String, types: Array<Class<*>>, args: Array<Any?> ->
            BleTestAccess.invokeMethod(client, name, types, *args)
        }
        // Scan (no scanner in the test: the machine is told before the scan can fail), then connect.
        set(client, "screenWantsRealtime", true)   // the Live screen wants the stream: the arm is the thing under test
        priv("startScan", arrayOf(WhoopModel::class.java, Boolean::class.java), arrayOf(WhoopModel.WHOOP5_MG, false))
        assertEquals("startScan reports scanning itself", "scanning", client.state.value.linkState)
        priv("connectToDevice", arrayOf(BluetoothDevice::class.java, Boolean::class.java, Boolean::class.java), arrayOf(device, false, true))
        // The writes of this link. A client of an earlier run connects again by itself, and must not take their place.
        lastOps = ops
        val gatt = field(client, "gatt") as BluetoothGatt
        shadowOf(device).setBondState(BluetoothDevice.BOND_NONE)
        val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        set(client, "cmdCharacteristic", cmd)
        set(client, "connectedFamily", DeviceFamily.WHOOP5)
        set(client, "sessionStarted", true)

        // The OS pairing flow the hello triggers, as the platform broadcast delivers it.
        client.onBondStateChanged(BluetoothDevice.BOND_NONE, BluetoothDevice.BOND_BONDING, ADDR)
        if (osBonded) {
            shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
            client.onBondStateChanged(BluetoothDevice.BOND_BONDING, BluetoothDevice.BOND_BONDED, ADDR)
        }

        priv("writeClientHello", arrayOf(BluetoothGatt::class.java, BluetoothGattCharacteristic::class.java), arrayOf(gatt, cmd))
        (field(client, "cccdQueue") as java.util.Queue<BluetoothGattCharacteristic>).add(hr)
        priv("drainCccdQueue", arrayOf(BluetoothGatt::class.java), arrayOf(gatt))
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
        beforeDisconnect(client)
        callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        return client
    }

    private fun ledgerOf(client: WhoopBleClient) = client.assembly.linkController.ledgerJson()

    // ── Callback fencing: a link that has ended cannot act on its successor ──────────────────────────

    private fun dis(short: String) = UUID.fromString("0000$short-0000-1000-8000-00805f9b34fb")

    @Test fun unbondedHelloReportsElapsedTimeAcrossWallClockJump() {
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(ADDR)
        BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }.set(gatt, device)
        val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        val cmd = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_CMD_CHAR, BluetoothGattCharacteristic.PROPERTY_WRITE, 0)
        val frames = mutableListOf<ByteArray>()
        set(client, "gatt", gatt)
        set(client, "gattOps", CapturingOps(frames))
        set(client, "connectedFamily", DeviceFamily.WHOOP5)
        set(client, "cmdCharacteristic", cmd)
        set(client, "sessionStarted", true)
        client.assembly.linkEvent(LinkInput.DirectConnect(false))
        client.assembly.linkEvent(LinkInput.GattConnected)
        var elapsed = 0L
        var wall = 1_750_000_000_000L
        client.assembly.diagnostics.diagnosticElapsedClock = { elapsed }
        client.assembly.diagnostics.diagnosticWallClock = { wall }
        assertNull(client.msSinceClientHello)
        invoke(client, "writeClientHello", arrayOf(BluetoothGatt::class.java, BluetoothGattCharacteristic::class.java), gatt, cmd)
        assertEquals(0L, client.msSinceClientHello)
        wall -= 7_200_000
        elapsed += 75
        callback.onCharacteristicWrite(gatt, cmd, BluetoothGatt.GATT_SUCCESS)
        assertNull(client.msSinceClientHello)
        val lines = (field(client, "logBuffer") as Iterable<*>).map(Any?::toString)
        assertTrue(lines.any { it.contains("the write completed after 75ms") })
        assertFalse(client.state.value.encryptedBond)
    }

    @Test
    fun `late GATT callbacks and DIS timers from link A cannot consume link B`() {
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(ADDR)
        val strap = SyntheticStrap(bondRefused = false)
        val cmd = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_CMD_CHAR, BluetoothGattCharacteristic.PROPERTY_WRITE, 0)
        val hr = BluetoothGattCharacteristic(SyntheticStrap.HR_MEASUREMENT_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        hr.addDescriptor(BluetoothGattDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"), 0))
        val fwChar = BluetoothGattCharacteristic(dis("2a26"), BluetoothGattCharacteristic.PROPERTY_READ, 0)
        val serialChar = BluetoothGattCharacteristic(dis("2a25"), BluetoothGattCharacteristic.PROPERTY_READ, 0)
        val opsByGatt = HashMap<BluetoothGatt, SyntheticStrapGattOps>()
        lateinit var client: WhoopBleClient
        client = WhoopBleClient(
            RuntimeEnvironment.getApplication(),
            gattOpsFactory = { g ->
                SyntheticStrapGattOps(strap, g, field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback,
                    listOf(cmd, hr, fwChar, serialChar).associateBy { it.uuid }).also { opsByGatt[g] = it }
            },
            bleLooper = Looper.getMainLooper(),
        )
        val ledger = com.noop.ble.ledger.InMemoryLinkLedger()
        client.diagnosticLinkLedger = ledger
        client.assembly.diagnostics.firmwareCapabilityStore = com.noop.ble.ledger.InMemoryFirmwareCapabilityStore(ledger)
        val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        val connect = {
            BleTestAccess.invokeMethod(client, "connectToDevice", arrayOf(BluetoothDevice::class.java, Boolean::class.java, Boolean::class.java), device, false, true)
            (field(client, "gatt") as BluetoothGatt).also {
                callback.onConnectionStateChange(it, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
                set(client, "connectedFamily", DeviceFamily.WHOOP5)
            }
        }

        // Link A comes up and schedules its unbonded DIS read (+3 s), then is replaced before it fires.
        val gattA = connect()
        val ownerA = field(client, "activeLinkSession") as com.noop.ble.ledger.LinkSessionAccumulator
        BleTestAccess.invokeMethod(client, "scheduleUnbondedDisRead", emptyArray())
        val gattB = connect()
        assertTrue("B is a different GATT handle", gattA !== gattB)
        val linkB = client.activeLinkLedgerSnapshot()!!.linkId
        val framesBefore = field(client, "inboundFrames") as Int

        // Everything A still owed arrives now, on A's handle.
        callback.onCharacteristicRead(gattA, fwChar, "9.9.9.9".toByteArray(), BluetoothGatt.GATT_SUCCESS)
        callback.onCharacteristicRead(gattA, serialChar, ByteArray(0), 5)   // an auth refusal, from the dead link
        callback.onCharacteristicChanged(gattA, hr, byteArrayOf(0x00, 0x77))
        callback.onDescriptorWrite(gattA, hr.descriptors.single(), BluetoothGatt.GATT_SUCCESS)
        callback.onCharacteristicWrite(gattA, cmd, BluetoothGatt.GATT_SUCCESS)
        callback.onServicesDiscovered(gattA, BluetoothGatt.GATT_SUCCESS)
        callback.onConnectionStateChange(gattA, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        callback.onConnectionStateChange(gattA, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        ShadowLooper.idleMainLooper(10, TimeUnit.SECONDS)   // A's DIS timer comes due inside this window

        // B is untouched: still the link, same session, none of A's values, no read issued on its behalf.
        assertTrue("A's disconnect must not tear B down", client.state.value.connected)
        assertTrue(field(client, "gatt") === gattB)
        assertEquals(linkB, client.activeLinkLedgerSnapshot()!!.linkId)
        val ownerB = field(client, "activeLinkSession") as com.noop.ble.ledger.LinkSessionAccumulator
        client.assembly.addBankedOffload(ownerA, com.noop.data.InsertCounts(hr = 7))
        client.assembly.addBankedOffload(ownerB, com.noop.data.InsertCounts(hr = 2))
        assertNull("A's firmware must not be published on B", client.state.value.strapFirmware)
        assertNull(client.activeLinkLedgerSnapshot()!!.disFwRev)
        assertEquals("not_attempted", client.activeLinkLedgerSnapshot()!!.disState)
        assertEquals("A's notification is not counted on B", framesBefore, field(client, "inboundFrames"))
        assertFalse("A's write completion must not bond B", field(client, "didBond") as Boolean)
        assertTrue("A's DIS timer must not read on B", opsByGatt.getValue(gattB).readAttempts.isEmpty())
        assertFalse("a dead link's refusal is not latched",
            com.noop.prefs.NoopPrefs.of(RuntimeEnvironment.getApplication()).getBoolean(disRefusedPrefKey(ADDR)!!, false))

        // A's row was closed when B replaced it; B's own row closes with B's own disconnect.
        callback.onConnectionStateChange(gattB, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        // No handle is current now; delayed STATE_CONNECTED must not resurrect the retired link either.
        callback.onConnectionStateChange(gattA, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        assertFalse(client.state.value.connected)
        assertNull(client.activeLinkLedgerSnapshot())
        client.awaitDiagnosticWrites()
        val rows = ledger.all()
        assertEquals(2, rows.size)
        assertEquals("superseded", rows.first { it.linkId != linkB }.disconnectReason)
        assertEquals("status=0", rows.first { it.linkId == linkB }.disconnectReason)
        assertNull(rows.first { it.linkId == linkB }.disFwRev)
        assertEquals(2, rows.first { it.linkId == linkB }.historyRecords)
        assertEquals(0, rows.first { it.linkId != linkB }.historyRecords)
        assertTrue("every row is closed", rows.all { it.endedAtMs != null })
    }

    @Test
    fun `a timed-out descriptor answering late cannot release its successor's slot`() {
        val cccd = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        val a = BluetoothGattCharacteristic(SyntheticStrap.HR_MEASUREMENT_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        a.addDescriptor(BluetoothGattDescriptor(cccd, 0))
        val b = BluetoothGattCharacteristic(SyntheticStrap.BATTERY_LEVEL_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        b.addDescriptor(BluetoothGattDescriptor(cccd, 0))
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }
            .set(gatt, BluetoothAdapter.getDefaultAdapter().getRemoteDevice(ADDR))
        val callback = field(client, "gattCallback") as android.bluetooth.BluetoothGattCallback
        val ops = SyntheticStrapGattOps(SyntheticStrap(), gatt, callback, listOf(a, b).associateBy { it.uuid })
        ops.withheldDescriptors = setOf(a.uuid, b.uuid)   // both are accepted and neither is answered
        set(client, "gatt", gatt)
        set(client, "gattOps", ops)
        set(client, "connectedFamily", DeviceFamily.WHOOP5)
        set(client, "sessionStarted", true)
        @Suppress("UNCHECKED_CAST")
        val queue = field(client, "cccdQueue") as java.util.Queue<BluetoothGattCharacteristic>
        queue.add(a); queue.add(b); queue.add(a)
        BleTestAccess.invokeMethod(client, "drainCccdQueue", arrayOf(BluetoothGatt::class.java), gatt)
        assertEquals(a.uuid, (field(client, "cccdInFlightChar") as BluetoothGattCharacteristic).uuid)

        ShadowLooper.idleMainLooper(com.noop.ble.link.LinkController.CCCD_WRITE_TIMEOUT_MS + 100, TimeUnit.MILLISECONDS)
        assertEquals(listOf(a.uuid), ops.descriptorWrites)
        assertNull(field(client, "gatt"))
        val generation = field(client, "connectGeneration") as Int
        BleTestAccess.invokeMethod(client, "connectToDevice", arrayOf(BluetoothDevice::class.java, Boolean::class.java, Boolean::class.java), gatt.device, false, true)
        val fresh = field(client, "gatt") as BluetoothGatt
        assertTrue(fresh !== gatt)
        val freshOps = SyntheticStrapGattOps(SyntheticStrap(), fresh, callback, listOf(a, b).associateBy { it.uuid })
        freshOps.withheldDescriptors = setOf(b.uuid)
        set(client, "gattOps", freshOps)
        callback.onConnectionStateChange(fresh, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        ShadowLooper.idleMainLooper()
        assertEquals(generation + 1, field(client, "connectGeneration"))
        queue.add(b)
        BleTestAccess.invokeMethod(client, "drainCccdQueue", arrayOf(BluetoothGatt::class.java), fresh)
        callback.onDescriptorWrite(gatt, a.descriptors.single(), BluetoothGatt.GATT_SUCCESS)
        callback.onDescriptorWrite(gatt, b.descriptors.single(), BluetoothGatt.GATT_SUCCESS)
        assertTrue(field(client, "cccdInFlight") as Boolean)
        assertEquals(b, field(client, "cccdInFlightChar"))
        callback.onDescriptorWrite(fresh, b.descriptors.single(), BluetoothGatt.GATT_SUCCESS)
        assertFalse(field(client, "cccdInFlight") as Boolean)
        assertEquals(listOf(b.uuid), freshOps.descriptorWrites)
        assertEquals(listOf(a.uuid), ops.descriptorWrites)
    }

    @Test
    fun `bond refused, heart rate flows but the link ends connected-unbonded and never bonded-encrypted`() {
        val client = run(bondRefused = true, osBonded = false) {
            assertEquals(5, field(it, "inboundFrames"))
            assertTrue(it.keptHeart() != null)
            assertFalse("HR flowing must not mark bonded", it.state.value.bonded)
            // The refused-hello link behaves as before: established, so sync, keep-alive, alarm and display run.
            assertTrue(it.state.value.linkEstablished)
            assertTrue(historyLinkUp(it.state.value))
            assertFalse("refused link is not fully paired", it.state.value.encryptedBond)
            // requestSync runs on this link (it reads linkEstablished, not bonded): the offload begins.
            set(it, "connectHandshakeDone", true)
            it.syncNow()
            ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
            assertTrue("syncNow reached the offload", it.state.value.backfilling)
            assertFalse(it.state.value.encryptedBond)
            assertEquals("connected-unbonded", it.state.value.linkState)
        }
        assertEquals(fixture("wire-bond-refused"), ledgerOf(client))
    }

    @Test
    fun `refused link runs keepalive but cannot start sync after the watchdog requests teardown`() {
        run(bondRefused = true, osBonded = false) { client ->
            val sinceHr = field(client, "keepAliveTick") as Int
            ShadowLooper.idleMainLooper(31, TimeUnit.SECONDS)
            assertTrue("keep-alive tick ran", (field(client, "keepAliveTick") as Int) > sinceHr)
            assertEquals("bondWatchdog", field(client, "lastLocalTeardown"))
            assertTrue(client.state.value.connected) // Android still owes the disconnect callback.
            set(client, "connectHandshakeDone", true)
            client.syncNow()
            ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
            assertFalse(client.state.value.backfilling)
        }
    }

    @Test
    fun `bond accepted, OS bond plus encrypted hello result reach bonded-encrypted, then streaming`() {
        var toggles = -1
        val client = run(bondRefused = false, osBonded = true) {
            assertTrue(it.state.value.bonded)
            assertTrue(it.state.value.encryptedBond)
            assertEquals("streaming", it.state.value.linkState)
            toggles = realtimeToggles()
        }
        assertEquals("the paired path still arms realtime HR once", 1, toggles)
        assertEquals(fixture("wire-bond-accepted"), ledgerOf(client))
    }

    @Test
    fun `hello completed without an OS bond leaves bonded false, shows HR, and writes no realtime arm`() {
        var toggles = -1
        val client = run(bondRefused = false, osBonded = false) {
            val s = it.state.value
            assertFalse("pairing required: no bond", s.bonded)
            assertFalse(s.encryptedBond)
            assertTrue("arriving HR still shows the link", s.linkEstablished)
            assertEquals("connected-unbonded", s.linkState)
            toggles = realtimeToggles()
            // The keep-alive tick must not re-arm either.
            invokeKeepAlive(it)
            assertEquals("no automatic stream re-arm", 0, realtimeToggles())
        }
        assertEquals("no TOGGLE_REALTIME_HR written", 0, toggles)
        assertEquals(fixture("wire-hello-without-os-bond"), ledgerOf(client))
    }

    private fun invokeKeepAlive(c: WhoopBleClient) {
        BleTestAccess.invokeMethod(c, "keepAliveFire", emptyArray())
    }

    @Test
    fun `no HR and no bond means the link is not established`() {
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        assertFalse(client.state.value.linkEstablished)
        assertEquals("down(idle)", client.state.value.linkState)
    }

    @Test
    fun `disconnect() while scanning records an intentional disconnect`() {
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        BleTestAccess.invokeMethod(client, "startScan", arrayOf(WhoopModel::class.java, Boolean::class.java), WhoopModel.WHOOP5_MG, false)
        assertEquals("scanning", client.state.value.linkState)
        client.disconnect()
        assertEquals("down(intentional)", client.state.value.linkState)
        assertEquals("disconnected(intentional)", client.linkLedger().last().event)
    }

    @Test
    fun `scan timeout records a disconnect`() {
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        BleTestAccess.invokeMethod(client, "startScan", arrayOf(WhoopModel::class.java, Boolean::class.java), WhoopModel.WHOOP5_MG, false)
        set(client, "scanning", true)
        (field(client, "scanTimeoutRunnable") as Runnable).run()
        assertEquals("down(scan-timeout)", client.state.value.linkState)
    }

    @Test
    fun `refused-hello link keeps history follow-ups and the link-up edge`() {
        val refused = LiveState(connected = true, bonded = false, hrLinked = true)
        assertTrue(historyLinkUp(refused))
        assertTrue(com.noop.ui.strapLinkRisingEdge(refused, false))
        assertFalse(com.noop.ui.strapLinkRisingEdge(refused, true))
        assertFalse(historyLinkUp(refused.copy(connected = false)))
        assertFalse(historyLinkUp(LiveState(connected = true)))
    }

    // ---- Real consumers on a refused-hello link (connected, bonded=false, hrLinked=true) ----

    private fun invoke(client: WhoopBleClient, name: String, types: Array<Class<*>>, vararg args: Any?) =
        BleTestAccess.invokeMethod(client, name, types, *args)

    /**
     * Run the main looper until [done] holds (the auto-continue decision hops through the IO scope). The fake
     * clock stays put: advancing it while the IO hop runs fires the 10 s bond watchdog and bounces the link.
     */
    private fun settle(done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (!done() && System.nanoTime() < deadline) {
            ShadowLooper.runUiThreadTasks()
            Thread.sleep(5)
        }
    }

    private fun refusedLink(check: (WhoopBleClient) -> Unit) {
        run(bondRefused = true, osBonded = false) {
            val s = it.state.value
            assertTrue(s.connected)
            assertFalse("refused-hello link is not bonded", s.bonded)
            assertTrue(s.hrLinked)
            check(it)
        }
    }

    @Test
    fun `P - the collector step saves the strap on link-up, once`() {
        refusedLink { c ->
            set(c, "familyEstablished", true)   // service discovery, which the synthetic harness skips
            val saved = mutableListOf<Pair<String, WhoopModel>>()
            var seen = com.noop.ui.StrapLinkSeen()
            val step = { st: LiveState ->
                seen = com.noop.ui.onStrapLinkState(
                    st, seen, c.establishedModel, c.lastDeviceAddress,
                    saveLastDevice = { a, m -> saved += a to m },
                )
            }
            step(c.state.value)
            assertEquals("last device saved on establishment", 1, saved.size)
            assertEquals(c.lastDeviceAddress, saved[0].first)
            step(c.state.value)
            step(c.state.value.copy(bonded = true, encryptedBond = true))
            assertEquals("no second save", 1, saved.size)
        }
    }

    /** Every alarm command that was written: 66 set, 67 read, 68 ring now, 69 clear. */
    private fun alarmFrames() = lastOps!!.writes.count { it.size > 10 && (it[10].toInt() and 0xFF) in 66..69 }

    /** The core answers a tap with a clear, whatever the link is. So only the phone's own check of the pairing holds it back. */
    private fun theCoreSaysClear(c: WhoopBleClient) = c.assembly.commands.strapAlarm.run {
        inOrder = kotlinx.coroutines.Dispatchers.Unconfined
        askCore = { told ->
            org.json.JSONObject("""{"alarm":{},"state":"working","step":"${if (told.getString("say") == "tap") "clearAlarm" else "wait"}"}""")
        }
    }

    /** Two seconds are more than the clear takes. */
    private fun tapAlarmOff(c: WhoopBleClient) {
        c.strapAlarmTapped(StrapWake.OWN)
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
    }

    private fun clears() = lastOps!!.writes.count { it.size > 10 && (it[10].toInt() and 0xFF) == CommandNumber.DISABLE_ALARM.rawValue }

    /** A fresh install, both alarm features off, and the real pairing of a 5/MG: whatever alarm it holds stays its own. */
    @Test
    fun `pairing writes no alarm command`() {
        com.noop.prefs.NoopPrefs.of(RuntimeEnvironment.getApplication()).edit().clear().commit()
        run(bondRefused = false, osBonded = true) {
            assertTrue(it.state.value.bonded)
            it.assembly.sendWaitingWishes()   // the end of the handshake, which needs the other channels in this harness
            ShadowLooper.idleMainLooper(6, TimeUnit.SECONDS)
            assertEquals(0, alarmFrames())
        }
    }

    @Test
    fun `a clear that the core asks for reaches a paired link, once`() {
        run(bondRefused = false, osBonded = true) {
            theCoreSaysClear(it)
            tapAlarmOff(it)
            assertEquals(1, clears())
        }
    }

    @Test
    fun `a clear that the core asks for does not go to a link that is not paired`() {
        run(bondRefused = false, osBonded = false) {
            theCoreSaysClear(it)
            tapAlarmOff(it)
            assertEquals(0, alarmFrames())
        }
    }

    /** Delivers a strap EVENT frame carrying BLE_BONDED through the client's real handleFrame. */
    private fun deliverBondedEvent(c: WhoopBleClient, replayed: Boolean) {
        val parsed = com.noop.protocol.ParsedFrame(
            ok = true, crcOk = true, typeName = "EVENT", parsed = mapOf("event" to "BLE_BONDED(23)"),
        )
        BleTestAccess.invokeMethod(c, "handleFrame", arrayOf(ByteArray::class.java, com.noop.protocol.ParsedFrame::class.java, Boolean::class.java), ByteArray(16), parsed, replayed)
    }

    /** After the event: a tap on the alarm's switch and a keep-alive tick. */
    private fun assertNoPairingWrites(c: WhoopBleClient, alarmBefore: Int, toggleBefore: Int) {
        assertFalse(c.state.value.bonded)
        assertFalse(c.state.value.encryptedBond)
        theCoreSaysClear(c)   // so only the missing pairing holds it back
        c.strapAlarmTapped(StrapWake.OWN)
        invokeKeepAlive(c)
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
        assertEquals(alarmBefore, alarmFrames())
        assertEquals(toggleBefore, realtimeToggles())
    }

    @Test
    fun `BLE_BONDED event after an unpaired hello does not promote the link or open the gates`() {
        run(bondRefused = false, osBonded = false) {
            val a = alarmFrames(); val t = realtimeToggles()
            deliverBondedEvent(it, replayed = false)
            assertEquals("connected-unbonded", it.state.value.linkState)
            assertNoPairingWrites(it, a, t)
        }
    }

    @Test
    fun `BLE_BONDED event on a refused-hello link does not promote it or open the gates`() {
        refusedLink {
            val a = alarmFrames(); val t = realtimeToggles()
            deliverBondedEvent(it, replayed = false)
            assertEquals("connected-unbonded", it.state.value.linkState)
            assertNoPairingWrites(it, a, t)
        }
    }

    @Test
    fun `a replayed BLE_BONDED offload record never promotes, even with the OS bonded`() {
        run(bondRefused = false, osBonded = true) {
            // Start from an unpaired view of the same link so only the replayed record could promote it.
            @Suppress("UNCHECKED_CAST")
            val st = field(it, "_state") as kotlinx.coroutines.flow.MutableStateFlow<LiveState>
            st.value = st.value.copy(bonded = false, encryptedBond = false, hrLinked = true)
            deliverBondedEvent(it, replayed = true)
            assertFalse(it.state.value.bonded)
            assertFalse(it.state.value.encryptedBond)
        }
    }

    @Test
    fun `BLE_BONDED event on a probe-success link does not promote it, and the same event live with an OS bond does (control)`() {
        val ctx = RuntimeEnvironment.getApplication()
        com.noop.prefs.NoopPrefs.of(ctx).edit().clear().commit()
        val writes = mutableListOf<ByteArray>()
        val c = WhoopBleClient(ctx, bleLooper = Looper.getMainLooper())
        set(c, "gatt", Shadow.newInstanceOf(BluetoothGatt::class.java))
        set(c, "gattOps", CapturingOps(writes))
        set(c, "cmdCharacteristic", BluetoothGattCharacteristic(UUID.randomUUID(), 0, 0))
        set(c, "connectedFamily", DeviceFamily.WHOOP4)
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(ADDR)
        set(c, "lastDevice", device)
        shadowOf(device).setBondState(BluetoothDevice.BOND_NONE)
        @Suppress("UNCHECKED_CAST")
        val state = field(c, "_state") as kotlinx.coroutines.flow.MutableStateFlow<LiveState>
        c.assembly.linkEvent(LinkInput.DirectConnect(false))
        c.assembly.linkEvent(LinkInput.GattConnected)
        state.value = state.value.copy(connected = true)
        set(c, "unbondedProbeAwaitingReply", true)
        set(c, "unbondedProbeEvidence", UnbondedProbeEvidence.ANSWERS_COMMANDS)
        invoke(c, "concludeUnbondedProbe", arrayOf())
        assertTrue(c.state.value.linkEstablished)
        drain(c); writes.clear()
        deliverBondedEvent(c, replayed = false)
        deliverBondedEvent(c, replayed = true)
        assertFalse(c.state.value.bonded)
        assertFalse(c.state.value.encryptedBond)
        theCoreSaysClear(c)
        c.strapAlarmTapped(StrapWake.OWN)
        drain(c)
        assertEquals("no alarm frame", 0, writes.size)
        // Control: the OS reports the bond and the event is live: promoted.
        shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
        deliverBondedEvent(c, replayed = false)
        assertTrue(c.state.value.bonded)
        assertTrue(c.state.value.encryptedBond)
    }

    private fun lapsedReArmWrites(osBonded: Boolean): Int {
        var delta = -1
        run(bondRefused = false, osBonded = osBonded) {
            set(it, "backfilling", false)   // the paired link's automatic offload would otherwise own the link
            set(it, "wantsRealtime", true)
            set(it, "realtimeArmed", true)
            set(it, "realtimeReArmedSinceHr", false)
            set(it, "lastLiveHrAtMs", android.os.SystemClock.elapsedRealtime() - 10 * 60_000L)
            set(it, "lastDataAtMs", android.os.SystemClock.elapsedRealtime())
            val before = realtimeToggles()
            invokeKeepAlive(it)
            ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
            delta = realtimeToggles() - before
        }
        return delta
    }

    @Test
    fun `lapsed re-arm with every other precondition true writes nothing on an unpaired link`() {
        assertEquals(0, lapsedReArmWrites(osBonded = false))
    }

    @Test
    fun `lapsed re-arm writes on a paired link (positive control)`() {
        assertTrue(lapsedReArmWrites(osBonded = true) > 0)
    }

    @Test
    fun `P - AppViewModel's state collector calls the link-up step rather than gating on bonded`() {
        val host = RuntimeEnvironment.getApplication()
        val app = viewModels.newApplication(host)
        NoopPrefs.of(app).edit().clear().commit()
        assertNull(NoopPrefs.lastDevice(app))

        val vm = ViewModelProvider(
            viewModels.newStore(),
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
            },
        )[AppViewModel::class.java]
        val client = vm.ble
        client.historyCore = HistoryCoreStandIn()
        val callback = field(client, "gattCallback") as BluetoothGattCallback

        fun connectUnbondedWhoop5(address: String): Pair<BluetoothGatt, BluetoothGattCharacteristic> {
            val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address)
            shadowOf(device).setBondState(BluetoothDevice.BOND_NONE)
            val strap = SyntheticStrap(bondRefused = true)
            val cmd = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_CMD_CHAR, BluetoothGattCharacteristic.PROPERTY_WRITE, 0)
            val hr = BluetoothGattCharacteristic(SyntheticStrap.HR_MEASUREMENT_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0).apply {
                addDescriptor(BluetoothGattDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"), 0))
            }
            val resp = BluetoothGattCharacteristic(SyntheticStrap.WHOOP5_RESPONSE_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
            invoke(
                client,
                "connectToDevice",
                arrayOf(BluetoothDevice::class.java, Boolean::class.java, Boolean::class.java),
                device,
                false,
                true,
            )
            val gatt = field(client, "gatt") as BluetoothGatt
            val ops = SyntheticStrapGattOps(strap, gatt, callback, listOf(cmd, hr, resp).associateBy { it.uuid })
            set(client, "gattOps", ops)
            callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
            set(client, "cmdCharacteristic", cmd)
            set(client, "connectedFamily", DeviceFamily.WHOOP5)
            set(client, "familyEstablished", true)
            set(client, "sessionStarted", true)
            client.onBondStateChanged(BluetoothDevice.BOND_NONE, BluetoothDevice.BOND_BONDING, address)
            invoke(client, "writeClientHello", arrayOf(BluetoothGatt::class.java, BluetoothGattCharacteristic::class.java), gatt, cmd)
            @Suppress("UNCHECKED_CAST")
            (field(client, "cccdQueue") as java.util.Queue<BluetoothGattCharacteristic>).add(hr)
            invoke(client, "drainCccdQueue", arrayOf(BluetoothGatt::class.java), gatt)
            ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
            return gatt to hr
        }

        // 1. Connection without a bond: refused-hello 5/MG link establishes via HR and AppViewModel's live collector records lastDevice.
        val (gattA, hrA) = connectUnbondedWhoop5(ADDR)
        assertTrue(client.state.value.connected)
        assertFalse("Unbonded refused-hello link must keep bonded=false", client.state.value.bonded)
        assertFalse(client.state.value.encryptedBond)
        assertTrue(client.state.value.hrLinked)
        assertTrue(client.state.value.linkEstablished)
        assertEquals(ADDR to WhoopModel.WHOOP5_MG, NoopPrefs.lastDevice(app))

        // 2. Repeat emissions on the same established link: clear pref while link stays up and deliver more packets -> no duplicate save.
        NoopPrefs.clearLastDevice(app)
        assertNull(NoopPrefs.lastDevice(app))
        callback.onCharacteristicChanged(gattA, hrA, byteArrayOf(0x00, 0x4A))
        callback.onCharacteristicChanged(gattA, hrA, byteArrayOf(0x00, 0x4C))
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertTrue(client.state.value.linkEstablished)
        assertFalse(client.state.value.bonded)
        assertNull("Repeated emissions on an already-established link must not re-save lastDevice", NoopPrefs.lastDevice(app))

        // 3. Disconnect and reconnect without a bond: rising edge fires again and updates lastDevice to the reconnected strap.
        callback.onConnectionStateChange(gattA, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        ShadowLooper.idleMainLooper()
        assertFalse(client.state.value.connected)
        assertFalse(client.state.value.linkEstablished)

        val reconnectedAddr = "BB:CC:DD:EE:FF:01"
        val (gattB, _) = connectUnbondedWhoop5(reconnectedAddr)
        assertTrue(client.state.value.connected)
        assertFalse("Reconnected link remains unbonded", client.state.value.bonded)
        assertTrue(client.state.value.linkEstablished)
        assertEquals(reconnectedAddr to WhoopModel.WHOOP5_MG, NoopPrefs.lastDevice(app))

        callback.onConnectionStateChange(gattB, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        ShadowLooper.idleMainLooper()

        // 4. Negative control: a bare GATT connect with no bond and no HR/probe never establishes and does not overwrite lastDevice.
        val unestablishedAddr = "CC:DD:EE:FF:00:22"
        val devC = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(unestablishedAddr)
        shadowOf(devC).setBondState(BluetoothDevice.BOND_NONE)
        invoke(
            client,
            "connectToDevice",
            arrayOf(BluetoothDevice::class.java, Boolean::class.java, Boolean::class.java),
            devC,
            false,
            true,
        )
        val gattC = field(client, "gatt") as BluetoothGatt
        set(client, "gattOps", CapturingOps(mutableListOf()))
        callback.onConnectionStateChange(gattC, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        set(client, "connectedFamily", DeviceFamily.WHOOP4)
        set(client, "familyEstablished", true)
        ShadowLooper.idleMainLooper()
        assertTrue(client.state.value.connected)
        assertFalse(client.state.value.linkEstablished)
        assertEquals(
            "Unestablished GATT link must leave prior remembered strap intact",
            reconnectedAddr to WhoopModel.WHOOP5_MG,
            NoopPrefs.lastDevice(app),
        )
        callback.onConnectionStateChange(gattC, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        client.disconnect()
        ShadowLooper.idleMainLooper()
    }

    @Test
    fun `Q - auto-continue issues the follow-up offload request on a refused-hello link`() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        com.noop.prefs.NoopPrefs.setHistoryAckEnabled(ctx, true)
        try {
            refusedLink { c ->
                set(c, "connectHandshakeDone", true)
                set(c, "consecutiveAutoContinues", 0)
                set(c, "activeOffloadMode", com.noop.ble.offload.OffloadMode.ACK)
                set(c, "offloadAckRevision", com.noop.prefs.NoopPrefs.historyAckRevision())
                assertFalse(c.state.value.backfilling)
                invoke(c, "maybeAutoContinueBackfill", arrayOf(Boolean::class.java, Boolean::class.java), true, true)
                settle { c.state.value.backfilling }
                assertTrue("the follow-up offload began", c.state.value.backfilling)
                assertEquals(1, field(c, "consecutiveAutoContinues"))
            }
        } finally {
            com.noop.prefs.NoopPrefs.setHistoryAckEnabled(ctx, false)
        }
    }

    @Test
    fun `S - the auto-continue stillConnected decision counts a refused-hello link as connected`() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        com.noop.prefs.NoopPrefs.setHistoryAckEnabled(ctx, true)
        try {
            refusedLink { c ->
                set(c, "connectHandshakeDone", true)
                set(c, "consecutiveAutoContinues", 2)
                set(c, "activeOffloadMode", com.noop.ble.offload.OffloadMode.ACK)
                set(c, "offloadAckRevision", com.noop.prefs.NoopPrefs.historyAckRevision())
                invoke(c, "maybeAutoContinueBackfill", arrayOf(Boolean::class.java, Boolean::class.java), true, true)
                settle { field(c, "consecutiveAutoContinues") != 2 }
                // Continuing counts up; a stop (stillConnected=false) would reset the streak to 0 instead.
                assertEquals("continued, not stopped", 3, field(c, "consecutiveAutoContinues"))
            }
        } finally {
            com.noop.prefs.NoopPrefs.setHistoryAckEnabled(ctx, false)
        }
    }

    @Test
    fun `R - a zero-frame history timeout retries the request on a refused-hello 5-MG link`() {
        refusedLink { c ->
            set(c, "connectHandshakeDone", true)
            set(c, "offloadFramesThisSession", 0)
            set(c, "whoop5HistoryAttempts", 0)
            invoke(c, "onBackfillTimeout", arrayOf())
            assertEquals("the retry was taken", 1, field(c, "whoop5HistoryAttempts"))
            @Suppress("UNCHECKED_CAST")
            val log = synchronized(field(c, "logBuffer")!!) { (field(c, "logBuffer") as Iterable<String>).toList() }
            assertTrue(log.any { it.contains("retrying request") })
            ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
            assertTrue("the retried request began an offload", c.state.value.backfilling)
        }
    }

    @Test
    fun `pull-to-sync and manual sync are eligible on a refused-hello link once history is ready`() {
        val refused = LiveState(connected = true, bonded = false, hrLinked = true, historyReady = true)
        assertTrue(canRequestSync(refused.connected, refused.linkEstablished, false))
    }

    private class CapturingOps(val writes: MutableList<ByteArray>) : GattOps {
        override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Boolean {
            writes += value.copyOf(); return true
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

    private fun drain(c: WhoopBleClient) {
        val callback = field(c, "gattCallback") as BluetoothGattCallback
        val gatt = field(c, "gatt") as BluetoothGatt
        while (field(c, "writeInFlight") == true) {
            val characteristic = field(c, "expectedWrite") as BluetoothGattCharacteristic
            callback.onCharacteristicWrite(gatt, characteristic, BluetoothGatt.GATT_SUCCESS)
            ShadowLooper.idleMainLooper()
        }
    }

    @Test
    fun `unbonded-probe success leaves bonded and encryptedBond false, link established, bonded-only rename closed`() {
        val ctx = RuntimeEnvironment.getApplication()
        com.noop.prefs.NoopPrefs.of(ctx).edit().clear().commit()
        val writes = mutableListOf<ByteArray>()
        val c = WhoopBleClient(ctx, bleLooper = Looper.getMainLooper())
        set(c, "gatt", Shadow.newInstanceOf(BluetoothGatt::class.java))
        set(c, "gattOps", CapturingOps(writes))
        set(c, "cmdCharacteristic", BluetoothGattCharacteristic(UUID.randomUUID(), 0, 0))
        set(c, "connectedFamily", DeviceFamily.WHOOP4)
        @Suppress("UNCHECKED_CAST")
        val state = field(c, "_state") as kotlinx.coroutines.flow.MutableStateFlow<LiveState>
        c.assembly.linkEvent(LinkInput.DirectConnect(false))
        c.assembly.linkEvent(LinkInput.GattConnected)
        state.value = state.value.copy(connected = true)
        set(c, "unbondedProbeAwaitingReply", true)
        set(c, "unbondedProbeEvidence", UnbondedProbeEvidence.ANSWERS_COMMANDS)
        invoke(c, "concludeUnbondedProbe", arrayOf())
        val s = c.state.value
        assertFalse("probe success must not set bonded", s.bonded)
        assertFalse(s.encryptedBond)
        assertTrue(s.linkEstablished)
        assertTrue(s.historyReady)

        // A bonded-only gate stays closed: the explicit rename (needs bonded) writes nothing.
        com.noop.prefs.NoopPrefs.setStrapSettingWritesEnabled(ctx, true)
        drain(c)
        writes.clear()
        c.renameStrap("synthetic")
        drain(c)
        val rename = CommandNumber.SET_ADVERTISING_NAME.rawValue
        fun renames() = writes.count { it.size > 6 && (it[6].toInt() and 0xFF) == rename }
        assertEquals("rename refused on an unbonded link", 0, renames())
        assertEquals("Connect and pair your strap first.", c.state.value.renameStatus)

        // Control: the same call with bonded set does write, so the closed gate above is the bond check.
        state.value = state.value.copy(bonded = true)
        c.renameStrap("synthetic")
        drain(c)
        assertEquals(1, renames())
    }

    // ---- SM-01 / SM-02 wiring tests: currentLinkState, refusals, DataStalled, BondRefused, probes & WriteArmingGate ----

    @Test
    fun `SM-01 currentLinkState and transition observer track streaming, stall, recovery, and refusals`() {
        val observed = mutableListOf<LinkTransitionResult>()
        val client = run(bondRefused = false, osBonded = true) { c ->
            c.linkTransitionObserver = { observed += it }
            assertTrue(c.assembly.currentLinkState().isStreaming)
            assertTrue(c.assembly.currentLinkState().osBonded)
            assertTrue(c.assembly.currentLinkState().encryptedOk)

            // Illegal transition while streaming is refused, leaves currentLinkState unchanged, and notifies observer.
            c.assembly.linkEvent(LinkInput.ScanStarted)
            assertTrue(c.assembly.currentLinkState().isStreaming)
            assertEquals("scan-needs-down", observed.last().refused)

            // Stall during keep-alive quiet window transitions Streaming -> Degraded and records a gap on activeLinkSession.
            set(c, "backfilling", false)
            set(c, "resubscribedSinceData", false)
            set(c, "lastDataAtMs", android.os.SystemClock.elapsedRealtime() - 90_000L)
            val gapsBefore = c.activeLinkLedgerSnapshot()?.gapCount ?: 0
            invokeKeepAlive(c)
            assertTrue(c.assembly.currentLinkState().isDegraded)
            assertEquals("degraded", c.state.value.linkState)
            val gapsAfter = c.activeLinkLedgerSnapshot()?.gapCount ?: 0
            assertTrue("DataStalled must record a gap on the active diagnostic session", gapsAfter > gapsBefore)

            // Subsequent data resumes Degraded -> Streaming.
            c.assembly.linkEvent(LinkInput.DataFlowing)
            assertTrue(c.assembly.currentLinkState().isStreaming)
            assertEquals("streaming", c.state.value.linkState)
        }
        assertEquals("down(status=0)", client.assembly.currentLinkState().stateLabel)
        assertFalse(client.assembly.currentLinkState().osBonded)
        assertFalse(client.assembly.currentLinkState().encryptedOk)
        assertTrue(observed.any { it.event == "data-stalled" && it.to == "degraded" && it.refused == null })
    }

    @Test
    fun `SM-01 OS bond drop from BONDING to NONE emits BondRefused and updates currentLinkState`() {
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        val observed = mutableListOf<LinkTransitionResult>()
        client.linkTransitionObserver = { observed += it }
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(ADDR)
        set(client, "lastDevice", device)

        client.assembly.linkEvent(LinkInput.ScanStarted)
        client.assembly.linkEvent(LinkInput.ConnectRequested)
        client.assembly.linkEvent(LinkInput.GattConnected)
        client.assembly.linkEvent(LinkInput.BondRequested)
        assertTrue(client.assembly.currentLinkState().isBonding)

        client.onBondStateChanged(BluetoothDevice.BOND_BONDING, BluetoothDevice.BOND_NONE, ADDR)
        assertEquals("down(bond-refused)", client.assembly.currentLinkState().stateLabel)
        assertEquals("down(bond-refused)", client.state.value.linkState)
        assertEquals("bond-refused", observed.last().event)
        assertNull(observed.last().refused)
    }

    @Test
    fun `SM-01 and SM-02 onBluetoothRadioOff transitions link to Down(bluetooth-off) and disarms WriteArmingGate`() {
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        client.assembly.linkEvent(LinkInput.ScanStarted)
        BleTestAccess.setField(
            client, "writeArmingGate", WriteArmingGate.arm(WriteArmTarget.ADVERTISING_NAME_5MG, System.currentTimeMillis(), token = 7L),
        )
        assertTrue(client.assembly.currentLinkState().isScanning)
        assertTrue(client.assembly.currentWriteArmingGate() is WriteArmingGate.Armed)

        client.onBluetoothRadioOff()
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)

        assertEquals("down(bluetooth-off)", client.assembly.currentLinkState().stateLabel)
        assertEquals("down(bluetooth-off)", client.state.value.linkState)
        assertEquals(WriteArmingGate.Disarmed, client.assembly.currentWriteArmingGate())
    }

    @Test
    fun `SM-02 WhoopBleClient enforces probe mutual exclusion and disarms probes and write gate on disconnect`() {
        val ctx = RuntimeEnvironment.getApplication()
        com.noop.prefs.NoopPrefs.of(ctx).edit().clear().commit()
        val tc = com.noop.testcentre.TestCentre.from(ctx)
        tc.activate(com.noop.testcentre.TestDomain.CONNECTION)
        try {
            val client = run(bondRefused = false, osBonded = true) { c ->
                // Start feature-flag probe -> active probe is FeatureFlags.
                c.probeFeatureFlags()
                assertTrue(c.assembly.currentActiveProbe() is ActiveBleProbe.FeatureFlags)

                // Starting DeviceConfig or R22Disable while FeatureFlags is active must be strictly refused.
                c.probeDeviceConfigValues()
                assertTrue("DeviceConfig must not preempt FeatureFlags", c.assembly.currentActiveProbe() is ActiveBleProbe.FeatureFlags)
                c.disableWhoop5DeepData()
                assertTrue("R22Disable must not preempt FeatureFlags", c.assembly.currentActiveProbe() is ActiveBleProbe.FeatureFlags)

                // Arm write gate before disconnect and confirm disconnect unconditionally disarms both.
                BleTestAccess.setField(
                    c, "writeArmingGate", WriteArmingGate.arm(WriteArmTarget.ADVERTISING_NAME_5MG, System.currentTimeMillis(), token = 99L),
                )
                assertTrue(c.assembly.currentWriteArmingGate() is WriteArmingGate.Armed)
            }

            // After disconnect callback completed inside run(), both probe and write gate must be cleared.
            assertTrue("disconnect must return active probe to Idle", client.assembly.currentActiveProbe() is ActiveBleProbe.Idle)
            assertEquals("disconnect must disarm WriteArmingGate", WriteArmingGate.Disarmed, client.assembly.currentWriteArmingGate())
        } finally {
            tc.deactivate(com.noop.testcentre.TestDomain.CONNECTION)
        }
    }
}
