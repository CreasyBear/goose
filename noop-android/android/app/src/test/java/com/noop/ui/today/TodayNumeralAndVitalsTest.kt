package com.noop.ui.today

import android.app.Application
import android.content.Context
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseMissing
import com.noop.biohack.format.efficient
import com.noop.data.BaselineHrvMs
import com.noop.data.TodayBaselines
import com.noop.prefs.NoopPrefs
import com.noop.ui.designsystem.GooseNumeralStyle
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.ProvideGooseNumeralStyle
import com.noop.ui.designsystem.components.GooseDialBand
import com.noop.ui.designsystem.components.GooseShown
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class TodayNumeralAndVitalsTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule
    val compose = createComposeRule()

    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun resetPrefs() {
        NoopPrefs.of(ctx).edit().clear().commit()
    }

    @Test
    fun numeralStylePreferenceDefaultsDotMatrixAndSwitchingPreservesScrollPosition(): Unit = runBlocking {
        assertFalse("Default numeral preference must be DOT_MATRIX (tabular=false)", NoopPrefs.numeralStyleTabular(ctx))
        assertFalse(NoopPrefs.numeralStyleTabularFlow(ctx).first())

        NoopPrefs.setNumeralStyleTabular(ctx, true)
        assertTrue(NoopPrefs.numeralStyleTabular(ctx))
        assertTrue(NoopPrefs.numeralStyleTabularFlow(ctx).first())

        var face by mutableStateOf(GooseNumeralStyle.DOT_MATRIX)
        val listState = LazyListState(firstVisibleItemIndex = 0, firstVisibleItemScrollOffset = 24)
        val model = TodayGolden.model(TodayTestDay.golden("00_zero_compounds"))
        compose.setContent {
            GooseTheme {
                ProvideGooseNumeralStyle(face) { GooseTodayScreen(model = model, listState = listState, onEvent = {}, choices = null) }
            }
        }
        compose.waitForIdle()
        assertEquals(24, listState.firstVisibleItemScrollOffset)
        val recovery = hasContentDescription("Recovery, 71", substring = true)
        compose.onNode(recovery, useUnmergedTree = true).assertExists()

        compose.runOnIdle { face = GooseNumeralStyle.TABULAR }
        compose.waitForIdle()
        assertEquals("Switching numeral face must preserve scroll index", 0, listState.firstVisibleItemIndex)
        assertEquals("Switching numeral face must preserve scroll offset", 24, listState.firstVisibleItemScrollOffset)
        compose.onNode(recovery, useUnmergedTree = true).assertExists()
    }

    private val golden = TodayTestDay.golden("00_zero_compounds")

    private fun facts(recovery: Double?, hrv: Double?, nights: Int, week: TodayWeek? = null, baseline: Double? = 75.0): TodayFacts {
        val read = TodayGolden.snapshot(golden).let {
            it.copy(
                day = it.day!!.copy(charge = recovery, hrv = hrv, sleepMinutes = 468.0, efficiency = 0.94, effort = 60.0, recoveryBand = "green"),
                calibrationStatus = GooseCalibrationStatus(nights), typedBaselines = TodayBaselines(hrvRmssdMs = baseline?.let(::BaselineHrvMs)),
            )
        }
        return TodayGolden.facts(golden, read, reads = TodayReads(week = week?.let { TodayAnswer.Known(it) } ?: TodayAnswer.Loading))
    }

    private fun GooseShown.text(): String? = (this as? GooseShown.Value)?.readout?.text

    /**
     * A calibrated day prints its numbers and how far the HRV is from the seven days before. With too few of those days it says how many
     * there are, and never a difference. Under four nights Recovery is withheld on the dial.
     */
    @Test
    fun todayV2VitalAndTelemetryBuildersHonorCalibrationBaselineDeltasAndSdnnIsolationWithNegativeControl() {
        val calibrated = facts(86.0, 84.0, nights = 14)
        assertEquals("86%", TodayMetrics.recovery(calibrated).text())
        assertEquals(GooseDialBand.High, TodayMetrics.band(calibrated.snapshot!!))
        val rows = TodayMetrics.rows(calibrated).associateBy { it.kind }
        assertEquals("7h 48m", rows.getValue(TodayMetricKind.Sleep).shown.text())
        assertEquals(GooseFormatter.efficient(94.0), rows.getValue(TodayMetricKind.Sleep).note)
        assertEquals("12.6", rows.getValue(TodayMetricKind.Strain).shown.text())
        assertEquals("84 ms", rows.getValue(TodayMetricKind.Hrv).shown.text())
        assertEquals("+9 vs 7 days", rows.getValue(TodayMetricKind.Hrv).note)

        // No average from the core: the row says what is missing, once the days are counted.
        fun note(week: TodayWeek?) = TodayMetrics.rows(facts(86.0, 84.0, nights = 14, week = week, baseline = null)).single { it.kind == TodayMetricKind.Hrv }.note
        assertNull(note(null))
        assertEquals(GooseMissing.TooFewNights(2, 4).text, note(TodayWeek(recoveryDays = 2, hrvDays = 2, strainDays = 5, needed = 4)))

        val early = facts(86.0, 84.0, nights = 1)
        assertEquals("never a number at night 1", GooseShown.Missing(GooseMissing.TooFewNights(1, 4)), TodayMetrics.recovery(early))
        assertEquals("and no band", GooseDialBand.Words("Recovery"), TodayMetrics.band(early.snapshot!!))
        assertNull("and nothing to compare", TodayMetrics.comparison(early))
    }
}
