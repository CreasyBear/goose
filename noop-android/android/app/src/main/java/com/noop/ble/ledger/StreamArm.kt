package com.noop.ble.ledger

import org.json.JSONObject
import org.json.JSONTokener
import java.util.EnumMap
import java.util.EnumSet

/** Nonnegative elapsed span, saturated if signed epoch bounds differ by more than Long.MAX_VALUE. */
internal fun elapsedSpan(startMs: Long, endMs: Long): Long {
    if (endMs <= startMs) return 0L
    val diff = endMs - startMs
    return if (diff < 0L) Long.MAX_VALUE else diff
}

/**
 * Outbound live streams tracked by selective stream re-arm (`#104`) and realtime-armed interval
 * logging (`#105`).
 *
 * Evidence honesty:
 * - An armed state reflects a GATT stack-accepted outbound command on the current link, NOT confirmed
 *   strap optical or sensor output.
 * - Observed packet rates count only integrity-verified live frames (`parsed.ok && !replayedOffload`)
 *   whose first fragment arrived at or after GATT stack acceptance.
 */
enum class ArmStream(val code: String) {
    REALTIME_HR("hr"),
    REALTIME_IMU("imu"),
    ;

    companion object {
        fun fromCode(code: String): ArmStream? = entries.firstOrNull { it.code == code }
    }
}

/** One classified outbound stream arm (`arm = true`) or disarm (`arm = false`) edge. */
data class StreamRequest(
    val stream: ArmStream,
    val arm: Boolean,
)

/**
 * Pure classification and constants for selective stream re-arm (`#104`) and armed interval
 * tracking (`#105`). Zero Android or BLE transport dependencies.
 */
object StreamArm {
    const val OBSERVE_WINDOW_MS: Long = 10_000L
    const val MAX_REQUEST_RECORDS: Int = 32
    const val MAX_INTERVALS: Int = 32

    const val CLOSE_WINDOW = "window"
    const val CLOSE_REARM = "rearm"
    const val CLOSE_DISARM = "disarm"
    const val CLOSE_DISCONNECT = "disconnect"
    const val CLOSE_SUPERSEDED = "superseded"
    const val CLOSE_PROCESS_DEATH = "process-death"

    private const val OPCODE_TOGGLE_REALTIME_HR = 3
    private const val OPCODE_TOGGLE_IMU_MODE = 106

    private const val TYPE_REALTIME_DATA = 40
    private const val TYPE_REALTIME_RAW_DATA = 43
    private const val TYPE_REALTIME_IMU_DATA_STREAM = 51
    private const val REV_R17_ECG = 17

    internal val VALID_REQUEST_CLOSE_REASONS: Set<String> = setOf(
        CLOSE_WINDOW,
        CLOSE_REARM,
        CLOSE_DISARM,
        CLOSE_DISCONNECT,
        CLOSE_SUPERSEDED,
        CLOSE_PROCESS_DEATH,
    )

    internal val VALID_INTERVAL_CLOSE_REASONS: Set<String> = setOf(
        CLOSE_DISARM,
        CLOSE_DISCONNECT,
        CLOSE_SUPERSEDED,
        CLOSE_PROCESS_DEATH,
    )

    /**
     * Classify an outbound command payload into a stream arm/disarm edge.
     * - opcode 3: `[1]` -> `REALTIME_HR` arm, `[0]` -> `REALTIME_HR` disarm
     * - opcode 106: `[1, 1]` -> `REALTIME_IMU` arm, `[1, 0]` -> `REALTIME_IMU` disarm
     * Everything else (including 81, 82, 63, 14, 124/125/139, forbidden, persistent setting writes)
     * returns `null`.
     */
    fun classify(opcode: Int, payload: ByteArray): StreamRequest? = when (opcode) {
        OPCODE_TOGGLE_REALTIME_HR -> when {
            payload.size == 1 && payload[0] == 1.toByte() -> StreamRequest(ArmStream.REALTIME_HR, arm = true)
            payload.size == 1 && payload[0] == 0.toByte() -> StreamRequest(ArmStream.REALTIME_HR, arm = false)
            else -> null
        }
        OPCODE_TOGGLE_IMU_MODE -> when {
            payload.size == 2 && payload[0] == 1.toByte() && payload[1] == 1.toByte() ->
                StreamRequest(ArmStream.REALTIME_IMU, arm = true)
            payload.size == 2 && payload[0] == 1.toByte() && payload[1] == 0.toByte() ->
                StreamRequest(ArmStream.REALTIME_IMU, arm = false)
            else -> null
        }
        else -> null
    }

