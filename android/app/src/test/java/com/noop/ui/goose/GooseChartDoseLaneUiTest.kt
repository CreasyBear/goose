package com.noop.ui.goose

import com.noop.domain.ChartDoseMarkTarget
import com.noop.domain.ChartDoseMarks
import com.noop.domain.ChartMarkStyle
import com.noop.domain.ChartPoint
import com.noop.domain.DatasetKey
import com.noop.domain.GooseChartColorRole
import com.noop.domain.GooseChartSeries
import com.noop.domain.attachDoseMarks
import com.noop.domain.groupDosesByLocalDay
import com.noop.domain.openDoseEntryMark
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GoosePlotEntryMarks
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.PlotEntryMark
import com.noop.ui.designsystem.timeAt

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import com.noop.biohack.DoseEvent
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
class GooseChartDoseLaneUiTest {
    @get:Rule val compose = createComposeRule()

    private val zone = ZoneId.of("UTC")

    private fun dose(id: String, day: LocalDate, hour: Int, cid: String, name: String, mg: Double) = DoseEvent(
        id = id, compoundId = cid, compoundName = name, doseMg = mg,
        takenAtEpochSec = day.atTime(hour, 0).atZone(zone).toEpochSecond(), halfLifeHours = 5.0,
    )

    @Test fun tappingMarksOpensTheDoseOrTheDay() {
        val days = (0 until 7).map { LocalDate.of(2026, 11, 26).plusDays(it.toLong()) }
        val points = days.mapIndexed { i, d -> ChartPoint(xKey = d.toString(), xFraction = i / 6.0, day = d, value = 40.0 + i) }
        val series = GooseChartSeries(
            datasetKey = DatasetKey(sourceIdentity = "test", metricKey = "charge", windowKey = "7d", zoneId = "UTC", revision = 0L),
            kicker = "CHARGE",
            title = "Charge",
            unit = "%",
            markStyle = ChartMarkStyle.BAR,
            colorRole = GooseChartColorRole.PRIMARY,
            points = points,
        )
        val thu = days[0]
        val wed = days[6]
        val marks = ChartDoseMarks(
            firstDay = days.first(),
            lastDay = days.last(),
            dosesByDay = groupDosesByLocalDay(
                listOf(
                    dose("tz", thu, 8, "tirzepatide", "Tirzepatide", 5.0),
                    dose("cof", wed, 13, "caffeine", "Caffeine", 80.0),
                    dose("alc", wed, 19, "alcohol", "Alcohol", 14.0),
                ),
                zone,
            ),
            stepMarkers = emptyList(),
        )
        val opened = mutableListOf<ChartDoseMarkTarget>()
        // Drive the clock by hand so the press-scale spring cannot keep the idling check busy.
        compose.mainClock.autoAdvance = false
        try {
            // The marks attachDoseMarks builds, each at its day's instant on a week-long plot, in the lane a plot carries.
            val domain = 0L..6 * 86_400_000L
            val entries = attachDoseMarks(series, marks, GooseDateFormats()::weekdayDayMonth).entryMarks.map { PlotEntryMark(timeAt(it.fraction, domain), it.tapKey, it.description, it.entryIds) }
            compose.setContent {
                GooseTheme {
                    GoosePlotEntryMarks(domain, entries, onTap = { key -> openDoseEntryMark(key, marks) { opened += it } })
                }
            }
            compose.mainClock.advanceTimeBy(100)

            compose.onNodeWithContentDescription(
                GooseDateFormats().weekdayDayMonth(java.time.LocalDate.of(2026, 11, 26)),
                substring = true,
                useUnmergedTree = true,
            ).performClick()
            compose.mainClock.advanceTimeBy(1_000)
            compose.onNodeWithContentDescription(
                GooseDateFormats().weekdayDayMonth(java.time.LocalDate.of(2026, 12, 2)),
                substring = true,
                useUnmergedTree = true,
            ).performClick()
            compose.mainClock.advanceTimeBy(1_000)

            assertEquals(
                listOf(ChartDoseMarkTarget.Dose("tz", thu.toEpochDay()), ChartDoseMarkTarget.Day(wed.toEpochDay())),
                opened,
            )
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }
}
