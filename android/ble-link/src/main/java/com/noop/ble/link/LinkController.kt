package com.noop.ble.link

import com.noop.ble.BondWatchdogBackoff
import com.noop.ble.BondWatchdogEvent
import com.noop.ble.BondWatchdogState
import com.noop.ble.BondWatchdogStateMachine
import com.noop.ble.CccdDrainPolicy
import com.noop.ble.LedgerEntry
import com.noop.ble.Link
import com.noop.ble.LinkEvent
import com.noop.ble.LinkState
import com.noop.ble.LinkStateMachine
import com.noop.ble.ProbeEvidence
import com.noop.ble.ReconnectAction
import com.noop.ble.ReconnectBackoff
import com.noop.ble.ReconnectBond
import com.noop.ble.ReconnectPolicy
import com.noop.ble.UnbondedProbeEvent
import com.noop.ble.UnbondedProbeState
import com.noop.ble.UnbondedProbeStateMachine
import com.noop.ble.clock.LinkClock

/** Public link transition inputs accepted by [LinkController]. */
sealed class LinkInput {
    object ScanStarted : LinkInput()
    object ConnectRequested : LinkInput()
    data class DirectConnect(val standing: Boolean) : LinkInput()
    object GattConnected : LinkInput()
    object BondRequested : LinkInput()
    data class OsBondState(val bonded: Boolean) : LinkInput()
    data class EncryptedResult(val success: Boolean, val protocolAcknowledged: Boolean = false) : LinkInput()
    data class HandshakeReady(val receiveOnly: Boolean = false) : LinkInput()
    object BondRefused : LinkInput()
    data class Pause(val elapsedMs: Long) : LinkInput()
    object Resume : LinkInput()
    data class Probe(val elapsedMs: Long, val standing: Boolean) : LinkInput()
    object DataFlowing : LinkInput()
    object DataStalled : LinkInput()
    data class Disconnected(val reason: String) : LinkInput()
}

/** Immutable read-only snapshot of the current link state machine facts. */
data class LinkSnapshot(
    val stateLabel: String,
    val isDown: Boolean,
    val isScanning: Boolean,
    val isConnecting: Boolean,
    val isConnectedUnbonded: Boolean,
    val isBonding: Boolean,
    val isBondedEncrypted: Boolean,
    val isStreaming: Boolean,
    val isDegraded: Boolean,
    val osBonded: Boolean,
    val encryptedOk: Boolean,
    val protocolAcknowledged: Boolean,
    val handshakeReady: Boolean,
    val pauseAt: Long?,
    val lastProbeAt: Long?,
)

/** Public transition result exposing sequence, labels, refusal, and immutable snapshot. */
data class LinkTransitionResult(
    val seq: Int,
    val event: String,
    val from: String,
    val to: String,
    val refused: String?,
    val snapshot: LinkSnapshot,
) {
    val accepted: Boolean get() = refused == null
}

enum class LinkReconnectAction {
    DIRECT,
    RESCAN,
}

enum class LinkReconnectBond {
    STALE,
    KNOWN,
    UNKNOWN,
}

data class LinkReconnectDecision(
    val action: LinkReconnectAction,
    val delayMs: Long,
    val countsAttempt: Boolean,
    val passive: Boolean = false,
)

enum class LinkCccdRecovery {
    REDRAIN,
    BOUNCE,
    GIVE_UP,
}

/**
 * Public link controller contract exported by `:ble-link` (`RC-H4 Wave 2`).
 *
 * Exposes accepted transitions, immutable snapshots, reconnect/CCCD/bond-watchdog policy queries,
 * and monotonic discovery/liveness tracking while keeping all reducers and policies module-internal.
 */
interface LinkController {
    enum class LinkProbeEvidence {
        NONE,
        SERVES_NOTIFICATIONS,
        ANSWERS_COMMANDS,
    }

    data class ProbeSnapshot(
        val startedThisLink: Boolean,
        val skipLogged: Boolean,
        val deferrals: Int,
        val subscribing: Boolean,
        val subscribedCount: Int,
        val awaitingReply: Boolean,
        val askedAtMs: Long,
        val evidence: LinkProbeEvidence,
    )

