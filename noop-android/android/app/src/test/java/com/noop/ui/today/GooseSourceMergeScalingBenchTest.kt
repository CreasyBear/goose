package com.noop.ui.today

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `SourceMergePolicy` at 30 days (1x) and 240 days (8x) of five sources reporting eight metrics, the Kotlin twin of
 * `SourceMergeScalingBenchTests.swift`. The merge is one hash pass and a sort of integer slot keys, so eight times the
 * input must cost at most nine times the time.
 */
class GooseSourceMergeScalingBenchTest {

    /** The fastest of [batches] timings of [repeats] merges, in nanoseconds per merge. */
    private fun nanosPerMerge(samples: List<MetricSample>, repeats: Int, batches: Int = 25): Double {
        var best = Long.MAX_VALUE
        var slots = 0
        repeat(batches) {
            val begin = System.nanoTime()
            repeat(repeats) { slots += SourceMergePolicy.merge(samples).merged.size }
            best = minOf(best, System.nanoTime() - begin)
        }
        assertTrue(slots > 0)
        return best.toDouble() / repeats
    }

    @Test
    fun eightTimesTheDaysCostsAtMostNineTimes() {
        val small = MergeFixture.dense(30)
        val large = MergeFixture.dense(240)
        assertEquals(1_200, small.size)
        assertEquals(9_600, large.size)
        assertEquals(270, SourceMergePolicy.merge(small).merged.size)
        assertEquals(2_160, SourceMergePolicy.merge(large).merged.size)
        nanosPerMerge(small, repeats = 160, batches = 10)
        nanosPerMerge(large, repeats = 20, batches = 10)
        val oneX = nanosPerMerge(small, repeats = 160)
        val eightX = nanosPerMerge(large, repeats = 20)
        val ratio = eightX / oneX
        println("SOURCE_MERGE_SCALING kotlin 1x(30d)=%.1f us 8x(240d)=%.1f us ratio=%.2f".format(oneX / 1_000, eightX / 1_000, ratio))
        assertTrue("1x $oneX ns, 8x $eightX ns, ratio $ratio", ratio <= 9.0)
    }

    /** Negative control: the same harness reports a quadratic pass over the same inputs as far beyond nine times. */
    @Test
    fun theHarnessSeesAQuadraticMerge() {
        fun quadratic(samples: List<MetricSample>): Int {
            val winners = ArrayList<MetricSample>()
            for (sample in samples) if (winners.none { SourceMergePolicy.compete(it, sample) }) winners += sample
            return winners.size
        }
        fun nanos(samples: List<MetricSample>): Double {
            var best = Long.MAX_VALUE
            repeat(5) {
                val begin = System.nanoTime()
                assertTrue(quadratic(samples) > 0)
                best = minOf(best, System.nanoTime() - begin)
            }
            return best.toDouble()
        }
        nanos(MergeFixture.dense(80))
        val ratio = nanos(MergeFixture.dense(80)) / nanos(MergeFixture.dense(10))
        println("SOURCE_MERGE_SCALING kotlin quadratic-control ratio=%.2f".format(ratio))
        assertTrue("ratio $ratio", ratio > 9.0)
    }
}
