package com.noop.data

import android.Manifest
import android.app.Application
import android.app.Instrumentation
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Looper
import com.noop.NoopApplication
import com.noop.TestBleApplication
import com.noop.ble.SyntheticStrap
import com.noop.ble.WhoopModel
import com.noop.perf.fakeRegistry
import com.noop.perf.whoopRow
import com.noop.ui.registerWhoopSerialAdoption
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Instrumentation attaches each restart to Robolectric's plain host. In the installed
 * process the application context that supplies BLE writer admission is the app itself. */
class SerialBleApplication : TestBleApplication() {
    override fun getApplicationContext(): Context = this
}

private fun serialApplication(registry: DeviceRegistry): NoopApplication {
    val host = RuntimeEnvironment.getApplication()
    shadowOf(host).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
    val app = Instrumentation.newApplication(SerialBleApplication::class.java, host) as SerialBleApplication
    NoopApplication::class.java.getDeclaredField("deviceRegistry\$delegate")
        .apply { isAccessible = true }.set(app, lazyOf(registry))
    // Leave the repository and BLE lazy until the direct-attach fixture has installed its DAO.
    assertSame(app.writerAdmission, NoopApplication.writerAdmissionOrNull(app.applicationContext))
    return app
}

private fun NoopApplication.deliverConnected(gatt: BluetoothGatt) {
    assertSame(writerAdmission, ble.assembly.writerAdmission)
    assertSame(gatt, ble.assembly.link.gatt)
    shadowOf(gatt).gattCallback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
    assertTrue(ble.state.value.connected)
}