    sealed class ProbeInput {
        object MarkSkipLogged : ProbeInput()
        object DeferredForDis : ProbeInput()
        object Started : ProbeInput()
        object BeginSubscribing : ProbeInput()
        object SubscribedOne : ProbeInput()
        object StopSubscribing : ProbeInput()
        object SubscribeRefused : ProbeInput()
        data class QuestionAsked(val atMs: Long) : ProbeInput()
        data class FrameObserved(val evidence: LinkProbeEvidence) : ProbeInput()
        object Conclude : ProbeInput()
        data class SetEvidence(val evidence: LinkProbeEvidence) : ProbeInput()
        data class SetAwaitingReply(val awaiting: Boolean) : ProbeInput()
        object Reset : ProbeInput()
    }

    data class BondWatchdogSnapshot(
        val didBond: Boolean,
        val connectHandshakeDone: Boolean,
        val connectionPriorityEnabled: Boolean,
        val rawCapturePriorityApplied: Boolean,
        val consecutiveBounces: Int,
        val attributableBounces: Int,
        val unattributableBounces: Int,
        val gaveUp: Boolean,
    )

    sealed class BondWatchdogInput {
        data class LinkSettled(val didBond: Boolean, val connectHandshakeDone: Boolean) : BondWatchdogInput()
        data class SetDidBond(val value: Boolean) : BondWatchdogInput()
        data class SetConnectHandshakeDone(val value: Boolean) : BondWatchdogInput()
        data class SetConnectionPriorityEnabled(val value: Boolean) : BondWatchdogInput()
        data class SetRawCapturePriorityApplied(val value: Boolean) : BondWatchdogInput()
        object ResetForLink : BondWatchdogInput()
    }

    val snapshot: LinkSnapshot
    val probeSnapshot: ProbeSnapshot
    val bondWatchdogSnapshot: BondWatchdogSnapshot
    val bondConsecutiveBounces: Int
    val bondAttributableBounces: Int
    val bondUnattributableBounces: Int
    val bondGaveUp: Boolean

    fun dispatch(input: LinkInput): LinkTransitionResult
    fun dispatchProbe(input: ProbeInput): ProbeSnapshot
    fun dispatchBondWatchdog(input: BondWatchdogInput): BondWatchdogSnapshot
    fun ledger(): List<LinkTransitionResult>
    fun ledgerJson(): String
    fun resetLedger()

    fun decideReconnect(
        status: Int,
        bond: LinkReconnectBond,
        silenceMs: Long,
        attempt: Int,
        aclHeld: Boolean = false,
    ): LinkReconnectDecision
    fun nextReconnectDelayMs(attempt: Int): Long

    fun currentBondWindowMs(): Long
    fun bondWindowMsForAttempt(priorBounces: Int): Long
    fun recordBondBounce(attributable: Boolean): Boolean
    fun shouldGiveUpBond(): Boolean
    fun shouldStopBouncingWithoutCommandChannel(): Boolean
    fun resetBondWatchdog()

    fun mayRetryCccd(attemptsSoFar: Int): Boolean
    fun cccdRetryDelayMs(attemptsSoFar: Int): Long
    fun handshakeMayComplete(confirmedNotifyChars: Int): Boolean
    fun cccdRecovery(attemptsSoFar: Int): LinkCccdRecovery
    fun countsTowardEmptyStreak(confirmedNotifyChars: Int, totalNotifyChars: Int): Boolean
    fun noConfirmedChannelsLine(totalNotifyChars: Int): String
    fun cccdWriteTimedOutLine(uuid: String): String
    fun emptyOffloadNotChargedLine(confirmedNotifyChars: Int, totalNotifyChars: Int): String

    fun noteConnected()
    fun noteInbound()
    fun silenceMillis(): Long
    fun resetDiscovery()

    companion object {
        const val BOND_LOOP_SALVAGE_FLOOR_MS = 10L * 60_000L
        const val CCCD_MAX_RETRIES = CccdDrainPolicy.MAX_RETRIES_PER_CHARACTERISTIC
        const val CCCD_WRITE_TIMEOUT_MS = CccdDrainPolicy.WRITE_TIMEOUT_MS
        const val RECONNECT_FIXED_DELAY_MS = ReconnectPolicy.FIXED_DELAY_MS
        const val RECONNECT_BASE_DELAY_MS = ReconnectBackoff.BASE_DELAY_MS
        const val RECONNECT_MAX_DELAY_MS = ReconnectBackoff.MAX_DELAY_MS

        fun nextReconnectDelayMs(attempt: Int): Long = ReconnectBackoff.nextDelayMs(attempt)

        fun create(clock: LinkClock): LinkController = DefaultLinkController(clock)
    }
}

