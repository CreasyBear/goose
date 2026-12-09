package com.noop.ui

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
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
import com.noop.ui.biohack.lanePeakLabel
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.MAJOR_HEADLINE_TAG
import com.noop.ui.designsystem.PkWaterfallLaneKind
import com.noop.ui.designsystem.PkWaterfallLaneModel
import com.noop.ui.designsystem.field.ThermalFluxEquilibriumField
import com.noop.ui.designsystem.keepClausesWhole
import com.noop.ui.nutrition.FoodDayMajorModel
import com.noop.ui.nutrition.foodDayComparison
import com.noop.ui.recovery.stressContextLine
import com.noop.ui.recovery.stressHighMinutesText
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
class R508CertificationFixesTest {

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

    @Test fun aLongComparisonDropsUnderTheHeadlineInsteadOfBeingCut() {
        for (s in listOf(1f, 1.3f)) {
            show(s) {
                GooseMajorInstrument(kicker = "BED BY", value = "9:36 PM", useMonumentOdometer = true,
                    comparison = "to wake 6:30 AM", plot = { Box(it) })
            }
            assertWhole("to wake 6:30 AM", "A-01 at ${s}x")
            val head = compose.onNodeWithTag(MAJOR_HEADLINE_TAG).fetchSemanticsNode().boundsInRoot
            val cmp = boundsOf("to wake 6:30 AM")
            assertTrue("A-01 at ${s}x: comparison stays inside the headline row", cmp.left >= head.left - 0.5f && cmp.bottom <= head.bottom + 0.5f)
        }
        // A short one still sits beside the number, flush right.
        show(1f) { GooseMajorInstrument(kicker = "SLEEP", value = "89", unit = "%", comparison = "of need", plot = { Box(it) }) }
        val head = compose.onNodeWithTag(MAJOR_HEADLINE_TAG).fetchSemanticsNode().boundsInRoot
        assertEquals("a short comparison is flush right", head.right, boundsOf("of need").right, 1f)
    }

    @Test fun theContextLineWrapsBetweenClausesAndIsNeverCut() {
        val line = "Asleep 7h 08m of 8h 00m needed · in bed 10:52 PM–⁠7:18 AM"
        val shown = keepClausesWhole(line)
        show(1.3f) { GooseMajorInstrument(kicker = "SLEEP VS NEED", value = "89", unit = "%", contextLine = line, plot = { Box(it) }) }
        assertWhole(shown, "A-03 at 1.3x")
        val layout = layoutOf(shown)
        assertTrue("A-03: two lines at most", layout.lineCount <= 2)
        for (l in 0 until layout.lineCount - 1) {
            assertTrue("A-03: line $l breaks inside a clause", shown.substring(0, layout.getLineEnd(l)).endsWith("· "))
        }
    }

    @Test fun theInOutShareRidesTheCaptionBelowAWideFigure() {
        for (s in listOf(1f, 1.3f)) {
            show(s) {
                ThermalFluxEquilibriumField(intakeKcal = 2_979f, burnKcal = 1_614f, figure = "+1,365",
                    caption = "in 2,979 logged · out 1,614 strap", modifier = Modifier.fillMaxWidth().height(260.dp))
            }
            val caption = "in 2,979 logged · out 1,614 strap · 65 : 35"
            assertWhole(caption, "A-04 at ${s}x")
            assertTrue("A-04 at ${s}x: the share sits under the figure", boundsOf("kcal").bottom <= boundsOf(caption).top + 0.5f)
        }
    }

    @Test fun foodNumbersAgreeWithWhatIsOnScreen() {
        val model = FoodDayMajorModel("2026-12-08", emptyList(), 1_979.4, 2_301.6, 1_598.0, null, null, 0L, 1_979.4)
        assertEquals("B-13: 2,302 − 1,979", "323 left of 2,302", foodDayComparison(model))
        assertEquals("21 over 1,958", foodDayComparison(model.copy(targetKcal = 1_958.4)))
    }

    @Test fun aSubstanceChipPrintsItsOwnPeakNotThePlotCeiling() {
        fun lane(unit: String, nominal: DoubleArray, chip: String) = PkWaterfallLaneModel(
            compoundId = "caffeine", compoundName = "Caffeine", kind = PkWaterfallLaneKind.SYSTEMIC_MASS, displayUnit = null,
            unitLabel = unit, scaleMax = 162.0, low = nominal, nominal = nominal, high = nominal, isCollapsed = false,
            cautionValue = null, scaleChipLabel = chip,
        )
        assertEquals("123 mg", lanePeakLabel(lane("mg", doubleArrayOf(0.0, 80.0, 123.2, 60.0), "≤162 mg")))
        assertEquals("2.4 mg", lanePeakLabel(lane("mg", doubleArrayOf(2.1, 2.4, 2.2), "≤5 mg")))
        assertNull("a lane that never rises has no peak", lanePeakLabel(lane("mg", doubleArrayOf(0.0, 0.0), "≤1 mg")))
    }