/**
 * Twin of the Swift WhoopSerialIdentityTests. The REFUSALS matter more than the composition: adoption
 * migrates every device-scoped row onto the id this returns, so a junk serial must yield null and leave
 * the strap on its existing id rather than move a history onto a garbage key (#1303).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class WhoopSerialIdentityTest {
    private lateinit var app: NoopApplication

    @After fun stopApplication() {
        if (::app.isInitialized && app.isBleInitialized()) app.ble.shutdown()
    }

    @Test fun composesTheSerialId() {
        assertEquals("whoop-5AG12345678", WhoopSerialIdentity.adoptedId("5AG12345678"))
    }

    @Test fun upperCasesSoOneStrapCannotBecomeTwoIds() {
        assertEquals(
            WhoopSerialIdentity.adoptedId("5ag12345678"),
            WhoopSerialIdentity.adoptedId("5AG12345678"),
        )
    }

    @Test fun trimsSurroundingWhitespaceFromTheGattString() {
        assertEquals("whoop-5AG12345678", WhoopSerialIdentity.adoptedId("  5AG12345678\n"))
    }

    @Test fun refusesBlankOrMissing() {
        assertNull(WhoopSerialIdentity.adoptedId(null))
        assertNull(WhoopSerialIdentity.adoptedId(""))
        assertNull(WhoopSerialIdentity.adoptedId("   \n "))
    }

    @Test fun refusesATruncatedRead() {
        // A partial GATT response must not become an id: it would collide across straps.
        assertNull(WhoopSerialIdentity.adoptedId("5AG"))
    }

    @Test fun refusesADescriptiveStringThatIsNotASerial() {
        // Some peripherals answer DIS with prose. Never let that become a device id.
        assertNull(WhoopSerialIdentity.adoptedId("Not Available"))
        assertNull(WhoopSerialIdentity.adoptedId("serial#1234"))
    }

    @Test fun alreadyAdoptedIsTheReconnectEarlyOut() {
        assertTrue(WhoopSerialIdentity.isAlreadyAdopted("whoop-5AG12345678", "5AG12345678"))
        assertFalse(WhoopSerialIdentity.isAlreadyAdopted("whoop-ABCDEF-0123", "5AG12345678"))
        // An unusable serial is never "already adopted" — otherwise a junk read would silently
        // suppress a later good one.
        assertFalse(WhoopSerialIdentity.isAlreadyAdopted("whoop-5AG12345678", "  "))
    }

    /**
     * The guard that makes this safe to ship before #1304. Every existing single-WHOOP install is on the
     * legacy "my-whoop" seed, ~47 code paths read that literal directly, and WhoopBleClient never
     * reassigns its deviceId on the single-WHOOP path — so adopting it would migrate the history onto
     * whoop-<serial> while new samples kept landing under "my-whoop". A split history reads as data loss.
     */
    @Test fun refusesToAdoptTheLegacySingleWhoopSeed() {
        assertFalse(WhoopSerialIdentity.mayAdopt("my-whoop"))
        // A provisional pairing id IS adoptable — that is the multi-strap case this ships for.
        assertTrue(WhoopSerialIdentity.mayAdopt("whoop-6B9F2C11-0000-4000-8000-0000000000AA"))
        // An already-adopted serial id stays adoptable; the equality check upstream stops the re-migration.
        assertTrue(WhoopSerialIdentity.mayAdopt("whoop-5AG12345678"))
        // Another brand's id is never touched by the WHOOP path.
        assertFalse(WhoopSerialIdentity.mayAdopt("oura-2H3B2405003655"))
    }

    /**
     * The process-wide handle must follow adoption, not wait for a cold start.
     *
     * `NoopApplication.activeDeviceId` was a `by lazy`, frozen for the life of the process. Adoption
     * re-pointed the registry while every consumer of that handle kept the OLD id, so the scoring engine
     * went on deriving days under the pre-adoption id and the computed history split across both until the
     * phone was restarted. Confirmed on a real 5/MG: the registry read the serial id while the export
     * still printed the address id and the old computed bucket kept growing.
     *
     * Check application startup registration as well as the GATT-to-application behavior exercised below.
     */
    @Test fun adoptionRePointsTheProcessWideActiveIdHandle() = runBlocking {
        val obsoleteAddress = "AA:11:BB:22:CC:77"
        val obsoleteId = "whoop-$obsoleteAddress"
        val adoptedSerial = "5AG98765432"
        val adoptedId = checkNotNull(WhoopSerialIdentity.adoptedId(adoptedSerial))

        val devices = mutableMapOf(
            obsoleteId to whoopRow(obsoleteId, active = true, peripheralId = obsoleteAddress.lowercase()),
        )
        val registry = fakeRegistry(devices)
        app = serialApplication(registry)

        val hrPartitions = mutableMapOf<String, MutableList<Int>>(
            obsoleteId to mutableListOf(61),
        )
        fun writeActiveSample(bpm: Int) {
            hrPartitions.getOrPut(app.activeDeviceId) { mutableListOf() }.add(bpm)
        }
        fun readActiveSamples(): List<Int> = hrPartitions[app.activeDeviceId].orEmpty().toList()

        assertTrue(app.setActiveDeviceAuthoritative(obsoleteId))
        assertEquals(obsoleteId, app.activeDeviceId)

        // Connect GATT for the obsolete provisional strap and adopt its DIS serial at the application level
        // (without constructing any ViewModel).
        app.ble.reconnectToAddress(obsoleteAddress, WhoopModel.WHOOP5_MG)
        val remote = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(obsoleteAddress)
        app.deliverConnected(shadowOf(remote).bluetoothGatts.single())

        // Negative control first: a cancelled/mismatched origin (`expectedFromId` != current active strap)
        // is refused, leaving active reads and writes bound to the original provisional ID.
        assertFalse(app.onActiveDeviceAdopted(adoptedId, expectedFromId = "whoop-other-origin", originPeripheralAddress = obsoleteAddress))
        assertEquals(obsoleteId, app.activeDeviceId)
        writeActiveSample(63)
        assertEquals(listOf(61, 63), readActiveSamples())

        // Positive: origin-matched adoption re-points `NoopApplication.activeDeviceId`, `activeDeviceIdFlow`,
        // and `sourceCoordinator` immediately in-process; subsequent active reads/writes use only `adoptedId`
        // while `obsoleteId`'s earlier partition remains separate.
        // Let the registry perform the re-key. Swapping rows by hand supplies no earlier-id
        // evidence and would instead exercise refusal of an unverified prior merge.
        assertTrue(app.onActiveDeviceAdopted(adoptedId, expectedFromId = obsoleteId, originPeripheralAddress = obsoleteAddress))
        assertEquals(setOf(adoptedId), devices.keys)
        assertEquals(adoptedId, registry.activeDeviceId())
        assertEquals(adoptedId, app.activeDeviceId)
        assertEquals(adoptedId, app.activeDeviceIdFlow.value)
        assertEquals(adoptedId, app.sourceCoordinator.activeDeviceId.value)

        writeActiveSample(74)
        assertEquals(listOf(74), readActiveSamples())
        assertEquals("prior provisional partition stays intact in its own bucket", listOf(61, 63), hrPartitions[obsoleteId])
    }

    @Test fun logSafeNeverLeaksTheFullSerial() {
        assertEquals("5AG…", WhoopSerialIdentity.logSafe("5AG12345678"))
        assertEquals("?", WhoopSerialIdentity.logSafe(null))
        assertFalse(WhoopSerialIdentity.logSafe("5AG12345678").contains("12345678"))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class WhoopGattSerialAdoptionTest {
    private val addressA = "AA:11:BB:22:CC:33"
    private val addressB = "BB:22:CC:33:DD:44"
    private val idA = "whoop-$addressA"
    private val idB = "whoop-$addressB"
    private val serialA = "5AG12345678"
    private val devices = mutableMapOf(
        idA to whoopRow(idA, active = true, peripheralId = addressA),
        idB to whoopRow(idB, active = false, peripheralId = addressB),
    )
    private var metadataUnavailable = false
    private val registry = fakeRegistry(devices, onPairedDevices = { check(!metadataUnavailable) })
    private lateinit var app: NoopApplication
    private val client get() = app.ble

    @Before fun startApplication() {
        if (::app.isInitialized) stopApplication()
        app = serialApplication(registry)
    }

    @After fun stopApplication() {
        if (::app.isInitialized && app.isBleInitialized()) app.ble.shutdown()
    }

    private fun connect(address: String, model: WhoopModel): BluetoothGatt {
        client.reconnectToAddress(address, model)
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address)
        return shadowOf(device).bluetoothGatts.single().also { app.deliverConnected(it) }
    }

    private fun readSerial(gatt: BluetoothGatt, serial: String) {
        val dis = BluetoothGattCharacteristic(UUID.fromString("00002a25-0000-1000-8000-00805f9b34fb"), 0, 0)
        shadowOf(gatt).gattCallback.onCharacteristicRead(gatt, dis, serial.toByteArray(), BluetoothGatt.GATT_SUCCESS)
    }

    private suspend fun assertActive(id: String) {
        assertEquals(id, registry.activeDeviceId())
        assertEquals(id, app.activeDeviceId)
        assertEquals(id, app.sourceCoordinator.activeDeviceId.value)
        // A fresh application identity reader sees the snapshot actually written to preferences.
        val restarted = Instrumentation.newApplication(SerialBleApplication::class.java, RuntimeEnvironment.getApplication()) as NoopApplication
        assertEquals(app.startupIdentity.snapshot(), restarted.startupIdentity.snapshot())
        assertEquals(id, restarted.activeDeviceId)
    }

    @Test fun startupPinConfirmingTheOpenGattPreservesDisAdoption() = runBlocking {
        devices[idA] = devices.getValue(idA).copy(peripheralId = addressA.lowercase())
        assertTrue(app.setActiveDeviceAuthoritative(idA))
        startApplication()
        assertEquals(idA, app.activeDeviceId)
        assertNull(client.preferredAddress)
        val gatt = connect(addressA, WhoopModel.WHOOP5_MG)
        assertTrue(app.setActiveDeviceAuthoritative(idA, writeRegistry = false))
        assertEquals(addressA.lowercase(), client.preferredAddress)
        registerWhoopSerialAdoption(app, this)
        readSerial(gatt, serialA)
        coroutineContext.job.children.single().join()
        assertActive("whoop-$serialA")
        assertEquals(setOf("whoop-$serialA", idB), devices.keys)
    }

    @Test fun disFromRetargetedGattNeverAcquiresTheNextDeviceId() = runBlocking {
        assertTrue(app.setActiveDeviceAuthoritative(idA))
        val gattA = connect(addressA, WhoopModel.WHOOP5_MG)
        val listenerScope = TestScope()
        registerWhoopSerialAdoption(app, listenerScope)
        readSerial(gattA, serialA)
        val pending = listenerScope.coroutineContext.job.children.single()

        // A packet cannot repoint the writer ahead of the authoritative selection.
        client.setActiveDeviceId(idB)
        assertEquals(idA, client.assembly.deviceId)
        readSerial(gattA, serialA)
        assertTrue(app.setActiveDeviceAuthoritative(idB))
        // The IO selection requested a disconnect. Its posted BLE teardown has yet to run.
        assertEquals(idB, client.assembly.deviceId)
        assertSame(gattA, client.assembly.link.gatt)
        readSerial(gattA, serialA)
        assertEquals(listOf(pending), listenerScope.coroutineContext.job.children.toList())
        listenerScope.runTest { pending.join() }
        assertEquals(setOf(idA, idB), devices.keys)
        assertActive(idB)
        assertEquals(addressB, app.startupIdentity.snapshot()?.activePeripheralId)
    }

    @Test fun pendingDisconnectCannotBeRearmedByALateConnectedCallback() = runBlocking {
        assertTrue(app.setActiveDeviceAuthoritative(idA))
        val gatt = connect(addressA, WhoopModel.WHOOP5_MG)
        registerWhoopSerialAdoption(app, this)
        withContext(Dispatchers.IO) { client.disconnect() }
        // Teardown is queued on the paused BLE looper. Android can still deliver CONNECTED and DIS.
        shadowOf(gatt).gattCallback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        readSerial(gatt, serialA)
        assertTrue(coroutineContext.job.children.none())
        assertEquals(setOf(idA, idB), devices.keys)
        assertActive(idA)
    }

    private fun configureBondedDirectAttach(address: String, awaitRead: suspend () -> Unit) {
        val dao = object : WhoopDao by StoreWhoopDao() {
            override suspend fun pairedDevices(): List<PairedDeviceRow> {
                awaitRead()
                return devices.values.toList()
            }
        }
        NoopApplication::class.java.getDeclaredField("repository\$delegate")
            .apply { isAccessible = true }.set(app, lazyOf(WhoopRepository(dao)))
        val adapter = BluetoothAdapter.getDefaultAdapter()
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        shadowOf(adapter).setEnabled(true)
        shadowOf(adapter).setBondedDevices(setOf(adapter.getRemoteDevice(address)))
    }

    private suspend fun beginBondedDirectAttach(
        release: CompletableDeferred<Unit>,
        beforeConnect: suspend () -> Unit = {},
    ): Job {
        val entered = CompletableDeferred<Job>()
        configureBondedDirectAttach(addressA) {
            entered.complete(currentCoroutineContext().job)
            // A blocking database read may finish even after its caller is cancelled.
            withContext(NonCancellable) { release.await() }
        }
        assertTrue(app.setActiveDeviceAuthoritative(idA))
        beforeConnect()
        client.connect()
        return withTimeout(5_000) { entered.await() }
    }

    @Test fun disconnectDuringDirectAttachLookupCannotOpenGattOrAdopt() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val lookup = beginBondedDirectAttach(release)
        registerWhoopSerialAdoption(app, this)
        client.disconnect()
        release.complete(Unit)
        lookup.join()
        shadowOf(Looper.getMainLooper()).idle()
        val gatts = shadowOf(BluetoothAdapter.getDefaultAdapter().getRemoteDevice(addressA)).bluetoothGatts
        gatts.forEach { readSerial(it, serialA) }
        assertTrue(coroutineContext.job.children.none())
        assertTrue("deferred lookup opened a GATT after disconnect", gatts.isEmpty())
        assertTrue("disconnect must cancel the outstanding lookup", lookup.isCancelled)
        assertEquals(setOf(idA, idB), devices.keys)
        assertActive(idA)
    }

    @Test fun postedDirectAttachCannotOpenAfterRetargetingBackToTheSameStrap() = runBlocking {
        val lookup = beginBondedDirectAttach(CompletableDeferred(Unit))
        lookup.join() // The lookup posted its result to the paused GATT looper.
        client.selectWhoopTarget(idB, addressB, repointSamples = true)
        client.selectWhoopTarget(idA, addressA, repointSamples = true)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(shadowOf(BluetoothAdapter.getDefaultAdapter().getRemoteDevice(addressA)).bluetoothGatts.isEmpty())
    }

    @Test fun disconnectDuringOpenPreparationNeverCallsConnectGatt() = runBlocking {
        assertTrue(app.setActiveDeviceAuthoritative(idA))
        val disconnected = CountDownLatch(1)
        client.linkTransitionObserver = {
            if (it.event == "standing-connect") {
                assertNull(it.refused)
                launch(Dispatchers.IO) {
                    client.disconnect()
                    disconnected.countDown()
                }
                assertTrue("disconnect blocked during open preparation", disconnected.await(5, TimeUnit.SECONDS))
            }
        }
        client.reconnectToAddress(addressA, WhoopModel.WHOOP5_MG)
        assertEquals(0L, disconnected.count)
        assertTrue(shadowOf(BluetoothAdapter.getDefaultAdapter().getRemoteDevice(addressA)).bluetoothGatts.isEmpty())
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun queuedDisconnectForALeavesNewerBLookupActive() = runBlocking {
        val entered = CompletableDeferred<Job>()
        val release = CompletableDeferred<Unit>()
        configureBondedDirectAttach(addressB) {
            entered.complete(currentCoroutineContext().job)
            release.await()
        }
        assertTrue(app.setActiveDeviceAuthoritative(idA))
        // A source switch queues teardown of A without recording an owner Stop.
        withContext(Dispatchers.IO) { client.disconnectSelectedLink() }
        client.selectWhoopTarget(idB, addressB, repointSamples = true)
        // B has a pending GATT and its registry lookup is running before A's queued teardown.
        client.reconnectToAddress(addressB, WhoopModel.WHOOP5_MG)
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(addressB)
        val pending = shadowOf(device).bluetoothGatts.single()
        client.connect()
        val lookup = withTimeout(5_000) { entered.await() }
        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("A's teardown cancelled B's lookup", lookup.isActive)
        } finally {
            release.complete(Unit)
            lookup.join()
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(device, shadowOf(device).bluetoothGatts.single { it !== pending }.device)
    }

    @Test fun supersededSameTargetLookupCannotOpenBeforeReplacementCompletes() = runBlocking {
        val reads = Channel<Job>(Channel.UNLIMITED)
        val releases = Channel<Unit>(Channel.UNLIMITED)
        configureBondedDirectAttach(addressA) {
            reads.send(currentCoroutineContext().job)
            releases.receive()
        }
        assertTrue(app.setActiveDeviceAuthoritative(idA))
        client.connect()
        releases.send(Unit)
        withTimeout(5_000) { reads.receive().join() } // The first result is on the paused looper.
        client.connect()
        val replacement = withTimeout(5_000) { reads.receive() }
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(addressA)
        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("superseded result opened a GATT", shadowOf(device).bluetoothGatts.isEmpty())
        } finally {
            releases.send(Unit)
            replacement.join()
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(device, shadowOf(device).bluetoothGatts.single().device)
    }

    @Test fun freshDirectAttachAfterQueuedDisconnectCanAdopt() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val lookup = beginBondedDirectAttach(release) {
            client.reconnectToAddress(addressA, WhoopModel.WHOOP5_MG)
            withContext(Dispatchers.IO) { client.disconnect() }
        }
        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("teardown of the requested GATT cancelled the newer lookup", lookup.isActive)
        } finally {
            release.complete(Unit)
            lookup.join()
        }
        shadowOf(Looper.getMainLooper()).idle()
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(addressA)
        val (oldGatt, gatt) = shadowOf(device).bluetoothGatts
        registerWhoopSerialAdoption(app, this)
        app.deliverConnected(gatt)
        readSerial(oldGatt, serialA)
        assertTrue(coroutineContext.job.children.none())
        readSerial(gatt, serialA)
        coroutineContext.job.children.single().join()
        assertActive("whoop-$serialA")
    }

    @Test fun matchingAddressWithoutEarlierIdCannotPublishAnUnverifiedMerge() = runBlocking {
        assertTrue(app.setActiveDeviceAuthoritative(idA))
        val gatt = connect(addressA, WhoopModel.WHOOP5_MG)
        registerWhoopSerialAdoption(app, this)
        val serialId = checkNotNull(WhoopSerialIdentity.adoptedId(serialA))
        // Replacing the row does not give the registry any record of the earlier ID.
        synchronized(devices) {
            devices.remove(idA)
            devices[serialId] = whoopRow(serialId, active = true, peripheralId = addressA)
        }
        readSerial(gatt, serialA)
        coroutineContext.job.children.single().join()
        assertEquals(serialId, registry.activeDeviceId())
        assertFalse(idA in registry.idsOf(serialId))
        assertEquals(idA, app.activeDeviceId)
        assertEquals(idA, app.sourceCoordinator.activeDeviceId.value)
        assertEquals(idA, client.assembly.deviceId)
    }

    @Test fun disFromKnownGattRequiresCurrentPhysicalMetadata() = runBlocking {
        // This row was attached to A before its physical metadata was lost or replaced.
        devices[idB] = devices.getValue(idB).copy(peripheralId = addressA)
        assertTrue(app.setActiveDeviceAuthoritative(idB))
        val gattA = connect(addressA, WhoopModel.WHOOP5_MG)
        registerWhoopSerialAdoption(app, this)
        for ((stored, failLookup) in listOf(null to false, "  " to false, addressB to false, addressA to true)) {
            devices[idB] = devices.getValue(idB).copy(peripheralId = stored)
            metadataUnavailable = failLookup
            readSerial(gattA, serialA)
            coroutineContext.job.children.single().join()
            assertEquals("metadata=$stored lookupFailed=$failLookup", setOf(idA, idB), devices.keys)
            assertActive(idB)
        }
    }

    @Test fun repeatedHarvardSerialOnMatchingGattAdoptsAndPersistsTheLiveTarget() = runBlocking {
        devices[idB] = devices.getValue(idB).copy(peripheralId = addressB.lowercase())
        assertTrue(app.setActiveDeviceAuthoritative(idB))
        val gatt = connect(addressB, WhoopModel.WHOOP4)
        registerWhoopSerialAdoption(app, this)
        val serial = "WBB5AP053"
        val body = ByteArray(23)
        serial.toByteArray().copyInto(body, 14)
        val frame = SyntheticStrap.sealWhoop4Response(strapSeq = 1, cmd = 35, hostSeq = 1, result = 0, body = body)
        val ch = BluetoothGattCharacteristic(UUID.fromString("61080003-8d6d-82b8-614a-1c8cb0f8dcc6"), 0, 0)
        shadowOf(gatt).gattCallback.onCharacteristicChanged(gatt, ch, frame)
        assertTrue(coroutineContext.job.children.none())
        shadowOf(gatt).gattCallback.onCharacteristicChanged(gatt, ch, frame)
        coroutineContext.job.children.single().join()
        assertTrue(client.exportLogLines().any { "serialPrefix=WBB…" in it })
        assertEquals(setOf(idA, "whoop-$serial"), devices.keys)
        assertActive("whoop-$serial")
        assertEquals(addressB.lowercase(), app.startupIdentity.snapshot()?.activePeripheralId)
    }
}
