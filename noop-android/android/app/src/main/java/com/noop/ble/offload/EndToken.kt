package com.noop.ble.offload

import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import com.noop.protocol.HistoryMetadata

/**
 * Validated `HISTORY_END` acknowledgement token parsed strictly within
 * [Framing.payloadLimit] (never reading into the 4-byte CRC32 trailer).
 *
 * - WHOOP 4.0 strictly requires the full 8-byte token (`limit >= 17 + 8 = 25`).
 * - WHOOP 5.0 / MG supports both the 8-byte token (`limit >= 29`, `wireTokenBytes = 8`,
 *   `hasSecondWord = true`) and the 4-byte `trim_cursor`-only `HISTORY_END` observed on
 *   live `50.38.1.0` firmware (`limit in 25..28`, `wireTokenBytes = 4`, `hasSecondWord = false`).
 *   Frames with `limit < 25` are genuinely truncated and return `null`.
 *
 * Preserves the verbatim wire bytes (`4` or `8` bytes) with zero fabricated trailer or zero-pad
 * bytes. [secondWord] is kept under its neutral wire name (`second_word` in ledger JSON) and is
 * `0L` when [hasSecondWord] is `false`.
 */
class EndToken private constructor(
    private val raw: ByteArray,
) {
    /** Number of token bytes actually carried on the wire (`4` or `8`). */
    val wireTokenBytes: Int = raw.size

    /** True when the `HISTORY_END` frame carried both 32-bit words (`wireTokenBytes >= 8`). */
    val hasSecondWord: Boolean = raw.size >= TOKEN_BYTES

    /** Defensive copy of the verbatim wire token bytes (`4` or `8` bytes). */
    val rawBytes: ByteArray get() = raw.copyOf()

    /** Lowercase hex representation of the verbatim wire token bytes (8 or 16 hex chars). */
    val hex: String = buildString(raw.size * 2) {
        for (b in raw) {
            val v = b.toInt() and 0xFF
            append(HEX_CHARS[v ushr 4])
            append(HEX_CHARS[v and 0x0F])
        }
    }

    /** First unsigned 32-bit little-endian word (`raw[0..3]`), the trim cursor. */
    val trim: Long = readU32Le(raw, 0)

    /**
     * Second unsigned 32-bit little-endian word (`raw[4..7]`), neutral wire name `second_word`.
     * Returns `0L` when [hasSecondWord] is `false` (4-byte WHOOP 5/MG `HISTORY_END`).
     */
    val secondWord: Long = if (hasSecondWord) readU32Le(raw, 4) else 0L

    override fun equals(other: Any?): Boolean =
        this === other || (other is EndToken && raw.contentEquals(other.raw))

    override fun hashCode(): Int = raw.contentHashCode()

    override fun toString(): String =
        "EndToken(hex=$hex, wireTokenBytes=$wireTokenBytes, hasSecondWord=$hasSecondWord, trim=$trim, secondWord=$secondWord)"

    companion object {
        const val TOKEN_BYTES = 8
        const val MIN_WHOOP5_TOKEN_BYTES = 4
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        /** Start offset of the token in a `HISTORY_END` frame for [family]. */
        fun tokenStartOffset(family: DeviceFamily): Int = HistoryMetadata.tokenStart(family)

        internal fun isEndEnvelope(frame: ByteArray, family: DeviceFamily) = HistoryMetadata.isEnd(frame, family)

        /**
         * Parse the `HISTORY_END` token from [frame], bounded strictly by [Framing.payloadLimit]
         * (never reading into the 4-byte CRC32 trailer).
         *
         * - [DeviceFamily.WHOOP4]: requires all 8 bytes (`limit >= 25`).
         * - [DeviceFamily.WHOOP5]: accepts full 8-byte tokens (`limit >= 29`) and valid 4-byte
         *   `trim_cursor` tokens (`limit in 25..28`, `wireTokenBytes = 4`, `hasSecondWord = false`);
         *   returns `null` for truncated frames (`limit < 25`).
         */
        fun parse(frame: ByteArray, family: DeviceFamily): EndToken? {
            val start = tokenStartOffset(family)
            val limit = Framing.payloadLimit(frame, family)
            if (!isEndEnvelope(frame, family) || !Framing.verifyFrame(frame, family).ok) {
                return null
            }
            return when (family) {
                DeviceFamily.WHOOP4 -> {
                    if (limit < start + TOKEN_BYTES) null
                    else EndToken(frame.copyOfRange(start, start + TOKEN_BYTES))
                }
                DeviceFamily.WHOOP5 -> when {
                    limit >= start + TOKEN_BYTES -> EndToken(frame.copyOfRange(start, start + TOKEN_BYTES))
                    limit >= start + MIN_WHOOP5_TOKEN_BYTES -> EndToken(frame.copyOfRange(start, start + MIN_WHOOP5_TOKEN_BYTES))
                    else -> null
                }
            }
        }

        private fun readU32Le(buf: ByteArray, off: Int): Long =
            (buf[off].toLong() and 0xFFL) or
                ((buf[off + 1].toLong() and 0xFFL) shl 8) or
                ((buf[off + 2].toLong() and 0xFFL) shl 16) or
                ((buf[off + 3].toLong() and 0xFFL) shl 24)
    }
}
