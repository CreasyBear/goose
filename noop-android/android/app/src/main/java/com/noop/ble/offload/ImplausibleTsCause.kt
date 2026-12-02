package com.noop.ble.offload

import com.noop.ble.ClockRef
import com.noop.protocol.DecodedHistoricalFrame
import com.noop.protocol.DeviceFamily
import com.noop.protocol.FUTURE_MARGIN
import com.noop.protocol.Framing
import com.noop.protocol.HIST_STALE_CLOCK_THRESHOLD_SEC
import com.noop.protocol.MIN_PLAUSIBLE_UNIX
import com.noop.protocol.PacketType
import com.noop.protocol.SESSION_RANGE_MARGIN
import com.noop.protocol.decodeHistorical
import java.util.TreeMap
import kotlin.math.abs

/**
 * Classification of historical records dropped by the timestamp plausibility gate.
 */
enum class ImplausibleTsCause(val wireName: String) {
    LOST_RTC("lost_rtc"),
    FAR_PAST("far_past"),
    FUTURE("future"),
    OUTSIDE_SESSION_WINDOW("outside_session_window"),
    UNCLASSIFIED("unclassified"),
}

object ImplausibleTsClassifier {
    /** Records dated before 1972-01-01T00:00:00Z indicate an uninitialized / lost RTC. */
    const val LOST_RTC_UPPER_EXCLUSIVE: Long = 63_072_000L

    private const val SNAP_GRANULARITY = 300

    /**
     * Classify a candidate unix timestamp (in seconds) against the exact plausibility bounds used
     * by `extractHistoricalStreams`. Returns `null` when the timestamp is plausible.
     */
    fun classify(
        unix: Long,
        wallNowUnix: Long,
        sessionOldestUnix: Long? = null,
        sessionNewestUnix: Long? = null,
    ): ImplausibleTsCause? {
        if (unix < LOST_RTC_UPPER_EXCLUSIVE) return ImplausibleTsCause.LOST_RTC
        if (unix < MIN_PLAUSIBLE_UNIX) return ImplausibleTsCause.FAR_PAST
        if (unix > wallNowUnix + FUTURE_MARGIN) return ImplausibleTsCause.FUTURE
        if (sessionOldestUnix != null &&
            sessionNewestUnix != null &&
            sessionOldestUnix >= MIN_PLAUSIBLE_UNIX &&
            sessionNewestUnix >= sessionOldestUnix
        ) {
            if (unix < sessionOldestUnix - SESSION_RANGE_MARGIN ||
                unix > sessionNewestUnix + SESSION_RANGE_MARGIN
            ) {
                return ImplausibleTsCause.OUTSIDE_SESSION_WINDOW
            }
        }
        return null
    }

    /**
     * Tally implausible timestamp drops by cause across [frames] and reconcile against
     * [reportedDroppedCount] (from `StreamBatch.droppedImplausibleTs`) so the ledger sum always
     * equals [reportedDroppedCount].
     */
    fun tally(
        frames: List<ByteArray>,
        family: DeviceFamily,
        clockRef: ClockRef,
        sessionOldestUnix: Long?,
        sessionNewestUnix: Long?,
        reportedDroppedCount: Int,
        wallNowUnix: Long = System.currentTimeMillis() / 1000L,
    ): Map<ImplausibleTsCause, Int> {
        if (reportedDroppedCount <= 0) return emptyMap()
        val counts = LinkedHashMap<ImplausibleTsCause, Int>()
        val clockOffset = clockRef.wall - clockRef.device
        val typeIndex = if (family == DeviceFamily.WHOOP5) 8 else 4

        fun candidateTs(rawTs: Long): Long {
            if (abs(clockOffset) <= HIST_STALE_CLOCK_THRESHOLD_SEC) return rawTs
            val snapped = (
                if (clockOffset >= 0) clockOffset + SNAP_GRANULARITY / 2
                else clockOffset - SNAP_GRANULARITY / 2
                ) / SNAP_GRANULARITY * SNAP_GRANULARITY
            val corrected = rawTs + snapped.toLong()
            return if (corrected > clockRef.wall.toLong() + SNAP_GRANULARITY) rawTs else corrected
        }

        var classifiedTotal = 0
        for (frame in frames) {
            if (classifiedTotal >= reportedDroppedCount) break
            if (frame.size <= typeIndex) continue
            val ptype = frame[typeIndex].toInt() and 0xFF
            val rawTs: Long? = when (ptype) {
                PacketType.HISTORICAL_DATA.rawValue -> {
                    if (!Framing.verifyFrame(frame, family).ok) continue
                    val d = decodeHistorical(frame, family)
                    (d?.get("unix") as? Number)?.toLong()
                }
                PacketType.EVENT.rawValue -> {
                    val p = Framing.parseFrame(frame, family)
                    if (p.ok) (p.parsed["event_timestamp"] as? Number)?.toLong() else null
                }
                else -> null
            }
            if (rawTs == null) continue
            val candidate = candidateTs(rawTs)
            val cause = classify(candidate, wallNowUnix, sessionOldestUnix, sessionNewestUnix)
            if (cause != null) {
                counts[cause] = (counts[cause] ?: 0) + 1
                classifiedTotal++
            }
        }

        if (classifiedTotal < reportedDroppedCount) {
            counts[ImplausibleTsCause.UNCLASSIFIED] =
                (counts[ImplausibleTsCause.UNCLASSIFIED] ?: 0) + (reportedDroppedCount - classifiedTotal)
        }
        return counts
    }

