package com.noop.ble

import com.noop.protocol.CommandSendPolicy
import com.noop.protocol.DeviceConfigWriteGate
import com.noop.protocol.DeviceFamily
import com.noop.protocol.FeatureFlagWriteGate
import com.noop.protocol.Whoop5Ecg

/**
 * Single centralized MG / WHOOP 5 command, payload, and intent gate (`MG-F01`, `MG-F05`, `MG-F06`).
 *
 * Every WHOOP 5 / MG control, persistent config, ECG, IMU, alarm, and history-ack write passes
 * through [evaluateEnqueue] at enqueue time and [evaluateDispatch] immediately before touching GATT.
 *
 * Hard safety invariants:
 * 1. Forbidden opcodes (`25`, `29`, `32`, `33`, `36..38`, `45`, `83`, `99`, `142..144`, `155..159`,
 *    plus any DFU/erase/reset opcode) are unconditionally denied regardless of intent, opt-in, or
 *    attestation.
 * 2. Persistent strap writes (`77`, `119`, `120`, `123`, `140`) and history trim ack (`23`) require
 *    explicit active consent (`consentArmed == true`), except verified safe stop/restore payloads.
 * 3. [MgCommandIntent.SAFE_STOP_OR_RESTORE] remains reachable even after owner opt-out is toggled
 *    OFF, strictly limited to safe OFF/stop/restore payloads (`124=STOP(1)`, `125=0`, `139=0`,
 *    `81=0`, `82`, `106=0`, or restoring a pre-write `119`/`120` value).
 * 4. Queue-time and dispatch-time rechecks bind `(deviceId, linkGeneration, connectedFamily)` so a
 *    command queued before a disconnect, strap swap, or consent revocation can never execute on the
 *    wrong strap or revoked state.
 * 5. Out-of-range enum/payload bytes for `124`, `125`, `139`, `123`, `81`, `82`, `106`, `119`,
 *    `120`, `66`, and `23` are rejected before enqueueing.
 */
object MgCommandGate {

    // Raw opcode constants (numeric to keep opcode-23 wire ownership strictly in WhoopBleClient).
    const val OPCODE_HISTORY_ACK = 23
    const val OPCODE_SET_ALARM_TIME = 66
    const val OPCODE_GET_ALARM_TIME = 67
    const val OPCODE_DISABLE_ALARM = 69
    const val OPCODE_SET_ADVERTISING_NAME_4 = 77
    const val OPCODE_START_RAW_DATA = 81
    const val OPCODE_STOP_RAW_DATA = 82
    const val OPCODE_TOGGLE_IMU_MODE = 106
    const val OPCODE_SET_DEVICE_CONFIG = 119
    const val OPCODE_SET_CONFIG = 120
    const val OPCODE_SELECT_WRIST = 123
    const val OPCODE_TOGGLE_LABRADOR_DATA_GENERATION = 124
    const val OPCODE_TOGGLE_LABRADOR_RAW_SAVE = 125
    const val OPCODE_TOGGLE_LABRADOR_FILTERED = 139
    const val OPCODE_SET_ADVERTISING_NAME_5MG = 140

    /** Additional unconditional DFU / erase / reset opcodes beyond [CommandSendPolicy.FORBIDDEN]. */
    private val EXTRA_FORBIDDEN_OPCODES: Set<Int> = setOf(
        25, 29, 32, 33, 36, 37, 38, 45, 83, 99, 142, 143, 144, 155, 156, 157, 158, 159,
    )

    /** Opcodes that require positive WHOOP MG attestation (`isMgAttested == true`). */
    val MG_ONLY_OPCODES: Set<Int> = setOf(
        OPCODE_SELECT_WRIST,
        OPCODE_TOGGLE_LABRADOR_DATA_GENERATION,
        OPCODE_TOGGLE_LABRADOR_RAW_SAVE,
        OPCODE_TOGGLE_LABRADOR_FILTERED,
    )

    /** Opcodes that mutate persistent strap state. */
    val PERSISTENT_WRITE_OPCODES: Set<Int> = setOf(
        OPCODE_SET_ADVERTISING_NAME_4,
        OPCODE_SET_DEVICE_CONFIG,
        OPCODE_SET_CONFIG,
        OPCODE_SELECT_WRIST,
        OPCODE_SET_ADVERTISING_NAME_5MG,
    )

