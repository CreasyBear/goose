package com.noop.ui.device

import android.app.Instrumentation
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.noop.TestBleApplication
import com.noop.ble.gatt.GattOps
import com.noop.ingest.HealthConnectWriter
import com.noop.prefs.NoopPrefs
import com.noop.ui.AppViewModel
import com.noop.ui.designsystem.GooseTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * DESIGN-SPEC-R5 §6.1: no outbound Steps or Active energy, and no `Broadcast from the strap` switch (119 + 14 is a
 * standing hard block, so the switch could never do what it said). The phone's own HR broadcast stays.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = TestBleApplication::class)
class DataSourcesTest {

    @get:Rule val compose = createComposeRule()

    private val steps = HealthPermission.getWritePermission(StepsRecord::class)
    private val activeKcal = HealthPermission.getWritePermission(ActiveCaloriesBurnedRecord::class)

    @Test
    fun `no write grant Data Sources can ask for covers steps or active energy`() {
        val asked = HealthConnectWriter.PERMISSIONS + HealthConnectWriter.EXERCISE_PERMISSIONS +
            HealthConnectWriter.VO2MAX_PERMISSIONS + HealthConnectWriter.EXERCISE_ROUTE_PERMISSIONS
        assertFalse(steps in asked)
        assertFalse(activeKcal in asked)
        // What stays: VO2 max and the route are still asked for.
        assertTrue(HealthConnectWriter.VO2MAX_PERMISSIONS.isNotEmpty())
        assertTrue(HealthConnectWriter.EXERCISE_ROUTE_PERMISSIONS.isNotEmpty())
    }

    @Test
    fun `the page state carries no strap broadcast control`() {
        val fields = DataSourcesState::class.java.declaredFields.map { it.name }
        assertTrue(fields.none { it.contains("strapHrBroadcast", ignoreCase = true) })
        assertTrue("hrBroadcast" in fields)
    }

    @Test
    fun `the screen keeps the phone broadcast and drops the strap one`() {
        val host = RuntimeEnvironment.getApplication()
        val app = Instrumentation.newApplication(TestBleApplication::class.java, host) as TestBleApplication
        NoopPrefs.of(app).edit().clear().commit()
        val radioWrites = mutableListOf<ByteArray>()
        app.ble.assembly.link.gattOps = object : GattOps {
            override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Boolean {
                radioWrites += value.copyOf()
                return true
            }
            override fun writeDescriptorCompat(descriptor: BluetoothGattDescriptor, value: ByteArray) = true
            override fun readCharacteristicCompat(ch: BluetoothGattCharacteristic) = true
            override fun setCharacteristicNotificationCompat(ch: BluetoothGattCharacteristic, enable: Boolean) = true
            override fun requestMtuCompat(mtu: Int) = true
            override fun readRemoteRssiCompat() = true
            override fun discoverServicesCompat() = true
            override fun requestConnectionPriorityCompat(priority: Int) = true
            override fun setPreferredPhyCompat(txPhy: Int, rxPhy: Int, phyOptions: Int) {}
        }

        val store = ViewModelStore()
        try {
            val vm = ViewModelProvider(store, object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = AppViewModel(app) as T
            })[AppViewModel::class.java]

            compose.setContent {
                GooseTheme {
                    GooseDataSourcesScreenContent(
                        viewModel = vm,
                        onBack = {},
                        initialCounts = DataSourceCounts(14, 3, 0, 0, 7, 1, 0, 0, 0, 0),
                    )
                }
            }
            compose.waitForIdle()
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Broadcast from this phone"))

            // Positive: phone broadcast control is present and persists only the phone preference with zero strap radio writes.
            compose.onNodeWithText("Broadcast from this phone").assertIsDisplayed()
            compose.onAllNodesWithText("Broadcast from the strap").assertCountEquals(0)
            vm.setHrBroadcast(true)
            compose.waitForIdle()
            assertTrue(NoopPrefs.hrBroadcast(app))
            assertTrue("Phone broadcast preference must never trigger a strap radio write", radioWrites.isEmpty())

            // Negative control: disable phone broadcast; no strap broadcast control appears or reuses the phone setting.
            vm.setHrBroadcast(false)
            compose.waitForIdle()
            assertFalse(NoopPrefs.hrBroadcast(app))
            compose.onAllNodesWithText("Broadcast from the strap").assertCountEquals(0)
            assertTrue(radioWrites.isEmpty())
        } finally {
            store.clear()
            app.onTerminate()
        }
    }
}
