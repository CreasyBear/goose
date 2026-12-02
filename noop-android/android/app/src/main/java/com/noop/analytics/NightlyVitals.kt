package com.noop.analytics

import com.noop.data.HrSample
import com.noop.data.RrInterval
import com.noop.data.SleepStateSampleEntity
import com.noop.data.V18AuxRow
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/*
 * NightlyVitals.kt — Hardware-gated nightly HRV (Lipponen–Tarvainen) and named decimal RHR
 * (low-5-min & low-30-min) shadow evaluation engine (#66, W5.2).
 *
 * Faithful Kotlin twin of `StrandAnalytics/NightlyVitals.swift`. Pure, stateless, zero I/O,
 * zero migrations. Not wired into `IntelligenceEngine.kt` in W5.2 (shadow keys are SwiftCore-only
 * while shipped scored values remain identical on both planes).
 */
object NightlyVitals {

    // ── Reason & Cause ───────────────────────────────────────────────────────

    /** Deterministic abstention / acceptance code. Raw values match Swift `NightlyVitals.Reason`. */
    enum class Reason(val rawValue: Int) {
        OK(0),
        NO_SESSION(1),
        NO_RR(2),
        OVER_COUNT(3),
        HARDWARE_GATED(4),
        ARTEFACT_CAP(5),
        TOO_FEW_CLEAN_BEATS(6),
        UNDER_COVERAGE(7),
        TOO_FEW_WINDOWS(8),
        AMBIGUOUS_ORDER(9);

        companion object {
            fun fromRaw(raw: Int): Reason = entries.first { it.rawValue == raw }
        }
    }

    /** Bitmask constants matching Swift `NightlyVitals.Cause`. */
    object Cause {
        const val NONE: Int = 0
        const val HR_QUALITY_BIT7_CLEAR: Int = 1 shl 0
        const val WRIST_OFF_EVENT: Int = 1 shl 1
        const val OPTICAL_MARKER_128: Int = 1 shl 2
        const val NOT_ON_WRIST: Int = 1 shl 3
        const val OPTICAL_INCONSISTENT: Int = 1 shl 4

        const val DEFAULT_LT_V1_GATES: Int = HR_QUALITY_BIT7_CLEAR or WRIST_OFF_EVENT
        const val STRICT_GATES: Int =
            HR_QUALITY_BIT7_CLEAR or WRIST_OFF_EVENT or OPTICAL_MARKER_128 or NOT_ON_WRIST or OPTICAL_INCONSISTENT
    }

    /** Lightweight sleep-state input carrying `@81` rawByte for [HardwareQuality.mask]. */
    data class SleepStateInput(
        val ts: Long,
        val state: Int = 0,
        val rawByte: Int? = null,
    )

    // ── Rule ─────────────────────────────────────────────────────────────────

    data class Rule(
        val id: String = "lt-v1",
        val version: Int = 1,
        val rrScale: Double = 1.0,
        val windowSec: Int = 300,
        val minCleanBeats: Int = 100,
        val minLegalPairs: Int = 80,
        val minNormalSumMs: Double = 240_000.0,
        val maxWindowArtefactNum: Int = 1,
        val maxWindowArtefactDen: Int = 10,
        val maxNightArtefactNum: Int = 1,
        val maxNightArtefactDen: Int = 10,
        val minValidWindows: Int = 3,
        val requireHalfFullBins: Boolean = true,
        val maxOverCountRatio: Double = 1.10,
        val hrRrMaxDisagreementBpm: Double? = 5.0,
        val maxRecordHrRrRelMismatch: Double? = 0.20,
        val gates: Int = Cause.DEFAULT_LT_V1_GATES,
        val rhrMinBinSamples: Int = 240,
        val rhrLongWindowBins: Int = 6,
        val hrMinBpm: Int = 30,
        val hrMaxBpm: Int = 200,
        val rejectRaw500Fill: Boolean = true,
        val dropOnly: Boolean = false,
    ) {
        companion object {
            val LT_V1 = Rule()
            val LT_V1_STRICT = Rule(id = "lt-v1-strict", version = 1, gates = Cause.STRICT_GATES)
            val MALIK_V1 = Rule(
                id = "malik-v1",
                version = 0,
                minCleanBeats = HrvAnalyzer.MIN_BEATS,
                minLegalPairs = 1,
                minNormalSumMs = 0.0,
                maxWindowArtefactNum = 1,
                maxWindowArtefactDen = 1,
                maxNightArtefactNum = 1,
                maxNightArtefactDen = 1,
                minValidWindows = 1,
                requireHalfFullBins = false,
                hrRrMaxDisagreementBpm = null,
                maxRecordHrRrRelMismatch = null,
                gates = Cause.NONE,
                rhrMinBinSamples = SleepStager.rhrMinBinSamples,
            )
        }
    }

    // ── Hardware Quality Mask ────────────────────────────────────────────────

    data class MaskSpan(
        val start: Long,
        val end: Long,
        val causes: Int,
    )

