package com.noop.ui.device

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import com.noop.TestBleApplication
import com.noop.alarm.SmartAlarmStore
import com.noop.alarm.WindDownStore
import com.noop.analytics.NapPrefs
import com.noop.biohack.format.GooseStrapState
import com.noop.ble.StressNudgeTargets
import com.noop.ble.WhoopBleClient
import com.noop.ble.checkInEngineConfig
import com.noop.ble.connectToDevice
import com.noop.ble.gatt.GattOps
import com.noop.ble.gatt.GattQueue
import com.noop.ble.maybeBuzzInactivity
import com.noop.ble.strapBuzzAllowed
import com.noop.ble.stressNudgeTargets
import com.noop.data.GravitySample
import com.noop.data.StoreWhoopDao
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import com.noop.domain.GooseSessionClocks
import com.noop.domain.StressNudgeCenter
import com.noop.notif.CallAlertController
import com.noop.notif.CallAlertSource
import com.noop.prefs.BiofeedbackPrefs
import com.noop.prefs.InactivityPrefs
import com.noop.prefs.NoopPrefs
import com.noop.prefs.NotifPrefs
import com.noop.protocol.CommandNumber
import com.noop.protocol.Framing
import com.noop.ui.designsystem.GooseTheme
import java.time.Instant
import java.time.LocalDate
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/**
 * Behavioral verification of Wrist alerts, master/quiet-hours strap-buzz gates across inactivity,
 * phone/VoIP call notifications, stress check-in decoupling, and retired fertile reminder removal.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = TestBleApplication::class)
class WristAlertPrefsCoverageTest {

    @get:Rule val compose = createComposeRule()

    // InactivityPrefs resolves quiet hours with the device's offset at the event instant.
    private val zone = TimeZone.getDefault().toZoneId()
    private fun alertMoment(hour: Int, minute: Int): Instant =
        LocalDate.of(2026, 12, 16).atTime(hour, minute).atZone(zone).toInstant()

    private fun assertBuzz(frame: ByteArray, loops: Int) {
        // Only the WHOOP 4 sequence byte depends on which handshake commands preceded the alert.
        val expected = Framing.buildCommand(
            CommandNumber.RUN_HAPTICS_PATTERN, byteArrayOf(2, loops.toByte(), 0, 0, 0), seq = frame[5].toInt(),
        )
        assertArrayEquals(expected, frame)
    }

    private class RecordingOps(
        private val gatt: BluetoothGatt,
        private val callback: BluetoothGattCallback,
        val writes: MutableList<ByteArray>,
    ) : GattOps {
        private val handler = Handler(Looper.getMainLooper())

        override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Boolean {
            writes += value.copyOf()
            handler.post { callback.onCharacteristicWrite(gatt, ch, BluetoothGatt.GATT_SUCCESS) }
            return true
        }
        override fun writeDescriptorCompat(descriptor: BluetoothGattDescriptor, value: ByteArray): Boolean {
            handler.post { callback.onDescriptorWrite(gatt, descriptor, BluetoothGatt.GATT_SUCCESS) }
            return true
        }
        override fun readCharacteristicCompat(ch: BluetoothGattCharacteristic) = true
        override fun setCharacteristicNotificationCompat(ch: BluetoothGattCharacteristic, enable: Boolean) = true
        override fun requestMtuCompat(mtu: Int): Boolean =
            handler.post { callback.onMtuChanged(gatt, mtu, BluetoothGatt.GATT_SUCCESS) }
        override fun readRemoteRssiCompat(): Boolean =
            handler.post { callback.onReadRemoteRssi(gatt, -55, BluetoothGatt.GATT_SUCCESS) }
        override fun discoverServicesCompat(): Boolean {
            if (!gatt.discoverServices()) return false
            return handler.post { callback.onServicesDiscovered(gatt, BluetoothGatt.GATT_SUCCESS) }
        }
        override fun requestConnectionPriorityCompat(priority: Int) = true
        override fun setPreferredPhyCompat(txPhy: Int, rxPhy: Int, phyOptions: Int) {}
    }

    private fun attachConnectedWhoop4(client: WhoopBleClient, writes: MutableList<ByteArray>) {
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:93")
        shadowOf(device).setBondState(BluetoothDevice.BOND_BONDED)
        client.assembly.connectToDevice(device, autoConnect = false, alreadyAuthorised = true)
        val gatt = checkNotNull(client.assembly.link.gatt)
        val callback = client.assembly.decoder.gattCallback
        val cccdUuid = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        val svc = BluetoothGattService(WhoopBleClient.WHOOP4_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        svc.addCharacteristic(
            BluetoothGattCharacteristic(
                UUID.fromString("61080002-8d6d-82b8-614a-1c8cb0f8dcc6"),
                BluetoothGattCharacteristic.PROPERTY_WRITE,
                0,
            ),
        )
        for (u in listOf(
            UUID.fromString("61080003-8d6d-82b8-614a-1c8cb0f8dcc6"),
            UUID.fromString("61080004-8d6d-82b8-614a-1c8cb0f8dcc6"),
            UUID.fromString("61080005-8d6d-82b8-614a-1c8cb0f8dcc6"),
        )) {
            val ch = BluetoothGattCharacteristic(u, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
            ch.addDescriptor(BluetoothGattDescriptor(cccdUuid, 0))
            svc.addCharacteristic(ch)
        }
        shadowOf(gatt).addDiscoverableService(svc)
        client.assembly.link.gattOps = RecordingOps(gatt, callback, writes)
        callback.onConnectionStateChange(gatt, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED)
        // Discovery and the encrypted write follow the queued MTU exchange.
        ShadowLooper.idleMainLooper(GattQueue.MTU_SETTLE_MS, TimeUnit.MILLISECONDS)
        assertTrue(client.state.value.connected)
        assertTrue(client.state.value.bonded)
        assertTrue(client.state.value.encryptedBond)
        assertTrue(client.state.value.linkEstablished)
        writes.clear()
    }

    @Before
    fun setUp() {
        val ctx = RuntimeEnvironment.getApplication()
        NoopPrefs.of(ctx).edit().clear().commit()
        ctx.getSharedPreferences("noop_notif_prefs", 0).edit().clear().commit()
        ctx.getSharedPreferences("noop_inactivity_prefs", 0).edit().clear().commit()
        StressNudgeCenter.dismiss()
        CallAlertController.stopAll()
    }

    @Test
    fun everyWristAlertSwitchWritesAGateThatProductionReads() {
        val ctx = RuntimeEnvironment.getApplication()

        WristAlert.Calls.turn(ctx, true)
        assertTrue(NotifPrefs.getBool(ctx, NotifPrefs.MASTER, false))
        assertTrue(NotifPrefs.getBool(ctx, NotifPrefs.CALLS_MASTER, false))
        assertTrue(InactivityPrefs.config(ctx).notificationsMasterOn)

        WristAlert.Apps.turn(ctx, true)
        assertTrue(NotifPrefs.getBool(ctx, NotifPrefs.ALL_OTHER, false))

        WristAlert.SittingStill.turn(ctx, true)
        InactivityPrefs.setInt(ctx, InactivityPrefs.THRESHOLD_MIN, 60)
        InactivityPrefs.setBool(ctx, InactivityPrefs.ACTIVE_HOURS_ENABLED, false)
        val inactivityCfg = InactivityPrefs.config(ctx)
        assertTrue(inactivityCfg.enabled)
        assertEquals(60, inactivityCfg.thresholdMinutes)
        assertFalse(inactivityCfg.activeHoursEnabled)

        WristAlert.Stress.turn(ctx, true)
        val stressCfg = BiofeedbackPrefs.stressConfig(ctx)
        assertTrue(stressCfg.enabled && stressCfg.autoNudge)
        assertTrue(WristAlert.entries.all { it.isOn(ctx) })

        NoopPrefs.setBatteryAlerts(ctx, false)
        assertFalse(NoopPrefs.batteryAlerts(ctx))
    }

    @Test
    fun wristAlertsHoldsOnlyStrapBuzzes() {
        val ctx = RuntimeEnvironment.getApplication()
        BiofeedbackPrefs.setQuietHoursEnabled(ctx, false)
        NoopPrefs.setBatteryAlerts(ctx, true)
        NoopPrefs.setPredictiveBatteryAlerts(ctx, true)

        WristAlert.Calls.turn(ctx, true)
        WristAlert.Apps.turn(ctx, true)
        WristAlert.SittingStill.turn(ctx, true)
        WristAlert.Stress.turn(ctx, true)

        assertFalse("Wrist alerts must not mutate Stress screen check-in quiet hours", BiofeedbackPrefs.stressConfig(ctx).quietHoursEnabled)
        assertTrue("Wrist alerts must not mutate Settings battery alerts", NoopPrefs.batteryAlerts(ctx))
        assertTrue(NoopPrefs.predictiveBatteryAlerts(ctx))
    }

    @Test
    fun everyStrapBuzzReaderChecksMasterAndQuietHours() {
        val ctx = RuntimeEnvironment.getApplication()
        val fixedDaytime = alertMoment(14, 0)
        val fixedQuietNight = alertMoment(23, 30)

        fun sedentaryRepo(untilSec: Long, evaluation: CompletableDeferred<Job>): WhoopRepository {
            val samples = ((untilSec - 3_600L)..untilSec step 10L).map { ts ->
                GravitySample(deviceId = "whoop-inactivity", ts = ts, x = 0.0, y = 0.0, z = 1.0)
            }
            val dao = object : WhoopDao by StoreWhoopDao() {
                override suspend fun gravitySamples(deviceId: String, from: Long, to: Long, limit: Int): List<GravitySample> {
                    evaluation.complete(currentCoroutineContext().job)
                    return samples.filter { it.deviceId == deviceId && it.ts in from..to }.take(limit)
                }
            }
            return WhoopRepository(dao)
        }

        fun runInactivityCheck(at: Instant, masterOn: Boolean): List<ByteArray> {
            ctx.getSharedPreferences("noop_inactivity_prefs", 0).edit().clear().commit()
            WristAlert.SittingStill.turn(ctx, true)
            NotifPrefs.setBool(ctx, NotifPrefs.MASTER, masterOn)
            NotifPrefs.setBool(ctx, NotifPrefs.QUIET, true)
            NotifPrefs.setInt(ctx, NotifPrefs.QUIET_START, 22 * 60)
            NotifPrefs.setInt(ctx, NotifPrefs.QUIET_END, 7 * 60)
            InactivityPrefs.setBool(ctx, InactivityPrefs.ACTIVE_HOURS_ENABLED, false)
            InactivityPrefs.setInt(ctx, InactivityPrefs.THRESHOLD_MIN, 30)

            val writes = mutableListOf<ByteArray>()
            GooseSessionClocks.withScoped(GooseSessionClocks.fixed(at, zone)) {
                val evaluation = CompletableDeferred<Job>()
                val client = WhoopBleClient(
                    ctx,
                    sedentaryRepo(at.epochSecond, evaluation),
                    deviceId = "whoop-inactivity",
                    bleLooper = Looper.getMainLooper(),
                )
                try {
                    attachConnectedWhoop4(client, writes)
                    client.assembly.maybeBuzzInactivity()
                    // Saving the de-dup state precedes posting the haptic. Wait for both before draining BLE.
                    runBlocking { withTimeout(3_000L) { evaluation.await().join() } }
                    ShadowLooper.idleMainLooper()
                    assertEquals(at.epochSecond, InactivityPrefs.state(ctx).lastProcessedGravityTs)
                } finally {
                    client.shutdown()
                    ShadowLooper.idleMainLooper()
                }
            }
            return writes
        }

        // Positive: master enabled and outside quiet window -> eligible inactivity event writes wrist buzz once and records state.
        val daytimeWrites = runInactivityCheck(at = fixedDaytime, masterOn = true)
        assertEquals("Expected one wrist haptic outside quiet hours with master on", 1, daytimeWrites.size)
        assertBuzz(daytimeWrites.single(), InactivityPrefs.buzzLoops(ctx))
        assertTrue(InactivityPrefs.state(ctx).lastProcessedGravityTs > 0L)

        // Negative control 1: toggle master off -> suppresses wrist action completely.
        val masterOffWrites = runInactivityCheck(at = fixedDaytime, masterOn = false)
        assertTrue("Master off must suppress inactivity wrist write", masterOffWrites.isEmpty())

        // Negative control 2: master on, but move the same sedentary event inside quiet hours -> suppresses wrist action.
        val quietWrites = runInactivityCheck(at = fixedQuietNight, masterOn = true)
        assertTrue("Quiet hours must suppress inactivity wrist write", quietWrites.isEmpty())
    }

    @Test
    fun theStrapBuzzGateFollowsMasterAndQuietHours() {
        val ctx = RuntimeEnvironment.getApplication()
        NotifPrefs.setBool(ctx, NotifPrefs.MASTER, false)
        assertFalse(strapBuzzAllowed(ctx))
        NotifPrefs.setBool(ctx, NotifPrefs.MASTER, true)
        assertTrue(strapBuzzAllowed(ctx))
        NotifPrefs.setBool(ctx, NotifPrefs.QUIET, true)
        NotifPrefs.setInt(ctx, NotifPrefs.QUIET_START, 0)
        NotifPrefs.setInt(ctx, NotifPrefs.QUIET_END, 24 * 60)
        assertFalse("a quiet time covering the whole day silences the stress nudge too", strapBuzzAllowed(ctx))
    }

    @Test
    fun theNotificationListenerAndCallControllerCheckMasterAndQuietHoursBeforeEveryBuzz() {
        val app = RuntimeEnvironment.getApplication() as TestBleApplication
        val writes = mutableListOf<ByteArray>()
        attachConnectedWhoop4(app.ble, writes)

        try {
            NotifPrefs.setBool(app, NotifPrefs.WORN, false)
            WristAlert.Calls.turn(app, true)
            assertTrue(NotifPrefs.getBool(app, NotifPrefs.CALLS_MASTER, false))
            assertTrue(NotifPrefs.getBool(app, NotifPrefs.CALLS_PHONE, false))
            assertTrue(NotifPrefs.getBool(app, NotifPrefs.CALLS_VOIP, false))

            // 1. Positive: master on and quiet hours off -> both phone and VoIP call sources emit peripheral buzz once.
            NotifPrefs.setBool(app, NotifPrefs.QUIET, false)

            assertTrue(CallAlertController.start(app, CallAlertSource.PHONE, "call-pos-phone"))
            ShadowLooper.idleMainLooper()
            assertEquals("Phone call with master on and quiet off must emit one buzz", 1, writes.size)
            assertBuzz(writes.single(), NotifPrefs.callLoops(app))
            CallAlertController.stopAll()
            writes.clear()

            assertTrue(CallAlertController.start(app, CallAlertSource.VOIP, "call-pos-voip"))
            ShadowLooper.idleMainLooper()
            assertEquals("VoIP call with master on and quiet off must emit one buzz", 1, writes.size)
            assertBuzz(writes.single(), NotifPrefs.callLoops(app))
            CallAlertController.stopAll()
            writes.clear()

            // 2. Negative control A: switch only MASTER off -> wrist write stays zero.
            NotifPrefs.setBool(app, NotifPrefs.MASTER, false)
            CallAlertController.start(app, CallAlertSource.PHONE, "call-neg-master")
            ShadowLooper.idleMainLooper()
            assertEquals("Master off must suppress call buzz", 0, writes.size)
            CallAlertController.stopAll()

            // 3. Negative control B: restore MASTER on and turn full-day quiet hours on -> wrist write stays zero.
            NotifPrefs.setBool(app, NotifPrefs.MASTER, true)
            NotifPrefs.setBool(app, NotifPrefs.QUIET, true)
            NotifPrefs.setInt(app, NotifPrefs.QUIET_START, 0)
            NotifPrefs.setInt(app, NotifPrefs.QUIET_END, 24 * 60)
            CallAlertController.start(app, CallAlertSource.VOIP, "call-neg-quiet")
            ShadowLooper.idleMainLooper()
            assertEquals("Quiet hours must suppress VoIP call buzz", 0, writes.size)
        } finally {
            CallAlertController.stopAll()
            app.ble.disconnect()
            ShadowLooper.idleMainLooper()
        }
    }

    @Test
    fun theStressCheckInCardIsDecoupledFromTheStrapBuzz() {
        val ctx = RuntimeEnvironment.getApplication()
        val quietMoment = alertMoment(23, 15)
        val activeMoment = alertMoment(15, 15)

        NotifPrefs.setBool(ctx, NotifPrefs.MASTER, true)
        NotifPrefs.setBool(ctx, NotifPrefs.QUIET, true)
        NotifPrefs.setInt(ctx, NotifPrefs.QUIET_START, 22 * 60)
        NotifPrefs.setInt(ctx, NotifPrefs.QUIET_END, 7 * 60)
        WristAlert.Stress.turn(ctx, true)
        val cfg = BiofeedbackPrefs.stressConfig(ctx)
        assertTrue(checkInEngineConfig(cfg).autoNudge)

        // Positive: during strap quiet hours, a stress threshold crossing presents the local check-in card while writing zero wrist buzz.
        val quietTargets = stressNudgeTargets(cfg, strapBuzzAllowed(ctx, quietMoment.epochSecond))
        assertEquals(StressNudgeTargets(card = true, buzz = false), quietTargets)
        if (quietTargets.card) {
            StressNudgeCenter.present(fastRMSSD = 22.0, baselineRMSSD = 54.0, firedAtMs = quietMoment.toEpochMilli())
        }
        assertNotNull(StressNudgeCenter.pending.value)
        assertEquals(22.0, StressNudgeCenter.pending.value!!.fastRMSSD!!, 1e-6)
        StressNudgeCenter.dismiss()
        assertNull(StressNudgeCenter.pending.value)

        // Negative control: move only the event timestamp outside quiet hours -> same local check-in card WITH eligible wrist buzz.
        val activeTargets = stressNudgeTargets(cfg, strapBuzzAllowed(ctx, activeMoment.epochSecond))
        assertEquals(StressNudgeTargets(card = true, buzz = true), activeTargets)
        assertEquals(StressNudgeTargets(card = false, buzz = false), stressNudgeTargets(cfg.copy(enabled = false), strapAllowed = true))
    }

    @Test
    fun anAlertThatStoodAsOffDoesNotComeOnWithAnother() {
        val ctx = RuntimeEnvironment.getApplication()
        NotifPrefs.setBool(ctx, NotifPrefs.MASTER, false)
        NotifPrefs.setBool(ctx, NotifPrefs.ALL_OTHER, true)
        assertFalse(WristAlert.Apps.isOn(ctx))
        WristAlert.Calls.turn(ctx, true)
        assertTrue(WristAlert.Calls.isOn(ctx))
        assertFalse(WristAlert.Apps.isOn(ctx))
        WristAlert.Calls.turn(ctx, false)
        assertFalse("the last one takes the switch with it", NotifPrefs.getBool(ctx, NotifPrefs.MASTER, false))
    }

    @Test
    fun napDetectionHasItsSwitchOnTheNapsPage() {
        val ctx = RuntimeEnvironment.getApplication()
        assertFalse(NapPrefs.enabled(ctx))
        NapPrefs.setEnabled(ctx, true)
        assertTrue(NapPrefs.enabled(ctx))
        assertTrue(NapPrefs.config(ctx).enabled)
        NapPrefs.setEnabled(ctx, false)
        assertFalse(NapPrefs.config(ctx).enabled)
    }

    @Test
    fun theDeadFertileReminderIsGone() {
        val ctx = RuntimeEnvironment.getApplication()
        val cycleDay = LocalDate.of(2026, 12, 16)

        // Mount More settings surface for the synthetic cycle day: no retired fertile/ovulation reminder row or switch exists.
        compose.setContent {
            GooseTheme {
                GooseMorePage(
                    strap = GooseStrapState.NonePaired,
                    synced = null,
                    reads = MoreReads(),
                    settings = MoreSettings(),
                    version = "0.3.0",
                    today = cycleDay,
                    isSample = false,
                    actions = GooseMoreActions(
                        onOpenDataSources = {}, onOpenDevices = {}, onOpenStrapHub = {}, onOpenSleepPlanner = {},
                        onOpenWristAlerts = {}, onOpenLocalBackup = {}, onOpenProfile = {}, onOpenHealthMonitor = {},
                        onOpenBehaviours = {}, onOpenBloodworkVault = {}, onOpenLab = {}, onOpenHealthspan = {},
                        onOpenSettings = {}, onOpenAbout = {}, onOpenDiagnostics = {}, onOpenEcg = {},
                        onTrySampleData = {}, onExitSampleData = {},
                    ),
                    openStrap = {},
                    listState = rememberLazyListState(),
                )
            }
        }
        compose.waitForIdle()
        compose.onAllNodesWithText("Fertile", substring = true, ignoreCase = true).assertCountEquals(0)
        compose.onAllNodesWithText("Ovulation", substring = true, ignoreCase = true).assertCountEquals(0)
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag("more.sleepPlanner"))
        compose.onNodeWithText("Sleep planner").assertIsDisplayed()
        compose.onAllNodesWithText("Fertile", substring = true, ignoreCase = true).assertCountEquals(0)
        compose.onAllNodesWithText("Ovulation", substring = true, ignoreCase = true).assertCountEquals(0)
        assertEquals(LocalDate.of(2026, 12, 16), cycleDay)

        // Negative control: enable a supported bedtime / smart-alarm reminder on the same profile and observe scheduled state.
        val windDown = WindDownStore.from(ctx)
        val smartAlarm = SmartAlarmStore.from(ctx)
        assertFalse(windDown.enabled)
        windDown.enabled = true
        windDown.sleepNeedMinutes = 480
        smartAlarm.enabled = true
        smartAlarm.targetMinutes = 7 * 60
        assertTrue("Supported bedtime reminder must persist and remain observable", WindDownStore.from(ctx).enabled)
        assertFalse(WindDownStore.from(ctx).isSleepNeedAutoInferred)
        assertEquals(480, WindDownStore.from(ctx).sleepNeedMinutes)
        assertTrue(SmartAlarmStore.from(ctx).enabled)
        assertEquals(7 * 60, SmartAlarmStore.from(ctx).targetMinutes)
    }

    @Test
    fun thePredictiveBatterySwitchIsNoLongerInert() {
        val ctx = RuntimeEnvironment.getApplication()
        assertTrue("default stays on, as it was when collapsed", NoopPrefs.predictiveBatteryAlerts(ctx))
        NoopPrefs.setPredictiveBatteryAlerts(ctx, false)
        assertFalse(NoopPrefs.predictiveBatteryAlerts(ctx))
        NoopPrefs.setPredictiveBatteryAlerts(ctx, true)
        NoopPrefs.setBatteryAlerts(ctx, false)
        assertEquals("the forecast stays under the battery alerts switch", false, NoopPrefs.predictiveBatteryAlerts(ctx))
    }

    @Test
    fun inactivityCadenceStaysInItsRange() {
        assertEquals(30, stepInactivity(30, -15))
        assertEquals(60, stepInactivity(45, 15))
        assertEquals(120, stepInactivity(120, 15))
    }
}
