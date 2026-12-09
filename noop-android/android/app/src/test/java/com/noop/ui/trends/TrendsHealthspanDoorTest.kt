package com.noop.ui.trends

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.foundation.lazy.rememberLazyListState
import com.noop.ui.designsystem.GooseChartRange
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
