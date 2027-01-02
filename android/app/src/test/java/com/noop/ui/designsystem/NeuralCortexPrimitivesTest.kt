package com.noop.ui.designsystem

import com.noop.ui.presenter.GooseTab

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.click
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.State
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkDoseInput
import com.noop.ui.designsystem.field.AdjustedInterferometerEffect
import com.noop.ui.designsystem.field.CausalInterferometer
import com.noop.ui.designsystem.field.EffectSignalTone
import com.noop.ui.designsystem.field.FIELD_NORMALIZE_CLAMP
import com.noop.ui.designsystem.field.FIELD_SAMPLE_COUNT
import com.noop.ui.designsystem.field.FIELD_WEEKLY_WEIGHT
import com.noop.ui.designsystem.field.FieldFocusState
import com.noop.ui.designsystem.field.INTERFEROMETER_MIN_NIGHTS
import com.noop.ui.designsystem.field.InterferometerTabSeries
import com.noop.ui.designsystem.field.MetricPolarity
import com.noop.ui.designsystem.field.PkFieldChannel
import com.noop.ui.designsystem.field.PkFieldSeries
import com.noop.ui.designsystem.field.PkFieldBuilder
import com.noop.ui.designsystem.field.SpectralField
import com.noop.ui.designsystem.field.ThermalFluxField
import com.noop.ui.designsystem.field.rememberFieldClock
import com.noop.ui.designsystem.field.collidesWithVerticalRule
import com.noop.ui.designsystem.field.computeAdjustedInterferometerEffects
import com.noop.ui.designsystem.field.computeEquilibriumRatio
import com.noop.ui.designsystem.field.computeWelchEffect
import com.noop.ui.designsystem.field.evaluateFluxLinearAt
import com.noop.ui.designsystem.field.evaluateFluxStepAt
import com.noop.ui.designsystem.field.evaluateSilvermanKde
import com.noop.ui.designsystem.field.resolveEffectToneColor
import com.noop.ui.designsystem.field.resolveFluxBurnCurve
import com.noop.ui.designsystem.field.resolveFluxIntakeCurve
import com.noop.ui.designsystem.field.resolveNonCollidingPeakLeft
import com.noop.ui.designsystem.field.silvermanBandwidth
import java.time.ZoneOffset
import java.util.Random
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp")
class NeuralCortexPrimitivesTest {

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    // ---- 1. CausalInterferometer ----------------------------------------------------------------------------

    @Test
    fun welchEffectIsSilverStrictlyWhenZeroIsInsideCiIncludingBoundaries() {
        val t = GooseDarkTokens

        // Overlapping distributions -> CI crosses zero -> NEUTRAL_SILVER
        val overlap = computeWelchEffect(
            withDose = floatArrayOf(48f, 52f, 50f, 49f, 51f),
            withoutDose = floatArrayOf(47f, 53f, 50f, 48f, 52f),
            polarity = MetricPolarity.HIGHER_IS_FAVORABLE,
        )
        assertTrue("Expected CI to span zero: [${overlap.ciLow}, ${overlap.ciHigh}]", overlap.ciLow <= 0f && overlap.ciHigh >= 0f)
        assertEquals(EffectSignalTone.NEUTRAL_SILVER, overlap.tone)
        assertEquals(t.signalNeutralSilver, resolveEffectToneColor(overlap.tone, t))

        // Exact zero boundary: identical constant groups -> ciLow == 0f, ciHigh == 0f -> NEUTRAL_SILVER
        val zeroBoundary = computeWelchEffect(
            withDose = floatArrayOf(50f, 50f, 50f),
            withoutDose = floatArrayOf(50f, 50f, 50f),
            polarity = MetricPolarity.LOWER_IS_FAVORABLE,
        )
        assertEquals(0f, zeroBoundary.ciLow, 0f)
        assertEquals(0f, zeroBoundary.ciHigh, 0f)
        assertEquals(EffectSignalTone.NEUTRAL_SILVER, zeroBoundary.tone)

        // Undersized sample (< 2) -> NEUTRAL_SILVER
        val undersized = computeWelchEffect(
            withDose = floatArrayOf(65f),
            withoutDose = floatArrayOf(40f, 42f, 41f),
            polarity = MetricPolarity.HIGHER_IS_FAVORABLE,
        )
        assertEquals(EffectSignalTone.NEUTRAL_SILVER, undersized.tone)
    }