private class DefaultLinkController(
    clock: LinkClock,
) : LinkController {
    private val lock = Any()
    private var link = Link()
    private var probeState = UnbondedProbeState()
    private var bondWatchdogState = BondWatchdogState()
    private val entries = mutableListOf<LedgerEntry>()
    private val bondWatchdog = BondWatchdogBackoff()
    private val discovery = LinkDiscovery(clock)

    override val snapshot: LinkSnapshot
        get() = synchronized(lock) { link.toSnapshot() }

    override val probeSnapshot: LinkController.ProbeSnapshot
        get() = synchronized(lock) { probeState.toSnapshot() }

    override val bondWatchdogSnapshot: LinkController.BondWatchdogSnapshot
        get() = synchronized(lock) { bondWatchdogState.toSnapshot() }

    override val bondConsecutiveBounces: Int
        get() = synchronized(lock) { bondWatchdogState.consecutiveBounces }

    override val bondAttributableBounces: Int
        get() = synchronized(lock) { bondWatchdogState.attributableBounces }

    override val bondUnattributableBounces: Int
        get() = synchronized(lock) { bondWatchdogState.unattributableBounces }

    override val bondGaveUp: Boolean
        get() = synchronized(lock) { bondWatchdogState.gaveUp }

    override fun dispatchProbe(input: LinkController.ProbeInput): LinkController.ProbeSnapshot = synchronized(lock) {
        probeState = UnbondedProbeStateMachine.step(probeState, input.toInternal())
        probeState.toSnapshot()
    }

    override fun dispatchBondWatchdog(input: LinkController.BondWatchdogInput): LinkController.BondWatchdogSnapshot =
        synchronized(lock) {
            bondWatchdogState = BondWatchdogStateMachine.step(bondWatchdogState, input.toInternal()).state
            bondWatchdogState.toSnapshot()
        }

    override fun dispatch(input: LinkInput): LinkTransitionResult = synchronized(lock) {
        val ev = input.toInternal()
        val prev = link
        val (next, refusal) = LinkStateMachine.step(prev, ev)
        link = next
        val entry = LedgerEntry(entries.size + 1, ev.label, prev.state.label, next.state.label, refusal)
        entries += entry
        val snap = next.toSnapshot()
        LinkTransitionResult(entry.seq, entry.event, entry.from, entry.to, entry.refused, snap)
    }

    override fun ledger(): List<LinkTransitionResult> = synchronized(lock) {
        val snap = link.toSnapshot()
        entries.map { LinkTransitionResult(it.seq, it.event, it.from, it.to, it.refused, snap) }
    }

    override fun ledgerJson(): String = synchronized(lock) { LinkStateMachine.toJson(entries.toList()) }

    override fun resetLedger() = synchronized(lock) {
        entries.clear()
        link = Link()
    }

    override fun decideReconnect(
        status: Int,
        bond: LinkReconnectBond,
        silenceMs: Long,
        attempt: Int,
        aclHeld: Boolean,
    ): LinkReconnectDecision {
        val internalBond = when (bond) {
            LinkReconnectBond.STALE -> ReconnectBond.STALE
            LinkReconnectBond.KNOWN -> ReconnectBond.KNOWN
            LinkReconnectBond.UNKNOWN -> ReconnectBond.UNKNOWN
        }
        val d = ReconnectPolicy.decide(status, internalBond, silenceMs, attempt, aclHeld)
        return LinkReconnectDecision(
            action = when (d.action) {
                ReconnectAction.DIRECT -> LinkReconnectAction.DIRECT
                ReconnectAction.RESCAN -> LinkReconnectAction.RESCAN
            },
            delayMs = d.delayMs,
            countsAttempt = d.countsAttempt,
            passive = d.passive,
        )
    }

    override fun nextReconnectDelayMs(attempt: Int): Long = ReconnectBackoff.nextDelayMs(attempt)

    override fun currentBondWindowMs(): Long = synchronized(lock) {
        bondWatchdog.windowMsForAttempt(bondWatchdogState.consecutiveBounces)
    }
    override fun bondWindowMsForAttempt(priorBounces: Int): Long =
        synchronized(lock) { bondWatchdog.windowMsForAttempt(priorBounces) }

    override fun recordBondBounce(attributable: Boolean): Boolean = synchronized(lock) {
        bondWatchdog.recordBounce(attributable)
        val result = BondWatchdogStateMachine.step(
            bondWatchdogState,
            BondWatchdogEvent.RecordBounce(attributable = attributable),
        )
        bondWatchdogState = result.state
        result.newlyGaveUp
    }

    override fun shouldGiveUpBond(): Boolean = synchronized(lock) { bondWatchdogState.gaveUp }
    override fun shouldStopBouncingWithoutCommandChannel(): Boolean =
        synchronized(lock) { bondWatchdogState.shouldStopBouncingWithoutCommandChannel() }

    override fun resetBondWatchdog() = synchronized(lock) {
        bondWatchdog.reset()
        bondWatchdogState = BondWatchdogStateMachine.step(bondWatchdogState, BondWatchdogEvent.ResetWatchdog).state
    }

    override fun mayRetryCccd(attemptsSoFar: Int): Boolean = CccdDrainPolicy.mayRetry(attemptsSoFar)
    override fun cccdRetryDelayMs(attemptsSoFar: Int): Long = CccdDrainPolicy.retryDelayMs(attemptsSoFar)
    override fun handshakeMayComplete(confirmedNotifyChars: Int): Boolean =
        CccdDrainPolicy.handshakeMayComplete(confirmedNotifyChars)

    override fun cccdRecovery(attemptsSoFar: Int): LinkCccdRecovery = when (CccdDrainPolicy.recovery(attemptsSoFar)) {
        CccdDrainPolicy.Recovery.REDRAIN -> LinkCccdRecovery.REDRAIN
        CccdDrainPolicy.Recovery.BOUNCE -> LinkCccdRecovery.BOUNCE
        CccdDrainPolicy.Recovery.GIVE_UP -> LinkCccdRecovery.GIVE_UP
    }

    override fun countsTowardEmptyStreak(confirmedNotifyChars: Int, totalNotifyChars: Int): Boolean =
        CccdDrainPolicy.countsTowardEmptyStreak(confirmedNotifyChars, totalNotifyChars)

    override fun noConfirmedChannelsLine(totalNotifyChars: Int): String =
        CccdDrainPolicy.noConfirmedChannelsLine(totalNotifyChars)

    override fun cccdWriteTimedOutLine(uuid: String): String = CccdDrainPolicy.writeTimedOutLine(uuid)
    override fun emptyOffloadNotChargedLine(confirmedNotifyChars: Int, totalNotifyChars: Int): String =
        CccdDrainPolicy.emptyOffloadNotChargedLine(confirmedNotifyChars, totalNotifyChars)

    override fun noteConnected() = synchronized(lock) { discovery.noteConnected() }
    override fun noteInbound() = synchronized(lock) { discovery.noteInbound() }
    override fun silenceMillis(): Long = synchronized(lock) { discovery.silenceMillis() }
    override fun resetDiscovery() = synchronized(lock) { discovery.reset() }
}

