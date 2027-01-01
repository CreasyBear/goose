package com.noop.ui.recovery

import android.app.Application
import android.graphics.Insets
import android.view.View
import android.view.WindowInsets
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.noop.analytics.DaytimeStress
import com.noop.ui.StressPage
import com.noop.ui.StressRead
import com.noop.ui.VitalsScaffold
import com.noop.ui.designsystem.GooseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "en-rUS-w360dp-h800dp")
class VitalsPageTest {
    @get:Rule val compose = createComposeRule()

    @Test fun headersConsumeTheStatusBarOnceEvenInsideAnInsetParent() {
        lateinit var view: View
        var title by mutableStateOf("Health monitor")
        var parentInset by mutableStateOf(false)
        compose.setContent {
            view = LocalView.current
            GooseTheme {
                Box(if (parentInset) Modifier.statusBarsPadding() else Modifier) {
                    VitalsScaffold(title, onBack = {}) {}
                }
            }
        }
        compose.runOnIdle {
            val height = (32 * view.resources.displayMetrics.density).toInt()
            view.dispatchApplyWindowInsets(WindowInsets.Builder()
                .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, height, 0, 0))
                .setVisible(WindowInsets.Type.statusBars(), true).build())
        }
        for (page in listOf("Health monitor", "Stress", "Healthspan")) {
            for (padded in listOf(false, true)) {
                compose.runOnIdle {
                    title = page
                    parentInset = padded
                }
                val back = compose.onNodeWithContentDescription("Back").assertIsDisplayed().getUnclippedBoundsInRoot()
                val heading = compose.onNodeWithText(page).assertIsDisplayed().getUnclippedBoundsInRoot()
                assertEquals(32.dp, back.top)
                assertTrue(heading.top >= back.top)
            }
        }
    }

    @Test fun area5PlotsShareTheSessionClockAndKeepActivityHeartRateSeparateFromStress() {
        // Hourly fallback from spec/sample-person.json, daytimeStress runs and expected.area5.
        val zone = RecoveryPageFixture.zone
        fun second(hour: Int) = RecoveryPageFixture.date.atTime(hour, 0).atZone(zone).toEpochSecond()
        val hours = (4..21).map { hour ->
            val scored = hour in 8..13 || hour in 16..18
            DaytimeStress.HourPoint(hour, second(hour), level = if (scored) 1.5 else null,
                meanHr = when {
                    scored -> 60.0
                    hour == 19 -> 90.0
                    else -> null
                },
                rmssd = null, maskedForActivity = hour == 19)
        }
        val result = DaytimeStress.Result(hours, sustainedHigh = false, sustainedRun = 0, dayMean = 1.5,
            peak = null, activityMaskedHours = 1, timeline = emptyList())
        val day = second(4)..second(21)
        val read = StressRead("Sample · 2026-12-22 · Day-relative", mean = result.dayMean,
            note = "540 min measured · 0 min high", sample = true, timeZone = zone).withDayTraces(result, day)
        val heart = read.heart.single()
        assertEquals(9, read.levels.count { it.value != null })
        assertEquals(heart.map { it.atMs }, read.levels.map { it.atMs })
        for (hour in 14..15) {
            assertNull(read.levels.single { it.atMs == second(hour) * 1000 }.value)
            assertNull(heart.single { it.atMs == second(hour) * 1000 }.value)
        }
        assertNull(read.levels.single { it.atMs == second(19) * 1000 }.value)
        assertEquals(90.0, requireNotNull(heart.single { it.atMs == second(19) * 1000 }.value), 0.0)
        var shown by mutableStateOf(read)
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 1.3f)) {
                GooseTheme { VitalsScaffold("Stress", onBack = {}) { StressPage(shown) {} } }
            }
        }
        compose.onNodeWithContentDescription("1.5 / 3").assertExists()
        compose.onNodeWithText("540 min measured · 0 min high").assertExists()
        compose.onNodeWithText("Stress · 0–3").assertExists()
        compose.onNodeWithText("Heart rate · bpm").assertExists()
        for (label in listOf("04:00", "12:30", "21:00")) {
            val ticks = compose.onAllNodesWithText(label).assertCountEquals(2)
            assertEquals(ticks[0].getUnclippedBoundsInRoot().left, ticks[1].getUnclippedBoundsInRoot().left)
        }
        for (label in listOf("0", "1", "2", "3", "55", "75", "95")) compose.onNodeWithText(label).assertExists()
        compose.onNodeWithText("Gaps show missing readings or scores.", substring = true).assertExists()
        compose.runOnIdle {
            shown = StressRead("No stress readings in this session.", timeZone = zone).withDayTraces(null, day)
        }
        compose.onNodeWithTag("stress.plot").assertDoesNotExist()
        compose.onNodeWithTag("heart.plot").assertDoesNotExist()
        compose.onNodeWithText("540 min measured · 0 min high").assertDoesNotExist()
    }
}
