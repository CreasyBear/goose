package com.noop.ble

import com.noop.protocol.DeviceConfigReadProbe
import com.noop.protocol.DeviceConfigReadProbeReport
import com.noop.protocol.DeviceFamily
import com.noop.protocol.FeatureFlagProbeReport
import com.noop.protocol.R22DisableReport
import com.noop.protocol.Whoop5Config
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests for [BleProbeStateMachine] and [WriteArmingGate] (`SM-02`).
 *
 * Proves strict mutual exclusion across all three BLE probes (FeatureFlags, DeviceConfig,
 * R22Disable), monotonic step-token isolation against stale timeouts, disconnect cleanup,
 * and single-use / disconnect-safe write arming.
 */
class BleProbeStateMachineTest {

    private fun newFeatureFlagReport() = FeatureFlagProbeReport(DeviceFamily.WHOOP5)

    private fun newDeviceConfigReport() = DeviceConfigReadProbeReport(
        DeviceFamily.WHOOP5,
        Whoop5Config.enableR22Sequence.map { it.name },
        DeviceConfigReadProbe.OXYGEN_CANDIDATE_KEYS,
    )

    private fun newR22DisableReport() = R22DisableReport()

    @Test
    fun initialStateIsIdleAndAllAllowlistsClosed() {
        val state = BleProbeState()
        assertTrue(state.active is ActiveBleProbe.Idle)
        assertFalse(BleProbeStateMachine.isFeatureFlagsActive(state))
        assertFalse(BleProbeStateMachine.isDeviceConfigActive(state))
        assertFalse(BleProbeStateMachine.isR22DisableActive(state))
    }

    @Test
    fun mutualExclusionRefusesSecondProbeAcrossAllCombinations() {
        val startStates = listOf(
            "feature-flags" to (BleProbeStateMachine.startFeatureFlags(BleProbeState(), newFeatureFlagReport()) as ProbeStartResult.Started).nextState,
            "device-config" to (BleProbeStateMachine.startDeviceConfig(BleProbeState(), newDeviceConfigReport()) as ProbeStartResult.Started).nextState,
            "r22-disable" to (BleProbeStateMachine.startR22Disable(BleProbeState(), newR22DisableReport()) as ProbeStartResult.Started).nextState,
        )

        for ((activeName, activeState) in startStates) {
            val r1 = BleProbeStateMachine.startFeatureFlags(activeState, newFeatureFlagReport())
            assertTrue("FeatureFlags must be refused while $activeName is active", r1 is ProbeStartResult.Refused)
            assertEquals(activeName, (r1 as ProbeStartResult.Refused).activeProbeName)
            assertEquals(activeState, r1.state)

            val r2 = BleProbeStateMachine.startDeviceConfig(activeState, newDeviceConfigReport())
            assertTrue("DeviceConfig must be refused while $activeName is active", r2 is ProbeStartResult.Refused)
            assertEquals(activeName, (r2 as ProbeStartResult.Refused).activeProbeName)
            assertEquals(activeState, r2.state)

            val r3 = BleProbeStateMachine.startR22Disable(activeState, newR22DisableReport())
            assertTrue("R22Disable must be refused while $activeName is active", r3 is ProbeStartResult.Refused)
            assertEquals(activeName, (r3 as ProbeStartResult.Refused).activeProbeName)
            assertEquals(activeState, r3.state)
        }
    }

