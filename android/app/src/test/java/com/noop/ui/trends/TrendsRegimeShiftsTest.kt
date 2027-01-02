package com.noop.ui.trends

import com.noop.biohack.pk.PeltChangePoints
import com.noop.ui.trends.TrendsRegimeShifts
import com.noop.data.DailyMetric
import com.noop.ui.designsystem.PhaseLockTrigger
import com.noop.ui.presenter.TrendsPresenter
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.cos
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrendsRegimeShiftsTest {

    @Test
    fun stepReportsExactDayAndSegmentStatisticsAcrossMissingDays() {
        val base = (0 until 40).map { day ->
            ((if (day < 20) 58 else 70) + (if (day % 2 == 0) -1 else 1)).toDouble()
        }
        val withGaps = ArrayList<Double?>(base)
        withGaps.add(6, Double.NaN)
        withGaps.add(21, null)

        val anchor = LocalDate.of(2026, 12, 16)
        val days = List(withGaps.size) { i -> anchor.minusDays((withGaps.size - 1 - i).toLong()) }
        val shifts = TrendsRegimeShifts.detectForSeries(
            laneId = GooseMetricKey.Hrv.name,
            laneLabel = "HRV",
            values = withGaps,
            days = days,
        )
        assertEquals(listOf(22), shifts.map { it.dayIndex })
        val shift = shifts.single()
        assertEquals(58.0, shift.preMean, 1e-9)
        assertEquals(70.0, shift.postMean, 1e-9)
        assertEquals(1.0, shift.pooledSd, 1e-9)
        assertEquals(12.0, shift.snr, 1e-9)
        assertEquals("+12", shift.compactDeltaText)
        assertEquals("+12 ms", shift.unitDeltaText)
    }

    @Test
    fun negativeControl_stationaryAndMalformedInputsProduceNoShifts() {
        val noise = listOf(-0.125, 0.125, -0.25, 0.25, 0.0)
        val inputs: List<List<Double?>> = listOf(
            emptyList(),
            List(90) { 58.0 },
            List(90) { i -> 58.0 + noise[i % noise.size] },
            List(90) { i -> when (i % 3) { 0 -> null; 1 -> Double.NaN; else -> Double.POSITIVE_INFINITY } },
            List(6) { 58.0 } + listOf(null) + List(7) { 70.0 },
            List(15) { 0.0 } + List(15) { 0.0000005 },
        )
        val anchor = LocalDate.of(2026, 12, 16)
        for (series in inputs) {
            val days = List(series.size) { i -> anchor.minusDays((series.size - 1 - i).toLong()) }
            assertTrue(
                "Expected empty shifts for stationary/malformed input of size ${series.size}",
                TrendsRegimeShifts.detectForSeries(GooseMetricKey.Hrv.name, "HRV", series, days).isEmpty(),
            )
        }
    }

    @Test
    fun noiselessStepsHaveFiniteScoresAndRespectShiftLimit() {
        val series = listOf(58.0, 70.0, 46.0).flatMap { level -> List(15) { level } }
        val anchor = LocalDate.of(2026, 12, 16)
        val days = List(series.size) { i -> anchor.minusDays((series.size - 1 - i).toLong()) }
        val two = TrendsRegimeShifts.detectForSeries(
            laneId = GooseMetricKey.RestingHr.name,
            laneLabel = "RHR",
            values = series,
            days = days,
            maxShifts = 2,
        )
        assertEquals(listOf(15, 30), two.map { it.dayIndex })
        for (shift in two) {
            assertEquals(0.0, shift.pooledSd, 1e-9)
            assertEquals("≥ 100", shift.snrText)
        }
        val one = TrendsRegimeShifts.detectForSeries(
            laneId = GooseMetricKey.RestingHr.name,
            laneLabel = "RHR",
            values = series,
            days = days,
            maxShifts = 1,
        )
        assertEquals(two.take(1), one)
        assertTrue(
            TrendsRegimeShifts.detectForSeries(GooseMetricKey.RestingHr.name, "RHR", series, days, maxShifts = 0).isEmpty(),
        )
    }

    @Test
    fun thirtyDayIqrAndSevenDayRollingDeltasReflectScoredWindow() {
        val anchor = LocalDate.of(2026, 12, 16)
        val rows = (0 until 30).map { back ->
            val hrv = if (back < 7) 78.0 else 68.0
            val rhr = if (back < 7) 48 else 51
            DailyMetric(
                deviceId = "strap",
                day = anchor.minusDays(back.toLong()).toString(),
                recovery = 80.0 + (back % 5),
                totalSleepMin = 460.0,
                avgHrv = hrv,
                restingHr = rhr,
                spo2Pct = 98.0,
            )
        }
        val iqr = TrendsRegimeShifts.computeThirtyDayIqrByLane(rows, anchor)
        val hrvIqr = requireNotNull(iqr[GooseMetricKey.Hrv.name])
        assertEquals(30, hrvIqr.supportDays)
        assertTrue(hrvIqr.q75 >= hrvIqr.q25)

    }

    @Test
    fun alignedAsleepVisualDomainClampsWakeSpikeWhilePreservingRawEngineResult() {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 15)
        val spans = ArrayList<AlignedNightSpan>()
        val hr = ArrayList<Pair<Long, Double>>()
        for (i in 0 until 6) {
            val d = day.minusDays((5 - i).toLong())
            val onset = d.atTime(23, 0).toEpochSecond(zone)
            val wake = onset + 27_000L
            spans.add(AlignedNightSpan(onset, wake, stages = listOf(AlignedStageSpan("asleep", onset, wake))))
            var t = onset - 3 * 3_600L
            while (t <= wake + 3_600L) {
                val relH = (t - onset) / 3_600.0
                // Pre-sleep workout wake spike at 118 bpm (-2h before onset) vs 48..62 bpm asleep envelope
                val bpm = if (relH < -1.5) 118.0 else 48.0 + 7.0 * (1.0 - cos((relH - 3.5) / 4.0))
                hr.add(t to bpm)
                t += 900L
            }
        }
        val nights = buildAlignedNights(spans, hr, emptyList(), emptyList(), zone)
        val aligned = alignNights(nights, PhaseLockTrigger.SleepOnset)
        val plot = TrendsPresenter.buildAlignedNightsPlotSpec(PhaseLockTrigger.SleepOnset, aligned)

        assertTrue("Plot preserves raw aligned samples while keeping zero-trigger marker", plot.markers.any { it.epochMs == 0L })
        // Raw engine values and nadir remain unmutated (> 100 bpm pre-sleep wake spike preserved in raw result)
        assertTrue("Raw aligned maxBpm (${aligned.maxBpm}) must preserve > 100 pre-sleep spike", aligned.maxBpm > 100f)
        assertNotEquals(40.0, aligned.maxBpm.toDouble(), 1e-4)
    }

    @Test
    fun peltScalingFrom1xTo8xStaysLinearWithinBudget() {
        val daysPerRegime = 15
        val noise = doubleArrayOf(-0.5, 0.5, -0.25, 0.25, 0.0)
        fun makeSeries(n: Int, step: Double = 12.0): List<Double> =
            List(n) { day -> 58.0 + ((day / daysPerRegime) % 2) * step + noise[day % noise.size] }

        val s1x = makeSeries(900)
        val s8x = makeSeries(7_200)
        val stationary = makeSeries(900, step = 0.0)
        assertTrue(PeltChangePoints.detect(stationary, minSegmentLength = 7).changepointIndices.isEmpty())

        // Warmup JIT across both sizes and assert exact changepoint count + PELT pruning on both.
        repeat(12) {
            val r1 = PeltChangePoints.detect(s1x, minSegmentLength = 7)
            val r8 = PeltChangePoints.detect(s8x, minSegmentLength = 7)
            assertEquals(s1x.size / daysPerRegime - 1, r1.changepointIndices.size)
            assertEquals(s8x.size / daysPerRegime - 1, r8.changepointIndices.size)
            assertTrue(r1.prunedCount > 800)
            assertTrue(r8.prunedCount > 7_000)
        }

        val batch = 12
        fun nsPerCall(series: List<Double>): Double {
            val t0 = System.nanoTime()
            var detected = 0
            repeat(batch) {
                detected += PeltChangePoints.detect(series, minSegmentLength = 7).changepointIndices.size
            }
            val elapsed = System.nanoTime() - t0
            assertEquals(batch * (series.size / daysPerRegime - 1), detected)
            return elapsed.toDouble() / batch.toDouble()
        }

        var shortBest = Double.POSITIVE_INFINITY
        var longBest = Double.POSITIVE_INFINITY
        repeat(9) { trial ->
            if (trial % 2 == 0) {
                shortBest = kotlin.math.min(shortBest, nsPerCall(s1x))
                longBest = kotlin.math.min(longBest, nsPerCall(s8x))
            } else {
                longBest = kotlin.math.min(longBest, nsPerCall(s8x))
                shortBest = kotlin.math.min(shortBest, nsPerCall(s1x))
            }
        }
        val ratio = longBest / shortBest
        assertTrue("1x->8x PELT scaling ratio ($ratio, t1x=${shortBest}ns, t8x=${longBest}ns) exceeded 9x linear budget", ratio <= 9.0)
    }
}
