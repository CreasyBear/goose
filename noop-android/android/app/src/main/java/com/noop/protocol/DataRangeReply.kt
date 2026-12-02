package com.noop.protocol

/**
 * Structured 65-byte `GET_DATA_RANGE` (opcode 34) response parser (W3.2, issue #64).
 *
 * Wire layout (docs/donor-facts.md F01–F03; confirmed across four committed captures — one WHOOP 4.0
 * and three WHOOP 5.0/MG — in `DataRangeScanTest`):
 *  - Body starts at `cmdOff + 3` (after echoed opcode, origin sequence, and result byte) and ends
 *    at the payload limit (exclusive of the 4-byte CRC32 trailer).
 *  - Revision-1 semantic body is 65 bytes: `body[0] = 1` (u8 revision) followed by 16 unsigned
 *    32-bit little-endian words (`W[0..15]`, offsets `1..64`):
 *      - `W[0]`  @1 : `boundaryPage` (raw unsigned u32)
 *      - `W[1]`  @5 : `readPage` (separate from `trimPage`)
 *      - `W[2]`  @9 : `writePage`
 *      - `W[3]`  @13: `trimPage`
 *      - `W[4]`  @17: `wrapState` (raw unsigned u32; NOT a boolean `isFull`)
 *      - `W[5]`  @21: `capacityPages`
 *      - `W[6]`  @25: `recordEstimate`
 *      - `W[7]`  @29: `derivedWord` (raw unsigned u32)
 *      - `W[8..9]`   @33/@37: `clocks[0]` (boundary clock seconds / raw fraction)
 *      - `W[10..11]` @41/@45: `clocks[1]` (pair 1 seconds / raw fraction)
 *      - `W[12..13]` @49/@53: `clocks[2]` (pair 2 seconds / raw fraction)
 *      - `W[14..15]` @57/@61: `clocks[3]` (`newestPageClock`, F03 attributed)
 *  - Real hardware frames carry two trailing zero `pad4` bytes after the 65-byte body (67 bytes
 *    before CRC32); synthetic unpadded frames carry 65 bytes.
 *
 * Total parser: every byte array and offset returns a [Result] without throwing.
 *
 * Safety invariants:
 *  - Packet type (`frame[cmdOff - 2]`) MUST be `0x24` (`COMMAND_RESPONSE`), or `0x26`
 *    (`PUFFIN_COMMAND_RESPONSE`) on WHOOP 5/MG. This blocks the `EVENT(0x30) BLE_REALTIME_HR_OFF(34)`
 *    routing collision before any status or body byte is read.
 *  - Integrity ([integrityOk]) is enforced before reading status or body bytes.
 *  - Revision-1 truncation or nonzero pad bytes are [Result.Malformed], never [Result.HeuristicFallback].
 *  - Only an unknown revision (`rev != 1`) on an intact `SUCCESS(1)` reply enters
 *    [Result.HeuristicFallback], which scans strictly the body slice (never header or CRC32) and
 *    reports `backlogPages = null` and `estimatedMinutes = null`.
 *  - Equal pointers (`writePage == trimPage`) yield `backlogPages = 0L`; this parser never infers a
 *    full ring from `wrapState` or `recordEstimate`.
 *  - `estimatedBacklogMinutes` is an ESTIMATE only (`ceil(recordEstimate / 60)`, assuming ~1 Hz
 *    primary records, observed across four committed captures where `clock[3] - clock[2]` tracked
 *    `recordEstimate` in seconds).
 */
object DataRangeReply {

    const val OPCODE = 34
    const val BODY_LENGTH = 65
    const val PADDED_BODY_LENGTH = 67
    const val REVISION = 1
    const val CRC32_BYTES = 4

    const val PACKET_TYPE_COMMAND_RESPONSE = 0x24
    const val PACKET_TYPE_PUFFIN_COMMAND_RESPONSE = 0x26

    const val RESULT_FAILURE = 0
    const val RESULT_SUCCESS = 1
    const val RESULT_PENDING = 2
    const val RESULT_UNSUPPORTED = 3

    const val MAX_SANE_RING_CAPACITY = 0x00FF_FFFFL
    const val LOST_RTC_UPPER_EXCLUSIVE = 63_072_000L   // 1972-01-01T00:00:00Z
    const val MIN_PLAUSIBLE_UNIX = 1_700_000_000L      // 2023-11-14T22:13:20Z
    const val DEFAULT_FUTURE_SKEW_SECONDS = 48L * 3600L