    /**
     * Match a verified live (non-replayed) outer packet tag to its stream:
     * - `REALTIME_HR`: outer type 40 (`REALTIME_DATA`) — excludes `0x2A37` and offload replay
     * - `REALTIME_IMU`: outer type 51 (`REALTIME_IMU_DATA_STREAM`) OR (`outerType == 43 && innerStream != 17`)
     *   — excludes R17 ECG `(43, 17)` and offload replay.
     */
    fun streamForLiveFrame(outerType: Int, innerStream: Int?): ArmStream? = when (outerType) {
        TYPE_REALTIME_DATA -> ArmStream.REALTIME_HR
        TYPE_REALTIME_IMU_DATA_STREAM -> ArmStream.REALTIME_IMU
        TYPE_REALTIME_RAW_DATA -> if (innerStream == REV_R17_ECG) null else ArmStream.REALTIME_IMU
        else -> null
    }

    /** Conservatively censor open stream arm records/intervals on process-death orphan recovery. */
    fun censorOrphan(
        log: StreamArmLog,
        orphanEndedAtMs: Long,
        observeWindowMs: Long = OBSERVE_WINDOW_MS,
    ): StreamArmLog = StreamArmTracker.censorOrphan(log, orphanEndedAtMs, observeWindowMs)
}

/**
 * One GATT stack-accepted stream arm request and its bounded post-arm live packet observation window (`#104`).
 *
 * `observedPps` ([ratePerSec]) counts verified live frames whose first fragment arrived at or after
 * GATT stack acceptance (`firstFragmentElapsedMs >= acceptElapsedMs && rxElapsedMs <= endElapsedMs`).
 * It is NOT a claim about firmware-internal pre-arm buffering.
 */
data class ArmRequestRecord(
    val ordinal: Int,
    val stream: ArmStream,
    val atMs: Long,
    val packets: Long,
    val durationMs: Long?,
    val closeReason: String?,
) {
    /** Exact derived rate (packets/sec); null while open, 0.0 when durationMs <= 0L or packets <= 0L. Never NaN/Inf. */
    fun ratePerSec(): Double? = durationMs?.let { d ->
        if (d <= 0L || packets <= 0L) 0.0 else (packets.toDouble() * 1_000.0) / d.toDouble()
    }
}

/**
 * One per-link armed interval for a stream (`#105`), anchored to the link's monotonic-projected wall clock.
 *
 * `armed` reflects GATT stack acceptance on the current link, NOT confirmed strap optical output.
 * Repeat keep-alive/recovery ONs while already armed do NOT split an open interval.
 */
data class RawArmedInterval(
    val ordinal: Int,
    val stream: ArmStream,
    val startMs: Long,
    val endMs: Long?,
    val lastObsMs: Long,
    val closeReason: String?,
)

/** Per-reconnect diff comparing streams armed at the end of the previous link vs armed on this link. */
data class ReArmDiff(
    val rearmed: Set<ArmStream>,
    val skipped: Set<ArmStream>,
    val fresh: Set<ArmStream>,
)

/** Per-link durable log of `#104` arm request observations and `#105` raw armed intervals (local private only). */
data class StreamArmLog(
    val previouslyArmed: Set<ArmStream> = emptySet(),
    val requests: List<ArmRequestRecord> = emptyList(),
    val intervals: List<RawArmedInterval> = emptyList(),
    val droppedRequests: Int = 0,
    val droppedIntervals: Int = 0,
    /** Streams whose accepted ON is no longer represented in either bounded ring. */
    val evictedArmed: Set<ArmStream> = emptySet(),
) {
    fun reArmDiff(): ReArmDiff {
        val armedThisLink = buildSet {
            addAll(evictedArmed)
            for (r in requests) add(r.stream)
            for (iv in intervals) add(iv.stream)
        }
        return ReArmDiff(
            rearmed = previouslyArmed intersect armedThisLink,
            skipped = previouslyArmed - armedThisLink,
            fresh = armedThisLink - previouslyArmed,
        )
    }

    fun isEmpty(): Boolean =
        previouslyArmed.isEmpty() &&
            requests.isEmpty() &&
            intervals.isEmpty() &&
            droppedRequests == 0 &&
            droppedIntervals == 0 &&
            evictedArmed.isEmpty()

    companion object {
        val EMPTY = StreamArmLog()
    }
}