    data class Mask(
        val spans: List<MaskSpan>,
        val evidenceSeconds: Int,
        val totalSeconds: Int,
        val bit7ClearSeconds: Int = 0,
        val wristOffSeconds: Int = 0,
        val opticalMarker128Seconds: Int = 0,
        val opticalInconsistentSeconds: Int = 0,
        val notOnWristSeconds: Int = 0,
        private val unmaskedEvidenceSeconds: List<Long> = emptyList(),
    ) {
        fun causesAt(ts: Long): Int {
            var lo = 0
            var hi = spans.size - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val span = spans[mid]
                when {
                    ts < span.start -> hi = mid - 1
                    ts >= span.end -> lo = mid + 1
                    else -> return span.causes
                }
            }
            return Cause.NONE
        }

        fun evidenceSecondsIn(start: Long, end: Long): Int {
            var count = gatedSeconds(start, end, Cause.WRIST_OFF_EVENT)
            for (ts in unmaskedEvidenceSeconds) {
                if (ts >= end) break
                if (ts >= start) count++
            }
            return count
        }

        fun gatedSeconds(winStart: Long, winEnd: Long, gates: Int): Int {
            if (winEnd <= winStart || gates == Cause.NONE) return 0
            var total = 0L
            var loIndex = 0
            var hiIndex = spans.size
            while (loIndex < hiIndex) {
                val mid = loIndex + (hiIndex - loIndex) / 2
                if (spans[mid].end <= winStart) loIndex = mid + 1 else hiIndex = mid
            }
            for (idx in loIndex until spans.size) {
                val span = spans[idx]
                if (span.start >= winEnd) break
                if ((span.causes and gates) != 0) {
                    val lo = max(span.start, winStart)
                    val hi = min(span.end, winEnd)
                    if (hi > lo) total += (hi - lo)
                }
            }
            return total.toInt()
        }

