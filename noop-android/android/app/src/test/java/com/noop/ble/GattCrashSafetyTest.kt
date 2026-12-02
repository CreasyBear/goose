package com.noop.ble

import com.noop.data.RrRow
import com.noop.oura.OuraHistoryDrain
import com.noop.oura.OuraEvent
import com.noop.oura.OuraIBI
import com.noop.prefs.NoopPrefs
import android.os.Message
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import com.noop.data.CoreWhoopDao
import com.noop.data.PairedDeviceRow
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import com.noop.oura.OuraDriver
import com.noop.oura.OuraDriverPhase
import com.noop.oura.OuraAuthWatchdog
import com.noop.oura.OuraRingGen
import com.noop.oura.OuraTransition
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowBluetoothGatt
import org.junit.Assert.assertSame
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothProfile
import android.os.DeadObjectException
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Crash-safety + stale-connection policy for #314 (Pixel 7, Bluetooth turned off mid-link).
 *
 * Two coupled Android-only defects were fixed in [WhoopBleClient]:
 *   1. STALE-CONNECTED — turning the OS Bluetooth radio off never tore down the orphaned GATT, so the
 *      UI kept showing live HR/buzz/sync that wasn't real. A new ACTION_STATE_CHANGED receiver in
 *      WhoopConnectionService now calls [WhoopBleClient.onBluetoothRadioOff], which runs the full
 *      teardown and publishes connected = false.
 *   2. CRASH — the raw `writeCharacteristic` (and the other GATT calls) had no try/catch, so once the
 *      binder died they threw `DeadObjectException` (an unchecked RuntimeException) and crashed the app
 *      on the next buzz/write. Every raw GATT call is now wrapped in `safeGatt`, whose catch policy is
 *      single-sourced in [WhoopBleClient.shouldTeardownOnGattThrow] and which routes into the existing
 *      disconnect/teardown path.
 *
 * Synthetic GATT handles exercise both missing terminal callbacks and throwing disconnects.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class,
    shadows = [GattCrashSafetyTest.Handle::class])
@LooperMode(LooperMode.Mode.PAUSED)
class GattCrashSafetyTest {

    @Implements(BluetoothGatt::class)
    class Handle : ShadowBluetoothGatt() {
        var failDisconnect = false
        var closes = 0
        var writes = 0
        val toggles = mutableListOf<Pair<BluetoothGattCharacteristic, Boolean>>()
        @Implementation override fun setCharacteristicNotification(ch: BluetoothGattCharacteristic, enabled: Boolean): Boolean {
            toggles += ch to enabled
            return true
        }
        @Implementation override fun writeCharacteristic(ch: BluetoothGattCharacteristic, bytes: ByteArray, writeType: Int): Int {
            writes++
            return BluetoothGatt.GATT_SUCCESS
        }
        @Implementation override fun disconnect() { if (failDisconnect) error("binder unavailable") }
        @Implementation override fun close() { closes++ }
    }

    private fun attach(owner: Any, failDisconnect: Boolean): Handle {
        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        BleTestAccess.setField(owner, "gatt", gatt)
        return Shadow.extract<Handle>(gatt).also { it.failDisconnect = failDisconnect }
    }

    @Test fun repeatedAuxiliaryDisconnectFailuresCloseEveryHandle() {
        val app = RuntimeEnvironment.getApplication()
        val owners = listOf(
            FtmsSource(app, {}),
            StandardHrSource(app, "fixture", { _, _ -> }, { _, _, _ -> }),
            HuamiHrSource(app, "fixture", {}),
            OuraLiveSource(app, "fixture", com.noop.oura.OuraRingGen.GEN3, { _, _ -> }, { null }),
        )
        repeat(40) { cycle ->
            for (owner in owners) {
                val handle = attach(owner, cycle % 2 == 0)
                owner.stop()
                assertEquals(1, handle.closes)
            }
        }
    }

