package com.noop.ble

import android.bluetooth.BluetoothAdapter
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Verifies clean Bluetooth-off teardown so turning Android's Bluetooth radio off stops the
 * foreground service and clears scanning/pending reconnects instead of fighting the radio.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BluetoothRadioOffTest {

    @Test
    fun shouldStopServiceForBluetoothState_onlyStopsOnTurningOffOrOff() {
        assertTrue(WhoopConnectionService.shouldStopServiceForBluetoothState(BluetoothAdapter.STATE_TURNING_OFF))
        assertTrue(WhoopConnectionService.shouldStopServiceForBluetoothState(BluetoothAdapter.STATE_OFF))
        assertFalse(WhoopConnectionService.shouldStopServiceForBluetoothState(BluetoothAdapter.STATE_ON))
        assertFalse(WhoopConnectionService.shouldStopServiceForBluetoothState(BluetoothAdapter.STATE_TURNING_ON))
        assertFalse(WhoopConnectionService.shouldStopServiceForBluetoothState(BluetoothAdapter.ERROR))
    }

    @Test
    fun onBluetoothRadioOff_clearsScanningEvenWithoutOpenGatt() {
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        @Suppress("UNCHECKED_CAST")
        val stateFlow = BleTestAccess.getField<MutableStateFlow<LiveState>>(client, "_state")

        stateFlow.value = stateFlow.value.copy(scanning = true, connected = false, statusNote = "Scanning…")

        client.onBluetoothRadioOff()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertFalse("scanning must clear on Bluetooth radio off", client.state.value.scanning)
        assertFalse(client.state.value.connected)
        assertEquals("Bluetooth is off.", client.state.value.statusNote)

        val intentional = BleTestAccess.getField<Boolean>(client, "intentionalDisconnect")
        assertTrue("radio off must mark disconnect intentional to suppress auto-reconnect", intentional)
    }

    @Test
    fun onBluetoothRadioOff_tearsDownConnectedStateAndClearsLiveHr() {
        val client = WhoopBleClient(RuntimeEnvironment.getApplication(), bleLooper = Looper.getMainLooper())
        @Suppress("UNCHECKED_CAST")
        val stateFlow = BleTestAccess.getField<MutableStateFlow<LiveState>>(client, "_state")

        stateFlow.value = stateFlow.value.copy(
            connected = true,
            bonded = true,
            streamingLiveHR = true,
        )
        client.publishExternalLiveHr(68, listOf(880))
        assertEquals(68, client.keptHeart()?.bpm)

        client.onBluetoothRadioOff()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertFalse(client.state.value.connected)
        assertFalse(client.state.value.streamingLiveHR)
        assertNull("the last heart rate ends with the link", client.keptHeart())
        assertEquals("Bluetooth is off.", client.state.value.statusNote)
    }
}
