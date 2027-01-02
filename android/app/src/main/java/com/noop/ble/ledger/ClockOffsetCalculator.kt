package com.noop.ble.ledger

import com.noop.protocol.CommandNumber
import com.noop.protocol.DeviceFamily
import com.noop.protocol.PacketType
import com.noop.protocol.ParsedFrame
import com.noop.protocol.PuffinPacketType

/**
 * Wall + monotonic clock pair used by post-`SET_CLOCK` RTT measurement (#95) and tumbling R-R
 * window timing (#96). Production reads `System.currentTimeMillis()` + `SystemClock.elapsedRealtime()`.
 */
interface LinkClock {
    fun wallMs(): Long
    fun monoMs(): Long
}

/** Explicit reason codes for RTT-midpoint clock offset measurements (#95). */
enum class ClockOffsetReason(val code: String) {
    VALID("valid"),
    SENTINEL_ZERO_CLOCK("sentinel_zero_clock"),
    SENTINEL_MAX_CLOCK("sentinel_max_clock"),
    NEGATIVE_RTT("negative_rtt"),
    EXCESSIVE_RTT("excessive_rtt"),
    MISSING_SEND_TIMESTAMP("missing_send_timestamp"),
    UNPARSABLE_FRAME("unparsable_frame"),
    ;

    companion object {
        fun fromCode(code: String?): ClockOffsetReason? {
            if (code.isNullOrBlank()) return null
            val normalized = code.trim().lowercase()
            return entries.firstOrNull { it.code == normalized || it.name.equals(normalized, ignoreCase = true) }
        }
    }
}

/** Decoded fields of a verified `GET_CLOCK` `COMMAND_RESPONSE` frame (#95). */
data class ParsedGetClockReply(
    val strapClockSec: Long,
    val subsecTicks32768: Int = 0,
    val respSeq: Int,
    val resultCode: Int? = null,
    val hasSubseconds: Boolean = false,
)

/**
 * One RTT-midpoint clock offset measurement computed from a `GET_CLOCK` readback (#95):
 *   `midpointMs = (t_send + t_recv) / 2`
 *   `offsetMs   = midpointMs - t_strap`
 *   `rttMs      = t_recv - t_send`
 *
 * Sign convention: positive `offsetMs` means the phone wall clock is ahead of the strap RTC
 * (strap lags behind phone); adding `offsetMs` to a strap timestamp maps it onto phone wall time.
 */
data class ClockOffsetMeasurement(
    val valid: Boolean,
    val reason: ClockOffsetReason,
    val offsetMs: Long?,
    val rttMs: Long?,
    val sendAtMs: Long?,
    val recvAtMs: Long,
    val midpointMs: Long?,
    val strapClockMs: Long?,
    val postSetClock: Boolean,
    val detail: String,
)

/**
 * Pure RTT-midpoint clock offset calculator for post-`SET_CLOCK` readbacks (#95).
 */
object ClockOffsetCalculator {
    const val DEFAULT_MAX_RTT_MS = 10_000L
    const val SENTINEL_ZERO_SEC = 0L
    const val SENTINEL_MAX_SEC = 0xFFFF_FFFFL
    private const val SUBSEC_TICKS_PER_SECOND = 32_768L
    private const val RESULT_SUCCESS = 1
    private const val LEGACY_WHOOP4_RESULT = 0

    /**
     * Convert strap clock seconds + optional 1/32768-s subsecond ticks into epoch milliseconds
     * using half-up integer rounding (`+ 16_384 / 32_768`) to avoid `-1 ms` floor truncation.
     */
    fun strapSecondsToMs(strapSeconds: Long, subsecTicks32768: Int = 0): Long {
        val clampedTicks = subsecTicks32768.coerceIn(0, 32_767).toLong()
        return strapSeconds * 1000L + (clampedTicks * 1000L + 16_384L) / SUBSEC_TICKS_PER_SECOND
    }