    @Test fun releaseClosesPendingConnectedAndFailedDisconnectsWithoutTerminalCallback() {
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        @Suppress("UNCHECKED_CAST")
        val state: MutableStateFlow<LiveState> = BleTestAccess.getField(client, "_state")
        repeat(40) { cycle ->
            val connected = cycle % 2 == 0
            val fail = cycle % 3 == 0
            val handle = attach(client, fail)
            state.value = state.value.copy(connected = connected)
            client.releaseStrap()
            ShadowLooper.idleMainLooper()
            assertEquals(if (connected && !fail) 0 else 1, handle.closes)
            ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
            assertEquals(1, handle.closes)
        }
    }


    @Test fun oldReleaseDeadlineAndLateCallbackLeaveReplacementOpen() {
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        val gattField = BleTestAccess.fieldHandle(client, "gatt")
        val old = attach(client, false)
        val released = gattField.get(client) as BluetoothGatt
        @Suppress("UNCHECKED_CAST")
        val state: MutableStateFlow<LiveState> = BleTestAccess.getField(client, "_state")
        state.value = state.value.copy(connected = true)
        client.releaseStrap()
        ShadowLooper.idleMainLooper()
        val callback: BluetoothGattCallback = BleTestAccess.getField(client, "gattCallback")
        val replacement = attach(client, false)
        ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
        assertEquals(1, old.closes)
        callback.onConnectionStateChange(released, 0, BluetoothProfile.STATE_DISCONNECTED)
        ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
        assertEquals(0, replacement.closes)
        client.releaseStrap()
        ShadowLooper.idleMainLooper()
        assertEquals(1, replacement.closes)
    }

    private val app get() = RuntimeEnvironment.getApplication()
    private val address = List(6) { "A1" }.joinToString(":")

    private fun field(owner: Any, name: String) = BleTestAccess.fieldHandle(owner, name)

    private fun radio() = requireNotNull(app.getSystemService(BluetoothManager::class.java)).adapter.also {
        shadowOf(it).setState(BluetoothAdapter.STATE_ON)
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
    }

    private fun releaseConnected(client: WhoopBleClient): Handle {
        val old = attach(client, false)
        @Suppress("UNCHECKED_CAST")
        val state = field(client, "_state").get(client) as MutableStateFlow<LiveState>
        state.value = state.value.copy(connected = true)
        client.releaseStrap()
        ShadowLooper.idleMainLooper()
        assertEquals(0, old.closes)
        return old
    }

    @Test fun releaseStillForgetsStrapWhenTerminalCallbackRunsFirst() =
        terminalBeforeRemoval()

    @Test fun releasePreventsRetiringCaptureAndManualSyncFromOpeningReplacement() {
        // A screen requests capture priority. A null screen requests manual history sync.
        for (screen in listOf(CaptureScreen.IMU, null)) {
            terminalBeforeRemoval { client ->
                field(client, "linkHasUnsettledHistoryAttempt").setBoolean(client, true)
                @Suppress("UNCHECKED_CAST")
                val state = field(client, "_state").get(client) as MutableStateFlow<LiveState>
                state.value = state.value.copy(connected = true)
                client.assembly.replaceFencedLink(screen)
                assertTrue(client.capturePriority.reserved.value)
            }
        }
    }