    const val Q15_MAX_FRACTION = 32_767L
    const val Q15_SCALE = 32_768.0

    const val MODE_STRUCTURED = "STRUCTURED"
    const val MODE_HEURISTIC = "HEURISTIC"

    enum class ClockValidity {
        SENTINEL_ZERO,
        SENTINEL_ALL_ONES,
        LOST_RTC_1970_1971,
        PRE_FLOOR,
        FUTURE,
        VALID,
    }

    enum class RingFault {
        CAPACITY_ZERO,
        CAPACITY_OVER_CEILING,
        POINTER_BEYOND_CAPACITY,
    }

    enum class EstimateBasis {
        RECORD_ESTIMATE,
    }

    enum class FailureReason {
        RESULT_FAILURE,
        RESULT_UNSUPPORTED,
        RESULT_UNKNOWN,
        ZERO_BODY,
    }

    enum class MalformedReason {
        TRUNCATED,
        NOT_COMMAND_RESPONSE,
        NOT_DATA_RANGE,
        INTEGRITY,
        NONZERO_PAD,
        TRUNCATED_OR_BAD_REV1_LENGTH,
    }

    enum class FallbackReason {
        UNKNOWN_REVISION,
    }

    data class RangeClock(
        val seconds: Long,
        val rawFraction: Long,
        val validity: ClockValidity,
    ) {
        /**
         * Subsecond fraction in `[0.0, 32767.0 / 32768.0]` when [rawFraction] is within Q15 bounds
         * (`0..32767`), or null when outside those bounds (including `32768`, `65535`, `0xFFFFFFFF`).
         * [rawFraction] is preserved verbatim with no masking and no carry into [seconds].
         */
        val fractionSeconds: Double?
            get() = if (rawFraction in 0L..Q15_MAX_FRACTION) rawFraction.toDouble() / Q15_SCALE else null

        val isPublishableNewest: Boolean
            get() = validity == ClockValidity.VALID || validity == ClockValidity.FUTURE
    }

    /** Flat readout projected from [Result.Structured] or [Result.HeuristicFallback] for UI and state consumers. */
    data class BacklogReadout(
        val heuristic: Boolean,
        val backlogPages: Long?,
        val estimatedMinutes: Long?,
        val newestUnix: Long?,
        val newestValidity: ClockValidity?,
        val oldestUnix: Long? = null,
        val ringFault: RingFault? = null,
    )

    sealed class Result {
        data class Structured(
            val revision: Int,
            val originSeq: Int,
            val boundaryPage: Long,
            val readPage: Long,
            val writePage: Long,
            val trimPage: Long,
            val wrapState: Long,
            val capacityPages: Long,
            val recordEstimate: Long,
            val derivedWord: Long,
            val clocks: List<RangeClock>,
            val backlogPages: Long?,
            val ringFault: RingFault?,
            val estimatedBacklogMinutes: Long?,
            val estimateBasis: EstimateBasis?,
            val padBytes: Int,
        ) : Result() {
            val parseMode: String get() = MODE_STRUCTURED
            val newestPageClock: RangeClock get() = clocks[3]
        }

        /** `PENDING(2)`: the strap is preparing the range reply. Must not mutate state or invoke heuristic. */
        data class Pending(
            val length: Int,
            val originSeq: Int,
        ) : Result()

        /** The strap answered that no range is available (non-success status or zeroed rev-1 body). */
        data class Failed(
            val reason: FailureReason,
            val resultCode: Int,
            val originSeq: Int,
        ) : Result()

        /** Frame failed envelope/type/opcode/integrity/rev-1 length or padding validation. */
        data class Malformed(
            val reason: MalformedReason,
            val length: Int,
        ) : Result()

        /**
         * Intact `SUCCESS(1)` reply carrying an unknown revision (`rev != 1`). Timestamps come strictly
         * from scanning the bounded body slice (never header or CRC32); backlog counts stay null.
         */
        data class HeuristicFallback(
            val reason: FallbackReason,
            val revision: Int,
            val originSeq: Int,
            val bodyLength: Int,
            val newestUnix: Long?,
            val oldestUnix: Long?,
            val backlogPages: Long? = null,
            val estimatedMinutes: Long? = null,
        ) : Result() {
            val parseMode: String get() = MODE_HEURISTIC
        }

