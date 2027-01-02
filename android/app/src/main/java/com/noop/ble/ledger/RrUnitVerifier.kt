package com.noop.ble.ledger

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Verdict of the automated R-R unit ratio check (#96, resolving docs/donor-facts.md F17 vs F18).
 */
enum class RrUnitVerdict(val wireTag: String) {
    /** Raw u16 R-R values are milliseconds (`sum(raw) / elapsedMs ~= 1.000`). */
    MS_1000("MS_1000"),

    /** Raw u16 R-R values are BLE SIG 1/1024-s ticks (`sum(raw) / elapsedMs ~= 1.024`). */
    TICKS_1024("TICKS_1024"),

    /** Evidence insufficient, gapped, out-of-band, ambiguous, or inconsistent with reported HR. */
    INCONCLUSIVE("INCONCLUSIVE"),
    ;

    companion object {
        fun fromWireTag(tag: String?): RrUnitVerdict? {
            if (tag.isNullOrBlank()) return null
            val normalized = tag.trim().uppercase()
            return entries.firstOrNull { it.wireTag == normalized || it.name == normalized }
        }
    }
}

/** Explicit reason codes emitted by [RrUnitVerifier]. */
enum class RrUnitReason(val code: String) {
    VERIFIED_MS_1000("verified_ms_1000"),
    VERIFIED_TICKS_1024("verified_ticks_1024"),
    INSUFFICIENT_BEATS("insufficient_beats"),
    INSUFFICIENT_DURATION("insufficient_duration"),
    WINDOW_HAS_GAPS("window_has_gaps"),
    RATIO_AMBIGUOUS_MIDPOINT("ratio_ambiguous_midpoint"),
    RATIO_OUT_OF_BAND("ratio_out_of_band"),
    HR_CONSISTENCY_MISMATCH("hr_consistency_mismatch"),
    INVALID_VALUES("invalid_values"),
}

/** One raw 0x2A37 notification sample feeding [RrUnitVerifier.verifyWindow]. */
data class RrPacketSample(
    val rxAtMs: Long,
    val hrBpm: Int?,
    val rrRawValues: List<Int>,
)

/** Outcome of one automated R-R unit check (#96). */
data class RrUnitCheckResult(
    val verdict: RrUnitVerdict,
    val reason: RrUnitReason,
    val ratio: Double?,
    val hrImpliedRatio: Double?,
    val beatCount: Int,
    val elapsedMs: Long,
    val maxGapMs: Long,
    val detail: String,
    val missingBeatsDetected: Boolean = false,
) {
    /**
     * True only when the window is complete and corroborated by reported HR with no detected
     * missing beats, arrival gaps, malformed frames, or wear/contact boundaries (#96).
     *
     * Band membership decides [verdict] only; a complete stream outside the two canonical bands
     * (e.g. a synthetic `0.976` control) still reports its exact ratio with verdict `INCONCLUSIVE`.
     */
    val fullyReported: Boolean
        get() = !missingBeatsDetected &&
            ratio != null &&
            hrImpliedRatio != null &&
            abs(hrImpliedRatio - ratio) <= RrUnitVerifier.DEFAULT_MAX_HR_RATIO_DELTA
}

/**
 * Automated R-R unit ratio verifier over a fully reported window (#96).
 *
 * Compares the cumulative sum of raw u16 R-R intervals against the elapsed window duration:
 * - `MS_1000` (`1.000` raw units per ms, non-standard WHOOP 5/MG behavior per F18)
 * - `TICKS_1024` (`1.024` raw units per ms, BLE SIG Heart Rate Service spec per F17)
 * - `INCONCLUSIVE` when the window is too short, has packet gaps, falls in the dead-zone around
 *   the `1.012` midpoint, falls outside physiological bounds, or disagrees with instantaneous HR.
 */
object RrUnitVerifier {
    const val EXPECTED_MS_1000_RATIO = 1.000
    const val EXPECTED_TICKS_1024_RATIO = 1.024

    // Decision bands leave an explicit dead-zone (1.010..1.014) centered on the 1.012 midpoint so
    // borderline/noisy captures return INCONCLUSIVE rather than guessing a unit.
    const val MS_1000_MIN_RATIO = 0.988
    const val MS_1000_MAX_RATIO = 1.010
    const val TICKS_1024_MIN_RATIO = 1.014
    const val TICKS_1024_MAX_RATIO = 1.038

    /** Production tumbling window duration for persisted R-R unit ratio evidence (#96). */
    const val REPORT_WINDOW_MS = 300_000L
    const val DEFAULT_MIN_WINDOW_MS = 20_000L
    const val DEFAULT_MIN_BEATS = 20
    const val DEFAULT_MAX_PACKET_GAP_MS = 3_500L
    const val DEFAULT_MAX_HR_RATIO_DELTA = 0.045

    private const val MIN_RAW_RR = 200
    private const val MAX_RAW_RR = 3000
    private const val MIN_PLAUSIBLE_HR = 30
    private const val MAX_PLAUSIBLE_HR = 220

    /**
     * Evaluate a chronological stream of raw 0x2A37 packets over a fully reported window.
     *
     * Packet 0 anchors the start boundary `t_0` (its R-R intervals occurred *before* `t_0`);
     * packets `1..last` supply every beat inside `(t_0, t_last]` with elapsed duration `t_last - t_0`,
     * avoiding startup boundary bias. Any consecutive gap > [maxPacketGapMs] fails closed as
     * [RrUnitVerdict.INCONCLUSIVE] with [RrUnitReason.WINDOW_HAS_GAPS].
     */
    fun verifyWindow(
        packets: List<RrPacketSample>,
        minWindowMs: Long = DEFAULT_MIN_WINDOW_MS,
        minBeats: Int = DEFAULT_MIN_BEATS,
        maxPacketGapMs: Long = DEFAULT_MAX_PACKET_GAP_MS,
        maxHrRatioDelta: Double = DEFAULT_MAX_HR_RATIO_DELTA,
    ): RrUnitCheckResult {
        if (packets.size < 2) {
            return RrUnitCheckResult(
                verdict = RrUnitVerdict.INCONCLUSIVE,
                reason = RrUnitReason.INSUFFICIENT_DURATION,
                ratio = null,
                hrImpliedRatio = null,
                beatCount = 0,
                elapsedMs = 0L,
                maxGapMs = 0L,
                detail = "need at least 2 packets to measure a window (got ${packets.size})",
            )
        }

        var maxObservedGapMs = 0L
        for (i in 1 until packets.size) {
            val dt = packets[i].rxAtMs - packets[i - 1].rxAtMs
            if (dt < 0L) {
                return RrUnitCheckResult(
                    verdict = RrUnitVerdict.INCONCLUSIVE,
                    reason = RrUnitReason.INVALID_VALUES,
                    ratio = null,
                    hrImpliedRatio = null,
                    beatCount = 0,
                    elapsedMs = 0L,
                    maxGapMs = dt,
                    detail = "non-monotonic packet timestamps at index $i (dt=${dt}ms)",
                )
            }
            if (dt > maxObservedGapMs) maxObservedGapMs = dt
            if (dt > maxPacketGapMs) {
                return RrUnitCheckResult(
                    verdict = RrUnitVerdict.INCONCLUSIVE,
                    reason = RrUnitReason.WINDOW_HAS_GAPS,
                    ratio = null,
                    hrImpliedRatio = null,
                    beatCount = packets.drop(1).sumOf { it.rrRawValues.size },
                    elapsedMs = packets.last().rxAtMs - packets.first().rxAtMs,
                    maxGapMs = maxObservedGapMs,
                    detail = "packet gap ${dt}ms exceeded max ${maxPacketGapMs}ms at index $i",
                )
            }
        }

        val elapsedMs = packets.last().rxAtMs - packets.first().rxAtMs
        val windowPackets = packets.subList(1, packets.size)
        val rawRr = ArrayList<Int>()
        val hrs = ArrayList<Int>()
        for (p in windowPackets) {
            rawRr.addAll(p.rrRawValues)
            val hr = p.hrBpm
            if (hr != null && hr in MIN_PLAUSIBLE_HR..MAX_PLAUSIBLE_HR) {
                hrs.add(hr)
            }
        }

        val base = verifyAggregate(
            rawRrValues = rawRr,
            elapsedMs = elapsedMs,
            hrSamplesBpm = hrs,
            minWindowMs = minWindowMs,
            minBeats = minBeats,
            maxHrRatioDelta = maxHrRatioDelta,
            maxGapMs = maxObservedGapMs,
        )
        if (base.ratio == null || base.hrImpliedRatio == null || base.hrImpliedRatio <= 0.0) {
            return base
        }
        val stableHr = packets.first().hrBpm?.takeIf { hr -> packets.all { it.hrBpm == hr } }
        val missingAt = detectMissingBeatPacketIndex(packets, rawRr, base.hrImpliedRatio, stableHr)
        if (missingAt != null) {
            return base.copy(
                verdict = RrUnitVerdict.INCONCLUSIVE,
                reason = RrUnitReason.WINDOW_HAS_GAPS,
                missingBeatsDetected = true,
                detail = "missing beat detected at packet index $missingAt (ratio=${"%.5f".format(base.ratio)})",
            )
        }
        return base
    }

    /**
     * Unit-invariant beat-coverage continuity check across packet arrivals `1..last`.
     *
     * For each interval `(t_{i-1}, t_i]` of duration `dt`, the beats delivered in packet `i` plus
     * the immediately following beat spanning across `t_i` must cover strictly more than `dt` ms
     * (in raw units normalized by [scale]). A dropped 1 Hz packet or a single omitted beat inside
     * a smooth 60 bpm stream violates this inequality while legitimate low-HR empty packets (e.g.
     * 30-59 bpm) and multi-beat batched packets satisfy it with margin.
     * On a steady-HR run, also compare nearby packet phases. One missed word in a multi-beat
     * packet can pass the adjacent-arrival test while creating a phase jump across that packet.
     */
    private fun detectMissingBeatPacketIndex(
        packets: List<RrPacketSample>,
        allRawRr: List<Int>,
        scale: Double,
        stableHr: Int?,
    ): Int? {
        val meanRaw = allRawRr.fold(0L) { acc, v -> acc + v.toLong() }.toDouble() / allRawRr.size.toDouble()
        val nextFirstRaw = DoubleArray(packets.size)
        var upcoming = meanRaw
        for (i in packets.lastIndex downTo 1) {
            nextFirstRaw[i] = upcoming
            val rr = packets[i].rrRawValues
            if (rr.isNotEmpty()) upcoming = rr.first().toDouble()
        }
        val cumulativeRaw = if (stableHr != null) LongArray(packets.size) else null
        for (i in 1 until packets.size) {
            val dt = packets[i].rxAtMs - packets[i - 1].rxAtMs
            val sumPacketRaw = packets[i].rrRawValues.fold(0L) { acc, v -> acc + v.toLong() }
            if (cumulativeRaw != null && stableHr != null) {
                cumulativeRaw[i] = cumulativeRaw[i - 1] + sumPacketRaw
                for (j in maxOf(0, i - 8) until i - 1) {
                    val spanMs = packets[i].rxAtMs - packets[j].rxAtMs
                    val phaseAdvanceMs = spanMs - (cumulativeRaw[i] - cumulativeRaw[j]) / scale
                    // Allow delivery jitter and the error from display HR rounded to a whole bpm.
                    val phaseSlackMs = 100.0 + spanMs * (0.5 / stableHr)
                    if (phaseAdvanceMs > nextFirstRaw[i] / scale + phaseSlackMs) return i
                }
            }
            if (dt <= 0L) continue
            val maxCoveredMs = (sumPacketRaw + nextFirstRaw[i]) / scale
            if (maxCoveredMs <= dt.toDouble() + 1e-6) {
                return i
            }
        }
        return null
    }

    /**
     * Evaluate a pre-aligned window of raw u16 R-R values against [elapsedMs] and optional
     * instantaneous HR samples [hrSamplesBpm].
     */
    fun verifyAggregate(
        rawRrValues: List<Int>,
        elapsedMs: Long,
        hrSamplesBpm: List<Int> = emptyList(),
        minWindowMs: Long = DEFAULT_MIN_WINDOW_MS,
        minBeats: Int = DEFAULT_MIN_BEATS,
        maxHrRatioDelta: Double = DEFAULT_MAX_HR_RATIO_DELTA,
        maxGapMs: Long = 0L,
    ): RrUnitCheckResult {
        if (elapsedMs <= 0L || elapsedMs < minWindowMs) {
            return RrUnitCheckResult(
                verdict = RrUnitVerdict.INCONCLUSIVE,
                reason = RrUnitReason.INSUFFICIENT_DURATION,
                ratio = null,
                hrImpliedRatio = null,
                beatCount = rawRrValues.size,
                elapsedMs = elapsedMs,
                maxGapMs = maxGapMs,
                detail = "elapsed ${elapsedMs}ms < minWindowMs ${minWindowMs}ms",
            )
        }
        if (rawRrValues.isEmpty() || rawRrValues.size < minBeats) {
            return RrUnitCheckResult(
                verdict = RrUnitVerdict.INCONCLUSIVE,
                reason = RrUnitReason.INSUFFICIENT_BEATS,
                ratio = null,
                hrImpliedRatio = null,
                beatCount = rawRrValues.size,
                elapsedMs = elapsedMs,
                maxGapMs = maxGapMs,
                detail = "beats ${rawRrValues.size} < minBeats $minBeats",
            )
        }
        if (rawRrValues.any { it !in MIN_RAW_RR..MAX_RAW_RR }) {
            return RrUnitCheckResult(
                verdict = RrUnitVerdict.INCONCLUSIVE,
                reason = RrUnitReason.INVALID_VALUES,
                ratio = null,
                hrImpliedRatio = null,
                beatCount = rawRrValues.size,
                elapsedMs = elapsedMs,
                maxGapMs = maxGapMs,
                detail = "raw R-R contains out-of-range value outside $MIN_RAW_RR..$MAX_RAW_RR",
            )
        }

        val sumRaw = rawRrValues.fold(0L) { acc, v -> acc + v.toLong() }.toDouble()
        val durationRatio = sumRaw / elapsedMs.toDouble()
        val validHrs = hrSamplesBpm.filter { it in MIN_PLAUSIBLE_HR..MAX_PLAUSIBLE_HR }
        val hrImpliedRatio = if (validHrs.isNotEmpty()) {
            val meanRawRr = sumRaw / rawRrValues.size.toDouble()
            val meanHr = validHrs.average()
            (meanRawRr * meanHr) / 60_000.0
        } else {
            null
        }

        val candidate = when {
            durationRatio in MS_1000_MIN_RATIO..MS_1000_MAX_RATIO -> RrUnitVerdict.MS_1000
            durationRatio in TICKS_1024_MIN_RATIO..TICKS_1024_MAX_RATIO -> RrUnitVerdict.TICKS_1024
            durationRatio > MS_1000_MAX_RATIO && durationRatio < TICKS_1024_MIN_RATIO -> {
                return RrUnitCheckResult(
                    verdict = RrUnitVerdict.INCONCLUSIVE,
                    reason = RrUnitReason.RATIO_AMBIGUOUS_MIDPOINT,
                    ratio = durationRatio,
                    hrImpliedRatio = hrImpliedRatio,
                    beatCount = rawRrValues.size,
                    elapsedMs = elapsedMs,
                    maxGapMs = maxGapMs,
                    detail = "ratio=${"%.5f".format(durationRatio)} falls in ambiguous dead-zone ($MS_1000_MAX_RATIO..$TICKS_1024_MIN_RATIO)",
                )
            }
            else -> {
                return RrUnitCheckResult(
                    verdict = RrUnitVerdict.INCONCLUSIVE,
                    reason = RrUnitReason.RATIO_OUT_OF_BAND,
                    ratio = durationRatio,
                    hrImpliedRatio = hrImpliedRatio,
                    beatCount = rawRrValues.size,
                    elapsedMs = elapsedMs,
                    maxGapMs = maxGapMs,
                    detail = "ratio=${"%.5f".format(durationRatio)} outside valid bands [$MS_1000_MIN_RATIO..$TICKS_1024_MAX_RATIO]",
                )
            }
        }

        if (hrImpliedRatio != null) {
            val expectedCenter = if (candidate == RrUnitVerdict.MS_1000) EXPECTED_MS_1000_RATIO else EXPECTED_TICKS_1024_RATIO
            if (abs(hrImpliedRatio - durationRatio) > maxHrRatioDelta ||
                abs(hrImpliedRatio - expectedCenter) > maxHrRatioDelta
            ) {
                return RrUnitCheckResult(
                    verdict = RrUnitVerdict.INCONCLUSIVE,
                    reason = RrUnitReason.HR_CONSISTENCY_MISMATCH,
                    ratio = durationRatio,
                    hrImpliedRatio = hrImpliedRatio,
                    beatCount = rawRrValues.size,
                    elapsedMs = elapsedMs,
                    maxGapMs = maxGapMs,
                    detail = "durationRatio=${"%.5f".format(durationRatio)} disagrees with hrImpliedRatio=${"%.5f".format(hrImpliedRatio)}",
                )
            }
        }

        val reason = if (candidate == RrUnitVerdict.MS_1000) {
            RrUnitReason.VERIFIED_MS_1000
        } else {
            RrUnitReason.VERIFIED_TICKS_1024
        }
        return RrUnitCheckResult(
            verdict = candidate,
            reason = reason,
            ratio = durationRatio,
            hrImpliedRatio = hrImpliedRatio,
            beatCount = rawRrValues.size,
            elapsedMs = elapsedMs,
            maxGapMs = maxGapMs,
            detail = "verdict=${candidate.wireTag} ratio=${"%.5f".format(durationRatio)} beats=${rawRrValues.size} elapsed=${elapsedMs}ms",
        )
    }

    /** Convert one raw u16 R-R reading into milliseconds according to [verdict]. */
    fun convertRawToMs(rawValue: Int, verdict: RrUnitVerdict): Int = when (verdict) {
        RrUnitVerdict.MS_1000 -> rawValue
        RrUnitVerdict.TICKS_1024 -> (rawValue / 1024.0 * 1000.0).roundToInt()
        RrUnitVerdict.INCONCLUSIVE -> rawValue
    }
}

/**
 * Thread-safe tumbling-window packet collector for live links (#96).
 *
 * Accumulates monotonic-timestamped raw `0x2A37` notifications until `lastMonoMs - firstMonoMs >=
 * windowMs` (default 300 s), evaluates **once** via [RrUnitVerifier.verifyWindow], returns the
 * [RrUnitCheckResult], and restarts the next tumbling window from the closing packet.
 *
 * Arrival gaps (`> maxPacketGapMs`), backwards monotonic timestamps, and explicit [invalidate] calls
 * (malformed `0x2A37`, sensor contact loss `0x14`, or live non-replayed `WRIST_OFF`) clear the
 * active candidate window so broken or cross-boundary intervals never produce a ratio.
 */
class RrUnitWindowCollector(
    private val windowMs: Long = RrUnitVerifier.REPORT_WINDOW_MS,
    private val maxPackets: Int = 1_200,
    private val minBeats: Int = RrUnitVerifier.DEFAULT_MIN_BEATS,
    private val maxPacketGapMs: Long = RrUnitVerifier.DEFAULT_MAX_PACKET_GAP_MS,
) {
    private val lock = Any()
    private val packets = ArrayDeque<RrPacketSample>(maxPackets.coerceAtMost(512))
    private var gaps = 0
    private var lastInvalidationReason: String? = null

    /**
     * Append one raw `0x2A37` notification timestamped on the monotonic clock.
     *
     * Returns an [RrUnitCheckResult] only when a full [windowMs] tumbling window closes; otherwise
     * returns `null` (avoiding per-notify O(window) list copies and rescans).
     */
    fun addPacket(monoMs: Long, hrBpm: Int?, rrRawValues: List<Int>): RrUnitCheckResult? {
        synchronized(lock) {
            val prev = packets.lastOrNull()
            if (prev != null && (monoMs < prev.rxAtMs || monoMs - prev.rxAtMs > maxPacketGapMs)) {
                packets.clear()
                gaps += 1
            }
            val sample = RrPacketSample(rxAtMs = monoMs, hrBpm = hrBpm, rrRawValues = rrRawValues.toList())
            if (packets.size >= maxPackets) packets.removeFirst()
            packets.addLast(sample)
            val first = packets.first()
            if (packets.size >= 2 && monoMs - first.rxAtMs >= windowMs) {
                val result = RrUnitVerifier.verifyWindow(
                    packets = packets.toList(),
                    minWindowMs = windowMs,
                    minBeats = minBeats,
                    maxPacketGapMs = maxPacketGapMs,
                )
                // Tumbling restart: closing packet anchors t_0 for the next 300 s window.
                packets.clear()
                packets.addLast(sample)
                return result
            }
            return null
        }
    }

    /** Break and clear the active candidate window (malformed packet, contact loss, or live WRIST_OFF). */
    fun invalidate(reason: String) {
        synchronized(lock) {
            packets.clear()
            lastInvalidationReason = reason
        }
    }

    fun evaluate(): RrUnitCheckResult = synchronized(lock) {
        RrUnitVerifier.verifyWindow(
            packets = packets.toList(),
            minWindowMs = windowMs,
            minBeats = minBeats,
            maxPacketGapMs = maxPacketGapMs,
        )
    }

    fun gapCount(): Int = synchronized(lock) { gaps }

    fun lastInvalidationReason(): String? = synchronized(lock) { lastInvalidationReason }

    fun packetCount(): Int = synchronized(lock) { packets.size }

    fun reset() = synchronized(lock) {
        packets.clear()
        gaps = 0
        lastInvalidationReason = null
    }
}