    /**
     * Compute RTT-midpoint clock offset `wallMidMs - t_strap` directly in milliseconds using the
     * single consistent convention `wallMidMs = recvAtMs - (rttMs / 2L)`.
     */
    fun compute(
        sendAtMs: Long,
        recvAtMs: Long,
        strapClockMs: Long,
        postSetClock: Boolean = true,
        maxRttMs: Long = DEFAULT_MAX_RTT_MS,
    ): ClockOffsetMeasurement {
        if (strapClockMs <= 0L) {
            return ClockOffsetMeasurement(
                valid = false,
                reason = ClockOffsetReason.SENTINEL_ZERO_CLOCK,
                offsetMs = null,
                rttMs = if (recvAtMs >= sendAtMs) recvAtMs - sendAtMs else null,
                sendAtMs = sendAtMs,
                recvAtMs = recvAtMs,
                midpointMs = null,
                strapClockMs = strapClockMs,
                postSetClock = postSetClock,
                detail = "strap reported zero/non-positive clock ($strapClockMs ms)",
            )
        }
        val rttMs = recvAtMs - sendAtMs
        if (rttMs < 0L) {
            return ClockOffsetMeasurement(
                valid = false,
                reason = ClockOffsetReason.NEGATIVE_RTT,
                offsetMs = null,
                rttMs = rttMs,
                sendAtMs = sendAtMs,
                recvAtMs = recvAtMs,
                midpointMs = null,
                strapClockMs = strapClockMs,
                postSetClock = postSetClock,
                detail = "recvAtMs ($recvAtMs) preceded sendAtMs ($sendAtMs)",
            )
        }
        if (rttMs > maxRttMs) {
            return ClockOffsetMeasurement(
                valid = false,
                reason = ClockOffsetReason.EXCESSIVE_RTT,
                offsetMs = null,
                rttMs = rttMs,
                sendAtMs = sendAtMs,
                recvAtMs = recvAtMs,
                midpointMs = null,
                strapClockMs = strapClockMs,
                postSetClock = postSetClock,
                detail = "RTT ${rttMs}ms exceeded max ${maxRttMs}ms",
            )
        }
        // Single receive-anchored integer midpoint convention: wallMidMs = recvAtMs - (rttMs / 2L).
        val midpointMs = recvAtMs - (rttMs / 2L)
        val offsetMs = midpointMs - strapClockMs
        return ClockOffsetMeasurement(
            valid = true,
            reason = ClockOffsetReason.VALID,
            offsetMs = offsetMs,
            rttMs = rttMs,
            sendAtMs = sendAtMs,
            recvAtMs = recvAtMs,
            midpointMs = midpointMs,
            strapClockMs = strapClockMs,
            postSetClock = postSetClock,
            detail = "offset=${offsetMs}ms rtt=${rttMs}ms postSetClock=$postSetClock",
        )
    }

    /**
     * Compute RTT-midpoint clock offset from strap u32 seconds (+ optional 1/32768-s subseconds),
     * checking sentinel values (`0` and `0xFFFFFFFF`) before converting to milliseconds.
     */
    fun computeFromStrapSeconds(
        sendAtMs: Long,
        recvAtMs: Long,
        strapClockSec: Long,
        subsecTicks32768: Int = 0,
        postSetClock: Boolean = true,
        maxRttMs: Long = DEFAULT_MAX_RTT_MS,
    ): ClockOffsetMeasurement {
        val unsignedSec = strapClockSec and 0xFFFF_FFFFL
        if (unsignedSec == SENTINEL_ZERO_SEC) {
            return ClockOffsetMeasurement(
                valid = false,
                reason = ClockOffsetReason.SENTINEL_ZERO_CLOCK,
                offsetMs = null,
                rttMs = if (recvAtMs >= sendAtMs) recvAtMs - sendAtMs else null,
                sendAtMs = sendAtMs,
                recvAtMs = recvAtMs,
                midpointMs = null,
                strapClockMs = 0L,
                postSetClock = postSetClock,
                detail = "strap GET_CLOCK returned sentinel 0",
            )
        }
        if (unsignedSec == SENTINEL_MAX_SEC) {
            return ClockOffsetMeasurement(
                valid = false,
                reason = ClockOffsetReason.SENTINEL_MAX_CLOCK,
                offsetMs = null,
                rttMs = if (recvAtMs >= sendAtMs) recvAtMs - sendAtMs else null,
                sendAtMs = sendAtMs,
                recvAtMs = recvAtMs,
                midpointMs = null,
                strapClockMs = null,
                postSetClock = postSetClock,
                detail = "strap GET_CLOCK returned sentinel 0xFFFFFFFF",
            )
        }
        val strapMs = strapSecondsToMs(unsignedSec, subsecTicks32768)
        return compute(
            sendAtMs = sendAtMs,
            recvAtMs = recvAtMs,
            strapClockMs = strapMs,
            postSetClock = postSetClock,
            maxRttMs = maxRttMs,
        )
    }

