package com.noop.ui.goose

import com.noop.data.GooseSnapshotKeyInputs
import com.noop.data.GooseSnapshotKeys


import com.noop.domain.logicalDay
import java.time.ZonedDateTime
import org.junit.Assert.*
import org.junit.Test

class GooseSnapshotKeysTest {
    private val inputs = GooseSnapshotKeyInputs("UTC", "scope", 1, 2, 3, 4)
    private val date = 100L

    @Test fun sleepAndDefaultTrendsUseTheSameKeysInForegroundAndPrewarm() {
        val today = 100L
        val background = inputs.copy(biohackGeneration = 0L, foodRevision = 0L)
        assertEquals(GooseSnapshotKeys.sleep(inputs, date, today, false), GooseSnapshotKeys.sleep(background, date, today, false))
        assertEquals(
            GooseSnapshotKeys.trends(inputs, date, today, "Charge", "D7", true),
            GooseSnapshotKeys.trends(background, date, today, "Charge", "D7", true),
        )
    }

    // F3: a dose log moves coreRevision and the biohack generation, never storeRevision.
    @Test fun aDoseLogKeepsTrendsAndHealthWarmButRefreshesSleepAndToday() {
        val afterDose = inputs.copy(coreRevision = inputs.coreRevision + 1, biohackGeneration = inputs.biohackGeneration + 1)
        assertEquals(GooseSnapshotKeys.trends(inputs, date, date, "Charge", "D7", true),
            GooseSnapshotKeys.trends(afterDose, date, date, "Charge", "D7", true))
        assertEquals(GooseSnapshotKeys.health(inputs, date, date, "core"), GooseSnapshotKeys.health(afterDose, date, date, "core"))
        assertNotEquals(GooseSnapshotKeys.sleep(inputs, date, date, false), GooseSnapshotKeys.sleep(afterDose, date, date, false))
        assertNotEquals(GooseSnapshotKeys.today(inputs, date, date, ""), GooseSnapshotKeys.today(afterDose, date, date, ""))
        // Any other store write moves both revisions, so Trends and Health reload.
        val afterSync = inputs.copy(coreRevision = inputs.coreRevision + 1, storeRevision = inputs.storeRevision + 1)
        assertNotEquals(GooseSnapshotKeys.trends(inputs, date, date, "Charge", "D7", true),
            GooseSnapshotKeys.trends(afterSync, date, date, "Charge", "D7", true))
        assertNotEquals(GooseSnapshotKeys.health(inputs, date, date, "core"), GooseSnapshotKeys.health(afterSync, date, date, "core"))
    }

    @Test fun todayKeyChangesOnBiohackGenerationFoodRevisionAndLocalEpoch() {
        val base = GooseSnapshotKeys.today(inputs, date, date, "")
        listOf(inputs.copy(biohackGeneration = 0), inputs.copy(foodRevision = 0), inputs.copy(localEpoch = 0)).forEach {
            assertNotEquals(base, GooseSnapshotKeys.today(it, date, date, ""))
        }
    }

    @Test fun sleepKeyIgnoresBiohackGeneration() {
        assertEquals(
            GooseSnapshotKeys.sleep(inputs, date, date, false),
            GooseSnapshotKeys.sleep(inputs.copy(biohackGeneration = 0), date, date, false),
        )
    }

    @Test fun sleepKeyChangesOnNapDetection() {
        assertNotEquals(GooseSnapshotKeys.sleep(inputs, date, date, false), GooseSnapshotKeys.sleep(inputs, date, date, true))
    }

    @Test fun workoutKeyDistinguishesDeviceSourceSportStartEnd() {
        fun workout(device: String = "d", source: String = "s", sport: String = "walk", start: Long = 1, end: Long = 2) =
            GooseSnapshotKeys.workout(inputs, date, date, device, source, sport, start, end, "")
        assertEquals(6, setOf(workout(), workout(device = "a"), workout(source = "b"),
            workout(sport = "run"), workout(start = 0), workout(end = 3)).size)
    }

    @Test fun strainKeysChangeWithDismissedSet() {
        assertNotEquals(GooseSnapshotKeys.strainHorizon(inputs, date, date, 1), GooseSnapshotKeys.strainHorizon(inputs, date, date, 2))
        assertNotEquals(GooseSnapshotKeys.strainDay(inputs, date, date, 1), GooseSnapshotKeys.strainDay(inputs, date, date, 2))
    }

    @Test fun healthAndFoodKeepTheirLoaderVariants() {
        assertNotEquals(GooseSnapshotKeys.health(inputs, date, date, "core"), GooseSnapshotKeys.health(inputs, date, date, "local"))
        assertNotEquals(
            GooseSnapshotKeys.food(inputs, date, date, "ENERGY", true, ""),
            GooseSnapshotKeys.food(inputs, date, date, "LOG", false, ""),
        )
    }

    @Test fun isTodayFlipsAtLogicalDayRollover() {
        val before = ZonedDateTime.parse("2026-01-01T03:59:00Z")
        val current = logicalDay(before, rolloverHour = 4).toEpochDay()
        val next = logicalDay(before.plusMinutes(1), rolloverHour = 4).toEpochDay()
        assertTrue(GooseSnapshotKeys.sleep(inputs, current, current, false).isToday)
        assertFalse(GooseSnapshotKeys.sleep(inputs, current, next, false).isToday)
    }
}