        /** Projects a publishable [BacklogReadout], or null for [Pending], [Failed], and [Malformed]. */
        fun readout(): BacklogReadout? = when (this) {
            is Structured -> BacklogReadout(
                heuristic = false,
                backlogPages = backlogPages,
                estimatedMinutes = estimatedBacklogMinutes,
                newestUnix = if (newestPageClock.isPublishableNewest) newestPageClock.seconds else null,
                newestValidity = newestPageClock.validity,
                oldestUnix = null,
                ringFault = ringFault,
            )
            is HeuristicFallback -> BacklogReadout(
                heuristic = true,
                backlogPages = null,
                estimatedMinutes = null,
                newestUnix = newestUnix,
                newestValidity = null,
                oldestUnix = oldestUnix,
                ringFault = null,
            )
            is Pending, is Failed, is Malformed -> null
        }
    }

    /** Command-opcode byte offset for [family] (`6` on WHOOP 4.0, `10` on WHOOP 5.0/MG). */
    fun commandOffset(family: DeviceFamily): Int =
        if (family == DeviceFamily.WHOOP5) 10 else 6

    /** True iff [packetType] is a valid command-response packet type for [family]. */
    fun isCommandResponsePacketType(packetType: Int, family: DeviceFamily): Boolean =
        packetType == PACKET_TYPE_COMMAND_RESPONSE ||
            (family == DeviceFamily.WHOOP5 && packetType == PACKET_TYPE_PUFFIN_COMMAND_RESPONSE)

    /**
     * Fast pre-parse outer gate for BLE frame routing: true only when [frame] holds both a valid
     * command-response packet type at `cmdOff - 2` AND opcode `GET_DATA_RANGE` (34) at `cmdOff`.
     * Blocks `EVENT(0x30) BLE_REALTIME_HR_OFF(34)` on both families before any raw dump or decode.
     */
    fun isDataRangeResponseCandidate(frame: ByteArray, family: DeviceFamily): Boolean {
        val cmdOff = commandOffset(family)
        if (frame.size <= cmdOff || cmdOff < 2) return false
        val packetType = u8(frame, cmdOff - 2)
        return isCommandResponsePacketType(packetType, family) && u8(frame, cmdOff) == OPCODE
    }

    /**
     * Classify an unsigned 32-bit clock [seconds] value in exact precedence order:
     * `0` -> [ClockValidity.SENTINEL_ZERO],
     * `0xFFFFFFFF` -> [ClockValidity.SENTINEL_ALL_ONES],
     * `< 63_072_000` (1972-01-01) -> [ClockValidity.LOST_RTC_1970_1971],
     * `< 1_700_000_000` (2023-11-14) -> [ClockValidity.PRE_FLOOR],
     * `> wallNowUnix + futureSkewSeconds` -> [ClockValidity.FUTURE] (no hard-coded upper year ceiling),
     * else [ClockValidity.VALID].
     */
    fun classifyClock(
        seconds: Long,
        wallNowUnix: Long,
        futureSkewSeconds: Long = DEFAULT_FUTURE_SKEW_SECONDS,
    ): ClockValidity = when {
        seconds == 0L -> ClockValidity.SENTINEL_ZERO
        seconds == 0xFFFF_FFFFL -> ClockValidity.SENTINEL_ALL_ONES
        seconds < LOST_RTC_UPPER_EXCLUSIVE -> ClockValidity.LOST_RTC_1970_1971
        seconds < MIN_PLAUSIBLE_UNIX -> ClockValidity.PRE_FLOOR
        seconds > saturatingAdd(wallNowUnix, futureSkewSeconds) -> ClockValidity.FUTURE
        else -> ClockValidity.VALID
    }

