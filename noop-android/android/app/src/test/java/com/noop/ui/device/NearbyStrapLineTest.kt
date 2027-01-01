package com.noop.ui.device

import com.noop.ble.LiveState
import com.noop.ble.WhoopBleClient.DiscoveredWhoop
import com.noop.ui.StrapStatusChrome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A page says what it knows of a strap, and a number that stands for "not known" is none. */
class NearbyStrapLineTest {
    @Test fun aStrapThatIsConnectedAlreadyHasNoSignalInTheList() {
        fun near(rssi: Int) = howNear(DiscoveredWhoop(address = "AA", name = null, rssi = rssi))
        assertEquals("Connected already", near(0))
        assertEquals(listOf("Close", "Near", "Far"), listOf(-60, -72, -90).map(::near))
    }

    @Test fun thePagesHearWhetherTheLastSyncWasLookedUp() {
        assertFalse(StrapStatusChrome.from(LiveState()).isSyncRead)
        assertTrue(StrapStatusChrome.from(LiveState(syncStampsRead = true)).isSyncRead)
    }
}
