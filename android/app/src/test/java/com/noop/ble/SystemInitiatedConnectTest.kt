package com.noop.ble

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanResult
import android.content.pm.PackageManager
import android.os.Looper
import com.noop.ProcessWriterAdmission
import com.noop.prefs.NoopPrefs
import com.noop.protocol.DeviceFamily
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper

/**
 * #1635: only an explicit user gesture grants the one-shot CLIENT_HELLO retry (`helloRetryRequested`),
 * while deferred/automatic reconnect paths route through `connectFromSystem` without consuming user retry entitlements.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class SystemInitiatedConnectTest {

    private lateinit var ctx: Application
    private val clients = mutableListOf<WhoopBleClient>()

    @org.junit.After fun shutdown() = clients.forEach { it.shutdown() }

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        shadowOf(ctx).grantPermissions(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
        )
        NoopPrefs.of(ctx).edit().clear().commit()
        shadowOf(ctx.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
    }

    private fun newClient(): WhoopBleClient =
        WhoopBleClient(
            ctx,
            SyntheticStrapHistory.inMemoryWhoopRepository(),
            deviceId = "synthetic-sys-connect",
            bleLooper = Looper.getMainLooper(),
            writerAdmission = ProcessWriterAdmission(),
        ).also { clients += it }

    @Test
    fun `a deferred reconnect never routes through the user-facing connect`() {
        val autoClient = newClient()
        autoClient.selectWhoopTarget("synthetic-sys-connect", "AA:BB:CC:DD:EE:61", repointSamples = true)
        autoClient.assembly.link.selectedModel = WhoopModel.WHOOP5_MG
        assertFalse(autoClient.assembly.link.helloRetryRequested)

        // Schedule a deferred reconnect after synthetic disconnect without any user gesture.
        autoClient.assembly.handleReconnectAfterDisconnect(
            status = BluetoothGatt.GATT_FAILURE,
            wasConnected = true,
            staleDirectBond = false,
            heldSuffix = "",
        )
        checkNotNull(autoClient.assembly.link.pendingReconnectRunnable)
        ShadowLooper.idleMainLooper(3, TimeUnit.SECONDS)
        assertTrue(autoClient.state.value.scanning)
        checkNotNull(autoClient.assembly.link.activeScan)
        assertFalse(
            "scheduled automatic reconnect must retain automatic origin and never grant user helloRetryRequested",
            autoClient.assembly.link.helloRetryRequested,
        )

        // Negative control: explicit user Connect on an identical ready client grants user origin and retry entitlement.
        val userClient = newClient()
        userClient.selectWhoopTarget("synthetic-sys-connect", "AA:BB:CC:DD:EE:61", repointSamples = true)
        userClient.connect(WhoopModel.WHOOP5_MG)
        ShadowLooper.idleMainLooper()
        assertTrue(
            "explicit user Connect must grant helloRetryRequested",
            userClient.assembly.link.helloRetryRequested,
        )
    }

    @Test
    fun `automatic paths respect owner stop and only user connect resets recovery`() {
        val client = newClient()
        val addr = "AA:BB:CC:DD:EE:62"
        client.selectWhoopTarget("synthetic-sys-connect", addr, repointSamples = true)
        client.assembly.link.lastDevice = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(addr)

        // Automatic policy gates: with owner-stopped or exhausted recovery attempts, automatic entry points
        // (`connectFromSystem`, `salvageProbeIfBondLoopPaused`, `standingConnectWhilePausedIfDue`) wait under
        // automatic policy and never clear ownerStopped or grant user retry entitlement.
        StrapResume.ownerAction(ctx, stopped = true)
        client.assembly.commands.handshakeRecoveryAttempts = 3
        client.connectFromSystem(WhoopModel.WHOOP5_MG)
        client.salvageProbeIfBondLoopPaused()
        client.standingConnectWhilePausedIfDue()
        ShadowLooper.idleMainLooper()

        assertTrue(StrapResume.ownerStopped(ctx))
        assertEquals(3, client.assembly.commands.handshakeRecoveryAttempts)
        assertFalse(client.assembly.link.helloRetryRequested)
        assertFalse(client.state.value.scanning)

        // Negative control: invoke explicit user Connect with the exact same state -> clears ownerStopped,
        // resets handshakeRecoveryAttempts, and grants the one permitted user retry.
        client.connect(WhoopModel.WHOOP5_MG)
        ShadowLooper.idleMainLooper()
        assertFalse(StrapResume.ownerStopped(ctx))
        assertEquals(0, client.assembly.commands.handshakeRecoveryAttempts)
        assertTrue(client.assembly.link.helloRetryRequested)
        checkNotNull(client.assembly.link.activeScan)
    }

    @Test
    fun `only the user entry grants the hello retry`() {
        val addr = "AA:BB:CC:DD:EE:63"
        // Latch hello suppression after repeated failed/refused hellos on this strap.
        NoopPrefs.setHelloSuppressed(ctx, addr, true)
        assertTrue(NoopPrefs.helloSuppressed(ctx, addr))

        fun openUnbondedSession(c: WhoopBleClient): List<ByteArray> {
            val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(addr)
            shadowOf(device).setBondState(BluetoothDevice.BOND_NONE)
            val scan = checkNotNull(c.assembly.link.activeScan)
            scan.onScanResult(1, ScanResult(device, null, -55, 1L))
            val gatt = checkNotNull(c.assembly.link.gatt)
            val callback = shadowOf(gatt).gattCallback
            val cmd = BluetoothGattCharacteristic(WHOOP5_CMD_WRITE_CHAR, BluetoothGattCharacteristic.PROPERTY_WRITE, 0)
            val service = BluetoothGattService(WHOOP5_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            service.addCharacteristic(cmd)
            shadowOf(gatt).addDiscoverableService(service)
            gatt.discoverServices()
            // The synthetic transport delivers MTU, discovery and the refused write on the paused looper.
            val ops = SyntheticStrapGattOps(SyntheticStrap(bondRefused = true), gatt, callback, mapOf(cmd.uuid to cmd))
            c.assembly.link.gattOps = ops
            callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
            ShadowLooper.idleMainLooper()
            assertTrue(c.assembly.commands.sessionStarted)
            assertEquals(DeviceFamily.WHOOP5, c.assembly.link.connectedFamily)
            assertFalse(c.assembly.commands.writeInFlight)
            assertFalse(c.state.value.encryptedBond)
            ops.stop()
            return ops.writes
        }

        // Negative control first: scheduled automatic reconnect (`connectFromSystem`) on suppressed strap
        // grants no user retry and emits zero CLIENT_HELLO writes when session opens.
        val autoClient = newClient()
        autoClient.selectWhoopTarget("synthetic-sys-connect", addr, repointSamples = true)
        autoClient.connectFromSystem(WhoopModel.WHOOP5_MG)
        ShadowLooper.idleMainLooper()
        assertFalse(autoClient.assembly.link.helloRetryRequested)
        val autoWrites = openUnbondedSession(autoClient)
        assertEquals("suppressed automatic reconnect must emit zero CLIENT_HELLO writes", 0, autoWrites.size)
        autoClient.shutdown()
        clients.remove(autoClient)
        assertTrue(NoopPrefs.helloSuppressed(ctx, addr))

        // Positive: explicit user `connect()` grants the one-shot retry so opening the session emits exactly one CLIENT_HELLO.
        val userClient = newClient()
        userClient.selectWhoopTarget("synthetic-sys-connect", addr, repointSamples = true)
        userClient.connect(WhoopModel.WHOOP5_MG)
        ShadowLooper.idleMainLooper()
        assertTrue(userClient.assembly.link.helloRetryRequested)
        val userWrites = openUnbondedSession(userClient)
        assertEquals("explicit user retry must emit exactly one CLIENT_HELLO attempt", 1, userWrites.size)
        org.junit.Assert.assertArrayEquals(DeviceFamily.WHOOP5.clientHello, userWrites.single())
        assertFalse("one-shot helloRetryRequested must be consumed after the attempt", userClient.assembly.link.helloRetryRequested)
    }
}