    /**
     * Compute wrap-safe unsigned ring backlog `(writePage - trimPage) mod capacityPages`.
     *
     * Equal pointers (`writePage == trimPage`) return `0L` (never infers a full ring).
     * Invalid ring geometry returns `null` paired with the specific [RingFault].
     * [maxCapacity] defaults to [MAX_SANE_RING_CAPACITY] (`0x00FF_FFFFL`); callers testing wide
     * unsigned `u32` arithmetic can pass `0xFFFF_FFFFL`.
     */
    fun computeBacklogPages(
        writePage: Long,
        trimPage: Long,
        capacityPages: Long,
        maxCapacity: Long = MAX_SANE_RING_CAPACITY,
    ): Pair<Long?, RingFault?> {
        if (capacityPages <= 0L) return null to RingFault.CAPACITY_ZERO
        if (capacityPages > maxCapacity) return null to RingFault.CAPACITY_OVER_CEILING
        if (writePage < 0L || trimPage < 0L || writePage >= capacityPages || trimPage >= capacityPages) {
            return null to RingFault.POINTER_BEYOND_CAPACITY
        }
        val pages = if (writePage >= trimPage) {
            writePage - trimPage
        } else {
            (capacityPages - trimPage) + writePage
        }
        return pages to null
    }

    /**
     * Estimate backlog duration in minutes (clearly an estimate, assuming ~1 Hz primary records):
     * `null` when [backlogPages] is null; `0L` when `backlogPages == 0L`; `ceil(recordEstimate / 60)`
     * when `recordEstimate > 0L`; `null` when `backlogPages > 0L && recordEstimate <= 0L`.
     */
    fun estimateBacklogMinutes(backlogPages: Long?, recordEstimate: Long): Long? {
        if (backlogPages == null) return null
        if (backlogPages == 0L) return 0L
        if (recordEstimate <= 0L) return null
        return (recordEstimate + 59L) / 60L
    }

    /**
     * Parse a `GET_DATA_RANGE` frame using family geometry from [Framing].
     *
     * [integrityOk] MUST be the full verdict of the caller's single [Framing.parseFrame] /
     * [Framing.verifyFrame] check so no damaged frame can move state.
     */
    fun parse(
        frame: ByteArray,
        family: DeviceFamily,
        integrityOk: Boolean,
        wallNowUnix: Long,
        futureSkewSeconds: Long = DEFAULT_FUTURE_SKEW_SECONDS,
    ): Result {
        val cmdOff = commandOffset(family)
        val payloadLimit = Framing.payloadLimit(frame, family)
        return parse(
            frame = frame,
            cmdOff = cmdOff,
            allowPuffinTypeAlias = (family == DeviceFamily.WHOOP5),
            payloadLimit = payloadLimit,
            integrityOk = integrityOk,
            wallNowUnix = wallNowUnix,
            futureSkewSeconds = futureSkewSeconds,
        )
    }

