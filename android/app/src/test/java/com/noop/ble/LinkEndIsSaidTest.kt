package com.noop.ble

import android.app.Application
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothProfile
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLooper

/** A link that has ended is not shown as one that is there, and neither is what it said last. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LinkEndIsSaidTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()

    @Test fun aBandThatDropsIsNotConnectedAnyMore() {
        val client = WhoopBleClient(context, bleLooper = Looper.getMainLooper())
        val band = HuamiHrSource(context, "band", { hr, contact -> client.publishExternalLiveHr(hr, emptyList(), contact) },
            onLinkEnded = client::publishExternalLinkEnded)
        client.publishExternalLiveHr(64, emptyList())
        client.publishExternalBattery(80)
        assertTrue(client.state.value.connected)

        val gatt = Shadow.newInstanceOf(BluetoothGatt::class.java)
        HuamiHrSource::class.java.getDeclaredField("gatt").apply { isAccessible = true }.set(band, gatt)
        HuamiHrSource::class.java.getDeclaredMethod(
            "connectionChanged", BluetoothGatt::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
        ).apply { isAccessible = true }.invoke(band, gatt, 8, BluetoothProfile.STATE_DISCONNECTED)
        ShadowLooper.idleMainLooper()
        assertFalse(client.state.value.connected)
        assertFalse(client.state.value.streamingLiveHR)
        assertNull("its level is not said without its time", client.state.value.batteryNow)
    }

    /** The notification and the widget have no room for the time of a level. */
    @Test fun aBatteryLevelOfALinkThatEndedIsOldUntilTheNextOneSaysOne() {
        val live = LiveState(batteryPct = 62.0)
        assertEquals(62, NotificationLiveSlice.from(live).batteryPctRounded)
        assertEquals("taken off the wrist, and the link goes on", 62, NotificationLiveSlice.from(live.clearedBiometrics()).batteryPctRounded)
        val ended = live.linkEnded()
        assertNull(NotificationLiveSlice.from(ended).batteryPctRounded)
        assertEquals("a page that says its time still has it", 62.0, ended.batteryPct)
        assertNull("connected again, and nothing said yet", NotificationLiveSlice.from(ended.copy(connected = true)).batteryPctRounded)

        val client = WhoopBleClient(context, bleLooper = Looper.getMainLooper())
        client.assembly.projection._state.value = ended
        client.assembly.setBattery(61.0)
        assertEquals(61, NotificationLiveSlice.from(client.state.value).batteryPctRounded)
    }
}
