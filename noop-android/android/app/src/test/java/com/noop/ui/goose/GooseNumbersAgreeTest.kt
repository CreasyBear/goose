package com.noop.ui.goose

import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import org.junit.Assert.assertEquals
import org.junit.Test
import com.noop.ui.today.overnightAsleepMinutes

class GooseNumbersAgreeTest {
    @Test fun storedDayEffortWinsOverTheRecompute() {
        assertEquals(76.0, resolveDayEffort(76.0, 0.0)!!, 0.0)
        assertEquals(76.0, resolveDayEffort(76.0, 99.0)!!, 0.0)
    }

    @Test fun importedDayWithNoHrKeepsItsStoredScoreAndNoRowFallsBackToTheRecompute() {
        // An imported WHOOP day: the page's HR recompute is 0.0, the stored score is the truth.
        assertEquals(76.0, resolveDayEffort(76.0, 0.0)!!, 0.0)
        assertEquals(39.0, resolveDayEffort(null, 39.0)!!, 0.0)
    }

    @Test fun overnightSleepCountsAsleepNotInBed() {
        val inBedSec = (9 * 60 + 17) * 60L
        val night = CoreRead.Night(0L, inBedSec, 90.0, 54, 80.0, false, emptyList(),
            minutes = mapOf("wake" to 97.0, "light" to 250.0, "deep" to 90.0, "rem" to 120.0))
        assertEquals(460.0, overnightAsleepMinutes(night), 0.01)
    }

    @Test fun overnightSleepFallsBackToSpanWithoutStageMinutes() {
        val night = CoreRead.Night(0L, 8 * 3600L, null, null, null, false, emptyList())
        assertEquals(480.0, overnightAsleepMinutes(night), 0.01)
    }

    @Test fun topFoodsAreOnTheSamePerDayScaleAsTheAverage() {
        val top = listOf("Oats" to 70.0, "Bread" to 42.0)
        assertEquals(listOf("Oats" to 10.0, "Bread" to 6.0), CoreFood.perLoggedDay(top, 7))
        assertEquals(top, CoreFood.perLoggedDay(top, 0))
    }
}
