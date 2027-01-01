package com.noop.ui.today

import com.noop.ui.glossary.GooseDataSourceKind

// The Kotlin twin of GooseAppState's `Inputs/GooseRecords.swift` metric schema and `Provenance/SourceMergePolicy.swift`:
// the same rules in the same order, so one set of samples merges to the same days on both platforms whatever order
// the feeds arrived in.

/**
 * The statistic an HRV number is. RMSSD (the strap's beat-to-beat measure) and SDNN (Apple Health's) share a unit and
 * nothing else: neither converts to the other, so the method travels with every HRV value.
 */
enum class HrvMethod { RMSSD, SDNN }

/** The feed a measurement arrived on, declared in merge precedence order. */
enum class GooseMetricSourceKind(
    /**
     * Lower wins a day. The live strap outranks the WHOOP archive, which outranks the platform health stores (one
     * tier: a phone has only one of them), which outrank a generic file import.
     */
    val precedenceTier: Int,
    /** The quiet source label this feed prints under (`GooseSourceLabel.footerLabel`). */
    val displayKind: GooseDataSourceKind,
) {
    PRIMARY_STRAP(0, GooseDataSourceKind.PRIMARY_STRAP),
    WHOOP_ARCHIVE(1, GooseDataSourceKind.IMPORTED_HISTORY),
    APPLE_HEALTH(2, GooseDataSourceKind.HEALTH_CONNECT),
    HEALTH_CONNECT(2, GooseDataSourceKind.HEALTH_CONNECT),
    CSV_IMPORT(3, GooseDataSourceKind.IMPORTED_HISTORY),
}

/** The unit a daily metric is stored in. A value in any other unit is refused by the merge, never converted. */
enum class GooseMetricUnit { PERCENT, SCORE, MINUTES, MILLISECONDS, BEATS_PER_MINUTE, BREATHS_PER_MINUTE, DEGREES_CELSIUS }

/** The daily metrics a source can report, in the order a merged day lists them. */
enum class GooseMetricKind(val unit: GooseMetricUnit) {
    RECOVERY(GooseMetricUnit.PERCENT),
    STRAIN(GooseMetricUnit.SCORE),
    SLEEP(GooseMetricUnit.MINUTES),
    HRV(GooseMetricUnit.MILLISECONDS),
    RESTING_HR(GooseMetricUnit.BEATS_PER_MINUTE),
    SPO2(GooseMetricUnit.PERCENT),
    RESP_RATE(GooseMetricUnit.BREATHS_PER_MINUTE),
    SKIN_TEMP_DEV(GooseMetricUnit.DEGREES_CELSIUS),
}

/** Where one metric value came from and how it was measured. [method] is set for HRV and null for everything else. */
data class MetricProvenance(
    val source: GooseMetricSourceKind,
    val deviceId: String? = null,
    val unit: GooseMetricUnit,
    val method: HrvMethod? = null,
    val measuredAtEpochSec: Long,
)

/** One source's daily value for one metric. */
data class MetricSample(
    val dayIso: String,
    val metric: GooseMetricKind,
    val value: Double,
    val provenance: MetricProvenance,
)

/**
 * The value one day keeps for one metric, exactly as its source reported it.
 *
 * @property isHeadline False for every SDNN value: it is kept under its own name and is never the day's HRV, also when
 *   the day has no other.
 * @property candidateCount How many valid samples competed for this slot. The value is the winner's alone, never a
 *   sum or a mean of them.
 */
data class MergedMetric(
    val dayIso: String,
    val metric: GooseMetricKind,
    val value: Double,
    val provenance: MetricProvenance,
    val isHeadline: Boolean,
    val candidateCount: Int,
) {
    /** True when the value may enter the metric's baseline. HRV baselines are RMSSD, so no SDNN value ever qualifies. */
    val isBaselineEligible: Boolean
        get() = metric != GooseMetricKind.HRV || provenance.method == HrvMethod.RMSSD
}

enum class SourceMergeRejection { INVALID_DAY, NON_FINITE, UNIT_MISMATCH, METHOD_MISSING, METHOD_NOT_APPLICABLE }