/**
 * Deterministic canonical compact JSON codec for `linkLedger.streamArmJson`.
 *
 * Keys are sorted; optional `a` retains arm membership when both rings evict a stream's evidence.
 * Corrupt or malformed cells always degrade safely to [StreamArmLog.EMPTY] without throwing.
 */
object StreamArmCodec {
    /** Normalize ordering and enforce bounded caps idempotently. */
    fun canonical(log: StreamArmLog): StreamArmLog {
        if (log.isEmpty()) return StreamArmLog.EMPTY
        if (log.droppedRequests < 0 || log.droppedIntervals < 0 ||
            (log.evictedArmed.isNotEmpty() && (log.droppedRequests == 0 || log.droppedIntervals == 0)) ||
            log.requests.any { r ->
                r.ordinal <= 0 || r.packets < 0L ||
                    (r.durationMs != null && r.durationMs !in 0L..StreamArm.OBSERVE_WINDOW_MS) ||
                    (r.durationMs == null) != (r.closeReason == null) ||
                    (r.closeReason != null && r.closeReason !in StreamArm.VALID_REQUEST_CLOSE_REASONS)
            } ||
            log.intervals.any { iv ->
                iv.ordinal <= 0 || iv.lastObsMs < iv.startMs ||
                    (iv.endMs != null && iv.endMs < iv.lastObsMs) ||
                    (iv.endMs == null) != (iv.closeReason == null) ||
                    (iv.closeReason != null && iv.closeReason !in StreamArm.VALID_INTERVAL_CLOSE_REASONS)
            }
        ) return StreamArmLog.EMPTY
        val sortedPrev = log.previouslyArmed.sortedBy { it.code }.toSet()
        val sortedReqs = log.requests.sortedBy { it.ordinal }
        val sortedIntervals = log.intervals.sortedBy { it.ordinal }
        if ((1 until sortedReqs.size).any { sortedReqs[it - 1].ordinal == sortedReqs[it].ordinal } ||
            (1 until sortedIntervals.size).any { sortedIntervals[it - 1].ordinal == sortedIntervals[it].ordinal } ||
            ArmStream.entries.any { stream ->
                sortedReqs.count { it.stream == stream && it.durationMs == null } > 1 ||
                    sortedIntervals.count { it.stream == stream && it.endMs == null } > 1
            }
        ) return StreamArmLog.EMPTY
        val (keptReqs, extraDroppedReqs) = if (sortedReqs.size <= StreamArm.MAX_REQUEST_RECORDS) {
            sortedReqs to 0
        } else {
            val kept = ArrayList<ArmRequestRecord>(StreamArm.MAX_REQUEST_RECORDS)
            kept.add(sortedReqs.first())
            kept.addAll(sortedReqs.takeLast(StreamArm.MAX_REQUEST_RECORDS - 1))
            kept to (sortedReqs.size - StreamArm.MAX_REQUEST_RECORDS)
        }
        val (keptIntervals, extraDroppedIntervals) = if (sortedIntervals.size <= StreamArm.MAX_INTERVALS) {
            sortedIntervals to 0
        } else {
            sortedIntervals.takeLast(StreamArm.MAX_INTERVALS) to (sortedIntervals.size - StreamArm.MAX_INTERVALS)
        }
        return StreamArmLog(
            previouslyArmed = sortedPrev,
            requests = keptReqs,
            intervals = keptIntervals,
            droppedRequests = (log.droppedRequests.toLong() + extraDroppedReqs).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            droppedIntervals = (log.droppedIntervals.toLong() + extraDroppedIntervals).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            evictedArmed = log.evictedArmed,
        )
    }

