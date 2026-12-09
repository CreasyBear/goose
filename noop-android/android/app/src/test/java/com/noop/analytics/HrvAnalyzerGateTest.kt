package com.noop.analytics

import com.noop.data.RrInterval
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * #585 — the spot honesty gate ([HrvAnalyzer.analyzeRaw]'s optional `maxRejectedFraction`).
 *
 * Swift parity twin of the gate tests in `StrandAnalytics/Tests/.../HRVAnalyzerTests.swift`. Two
 * guarantees:
 *  1. a spot reading is REFUSED when too large a fraction of input beats was rejected as noise, even
 *     though >= MIN_BEATS clean intervals survive;
 *  2. the NIGHTLY windowed `analyze(...)` passes NO ceiling, so it is byte-identical to the un-gated
 *     raw analysis on the same beats — overnight HRV must not move.
 */
class HrvAnalyzerGateTest {

    @Test
    fun spotGateRefusesWhenTooManyBeatsRejected() {
        // 40 input: 24 valid 800 ms + 16 out-of-range 100 ms (dropped by the range filter).
        // 24 clean survive (>= MIN_BEATS 20), but 16/40 = 0.40 rejected > 0.35 gate -> refused (empty).
        val rr = List(24) { 800.0 } + List(16) { 100.0 }
        val gated = HrvAnalyzer.analyzeRaw(rr, maxRejectedFraction = 0.35)
        assertNull("0.40 rejected > 0.35 gate must refuse the spot reading", gated.rmssd)
        assertNull(gated.sdnn)
        assertEquals(40, gated.nInput)
        assertEquals(0, gated.nClean)

        // SAME beats with NO gate (null) still produce a value — 24 clean >= MIN_BEATS.
        val ungated = HrvAnalyzer.analyzeRaw(rr)
        assertEquals(24, ungated.nClean)
        assertEquals(0.0, ungated.rmssd!!, 1e-9)   // all-800 survivors -> no successive diffs
    }

    @Test
    fun spotGateAllowsWhenRejectionUnderCeiling() {
        // 40 input: 30 valid 800 ms + 10 out-of-range -> 10/40 = 0.25 rejected < 0.35 gate -> allowed.
        val rr = List(30) { 800.0 } + List(10) { 100.0 }
        val gated = HrvAnalyzer.analyzeRaw(rr, maxRejectedFraction = 0.35)
        assertEquals(30, gated.nClean)
        assertEquals(0.0, gated.rmssd!!, 1e-9)
    }

    @Test
    fun nightlyWindowedRmssdUnchangedWithDefaultedGate() {
        // The nightly windowed analyze(...) passes NO maxRejectedFraction, so the gate is skipped and the
        // result is byte-identical to analyzeRaw(...) on the same beats — even when the series WOULD trip
        // a spot gate (here 0.40 rejected). Overnight HRV must not move (#585).
        val rr = (0 until 24).map { RrInterval(deviceId = "d", ts = (1000 + it).toLong(), rrMs = 800) } +
            (0 until 16).map { RrInterval(deviceId = "d", ts = (1100 + it).toLong(), rrMs = 100) }
        val windowed = HrvAnalyzer.analyze(rr, windowStart = 1000L, windowEnd = 2000L)
        // The spot gate WOULD refuse this (0.40 > 0.35); the nightly path must NOT.
        assertEquals(24, windowed.nClean)
        assertNotNull(windowed.rmssd)
        val raw = HrvAnalyzer.analyzeRaw(rr.map { it.rrMs.toDouble() })
        assertEquals(raw.rmssd!!, windowed.rmssd!!, 1e-12)
        assertEquals(raw.sdnn ?: Double.NaN, windowed.sdnn ?: Double.NaN, 1e-12)
        assertEquals(raw.nClean, windowed.nClean)
    }

    // ── BIO-2: Sub-20% R-R jitter gate + median nightly aggregation ──────────

    private fun sinusWindow(
        startTs: Long,
        count: Int = 285,
        meanMs: Double = 1050.0,
        ampMs: Double = 44.0,
    ): List<RrInterval> {
        var cumMs = 0L
        return (0 until count).map { i ->
            val rr = (meanMs + ampMs * sin(2.0 * PI * i / 4.2)).roundToInt()
            val row = RrInterval(deviceId = "d", ts = startTs + cumMs / 1000L, rrMs = rr)
            cumMs += rr.toLong()
            row
        }
    }

    private fun injectMultiplicativeJitter(
        base: List<RrInterval>,
        indices: List<Int>,
        factors: DoubleArray,
    ): List<RrInterval> {
        val jitterSet = indices.withIndex().associate { (k, idx) -> idx to factors[k % factors.size] }
        return base.mapIndexed { i, row ->
            val factor = jitterSet[i] ?: return@mapIndexed row
            row.copy(rrMs = (row.rrMs * (1.0 + factor)).roundToInt())
        }
    }

