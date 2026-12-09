package com.noop.ui.designsystem

import android.app.Application
import androidx.activity.ComponentActivity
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
import androidx.compose.foundation.layout.padding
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
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkDoseInput
import com.noop.ui.GooseTab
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
import com.noop.ui.designsystem.field.PulseDock
import com.noop.ui.designsystem.field.SpectralField
import com.noop.ui.designsystem.field.FLUX_EQUILIBRIUM_FIELD_TAG
import com.noop.ui.designsystem.field.ThermalFluxEquilibriumField
import com.noop.ui.designsystem.field.ThermalFluxField
import com.noop.ui.designsystem.field.rememberFieldClock
import com.noop.ui.designsystem.field.thermalFluxContourBaselines
import com.noop.ui.designsystem.field.collidesWithVerticalRule
import com.noop.ui.designsystem.field.computeAdjustedInterferometerEffects
import com.noop.ui.designsystem.field.computeEquilibriumRatio
import com.noop.ui.designsystem.field.computeFluxInterfaceY
import com.noop.ui.designsystem.field.computeWelchEffect
import com.noop.ui.designsystem.field.evaluateFluxLinearAt
import com.noop.ui.designsystem.field.evaluateFluxStepAt
import com.noop.ui.designsystem.field.evaluateSilvermanKde
import com.noop.ui.designsystem.field.resolveEffectToneColor
import com.noop.ui.designsystem.field.resolveFluxBurnCurve
import com.noop.ui.designsystem.field.resolveFluxIntakeCurve
import com.noop.ui.designsystem.field.resolveNonCollidingPeakLeft
import com.noop.ui.designsystem.field.silvermanBandwidth
import com.noop.ui.goose.GooseDarkTokens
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
                    Column {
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
                        PulseDock(onSnap = {}, onSpeak = {}, onRepeat = {})
                        GooseWhisperDock(selected = GooseTab.Today, onSelect = {})
                    }
                }
            }
        }
        compose.waitForIdle()
        val emptyBounds = compose.onNodeWithTag("empty_spectral_slot").getUnclippedBoundsInRoot()
        assertEquals(0f, (emptyBounds.bottom - emptyBounds.top).value, 0.5f)
        compose.onNodeWithText("Eaten").assertIsDisplayed()
        compose.onNodeWithText("Burned").assertIsDisplayed()
        compose.onNodeWithText("Eaten 1,800 · Burned 2,200 · day totals").assertIsDisplayed()
        compose.onNodeWithText("kcal").assertIsDisplayed()
        compose.onNodeWithText("Nights after").assertIsDisplayed()
        compose.onNodeWithText("Nights without").assertIsDisplayed()
        compose.onNodeWithText("Too few nights (3 of 14 needed)", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Family-wise 95% likely range", substring = true).assertIsDisplayed()
        for (caption in listOf("Snap", "Speak", "Repeat", "Today", "Doses", "Food", "Trends", "More")) {
            compose.onNodeWithText(caption).assertIsDisplayed()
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
            compoundId = PkCompoundCatalog.CAFFEINE.id,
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
            compoundId = PkCompoundCatalog.CAFFEINE.id,
            quantity = DoseQuantity(100.0, DoseUnit.MG),
            takenAtEpochSec = windowStart - 3 * 86_400L,
        )
        val spikeTodayDose = PkDoseInput(
            id = "today-caf",
            compoundId = PkCompoundCatalog.CAFFEINE.id,
            quantity = DoseQuantity(400.0, DoseUnit.MG),
            takenAtEpochSec = windowStart + 7_200L,
        )
        val tirzDose = PkDoseInput(
            id = "today-tirz",
            compoundId = PkCompoundCatalog.TIRZEPATIDE_SC.id,
            quantity = DoseQuantity(5.0, DoseUnit.MG),
            takenAtEpochSec = windowStart + 3_600L,
        )
        val semaDose = PkDoseInput(
            id = "today-sema",
            compoundId = PkCompoundCatalog.SEMAGLUTIDE_SC.id,
            quantity = DoseQuantity(0.5, DoseUnit.MG),
            takenAtEpochSec = windowStart + 3_600L,
        )

        val series = PkFieldBuilder.buildDayWindowSeries(
            windowStartEpochSec = windowStart,
            doses = listOf(spikeTodayDose, tirzDose, semaDose),
            historyDoses = listOf(smallHistoryDose),
            tokens = GooseDarkTokens,
        )

        val caf = series.channels.first { it.compoundId == PkCompoundCatalog.CAFFEINE.id }
        val tirz = series.channels.first { it.compoundId == PkCompoundCatalog.TIRZEPATIDE_SC.id }
        val sema = series.channels.first { it.compoundId == PkCompoundCatalog.SEMAGLUTIDE_SC.id }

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
    fun compoundFixedSlotsMatchNeuralCortexSlots() {
        assertEquals(6, GooseCompoundColors.fixedSlots[PkCompoundCatalog.SEMAGLUTIDE_SC.id])
        assertEquals(8, GooseCompoundColors.fixedSlots[PkCompoundCatalog.L_THEANINE.id])
        assertEquals(Color(0xFF6EAC46), GooseCompoundColors.forCompound(PkCompoundCatalog.SEMAGLUTIDE_SC.id, GooseDarkTokens))
        assertEquals(Color(0xFFB276CD), GooseCompoundColors.forCompound(PkCompoundCatalog.L_THEANINE.id, GooseDarkTokens))
    }

    @Test
    fun thermalFluxFieldEquilibriumHelpersComputeClampedInterfaceAndRatio() {
        assertEquals(0.5f, computeFluxInterfaceY(0f, 0f), 0f)
        assertEquals(0.5f, computeFluxInterfaceY(1000f, 1000f), 1e-4f)
        assertEquals(0.12f, computeFluxInterfaceY(10f, 10_000f), 1e-4f)
        assertEquals(0.88f, computeFluxInterfaceY(10_000f, 10f), 1e-4f)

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

    @Test
    fun thermalFluxEquilibriumFieldIsPlacedByRealTotalsOnlyAndStandsStillUnderCalmStatic() {
        // Horizon at H * intake / (intake + burn); warm contours above it, cool below, both ending on it.
        val (warm, cool) = thermalFluxContourBaselines(300f, intakeKcal = 1177f, burnKcal = 2432f)
        val eq = 300f * 1177f / (1177f + 2432f)
        assertEquals(0f, warm.first(), 0f)
        assertEquals(eq, warm.last(), 0.01f)
        assertEquals(300f, cool.first(), 0f)
        assertEquals(eq, cool.last(), 0.01f)
        assertTrue(warm.toList().zipWithNext().all { (a, b) -> b > a })
        assertTrue(cool.toList().zipWithNext().all { (a, b) -> b < a })
        // Edge cases: zero intake or zero burn clamp inside the field; nothing logged at all sits mid-field.
        assertEquals(300f * 0.12f, thermalFluxContourBaselines(300f, 0f, 2200f).first.last(), 0.01f)
        assertEquals(300f * 0.88f, thermalFluxContourBaselines(300f, 1800f, 0f).first.last(), 0.01f)
        assertEquals(150f, thermalFluxContourBaselines(300f, 0f, 0f).first.last(), 0.01f)

        compose.setContent {
            GooseTheme(pureOled = true, reducedMotion = true) {
                ThermalFluxEquilibriumField(
                    intakeKcal = 1979f,
                    burnKcal = 2302f,
                    figure = "\u2212323",
                    caption = "in 1,979 logged · out 2,302 strap, projected to midnight",
                    modifier = Modifier.height(240.dp),
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag(FLUX_EQUILIBRIUM_FIELD_TAG).assertIsDisplayed()
        compose.onNodeWithContentDescription("46 percent eaten to 54 percent burned", substring = true).assertExists()
        compose.onNodeWithContentDescription("\u2212323").assertIsDisplayed()
        compose.onNodeWithText("in 1,979 logged · out 2,302 strap, projected to midnight", substring = true).assertIsDisplayed()
    }

    @Test
    fun equilibriumFigureAndUnitStayWholeOnOneLineAt1Point3xOnANarrowPhone() {
        // Before the first meal the figure is a 4-digit negative: the widest case the field must hold.
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 1.3f)) {
                GooseTheme {
                    Box(Modifier.width(360.dp).testTag("narrow_phone")) {
                        ThermalFluxEquilibriumField(
                            intakeKcal = 0f,
                            burnKcal = 2302f,
                            figure = "\u22122,302",
                            caption = "in 0 logged · out 2,302 strap, projected to midnight",
                            modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge).height(240.dp),
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        val phone = compose.onNodeWithTag("narrow_phone").getUnclippedBoundsInRoot()
        val figureMatcher = androidx.compose.ui.test.hasContentDescription("\u22122,302") or androidx.compose.ui.test.hasText("\u22122,302")
        val figure = compose.onNode(figureMatcher, useUnmergedTree = true).getUnclippedBoundsInRoot()
        val unitNode = compose.onNodeWithText("kcal", useUnmergedTree = true)
        val unit = unitNode.getUnclippedBoundsInRoot()
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        unitNode.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        val unitLayout = layouts.single()
        val figNode = compose.onNode(figureMatcher, useUnmergedTree = true).fetchSemanticsNode()
        val figLayouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        figNode.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult)?.action?.invoke(figLayouts)
        assertEquals("kcal must stay on one line", 1, unitLayout.lineCount)
        assertTrue(
            "kcal must not be squeezed or clipped (${unitLayout.size}, wants ${unitLayout.multiParagraph.intrinsics.maxIntrinsicWidth})",
            unitLayout.multiParagraph.intrinsics.maxIntrinsicWidth <= unitLayout.size.width + 0.5f && !unitLayout.isLineEllipsized(0),
        )
        // A plain Text figure would expose its layout; it must not overflow either (the odometer lays out per glyph).
        for (layout in figLayouts) {
            assertTrue("figure must not be clipped", layout.multiParagraph.intrinsics.maxIntrinsicWidth <= layout.size.width + 0.5f && layout.lineCount == 1)
        }
        assertTrue("figure starts inside the phone ($figure vs $phone)", figure.left >= phone.left)
        assertTrue("figure ends before the unit ($figure vs $unit)", figure.right <= unit.left)
        assertTrue("unit ends inside the phone ($unit vs $phone)", unit.right <= phone.right)
        assertEquals("figure and unit share one line", figure.bottom.value, unit.bottom.value, 8f)
    }

    @Test
    fun pulseDockFooterNeverCoversTheLastMacroRowAtEitherFontScale() {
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
                        PulseDock(onSnap = {}, onSpeak = {}, onRepeat = {}, modifier = Modifier.testTag("pulse_dock"))
                    }
                }
            }
        }
        for (scale in listOf(1.0f, 1.3f)) {
            compose.runOnIdle { fontScale = scale }
            compose.onNodeWithTag("row_Protein").performScrollTo()
            compose.waitForIdle()
            val dockTop = compose.onNodeWithTag("pulse_dock").getUnclippedBoundsInRoot().top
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
    fun scrubTrackFollowsAHorizontalDragAndTheScrollingPageDoesNotStealIt() {
        val reported = mutableListOf<Float>()
        var ends = 0
        var fraction by mutableStateOf(0.5f)
        val scroll = androidx.compose.foundation.ScrollState(0)
        compose.setContent {
            GooseTheme {
                Column(Modifier.height(300.dp).verticalScroll(scroll)) {
                    Box(Modifier.height(200.dp))
                    GooseScrubTrack(
                        fraction = fraction,
                        startLabel = "8 AM",
                        endLabel = "8 PM",
                        accent = GooseDarkTokens.compoundPalette[1],
                        contentDescription = "Ghost espresso time handle",
                        onScrub = { reported += it; fraction = it },
                        onScrubEnd = { ends++ },
                    )
                    Box(Modifier.height(400.dp))
                }
            }
        }
        compose.onNodeWithText("8 AM").assertIsDisplayed()
        compose.onNodeWithText("8 PM").assertIsDisplayed()
        // A drag that wanders a little vertically, as a thumb does: the track keeps it, the page stays put.
        compose.onNodeWithTag(GOOSE_SCRUB_TRACK_TAG).performTouchInput {
            swipe(start = Offset(width * 0.1f, height * 0.5f), end = Offset(width * 0.9f, height * 0.5f + 30f), durationMillis = 300)
        }
        compose.waitForIdle()
        assertTrue("drag must report positions (${reported.size})", reported.size >= 3)
        assertEquals(0.1f, reported.first(), 0.02f)
        assertEquals(0.9f, reported.last(), 0.02f)
        assertTrue("positions follow the finger", reported.zipWithNext().all { (a, b) -> b >= a - 1e-3f })
        assertEquals(1, ends)
        assertEquals("the page must not scroll under a scrub", 0, scroll.value)
        // A tap jumps the handle too.
        compose.onNodeWithTag(GOOSE_SCRUB_TRACK_TAG).performTouchInput { click(Offset(width * 0.25f, height * 0.5f)) }
        compose.waitForIdle()
        assertEquals(0.25f, fraction, 0.02f)
    }

    @Test
    fun dockShowsTheFiveR206DoorsWholeAtLargeFontOnANarrowPhone() {
        assertEquals(listOf("Today", "Doses", "Food", "Trends", "More"), com.noop.ui.GooseDockItem.entries.map { it.label })
        assertEquals(com.noop.ui.GooseDockItem.Today, com.noop.ui.GooseDockItem.forTab(GooseTab.Today))
        // B-01: every door is a root tab, one to one; Sleep is a pushed page, not a tab.
        assertEquals(GooseTab.entries.toList(), com.noop.ui.GooseDockItem.entries.map { it.tab })
        assertEquals(GooseTab.entries.toList(), GooseTab.entries.map { com.noop.ui.GooseDockItem.forTab(it).tab })
        var tapped: com.noop.ui.GooseDockItem? = null
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 1.3f)) {
                GooseTheme {
                    Box(Modifier.width(360.dp)) {
                        GooseWhisperDock(selected = GooseTab.More, onSelect = { tapped = it })
                    }
                }
            }
        }
        compose.waitForIdle()
        for (label in listOf("Today", "Doses", "Food", "Trends", "More")) {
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
        compose.onNodeWithText("Doses").performClick()
        assertEquals(com.noop.ui.GooseDockItem.Doses, tapped)
    }

    /** B-01: the docked Doses and Food tabs light their own door, and their root page header has no Back door. */
    @Test
    fun dockedDosesAndFoodLightTheirDoorAndTheirRootHeaderHasNoBack() {
        var selected by mutableStateOf(GooseTab.Doses)
        var onBack by mutableStateOf<(() -> Unit)?>(null)
        compose.setContent {
            GooseTheme {
                Column {
                    GoosePageHeader(title = "Doses", onBack = onBack)
                    GooseWhisperDock(selected = selected, onSelect = {})
                }
            }
        }
        compose.onNode(hasText("Doses") and hasClickAction()).assertIsSelected()
        compose.onNode(hasText("Today") and hasClickAction()).assertIsNotSelected()
        compose.onNodeWithContentDescription("Back").assertDoesNotExist()
        selected = GooseTab.Food
        onBack = {}
        compose.waitForIdle()
        compose.onNode(hasText("Food") and hasClickAction()).assertIsSelected()
        compose.onNode(hasText("Doses") and hasClickAction()).assertIsNotSelected()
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
            compoundId = PkCompoundCatalog.CAFFEINE.id,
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
            compoundId = PkCompoundCatalog.L_THEANINE.id,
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

    @Test
    fun waterfallAt130PercentFontScaleRetainsBedtimeBacCallout() {
        val start = 1_760_000_000L
        val end = start + 14L * 3600L
        val steps = LongArray(((end - start) / PK_WATERFALL_STEP_SEC + 1).toInt()) { i -> start + i * PK_WATERFALL_STEP_SEC }
        val model = PkVerticalWaterfallModel(
            startEpochSec = start,
            endEpochSec = end,
            dpPerHour = 14f,
            sampleEpochs = steps,
            lanes = listOf(
                PkWaterfallLaneModel(
                    compoundId = PkCompoundCatalog.ETHANOL.id,
                    compoundName = "Alcohol",
                    kind = PkWaterfallLaneKind.ETHANOL_BAC,
                    displayUnit = null,
                    unitLabel = "g/dL",
                    scaleMax = 0.08,
                    low = DoubleArray(steps.size) { 0.02 },
                    nominal = DoubleArray(steps.size) { 0.03 },
                    high = DoubleArray(steps.size) { 0.04 },
                    isCollapsed = false,
                    cautionValue = 0.05,
                    scaleChipLabel = "0.08 g/dL",
                ),
            ),
            events = listOf(
                PkWaterfallEvent("dose-1", PkWaterfallEventKind.DOSE, start + 3600L, title = "6:00 PM Alcohol 28 g", detail = "Peak 0.05 g/dL", doseId = "dose-1", compoundId = PkCompoundCatalog.ETHANOL.id),
                PkWaterfallEvent("peak-1", PkWaterfallEventKind.PEAK, start + 5400L, title = "Peak 6:30 PM", detail = "0.05 g/dL", compoundId = PkCompoundCatalog.ETHANOL.id),
                PkWaterfallEvent("bed-1", PkWaterfallEventKind.BEDTIME, start + 6L * 3600L, title = "Bedtime 11:00 PM", detail = "Alcohol · 0.03 g/dL"),
                PkWaterfallEvent("nadir-1", PkWaterfallEventKind.NADIR, start + 10L * 3600L, title = "Lowest RHR 51 bpm", isMeasured = true),
            ),
            hourTicks = listOf(start to "6 PM", start + 6L * 3600L to "12 AM"),
            bedtimeEpochSec = start + 6L * 3600L,
            sleepEndEpochSec = end,
            bedtimeIsMeasured = true,
            nowEpochSec = start + 4L * 3600L,
            depotLabel = null,
            restLine = "Alcohol · 0.03 g/dL at bedtime",
        )
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 1.3f)) {
                GooseTheme {
                    GooseVerticalWaterfallChart(
                        model = model,
                        zone = ZoneOffset.UTC,
                        holder = GooseWaterfallStateHolder(),
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Bedtime 11:00 PM").assertIsDisplayed()
        compose.onNodeWithText("Alcohol · 0.03 g/dL").assertIsDisplayed()
        compose.onNodeWithText("Alcohol · 0.03 g/dL at bedtime").assertIsDisplayed()
    }

    // ---- Battery: the shared field clock draws no frames it is not allowed to ------------------------------

    private val focusedWindow = object : WindowInfo { override val isWindowFocused = true }

    @Test
    fun thermalFluxEquilibriumFieldHoldsItsClockAtZero() {
        // Robolectric runs no draw passes, so pin the wiring; the frozen clock's 0 fps is proven below.
        val src = java.io.File("src/main/java/com/noop/ui/designsystem/field/ThermalFluxField.kt").readText()
        val body = src.substringAfter("fun ThermalFluxEquilibriumField(").substringBefore("\n}\n")
        assertTrue("Food Log equilibrium field must sit at 0 fps (t = 0)", body.contains("rememberFieldClock(frozen = true)"))
        assertTrue(!body.contains("rememberFieldClock(frozen = false)"))
    }

    @Test
    fun fieldClockAdvancesOnlyWhileTheScreenIsStarted() {
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.CREATED }
            override val lifecycle: Lifecycle get() = registry
        }
        lateinit var live: State<Float>
        lateinit var held: State<Float>
        compose.mainClock.autoAdvance = false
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
    }
}