    /**
     * Single-pass variant of [tally] reusing pre-decoded [DecodedHistoricalFrame]s (RC-H6 T3-1).
     * Zero redundant CRC verification or `decodeHistorical` map decodes.
     */
    fun tallyDecoded(
        decodedFrames: List<DecodedHistoricalFrame>,
        family: DeviceFamily,
        clockRef: ClockRef,
        sessionOldestUnix: Long?,
        sessionNewestUnix: Long?,
        reportedDroppedCount: Int,
        wallNowUnix: Long = System.currentTimeMillis() / 1000L,
    ): Map<ImplausibleTsCause, Int> {
        if (reportedDroppedCount <= 0) return emptyMap()
        val counts = LinkedHashMap<ImplausibleTsCause, Int>()
        val clockOffset = clockRef.wall - clockRef.device

        fun candidateTs(rawTs: Long): Long {
            if (abs(clockOffset) <= HIST_STALE_CLOCK_THRESHOLD_SEC) return rawTs
            val snapped = (
                if (clockOffset >= 0) clockOffset + SNAP_GRANULARITY / 2
                else clockOffset - SNAP_GRANULARITY / 2
                ) / SNAP_GRANULARITY * SNAP_GRANULARITY
            val corrected = rawTs + snapped.toLong()
            return if (corrected > clockRef.wall.toLong() + SNAP_GRANULARITY) rawTs else corrected
        }

        var classifiedTotal = 0
        for (entry in decodedFrames) {
            if (classifiedTotal >= reportedDroppedCount) break
            val rawTs: Long? = when (entry.rawType) {
                PacketType.HISTORICAL_DATA.rawValue -> {
                    if (entry.check?.ok != true) continue
                    entry.historicalRecord?.unix
                }
                PacketType.EVENT.rawValue -> {
                    val p = entry.parsedOther ?: Framing.parseFrame(entry.frame, family)
                    if (p.ok) (p.parsed["event_timestamp"] as? Number)?.toLong() else null
                }
                else -> null
            }
            if (rawTs == null) continue
            val candidate = candidateTs(rawTs)
            val cause = classify(candidate, wallNowUnix, sessionOldestUnix, sessionNewestUnix)
            if (cause != null) {
                counts[cause] = (counts[cause] ?: 0) + 1
                classifiedTotal++
            }
        }

        if (classifiedTotal < reportedDroppedCount) {
            counts[ImplausibleTsCause.UNCLASSIFIED] =
                (counts[ImplausibleTsCause.UNCLASSIFIED] ?: 0) + (reportedDroppedCount - classifiedTotal)
        }
        return counts
    }

    /** Canonical string-keyed map (sorted by wireName) for ledger JSON serialization. */
    fun toWireMap(counts: Map<ImplausibleTsCause, Int>): Map<String, Int> {
        val sorted = TreeMap<String, Int>()
        for ((k, v) in counts) {
            if (v > 0) sorted[k.wireName] = v
        }
        return sorted
    }
}
