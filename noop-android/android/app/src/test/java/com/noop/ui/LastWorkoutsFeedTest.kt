package com.noop.ui

import com.noop.data.WorkoutRow
import com.noop.domain.WorkoutEditing
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Locks the cross-source workout dedup (#687 semantics) the "Last Workouts" feed was built on. Guards the
 * duplicate-card bug where a strap recording and its thin Health Connect import both occupied a slot. (The
 * feed's own newest-first, cap-at-four helper was never called by the app and is gone.)
 */
class LastWorkoutsFeedTest {

    private fun row(
        deviceId: String,
        start: Long,
        end: Long,
        sport: String,
        source: String,
        avgHr: Int? = null,
        maxHr: Int? = null,
        strain: Double? = null,
        kcal: Double? = null,
    ) = WorkoutRow(
        deviceId = deviceId, startTs = start, endTs = end, sport = sport, source = source,
        durationS = (end - start).toDouble(), energyKcal = kcal, avgHr = avgHr, maxHr = maxHr,
        strain = strain,
    )

    @Test
    fun collapsesLiveAndImportTwin_keepsRicher() {
        // The observed bug: Badminton recorded live on the strap AND imported thin from
        // Health Connect. Plus three older distinct workouts; the union is 5 rows but
        // only 4 real activities — all four must surface, richer twin kept.
        val liveBadminton = row("my-whoop", 10_000, 13_000, "Badminton", "my-whoop",
            avgHr = 150, maxHr = 180, strain = 12.0, kcal = 1215.0)
        val hcBadminton = row("health-connect", 10_060, 12_940, "Badminton", "health-connect",
            kcal = 1100.0)
        val run = row("health-connect", 8_000, 9_000, "Running", "health-connect")
        val lift = row("my-whoop", 6_000, 7_000, "Lifting", "my-whoop", avgHr = 110)
        val walk = row("apple-health", 4_000, 5_000, "Walking", "apple-health")

        val feed = WorkoutEditing.dedupCrossSource(listOf(hcBadminton, run, liveBadminton, lift, walk))

        assertEquals(4, feed.size)
        assertEquals(setOf(10_000L, 8_000L, 6_000L, 4_000L), feed.map { it.startTs }.toSet())
        // The surviving Badminton is the richer strap row, not the thin import.
        val badminton = feed.single { it.sport == "Badminton" }
        assertEquals("my-whoop", badminton.source)
        assertEquals(150, badminton.avgHr)
    }
}
