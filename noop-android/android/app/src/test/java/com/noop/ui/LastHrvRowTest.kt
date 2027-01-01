package com.noop.ui

import com.noop.biohack.lastSpo2Row
import com.noop.biohack.lastVitalsRow
import com.noop.data.DailyMetric
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * #1842: the shared vitals carry, beside the per-field [lastSpo2Row] and [lastSkinTempReadingRow].
 *
 * [lastVitalsRow]'s predicate is an OR across HRV / resting-HR / respiratory, so it selects the freshest
 * row having ANY of them — which can be a row whose `avgHrv` is null. The HRV card then read null and
 * printed "No data" while the Key Metrics tile, carrying a different row, showed a value on the same
 * screen. Same failure the SpO₂ and skin-temp twins were split out to fix.
 */
class LastHrvRowTest {

    private fun day(d: String, hrv: Double? = null, rhr: Int? = null, resp: Double? = null) =
        DailyMetric(deviceId = "my-whoop", day = d, restingHr = rhr, avgHrv = hrv, respRateBpm = resp)

    /** The reported shape: the freshest row has respiratory only, so the shared predicate picks it and
     *  its null avgHrv becomes "No data" — while a real HRV sits one row back. */
    @Test
    fun sharedPredicatePicksARowWithNoHrv() {
        val days = listOf(day("2026-09-01", hrv = 35.0, rhr = 58), day("2026-09-02", resp = 14.2))

        // The bug, pinned: lastVitalsRow selects the respiratory-only row and yields no HRV.
        assertEquals("2026-09-02", lastVitalsRow(days, todayKey = "2026-09-03")?.day)
        assertNull(lastVitalsRow(days, todayKey = "2026-09-03")?.avgHrv)
    }
}
