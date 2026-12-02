package com.noop.analytics

import com.noop.data.EventRow
import com.noop.data.GravitySample
import com.noop.data.HrSample
import com.noop.data.RrInterval
import com.noop.data.V18AuxRow

internal enum class OpticalContact { ABSENT, PRESENT, UNKNOWN }

internal val V18AuxRow.contact: OpticalContact
    get() = when {
        opticalBaselineA == 0L && opticalBaselineB == 0L -> OpticalContact.ABSENT
        opticalBaselineA != null && opticalBaselineA > 0 && opticalBaselineB != null && opticalBaselineB > 0 -> OpticalContact.PRESENT
        else -> OpticalContact.UNKNOWN
    }

class SleepEvidence(aux: List<V18AuxRow> = emptyList()) {
    private val auxSeconds = HashSet<Long>()
    private val noContact = HashSet<Long>()
    private val badFlag = HashSet<Long>()
    private val badCount = HashSet<Long>()
    internal val rejectedHR: Set<Long>
    internal val rejectedRR: Set<Long>

    init {
        for (row in aux) {
            auxSeconds.add(row.ts)
            if (row.contact == OpticalContact.ABSENT) noContact.add(row.ts)
            if (row.hrQualityFlags?.and(128L) == 0L) badFlag.add(row.ts)
            if (row.rrCount?.let { it !in 0L..4L } == true) badCount.add(row.ts)
        }
        rejectedHR = noContact + badFlag
        rejectedRR = rejectedHR + badCount
    }

    internal fun admitHR(hr: List<HrSample>) = if (rejectedHR.isEmpty()) hr else hr.filterNot { it.ts in rejectedHR }
    internal fun offWristIntervals(events: List<EventRow>, windowEnd: Long, hr: List<HrSample>) =
        AnalyticsEngine.offWristIntervals(events, windowEnd, admitHR(hr))

    internal fun rejectedRRSeconds(quality: Boolean, contact: Boolean): Set<Long> = buildSet {
        addAll(badCount)
        if (quality) addAll(badFlag)
        if (contact) addAll(noContact)
    }

    internal fun admitRR(rr: List<RrInterval>) = if (rejectedRR.isEmpty()) rr else rr.filterNot { it.ts in rejectedRR }

    internal fun mask(start: Long, end: Long, hr: List<HrSample>, gravity: List<GravitySample>,
                      rr: List<RrInterval>, wristOff: List<Pair<Long, Long>>): BooleanArray {
        val n = ((end - start + 29) / 30).toInt()
        val heart = BooleanArray(n)
        val motion = BooleanArray(n)
        val off = BooleanArray(n)
        val hasAux = BooleanArray(n)
        val absent = IntArray(n)
        val flag = BooleanArray(n)
        val count = BooleanArray(n)
        val beatTime = IntArray(n)
        fun index(t: Long) = ((t - start) / 30).toInt()
        for (h in hr) if (h.ts in start until end && h.bpm in 25..240) heart[index(h.ts)] = true
        for (g in gravity) if (g.ts in start until end && g.x.isFinite() && g.y.isFinite() && g.z.isFinite() &&
            (g.x != 0.0 || g.y != 0.0 || g.z != 0.0)) motion[index(g.ts)] = true
        for (t in noContact) if (t in start until end) absent[index(t)]++
        fun missing(i: Int) = !heart[i] && !motion[i]
        for (t in badFlag) if (t in start until end) flag[index(t)] = missing(index(t))
        for (t in badCount) if (t in start until end) count[index(t)] = missing(index(t))
        for (t in auxSeconds) if (t in start until end) hasAux[index(t)] = true
        for ((s, e) in wristOff) {
            val lo = maxOf(start, s)
            val hi = minOf(end, e)
            if (lo < hi) for (i in index(lo)..index(hi - 1)) off[i] = true
        }
        for (b in rr) if (b.ts in start until end && b.rrMs in 300..2000 && hasAux[index(b.ts)]) {
            beatTime[index(b.ts)] += b.rrMs
        }
        val duration = List(n) { minOf(30L, end - start - it * 30L).toInt() }
        val holes = BooleanArray(n) { absent[it] > 0 && missing(it) }
        var i = 0
        while (i < n) {
            if (!missing(i)) { i++; continue }
            val first = i
            while (i < n && missing(i)) i++
            if (i - first >= SleepProvenanceConstants.UNSCORED_MIN_EPOCHS || i - first == n) holes.fill(true, first, i)
        }
        val kinds = SleepEpochConfidence.classify(posterior = null, hrPresent = heart.asList(),
            gravityPresent = motion.asList(), offWrist = off.asList(), onWristBad = List(n) { absent[it] == duration[it] },
            hrFlagBad = flag.asList(), rrCountBad = count.asList(), rrBeatTimeMs = beatTime.asList(),
            epochDurationS = duration, explicitUnscored = holes.asList()).kinds
        return BooleanArray(n) { kinds[it].isExcluded || kinds[it] == SleepEpochKind.UNSCORED }
    }
}