    @Test
    fun welchEffectColorsFavorableEmeraldAndUnfavorableAmberUnderBothPolarities() {
        val t = GooseDarkTokens
        val high = floatArrayOf(62f, 64f, 63f, 65f, 61f)
        val low = floatArrayOf(48f, 50f, 49f, 47f, 51f)

        // Higher HRV is favorable; lower HRV is unfavorable.
        val hrvGain = computeWelchEffect(high, low, MetricPolarity.HIGHER_IS_FAVORABLE)
        assertTrue(hrvGain.ciLow > 0f)
        assertEquals(EffectSignalTone.FAVORABLE_EMERALD, hrvGain.tone)
        assertEquals(t.signalRecoveryHigh, resolveEffectToneColor(hrvGain.tone, t))

        val hrvDrop = computeWelchEffect(low, high, MetricPolarity.HIGHER_IS_FAVORABLE)
        assertTrue(hrvDrop.ciHigh < 0f)
        assertEquals(EffectSignalTone.UNFAVORABLE_AMBER, hrvDrop.tone)
        assertEquals(t.signalAmber, resolveEffectToneColor(hrvDrop.tone, t))

        // Lower RHR is favorable; higher RHR is unfavorable.
        val rhrDrop = computeWelchEffect(low, high, MetricPolarity.LOWER_IS_FAVORABLE)
        assertTrue(rhrDrop.ciHigh < 0f)
        assertEquals(EffectSignalTone.FAVORABLE_EMERALD, rhrDrop.tone)
        assertEquals(t.signalRecoveryHigh, resolveEffectToneColor(rhrDrop.tone, t))

        val rhrRise = computeWelchEffect(high, low, MetricPolarity.LOWER_IS_FAVORABLE)
        assertTrue(rhrRise.ciLow > 0f)
        assertEquals(EffectSignalTone.UNFAVORABLE_AMBER, rhrRise.tone)
        assertEquals(t.signalAmber, resolveEffectToneColor(rhrRise.tone, t))
    }

    @Test
    fun silvermanBandwidthAndKdeHandleConstantAndNormalSamplesSafely() {
        val constantBw = silvermanBandwidth(floatArrayOf(55f, 55f, 55f))
        assertTrue("bandwidth must have positive floor ($constantBw)", constantBw > 0f && constantBw.isFinite())

        val grid = FloatArray(32) { 40f + it }
        val kde = evaluateSilvermanKde(floatArrayOf(50f, 52f, 54f, 55f, 58f), grid)
        assertEquals(grid.size, kde.size)
        assertTrue(kde.all { it.isFinite() && it >= 0f })
        assertTrue(kde.max() > 0f)
    }

