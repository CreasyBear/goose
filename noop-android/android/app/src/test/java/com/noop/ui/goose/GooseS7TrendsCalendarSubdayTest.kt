package com.noop.ui.goose

import com.noop.ui.biohack.*
import com.noop.biohack.DoseEvent
import com.noop.biohack.pk.PkCompoundCatalog
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test fun decemberGridFetchesThroughThirdOfJanuary() {
        val (start, end) = pkCalendarFetchWindow(YearMonth.of(2026, 12))
        // December 2026 starts on a Tuesday and ends on a Thursday: the grid runs Mon 30 Nov to Sun 3 Jan.
        assertEquals(LocalDate.of(2026, 11, 23), start)
        assertEquals(LocalDate.of(2027, 1, 3), end)
    }

    @Test fun decemberModelShowsRealThirdOfJanuaryDose() {
        val jan3 = dose("d-jan3", LocalDate.of(2027, 1, 3), 8, "caffeine", "Caffeine", 80.0)
        val model = buildPkCalendarMonthModel(
            yearMonth = YearMonth.of(2026, 12),
            allDoses = listOf(jan3),
            activeSchedules = emptyList(),
            catalog = PkCompoundCatalog.ALL,
            selectedCompoundIds = emptySet(),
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

    @Test fun overlaidColumnsShareOneFieldForEveryCompound() {
        val cols = GoosePkVerticalWaterfallMath.resolveOverlaidColumns(360f, 4)
        assertTrue(cols.overlaid)
        assertEquals(4, cols.visibleLanes)
        assertEquals(cols.gutterLeft - cols.fieldLeft, cols.laneW, 0.001f)
    }

    @Test fun readoutNamesTheDosesOfTheScrubbedDay() {
        val day = LocalDate.of(2026, 11, 26)
        val marks = ChartDoseMarks(
            firstDay = day.minusDays(6),
            lastDay = day,
            dosesByDay = groupDosesByLocalDay(
                listOf(dose("a", day, 8, "caffeine", "Caffeine", 80.0), dose("b", day.minusDays(1), 9, "caffeine", "Caffeine", 40.0)),
                zone,
            ),
            stepMarkers = emptyList(),
        )
        val base = ScrubReadout(primaryLabel = "Thu 26 Nov", contextLabel = "", valueText = "44%")
        val out = enrichReadoutWithDoses(base, ChartPoint(xKey = "k", xFraction = 1.0, day = day, value = 44.0), marks)
        assertTrue(out.contextLabel, out.contextLabel.contains("80"))
        assertTrue(!out.contextLabel.contains("40"))
    }

    @Test fun markOpensDoseWhenAloneAndDayWhenSeveral() {
        val day = LocalDate.of(2026, 11, 26)
        val one = dose("a", day, 8, "caffeine", "Caffeine", 80.0)
        val two = dose("b", day, 9, "alcohol", "Alcohol", 14.0)
        assertEquals(ChartDoseMarkTarget.Dose("a", day.toEpochDay()), resolveChartDoseMarkTarget(day, listOf(one)))
        assertEquals(ChartDoseMarkTarget.Day(day.toEpochDay()), resolveChartDoseMarkTarget(day, listOf(one, two)))
        assertNull(resolveChartDoseMarkTarget(day, emptyList()))
    }

    @Test fun footnoteIsOneLine() {
        assertEquals("Estimates · each curve as a share of its own peak", pkWaterfallFootnote(null, false))
        assertTrue(pkWaterfallFootnote("model caveat", true).contains("without an amount"))
    }
}
