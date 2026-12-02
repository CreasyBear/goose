package com.noop.biohack

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class BlockBootstrapStatsTest {

    private fun generateTwoYearDriftingSeries(
        implantedEffectMs: Double,
        activeStartDay: Int = 700,
        activeLength: Int = 14,
        seed: Long = 2026L,
    ): Pair<List<DatedMetric>, Pair<Set<String>, Set<String>>> {
        val rng = Random(seed)
        val start = LocalDate.of(2024, 11, 1)
        val totalDays = 730
        val baselineDates = mutableSetOf<String>()
        val activeDates = mutableSetOf<String>()

        val series = (0 until totalDays).map { day ->
            val date = start.plusDays(day.toLong()).toString()
            // Strong multi-year drift (+36.5 ms over 2 years) + annual seasonal wave (+/- 4 ms) + noise
            val linearDrift = 0.05 * day
            val seasonal = 4.0 * sin(2.0 * PI * day / 365.0)
            val noise = (rng.nextDouble() - 0.5) * 3.0
            val intervention = if (day in activeStartDay until (activeStartDay + activeLength)) {
                implantedEffectMs
            } else {
                0.0
            }
            if (day in (activeStartDay - 28) until activeStartDay) baselineDates.add(date)
            if (day in activeStartDay until (activeStartDay + activeLength)) activeDates.add(date)
            DatedMetric(date, 55.0 + linearDrift + seasonal + noise + intervention)
        }
        return series to (baselineDates to activeDates)
    }

    @Test
    fun detrendingIsStrictlyCausalWithZeroFutureLeakage() {
        val start = LocalDate.of(2026, 1, 1)
        val original = (0 until 60).map { i ->
            DatedMetric(start.plusDays(i.toLong()).toString(), 60.0 + i * 0.2)
        }
        val perturbedFuture = original.mapIndexed { idx, dm ->
            if (idx >= 40) dm.copy(value = dm.value + 500.0) else dm
        }

        val detA = BlockBootstrapStats.detrendCausalTrailingMedian(original, windowDays = 30)
        val detB = BlockBootstrapStats.detrendCausalTrailingMedian(perturbedFuture, windowDays = 30)

        for (i in 0 until 40) {
            assertEquals("Baseline at day $i leaked future data", detA[i].causalBaseline, detB[i].causalBaseline, 1e-12)
            assertEquals("Residual at day $i leaked future data", detA[i].residual, detB[i].residual, 1e-12)
        }
    }

    @Test
    fun causal30dDetrendingEliminatesMultiYearDriftAndRecoversNegative20MsEffect() {
        val (series, windows) = generateTwoYearDriftingSeries(implantedEffectMs = -20.0)
        val (baselineDates, activeDates) = windows

        // Sanity check: comparing raw values against early Year-1 baseline would be catastrophically wrong (+15 ms instead of -20 ms!)
        val earlyYear1Mean = series.take(30).map { it.value }.average()
        val rawActiveMean = series.filter { it.date in activeDates }.map { it.value }.average()
        assertTrue("Drift should invert naive cross-year comparison", rawActiveMean - earlyYear1Mean > 10.0)

        // Causal 30d rolling-median detrending + 3-day MBB cleanly recovers -20 ms!
        val result = BlockBootstrapStats.estimateDetrendedEffect(
            fullSeries = series,
            baselineDates = baselineDates,
            activeDates = activeDates,
            metric = PrimaryMetric.HRV_MS,
            seed = 99L,
        )

        assertEquals(-20.0, result.pointEstimate, 2.0)
        assertTrue("95% CI should be strictly negative: [${result.ciLower95}, ${result.ciUpper95}]", result.ciUpper95 < 0.0)
        assertTrue(result.ciLower95 < result.pointEstimate && result.pointEstimate < result.ciUpper95)
        assertTrue(result.meetsPracticalThreshold)
        assertTrue(result.isConfirmedFor(EffectDirection.DECREASE))
        assertFalse(result.isConfirmedFor(EffectDirection.INCREASE))
    }

    @Test
    fun causal30dDetrendingEliminatesMultiYearDriftAndRecoversPositive6MsEffect() {
        val (series, windows) = generateTwoYearDriftingSeries(implantedEffectMs = +6.0)
        val (baselineDates, activeDates) = windows

        val result = BlockBootstrapStats.estimateDetrendedEffect(
            fullSeries = series,
            baselineDates = baselineDates,
            activeDates = activeDates,
            metric = PrimaryMetric.HRV_MS,
            seed = 123L,
        )

        assertEquals(+6.0, result.pointEstimate, 1.8)
        assertTrue("95% CI should exclude zero upward: [${result.ciLower95}, ${result.ciUpper95}]", result.ciLower95 > 0.0)
        assertTrue(result.meetsPracticalThreshold)
        assertTrue(result.isConfirmedFor(EffectDirection.INCREASE))
    }

    @Test
    fun movingBlockBootstrapIsDeterministicWithFixedSeedAndRespectsPracticalThresholds() {
        val base = listOf(-0.8, 0.2, 0.5, -0.3, 0.1, -0.4, 0.6, -0.2, 0.3, 0.0, -0.5, 0.5)
        val act = listOf(1.1, 1.3, 0.9, 1.2, 1.0, 1.4, 0.8, 1.1, 1.2, 1.0, 1.3, 0.9)

        val r1 = BlockBootstrapStats.movingBlockBootstrap(base, act, PrimaryMetric.HRV_MS, seed = 4242L)
        val r2 = BlockBootstrapStats.movingBlockBootstrap(base, act, PrimaryMetric.HRV_MS, seed = 4242L)

        assertEquals(r1.pointEstimate, r2.pointEstimate, 1e-12)
        assertEquals(r1.ciLower95, r2.ciLower95, 1e-12)
        assertEquals(r1.ciUpper95, r2.ciUpper95, 1e-12)

        // +1.1 ms is statistically >0, yet below HRV's 3.0 ms practical threshold!
        assertTrue(r1.ciLower95 > 0.0)
        assertFalse(r1.meetsPracticalThreshold)
        assertFalse(r1.isConfirmedFor(EffectDirection.INCREASE))

        // Check all 4 metric practical thresholds match spec
        assertEquals(3.0, PrimaryMetric.HRV_MS.practicalThreshold, 1e-6)
        assertEquals(1.5, PrimaryMetric.RHR_BPM.practicalThreshold, 1e-6)
        assertEquals(10.0, PrimaryMetric.DEEP_SLEEP_MIN.practicalThreshold, 1e-6)
        assertEquals(5.0, PrimaryMetric.RECOVERY_PCT.practicalThreshold, 1e-6)
    }
}