    @Test
    fun adjustedInterferometerControlsFamilyWiseFalsePositivesUnderAr1PlaceboAndPowerGate() {
        val rng = Random(20261207L)
        val rho = 0.35
        val initScale = 1.0 / sqrt(1.0 - rho * rho)
        val trials = 400
        var naiveFalsePositives = 0
        var adjustedFalsePositives = 0

        repeat(trials) {
            var anyNaiveHit = false
            val tabs = listOf(
                "hrv" to MetricPolarity.HIGHER_IS_FAVORABLE,
                "rhr" to MetricPolarity.LOWER_IS_FAVORABLE,
                "deep" to MetricPolarity.HIGHER_IS_FAVORABLE,
            ).map { (key, polarity) ->
                val series = FloatArray(90)
                var cur = rng.nextGaussian() * initScale
                for (day in 0 until 90) {
                    cur = rho * cur + rng.nextGaussian()
                    series[day] = (60.0 + 6.0 * cur).toFloat()
                }
                val withArr = series.copyOfRange(0, 20)
                val withoutArr = series.copyOfRange(20, 90)
                if (computeWelchEffect(withArr, withoutArr, polarity).tone != EffectSignalTone.NEUTRAL_SILVER) {
                    anyNaiveHit = true
                }
                val chrono = series.mapIndexed { dayIdx, value -> dayIdx.toLong() to value }
                InterferometerTabSeries(
                    metricKey = key,
                    withSamples = withArr,
                    withoutSamples = withoutArr,
                    polarity = polarity,
                    chronologicalSeries = chrono,
                )
            }
            if (anyNaiveHit) naiveFalsePositives++

            val adjusted = computeAdjustedInterferometerEffects(tabs, minWithNights = INTERFEROMETER_MIN_NIGHTS)
            if (adjusted.values.any { it.tone != EffectSignalTone.NEUTRAL_SILVER }) {
                adjustedFalsePositives++
            }
        }

        val naiveRate = naiveFalsePositives.toDouble() / trials
        val adjRate = adjustedFalsePositives.toDouble() / trials
        assertTrue("Expected unadjusted 3-tab AR(1) placebo FP rate >= 0.25, was $naiveRate", naiveRate >= 0.25)
        assertTrue("Expected AR(1)+Holm 3-tab placebo FP rate <= 0.09, was $adjRate", adjRate <= 0.09)

        // Power gate: 13 nights stays unpowered & NEUTRAL_SILVER even on a large separation; 14 nights passes.
        val high13 = FloatArray(13) { 80f + (it % 2) }
        val high14 = FloatArray(14) { 80f + (it % 2) }
        val low = FloatArray(20) { 50f + (it % 2) }
        val underpowered = computeAdjustedInterferometerEffects(
            listOf(
                InterferometerTabSeries("hrv", high13, low, MetricPolarity.HIGHER_IS_FAVORABLE),
                InterferometerTabSeries("rhr", low, low, MetricPolarity.LOWER_IS_FAVORABLE),
                InterferometerTabSeries("deep", low, low, MetricPolarity.HIGHER_IS_FAVORABLE),
            ),
        ).getValue("hrv")
        assertEquals(false, underpowered.isPowered)
        assertEquals(EffectSignalTone.NEUTRAL_SILVER, underpowered.tone)

        val powered = computeAdjustedInterferometerEffects(
            listOf(
                InterferometerTabSeries("hrv", high14, low, MetricPolarity.HIGHER_IS_FAVORABLE),
                InterferometerTabSeries("rhr", low, low, MetricPolarity.LOWER_IS_FAVORABLE),
                InterferometerTabSeries("deep", low, low, MetricPolarity.HIGHER_IS_FAVORABLE),
            ),
        ).getValue("hrv")
        assertTrue(powered.isPowered)
        assertEquals(EffectSignalTone.FAVORABLE_EMERALD, powered.tone)
        assertTrue(powered.adjustedCiLow > 0f)
    }