/** A sample the merge refused, untouched, with the reason. */
data class RejectedSample(val sample: MetricSample, val reason: SourceMergeRejection)

/**
 * @property merged One entry per day, metric and HRV method, ordered by day, then [GooseMetricKind], then RMSSD
 *   before SDNN.
 */
data class SourceMergeResult(val merged: List<MergedMetric>, val rejected: List<RejectedSample>) {

    /** The value a day shows for a metric. For HRV that is an RMSSD or nothing. */
    fun headline(dayIso: String, metric: GooseMetricKind): MergedMetric? {
        var low = 0
        var high = merged.size
        while (low < high) {
            val mid = (low + high) / 2
            if (SourceMergePolicy.utf8Compare(merged[mid].dayIso, dayIso) < 0) low = mid + 1 else high = mid
        }
        while (low < merged.size && merged[low].dayIso == dayIso) {
            if (merged[low].metric == metric && merged[low].isHeadline) return merged[low]
            low += 1
        }
        return null
    }

    /** The values that may enter a metric's baseline, oldest day first. For HRV these are RMSSD only. */
    fun baselinePool(metric: GooseMetricKind): List<MergedMetric> = merged.filter { it.metric == metric && it.isBaselineEligible }

    /** The SDNN values, held apart, with their provenance intact. */
    val isolated: List<MergedMetric>
        get() = merged.filter { !it.isHeadline }
}

/**
 * Per day and per metric, one source wins and the rest are dropped: the live strap, then the WHOOP archive, then
 * Apple Health or Health Connect, then a file import. Nothing is averaged, summed or converted, so two feeds reporting
 * the same day never count twice. RMSSD and SDNN are separate slots: an SDNN value never competes with, replaces or
 * joins an RMSSD one, and does not stand in for one that is missing (the owner, 24 Dec 2026).
 */
object SourceMergePolicy {

    fun merge(samples: List<MetricSample>): SourceMergeResult {
        val slots = HashMap<Long, Slot>()
        val rejected = ArrayList<RejectedSample>()
        for (sample in samples) {
            val day = dayNumber(sample.dayIso)
            if (day == null) {
                rejected += RejectedSample(sample, SourceMergeRejection.INVALID_DAY)
                continue
            }
            val reason = refusal(sample)
            if (reason != null) {
                rejected += RejectedSample(sample, reason)
                continue
            }
            val key = (day * METRIC_COUNT + sample.metric.ordinal) * METHOD_SLOTS + methodOrdinal(sample.provenance.method)
            val slot = slots[key]
            if (slot == null) {
                slots[key] = Slot(sample, 1)
            } else {
                slot.candidateCount += 1
                if (outranks(sample, slot.winner)) slot.winner = sample
            }
        }
        val merged = slots.keys.sorted().map { key ->
            val slot = slots.getValue(key)
            MergedMetric(
                slot.winner.dayIso, slot.winner.metric, slot.winner.value, slot.winner.provenance,
                isHeadline = slot.winner.provenance.method != HrvMethod.SDNN, candidateCount = slot.candidateCount,
            )
        }
        return SourceMergeResult(merged, rejected.sortedWith(REJECTED_ORDER))
    }

    /** True when two samples would compete for one slot: the same day, the same metric and, for HRV, the same method. */
    fun compete(a: MetricSample, b: MetricSample): Boolean =
        a.dayIso == b.dayIso && a.metric == b.metric && a.provenance.method == b.provenance.method

    private class Slot(var winner: MetricSample, var candidateCount: Int)

    private val METRIC_COUNT = GooseMetricKind.entries.size
    private val METHOD_SLOTS = HrvMethod.entries.size + 1

    private fun refusal(sample: MetricSample): SourceMergeRejection? = when {
        !sample.value.isFinite() -> SourceMergeRejection.NON_FINITE
        sample.provenance.unit != sample.metric.unit -> SourceMergeRejection.UNIT_MISMATCH
        sample.metric == GooseMetricKind.HRV -> if (sample.provenance.method == null) SourceMergeRejection.METHOD_MISSING else null
        else -> if (sample.provenance.method == null) null else SourceMergeRejection.METHOD_NOT_APPLICABLE
    }

