package com.noop.ble.gatt

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.os.Handler
import android.os.Looper
import com.noop.ble.clock.LinkClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Direct unit tests for `:ble-gatt`'s internal [GattOperationQueue] and [LinkClock] deadlines. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class GattQueueUnitTest {
    @Test
    fun silentReadSuppressionResetsOnOwnerChangeAndRetiresOnTimeout() {
        var nowMs = 1_000L
        val retired = mutableListOf<Int>()
        val queue = GattOperationQueue(
            handler = Handler(Looper.getMainLooper()),
            writeOrDescriptorActive = { false },
            retire = { _, gen -> retired += gen },
            clock = LinkClock { nowMs },
        )
        val charUuid = UUID.fromString("00002a29-0000-1000-8000-00805f9b34fb")
        val ch = android.bluetooth.BluetoothGattCharacteristic(charUuid, 0, 0)
        val gatt = org.robolectric.Shadows.shadowOf(
            BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:11"),
        ).let {
            BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:11")
                .connectGatt(org.robolectric.RuntimeEnvironment.getApplication(), false, object : android.bluetooth.BluetoothGattCallback() {})
        }

        queue.selectOwner("dev-1", "AA:BB:CC:DD:EE:11")
        assertTrue(queue.allowsRead(charUuid))
        assertTrue(queue.submit(gatt, 1, GattOpKind.READ, ch, 1_000L) { true })
        nowMs += 1_000L
        ShadowLooper.idleMainLooper(1_000, TimeUnit.MILLISECONDS)
        assertEquals(listOf(1), retired)

        queue.reset()
        assertTrue(queue.allowsRead(charUuid))
        assertTrue(queue.submit(gatt, 2, GattOpKind.READ, ch, 1_000L) { true })
        nowMs += 1_000L
        ShadowLooper.idleMainLooper(1_000, TimeUnit.MILLISECONDS)
        assertEquals(listOf(1, 2), retired)
        assertFalse("2 silent timeouts suppress optional read", queue.allowsRead(charUuid))

        queue.selectOwner("dev-2", "AA:BB:CC:DD:EE:22")
        assertTrue("Switching owner clears silent read suppression", queue.allowsRead(charUuid))
        queue.reset()
        assertNull(queue.activeKind)
    }

    @Test
    fun optionalBatteryAndRssiTimeoutsReleaseSlotDrainDeferredAndNeverRetire() {
        var nowMs = 1_000L
        val retired = mutableListOf<Int>()
        val optionalTimeouts = mutableListOf<Pair<Int, GattOpKind>>()
        val queue = GattOperationQueue(
            handler = Handler(Looper.getMainLooper()),
            writeOrDescriptorActive = { false },
            retire = { _, gen -> retired += gen },
            clock = LinkClock { nowMs },
            onOptionalReadTimeout = { _, gen, kind -> optionalTimeouts += gen to kind },
        )
        val batteryUuid = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
        val batteryChar = android.bluetooth.BluetoothGattCharacteristic(batteryUuid, 0, 0)
        val gatt = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:11")
            .connectGatt(org.robolectric.RuntimeEnvironment.getApplication(), false, object : android.bluetooth.BluetoothGattCallback() {})

        queue.selectOwner("dev-1", "AA:BB:CC:DD:EE:11")
        var drained = 0
        // 1st BATTERY timeout: releases slot, drains deferred op, does NOT retire link.
        assertTrue(queue.submit(gatt, 1, GattOpKind.BATTERY, batteryChar, 1_000L) { true })
        assertTrue(queue.defer("deferred-after-battery") { drained++ })
        nowMs += 1_000L
        ShadowLooper.idleMainLooper(1_000, TimeUnit.MILLISECONDS)
        assertTrue("BATTERY timeout must never retire link", retired.isEmpty())
        assertEquals(listOf(1 to GattOpKind.BATTERY), optionalTimeouts)
        assertNull("queue slot must be released after optional timeout", queue.activeKind)
        assertEquals("deferred op must drain after optional timeout", 1, drained)
        assertTrue("1 silent timeout still allows 2nd attempt", queue.allowsRead(batteryUuid))

        // 2nd BATTERY timeout: suppresses further reads for batteryUuid, still NEVER retires.
        assertTrue(queue.submit(gatt, 1, GattOpKind.BATTERY, batteryChar, 1_000L) { true })
        nowMs += 1_000L
        ShadowLooper.idleMainLooper(1_000, TimeUnit.MILLISECONDS)
        assertTrue("2nd BATTERY timeout must still never retire link", retired.isEmpty())
        assertFalse("2 silent BATTERY timeouts suppress future reads", queue.allowsRead(batteryUuid))

        // 2 RSSI timeouts: release slot, drain deferred op, suppress RSSI, NEVER retire link.
        repeat(2) { attempt ->
            assertTrue(queue.allowsRead(null))
            assertTrue(queue.submit(gatt, 1, GattOpKind.RSSI, null, 1_000L) { true })
            assertTrue(queue.defer("deferred-after-rssi-$attempt") { drained++ })
            nowMs += 1_000L
            ShadowLooper.idleMainLooper(1_000, TimeUnit.MILLISECONDS)
        }
        assertTrue("RSSI timeouts must never retire link", retired.isEmpty())
        assertEquals(3, drained)
        assertFalse("2 silent RSSI timeouts suppress future reads", queue.allowsRead(null))
        assertEquals(
            listOf(
                1 to GattOpKind.BATTERY,
                1 to GattOpKind.BATTERY,
                1 to GattOpKind.RSSI,
                1 to GattOpKind.RSSI,
            ),
            optionalTimeouts,
        )

        // Mandatory LOCAL_WRITE timeout MUST still retire the link.
        assertTrue(queue.submit(gatt, 1, GattOpKind.LOCAL_WRITE, batteryChar, 1_000L) { true })
        nowMs += 1_000L
        ShadowLooper.idleMainLooper(1_000, TimeUnit.MILLISECONDS)
        assertEquals("mandatory LOCAL_WRITE timeout must still retire", listOf(1), retired)
        queue.reset()
    }
}
