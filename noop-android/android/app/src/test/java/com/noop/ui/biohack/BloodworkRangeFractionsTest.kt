package com.noop.ui.biohack

import com.noop.biohack.ReferenceRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BloodworkRangeFractionsTest {
    private fun BiomarkerRangeFractions.assertOrdered() {
        val all = listOfNotNull(stdStart, stdEnd, optStart, optEnd, markerFrac, previousFrac)
        assertTrue("fractions stay on the track: $this", all.all { it.isFinite() && it in 0f..1f })
        assertTrue("standard band is ordered: $this", stdStart <= stdEnd)
        assertTrue("optimal band sits inside the standard band: $this", optStart in stdStart..stdEnd && optEnd in optStart..stdEnd)
    }

    @Test
    fun reversedStandardBandNeverThrows() {
        // Negative control: before the bounds were ordered this threw "Cannot coerce value to an empty range".
        val reversed = computeBiomarkerRangeFractions(15.0, ReferenceRange(min = 20.0, max = 10.0), ReferenceRange(min = 12.0, max = 18.0))
        reversed.assertOrdered()
        val ordered = computeBiomarkerRangeFractions(15.0, ReferenceRange(min = 10.0, max = 20.0), ReferenceRange(min = 12.0, max = 18.0))
        assertEquals(ordered, reversed)
    }

    @Test
    fun oneSidedStandardBandWithOptimalOnTheOtherSideNeverThrows() {
        // The standard band has only a minimum; the optimal band's maximum lies below it.
        computeBiomarkerRangeFractions(40.0, ReferenceRange(min = 50.0, max = null), ReferenceRange(min = null, max = 30.0), previousValue = 70.0)
            .assertOrdered()
        computeBiomarkerRangeFractions(5.0, ReferenceRange(min = null, max = 10.0), ReferenceRange(min = 30.0, max = null)).assertOrdered()
    }

    @Test
    fun degenerateAndNonFiniteInputsStayBounded() {
        computeBiomarkerRangeFractions(7.0, ReferenceRange(min = 7.0, max = 7.0), ReferenceRange(min = 9.0, max = 3.0)).assertOrdered()
        computeBiomarkerRangeFractions(1.0, ReferenceRange(min = null, max = null), ReferenceRange(min = null, max = null), Double.NaN)
            .assertOrdered()
    }
}
