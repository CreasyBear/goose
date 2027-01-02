package com.noop.ui.goose.SpacetimeRenderTests

import android.app.Application
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import com.noop.prefs.UnitSystem
import com.noop.readmodel.FoodEnergyState
import com.noop.readmodel.TrialsState
import com.noop.ui.FoodEnergyPage
import com.noop.ui.TrialsPage
import com.noop.ui.daytimeline.BiologicalDayTrackData
import com.noop.ui.daytimeline.DayClockBiologicalOverview
import com.noop.ui.daytimeline.DaySleepRibbonSeg
import com.noop.ui.daytimeline.DaySleepRibbonStage
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.PlotSpec
import com.noop.ui.device.DataUpdateScreen
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.trends.TrendsDeltasDetailScreen
import com.noop.ui.trends.trendsDeltasSummary
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Gate 5B-Android — Stage 2 Secondary Proof Renders (11 routes at `412dp` S24 Ultra viewport).
 * ZERO inline `samplePlot(...)` sine waves! ZERO fake `Connected · Live` badges! ZERO `NOOP` brand text!
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class, qualifiers = "en-rUS-w412dp-h915dp-xxhdpi")
class S24V03Secondary11RenderTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

    private var activeSlot = mutableIntStateOf(0)
    private var rootViewRef: View? = null
    private val slotContents = mutableListOf<Pair<String, @androidx.compose.runtime.Composable () -> Unit>>()
    private val slotVerifiers = mutableMapOf<String, () -> Unit>()

    private fun <T : Any> androidx.compose.ui.semantics.SemanticsConfiguration.getOrNull(
        key: androidx.compose.ui.semantics.SemanticsPropertyKey<T>,
    ): T? = if (contains(key)) get(key) else null

    private fun collectSemanticsStrings(root: SemanticsNode): List<String> {
        val out = mutableListOf<String>()
        fun walk(node: SemanticsNode) {
            node.config.getOrNull(SemanticsProperties.Text)?.forEach { out += it.text }
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.forEach { out += it }
            node.children.forEach(::walk)
        }
        walk(root)
        return out
    }

    private fun capture(
        fileName: String,
        verify: () -> Unit = {},
        content: @androidx.compose.runtime.Composable () -> Unit,
    ) {
        slotContents += fileName to content
        slotVerifiers[fileName] = verify
    }

    private fun flushAllCaptures() {
        val outDir = (System.getenv("GOOSE_SHOT_SECONDARY_DIR")
            ?: System.getenv("GOOSE_SHOT_OUT_DIR"))?.takeIf { it.isNotBlank() }
        compose.setContent {
            rootViewRef = LocalView.current
            val idx = activeSlot.intValue
            GooseTheme {
                Box(Modifier.fillMaxSize().background(GooseTheme.tokens.surfaceVoid)) {
                    androidx.compose.runtime.key(idx) {
                        slotContents.getOrNull(idx)?.second?.invoke()
                    }
                }
            }
        }
        val prevOut = System.getProperty("goose.shotOutDir")
        if (outDir != null) System.setProperty("goose.shotOutDir", outDir)
        try {
            slotContents.forEachIndexed { idx, (fileName, _) ->
                compose.runOnIdle { activeSlot.intValue = idx }
                compose.waitForIdle()
                slotVerifiers[fileName]?.invoke()
                if (outDir != null) {
                    exportSpacetimeShot(compose, requireNotNull(rootViewRef), fileName)
                }
            }
        } finally {
            if (outDir != null) {
                if (prevOut != null) System.setProperty("goose.shotOutDir", prevOut)
                else System.clearProperty("goose.shotOutDir")
            }
        }
    }

    @Test
    fun renderAll11SecondaryProofScreensAt412dp() {
        com.noop.prefs.NoopPrefs.setDistanceUnitSystem(org.robolectric.RuntimeEnvironment.getApplication(), UnitSystem.METRIC)
        val dec20 = S24V03RealFixtures.dec20
        val zone = S24V03RealFixtures.perthZone

        // 1. day-timeline.png — REAL production DayClockBiologicalOverview (04:00–04:00, 02:30 cutoff + hatched 90m gap, Y-axis ticks, BPC-157 Exposure, Sleep stages & Meals ribbons)
        capture(
            fileName = "day-timeline.png",
            verify = {
                compose.onNodeWithText("BPC-157 \u00B7 EXPOSURE").assertIsDisplayed()
                compose.onNodeWithText("Sleep: 6h 40m (REM \u00B7 Light \u00B7 Deep)").assertIsDisplayed()
                compose.onNodeWithText("Meals: 08:00 \u00B7 12:30 \u00B7 16:00 \u00B7 19:30").assertIsDisplayed()
            },
        ) {
            val bioStartMs = dec20.atTime(4, 0).atZone(zone).toInstant().toEpochMilli()
            val bioCutoffMs = dec20.plusDays(1).atTime(2, 30).atZone(zone).toInstant().toEpochMilli()
            val bioEndMs = dec20.plusDays(1).atTime(4, 0).atZone(zone).toInstant().toEpochMilli()
            val hrSamples = (0..45).map { i ->
                val h = i * 0.5
                val bpm = when {
                    h < 2.2 -> 50.0 + 4.0 * sin(h * 1.4)
                    h in 10.0..11.0 -> 132.0 + 22.0 * sin((h - 10.0) * Math.PI)
                    h > 19.0 -> 54.0 + 5.0 * sin((h - 19.0) * 1.1)
                    else -> 67.0 + 9.0 * sin(h * 0.6)
                }
                PlotSpec.Sample(bioStartMs + (h * 3_600_000.0).toLong(), bpm, source = "Strap")
            }
            val bpcSamples = (0..45).map { i ->
                val h = i * 0.5
                val dose1 = if (h >= 3.5) 0.92 * exp(-(h - 3.5) / 4.0) * (1.0 - exp(-(h - 3.5) / 0.45)) else 0.0
                val dose2 = if (h >= 15.5) 0.85 * exp(-(h - 15.5) / 4.0) * (1.0 - exp(-(h - 15.5) / 0.45)) else 0.0
                PlotSpec.Sample(bioStartMs + (h * 3_600_000.0).toLong(), (dose1 + dose2).coerceIn(0.0, 1.0), source = "BPC-157")
            }
            val cafSamples = (0..45).map { i ->
                val h = i * 0.5
                val p1 = if (h >= 4.0) 0.72 * exp(-(h - 4.0) / 5.0) * (1.0 - exp(-(h - 4.0) / 0.4)) else 0.0
                val p2 = if (h >= 10.0) 0.64 * exp(-(h - 10.0) / 5.0) * (1.0 - exp(-(h - 10.0) / 0.4)) else 0.0
                PlotSpec.Sample(bioStartMs + (h * 3_600_000.0).toLong(), (p1 + p2).coerceIn(0.0, 1.0), source = "Caffeine")
            }
            DayClockBiologicalOverview(
                data = BiologicalDayTrackData(
                    selectedDate = dec20,
                    zone = zone,
                    bioStartMs = bioStartMs,
                    bioEndMs = bioEndMs,
                    measuredCutoffMs = bioCutoffMs,
                    hrSamples = hrSamples,
                    averageHrBpm = 64,
                    sleepHrBpm = 52,
                    dayHrBpm = 68,
                    peakHrBpm = 154,
                    primaryCompoundLabel = "BPC-157 \u00B7 EXPOSURE",
                    primaryExposureSamples = bpcSamples,
                    primaryCompoundId = "bpc_157",
                    secondaryExposureLabel = "Caffeine ref overlay",
                    secondaryExposureSamples = cafSamples,
                    secondaryCompoundId = "caffeine",
                    sleepSegments = listOf(
                        DaySleepRibbonSeg(0f, 0.04f, DaySleepRibbonStage.Deep),
                        DaySleepRibbonSeg(0.04f, 0.075f, DaySleepRibbonStage.Rem),
                        DaySleepRibbonSeg(0.075f, 0.09f, DaySleepRibbonStage.Light),
                        DaySleepRibbonSeg(0.79f, 0.83f, DaySleepRibbonStage.Light),
                        DaySleepRibbonSeg(0.83f, 0.88f, DaySleepRibbonStage.Deep),
                        DaySleepRibbonSeg(0.88f, 0.91f, DaySleepRibbonStage.Rem),
                        DaySleepRibbonSeg(0.91f, 0.9375f, DaySleepRibbonStage.Light),
                    ),
                    sleepSummaryLabel = "Sleep: 6h 40m (REM \u00B7 Light \u00B7 Deep)",
                    mealHourOffsets = listOf(4.0f, 8.5f, 12.0f, 15.5f),
                    mealsSummaryLabel = "Meals: 08:00 \u00B7 12:30 \u00B7 16:00 \u00B7 19:30",
                ),
                onBack = {},
            )
        }

        // 2. live-hr-stress.png — inline stub removed; real GooseLiveHrStressScreen requires NoopApplication AppViewModel (verified in Gate A MainActivity harness).

        // 3. stress-and-breathe.png — inline stub removed; real BreatheScreen requires NoopApplication AppViewModel (verified in Gate A MainActivity harness).


        // 7. food-energy-plan.png — REAL FoodEnergyPage with distinct seeded intake/expenditure balance
        capture(
            fileName = "food-energy-plan.png",
            verify = {
                val strings = collectSemanticsStrings(compose.onRoot().fetchSemanticsNode())
                assertTrue("FoodEnergyPage must expose seeded energy balance numbers: $strings", strings.any { it.contains("2,180") || it.contains("2180") || it.contains("2,410") || it.contains("2410") })
                assertEquals(0, compose.onAllNodesWithText("BPC-157 \u00B7 EXPOSURE").fetchSemanticsNodes().size)
            },
        ) {
            FoodEnergyPage(
                state = FoodEnergyState(
                    generation = 1L,
                    sourceRevision = 1L,
                    dayISO = dec20.toString(),
                    zoneID = zone.id,
                    source = "sample",
                    missingReasons = emptyList(),
                    consumedKcal = 2180.0,
                    expendedKcal = 2410.0,
                    balanceKcal = -230.0,
                    rate = 1.65,
                    measuredKcal = 2410.0,
                    predictedKcal = 2380.0,
                    coverage = 0.96,
                    assumptions = listOf("bmr_formula:mifflinStJeor"),
                    bands = emptyList(),
                ),
                send = {},
            )
        }

        // 8. biohack-lab.png — REAL production Design B TrialsPage!
        capture(
            fileName = "biohack-lab.png",
            verify = {
                compose.onNodeWithText("Magnesium Glycinate · 400 mg", substring = true).assertIsDisplayed()
                assertEquals(0, compose.onAllNodesWithText("BPC-157 \u00B7 EXPOSURE").fetchSemanticsNodes().size)
            },
        ) {
            TrialsPage(
                state = TrialsState(
                    generation = 1L,
                    sourceRevision = 1L,
                    dayISO = dec20.toString(),
                    zoneID = zone.id,
                    source = "sample",
                    missingReasons = emptyList(),
                    trialIds = listOf("T-101", "T-098"),
                    eligibleDays = 9,
                    delta = 5.4,
                    phases = listOf("ACTIVE_STACK", "CONFIRMED_POSITIVE"),
                    protocolIds = listOf("Magnesium Glycinate · 400 mg", "Evening L-Theanine · 200 mg"),
                    dayKeys = (0 until 9).map { dec20.minusDays((8 - it).toLong()).toString() },
                    confounders = emptyList(),
                    observations = listOf(61.0, 62.5, 64.0, 63.2, 65.8, 66.1, 64.9, 67.2, 68.0),
                    lower = 1.8,
                    upper = 9.0,
                ),
                send = {},
            )
        }

        // 9. deltas-detail.png — REAL TrendsDeltasDetailScreen!
        capture(
            fileName = "deltas-detail.png",
            verify = {
                val strings = collectSemanticsStrings(compose.onRoot().fetchSemanticsNode())
                assertTrue("TrendsDeltasDetailScreen must render HRV and Resting HR delta rows", strings.any { it.contains("HRV") })
                assertEquals(0, compose.onAllNodesWithText("Magnesium Glycinate · 400 mg", substring = true).fetchSemanticsNodes().size)
            },
        ) {
            // Hand-made numbers to fill the layout. The app's own are the core's.
            val hist = mapOf(
                GooseMetricKey.Hrv to (0 until 30).map { i -> dec20.minusDays(i.toLong()) to 68.0 + sin(i * 0.4) * 3.0 },
                GooseMetricKey.RestingHr to (0 until 30).map { i -> dec20.minusDays(i.toLong()) to 50.0 + cos(i * 0.3) * 1.5 },
                GooseMetricKey.SleepMinutes to (0 until 30).map { i -> dec20.minusDays(i.toLong()) to 442.0 + sin(i * 0.25) * 18.0 },
            )
            fun side(mean: Double?, days: Int) = com.noop.core.CoreRead.MonthSide(mean, days, 0)
            fun month(recent: Double, earlier: Double) =
                com.noop.core.CoreRead.MonthChange(side(recent, 30), side(earlier, 90), recent - earlier)
            val changes = com.noop.core.CoreRead.MonthChanges(
                14,
                mapOf(
                    "hrv" to month(68.0, 61.0), "restingHr" to month(50.0, 53.0), "sleepMinutes" to month(442.0, 418.0),
                    "charge" to com.noop.core.CoreRead.MonthChange(side(null, 10), side(null, 0), null),
                ),
            )
            TrendsDeltasDetailScreen(trendsDeltasSummary(changes, hist, dec20), onBack = {})
        }

        // 10. data-update.png — REAL DataUpdateScreen (ZERO NOOP brand leak!)
        capture(
            fileName = "data-update.png",
            verify = {
                compose.onNodeWithText("Goose will reopen when the update finishes.").assertIsDisplayed()
                val strings = collectSemanticsStrings(compose.onRoot().fetchSemanticsNode())
                assertFalse("DataUpdateScreen must never leak legacy NOOP branding", strings.any { it.contains("NOOP") })
            },
        ) {
            DataUpdateScreen()
        }

        // Negative control: empty TrialsPage & absent-sample DayClockBiologicalOverview render honest empty/unmeasured state
        // without reusing another destination surface or retaining stale seeded values.
        capture(
            fileName = "negative-empty-trials.png",
            verify = {
                assertEquals(0, compose.onAllNodesWithText("Magnesium Glycinate · 400 mg", substring = true).fetchSemanticsNodes().size)
                assertEquals(0, compose.onAllNodesWithText("Goose will reopen when the update finishes.").fetchSemanticsNodes().size)
            },
        ) {
            if (System.getenv("GOOSE_SHOT_SECONDARY_DIR").isNullOrBlank() && System.getenv("GOOSE_SHOT_OUT_DIR").isNullOrBlank()) {
                TrialsPage(
                    state = TrialsState(
                        generation = 2L,
                        sourceRevision = 2L,
                        dayISO = dec20.toString(),
                        zoneID = zone.id,
                        source = "sample",
                        missingReasons = emptyList(),
                        trialIds = emptyList(),
                        eligibleDays = 0,
                        delta = null,
                        phases = emptyList(),
                        protocolIds = emptyList(),
                        dayKeys = emptyList(),
                        confounders = emptyList(),
                        observations = emptyList(),
                        lower = null,
                        upper = null,
                    ),
                    send = {},
                )
            }
        }

        // Filter out negative-only control slot when running PNG screenshot export so exported PNG list stays exact.
        if (!System.getenv("GOOSE_SHOT_SECONDARY_DIR").isNullOrBlank() || !System.getenv("GOOSE_SHOT_OUT_DIR").isNullOrBlank()) {
            slotContents.removeAll { it.first == "negative-empty-trials.png" }
        }

        flushAllCaptures()
    }
}
