package com.noop.ble

import android.app.Application
import android.content.Context
import android.os.Looper
import com.noop.prefs.NoopPrefs
import com.noop.protocol.AlarmPayload
import com.noop.protocol.DeviceConfigWriteGate
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Whoop5Config
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Item #205 safety: the strap alarm of a 5/MG (66) and its clear (69) go out only as a step of the core, and never by Protocol Probes,
 * every persistent write stays off on a fresh install, and the hard blocks do not move.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class MgStrapAlarmGateTest {

    private lateinit var ctx: Context
    private val gate = MgCommandGate.GateContext(
        deviceId = "synthetic-mg", connectedFamily = DeviceFamily.WHOOP5, isMgAttested = true,
        encryptedBond = true, consentArmed = false, linkGeneration = 1,
    )

    @Before fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
    }

    private fun req(op: Int, payload: ByteArray, intent: MgCommandGate.Intent) = MgCommandGate.CommandRequest(op, payload, intent)

    /** Only a step of the core opens the way, each for its own command. The user's yes is kept there (`StrapAlarm.allow`). */
    @Test fun theSendersGateContextLetsAnAlarmCommandThroughOnlyForAStepOfTheCore() {
        val assembly = WhoopBleClient(ctx as Application, bleLooper = Looper.getMainLooper()).assembly
        val set = req(66, AlarmPayload.build(1_800_000_000_000L), MgCommandGate.Intent.NORMAL_CONTROL)
        val clear = req(MgCommandGate.OPCODE_DISABLE_ALARM, AlarmPayload.disableRev2(), MgCommandGate.Intent.NORMAL_CONTROL)
        fun armed() = assembly.currentMgGateContext(set).consentArmed to assembly.currentMgGateContext(clear).consentArmed
        PuffinExperiment.from(ctx).isEnabled = true
        assertEquals("Protocol Probes alone open nothing", false to false, armed())
        assembly.commands.strapAlarm.current = StrapAlarmWrite(1_800_000_000L)
        assertEquals(true to false, armed())
        assembly.commands.strapAlarm.current = StrapAlarmWrite(null)
        assertEquals(false to true, armed())
    }

    @Test fun setAlarm66AndClear69AreAdmittedOnlyWithConsentWhileReadBack67NeedsNone() {
        val arm = req(66, AlarmPayload.build(1_800_000_000_000L), MgCommandGate.Intent.NORMAL_CONTROL)
        assertEquals(MgCommandGate.Decision.Denied("consent-not-armed:66"), MgCommandGate.evaluateEnqueue(arm, gate))
        assertTrue(MgCommandGate.evaluateEnqueue(arm, gate.copy(consentArmed = true)).allowed)

        val clear = req(MgCommandGate.OPCODE_DISABLE_ALARM, AlarmPayload.disableRev2(), MgCommandGate.Intent.NORMAL_CONTROL)
        assertEquals(MgCommandGate.Decision.Denied("consent-not-armed:69"), MgCommandGate.evaluateEnqueue(clear, gate))
        assertTrue(MgCommandGate.evaluateEnqueue(clear, gate.copy(consentArmed = true)).allowed)
        for (op in listOf(66, 69)) {
            val asStandard = req(op, byteArrayOf(0x02, 0x01), MgCommandGate.Intent.READ_OR_SESSION_STANDARD)
            assertFalse("$op never goes as a standard command", MgCommandGate.evaluateEnqueue(asStandard, gate.copy(consentArmed = true)).allowed)
        }
        val readBack = req(MgCommandGate.OPCODE_GET_ALARM_TIME, byteArrayOf(0x01), MgCommandGate.Intent.READ_OR_SESSION_STANDARD)
        assertTrue(MgCommandGate.evaluateEnqueue(readBack, gate).allowed)
    }

    @Test fun everyPersistentWriteIsOffOnAFreshInstall() {
        assertFalse("ACK 23", NoopPrefs.historyAckEnabled(ctx))
        assertFalse("ECG 119 opt-in", PuffinExperiment.from(ctx).ecgRawData)
        assertFalse("master persistent writes", NoopPrefs.strapSettingWritesEnabled(ctx))
    }

    @Test fun hardBlocksHoldWhateverTheConsent() {
        val armed = gate.copy(consentArmed = true, baselineSnapshotPresent = true)
        for (op in listOf(29, 32, 33, 155, 156, 157, 158, 159)) {
            for (intent in MgCommandGate.Intent.entries) {
                assertEquals("op $op $intent", MgCommandGate.Decision.Denied("forbidden-opcode:$op"),
                    MgCommandGate.evaluateEnqueue(req(op, byteArrayOf(0x01, 0x00), intent), armed))
            }
        }
        // 23 only through its own intent, and never without consent.
        val ack = req(23, byteArrayOf(0x00, 0x00), MgCommandGate.Intent.HISTORY_ACK_23)
        assertFalse(MgCommandGate.evaluateEnqueue(ack, gate).allowed)
        assertFalse(MgCommandGate.evaluateEnqueue(req(23, byteArrayOf(0x00, 0x00), MgCommandGate.Intent.NORMAL_CONTROL), armed).allowed)
        // 120 and 119 are persistent writes: refused without consent, and never through a control or standard intent.
        val ecgOn = DeviceConfigWriteGate.writePayload(true)
        assertFalse(MgCommandGate.evaluateEnqueue(req(119, ecgOn, MgCommandGate.Intent.PERSISTENT_CONFIG_WRITE), gate).allowed)
        assertFalse(MgCommandGate.evaluateEnqueue(req(119, ecgOn, MgCommandGate.Intent.NORMAL_CONTROL), armed).allowed)
        assertFalse(MgCommandGate.evaluateEnqueue(req(120, byteArrayOf(0x01, 0x00), MgCommandGate.Intent.PERSISTENT_CONFIG_WRITE), gate).allowed)
        assertFalse(MgCommandGate.evaluateEnqueue(req(120, byteArrayOf(0x01, 0x00), MgCommandGate.Intent.READ_OR_SESSION_STANDARD), armed).allowed)
        // 119 + HR broadcast ON stays out of the send allowlist even with the ECG opt-in on.
        val broadcastOn = byteArrayOf(0x01) +
            Whoop5Config.deviceConfigBody(DeviceConfigWriteGate.BROADCAST_HR_KEY, DeviceConfigWriteGate.ENABLED_VALUE)
        assertFalse(DeviceConfigWriteGate.admitsSend(119, broadcastOn, ecgGateOptIn = true, isMG = true, broadcastHrOptIn = false))
        // The confirmed ECG write is admitted only for the MG with its own opt-in.
        assertTrue(DeviceConfigWriteGate.admitsSend(119, ecgOn, ecgGateOptIn = true, isMG = true, broadcastHrOptIn = false))
        assertFalse(DeviceConfigWriteGate.admitsSend(119, ecgOn, ecgGateOptIn = false, isMG = true, broadcastHrOptIn = false))
    }
}