    @Test
    fun featureFlagsLifecycleArmsConsumesAndRejectsStaleTimeouts() {
        val report = newFeatureFlagReport()
        val s1 = (BleProbeStateMachine.startFeatureFlags(BleProbeState(), report) as ProbeStartResult.Started).nextState
        assertTrue(BleProbeStateMachine.isFeatureFlagsActive(s1))
        assertFalse(BleProbeStateMachine.isDeviceConfigActive(s1))
        assertFalse(BleProbeStateMachine.isR22DisableActive(s1))

        val (s2, step1) = checkNotNull(BleProbeStateMachine.armFeatureFlagStep(s1, 117))
        assertEquals(1, step1)
        assertNull("wrong-probe arm must fail closed", BleProbeStateMachine.armDeviceConfigStep(s2, newDeviceConfigReport().nextStep()!!))

        // Reply consumes awaiting slot; a delayed timeout for step1 must then no-op.
        val (s3, reply1) = checkNotNull(BleProbeStateMachine.consumeFeatureFlagReply(s2))
        assertSame(report, reply1.first)
        assertEquals(117, reply1.second)
        assertNull("already-consumed reply cannot be consumed twice", BleProbeStateMachine.consumeFeatureFlagReply(s3))
        assertNull("stale timeout after reply must no-op", BleProbeStateMachine.timeoutFeatureFlag(s3, step1))

        // Step 2 arms with monotonic step 2; stale timeout for step 1 still no-ops, step 2 matches.
        val (s4, step2) = checkNotNull(BleProbeStateMachine.armFeatureFlagStep(s3, 118))
        assertEquals(2, step2)
        assertNull(BleProbeStateMachine.timeoutFeatureFlag(s4, step1))
        val (s5, timedOut) = checkNotNull(BleProbeStateMachine.timeoutFeatureFlag(s4, step2))
        assertSame(report, timedOut.first)
        assertEquals(118, timedOut.second)

        val (s6, finished) = BleProbeStateMachine.finishFeatureFlags(s5)
        assertSame(report, finished)
        assertTrue(s6.active is ActiveBleProbe.Idle)
        assertEquals(2, s6.stepCounter)
    }

    @Test
    fun deviceConfigAndR22DisableKeepMonotonicStepCounterAcrossSessions() {
        val dcReport = newDeviceConfigReport()
        val dcStep = checkNotNull(dcReport.nextStep())
        val s1 = (BleProbeStateMachine.startDeviceConfig(BleProbeState(), dcReport) as ProbeStartResult.Started).nextState
        val (s2, token1) = checkNotNull(BleProbeStateMachine.armDeviceConfigStep(s1, dcStep))
        assertEquals(1, token1)
        val (s3, consumed) = checkNotNull(BleProbeStateMachine.consumeDeviceConfigReply(s2))
        assertSame(dcReport, consumed.first)
        assertEquals(dcStep, consumed.second)
        val (s4, finishedDc) = BleProbeStateMachine.finishDeviceConfig(s3)
        assertSame(dcReport, finishedDc)
        assertTrue(s4.active is ActiveBleProbe.Idle)

        // Starting R22Disable next must inherit stepCounter=1 and arm token=2.
        val r22Report = newR22DisableReport()
        val r22Step = checkNotNull(r22Report.nextStep())
        val s5 = (BleProbeStateMachine.startR22Disable(s4, r22Report) as ProbeStartResult.Started).nextState
        assertTrue(BleProbeStateMachine.isR22DisableActive(s5))
        val (s6, token2) = checkNotNull(BleProbeStateMachine.armR22DisableStep(s5, r22Step))
        assertEquals(2, token2)
        assertNull("stale DeviceConfig timeout cannot touch R22Disable", BleProbeStateMachine.timeoutDeviceConfig(s6, token1))
        assertNull("stale step token cannot fire on R22Disable", BleProbeStateMachine.timeoutR22Disable(s6, token1))

        val (s7, r22TimedOut) = checkNotNull(BleProbeStateMachine.timeoutR22Disable(s6, token2))
        assertSame(r22Report, r22TimedOut.first)
        assertEquals(r22Step, r22TimedOut.second)

        val (s8, finishedR22) = BleProbeStateMachine.finishR22Disable(s7)
        assertSame(r22Report, finishedR22)
        assertTrue(s8.active is ActiveBleProbe.Idle)
        assertEquals(2, s8.stepCounter)
    }

