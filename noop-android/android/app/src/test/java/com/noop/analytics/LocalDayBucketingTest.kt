package com.noop.analytics

import com.noop.data.DailyMetric
import com.noop.data.StepSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * #277 — daily metrics must bucket by the device's LOCAL calendar day, consistently with the
 * dashboard's local "today" lookup. A west-of-UTC user's evening data crosses midnight UTC into
 * the next UTC bucket; the local "today" read can't find it, so the dashboard freezes.
 *
 * Mirrors the Swift StrandAnalytics AnalyticsEngineTests + WhoopStore MetricsCacheTests additions
 * byte-for-byte in logic/constants. Pure unit tests — no Room/DB.
 */
class LocalDayBucketingTest {

    // --- DayTimeCodec.dayString(ts, offsetSec) ---------------------------

    @Test
    fun dayString_localEveningWestOfUTC() {
        // A Toronto user (UTC-4) at 22:00 local on 2021-06-15. Local 22:00 EDT == 02:00 UTC the NEXT
        // day (2021-06-16). The UTC bucket would be "2021-06-16"; the LOCAL day is "2021-06-15".
        // 2021-06-16 02:00:00 UTC == 1623808800.
        val tsUtc = 1_623_808_800L
        val offset = -4 * 3600L // UTC-4
        assertEquals("2021-06-16", DayTimeCodec.dayString(tsUtc))                   // old UTC behaviour
        assertEquals("2021-06-15", DayTimeCodec.dayString(tsUtc, offset))           // local day
    }

    @Test
    fun dayString_offsetZeroMatchesUTC() {
        // Offset 0 must be byte-identical to the legacy UTC behaviour for every caller/test.
        val ts = 1_609_459_200L
        assertEquals(DayTimeCodec.dayString(ts), DayTimeCodec.dayString(ts, 0L))
        assertEquals(DayTimeCodec.dayString(ts + 45_000L), DayTimeCodec.dayString(ts + 45_000L, 0L))
    }

    @Test
    fun dayString_samplesSpanningOneLocalDayMapToOneKey() {
        // Every wall-clock second across a UTC-4 user's local 2021-06-15 (00:00 -> 23:59:59 local)
        // must map to the single key "2021-06-15", even though the late-evening hours cross midnight
        // UTC into 2021-06-16. Local 00:00 EDT 2021-06-15 == 04:00 UTC == 1623729600.
        val offset = -4 * 3600L
        val localMidnightUtc = 1_623_729_600L // 2021-06-15 00:00:00 local (04:00 UTC)
        val probes = listOf(0L, 12 * 3600L, 20 * 3600L, 24 * 3600L - 1L)
        for (p in probes) {
            assertEquals(
                "local-day probe at +${p}s mis-bucketed",
                "2021-06-15",
                DayTimeCodec.dayString(localMidnightUtc + p, offset),
            )
        }
        // One second earlier / one second past the local day fall on the neighbours.
        assertEquals("2021-06-14", DayTimeCodec.dayString(localMidnightUtc - 1L, offset))
        assertEquals("2021-06-16", DayTimeCodec.dayString(localMidnightUtc + 24 * 3600L, offset))
    }

    @Test
    fun dayString_eastOfUTC() {
        // A Tokyo user (UTC+9) just after local midnight on 2021-06-16 (15:30 UTC on 2021-06-15) is
        // on local day 2021-06-16 while the UTC bucket is still 2021-06-15.
        // 2021-06-15 15:30:00 UTC == 1623771000.
        val tsUtc = 1_623_771_000L
        val offset = 9 * 3600L
        assertEquals("2021-06-15", DayTimeCodec.dayString(tsUtc))
        assertEquals("2021-06-16", DayTimeCodec.dayString(tsUtc, offset))
    }

    // --- IntelligenceEngine.midnightLocal(ts, offsetSec) --------------------




    // --- analyzeDay attributes samples by LOCAL day -------------------------


    // --- windowed computed-daily delete predicate (migration, test d) -------
    //
    // Mirrors the SQL the new WhoopDao.deleteComputedDailyInRange runs:
    //   DELETE FROM dailyMetric WHERE deviceId = :deviceId AND day >= :from AND day <= :to
    // (yyyy-MM-dd sorts chronologically, so a string BETWEEN is a date BETWEEN). A pure-logic mirror
    // because the project's unit tests don't spin up Room; the DAO @Query is the production path.

    private data class Row(val deviceId: String, val day: String)

    private fun applyDelete(rows: List<Row>, deviceId: String, from: String, to: String): List<Row> =
        rows.filterNot { it.deviceId == deviceId && it.day >= from && it.day <= to }

    @Test
    fun windowedDelete_keepsImportedAndOutOfRange() {
        val computed = "my-whoop-noop"
        val imported = "my-whoop"
        val rows = listOf(
            Row(computed, "2026-05-09"), // out of range (before)
            Row(computed, "2026-05-10"), // in range
            Row(computed, "2026-05-11"), // in range
            Row(computed, "2026-05-12"), // in range
            Row(computed, "2026-05-13"), // out of range (after)
            Row(imported, "2026-05-11"), // imported, in range — MUST survive
        )
        val after = applyDelete(rows, computed, "2026-05-10", "2026-05-12")
        // The 3 in-range computed rows are removed; out-of-range computed + the imported row survive.
        assertEquals(
            listOf(
                Row(computed, "2026-05-09"),
                Row(computed, "2026-05-13"),
                Row(imported, "2026-05-11"),
            ),
            after,
        )
    }

    @Test
    fun windowedDelete_doesNotWipeAllHistory() {
        // A BLE-only user with no import: only the recompute window is cleared; older computed days
        // (their cosmetic off-by-one UTC keys) are kept — there is no import fallback.
        val computed = "my-whoop-noop"
        val rows = (1..20).map { Row(computed, "2026-05-%02d".format(it)) }
        val after = applyDelete(rows, computed, "2026-05-10", "2026-05-20")
        assertEquals(9, after.size) // days 01..09 survive
        assertEquals("2026-05-09", after.last().day)
    }

    @Suppress("UNUSED_VARIABLE")
    private fun unusedDailyMetricShape() {
        // Compile-time anchor that the migration operates on DailyMetric rows.
        val d = DailyMetric(deviceId = "my-whoop-noop", day = "2026-05-11")
        assertEquals("my-whoop-noop", d.deviceId)
    }
}