private fun LinkInput.toInternal(): LinkEvent = when (this) {
    LinkInput.ScanStarted -> LinkEvent.ScanStarted
    LinkInput.ConnectRequested -> LinkEvent.ConnectRequested
    is LinkInput.DirectConnect -> LinkEvent.DirectConnect(standing)
    LinkInput.GattConnected -> LinkEvent.GattConnected
    LinkInput.BondRequested -> LinkEvent.BondRequested
    is LinkInput.OsBondState -> LinkEvent.OsBondState(bonded)
    is LinkInput.EncryptedResult -> LinkEvent.EncryptedResult(success, protocolAcknowledged)
    is LinkInput.HandshakeReady -> LinkEvent.HandshakeReady(receiveOnly)
    LinkInput.BondRefused -> LinkEvent.BondRefused
    is LinkInput.Pause -> LinkEvent.Pause(elapsedMs)
    LinkInput.Resume -> LinkEvent.Resume
    is LinkInput.Probe -> LinkEvent.Probe(elapsedMs, standing)
    LinkInput.DataFlowing -> LinkEvent.DataFlowing
    LinkInput.DataStalled -> LinkEvent.DataStalled
    is LinkInput.Disconnected -> LinkEvent.Disconnected(reason)
}

private fun Link.toSnapshot(): LinkSnapshot = LinkSnapshot(
    stateLabel = state.label,
    isDown = state is LinkState.Down,
    isScanning = state is LinkState.Scanning,
    isConnecting = state is LinkState.Connecting,
    isConnectedUnbonded = state is LinkState.ConnectedUnbonded,
    isBonding = state is LinkState.Bonding,
    isBondedEncrypted = state is LinkState.BondedEncrypted,
    isStreaming = state is LinkState.Streaming,
    isDegraded = state is LinkState.Degraded,
    osBonded = osBonded,
    encryptedOk = encryptedOk,
    protocolAcknowledged = protocolAcknowledged,
    handshakeReady = handshakeReady,
    pauseAt = pauseAt,
    lastProbeAt = lastProbeAt,
)