    enum class Intent {
        /** Standard read-only or session-scoped non-destructive command (e.g. GET_CLOCK, TOGGLE_REALTIME_HR). */
        READ_OR_SESSION_STANDARD,
        /** Non-persistent active control (ECG start, IMU start, firmware alarm arm). */
        NORMAL_CONTROL,
        /** Persistent strap configuration write (`119`, `120`, `123`, `140`, `77`). Default-OFF. */
        PERSISTENT_CONFIG_WRITE,
        /** Dedicated history offload trim acknowledgement (`23`). Default-OFF; sole wire path `sendHistoryAck`. */
        HISTORY_ACK_23,
        /**
         * Explicit safe stop / disable / snapshot restore exemption (`MG-F01`, `MG-F06`).
         * Always reachable even after opt-out is toggled OFF, strictly restricted to OFF/stop/restore
         * payloads.
         */
        SAFE_STOP_OR_RESTORE,
    }

    data class CommandRequest(
        val opcode: Int,
        val payload: ByteArray,
        val intent: Intent,
        /** Optional key name for persistent `119`/`120` snapshot verification. */
        val configKey: String? = null,
        /** True when a `119`/`120` restore payload matches a pre-write baseline snapshot. */
        val isVerifiedSnapshotRestore: Boolean = false,
    ) {
        override fun equals(other: Any?): Boolean =
            this === other || (
                other is CommandRequest &&
                    opcode == other.opcode &&
                    payload.contentEquals(other.payload) &&
                    intent == other.intent &&
                    configKey == other.configKey &&
                    isVerifiedSnapshotRestore == other.isVerifiedSnapshotRestore
                )

        override fun hashCode(): Int {
            var r = opcode
            r = 31 * r + payload.contentHashCode()
            r = 31 * r + intent.hashCode()
            r = 31 * r + (configKey?.hashCode() ?: 0)
            r = 31 * r + isVerifiedSnapshotRestore.hashCode()
            return r
        }
    }

    data class GateContext(
        val deviceId: String,
        val connectedFamily: DeviceFamily,
        val isMgAttested: Boolean,
        val encryptedBond: Boolean,
        val consentArmed: Boolean,
        val linkGeneration: Int,
        /** True if persistent mutation baseline snapshot is verified (fail-closed default: false). */
        val baselineSnapshotPresent: Boolean = false,
    )

    sealed class Decision {
        data object Allowed : Decision()
        data class Denied(val reason: String) : Decision()

        val allowed: Boolean get() = this is Allowed
    }

    /**
     * #205 consent for the 5/MG strap alarm write (66): the owner's one-time confirmation from the sleep planner, never
     * the engineering Protocol Probes switch. Clearing (69) and reading back (67) need none: they cannot leave the
     * strap armed, so they ride the standard intent.
     */
    fun strapAlarmConsent(context: android.content.Context): Boolean =
        com.noop.prefs.NoopPrefs.mgStrapAlarmConfirmed(context)

    fun isForbiddenOpcode(opcode: Int): Boolean =
        CommandSendPolicy.isForbidden(opcode) || opcode in EXTRA_FORBIDDEN_OPCODES

