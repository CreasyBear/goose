package com.noop.ble

import android.Manifest
import android.app.Application
import android.app.Instrumentation
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.noop.NoopApplication
import com.noop.ProcessWriterAdmission
import com.noop.ble.gatt.GattOps
import com.noop.ble.gatt.GattQueue
import com.noop.ble.offload.AckDisposition
import com.noop.data.PairedDeviceRow
import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import com.noop.prefs.NoopPrefs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * RC-H4 Wave 3 deterministic integration proofs for the dedicated `HandlerThread("goose-ble-gatt")`
 * BLE actor, owner-specific lifecycle teardown, lock confinement, and stale callback/IO rejection.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class Wave3BleActorIntegrationTest {

    private class RecordingOps(
        var refuseWrites: Boolean = false,
        var onMtuRequest: (() -> Unit)? = null,
    ) : GattOps {
        val writtenPayloads = mutableListOf<ByteArray>()
        val writeLoopers = mutableListOf<Looper?>()
        val mtuLoopers = mutableListOf<Looper?>()

        override fun writeCharacteristicCompat(
            ch: BluetoothGattCharacteristic,
            value: ByteArray,
            writeType: Int,
        ): Boolean {
            writeLoopers += Looper.myLooper()
            if (refuseWrites) return false
            writtenPayloads += value.copyOf()
            return true
        }

        override fun writeDescriptorCompat(
            descriptor: BluetoothGattDescriptor,
            value: ByteArray,
        ): Boolean = true

        override fun readCharacteristicCompat(ch: BluetoothGattCharacteristic): Boolean = true
        override fun setCharacteristicNotificationCompat(ch: BluetoothGattCharacteristic, enable: Boolean): Boolean = true
        override fun requestMtuCompat(mtu: Int): Boolean {
            mtuLoopers += Looper.myLooper()
            onMtuRequest?.invoke()
            return true
        }
        override fun readRemoteRssiCompat(): Boolean = true
        override fun discoverServicesCompat(): Boolean = true
        override fun requestConnectionPriorityCompat(priority: Int): Boolean = true
        override fun setPreferredPhyCompat(txPhy: Int, rxPhy: Int, phyOptions: Int) = Unit
    }

    private fun attachReadyWhoop5Link(
        client: WhoopBleClient,
        ops: GattOps,
        address: String = "AA:BB:CC:DD:EE:71",
    ): Pair<BluetoothGatt, BluetoothGattCharacteristic> {
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address)
        BluetoothGatt::class.java.getDeclaredField("mDevice").apply { isAccessible = true }.set(gatt, device)
        val cmd = BluetoothGattCharacteristic(
            SyntheticStrap.WHOOP5_CMD_CHAR,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            0,
        )
        BleTestAccess.setField(client, "gatt", gatt)
        BleTestAccess.setField(client, "gattOps", ops)
        BleTestAccess.setField(client, "cmdCharacteristic", cmd)
        BleTestAccess.setField(client, "connectedFamily", DeviceFamily.WHOOP5)
        BleTestAccess.setField(client, "familyEstablished", true)
        BleTestAccess.setField(client, "sessionStarted", true)
        BleTestAccess.setField(client, "didBond", true)
        @Suppress("UNCHECKED_CAST")
        val state = BleTestAccess.getField<MutableStateFlow<LiveState>>(client, "_state")
        state.value = state.value.copy(connected = true, bonded = true, encryptedBond = true)
        return gatt to cmd
    }

    @Test
    fun distinctPausedLooper_fifoEventOrderAndMainDrainAloneIssuesZeroWrites() {
        BleTestLoop.distinct("w3-fifo-actor").use { loop ->
            val ops = RecordingOps()
            val client = WhoopBleClient(
                RuntimeEnvironment.getApplication(),
                gattOpsFactory = { ops },
                bleLooper = loop.looper,
            )
            loop.idle()

            val (gatt, cmd) = attachReadyWhoop5Link(client, ops)
            val callback = BleTestAccess.getField<BluetoothGattCallback>(client, "gattCallback")

            // Enqueue 3 confirmed writes with distinct opcodes from Main thread.
            val frame1 = Framing.puffinCommandFrame(CommandNumber.GET_CLOCK.rawValue, 11)
            val frame2 = Framing.puffinCommandFrame(CommandNumber.GET_DATA_RANGE.rawValue, 12)
            val frame3 = Framing.puffinCommandFrame(CommandNumber.GET_EXTENDED_BATTERY_INFO.rawValue, 13)
            client.assembly.enqueueWrite(PendingWrite(frame1, withResponse = true, cmd = CommandNumber.GET_CLOCK))
            client.assembly.enqueueWrite(PendingWrite(frame2, withResponse = true, cmd = CommandNumber.GET_DATA_RANGE))
            client.assembly.enqueueWrite(PendingWrite(frame3, withResponse = true, cmd = CommandNumber.GET_EXTENDED_BATTERY_INFO))

            // Draining Main alone must never issue any BLE write.
            loop.idleMain()
            assertEquals(0, ops.writtenPayloads.size)

            // Actor drain issues #1 only (single-active ATT serialization).
            loop.idle()
            assertEquals(1, ops.writtenPayloads.size)
            assertTrue(frame1.contentEquals(ops.writtenPayloads[0]))
            assertSame(loop.looper, ops.writeLoopers[0])

            // Completing #1 advances FIFO to #2, then #3 — all strictly on loop.looper.
            callback.onCharacteristicWrite(gatt, cmd, BluetoothGatt.GATT_SUCCESS)
            loop.idle()
            assertEquals(2, ops.writtenPayloads.size)
            assertTrue(frame2.contentEquals(ops.writtenPayloads[1]))
            assertSame(loop.looper, ops.writeLoopers[1])

            callback.onCharacteristicWrite(gatt, cmd, BluetoothGatt.GATT_SUCCESS)
            loop.idle()
            assertEquals(3, ops.writtenPayloads.size)
            assertTrue(frame3.contentEquals(ops.writtenPayloads[2]))
            assertSame(loop.looper, ops.writeLoopers[2])

            client.shutdown()
            loop.drainActorThenMain()
        }
    }

    @Test
    fun distinctPausedLooper_exactTimerCancellationAtDeadlineMinusOneMsProducesZeroWrite() {
        BleTestLoop.distinct("w3-timer-cancel-actor").use { loop ->
            val ops = RecordingOps(refuseWrites = true)
            val client = WhoopBleClient(
                RuntimeEnvironment.getApplication(),
                gattOpsFactory = { ops },
                bleLooper = loop.looper,
            )
            loop.idle()

            // 1. Schedule a BUSY retry (12 ms), retire at deadline - 1 ms (11 ms), advance 1 ms -> zero retry write.
            val (gatt, _) = attachReadyWhoop5Link(client, ops)
            val callback = BleTestAccess.getField<BluetoothGattCallback>(client, "gattCallback")
            client.assembly.enqueueWrite(PendingWrite(Framing.puffinCommandFrame(63, 1), true, CommandNumber.GET_CLOCK))
            loop.idle()
            assertEquals("Initial BUSY attempt ran once", 1, ops.writeLoopers.size)

            // Allow writes if anything were to fire, advance to deadline - 1 ms, then retire link.
            ops.refuseWrites = false
            loop.idleFor(Duration.ofMillis(11))
            assertEquals("Must not fire at deadline - 1 ms", 1, ops.writeLoopers.size)

            callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
            loop.idle()

            // Advance 1 ms across exact 12 ms boundary and past 30 s BUSY window -> zero retry write!
            loop.idleFor(Duration.ofMillis(1))
            assertEquals("Retired retry must produce zero write at exact deadline", 1, ops.writeLoopers.size)
            loop.idleFor(Duration.ofSeconds(30))
            assertEquals("Retired retry must never fire later", 1, ops.writeLoopers.size)

            // 2. Schedule MTU_SETTLE_MS (1500 ms), retire at deadline - 1 ms (1499 ms), advance 1 ms -> zero MTU write.
            val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:72")
            client.assembly.connectToDevice(device, autoConnect = false, alreadyAuthorised = true)
            loop.idle()
            val gatt2 = BleTestAccess.getField<BluetoothGatt>(client, "gatt")
            callback.onConnectionStateChange(gatt2, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
            loop.idle()
            assertEquals(0, ops.mtuLoopers.size)

            loop.idleFor(Duration.ofMillis(GattQueue.MTU_SETTLE_MS - 1))
            assertEquals("MTU settle must not fire at deadline - 1 ms", 0, ops.mtuLoopers.size)

            callback.onConnectionStateChange(gatt2, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
            loop.idle()

            loop.idleFor(Duration.ofMillis(1))
            assertEquals("Retired MTU settle timer must produce zero MTU request at deadline", 0, ops.mtuLoopers.size)

            client.shutdown()
            loop.drainActorThenMain()
        }
    }

    @Test
    fun distinctPausedLooper_staleGattCallbacksStaleIoReceiptAndSingleRetirementPerGeneration() {
        BleTestLoop.distinct("w3-stale-retire-actor").use { loop ->
            val ops = RecordingOps()
            val client = WhoopBleClient(
                RuntimeEnvironment.getApplication(),
                deviceId = "whoop-initial",
                gattOpsFactory = { ops },
                bleLooper = loop.looper,
            )
            loop.idle()

            val device1 = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:73")
            val device2 = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:74")
            val callback = BleTestAccess.getField<BluetoothGattCallback>(client, "gattCallback")

            // Open generation 1 and reach STATE_CONNECTED.
            client.assembly.connectToDevice(device1, autoConnect = false, alreadyAuthorised = true)
            loop.idle()
            val gatt1 = BleTestAccess.getField<BluetoothGatt>(client, "gatt")
            callback.onConnectionStateChange(gatt1, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
            loop.idle()
            val gen1 = BleTestAccess.getField<Int>(client, "connectGeneration")

            // Launch an IO receipt (adoptSourceIdentity) for gatt1 held behind an explicit barrier.
            val releaseIoReceipt = CompletableDeferred<Unit>()
            val ioJob = client.assembly.adoptSourceIdentity(gatt1) {
                releaseIoReceipt.await()
                listOf(
                    PairedDeviceRow(
                        id = "whoop-stale-gen1",
                        brand = "WHOOP",
                        model = "WHOOP 5.0 / MG",
                        nickname = "Stale Gen 1",
                        peripheralId = device1.address,
                        sourceKind = "ble_whoop",
                        capabilities = "hr,hrv,sleep",
                        status = "active",
                        addedAt = 0L,
                        lastSeenAt = 0L,
                    ),
                )
            }

            // Retire generation 1 via DISCONNECTED, then deliver a duplicate timeout/DISCONNECTED for gatt1:
            // exactly one retirement transition must be recorded for generation 1.
            val ledgerBeforeRetire = client.linkLedger().size
            callback.onConnectionStateChange(gatt1, BluetoothGatt.GATT_FAILURE, BluetoothProfile.STATE_DISCONNECTED)
            loop.idle()
            val ledgerAfterFirstRetire = client.linkLedger().size
            assertTrue("First retirement transitions the link", ledgerAfterFirstRetire > ledgerBeforeRetire)

            // Duplicate stale timeout + duplicate DISCONNECTED on already-retired gatt1 must NOT double-retire.
            client.assembly.onOperationTimeout(gatt1, gen1)
            callback.onConnectionStateChange(gatt1, BluetoothGatt.GATT_FAILURE, BluetoothProfile.STATE_DISCONNECTED)
            loop.idle()
            assertEquals("Exactly one retirement per generation", ledgerAfterFirstRetire, client.linkLedger().size)

            // Replace with generation 2 on gatt2.
            client.assembly.connectToDevice(device2, autoConnect = false, alreadyAuthorised = true)
            loop.idle()
            val gatt2 = BleTestAccess.getField<BluetoothGatt>(client, "gatt")
            assertNotSame(gatt1, gatt2)
            callback.onConnectionStateChange(gatt2, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
            loop.idle()
            assertTrue(client.state.value.connected)
            val ledgerOnGen2 = client.linkLedger().size

            // Deliver stale GATT callbacks from gatt1 (disconnect, MTU, RSSI, legacy characteristic notify).
            callback.onConnectionStateChange(gatt1, BluetoothGatt.GATT_FAILURE, BluetoothProfile.STATE_DISCONNECTED)
            callback.onMtuChanged(gatt1, 247, BluetoothGatt.GATT_SUCCESS)
            callback.onReadRemoteRssi(gatt1, -55, BluetoothGatt.GATT_SUCCESS)
            val hrChar = BluetoothGattCharacteristic(SyntheticStrap.HR_MEASUREMENT_CHAR, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
            callback.onCharacteristicChanged(gatt1, hrChar, byteArrayOf(0x00, 77))

            // Release the held IO receipt from gatt1 after replacement and wait for IO coroutine to post to actor.
            releaseIoReceipt.complete(Unit)
            val waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
            while (!ioJob.isCompleted && System.nanoTime() < waitDeadline) {
                Thread.sleep(5)
            }
            assertTrue(ioJob.isCompleted)

            loop.drainActorThenMain()

            // Verify zero mutation of generation 2 link or active owner.
            assertSame("Replacement GATT handle must remain active", gatt2, BleTestAccess.getField<BluetoothGatt>(client, "gatt"))
            assertTrue("Replacement link must stay connected", client.state.value.connected)
            assertEquals("Stale callbacks must not append link transitions", ledgerOnGen2, client.linkLedger().size)
            assertEquals("Stale HR notification must not reach the live heart rate", null, client.keptHeart())
            assertEquals("Stale IO receipt must not overwrite active deviceId", "whoop-initial", BleTestAccess.getField<String>(client, "deviceId"))
            assertEquals("Stale IO receipt must not overwrite registryLinkOwner", null, client.assembly.projection.registryLinkOwner)

            client.shutdown()
            loop.drainActorThenMain()
        }
    }

    @Test
    fun mainThreadRemainsResponsiveDuringBlockedIoStartupWithZeroDeadlockAndNoMonitorAcrossGattOps() {
        BleTestLoop.distinct("w3-responsive-actor").use { loop ->
            val startupEntered = CountDownLatch(1)
            val releaseStartup = CountDownLatch(1)
            val mainRan = AtomicBoolean(false)
            val mtuMonitorHeld = AtomicBoolean(true)

            lateinit var client: WhoopBleClient
            val ops = RecordingOps(onMtuRequest = {
                // Verify GattOperationQueue's MtuCallbackHandler does NOT hold its monitor across RealGattOps!
                val cbHandler = client.assembly.operations.callbackHandler
                mtuMonitorHeld.set(Thread.holdsLock(cbHandler))
            })
            client = WhoopBleClient(
                RuntimeEnvironment.getApplication(),
                gattOpsFactory = { ops },
                bleLooper = loop.looper,
            )
            loop.idle()

            // Simulate blocked native/IO startup running on a background worker thread.
            val blockedStartup = Thread({
                startupEntered.countDown()
                releaseStartup.await(5, TimeUnit.SECONDS)
            }, "simulated-native-startup")
            blockedStartup.start()
            assertTrue(startupEntered.await(2, TimeUnit.SECONDS))

            try {
                // While native/IO startup is blocked, Main thread stays responsive AND BLE actor runs commands.
                Handler(Looper.getMainLooper()).post { mainRan.set(true) }
                loop.idleMain()
                assertTrue("Main thread must stay responsive while IO/native startup is blocked", mainRan.get())

                val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:75")
                val callback = BleTestAccess.getField<BluetoothGattCallback>(client, "gattCallback")
                client.assembly.connectToDevice(device, autoConnect = false, alreadyAuthorised = true)
                loop.idle()
                val gatt = BleTestAccess.getField<BluetoothGatt>(client, "gatt")
                callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
                loop.idle()
                loop.idleFor(Duration.ofMillis(GattQueue.MTU_SETTLE_MS))

                assertEquals("MTU request executed on BLE actor while IO startup blocked", 1, ops.mtuLoopers.size)
                assertSame(loop.looper, ops.mtuLoopers[0])
                assertFalse("No JVM monitor may be held across requestMtuCompat", mtuMonitorHeld.get())
            } finally {
                releaseStartup.countDown()
                blockedStartup.join(2_000)
                client.shutdown()
                loop.drainActorThenMain()
            }
        }
    }

    @Test
    fun productionHandlerThreadPersistsAcrossRepeatedServiceCyclesAndDisposesCleanly() {
        val host = RuntimeEnvironment.getApplication()
        val resources = listOf(
            "build/intermediates/processed_res/fullDebug/processFullDebugResources/out/resources-fullDebug.ap_",
            "build/intermediates/processed_res/demoDebug/processDemoDebugResources/out/resources-demoDebug.ap_",
        ).map { java.io.File(it) }.firstOrNull { it.isFile } ?: java.io.File("build/intermediates/processed_res/demoDebug/processDemoDebugResources/out/resources-demoDebug.ap_")
        if (resources.isFile) {
            android.content.res.AssetManager::class.java.getMethod("addAssetPath", String::class.java)
                .invoke(host.assets, resources.absolutePath)
        }
        val app = Instrumentation.newApplication(NoopApplication::class.java, host) as NoopApplication
        val shadow = Shadows.shadowOf(host)
        shadow.grantPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        Shadows.shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        val address = "AA:BB:CC:DD:EE:76"
        NoopPrefs.setLastDevice(app, address, WhoopModel.WHOOP5_MG)
        NoopPrefs.setBackgroundConnection(app, true)
        app.startupIdentity.commitWarmResolution(app.startupIdentity.captureGeneration(), "whoop-w3", true, address)

        try {
            val looper = app.bleExecutionLooper()
            val thread = app.bleExecutionThreadOrNull()
            assertNotNull("Production NoopApplication must own a HandlerThread", thread)
            assertNotSame(Looper.getMainLooper(), looper)
            assertEquals("goose-ble-gatt", thread!!.name)
            assertTrue(thread.isAlive)

            // Touch app.ble so it binds to the production goose-ble-gatt looper.
            val client = app.ble
            assertSame(looper, client.assembly.handler.looper)

            // Repeated WhoopConnectionService start/stop cycles must keep the EXACT same single
            // HandlerThread("goose-ble-gatt") alive across every onDestroy().
            repeat(3) {
                val controller = Robolectric.buildService(WhoopConnectionService::class.java)
                val service = controller.get()
                ReflectionHelpers.setField(service, "mApplication", app)
                controller.create()
                service.onStartCommand(Intent(app, WhoopConnectionService::class.java), 0, it + 1)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                controller.destroy()

                assertSame("HandlerThread must persist as the same instance across FGS cycles", thread, app.bleExecutionThreadOrNull())
                assertTrue("HandlerThread must remain alive after WhoopConnectionService.onDestroy()", thread.isAlive)
                assertFalse("WhoopConnectionService.onDestroy() must NOT dispose WhoopBleClient", client.assembly.disposed)
            }

            // Enqueue a pending ACK write that has not been sent yet so disposal must complete it cleanly.
            val pendingAck = CompletableDeferred<AckDisposition>()
            client.assembly.commands.writeQueue.add(
                PendingWrite(byteArrayOf(1, 2, 3), withResponse = true, cmd = CommandNumber.HISTORICAL_DATA_RESULT).apply {
                    ackResult = pendingAck
                },
            )

            // Attempting explicit owner disposal on Android Main must fail fast (never join actor on Main).
            try {
                app.disposeBleExecutionOwner()
                fail("disposeBleExecutionOwner must reject execution on Android Main")
            } catch (expected: IllegalStateException) {
                assertTrue(expected.message.orEmpty().contains("Main"))
            }

            // Explicit owner disposal off Main and off actor quits cleanly with zero pending sends/receipts left behind.
            val disposeError = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val disposer = Thread({
                try {
                    app.disposeBleExecutionOwner(timeoutMs = 3_000L)
                } catch (t: Throwable) {
                    disposeError.set(t)
                }
            }, "w3-owner-disposer")
            disposer.start()
            disposer.join(4_000L)
            assertEquals("Owner disposal must succeed without error", null, disposeError.get())

            assertFalse("Owned goose-ble-gatt thread must stop cleanly on explicit owner disposal", thread.isAlive)
            assertTrue("Client must be marked disposed", client.assembly.disposed)
            assertTrue("Pending ACK admission must be completed on disposal", pendingAck.isCompleted)
            assertEquals(AckDisposition.REFUSED_STALE_ATTEMPT, pendingAck.getCompleted())
            assertTrue("Write queue must be empty after disposal", client.assembly.commands.writeQueue.isEmpty())
            assertFalse("Post-disposal send() must be rejected", client.send(CommandNumber.GET_CLOCK, byteArrayOf()))
        } finally {
            // Ensure cleanup even on assertion failure.
            if (app.bleExecutionThreadOrNull()?.isAlive == true) {
                val cleanup = Thread { runCatching { app.disposeBleExecutionOwner(2_000L) } }
                cleanup.start()
                cleanup.join(3_000L)
            }
        }
    }

    @Test
    fun borrowedTestLooperIsNeverQuitByClientShutdown() {
        BleTestLoop.distinct("w3-borrowed-looper").use { loop ->
            val client = WhoopBleClient(
                RuntimeEnvironment.getApplication(),
                bleLooper = loop.looper,
            )
            loop.idle()

            client.shutdown()
            loop.drainActorThenMain()

            assertTrue("Borrowed test looper thread must remain alive after client.shutdown()", loop.looper.thread.isAlive)
            assertTrue("Client must refuse new sends after shutdown", client.assembly.disposed)
            assertFalse(client.send(CommandNumber.GET_CLOCK, byteArrayOf()))

            // Prove borrowed looper still accepts and executes tasks after client.shutdown().
            val stillWorks = AtomicInteger(0)
            loop.handler.post { stillWorks.incrementAndGet() }
            loop.idle()
            assertEquals(1, stillWorks.get())
        }
    }

    @Test
    fun distinctPausedLooper_uiScanConnectAndGateEntryPointsMarshalToActorWithoutMutatingOnMain() {
        BleTestLoop.distinct("w3-h1-ui-ingress").use { loop ->
            val app = RuntimeEnvironment.getApplication()
            Shadows.shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
            Shadows.shadowOf(app.packageManager).setSystemFeature(android.content.pm.PackageManager.FEATURE_BLUETOOTH_LE, true)
            Shadows.shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)

            val ops = RecordingOps()
            // This isolated actor uses a plain Application, with no process writer of its own.
            val admission = ProcessWriterAdmission()
            val client = WhoopBleClient(
                app,
                gattOpsFactory = { ops },
                bleLooper = loop.looper,
                writerAdmission = admission,
            )
            loop.idle()

            runBlocking { admission.enterSampleMode(java.time.LocalDate.of(2026, 1, 1)) }
            client.connect(WhoopModel.WHOOP5_MG)
            client.scanForWhoops(WhoopModel.WHOOP5_MG)
            loop.idle()
            assertFalse(client.state.value.scanning)
            assertFalse(client.assembly.probes.scanningForList)
            assertTrue(client.assembly.link.scanCleanup.isEmpty())
            runBlocking { admission.exitSampleMode() }

            // 1. connect() + scanForWhoops() + stopWhoopScan() + stopScan() called from Main must NOT mutate
            //    unsynchronized scanCleanup/heardStraps/scanning fields on Main.
            client.connect(WhoopModel.WHOOP5_MG)
            loop.idleMain()
            assertFalse("connect() must not flip scanning on Main before actor runs", client.state.value.scanning)
            assertTrue("scanCleanup must not mutate on Main", client.assembly.link.scanCleanup.isEmpty())

            loop.idle()
            assertTrue("connect() starts scan on actor looper", client.state.value.scanning)
            assertNotNull("actor installed the scan callback", client.assembly.link.activeScan)

            client.scanForWhoops(WhoopModel.WHOOP5_MG)
            loop.idleMain()
            assertFalse("scanForWhoops() must not flip scanningForList on Main", client.assembly.probes.scanningForList)
            loop.idle()
            assertTrue("scanForWhoops() activates scanningForList on actor looper", client.assembly.probes.scanningForList)

            client.stopWhoopScan()
            loop.idleMain()
            assertTrue("stopWhoopScan() must not clear scanningForList on Main", client.assembly.probes.scanningForList)
            loop.idle()
            assertFalse("stopWhoopScan() clears scanningForList on actor looper", client.assembly.probes.scanningForList)
            assertFalse("stopWhoopScan() stops scanning on actor looper", client.state.value.scanning)

            // 2. Device-config & sharing gates (setEcgRawDataGate, setBroadcastHr) marshal to actor before mutating
            //    ecgGateReport / broadcastHrGateReport / writing GATT.
            attachReadyWhoop5Link(client, ops, address = "AA:BB:CC:DD:EE:78")
            client.assembly.commands.mgConfigSnapshotStore = MgConfigSnapshotStore(MgConfigSnapshotStore.InMemoryBacking())
            client.assembly.commands.mgConfigSnapshotStore.recordBaseline(
                client.assembly.mgGateDeviceId(),
                listOf(
                    MgConfigSnapshotStore.Entry(
                        key = com.noop.protocol.DeviceConfigWriteGate.ECG_RAW_DATA_KEY,
                        sourceOpcode = CommandNumber.GET_DEVICE_CONFIG_VALUE.rawValue,
                        valueHex = "30",
                    ),
                ),
            )
            client.assembly.diagnostics.disModelNumber = com.noop.protocol.Whoop5Variant.MODEL_NUMBER_MG
            val exp = PuffinExperiment.from(app)
            exp.ecgRawData = true
            exp.broadcastHr = true
            NoopPrefs.setStrapSettingWritesEnabled(app, true)
            try {
                client.setEcgRawDataGate(true)
                loop.idleMain()
                assertEquals("setEcgRawDataGate must not mutate ecgGateReport on Main", null, client.assembly.probes.ecgGateReport)
                assertEquals("setEcgRawDataGate must not issue GATT write on Main", 0, ops.writtenPayloads.size)

                loop.idle()
                assertNotNull("setEcgRawDataGate sets ecgGateReport on actor", client.assembly.probes.ecgGateReport)
                assertEquals("setEcgRawDataGate writes on actor", 1, ops.writtenPayloads.size)
                assertSame(loop.looper, ops.writeLoopers[0])

                // While ECG gate verification is in flight, setBroadcastHr called from Main must defer on actor (nothing is noted or sent on Main).
                client.setBroadcastHr(true)
                loop.idleMain()
                assertFalse("setBroadcastHr must not note the wish on Main", client.assembly.strapSetting(StrapSetting.BROADCAST).isOwed)
                loop.idle()
                assertEquals(
                    "setBroadcastHr keeps the wish on actor",
                    StrapSettingState(wish = true), client.assembly.strapSetting(StrapSetting.BROADCAST),
                )
                assertEquals("and it waits for the ECG check", 1, ops.writtenPayloads.size)
            } finally {
                NoopPrefs.setStrapSettingWritesEnabled(app, false)
                exp.ecgRawData = false
                exp.broadcastHr = false
                client.shutdown()
                loop.drainActorThenMain()
            }
        }
    }

    @Test
    fun distinctPausedLooper_claspEcgAndImuUiEntryPointsMarshalToActorWithoutMutatingOnMain() {
        BleTestLoop.distinct("w3-h1-capture-ingress").use { loop ->
            val app = RuntimeEnvironment.getApplication()
            val ops = RecordingOps()
            val client = WhoopBleClient(
                app,
                gattOpsFactory = { ops },
                bleLooper = loop.looper,
            )
            loop.idle()

            // Verify ClaspEcgController.recoverOnOpen / stop and ImuSessionController.start / stop / marker
            // invoked from Android Main never mutate state synchronously on Main and execute strictly on loop.looper.
            client.assembly.probes.ecgCaptureStopLatch.onStopRequested(client.assembly.deviceId, 1)
            client.claspEcg.recoverOnOpen()
            loop.idleMain()
            assertEquals(
                "recoverOnOpen() must not mutate ClaspEcgController state on Main",
                com.noop.mgcore.CapturePhase.Idle,
                client.claspEcg.state.value.phase,
            )
            loop.idle()
            assertEquals(
                "recoverOnOpen() reflects StopPending on actor looper",
                com.noop.mgcore.CapturePhase.StopPending,
                client.claspEcg.state.value.phase,
            )

            // ImuSessionController.start(30) called from Main with link unready must not publish failure note on Main.
            client.imuSession.start(30)
            loop.idleMain()
            assertEquals("imuSession.start() must not mutate display note on Main", null, client.imuSession.state.value.note)
            loop.idle()
            assertEquals("Capture unavailable on this link", client.imuSession.state.value.note)

            // ImuSessionController.marker() and stop() called from Main must post cleanly to actor with zero Main mutation.
            client.imuSession.marker(com.noop.mgcore.Manoeuvre.MARK)
            client.imuSession.stop("user-stop")
            client.claspEcg.stop()
            loop.drainActorThenMain()

            client.shutdown()
            loop.drainActorThenMain()
        }
    }

    @Test
    fun distinctPausedLooper_offActorRenameArmSendRefusedWhileActorRenameStrapSucceeds() {
        BleTestLoop.distinct("w3-m1-rename-arm").use { loop ->
            val app = RuntimeEnvironment.getApplication()
            val ops = RecordingOps()
            val client = WhoopBleClient(
                app,
                gattOpsFactory = { ops },
                bleLooper = loop.looper,
            )
            loop.idle()

            attachReadyWhoop5Link(client, ops, address = "AA:BB:CC:DD:EE:79")
            client.assembly.commands.mgConfigSnapshotStore = MgConfigSnapshotStore(MgConfigSnapshotStore.InMemoryBacking())
            client.assembly.commands.mgConfigSnapshotStore.recordBaseline(
                client.assembly.mgGateDeviceId(),
                listOf(
                    MgConfigSnapshotStore.Entry(
                        key = ADVERTISING_NAME_SNAPSHOT_KEY,
                        sourceOpcode = CommandNumber.GET_ADVERTISING_NAME.rawValue,
                        valueHex = "57484f4f50",
                    ),
                ),
            )
            NoopPrefs.setStrapSettingWritesEnabled(app, true)
            val testCentre = com.noop.testcentre.TestCentre.from(app)
            testCentre.activate(com.noop.testcentre.TestDomain.CONNECTION)
            try {
                // Seed a valid armed rename gate on the actor, then attempt a direct off-actor send(SET_ADVERTISING_NAME_5MG)
                // from Main: M1 fix must refuse it fail-closed without mutating queuedRenameArmToken or issuing a write.
                loop.handler.post { client.assembly.probes.advertisingNameWriteArmed = true }
                loop.idle()
                val armedGateBefore = client.assembly.currentWriteArmingGate()
                assertTrue(armedGateBefore is WriteArmingGate.Armed)

                val payload = byteArrayOf(0, 0) + "OffActor".toByteArray() + byteArrayOf(0)
                val offActorAccepted = client.send(CommandNumber.SET_ADVERTISING_NAME_5MG, payload, withResponse = true)
                assertFalse("Off-actor send(SET_ADVERTISING_NAME_5MG) must be refused", offActorAccepted)
                assertEquals("Off-actor send must not claim queuedRenameArmToken", null, client.assembly.probes.queuedRenameArmToken)
                assertEquals(0, ops.writtenPayloads.size)

                // Disarm before testing legitimate renameStrap() from Main, which marshals onto loop.looper.
                loop.handler.post { client.assembly.disarmWriteGate() }
                loop.idle()

                client.renameStrap("GooseBand")
                loop.idleMain()
                assertEquals("renameStrap() must not arm or write on Main", 0, ops.writtenPayloads.size)
                assertEquals(WriteArmingGate.Disarmed, client.assembly.currentWriteArmingGate())

                loop.idle()
                assertEquals("renameStrap() must claim arm and write on actor looper", 1, ops.writtenPayloads.size)
                assertSame(loop.looper, ops.writeLoopers[0])
            } finally {
                testCentre.deactivate(com.noop.testcentre.TestDomain.CONNECTION)
                NoopPrefs.setStrapSettingWritesEnabled(app, false)
                client.shutdown()
                loop.drainActorThenMain()
            }
        }
    }
}