        companion object {
            val EMPTY = Mask(emptyList(), 0, 0)
        }
    }

    object HardwareQuality {

        fun maskFromEntities(
            aux: List<V18AuxRow>,
            sleepState: List<SleepStateSampleEntity>,
            wristOff: List<Pair<Long, Long>>,
            start: Long,
            end: Long,
        ): Mask = mask(
            aux = aux,
            sleepState = sleepState.map { SleepStateInput(it.ts, it.state, it.rawByte) },
            wristOff = wristOff,
            start = start,
            end = end,
        )

        fun mask(
            aux: List<V18AuxRow>,
            sleepState: List<SleepStateInput>,
            wristOff: List<Pair<Long, Long>>,
            start: Long,
            end: Long,
        ): Mask {
            val totalSecondsLong = max(0L, end - start)
            if (totalSecondsLong == 0L) return Mask.EMPTY
            val totalSeconds = totalSecondsLong.toInt()

            val causeBySec = HashMap<Long, Int>()
            val evidenceSecs = HashSet<Long>()

            for (row in aux) {
                if (row.ts < start || row.ts >= end) continue
                var hasEv = false
                var c = Cause.NONE
                val flags = row.hrQualityFlags
                if (flags != null) {
                    hasEv = true
                    if ((flags and 0x80L) == 0L) {
                        c = c or Cause.HR_QUALITY_BIT7_CLEAR
                    }
                }
                if (row.opticalAmpA != null && row.opticalAmpB != null) {
                    hasEv = true
                    val a128 = row.opticalAmpA == 128L
                    val b128 = row.opticalAmpB == 128L
                    if (a128 && b128) {
                        c = c or Cause.OPTICAL_MARKER_128
                    } else if (a128 || b128) {
                        c = c or Cause.OPTICAL_INCONSISTENT
                    }
                }
                if (row.contact != OpticalContact.UNKNOWN) hasEv = true
                if (row.contact == OpticalContact.ABSENT) c = c or Cause.NOT_ON_WRIST
                if (hasEv) evidenceSecs.add(row.ts)
                if (c != Cause.NONE) causeBySec[row.ts] = (causeBySec[row.ts] ?: 0) or c
            }

            val clippedOff = ArrayList<Pair<Long, Long>>()
            for ((s, e) in wristOff) {
                val lo = max(start, s)
                val hi = min(end, e)
                if (hi > lo) clippedOff.add(lo to hi)
            }
            clippedOff.sortWith(compareBy<Pair<Long, Long>> { it.first }.thenBy { it.second })
            val mergedOff = ArrayList<Pair<Long, Long>>()
            for (iv in clippedOff) {
                if (mergedOff.isNotEmpty() && iv.first <= mergedOff.last().second) {
                    val last = mergedOff.last()
                    mergedOff[mergedOff.lastIndex] = last.first to max(last.second, iv.second)
                } else {
                    mergedOff.add(iv)
                }
            }

            val wristOffSecs = mergedOff.sumOf { (lo, hi) -> hi - lo }
            var offIndex = 0
            val pointEvidence = evidenceSecs.sorted().filter { ts ->
                while (offIndex < mergedOff.size && mergedOff[offIndex].second <= ts) offIndex++
                offIndex == mergedOff.size || ts < mergedOff[offIndex].first
            }

            data class SweepEvent(val pos: Long, val add: Int, val remove: Int)
            val events = ArrayList<SweepEvent>(causeBySec.size * 2 + mergedOff.size * 2)
            for ((ts, c) in causeBySec) {
                events.add(SweepEvent(ts, c, 0))
                events.add(SweepEvent(ts + 1L, 0, c))
            }
            for ((lo, hi) in mergedOff) {
                events.add(SweepEvent(lo, Cause.WRIST_OFF_EVENT, 0))
                events.add(SweepEvent(hi, 0, Cause.WRIST_OFF_EVENT))
            }
            events.sortBy { it.pos }

            val spans = ArrayList<MaskSpan>()
            var bit7Count = 0L
            var opt128Count = 0L
            var optIncCount = 0L
            var notOnWristCount = 0L

            val activeCounts = IntArray(5)
            fun activeCause(): Int {
                var c = 0
                for (b in 0 until 5) {
                    if (activeCounts[b] > 0) c = c or (1 shl b)
                }
                return c
            }

            var i = 0
            var prevPos: Long? = null
            while (i < events.size) {
                val pos = events[i].pos
                val prev = prevPos
                if (prev != null && pos > prev) {
                    val cur = activeCause()
                    if (cur != Cause.NONE) {
                        val dur = pos - prev
                        if ((cur and Cause.HR_QUALITY_BIT7_CLEAR) != 0) bit7Count += dur
                        if ((cur and Cause.OPTICAL_MARKER_128) != 0) opt128Count += dur
                        if ((cur and Cause.OPTICAL_INCONSISTENT) != 0) optIncCount += dur
                        if ((cur and Cause.NOT_ON_WRIST) != 0) notOnWristCount += dur
                        if (spans.isNotEmpty() && spans.last().end == prev && spans.last().causes == cur) {
                            val last = spans.last()
                            spans[spans.lastIndex] = MaskSpan(last.start, pos, cur)
                        } else {
                            spans.add(MaskSpan(prev, pos, cur))
                        }
                    }
                }
                while (i < events.size && events[i].pos == pos) {
                    val ev = events[i]
                    for (b in 0 until 5) {
                        val bit = 1 shl b
                        if ((ev.add and bit) != 0) activeCounts[b] += 1
                        if ((ev.remove and bit) != 0) activeCounts[b] -= 1
                    }
                    i += 1
                }
                prevPos = pos
            }

            return Mask(
                spans = spans,
                evidenceSeconds = pointEvidence.size + wristOffSecs.toInt(),
                totalSeconds = totalSeconds,
                bit7ClearSeconds = bit7Count.toInt(),
                wristOffSeconds = wristOffSecs.toInt(),
                opticalMarker128Seconds = opt128Count.toInt(),
                opticalInconsistentSeconds = optIncCount.toInt(),
                notOnWristSeconds = notOnWristCount.toInt(),
                unmaskedEvidenceSeconds = pointEvidence,
            )
        }

        fun isRawFillBeat(rrMs: Int, srcChannel: Int?, sameSecondHrBpm: Int?): Boolean {
            if (srcChannel != 5 && srcChannel != 7) return false
            if (rrMs != 500) return false
            if (sameSecondHrBpm == null || sameSecondHrBpm <= 0 || sameSecondHrBpm >= 100) return false
            return true
        }
    }

    // ── Audit & Outcome ──────────────────────────────────────────────────────

    data class Audit(
        val ruleId: String,
        val ruleVersion: Int,
        val rrScale: Double,
        val beatsIn: Int,
        val beatsUsed: Int,
        val affectedOriginals: Int,
        val artefactFraction: Double,
        val nEctopic: Int,
        val nMissed: Int,
        val nExtra: Int,
        val nLongShort: Int,
        val nRangeRejected: Int,
        val nHardwareGated: Int,
        val nHrRrMismatch: Int,
        val nFillRejected: Int,
        val windowsValid: Int,
        val windowsTotal: Int,
        val gatedSeconds: Int,
        val maskCoverage: Double,
        val bit7ClearSeconds: Int,
        val wristOffSeconds: Int,
        val opticalMarker128Seconds: Int,
        val opticalInconsistentSeconds: Int,
        val notOnWristSeconds: Int,
        val jitterR1: Double?,
        val rrHrRatio: Double?,
        val beatsByTransport: Map<Int, Int>,
    )

    data class Outcome(
        val hrvMs: Double?,
        val hrvReason: Reason,
        val rhrLow5: Double?,
        val rhrLow30: Double?,
        val rhrReason: Reason,
        val audit: Audit,
    )

    // ── Canonical Session & Ordering Helpers ─────────────────────────────────

    fun primarySession(sessions: List<DetectedSleep>): DetectedSleep? {
        if (sessions.isEmpty()) return null
        val motion = sessions.filter { !it.hrOnly }
        val pool = if (motion.isEmpty()) sessions else motion
        return pool.minWith(
            compareByDescending<DetectedSleep> { it.end - it.start }.thenBy { it.start }
        )
    }

    fun primaryNightFragments(
        sessions: List<DetectedSleep>,
        mainNightBlocks: List<SleepStageTotals.NightBlock>? = null,
        tzOffsetSec: Long = 0L,
    ): List<Pair<Long, Long>> {
        if (mainNightBlocks != null) {
            return mainNightBlocks.sortedBy { it.start }.map { it.start to it.end }
        }
        val motion = sessions.filter { !it.hrOnly }
        val pool = if (motion.isEmpty()) sessions else motion
        if (pool.isEmpty()) return emptyList()
        val blocks = pool.map { SleepStageTotals.NightBlock(it.start, it.end) }
        val indices = SleepStageTotals.mainNightGroupIndices(blocks, tzOffsetSec)
        if (indices != null) {
            return indices.map { pool[it].start to pool[it].end }.sortedBy { it.first }
        }
        val primary = primarySession(pool) ?: return emptyList()
        return listOf(primary.start to primary.end)
    }

    data class SortedRR(val sorted: List<RrInterval>, val ambiguous: Boolean)

    fun canonicalSortRR(rows: List<RrInterval>): SortedRR {
        if (rows.size <= 1) return SortedRR(rows, false)
        data class Indexed(val orig: Int, val row: RrInterval)
        val indexed = rows.mapIndexed { idx, row -> Indexed(idx, row) }.sortedWith { a, b ->
            val cmpTs = a.row.ts.compareTo(b.row.ts)
            if (cmpTs != 0) cmpTs
            else {
                val oa = a.row.ord ?: Int.MIN_VALUE
                val ob = b.row.ord ?: Int.MIN_VALUE
                if (oa != ob) oa.compareTo(ob)
                else a.orig.compareTo(b.orig)
            }
        }
        var ambiguous = false
        for (i in 1 until indexed.size) {
            val prev = indexed[i - 1].row
            val cur = indexed[i].row
            if (prev.ts == cur.ts && (prev.ord == null || cur.ord == null || prev.ord == cur.ord)) {
                ambiguous = true
                break
            }
        }
        return SortedRR(indexed.map { it.row }, ambiguous)
    }

    // ── Main Evaluation Entry Point ──────────────────────────────────────────

    fun evaluate(
        sessions: List<DetectedSleep>,
        mainNightBlocks: List<SleepStageTotals.NightBlock>? = null,
        rr: List<RrInterval>,
        hr: List<HrSample>,
        mask: Mask = Mask.EMPTY,
        rule: Rule = Rule.LT_V1,
        tzOffsetSec: Long = 0L,
        evidence: SleepEvidence = SleepEvidence(),
    ): Outcome {
        if (rule.id == Rule.MALIK_V1.id) {
            return evaluateLegacyMalik(sessions, rr, hr, mask, rule)
        }

        val primary = primarySession(sessions)
        val fragments = primaryNightFragments(sessions, mainNightBlocks, tzOffsetSec)

        val hrBySec = indexEligibleHRBySecond(hr, mask, rule)
        val rhrEval = evaluateRHR(primary, hr, hrBySec, mask, rule)

        if (fragments.isEmpty()) {
            return Outcome(
                hrvMs = null, hrvReason = Reason.NO_SESSION,
                rhrLow5 = rhrEval.low5, rhrLow30 = rhrEval.low30, rhrReason = rhrEval.reason,
                audit = emptyAudit(rule, Mask.EMPTY),
            )
        }

        val windowSec = max(1, rule.windowSec).toLong()

        var totalFullBins = 0
        val validBinRmssds = ArrayList<Double>()
        var totalN = 0
        var totalA = 0
        var totalBeatsUsed = 0
        var totalEctopic = 0
        var totalMissed = 0
        var totalExtra = 0
        var totalLongShort = 0
        var totalRangeRejected = 0
        val badFrames = evidence.rejectedRRSeconds(quality = (rule.gates and Cause.HR_QUALITY_BIT7_CLEAR) != 0,
            contact = (rule.gates and Cause.NOT_ON_WRIST) != 0)
        var totalHwGated = 0
        var totalHrRrMismatch = 0
        var totalFillRejected = 0
        var totalGatedSeconds = 0
        var totalFragSeconds = 0L
        var totalEvidenceSeconds = 0
        var anyOverCount = false
        var anyAmbiguousOrder = false
        var anyBinFailedCleanGate = false
        val beatsByTransport = LinkedHashMap<Int, Int>()

        val jitterXs = ArrayList<Double>()
        val jitterYs = ArrayList<Double>()
        var ratioHrPeriodSum = 0.0
        var ratioRrSum = 0.0
        var ratioCount = 0
        val quarantined = rr.asSequence().filter { it.tsSuspect == 1 }.map { it.ts }.sorted().toList()

        for ((fragStart, fragEnd) in fragments) {
            if (fragEnd <= fragStart) continue
            totalFragSeconds += fragEnd - fragStart
            totalEvidenceSeconds += mask.evidenceSecondsIn(fragStart, fragEnd)
            val numBinsLong = (fragEnd - fragStart) / windowSec
            if (numBinsLong <= 0L) continue
            val numBins = numBinsLong.toInt()
            val gridEnd = fragStart + numBinsLong * windowSec
            totalFullBins += numBins
            totalGatedSeconds += mask.gatedSeconds(fragStart, gridEnd, rule.gates)

            val rawFragRR = rr.filter { it.tsSuspect != 1 && it.ts >= fragStart && it.ts < gridEnd }
            var quarantineIndex = 0
            if (rawFragRR.isEmpty()) continue

            val sortedRes = canonicalSortRR(rawFragRR)
            val fragRR = sortedRes.sorted
            if (sortedRes.ambiguous) anyAmbiguousOrder = true

            val mCount = fragRR.size
            val scaledMs = DoubleArray(mCount)
            val beatBin = IntArray(mCount)
            val binN = IntArray(numBins)
            val binA = IntArray(numBins)
            val binPlausibleSum = DoubleArray(numBins)
            val binPlausibleMinTs = LongArray(numBins) { Long.MAX_VALUE }
            val binPlausibleMaxTs = LongArray(numBins) { Long.MIN_VALUE }
            val binPlausibleCount = IntArray(numBins)

            for (i in 0 until mCount) {
                val row = fragRR[i]
                val x = row.rrMs.toDouble() * rule.rrScale
                scaledMs[i] = x
                val b = ((row.ts - fragStart) / windowSec).toInt()
                beatBin[i] = b
                binN[b] += 1
                totalN += 1
                val key = -1
                beatsByTransport[key] = (beatsByTransport[key] ?: 0) + 1
                if (HrvArtefacts.isGrossValid(x)) {
                    binPlausibleSum[b] += x
                    binPlausibleCount[b] += 1
                    binPlausibleMinTs[b] = min(binPlausibleMinTs[b], row.ts)
                    binPlausibleMaxTs[b] = max(binPlausibleMaxTs[b], row.ts)
                }
            }

            val secMedianRR = HashMap<Long, Double>()
            if (rule.maxRecordHrRrRelMismatch != null) {
                val secGroups = HashMap<Long, MutableList<Double>>()
                for (i in 0 until mCount) {
                    val row = fragRR[i]
                    val hrBpm = hrBySec[row.ts]
                    if (rule.rejectRaw500Fill && HardwareQuality.isRawFillBeat(row.rrMs, row.srcChannel, hrBpm)) {
                        continue
                    }
                    val x = scaledMs[i]
                    if (HrvArtefacts.isGrossValid(x)) {
                        secGroups.getOrPut(row.ts) { ArrayList() }.add(x)
                    }
                }
                for ((t, vals) in secGroups) {
                    secMedianRR[t] = HrvArtefacts.exactMedian(vals)
                }
            }

            val admitted = BooleanArray(mCount) { true }
            for (i in 0 until mCount) {
                val row = fragRR[i]
                val b = beatBin[i]
                if (row.ts in badFrames || (mask.causesAt(row.ts) and rule.gates) != 0) {
                    admitted[i] = false
                    totalHwGated += 1
                    binA[b] += 1
                    continue
                }
                val hrBpm = hrBySec[row.ts]
                if (rule.rejectRaw500Fill && HardwareQuality.isRawFillBeat(row.rrMs, row.srcChannel, hrBpm)) {
                    admitted[i] = false
                    totalFillRejected += 1
                    binA[b] += 1
                    continue
                }
                val maxRel = rule.maxRecordHrRrRelMismatch
                if (maxRel != null && hrBpm != null) {
                    val medRR = secMedianRR[row.ts]
                    if (medRR != null) {
                        val expectedPeriod = 60_000.0 / hrBpm.toDouble()
                        val relErr = abs(expectedPeriod - medRR) / expectedPeriod
                        if (relErr > maxRel) {
                            admitted[i] = false
                            totalHrRrMismatch += 1
                            binA[b] += 1
                            continue
                        }
                    }
                }
            }

            val binOverCount = BooleanArray(numBins)
            for (b in 0 until numBins) {
                if (binPlausibleCount[b] > 0) {
                    val spanMs = 1000.0 * (binPlausibleMaxTs[b] - binPlausibleMinTs[b] + 1L).toDouble()
                    if (spanMs > 0.0 && (binPlausibleSum[b] / spanMs) > rule.maxOverCountRatio) {
                        binOverCount[b] = true
                        anyOverCount = true
                    }
                }
            }

            val binNN = Array(numBins) { ArrayList<Double>() }
            val binContig = Array(numBins) { ArrayList<Boolean>() }
            val binObservedCount = IntArray(numBins)
            val binObservedSumMs = DoubleArray(numBins)
            val binLegalPairs = IntArray(numBins)

            var i = 0
            while (i < mCount) {
                if (!admitted[i]) {
                    i += 1
                    continue
                }
                val runOrigIndices = ArrayList<Int>()
                val runRR = ArrayList<Double>()
                runOrigIndices.add(i)
                runRR.add(scaledMs[i])
                i += 1
                while (i < mCount && admitted[i]) {
                    val prevIdx = runOrigIndices.last()
                    if (beatBin[i] != beatBin[prevIdx]) break
                    val prevTs = fragRR[prevIdx].ts
                    val curTs = fragRR[i].ts
                    while (quarantineIndex < quarantined.size && quarantined[quarantineIndex] < prevTs) {
                        quarantineIndex++
                    }
                    if (quarantineIndex < quarantined.size && quarantined[quarantineIndex] <= curTs) break
                    if (fragRR[prevIdx].srcChannel != fragRR[i].srcChannel ||
                        fragRR[prevIdx].deviceId != fragRR[i].deviceId
                    ) break
                    if (curTs - prevTs > 1 && mask.gatedSeconds(prevTs + 1, curTs, rule.gates) > 0) break
                    val curX = scaledMs[i]
                    val dtMs = 1000.0 * (curTs - prevTs).toDouble()
                    val gapLimit = max(3000.0, curX + 2000.0)
                    if (dtMs > gapLimit) break
                    runOrigIndices.add(i)
                    runRR.add(curX)
                    i += 1
                }

                if (runOrigIndices.size >= 20) {
                    var rSum = 0.0
                    var rMinTs = Long.MAX_VALUE
                    var rMaxTs = Long.MIN_VALUE
                    for (k in runOrigIndices.indices) {
                        val x = runRR[k]
                        if (HrvArtefacts.isGrossValid(x)) {
                            val t = fragRR[runOrigIndices[k]].ts
                            rSum += x
                            if (t < rMinTs) rMinTs = t
                            if (t > rMaxTs) rMaxTs = t
                        }
                    }
                    if (rMaxTs >= rMinTs) {
                        val spanMs = 1000.0 * (rMaxTs - rMinTs + 1L).toDouble()
                        if (spanMs > 0.0 && (rSum / spanMs) > rule.maxOverCountRatio) {
                            anyOverCount = true
                            for (idxInFrag in runOrigIndices) {
                                binOverCount[beatBin[idxInFrag]] = true
                            }
                        }
                    }
                }

                val cleaned = HrvArtefacts.clean(runRR, dropOnly = rule.dropOnly)
                totalEctopic += cleaned.counts.nEctopic
                totalMissed += cleaned.counts.nMissed
                totalExtra += cleaned.counts.nExtra
                totalLongShort += cleaned.counts.nLongShort
                totalRangeRejected += cleaned.counts.nRangeRejected

                for (k in runOrigIndices.indices) {
                    if (cleaned.affectedOriginals[k]) {
                        val origInFrag = runOrigIndices[k]
                        binA[beatBin[origInFrag]] += 1
                    }
                }

                val nn = cleaned.series.nn
                val contig = cleaned.series.contiguous
                val origMap = cleaned.originalIndices
                val isObs = cleaned.isObserved

                for (k in nn.indices) {
                    val origInFrag = runOrigIndices[origMap[k]]
                    val b = beatBin[origInFrag]
                    val isContigInBin = when {
                        binNN[b].isEmpty() -> false
                        k > 0 && contig[k] && beatBin[runOrigIndices[origMap[k - 1]]] == b -> true
                        else -> false
                    }
                    binNN[b].add(nn[k])
                    binContig[b].add(isContigInBin)
                    if (isContigInBin) binLegalPairs[b] += 1
                    if (isObs[k]) {
                        binObservedCount[b] += 1
                        binObservedSumMs[b] += nn[k]
                    }
                    val bpm = hrBySec[fragRR[origInFrag].ts]
                    if (isObs[k] && bpm != null) {
                        ratioHrPeriodSum += (60_000.0 / bpm.toDouble())
                        ratioRrSum += nn[k]
                        ratioCount += 1
                    }
                }
            }

            val binHrSum = LongArray(numBins)
            val binHrCount = IntArray(numBins)
            for ((t, bpm) in hrBySec) {
                if (t >= fragStart && t < gridEnd) {
                    val b = ((t - fragStart) / windowSec).toInt()
                    binHrSum[b] += bpm.toLong()
                    binHrCount[b] += 1
                }
            }

            for (b in 0 until numBins) {
                totalA += binA[b]
                if (binN[b] <= 0) continue
                if (binOverCount[b]) continue

                val capOk = binA[b].toLong() * rule.maxWindowArtefactDen.toLong() <=
                    binN[b].toLong() * rule.maxWindowArtefactNum.toLong()
                if (!capOk) continue

                if (binObservedCount[b] < rule.minCleanBeats ||
                    binLegalPairs[b] < rule.minLegalPairs ||
                    binObservedSumMs[b] < rule.minNormalSumMs
                ) {
                    anyBinFailedCleanGate = true
                    continue
                }

                val maxDiffBpm = rule.hrRrMaxDisagreementBpm
                if (maxDiffBpm != null && binHrCount[b] > 0 && binNN[b].isNotEmpty()) {
                    var sumNN = 0.0
                    for (v in binNN[b]) sumNN += v
                    val meanNN = sumNN / binNN[b].size.toDouble()
                    val meanHR = binHrSum[b].toDouble() / binHrCount[b].toDouble()
                    if (meanNN > 0.0 && abs((60_000.0 / meanNN) - meanHR) > maxDiffBpm) {
                        anyBinFailedCleanGate = true
                        continue
                    }
                }

                val rmssd = HrvAnalyzer.rmssdGapAware(binNN[b], binContig[b])
                if (rmssd != null) {
                    validBinRmssds.add(rmssd)
                    totalBeatsUsed += binNN[b].size
                    val bNN = binNN[b]
                    val bC = binContig[b]
                    if (bNN.size >= 3) {
                        for (idxDiff in 1 until bNN.size - 1) {
                            if (bC[idxDiff] && bC[idxDiff + 1]) {
                                jitterXs.add(bNN[idxDiff] - bNN[idxDiff - 1])
                                jitterYs.add(bNN[idxDiff + 1] - bNN[idxDiff])
                            }
                        }
                    }
                }
            }
        }

        val artefactFraction = if (totalN > 0) totalA.toDouble() / totalN.toDouble() else 0.0
        val maskCoverage = if (totalFragSeconds > 0) totalEvidenceSeconds.toDouble() / totalFragSeconds else 0.0
        val jitterR1 = HrvArtefacts.pearson(jitterXs, jitterYs)
        val rrHrRatio = if (ratioCount > 0 && ratioRrSum > 0.0) (ratioHrPeriodSum / ratioRrSum) else null

        val audit = Audit(
            ruleId = rule.id,
            ruleVersion = rule.version,
            rrScale = rule.rrScale,
            beatsIn = totalN,
            beatsUsed = totalBeatsUsed,
            affectedOriginals = totalA,
            artefactFraction = artefactFraction,
            nEctopic = totalEctopic,
            nMissed = totalMissed,
            nExtra = totalExtra,
            nLongShort = totalLongShort,
            nRangeRejected = totalRangeRejected,
            nHardwareGated = totalHwGated,
            nHrRrMismatch = totalHrRrMismatch,
            nFillRejected = totalFillRejected,
            windowsValid = validBinRmssds.size,
            windowsTotal = totalFullBins,
            gatedSeconds = totalGatedSeconds,
            maskCoverage = maskCoverage,
            bit7ClearSeconds = mask.bit7ClearSeconds,
            wristOffSeconds = mask.wristOffSeconds,
            opticalMarker128Seconds = mask.opticalMarker128Seconds,
            opticalInconsistentSeconds = mask.opticalInconsistentSeconds,
            notOnWristSeconds = mask.notOnWristSeconds,
            jitterR1 = jitterR1,
            rrHrRatio = rrHrRatio,
            beatsByTransport = beatsByTransport,
        )

        val hrvMs: Double?
        val hrvReason: Reason

        when {
            totalFullBins == 0 -> {
                hrvMs = null
                hrvReason = Reason.UNDER_COVERAGE
            }
            totalN == 0 -> {
                hrvMs = null
                hrvReason = Reason.NO_RR
            }
            anyAmbiguousOrder -> {
                hrvMs = null
                hrvReason = Reason.AMBIGUOUS_ORDER
            }
            anyOverCount -> {
                hrvMs = null
                hrvReason = Reason.OVER_COUNT
            }
            totalHwGated == totalN ||
                totalHwGated.toLong() * rule.maxNightArtefactDen.toLong() >
                totalN.toLong() * rule.maxNightArtefactNum.toLong() -> {
                hrvMs = null
                hrvReason = Reason.HARDWARE_GATED
            }
            totalA.toLong() * rule.maxNightArtefactDen.toLong() >
                totalN.toLong() * rule.maxNightArtefactNum.toLong() -> {
                hrvMs = null
                hrvReason = Reason.ARTEFACT_CAP
            }
            validBinRmssds.isEmpty() || validBinRmssds.size < rule.minValidWindows -> {
                hrvMs = null
                hrvReason = when {
                    validBinRmssds.isEmpty() && anyBinFailedCleanGate -> Reason.TOO_FEW_CLEAN_BEATS
                    totalFullBins < rule.minValidWindows -> Reason.UNDER_COVERAGE
                    else -> Reason.TOO_FEW_WINDOWS
                }
            }
            rule.requireHalfFullBins && (2 * validBinRmssds.size < totalFullBins) -> {
                hrvMs = null
                hrvReason = Reason.UNDER_COVERAGE
            }
            else -> {
                var sum = 0.0
                for (v in validBinRmssds) sum += v
                hrvMs = sum / validBinRmssds.size.toDouble()
                hrvReason = Reason.OK
            }
        }

        return Outcome(
            hrvMs = hrvMs,
            hrvReason = hrvReason,
            rhrLow5 = rhrEval.low5,
            rhrLow30 = rhrEval.low30,
            rhrReason = rhrEval.reason,
            audit = audit,
        )
    }

    // ── Named Decimal RHR Evaluation (rhr_low5 & rhr_low30) ──────────────────

    private data class RhrEval(val low5: Double?, val low30: Double?, val reason: Reason)

    private fun indexEligibleHRBySecond(
        hr: List<HrSample>,
        mask: Mask,
        rule: Rule,
    ): Map<Long, Int> {
        val bpmByTs = HashMap<Long, Int>()
        val conflicted = HashSet<Long>()
        for (s in hr) {
            if ((mask.causesAt(s.ts) and rule.gates) != 0) continue
            if (conflicted.contains(s.ts)) continue
            val existing = bpmByTs[s.ts]
            if (existing != null) {
                if (existing != s.bpm) {
                    bpmByTs.remove(s.ts)
                    conflicted.add(s.ts)
                }
            } else {
                bpmByTs[s.ts] = s.bpm
            }
        }
        return bpmByTs.filterValues { it in rule.hrMinBpm..rule.hrMaxBpm }
    }

    private fun evaluateRHR(
        primary: DetectedSleep?,
        hr: List<HrSample>,
        eligible: Map<Long, Int>,
        mask: Mask,
        rule: Rule,
    ): RhrEval {
        if (primary == null) return RhrEval(null, null, Reason.NO_SESSION)
        val windowSec = max(1, rule.windowSec).toLong()
        val numBinsLong = if (primary.end > primary.start) (primary.end - primary.start) / windowSec else 0L
        if (numBinsLong <= 0L) return RhrEval(null, null, Reason.UNDER_COVERAGE)
        val numBins = numBinsLong.toInt()
        val gridEnd = primary.start + numBinsLong * windowSec

        var rawInGridCount = 0
        var maskedInGridCount = 0

        for (sample in hr) {
            if (sample.ts < primary.start || sample.ts >= gridEnd) continue
            rawInGridCount++
            if ((mask.causesAt(sample.ts) and rule.gates) != 0) maskedInGridCount++
        }

        if (rawInGridCount == 0) return RhrEval(null, null, Reason.NO_RR)
        if (maskedInGridCount == rawInGridCount) return RhrEval(null, null, Reason.HARDWARE_GATED)

        val binSum = LongArray(numBins)
        val binCount = LongArray(numBins)
        val binQualifies = BooleanArray(numBins)
        for ((ts, bpm) in eligible) {
            if (ts < primary.start || ts >= gridEnd) continue
            val bin = ((ts - primary.start) / windowSec).toInt()
            binCount[bin]++
            binSum[bin] += bpm.toLong()
        }

        var best5Sum = 0L
        var best5Count = 0L
        var has5 = false

        for (b in 0 until numBins) {
            val cnt = binCount[b]
            if (cnt > 0 && cnt >= rule.rhrMinBinSamples.toLong()) {
                val s = binSum[b]
                binQualifies[b] = true
                if (!has5 || (s * best5Count < best5Sum * cnt)) {
                    best5Sum = s
                    best5Count = cnt
                    has5 = true
                }
            }
        }

        val low5: Double? = if (has5) best5Sum.toDouble() / best5Count.toDouble() else null

        val runLen = max(1, rule.rhrLongWindowBins)
        var best30Sum = 0L
        var best30Count = 0L
        var has30 = false

        if (numBins >= runLen) {
            for (startBin in 0..(numBins - runLen)) {
                var allOk = true
                var s = 0L
                var c = 0L
                for (j in startBin until startBin + runLen) {
                    if (!binQualifies[j]) {
                        allOk = false
                        break
                    }
                    s += binSum[j]
                    c += binCount[j]
                }
                if (allOk && c > 0L) {
                    if (!has30 || (s * best30Count < best30Sum * c)) {
                        best30Sum = s
                        best30Count = c
                        has30 = true
                    }
                }
            }
        }

        val low30: Double? = if (has30) best30Sum.toDouble() / best30Count.toDouble() else null
        val reason = if (has30) Reason.OK else Reason.UNDER_COVERAGE
        return RhrEval(low5, low30, reason)
    }

    // ── Legacy Malik Rule Bridge ─────────────────────────────────────────────

    private fun evaluateLegacyMalik(
        sessions: List<DetectedSleep>,
        rr: List<RrInterval>,
        hr: List<HrSample>,
        mask: Mask,
        rule: Rule,
    ): Outcome {
        val primary = primarySession(sessions)
            ?: return Outcome(null, Reason.NO_SESSION, null, null, Reason.NO_SESSION, emptyAudit(rule, mask))
        val sortedRR = canonicalSortRR(rr).sorted
        val hrv = SleepStager.sessionAvgHRV(primary.start, primary.end, sortedRR)
        val rhrInt = SleepStager.sessionRestingHR(primary.start, primary.end, hr)
        val rhrVal = rhrInt?.toDouble()
        val overCounted = SleepStager.sessionHrvOverCounted(primary.start, primary.end, sortedRR)
        val hrvReason = when {
            hrv != null -> Reason.OK
            overCounted -> Reason.OVER_COUNT
            else -> Reason.TOO_FEW_CLEAN_BEATS
        }
        val rhrReason = if (rhrVal != null) Reason.OK else Reason.NO_RR
        return Outcome(hrv, hrvReason, rhrVal, null, rhrReason, emptyAudit(rule, mask))
    }

    private fun emptyAudit(rule: Rule, mask: Mask): Audit = Audit(
        ruleId = rule.id,
        ruleVersion = rule.version,
        rrScale = rule.rrScale,
        beatsIn = 0,
        beatsUsed = 0,
        affectedOriginals = 0,
        artefactFraction = 0.0,
        nEctopic = 0,
        nMissed = 0,
        nExtra = 0,
        nLongShort = 0,
        nRangeRejected = 0,
        nHardwareGated = 0,
        nHrRrMismatch = 0,
        nFillRejected = 0,
        windowsValid = 0,
        windowsTotal = 0,
        gatedSeconds = 0,
        maskCoverage = if (mask.totalSeconds > 0) mask.evidenceSeconds.toDouble() / mask.totalSeconds.toDouble() else 0.0,
        bit7ClearSeconds = mask.bit7ClearSeconds,
        wristOffSeconds = mask.wristOffSeconds,
        opticalMarker128Seconds = mask.opticalMarker128Seconds,
        opticalInconsistentSeconds = mask.opticalInconsistentSeconds,
        notOnWristSeconds = mask.notOnWristSeconds,
        jitterR1 = null,
        rrHrRatio = null,
        beatsByTransport = emptyMap(),
    )
}
