package com.noop.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.content.SharedPreferences
import android.os.Looper
import com.noop.protocol.CommandNumber
import com.noop.protocol.FeatureFlagWriteGate
import com.noop.protocol.DeviceFamily
import com.noop.protocol.DeviceConfigReadProbe
import com.noop.protocol.DeviceConfigWriteGate
import com.noop.protocol.GenericHrProfileGate
import com.noop.protocol.Framing
import com.noop.prefs.NoopPrefs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.update
import java.util.BitSet
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import com.noop.ble.gatt.GattOpKind
import com.noop.ble.gatt.GattOps
import com.noop.ble.gatt.GattQueue
import com.noop.ble.link.LinkController
import com.noop.ble.link.LinkInput

/**
 * Pending outbound writes. Android's GATT stack allows ONE in-flight write at a time:
 * a second writeCharacteristic before onCharacteristicWrite silently fails. The Swift app
 * leaned on CoreBluetooth's internal queue; here we serialise writes ourselves. Each queued
 * item is the fully-framed byte array + its write type (with/without response).
 *
 * Primary 3-arg constructor signature is preserved verbatim for reflection-based tests
 * (`WriteWatchdogTest`); link-generation and stream-arm metadata live as body properties.
 */
internal data class PendingWrite(val frame: ByteArray, val withResponse: Boolean, val cmd: CommandNumber? = null) {
    var busySinceMs: Long? = null
    var ownerGatt: BluetoothGatt? = null
    var linkGeneration: Int = 0
    var streamRequest: com.noop.ble.ledger.StreamRequest? = null
    var historyTicket: Int? = null
    var ackOwner: com.noop.ble.offload.HistoryAttemptIdentity? = null
    var ackResult: CompletableDeferred<com.noop.ble.offload.AckDisposition>? = null
    var positiveAck: Boolean = false
    var mgGateRequest: MgCommandGate.CommandRequest? = null
    var mgEnqueueContext: MgCommandGate.GateContext? = null
    var commandSeq: Int? = null
    var ecgStopAttemptId: Long? = null
    var ecgStopDeviceId: String? = null
    var claspStart: ClaspStartDispatch? = null
    var reconTicket: Long? = null
    var imuToken: Long? = null
    var imuStopAttempt = 0L
    var r22EnableRunToken: Long? = null
    var r22EnableConfigKey: String? = null
    var r22DisableWrite: ActiveBleProbe.R22Disable? = null
    var renameArmToken: Long? = null
    var renameSafeLogName: String? = null
    var alarm: StrapAlarmWrite? = null
}

internal data class MgConfigKey(val deviceKey: String, val name: String)

internal data class DispatchedMgRead(val key: MgConfigKey, val opcode: Int, val mutationEpoch: Long?)

internal data class PendingR22EnableCommand(
    val runToken: Long,
    val linkGeneration: Int,
    val commandSeq: Int,
    val configKey: String,
)

internal class WhoopCommandSenderState(private val a: WhoopClientAssembly) {
    internal val strapClock = StrapClockState()
    internal val strapAlarm = StrapAlarmState()

    /** Per-device pre-write baseline snapshot store for persistent MG config mutations (`MG-F05`/`MG-F06`). */
    internal var mgConfigSnapshotStore: MgConfigSnapshotStore =
        MgConfigSnapshotStore(MgConfigSnapshotStore.SharedPrefsBacking(a.context))

    internal val mgReadBackLock = Any()

    internal val pendingMgMutations = mutableMapOf<PendingWrite, MgConfigKey>()

    internal val mutationEpochs = mutableMapOf<MgConfigKey, Long>()

    internal val dispatchedMgReads = mutableMapOf<Pair<Int, Int>, DispatchedMgRead>()

    // Reserve at framing so even queued requests cannot alias. A BUSY return can still deliver.
    internal val retiredPreMutationReadSeqs = mutableMapOf<String, BitSet>()

    // A BUSY GET reserves (opcode, seq) for its original key's retries. Framing already makes
    // the sequence unique per key. A keyless terminal reply closes the pair even to that key.
    internal val fencedKeylessGetPairs = mutableMapOf<Pair<Int, Int>, String?>()

    internal val usedFeatureFlagWriteSeqs = BitSet(256) // opcode 120 ACKs carry no key

    internal val mgReadBackValues = mutableMapOf<MgConfigKey, String>()

    internal val mgBaselinedThisLink = mutableSetOf<MgConfigKey>()

    @Volatile internal var lastMgRestoreVerification: MgConfigSnapshotStore.RestoreVerification? = null

    internal val r22EnableLock = Any()

    internal var r22EnableRunToken: Long = 0L

    internal var r22EnableActiveLinkGeneration: Int = -1

    internal var r22EnableActiveDeviceKey: String? = null

    internal var r22EnableDeepDataOptOutGen: Long = 0L

    internal var r22EnableSettingWritesOptOutGen: Long = 0L

    internal val r22EnableScheduledRunnables = mutableListOf<Runnable>()

    /** Actually GATT-dispatched R22 enable commands awaiting terminal response, keyed by echoed seq. */
    internal val r22PendingBySeq = LinkedHashMap<Int, PendingR22EnableCommand>()

    /** Flags scheduled in the current R22 enable run that have not yet been dispatched or cancelled. */
    internal var r22RemainingUnsent: Int = 0

    /** True only while an R22 enable burst is awaiting responses (`MG-F03`). */
    @Volatile internal var r22EnableInFlight: Boolean = false

    @Volatile internal var r22EnablePendingCount: Int = 0

    internal var r22EnableTimeoutRunnable: Runnable? = null

    /** Strongly-held opt-out listeners (`N2`): disabling R22 or setting writes cancels any active burst immediately. */
    internal val deepDataOptOutListener: () -> Unit = { a.cancelR22EnableBurst() }

    internal val settingWritesOptOutListener: () -> Unit = { a.cancelR22EnableBurst() }

    internal val experimentPrefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if ((key == null || key == PuffinExperiment.KEY_DEEP_DATA) && !a.puffinExperiment.isDeepDataEnabled) {
            a.cancelR22EnableBurst()
        }
    }

    internal val noopPrefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if ((key == null || key == NoopPrefs.KEY_STRAP_SETTING_WRITES) && !a.settingWritesAllowed()) {
            a.cancelR22EnableBurst()
        }
    }

    /** Transport-only state, independent of the diagnostic ledger. Main looper only. */
    internal var realtimeAcceptedOnWireThisLink = false

    internal val writeQueue = ConcurrentLinkedQueue<PendingWrite>()

    // @Volatile: read on the main looper in drainWriteQueue but CLEARED from the GATT binder thread in the
    // write-completion callbacks - the barrier guarantees the main-thread drain sees the flag flip promptly
    // (else a queued write could stall until the next drain trigger).
    @Volatile internal var writeInFlight = false
        set(value) {
            field = value
            if (!value) a.operations.wake()
        }

    internal var expectedWrite: BluetoothGattCharacteristic? = null
    internal var expectedAck: PendingWrite? = null
    internal val submittedAcks = mutableMapOf<Int, PendingWrite>()
    internal val submittedAckDeadlineMs = mutableMapOf<Int, Long>()
    /**
     * Opcode-23 sequence numbers that timed out / failed / went unanswered on [ackGeneration].
     * Quarantined for the lifetime of this connection generation (cleared ONLY on link disconnect
     * or generation change) so a delayed response from an earlier block can NEVER confirm or free
     * a reused sequence slot on the same link.
     */
    internal val quarantinedAckSeqs = mutableSetOf<Int>()
    internal var ackGeneration = -1

    /** #791: set while [writeBondFrame]'s out-of-queue confirmed write is outstanding, so its completion is
     *  not mistaken for evidence about a frame held for retry. @Volatile: set on the main looper, read and
     *  cleared from the GATT binder thread in onCharacteristicWrite. */
    @Volatile internal var bondWriteOutstanding = false

    /** A frame being retried after a transient BUSY rejection. Held here rather than re-added to the
     *  queue so it keeps its place AHEAD of later commands — command order matters (e.g. SET_CLOCK
     *  before SET_ALARM_TIME). Owned by the main looper. */
    internal var pendingRetry: PendingWrite? = null
        set(value) {
            a.invalidatePendingRetryTimer()
            field = value
        }

    internal var pendingRetryToken: Long = 0L

    internal var pendingRetryRunnable: Runnable? = null

    internal var writeGeneration = 0

    internal var writeWatchdogGen = 0

    internal var watchdogCmd: CommandNumber? = null

    internal var writeRetries = 0

    /** Descriptor-write queue: enabling notifications is also a one-at-a-time GATT operation. */
    internal val cccdQueue = ConcurrentLinkedQueue<BluetoothGattCharacteristic>()

    // @Volatile: the CCCD-write twin of [writeInFlight] - read on the main looper in drainCccdQueue but
    // CLEARED from the GATT binder thread in onDescriptorWrite, so the barrier stops a subscription write
    // from stalling on a stale flag (which would leave a notify channel un-enabled → no live data).
    @Volatile internal var cccdInFlight = false

    /** Bounded retries for a transiently-BUSY CCCD write, so a single rejected subscribe doesn't
     *  permanently kill a stream (HR/battery/events). Reset per connection in [reset].
     *
     *  Keyed PER CHARACTERISTIC since 2026-11-22 ([CccdDrainPolicy]). One shared counter, cleared only on
     *  a confirmed subscribe, meant a run of failures spent a single budget between all four puffin
     *  characteristics: on the 18:45 link of the tester log the four of them burned eight attempts in
     *  under half a second and every one was dropped. Concurrent because the entry is cleared from the
     *  GATT binder thread in onDescriptorWrite and read on the main looper in drainCccdQueue. */
    internal val cccdRetriesByChar = ConcurrentHashMap<UUID, Int>()

    /** Puffin notify characteristics CONFIRMED on this link, filled in onDescriptorWrite and cleared in
     *  [reset]. The offload arrives on those channels, so this is what [CccdDrainPolicy.handshakeMayComplete]
     *  reads before the handshake tail runs, and what keeps an empty offload on an incompletely subscribed
     *  link out of the empty-offload streak.
     *
     *  A SET of characteristics and not a count of confirmations: the keep-alive's recovery re-queues
     *  all four, so two channels confirming a second time would have reached four and declared the
     *  subscriptions complete while two had never worked once. */
    internal val confirmedNotifyChars = java.util.Collections.newSetFromMap(ConcurrentHashMap<UUID, Boolean>())

    /** Recoveries the keep-alive has already spent on a handshake that never finished, on this link.
     *  Bounded by [CccdDrainPolicy.recovery] so a strap that cannot subscribe is not bounced forever. */
    internal var handshakeRecoveryAttempts = 0

    /** The characteristic whose descriptor write holds the GATT slot right now, so the timeout below can
     *  re-queue exactly that one. Written and read on the main looper. */
    internal var cccdInFlightChar: BluetoothGattCharacteristic? = null

    /** Sequence of the descriptor operation owning the timeout. */
    internal val cccdInFlightSeq = AtomicInteger(0)

    /** The sequence the currently armed timeout was armed for. */
    @Volatile internal var cccdTimeoutSeq = -1

    /** #2026-11-22: takes the GATT slot back from a descriptor write that was ACCEPTED and never
     *  completed. Without it `cccdInFlight` latched for the whole link (the 21:24 link: no failure line,
     *  no further subscribe, no offload for 36 146 s). Cancelled in onDescriptorWrite and in [reset]. */
    internal val cccdTimeoutRunnable = Runnable {
        val ch = cccdInFlightChar
        val armedFor = cccdTimeoutSeq
        if (!cccdInFlight || ch == null || armedFor != cccdInFlightSeq.get()) return@Runnable
        a.log(a.linkController.cccdWriteTimedOutLine(ch.uuid.toString()))
        // Android supplies no operation ID. Retrying before the old callback arrives
        // could let it complete the retry instead of the operation that timed out.
        a.retireFailedSetup("CCCD for ${ch.uuid}")
    }

    /** The BUSY-retry kick for [drainCccdQueue], a NAMED runnable so teardown can cancel a pending
     *  subscribe-retry that would otherwise re-enter a dead descriptor write (#314). It re-drains using
     *  the CURRENT [gatt]; if the link is already torn down ([gatt] is null) the drain is a no-op. */
    internal val drainCccdRetryRunnable = Runnable { a.link.gatt?.let { a.drainCccdQueue(it) } }

    /** Set once startSession() has fired the first command, so it runs exactly once per connection. */
    internal var sessionStarted = false

    /** #900: resp_cmd names whose raw COMMAND_RESPONSE frame has already been dumped this connection, so the
     *  provenance dump fires once per command per session (a 4.0's per-poll battery reads would otherwise
     *  flood the strap log). Cleared in reset(). */
    internal val rawDumpedRespCmds = mutableSetOf<String>()

    /** Android supplies no request identifier. A silent accepted write retires this handle. */
    internal val writeResponseWatchdogRunnable = Runnable {
        if (!writeInFlight || writeWatchdogGen != writeGeneration || a.link.gatt == null) return@Runnable
        a.projection._state.update { it.copy(writeStalled = true) }
        val operation = "write response for ${watchdogCmd?.name ?: "raw frame"}"
        if (bondWriteOutstanding || a.link.clientHelloWriteAtMs != null) a.retireFailedSetup(operation)
        else a.retireTimedOutOperation(operation)
    }
}

internal fun WhoopClientAssembly.mgConfigKey(devId: String, name: String) =
    MgConfigKey(com.noop.ble.ledger.LinkDeviceKey.of(devId), name)

internal fun WhoopClientAssembly.mgGateDeviceId(): String = deviceId.ifBlank { link.lastDeviceAddress ?: "whoop5" }

internal fun WhoopClientAssembly.invalidateMgConfigReadBack(devId: String, key: String) = synchronized(commands.mgReadBackLock) {
    val config = mgConfigKey(devId, key)
    commands.mutationEpochs[config] = commands.mutationEpochs.getOrDefault(config, 0L) + 1
    commands.mgReadBackValues.remove(config)
    commands.lastMgRestoreVerification = null
}

internal fun WhoopClientAssembly.releasePendingMgMutation(item: PendingWrite) {
    if (item.mgGateRequest?.configKey != null) synchronized(commands.mgReadBackLock) {
        commands.pendingMgMutations.remove(item)
    }
}

internal fun WhoopClientAssembly.clearMgConfigReadBackCache(linkReset: Boolean = true) = synchronized(commands.mgReadBackLock) {
    if (linkReset) {
        commands.retiredPreMutationReadSeqs.clear()
        commands.fencedKeylessGetPairs.clear()
        commands.usedFeatureFlagWriteSeqs.clear()
    }
    commands.pendingMgMutations.clear()
    commands.dispatchedMgReads.clear()
    commands.mgReadBackValues.clear()
    commands.mgBaselinedThisLink.clear()
    commands.lastMgRestoreVerification = null
    probes.advertisingNameProbeSeq = null
}

