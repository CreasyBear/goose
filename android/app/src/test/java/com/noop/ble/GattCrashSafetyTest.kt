package com.noop.ble

import com.noop.data.RrRow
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
import com.noop.data.StoreWhoopDao
import com.noop.data.PairedDeviceRow
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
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
 *      single-sourced in [shouldTeardownOnGattThrow] and which routes into the existing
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
            StandardHrSource(app, "fixture", { _, _, _ -> }, { _, _ -> }),
            HuamiHrSource(app, "fixture", { _, _ -> }),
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

    /** The user forgets a WHOOP that is on the link while another one is the chosen one (strap-97). */
    @Test fun aForgottenStrapLeavesTheLinkAndIsNotComeBackTo() {
        val chosen = "11:22:33:44:55:66"
        val client = WhoopBleClient(app, bleLooper = Looper.getMainLooper())
        val old = attach(client, false)
        field(client, "lastDevice").set(client, radio().getRemoteDevice(address))
        NoopPrefs.setLastDevice(app, address, WhoopModel.WHOOP4)
        client.preferredAddress = chosen
        client.assembly.link.lastBondedAddress = address
        client.assembly.projection.registryLinkOwner = "whoop-b"
        assertEquals("whoop-b", client.assembly.linkedStrapId())

        fun letGoOf(id: String, its: String?): Boolean {
            val end = CoroutineScope(Dispatchers.IO).async { client.assembly.letGoOf(id, its) }
            while (!end.isCompleted) { ShadowLooper.idleMainLooper(); Thread.sleep(5) }
            return runBlocking { end.await() }
        }
        assertFalse("another entry of the list", letGoOf("whoop-c", "99:88:77:66:55:44"))
        assertTrue(field(client, "gatt").get(client) != null)
        assertEquals(address, client.assembly.link.lastBondedAddress)

        assertTrue(letGoOf("whoop-b", address.lowercase()))
        assertNull(field(client, "gatt").get(client))
        assertEquals("what comes now is not filed under it", client.assembly.deviceId, client.assembly.linkedStrapId())
        assertNull("nor is it the one to come back to when the chosen one refuses", client.assembly.link.lastBondedAddress)
        assertNull("nor at the next start", NoopPrefs.lastDevice(app))
        assertEquals("the chosen one stays", chosen, client.preferredAddress)
        ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
        assertEquals(1, old.closes)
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
        client.assembly.link.platformGatt = { _, _ -> replacementOpens++; null }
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
        val dao = object : WhoopDao by StoreWhoopDao() {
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
            StandardHrSource(app, "fixture", { _, _, _ -> }, { _, _ -> }), FtmsSource(app, {}),
            HuamiHrSource(app, "fixture", { _, _ -> }),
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

    @Test fun dequeued133RetryCannotClaimALaterDisconnectedSession() {
        radio()
        val owners = listOf(
            StandardHrSource(app, "fixture", { _, _, _ -> }, { _, _ -> }), FtmsSource(app, {}),
            HuamiHrSource(app, "fixture", { _, _ -> }),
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

    // --- Catch policy: every GATT throw must route to teardown (never crash) -------------------------

    @Test
    fun deadObjectException_triggersTeardown() {
        // THE #314 crash: the binder died, writeCharacteristic threw DeadObjectException. Must tear down.
        assertTrue(shouldTeardownOnGattThrow(DeadObjectException()))
    }

    @Test
    fun illegalStateException_triggersTeardown() {
        // Adapter/stack in a bad state once Bluetooth is going down.
        assertTrue(shouldTeardownOnGattThrow(IllegalStateException("adapter off")))
    }

    @Test
    fun securityException_triggersTeardown() {
        // BLUETOOTH_CONNECT permission revoked mid-link.
        assertTrue(shouldTeardownOnGattThrow(SecurityException("permission revoked")))
    }

    @Test
    fun anyOtherThrowable_triggersTeardown() {
        // There is no recoverable GATT throw: continuing to drive a throwing binder is never correct,
        // so the safe response is always teardown rather than crash.
        assertTrue(shouldTeardownOnGattThrow(RuntimeException("unexpected")))
        assertTrue(shouldTeardownOnGattThrow(NullPointerException()))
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
            rr = listOf(820, 815),
            batteryPct = 64.0,
            charging = true,
            strapFirmware = "41.17.6.0",
            historyLayoutVersion = 25,
            backfilling = true,
            syncChunksThisSession = 12,
        )

        val after = disconnectedLiveState(live)

        // The single most important assertion (the user-visible bug): the UI must read DISCONNECTED.
        assertFalse("link must read disconnected after teardown", after.connected)
        assertFalse(after.bonded)
        assertFalse(after.encryptedBond)
        // Stale biometrics must not outlive the link — no phantom HR/RR after the radio goes off.
        assertTrue(after.rr.isEmpty())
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
        val once = disconnectedLiveState(LiveState(connected = true, rr = listOf(750)))
        val twice = disconnectedLiveState(once)
        assertFalse(twice.connected)
        assertTrue(twice.rr.isEmpty())
    }

    // --- Not-connected guard: a buzz after the radio is off must never reach a GATT write -----------

    @Test
    fun sendGuard_blocksWriteWhenNotConnected() {
        // After teardown, gatt + cmdCharacteristic are null and state.connected is false. send()'s guard
        // (`gatt == null || ch == null`) is what makes a buzz a no-op instead of reaching the dead write.
        // canRequestSync is the offload twin of that guard and is the pure predicate available here:
        // every kick/sync path is gated on `connected`, so once teardown sets connected = false, no
        // command path fires. (The send() guard itself needs a live instance — see the infra note.)
        val afterTeardown = disconnectedLiveState(LiveState(connected = true, bonded = true))
        assertFalse(
            "no sync/command may fire once the radio-off teardown set connected = false",
            canRequestSync(
                connected = afterTeardown.connected,
                bonded = afterTeardown.bonded,
                backfilling = afterTeardown.backfilling,
            ),
        )
    }
}
