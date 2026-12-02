package com.noop.ble

import android.content.pm.PackageManager
import java.time.Duration
import org.robolectric.shadows.ShadowSystemClock
import android.Manifest
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit
import android.app.Application
import android.app.Instrumentation
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import android.os.Handler
import android.os.Looper
import android.content.Intent
import android.bluetooth.le.ScanResult
import com.noop.NoopApplication
import org.robolectric.shadow.api.Shadow
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode

/** Android retains the original registration when a duplicate start reports ALREADY_STARTED. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class,
    shadows = [ScanFailureRecoveryTest.RegisteredScanner::class])
@LooperMode(LooperMode.Mode.PAUSED)
class ScanFailureRecoveryTest {
    @Before
    fun reset() {
        RegisteredScanner.registrations.clear()
        RegisteredScanner.active.clear()
        RegisteredScanner.calls = 0
        RegisteredScanner.duplicateStarts = 0
        RegisteredScanner.denyAfterRegistration = false
        shadowOf(adapter()).setState(BluetoothAdapter.STATE_ON)
    }

    private fun adapter() = requireNotNull(RuntimeEnvironment.getApplication()
        .getSystemService(BluetoothManager::class.java)).adapter

    private val app get() = RuntimeEnvironment.getApplication()

    private fun grantScan() = shadowOf(app).grantPermissions(
        Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN,
    )

    private fun connectScan(client: WhoopBleClient) {
        BleTestAccess.invokeMethod(client, "startScan", arrayOf(WhoopModel::class.java, Boolean::class.java), WhoopModel.WHOOP4, true)
    }

    @Test fun emptyConnectRotatesOnceThenReportsNotFoundAtOriginalDeadline() {
        val client = WhoopBleClient(app, bleLooper = Looper.getMainLooper())
        connectScan(client)
        ShadowLooper.idleMainLooper(19, TimeUnit.SECONDS)
        assertEquals(2, RegisteredScanner.calls)
        assertTrue(client.state.value.scanning)
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertFalse(client.state.value.scanning)
        assertTrue(client.state.value.statusNote.orEmpty().startsWith("No strap found"))
        ShadowLooper.idleMainLooper(30, TimeUnit.SECONDS)
        assertEquals(2, RegisteredScanner.calls)
    }

    @Test fun rotationWaitingBehindFullWindowCannotOutliveDeadline() {
        grantScan()
        val source = FtmsSource(app, {})
        repeat(3) { source.scan(); source.stopScan() }
        val client = WhoopBleClient(app, bleLooper = Looper.getMainLooper())
        connectScan(client)
        ShadowLooper.idleMainLooper(20, TimeUnit.SECONDS)
        assertTrue(client.state.value.statusNote.orEmpty().startsWith("No strap found"))
        ShadowLooper.idleMainLooper(30, TimeUnit.SECONDS)
        assertEquals(4, RegisteredScanner.calls)
    }

    @Test fun overdueBudgetWakeTimesOutBeforeChargingOrRegisteringRotation() {
        grantScan()
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        val filler = FtmsSource(app, {})
        repeat(3) { filler.scan(); filler.stopScan() }
        ShadowLooper.idleMainLooper(18, TimeUnit.SECONDS)
        val client = WhoopBleClient(app, bleLooper = Looper.getMainLooper())
        client.connect()
        ShadowLooper.idleMainLooper(11, TimeUnit.SECONDS)
        assertTrue(client.state.value.scanning)
        assertEquals(4, RegisteredScanner.calls)

        // The wake is due at 30 s, this observation at 31 s, and the timeout at 38 s.
        // Main resumes at 39 s and dispatches the older wake first.
        var stateAfterWake: LiveState? = null
        Handler(Looper.getMainLooper()).postDelayed({ stateAfterWake = client.state.value }, 2_000)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
        ShadowLooper.idleMainLooper()
        assertFalse(requireNotNull(stateAfterWake).scanning)
        assertTrue(client.state.value.statusNote.orEmpty().startsWith("No strap found"))
        assertEquals(4, RegisteredScanner.calls)
        repeat(3) { filler.scan(); filler.stopScan() }
        assertEquals(7, RegisteredScanner.calls)
    }

    @Test fun waitingRotationPrecedesPickerArrivingAtWindowBoundary() {
        grantScan()
        val source = FtmsSource(app, {})
        repeat(3) { source.scan(); source.stopScan() }
        val client = WhoopBleClient(app, bleLooper = Looper.getMainLooper())
        val picker = WhoopBleClient(app, bleLooper = Looper.getMainLooper())
        Handler(Looper.getMainLooper()).postDelayed({ picker.scanForWhoops(WhoopModel.WHOOP4) }, 30_000)
        ShadowLooper.idleMainLooper(18, TimeUnit.SECONDS)
        connectScan(client)
        ShadowLooper.idleMainLooper(12, TimeUnit.SECONDS)
        // Rotation registers a multi-family diagnostic filter; the picker registers one family.
        assertTrue(client.state.value.scanning && picker.state.value.scanning)
        assertEquals(2, RegisteredScanner.active.size)
        val shapes = RegisteredScanner.registrations.takeLast(2)
        assertTrue(shapes[0] > 1)
        assertEquals(1, shapes[1])
    }

    @Test fun retiredPickerCannotDeliverResultsOrFailuresIntoDeferredConnect() {
        grantScan()
        val picker = WhoopBleClient(app, bleLooper = Looper.getMainLooper())
        repeat(3) { picker.scanForWhoops(WhoopModel.WHOOP4); picker.stopWhoopScan() }
        picker.scanForWhoops(WhoopModel.WHOOP4)
        val retired = requireNotNull(RegisteredScanner.callback)
        connectScan(picker)
        retired.onScanResult(1, Shadow.newInstanceOf(ScanResult::class.java))
        retired.onScanFailed(ScanCallback.SCAN_FAILED_INTERNAL_ERROR)
        assertTrue(picker.state.value.scanning)
        assertEquals(4, RegisteredScanner.calls)
        assertTrue(picker.discoveredWhoops.value.isEmpty())
        ShadowLooper.idleMainLooper(20, TimeUnit.SECONDS)
        assertTrue(picker.state.value.statusNote.orEmpty().startsWith("No strap found"))
    }

    @Test fun offOnBroadcastInvalidatesAllWaitingPickerAndPeripheralOwners() {
        grantScan()
        val owner = Instrumentation.newApplication(com.noop.TestBleApplication::class.java, app) as NoopApplication
        val picker = owner.ble
        val observer = owner.radioObserver
        observer.register()
        try {
            val source = FtmsSource(app, {})
            repeat(4) { source.scan(); source.stopScan() }
            val hr = StandardHrSource(app, "fixture", { _, _ -> }, { _, _, _ -> })
            val huami = HuamiHrSource(app, "fixture", {})
            val oura = OuraLiveSource(app, "fixture", com.noop.oura.OuraRingGen.GEN3, { _, _ -> }, { null })
            picker.scanForWhoops(WhoopModel.WHOOP4)
            listOf(source, hr, huami, oura).forEach { it.scan() }
            val scanning = listOf(source.scanning, hr.scanning, huami.scanning, oura.scanning)
            assertEquals(4, RegisteredScanner.calls)
            assertTrue(picker.state.value.scanning && scanning.all { it.value })

            for (state in listOf(BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_ON)) {
                shadowOf(adapter()).setState(state)
                app.sendBroadcast(Intent(BluetoothAdapter.ACTION_STATE_CHANGED).putExtra(BluetoothAdapter.EXTRA_STATE, state))
                ShadowLooper.idleMainLooper()
            }
            ShadowLooper.idleMainLooper(31, TimeUnit.SECONDS)
            assertEquals(4, RegisteredScanner.calls)
            assertFalse(picker.state.value.scanning || scanning.any { it.value })
        } finally {
            observer.unregister()
            picker.shutdown()
        }
    }

    @Test
    fun duplicateFailureDoesNotLeaveEveryLaterWizardScanAlreadyStarted() {
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        client.scanForWhoops(WhoopModel.WHOOP4)
        val first = RegisteredScanner.callback
        assertNotNull("the wizard registered its scanner", first)
        assertTrue(client.state.value.scanning)

        // A duplicate attempt fails without cancelling the original Android registration. The client marks its
        // UI scan inactive, but dismissing the wizard must still unregister the native callback.
        first!!.onScanFailed(ScanCallback.SCAN_FAILED_ALREADY_STARTED)
        assertFalse(client.state.value.scanning)
        assertTrue("the Live page must show the failure instead of its old searching note",
            client.state.value.statusNote?.contains("ALREADY_STARTED") == true)
        client.stopWhoopScan()
        assertNull("a failed scan still needs native cleanup", RegisteredScanner.callback)

        client.scanForWhoops(WhoopModel.WHOOP4)
        assertNotNull(RegisteredScanner.callback)
        assertNull("a new wizard scan clears the previous failure note", client.state.value.statusNote)
        assertEquals("the next Rescan must not hit the old registration", 0, RegisteredScanner.duplicateStarts)
        client.stopWhoopScan()
    }

    @Test
    fun permissionFailureAfterRegistrationIsCleanedBeforeRetry() {
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        RegisteredScanner.denyAfterRegistration = true
        client.scanForWhoops(WhoopModel.WHOOP4)
        val abandoned = requireNotNull(RegisteredScanner.callback)

        client.scanForWhoops(WhoopModel.WHOOP4)
        assertFalse(RegisteredScanner.active.contains(abandoned))
        assertEquals(1, RegisteredScanner.active.size)
        assertNotNull(RegisteredScanner.callback)
        client.stopWhoopScan()
    }

    @Test
    fun allSixRegistrationsShareCapacityAndCancelledAndRevokedRetriesStayStopped() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        val sources = listOf(
            StandardHrSource(app, "fixture", { _, _ -> }, { _, _, _ -> }),
            FtmsSource(app, {}),
            HuamiHrSource(app, "fixture", {}),
            OuraLiveSource(app, "fixture", com.noop.oura.OuraRingGen.GEN3, { _, _ -> }, { null }),
        )
        for (source in sources) {
            source.scan()
            source.stop()
        }
        assertEquals(4, RegisteredScanner.calls)
        val picker = WhoopBleClient(app, bleLooper = Looper.getMainLooper())
        val connector = WhoopBleClient(app, bleLooper = Looper.getMainLooper())
        picker.scanForWhoops(WhoopModel.WHOOP4)
        BleTestAccess.invokeMethod(connector, "startScan", arrayOf(WhoopModel::class.java, Boolean::class.java), WhoopModel.WHOOP4, true)
        assertEquals(4, RegisteredScanner.calls)
        picker.stopWhoopScan()
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_SCAN)
        ShadowLooper.idleMainLooper(30, TimeUnit.SECONDS)
        assertEquals(4, RegisteredScanner.calls)
        assertFalse(connector.state.value.scanning)
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN)
        picker.scanForWhoops(WhoopModel.WHOOP4)
        assertEquals(5, RegisteredScanner.calls)
        picker.stopWhoopScan()
    }

    @Test
    fun replacementOwnsTheDeferredStartAndRadioOffDropsIt() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        val source = FtmsSource(app, {})
        repeat(4) { source.scan(); source.stopScan() }
        source.scan()
        source.scan()
        ShadowLooper.idleMainLooper(30, TimeUnit.SECONDS)
        assertEquals(5, RegisteredScanner.calls)
        source.stopScan()
        repeat(3) { source.scan(); source.stopScan() }
        source.scan()
        shadowOf(adapter()).setState(BluetoothAdapter.STATE_OFF)
        ShadowLooper.idleMainLooper(30, TimeUnit.SECONDS)
        assertFalse(source.scanning.value)
        assertEquals(8, RegisteredScanner.calls)
    }

    @Implements(BluetoothLeScanner::class)
    class RegisteredScanner {
        @Suppress("UNUSED_PARAMETER")
        @Implementation
        fun startScan(filters: List<ScanFilter>?, settings: ScanSettings, next: ScanCallback) {
            registrations += filters.orEmpty().size
            calls++
            if (!active.add(next)) {
                duplicateStarts++
                next.onScanFailed(ScanCallback.SCAN_FAILED_ALREADY_STARTED)
            } else {
                if (denyAfterRegistration) {
                    denyAfterRegistration = false
                    throw SecurityException("scan permission denied after callback registration")
                }
            }
        }

        @Implementation
        fun stopScan(current: ScanCallback) {
            active.remove(current)
        }

        companion object {
            val active = linkedSetOf<ScanCallback>()
            val callback: ScanCallback? get() = active.lastOrNull()
            var duplicateStarts = 0
            val registrations = mutableListOf<Int>()
            var calls = 0
            var denyAfterRegistration = false
        }
    }
}
