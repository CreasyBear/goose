package com.noop.ble.companion

import android.os.Looper
import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import com.noop.ble.LiveState
import com.noop.ble.WhoopBleClient
import com.noop.ble.WhoopModel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper

/**
 * Robolectric verification of [WhoopBleClient.onCompanionAppeared] guards (wo-cdm, #106):
 * proves companion presence never overrides intentional disconnect, bond-loop pause, non-WHOOP
 * active source, wrong address pin, or a live link; never mutates [failedReconnectAttempts] or
 * [helloRetryRequested]; cancels pending backoff timers; and enqueues zero BLE writes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class CompanionReconnectWiringTest {

    private val strapMac = "AA:BB:CC:DD:EE:FF"
    private val otherMac = "11:22:33:44:55:66"

    private fun grantedClient(): WhoopBleClient {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(BluetoothAdapter.getDefaultAdapter().getRemoteDevice(strapMac)).setBondState(BluetoothDevice.BOND_BONDED)
        return WhoopBleClient(app, bleLooper = Looper.getMainLooper())
    }

    private fun field(c: WhoopBleClient, name: String): Any? =
        com.noop.ble.BleTestAccess.getField<Any?>(c, name)

    private fun set(c: WhoopBleClient, name: String, value: Any?) {
        com.noop.ble.BleTestAccess.setField(c, name, value)
    }

    private fun drop(c: WhoopBleClient) {
        com.noop.ble.BleTestAccess.invokeMethod(c, "handleDisconnect", arrayOf(Int::class.java), 8)
    }

    private fun logContainsCompanionReconnect(c: WhoopBleClient): Boolean =
        c.exportLogLines().any { it.contains("Companion: appeared — reconnecting") }

    @Test
    fun respectsIntentionalDisconnectGuard() {
        val c = grantedClient()
        set(c, "intentionalDisconnect", true)

        c.onCompanionAppeared(strapMac, WhoopModel.WHOOP5_MG, stillAllowed = { true })
        ShadowLooper.idleMainLooper()

        assertNull("intentionalDisconnect must block reconnect", field(c, "gatt"))
        assertFalse(logContainsCompanionReconnect(c))
    }

    @Test
    fun respectsBondLoopPauseGuard() {
        val c = grantedClient()
        set(c, "autoReconnectPausedForBondLoop", true)

        c.onCompanionAppeared(strapMac, WhoopModel.WHOOP5_MG, stillAllowed = { true })
        ShadowLooper.idleMainLooper()

        assertNull("bond-loop pause must block reconnect", field(c, "gatt"))
        assertFalse(logContainsCompanionReconnect(c))
    }

    @Test
    fun respectsNonWhoopActiveSourceGuard() {
        val c = grantedClient()
        c.setWhoopIsActiveDevice(false)

        c.onCompanionAppeared(strapMac, WhoopModel.WHOOP5_MG, stillAllowed = { true })
        ShadowLooper.idleMainLooper()

        assertNull("non-WHOOP active source must block reconnect", field(c, "gatt"))
        assertFalse(logContainsCompanionReconnect(c))
    }

    @Test
    fun respectsPreferredAddressPinGuard() {
        val c = grantedClient()
        c.preferredAddress = otherMac

        c.onCompanionAppeared(strapMac, WhoopModel.WHOOP5_MG, stillAllowed = { true })
        ShadowLooper.idleMainLooper()

        assertNull("mismatched preferredAddress pin must block reconnect", field(c, "gatt"))
        assertFalse(logContainsCompanionReconnect(c))
    }

    @Test
    fun respectsAlreadyConnectedLinkGuard() {
        val c = grantedClient()
        @Suppress("UNCHECKED_CAST")
        val stateFlow = field(c, "_state") as MutableStateFlow<LiveState>
        stateFlow.value = stateFlow.value.copy(connected = true)

        c.onCompanionAppeared(strapMac, WhoopModel.WHOOP5_MG, stillAllowed = { true })
        ShadowLooper.idleMainLooper()

        assertNull("already-connected state must not start a duplicate GATT", field(c, "gatt"))
        assertFalse(logContainsCompanionReconnect(c))
    }

    @Test
    fun disablingBeforeHandlerRunsLeavesLegacyBackoffInPlace() {
        val c = grantedClient()
        set(c, "lastDevice", BluetoothAdapter.getDefaultAdapter().getRemoteDevice(strapMac))
        drop(c)
        val backoff = field(c, "pendingReconnectRunnable")
        assertNotNull(backoff)
        var enabled = true
        var starts = 0
        c.onCompanionAppeared(strapMac, WhoopModel.WHOOP5_MG, stillAllowed = { enabled }) { starts++ }
        enabled = false
        ShadowLooper.idleMainLooper()

        assertNull("queued presence must not open GATT after OFF", field(c, "gatt"))
        assertEquals("queued presence must not request foreground service after OFF", 0, starts)
        assertEquals(backoff, field(c, "pendingReconnectRunnable"))
    }

    @Test
    fun anAssociationCannotReconnectAnUnbondedStrap() {
        val c = grantedClient()
        val device = shadowOf(BluetoothAdapter.getDefaultAdapter().getRemoteDevice(strapMac))
        device.setBondState(BluetoothDevice.BOND_NONE)
        c.onCompanionAppeared(strapMac, WhoopModel.WHOOP5_MG, stillAllowed = { true })
        ShadowLooper.idleMainLooper()

        assertTrue("an unbonded callback must not open GATT", device.bluetoothGatts.isEmpty())
    }

    @Test
    fun presenceDoesNotRaceTheExistingScan() {
        val c = grantedClient()
        @Suppress("UNCHECKED_CAST")
        val stateFlow = field(c, "_state") as MutableStateFlow<LiveState>
        stateFlow.value = stateFlow.value.copy(scanning = true)
        c.onCompanionAppeared(strapMac, WhoopModel.WHOOP5_MG, stillAllowed = { true })
        ShadowLooper.idleMainLooper()

        assertNull("presence must not open GATT during a legacy scan", field(c, "gatt"))
    }

    @Test
    fun eligibleDisconnectedStrapCancelsBackoffLeavesAttemptCountersUntouchedAndWritesZeroBleCommands() {
        val c = grantedClient()
        val adapter = BluetoothAdapter.getDefaultAdapter()
        set(c, "lastDevice", adapter.getRemoteDevice(strapMac))
        c.preferredAddress = strapMac.lowercase()

        // Simulate an involuntary disconnect so a backoff timer and attempt count exist.
        drop(c)
        assertNotNull("disconnect schedules a pending reconnect timer", field(c, "pendingReconnectRunnable"))
        set(c, "failedReconnectAttempts", 3)
        set(c, "helloRetryRequested", false)

        var starts = 0
        c.onCompanionAppeared(strapMac.lowercase(), WhoopModel.WHOOP5_MG, stillAllowed = { true }) { starts++ }
        ShadowLooper.idleMainLooper()

        assertNull("companion appeared must cancel pending backoff timer", field(c, "pendingReconnectRunnable"))
        assertEquals("failedReconnectAttempts must stay untouched", 3, field(c, "failedReconnectAttempts"))
        assertEquals("helloRetryRequested must stay untouched", false, field(c, "helloRetryRequested"))
        assertEquals("resolved WHOOP model must be preserved", WhoopModel.WHOOP5_MG, field(c, "selectedModel"))
        assertNotNull("direct reconnect must open a GATT handle even from lowercase OS address", field(c, "gatt"))
        assertTrue("companion reconnect must fire", logContainsCompanionReconnect(c))

        val writeQueue = field(c, "writeQueue") as Collection<*>
        assertTrue("companion appeared must enqueue zero BLE writes", writeQueue.isEmpty())

        // A second companion appeared while gatt != null must be ignored (no duplicate reconnect).
        c.onCompanionAppeared(strapMac, WhoopModel.WHOOP5_MG, stillAllowed = { true }) { starts++ }
        ShadowLooper.idleMainLooper()
        assertEquals("duplicate presence must not start another link or promote the service again", 1, starts)
        assertEquals(1, shadowOf(adapter.getRemoteDevice(strapMac)).bluetoothGatts.size)
    }
}