    /**
     * Extract strap u32 Unix seconds, optional 1/32768-s subseconds, echoed host `resp_seq`, and
     * `result` code from a verified `GET_CLOCK` `COMMAND_RESPONSE` frame on WHOOP 4.0 or 5/MG.
     *
     * Rules:
     * - Rejects any frame where [parsed] reports `ok == false`.
     * - WHOOP 5/MG accepts both [PacketType.COMMAND_RESPONSE] (36) and
     *   [PuffinPacketType.PUFFIN_COMMAND_RESPONSE] (38), requires `result == SUCCESS(1)` (so
     *   `PENDING(2)` is ignored without consuming the pending send and `FAILURE(0)` / `UNSUPPORTED(3)`
     *   are never misclassified as `SENTINEL_ZERO_CLOCK`), and requires >= 4 body bytes.
     * - WHOOP 4.0 rejects `PENDING(2)` and `UNSUPPORTED(3)` and accepts body-bearing replies (>= 4
     *   body bytes) for `SUCCESS(1)` or `0` (preserving 4.0 zeroed-prefix result tolerance).
     * - Parses 1/32768-s subseconds only for an unambiguous six-byte body. In particular,
     *   an aligned WHOOP 5/MG tail cannot distinguish padding from a fractional field.
     */
    fun extractGetClockReply(
        frame: ByteArray,
        parsed: ParsedFrame?,
        family: DeviceFamily,
    ): ParsedGetClockReply? {
        if (parsed != null && !parsed.ok) return null
        if (frame.isEmpty() || frame[0] != 0xAA.toByte()) return null
        return when (family) {
            DeviceFamily.WHOOP5 -> {
                if (frame.size < 12) return null
                val declLen = readU16Le(frame, 2)
                val limit = minOf(frame.size - 4, declLen + 4)
                if (limit < 17) return null
                val type = frame[8].toInt() and 0xFF
                val cmd = frame[10].toInt() and 0xFF
                if ((type != PacketType.COMMAND_RESPONSE.rawValue && type != PuffinPacketType.PUFFIN_COMMAND_RESPONSE) ||
                    cmd != CommandNumber.GET_CLOCK.rawValue
                ) {
                    return null
                }
                val respSeq = frame[11].toInt() and 0xFF
                val result = frame[12].toInt() and 0xFF
                if (result != RESULT_SUCCESS) return null
                val seconds = readU32Le(frame, 13)
                val rawSubsec = if (limit == 19) readU16Le(frame, 17) else null
                val subsec = if (rawSubsec != null && rawSubsec < SUBSEC_TICKS_PER_SECOND) rawSubsec else 0
                ParsedGetClockReply(
                    strapClockSec = seconds,
                    subsecTicks32768 = subsec,
                    respSeq = respSeq,
                    resultCode = result,
                    hasSubseconds = rawSubsec != null && rawSubsec < SUBSEC_TICKS_PER_SECOND,
                )
            }
            DeviceFamily.WHOOP4 -> {
                if (frame.size < 11) return null
                val declLen = readU16Le(frame, 1)
                val limit = minOf(frame.size - 4, declLen)
                if (limit < 13) return null
                val type = frame[4].toInt() and 0xFF
                val cmd = frame[6].toInt() and 0xFF
                if (type != PacketType.COMMAND_RESPONSE.rawValue || cmd != CommandNumber.GET_CLOCK.rawValue) {
                    return null
                }
                val respSeq = frame[7].toInt() and 0xFF
                val result = frame[8].toInt() and 0xFF
                if (result != RESULT_SUCCESS && result != LEGACY_WHOOP4_RESULT) return null
                val seconds = readU32Le(frame, 9)
                val rawSubsec = if (limit == 15) readU16Le(frame, 13) else null
                val subsec = if (rawSubsec != null && rawSubsec < SUBSEC_TICKS_PER_SECOND) rawSubsec else 0
                ParsedGetClockReply(
                    strapClockSec = seconds,
                    subsecTicks32768 = subsec,
                    respSeq = respSeq,
                    resultCode = result,
                    hasSubseconds = rawSubsec != null && rawSubsec < SUBSEC_TICKS_PER_SECOND,
                )
            }
        }
    }

    /**
     * Extract strap u32 Unix seconds from a verified `GET_CLOCK` `COMMAND_RESPONSE` frame on either
     * WHOOP 4.0 or WHOOP 5/MG.
     */
    fun extractGetClockSeconds(
        frame: ByteArray,
        parsed: ParsedFrame?,
        family: DeviceFamily,
    ): Long? = extractGetClockReply(frame, parsed, family)?.strapClockSec

    /**
     * Extract optional 1/32768-s subsecond ticks from a verified `GET_CLOCK` `COMMAND_RESPONSE`
     * frame with a six-byte body; defaults to `0` when there is no verified fractional field.
     */
    fun extractGetClockSubseconds(
        frame: ByteArray,
        parsed: ParsedFrame?,
        family: DeviceFamily,
    ): Int = extractGetClockReply(frame, parsed, family)?.subsecTicks32768 ?: 0

    /**
     * Extract the outbound host sequence byte (`u8`) from a framed `COMMAND(35)` written to the
     * strap (`frame[9]` on WHOOP 5/MG, `frame[5]` on WHOOP 4.0) so accepted writes can be
     * correlated with echoed `resp_seq` without adding a second copy of it to the write queue.
     */
    fun extractCommandHostSeq(frame: ByteArray, family: DeviceFamily): Int? {
        if (frame.isEmpty() || frame[0] != 0xAA.toByte()) return null
        return when (family) {
            DeviceFamily.WHOOP5 -> {
                if (frame.size < 11) return null
                if ((frame[8].toInt() and 0xFF) != PacketType.COMMAND.rawValue) return null
                frame[9].toInt() and 0xFF
            }
            DeviceFamily.WHOOP4 -> {
                if (frame.size < 7) return null
                if ((frame[4].toInt() and 0xFF) != PacketType.COMMAND.rawValue) return null
                frame[5].toInt() and 0xFF
            }
        }
    }

