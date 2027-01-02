package com.noop.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.noop.NoopApplication
import com.noop.TestBleApplication
import com.noop.ble.waitUntil
import com.noop.data.DeviceStatus
import com.noop.data.PairedDeviceRow
import com.noop.perf.fakeRegistry
import com.noop.perf.whoopRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The panel a strap is paired in closes at once, so a pairing that failed has to be said afterwards. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestBleApplication::class)
class PairingNoticeTest {
    @get:Rule val viewModels = ViewModelStoreRule()

    private val address = "AA:BB:CC:DD:EE:01"

    /** The strap is stored, and only making it the active one fails. The page said "it is not paired", so it was paired again. */
    @Test fun aStrapThatWasStoredIsNotCalledNotPaired() {
        val app = RuntimeEnvironment.getApplication() as NoopApplication
        val devices = mutableMapOf("my-whoop" to whoopRow("my-whoop", active = true, peripheralId = "AA:BB:CC:DD:EE:00"))
        val registry = fakeRegistry(devices, onPromote = { if (it == "whoop-new") error("device.setActive rejected") })
        NoopApplication::class.java.getDeclaredField("deviceRegistry\$delegate").apply { isAccessible = true }.set(app, lazyOf(registry))
        val vm = ViewModelProvider(
            viewModels.newStore(),
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
            },
        )[AppViewModel::class.java]
        vm.registerWhoopInBackground(whoopRow("whoop-new", active = false, peripheralId = address), replaces = false, makeActive = true)
        waitUntil("the page says so") { vm.pairingNotice.value != null }
        assertEquals("The strap is paired, but Goose does not use it yet. Choose it in the list below, and then Use this device.", vm.pairingNotice.value)
        assertEquals("the one before is the active one again", DeviceStatus.active.name, devices.getValue("my-whoop").status)
    }

    @Test fun whatThePageSaysComesFromTheListOfDevices() {
        val notPaired = "The strap could not be saved, so it is not paired. Pair it again."
        val old = whoopRow("whoop-new", active = false, peripheralId = "AA:BB:CC:DD:EE:02")
        assertEquals(notPaired, pairingWords("whoop-new", address, emptyList()))
        assertEquals("the entry still has the strap before", notPaired, pairingWords("whoop-new", address, listOf(old)))
        assertEquals("archived is not paired", notPaired,
            pairingWords("whoop-new", address, listOf(old.copy(peripheralId = address, status = DeviceStatus.archived.name))))
        val tookOver = whoopRow("my-whoop", active = true, peripheralId = address.lowercase())
        assertTrue(pairingWords("whoop-new", address, listOf(old, tookOver)).startsWith("The strap is paired and is the active one."))
        assertTrue(pairingWords("whoop-new", address, stored = null).startsWith("Goose cannot read its list of devices"))
    }

    /** There is no core in this test, so it cannot let the strap take the entry over. That is not "there is no entry". */
    @Test fun aStrapThatCouldNotReplaceTheOldOneIsNotPairedAsASecondOne() {
        val app = RuntimeEnvironment.getApplication() as NoopApplication
        val vm = ViewModelProvider(
            viewModels.newStore(),
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
            },
        )[AppViewModel::class.java]
        val before = vm.devicesChanged.value
        vm.registerWhoopInBackground(
            PairedDeviceRow(
                id = "whoop-new", brand = "WHOOP", model = "5.0", nickname = null, peripheralId = address,
                sourceKind = "whoop", capabilities = "hr", status = DeviceStatus.paired.name, addedAt = 1L, lastSeenAt = 1L,
            ),
            replaces = true, makeActive = true,
        )
        waitUntil("the page says so") { vm.pairingNotice.value != null }
        assertEquals("The strap could not be saved, so it is not paired. Pair it again.", vm.pairingNotice.value)
        assertEquals("no entry was made", before, vm.devicesChanged.value)
    }
}