    fun encode(log: StreamArmLog): String {
        val c = canonical(log)
        if (c.isEmpty()) return "{}"
        val sb = StringBuilder(128)
        sb.append('{')
        if (c.evictedArmed.isNotEmpty()) {
            sb.append("\"a\":[")
            c.evictedArmed.sortedBy { it.code }.forEachIndexed { idx, stream ->
                if (idx > 0) sb.append(',')
                sb.append(jsonStr(stream.code))
            }
            sb.append("],")
        }
        sb.append("\"d\":").append(c.droppedIntervals)
        sb.append(",\"i\":[")
        c.intervals.forEachIndexed { idx, iv ->
            if (idx > 0) sb.append(',')
            sb.append("{\"c\":").append(jsonStrOrNull(iv.closeReason))
            sb.append(",\"e\":").append(iv.endMs?.toString() ?: "null")
            sb.append(",\"l\":").append(iv.lastObsMs)
            sb.append(",\"o\":").append(iv.ordinal)
            sb.append(",\"s\":").append(jsonStr(iv.stream.code))
            sb.append(",\"t\":").append(iv.startMs)
            sb.append('}')
        }
        sb.append("],\"p\":[")
        c.previouslyArmed.forEachIndexed { idx, s ->
            if (idx > 0) sb.append(',')
            sb.append(jsonStr(s.code))
        }
        sb.append("],\"r\":[")
        c.requests.forEachIndexed { idx, r ->
            if (idx > 0) sb.append(',')
            sb.append("{\"c\":").append(jsonStrOrNull(r.closeReason))
            sb.append(",\"d\":").append(r.durationMs?.toString() ?: "null")
            sb.append(",\"n\":").append(r.packets)
            sb.append(",\"o\":").append(r.ordinal)
            sb.append(",\"s\":").append(jsonStr(r.stream.code))
            sb.append(",\"t\":").append(r.atMs)
            sb.append('}')
        }
        sb.append("],\"x\":").append(c.droppedRequests)
        sb.append('}')
        return sb.toString()
    }

    fun decode(json: String?): StreamArmLog {
        if (json.isNullOrBlank()) return StreamArmLog.EMPTY
        if (json.length > 16_384) return StreamArmLog.EMPTY // maximum encoded shape is below 10 KiB
        val trimmed = json.trim()
        if (trimmed == "{}") return StreamArmLog.EMPTY
        return runCatching {
            val tokens = JSONTokener(trimmed)
            val root = JSONObject(tokens)
            require(tokens.nextClean() == '\u0000')
            val droppedIntervals = optStrictInt(root, "d", 0)
            val droppedRequests = optStrictInt(root, "x", 0)
            require(droppedIntervals >= 0 && droppedRequests >= 0)

            fun streams(key: String): Set<ArmStream> {
                if (!root.has(key)) return emptySet()
                val arr = root.getJSONArray(key)
                require(arr.length() <= ArmStream.entries.size)
                return buildSet {
                    for (i in 0 until arr.length()) {
                        val raw = arr.get(i)
                        require(raw is String)
                        require(add(requireNotNull(ArmStream.fromCode(raw))))
                    }
                }
            }

            val requests = ArrayList<ArmRequestRecord>()
            if (root.has("r")) {
                val arr = root.getJSONArray("r")
                require(arr.length() <= StreamArm.MAX_REQUEST_RECORDS)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val ordinal = reqStrictInt(o, "o")
                    val streamCode = o.get("s")
                    require(streamCode is String)
                    val stream = requireNotNull(ArmStream.fromCode(streamCode))
                    val atMs = reqStrictLong(o, "t")
                    val packets = reqStrictLong(o, "n")
                    val durationMs = optNullableStrictLong(o, "d")
                    val closeReason = optNullableString(o, "c")
                    requests.add(
                        ArmRequestRecord(
                            ordinal = ordinal,
                            stream = stream,
                            atMs = atMs,
                            packets = packets,
                            durationMs = durationMs,
                            closeReason = closeReason,
                        ),
                    )
                }
            }

            val intervals = ArrayList<RawArmedInterval>()
            if (root.has("i")) {
                val arr = root.getJSONArray("i")
                require(arr.length() <= StreamArm.MAX_INTERVALS)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val ordinal = reqStrictInt(o, "o")
                    val streamCode = o.get("s")
                    require(streamCode is String)
                    val stream = requireNotNull(ArmStream.fromCode(streamCode))
                    val startMs = reqStrictLong(o, "t")
                    val endMs = optNullableStrictLong(o, "e")
                    val lastObsMs = reqStrictLong(o, "l")
                    val closeReason = optNullableString(o, "c")
                    intervals.add(
                        RawArmedInterval(
                            ordinal = ordinal,
                            stream = stream,
                            startMs = startMs,
                            endMs = endMs,
                            lastObsMs = lastObsMs,
                            closeReason = closeReason,
                        ),
                    )
                }
            }