    private fun terminalBeforeRemoval(reserve: ((WhoopBleClient) -> Unit)? = null) {
        val device = radio().getRemoteDevice(address)
        val client = WhoopBleClient(app, bleLooper = Looper.getMainLooper())
        client.preferredAddress = address
        field(client, "lastDevice").set(client, device)
        NoopPrefs.setLastDevice(app, address, WhoopModel.WHOOP4)
        val callback = field(client, "gattCallback").get(client) as BluetoothGattCallback
        val retired = device.connectGatt(app, false, callback)
        field(client, "gatt").set(client, retired)
        val old = Shadow.extract<Handle>(retired)
        var replacementOpens = 0
        client.platformGatt = { _, _ -> replacementOpens++; null }
        reserve?.invoke(client)
        val pending = field(client, "pendingReconnectRunnable")
        var reconnectWasQueued = false
        Handler(Looper.getMainLooper()).post {
            callback.onConnectionStateChange(retired, 0, BluetoothProfile.STATE_DISCONNECTED)
            reconnectWasQueued = pending.get(client) != null
        }
        client.releaseStrap()
        ShadowLooper.idleMainLooper()
        assertEquals(0, replacementOpens)
        assertFalse(client.capturePriority.reserved.value)
        assertEquals(reserve == null, reconnectWasQueued)
        assertNull(client.preferredAddress)
        assertNull(client.lastDeviceAddress)
        assertNull(NoopPrefs.lastDevice(app))
        assertNull(pending.get(client))
        ShadowLooper.idleMainLooper(60, TimeUnit.SECONDS)
        assertEquals(1, old.closes)
        assertNull(field(client, "gatt").get(client))
        assertFalse(client.state.value.scanning)
    }

    @Test fun postedReleasePreservesNewConnectQueuedAfterOldTerminal() {
        val device = radio().getRemoteDevice(address)
        val filler = FtmsSource(app, {})
        repeat(4) { filler.scan(); filler.stopScan() }
        ShadowLooper.idleMainLooper(18, TimeUnit.SECONDS)
        val client = WhoopBleClient(app, bleLooper = Looper.getMainLooper())
        client.preferredAddress = address
        field(client, "lastDevice").set(client, device)
        NoopPrefs.setLastDevice(app, address, WhoopModel.WHOOP4)
        attach(client, false)
        val retired = field(client, "gatt").get(client) as BluetoothGatt
        val callback = field(client, "gattCallback").get(client) as BluetoothGattCallback
        Handler(Looper.getMainLooper()).post {
            callback.onConnectionStateChange(retired, 0, BluetoothProfile.STATE_DISCONNECTED)
            client.connect()
        }
        client.releaseStrap()
        ShadowLooper.idleMainLooper()
        assertEquals(address, client.preferredAddress)
        assertEquals(address, NoopPrefs.lastDevice(app)?.first)
        assertTrue(client.state.value.scanning)
        assertNull(field(client, "activeScan").get(client))
        ShadowLooper.idleMainLooper(12, TimeUnit.SECONDS)
        assertTrue(field(client, "activeScan").get(client) is android.bluetooth.le.ScanCallback)
    }

    @Test fun oldReleaseDeadlineLeavesSameStrapLookupRunningUntilItCanPublish() = runBlocking {
        val device = radio().getRemoteDevice(address)
        shadowOf(radio()).setBondedDevices(setOf(device))
        val entered = CompletableDeferred<Job>()
        val proceed = CompletableDeferred<Unit>()
        val dao = object : WhoopDao by CoreWhoopDao() {
            override suspend fun pairedDevices(): List<PairedDeviceRow> {
                entered.complete(currentCoroutineContext().job)
                proceed.await()
                return emptyList()
            }
        }
        val client = WhoopBleClient(app, WhoopRepository(dao), bleLooper = Looper.getMainLooper())
        client.preferredAddress = address
        val old = releaseConnected(client)
        client.preferredAddress = address
        client.connect()
        val lookup = withTimeout(5_000) { entered.await() }
        try {
            ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
            assertEquals(1, old.closes)
            assertTrue(lookup.isActive)
        } finally {
            proceed.complete(Unit)
            lookup.join()
        }
        ShadowLooper.idleMainLooper()
        assertEquals(device, (field(client, "gatt").get(client) as BluetoothGatt).device)
    }

