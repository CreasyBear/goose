package com.noop.analytics

import com.noop.data.HrSample
import com.noop.data.RrInterval
import com.noop.data.V18AuxRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class NightlyVitalsTest {

    private data class BinFixture(
        val rr: List<RrInterval>,
        val hr: List<HrSample>,
        val aux: List<V18AuxRow>,
        val ss: List<NightlyVitals.SleepStateInput>,
    )

    private fun cleanBin(
        start: Long,
        amp: Int,
        hrBpm: Int = 60,
        quarantine: Set<Int> = emptySet(),
        includeAux: Boolean = true,
    ): BinFixture {
        val rr = ArrayList<RrInterval>(300)
        val hr = ArrayList<HrSample>(300)
        val aux = ArrayList<V18AuxRow>(300)
        val ss = ArrayList<NightlyVitals.SleepStateInput>(300)
        for (s in 0 until 300) {
            val ts = start + s
            val ms = if (s % 2 == 0) 1000 - amp else 1000 + amp
            rr.add(RrInterval(deviceId = "test", ts = ts, rrMs = ms, srcChannel = 5))
            hr.add(HrSample(deviceId = "test", ts = ts, bpm = hrBpm))
            if (includeAux) {
                aux.add(
                    V18AuxRow(
                        ts = ts,
                        hrQualityFlags = if (quarantine.contains(s)) 0x0DL else 0x8DL,
                        opticalAmpA = 36L,
                        opticalAmpB = 28L,
                    )
                )
                ss.add(NightlyVitals.SleepStateInput(ts = ts, state = 2, rawByte = 0x20 or (ts.toInt() and 3)))
            }
        }
        return BinFixture(rr, hr, aux, ss)
    }

    @Test
    fun e07ReconnectGapSplitsRunsWithoutSplice() {
        val t0 = 1_700_000_000L
        val e07Rule = NightlyVitals.Rule(id = "lt-v1-e07", version = 1, minCleanBeats = 4, minLegalPairs = 2, minNormalSumMs = 0.0, minValidWindows = 1, requireHalfFullBins = false)
        val e07RR = listOf(
            RrInterval("test", t0, 800, srcChannel = 5),
            RrInterval("test", t0 + 1L, 810, srcChannel = 5),
            RrInterval("test", t0 + 91L, 1000, srcChannel = 5),
            RrInterval("test", t0 + 92L, 1010, srcChannel = 5),
        )
        val s1 = DetectedSleep(t0, t0 + 300L, 0.9, emptyList(), null, null)
        val out90 = NightlyVitals.evaluate(listOf(s1), rr = e07RR, hr = emptyList(), mask = NightlyVitals.Mask.EMPTY, rule = e07Rule)
        assertEquals(NightlyVitals.Reason.OK, out90.hrvReason)
        assertEquals(10.0, out90.hrvMs!!, 1e-6)

        val rr = ArrayList<RrInterval>()
        for (b in 0 until 3) {
            val base = t0 + b * 300L
            for (s in 0 until 150) {
                rr.add(RrInterval("test", base + s, if (s % 2 == 0) 800 else 806, srcChannel = 5))
            }
            for (s in 180 until 300) {
                rr.add(RrInterval("test", base + s, if (s % 2 == 0) 1000 else 1006, srcChannel = 5))
            }
        }
        val session = DetectedSleep(t0, t0 + 900L, 0.9, emptyList(), null, null)
        val out = NightlyVitals.evaluate(listOf(session), rr = rr, hr = emptyList(), mask = NightlyVitals.Mask.EMPTY)
        assertEquals(NightlyVitals.Reason.OK, out.hrvReason)
        assertEquals(6.0, out.hrvMs!!, 1e-6)
    }

    @Test
    fun e08HardwareMaskSwapsMissingAuxAndRaw500FillBoundary() {
        assertTrue(NightlyVitals.HardwareQuality.isRawFillBeat(500, 5, 99))
        assertTrue(NightlyVitals.HardwareQuality.isRawFillBeat(500, 7, 60))
        assertFalse(NightlyVitals.HardwareQuality.isRawFillBeat(500, 5, 100))
        assertFalse(NightlyVitals.HardwareQuality.isRawFillBeat(499, 5, 60))
        assertFalse(NightlyVitals.HardwareQuality.isRawFillBeat(501, 5, 60))
        assertFalse(NightlyVitals.HardwareQuality.isRawFillBeat(512, 5, 60))
        assertFalse(NightlyVitals.HardwareQuality.isRawFillBeat(500, 5, null))

        val t0 = 1_700_010_000L
        val rr = ArrayList<RrInterval>()
        val hr = ArrayList<HrSample>()
        val aux = ArrayList<V18AuxRow>()
        val ss = ArrayList<NightlyVitals.SleepStateInput>()
        for (b in 0 until 3) {
            val bin = cleanBin(t0 + b * 300L, amp = 2)
            rr.addAll(bin.rr); hr.addAll(bin.hr); aux.addAll(bin.aux); ss.addAll(bin.ss)
        }
        for (idx in 0 until 20) aux[idx] = V18AuxRow(t0 + idx, hrQualityFlags = 0x8DL, opticalAmpA = 128L, opticalAmpB = 128L)
        for (idx in 20 until 25) aux[idx] = V18AuxRow(t0 + idx, hrQualityFlags = 0x8DL, opticalAmpA = 128L, opticalAmpB = 28L)
        for (idx in 25 until 45) aux[idx] = aux[idx].copy(opticalBaselineA = 0, opticalBaselineB = 0)

        val mask = NightlyVitals.HardwareQuality.mask(aux, ss, emptyList(), t0, t0 + 900L)
        assertEquals(20, mask.opticalMarker128Seconds)
        assertEquals(5, mask.opticalInconsistentSeconds)
        assertEquals(20, mask.notOnWristSeconds)
        assertEquals(900, mask.evidenceSeconds)

        val session = DetectedSleep(t0, t0 + 900L, 0.9, emptyList(), null, null)
        val defOut = NightlyVitals.evaluate(listOf(session), rr = rr, hr = hr, mask = mask, rule = NightlyVitals.Rule.LT_V1)
        val strictOut = NightlyVitals.evaluate(listOf(session), rr = rr, hr = hr, mask = mask, rule = NightlyVitals.Rule.LT_V1_STRICT)

        assertEquals(NightlyVitals.Reason.OK, defOut.hrvReason)
        assertEquals(0, defOut.audit.nHardwareGated)
        assertEquals(45, strictOut.audit.nHardwareGated)
    }

    @Test
    fun e09TenPercentCapAntiLaunderingAndEqualArithmeticMean() {
        val t0 = 1_700_020_000L
        val q30 = (0 until 300 step 10).toSet()
        val q31 = q30 + 1
        val session = DetectedSleep(t0, t0 + 1200L, 0.9, emptyList(), null, null)

        fun run(qs: List<Set<Int>>): NightlyVitals.Outcome {
            val rr = ArrayList<RrInterval>()
            val hr = ArrayList<HrSample>()
            val aux = ArrayList<V18AuxRow>()
            val ss = ArrayList<NightlyVitals.SleepStateInput>()
            for (b in 0 until 4) {
                val bin = cleanBin(t0 + b * 300L, amp = 2, quarantine = qs[b])
                rr.addAll(bin.rr); hr.addAll(bin.hr); aux.addAll(bin.aux); ss.addAll(bin.ss)
            }
            val mask = NightlyVitals.HardwareQuality.mask(aux, ss, emptyList(), t0, t0 + 1200L)
            return NightlyVitals.evaluate(listOf(session), rr = rr, hr = hr, mask = mask)
        }

        val exact10 = run(listOf(q30, q30, q30, q30))
        assertEquals(NightlyVitals.Reason.OK, exact10.hrvReason)
        assertEquals(4.0, exact10.hrvMs!!, 1e-6)
        assertEquals(120, exact10.audit.affectedOriginals)

        val over10 = run(listOf(q31, q30, q30, q30))
        assertNull(over10.hrvMs)
        assertEquals(NightlyVitals.Reason.HARDWARE_GATED, over10.hrvReason)

        val oneBadThreeClean = run(listOf(q31, emptySet(), emptySet(), emptySet()))
        assertEquals(NightlyVitals.Reason.OK, oneBadThreeClean.hrvReason)
        assertEquals(3, oneBadThreeClean.audit.windowsValid)
        assertEquals(4.0, oneBadThreeClean.hrvMs!!, 1e-6)

        val rrM = ArrayList<RrInterval>()
        val hrM = ArrayList<HrSample>()
        for ((b, amp) in listOf(0 to 1, 1 to 2, 2 to 4)) {
            val bin = cleanBin(t0 + b * 300L, amp = amp, includeAux = false)
            rrM.addAll(bin.rr); hrM.addAll(bin.hr)
        }
        val s3 = DetectedSleep(t0, t0 + 900L, 0.9, emptyList(), null, null)
        val meanOut = NightlyVitals.evaluate(listOf(s3), rr = rrM, hr = hrM)
        assertEquals(NightlyVitals.Reason.OK, meanOut.hrvReason)
        assertEquals(14.0 / 3.0, meanOut.hrvMs!!, 1e-6)
    }

    @Test
    fun e10UnitScaleNeutralityAndRrHrRatio() {
        val t0 = 1_700_030_000L
        val rr = ArrayList<RrInterval>()
        val hr = ArrayList<HrSample>()
        for (b in 0 until 3) {
            val bin = cleanBin(t0 + b * 300L, amp = 2, hrBpm = 60, includeAux = false)
            rr.addAll(bin.rr); hr.addAll(bin.hr)
        }
        val s = DetectedSleep(t0, t0 + 900L, 0.9, emptyList(), null, null)
        val out1 = NightlyVitals.evaluate(listOf(s), rr = rr, hr = hr, rule = NightlyVitals.Rule.LT_V1)
        val ticksRule = NightlyVitals.Rule(id = "lt-v1-ticks", version = 1, rrScale = 1000.0 / 1024.0)
        val outTicks = NightlyVitals.evaluate(listOf(s), rr = rr, hr = hr, rule = ticksRule)

        assertEquals(4.0, out1.hrvMs!!, 1e-6)
        assertEquals(4.0 * 125.0 / 128.0, outTicks.hrvMs!!, 1e-6)
        assertEquals(1.0, out1.audit.rrHrRatio!!, 1e-6)
        assertEquals(1.024, outTicks.audit.rrHrRatio!!, 1e-6)
    }

    @Test
    fun e12NamedRhrStrictBoundariesAndRefusal() {
        val t0 = 1_700_040_000L
        fun makeHr(lastBinCount: Int): List<HrSample> {
            val hr = ArrayList<HrSample>()
            for (s in 0 until 300) hr.add(HrSample("test", t0 + s, 70))
            for (b in 1..5) {
                val base = t0 + b * 300L
                for (s in 0 until 300) hr.add(HrSample("test", base + s, if (s % 2 == 0) 55 else 56))
            }
            for (s in 0 until lastBinCount) hr.add(HrSample("test", t0 + 1800L + s, 57))
            return hr
        }
        val s7 = DetectedSleep(t0, t0 + 2100L, 0.9, emptyList(), null, null)
        val s6 = DetectedSleep(t0 + 300L, t0 + 2100L, 0.9, emptyList(), null, null)

        val full = NightlyVitals.evaluate(listOf(s7), rr = emptyList(), hr = makeHr(300))
        assertEquals(55.5, full.rhrLow5!!, 1e-9)
        assertEquals(55.75, full.rhrLow30!!, 1e-9)
        assertEquals(NightlyVitals.Reason.OK, full.rhrReason)

        val exact240 = NightlyVitals.evaluate(listOf(s6), rr = emptyList(), hr = makeHr(240))
        assertEquals(55.5, exact240.rhrLow5!!, 1e-9)
        assertEquals(96930.0 / 1740.0, exact240.rhrLow30!!, 1e-9)
        assertEquals(NightlyVitals.Reason.OK, exact240.rhrReason)

        val fail239 = NightlyVitals.evaluate(listOf(s6), rr = emptyList(), hr = makeHr(239))
        assertEquals(55.5, fail239.rhrLow5!!, 1e-9)
        assertNull(fail239.rhrLow30)
        assertEquals(NightlyVitals.Reason.UNDER_COVERAGE, fail239.rhrReason)

        val dupHr = List(240) { HrSample("test", t0 + 10L, 52) }
        val dupOut = NightlyVitals.evaluate(listOf(s7), rr = emptyList(), hr = dupHr)
        assertNull(dupOut.rhrLow5)
        assertNull(dupOut.rhrLow30)

        val sparseOut = NightlyVitals.evaluate(listOf(s7), rr = emptyList(), hr = listOf(HrSample("test", t0 + 10L, 24)))
        assertNull(sparseOut.rhrLow5)
        assertNull(sparseOut.rhrLow30)

        val conflict = List(240) { HrSample("test", t0 + it, 55) } + HrSample("test", t0, 24)
        val conflictingOut = NightlyVitals.evaluate(listOf(s7), rr = emptyList(), hr = conflict)
        assertNull(conflictingOut.rhrLow5)
        assertEquals(NightlyVitals.Reason.UNDER_COVERAGE, conflictingOut.rhrReason)
    }

    @Test
    fun e13AndE14BinBoundariesOrdAndOverCountNoNapFallback() {
        val t0 = 1_700_050_000L
        val shuffled = listOf(
            RrInterval("test", t0, 920, ord = 2),
            RrInterval("test", t0, 900, ord = 0),
            RrInterval("test", t0, 1000, ord = 1),
        )
        val sortedRes = NightlyVitals.canonicalSortRR(shuffled)
        assertFalse(sortedRes.ambiguous)
        assertEquals(listOf(900, 1000, 920), sortedRes.sorted.map { it.rrMs })
        assertEquals(sqrt(8200.0), HrvAnalyzer.rmssdRaw(sortedRes.sorted.map { it.rrMs.toDouble() })!!, 1e-9)

        val nightStart = 1_768_442_400L // 2026-01-15T02:00:00Z
        val rr = ArrayList<RrInterval>()
        for (s in 0 until 300) {
            rr.add(RrInterval("test", nightStart + s, 1000, srcChannel = 5, ord = 0))
            rr.add(RrInterval("test", nightStart + s, 1000, srcChannel = 5, ord = 1))
        }
        for (b in 1 until 8) rr.addAll(cleanBin(nightStart + b * 300L, amp = 2, includeAux = false).rr)
        val napStart = nightStart + 12 * 3600L
        for (b in 0 until 6) rr.addAll(cleanBin(napStart + b * 300L, amp = 1, includeAux = false).rr)

        val main = DetectedSleep(nightStart, nightStart + 2400L, 0.9, emptyList(), null, null)
        val nap = DetectedSleep(napStart, napStart + 1800L, 0.9, emptyList(), null, null)
        val out = NightlyVitals.evaluate(listOf(main, nap), rr = rr, hr = emptyList())
        assertNull(out.hrvMs)
        assertEquals(NightlyVitals.Reason.OVER_COUNT, out.hrvReason)
    }

    @Test
    fun malikV1DelegatesToShippedSleepStager() {
        val t0 = 1_700_070_000L
        val rr = ArrayList<RrInterval>()
        val hr = ArrayList<HrSample>()
        for (b in 0 until 3) {
            val bin = cleanBin(t0 + b * 300L, amp = 20, hrBpm = 56, includeAux = false)
            rr.addAll(bin.rr); hr.addAll(bin.hr)
        }
        val s = DetectedSleep(t0, t0 + 900L, 0.9, emptyList(), null, null)
        val out = NightlyVitals.evaluate(listOf(s), rr = rr, hr = hr, rule = NightlyVitals.Rule.MALIK_V1)
        assertEquals(SleepStager.sessionAvgHRV(s.start, s.end, rr), out.hrvMs)
        assertEquals(SleepStager.sessionRestingHR(s.start, s.end, hr)?.toDouble(), out.rhrLow5)
    }
}