    /**
     * A total order on a slot's candidates: source tier, then the later measurement, then fixed tie-breaks down to
     * the value's bits, so the winner never depends on input order.
     */
    private fun outranks(a: MetricSample, b: MetricSample): Boolean {
        val pa = a.provenance
        val pb = b.provenance
        if (pa.source.precedenceTier != pb.source.precedenceTier) return pa.source.precedenceTier < pb.source.precedenceTier
        if (pa.measuredAtEpochSec != pb.measuredAtEpochSec) return pa.measuredAtEpochSec > pb.measuredAtEpochSec
        if (pa.source != pb.source) return pa.source.ordinal < pb.source.ordinal
        if (pa.deviceId != pb.deviceId) return optionalCompare(pa.deviceId, pb.deviceId) < 0
        return java.lang.Long.compareUnsigned(a.value.toRawBits(), b.value.toRawBits()) < 0
    }

    private val REJECTED_ORDER = Comparator<RejectedSample> { a, b ->
        val sa = a.sample
        val sb = b.sample
        val pa = sa.provenance
        val pb = sb.provenance
        when {
            a.reason != b.reason -> a.reason.ordinal.compareTo(b.reason.ordinal)
            sa.dayIso != sb.dayIso -> utf8Compare(sa.dayIso, sb.dayIso)
            sa.metric != sb.metric -> sa.metric.ordinal.compareTo(sb.metric.ordinal)
            pa.method != pb.method -> methodOrdinal(pa.method).compareTo(methodOrdinal(pb.method))
            pa.source != pb.source -> pa.source.ordinal.compareTo(pb.source.ordinal)
            pa.unit != pb.unit -> pa.unit.ordinal.compareTo(pb.unit.ordinal)
            pa.measuredAtEpochSec != pb.measuredAtEpochSec -> pa.measuredAtEpochSec.compareTo(pb.measuredAtEpochSec)
            pa.deviceId != pb.deviceId -> optionalCompare(pa.deviceId, pb.deviceId)
            else -> java.lang.Long.compareUnsigned(sa.value.toRawBits(), sb.value.toRawBits())
        }
    }

    private fun methodOrdinal(method: HrvMethod?): Int = if (method == null) 0 else method.ordinal + 1

    /** null sorts before any id; ids compare by UTF-8 bytes, which no locale or platform string order can change. */
    private fun optionalCompare(a: String?, b: String?): Int = when {
        a == null -> if (b == null) 0 else -1
        b == null -> 1
        else -> utf8Compare(a, b)
    }

    internal fun utf8Compare(a: String, b: String): Int {
        val x = a.toByteArray(Charsets.UTF_8)
        val y = b.toByteArray(Charsets.UTF_8)
        for (i in 0 until minOf(x.size, y.size)) {
            val d = (x[i].toInt() and 0xFF) - (y[i].toInt() and 0xFF)
            if (d != 0) return d
        }
        return x.size - y.size
    }

    /** `yyyy-MM-dd` of a real calendar day as the integer `yyyyMMdd`; null for anything else. */
    internal fun dayNumber(iso: String): Long? {
        val bytes = iso.toByteArray(Charsets.UTF_8)
        if (bytes.size != 10 || bytes[4] != DASH || bytes[7] != DASH) return null
        val fields = IntArray(3)
        var field = 0
        for (index in bytes.indices) {
            if (index == 4 || index == 7) {
                field += 1
                continue
            }
            val digit = bytes[index] - ZERO
            if (digit < 0 || digit > 9) return null
            fields[field] = fields[field] * 10 + digit
        }
        val (year, month, day) = fields
        if (month !in 1..12 || day < 1) return null
        val leap = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)
        val length = if (month == 2) (if (leap) 29 else 28) else if (month == 4 || month == 6 || month == 9 || month == 11) 30 else 31
        if (day > length) return null
        return year * 10_000L + month * 100 + day
    }

    private val DASH = '-'.code.toByte()
    private val ZERO = '0'.code.toByte()
}