    @Test fun anUnscoredStressDaySaysWhyAndNeverPrintsZeroMinutes() {
        val unscored = DaytimeStress.Result(emptyList(), false, 0, null, null, activityMaskedHours = 3, highStressMinutes = 0)
        assertEquals("—", stressHighMinutesText(unscored))
        assertEquals("No scored hours · 3 h left out for activity · needs awake, still heart rate", stressContextLine(unscored))
        assertEquals("No scored hours · needs awake, still heart rate", stressContextLine(unscored.copy(activityMaskedHours = 0)))
        val scored = unscored.copy(dayMean = 1.2, highStressMinutes = 120)
        assertEquals("120m", stressHighMinutesText(scored))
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

    @Test fun theMomentumSlotSkipsWhatTheSleepRowOwns() {
        fun m(kind: String) = com.noop.core.CoreMomentum.Message(kind, "neutral", kind, "", null, null, null, null, null, null, null)
        val refused = listOf("bedtimeTarget", "sleepCatchUp", "recoveryRead", "healthAlert", "trainingSuggestion", "restDayNeeded",
            "hrvTrend", "stepsBelowUsual", "unknownCoachKind")
        assertEquals("goalCheckIn", com.noop.ui.goals.leadingMomentum(refused.map(::m) + m("goalCheckIn") + m("streak"))?.kind)
        assertNull(com.noop.ui.goals.leadingMomentum(refused.map(::m)))
        assertNull(com.noop.ui.goals.leadingMomentum(null))
    }

    private fun plan(today: String?, projected: Double?, burned: Map<String, Double>) = com.noop.core.CoreEnergyPlan.Plan(
        available = true, measuredMeanKcal = 2_379.0, allDaysMeanKcal = 2_379.0, measuredDays = 20, totalDays = 30,
        burnQuality = "measured", balanceIntakeDays = 15, balanceKcal = null, balanceLowKcal = null, balanceHighKcal = null,
        intakeDays = 15, balanceWindowDays = 28, thermicEffectKcal = null, todayIntakeKcal = null,
        todayProjectedBurnKcal = projected, todayBalanceKcal = null, todayVerdict = null, activity = "light",
        targetKgPerWeek = 0.0, dailyDeltaKcal = null, observedKcalPerKg = null, currentFormula = "mifflinStJeor",
        formulaTdeeKcal = 2_300.0, formulas = emptyList(), corridorKcal = emptyList(), corridorSpreadKcal = null,
        burnedByDay = burned, today = today,
    )

    @Test fun aClosedDaysBurnNeverTakesAnotherDaysFigures() {
        val summary = com.noop.core.CoreEnergyDetail.Summary("2026-12-09", 310.0, 40.0, 270.0, null, null, null, null,
            "strap", "strap", "high", "high", null)
        val detail = com.noop.core.CoreEnergyDetail.Detail("2026-12-09", "2026-12-09", listOf(summary), summary, emptyList(),
            emptyList(), null, null, "sevenDay", emptyList(), null, null)
        val p = plan("2026-12-09", 2_600.0, mapOf("2026-12-08" to 2_332.0, "2026-12-09" to 310.0))
        assertEquals("selected is another day: the day's own burn", 2_332.0, com.noop.ui.nutrition.measuredDayBurnKcal(detail, p, "2026-12-08")!!, 0.0)
        assertEquals(310.0, com.noop.ui.nutrition.measuredDayBurnKcal(detail, p, "2026-12-09")!!, 0.0)
        // A stale today key (Dec 8) must not take the plan's Dec 9 projection.
        val day = com.noop.ui.nutrition.resolveCanonicalDayEnergy(
            dayKey = "2026-12-08", todayKey = "2026-12-08",
            summary = com.noop.ui.nutrition.NutritionDaySummary("2026-12-08", 1_979.0, 144.0, 184.0, 67.0, null, null, emptyList(), null),
            energyPlan = p,
        )
        assertNull(day.projectedMidnightBurnKcal)
        assertEquals(2_332.0, day.burnKcal!!, 0.0)
        val today = com.noop.ui.nutrition.resolveCanonicalDayEnergy(
            dayKey = "2026-12-09", todayKey = "2026-12-09",
            summary = com.noop.ui.nutrition.NutritionDaySummary("2026-12-09", 0.0, 0.0, 0.0, 0.0, null, null, emptyList(), null),
            energyPlan = p,
        )
        assertEquals(2_600.0, today.projectedMidnightBurnKcal!!, 0.0)
    }
}
