package com.noop.ui

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.noop.analytics.DaytimeStress
import com.noop.core.Result
import com.noop.corebridge.FoodAdapter
import com.noop.readmodel.FoodDayState
import com.noop.readmodel.FoodEnergyRequest
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.recovery.stressContextLine
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** CERTIFICATION-R5 Bucket A (A-01 … A-06; A-07 is pinned in GoalPaceGoldenTest) on a 360 dp phone at 1.0x and 1.3x. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h780dp-xhdpi")
class DayFiguresRegressionTest {

    @get:Rule val compose = createComposeRule()

    private var body by mutableStateOf<(@Composable () -> Unit)?>(null)
    private var scale by mutableStateOf(1f)
    private var started = false

    private fun show(fontScale: Float, content: @Composable () -> Unit) {
        compose.runOnIdle { scale = fontScale; body = content }
        if (!started) {
            started = true
            compose.setContent {
                val base = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(base.density, scale)) {
                    GooseTheme { key(body) { body?.invoke() } }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun layoutOf(text: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().config
            .getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
        return layouts.single()
    }

    private fun boundsOf(text: String): Rect =
        compose.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    private fun assertWhole(text: String, case: String) {
        val layout = layoutOf(text)
        assertFalse("$case: '$text' runs out of lines", layout.multiParagraph.didExceedMaxLines)
        for (line in 0 until layout.lineCount) assertFalse("$case: '$text' is ellipsized", layout.isLineEllipsized(line))
        assertTrue("$case: '$text' ends past the screen", boundsOf(text).right <= compose.onRoot().fetchSemanticsNode().boundsInRoot.right + 0.5f)
    }

    @After
    fun tearDown() {
        FoodAdapter.resetForTest()
    }

    @Test fun foodNumbersAgreeWithWhatIsOnScreen() {
        val state = FoodDayState(
            generation = 1L,
            sourceRevision = 1L,
            dayISO = "2026-12-08",
            zoneID = "UTC",
            source = "core",
            missingReasons = emptyList(),
            mealIds = listOf("m1"),
            energyKcal = 1_979.4,
            proteinG = 144.0,
            goalKcal = 2_301.6,
            mealTimesSec = listOf(1_765_195_200L),
            fedState = listOf(0.0, 0.5),
            traceEpochSec = listOf(1_765_166_400L, 1_765_209_600L),
            eatenKcal = listOf(0.0, 1_979.4),
            burnedKcal = listOf(0.0, 1_598.0),
            complete = false,
            undoTokens = emptyList(),
        )
        for (fontScale in listOf(1f, 1.3f)) {
            show(fontScale) { FoodDayPage(state = state, send = {}) }
            assertWhole("Target 2,302 kcal", "scale=$fontScale")
        }
        val overTarget = state.copy(goalKcal = 1_958.4)
        show(1f) { FoodDayPage(state = overTarget, send = {}) }
        assertWhole("Target 1,958 kcal", "overTarget")
    }

    @Test fun anUnscoredStressDaySaysWhyAndNeverPrintsZeroMinutes() {
        val unscored = DaytimeStress.Result(emptyList(), false, 0, null, null, activityMaskedHours = 3, highStressMinutes = 0)
        assertEquals("No scored hours · 3 h left out for activity · needs awake, still heart rate", stressContextLine(unscored))
        assertEquals("No scored hours · needs awake, still heart rate", stressContextLine(unscored.copy(activityMaskedHours = 0)))
        val scored = unscored.copy(dayMean = 1.2, highStressMinutes = 120)
        assertNull(stressContextLine(scored))
        assertEquals("High for 2h in a row", stressContextLine(scored.copy(sustainedHigh = true, sustainedRun = 2)))
    }

    // ---- Round 3: the 00:00–04:00 seam (A-R2-01, A-R2-02) ------------------------------------------------------

    @Test fun theLedgerAsOfTheLogicalDayIgnoresANewerCalendarDay() {
        val ledger = com.noop.core.CoreSleepDebt.Ledger(
            nightCount = 14, onTarget = false, isDebt = true, deltas = emptyList(), headline = "≈30m", tag = "sleep debt",
            read = "", balanceText = "−30m", needText = "8h 00m", tone = "warning", balanceMin = -30.0, needMin = 480.0,
            balanceByDay = listOf(
                com.noop.core.CoreSleepDebt.DayBalance("2026-12-08", -54.0, 480.0, 14),
                com.noop.core.CoreSleepDebt.DayBalance("2026-12-09", -30.0, 480.0, 14),
            ),
        )
        val tuesday = ledger.asOf(java.time.LocalDate.of(2026, 12, 8))!!
        assertEquals(-54.0, tuesday.balanceMin, 0.0)
        assertEquals("−54m", tuesday.balanceText)
        assertEquals("8h 54m", com.noop.core.CoreSleepDebt.duration(tuesday.needMin - tuesday.balanceMin))
        assertEquals(-30.0, ledger.asOf(java.time.LocalDate.of(2026, 12, 9))!!.balanceMin, 0.0)
    }

    @Test fun aClosedDaysBurnNeverTakesAnotherDaysFigures() = runBlocking {
        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.runtimeCall = { op, args ->
            val req = JSONObject(args)
            when (op) {
                "food.day" -> {
                    val d = req.optString("day")
                    if (d == "2026-12-08") {
                        """{"day":"2026-12-08","meals":[{"kind":"lunch","start":1765195200,"entries":[]}],"totals":{"energy_kcal":1979.0}}"""
                    } else {
                        """{"day":"2026-12-09","meals":[],"totals":{}}"""
                    }
                }
                "energy.detail" ->
                    """{"today":"2026-12-09","day":"2026-12-09","selected":{"day":"2026-12-09","total":310.0,"source":"strap"},"summaries":[{"day":"2026-12-09","total":310.0,"source":"strap"}]}"""
                "energy.plan" ->
                    """{"available":true,"today":"2026-12-09","todayProjectedBurnKcal":2600.0,"burnedByDay":{"2026-12-08":2332.0,"2026-12-09":310.0}}"""
                else -> """{}"""
            }
        }

        // Closed past day (Dec 8) takes its own 2,332 kcal burn and NEVER inherits Dec 9's 2,600 kcal projection.
        val closedRes = FoodAdapter.foodEnergy(
            FoodEnergyRequest(
                generation = 1L,
                sessionId = "live:1",
                sourceRevision = 1L,
                nowSec = 1_765_270_000L,
                dayISO = "2026-12-08",
                zoneID = "UTC",
                profileId = "default",
                comparisonDayISO = null,
            ),
        )
        assertTrue(closedRes is Result.Ok)
        val closed = (closedRes as Result.Ok).value
        assertEquals(2_332.0, closed.measuredKcal!!, 0.0)
        assertEquals(2_332.0, closed.expendedKcal!!, 0.0)
        assertNull(closed.predictedKcal)

        // Today (Dec 9) exposes 310 measured so far and 2,600 projected whole-day burn.
        val todayRes = FoodAdapter.foodEnergy(
            FoodEnergyRequest(
                generation = 1L,
                sessionId = "live:1",
                sourceRevision = 1L,
                nowSec = 1_765_270_000L,
                dayISO = "2026-12-09",
                zoneID = "UTC",
                profileId = "default",
                comparisonDayISO = null,
            ),
        )
        assertTrue(todayRes is Result.Ok)
        val today = (todayRes as Result.Ok).value
        assertEquals(310.0, today.measuredKcal!!, 0.0)
        assertEquals(2_600.0, today.predictedKcal!!, 0.0)
    }
}