    @Test
    fun neuralCortexWidgetsRetainLabelsAt130FontScaleAndCollapseEmptySpectralField() {
        val baseEpochs = LongArray(FIELD_SAMPLE_COUNT) { i -> 1_760_000_000L + i * 337L }
        val emptySeries = PkFieldSeries(
            windowStartEpochSec = baseEpochs.first(),
            windowEndEpochSec = baseEpochs.first() + 86_400L,
            sampleEpochsSec = baseEpochs,
            channels = emptyList(),
        )
        val emptyFocus = mutableStateOf(FieldFocusState())
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 1.3f)) {
                GooseTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Box(Modifier.testTag("empty_spectral_slot")) {
                            SpectralField(
                                series = emptySeries,
                                focus = emptyFocus,
                                nowFraction = 0.5f,
                                bedtimeFraction = 0.8f,
                                modifier = Modifier.height(GooseSpacing.SpectralFieldHeight),
                            )
                        }
                        ThermalFluxField(intakeKcal = 1800f, burnKcal = 2200f)
                        CausalInterferometer(
                            metricLabel = "HRV",
                            unit = "ms",
                            withSamples = floatArrayOf(65f, 68f, 66f),
                            withoutSamples = floatArrayOf(58f, 60f, 59f),
                            compoundColor = GooseDarkTokens.compoundPalette[1],
                        )
                        CoreDock()
                    }
                }
            }
        }
        compose.waitForIdle()
        val emptyBounds = compose.onNodeWithTag("empty_spectral_slot").getUnclippedBoundsInRoot()
        assertEquals(0f, (emptyBounds.bottom - emptyBounds.top).value, 0.5f)
        compose.onNodeWithText("Eaten").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Burned").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Eaten 1,800 · Burned 2,200 · day totals").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("kcal").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Nights after").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Nights without").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("HRV · 3 vs 3", substring = true).performScrollTo().assertIsDisplayed()
        for (caption in listOf("Today", "Journal", "Trends", "More")) {
            compose.onNodeWithText(caption).performScrollTo().assertIsDisplayed()
        }
    }

    // ---- 2. PkFieldSeries & PkFieldBuilder ------------------------------------------------------------------

    @Test
    fun pkFieldSeriesGuardsSortedTimestampsAndEncodes256x2Pixels() {
        val base = 1_760_000_000L
        val unsorted = LongArray(FIELD_SAMPLE_COUNT) { i -> base + i * 60L }
        unsorted[10] = unsorted[9] - 1L
        assertThrows(IllegalArgumentException::class.java) {
            PkFieldSeries(
                windowStartEpochSec = base,
                windowEndEpochSec = base + 86_400L,
                sampleEpochsSec = unsorted,
                channels = emptyList(),
            )
        }

        val sorted = LongArray(FIELD_SAMPLE_COUNT) { i -> base + i * 337L }
        val active = FloatArray(FIELD_SAMPLE_COUNT) { if (it == 0) 1.5f else if (it == 1) 1.0f else 0f }
        val ghost = FloatArray(FIELD_SAMPLE_COUNT) { if (it == 0) 0.5f else 0f }
        val ch0 = PkFieldChannel(
            compoundId = ClinicalCatalog.CAFFEINE.id,
            label = "Caffeine",
            color = GooseDarkTokens.compoundPalette[1],
            causticPhase = 0.25f,
            weight = 1f,
            peakInHistoryCanonical = 100.0,
            displayUnitLabel = "mg",
            samples = active,
            ghostSamples = ghost,
            rawCanonicalSamples = DoubleArray(FIELD_SAMPLE_COUNT),
            rawGhostCanonicalSamples = DoubleArray(FIELD_SAMPLE_COUNT),
        )
        val series = PkFieldSeries(
            windowStartEpochSec = base,
            windowEndEpochSec = base + 86_400L,
            sampleEpochsSec = sorted,
            channels = listOf(ch0),
        )
        val pixels = series.encodePixels()
        assertEquals(FIELD_SAMPLE_COUNT * 2, pixels.size)
        // Row 0 x=0: R = round(1.5 * 170) = 255, G=0, B=0, A=0
        assertEquals(255, (pixels[0] ushr 16) and 0xFF)
        assertEquals(0, (pixels[0] ushr 8) and 0xFF)
        // Row 0 x=1: R = round(1.0 * 170) = 170
        assertEquals(170, (pixels[1] ushr 16) and 0xFF)
        // Row 1 x=0: ghost R = round(0.5 * 170) = 85
        assertEquals(85, (pixels[FIELD_SAMPLE_COUNT] ushr 16) and 0xFF)
    }

    @Test
    fun pkFieldBuilderClampsTo1Point5AndWeightsWeeklyCompoundsLower() {
        val windowStart = 1_760_000_000L
        val smallHistoryDose = PkDoseInput(
            id = "hist-caf",
            compoundId = ClinicalCatalog.CAFFEINE.id,
            quantity = DoseQuantity(100.0, DoseUnit.MG),
            takenAtEpochSec = windowStart - 3 * 86_400L,
        )
        val spikeTodayDose = PkDoseInput(
            id = "today-caf",
            compoundId = ClinicalCatalog.CAFFEINE.id,
            quantity = DoseQuantity(400.0, DoseUnit.MG),
            takenAtEpochSec = windowStart + 7_200L,
        )
        val tirzDose = PkDoseInput(
            id = "today-tirz",
            compoundId = ClinicalCatalog.TIRZEPATIDE_SC.id,
            quantity = DoseQuantity(5.0, DoseUnit.MG),
            takenAtEpochSec = windowStart + 3_600L,
        )
        val semaDose = PkDoseInput(
            id = "today-sema",
            compoundId = ClinicalCatalog.SEMAGLUTIDE_SC.id,
            quantity = DoseQuantity(0.5, DoseUnit.MG),
            takenAtEpochSec = windowStart + 3_600L,
        )

        val series = PkFieldBuilder.buildDayWindowSeries(
            windowStartEpochSec = windowStart,
            doses = listOf(spikeTodayDose, tirzDose, semaDose),
            historyDoses = listOf(smallHistoryDose),
            tokens = GooseDarkTokens,
        )

        val caf = series.channels.first { it.compoundId == ClinicalCatalog.CAFFEINE.id }
        val tirz = series.channels.first { it.compoundId == ClinicalCatalog.TIRZEPATIDE_SC.id }
        val sema = series.channels.first { it.compoundId == ClinicalCatalog.SEMAGLUTIDE_SC.id }

        assertEquals(1.0f, caf.weight, 0f)
        assertEquals(FIELD_WEEKLY_WEIGHT, tirz.weight, 0f)
        assertEquals(FIELD_WEEKLY_WEIGHT, sema.weight, 0f)
        assertEquals(0.45f, tirz.weight, 0f)
        assertEquals(0.45f, sema.weight, 0f)
        assertTrue("Expected clamped ceiling 1.5f, got max=${caf.samples.max()}", caf.samples.max() <= FIELD_NORMALIZE_CLAMP)
        assertEquals(FIELD_NORMALIZE_CLAMP, caf.samples.max(), 1e-4f)
    }

    // ---- 3. GooseOdometer -----------------------------------------------------------------------------------

    @Test
    fun odometerWidestDigitAdvanceAndReducedMotionSwapAndLiveRegionSemantics() {
        assertEquals(0, widestDigitAdvancePx(intArrayOf()))
        assertEquals(42, widestDigitAdvancePx(intArrayOf(38, 29, 42, 41)))

        var value by mutableStateOf("64")
        var polite by mutableStateOf(true)
        compose.setContent {
            GooseTheme(reducedMotion = true) {
                GooseOdometer(
                    text = value,
                    liveRegionPolite = polite,
                )
            }
        }
        compose.waitForIdle()

        val nodeInitial = compose.onNodeWithContentDescription("64")
        nodeInitial.assertContentDescriptionEquals("64")
        assertEquals(
            LiveRegionMode.Polite,
            nodeInitial.fetchSemanticsNode().config.getOrNull(SemanticsProperties.LiveRegion),
        )

        compose.runOnUiThread { value = "91" }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("91").assertContentDescriptionEquals("91")

        // When liveRegionPolite = false, LiveRegion is not attached.
        compose.runOnUiThread {
            value = "72"
            polite = false
        }
        compose.waitForIdle()
        assertNull(
            compose.onNodeWithContentDescription("72").fetchSemanticsNode().config.getOrNull(SemanticsProperties.LiveRegion),
        )
    }

    // ---- 4. Calm Locals, Compound Fixed Slots, & ThermalFluxField Helpers -----------------------------------

    @Test
    fun gooseThemeCalmLocalsAndHighContrastUpgradeTertiaryToInk500Hc() {
        var observedReduced = false
        var observedPureOled = false
        var observedHighContrast = false
        var observedTertiary: Color? = null
        var observedDockInactive: Color? = null

        compose.setContent {
            GooseTheme(pureOled = true, highContrast = true, reducedMotion = true) {
                observedReduced = LocalGooseReducedMotion.current
                observedPureOled = LocalGoosePureOled.current
                observedHighContrast = LocalGooseHighContrast.current
                observedTertiary = GooseTheme.tokens.contentTertiary
                observedDockInactive = GooseTheme.tokens.contentDockInactive
            }
        }
        compose.waitForIdle()

        assertTrue(observedReduced)
        assertTrue(observedPureOled)
        assertTrue(observedHighContrast)
        assertEquals(GooseDarkTokens.contentTertiaryHighContrast, observedTertiary)
        assertEquals(GooseDarkTokens.contentTertiaryHighContrast, observedDockInactive)
    }

    @Test
    fun thermalFluxFieldEquilibriumHelpersComputeClampedInterfaceAndRatio() {
        assertEquals(50 to 50, computeEquilibriumRatio(0f, 0f))
        assertEquals(60 to 40, computeEquilibriumRatio(1500f, 1000f))
        val (inPct, outPct) = computeEquilibriumRatio(1842f, 2317f)
        assertEquals(100, inPct + outPct)
    }

    @Test
    fun thermalFluxFieldUsesRealCurvesWithNoSyntheticFallbackAndHonestDayTotals() {
        val stepIntake = resolveFluxIntakeCurve(
            intakeKcal = 1800f,
            intakeSeries = listOf(0.20f to 500f, 0.55f to 1200f, 0.80f to 1800f),
        )
        assertEquals(0f, evaluateFluxStepAt(stepIntake, 0.10f), 0.1f)
        assertEquals(500f, evaluateFluxStepAt(stepIntake, 0.35f), 0.1f)
        assertEquals(1200f, evaluateFluxStepAt(stepIntake, 0.60f), 0.1f)
        assertEquals(1800f, evaluateFluxStepAt(stepIntake, 0.95f), 0.1f)

        // Totals-only intake and totals-only burn must never synthesize a 3-meal step or linear burn ramp.
        assertTrue(resolveFluxIntakeCurve(intakeKcal = 2000f, intakeSeries = emptyList()).isEmpty())
        assertTrue(resolveFluxBurnCurve(burnKcal = 2200f, burnSeries = emptyList()).isEmpty())

        val realBurn = resolveFluxBurnCurve(
            burnKcal = 2200f,
            burnSeries = listOf(0f to 500f, 0.5f to 1300f, 1f to 2200f),
        )
        assertEquals(900f, evaluateFluxLinearAt(realBurn, 0.25f), 1f)
        assertEquals(1750f, evaluateFluxLinearAt(realBurn, 0.75f), 1f)

        compose.setContent {
            GooseTheme {
                ThermalFluxField(
                    intakeKcal = 1800f,
                    burnKcal = 2200f,
                    intakeSeries = listOf(0.20f to 500f, 0.55f to 1200f, 0.80f to 1800f),
                    burnSeries = emptyList(),
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Eaten").assertIsDisplayed()
        compose.onNodeWithText("Burned").assertIsDisplayed()
        compose.onNodeWithText("Eaten 1,800 · Burned 2,200 · day total").assertIsDisplayed()
    }

    @Composable
    private fun CoreDock() {
        val doors = BarMode.Destination.entries.map { BarMode.Door(it, Action(it.name, it.name)) }
        GooseBar(BarMode.Dock(doors, "Today", Action("capture", "Log")), null, {}, {}) {}
    }

    @Test
    fun coreDockFooterNeverCoversTheLastMacroRowAtEitherFontScale() {
        var fontScale by mutableStateOf(1.0f)
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale)) {
                GooseTheme {
                    // The Food Log's layout: the list takes the room above, the dock is the footer below it.
                    Column(Modifier.height(640.dp)) {
                        androidx.compose.foundation.lazy.LazyColumn(Modifier.weight(1f)) {
                            items(listOf("Protein", "Carbs", "Fat", "Fibre", "Day completely logged")) { label ->
                                androidx.compose.material3.Text(label, Modifier.height(96.dp).testTag("row_$label"))
                            }
                        }
                        Box(Modifier.testTag("core_dock")) { CoreDock() }
                    }
                }
            }
        }
        for (scale in listOf(1.0f, 1.3f)) {
            compose.runOnIdle { fontScale = scale }
            compose.onNodeWithTag("row_Protein").performScrollTo()
            compose.waitForIdle()
            val dockTop = compose.onNodeWithTag("core_dock").getUnclippedBoundsInRoot().top
            compose.onNodeWithTag("row_Fat").assertIsDisplayed()
            assertTrue("Fat row must end above the dock at ${scale}x", compose.onNodeWithTag("row_Fat").getUnclippedBoundsInRoot().bottom <= dockTop)
            compose.onNodeWithTag("row_Day completely logged").performScrollTo()
            compose.waitForIdle()
            for (label in listOf("Fibre", "Day completely logged")) {
                val bottom = compose.onNodeWithTag("row_$label").getUnclippedBoundsInRoot().bottom
                assertTrue("$label must end above the dock at ${scale}x ($bottom > $dockTop)", bottom <= dockTop)
            }
        }
    }

    @Test
    fun dockShowsTheFourDoorsWholeAtLargeFontOnANarrowPhone() {
        // KS-04: every door is a root tab, one to one; Doses and Food are Journal's segments, Sleep is a pushed page.
        assertEquals(listOf("Today", "Journal", "Trends", "More"), GooseTab.entries.map { it.label })
        var tapped: GooseTab? = null
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 1.3f)) {
                GooseTheme {
                    Box(Modifier.width(360.dp)) {
                        val doors = BarMode.Destination.entries.map { BarMode.Door(it, Action(it.name, it.name)) }
                        GooseBar(
                            BarMode.Dock(doors, GooseTab.More.name, Action("capture", "Log dose")),
                            null,
                            {},
                            {},
                        ) { ev ->
                            (ev.command as? Event.Command.Select)?.optionId?.let { id ->
                                tapped = GooseTab.valueOf(id)
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        for (label in listOf("Today", "Journal", "Trends", "More")) {
            val node = compose.onNodeWithText(label).assertIsDisplayed().fetchSemanticsNode()
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            node.config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
            val layout = layouts.single()
            assertEquals("$label must stay on one line", 1, layout.lineCount)
            assertTrue(
                "$label must not be clipped or ellipsized at 1.3x (text ${layout.size}, box ${layout.layoutInput.constraints})",
                layout.size.width <= layout.layoutInput.constraints.maxWidth && !layout.isLineEllipsized(0),
            )
        }
        compose.onNodeWithText("Journal").performClick()
        assertEquals(GooseTab.Journal, tapped)
    }

    /** KS-04: the Journal tab lights its own door for both segments, and a docked root page header has no Back door. */
    @Test
    fun journalLightsItsDoorAndADockedRootHeaderHasNoBack() {
        var selected by mutableStateOf(GooseTab.Journal)
        var onBack by mutableStateOf<(() -> Unit)?>(null)
        compose.setContent {
            GooseTheme {
                Column {
                    val doors = BarMode.Destination.entries.map { BarMode.Door(it, Action(it.name, it.name)) }
                    GooseBar(
                        BarMode.Top(back = onBack?.let { Action("back", "Back") }),
                        GooseType.Title("Doses"),
                        {},
                        {},
                    ) { ev ->
                        if (ev.command == Event.Command.Pop) onBack?.invoke()
                    }
                    GooseBar(BarMode.Dock(doors, selected.name, null), null, {}, {}) {}
                }
            }
        }
        compose.onNode(hasText("Journal") and hasClickAction()).assertIsSelected()
        compose.onNode(hasText("Today") and hasClickAction()).assertIsNotSelected()
        compose.onNodeWithContentDescription("Back").assertDoesNotExist()
        selected = GooseTab.Trends
        onBack = {}
        compose.waitForIdle()
        compose.onNode(hasText("Trends") and hasClickAction()).assertIsSelected()
        compose.onNode(hasText("Journal") and hasClickAction()).assertIsNotSelected()
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
    }

    @Test
    fun spectralFieldAvoidsRuleCollisionsAndShowsSeriesKeyWithOptionalTimeTicks() {
        assertTrue(collidesWithVerticalRule(boxLeft = 100f, boxWidth = 40f, ruleXs = listOf(115f), clearancePx = 56f))
        assertTrue(collidesWithVerticalRule(boxLeft = 100f, boxWidth = 40f, ruleXs = listOf(165f), clearancePx = 56f))
        val shifted = resolveNonCollidingPeakLeft(
            defaultLeft = 16f,
            peakWidth = 80f,
            plotWidth = 600f,
            rightReservedWidth = 60f,
            ruleXs = listOf(40f),
            clearancePx = 56f,
        )
        assertTrue("Expected Peak label shifted past rule + clearance, was $shifted", shifted >= 96f)

        val base = 1_760_000_000L
        val epochs = LongArray(FIELD_SAMPLE_COUNT) { i -> base + i * 337L }
        val active = FloatArray(FIELD_SAMPLE_COUNT) { 0.5f }
        val ch0 = PkFieldChannel(
            compoundId = ClinicalCatalog.CAFFEINE.id,
            label = "Caffeine",
            color = GooseDarkTokens.compoundPalette[1],
            causticPhase = 0.25f,
            weight = 1f,
            peakInHistoryCanonical = 140.0,
            displayUnitLabel = "mg",
            samples = active,
            ghostSamples = FloatArray(FIELD_SAMPLE_COUNT),
            rawCanonicalSamples = DoubleArray(FIELD_SAMPLE_COUNT) { 140.0 },
            rawGhostCanonicalSamples = DoubleArray(FIELD_SAMPLE_COUNT),
        )
        val ch1 = ch0.copy(
            compoundId = ClinicalCatalog.L_THEANINE.id,
            label = "L-Theanine",
            color = GooseDarkTokens.compoundPalette[8],
        )
        val series = PkFieldSeries(
            windowStartEpochSec = epochs.first(),
            windowEndEpochSec = epochs.last(),
            sampleEpochsSec = epochs,
            channels = listOf(ch0, ch1),
            measuredHr = listOf(0.1f to 0.4f, 0.8f to 0.6f),
        )
        val focus = mutableStateOf(FieldFocusState())
        compose.setContent {
            GooseTheme {
                SpectralField(
                    series = series,
                    focus = focus,
                    nowFraction = 0.5f,
                    bedtimeFraction = 0.8f,
                    modifier = Modifier.height(GooseSpacing.SpectralFieldHeight),
                    showTimeTicks = false,
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Caffeine").assertIsDisplayed()
        compose.onNodeWithText("L-Theanine").assertIsDisplayed()
        compose.onNodeWithText("HR").assertIsDisplayed()
    }

    // ---- Battery: the shared field clock draws no frames it is not allowed to ------------------------------

    private val focusedWindow = object : WindowInfo { override val isWindowFocused = true }

    @Test
    fun fieldClockAdvancesOnlyWhileTheScreenIsStarted() {
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.CREATED }
            override val lifecycle: Lifecycle get() = registry
        }
        lateinit var live: State<Float>
        lateinit var held: State<Float>
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalWindowInfo provides focusedWindow) {
                    GooseTheme(reducedMotion = false) {
                        live = rememberFieldClock(frozen = false)
                        held = rememberFieldClock(frozen = true)
                    }
                }
            }
            fun idle() = compose.mainClock.advanceTimeBy(500L)

            idle()
            assertEquals("no frames below STARTED", 0f, live.value, 0f)
            compose.runOnIdle { owner.registry.currentState = Lifecycle.State.STARTED }
            idle()
            val running = live.value
            assertTrue("clock runs once STARTED ($running)", running > 0f)
            compose.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
            idle()
            val stopped = live.value
            idle()
            assertEquals("clock holds after STOP", stopped, live.value, 0f)
            compose.runOnIdle { owner.registry.currentState = Lifecycle.State.STARTED }
            idle()
            assertTrue("clock resumes from the held phase", live.value > stopped)
            assertEquals("frozen clock stays at t = 0", 0f, held.value, 0f)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }
}