    @Test
    fun disconnectClearsAnyActiveProbeAndPreservesStepCounterAgainstStaleTimeouts() {
        val r22Report = newR22DisableReport()
        val r22Step = checkNotNull(r22Report.nextStep())
        val s1 = (BleProbeStateMachine.startR22Disable(BleProbeState(), r22Report) as ProbeStartResult.Started).nextState
        val (s2, preDisconnectStep) = checkNotNull(BleProbeStateMachine.armR22DisableStep(s1, r22Step))

        val cleanup = BleProbeStateMachine.onDisconnect(s2)
        assertTrue(cleanup.nextState.active is ActiveBleProbe.Idle)
        assertEquals(preDisconnectStep, cleanup.nextState.stepCounter)
        assertTrue(cleanup.abandonedProbe is ActiveBleProbe.R22Disable)
        assertSame(r22Report, (cleanup.abandonedProbe as ActiveBleProbe.R22Disable).report)
        assertFalse(BleProbeStateMachine.isR22DisableActive(cleanup.nextState))

        // After reconnect, a newly started R22Disable gets a strictly higher step token, so a stale
        // timeout closure captured before disconnect cannot cancel it.
        val nextReport = newR22DisableReport()
        val nextStep = checkNotNull(nextReport.nextStep())
        val s3 = (BleProbeStateMachine.startR22Disable(cleanup.nextState, nextReport) as ProbeStartResult.Started).nextState
        val (s4, postReconnectStep) = checkNotNull(BleProbeStateMachine.armR22DisableStep(s3, nextStep))
        assertTrue(postReconnectStep > preDisconnectStep)
        assertNull(
            "pre-disconnect timeout closure must not match post-reconnect probe",
            BleProbeStateMachine.timeoutR22Disable(s4, preDisconnectStep),
        )
    }

    @Test
    fun writeArmingGateIsSingleUseExpiresCleanlyAndDisarmsOnDisconnect() {
        val disarmed: WriteArmingGate = WriteArmingGate.Disarmed
        assertFalse(disarmed.isArmedFor(WriteArmTarget.ADVERTISING_NAME_5MG, 1_000L))
        assertEquals(WriteArmingGate.Disarmed to false, WriteArmingGate.consume(disarmed, WriteArmTarget.ADVERTISING_NAME_5MG, 1_000L))

        // Arming admits within window and single-use consume immediately disarms.
        val armed = WriteArmingGate.arm(
            target = WriteArmTarget.ADVERTISING_NAME_5MG,
            armedAtMs = 1_000L,
            token = 1L,
            windowMs = 10_000L,
        )
        assertTrue(armed.isArmedFor(WriteArmTarget.ADVERTISING_NAME_5MG, 1_000L))
        assertTrue(armed.isArmedFor(WriteArmTarget.ADVERTISING_NAME_5MG, 11_000L))
        assertFalse("expired window must fail closed", armed.isArmedFor(WriteArmTarget.ADVERTISING_NAME_5MG, 11_001L))
        assertFalse("negative clock skew must fail closed", armed.isArmedFor(WriteArmTarget.ADVERTISING_NAME_5MG, 999L))

        val (afterConsume, ok) = WriteArmingGate.consume(armed, WriteArmTarget.ADVERTISING_NAME_5MG, 2_000L)
        assertTrue(ok)
        assertEquals(WriteArmingGate.Disarmed, afterConsume)
        val (secondConsume, ok2) = WriteArmingGate.consume(afterConsume, WriteArmTarget.ADVERTISING_NAME_5MG, 2_001L)
        assertFalse("second consume must fail after single-use consumption", ok2)
        assertEquals(WriteArmingGate.Disarmed, secondConsume)

        // Expired consume disarms without admitting.
        val (afterExpired, expiredOk) = WriteArmingGate.consume(armed, WriteArmTarget.ADVERTISING_NAME_5MG, 12_000L)
        assertFalse(expiredOk)
        assertEquals(WriteArmingGate.Disarmed, afterExpired)

        // Stale timer token cannot disarm a newer arm; matching token does; disconnect disarm is unconditional.
        val rearmed = WriteArmingGate.arm(WriteArmTarget.ADVERTISING_NAME_5MG, armedAtMs = 20_000L, token = 2L, windowMs = 10_000L)
        assertEquals(rearmed, WriteArmingGate.disarmIfToken(rearmed, token = 1L))
        assertEquals(WriteArmingGate.Disarmed, WriteArmingGate.disarmIfToken(rearmed, token = 2L))
        assertNotNull(rearmed)
        assertEquals(WriteArmingGate.Disarmed, WriteArmingGate.disarm())
    }
}