    /**
     * Parse a `GET_DATA_RANGE` frame with explicit envelope offsets. Total over all inputs.
     */
    fun parse(
        frame: ByteArray,
        cmdOff: Int,
        allowPuffinTypeAlias: Boolean,
        payloadLimit: Int,
        integrityOk: Boolean,
        wallNowUnix: Long,
        futureSkewSeconds: Long = DEFAULT_FUTURE_SKEW_SECONDS,
    ): Result {
        // 1. Bounds check: must hold packetType (cmdOff-2), strapSeq (cmdOff-1), opcode (cmdOff),
        //    originSeq (cmdOff+1), result (cmdOff+2), AND the 4-byte CRC32 trailer without overlap.
        val effectiveLimit = minOf(payloadLimit, frame.size - CRC32_BYTES)
        if (cmdOff < 2 || effectiveLimit < 5 || cmdOff > effectiveLimit - 3) {
            return Result.Malformed(MalformedReason.TRUNCATED, frame.size)
        }

        // 2. Packet-type gate: kills EVENT(0x30) BLE_REALTIME_HR_OFF(34) routing collision.
        val packetType = u8(frame, cmdOff - 2)
        val typeOk = packetType == PACKET_TYPE_COMMAND_RESPONSE ||
            (allowPuffinTypeAlias && packetType == PACKET_TYPE_PUFFIN_COMMAND_RESPONSE)
        if (!typeOk) {
            return Result.Malformed(MalformedReason.NOT_COMMAND_RESPONSE, frame.size)
        }

        // 3. Opcode check.
        if (u8(frame, cmdOff) != OPCODE) {
            return Result.Malformed(MalformedReason.NOT_DATA_RANGE, frame.size)
        }

        // 4. Integrity gate BEFORE any status or body read.
        if (!integrityOk) {
            return Result.Malformed(MalformedReason.INTEGRITY, frame.size)
        }

        // 5. Status check.
        val originSeq = u8(frame, cmdOff + 1)
        val resultCode = u8(frame, cmdOff + 2)
        when (resultCode) {
            RESULT_PENDING -> return Result.Pending(length = frame.size, originSeq = originSeq)
            RESULT_FAILURE -> return Result.Failed(FailureReason.RESULT_FAILURE, resultCode, originSeq)
            RESULT_UNSUPPORTED -> return Result.Failed(FailureReason.RESULT_UNSUPPORTED, resultCode, originSeq)
            RESULT_SUCCESS -> Unit
            else -> return Result.Failed(FailureReason.RESULT_UNKNOWN, resultCode, originSeq)
        }

        // 6. Body slice strictly bounded by [cmdOff + 3, effectiveLimit), exclusive of CRC32.
        val bodyStart = cmdOff + 3
        val bodyLen = effectiveLimit - bodyStart
        if (bodyLen <= 0) {
            return Result.Malformed(MalformedReason.TRUNCATED, frame.size)
        }

        val rev = u8(frame, bodyStart)
        if (rev != REVISION) {
            return parseHeuristicBody(frame, bodyStart, bodyLen, rev, originSeq, wallNowUnix, futureSkewSeconds)
        }

        val padBytes = when (bodyLen) {
            BODY_LENGTH -> 0
            PADDED_BODY_LENGTH -> {
                if (frame[bodyStart + BODY_LENGTH].toInt() != 0 ||
                    frame[bodyStart + BODY_LENGTH + 1].toInt() != 0
                ) {
                    return Result.Malformed(MalformedReason.NONZERO_PAD, frame.size)
                }
                2
            }
            else -> return Result.Malformed(MalformedReason.TRUNCATED_OR_BAD_REV1_LENGTH, frame.size)
        }

        // F01: zeroed rev-1 body is a timeout/failure shape, never a valid 0-page backlog.
        if ((bodyStart + 1 until bodyStart + BODY_LENGTH).all { frame[it].toInt() == 0 }) {
            return Result.Failed(FailureReason.ZERO_BODY, resultCode = RESULT_SUCCESS, originSeq = originSeq)
        }

        val boundaryPage = u32(frame, bodyStart + 1)
        val readPage = u32(frame, bodyStart + 5)
        val writePage = u32(frame, bodyStart + 9)
        val trimPage = u32(frame, bodyStart + 13)
        val wrapState = u32(frame, bodyStart + 17)
        val capacityPages = u32(frame, bodyStart + 21)
        val recordEstimate = u32(frame, bodyStart + 25)
        val derivedWord = u32(frame, bodyStart + 29)

        val clocks = List(4) { idx ->
            val off = bodyStart + 33 + idx * 8
            val secs = u32(frame, off)
            val frac = u32(frame, off + 4)
            RangeClock(
                seconds = secs,
                rawFraction = frac,
                validity = classifyClock(secs, wallNowUnix, futureSkewSeconds),
            )
        }

        val (backlogPages, ringFault) = computeBacklogPages(writePage, trimPage, capacityPages)
        val estimatedMinutes = estimateBacklogMinutes(backlogPages, recordEstimate)
        val basis = if (estimatedMinutes != null && estimatedMinutes > 0L) EstimateBasis.RECORD_ESTIMATE else null

        return Result.Structured(
            revision = rev,
            originSeq = originSeq,
            boundaryPage = boundaryPage,
            readPage = readPage,
            writePage = writePage,
            trimPage = trimPage,
            wrapState = wrapState,
            capacityPages = capacityPages,
            recordEstimate = recordEstimate,
            derivedWord = derivedWord,
            clocks = clocks,
            backlogPages = backlogPages,
            ringFault = ringFault,
            estimatedBacklogMinutes = estimatedMinutes,
            estimateBasis = basis,
            padBytes = padBytes,
        )
    }

