package com.noop.ui.goose


import com.noop.ui.recovery.GooseSpo2Data
import com.noop.data.DailyMetric
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class GooseNightSpo2CarryTest {
    private val night = LocalDate.of(2026, 12, 4)

    @Test fun importedValueFromEarlierCarriesItsAge() {
        val rows = listOf(DailyMetric(deviceId = "my-whoop", day = "2026-12-01", spo2Pct = 96.0))
        val r = GooseSpo2Data.resolveNightSpo2(night, rows, emptyMap())
        assertEquals(3, (r as GooseSpo2Data.ResolvedDaySpo2.WhoopCsv).ageDays)
    }

    @Test fun thisNightsValueHasNoAgeAndTooOldIsAbsent() {
        val same = listOf(DailyMetric(deviceId = "my-whoop", day = "2026-12-04", spo2Pct = 96.0))
        assertEquals(0, (GooseSpo2Data.resolveNightSpo2(night, same, emptyMap()) as GooseSpo2Data.ResolvedDaySpo2.WhoopCsv).ageDays)
        val old = listOf(DailyMetric(deviceId = "my-whoop", day = "2026-11-20", spo2Pct = 96.0))
        assertTrue(GooseSpo2Data.resolveNightSpo2(night, old, emptyMap()) === GooseSpo2Data.ResolvedDaySpo2.Absent)
    }
}
