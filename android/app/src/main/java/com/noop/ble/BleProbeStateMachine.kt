package com.noop.ble

import com.noop.protocol.DeviceConfigReadProbeReport
import com.noop.protocol.FeatureFlagProbeReport
import com.noop.protocol.R22DisableReport

/**
 * Pure typed state machine for mutually-exclusive BLE diagnostic/config probes and the single-use
 * 5/MG advertising-name write-arming gate (`SM-02`).
 *
 * Replaces the 9 scattered mutable probe fields (`featureFlagReport/Step/Awaiting`,
 * `deviceConfigReport/Step/Awaiting`, `r22DisableRun/Step/Awaiting`) and the raw
 * `advertisingNameWriteArmed` boolean in [WhoopBleClient]. No clock, no BLE, no Android APIs.
 */
internal sealed class ActiveBleProbe {
    object Idle : ActiveBleProbe()

    data class FeatureFlags(
        val step: Int,
        val awaitingOpcode: Int?,
        val report: FeatureFlagProbeReport,
    ) : ActiveBleProbe()

    data class DeviceConfig(
        val step: Int,
        val awaitingStep: DeviceConfigReadProbeReport.Step?,
        val report: DeviceConfigReadProbeReport,
    ) : ActiveBleProbe()

    data class R22Disable(
        val step: Int,
        val awaitingStep: R22DisableReport.Step?,
        val report: R22DisableReport,
        val writeAttempt: WriteAttempt? = null,
    ) : ActiveBleProbe() {
        data class WriteAttempt(val linkGeneration: Int, val seq: Int, val accepted: Boolean)
    }

    val isIdle: Boolean
        get() = this is Idle

    val name: String
        get() = when (this) {
            is Idle -> "idle"
            is FeatureFlags -> "feature-flags"
            is DeviceConfig -> "device-config"
            is R22Disable -> "r22-disable"
        }
}

/**
 * Whole immutable state of the probe coordinator: the active probe plus a monotonic [stepCounter]
 * that never resets across finishes or disconnects, so stale timeout callbacks from an earlier
 * probe can never match or corrupt a newly started probe.
 */
internal data class BleProbeState(
    val active: ActiveBleProbe = ActiveBleProbe.Idle,
    val stepCounter: Int = 0,
)

internal sealed class ProbeStartResult {
    data class Started(val nextState: BleProbeState) : ProbeStartResult()
    data class Refused(val state: BleProbeState, val activeProbeName: String, val reason: String) : ProbeStartResult()
}

internal data class ProbeDisconnectResult(
    val nextState: BleProbeState,
    val abandonedProbe: ActiveBleProbe,
)

internal object BleProbeStateMachine {

    // ── Start transitions (strict mutual exclusion across all three probes) ──

    fun startFeatureFlags(state: BleProbeState, report: FeatureFlagProbeReport): ProbeStartResult =
        startExclusive(state) { ActiveBleProbe.FeatureFlags(step = state.stepCounter, awaitingOpcode = null, report = report) }

    fun startDeviceConfig(state: BleProbeState, report: DeviceConfigReadProbeReport): ProbeStartResult =
        startExclusive(state) { ActiveBleProbe.DeviceConfig(step = state.stepCounter, awaitingStep = null, report = report) }

    fun startR22Disable(state: BleProbeState, report: R22DisableReport): ProbeStartResult =
        startExclusive(state) { ActiveBleProbe.R22Disable(step = state.stepCounter, awaitingStep = null, report = report) }

    private inline fun startExclusive(
        state: BleProbeState,
        build: () -> ActiveBleProbe,
    ): ProbeStartResult {
        if (!state.active.isIdle) {
            return ProbeStartResult.Refused(
                state = state,
                activeProbeName = state.active.name,
                reason = "probe-already-active(${state.active.name})",
            )
        }
        return ProbeStartResult.Started(state.copy(active = build()))
    }

    // ── Step arming (advances monotonic stepCounter) ──

    fun armFeatureFlagStep(state: BleProbeState, opcode: Int): Pair<BleProbeState, Int>? {
        val current = state.active as? ActiveBleProbe.FeatureFlags ?: return null
        val nextStep = state.stepCounter + 1
        val nextState = BleProbeState(
            active = current.copy(step = nextStep, awaitingOpcode = opcode),
            stepCounter = nextStep,
        )
        return nextState to nextStep
    }