    /** Concise single-line diagnostic summary naming parse mode, reasons, and estimate label. */
    fun logLine(result: Result): String = when (result) {
        is Result.Structured -> {
            if (result.ringFault == null) {
                val minPart = result.estimatedBacklogMinutes?.let { " (~$it min, estimate)" } ?: ""
                "GET_DATA_RANGE [STRUCTURED] seq=${result.originSeq} rev=${result.revision} " +
                    "backlog=${result.backlogPages} pages$minPart " +
                    "(write=${result.writePage} trim=${result.trimPage} read=${result.readPage} " +
                    "cap=${result.capacityPages} wrap=${result.wrapState} recEst=${result.recordEstimate} " +
                    "newest=${result.newestPageClock.seconds}/${result.newestPageClock.validity} pad=${result.padBytes})"
            } else {
                "GET_DATA_RANGE [STRUCTURED] seq=${result.originSeq} rev=${result.revision} " +
                    "backlog=unavailable ringFault=${result.ringFault} " +
                    "(write=${result.writePage} trim=${result.trimPage} read=${result.readPage} " +
                    "cap=${result.capacityPages} wrap=${result.wrapState} recEst=${result.recordEstimate} " +
                    "newest=${result.newestPageClock.seconds}/${result.newestPageClock.validity} pad=${result.padBytes})"
            }
        }
        is Result.Pending ->
            "GET_DATA_RANGE [PENDING] seq=${result.originSeq} len=${result.length} (strap preparing range)"
        is Result.Failed ->
            "GET_DATA_RANGE [FAILED] seq=${result.originSeq} reason=${result.reason} result=${result.resultCode}"
        is Result.Malformed ->
            "GET_DATA_RANGE [MALFORMED] reason=${result.reason} len=${result.length}"
        is Result.HeuristicFallback ->
            "GET_DATA_RANGE [HEURISTIC] seq=${result.originSeq} reason=${result.reason} rev=${result.revision} " +
                "bodyLen=${result.bodyLength} newest=${result.newestUnix} oldest=${result.oldestUnix} backlog=null"
    }

    private fun parseHeuristicBody(
        frame: ByteArray,
        bodyStart: Int,
        bodyLen: Int,
        rev: Int,
        originSeq: Int,
        wallNowUnix: Long,
        futureSkewSeconds: Long,
    ): Result.HeuristicFallback {
        val futureCutoff = saturatingAdd(wallNowUnix, futureSkewSeconds)
        val upperPlausible = maxOf(1_900_000_000L, futureCutoff)
        var alignedOldest: Long? = null
        var alignedNewestNotFuture: Long? = null
        var alignedNewestAny: Long? = null
        // Scan 4-byte aligned words after the 1-byte revision strictly within the bounded body.
        val bodyEnd = bodyStart + bodyLen
        var i = bodyStart + 1
        while (i <= bodyEnd - 4) {
            val w = u32(frame, i)
            if (w != 0xFFFF_FFFFL && w in MIN_PLAUSIBLE_UNIX..upperPlausible) {
                alignedNewestAny = maxOf(alignedNewestAny ?: 0L, w)
                if (w <= futureCutoff) {
                    alignedNewestNotFuture = maxOf(alignedNewestNotFuture ?: 0L, w)
                    alignedOldest = minOf(alignedOldest ?: Long.MAX_VALUE, w)
                }
            }
            i += 4
        }
        val newestUnix = alignedNewestNotFuture
            ?: alignedNewestAny
            ?: DataRange.newestUnix(frame.copyOfRange(bodyStart, bodyEnd), wallNowUnix, futureSkewSeconds)
        return Result.HeuristicFallback(
            reason = FallbackReason.UNKNOWN_REVISION,
            revision = rev,
            originSeq = originSeq,
            bodyLength = bodyLen,
            newestUnix = newestUnix,
            oldestUnix = alignedOldest?.takeIf { newestUnix != null && it < newestUnix },
            backlogPages = null,
            estimatedMinutes = null,
        )
    }

    private fun saturatingAdd(a: Long, b: Long): Long {
        if (b > 0L && a > Long.MAX_VALUE - b) return Long.MAX_VALUE
        if (b < 0L && a < Long.MIN_VALUE - b) return Long.MIN_VALUE
        return a + b
    }

    private fun u8(b: ByteArray, at: Int): Int = b[at].toInt() and 0xFF

    private fun u32(b: ByteArray, at: Int): Long =
        (b[at].toLong() and 0xFFL) or
            ((b[at + 1].toLong() and 0xFFL) shl 8) or
            ((b[at + 2].toLong() and 0xFFL) shl 16) or
            ((b[at + 3].toLong() and 0xFFL) shl 24)
}
