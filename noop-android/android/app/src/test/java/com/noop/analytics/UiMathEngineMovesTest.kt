package com.noop.analytics

import com.noop.analytics.spacetime.MicroNightTrace
import com.noop.analytics.spacetime.MicroRrBeat
import com.noop.analytics.spacetime.computeRrAutonomicFacts
import com.noop.biohack.pk.GooseSeriesStats
import com.noop.biohack.pk.PeltSegment
import com.noop.biohack.pk.PeltShiftSignificance
import kotlin.math.exp
import kotlin.math.ln
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gate 1 R3 P0-1: the maths the Round-3 judge found in the two UI trees now lives in engines. Each test pins what the
 * engine answers, including the `null` the old UI copy turned into `0.0`, with a negative control alongside.
 */
class UiMathEngineMovesTest {
    @Test
    fun aMeanOfNothingIsNullNeverZero() {
        // SportBounceBackText.mean answered 0.0 for an empty list, a fabricated baseline. The engine answers null.
        assertNull(GooseSeriesStats.mean(emptyList()))
        assertNull(GooseSeriesStats.mean(listOf(Double.NaN)))
        assertEquals(2.0, GooseSeriesStats.mean(listOf(1.0, 3.0))!!, 0.0)
    }

    @Test
    fun aShiftIsSignificantOnlyBeyondTwicePooledSpread() {
        val quiet = PeltSegment(start = 0, end = 10, mean = 50.0, stdDev = 2.0)
        val jumped = PeltSegment(start = 10, end = 20, mean = 60.0, stdDev = 2.0)
        val nudged = PeltSegment(start = 20, end = 30, mean = 61.0, stdDev = 2.0)
        val shifts = PeltShiftSignificance.shifts(listOf(quiet, jumped, nudged))
        // 50 → 60 is 10 against a pooled SD of 2: significant, SNR 5. 60 → 61 is inside 2σ: not a shift.
        assertEquals(1, shifts.size)
        assertEquals(2.0, shifts[0].pooledSd, 1e-12)
        assertEquals(5.0, shifts[0].snr, 1e-12)
        assertEquals(10.0, shifts[0].delta, 1e-12)
        assertTrue(PeltShiftSignificance.shifts(listOf(quiet)).isEmpty())
    }

    @Test
    fun bedtimesAreAnglesNotNumbers() {
        val mean = GooseSeriesStats.circularClockMean(listOf(23 * 60 + 50, 10))
        assertEquals(0, mean!!.meanMinute)
        // Opposite clock times cancel: no mean direction.
        assertNull(GooseSeriesStats.circularClockMean(listOf(0, 720)))
        assertNull(GooseSeriesStats.circularClockMean(emptyList()))
    }

    @Test
    fun rangeStatsAndSparklineAbstainOnEmptyInput() {
        val stats = GooseSeriesStats.minMeanMax(listOf(1.0, null, 5.0))!!
        assertEquals(1.0, stats.min, 0.0)
        assertEquals(3.0, stats.mean, 0.0)
        assertEquals(5.0, stats.max, 0.0)
        assertEquals(2, stats.count)
        assertNull(GooseSeriesStats.minMeanMax(listOf(null, Double.NaN)))
        assertTrue(GooseSeriesStats.sparkline(listOf(80f), targetPoints = 10, minimumSpan = 10f).isEmpty())
        val line = GooseSeriesStats.sparkline((0 until 100).map { 100f + it }, targetPoints = 10, minimumSpan = 10f)
        assertEquals(11, line.size)
        assertEquals(1f, line.last(), 0f)
    }

    @Test
    fun thePersonalBandIsReadInItsOwnDomain() {
        val band = VitalBands.personalDisplayBand(baseline = ln(50.0), sigma = 0.1, logDomain = true)
        assertEquals(50.0, band.center, 1e-9)
        assertEquals(exp(ln(50.0) - VitalBands.sigmaK * 0.1), band.low, 1e-9)
        // The centre sits at z = 0 and the upper edge at z = +sigmaK.
        assertEquals(0.0, VitalBands.personalZPosition(band.center, band.low, band.high, band.center, true), 1e-9)
        assertEquals(VitalBands.sigmaK, VitalBands.personalZPosition(band.high, band.low, band.high, band.center, true), 1e-9)
        val linear = VitalBands.personalDisplayBand(baseline = 60.0, sigma = 3.0, logDomain = false)
        assertEquals(54.0, linear.low, 0.0)
        assertEquals(0.5, VitalBands.populationPosition(50.0, 40.0, 60.0), 0.0)
    }

    @Test
    fun theHrvChallengerBandIsBackInMilliseconds() {
        val ln7v60 = ChargeChallengerSummary.LnRmssd7v60(
            z = 0.0, band = "in", bandCode = 0, n7 = 7, n60 = 60, m7 = ln(55.0), m60 = ln(50.0), sd60 = 0.2,
        )
        assertEquals(55.0, ln7v60.sevenDayMs, 1e-9)
        assertEquals(exp(ln(50.0) - 0.1), ln7v60.bandLowMs, 1e-9)
        assertEquals(exp(ln(50.0) + 0.1), ln7v60.bandHighMs, 1e-9)
    }

    @Test
    fun anEmptyRrHourHasNoMean() {
        val empty = MicroNightTrace(
            title = "", subtitle = "", windowStartSec = 0L, beats = emptyList(), gaps = emptyList(),
            epochs = emptyList(), hrPerMin = emptyList(), clearance = null, summaryRmssdMs = null, isDemo = false,
        )
        assertEquals("—", computeRrAutonomicFacts(empty).meanRrText)
        val two = empty.copy(beats = listOf(MicroRrBeat(0.0, 1_000.0, 0.0), MicroRrBeat(1.0, 1_200.0, 0.0)))
        assertEquals("1,100 ms", computeRrAutonomicFacts(two).meanRrText)
    }
}
