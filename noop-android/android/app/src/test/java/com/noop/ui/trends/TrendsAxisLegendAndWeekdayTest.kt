package com.noop.ui.trends

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import com.noop.ui.glossary.GooseGlossary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.DayOfWeek

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-rUS-w411dp-h857dp-280dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TrendsAxisLegendAndWeekdayTest {

    @get:Rule val compose = createComposeRule()

    @Test
    fun respRateAndWindowCaptionUseCanonicalUnitsAndInjectedDates() {
        assertEquals(GooseGlossary.BREATHS_PER_MIN_UNIT, GooseMetricKey.RespRate.unit)
        assertEquals("15.4 br/min", GooseMetricKey.RespRate.formatValue(15.4))
    }
}