            canonical(
                StreamArmLog(
                    previouslyArmed = streams("p"),
                    requests = requests,
                    intervals = intervals,
                    droppedRequests = droppedRequests,
                    droppedIntervals = droppedIntervals,
                    evictedArmed = streams("a"),
                ),
            )
        }.getOrDefault(StreamArmLog.EMPTY)
    }

    private fun reqStrictLong(o: JSONObject, key: String): Long {
        val v = o.get(key)
        require(v is Int || v is Long)
        return (v as Number).toLong()
    }

    private fun reqStrictInt(o: JSONObject, key: String): Int {
        val v = o.get(key)
        require(v is Int || (v is Long && v in Int.MIN_VALUE..Int.MAX_VALUE))
        return (v as Number).toInt()
    }

    private fun optStrictInt(o: JSONObject, key: String, default: Int): Int {
        if (!o.has(key)) return default
        return reqStrictInt(o, key)
    }

    private fun optNullableStrictLong(o: JSONObject, key: String): Long? {
        if (!o.has(key) || o.isNull(key)) return null
        return reqStrictLong(o, key)
    }

    private fun optNullableString(o: JSONObject, key: String): String? {
        if (!o.has(key) || o.isNull(key)) return null
        val v = o.get(key)
        require(v is String)
        return v
    }

    private fun jsonStrOrNull(s: String?): String = s?.let(::jsonStr) ?: "null"

    private fun jsonStr(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                else -> sb.append(ch)
            }
        }
        sb.append('"')
        return sb.toString()
    }
}

/**
 * Stateful per-link tracker for `#104` arm rate windows and `#105` armed intervals.
 * Owned exclusively by `LinkSessionAccumulator` under its lock.
 */
