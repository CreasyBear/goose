package com.noop.ui.sleep

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.noop.core.CoreRead
import com.noop.core.CoreSleepDebt
import com.noop.core.CoreSleepEpochs
import com.noop.ui.SleepStateReducer
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.glossary.GooseGlossary
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp-280dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class R4SleepNightPolishTest {

    @get:Rule val compose = createComposeRule()

    @Test
    fun sleepNightPageLabelsOvernightHrStripAndFormatsSleepDebtWithoutDoublingWord() {
        val date = LocalDate.of(2026, 12, 3)
        val start = date.minusDays(1).atTime(22, 30).toEpochSecond(ZoneOffset.UTC)
        val end = date.atTime(6, 30).toEpochSecond(ZoneOffset.UTC)
        val stages = listOf(
            CoreRead.Night.Stage("light", start, start + 3600L),
            CoreRead.Night.Stage("deep", start + 3600L, start + 10800L),
            CoreRead.Night.Stage("rem", start + 10800L, end),
        )
        val night = CoreRead.Night(start, end, 0.94, 50, 65.0, false, stages)
        val hrPoints = (0..16).map { i -> CoreRead.HeartPoint(start + i * 1800L, if (i == 6) 49.0 else 58.0) }
        val epochs = CoreSleepEpochs.Night(
            startTs = start,
            endTs = end,
            epochS = 1800,
            n = 16,
            source = "fixture",
            method = "v3",
            engine = 3,
            state = "scored",
            sidecar = "none",
            stage = List(16) { 1 },
            kind = List(16) { 2 },
            confQ = List(16) { 95 },
            motion = List(16) { 0.02 },
            band = List(16) { null },
            hr = List(16) { i -> if (i == 6) 49.0 else 58.0 },
            rsa = List(16) { 35.0 },
            skinC = List(16) { 33.1 },
        )
        val day = CoreRead.parseDay("""{"day":"2026-12-03","rest":88,"sleepMinutes":450}""")
        val debt = CoreSleepDebt.Ledger(
            nightCount = 7,
            onTarget = false,
            isDebt = true,
            deltas = listOf(-82.0),
            headline = "Sleep debt",
            tag = "Debt",
            read = "1h 22m behind target",
            balanceText = "1h 22m",
            needText = "8h 20m",
            tone = "behind",
            balanceMin = -82.0,
            needMin = 500.0,
        )
        val snapshot = GooseSleepSnapshot(date, day, night, emptyList(), emptyList(), hrPoints, null, epochs = epochs, sleepDebt = debt)
        val state = SleepStateReducer.reduce(false, date, day, night)

        compose.setContent {
            GooseTheme {
                Column(Modifier.fillMaxSize()) {
                    SleepNightPage(
                        selectedDate = date,
                        sleepState = state,
                        matchedData = snapshot,
                        wakeGroup = null,
                        onEditNight = {},
                        onAddNap = {},
                        hasUndo = false,
                        onUndo = {},
                        onOpenMetric = { _, _ -> },
                        onOpenSection = {},
                        onOpenHistory = {},
                    )
                }
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("Overnight HR · lowest 49 bpm").assertExists()
        compose.onNodeWithText("Lowest HR ", substring = true).assertExists()
        compose.onNodeWithText(GooseGlossary.SLEEP_DEBT).assertExists()
        compose.onNodeWithText("1h 22m").assertExists()
        compose.onNodeWithText("1h 22m debt").assertDoesNotExist()
    }
}
