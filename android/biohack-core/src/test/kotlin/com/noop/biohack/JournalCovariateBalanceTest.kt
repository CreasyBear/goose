package com.noop.biohack

import java.time.LocalDate
import kotlin.math.sqrt
import org.junit.Assert.*
import org.junit.Test

class JournalCovariateBalanceTest {
    private val dates = (0L until 24).map { LocalDate.of(2025, 1, 2).plusDays(it) }
    private val yes = dates.take(10)
    private val no = dates.drop(10)
    private val prior = dates.withIndex().associate { (i, d) ->
        d.minusDays(1) to (i % 2 + if (i < 10) -1.0 else 0.0)
    }

    @Test fun priorDayJoinAndStrictThreshold() {
        fun balance(limit: Double) = JournalCovariateBalance.evaluate(
            yes, no, mapOf(JournalCovariate.Hrv to prior), limit,
        )
        val row = balance(0.35).driver!!
        assertEquals(10, row.yesCovered)
        assertEquals(14, row.noCovered)
        assertEquals(-1 / sqrt(6.0 / 22), row.smd!!, 1e-10)
        assertNull(balance(-row.smd!!).driver)
    }

    @Test fun greatestAbsoluteDifferenceSelectsDriverAcrossCovariates() {
        val resting = prior.mapValues { (day, value) ->
            if (day.plusDays(1) in yes) value + 4.0 else value
        }
        val row = JournalCovariateBalance.evaluate(yes, no, mapOf(
            JournalCovariate.Hrv to prior, JournalCovariate.RestingHr to resting,
        ), 0.35).driver!!
        assertEquals(JournalCovariate.RestingHr, row.covariate)
        assertEquals(3 / sqrt(6.0 / 22), row.smd!!, 1e-10)
    }

    @Test fun sparseDegenerateAndUntimedCovariatesAreUnavailable() {
        val balance = JournalCovariateBalance.evaluate(yes, no, mapOf(
            JournalCovariate.Hrv to prior.mapValues { 4.0 },
            JournalCovariate.RestingHr to prior.plus(yes.first().minusDays(1) to Double.NaN),
        ), 0.35)
        assertNull(balance.driver)
        assertTrue(balance.measures.all { it.smd == null })
        assertEquals(9, balance.measures.single { it.covariate == JournalCovariate.RestingHr }.yesCovered)
    }

    @Test fun invalidValuesCountTowardFamilySizeWithoutTakingRanks() {
        val values = listOf(Double.NEGATIVE_INFINITY, .018, Double.POSITIVE_INFINITY, Double.NaN, -.2, 1.5, .018)
        val correction = FalseDiscoveryRate.benjaminiYekutieli(values, .10)
        val harmonic = (1..7).sumOf { 1.0 / it }
        for (i in values.indices) {
            val expected = if (values[i] == .018) .018 * 7 / 2 * harmonic else 1.0
            assertEquals(expected, correction.adjusted[i], 1e-12)
            assertFalse(correction.rejected[i])
        }
        assertEquals(listOf(true, false, true), FalseDiscoveryRate.benjaminiYekutieli(
            listOf(.01, Double.NEGATIVE_INFINITY, .01), .10,
        ).rejected)
        val empty = FalseDiscoveryRate.benjaminiYekutieli(emptyList(), .10)
        assertTrue(empty.adjusted.isEmpty() && empty.rejected.isEmpty())
    }

    @Test fun byUsesFullFamilyHarmonicFactor() {
        val p = listOf(.03, .04, .8, .9)
        val by = FalseDiscoveryRate.benjaminiYekutieli(p, .10)
        assertEquals(listOf(true, true, false, false), FalseDiscoveryRate.rejected(p, .10))
        assertTrue(by.rejected.none { it })
        assertEquals(.08 * (1 + .5 + 1.0 / 3 + .25), by.adjusted.first(), 1e-12)
        assertEquals(1.0, by.adjusted.last(), 0.0)
    }
}