internal class StreamArmTracker(
    previouslyArmed: Set<ArmStream> = emptySet(),
    private val observeWindowMs: Long = StreamArm.OBSERVE_WINDOW_MS,
) {
    private class MutableRequest(
        val ordinal: Int,
        val stream: ArmStream,
        val atMs: Long,
        val acceptElapsedMs: Long,
        val acceptEpoch: Long,
        var packets: Long = 0L,
        var durationMs: Long? = null,
        var closeReason: String? = null,
    ) {
        fun freeze(): ArmRequestRecord = ArmRequestRecord(
            ordinal = ordinal,
            stream = stream,
            atMs = atMs,
            packets = packets,
            durationMs = durationMs,
            closeReason = closeReason,
        )
    }

    private class MutableInterval(
        val ordinal: Int,
        val stream: ArmStream,
        val startMs: Long,
        val acceptElapsedMs: Long,
        val acceptEpoch: Long,
        var endMs: Long? = null,
        var lastObsMs: Long = startMs,
        var closeReason: String? = null,
    ) {
        fun freeze(): RawArmedInterval = RawArmedInterval(
            ordinal = ordinal,
            stream = stream,
            startMs = startMs,
            endMs = endMs,
            lastObsMs = lastObsMs,
            closeReason = closeReason,
        )
    }

    private val previouslyArmed: Set<ArmStream> = previouslyArmed.sortedBy { it.code }.toSet()
    private val requests = ArrayList<MutableRequest>()
    private val intervals = ArrayList<MutableInterval>()
    private val openRequestByStream = EnumMap<ArmStream, MutableRequest>(ArmStream::class.java)
    private val openIntervalByStream = EnumMap<ArmStream, MutableInterval>(ArmStream::class.java)
    private val acceptedArms = EnumSet.noneOf(ArmStream::class.java)
    private var nextRequestOrdinal = 0
    private var nextIntervalOrdinal = 0
    private var droppedRequests = 0
    private var droppedIntervals = 0

    init {
        require(observeWindowMs in 0L..StreamArm.OBSERVE_WINDOW_MS)
    }

    /** Record one GATT stack-accepted stream arm/disarm request on the current link. */
    fun onAcceptedRequest(req: StreamRequest, wallMs: Long, elapsedMs: Long, acceptEpoch: Long = 0L) {
        if (req.arm) {
            acceptedArms.add(req.stream)
            openRequestByStream.remove(req.stream)?.let { open ->
                open.durationMs = minOf(observeWindowMs, maxOf(0L, elapsedMs - open.acceptElapsedMs))
                open.closeReason = StreamArm.CLOSE_REARM
            }
            val nextReq = MutableRequest(
                ordinal = ++nextRequestOrdinal,
                stream = req.stream,
                atMs = wallMs,
                acceptEpoch = acceptEpoch,
                acceptElapsedMs = elapsedMs,
            )
            if (requests.size >= StreamArm.MAX_REQUEST_RECORDS) {
                // Pin index 0 (reconnect re-arm) and evict the oldest rolling record at index 1.
                val evicted = requests.removeAt(1)
                if (openRequestByStream[evicted.stream] === evicted) {
                    openRequestByStream.remove(evicted.stream)
                }
                droppedRequests += 1
            }
            requests.add(nextReq)
            openRequestByStream[req.stream] = nextReq

            // Never split an already-open armed interval on repeat keep-alive / recovery ONs.
            if (!openIntervalByStream.containsKey(req.stream)) {
                val nextIv = MutableInterval(
                    ordinal = ++nextIntervalOrdinal,
                    stream = req.stream,
                    startMs = wallMs,
                    acceptElapsedMs = elapsedMs,
                    acceptEpoch = acceptEpoch,
                    lastObsMs = wallMs,
                )
                if (intervals.size >= StreamArm.MAX_INTERVALS) {
                    val evictIdx = intervals.indexOfFirst { it.endMs != null }.takeIf { it >= 0 } ?: 0
                    val evicted = intervals.removeAt(evictIdx)
                    if (openIntervalByStream[evicted.stream] === evicted) {
                        openIntervalByStream.remove(evicted.stream)
                    }
                    droppedIntervals += 1
                }
                intervals.add(nextIv)
                openIntervalByStream[req.stream] = nextIv
            }
        } else {
            openRequestByStream.remove(req.stream)?.let { open ->
                open.durationMs = minOf(observeWindowMs, maxOf(0L, elapsedMs - open.acceptElapsedMs))
                open.closeReason = StreamArm.CLOSE_DISARM
            }
            openIntervalByStream.remove(req.stream)?.let { open ->
                val end = maxOf(open.lastObsMs, wallMs)
                open.endMs = end
                open.lastObsMs = end
                open.closeReason = StreamArm.CLOSE_DISARM
            }
        }
    }

    /**
     * Feed one integrity-verified live frame.
     *
     * @return `true` when an open `#104` observation window just closed (due for a coalesced checkpoint).
     */
    fun onVerifiedLiveFrame(
        outerType: Int,
        innerStream: Int?,
        rxWallMs: Long,
        rxElapsedMs: Long,
        firstFragmentElapsedMs: Long,
        replayedOffload: Boolean,
        firstFragmentAcceptanceEpoch: Long = 0L,
        eligibleImu: Boolean = true,
    ): Boolean {
        if (replayedOffload) return false
        val stream = StreamArm.streamForLiveFrame(outerType, innerStream) ?: return false
        if (stream == ArmStream.REALTIME_IMU && !eligibleImu) return false
        var windowClosed = false
        openRequestByStream[stream]?.let { open ->
            if (elapsedSpan(open.acceptElapsedMs, rxElapsedMs) > observeWindowMs) {
                open.durationMs = observeWindowMs
                open.closeReason = StreamArm.CLOSE_WINDOW
                openRequestByStream.remove(stream)
                windowClosed = true
            } else if (firstFragmentAcceptanceEpoch >= open.acceptEpoch &&
                firstFragmentElapsedMs in open.acceptElapsedMs..rxElapsedMs
            ) {
                if (open.packets < Long.MAX_VALUE) open.packets += 1L
            }
        }
        openIntervalByStream[stream]?.let { openIv ->
            if (firstFragmentAcceptanceEpoch >= openIv.acceptEpoch &&
                firstFragmentElapsedMs in openIv.acceptElapsedMs..rxElapsedMs
            ) {
                openIv.lastObsMs = maxOf(openIv.lastObsMs, rxWallMs)
            }
        }
        return windowClosed
    }

    /** Close all open observation windows and armed intervals when the link ends or is superseded. */
    fun onLinkClosed(wallMs: Long, elapsedMs: Long, reason: String) {
        val reqReason = if (reason in StreamArm.VALID_REQUEST_CLOSE_REASONS) reason else StreamArm.CLOSE_DISCONNECT
        val ivReason = if (reason in StreamArm.VALID_INTERVAL_CLOSE_REASONS) reason else StreamArm.CLOSE_DISCONNECT
        for (open in openRequestByStream.values) {
            open.durationMs = minOf(observeWindowMs, maxOf(0L, elapsedMs - open.acceptElapsedMs))
            open.closeReason = reqReason
        }
        openRequestByStream.clear()
        for (open in openIntervalByStream.values) {
            open.endMs = maxOf(open.lastObsMs, wallMs)
            open.closeReason = ivReason
        }
        openIntervalByStream.clear()
    }

    /** Streams currently armed (having an open interval) on this link. */
    fun currentlyArmedStreams(): Set<ArmStream> = openIntervalByStream.keys.toSet()

    fun snapshot(): StreamArmLog = StreamArmLog(
        previouslyArmed = previouslyArmed,
        requests = requests.map { it.freeze() },
        intervals = intervals.map { it.freeze() },
        droppedRequests = droppedRequests,
        droppedIntervals = droppedIntervals,
        evictedArmed = if (droppedRequests > 0 && droppedIntervals > 0) {
            acceptedArms.filterTo(EnumSet.noneOf(ArmStream::class.java)) { stream ->
                requests.none { it.stream == stream } && intervals.none { it.stream == stream }
            }
        } else {
            emptySet()
        },
    )

    companion object {
        /**
         * Conservatively close any open records/intervals left behind by a dead process.
         *
         * Open intervals close at `minOf(iv.lastObsMs, orphanEndedAtMs)` clamped at `>= iv.startMs`
         * (or `maxOf(iv.startMs, iv.lastObsMs)` if `orphanEndedAtMs < iv.startMs`) — never using
         * process restart time or unrelated link packets to extend armed duration.
         */
        fun censorOrphan(
            log: StreamArmLog,
            orphanEndedAtMs: Long,
            observeWindowMs: Long = StreamArm.OBSERVE_WINDOW_MS,
        ): StreamArmLog {
            if (log.isEmpty()) return log
            val censoredRequests = log.requests.map { req ->
                if (req.durationMs != null) {
                    req
                } else {
                    req.copy(
                        durationMs = minOf(observeWindowMs, elapsedSpan(req.atMs, orphanEndedAtMs)),
                        closeReason = StreamArm.CLOSE_PROCESS_DEATH,
                    )
                }
            }
            val censoredIntervals = log.intervals.map { iv ->
                if (iv.endMs != null) {
                    iv
                } else {
                    val safeObs = maxOf(iv.startMs, iv.lastObsMs)
                    val end = if (orphanEndedAtMs < iv.startMs) {
                        safeObs
                    } else {
                        maxOf(iv.startMs, minOf(safeObs, orphanEndedAtMs))
                    }
                    iv.copy(
                        endMs = end,
                        lastObsMs = end,
                        closeReason = StreamArm.CLOSE_PROCESS_DEATH,
                    )
                }
            }
            return log.copy(
                requests = censoredRequests,
                intervals = censoredIntervals,
            )
        }
    }
}