    /**
     * Evaluate whether [request] is permitted to be enqueued under [ctx].
     * Checks forbidden opcodes, family/device attestation, payload bounds, and intent consent rules.
     */
    fun evaluateEnqueue(request: CommandRequest, ctx: GateContext): Decision {
        // 1. Unconditional forbidden opcode block — cannot be bypassed by any flag or intent.
        if (isForbiddenOpcode(request.opcode)) {
            return Decision.Denied("forbidden-opcode:${request.opcode}")
        }

        // 2. Non-blank device identity and WHOOP 5 family check for MG/WHOOP5 gate.
        if (ctx.deviceId.isBlank()) {
            return Decision.Denied("missing-device-id")
        }
        if (ctx.connectedFamily != DeviceFamily.WHOOP5) {
            return Decision.Denied("wrong-family:${ctx.connectedFamily}")
        }

        // 3. Opcode 23 may ONLY enter through Intent.HISTORY_ACK_23.
        if (request.opcode == OPCODE_HISTORY_ACK && request.intent != Intent.HISTORY_ACK_23) {
            return Decision.Denied("opcode-23-requires-history-ack-intent")
        }
        if (request.intent == Intent.HISTORY_ACK_23 && request.opcode != OPCODE_HISTORY_ACK) {
            return Decision.Denied("history-ack-intent-mismatch:${request.opcode}")
        }

        // 4. Validate payload shape/range BEFORE any intent admission.
        val payloadError = validatePayload(request.opcode, request.payload, request.isVerifiedSnapshotRestore)
        if (payloadError != null) {
            return Decision.Denied(payloadError)
        }

        // 5. MG attestation check for MG-only ECG opcodes and the ECG device-config key.
        val requiresMg = request.opcode in MG_ONLY_OPCODES ||
            (request.opcode == OPCODE_SET_DEVICE_CONFIG &&
                DeviceConfigWriteGate.keyNameInSendPayload(request.payload) == DeviceConfigWriteGate.ECG_RAW_DATA_KEY)
        if (requiresMg && !ctx.isMgAttested) {
            return Decision.Denied("mg-attestation-required:${request.opcode}")
        }

        // 6. Intent-specific policy checks.
        return when (request.intent) {
            Intent.READ_OR_SESSION_STANDARD -> {
                if (request.opcode in PERSISTENT_WRITE_OPCODES || request.opcode in MG_ONLY_OPCODES) {
                    Decision.Denied("standard-intent-cannot-carry-control-or-persistent:${request.opcode}")
                } else {
                    Decision.Allowed
                }
            }

            Intent.SAFE_STOP_OR_RESTORE -> {
                val needsBond = request.opcode in MG_ONLY_OPCODES || request.opcode in PERSISTENT_WRITE_OPCODES
                if (!isSafeStopOrRestorePayload(request.opcode, request.payload, request.isVerifiedSnapshotRestore)) {
                    Decision.Denied("payload-not-safe-stop-or-restore:${request.opcode}")
                } else if (needsBond && !ctx.encryptedBond) {
                    Decision.Denied("encrypted-bond-required:${request.opcode}")
                } else {
                    // Explicitly EXEMPT from consentArmed so the user can ALWAYS stop ECG/IMU or
                    // restore a baseline snapshot after toggling opt-out OFF.
                    Decision.Allowed
                }
            }

            Intent.NORMAL_CONTROL -> {
                if (request.opcode in PERSISTENT_WRITE_OPCODES) {
                    Decision.Denied("persistent-write-requires-persistent-intent:${request.opcode}")
                } else if (!ctx.encryptedBond && request.opcode in setOf(
                        OPCODE_TOGGLE_LABRADOR_DATA_GENERATION,
                        OPCODE_TOGGLE_LABRADOR_RAW_SAVE,
                        OPCODE_TOGGLE_LABRADOR_FILTERED,
                    )
                ) {
                    Decision.Denied("encrypted-bond-required:${request.opcode}")
                } else if (!ctx.consentArmed) {
                    Decision.Denied("consent-not-armed:${request.opcode}")
                } else {
                    Decision.Allowed
                }
            }

            Intent.PERSISTENT_CONFIG_WRITE -> {
                if (request.opcode !in PERSISTENT_WRITE_OPCODES) {
                    Decision.Denied("not-a-persistent-write-opcode:${request.opcode}")
                } else if (!ctx.encryptedBond) {
                    Decision.Denied("encrypted-bond-required:${request.opcode}")
                } else if (!ctx.consentArmed) {
                    Decision.Denied("persistent-consent-not-armed:${request.opcode}")
                } else if (!ctx.baselineSnapshotPresent) {
                    Decision.Denied("baseline-snapshot-missing:${request.opcode}")
                } else {
                    Decision.Allowed
                }
            }

            Intent.HISTORY_ACK_23 -> {
                if (!ctx.consentArmed) {
                    Decision.Denied("history-ack-consent-not-armed")
                } else {
                    Decision.Allowed
                }
            }
        }
    }

