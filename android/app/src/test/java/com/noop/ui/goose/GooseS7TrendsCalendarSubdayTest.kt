package com.noop.ui.goose

import com.noop.domain.ChartDoseMarkTarget
import com.noop.domain.resolveChartDoseMarkTarget

import com.noop.ui.biohack.*
import com.noop.biohack.DoseEvent
import com.noop.biohack.pk.ClinicalCatalog
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GooseS7TrendsCalendarSubdayTest {
    private val zone = ZoneId.of("Australia/Sydney")

    private fun dose(id: String, day: LocalDate, hour: Int, compoundId: String, name: String, mg: Double) = DoseEvent(
        id = id,
        compoundId = compoundId,
        compoundName = name,
        doseMg = mg,
        takenAtEpochSec = day.atTime(hour, 0).atZone(zone).toEpochSecond(),
        halfLifeHours = 5.0,
    )

    @Test fun decemberModelShowsRealThirdOfJanuaryDose() {
        val jan3 = dose("d-jan3", LocalDate.of(2027, 1, 3), 8, "caffeine", "Caffeine", 80.0)
        val model = buildPkCalendarMonthModel(
            yearMonth = YearMonth.of(2026, 12),
            allDoses = listOf(jan3),
            activeSchedules = emptyList(),
            catalog = ClinicalCatalog.ALL,
            selectedFilterIds = emptySet(),
            zone = zone,
        )
        val cell = model.weeks.flatMap { it.days }.single { it.date == LocalDate.of(2027, 1, 3) }
        assertEquals(listOf("d-jan3"), cell.doses.map { it.id })
    }

    @Test fun pageTrailRoundTripsTabAndDay() {
        val raw = encodePkPageTrailEntry(GoosePkTab.CALENDAR, LocalDate.of(2026, 12, 2))
        assertEquals(GoosePkTab.CALENDAR to LocalDate.of(2026, 12, 2), decodePkPageTrailEntry(raw))
        assertNull(decodePkPageTrailEntry("NOPE@1"))
    }

    @Test fun markOpensDoseWhenAloneAndDayWhenSeveral() {
        val day = LocalDate.of(2026, 11, 26)
        val one = dose("a", day, 8, "caffeine", "Caffeine", 80.0)
        val two = dose("b", day, 9, "alcohol", "Alcohol", 14.0)
        assertEquals(ChartDoseMarkTarget.Dose("a", day.toEpochDay()), resolveChartDoseMarkTarget(day, listOf(one)))
        assertEquals(ChartDoseMarkTarget.Day(day.toEpochDay()), resolveChartDoseMarkTarget(day, listOf(one, two)))
        assertNull(resolveChartDoseMarkTarget(day, emptyList()))
    }
}
