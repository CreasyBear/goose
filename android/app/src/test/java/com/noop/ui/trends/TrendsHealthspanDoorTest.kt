package com.noop.ui.trends

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.foundation.lazy.rememberLazyListState
import com.noop.domain.GooseChartRange
import com.noop.analytics.VitalBands
import com.noop.core.CoreUsualRange.Range
import com.noop.prefs.TemperatureUnit
import com.noop.ui.HealthMonitorReducer
import com.noop.ui.Vital
import com.noop.ui.VitalDirection
import com.noop.ui.recovery.MonitorVitals
import com.noop.ui.recovery.RecoveryPageFixture
import com.noop.ui.designsystem.GooseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Trends tab's "More" group carries the Healthspan door, and a tap reaches the route callback. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "en-rUS-w411dp-h857dp")
class TrendsHealthspanDoorTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun healthEntryKeepsTheCountAndNamesFavourableReadings() {
        val day = RecoveryPageFixture.date
        val row = RecoveryPageFixture.row(82.0)
        val ranges = mapOf(
            "hrv" to Range.Own(66.0, 86.0, 28), "restingHr" to Range.Own(52.0, 57.0, 28),
            "respRate" to Range.Own(13.5, 14.8, 28), "skinTemp" to Range.Own(-0.2, 0.2, 28),
            "spo2" to Range.General(95.0, 100.0),
        )
        val health = MonitorVitals(day, row, ranges)
        val vitals = health.items.map {
            Vital(key = it.metric.name, label = it.name, unit = "", value = it.evaluation.value, readingDay = day.toString(),
                format = Double::toString, missingCaption = "No data", metricColor = Color.White,
                banding = VitalBands.Result(VitalBands.Band.IN_RANGE, VitalBands.Basis.PERSONAL, 28))
        }
        fun model(items: List<Vital>) = HealthMonitorReducer.evaluate(day, emptyList(), items, true, temp = TemperatureUnit.CELSIUS)
        val all = model(vitals)
        assertEquals("5 of 5 in range or better", trendsHealthSummary(all, health))
        val edge = MonitorVitals(day, row.copy(hrv = 86.0), ranges)
        assertEquals("5 of 5 in range", trendsHealthSummary(all, edge))
        val onEdge = model(vitals.map { if (it.key == "Hrv") it.copy(value = 86.0) else it })
        assertEquals("5 of 5 in range", trendsHealthSummary(onEdge, edge))
        assertEquals("5 of 5 in range", trendsHealthSummary(onEdge, health))
        val favourable = vitals.first().copy(direction = VitalDirection.FAVORABLE)
        assertEquals("1 of 1 in range or better", trendsHealthSummary(model(listOf(favourable)), null))
        val carried = vitals.first().copy(readingDay = day.minusDays(1).toString())
        assertEquals("1 of 1 in range", trendsHealthSummary(model(listOf(carried)), health))
        assertEquals("3 of 14 nights", trendsHealthSummary(all.copy(warmingUpBaselineNights = 3), health))
        assertEquals(null, trendsHealthSummary(model(emptyList()), health))
    }

    @Test
    fun theHealthspanRowOpensTheHealthspanRoute() {
        var opened = 0
        compose.setContent {
            GooseTheme {
                TrendsTabContent(
                    listState = rememberLazyListState(),
                    metricKicker = "Recovery", headline = "64", headlineUnit = "%", windowCaption = "7 days",
                    isZoomed = false, onReset = {}, onSelectMetric = {},
                    ranges = listOf(GooseChartRange.D7), selectedRange = GooseChartRange.D7, onSelectRange = {},
                    chart = { Box(it) }, figures = emptyList(), rows = emptyList(),
                    more = listOf(TrendsDoor("Health Monitor", "—") {}, healthspanDoor { opened++ }),
                )
            }
        }
        // B-21: the door's title is `Healthspan`, and what it holds is its subtitle.
        compose.onNodeWithText("Pace of aging & rhythm").assertExists()
        compose.onNodeWithText("Healthspan").performScrollTo().performClick()
        assertEquals(1, opened)
    }

    @Test
    fun healthspanMeasuresCrossLinkOnlyToMetricsTrendsHas() {
        assertEquals(GooseMetricKey.RestingHr, GooseMetricKey.forHealthspanComponent("restingHR"))
        assertEquals(GooseMetricKey.Sri, GooseMetricKey.forHealthspanComponent("sleepConsistency"))
        assertEquals(null, GooseMetricKey.forHealthspanComponent("vo2max"))
    }
}
