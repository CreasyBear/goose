package com.noop.ble.ledger

/**
 * Half-open UTC epoch millisecond interval `[startMs, endMs)` during which a stream was armed (`#105`).
 *
 * Strictly downstream / hypothesis-only: never read by BLE send, reconnect, keep-alive, or ACK logic.
 * An armed interval records GATT stack-accepted arm→disarm/disconnect spans on the phone clock, NOT
 * confirmed strap optical output.
 */
data class ArmedInterval(
    val startMs: Long,
    val endMs: Long,
    val stream: ArmStream,
)

/** Half-open UTC epoch millisecond sleep window `[startMs, endMs)`. */
data class SleepWindow(
    val startMs: Long,
    val endMs: Long,
) {
    companion object {
        /** Convert the effective sleep onset and end. Unrepresentable bounds produce an empty window. */
        fun fromEpochSeconds(effectiveStartSec: Long, endSec: Long): SleepWindow {
            val valid = (Long.MIN_VALUE / 1_000L)..(Long.MAX_VALUE / 1_000L)
            if (effectiveStartSec !in valid || endSec !in valid) return SleepWindow(0L, 0L)
            return SleepWindow(effectiveStartSec * 1_000L, endSec * 1_000L)
        }
    }
}

data class SleepOverlapResult(
    val sleepWindow: SleepWindow,
    val overlapMs: Long,
    /** Exact floored minutes (`overlapMs / 60_000L`), floored once at the end. */
    val overlapMinutes: Long,
)

data class TotalSleepOverlapResult(
    val totalOverlapMs: Long,
    /** Exact floored minutes (`totalOverlapMs / 60_000L`), floored once over unioned sleep windows. */
    val totalOverlapMinutes: Long,
    val perWindow: List<SleepOverlapResult>,
)

/**
 * Pure Kotlin UTC epoch-millisecond overlap engine for `#105` realtime-armed intervals beside sleep.
 * Zero Android, Room, or BLE client dependencies.
 */
object ArmedIntervals {
    private const val MS_PER_MINUTE = 60_000L

    /**
     * Drop intervals not matching [stream] or with `endMs <= startMs`; sort by `(startMs, endMs)`;
     * merge overlapping or touching spans (`next.startMs <= current.endMs`). Idempotent.
     */
    fun normalize(
        intervals: List<ArmedInterval>,
        stream: ArmStream = ArmStream.REALTIME_HR,
    ): List<ArmedInterval> {
        val valid = intervals
            .asSequence()
            .filter { it.stream == stream && it.endMs > it.startMs }
            .sortedWith(compareBy<ArmedInterval> { it.startMs }.thenBy { it.endMs })
            .toList()
        if (valid.isEmpty()) return emptyList()
        val merged = ArrayList<ArmedInterval>(valid.size)
        var current = valid[0]
        for (i in 1 until valid.size) {
            val next = valid[i]
            if (next.startMs <= current.endMs) {
                if (next.endMs > current.endMs) {
                    current = current.copy(endMs = next.endMs)
                }
            } else {
                merged.add(current)
                current = next
            }
        }
        merged.add(current)
        return merged
    }

    /**
     * Normalize sleep windows (drop `endMs <= startMs`, sort by `(startMs, endMs)`, merge overlapping
     * or touching spans) for exact double-count-free multi-window totals. Idempotent.
     */
    fun normalizeSleepWindows(windows: List<SleepWindow>): List<SleepWindow> {
        val valid = windows
            .asSequence()
            .filter { it.endMs > it.startMs }
            .sortedWith(compareBy<SleepWindow> { it.startMs }.thenBy { it.endMs })
            .toList()
        if (valid.isEmpty()) return emptyList()
        val merged = ArrayList<SleepWindow>(valid.size)
        var current = valid[0]
        for (i in 1 until valid.size) {
            val next = valid[i]
            if (next.startMs <= current.endMs) {
                if (next.endMs > current.endMs) {
                    current = current.copy(endMs = next.endMs)
                }
            } else {
                merged.add(current)
                current = next
            }
        }
        merged.add(current)
        return merged
    }