    fun armDeviceConfigStep(
        state: BleProbeState,
        step: DeviceConfigReadProbeReport.Step,
    ): Pair<BleProbeState, Int>? {
        val current = state.active as? ActiveBleProbe.DeviceConfig ?: return null
        val nextStep = state.stepCounter + 1
        val nextState = BleProbeState(
            active = current.copy(step = nextStep, awaitingStep = step),
            stepCounter = nextStep,
        )
        return nextState to nextStep
    }

    fun armR22DisableStep(
        state: BleProbeState,
        step: R22DisableReport.Step,
    ): Pair<BleProbeState, Int>? {
        val current = state.active as? ActiveBleProbe.R22Disable ?: return null
        val nextStep = state.stepCounter + 1
        val nextState = BleProbeState(
            active = current.copy(step = nextStep, awaitingStep = step, writeAttempt = null),
            stepCounter = nextStep,
        )
        return nextState to nextStep
    }

    // ── Reply consumption (clears awaiting slot so delayed timeouts no-op) ──

    fun consumeFeatureFlagReply(
        state: BleProbeState,
    ): Pair<BleProbeState, Pair<FeatureFlagProbeReport, Int>>? {
        val current = state.active as? ActiveBleProbe.FeatureFlags ?: return null
        val awaiting = current.awaitingOpcode ?: return null
        val nextState = state.copy(active = current.copy(awaitingOpcode = null))
        return nextState to (current.report to awaiting)
    }

    fun consumeDeviceConfigReply(
        state: BleProbeState,
    ): Pair<BleProbeState, Pair<DeviceConfigReadProbeReport, DeviceConfigReadProbeReport.Step>>? {
        val current = state.active as? ActiveBleProbe.DeviceConfig ?: return null
        val awaiting = current.awaitingStep ?: return null
        val nextState = state.copy(active = current.copy(awaitingStep = null))
        return nextState to (current.report to awaiting)
    }

    fun consumeR22DisableReply(
        state: BleProbeState,
    ): Pair<BleProbeState, Pair<R22DisableReport, R22DisableReport.Step>>? {
        val current = state.active as? ActiveBleProbe.R22Disable ?: return null
        val awaiting = current.awaitingStep ?: return null
        val nextState = state.copy(active = current.copy(awaitingStep = null))
        return nextState to (current.report to awaiting)
    }

    // ── Timeout guards (only fire if active probe + step token + awaiting all match) ──

    fun timeoutFeatureFlag(
        state: BleProbeState,
        expectedStep: Int,
    ): Pair<BleProbeState, Pair<FeatureFlagProbeReport, Int>>? {
        val current = state.active as? ActiveBleProbe.FeatureFlags ?: return null
        if (current.step != expectedStep) return null
        val awaiting = current.awaitingOpcode ?: return null
        val nextState = state.copy(active = current.copy(awaitingOpcode = null))
        return nextState to (current.report to awaiting)
    }

    fun timeoutDeviceConfig(
        state: BleProbeState,
        expectedStep: Int,
    ): Pair<BleProbeState, Pair<DeviceConfigReadProbeReport, DeviceConfigReadProbeReport.Step>>? {
        val current = state.active as? ActiveBleProbe.DeviceConfig ?: return null
        if (current.step != expectedStep) return null
        val awaiting = current.awaitingStep ?: return null
        val nextState = state.copy(active = current.copy(awaitingStep = null))
        return nextState to (current.report to awaiting)
    }

    fun timeoutR22Disable(
        state: BleProbeState,
        expectedStep: Int,
    ): Pair<BleProbeState, Pair<R22DisableReport, R22DisableReport.Step>>? {
        val current = state.active as? ActiveBleProbe.R22Disable ?: return null
        if (current.step != expectedStep) return null
        val awaiting = current.awaitingStep ?: return null
        val nextState = state.copy(active = current.copy(awaitingStep = null))
        return nextState to (current.report to awaiting)
    }

    // ── Completion & disconnect cleanup ──

    fun finishFeatureFlags(state: BleProbeState): Pair<BleProbeState, FeatureFlagProbeReport?> {
        val current = state.active as? ActiveBleProbe.FeatureFlags ?: return state to null
        return state.copy(active = ActiveBleProbe.Idle) to current.report
    }