    private fun readU16Le(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)

    private fun readU32Le(buf: ByteArray, offset: Int): Long =
        (buf[offset].toLong() and 0xFFL) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 8) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 3].toLong() and 0xFFL) shl 24)
}

/**
 * Thread-safe per-link tracker pairing accepted `SET_CLOCK` + `GET_CLOCK` GATT writes with the
 * strap's `GET_CLOCK` reply to produce a monotonic-RTT [ClockOffsetMeasurement] (#95).
 *
 * Pending `GET_CLOCK` writes are keyed by host sequence (`u8`) so WHOOP 4.0's two-form handshake
 * (`[]` + `[0x00]`) never cross-pairs a silent first probe onto the second reply, and duplicate or
 * wrong-echo replays never consume another pending request.
 */
class ClockSyncExchangeTracker(
    private val maxRttMs: Long = ClockOffsetCalculator.DEFAULT_MAX_RTT_MS,
    private val retireAfterMs: Long = maxOf(maxRttMs * 6L, 60_000L),
) {
    private data class PendingGetClock(val monoSendMs: Long, val postSetClock: Boolean)

    private val lock = Any()
    private var lastSetClockMonoMs: Long? = null
    private val pendingBySeq = LinkedHashMap<Int, PendingGetClock>()
    private val usedSeq = BooleanArray(256)
    private var latestMeasurement: ClockOffsetMeasurement? = null

    fun onSetClockSent(monoMs: Long) {
        synchronized(lock) {
            lastSetClockMonoMs = monoMs
            // An accepted read against an earlier SET cannot confirm this SET.
            pendingBySeq.entries.removeAll { it.value.postSetClock }
        }
    }

    fun onGetClockSent(monoMs: Long, hostSeq: Int) {
        synchronized(lock) {
            pruneExpiredLocked(monoMs)
            val key = hostSeq and 0xFF
            // After seq wraps, old and new echoes are indistinguishable on the same GATT.
            // Leave the wire trace unchanged and fail closed for this diagnostic sequence.
            if (usedSeq[key]) {
                pendingBySeq.remove(key)
                return
            }
            usedSeq[key] = true
            if (pendingBySeq.size >= MAX_PENDING) pendingBySeq.remove(pendingBySeq.keys.first())
            val setAt = lastSetClockMonoMs
            pendingBySeq[key] = PendingGetClock(monoMs, setAt != null && monoMs >= setAt)
        }
    }

    fun onGetClockReply(
        strapClockSec: Long,
        wallRecvMs: Long,
        monoRecvMs: Long,
        subsecTicks32768: Int = 0,
        respSeq: Int,
    ): ClockOffsetMeasurement {
        synchronized(lock) {
            pruneExpiredLocked(monoRecvMs)
            val pending = pendingBySeq.remove(respSeq and 0xFF)
            val measurement = if (pending == null) {
                ClockOffsetMeasurement(
                    valid = false,
                    reason = ClockOffsetReason.MISSING_SEND_TIMESTAMP,
                    offsetMs = null,
                    rttMs = null,
                    sendAtMs = null,
                    recvAtMs = wallRecvMs,
                    midpointMs = null,
                    strapClockMs = null,
                    postSetClock = false,
                    detail = "GET_CLOCK reply (resp_seq=${respSeq and 0xFF}) had no matching pending send",
                )
            } else {
                val rttMs = monoRecvMs - pending.monoSendMs
                val wallSendMs = wallRecvMs - rttMs
                ClockOffsetCalculator.computeFromStrapSeconds(
                    sendAtMs = wallSendMs,
                    recvAtMs = wallRecvMs,
                    strapClockSec = strapClockSec,
                    subsecTicks32768 = subsecTicks32768,
                    postSetClock = pending.postSetClock,
                    maxRttMs = maxRttMs,
                )
            }
            latestMeasurement = measurement
            return measurement
        }
    }

    fun lastMeasurement(): ClockOffsetMeasurement? = synchronized(lock) { latestMeasurement }

    private fun pruneExpiredLocked(nowMonoMs: Long) {
        val seqIt = pendingBySeq.entries.iterator()
        while (seqIt.hasNext()) {
            val e = seqIt.next()
            if (nowMonoMs - e.value.monoSendMs > retireAfterMs) seqIt.remove()
        }
    }

    private companion object {
        const val MAX_PENDING = 8
    }
}