    /** Exact overlap in milliseconds between normalized armed intervals and one sleep window. */
    fun overlapMs(
        intervals: List<ArmedInterval>,
        sleep: SleepWindow,
        stream: ArmStream = ArmStream.REALTIME_HR,
    ): Long {
        if (sleep.endMs <= sleep.startMs) return 0L
        return overlapMsNormalized(normalize(intervals, stream), sleep)
    }

    /** Overlap minutes (`overlapMs / 60_000L`), floored once at the end (never per interval). */
    fun overlapMinutes(
        intervals: List<ArmedInterval>,
        sleep: SleepWindow,
        stream: ArmStream = ArmStream.REALTIME_HR,
    ): Long = overlapMs(intervals, sleep, stream) / MS_PER_MINUTE

    /**
     * Compute per-window overlaps plus unioned multi-window totals.
     *
     * Overlapping sleep windows are unioned before computing [TotalSleepOverlapResult.totalOverlapMs]
     * and [TotalSleepOverlapResult.totalOverlapMinutes], preventing double-counting and avoiding
     * truncation drift from summing per-window floored minutes.
     */
    fun evaluateAgainstSleep(
        intervals: List<ArmedInterval>,
        sleepWindows: List<SleepWindow>,
        stream: ArmStream = ArmStream.REALTIME_HR,
    ): TotalSleepOverlapResult {
        val normIntervals = normalize(intervals, stream)
        val perWindow = sleepWindows.map { w ->
            val ms = if (w.endMs <= w.startMs) 0L else overlapMsNormalized(normIntervals, w)
            SleepOverlapResult(
                sleepWindow = w,
                overlapMs = ms,
                overlapMinutes = ms / MS_PER_MINUTE,
            )
        }
        val unionedSleeps = normalizeSleepWindows(sleepWindows)
        var totalMs = 0L
        for (w in unionedSleeps) {
            totalMs = saturatingAdd(totalMs, overlapMsNormalized(normIntervals, w))
        }
        return TotalSleepOverlapResult(
            totalOverlapMs = totalMs,
            totalOverlapMinutes = totalMs / MS_PER_MINUTE,
            perWindow = perWindow,
        )
    }

    /**
     * Extract closed/censored armed intervals from one or more [LinkLedgerRecord]s.
     * Unclosed intervals (`endMs == null`) are omitted unless [asOfMs] is explicitly supplied.
     * Returns normalized (sorted, disjoint, merged) intervals for [stream].
     * Pass records for one device. Off-wrist time remains armed until an accepted OFF or link close;
     * the supplied sleep windows determine which time overlaps sleep.
     */
    fun fromLedgerRecords(
        records: List<LinkLedgerRecord>,
        stream: ArmStream = ArmStream.REALTIME_HR,
        asOfMs: Long? = null,
    ): List<ArmedInterval> {
        val raw = ArrayList<ArmedInterval>()
        for (record in records) {
            for (iv in record.streamArm.intervals) {
                if (iv.stream != stream) continue
                val start = maxOf(record.startedAtMs, iv.startMs)
                val linkEnd = record.endedAtMs
                val end = when {
                    // An orphan's shared parent end is only a packet receipt estimate, not a private arm bound.
                    iv.endMs != null -> if (record.disconnectReason == LinkIdentity.DISCONNECT_PROCESS_DEATH) {
                        iv.endMs
                    } else {
                        minOf(iv.endMs, linkEnd ?: Long.MAX_VALUE)
                    }
                    asOfMs == null -> continue
                    linkEnd == null -> asOfMs
                    else -> minOf(asOfMs, linkEnd, iv.lastObsMs)
                }
                if (end > start) {
                    raw.add(ArmedInterval(startMs = start, endMs = end, stream = stream))
                }
            }
        }
        return normalize(raw, stream)
    }

    private fun overlapMsNormalized(
        normalizedIntervals: List<ArmedInterval>,
        sleep: SleepWindow,
    ): Long {
        if (normalizedIntervals.isEmpty() || sleep.endMs <= sleep.startMs) return 0L
        var total = 0L
        for (iv in normalizedIntervals) {
            if (iv.endMs <= sleep.startMs) continue
            if (iv.startMs >= sleep.endMs) break
            val start = maxOf(iv.startMs, sleep.startMs)
            val end = minOf(iv.endMs, sleep.endMs)
            if (end > start) {
                total = saturatingAdd(total, elapsedSpan(start, end))
            }
        }
        return total
    }
}