internal fun WhoopClientAssembly.allocateMgSequence(
    cmd: CommandNumber,
    payload: ByteArray,
    generation: Int,
    ecgStopAttemptId: Long? = null,
): Int? {
    if (cmd.rawValue in EcgCaptureStopLatch.REQUIRED_OFF_OPCODES) {
        if (generation != history.connectGeneration) return null
        return probes.ecgCaptureStopLatch.allocateCommandSeq(
            generation, cmd.rawValue, MgCommandGate.isSafeStopOrRestorePayload(cmd.rawValue, payload),
            ecgStopAttemptId, link.seq::incrementAndGet,
        )
    }
    if (cmd == CommandNumber.START_RAW_DATA || cmd == CommandNumber.STOP_RAW_DATA || cmd == CommandNumber.TOGGLE_IMU_MODE)
        return capture.imuSession.latch.allocate(generation,cmd.rawValue,link.seq::incrementAndGet)
    val name = when (cmd) {
        CommandNumber.GET_DEVICE_CONFIG_VALUE, CommandNumber.GET_FF_VALUE ->
            DeviceConfigWriteGate.keyNameInSendPayload(payload) ?: return null
        CommandNumber.GET_ADVERTISING_NAME -> ADVERTISING_NAME_SNAPSHOT_KEY
        CommandNumber.SET_CONFIG -> null
        else -> return link.seq.incrementAndGet() and 0xff
    }
    return synchronized(commands.mgReadBackLock) {
        if (generation != history.connectGeneration) return null
        val used = if (name == null) commands.usedFeatureFlagWriteSeqs
            else commands.retiredPreMutationReadSeqs.getOrPut(name) { BitSet(256) }
        var previous: Int
        var next: Int
        do {
            previous = link.seq.get()
            val offset = (1..256).firstOrNull {
                val candidate = (previous + it) and 0xff
                !used[candidate] && (cmd.rawValue to candidate) !in commands.fencedKeylessGetPairs &&
                    (name == null || (generation to candidate) !in commands.dispatchedMgReads)
            } ?: return null
            next = previous + offset
        } while (!link.seq.compareAndSet(previous, next))
        val wireSeq = next and 0xff
        used.set(wireSeq)
        wireSeq
    }
}

// Main serializes dispatch and notifications. Snapshot the epoch before calling GATT,
// then publish the request only if the stack accepts it. A concurrent enqueue advances
// the epoch, so it invalidates even a reply received immediately after submission.
internal fun WhoopClientAssembly.submitMgRead(item: PendingWrite, submit: () -> Boolean): Boolean? {
    val req = item.mgGateRequest!!
    val name = if (req.opcode == CommandNumber.GET_ADVERTISING_NAME.rawValue) ADVERTISING_NAME_SNAPSHOT_KEY
        else DeviceConfigWriteGate.keyNameInSendPayload(req.payload) ?: return null
    val key = mgConfigKey(item.mgEnqueueContext!!.deviceId, name)
    val slot = item.linkGeneration to item.commandSeq!!
    val pair = req.opcode to slot.second
    val read = synchronized(commands.mgReadBackLock) {
        // After sequence wrap, a reply to an unresolved GET would be ambiguous.
        if (slot in commands.dispatchedMgReads || (pair in commands.fencedKeylessGetPairs && commands.fencedKeylessGetPairs[pair] != name)) return null
        val epoch = if (key in commands.pendingMgMutations.values) null else commands.mutationEpochs.getOrDefault(key, 0L)
        DispatchedMgRead(key, req.opcode, epoch)
    }
    val accepted = submit()
    synchronized(commands.mgReadBackLock) {
        if (item.ownerGatt === link.gatt && item.linkGeneration == history.connectGeneration) {
            if (accepted) commands.dispatchedMgReads[slot] = read
            else if (DeviceConfigReadProbe.isReadOnlyOpcode(req.opcode)) commands.fencedKeylessGetPairs[pair] = name
        }
    }
    return accepted
}

internal fun WhoopClientAssembly.consumeMgRead(opcode: Int, seq: Int?): DispatchedMgRead? {
    val slot = history.connectGeneration to (seq ?: return null)
    val read = commands.dispatchedMgReads[slot] ?: return null
    if (read.opcode != opcode || read.key.deviceKey != com.noop.ble.ledger.LinkDeviceKey.of(mgGateDeviceId())) return null
    commands.dispatchedMgReads.remove(slot)
    return read.takeIf { it.mutationEpoch == commands.mutationEpochs.getOrDefault(it.key, 0L) }
}

internal fun WhoopClientAssembly.captureMgConfigRead(opcode: Int, response: DeviceConfigReadProbe.ValueResponse): String? =
    synchronized(commands.mgReadBackLock) {
        val echoedKey = DeviceConfigWriteGate.keyNameInSendPayload(byteArrayOf(1) + response.record)
        val seq = response.echoedSeq ?: return null
        val pending = commands.dispatchedMgReads[history.connectGeneration to seq]
        if (commands.retiredPreMutationReadSeqs[echoedKey]?.get(seq) == true && pending?.key?.name != echoedKey) return null
        val pair = opcode to seq
        if (pair in commands.fencedKeylessGetPairs && commands.fencedKeylessGetPairs[pair] == null) return null
        // A retransmission without a reliably decoded key could also match another key's GET.
        val keylessRefusal = echoedKey == null && (response.isFailure || response.isUnsupported)
        if (keylessRefusal || (pending?.opcode == opcode && echoedKey != pending.key.name)) {
            commands.fencedKeylessGetPairs[pair] = null
        }
        val read = consumeMgRead(opcode, seq)
        if (response.isSuccess) {
            val name = read?.key?.name ?: echoedKey
            val value = name?.let(response::valueFor)
            if (name != null && value != null) {
                val devId = mgGateDeviceId()
                val key = mgConfigKey(devId, name)
                val hex = "%02x".format(value)
                val epoch = commands.mutationEpochs.getOrDefault(key, 0L)
                if (commands.mgConfigSnapshotStore.canMutatePersistentKey(devId, name)) {
                    if (read != null && (epoch > 0 || key !in commands.mgBaselinedThisLink)) commands.mgReadBackValues[key] = hex
                } else if (epoch == 0L || read != null) {
                    commands.mgConfigSnapshotStore.recordReadBaselineIfAbsent(devId, MgConfigSnapshotStore.Entry(name, opcode, hex))
                    commands.mgBaselinedThisLink.add(key)
                }
            }
        }
        read?.key?.name
    }

/** Consume the requested keys under the same lock that fences mutations and correlated replies. */
internal fun WhoopClientAssembly.verifyMgConfigRestoration(
    requiredBaselineKeys: Set<String>, evidenceKeys: Set<String> = requiredBaselineKeys,
): MgConfigSnapshotStore.RestoreVerification =
    synchronized(commands.mgReadBackLock) {
        val devId = mgGateDeviceId()
        val evidence = evidenceKeys.mapNotNull { name ->
            commands.mgReadBackValues[mgConfigKey(devId, name)]?.let { name to it }
        }.toMap()
        val result = commands.mgConfigSnapshotStore.clearVerifiedKeysAndVerify(devId, evidence, requiredBaselineKeys)
        val remaining = commands.mgConfigSnapshotStore.loadBaseline(devId)?.entries.orEmpty()
        for (key in evidence.keys) {
            if (key !in remaining) commands.mgReadBackValues.remove(mgConfigKey(devId, key))
        }
        commands.lastMgRestoreVerification = result
        if (result.restored) log("MG config snapshot: verified exact read-back restoration for $devId")
        else log("MG config snapshot: restoration unverified (${result.reason})")
        result
    }

internal fun WhoopClientAssembly.isR22EnableRunActiveForWrite(
    runToken: Long?,
    linkGeneration: Int,
    deviceId: String,
): Boolean = synchronized(commands.r22EnableLock) {
    runToken != null &&
        commands.r22EnableInFlight &&
        commands.r22EnableRunToken == runToken &&
        commands.r22EnableActiveLinkGeneration == linkGeneration &&
        commands.r22EnableActiveDeviceKey == deviceId &&
        commands.r22EnableDeepDataOptOutGen == PuffinExperiment.deepDataOptOutGeneration() &&
        commands.r22EnableSettingWritesOptOutGen == com.noop.prefs.NoopPrefs.settingWritesOptOutGeneration()
}

internal fun WhoopClientAssembly.purgeStaleR22QueuedWrites(revokedToken: Long) {
    val it = commands.writeQueue.iterator()
    while (it.hasNext()) {
        val entry = it.next()
        if (entry.r22EnableRunToken?.let { it <= revokedToken } == true) {
            it.remove()
            releasePendingMgMutation(entry)
        }
    }
    val purgeRetry = Runnable {
        val retry = commands.pendingRetry
        if (retry?.r22EnableRunToken?.let { it <= revokedToken } == true) {
            clearPendingRetry(retry)
        }
    }
    if (Looper.myLooper() == handler.looper) {
        purgeRetry.run()
    } else {
        handler.post(purgeRetry)
    }
}

internal fun WhoopClientAssembly.cancelR22EnableBurst() = cancelR22EnableBurst(null)

internal fun WhoopClientAssembly.cancelR22EnableBurst(expectedToken: Long?) {
    val toCancel: List<Runnable>
    val revokedToken: Long
    synchronized(commands.r22EnableLock) {
        if (expectedToken != null && expectedToken != commands.r22EnableRunToken) return
        commands.r22EnableTimeoutRunnable?.let(handler::removeCallbacks)
        commands.r22EnableTimeoutRunnable = null
        revokedToken = commands.r22EnableRunToken
        commands.r22EnableRunToken += 1L
        commands.r22EnableActiveLinkGeneration = -1
        commands.r22EnableActiveDeviceKey = null
        commands.r22PendingBySeq.clear()
        commands.r22RemainingUnsent = 0
        commands.r22EnableInFlight = false
        commands.r22EnablePendingCount = 0
        toCancel = commands.r22EnableScheduledRunnables.toList()
        commands.r22EnableScheduledRunnables.clear()
    }
    for (r in toCancel) handler.removeCallbacks(r)
    purgeStaleR22QueuedWrites(revokedToken)
}

internal fun WhoopClientAssembly.registerDispatchedR22Enable(
    runToken: Long,
    linkGeneration: Int,
    commandSeq: Int,
    configKey: String,
): Boolean {
    if (!isR22EnableRunActiveForWrite(runToken, linkGeneration, mgGateDeviceId()) ||
        !puffinExperiment.isDeepDataEnabled || !settingWritesAllowed()) return false
    val seqByte = commandSeq and 0xFF
    commands.r22PendingBySeq[seqByte] = PendingR22EnableCommand(runToken, linkGeneration, seqByte, configKey)
    commands.r22RemainingUnsent = (commands.r22RemainingUnsent - 1).coerceAtLeast(0)
    commands.r22EnablePendingCount = commands.r22RemainingUnsent + commands.r22PendingBySeq.size
    return true
}

internal fun WhoopClientAssembly.rollbackDispatchedR22Enable(runToken: Long, commandSeq: Int) = synchronized(commands.r22EnableLock) {
    if (commands.r22EnableRunToken != runToken) return@synchronized
    val seqByte = commandSeq and 0xFF
    val removed = commands.r22PendingBySeq.remove(seqByte)
    if (removed != null) {
        commands.r22RemainingUnsent += 1
        commands.r22EnablePendingCount = commands.r22RemainingUnsent + commands.r22PendingBySeq.size
    }
}

internal fun WhoopClientAssembly.noteDroppedR22Enable(runToken: Long, commandSeq: Int?) = synchronized(commands.r22EnableLock) {
    if (commands.r22EnableRunToken != runToken) return@synchronized
    val removed = if (commandSeq != null) commands.r22PendingBySeq.remove(commandSeq and 0xFF) else null
    if (removed == null) {
        commands.r22RemainingUnsent = (commands.r22RemainingUnsent - 1).coerceAtLeast(0)
    }
    commands.r22EnablePendingCount = commands.r22RemainingUnsent + commands.r22PendingBySeq.size
    if (commands.r22EnablePendingCount == 0) {
        commands.r22EnableInFlight = false
        commands.r22EnableTimeoutRunnable?.let(handler::removeCallbacks)
    }
}

internal fun WhoopClientAssembly.invalidatePendingRetryTimer() {
    commands.pendingRetryRunnable?.let(handler::removeCallbacks)
    commands.pendingRetryRunnable = null
    commands.pendingRetryToken++
}

internal fun WhoopClientAssembly.scheduleBusyRetry(item: PendingWrite, delayMs: Long) {
    val since = item.busySinceMs ?: diagnostics.diagnosticElapsedClock().also { item.busySinceMs = it }
    commands.pendingRetry = item
    val token = commands.pendingRetryToken
    val retry = Runnable {
        if (commands.pendingRetry != null && commands.pendingRetryToken == token) drainWriteQueue()
    }
    commands.pendingRetryRunnable = retry
    handler.postDelayed(retry, delayMs)
    handler.postDelayed(retry, (since + GattQueue.BUSY_WINDOW_MS - diagnostics.diagnosticElapsedClock()).coerceAtLeast(0))
}

/**
 * #791: drop a scheduled BUSY-retry because the write it would repeat has just completed.
 *
 * Called from `onCharacteristicWrite` (via the main looper, since [pendingRetry] is main-looper-only
 * state). A completion for a frame the stack said it refused means the refusal was wrong and the frame
 * went out, so repeating it would deliver the same command to the strap twice. Not re-draining here: the
 * caller's own `drainWriteQueue()` follows on the same looper and picks up the next queued frame.
 *
 * No-op when nothing is held for retry, which is the normal case for every successful write.
 */
internal fun WhoopClientAssembly.cancelRetryOfWriteDeliveredDespiteBusy(writtenChar: UUID?, fromBondWrite: Boolean) {
    if (!shouldCancelBusyRetryOnCompletion(writtenChar, commands.pendingRetry != null, fromBondWrite)) return
    val delivered = commands.pendingRetry ?: return
    clearPendingRetry(delivered)
    log(
        "write reported busy but then completed — dropping the duplicate retry of " +
            "${delivered.cmd?.name ?: "raw frame"} (#791)",
    )
}

internal fun WhoopClientAssembly.clearPendingRetry(item: PendingWrite) {
    releasePendingMgMutation(item)
    commands.pendingRetry = null
    commands.writeRetries = 0
}

/**
 * Send a command to the strap.
 * Port of `BLEManager.send(_:payload:writeType:)` — builds the framed COMMAND packet via
 * [Framing.buildCommand] and writes it to the command characteristic (61080002).
 *
 * Default write type is WITHOUT response (matching the Swift default), so existing call sites
 * (toggleRealtimeHR, getBatteryLevel, runHapticsPattern) are link-cheap. The bond write and any
 * acked command use WITH response.
 */
internal fun WhoopClientAssembly.send(cmd: CommandNumber, payload: ByteArray = byteArrayOf(0), withResponse: Boolean = false): Boolean =
    sendCommand(cmd, payload, withResponse)

private fun WhoopClientAssembly.admitsWhoop5HrProfile(payload: ByteArray): Boolean =
    GenericHrProfileGate.admitsSend(
        opcode = CommandNumber.TOGGLE_GENERIC_HR_PROFILE.rawValue,
        payload = payload,
        broadcastHrOptIn = puffinExperiment.broadcastHr,
    )

