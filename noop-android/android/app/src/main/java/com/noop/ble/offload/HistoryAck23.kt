package com.noop.ble.offload

import com.noop.core.StrapBlockAnswer
import com.noop.protocol.DeviceFamily

/** One capability per sync, retained from frame ingress to the final GATT dispatch. */
class HistoryAttemptIdentity internal constructor(val id: Long, val generation: Int, val session: Int, val family: DeviceFamily)

/**
 * Outcome of submitting an [Ack23Payload] to `WhoopBleClient.sendHistoryAck`.
 */
enum class AckDisposition(val wireName: String) {
    SENT("sent"),
    REFUSED_GATE_OFF("refused_gate_off"),
    REFUSED_STALE_ATTEMPT("refused_stale_attempt"),
    /** In older rows of the ledger only. The core's answer alone decides now, and without its bytes nothing is submitted. */
    HELD_CORE_NOT_BANKED("held_core_not_banked"),
    TRANSPORT_DECLINED("transport_declined"),
}

/**
 * A block that the strap may be told about: the core has all of it on the disk, and every block before it in this sync. Only the core
 * can say so, and it does by giving the eight bytes back. So there is no other way to make one than from its answer ([of]).
 */
class ToldBlock private constructor(val owner: HistoryAttemptIdentity, private val bytes: ByteArray) {
    /** The eight bytes that the strap's END had. */
    val endData: ByteArray get() = bytes.copyOf()

    companion object {
        private val EIGHT_BYTES = Regex("[0-9a-f]{${2 * EndToken.TOKEN_BYTES}}")

        /** Null for a block that the core holds, and for an answer that has anything but eight bytes. */
        internal fun admitted(owner: HistoryAttemptIdentity, token: EndToken, grant: com.noop.core.HistoryGrant,
                              source: String, handle: Long, block: Long, digest: String): ToldBlock? {
            if (!token.hasSecondWord || !grant.matches(token.hex) || grant.handle != handle ||
                grant.source != source || grant.sequence != block || grant.generation != owner.generation ||
                grant.digest != digest) return null
            return ToldBlock(owner, token.rawBytes)
        }

        @Deprecated("Legacy stand-in fixtures only")
        internal fun of(owner: HistoryAttemptIdentity, answer: StrapBlockAnswer): ToldBlock? {
            if (answer.heldBecause != null || answer.isStalled) return null
            val hex = answer.endData?.takeIf(EIGHT_BYTES::matches) ?: return null
            return ToldBlock(owner, hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        }
    }
}

private var mintAck23Payload: ((ByteArray, HistoryAttemptIdentity) -> Ack23Payload)? = null

/**
 * Non-forgeable wire payload for `HISTORICAL_DATA_RESULT (23)`.
 *
 * Has a `private constructor` and NO `copy()` method. The sole way to one is [HistoryAck23.positive], which takes a [ToldBlock].
 */
class Ack23Payload private constructor(
    private val raw: ByteArray,
    val owner: HistoryAttemptIdentity,
) {
    val attemptId get() = owner.id
    val generation get() = owner.generation

    /** Defensive copy of the wire payload bytes. */
    internal val bytes: ByteArray get() = raw.copyOf()

    override fun equals(other: Any?): Boolean =
        this === other || (other is Ack23Payload && raw.contentEquals(other.raw) && owner === other.owner)

    override fun hashCode(): Int = 31 * raw.contentHashCode() + owner.hashCode()

    override fun toString(): String =
        "Ack23Payload(len=${raw.size}, attemptId=$attemptId, generation=$generation)"

    companion object {
        init {
            mintAck23Payload = ::Ack23Payload
        }
    }
}

/** Sole factory for `HISTORICAL_DATA_RESULT (23)` payloads: exactly nine bytes, 1 and the eight of the END. */
object HistoryAck23 {
    init {
        Ack23Payload
    }

    fun positive(block: ToldBlock): Ack23Payload =
        checkNotNull(mintAck23Payload)(byteArrayOf(0x01) + block.endData, block.owner)
}
