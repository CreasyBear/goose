package com.noop.analytics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StatsMathTest {

    @Test
    fun medianHandlesEmptySingleOddAndEvenLists() {
        assertNull(StatsMath.median(emptyList()))
        assertEquals(0.0, StatsMath.medianOrZero(emptyList()), 0.0)
        assertEquals(7.5, StatsMath.median(listOf(7.5))!!, 0.0)
        assertEquals(5.0, StatsMath.median(listOf(9.0, 1.0, 5.0))!!, 0.0)
        assertEquals(3.5, StatsMath.median(listOf(10.0, 2.0, 5.0, 1.0))!!, 0.0)
    }

    @Test
    fun medianDoesNotMutateInputAndMatchesKotlinTotalOrderForNaN() {
        val input = mutableListOf(4.0, 1.0, 3.0, 2.0)
        assertEquals(2.5, StatsMath.median(input)!!, 0.0)
        assertEquals(listOf(4.0, 1.0, 3.0, 2.0), input)

        // Kotlin's Double.compareTo places NaN after all finite/infinite values.
        assertEquals(2.0, StatsMath.median(listOf(Double.NaN, 1.0, 2.0))!!, 0.0)
        assertTrue(StatsMath.median(listOf(1.0, Double.NaN))!!.isNaN())
    }

    @Test
    fun medianIntHandlesEmptyOddAndEvenRounding() {
        assertNull(StatsMath.medianInt(emptyList()))
        assertEquals(60, StatsMath.medianInt(listOf(60)))
        assertEquals(70, StatsMath.medianInt(listOf(90, 50, 70)))
        assertEquals(65, StatsMath.medianInt(listOf(60, 70)))
        // Half-up via Double.roundToInt: (60 + 61) / 2.0 = 60.5 -> 61
        assertEquals(61, StatsMath.medianInt(listOf(61, 60)))
        // Even-length Int.MAX_VALUE pair must widen to Double before summing (no signed Int overflow).
        assertEquals(Int.MAX_VALUE, StatsMath.medianInt(listOf(Int.MAX_VALUE, Int.MAX_VALUE)))
        assertEquals(Int.MAX_VALUE, StatsMath.medianInt(listOf(Int.MAX_VALUE - 1, Int.MAX_VALUE)))
        assertEquals(Int.MIN_VALUE, StatsMath.medianInt(listOf(Int.MIN_VALUE, Int.MIN_VALUE)))
    }
}