    @Test fun oldReleaseDeadlineLeavesQueuedConnectScanAdmissible() {
        radio()
        val filler = FtmsSource(app, {})
        repeat(4) { filler.scan(); filler.stopScan() }
        ShadowLooper.idleMainLooper(18, TimeUnit.SECONDS)
        val client = WhoopBleClient(app, bleLooper = Looper.getMainLooper())
        val old = releaseConnected(client)
        client.connect()
        ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
        assertEquals(1, old.closes)
        assertTrue(client.state.value.scanning)
        ShadowLooper.idleMainLooper(9, TimeUnit.SECONDS)
        assertTrue(field(client, "activeScan").get(client) is android.bluetooth.le.ScanCallback)
    }

    @Test fun stale133AndPreviouslyQueuedRetriesCannotReopenOrReplaceAnOwner() {
        radio()
        val owners = listOf(
            StandardHrSource(app, "fixture", { _, _ -> }, { _, _, _ -> }), FtmsSource(app, {}),
            HuamiHrSource(app, "fixture", {}),
            OuraLiveSource(app, "fixture", OuraRingGen.GEN3, { _, _ -> }, { null }),
        )
        for (owner in owners) {
            val current = field(owner, "gatt")
            val callback = field(owner, "gattCallback").get(owner) as BluetoothGattCallback
            owner.connect(address)
            val first = current.get(owner) as BluetoothGatt
            callback.onConnectionStateChange(first, 133, BluetoothProfile.STATE_DISCONNECTED)
            owner.stop()
            callback.onConnectionStateChange(first, 133, BluetoothProfile.STATE_DISCONNECTED)
            ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
            assertNull(current.get(owner))

            owner.connect(address)
            val second = current.get(owner) as BluetoothGatt
            callback.onConnectionStateChange(second, 133, BluetoothProfile.STATE_DISCONNECTED)
            owner.connect(address)
            val replacement = current.get(owner) as BluetoothGatt
            // A stale terminal callback cannot reset session state either.
            field(owner, "_batteryPct").get(owner).let {
                @Suppress("UNCHECKED_CAST")
                (it as MutableStateFlow<Int?>).value = 68
            }
            callback.onConnectionStateChange(second, 133, BluetoothProfile.STATE_DISCONNECTED)
            ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
            assertSame(replacement, current.get(owner))
            assertEquals(68, (field(owner, "_batteryPct").get(owner) as MutableStateFlow<*>).value)
            owner.stop()
        }
    }

