package com.noop.ble.offload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExpectedCountCheckTest {

    @Test
    fun unavailableWhenExpectedIsNullOrNegative() {
        assertEquals(ExpectedCountVerdict.Unavailable, ExpectedCountCheck.evaluate(null, 10, 0))
        assertEquals(ExpectedCountVerdict.Unavailable, ExpectedCountCheck.evaluate(-1, 10, 0))
    }

    @Test
    fun okWhenReceivedMeetsOrExceedsExpected() {
        assertEquals(ExpectedCountVerdict.Ok, ExpectedCountCheck.evaluate(50, 50, 0))
        assertEquals(ExpectedCountVerdict.Ok, ExpectedCountCheck.evaluate(50, 52, 0))
    }

    @Test
    fun shortfallWithholdsWithinBudgetThenAcceptsOnceBudgetSpent() {
        val v1 = ExpectedCountCheck.evaluate(expected = 50, received = 48, priorShortfallsForToken = 0, budget = 2)
        assertTrue(v1 is ExpectedCountVerdict.Shortfall)
        assertEquals(1, (v1 as ExpectedCountVerdict.Shortfall).attemptNumber)

        val v2 = ExpectedCountCheck.evaluate(expected = 50, received = 48, priorShortfallsForToken = 1, budget = 2)
        assertTrue(v2 is ExpectedCountVerdict.Shortfall)
        assertEquals(2, (v2 as ExpectedCountVerdict.Shortfall).attemptNumber)

        val v3 = ExpectedCountCheck.evaluate(expected = 50, received = 48, priorShortfallsForToken = 2, budget = 2)
        assertTrue(v3 is ExpectedCountVerdict.ShortfallAccepted)
        assertEquals(3, (v3 as ExpectedCountVerdict.ShortfallAccepted).attempts)
    }
}
