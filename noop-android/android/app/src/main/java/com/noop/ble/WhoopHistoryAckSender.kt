package com.noop.ble

import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import com.noop.prefs.NoopPrefs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withContext

internal class WhoopHistoryAckSenderState(private val a: WhoopClientAssembly) {
    /** Local durability still requires the decoded, archive, ledger and cursor commits in Backfiller. */
    internal var coreBankedForAck: ((ByteArray) -> Boolean)? = null
}

/** Sole opcode-23 owner. SENT means Android accepted the write, not that the strap trimmed. */
internal suspend fun WhoopClientAssembly.sendHistoryAck(
    payload: com.noop.ble.offload.Ack23Payload,
): com.noop.ble.offload.AckDisposition = withContext(bleDispatcher) {
    if (disposed) {
        return@withContext com.noop.ble.offload.AckDisposition.REFUSED_STALE_ATTEMPT
    }
    if (!history.backfiller.ownsSelection(payload.owner) || payload.owner.family != link.connectedFamily ||
        payload.generation != history.offloadGeneration.get() ||
        payload.attemptId != history.activeOffloadAttemptId || !history.backfilling
    ) {
        return@withContext com.noop.ble.offload.AckDisposition.REFUSED_STALE_ATTEMPT
    }
    if (!historyAckAllowedForAttempt()) {
        return@withContext com.noop.ble.offload.AckDisposition.REFUSED_GATE_OFF
    }
    val owner = link.gatt
    if (owner == null || capture.cmdCharacteristic == null || link.gattOps == null) {
        return@withContext com.noop.ble.offload.AckDisposition.TRANSPORT_DECLINED
    }
    val wireBytes = payload.bytes
    val linkGen = history.connectGeneration
    var ackMgReq: MgCommandGate.CommandRequest? = null
    var ackMgCtx: MgCommandGate.GateContext? = null
    if (link.connectedFamily == DeviceFamily.WHOOP5) {
        val req = MgCommandGate.CommandRequest(
            opcode = MgCommandGate.OPCODE_HISTORY_ACK,
            payload = wireBytes.copyOf(),
            intent = MgCommandGate.Intent.HISTORY_ACK_23,
        )
        val ctx = currentMgGateContext(req, linkGen)
        val decision = MgCommandGate.evaluateEnqueue(req, ctx)
        if (decision is MgCommandGate.Decision.Denied) {
            log("sendHistoryAck refused by MgCommandGate at enqueue — ${decision.reason}")
            return@withContext if (decision.reason.startsWith("stale-") ||
                decision.reason.startsWith("device-") ||
                decision.reason.startsWith("family-")
            ) {
                com.noop.ble.offload.AckDisposition.REFUSED_STALE_ATTEMPT
            } else {
                com.noop.ble.offload.AckDisposition.REFUSED_GATE_OFF
            }
        }
        ackMgReq = req
        ackMgCtx = ctx
    }
    val s = link.seq.incrementAndGet() and 0xFF
    val cmd = CommandNumber.HISTORICAL_DATA_RESULT
    val frame = if (link.connectedFamily == DeviceFamily.WHOOP5) {
        Framing.puffinCommandFrame(cmd = cmd.rawValue, seq = s, payload = wireBytes)
    } else {
        Framing.buildCommand(cmd, wireBytes, s)
    }
    val result = CompletableDeferred<com.noop.ble.offload.AckDisposition>()
    enqueueWrite(PendingWrite(frame, withResponse = true, cmd = cmd).apply {
        ownerGatt = owner
        linkGeneration = linkGen
        ackOwner = payload.owner
        ackResult = result
        positiveAck = payload.kind == com.noop.ble.offload.Ack23Payload.Kind.POSITIVE
        mgGateRequest = ackMgReq
        mgEnqueueContext = ackMgCtx
        commandSeq = s
    })
    try {
        result.await()
    } finally {
        result.cancel()
    }
}

/** Owner setting, off in a fresh install; an unreadable setting counts as off. */
internal fun WhoopClientAssembly.historyAckAllowed(): Boolean =
    runCatching { NoopPrefs.historyAckEnabled(context) }.getOrDefault(false)

internal fun WhoopClientAssembly.historyAckAllowedForAttempt(): Boolean =
    diagnostics.activeOffloadMode == com.noop.ble.offload.OffloadMode.ACK &&
        history.offloadAckRevision == NoopPrefs.historyAckRevision() && historyAckAllowed()