    @Test
    fun nightlyWindowGateRejectsOrCleansSub20PercentJitterAcrossRates() {
        val base = sinusWindow(startTs = 1_700_000_000L)
        val rawTrue = HrvAnalyzer.rmssdRaw(base.map { it.rrMs.toDouble() })!!
        assertTrue("baseline should resemble ~45 ms healthy night", rawTrue in 38.0..50.0)

        // Clean physiological RSA window must pass untouched with zero rejected beats.
        val cleanRes = HrvAnalyzer.analyzeNightlyWindow(base.map { it.rrMs.toDouble() })
        assertFalse(cleanRes.rejectedForArtefacts)
        assertEquals(0, cleanRes.affectedBeats)
        assertEquals(rawTrue, cleanRes.rmssd!!, 1e-9)

        val mags10To18 = doubleArrayOf(0.18, -0.16, 0.14, -0.12, 0.10, -0.17, 0.15, -0.11)
        val mags10To12 = doubleArrayOf(0.10, -0.11, 0.12, -0.10, 0.11, -0.12)

        val rates = listOf(
            "2%" to listOf(20, 65, 110, 155, 200, 245),
            "5%" to (0 until 15).map { 10 + 18 * it },
            "10%" to (0 until 29).map { 5 + 9 * it },
        )

        for ((label, indices) in rates) {
            // Even when raw RMSSD inflates +22%..+92%, analyzeNightlyWindow must NEVER pass an inflated figure.
            for (mags in listOf(mags10To18, mags10To12)) {
                val rrRows = injectMultiplicativeJitter(base, indices, mags)
                val vals = rrRows.map { it.rrMs.toDouble() }
                val rawJittered = HrvAnalyzer.rmssdRaw(vals)!!
                val minInflation = if (label == "2%") 1.05 else 1.15
                assertTrue("$label raw should inflate significantly", rawJittered > rawTrue * minInflation)

                val gated = HrvAnalyzer.analyzeNightlyWindow(vals)
                if (label == "5%" || label == "10%") {
                    assertTrue("$label +/-10-18% jitter must reject window", gated.rejectedForArtefacts)
                    assertNull("$label +/-10-18% jitter must yield null RMSSD", gated.rmssd)
                } else {
                    // 2% jitter is either rejected or cleaned back within +-5% of true RMSSD.
                    if (!gated.rejectedForArtefacts) {
                        val cleaned = gated.rmssd
                        assertNotNull(cleaned)
                        assertTrue(
                            "2% surviving window RMSSD ($cleaned) must stay near truth ($rawTrue)",
                            kotlin.math.abs(cleaned!! - rawTrue) / rawTrue <= 0.05,
                        )
                    }
                }
            }
        }
    }

    @Test
    fun sessionAvgHrvUsesRcH16MalikMeanAndDiagnosticHelperFlagsCorruptedSinusoidWindows() {
        val t0 = 1_700_010_000L
        fun waveWindow(start: Long, amp: Double): List<RrInterval> =
            sinusWindow(startTs = start, count = 240, meanMs = 1000.0, ampMs = amp)

        val fiveWinRR = waveWindow(t0, 20.0) +
            waveWindow(t0 + 300, 25.0) +
            waveWindow(t0 + 600, 30.0) +
            waveWindow(t0 + 900, 35.0) +
            waveWindow(t0 + 1200, 95.0)
        val wins5 = SleepStager.sessionHrvWindows(t0, t0 + 1500, fiveWinRR, emptyList()).mapNotNull { it.rmssd }
        assertEquals(5, wins5.size)
        val mean5 = wins5.sum() / wins5.size.toDouble()
        assertEquals(mean5, SleepStager.sessionAvgHRV(t0, t0 + 1500, fiveWinRR)!!, 1e-9)

        val fourWinRR = fiveWinRR.filter { it.ts < t0 + 1200 }
        val wins4 = SleepStager.sessionHrvWindows(t0, t0 + 1200, fourWinRR, emptyList()).mapNotNull { it.rmssd }
        assertEquals(4, wins4.size)
        val mean4 = wins4.sum() / wins4.size.toDouble()
        assertEquals(mean4, SleepStager.sessionAvgHRV(t0, t0 + 1200, fourWinRR)!!, 1e-9)

        // Diagnostic helper `analyzeNightlyWindow` still flags corrupted periodic-sinusoid windows
        // directly, while `sessionAvgHRV` stays on the rc-h16 Malik-mean value path.
        val mags = doubleArrayOf(0.18, -0.16, 0.14, -0.12, 0.10, -0.15)
        val badIdx = (0 until 24).map { 4 + 9 * it }
        val badWindow = injectMultiplicativeJitter(waveWindow(t0 + 300, 44.0), badIdx, mags)
        val diag = HrvAnalyzer.analyzeNightlyWindow(badWindow.map { it.rrMs.toDouble() })
        assertTrue(diag.rejectedForArtefacts)
        assertNull(diag.rmssd)

        val mixedRR = waveWindow(t0, 44.0) +
            badWindow +
            injectMultiplicativeJitter(waveWindow(t0 + 600, 44.0), badIdx, mags) +
            injectMultiplicativeJitter(waveWindow(t0 + 900, 44.0), badIdx, mags) +
            waveWindow(t0 + 1200, 46.0)
        assertFalse(SleepStager.sessionHrvOverCounted(t0, t0 + 1500, mixedRR))
        val mixedWindows = SleepStager.sessionHrvWindows(t0, t0 + 1500, mixedRR, emptyList()).mapNotNull { it.rmssd }
        assertEquals(5, mixedWindows.size)
        assertEquals(
            mixedWindows.sum() / mixedWindows.size.toDouble(),
            SleepStager.sessionAvgHRV(t0, t0 + 1500, mixedRR)!!,
            1e-9,
        )
    }
}
