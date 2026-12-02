package com.noop.biohack.twin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SchmittHysteresisResolverTest {

    @Test
    fun schmittHighEnforcesAsymmetricDeadbandAndHandlesNonFinite() {
        // Inactive: stays false below enter, latches true at enter
        assertFalse(SchmittHysteresisResolver.schmittHigh(false, 27.9, 28.0, 22.0))
        assertTrue(SchmittHysteresisResolver.schmittHigh(false, 28.0, 28.0, 22.0))

        // Active: stays true inside (22.0, 28.0), clears at <= 22.0
        assertTrue(SchmittHysteresisResolver.schmittHigh(true, 25.0, 28.0, 22.0))
        assertTrue(SchmittHysteresisResolver.schmittHigh(true, 22.01, 28.0, 22.0))
        assertFalse(SchmittHysteresisResolver.schmittHigh(true, 22.0, 28.0, 22.0))

        // Non-finite fails closed to false
        assertFalse(SchmittHysteresisResolver.schmittHigh(true, Double.NaN, 28.0, 22.0))
        assertFalse(SchmittHysteresisResolver.schmittHigh(true, Double.POSITIVE_INFINITY, 28.0, 22.0))
    }

    @Test
    fun schmittLowEnforces34To36ChargeDeadband() {
        assertFalse(SchmittHysteresisResolver.schmittLow(false, 34.0, 34.0, 36.0))
        assertTrue(SchmittHysteresisResolver.schmittLow(false, 33.9, 34.0, 36.0))

        assertTrue(SchmittHysteresisResolver.schmittLow(true, 34.5, 34.0, 36.0))
        assertTrue(SchmittHysteresisResolver.schmittLow(true, 35.99, 34.0, 36.0))
        assertFalse(SchmittHysteresisResolver.schmittLow(true, 36.0, 34.0, 36.0))

        assertFalse(SchmittHysteresisResolver.schmittLow(true, null, 34.0, 36.0))
        assertFalse(SchmittHysteresisResolver.schmittLow(true, Double.NaN, 34.0, 36.0))
    }

    @Test
    fun schmittMealElapsedHoldsThrough60To75MinuteDeadband() {
        assertFalse(SchmittHysteresisResolver.schmittMealElapsed(false, null))
        assertFalse(SchmittHysteresisResolver.schmittMealElapsed(false, -10L))
        assertTrue(SchmittHysteresisResolver.schmittMealElapsed(false, 3_599L))
        assertFalse(SchmittHysteresisResolver.schmittMealElapsed(false, 3_600L))

        assertTrue(SchmittHysteresisResolver.schmittMealElapsed(true, 3_600L))
        assertTrue(SchmittHysteresisResolver.schmittMealElapsed(true, 4_499L))
        assertFalse(SchmittHysteresisResolver.schmittMealElapsed(true, 4_500L))
    }

    @Test
    fun nightPreBedWindowWrapsMidnightAndRespectsEarlyBedtime() {
        // Default 23:00 (1380) bedtime -> pre-bed starts 22:00 (1320) through 05:29 (329)
        assertFalse(SchmittHysteresisResolver.isInNightPreBedWindow(1319, 1380, inSleepWindow = false))
        assertTrue(SchmittHysteresisResolver.isInNightPreBedWindow(1320, 1380, inSleepWindow = false))
        assertTrue(SchmittHysteresisResolver.isInNightPreBedWindow(1335, 1380, inSleepWindow = false))
        assertTrue(SchmittHysteresisResolver.isInNightPreBedWindow(90, 1380, inSleepWindow = false))
        assertTrue(SchmittHysteresisResolver.isInNightPreBedWindow(329, 1380, inSleepWindow = false))
        assertFalse(SchmittHysteresisResolver.isInNightPreBedWindow(330, 1380, inSleepWindow = false))
        assertFalse(SchmittHysteresisResolver.isInNightPreBedWindow(365, 1380, inSleepWindow = false))

        // Early 22:00 (1320) bedtime -> pre-bed starts 21:00 (1260)
        assertFalse(SchmittHysteresisResolver.isInNightPreBedWindow(1259, 1320, inSleepWindow = false))
        assertTrue(SchmittHysteresisResolver.isInNightPreBedWindow(1260, 1320, inSleepWindow = false))

        // Early sleepers with 20:00..20:59 bedtime (1200..1259) clamp pre-bed start to 20:00 (1200), NOT 22:00
        for (earlyBed in listOf(1200, 1230, 1259, 1260)) {
            assertFalse("19:59 should be outside window for bed=$earlyBed", SchmittHysteresisResolver.isInNightPreBedWindow(1199, earlyBed, false))
            assertTrue("20:00 should be inside window for bed=$earlyBed", SchmittHysteresisResolver.isInNightPreBedWindow(1200, earlyBed, false))
            assertTrue("21:30 should be inside window for bed=$earlyBed", SchmittHysteresisResolver.isInNightPreBedWindow(1290, earlyBed, false))
        }

        // Night-owl bedtime after midnight (00:30 = 30) defaults to 22:00 (1320)
        assertFalse(SchmittHysteresisResolver.isInNightPreBedWindow(1319, 30, inSleepWindow = false))
        assertTrue(SchmittHysteresisResolver.isInNightPreBedWindow(1320, 30, inSleepWindow = false))

        // Explicit sleep window overrides clock
        assertTrue(SchmittHysteresisResolver.isInNightPreBedWindow(420, 1380, inSleepWindow = true))
    }

    @Test
    fun dwellLockAllowsUpwardPreemptionButBlocksPrematureRelaxation() {
        // Lower-priority relaxation blocked before minDwellMs
        val held = SchmittHysteresisResolver.resolveDwellLockedState(
            current = TwinStateId.CAFFEINE_PEAK,
            rawTarget = TwinStateId.IDLE_PERCH,
            stateEnteredAtMs = 1_000L,
            nowMs = 20_000L, // 19s < 30s dwell
        )
        assertEquals(TwinStateId.CAFFEINE_PEAK, held)

        // Relaxation succeeds once minDwellMs elapses
        val relaxed = SchmittHysteresisResolver.resolveDwellLockedState(
            current = TwinStateId.CAFFEINE_PEAK,
            rawTarget = TwinStateId.IDLE_PERCH,
            stateEnteredAtMs = 1_000L,
            nowMs = 31_000L, // 30s >= 30s dwell
        )
        assertEquals(TwinStateId.IDLE_PERCH, relaxed)

        // Upward preemption is immediate even at dt = 1 ms
        val preempted = SchmittHysteresisResolver.resolveDwellLockedState(
            current = TwinStateId.POST_MEAL_PECK_GULP, // 5m dwell
            rawTarget = TwinStateId.Z4_Z5_SPRINT,
            stateEnteredAtMs = 1_000L,
            nowMs = 1_001L,
        )
        assertEquals(TwinStateId.Z4_Z5_SPRINT, preempted)
    }

    @Test
    fun solarBackdropApplies15MinuteHysteresisAndModalOverrides() {
        // Staying in DAY_COVE past 17:30 (1050) until 17:45 (1065)
        assertEquals(
            TwinBackdropId.DAY_COVE,
            SchmittHysteresisResolver.resolveBackdropWithHysteresis(
                prev = TwinBackdropId.DAY_COVE,
                localMinuteOfDay = 1060,
                sailingStateActive = false,
                sleepOrRestActive = false,
            ),
        )
        assertEquals(
            TwinBackdropId.DUSK_COVE,
            SchmittHysteresisResolver.resolveBackdropWithHysteresis(
                prev = TwinBackdropId.DAY_COVE,
                localMinuteOfDay = 1065,
                sailingStateActive = false,
                sleepOrRestActive = false,
            ),
        )

        // Sailing overrides daytime solar backdrop
        assertEquals(
            TwinBackdropId.OPEN_WATER_REGATTA,
            SchmittHysteresisResolver.resolveBackdropWithHysteresis(
                prev = TwinBackdropId.DAY_COVE,
                localMinuteOfDay = 720,
                sailingStateActive = true,
                sleepOrRestActive = false,
            ),
        )

        // Sleep/rest overrides everything to NIGHT_CAMPFIRE_COVE
        assertEquals(
            TwinBackdropId.NIGHT_CAMPFIRE_COVE,
            SchmittHysteresisResolver.resolveBackdropWithHysteresis(
                prev = TwinBackdropId.OPEN_WATER_REGATTA,
                localMinuteOfDay = 720,
                sailingStateActive = true,
                sleepOrRestActive = true,
            ),
        )
    }
}