internal fun WhoopClientAssembly.sendCommand(
    cmd: CommandNumber,
    payload: ByteArray,
    withResponse: Boolean,
    ecgStopAttemptId: Long? = null,
    r22EnableRunToken: Long? = null,
    r22EnableConfigKey: String? = null,
    r22DisableWrite: ActiveBleProbe.R22Disable? = null,
    historyTicket: Int? = null,
    reconTicket: Long? = null,
    claspStart: ClaspStartDispatch? = null,
    validatedGatt: BluetoothGatt? = null,
    sequenceAllocated: ((Int) -> Unit)? = null,
): Boolean {
    if (disposed) return false
    // Forbidden opcodes (reboot, power-cycle, firmware, DFU, erase, update-mode) are refused for every
    // device family before any framing or queueing, so no byte is ever written for them.
    if (com.noop.protocol.CommandSendPolicy.isForbidden(cmd.rawValue)) {
        log("send(${cmd.name}) refused — opcode ${cmd.rawValue} is on the never-send list")
        return false
    }
    // Sole wire owner for opcode 23 is sendHistoryAck(Ack23Payload): refuse direct send() unconditionally,
    // whether history acknowledgement is ON or OFF.
    if (cmd == CommandNumber.HISTORICAL_DATA_RESULT) {
        log("Refusing direct HISTORICAL_DATA_RESULT — use sendHistoryAck")
        return false
    }
    // Sole owner of the strap's clock is StrapClock.kt: it reads the strap's time and asks the core before it sets it.
    if (cmd == CommandNumber.SET_CLOCK && !commands.strapClock.writing) {
        log("Refusing direct SET_CLOCK — the strap's clock is set only after it was read")
        return false
    }
    // Only StrapAlarm.kt changes the strap's alarm, and only by a step that the core gave it.
    val alarm = commands.strapAlarm.handingOver
    val isAlarmWrite = cmd == CommandNumber.SET_ALARM_TIME || cmd == CommandNumber.DISABLE_ALARM
    if (isAlarmWrite && alarm == null) {
        log("Refusing direct ${cmd.name} — the strap's alarm is changed only when the core says so")
        return false
    }
    if (reconTicket != null && !capture.mgRecon.allows(reconTicket, cmd.rawValue, payload)) return false
    if (claspStart != null && (validatedGatt == null || validatedGatt !== link.gatt || !claspDispatchCurrent(claspStart, validatedGatt))) return false
    val generation = claspStart?.linkGeneration ?: history.connectGeneration
    val mgPair = if (link.connectedFamily == DeviceFamily.WHOOP5) {
        buildMgGateCheck(cmd, payload, generation, enqueueR22RunToken = r22EnableRunToken, owner = claspStart?.ownerDeviceId)
    } else {
        null
    }
    // MG-F01/MG-F06: classify verified SAFE_STOP_OR_RESTORE BEFORE the legacy blanket
    // settingWritesAllowed() check so safe OFF / verified baseline restores remain reachable
    // even after "Allow writes to strap settings" is toggled OFF, while all enabling/mutating
    // persistent writes remain refused and all forbidden/device/link/family/bond checks stay enforced.
    val isVerifiedSafeStopOrRestore = mgPair != null &&
        mgPair.first.intent == MgCommandGate.Intent.SAFE_STOP_OR_RESTORE &&
        MgCommandGate.isSafeStopOrRestorePayload(
            mgPair.first.opcode,
            mgPair.first.payload,
            mgPair.first.isVerifiedSnapshotRestore,
        )
    // Persistent setting writes (rename 77/140, SET_DEVICE_CONFIG 119, SET_CONFIG 120) change what the strap stores:
    // refused unless the owner turned them on (except verified SAFE_STOP_OR_RESTORE on WHOOP 5/MG), and never
    // sent on their own at connect. The one thing a connect sends is a change that the user tapped and the strap has not
    // answered ([sendWaitingWishes], STRAP-048).
    if (com.noop.protocol.CommandSendPolicy.isPersistentSettingWrite(cmd.rawValue) &&
        !isVerifiedSafeStopOrRestore && !settingWritesAllowed()
    ) {
        log("send(${cmd.name}) refused — persistent strap setting writes are off")
        return false
    }
    val ownerGatt = validatedGatt ?: link.gatt
    val ch = capture.cmdCharacteristic
    if (ownerGatt == null || ch == null) {
        // Two very different states read identically before this. "not connected" is only true for
        // the first: the second is a live link whose service discovery has not yet produced the
        // command characteristic, and calling that a disconnection sent at least one investigation
        // looking for a dropped link that was never dropped. A diagnostic may only assert what it
        // can attribute.
        log(
            "send(${cmd.name}) ignored — " +
                if (link.gatt == null) "no link" else "link up, command characteristic not ready yet",
        )
        return false
    }
    // WHOOP 5.0/MG uses puffin (CRC16) command framing, not the WHOOP4 frame. The realtime-HR toggle
    // is hardware-confirmed (issue #17 — a 5/MG owner saw live HR on v1.13), which proves the strap
    // acts on puffin-framed commands. We now also send haptics (buzz) on that same proven transport —
    // experimental: the strap may or may not honor that specific command, but it's no longer a blind
    // guess. Everything else stays dropped (offload commands need the held work). WHOOP 4.0 unaffected.
    if (link.connectedFamily == DeviceFamily.WHOOP5) {
        val isHrProfile = cmd == CommandNumber.TOGGLE_GENERIC_HR_PROFILE
        if (isHrProfile && !admitsWhoop5HrProfile(payload)) {
            log("send(${cmd.name}) refused — 5/MG HR profile payload or opt-in not admitted")
            return false
        }
        // 5/MG allow-list: live HR, buzz, and the historical-offload pair (trigger + ack). The
        // offload commands ride the SAME proven puffin COMMAND frame as the Swift path
        // (whoop5HistoricalAckFrame = puffinCommandFrame(23, [0x01]+endData)). (#78)
        if (cmd != CommandNumber.TOGGLE_REALTIME_HR &&
            !(cmd in setOf(
                CommandNumber.START_RAW_DATA,
                CommandNumber.STOP_RAW_DATA,
                CommandNumber.TOGGLE_IMU_MODE,
            ) && (capture.groundTruthImuCommandAllowed || capture.imuWriteToken != null)) &&
            cmd != CommandNumber.RUN_HAPTICS_PATTERN &&
            cmd != CommandNumber.SEND_HISTORICAL_DATA &&
            // ABORT_HISTORICAL_TRANSMITS (20) over puffin: stop an offload already in flight, OR the
            // first member of the ECG START list (see the abort prelude). Allowed while one of
            // those two is true, so a default install can never form these bytes on a 5/MG — the
            // first gate is the same state the command is about, and the second is the send burst
            // itself. Non-destructive: the strap frees records on our HISTORY_END ack, not on this,
            // so an aborted drain re-offloads intact.
            //
            // NOTE [ecgProbeArmed] here is the SEND-BURST flag, not Apple's listen-window property of
            // the same name. Apple scopes its equivalent with a dedicated `ecgAbortOverride`; the two
            // admit the same one opcode over the same one call, by different mechanisms.
            !(cmd == CommandNumber.ABORT_HISTORICAL_TRANSMITS && (history.backfilling || probes.ecgProbeArmed)) &&
            // The three MG ECG ("Labrador") TOGGLES (124 / 125 / 139). Gated the HARD way, like
            // GET_BATTERY_PACK_INFO and unlike the 98/84 read probes: allowed ONLY while an ECG probe
            // run is actually in flight, so a default install cannot form these bytes at all. Unlike
            // those read probes these are WRITES that change strap state, and a strap left generating
            // is a battery cost the wearer did not ask for.
            //
            // `ecgProbeArmed` is set by ecgStartCapture/ecgStopCapture for the duration of the send
            // burst only. The opt-in and MG checks live in ecgGatesAllow at the call site, the same
            // split Apple uses: this clause answers "is a run in flight", not "is it permitted".
            !(cmd in setOf(
                CommandNumber.TOGGLE_LABRADOR_DATA_GENERATION,
                CommandNumber.TOGGLE_LABRADOR_RAW_SAVE,
                CommandNumber.TOGGLE_LABRADOR_FILTERED,
            ) && probes.ecgProbeArmed) &&
            cmd != CommandNumber.SET_CLOCK && cmd != CommandNumber.GET_CLOCK &&
            cmd != CommandNumber.GET_DATA_RANGE &&
            // Set, clear, and the question which alarm the strap holds.
            cmd != CommandNumber.SET_ALARM_TIME && cmd != CommandNumber.DISABLE_ALARM && cmd != CommandNumber.GET_ALARM_TIME &&
            // GET_EXTENDED_BATTERY_INFO (98) over puffin: read-only opcode probe (#592) — a real
            // WHOOP 5 (fw 50.38.1.0) already answered this number, proving the frame is at least
            // accepted. Driven only by probeExtendedBatteryInfo() (user-initiated, Test Centre gated).
            cmd != CommandNumber.GET_EXTENDED_BATTERY_INFO &&
            // GET_BODY_LOCATION_AND_STATUS (84) over puffin: read-only opcode probe (#690). Driven only by
            // probeBodyLocationAndStatus() (user-initiated, Test Centre gated); response decoded to a
            // diagnostic report only, never gates wear/scoring. Whether 5/MG answers is a hardware check.
            cmd != CommandNumber.GET_BODY_LOCATION_AND_STATUS &&
            // GET_BATTERY_PACK_INFO (151) over puffin: read-only read of the pack's charge/serial.
            // Gated HARDER than the 98/84 probes above — allowed ONLY while a probe is actually in
            // flight, the 117/118 treatment — because unlike those two this opcode has never been
            // sent to any strap by this app, so a default install must not be able to form these
            // bytes at all. Driven only by probeBatteryPackInfo() (user-initiated, Test Centre
            // gated). Whether a 5/MG answers at all is exactly the hardware question being asked.
            !(cmd == CommandNumber.GET_BATTERY_PACK_INFO &&
                probes._batteryPackProbe.value == WAITING_BATTERY_PACK_PROBE) &&
            // SET_ADVERTISING_NAME (140) over puffin: the #2338 rename WRITE. Reversible (rename
            // again), but NOT hardware-confirmed on a 5/MG and carrying a payload shape mirrored from
            // the 4.0 Harvard form rather than observed. Admitted ONLY while a user-confirmed write is
            // in flight, the 151 tier, so a default install can never form these bytes.
            !(cmd == CommandNumber.SET_ADVERTISING_NAME_5MG && probes.advertisingNameWriteArmed) &&
            // GET_ADVERTISING_NAME (141) over puffin: the #2338 read-only name probe. Gated like 151
            // above, the hardest of the three tiers, because this opcode has never been sent to any
            // strap by this app: allowed ONLY while a probe is actually in flight, so a default
            // install cannot form these bytes at all. The SET side (140) is not in CommandNumber, so
            // no code path can express a write no matter what this gate says.
            !(cmd == CommandNumber.GET_ADVERTISING_NAME &&
                probes._advertisingNameProbe.value == WAITING_ADVERTISING_NAME_PROBE) &&
            // START_FF_KEY_EXCHANGE (117) / SEND_NEXT_FF (118) over puffin: the READ-ONLY feature-flag
            // ENUMERATION probe (#761) — it reads the strap's own flag NAMES and writes no value. Gated
            // harder than the probes above: allowed ONLY while a probe is actually in flight, so on a
            // 5/MG a default install can never form these bytes. NOTE this whole allowlist is the 5/MG
            // path — WHOOP 4.0 has no send allowlist at all, so on a 4.0 the only thing keeping 117/118
            // off the wire is probeFeatureFlags()'s own Test Centre gate. Same practical result,
            // different mechanism, and worth knowing because the 4.0 is the family with a published key
            // dump to reproduce and so the likely first runner. The SET verbs (120 / 119) keep their own
            // separate opt-in clauses below and are never sent from this path. Driven only by
            // probeFeatureFlags() (user-initiated, Test Centre gated).
            !((cmd == CommandNumber.START_FF_KEY_EXCHANGE || cmd == CommandNumber.SEND_NEXT_FF) &&
                isFeatureFlagProbeActive()) &&
            // GET_DEVICE_CONFIG_VALUE (121) / GET_FF_VALUE (128) over puffin: the READ-ONLY
            // device-config READ probe (#103) — it asks for a key's VALUE and writes none. Gated the
            // same way as 117/118: allowed ONLY while a probe is actually in flight, and the opcode
            // must additionally satisfy DeviceConfigReadProbe.isReadOnlyOpcode, the same predicate a
            // unit test proves rejects SET_FF_VALUE(120) and SET_DEVICE_CONFIG_VALUE(119). Those two
            // keep their own separate opt-in clauses below and are never sent from this path. Driven
            // only by probeDeviceConfigValues() (user-initiated, Test Centre gated).
            !(reconTicket != null && capture.mgRecon.allows(reconTicket, cmd.rawValue, payload)) &&
            !(DeviceConfigReadProbe.isReadOnlyOpcode(cmd.rawValue) && isDeviceConfigProbeActive()) &&
            // SET_CONFIG / SET_FF_VALUE (120), ENABLE direction — the R22 deep-stream unlock. Allowed
            // only while the deep-data experiment is opted in, and only for a KEY and a VALUE the gate
            // recognises: one of the sixteen R22 flags carrying that key's own enable value. The clause
            // this replaces was opcode-only, so it admitted ANY feature-flag key with ANY value for as
            // long as the opt-in happened to be on — the same weakness #907 closed on opcode 119.
            // Driven only by enableWhoop5DeepData(). (#174)
            !FeatureFlagWriteGate.admitsEnableWrite(
                cmd.rawValue, payload, puffinExperiment.isDeepDataEnabled,
            ) &&
            // SET_FF_VALUE (120), DISABLE direction — the undo. Gated on a disable run being in flight
            // rather than on the opt-in, exactly like the 128 read-back clause below, and restricted to
            // FEATURE_FLAG_OFF_VALUE. The opt-in CANNOT gate this: the Settings switch writes the pref
            // false before it raises the confirmation dialog, so it is already false by the time the
            // user confirms the undo the switch itself offered — gating on it made the whole toggle-off
            // path dead. Driven only by disableWhoop5DeepData(). (#174)
            !FeatureFlagWriteGate.admitsDisableWrite(
                cmd.rawValue, payload, isR22DisableActive(),
            ) &&
            // Verified SAFE_STOP_OR_RESTORE exemption for 119/120 (safe OFF or byte-matched baseline
            // restore verified against mgConfigSnapshotStore); still enforced by MgCommandGate below.
            !(isVerifiedSafeStopOrRestore && (cmd == CommandNumber.SET_DEVICE_CONFIG || cmd == CommandNumber.SET_CONFIG)) &&
            // GET_FF_VALUE (128) as the disable run's mandatory READ-BACK. Gated on a disable run being
            // in flight, exactly like the read probes' 121/128 clause above, so a default install can
            // never form these bytes. The write ack is not trusted; this is what proves the clear.
            !(FeatureFlagWriteGate.isReadBackOpcode(cmd.rawValue) && isR22DisableActive()) &&
            // SET_DEVICE_CONFIG (119) is KEY-AWARE now (#891): the opcode is shared between the
            // Broadcast-HR flag (#181) and the ECG raw-data gate, so an opcode-only clause would admit
            // ANY device-config key whenever EITHER opt-in was on. admitsSend parses the key out of the
            // body and admits exactly the two named keys, each only under its own opt-in — the ECG key
            // additionally only on an attested MG. Every other enumerated key and SET_FF_VALUE(120) is
            // refused; a tightening of the old broadcast-HR-only clause.
            !DeviceConfigWriteGate.admitsSend(
                opcode = cmd.rawValue,
                payload = payload,
                ecgGateOptIn = puffinExperiment.ecgRawData,
                isMG = whoop5Variant().isMG,
                broadcastHrOptIn = puffinExperiment.broadcastHr,
            ) &&
            !isHrProfile &&
            // GET_DEVICE_CONFIG_VALUE(121) as a gate's mandatory READ-BACK, gated on a write being
            // verified — same discipline as the R22 read-back above. The write ack is never the proof.
            // Both the ECG gate (#891) and the Broadcast-HR gate (#1061) read themselves back over this.
            !(DeviceConfigWriteGate.isReadBackOpcode(cmd.rawValue) &&
                (probes.ecgGateReport != null || sharing.broadcastHrGateReport != null)) &&
            // The SAME read verb, standing on its own: "is this strap sharing right now". A read cannot
            // change a setting, which is why DeviceConfigReadProbe is a separate and safer class from
            // the write gate above, and the #103 probe already rides the identical in-flight shape. It
            // is what lets a wearer be told the truth about a strap the app's own switch is wrong about.
            !(DeviceConfigWriteGate.isReadBackOpcode(cmd.rawValue) && sharing.sharingReadInFlight)) {
            log("send(${cmd.name}) skipped — no WHOOP 5/MG framing for this command yet")
            return false
        }
        // WHOOP 5/MG haptics differ from WHOOP 4.0 on BOTH the opcode AND the payload (#48, decoded
        // from the working "maverick" app's binary). Opcode: 0x13, not RUN_HAPTICS_PATTERN=79 (a real-MG
        // capture showed the strap rejecting 79 with COMMAND_RESPONSE result=0x03). Payload: the maverick
        // haptic body [0x01, effects(8), loopControl(u16 LE), overallLoop] — here the "notify" preset
        // (effects 47,152), NOT the 4.0 [patternId, loops, …]. puffinCommandFrame pads the inner to a
        // 4-byte boundary, which this 12-byte payload needs. WHOOP 4.0 is untouched (79 + its own frame).
        //
        // EXPERIMENT (#926): the literal above pinned overallLoop (byte 11) to 0, so the caller's
        // repeat count never reached the wire and every BuzzPattern — plus the Breathe inhale/exhale
        // and live-session long/short cues — felt identical on a 5/MG. This carries `loops` through
        // into overallLoop instead. The prior is not a guess: AlarmPayload already ships the SAME
        // effects (47,152) with loopControl=0 and overallLoop=7 (AlarmPayloadTest:62), so a non-zero
        // overallLoop is an established part of a real maverick body. HARDWARE-CONFIRMED on a real
        // 5/MG by @dwehrmann: writing 3 produced four buzzes, so the field counts repeats AFTER the
        // first pulse — see [maverickHapticBody] for the measurement and the byte layout.
        val isHaptics = cmd == CommandNumber.RUN_HAPTICS_PATTERN
        val puffinCmd = if (isHaptics) 0x13 else cmd.rawValue
        val puffinPayload = if (isHaptics) maverickHapticBody(payload) else payload
        val (mgReq, mgCtx) = mgPair!!
        val enqueueDecision = MgCommandGate.evaluateEnqueue(mgReq, mgCtx)
        if (enqueueDecision is MgCommandGate.Decision.Denied) {
            log("send(${cmd.name}) refused by MgCommandGate at enqueue — ${enqueueDecision.reason}")
            return false
        }
        // P2 #6 + W3 M1: bind the one-shot 5/MG rename arm token to this PendingWrite strictly on the
        // BLE actor (never off-actor after probeLock removal); consumption happens ONLY at accepted GATT submission.
        val claimedRenameToken = if (cmd == CommandNumber.SET_ADVERTISING_NAME_5MG) {
            if (Looper.myLooper() != handler.looper) {
                log("send(${cmd.name}) refused — one-shot 5/MG rename arm may only be claimed on the BLE actor")
                return false
            }
            claimRenameArmForQueue() ?: run {
                log("send(${cmd.name}) refused — one-shot rename arm unavailable or already queued")
                return false
            }
        } else {
            null
        }
        val safeRenameLog = if (claimedRenameToken != null) {
            probes.stagedRenameSafeLogName.also { probes.stagedRenameSafeLogName = null }
        } else {
            null
        }
        val s = allocateMgSequence(cmd, payload, generation, ecgStopAttemptId) ?: run {
            log("send(${cmd.name}) refused — no unambiguous request sequence on this link")
            return false
        }
        if (s == EcgCaptureStopLatch.UNVERIFIED_OFF_SEQ && cmd.rawValue in EcgCaptureStopLatch.REQUIRED_OFF_OPCODES) {
            log("send(${cmd.name}): sending OFF without verification — ECG sequence space exhausted on this link")
        }
        sequenceAllocated?.invoke(s)
        val frame = Framing.puffinCommandFrame(cmd = puffinCmd, seq = s, payload = puffinPayload)
        val streamReq = com.noop.ble.ledger.StreamArm.classify(cmd.rawValue, payload)
        val pending = PendingWrite(frame, withResponse, cmd).apply {
            this.historyTicket = historyTicket
            this.claspStart = claspStart
            this.reconTicket = reconTicket
            this.ownerGatt = ownerGatt
            linkGeneration = generation
            streamRequest = streamReq
            if (isAlarmWrite) this.alarm = alarm
            mgGateRequest = mgReq
            mgEnqueueContext = mgCtx
            commandSeq = s
            // A missing IMU owner gets a sentinel rejected at drain.
            if (cmd == CommandNumber.START_RAW_DATA || cmd == CommandNumber.STOP_RAW_DATA ||
                cmd == CommandNumber.TOGGLE_IMU_MODE) {
                imuToken = capture.imuWriteToken ?: 0L
                imuStopAttempt = capture.imuWriteStopAttempt
            }
            this.ecgStopAttemptId = ecgStopAttemptId
            this.ecgStopDeviceId = if (ecgStopAttemptId != null) deviceId else null
            this.r22EnableRunToken = r22EnableRunToken
            this.r22EnableConfigKey = r22EnableConfigKey
            this.r22DisableWrite = r22DisableWrite
            this.renameArmToken = claimedRenameToken
            this.renameSafeLogName = safeRenameLog
        }
        // N1: invalidate any cached read-back for this key the moment a write/mutation is enqueued.
        mgReq.configKey?.let { cfgKey ->
            synchronized(commands.mgReadBackLock) {
                commands.pendingMgMutations[pending] = mgConfigKey(mgCtx.deviceId, cfgKey)
                invalidateMgConfigReadBack(mgCtx.deviceId, cfgKey)
            }
        }
        enqueueWrite(pending)
        val cmdNote = if (isHaptics) " cmd=0x13" else ""
        logCommandTx(cmd, puffinPayload, " (puffin$cmdNote)")
        return true
    }
    val s = link.seq.incrementAndGet() and 0xFF
    sequenceAllocated?.invoke(s)
    val frame = Framing.buildCommand(cmd, payload, s)
    val streamReq = com.noop.ble.ledger.StreamArm.classify(cmd.rawValue, payload)
    enqueueWrite(
        PendingWrite(frame, withResponse, cmd).apply {
            this.historyTicket = historyTicket
            this.claspStart = claspStart
            this.reconTicket = reconTicket
            this.ownerGatt = ownerGatt
            linkGeneration = generation
            streamRequest = streamReq
            if (isAlarmWrite) this.alarm = alarm
            commandSeq = s
        },
    )
    logCommandTx(cmd, payload)
    return true
}

