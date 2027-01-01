package com.noop.analytics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class HrvArtefactsTest {

    // E01: Pure Task Force arithmetic, zero-diff, pNN50 strict >50, singleton/zero-pair nulls
    @Test
    fun e01ArithmeticAndZeroDiffBoundaries() {
        val nn = listOf(800.0, 850.0, 925.0, 900.0)
        val contig = listOf(false, true, true, true)
        assertEquals(sqrt(8750.0 / 3.0), HrvArtefacts.rmssdGapAware(nn, contig)!!, 1e-9)
        assertEquals(sqrt(9218.75 / 3.0), HrvArtefacts.sdnnRaw(nn)!!, 1e-9)
        assertEquals(100.0 / 3.0, HrvArtefacts.pnn50GapAware(nn, contig)!!, 1e-9)

        assertNull(HrvArtefacts.rmssdGapAware(listOf(800.0, 900.0), listOf(false, false)))
        assertNull(HrvArtefacts.pnn50GapAware(listOf(800.0, 900.0), listOf(false, false)))
        assertNull(HrvArtefacts.sdnnRaw(listOf(1000.0)))
        assertEquals(0.0, HrvArtefacts.rmssdGapAware(listOf(1000.0, 1000.0), listOf(false, true))!!, 1e-12)
    }

    // E02: Linear quantile kernel, ramp medians, flat-series floor m/100, short run (<5)
    @Test
    fun e02QuantileRampAndFlatSeriesFloor() {
        val qSample = listOf(0.0, 2.0, 4.0, 6.0)
        val q25 = HrvArtefacts.linearQuantile(qSample, 0.25)
        val q75 = HrvArtefacts.linearQuantile(qSample, 0.75)
        assertEquals(1.5, q25, 1e-12)
        assertEquals(4.5, q75, 1e-12)
        assertEquals(7.8, 5.2 * (q75 - q25) / 2.0, 1e-12)

        val ramp = (0..100).map { (800 + it).toDouble() }
        val feat = HrvArtefacts.computeFeatures(ramp)
        assertEquals(802.5, feat.m[0], 1e-12)
        assertEquals(850.0, feat.m[50], 1e-12)
        assertEquals(897.5, feat.m[100], 1e-12)
        assertEquals(8.5, feat.th1[50], 1e-12)

        val flat = List(121) { 1000.0 }
        val flatFeat = HrvArtefacts.computeFeatures(flat)
        assertEquals(10.0, flatFeat.th1[60], 1e-12)
        assertEquals(10.0, flatFeat.th2[60], 1e-12)
        val cleanedFlat = HrvArtefacts.clean(flat)
        assertEquals(0, cleanedFlat.counts.affectedOriginalCount)
        assertEquals(121, cleanedFlat.series.nn.size)

        val shortRes = HrvArtefacts.clean(listOf(1000.0, 1500.0, 1000.0, 1000.0))
        assertTrue(shortRes.classes.all { it == HrvArtefacts.BeatClass.NORMAL })
        assertEquals(listOf(1000.0, 1500.0, 1000.0, 1000.0), shortRes.series.nn)
        assertEquals(0, shortRes.counts.affectedOriginalCount)
    }

    // E03: Missed beat 2200 ms in 1100x121 -> split into [1100, 1100], elapsed conserved, A=1, RMSSD=0
    @Test
    fun e03MissedBeatSplitAndConservation() {
        val rr = MutableList(121) { 1100.0 }.also { it[55] = 2200.0 }
        val res = HrvArtefacts.clean(rr)

        assertEquals(HrvArtefacts.BeatClass.MISSED, res.classes[55])
        assertEquals(1, res.counts.nMissed)
        assertEquals(1, res.counts.affectedOriginalCount)
        assertEquals(122, res.series.nn.size)
        assertEquals(rr.sum(), res.series.nn.sum(), 1e-9)
        assertEquals(0.0, HrvArtefacts.rmssdGapAware(res.series.nn, res.series.contiguous)!!, 1e-12)
    }

    @Test
    fun splitAndMergeDoNotRequireMidpointNeighbours() {
        val normal = HrvArtefacts.BeatClass.NORMAL
        val split = HrvArtefacts.correct(listOf(250.0, 2200.0, 1000.0), listOf(normal, HrvArtefacts.BeatClass.MISSED, normal))
        assertEquals(listOf(1100.0, 1100.0, 1000.0), split.series.nn)
        assertEquals(listOf(false, true, true), split.series.contiguous)
        assertEquals(2, split.counts.affectedOriginalCount)
        val merge = HrvArtefacts.correct(listOf(250.0, 400.0, 600.0, 1000.0),
            listOf(normal, HrvArtefacts.BeatClass.EXTRA, HrvArtefacts.BeatClass.EXTRA_CONSUMED, normal))
        assertEquals(listOf(1000.0, 1000.0), merge.series.nn)
        assertEquals(listOf(2, 3), merge.originalIndices)
        assertEquals(listOf(false, true), merge.series.contiguous)
    }

    // E04: Extra beat [400, 600] -> merge to 1000, A=2, RMSSD=0; strict equality [400, 610] fails extra
    @Test
    fun e04ExtraBeatMergeAndStrictEqualityBoundary() {
        val rr = MutableList(121) { 1000.0 }.also { it[55] = 400.0; it[56] = 600.0 }
        val res = HrvArtefacts.clean(rr)

        assertEquals(HrvArtefacts.BeatClass.EXTRA, res.classes[55])
        assertEquals(HrvArtefacts.BeatClass.EXTRA_CONSUMED, res.classes[56])
        assertEquals(1, res.counts.nExtra)
        assertEquals(2, res.counts.affectedOriginalCount)
        assertEquals(120, res.series.nn.size)
        assertEquals(rr.sum(), res.series.nn.sum(), 1e-9)
        assertEquals(0.0, HrvArtefacts.rmssdGapAware(res.series.nn, res.series.contiguous)!!, 1e-12)

        val boundary = MutableList(121) { 1000.0 }.also { it[55] = 400.0; it[56] = 610.0 }
        val bRes = HrvArtefacts.clean(boundary)
        assertNotEquals(HrvArtefacts.BeatClass.EXTRA, bRes.classes[55])
        assertEquals(HrvArtefacts.BeatClass.SHORT, bRes.classes[55])
    }

    // E05: Overlapping ectopic/short footprints drop [55,56,57] vs isolated verified misalignment repairs to [1000,1000]
    @Test
    fun e05OverlappingDropVsIsolatedMidpointRepair() {
        val rr = MutableList(121) { 1000.0 }.also { it[55] = 800.0; it[56] = 1200.0 }
        val det = HrvArtefacts.clean(rr)

        assertEquals(HrvArtefacts.BeatClass.SHORT, det.classes[55])
        assertEquals(HrvArtefacts.BeatClass.ECTOPIC, det.classes[56])
        assertEquals(3, det.counts.affectedOriginalCount)
        assertEquals(118, det.series.nn.size)
        assertFalse(det.series.contiguous[55])
        assertEquals(0.0, HrvArtefacts.rmssdGapAware(det.series.nn, det.series.contiguous)!!, 1e-12)

        val isolatedClasses = MutableList(121) { HrvArtefacts.BeatClass.NORMAL }.also {
            it[55] = HrvArtefacts.BeatClass.ECTOPIC
        }
        val iso = HrvArtefacts.correct(rr, isolatedClasses)
        assertEquals(121, iso.series.nn.size)
        assertEquals(1000.0, iso.series.nn[55], 1e-12)
        assertEquals(1000.0, iso.series.nn[56], 1e-12)
        assertEquals(121_000.0, iso.series.nn.sum(), 1e-9)
        assertEquals(2, iso.counts.affectedOriginalCount)
    }

    // E06: Long 1300 / short 700 unsupported midpoint drops footprint; gross outlier breaks run
    @Test
    fun e06LongShortUnsupportedAndGrossOutlierBreak() {
        val longRR = MutableList(121) { 1000.0 }.also { it[55] = 1300.0 }
        val longRes = HrvArtefacts.clean(longRR)
        assertEquals(HrvArtefacts.BeatClass.LONG, longRes.classes[55])
        assertEquals(1, longRes.counts.nLongShort)
        assertEquals(2, longRes.counts.affectedOriginalCount)
        assertEquals(119, longRes.series.nn.size)
        assertFalse(longRes.series.contiguous[55])

        val shortRR = MutableList(121) { 1000.0 }.also { it[55] = 700.0 }
        val shortRes = HrvArtefacts.clean(shortRR)
        assertEquals(HrvArtefacts.BeatClass.SHORT, shortRes.classes[55])
        assertEquals(2, shortRes.counts.affectedOriginalCount)
        assertEquals(119, shortRes.series.nn.size)
        assertFalse(shortRes.series.contiguous[55])

        val gross = MutableList(121) { 1000.0 }.also { it[55] = 4500.0 }
        val grossRes = HrvArtefacts.clean(gross)
        assertEquals(HrvArtefacts.BeatClass.RANGE_REJECTED, grossRes.classes[55])
        assertEquals(1, grossRes.counts.nRangeRejected)
        assertEquals(120, grossRes.series.nn.size)
        assertFalse(grossRes.series.contiguous[55])
    }

    @Test
    fun monotonicityMoreArtefactsNeverLowersAffectedFraction() {
        val base = List(180) { i -> 1000.0 + if (i % 2 == 0) -2.0 else 2.0 }
        var prevA = HrvArtefacts.clean(base).counts.affectedOriginalCount
        assertEquals(0, prevA)

        val perturbed = base.toMutableList()
        for (pos in listOf(30, 60, 90, 120, 150)) {
            perturbed[pos] = 2000.0
            val curA = HrvArtefacts.clean(perturbed).counts.affectedOriginalCount
            assertTrue(curA >= prevA)
            prevA = curA
        }
        assertTrue(prevA >= 5)
    }

    @Test
    fun lag1DiffAutocorrelationOnPureAlternatingJitter() {
        val alternating = List(100) { i -> 1000.0 + if (i % 2 == 0) -10.0 else 10.0 }
        val contig = listOf(false) + List(99) { true }
        val r1 = HrvArtefacts.lag1DiffAutocorrelation(alternating, contig)!!
        assertEquals(-1.0, r1, 1e-9)
    }
}