    /**
     * Dispatch-time recheck immediately before GATT write (`MG-F01`, `MG-F05`).
     *
     * Refuses execution if the device changed, the connection generation advanced, the family
     * changed, or current live consent/bond/attestation state no longer admits [request].
     */
    fun evaluateDispatch(
        request: CommandRequest,
        enqueueCtx: GateContext,
        dispatchCtx: GateContext,
    ): Decision {
        if (isForbiddenOpcode(request.opcode)) {
            return Decision.Denied("forbidden-opcode:${request.opcode}")
        }
        if (dispatchCtx.deviceId != enqueueCtx.deviceId) {
            return Decision.Denied("device-swapped:${enqueueCtx.deviceId}->${dispatchCtx.deviceId}")
        }
        if (dispatchCtx.linkGeneration != enqueueCtx.linkGeneration) {
            return Decision.Denied("stale-link-generation:${enqueueCtx.linkGeneration}->${dispatchCtx.linkGeneration}")
        }
        if (dispatchCtx.connectedFamily != enqueueCtx.connectedFamily) {
            return Decision.Denied("family-changed:${enqueueCtx.connectedFamily}->${dispatchCtx.connectedFamily}")
        }
        return evaluateEnqueue(request, dispatchCtx)
    }

    /**
     * Classify whether a `(opcode, payload)` pair is an explicitly safe STOP / OFF / RESTORE command
     * that must remain reachable even when opt-in consent has been toggled OFF.
     */
    fun isSafeStopOrRestorePayload(
        opcode: Int,
        payload: ByteArray,
        isVerifiedSnapshotRestore: Boolean = false,
    ): Boolean {
        return when (opcode) {
            OPCODE_TOGGLE_LABRADOR_DATA_GENERATION ->
                payload.size == 2 &&
                    (payload[0].toInt() and 0xFF) == Whoop5Ecg.COMMAND_REVISION &&
                    (payload[1].toInt() and 0xFF) == Whoop5Ecg.ControlSignal.STOP.raw

            OPCODE_TOGGLE_LABRADOR_RAW_SAVE,
            OPCODE_TOGGLE_LABRADOR_FILTERED,
            OPCODE_TOGGLE_IMU_MODE,
            -> payload.size == 2 &&
                (payload[0].toInt() and 0xFF) == Whoop5Ecg.COMMAND_REVISION &&
                (payload[1].toInt() and 0xFF) == 0

            OPCODE_START_RAW_DATA ->
                (payload.size == 1 && (payload[0].toInt() and 0xFF) == 0) ||
                    (payload.size == 2 && (payload[0].toInt() and 0xFF) == 1 && (payload[1].toInt() and 0xFF) == 0)

            OPCODE_STOP_RAW_DATA ->
                payload.isEmpty() || (payload.size == 1 && (payload[0].toInt() and 0xFF) in 0..1)

            OPCODE_SET_DEVICE_CONFIG -> {
                val key = DeviceConfigWriteGate.keyNameInSendPayload(payload) ?: return false
                val value = DeviceConfigWriteGate.valueByteInSendPayload(payload) ?: return false
                key.isNotEmpty() && (value == DeviceConfigWriteGate.DISABLED_VALUE || isVerifiedSnapshotRestore)
            }

            OPCODE_SET_CONFIG -> {
                val kv = FeatureFlagWriteGate.keyAndValue(payload) ?: return false
                FeatureFlagWriteGate.isOffValue(kv.value, kv.key) || isVerifiedSnapshotRestore
            }

            OPCODE_SET_ADVERTISING_NAME_5MG ->
                isVerifiedSnapshotRestore && payload.size >= 3

            else -> false
        }
    }

