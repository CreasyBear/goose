package com.noop.ui.goose


import com.noop.ui.recovery.GooseSpo2Data
import com.noop.data.DailyMetric
import com.noop.data.WhoopRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class GooseNightSpo2CarryTest {
    private val night = LocalDate.of(2026, 12, 4)

    @Test fun staleComputedDailyNeverWinsOrBorrowsImportProvenance() {
        val day = "2025-02-10"
        val stale = DailyMetric("whoop-SYNTH01-noop", day, spo2Pct = 95.0)
        val canonical = DailyMetric("my-whoop", day, restingHr = 51)
        val mixed = WhoopRepository.mergeDaily(listOf(canonical), listOf(stale)).single()
        val hc = mapOf(day to 98.0)
        for (row in listOf(stale, mixed)) {
            assertEquals(GooseSpo2Data.ResolvedDaySpo2.HealthConnect(98.0), GooseSpo2Data.resolveDaySpo2(day, row, hc))
            assertEquals(GooseSpo2Data.ResolvedDaySpo2.Absent, GooseSpo2Data.resolveDaySpo2(day, row, emptyMap()))
        }
        val calibrated = WhoopRepository.mergeDaily(listOf(canonical.copy(spo2Pct = 97.0)), listOf(stale)).single()
        assertEquals(GooseSpo2Data.ResolvedDaySpo2.WhoopCsv(97.0), GooseSpo2Data.resolveDaySpo2(day, calibrated, hc))
    }

    @Test fun healthConnectCarriesSevenDaysButComputedAndInvalidReadingsDoNotCarry() {
        val stale = DailyMetric("whoop-SYNTH01-noop", night.toString(), spo2Pct = 95.0)
        val sevenDaysAgo = night.minusDays(7).toString()
        val invalidSameDay = night.toString() to Double.NaN
        assertEquals(
            GooseSpo2Data.ResolvedDaySpo2.HealthConnect(98.0, ageDays = 7),
            GooseSpo2Data.resolveNightSpo2(night, listOf(stale), mapOf(sevenDaysAgo to 98.0, invalidSameDay)),
        )
        assertEquals(
            GooseSpo2Data.ResolvedDaySpo2.Absent,
            GooseSpo2Data.resolveNightSpo2(night, listOf(stale), mapOf(night.minusDays(8).toString() to 98.0, invalidSameDay)),
        )
    }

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