private fun LinkController.LinkProbeEvidence.toInternal(): ProbeEvidence = when (this) {
    LinkController.LinkProbeEvidence.NONE -> ProbeEvidence.NONE
    LinkController.LinkProbeEvidence.SERVES_NOTIFICATIONS -> ProbeEvidence.SERVES_NOTIFICATIONS
    LinkController.LinkProbeEvidence.ANSWERS_COMMANDS -> ProbeEvidence.ANSWERS_COMMANDS
}

private fun ProbeEvidence.toPublic(): LinkController.LinkProbeEvidence = when (this) {
    ProbeEvidence.NONE -> LinkController.LinkProbeEvidence.NONE
    ProbeEvidence.SERVES_NOTIFICATIONS -> LinkController.LinkProbeEvidence.SERVES_NOTIFICATIONS
    ProbeEvidence.ANSWERS_COMMANDS -> LinkController.LinkProbeEvidence.ANSWERS_COMMANDS
}

private fun LinkController.ProbeInput.toInternal(): UnbondedProbeEvent = when (this) {
    LinkController.ProbeInput.MarkSkipLogged -> UnbondedProbeEvent.MarkSkipLogged
    LinkController.ProbeInput.DeferredForDis -> UnbondedProbeEvent.DeferredForDis
    LinkController.ProbeInput.Started -> UnbondedProbeEvent.Started
    LinkController.ProbeInput.BeginSubscribing -> UnbondedProbeEvent.BeginSubscribing
    LinkController.ProbeInput.SubscribedOne -> UnbondedProbeEvent.SubscribedOne
    LinkController.ProbeInput.StopSubscribing -> UnbondedProbeEvent.StopSubscribing
    LinkController.ProbeInput.SubscribeRefused -> UnbondedProbeEvent.SubscribeRefused
    is LinkController.ProbeInput.QuestionAsked -> UnbondedProbeEvent.QuestionAsked(atMs)
    is LinkController.ProbeInput.FrameObserved -> UnbondedProbeEvent.FrameObserved(evidence.toInternal())
    LinkController.ProbeInput.Conclude -> UnbondedProbeEvent.Conclude
    is LinkController.ProbeInput.SetEvidence -> UnbondedProbeEvent.SetEvidence(evidence.toInternal())
    is LinkController.ProbeInput.SetAwaitingReply -> UnbondedProbeEvent.SetAwaitingReply(awaiting)
    LinkController.ProbeInput.Reset -> UnbondedProbeEvent.Reset
}

private fun UnbondedProbeState.toSnapshot(): LinkController.ProbeSnapshot = LinkController.ProbeSnapshot(
    startedThisLink = startedThisLink,
    skipLogged = skipLogged,
    deferrals = deferrals,
    subscribing = subscribing,
    subscribedCount = subscribedCount,
    awaitingReply = awaitingReply,
    askedAtMs = askedAtMs,
    evidence = evidence.toPublic(),
)

private fun LinkController.BondWatchdogInput.toInternal(): BondWatchdogEvent = when (this) {
    is LinkController.BondWatchdogInput.LinkSettled -> BondWatchdogEvent.LinkSettled(didBond, connectHandshakeDone)
    is LinkController.BondWatchdogInput.SetDidBond -> BondWatchdogEvent.SetDidBond(value)
    is LinkController.BondWatchdogInput.SetConnectHandshakeDone -> BondWatchdogEvent.SetConnectHandshakeDone(value)
    is LinkController.BondWatchdogInput.SetConnectionPriorityEnabled -> BondWatchdogEvent.SetConnectionPriorityEnabled(value)
    is LinkController.BondWatchdogInput.SetRawCapturePriorityApplied -> BondWatchdogEvent.SetRawCapturePriorityApplied(value)
    LinkController.BondWatchdogInput.ResetForLink -> BondWatchdogEvent.ResetForLink
}

private fun BondWatchdogState.toSnapshot(): LinkController.BondWatchdogSnapshot = LinkController.BondWatchdogSnapshot(
    didBond = didBond,
    connectHandshakeDone = connectHandshakeDone,
    connectionPriorityEnabled = connectionPriorityEnabled,
    rawCapturePriorityApplied = rawCapturePriorityApplied,
    consecutiveBounces = consecutiveBounces,
    attributableBounces = attributableBounces,
    unattributableBounces = unattributableBounces,
    gaveUp = gaveUp,
)