internal fun WhoopClientAssembly.logCommandTx(cmd: CommandNumber, payload: ByteArray, suffix: String = "") {
    if (DeviceConfigReadProbe.isReadOnlyOpcode(cmd.rawValue)) {
        log(MgPassiveRecon.txDescription(cmd.rawValue, payload))
    } else {
        log("→ ${cmd.name} payload=${payload.toHex()}$suffix")
    }
}

internal fun WhoopClientAssembly.extractAdvertisingNameHexFromWritePayload(payload: ByteArray): String? {
    if (payload.size < 3) return null
    val start = if (payload[0].toInt() == 0 && payload[1].toInt() == 0) 2 else 0
    var end = payload.size
    while (end > start && payload[end - 1].toInt() == 0) end -= 1
    if (end <= start) return null
    return payload.copyOfRange(start, end).joinToString("") { "%02x".format(it) }
}

/**
 * Build the [MgCommandGate.CommandRequest] and [MgCommandGate.GateContext] for a WHOOP 5/MG
 * outbound command so enqueue-time and dispatch-time rechecks share one policy (`MG-F01`/`MG-F05`).
 */
internal fun WhoopClientAssembly.buildMgGateCheck(
    cmd: CommandNumber,
    payload: ByteArray,
    generation: Int,
    enqueueR22RunToken: Long? = null,
    owner: String? = null,
): Pair<MgCommandGate.CommandRequest, MgCommandGate.GateContext> {
    val raw = cmd.rawValue
    val gateDeviceId = owner ?: mgGateDeviceId()
    val configKey: String? = when (cmd) {
        CommandNumber.SET_DEVICE_CONFIG -> DeviceConfigWriteGate.keyNameInSendPayload(payload)
        CommandNumber.SET_CONFIG -> FeatureFlagWriteGate.keyAndValue(payload)?.key
        CommandNumber.SET_ADVERTISING_NAME_5MG,
        CommandNumber.SET_ADVERTISING_NAME,
        -> ADVERTISING_NAME_SNAPSHOT_KEY
        CommandNumber.SELECT_WRIST -> "select_wrist"
        else -> null
    }
    val isVerifiedSnapshotRestore: Boolean = when (cmd) {
        CommandNumber.SET_DEVICE_CONFIG -> {
            val valueByte = DeviceConfigWriteGate.valueByteInSendPayload(payload)
            val explicitEnable = probes.ecgGateReport?.requested == "1" || sharing.broadcastHrGateReport?.requested == "1"
            !explicitEnable && configKey != null && valueByte != null &&
                commands.mgConfigSnapshotStore.matchesBaselineValue(gateDeviceId, configKey, "%02x".format(valueByte))
        }
        CommandNumber.SET_CONFIG -> {
            val kv = FeatureFlagWriteGate.keyAndValue(payload)
            !commands.r22EnableInFlight && kv != null &&
                commands.mgConfigSnapshotStore.matchesBaselineValue(gateDeviceId, kv.key, "%02x".format(kv.value))
        }
        CommandNumber.SET_ADVERTISING_NAME_5MG -> {
            val nameHex = extractAdvertisingNameHexFromWritePayload(payload)
            nameHex != null && commands.mgConfigSnapshotStore.matchesBaselineValue(
                gateDeviceId, ADVERTISING_NAME_SNAPSHOT_KEY, nameHex,
            )
        }
        else -> false
    }
    val safeOffOrRestore = MgCommandGate.isSafeStopOrRestorePayload(raw, payload, isVerifiedSnapshotRestore)
    val intent = when (cmd) {
        CommandNumber.TOGGLE_LABRADOR_DATA_GENERATION,
        CommandNumber.TOGGLE_LABRADOR_RAW_SAVE,
        CommandNumber.TOGGLE_LABRADOR_FILTERED,
        -> if (safeOffOrRestore) MgCommandGate.Intent.SAFE_STOP_OR_RESTORE else MgCommandGate.Intent.NORMAL_CONTROL

        CommandNumber.START_RAW_DATA,
        CommandNumber.STOP_RAW_DATA,
        CommandNumber.TOGGLE_IMU_MODE,
        -> if (safeOffOrRestore) MgCommandGate.Intent.SAFE_STOP_OR_RESTORE else MgCommandGate.Intent.NORMAL_CONTROL

        CommandNumber.SET_ALARM_TIME, CommandNumber.DISABLE_ALARM -> MgCommandGate.Intent.NORMAL_CONTROL

        CommandNumber.SET_DEVICE_CONFIG -> {
            val safeOffInFlight = safeOffOrRestore && (probes.ecgGateReport != null || sharing.broadcastHrGateReport != null)
            if (safeOffInFlight || isVerifiedSnapshotRestore) {
                MgCommandGate.Intent.SAFE_STOP_OR_RESTORE
            } else {
                MgCommandGate.Intent.PERSISTENT_CONFIG_WRITE
            }
        }

        CommandNumber.SET_CONFIG -> {
            if ((isR22DisableActive() && safeOffOrRestore) || isVerifiedSnapshotRestore) {
                MgCommandGate.Intent.SAFE_STOP_OR_RESTORE
            } else {
                MgCommandGate.Intent.PERSISTENT_CONFIG_WRITE
            }
        }

        CommandNumber.SET_ADVERTISING_NAME_5MG ->
            if (isVerifiedSnapshotRestore) {
                MgCommandGate.Intent.SAFE_STOP_OR_RESTORE
            } else {
                MgCommandGate.Intent.PERSISTENT_CONFIG_WRITE
            }

        CommandNumber.SELECT_WRIST -> MgCommandGate.Intent.PERSISTENT_CONFIG_WRITE

        else -> MgCommandGate.Intent.READ_OR_SESSION_STANDARD
    }
    val req = MgCommandGate.CommandRequest(
        opcode = raw,
        payload = payload.copyOf(),
        intent = intent,
        configKey = configKey,
        isVerifiedSnapshotRestore = isVerifiedSnapshotRestore,
    )
    val ctx = currentMgGateContext(req, generation, enqueueR22RunToken = enqueueR22RunToken, owner = owner)
    return req to ctx
}

internal fun WhoopClientAssembly.currentMgGateContext(
    req: MgCommandGate.CommandRequest,
    generation: Int = history.connectGeneration,
    pendingWrite: PendingWrite? = null,
    enqueueR22RunToken: Long? = null,
    owner: String? = pendingWrite?.claspStart?.ownerDeviceId,
): MgCommandGate.GateContext {
    val gateDeviceId = owner ?: mgGateDeviceId()
    val consentArmed = when (req.intent) {
        MgCommandGate.Intent.READ_OR_SESSION_STANDARD -> true
        MgCommandGate.Intent.SAFE_STOP_OR_RESTORE -> false
        MgCommandGate.Intent.HISTORY_ACK_23 -> historyAckAllowedForAttempt()
        MgCommandGate.Intent.NORMAL_CONTROL -> when (req.opcode) {
            MgCommandGate.OPCODE_TOGGLE_LABRADOR_DATA_GENERATION,
            MgCommandGate.OPCODE_TOGGLE_LABRADOR_RAW_SAVE,
            MgCommandGate.OPCODE_TOGGLE_LABRADOR_FILTERED,
            -> puffinExperiment.ecgEnabled
            MgCommandGate.OPCODE_START_RAW_DATA,
            MgCommandGate.OPCODE_STOP_RAW_DATA,
            MgCommandGate.OPCODE_TOGGLE_IMU_MODE,
            -> capture.imuSession.canDispatchStart
            // The core asks for the user's yes before it gives such a step (StrapAlarm.kt).
            MgCommandGate.OPCODE_SET_ALARM_TIME -> commands.strapAlarm.current?.epochSec != null
            MgCommandGate.OPCODE_DISABLE_ALARM -> commands.strapAlarm.current?.let { it.epochSec == null } == true
            else -> false
        }
        MgCommandGate.Intent.PERSISTENT_CONFIG_WRITE -> when (req.opcode) {
            MgCommandGate.OPCODE_SET_DEVICE_CONFIG -> settingWritesAllowed() &&
                DeviceConfigWriteGate.admitsSend(
                    opcode = req.opcode,
                    payload = req.payload,
                    ecgGateOptIn = puffinExperiment.ecgRawData,
                    isMG = whoop5Variant().isMG,
                    broadcastHrOptIn = puffinExperiment.broadcastHr,
                )
            MgCommandGate.OPCODE_SET_CONFIG -> settingWritesAllowed() &&
                FeatureFlagWriteGate.admitsEnableWrite(
                    opcode = req.opcode,
                    payload = req.payload,
                    deepDataOptIn = puffinExperiment.isDeepDataEnabled,
                ) &&
                isR22EnableRunActiveForWrite(
                    runToken = pendingWrite?.r22EnableRunToken ?: enqueueR22RunToken,
                    linkGeneration = generation,
                    deviceId = gateDeviceId,
                )
            MgCommandGate.OPCODE_SET_ADVERTISING_NAME_5MG -> settingWritesAllowed() &&
                decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION) &&
                if (pendingWrite != null) {
                    isRenameArmValidAtDispatch(pendingWrite.renameArmToken)
                } else {
                    probes.advertisingNameWriteArmed
                }
            MgCommandGate.OPCODE_SELECT_WRIST -> settingWritesAllowed() && puffinExperiment.ecgEnabled
            else -> false
        }
    }
    val baselineSnapshotPresent = if (req.intent == MgCommandGate.Intent.PERSISTENT_CONFIG_WRITE) {
        val key = req.configKey
        !key.isNullOrBlank() && commands.mgConfigSnapshotStore.canMutatePersistentKey(gateDeviceId, key)
    } else {
        false
    }
    return MgCommandGate.GateContext(
        deviceId = gateDeviceId,
        connectedFamily = link.connectedFamily,
        isMgAttested = whoop5Variant().isMG,
        encryptedBond = projection._state.value.encryptedBond,
        consentArmed = consentArmed,
        linkGeneration = generation,
        baselineSnapshotPresent = baselineSnapshotPresent,
    )
}