    /**
     * Validate exact wire payload bounds for MG/WHOOP5 control & config opcodes.
     * Returns `null` when valid, or a machine-readable rejection reason otherwise.
     */
    fun validatePayload(
        opcode: Int,
        payload: ByteArray,
        isVerifiedSnapshotRestore: Boolean = false,
    ): String? {
        return when (opcode) {
            OPCODE_TOGGLE_LABRADOR_DATA_GENERATION -> {
                if (payload.size != 2 || (payload[0].toInt() and 0xFF) != Whoop5Ecg.COMMAND_REVISION) {
                    "invalid-payload-shape:124"
                } else {
                    val arg = payload[1].toInt() and 0xFF
                    if (arg != Whoop5Ecg.ControlSignal.STOP.raw && arg != Whoop5Ecg.ControlSignal.START.raw) {
                        "out-of-range-arg:124:$arg"
                    } else null
                }
            }

            OPCODE_TOGGLE_LABRADOR_RAW_SAVE,
            OPCODE_TOGGLE_LABRADOR_FILTERED,
            OPCODE_TOGGLE_IMU_MODE,
            -> {
                if (payload.size != 2 || (payload[0].toInt() and 0xFF) != Whoop5Ecg.COMMAND_REVISION) {
                    "invalid-payload-shape:$opcode"
                } else {
                    val arg = payload[1].toInt() and 0xFF
                    if (arg !in 0..1) "out-of-range-arg:$opcode:$arg" else null
                }
            }

            OPCODE_SELECT_WRIST -> {
                if (payload.size != 2 || (payload[0].toInt() and 0xFF) != Whoop5Ecg.COMMAND_REVISION) {
                    "invalid-payload-shape:123"
                } else {
                    val arg = payload[1].toInt() and 0xFF
                    if (arg != Whoop5Ecg.WristSelection.RIGHT.raw && arg != Whoop5Ecg.WristSelection.LEFT.raw) {
                        "out-of-range-arg:123:$arg"
                    } else null
                }
            }

            OPCODE_START_RAW_DATA -> {
                val ok = (payload.size == 1 && (payload[0].toInt() and 0xFF) in 0..1) ||
                    (payload.size == 2 && (payload[0].toInt() and 0xFF) == 1 && (payload[1].toInt() and 0xFF) in 0..1)
                if (!ok) "out-of-range-payload:81" else null
            }

            OPCODE_STOP_RAW_DATA -> {
                val ok = payload.isEmpty() || (payload.size == 1 && (payload[0].toInt() and 0xFF) in 0..1)
                if (!ok) "out-of-range-payload:82" else null
            }

            OPCODE_SET_DEVICE_CONFIG -> {
                val key = DeviceConfigWriteGate.keyNameInSendPayload(payload)
                    ?: return "invalid-payload-shape:119"
                val value = DeviceConfigWriteGate.valueByteInSendPayload(payload)
                    ?: return "invalid-payload-shape:119"
                val knownKey = key == DeviceConfigWriteGate.ECG_RAW_DATA_KEY ||
                    key == DeviceConfigWriteGate.BROADCAST_HR_KEY
                if (!knownKey && !isVerifiedSnapshotRestore) {
                    "unlisted-device-config-key:$key"
                } else if (value != DeviceConfigWriteGate.ENABLED_VALUE &&
                    value != DeviceConfigWriteGate.DISABLED_VALUE &&
                    !isVerifiedSnapshotRestore
                ) {
                    "out-of-range-value:119:$value"
                } else null
            }

            OPCODE_SET_CONFIG -> {
                val kv = FeatureFlagWriteGate.keyAndValue(payload)
                    ?: return "invalid-payload-shape:120"
                val expectedEnable = FeatureFlagWriteGate.enableValue(kv.key)
                if (expectedEnable == null && !isVerifiedSnapshotRestore) {
                    "unlisted-feature-flag-key:${kv.key}"
                } else {
                    val allowedVal = (expectedEnable != null && kv.value == expectedEnable) ||
                        FeatureFlagWriteGate.isOffValue(kv.value, kv.key) ||
                        isVerifiedSnapshotRestore
                    if (!allowedVal) "out-of-range-value:120:${kv.value}" else null
                }
            }

            OPCODE_SET_ALARM_TIME -> {
                // WHOOP 5/MG revision-4 alarm payload (AlarmPayload.build produces 24 bytes; reject empty/oversized).
                if (payload.isEmpty() || payload.size > 64) "invalid-payload-shape:66" else null
            }

            OPCODE_HISTORY_ACK -> {
                val ok = (payload.size == 9 && (payload[0].toInt() and 0xFF) == 0x01) ||
                    (payload.size == 2 && (payload[0].toInt() and 0xFF) == 0x00 && (payload[1].toInt() and 0xFF) == 0x00)
                if (!ok) "invalid-payload-shape:23" else null
            }

            else -> null
        }
    }
}
