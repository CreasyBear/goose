package com.noop.ble

import android.content.SharedPreferences
import java.util.WeakHashMap

/**
 * Lifecycle state of an MG Labrador ECG capture (`MG-F02`).
 *
 * Replaces the immediate boolean clear in `ecgStopCapture()` so `ecgMayBeRunning` remains `true`
 * (`STOP_PENDING`) across void stop sends and across disconnect/reconnect until cessation is
 * verified by all three OFF command responses (`124`, `125`, `139`) with success status AND a quiet
 * window with zero incoming `R17` frames.
 */
enum class EcgCaptureLifecycleState(val wireName: String) {
    IDLE("IDLE"),
    RUNNING("RUNNING"),
    STOP_PENDING("STOP_PENDING");

    /** True whenever the strap may still be generating ECG packets (`RUNNING` or `STOP_PENDING`). */
    val mayBeRunning: Boolean get() = this != IDLE

    companion object {
        fun fromWire(wire: String?): EcgCaptureLifecycleState? =
            entries.firstOrNull { it.wireName == wire }
    }
}

/**
 * Per-device persisted state machine governing MG ECG start/stop cessation verification (`MG-F02`).
 *
 * Pure and deterministic: accepts an injectable [Backing] and configurable [quietWindowMs]
 * (default `10_000 ms`) so offline unit tests can prove every transition without Android BLE or wall
 * sleeps.
 */