internal fun WhoopClientAssembly.enqueueWrite(item: PendingWrite) {
    val req = item.streamRequest
    if (req?.stream == com.noop.ble.ledger.ArmStream.REALTIME_HR) {
        if (dispatchGattCallback { enqueueWrite(item) }) return
        val owner = item.ownerGatt ?: return
        if (!isCurrentLink(owner, item.linkGeneration)) return
        val retry = commands.pendingRetry
        val replacedRetry = retry != null && retry.ownerGatt === owner && retry.linkGeneration == item.linkGeneration &&
            retry.streamRequest?.stream == req.stream
        if (replacedRetry) {
            commands.pendingRetry = null
            commands.writeRetries = 0
        }
        var removedOn = replacedRetry && retry?.streamRequest?.arm == true
        val queued = commands.writeQueue.iterator()
        while (queued.hasNext()) {
            val old = queued.next()
            if (old.ownerGatt === item.ownerGatt && old.linkGeneration == item.linkGeneration &&
                old.streamRequest?.stream == req.stream
            ) {
                if (old.streamRequest?.arm == true) removedOn = true
                queued.remove()
            }
        }
        // If an OFF withdraws an ON the stack never accepted, neither edge needs to go out.
        if (!req.arm && removedOn && !commands.realtimeAcceptedOnWireThisLink) {
            drainWriteQueue()
            return
        }
    }
    commands.writeQueue.add(item)
    drainWriteQueue()
}

