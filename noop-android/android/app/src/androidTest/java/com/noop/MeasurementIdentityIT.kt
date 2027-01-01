package com.noop

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import com.noop.corebridge.MetricHistoryAdapter
import com.noop.corebridge.MetricHistoryQuery
import com.noop.corebridge.MetricReading
import com.noop.readmodel.MetricId
import com.noop.ui.MetricHistoryRead
import com.noop.ui.MetricPage
import com.noop.ui.MetricPageIntent
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.trends.GooseMetricKey
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class MeasurementIdentityIT {
    @get:Rule val compose = createComposeRule()

    @Test fun stressUsesMeasuredDayMeanWithoutRescalingOrFillingGaps() = runBlocking {
        val assets = InstrumentationRegistry.getInstrumentation().targetContext.assets
        val fixture = assets.open("sample-person.json").bufferedReader().use { JSONObject(it.readText()) }
        val day = LocalDate.parse(fixture.getString("day"))
        val expected = fixture.getJSONObject("expected").getJSONObject("area5")
            .getJSONObject("daytimeStress").getDouble("dayMean")
        val query = MetricHistoryQuery(MetricId.Stress, "/3", "sample", day, ZoneId.of("Australia/Perth"), 7)
        val points = MetricHistoryAdapter.stressSeries(query.start, day, day) {
            when (it) {
                day -> expected
                day.minusDays(1) -> 0.0
                day.minusDays(2) -> Double.NaN
                day.minusDays(3) -> 50.0
                else -> null
            }
        }
        val read = MetricHistoryAdapter.metricHistory(query, points, emptyMap(), emptySet(), null)
        assertEquals(7, read.slots.size)
        assertEquals(2, read.slots.count { it.reading != null })
        assertEquals(1.5, read.slots.last().reading!!.value, 0.0)
        assertEquals("1.5 / 3.0", GooseMetricKey.Stress.formatValue(read.slots.last().reading!!.value))
        assertTrue(read.slots.last().reading!!.open)
        assertEquals(0.0, read.slots[5].reading!!.value, 0.0)
        assertNull(read.slots[4].reading)
        assertNull(read.changeFromWeek)
        assertTrue(runCatching { query.copy(unit = "/100") }.isFailure)
    }

    @Test fun oneSlotPerCivilDateAcrossClockChangeEvenAfterReplay() {
        val end = LocalDate.of(2026, 11, 2)
        val query = MetricHistoryQuery(MetricId.Hrv, "ms", "sample", end, ZoneId.of("America/New_York"), 7)
        val imported = MetricReading(end.minusDays(1), 86.0, "imported", alsoFrom = "strap")
        val read = MetricHistoryAdapter.metricHistory(query, listOf(
            imported.copy(day = query.start.minusDays(1)), imported, imported, imported.copy(day = end.plusDays(1)),
        ), mapOf(imported.day to 76.0), setOf(imported.day), 79.0)
        assertEquals(query, read.query)
        assertEquals((6L downTo 0L).map(end::minusDays), read.slots.map { it.day })
        assertEquals(listOf(imported), read.slots.mapNotNull { it.reading })
        assertTrue(read.slots[5].dose)
        assertEquals(76.0, read.slots[5].recovery!!, 0.0)
        assertNull(read.slots.last().reading)
        assertNull(read.changeFromWeek)
    }

    @Test fun missingAnchorDoesNotBorrowPreviousDayAndRangeEmitsIntent() {
        val end = LocalDate.of(2026, 12, 22)
        val read = MetricHistoryRead(
            MetricId.Hrv, "HRV", "ms", "Tue 22 Dec", end, false, 7, listOf(7, 14, 30, 90),
            MetricHistoryRead.State.Ready, slots = (6L downTo 0L).map { offset ->
                val day = end.minusDays(offset)
                val value = 86.0.takeIf { offset == 1L }
                MetricHistoryRead.Slot(day, day.toString(), value, value?.let { "86" },
                    value?.let { "86 ms" }, "Sample data", false)
            },
        )
        var sent: MetricPageIntent? = null
        compose.setContent { GooseTheme { MetricPage(read) { sent = it } } }
        compose.onNodeWithText("No reading").assertExists()
        compose.onNodeWithText("14 days").performClick()
        compose.runOnIdle { assertEquals(MetricPageIntent.Range(14), sent) }
    }
}