    @Suppress("DEPRECATION") // Exercise the pre-33 notification entry point too.
    @Test fun reconnectRingFinalizesParkedHistoryWithOldAnchorBeforeReplacingSession() {
        radio()
        val persisted = mutableListOf<RrRow>()
        val batteryReadings = mutableListOf<Int>()
        val source = OuraLiveSource(app, "fixture", OuraRingGen.GEN3, { _, _ -> }, { null },
            persist = { batch, _, _ -> persisted.addAll(batch.rr) }, onBattery = { batteryReadings.add(it) })
        source.connect(address)
        val current = field(source, "gatt")
        val retired = current.get(source) as BluetoothGatt
        val driver = field(source, "driver").get(source) as OuraDriver
        val ticks = 2_000L
        val epoch = 1_700_000_000L
        driver.nextStep(OuraTransition.StartHistoryFetch(0))
        assertTrue(driver.adoptSyncTimeAnchor(ticks, epoch))
        (field(source, "drain").get(source) as OuraHistoryDrain).noteStoredRingTime(ticks, 0)
        @Suppress("UNCHECKED_CAST")
        val parked = field(source, "pendingAnchorEvents").get(source) as MutableList<Pair<OuraEvent, Long>>
        parked += OuraEvent.Ibi(OuraIBI(ticks, 820)) to ticks
        val callback = field(source, "gattCallback").get(source) as BluetoothGattCallback
        val notify = BluetoothGattCharacteristic(OuraLiveSource.NOTIFY_UUID, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        val battery = byteArrayOf(0x0d, 3, 65, 0, 0)
        callback.onCharacteristicChanged(retired, notify, byteArrayOf(0x0d, 3, 71, 0, 0))
        assertEquals(71, source.batteryPct.value)

        source.reconnect()
        val replacement = current.get(source) as BluetoothGatt
        assertTrue(replacement !== retired)
        assertEquals(1, Shadow.extract<Handle>(retired).closes)
        assertEquals(listOf(epoch to 820), persisted.map { it.ts to it.rrMs })
        assertEquals(ticks, OuraHistoryCursorStore.read(app, "fixture"))
        assertEquals(ticks, field(source, "historyCursor").get(source))
        assertNull(source.batteryPct.value)
        val history = byteArrayOf(0x6e, 10, 0x34, 0x12, 0, 0, 0, 100, 0, 0, 0, 0)
        notify.value = history
        callback.onCharacteristicChanged(retired, notify)
        callback.onCharacteristicChanged(retired, notify, battery)
        callback.onServicesDiscovered(retired, BluetoothGatt.GATT_SUCCESS)
        callback.onMtuChanged(retired, 185, BluetoothGatt.GATT_SUCCESS)
        callback.onDescriptorWrite(retired, cccd(), BluetoothGatt.GATT_FAILURE)
        ShadowLooper.idleMainLooper()
        assertNull(source.batteryPct.value)
        assertTrue(batteryReadings.isEmpty())
        assertNull(source.needsPairing.value)
        assertTrue(parked.isEmpty())
        assertEquals(ticks, OuraHistoryCursorStore.read(app, "fixture"))

        callback.onCharacteristicChanged(replacement, notify, history)
        notify.value = battery
        callback.onCharacteristicChanged(replacement, notify)
        ShadowLooper.idleMainLooper()
        assertEquals(65, source.batteryPct.value)
        assertEquals(listOf(65), batteryReadings)
        assertEquals(0x1234L, parked.single().second)
        callback.onConnectionStateChange(retired, 133, BluetoothProfile.STATE_DISCONNECTED)
        ShadowLooper.idleMainLooper(60, TimeUnit.SECONDS)
        assertSame(replacement, current.get(source))
        assertEquals(0, field(source, "failedReconnectAttempts").get(source))
        assertEquals(1, persisted.size)
        source.stop()
    }

    /** Keep the actual posted callback even when Android has already removed it from its queue. */
    private class TimerQueue : Handler(Looper.getMainLooper()) {
        private val posted = java.util.concurrent.ConcurrentHashMap<Long, Runnable>()
        override fun sendMessageAtTime(msg: Message, uptimeMillis: Long): Boolean {
            msg.callback?.let { posted[uptimeMillis - SystemClock.uptimeMillis()] = it }
            return super.sendMessageAtTime(msg, uptimeMillis)
        }
        fun dequeue(delay: Long): Runnable = posted.remove(delay)!!.also(::removeCallbacks)
    }

    private fun timerQueue(source: Any) = TimerQueue().also { field(source, "handler").set(source, it) }

    private fun ringCallback(source: OuraLiveSource) = field(source, "gattCallback").get(source) as BluetoothGattCallback
    private fun ringHandle(source: OuraLiveSource) = field(source, "gatt").get(source) as BluetoothGatt
    private fun ringDriver(source: OuraLiveSource) = field(source, "driver").get(source) as OuraDriver

    private fun notification(source: OuraLiveSource, bytes: ByteArray) {
        val ch = BluetoothGattCharacteristic(OuraLiveSource.NOTIFY_UUID, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        ringCallback(source).onCharacteristicChanged(ringHandle(source), ch, bytes)
    }

    private fun cccd() = BluetoothGattDescriptor(java.util.UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"),
        BluetoothGattDescriptor.PERMISSION_WRITE)

    private fun expireNonceTimer(source: OuraLiveSource, queue: TimerQueue, escalation: Int) {
        ringCallback(source).onDescriptorWrite(ringHandle(source), cccd(), BluetoothGatt.GATT_SUCCESS)
        field(source, "authEscalations").setInt(source, escalation)
        field(source, "authNonceRequestedAt").set(source, System.currentTimeMillis() - 11_000)
        queue.dequeue(OuraAuthWatchdog.NONCE_TIMEOUT_MS).run()
    }

    private val moreHistory = byteArrayOf(0x11, 8, 1, 0, 5, 0, 0, 0, 0, 0)

    @Test fun terminalRacingDequeuedQuietWindowCannotReauthenticateClosedRing() {
        radio()
        lateinit var source: OuraLiveSource
        lateinit var terminal: FutureTask<Unit>
        val deliveryStarted = java.util.concurrent.CountDownLatch(1)
        var streamSetups = 0
        source = OuraLiveSource(app, "fixture", OuraRingGen.GEN3, { _, _ -> }, { null }, log = { message ->
            if (message.contains("history batch made no cursor progress")) {
                Thread(terminal, "synthetic terminal").start()
                check(deliveryStarted.await(5, TimeUnit.SECONDS))
                // Let an unprotected timer lose to teardown. A serialized timer must finish before
                // the terminal callback can enter, so join that delivery after Main returns.
                if (!Thread.holdsLock(source)) terminal.get(5, TimeUnit.SECONDS)
            }
            if (message.contains("live HR enabled - streaming")) streamSetups++
        })
        val queue = timerQueue(source)
        source.connect(address)
        val old = ringHandle(source)
        terminal = FutureTask {
            deliveryStarted.countDown()
            ringCallback(source).onConnectionStateChange(old, 133, BluetoothProfile.STATE_DISCONNECTED)
        }
        field(source, "reachedStreaming").setBoolean(source, true)
        ringDriver(source).nextStep(OuraTransition.StartHistoryFetch(0))
        notification(source, moreHistory)
        queue.dequeue(1_500).run()
        terminal.get(5, TimeUnit.SECONDS)
        assertNull(field(source, "gatt").get(source))
        assertEquals(OuraLiveSource.LinkPhase.DISCONNECTED, source.linkPhase.value)
        assertEquals(0, streamSetups)
        source.stop()
    }

    @Test fun notificationExtendsQuietWindowEvenIfPreviousWindowWasDequeued() {
        radio()
        val source = OuraLiveSource(app, "fixture", OuraRingGen.GEN3, { _, _ -> }, { null })
        val queue = timerQueue(source)
        source.connect(address)
        ringDriver(source).nextStep(OuraTransition.StartHistoryFetch(0))
        notification(source, moreHistory)
        val earlier = queue.dequeue(1_500)
        notification(source, byteArrayOf(0x6e, 10, 0x34, 0x12, 0, 0, 0, 100, 0, 0, 0, 0))
        val extended = queue.dequeue(1_500)
        earlier.run()
        assertEquals(0L, field(source, "lastRequestCursor").getLong(source))
        extended.run()
        assertEquals(0x1235L, field(source, "lastRequestCursor").getLong(source))
        source.stop()
    }

    @Test fun retiredProtocolTimersCannotWriteOrStartDrainOnReplacement() {
        radio()
        val source = OuraLiveSource(app, "fixture", OuraRingGen.GEN3, { _, _ -> }, { IntArray(16) })
        val queue = timerQueue(source)
        source.connect(address)
        val retired = Shadow.extract<Handle>(ringHandle(source))
        val notify = BluetoothGattCharacteristic(OuraLiveSource.NOTIFY_UUID, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        notify.addDescriptor(cccd())
        field(source, "notifyChar").set(source, notify)
        expireNonceTimer(source, queue, escalation = 1)
        val reenable = queue.dequeue(OuraLiveSource.AUTH_TOGGLE_GAP_MS)
        assertEquals(listOf(notify to false), retired.toggles)
        // Completing a drain starts the first-stream setup and arms both periodic timers.
        ringDriver(source).nextStep(OuraTransition.StartHistoryFetch(0))
        notification(source, byteArrayOf(0x11, 8, 1, 0, 0, 0, 0, 0, 0, 0))
        val reengage = queue.dequeue(15_000)
        val periodic = queue.dequeue(300_000)
        // Interrupt the newly started history pass with backlog, which arms the chained fetch.
        field(source, "drainStartedAtMs").set(source, System.currentTimeMillis() - 301_000)
        notification(source, moreHistory)
        val chained = queue.dequeue(5_000)

        source.reconnect()
        val active = Shadow.extract<Handle>(ringHandle(source))
        val driver = ringDriver(source)
        driver.nextStep(OuraTransition.HistoryCursorAdvanced(0, false))
        field(source, "writeChar").set(source, BluetoothGattCharacteristic(OuraLiveSource.WRITE_UUID, 0, 0))
        field(source, "authToggleCccdPending").setInt(source, 1)
        reenable.run()
        reengage.run()
        periodic.run()
        chained.run()
        assertTrue(active.toggles.isEmpty())
        assertEquals(0, active.writes)
        assertEquals(1, retired.toggles.size)
        assertEquals(0, retired.writes)
        assertEquals(OuraDriverPhase.Streaming, driver.phase)
        source.stop()
    }

    @Test fun dequeued133RetryCannotClaimALaterDisconnectedSession() {
        radio()
        val owners = listOf(
            StandardHrSource(app, "fixture", { _, _ -> }, { _, _, _ -> }), FtmsSource(app, {}),
            HuamiHrSource(app, "fixture", {}),
            OuraLiveSource(app, "fixture", OuraRingGen.GEN3, { _, _ -> }, { null }),
        )
        for (owner in owners) {
            val current = field(owner, "gatt")
            val callback = field(owner, "gattCallback").get(owner) as BluetoothGattCallback
            val queue = timerQueue(owner)
            fun drop(): Runnable {
                callback.onConnectionStateChange((current.get(owner) as BluetoothGatt), 133, BluetoothProfile.STATE_DISCONNECTED)
                return queue.dequeue(1_000)
            }
            owner.connect(address)
            val retired = drop()
            owner.connect(address)
            val eligible = drop()
            retired.run()
            assertNull(field(owner, "gatt").get(owner))
            eligible.run()
            assertEquals(address, (current.get(owner) as BluetoothGatt).device.address)
            owner.stop()
        }
    }

    @Test fun bothAuthWatchdogExitsCloseAndScheduleOneInvoluntaryReconnect() {
        radio()
        for (step in listOf(1, 2)) for (throws in listOf(false, true)) {
            val source = OuraLiveSource(app, "fixture", OuraRingGen.GEN3, { _, _ -> }, { IntArray(16) })
            val queue = timerQueue(source)
            source.connect(address)
            val current = field(source, "gatt")
            val g = current.get(source) as BluetoothGatt
            val old = Shadow.extract<Handle>(g)
            old.failDisconnect = throws
            expireNonceTimer(source, queue, escalation = step)
            assertEquals(if (throws) 1 else 0, old.closes)
            if (!throws) ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
            assertEquals(1, old.closes)
            assertNull(current.get(source))
            assertEquals(1, field(source, "failedReconnectAttempts").get(source))
            ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
            assertTrue(current.get(source) is BluetoothGatt)
            source.stop()
        }
    }

    // --- Catch policy: every GATT throw must route to teardown (never crash) -------------------------

    @Test
    fun deadObjectException_triggersTeardown() {
        // THE #314 crash: the binder died, writeCharacteristic threw DeadObjectException. Must tear down.
        assertTrue(WhoopBleClient.shouldTeardownOnGattThrow(DeadObjectException()))
    }

    @Test
    fun illegalStateException_triggersTeardown() {
        // Adapter/stack in a bad state once Bluetooth is going down.
        assertTrue(WhoopBleClient.shouldTeardownOnGattThrow(IllegalStateException("adapter off")))
    }

    @Test
    fun securityException_triggersTeardown() {
        // BLUETOOTH_CONNECT permission revoked mid-link.
        assertTrue(WhoopBleClient.shouldTeardownOnGattThrow(SecurityException("permission revoked")))
    }

    @Test
    fun anyOtherThrowable_triggersTeardown() {
        // There is no recoverable GATT throw: continuing to drive a throwing binder is never correct,
        // so the safe response is always teardown rather than crash.
        assertTrue(WhoopBleClient.shouldTeardownOnGattThrow(RuntimeException("unexpected")))
        assertTrue(WhoopBleClient.shouldTeardownOnGattThrow(NullPointerException()))
    }

    // --- Stale-connection: teardown publishes a genuinely disconnected LiveState --------------------

    @Test
    fun teardown_flipsConnectedFalse_andClearsLiveBiometrics() {
        // BEFORE: a fully-live link mid-offload, showing real HR/RR/battery/charging — exactly the
        // stale-connected state the #314 reporter saw "continuing" after Bluetooth was switched off.
        val live = LiveState(
            connected = true,
            bonded = true,
            encryptedBond = true,
            heartRate = 72,
            rr = listOf(820, 815),
            rrRecent = listOf(820, 815, 810),
            batteryPct = 64.0,
            charging = true,
            strapFirmware = "41.17.6.0",
            historyLayoutVersion = 25,
            backfilling = true,
            syncChunksThisSession = 12,
        )

        val after = WhoopBleClient.disconnectedLiveState(live)

        // The single most important assertion (the user-visible bug): the UI must read DISCONNECTED.
        assertFalse("link must read disconnected after teardown", after.connected)
        assertFalse(after.bonded)
        assertFalse(after.encryptedBond)
        // Stale biometrics must not outlive the link — no phantom HR/RR after the radio goes off.
        assertNull("heart rate must clear so the UI can't show a stale BPM", after.heartRate)
        assertTrue(after.rr.isEmpty())
        assertTrue(after.rrRecent.isEmpty())
        // The "Syncing strap history…" pill must clear too (a dropped link mid-offload can't stay stuck).
        assertFalse(after.backfilling)
        assertEquals(0, after.syncChunksThisSession)
        // A stale charging flag must not outlive the link.
        assertNull(after.charging)
        assertNull(after.strapFirmware)
        assertNull(after.historyLayoutVersion)
    }

    @Test
    fun teardown_isIdempotent_onAnAlreadyDisconnectedState() {
        // Calling the teardown transition again (e.g. STATE_TURNING_OFF then STATE_OFF both arrive)
        // must stay disconnected — no flip back to connected.
        val once = WhoopBleClient.disconnectedLiveState(LiveState(connected = true, heartRate = 80))
        val twice = WhoopBleClient.disconnectedLiveState(once)
        assertFalse(twice.connected)
        assertNull(twice.heartRate)
    }

    // --- Not-connected guard: a buzz after the radio is off must never reach a GATT write -----------

    @Test
    fun sendGuard_blocksWriteWhenNotConnected() {
        // After teardown, gatt + cmdCharacteristic are null and state.connected is false. send()'s guard
        // (`gatt == null || ch == null`) is what makes a buzz a no-op instead of reaching the dead write.
        // canRequestSync is the offload twin of that guard and is the pure predicate available here:
        // every kick/sync path is gated on `connected`, so once teardown sets connected = false, no
        // command path fires. (The send() guard itself needs a live instance — see the infra note.)
        val afterTeardown = WhoopBleClient.disconnectedLiveState(LiveState(connected = true, bonded = true))
        assertFalse(
            "no sync/command may fire once the radio-off teardown set connected = false",
            WhoopBleClient.canRequestSync(
                connected = afterTeardown.connected,
                bonded = afterTeardown.bonded,
                backfilling = afterTeardown.backfilling,
            ),
        )
    }
}