internal fun WhoopClientAssembly.onPendingWriteDropped(item: PendingWrite, reason: String) {
    releasePendingMgMutation(item)
    item.alarm?.let { strapAlarmNotOut(it) }
    item.r22EnableRunToken?.let { token ->
        noteDroppedR22Enable(token, item.commandSeq)
    }
    item.renameArmToken?.let { token ->
        disarmWriteGateIfToken(token)
        log("Strap rename: 5/MG write dropped before GATT submission ($reason)")
        projection._state.update { it.copy(
            renameStatus = "Rename command was not sent ($reason).",
        ) }
    }
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.drainWriteQueue() {
    // Serialise onto the injected BLE looper — see connectGatt(..., operations.callbackHandler).
    if (Looper.myLooper() != handler.looper) {
        handler.post { drainWriteQueue() }
        return
    }
    // The shared GATT slot: a command write must not start while a descriptor write is in flight.
    // onDescriptorWrite drives this queue again, and the descriptor write has a timeout of its own,
    // so a frame that waits here is deferred past the subscribe, never dropped or stuck forever.
    commands.pendingRetry?.let { held ->
        val expired = held.busySinceMs?.let { diagnostics.diagnosticElapsedClock() - it >= GattQueue.BUSY_WINDOW_MS } == true
        if (held.cmd == CommandNumber.SEND_HISTORICAL_DATA && abortRetiredHistoryKick(held.historyTicket)) return@let
        if (expired) {
            commands.pendingRetry = null
            dropBusyWrite(held, "busy-deadline")
        }
    }
    if (commands.pendingRetry == null && commands.writeQueue.isEmpty()) return
    if (operations.defer("commands", ::drainWriteQueue)) return
    val g = link.gatt ?: return
    val generation = history.connectGeneration
    val ops = link.gattOps ?: return
    val ch = capture.cmdCharacteristic ?: return
    // A frame rejected BUSY last tick takes priority unless superseded by a newer HR edge.
    var item: PendingWrite
    while (true) {
        val next = commands.pendingRetry?.also { commands.pendingRetry = null } ?: commands.writeQueue.poll() ?: return
        if (next.ownerGatt != null && (next.ownerGatt !== g || next.linkGeneration != generation)) {
            next.ackResult?.complete(com.noop.ble.offload.AckDisposition.REFUSED_STALE_ATTEMPT)
            onPendingWriteDropped(next, "stale-link")
            commands.writeRetries = 0
            continue
        }
        if (next.cmd == CommandNumber.SEND_HISTORICAL_DATA && abortRetiredHistoryKick(next.historyTicket)) {
            commands.writeRetries = 0
            continue
        }
        if ((aliasInFlight(deviceId) && (next.historyTicket != null || next.ackOwner != null || next.imuToken != null ||
                next.ecgStopAttemptId != null || next.reconTicket != null)) ||
            next.claspStart?.let { !claspDispatchCurrent(it, next.ownerGatt) } == true ||
            next.reconTicket?.let { ticket -> next.mgGateRequest?.let { capture.mgRecon.allows(ticket, it.opcode, it.payload) } != true } == true) {
            onPendingWriteDropped(next, "capture-owner-retired")
            commands.writeRetries = 0
            continue
        }
        // A queued post-range read may outlive the tap that started replacing the fenced link.
        if ((link.closingGatt === g || (link.intentionalDisconnect && history.linkHasUnsettledHistoryAttempt)) && next.cmd == CommandNumber.GET_DATA_RANGE) {
            commands.writeRetries = 0
            continue
        }
        if (next.cmd == CommandNumber.SEND_HISTORICAL_DATA &&
            (link.closingGatt === g || !projection.transferLease.permitsKick(next.historyTicket) || next.historyTicket != history.offloadGeneration.get() ||
                (history.activeRecovery?.let { !recoveryMatches(it) } == true) || history.activePartialRetry?.let { !eligibleReplacement(it) } == true)) {
            commands.writeRetries = 0
            continue
        }
        // An IMU ON or OFF leaves the queue only under the live lease token it was queued with.
        val imuToken = next.imuToken
        if (imuToken != null && !capture.imuSession.mayDispatch(imuToken, next.imuStopAttempt,
                next.mgGateRequest?.intent == MgCommandGate.Intent.SAFE_STOP_OR_RESTORE)
        ) {
            onPendingWriteDropped(next, "imu-lease")
            commands.writeRetries = 0
            continue
        }
        // Queue-time revocation & generation fence for opcode 23: if ACK 23 was toggled off or
        // the attempt/link generation is missing/stale while queued, drop unsent ACKs before touching GATT.
        if (next.cmd == CommandNumber.HISTORICAL_DATA_RESULT) {
            val stale = next.ownerGatt !== g || next.linkGeneration != generation ||
                !history.sync.permitsTrim(next.ackOwner) || next.ackOwner?.generation != history.offloadGeneration.get() || !history.backfilling
            val gateOff = !historyAckAllowedForAttempt()
            if (stale || gateOff || next.ackResult?.isActive != true) {
                next.ackResult?.complete(
                    if (stale) com.noop.ble.offload.AckDisposition.REFUSED_STALE_ATTEMPT
                    else com.noop.ble.offload.AckDisposition.REFUSED_GATE_OFF,
                )
                commands.writeRetries = 0
                continue
            }
        }
        // What the core wants can change while the command waits here.
        val alarm = next.alarm
        if (alarm != null && !isStrapAlarmAsked(alarm)) {
            log("drainWriteQueue: dropped ${next.cmd?.name} — the alarm was changed again before it went out")
            onPendingWriteDropped(next, "alarm-changed")
            commands.writeRetries = 0
            continue
        }
        // MG-F01/MG-F05: dispatch-time recheck of (deviceId, linkGeneration, family, bond, consent)
        // immediately before GATT write so commands queued before a disconnect, strap swap, or
        // opt-out revocation can never execute on the wrong strap or revoked state.
        val mgReq = next.mgGateRequest
        val mgEnqueue = next.mgEnqueueContext
        if (mgReq != null && mgEnqueue != null) {
            if (next.cmd == CommandNumber.TOGGLE_GENERIC_HR_PROFILE && !admitsWhoop5HrProfile(mgReq.payload)) {
                log("drainWriteQueue: dropped ${next.cmd.name} at dispatch — HR profile opt-in revoked")
                commands.writeRetries = 0
                continue
            }
            val dispatchCtx = currentMgGateContext(mgReq, generation, pendingWrite = next)
            val decision = MgCommandGate.evaluateDispatch(mgReq, mgEnqueue, dispatchCtx)
            if (decision is MgCommandGate.Decision.Denied) {
                log("drainWriteQueue: dropped ${next.cmd?.name ?: mgReq.opcode} at dispatch — ${decision.reason}")
                next.ackResult?.complete(
                    if (decision.reason.startsWith("stale-") ||
                        decision.reason.startsWith("device-") ||
                        decision.reason.startsWith("family-")
                    ) {
                        com.noop.ble.offload.AckDisposition.REFUSED_STALE_ATTEMPT
                    } else {
                        com.noop.ble.offload.AckDisposition.REFUSED_GATE_OFF
                    },
                )
                onPendingWriteDropped(next, decision.reason)
                commands.writeRetries = 0
                continue
            }
        }
        if (next.r22DisableWrite != null && probes.probeState.active !== next.r22DisableWrite) {
            onPendingWriteDropped(next, "stale-r22-disable-step")
            commands.writeRetries = 0
            continue
        }
        item = next
        break
    }
    commands.expectedWrite = ch
    commands.expectedAck = item.takeIf { it.positiveAck }
    commands.writeInFlight = true
    val writeType = if (item.withResponse) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
    fun writeCommand(): Boolean {
        fun submit() = ops.writeCharacteristicCompat(ch, item.frame, writeType)
        return if (item.withResponse) submit()
        else operations.submit(g, generation, GattOpKind.LOCAL_WRITE, ch, GattQueue.TIMEOUT_MS, ::submit)
    }
    val registeredEcgStop = item.ecgStopAttemptId?.let { attemptId ->
        val seqVal = item.commandSeq
        val opVal = item.cmd?.rawValue
        if (seqVal != null && opVal != null) {
            probes.ecgCaptureStopLatch.onOffCommandDispatched(
                deviceId = item.ecgStopDeviceId ?: deviceId,
                linkGeneration = generation,
                stopAttemptId = attemptId,
                opcode = opVal,
                commandSeq = seqVal,
            )
        } else false
    } ?: false
    val isR22Enable = item.r22EnableRunToken != null ||
        (item.cmd == CommandNumber.SET_CONFIG && item.mgGateRequest?.intent == MgCommandGate.Intent.PERSISTENT_CONFIG_WRITE)
    val disableWrite = item.r22DisableWrite
    val configKey = item.mgGateRequest?.configKey
    if (configKey != null) {
        val devId = item.mgEnqueueContext!!.deviceId
        val ready = synchronized(commands.mgReadBackLock) {
            invalidateMgConfigReadBack(devId, configKey)
            commands.mgConfigSnapshotStore.preservePreWriteBaseline(devId, configKey)
        }
        if (!ready) {
            onPendingWriteDropped(item, "missing-baseline-marker-write-failed")
            commands.writeInFlight = false
            commands.writeRetries = 0
            drainWriteQueue()
            return
        }
    }
    // safeGatt: a throw here means the binder died (radio turned off mid-link, #314) — it tears the
    // link down and returns false. After teardown the queues are cleared and gatt is null, so the
    // recursive re-drain below immediately no-ops; we don't fall through into a retry against a dead
    // binder.
    val linkSession = diagnostics.activeLinkSession
    val clockTracker = when (item.cmd) {
        CommandNumber.SET_CLOCK, CommandNumber.GET_CLOCK -> linkSession?.clockOffsetTracker
        else -> null
    }
    // A reused command byte cannot distinguish a late response from an earlier trim; quarantine any
    // unanswered expired slots first and refuse dispatch if this slot is occupied or quarantined.
    if (item.positiveAck) reclaimExpiredAckSlots(generation)
    val unresolved = commands.ackGeneration == generation &&
        item.commandSeq?.let { it in commands.submittedAcks || it in commands.quarantinedAckSeqs } == true
    if (item.positiveAck && (unresolved || !rememberSubmission(item, "pending"))) {
        commands.expectedAck = null
        commands.expectedWrite = null
        commands.writeInFlight = false
        item.ackResult?.complete(com.noop.ble.offload.AckDisposition.TRANSPORT_DECLINED)
        history.sync.frameLost()
        drainWriteQueue()
        return
    }
    val ok = if (item.ackResult != null) {
        NoopPrefs.submitHistoryAckIfAllowed(context, history.offloadAckRevision) {
            history.sync.permitsTrim(item.ackOwner) && isCurrentLink(g, generation) &&
                safeGatt("writeCharacteristic") { writeCommand() }
        } ?: run {
            commands.expectedAck = null
            commands.expectedWrite = null
            item.ackResult?.complete(com.noop.ble.offload.AckDisposition.REFUSED_GATE_OFF)
            commands.writeInFlight = false
            drainWriteQueue()
            return
        }
    } else if (isR22Enable) {
        // Check & register under r22EnableLock, then release the monitor BEFORE invoking RealGattOps
        // (`writeCommand()`) so no JVM monitor is held across Android GATT binder calls (RC-H4 W3).
        val token = item.r22EnableRunToken
        val seq = item.commandSeq
        val key = item.r22EnableConfigKey
        val registered = synchronized(commands.r22EnableLock) {
            token != null && seq != null && key != null &&
                registerDispatchedR22Enable(token, generation, seq, key)
        }
        if (!registered) {
            onPendingWriteDropped(item, "stale-r22-run-token")
            commands.writeInFlight = false
            commands.writeRetries = 0
            handler.post { drainWriteQueue() }
            false
        } else {
            var accepted = false
            try {
                accepted = safeGatt("writeCharacteristic") { writeCommand() }
                accepted
            } finally {
                if (!accepted) {
                    val stillActive = synchronized(commands.r22EnableLock) {
                        rollbackDispatchedR22Enable(token!!, seq!!)
                        commands.r22EnableRunToken == token
                    }
                    if (stillActive && isCurrentLink(g, generation)) {
                        retryBusyWrite(item, ops)
                    } else {
                        onPendingWriteDropped(item, "revoked-r22-busy-write")
                        commands.writeInFlight = false
                        commands.writeRetries = 0
                        handler.post { drainWriteQueue() }
                    }
                }
            }
        }
    } else if (disableWrite != null) {
        disableWrite.report.attemptedWriteKeys.add(configKey!!)
        val accepted = safeGatt("writeCharacteristic") { writeCommand() }
        if (probes.probeState.active === disableWrite) {
            val attempt = ActiveBleProbe.R22Disable.WriteAttempt(generation, item.commandSeq!!, accepted)
            val updated = disableWrite.copy(writeAttempt = attempt)
            probes.probeState = probes.probeState.copy(active = updated)
            item.r22DisableWrite = updated
        }
        accepted
    } else if (item.mgGateRequest != null && (item.cmd == CommandNumber.GET_DEVICE_CONFIG_VALUE ||
            item.cmd == CommandNumber.GET_FF_VALUE || item.cmd == CommandNumber.GET_ADVERTISING_NAME)) {
        submitMgRead(item) {
            safeGatt("writeCharacteristic") { writeCommand() }
        } ?: run {
            log("Config GET dropped: malformed key or unresolved sequence on this link")
            commands.writeInFlight = false
            commands.writeRetries = 0
            drainWriteQueue()
            return
        }
    } else if (item.cmd == CommandNumber.SEND_HISTORICAL_DATA) {
        // Authoritative selection and synchronous link retirement use this same outer lock.
        var refused = false
        val accepted = safeGatt("writeCharacteristic") {
            synchronized(target.whoopTargetLock) {
                refused = link.requestedDisconnect?.gatt === g || link.closingGatt === g ||
                    !projection.transferLease.permitsKick(item.historyTicket) || !history.sync.ownsSelection(history.sync.activeIdentity)
                !refused && writeCommand()
            }
        }
        if (refused) {
            commands.writeInFlight = false
            commands.writeRetries = 0
            abortRetiredHistoryKick(item.historyTicket)
            handler.post { drainWriteQueue() }
            return
        }
        accepted
    } else if (item.claspStart != null) {
        var retired = false
        val accepted = safeGatt("writeCharacteristic") {
            synchronized(target.whoopTargetLock) {
                retired = !claspDispatchCurrent(checkNotNull(item.claspStart), g)
                !retired && writeCommand()
            }
        }
        if (retired) {
            onPendingWriteDropped(item, "capture-owner-retired")
            commands.writeInFlight = false
            commands.writeRetries = 0
            handler.post { drainWriteQueue() }
            return
        }
        accepted
    } else if (item.imuStopAttempt != 0L) {
        // User disconnect can arrive off the GATT looper between dequeue and submission.
        synchronized(target.whoopTargetLock) {
            if (!link.linkOpenForTransfers || !capture.imuSession.mayDispatch(checkNotNull(item.imuToken), item.imuStopAttempt, true)) {
                onPendingWriteDropped(item, "imu-stop-link")
                commands.writeInFlight = false
                commands.writeRetries = 0
                handler.post { drainWriteQueue() }
                return
            }
            safeGatt("writeCharacteristic") { writeCommand() }
        }
    } else {
        safeGatt("writeCharacteristic") {
            writeCommand()
        }
    }

    if (!isCurrentLink(g, generation)) {
        if (registeredEcgStop) {
            probes.ecgCaptureStopLatch.rollbackOffCommandDispatch(
                deviceId = item.ecgStopDeviceId ?: deviceId,
                linkGeneration = generation,
                stopAttemptId = item.ecgStopAttemptId!!,
                opcode = item.cmd!!.rawValue,
                commandSeq = item.commandSeq!!,
            )
        }
        item.ackResult?.complete(com.noop.ble.offload.AckDisposition.REFUSED_STALE_ATTEMPT)
        onPendingWriteDropped(item, "link-ended-during-write")
        return
    }
    if (item.ackResult != null && !ok) {
        commands.expectedAck = null
        commands.expectedWrite = null
        // BUSY is not proof nothing was sent (#791). Never blindly retry a trim, and quarantine its seq on this link.
        if (item.positiveAck && commands.ackGeneration == generation) {
            item.commandSeq?.let(commands.quarantinedAckSeqs::add)
        }
        item.ackResult?.complete(com.noop.ble.offload.AckDisposition.TRANSPORT_DECLINED)
        commands.writeInFlight = false
        commands.writeRetries = 0
        drainWriteQueue()
        return
    }
    if (!ok) {
        if (isR22Enable) return
        if (registeredEcgStop) {
            probes.ecgCaptureStopLatch.rollbackOffCommandDispatch(
                deviceId = item.ecgStopDeviceId ?: deviceId,
                linkGeneration = generation,
                stopAttemptId = item.ecgStopAttemptId!!,
                opcode = item.cmd!!.rawValue,
                commandSeq = item.commandSeq!!,
            )
        }
        retryBusyWrite(item, ops)
        return
    }
    if (item.mgGateRequest?.intent == MgCommandGate.Intent.SAFE_STOP_OR_RESTORE) {
        item.imuToken?.let { capture.imuSession.accepted(it, generation, item.cmd!!.rawValue, item.commandSeq!!) }
    }
    if (projection._state.value.writeStalled) projection._state.update { it.copy(writeStalled = false) }
    releasePendingMgMutation(item)
    if (item.cmd == CommandNumber.GET_DATA_RANGE && item.historyTicket == history.offloadGeneration.get() && history.backfilling) {
        diagnostics.offloadRangeBeforeSeq = item.commandSeq
        diagnostics.offloadRangeBeforeGeneration = item.historyTicket
    }
    if (item.cmd == CommandNumber.SEND_HISTORICAL_DATA || item.positiveAck) {
        if (!history.activeHistoryWriteAccepted && !history.linkHasUnsettledHistoryAttempt) {
            history.unconfirmedHistoryAttemptTokens.addLast(history.activeOffloadAttemptId)
        }
        if (item.cmd == CommandNumber.SEND_HISTORICAL_DATA && link.connectedFamily == DeviceFamily.WHOOP5) {
            history.sampledHeads.acceptedKick(diagnostics.activeOffloadDeviceKey, diagnostics.activeOffloadRangeBefore, history.activeRecovery?.peek == true)
        }
        history.activeHistoryWriteAccepted = true
    }
    commands.writeRetries = 0   // this frame went out — reset the per-frame retry budget
    item.alarm?.let { strapAlarmLeft(it) }
    // P2 #6: consume the one-shot 5/MG rename arm ONLY upon accepted GATT submission and report "Sent".
    item.renameArmToken?.let { token ->
        consumeWriteArm(WriteArmTarget.ADVERTISING_NAME_5MG, expectedToken = token)
        val safeName = item.renameSafeLogName ?: "<redacted>"
        log("Strap rename: 5/MG write sent, name=$safeName (opcode 140, unconfirmed, #2338)")
        projection._state.update { it.copy(
            renameStatus = "Sent on an unconfirmed command. Use Check current name to see whether it took.",
        ) }
    }
    if (item.positiveAck) {
        if (commands.ackGeneration != generation) {
            commands.submittedAcks.clear()
            commands.submittedAckDeadlineMs.clear()
            commands.quarantinedAckSeqs.clear()
            commands.ackGeneration = generation
        }
        val seq = checkNotNull(item.commandSeq)
        commands.submittedAcks[seq] = item
        commands.submittedAckDeadlineMs[seq] = diagnostics.diagnosticElapsedClock() + ACK_RESPONSE_RECLAIM_MS
        if (!rememberSubmission(item, "submitted")) history.sync.frameLost()
        history.ackedChunksThisSession += 1
        if (history.ackedChunksThisSession == 1 || history.ackedChunksThisSession % 10 == 0) {
            projection._state.update { it.copy(syncChunksThisSession = history.ackedChunksThisSession) }
        }
    }
    item.ackResult?.complete(com.noop.ble.offload.AckDisposition.SENT)
    // Stack acceptance is the only positive arm/disarm evidence. Never accept an ambiguous callback.
    item.streamRequest?.let { req ->
        val epoch = ++diagnostics.streamAcceptanceEpoch
        if (req.stream == com.noop.ble.ledger.ArmStream.REALTIME_HR) {
            commands.realtimeAcceptedOnWireThisLink = req.arm
        }
        if (linkSession != null && diagnostics.activeLinkSession === linkSession) {
            noteStreamRequestAccepted(linkSession, req, diagnostics.diagnosticElapsedClock(), epoch)
        }
    }
    // #95: stamp clock commands ONLY after GATT accepted the write (never on enqueue or BUSY retry).
    if (clockTracker != null) {
        when (item.cmd) {
            CommandNumber.SET_CLOCK -> clockTracker.onSetClockSent(diagnostics.linkClock.monoMs())
            CommandNumber.GET_CLOCK ->
                com.noop.ble.ledger.ClockOffsetCalculator.extractCommandHostSeq(item.frame, link.connectedFamily)?.let {
                    clockTracker.onGetClockSent(diagnostics.linkClock.monoMs(), it)
                }
            else -> Unit
        }
    }
    if (item.withResponse) armResponseDeadline(++commands.writeGeneration, item.cmd)
}

internal fun WhoopClientAssembly.armResponseDeadline(write: Int, command: CommandNumber?) {
    commands.writeWatchdogGen = write
    commands.watchdogCmd = command
    handler.removeCallbacks(commands.writeResponseWatchdogRunnable)
    handler.postDelayed(commands.writeResponseWatchdogRunnable, WRITE_RESPONSE_WATCHDOG_MS)
}

internal fun WhoopClientAssembly.retryBusyWrite(item: PendingWrite, ops: GattOps) {
    // Transient BUSY — the stack hasn't freed the previous write yet (common on Android 13+/16,
    // worst when the slot was freed too eagerly). Re-hold THIS frame and retry shortly instead
    // of dropping it: a dropped TOGGLE_REALTIME_HR / SET_CLOCK / offload-ack silently breaks
    // live HR, the clock, or the backfill (issue #77 — a Pixel 7 on Android 16 saw exactly this).
    // If safeGatt already tore down (dead binder), gatt is now null — bail before scheduling a
    // retry that would re-enter the dead write.
    commands.writeInFlight = false
    if (link.gatt == null) {
        onPendingWriteDropped(item, "gatt-closed")
        return
    }
    if (commands.writeRetries < MAX_WRITE_RETRIES) {
        commands.writeRetries++
        // #791: report WHICH refusal, not just that there was one. A retry is only safe if the write
        // truly was not initiated, and a reporter's captures show it sometimes WAS — so the status
        // code is the evidence that tells the two apart. Frame is named too, since the harm from a
        // duplicate depends entirely on which command got sent twice.
        log(
            "writeCharacteristic busy; retry ${commands.writeRetries}/$MAX_WRITE_RETRIES " +
                "cmd=${item.cmd?.name ?: "raw"} ${writeStatusLabel(ops.lastWriteStatus)}",
        )
        // Escalating backoff (12, 24, … capped ~96ms) — ride out a congestion spike instead of
        // exhausting the budget in a few tens of ms while the stack is still busy (#77).
        scheduleBusyRetry(item, WRITE_RETRY_DELAY_MS * minOf(commands.writeRetries, 8))
    } else {
        // Genuinely stuck after several tries — drop this one frame so it can't wedge the queue.
        dropBusyWrite(item, "max-retries-exhausted")
    }
}

internal fun WhoopClientAssembly.dropBusyWrite(item: PendingWrite, reason: String) {
    projection._state.update { it.copy(writeStalled = true) }
    val limit = if (reason == "busy-deadline") "after 30 seconds of BUSY" else "after $MAX_WRITE_RETRIES retries"
    log("writeCharacteristic rejected by stack; dropping one frame ($limit)")
    onPendingWriteDropped(item, reason)
    // Reconcile current intent on the next keep-alive tick against what the stack accepted,
    // not the inverse of a speculative latch (a failed refresh can already be armed).
    if (shouldReArmRealtimeAfterDrop(item.cmd)) {
        livePersistence.realtimeArmed = commands.realtimeAcceptedOnWireThisLink
        log("realtime toggle dropped — reconciling on the next keep-alive tick (#312)")
    }
    commands.writeRetries = 0
    handler.post { drainWriteQueue() }
}

/** An ambiguous setup can retry on one fresh handle for this target. */
internal fun WhoopClientAssembly.retireFailedSetup(operation: String) {
    if (commands.handshakeRecoveryAttempts >= 2) {
        commands.handshakeRecoveryAttempts = 3
        link.intentionalDisconnect = true
        log("Link setup failed again; tap Connect to retry")
    } else {
        commands.handshakeRecoveryAttempts = 2
    }
    retireTimedOutOperation(operation)
}

internal fun WhoopClientAssembly.retireTimedOutOperation(operation: String) {
    noteLocalTeardown("gattOperationTimeout")
    log("$operation timed out — retiring the GATT")
    handleDisconnect(BluetoothGatt.GATT_FAILURE)
}

/**
 * Fire the bonding write directly (bypasses the normal queue so it is unambiguously first),
 * mirroring how the Swift code writes the bond frame inline in didDiscoverCharacteristicsFor.
 */
@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.writeBondFrame(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
    val ops = link.gattOps ?: return
    if (operations.defer("bond") { writeBondFrame(g, ch) }) return
    commands.expectedWrite = ch
    commands.expectedAck = null
    val s = link.seq.incrementAndGet() and 0xFF
    val bondFrame = Framing.buildCommand(CommandNumber.GET_BATTERY_LEVEL, byteArrayOf(0), s)
    log("Bonding: confirmed write GET_BATTERY_LEVEL to 61080002")
    commands.writeInFlight = true   // hold the slot until onCharacteristicWrite fires (with response).
    commands.bondWriteOutstanding = true   // #791: this write bypasses the queue; its ack proves nothing about pendingRetry
    // safeGatt: a throw means the binder died (#314) — teardown, return false, fall into the
    // "rejected" branch which just clears the (now-stale) in-flight slot.
    val ok = safeGatt("writeBondFrame") {
        ops.writeCharacteristicCompat(ch, bondFrame, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
    }
    if (ok) armResponseDeadline(++commands.writeGeneration, CommandNumber.GET_BATTERY_LEVEL)
    else {
        commands.writeInFlight = false
        commands.bondWriteOutstanding = false
        log("Bond write rejected by stack")
    }
}

/** The confirmed Puffin hello owns the write slot until its callback or link retirement. */
@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.writeClientHello(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
    val ops = link.gattOps ?: return
    if (g !== link.gatt || operations.defer("hello") { writeClientHello(g, ch) }) return
    val hello = DeviceFamily.WHOOP5.clientHello ?: return
    commands.expectedWrite = ch
    commands.expectedAck = null
    // CONFIRMED (with-response) write — mirrors the macOS v1.5 fix and the hardware-verified finding
    // that the CLIENT_HELLO confirmed write triggers the strap's just-works bond. A 5/MG strap won't
    // stream HR (even over the standard 0x2A37 profile) on an UNauthenticated link, so the old
    // unacknowledged write left it bond-less and silent — CLIENT_HELLO written, then nothing (#17).
    // Hold the slot until the ACK; the opt-in puffin probe now fires post-bond (onCharacteristicWrite).
    // UNgated, unlike the descriptive line at discovery: this fires only when the characteristic does
    // not declare Write, which is a decisive, actionable, once-per-link finding — and the one most
    // likely to be missing from a report by someone who never turned Test Centre on.
    if (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE == 0) {
        log(characteristicCapabilityLine(ch.uuid.toString(), ch.properties, writingWithResponse = true))
    }
    log("WHOOP 5/MG: writing CLIENT_HELLO to fd4b0002 with response (to trigger bonding, experimental).")
    commands.writeInFlight = true
    link.clientHelloWriteAtMs = diagnostics.diagnosticElapsedClock()
    val ok = safeGatt("writeClientHello") {
        ops.writeCharacteristicCompat(ch, hello, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
    }
    if (ok) {
        // Claimed only once the stack ACCEPTED the write: setting it before the call left a window
        // where a concurrent reader saw a hello that had not gone out.
        //
        // The deferral run is deliberately NOT cleared here. A written hello is not a working
        // handshake - on a strap answering SMP 0x05 the write is never acked and the bond watchdog
        // bounces the link seconds later. Clearing on the WRITE reset the run on every bounce, so the
        // next connect deferred again and the strap alternated defer/write/bounce forever, which is
        // exactly the loop #1642 removed. The run records ATTEMPTS and only a genuine bond ends it;
        // the #1635 suppression latch is what bounds the attempts and settles the link into the
        // "Live HR, not fully paired" state the app already models.
        armResponseDeadline(++commands.writeGeneration, null)
        link.helloWrittenThisLink = true
    } else {
        commands.writeInFlight = false
        log("CLIENT_HELLO write rejected by stack")
        link.clientHelloWriteAtMs = null   // never went out; no callback is owed
    }
}

/**
 * Open the session once every notification is subscribed. Android serializes GATT operations, so
 * issuing the first command earlier raced the CCCD descriptor writes and dropped the subscriptions
 * (issue #12). WHOOP 4.0 fires the just-works bond write (its ACK triggers the connect handshake in
 * onCharacteristicWrite); WHOOP 5/MG sends CLIENT_HELLO (which itself fires the puffin probe when
 * the experiment is enabled). Guarded so it runs exactly once per connection.
 */
@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.startSession(g: BluetoothGatt) {
    if (commands.sessionStarted || g !== link.gatt || g === deviceCommands.revokedGatt) return
    commands.sessionStarted = true
    val cmd = capture.cmdCharacteristic
    if (cmd == null) {
        // The watchdog was armed at discovery, before discovery could report what it found. With no
        // command characteristic there is no handshake to write and none to time out, so leaving it
        // armed would bounce a link whose only fault is that the custom service was not there. The
        // third stand-down site, after the #1635 suppression and the pairing deferral; the give-up
        // is separately protected by [BondWatchdogBackoff.recordBounce]'s attributability.
        cancelBondWatchdog()
        log(
            "Subscribed, but no command characteristic — cannot open a session. The standard HR and " +
                "battery profiles stay subscribed, so live HR is unaffected; the bond watchdog is " +
                "stood down because there is no handshake on this link for it to time out.",
        )
        return
    }
    when (link.connectedFamily) {
        DeviceFamily.WHOOP4 -> writeBondFrame(g, cmd)
        DeviceFamily.WHOOP5 -> {
            // #1635: open the raw capture HERE, not only on entering backfill, so frames arriving
            // outside a sync window are recorded. Idempotent, so the existing call in
            // enterBackfilling still covers a capture switched on mid-session. Opening appends (never
            // truncates — see startWhoop5BackfillCapture), so doing it per connect cannot lose a
            // previous session's material.
            if (PuffinExperiment.from(context).isCaptureEnabled) startWhoop5BackfillCapture()

            // #1635 experiment: ask Android to pair, instead of hoping the encrypted write provokes
            // it — which the bond-state trace showed never happens. Runs BEFORE the hello decision
            // because the two must not overlap: writing while a pairing is in flight is the behaviour
            // that has been dropping the link, so doing both would test nothing.
            val osBonded = g.device.bondState == BluetoothDevice.BOND_BONDED
            // Once per link, before any decision: a hello that fails on an unencrypted link and one
            // that fails on an ENCRYPTED link are completely different findings, and they have been
            // printing identically (#1635).
            //
            // Gated, unlike the bond-state TRANSITION lines. This one fires on every connect, so on a
            // strap in a reconnect loop it is a line every few seconds into a fixed-size rolling
            // buffer for someone who is not debugging. A transition line fires only when the OS bond
            // actually changes — zero times on the straps this is about — so it costs nothing to leave
            // always-on and is the evidence most likely to be missing when someone reports a problem.
            if (decoder.testCentre.active(com.noop.testcentre.TestDomain.CONNECTION)) {
                log(bondStateAtConnectLine(g.device.bondState, g.device.address),
                    com.noop.testcentre.TestDomain.CONNECTION)
            }
            // #1635: the unbonded offload probe replaces the handshake on this connect, and it must
            // run BEFORE the pairing request as well as before the hello — its question needs a link
            // with neither on it. Placed here rather than beside the hello decision because the
            // deferral branch below returns early, and a probe scheduled after that never runs.
            if (unbondedProbeSupersedesHandshake(
                    optedIn = puffinExperiment.unbondedOffload,
                    isWhoop5 = true,
                    appLevelBonded = link.didBond,
                    userInitiated = link.helloRetryRequested,
                    // Same retirement the probe applies to itself — read here rather than assumed, so
                    // the skip stops the moment the thing it serves does. The two inputs address the
                    // same strap: `lastDevice` is set at connect, long before this runs post-discovery,
                    // and `beginUnbondedOffloadProbe` already pairs these two sources the same way.
                    probeRetired = unbondedProbeRetired(
                        previouslyRefused = unbondedOffloadPreviouslyRefused(g.device.address),
                        silentLinksSoFar = link.unbondedProbeSilentLinks,
                        inconclusiveLinksSoFar = link.unbondedProbeInconclusiveLinks,
                    ),
                )
            ) {
                log(unbondedProbeSupersedesLine(explicitBondOptedIn = puffinExperiment.explicitBond))
                // The watchdog was armed at discovery and bounces the link whenever didBond is false,
                // which skipping the handshake guarantees. Same reasoning as the suppression path: with
                // no handshake outstanding there is nothing left for it to time out, and leaving it
                // armed would tear down the stable link the probe needs.
                cancelBondWatchdog()
                scheduleUnbondedDisRead()
                scheduleUnbondedOffloadProbe()
                return
            }
            // Read ONCE, here, above both decisions that consult it. The pairing request is made
            // before the hello is considered, so a latch read only at the hello would leave the
            // request unable to see the verdict it is supposed to respect.
            //
            // This is only safe because NOTHING between here and the hello writes the latch, and that
            // became true when the pairing request stopped clearing it. Anything reintroducing a write
            // in that window silently hands the hello a stale verdict — so put the write before this
            // read, or take a second one, rather than leaving the two decisions disagreeing.
            val suppressed = runCatching {
                com.noop.prefs.NoopPrefs.helloSuppressed(context, g.device.address)
            }.getOrDefault(false)
            if (shouldRequestExplicitBond(
                    optedIn = puffinExperiment.explicitBond,
                    isWhoop5 = true,
                    alreadyBondedAtOsLevel = osBonded,
                    appLevelBonded = link.didBond,
                    alreadyRequestedThisLink = link.explicitBondRequestedThisLink,
                    // #1635: deliberately the raw latch, with no `userInitiated` escape hatch beside
                    // the hello's. A Connect used to re-fire createBond only as a side effect of
                    // clearing the latch; now that the latch survives the tap, the pairing request
                    // stays retired and the tap's one fresh attempt is the HELLO. That is the right
                    // half to keep — the hello is the implicit pairing trigger, so a strap put into
                    // pairing mode still has a route, while each createBond this strap declines
                    // raises a system "Pairing rejected" notice the user never asked for.
                    //
                    // Do NOT "fix" this by passing `suppressed && !helloRetryRequested`. The deferral
                    // branch below returns BEFORE the hello consumes that flag, so a re-armed request
                    // would defer the hello, leave the retry set, and re-arm itself on the next link.
                    // A full pairing retry is Forget + re-add, which clears the latch outright.
                    bondGivenUpForDevice = suppressed,
                )
            ) {
                link.explicitBondRequestedThisLink = true
                link.explicitBondRequestedAtMs = diagnostics.diagnosticElapsedClock()
                val where = bondStateName(g.device.bondState)
                // A THROW is not a refusal. createBond needs BLUETOOTH_CONNECT, and swallowing a
                // SecurityException into `false` would print a confident claim about the strap for a
                // problem that is entirely local.
                runCatching { g.device.createBond() }.fold(
                    onSuccess = { initiated ->
                        if (initiated && linkController.snapshot.isConnectedUnbonded) {
                            linkEvent(LinkInput.BondRequested)
                        }
                        log(explicitBondRequestLine(initiated, where))
                        // The suppression latch is NOT cleared here, and this is the correction to the
                        // comment that used to stand in its place. That comment reasoned the clear was
                        // safe because it happened "ONCE, here", as opposed to being re-armed by "an OS
                        // pairing exists" — a condition that never goes away. It guarded the wrong
                        // recurrence. [shouldRequestExplicitBond] is bounded only by
                        // `alreadyRequestedThisLink`, a per-LINK flag, and on a strap that answers SMP
                        // "Pairing Not Supported" neither bond condition ever becomes true — so
                        // createBond fires on EVERY connect, and clearing here fired on every connect
                        // with it. The 31 Aug capture: 18 pairing requests and 18 hellos — one of each
                        // on every link, which is the pairing [helloDeferredByExplicitBond] forbids —
                        // with the latch written once at 17:32:48, the "CLIENT_HELLO suppressed" line
                        // zero times, and 13 of those hellos landing after the give-up, each dropping
                        // the link ~4.8s in.
                        //
                        // It could not recover, either: BondRefusalGiveUp.recordRefusal() reports the
                        // crossing exactly once and stays gaveUp until reset, so the latch is written
                        // once per session. Anything recurring that clears it does not cost one link —
                        // it costs the latch permanently.
                        //
                        // What replaces it is the explicit Connect, which grants ONE fresh handshake
                        // attempt through [helloRetryRequested] — precisely what the epitaph tells the
                        // user to do, and pinned by HelloSuppressionTest's "suppression is never
                        // permanent". Note it is the retry flag that carries this, NOT a clear of the
                        // latch: clearPairingHintForUserConnect() deliberately leaves the latch set so
                        // the automatic reconnects AFTER that attempt stay suppressed. Be exact about
                        // the alternative: the encrypted-bond clear at clearPairingHint() lives inside
                        // the hello WRITE-COMPLETION callback, so a suppressed hello cannot reach it.
                        // Claiming it as an automatic route would be the same overclaim the give-up
                        // line just had to be corrected for.
                        //
                        // That costs nothing real. The latch is only set after five consecutive
                        // refusals, so "latched, and pairing now works" needs something to have
                        // CHANGED — new firmware, the strap put into pairing mode (@Zebsi235's MG) —
                        // and a user who has changed something taps Connect. Voiding the verdict on
                        // the mere REQUEST voided it on a hope this strap never fulfils, every eleven
                        // seconds. The pairing experiment itself is untouched in the window that
                        // matters: createBond runs on every link until the latch is set, and it no
                        // longer drags the hello back with it, which is what
                        // [helloDeferredByExplicitBond] says must never share a link. Be precise
                        // about after: `bondGivenUpForDevice = suppressed` retires the request for as
                        // long as the latch stands, and since the latch now survives a Connect, the
                        // way back is a genuine bond or Forget + re-add — not a tap. The field log
                        // read as "createBond on every link" only because every tap wiped the latch.
                        if (initiated) {
                            // Ask the device directly rather than waiting on our own broadcast
                            // receiver, which is a suspect in exactly the silence being investigated.
                            runOnThisLink(EXPLICIT_BOND_POLL_MS) { owner ->
                                runCatching { log(bondStatePollLine(owner.device.bondState, link.sawBondTransitionThisLink)) }
                            }
                        }
                    },
                    onFailure = { log(explicitBondThrewLine(it.javaClass.simpleName, where)) },
                )
            } else if (suppressed && !link.explicitBondGiveUpLogged && shouldRequestExplicitBond(
                    optedIn = puffinExperiment.explicitBond,
                    isWhoop5 = true,
                    alreadyBondedAtOsLevel = osBonded,
                    appLevelBonded = link.didBond,
                    alreadyRequestedThisLink = link.explicitBondRequestedThisLink,
                    // The question this branch is actually asking: would we be asking to pair if the
                    // give-up were not latched? Restating the gate's other conditions here instead
                    // would drift the moment a sixth one is added — and drift silently, into a line
                    // that blames the give-up for a decision some other check made.
                    bondGivenUpForDevice = false,
                )
            ) {
                // Say it, once. The switch is on and doing nothing, which without a line looks exactly
                // like the switch being broken — and the user has just been reading Android's pairing
                // rejections, so they are owed the app's side of it.
                link.explicitBondGiveUpLogged = true
                log(explicitBondGivenUpLine())
            }
            // #1635: read once, before the deferral gate — the override has to reach BOTH, or a
            // deferred hello returns early and the switch below is never evaluated at all.
            val overrideOptedIn = runCatching {
                PuffinExperiment.from(context).helloDespiteBondRefusal
            }.getOrDefault(false)
            // Flipping the switch off and back on is the user asking for another try. The counter
            // outlives the toggle, so without this a re-enabled override does nothing at all — and
            // says nothing, the give-up line having already latched.
            if (helloOverrideBudgetRearms(overrideOptedIn, captureArchive.helloOverrideOptInSeen)) {
                captureArchive.helloOverrideAttempts = 0
                captureArchive.helloOverrideExhaustedLogged = false
            }
            captureArchive.helloOverrideOptInSeen = overrideOptedIn
            // Spent budget makes the override inert rather than merely quiet: it must stop reaching the
            // deferral bypass too, or the link keeps being taken down by a hello nobody will answer.
            val helloOverride = helloOverrideActive(overrideOptedIn, captureArchive.helloOverrideAttempts)
            if (overrideOptedIn && !helloOverride && !captureArchive.helloOverrideExhaustedLogged) {
                captureArchive.helloOverrideExhaustedLogged = true
                log(helloOverrideExhaustedLine(captureArchive.helloOverrideAttempts))
            }
            // priorDeferrals ends the permanent cycle: the pairing got its one connect and did not
            // bond, so this one writes the hello rather than deferring to a "next connect" that never
            // resolves on a strap answering SMP 0x05.
            if (explicitBondDefersHello(link.explicitBondRequestedThisLink, helloOverride = helloOverride,
                                        priorDeferrals = helloDeferredRun())) {
                // This branch used to return without a word, so the hello's absence was visible only
                // as a line that never appeared — and the deferral reads identically on the first
                // connect and the fiftieth. The count is what separates them.
                val deferralRun = helloDeferredRun() + 1
                setHelloDeferredRun(deferralRun)
                val fullGuidance = !link.helloDeferredGuidanceLogged
                if (deferralRun >= 2) link.helloDeferredGuidanceLogged = true
                log(helloDeferredByExplicitBondLine(
                    consecutive = deferralRun,
                    overrideOptedIn = overrideOptedIn,
                    overrideAttempts = captureArchive.helloOverrideAttempts,
                    full = fullGuidance,
                ))
                // Same trap as the suppression path below, and worse here. The watchdog was armed at
                // discovery and bounces the link whenever didBond is false — which deferring the hello
                // guarantees. Tearing the link down while an OS pairing is in flight is the single
                // thing most likely to abort the pairing we just asked for, so the experiment would
                // sabotage itself ~7s in and report a refusal that never happened.
                cancelBondWatchdog()
                // This link carries no hello either, so it is the same stable state the suppression
                // path uses — and without this the DIS read never runs for anyone with the pairing
                // experiment on, which is precisely who is testing.
                scheduleUnbondedDisRead()
                scheduleUnbondedOffloadProbe()
                return
            }

            // #1635: the hello is what ends the link on a strap that never answers it. Once the
            // give-up has latched, skip it and let the standard-profile HR stream keep running.
            //
            // Consumed unconditionally, so the single retry an explicit Connect grants belongs to THIS
            // session. Leaving it set would hand a stale retry to some later automatic reconnect and
            // restart the loop the suppression exists to end.
            val userAsked = link.helloRetryRequested
            link.helloRetryRequested = false
            if (shouldSendClientHello(suppressed, userInitiated = userAsked, overrideSuppression = helloOverride)) {
                // Charge the budget only when the override is what put this hello on the wire: a
                // strap that is neither suppressed nor deferring would have sent it anyway, and
                // counting those would retire the experiment without ever having run it.
                if (helloOverride && !userAsked && (suppressed || link.explicitBondRequestedThisLink)) {
                    captureArchive.helloOverrideAttempts++
                }
                if (suppressed && helloOverride && !userAsked) {
                    // Say WHY a suppressed strap is getting a hello anyway, or the next reader sees the
                    // latch set and a hello on the wire and has to guess which of them is broken.
                    log("WHOOP 5/MG: CLIENT_HELLO sent DESPITE the suppression latch — \"send hello" +
                        " despite bond refusal\" is on. The strap refuses SMP pairing (Pairing Not" +
                        " Supported), so this is the only handshake left to try; expect the ~4.8s drop" +
                        " loop to return if it still goes unanswered (#1635, experimental).")
                }
                writeClientHello(g, cmd)
            } else {
                // The watchdog was armed at discovery, before this decision could be made, and it
                // bounces the link whenever didBond is still false. Suppressing the hello guarantees
                // didBond stays false, so leaving it armed would just move the drop from ~4.8s out to
                // the 7s window — the same loop, slower. There is no handshake left to time out.
                cancelBondWatchdog()
                // #1635: says what happened and what has actually worked, not "try again". This
                // strap refuses the handshake, so a retry is the one thing that cannot help — and
                // suggesting it invites the hammering this suppression exists to stop. Mirrors the
                // user-facing hint, which lost the same ending.
                log("WHOOP 5/MG: CLIENT_HELLO suppressed for this strap — it was never acknowledged and" +
                    " the write is what drops the link. Staying on live HR (not fully paired). Some straps" +
                    " have paired again after being put in pairing mode (tap until the LEDs flash blue)" +
                    " (#1635).")
                // #221: republish the pairing hint, which the Devices card's "Connected · not paired"
                // pill reads. It is otherwise written only where a refusal FRESHLY crosses the give-up,
                // and the latch that records the give-up outlives the process while the hint did not —
                // so every launch after the one that gave up showed a green "Active · Live" beside a
                // feature list naming Sleep, Strain and HRV, on a strap that has never banked a row.
                // Placed HERE, next to the line reporting the same fact, because Swift already does
                // exactly this (BLEManager.swift, the matching suppression branch): the gap was
                // one-sided, and this closes it rather than inventing a second placement.
                //
                // Assigned, not seeded. A first attempt kept any hint already published, on the
                // reasoning that a live observation beats a remembered one — but the only hint that can
                // be present here came from a PREVIOUS link, since refusals are detected on teardown
                // and this runs during setup. A stale hint about a condition that may no longer hold
                // is not the fresher fact; the state of the link in hand is. Swift assigns for the
                // same reason, and mirrored code diverging quietly is worse than either choice.
                projection._state.update { it.copy(pairingHint = BondRefusalGiveUp.helloSuppressedHint()) }
                // The unbonded DIS attempt rides HERE, on the suppressed link, and nowhere else. This
                // is the only 5/MG state known to be stable: the handshake is off, the watchdog is
                // cancelled, and the link holds. During the reconnect loop it would have ~4.8s and
                // prove nothing, and adding a read to a handshake that is already failing would make
                // both harder to read. If the read is what tears a stable link down, that is
                // unambiguous — and it latches, so it costs one link and not a loop.
                scheduleUnbondedDisRead()
                scheduleUnbondedOffloadProbe()
            }
        }
    }
}

@SuppressLint("MissingPermission")
internal fun WhoopClientAssembly.drainCccdQueue(g: BluetoothGatt) {
    // All GATT mutations must run on the injected BLE looper; re-post if called from any other thread.
    if (Looper.myLooper() != handler.looper) {
        handler.post { drainCccdQueue(g) }
        return
    }
    // Local notification registration and the remote CCCD write share one slot.
    if (g !== link.gatt || g === deviceCommands.revokedGatt || operations.defer("subscriptions") { drainCccdQueue(g) }) return
    val ch = commands.cccdQueue.poll()
    if (ch == null && link.connectHandshakeDone && !missingPuffinChannel()) commands.handshakeRecoveryAttempts = 0
    if (ch != null) commands.cccdQueue.removeAll { it === ch }
    if (ch == null) {
        // #1635: the unbonded probe's own drain. BEFORE the bonded branch because that one requires
        // didBond, which the probe deliberately never sets — and this must not fall through to
        // startSession, which would re-enter the hello decision on a link that already made it.
        if (link.connectedFamily == DeviceFamily.WHOOP5 && link.unbondedProbeSubscribing) {
            link.unbondedProbeSubscribing = false
            if (link.unbondedProbeSubscribed == 0) {
                log(unbondedProbeNoSubscriptionsLine(WHOOP5_NOTIFY_CHARS.size))
                return
            }
            askUnbondedProbeQuestion()
            return
        }
        // 5/MG handshake tail: after the PUFFIN notify chars are subscribed (the post-CLIENT_HELLO
        // drain — didBond is true by then), read the strap's clock and only then kick the offload. A
        // WHOOP 5 whose clock is lost discards sensor data ("RTC timestamp … is invalid; not saving data
        // to flash") and offloads complete with zero body frames; StrapClock.kt sets such a clock as soon
        // as the strap has said it. connectHandshakeDone gates beginBackfill and makes this
        // once-per-connection (keep-alive resubscribes also land here). (#78 fork, hardware-proven)
        if (link.connectedFamily == DeviceFamily.WHOOP5 && link.didBond && !link.connectHandshakeDone) {
            if (!linkController.handshakeMayComplete(commands.confirmedNotifyChars.size)) {
                log(linkController.noConfirmedChannelsLine(WHOOP5_NOTIFY_CHARS.size))
                return
            }
            if (!linkEvent(LinkInput.HandshakeReady())) return
            if (!missingPuffinChannel()) commands.handshakeRecoveryAttempts = 0
            replayPendingImuStopIfReady()
            capture.imuSession.unasked.connected()
            readStrapClock()
            sendWaitingWishes()
            // Populate the battery ring right after connect, not only once the Live screen opens. Posted
            // after the clock writes settle so the 0x2A19 read does not race them on a slow stack.
            runOnThisLink(BATTERY_ON_CONNECT_DELAY_MS) { refreshBattery() }
            // #520: read the DIS identity on the same post-handshake schedule, staggered after the
            // battery read so the two do not contend for the serialized GATT queue.
            runOnThisLink(BATTERY_ON_CONNECT_DELAY_MS * 2) { readDisIdentity() }
            // #1823: say what was SENT, not what resulted. The strap's own answer arrives as the "clock: …" line.
            log("WHOOP 5/MG: GET_CLOCK sent — awaiting the strap's answer")
            if (!history.backfillStarted) {
                history.backfillStarted = true
                runOnThisLink(INITIAL_BACKFILL_DELAY_MS) { requestSync(BackfillTrigger.CONNECT) }
                startBackfillTimer()
            }
            return
        }
        // Every notification is enabled — now it's safe to write the first command, one GATT
        // operation at a time. This is the fix for issue #12: the bond/hello no longer races the
        // CCCD descriptor writes (which had silently dropped every subscription).
        startSession(g)
        return
    }
    val ops = link.gattOps ?: return
    commands.cccdInFlight = true
    commands.cccdInFlightChar = ch
    val seq = commands.cccdInFlightSeq.incrementAndGet()
    // Take the slot back if the write is accepted and never answered. Armed for THIS write's
    // sequence so a timeout crossing a binder-thread completion stands down.
    handler.removeCallbacks(commands.cccdTimeoutRunnable)
    commands.cccdTimeoutSeq = seq
    handler.postDelayed(commands.cccdTimeoutRunnable, LinkController.CCCD_WRITE_TIMEOUT_MS)

    // Tell the local stack to surface notifications, then write the CCCD so the remote starts
    // sending them. CoreBluetooth's setNotifyValue(true) does both implicitly. Both are routed
    // through safeGatt so a dead binder (#314) tears down instead of crashing.
    val notifyOk = safeGatt("setCharacteristicNotification") {
        ops.setCharacteristicNotificationCompat(ch, true)
    }
    if (!notifyOk && link.gatt == null) {
        releaseCccdSlot()
        return   // safeGatt tore down — link is gone
    }
    val cccd = ch.getDescriptor(CCCD)
    if (cccd == null) {
        log("No CCCD on ${ch.uuid}; skipping")
        releaseCccdSlot()
        drainCccdQueue(g)
        drainWriteQueue()
        return
    }
    val enableValue = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
    val ok = notifyOk && safeGatt("writeDescriptor") {
        ops.writeDescriptorCompat(cccd, enableValue)
    }
    if (!ok) {
        releaseCccdSlot()
        if (link.gatt == null) return   // safeGatt tore down — don't schedule a retry against a dead link
        val attempts = commands.cccdRetriesByChar.getOrDefault(ch.uuid, 0)
        if (linkController.mayRetryCccd(attempts)) {
            val retryNumber = attempts + 1
            commands.cccdRetriesByChar[ch.uuid] = retryNumber
            log("writeDescriptor busy for ${ch.uuid}; retry $retryNumber/${LinkController.CCCD_MAX_RETRIES}")
            commands.cccdQueue.add(ch)
            handler.postDelayed(commands.drainCccdRetryRunnable, linkController.cccdRetryDelayMs(retryNumber))
        } else {
            log("writeDescriptor rejected for ${ch.uuid} " +
                    "(gave up after ${LinkController.CCCD_MAX_RETRIES} retries)")
            drainCccdQueue(g)
        }
        drainWriteQueue()
    }
}

/** Free the shared GATT slot a descriptor write holds, and cancel its timeout. Main looper only. */
internal fun WhoopClientAssembly.releaseCccdSlot() {
    handler.removeCallbacks(commands.cccdTimeoutRunnable)
    commands.cccdInFlight = false
    operations.wake()
    commands.cccdInFlightChar = null
}

/** Owner setting, off in a fresh install; an unreadable setting counts as off. */
internal fun WhoopClientAssembly.settingWritesAllowed(): Boolean =
    runCatching { NoopPrefs.strapSettingWritesEnabled(context) }.getOrDefault(false)

/** Monotonic deadline after which an unanswered opcode-23 sequence slot is quarantined for this link generation. */
internal const val ACK_RESPONSE_RECLAIM_MS = 15_000L

/**
 * Transitions expired unanswered opcode-23 sequence slots from [commands.submittedAcks] into
 * [commands.quarantinedAckSeqs] (NEVER back into the reusable pool on the same link generation).
 * Only a fresh connection generation clears [commands.quarantinedAckSeqs], and only an explicit
 * confirmed command response matching `(seq, generation, owner)` frees an active slot for reuse.
 */
internal fun WhoopClientAssembly.reclaimExpiredAckSlots(
    generation: Int = history.connectGeneration,
    nowElapsedMs: Long = diagnostics.diagnosticElapsedClock(),
) {
    if (commands.ackGeneration != generation) {
        commands.submittedAcks.clear()
        commands.submittedAckDeadlineMs.clear()
        commands.quarantinedAckSeqs.clear()
        commands.ackGeneration = generation
        return
    }
    val iter = commands.submittedAckDeadlineMs.entries.iterator()
    while (iter.hasNext()) {
        val (seq, deadline) = iter.next()
        if (nowElapsedMs >= deadline) {
            iter.remove()
            commands.submittedAcks.remove(seq)
            commands.quarantinedAckSeqs.add(seq)
        }
    }
}

/**
 * Scans forward through `0..255` to select the next unoccupied 8-bit sequence number for opcode-23
 * `HISTORICAL_DATA_RESULT` on [generation], skipping active unconfirmed [commands.submittedAcks],
 * link-quarantined [commands.quarantinedAckSeqs], and pending opcode-23 writes still queued in
 * [commands.expectedAck] / [commands.writeQueue] / [commands.pendingRetry].
 * Quarantines expired unanswered slots first; returns `null` ONLY when all 256 slots are actively
 * occupied or quarantined on this link generation.
 */
internal fun WhoopClientAssembly.allocateHistoryAckSeq(
    generation: Int = history.connectGeneration,
    nowElapsedMs: Long = diagnostics.diagnosticElapsedClock(),
): Int? {
    reclaimExpiredAckSlots(generation, nowElapsedMs)
    val occupied = HashSet<Int>(commands.submittedAcks.keys)
    occupied.addAll(commands.quarantinedAckSeqs)
    commands.expectedAck?.takeIf { it.linkGeneration == generation }?.commandSeq?.let(occupied::add)
    commands.pendingRetry?.takeIf { it.positiveAck && it.linkGeneration == generation }?.commandSeq?.let(occupied::add)
    for (queued in commands.writeQueue) {
        if (queued.positiveAck && queued.linkGeneration == generation) {
            queued.commandSeq?.let(occupied::add)
        }
    }
    val start = link.seq.incrementAndGet() and 0xFF
    for (offset in 0 until 256) {
        val candidate = (start + offset) and 0xFF
        if (candidate !in occupied) {
            if (offset > 0) link.seq.set(candidate)
            return candidate
        }
    }
    return null
}

/** Journal before crossing GATT. Bluetooth acceptance and ATT completion leave the trim pending. */
internal fun WhoopClientAssembly.rememberSubmission(item: PendingWrite, stage: String): Boolean {
    val owner = item.ackOwner ?: return false
    val seq = item.commandSeq ?: return false
    if (!history.sync.ownsSelection(owner) || item.ownerGatt !== link.gatt ||
        item.linkGeneration != history.connectGeneration || owner.generation != history.offloadGeneration.get()) return false
    val key = "strap.ack.$deviceId."+owner.id+"."+owner.generation+"."+item.linkGeneration+"."+seq
    val wire = android.util.Base64.encodeToString(item.frame, android.util.Base64.NO_WRAP)
    val prefs = NoopPrefs.of(context)
    val previous = prefs.getString(key, null)
    if (stage == "confirmed" && previous != "submitted|$wire") return false
    return prefs.edit().putString(key, "$stage|$wire").commit()
}