    fun finishDeviceConfig(state: BleProbeState): Pair<BleProbeState, DeviceConfigReadProbeReport?> {
        val current = state.active as? ActiveBleProbe.DeviceConfig ?: return state to null
        return state.copy(active = ActiveBleProbe.Idle) to current.report
    }

    fun finishR22Disable(state: BleProbeState): Pair<BleProbeState, R22DisableReport?> {
        val current = state.active as? ActiveBleProbe.R22Disable ?: return state to null
        return state.copy(active = ActiveBleProbe.Idle) to current.report
    }

    /**
     * Unconditionally clears any in-flight probe on link teardown while preserving [BleProbeState.stepCounter]
     * so stale timeout closures posted before disconnect cannot match a future probe.
     */
    fun onDisconnect(state: BleProbeState): ProbeDisconnectResult =
        ProbeDisconnectResult(
            nextState = state.copy(active = ActiveBleProbe.Idle),
            abandonedProbe = state.active,
        )

    // ── Allowlist predicates ──

    fun isFeatureFlagsActive(state: BleProbeState): Boolean = state.active is ActiveBleProbe.FeatureFlags
    fun isDeviceConfigActive(state: BleProbeState): Boolean = state.active is ActiveBleProbe.DeviceConfig
    fun isR22DisableActive(state: BleProbeState): Boolean = state.active is ActiveBleProbe.R22Disable
}

/**
 * Named write targets gated by [WriteArmingGate]. Keeping targets as an explicit enum prevents
 * arming one guarded opcode from inadvertently admitting another.
 */
internal enum class WriteArmTarget {
    ADVERTISING_NAME_5MG,
}

/**
 * Pure typed single-use write-arming gate (`SM-02`), replacing raw boolean `advertisingNameWriteArmed`.
 *
 * Guarantees:
 * - Default state is [Disarmed].
 * - Single-use [consume] immediately transitions [Armed] -> [Disarmed].
 * - Expired arms fail closed and disarm.
 * - [disarm] unconditionally transitions to [Disarmed] on disconnect or radio-off so a write gate
 *   can never remain stuck armed across a link boundary.
 * - Token-matched [disarmIfToken] prevents a stale timer from disarming a newer arm.
 */
internal sealed class WriteArmingGate {
    object Disarmed : WriteArmingGate()

    data class Armed(
        val target: WriteArmTarget,
        val armedAtMs: Long,
        val token: Long = 0L,
        val windowMs: Long = DEFAULT_WINDOW_MS,
    ) : WriteArmingGate()

    fun isArmedFor(target: WriteArmTarget, nowMs: Long): Boolean =
        this is Armed && this.target == target && (nowMs - armedAtMs) in 0L..windowMs

    companion object {
        const val DEFAULT_WINDOW_MS: Long = 10_000L

        fun arm(
            target: WriteArmTarget,
            armedAtMs: Long,
            token: Long = 0L,
            windowMs: Long = DEFAULT_WINDOW_MS,
        ): Armed = Armed(
            target = target,
            armedAtMs = armedAtMs,
            token = token,
            windowMs = windowMs.coerceAtLeast(0L),
        )

        /**
         * Single-use consume for [target] at [nowMs].
         * Returns `(Disarmed, true)` if armed for [target] within its validity window;
         * `(Disarmed, false)` if disarmed or expired; `(this, false)` if armed for a different target.
         */
        fun consume(
            gate: WriteArmingGate,
            target: WriteArmTarget,
            nowMs: Long,
        ): Pair<WriteArmingGate, Boolean> = when (gate) {
            is Disarmed -> Disarmed to false
            is Armed -> {
                val age = nowMs - gate.armedAtMs
                when {
                    age < 0L || age > gate.windowMs -> Disarmed to false
                    gate.target == target -> Disarmed to true
                    else -> gate to false
                }
            }
        }

        /** Disarms only if [gate] is still the exact arm identified by [token]. */
        fun disarmIfToken(gate: WriteArmingGate, token: Long): WriteArmingGate =
            if (gate is Armed && gate.token == token) Disarmed else gate

        /** Unconditional disarm (disconnect, radio-off, explicit reset). */
        fun disarm(): WriteArmingGate = Disarmed
    }
}
