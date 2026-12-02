package com.noop.ble.offload


/**
 * Outcome of submitting an [Ack23Payload] to `WhoopBleClient.sendHistoryAck`.
 */
enum class AckDisposition(val wireName: String) {
    SENT("sent"),
    REFUSED_GATE_OFF("refused_gate_off"),
    REFUSED_STALE_ATTEMPT("refused_stale_attempt"),
    HELD_CORE_NOT_BANKED("held_core_not_banked"),
    TRANSPORT_DECLINED("transport_declined"),
}

private var mintAck23Payload: ((ByteArray, Ack23Payload.Kind, HistoryAttemptIdentity) -> Ack23Payload)? = null

/**
 * Non-forgeable wire payload for `HISTORICAL_DATA_RESULT (23)`.
 *
 * Has a `private constructor` and NO `copy()` method. The sole constructors are
 * [HistoryAck23.positive] (requiring a [CommittedChunk]) and [HistoryAck23.failure] (requiring a
 * [WithheldChunk]; codec + synthetic strap model only, with NO production caller).
 */
class Ack23Payload private constructor(
    private val raw: ByteArray,
    val kind: Kind,
    val owner: HistoryAttemptIdentity,
) {
    val attemptId get() = owner.id
    val generation get() = owner.generation
    enum class Kind { POSITIVE, FAILURE }

    /** Defensive copy of the wire payload bytes. */
    internal val bytes: ByteArray get() = raw.copyOf()

    override fun equals(other: Any?): Boolean =
        this === other || (
            other is Ack23Payload &&
                raw.contentEquals(other.raw) &&
                kind == other.kind &&
                owner === other.owner
            )

    override fun hashCode(): Int {
        var r = raw.contentHashCode()
        r = 31 * r + kind.hashCode()
        r = 31 * r + owner.hashCode()
        return r
    }

    override fun toString(): String =
        "Ack23Payload(kind=$kind, len=${raw.size}, attemptId=$attemptId, generation=$generation)"

    companion object {
        init {
            mintAck23Payload = ::Ack23Payload
        }
    }
}

/**
 * Sole factory for `HISTORICAL_DATA_RESULT (23)` payloads.
 *
 * - [positive] produces exact 9 bytes: `[0x01] + chunk.token.rawBytes`.
 * - [failure] produces exact 2 bytes: `[0x00, 0x00]` (behind the exact same opt-in gate; NO
 *   production caller in W3.3).
 */
object HistoryAck23 {
    init {
        Ack23Payload
    }

    fun positive(chunk: CommittedChunk): Ack23Payload {
        require(chunk.token.wireTokenBytes == EndToken.TOKEN_BYTES) {
            "HistoryAck23.positive requires an exact 8-byte END token from a confirmed ACK layout"
        }
        val tokenBytes = chunk.token.rawBytes
        val payload = ByteArray(1 + tokenBytes.size)
        payload[0] = 0x01
        System.arraycopy(tokenBytes, 0, payload, 1, tokenBytes.size)
        return checkNotNull(mintAck23Payload)(
            payload,
            Ack23Payload.Kind.POSITIVE,
            chunk.owner,
        )
    }

    /**
     * Codec + synthetic strap model representation of the negative/failure form of command 23
     * (`[0x00, 0x00]`). Must remain behind the exact same opt-in gate and has NO production caller.
     */
    fun failure(chunk: WithheldChunk): Ack23Payload =
        checkNotNull(mintAck23Payload)(
            byteArrayOf(0x00, 0x00),
            Ack23Payload.Kind.FAILURE,
            chunk.owner,
        )
}