class EcgCaptureStopLatch(
    private val backing: Backing,
    val quietWindowMs: Long = DEFAULT_QUIET_WINDOW_MS,
) {
    interface Backing {
        val transactionLock: Any
        fun unsentEntry(deviceId: String): String?
        fun readLifecycle(deviceId: String): EcgCaptureLifecycleState
        /** Synchronously persist [state]; returns `true` ONLY when durable commit succeeded. */
        fun writeLifecycle(deviceId: String, state: EcgCaptureLifecycleState, unsentEntry: String? = null): Boolean
    }

    /** Pure in-memory backing for unit tests (survives simulated disconnect/reconnect). */
    class InMemoryBacking(
        var failWrites: Boolean = false,
    ) : Backing {
        override val transactionLock = Any()
        private val entries = mutableMapOf<String, String>()
        override fun unsentEntry(deviceId: String): String? = synchronized(transactionLock) { entries[deviceId] }
        private val states = LinkedHashMap<String, EcgCaptureLifecycleState>()

        override fun readLifecycle(deviceId: String): EcgCaptureLifecycleState = synchronized(transactionLock) {
            states[deviceId] ?: EcgCaptureLifecycleState.IDLE
        }

        override fun writeLifecycle(deviceId: String, state: EcgCaptureLifecycleState, unsentEntry: String?): Boolean = synchronized(transactionLock) {
            if (failWrites) return@synchronized false
            if (unsentEntry == null) entries.remove(deviceId) else entries[deviceId] = unsentEntry
            states[deviceId] = state
            true
        }
    }

    /**
     * SharedPreferences backing that persists both the new lifecycle enum key and the legacy
     * `noopEcgMayBeRunning.<deviceId>` boolean key synchronously via `commit()` so a process crash
     * right after ECG start can never lose the latch.
     */
    class SharedPrefsBacking(
        private val prefsProvider: () -> SharedPreferences,
        private val legacyMigrator: ((String) -> Unit)?,
    ) : Backing {
        constructor(prefsProvider: () -> SharedPreferences) : this(prefsProvider, null)
        override val transactionLock: Any get() = prefsProvider()
        private fun entryKey(deviceId: String) = unsentEntryKey(deviceId)
        override fun unsentEntry(deviceId: String): String? {
            val prefs = prefsProvider()
            if (!prefs.contains(lifecycleKey(deviceId)) && !prefs.contains(legacyRunningKey(deviceId))) {
                legacyMigrator?.invoke(deviceId)
            }
            return prefs.getString(entryKey(deviceId), null)
        }

        override fun readLifecycle(deviceId: String): EcgCaptureLifecycleState {
            val prefs = prefsProvider()
            if (!prefs.contains(lifecycleKey(deviceId)) && !prefs.contains(legacyRunningKey(deviceId))) {
                legacyMigrator?.invoke(deviceId)
            }
            val stored = EcgCaptureLifecycleState.fromWire(prefs.getString(lifecycleKey(deviceId), null))
            if (stored != null) return stored
            return if (prefs.getBoolean(legacyRunningKey(deviceId), false)) {
                EcgCaptureLifecycleState.RUNNING
            } else {
                EcgCaptureLifecycleState.IDLE
            }
        }

        override fun writeLifecycle(deviceId: String, state: EcgCaptureLifecycleState, unsentEntry: String?): Boolean =
            runCatching {
                val prefs = prefsProvider()
                val previousEntry = this.unsentEntry(deviceId)
                val previousState = readLifecycle(deviceId)
                val committed = prefs.edit()
                    .putString(entryKey(deviceId), unsentEntry)
                    .putString(lifecycleKey(deviceId), state.wireName)
                    .putBoolean(legacyRunningKey(deviceId), state.mayBeRunning)
                    .commit()
                // A failed commit can already have changed the process-local preferences map.
                if (!committed) prefs.edit()
                    .putString(entryKey(deviceId), previousEntry)
                    .putString(lifecycleKey(deviceId), previousState.wireName)
                    .putBoolean(legacyRunningKey(deviceId), previousState.mayBeRunning)
                    .apply()
                committed
            }.getOrDefault(false)

        companion object {
            fun unsentEntryKey(deviceId: String) = "noopEcgUnsentStart.$deviceId"
            fun lifecycleKey(deviceId: String) = "noopEcgCaptureLifecycle.$deviceId"
            fun legacyRunningKey(deviceId: String) = "noopEcgMayBeRunning.$deviceId"
        }
    }

    private data class PendingVerification(
        val stopAttemptId: Long,
        val linkGeneration: Int,
        val dispatchedSeqByOpcode: MutableMap<Int, Int> = LinkedHashMap(),
        val ackedOffOpcodes: MutableSet<Int> = LinkedHashSet(),
        val failedOffOpcodes: MutableSet<Int> = LinkedHashSet(),
        var allOffAckedAtMs: Long? = null,
        var lastR17AtMs: Long? = null,
    )

    private val lock = backing.transactionLock
    private var nextStopAttemptId: Long = 0L
    private val pendingByDevice = LinkedHashMap<String, PendingVerification>()
    private var sequenceLink: Int? = null
    private val sequenceOwners = mutableMapOf<Int, LongArray>()

    private fun sequenceSlots(linkGeneration: Int, opcode: Int): LongArray? {
        val active = sequenceLink
        if (active != null && linkGeneration < active) return null
        if (active != linkGeneration) {
            sequenceOwners.clear()
            sequenceLink = linkGeneration
        }
        return sequenceOwners.getOrPut(opcode) { LongArray(256) }
    }

    /**
     * Replies echo only the opcode and low byte. Never reuse a verifiable pair on a link, even
     * after BUSY or a dropped queue item. START cannot spend the last verifiable slot; exhausted
     * OFFs still go out on a reserved byte that can never serve as proof.
     */
    internal fun allocateCommandSeq(
        linkGeneration: Int,
        opcode: Int,
        off: Boolean,
        stopAttemptId: Long?,
        next: () -> Int,
    ): Int? = synchronized(lock) {
        val slots = sequenceSlots(linkGeneration, opcode) ?: return@synchronized null
        val attempt = stopAttemptId?.takeIf { off }
        val limit = if (attempt != null) UNVERIFIED_OFF_SEQ else UNVERIFIED_OFF_SEQ - 1
        val first = next()
        repeat(256) { offset ->
            val seq = (first + offset) and 0xFF
            if (seq < limit && slots[seq] == 0L) {
                slots[seq] = attempt ?: -1L
                return@synchronized seq
            }
        }
        if (off) UNVERIFIED_OFF_SEQ else null
    }

    /** Conservative in-memory floor preserved when stop/clear persistence fails so Stop stays offered. */
    private val conservativeFloorByDevice = LinkedHashMap<String, EcgCaptureLifecycleState>()

    // A durable RUNNING claim is still retractable until Main submits START. Latches sharing
    // this backing share its outstanding journal IDs. Process death conservatively retains RUNNING.
    private data class DispatchClaim(val entryId: String, var accepted: Boolean = false)
    private val dispatchClaims = synchronized(claimsByBacking) {
        claimsByBacking.getOrPut(lock) { mutableMapOf() }
    }

    private fun writeLifecycle(device: String, state: EcgCaptureLifecycleState, entry: String? = null): Boolean {
        if (!backing.writeLifecycle(device, state, entry)) return false
        dispatchClaims.remove(device)
        return true
    }

    private fun hasUnsentStart(device: String) = dispatchClaims[device]?.accepted == false || backing.unsentEntry(device) != null

    private fun persistedState(device: String) =
        if (hasUnsentStart(device)) EcgCaptureLifecycleState.IDLE else backing.readLifecycle(device)

    private fun stateForLocked(deviceId: String): EcgCaptureLifecycleState {
        val persisted = persistedState(deviceId)
        val floor = conservativeFloorByDevice[deviceId]
        return when {
            floor == null -> persisted
            floor.mayBeRunning && !persisted.mayBeRunning -> floor
            floor == EcgCaptureLifecycleState.STOP_PENDING && persisted == EcgCaptureLifecycleState.RUNNING ->
                EcgCaptureLifecycleState.STOP_PENDING
            else -> persisted
        }
    }

    fun stateFor(deviceId: String): EcgCaptureLifecycleState = synchronized(lock) {
        stateForLocked(deviceId)
    }

    fun mayBeRunning(deviceId: String): Boolean = stateFor(deviceId).mayBeRunning

    fun ackedOffOpcodesFor(deviceId: String): Set<Int> = synchronized(lock) {
        pendingByDevice[deviceId]?.ackedOffOpcodes?.toSet().orEmpty()
    }

    fun currentStopAttemptId(deviceId: String): Long? = synchronized(lock) {
        pendingByDevice[deviceId]?.stopAttemptId
    }

    internal fun hasPersistedStopPending(device: String) = synchronized(lock) {
        backing.readLifecycle(device) == EcgCaptureLifecycleState.STOP_PENDING
    }

    internal fun retryPersistedStop(device: String, link: Int): Long? = synchronized(lock) {
        if (hasPersistedStopPending(device)) onStopRequested(device, link) else null
    }

    internal fun prepareStart(device: String, entryId: String, stillSelected: () -> Boolean): Boolean =
        synchronized(lock) {
            if (stateForLocked(device).mayBeRunning || !stillSelected()) return@synchronized false
            writeLifecycle(device, EcgCaptureLifecycleState.RUNNING, entryId)
        }

    internal fun persistDispatchClaim(device: String, entryId: String): Boolean = synchronized(lock) {
        if (backing.unsentEntry(device) != entryId || stateForLocked(device).mayBeRunning) return@synchronized false
        if (!writeLifecycle(device, EcgCaptureLifecycleState.RUNNING)) return@synchronized false
        dispatchClaims[device] = DispatchClaim(entryId)
        true
    }

    /** The caller takes the selection monitor only after this latch lock. Accept and mint together. */
    internal fun <T> claimStartForDispatch(device: String, entryId: String, mint: (() -> Unit) -> T?): T? = synchronized(lock) {
        val claim = dispatchClaims[device] ?: return@synchronized null
        if (claim.entryId != entryId || claim.accepted || conservativeFloorByDevice[device]?.mayBeRunning == true) {
            return@synchronized null
        }
        mint { claim.accepted = true }
    }

    internal fun finishDispatch(device: String, entryId: String, submitted: Boolean): Unit = synchronized(lock) {
        val claim = dispatchClaims[device]
        if (claim?.entryId == entryId && claim.accepted) {
            if (submitted) dispatchClaims.remove(device) else claim.accepted = false
        }
    }

    internal fun discardUnsentStart(device: String, entryId: String): Boolean = synchronized(lock) {
        val claim = dispatchClaims[device]
        if (backing.unsentEntry(device) != entryId && !(claim?.entryId == entryId && !claim.accepted)) return@synchronized true
        // A Stop requested during preparation can have a conservative floor after a failed commit.
        writeLifecycle(device, stateForLocked(device))
    }

    /** Retryable copy-before-clear; obsolete link replies never move to the canonical identity. */
    internal fun migrateVerifiedIdentity(oldDevice: String, newDevice: String): Boolean = synchronized(lock) {
        if (oldDevice == newDevice) return@synchronized true
        if (dispatchClaims[oldDevice]?.accepted == true || dispatchClaims[newDevice]?.accepted == true) return@synchronized false
        val old = stateForLocked(oldDevice)
        if (!old.mayBeRunning) {
            return@synchronized !hasUnsentStart(oldDevice) || writeLifecycle(oldDevice, EcgCaptureLifecycleState.IDLE)
        }
        // A previously refused Stop may exist only in this latch. Make the source recoverable first.
        if (old != persistedState(oldDevice) && !writeLifecycle(oldDevice, old)) return@synchronized false
        val merged = if (stateForLocked(newDevice) == EcgCaptureLifecycleState.STOP_PENDING)
            EcgCaptureLifecycleState.STOP_PENDING else old
        if (!writeLifecycle(newDevice, merged)) return@synchronized false
        pendingByDevice.remove(newDevice)
        pendingByDevice.remove(oldDevice)
        if (!writeLifecycle(oldDevice, EcgCaptureLifecycleState.IDLE)) return@synchronized false
        conservativeFloorByDevice.remove(oldDevice)
        true
    }

    /**
     * Synchronously latch `RUNNING` BEFORE enqueueing start commands so a mid-sequence drop or
     * process death still offers Stop. Returns `true` ONLY when durable `commit()` succeeded; when
     * `false`, the caller MUST withhold all ECG START commands.
     */
    fun onStartRequested(deviceId: String): Boolean = synchronized(lock) {
        if (!writeLifecycle(deviceId, EcgCaptureLifecycleState.RUNNING)) {
            return@synchronized false
        }
        pendingByDevice.remove(deviceId)
        conservativeFloorByDevice.remove(deviceId)
        true
    }

    /**
     * Transition to `STOP_PENDING` when stop commands are issued on [linkGeneration].
     * Keeps `mayBeRunning == true`, starts a fresh monotonic `stopAttemptId`, and resets per-attempt
     * dispatched-OFF / ACK tracking so older stop attempts or delayed START replies can never satisfy it.
     * If persistence fails, preserves conservative `STOP_PENDING` state in memory so Stop stays offered.
     */
    fun onStopRequested(deviceId: String, linkGeneration: Int = 0): Long = synchronized(lock) {
        val attemptId = ++nextStopAttemptId
        pendingByDevice[deviceId] = PendingVerification(
            stopAttemptId = attemptId,
            linkGeneration = linkGeneration,
        )
        val persisted = writeLifecycle(deviceId, EcgCaptureLifecycleState.STOP_PENDING)
        if (persisted) {
            conservativeFloorByDevice.remove(deviceId)
        } else {
            conservativeFloorByDevice[deviceId] = EcgCaptureLifecycleState.STOP_PENDING
        }
        attemptId
    }

    /**
     * Record an OFF command (`124`, `125`, or `139`) that was actually submitted to GATT for the
     * active stop attempt `(deviceId, linkGeneration, stopAttemptId)` with outbound [commandSeq].
     * Commands refused before GATT or belonging to an older attempt/link are ignored.
     */
    fun onOffCommandDispatched(
        deviceId: String,
        linkGeneration: Int,
        stopAttemptId: Long,
        opcode: Int,
        commandSeq: Int,
    ): Boolean = synchronized(lock) {
        if (opcode !in REQUIRED_OFF_OPCODES) return@synchronized false
        val pending = pendingByDevice[deviceId] ?: return@synchronized false
        if (pending.linkGeneration != linkGeneration || pending.stopAttemptId != stopAttemptId) {
            return@synchronized false
        }
        if (commandSeq !in 0 until UNVERIFIED_OFF_SEQ) return@synchronized false
        val slots = sequenceSlots(linkGeneration, opcode) ?: return@synchronized false
        val owner = slots[commandSeq]
        if (owner != 0L && owner != stopAttemptId) return@synchronized false
        slots[commandSeq] = stopAttemptId
        pending.dispatchedSeqByOpcode[opcode] = commandSeq
        true
    }

    /** Roll back a tentative OFF dispatch registration when GATT rejected submission before sending. */
    fun rollbackOffCommandDispatch(
        deviceId: String,
        linkGeneration: Int,
        stopAttemptId: Long,
        opcode: Int,
        commandSeq: Int,
    ) = synchronized(lock) {
        val pending = pendingByDevice[deviceId] ?: return@synchronized
        if (pending.linkGeneration != linkGeneration || pending.stopAttemptId != stopAttemptId) return@synchronized
        if (pending.dispatchedSeqByOpcode[opcode] == commandSeq) {
            pending.dispatchedSeqByOpcode.remove(opcode)
            pending.ackedOffOpcodes.remove(opcode)
            pending.failedOffOpcodes.remove(opcode)
            pending.allOffAckedAtMs = null
        }
    }

    /**
     * Record a `0x24` command response for `(deviceId, linkGeneration, opcode, echoedCommandSeq)`
     * during `STOP_PENDING`.
     *
     * Accepts `success == true` ONLY when `(deviceId, linkGeneration, current stopAttemptId, opcode,
     * echoedCommandSeq)` matches a dispatched OFF command of the **current** stop attempt.
     * Delayed START replies, older stop-attempt replies, and un-dispatched opcodes are ignored.
     * If a matched OFF command returns non-SUCCESS, records failure and keeps `STOP_PENDING`.
     * Returns `true` when all three OFF ACKs for the current attempt are confirmed (quiet window active).
     */
    fun onOffCommandResponse(
        deviceId: String,
        linkGeneration: Int,
        opcode: Int,
        echoedCommandSeq: Int,
        success: Boolean,
        nowMs: Long,
    ): Boolean = synchronized(lock) {
        if (stateForLocked(deviceId) != EcgCaptureLifecycleState.STOP_PENDING) return@synchronized false
        if (opcode !in REQUIRED_OFF_OPCODES) return@synchronized false
        val pending = pendingByDevice[deviceId] ?: return@synchronized false
        if (pending.linkGeneration != linkGeneration || sequenceLink != linkGeneration) return@synchronized false
        val expectedSeq = pending.dispatchedSeqByOpcode[opcode] ?: return@synchronized false
        if (expectedSeq != echoedCommandSeq) return@synchronized false
        if (!success) {
            pending.failedOffOpcodes.add(opcode)
            pending.ackedOffOpcodes.remove(opcode)
            pending.allOffAckedAtMs = null
            return@synchronized false
        }
        pending.failedOffOpcodes.remove(opcode)
        pending.ackedOffOpcodes.add(opcode)
        val allAcked = pending.failedOffOpcodes.isEmpty() &&
            pending.ackedOffOpcodes.containsAll(REQUIRED_OFF_OPCODES)
        if (allAcked && pending.allOffAckedAtMs == null) {
            pending.allOffAckedAtMs = nowMs
        }
        allAcked
    }

    /**
     * Record an incoming verified R17 ECG frame at [nowMs].
     * While `STOP_PENDING`, this pushes out the quiet-window anchor so cessation cannot be declared
     * while R17 frames are still arriving.
     */
    fun onR17FrameReceived(deviceId: String, nowMs: Long) = synchronized(lock) {
        if (stateForLocked(deviceId) == EcgCaptureLifecycleState.STOP_PENDING) {
            pendingByDevice[deviceId]?.let { pending ->
                pending.lastR17AtMs = maxOf(pending.lastR17AtMs ?: Long.MIN_VALUE, nowMs)
            }
        }
    }

    /**
     * Evaluate whether verified cessation has been achieved at [nowMs]:
     * 1. State is `STOP_PENDING`,
     * 2. All three OFF command responses (`124`, `125`, `139`) for the current stop attempt were
     *    dispatched to GATT and replied with `SUCCESS` status (and zero matched failures),
     * 3. At least [quietWindowMs] has elapsed since BOTH the 3rd OFF ACK and the most recent R17 frame, AND
     * 4. Persisting `IDLE` succeeds (otherwise conservative `STOP_PENDING` is preserved).
     *
     * Transitions to `IDLE` ONLY when all 4 conditions hold.
     */
    fun evaluateQuietWindow(deviceId: String, nowMs: Long): EcgCaptureLifecycleState = synchronized(lock) {
        val current = stateForLocked(deviceId)
        if (current != EcgCaptureLifecycleState.STOP_PENDING) return@synchronized current
        val pending = pendingByDevice[deviceId] ?: return@synchronized current
        if (pending.failedOffOpcodes.isNotEmpty()) return@synchronized current
        val allAckedAt = pending.allOffAckedAtMs ?: return@synchronized current
        if (!pending.ackedOffOpcodes.containsAll(REQUIRED_OFF_OPCODES)) return@synchronized current
        val quietAnchor = maxOf(allAckedAt, pending.lastR17AtMs ?: Long.MIN_VALUE)
        if (nowMs - quietAnchor >= quietWindowMs) {
            if (!writeLifecycle(deviceId, EcgCaptureLifecycleState.IDLE)) {
                conservativeFloorByDevice[deviceId] = EcgCaptureLifecycleState.STOP_PENDING
                return@synchronized EcgCaptureLifecycleState.STOP_PENDING
            }
            pendingByDevice.remove(deviceId)
            conservativeFloorByDevice.remove(deviceId)
            return@synchronized EcgCaptureLifecycleState.IDLE
        }
        current
    }

    /**
     * Handle link disconnect: clear transient in-memory ACK progress from the dead link, while
     * KEEPING `RUNNING` or `STOP_PENDING` persisted so Stop remains offered on reconnect.
     */
    fun onDisconnected(deviceId: String): EcgCaptureLifecycleState = synchronized(lock) {
        pendingByDevice.remove(deviceId)
        stateForLocked(deviceId)
    }

    companion object {
        private val claimsByBacking = WeakHashMap<Any, MutableMap<String, DispatchClaim>>()
        internal const val UNVERIFIED_OFF_SEQ = 255
        const val DEFAULT_QUIET_WINDOW_MS = 10_000L

        /** All three Labrador OFF opcodes that must ACK with success before cessation can complete. */
        val REQUIRED_OFF_OPCODES: Set<Int> = setOf(
            MgCommandGate.OPCODE_TOGGLE_LABRADOR_DATA_GENERATION, // 124
            MgCommandGate.OPCODE_TOGGLE_LABRADOR_RAW_SAVE,        // 125
            MgCommandGate.OPCODE_TOGGLE_LABRADOR_FILTERED,        // 139
        )
    }
}
