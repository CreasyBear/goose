package com.noop.ui.goose

import android.app.Application
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.noop.biohack.BiomarkerPanel
import com.noop.biohack.BiomarkerReading
import com.noop.biohack.BiomarkerVault
import com.noop.biohack.PkMultiWeekStepMarkersSnapshot
import com.noop.biohack.PkOverlaySnapshot
import com.noop.biohack.ReferenceRange
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkBiometricDayPoint
import com.noop.biohack.pk.PkBiometricOverlaySummary
import com.noop.biohack.pk.PkForecastTail
import com.noop.biohack.pk.PkSamplePoint
import com.noop.core.Result
import com.noop.corebridge.FoodAdapter
import com.noop.domain.ChartPoint
import com.noop.domain.GooseChartRange
import com.noop.domain.ScrubReadout
import com.noop.readmodel.DietPlanRequest
import com.noop.readmodel.DietQualityRequest
import com.noop.readmodel.FoodDayState
import com.noop.readmodel.FoodEnergyRequest
import com.noop.readmodel.FoodMealSummary
import com.noop.ui.FoodDayPage
import com.noop.ui.MarkerLibrary
import com.noop.ui.MarkerLibraryIntent
import com.noop.ui.MarkerRead
import com.noop.ui.biohack.PkBiometricMetric
import com.noop.ui.biohack.buildUnitSafeBloodworkSummary
import com.noop.ui.biohack.computeBiomarkerRangeFractions
import com.noop.ui.biohack.pairMarkerDrawsToWearableTrails
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.presenter.FoodChild
import com.noop.ui.presenter.GooseDoor
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.presenter.JournalSegment
import com.noop.ui.presenter.ROOT_TABS_STATE_KEY
import com.noop.ui.presenter.decodeRoute
import com.noop.ui.presenter.encodeRoute
import com.noop.ui.trends.GooseLongitudinalOverlayMath
import com.noop.ui.trends.GooseMetricKey
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate

/**
 * Targeted unit & architecture regression suite for Deep Reorg Lane B + `RC-H11` Wave C:
 * 1. `LongitudinalExposureOverlay` (hollow-core daily `[trough, peak]` depot band, titration markers,
 *    regimen phase spans, `+14D` forecast tail, universal `14D / 30D / 90D` metric eligibility).
 * 2. Closed-loop Food & Energy: spatial 3-route TDEE calibration rail + unified 30D Intake vs Burn + Scale Weight.
 * 3. AHEI-2010 Center-Zero Diverging Butterfly math (amber deductions left, emerald positives right).
 * 4. `BiomarkerRangeBulletBar` `(prev -> latest)` vector trajectory normalization + `LabBookProjection.pairMarkerToWearable`
 *    14-day trailing strap pairing (`RHR`, `HRV`, `Sleep`).
 * 5. `GooseDrilldownRoute.BloodworkVault` first-class native routing & serialization + static guards.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GooseOverlayFoodAndBloodworkTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

    // -------------------------------------------------------------------------
    // 1. LongitudinalExposureOverlay + Multi-Week Trends Unification
    // -------------------------------------------------------------------------

    @Test
    fun longitudinalOverlay_supportsAnyMetricAcross14d30d90dAndNormalizesHollowDepotBand() {
        // Universal 14D / 30D / 90D eligibility on arbitrary metrics (RHR, HRV, Charge, Deep, Strain)
        val testMetrics = listOf(
            GooseMetricKey.RestingHr,
            GooseMetricKey.Hrv,
            GooseMetricKey.Charge,
            GooseMetricKey.DeepMinutes,
            GooseMetricKey.Strain,
        )
        for (m in testMetrics) {
            assertFalse("${m.name} 7D should not attach multi-week overlay", m.supportsLongitudinalExposureOverlay(GooseChartRange.D7))
            assertTrue("${m.name} 14D must support overlay", m.supportsLongitudinalExposureOverlay(GooseChartRange.D14))
            assertTrue("${m.name} 30D must support overlay", m.supportsLongitudinalExposureOverlay(GooseChartRange.D30))
            assertTrue("${m.name} 90D must support overlay", m.supportsLongitudinalExposureOverlay(GooseChartRange.D90))
            assertFalse("${m.name} 1Y should not attach multi-week overlay", m.supportsLongitudinalExposureOverlay(GooseChartRange.Y1))
        }

        val start = LocalDate.of(2026, 10, 1)
        val overlayDays = (0 until 14).map { idx ->
            val day = start.plusDays(idx.toLong())
            PkBiometricDayPoint(
                dayIso = day.toString(),
                pkPeakCanonical = 2.0 + idx * 0.25,
                pkMeanCanonical = 1.6 + idx * 0.22,
                pkTroughCanonical = 1.2 + idx * 0.18,
                restingHrBpm = 52.0 + idx * 0.2,
                hrvMs = 68.0 - idx * 0.3,
                titrationStepLabel = if (idx == 7) "5 mg" else null,
            )
        }
        val forecastTail = PkForecastTail(
            compoundId = ClinicalCatalog.TIRZEPATIDE_SC.id,
            displayUnit = DoseUnit.MG,
            points = listOf(
                PkSamplePoint(epochSec = 1_760_400_000L, centralCanonical = 4.8, totalCanonical = 4.8),
                PkSamplePoint(epochSec = 1_761_609_600L, centralCanonical = 5.2, totalCanonical = 5.2),
            ),
            startEpochSec = 1_760_400_000L,
            endEpochSec = 1_761_609_600L,
            plannedDoseEpochsSec = listOf(1_760_400_000L),
            label = "Projected if adherent",
        )
        val snapshot = PkOverlaySnapshot(
            compound = ClinicalCatalog.TIRZEPATIDE_SC,
            windowStartDayIso = start.toString(),
            windowEndDayIso = start.plusDays(13).toString(),
            windowDays = 30,
            lookbackStartEpochSec = 1_756_000_000L,
            overlay = PkBiometricOverlaySummary(
                compoundId = ClinicalCatalog.TIRZEPATIDE_SC.id,
                days = overlayDays,
                preStartBaselineRhrBpm = 51.0,
                recent14dMeanRhrBpm = 53.3,
                deltaRhrBpm = 2.3,
                preStartBaselineHrvMs = 70.0,
                recent14dMeanHrvMs = 66.0,
                deltaHrvMs = -4.0,
            ),
            confirmedDoses = emptyList(),
            activeSchedule = null,
            forecastTail = forecastTail,
        )

        val (series, model) = GooseLongitudinalOverlayMath.buildPkOverlaySeries(
            snapshot = snapshot,
            metric = PkBiometricMetric.RHR,
            showForecast = true,
            dayContextTagsByIso = emptyMap(),
            revision = 1L,
            zoneId = "UTC",
        )
        val ov = series.longitudinalOverlay
        assertNotNull("Expected LongitudinalExposureOverlay on unified PK series", ov)
        assertEquals(14, ov!!.depotPoints.size)
        assertTrue("Forecast tail should populate forecastPoints", ov.forecastPoints.size == 2)
        assertTrue("Forecast seam should be enabled", ov.showForecastSeam)
        assertTrue("Every depot point must satisfy 0 <= trough <= peak <= 1", ov.depotPoints.all {
            it.troughNorm in 0f..1f && it.peakNorm in 0f..1f && it.peakNorm >= it.troughNorm
        })
        assertEquals("Expected 1 titration step marker", 1, series.markers.size)
        assertEquals("5 mg", series.markers.single().label)
        assertEquals(ClinicalCatalog.TIRZEPATIDE_SC.name, model.compoundName)

        // Non-kinetic regimen phase spans + kinetic depot projected onto arbitrary Deep Sleep points
        val metricPoints = overlayDays.mapIndexed { idx, d ->
            val ld = LocalDate.parse(d.dayIso)
            ChartPoint(
                xKey = d.dayIso,
                xFraction = idx.toDouble() / 13.0,
                day = ld,
                endDay = ld,
                value = 95.0 + idx,
            )
        }
        val regimenByDay = (2..10).associate { idx ->
            start.plusDays(idx.toLong()).toString() to "Creatine 5g"
        }
        val markersSnap = PkMultiWeekStepMarkersSnapshot(
            windowStartDayIso = start.toString(),
            windowEndDayIso = start.plusDays(13).toString(),
            windowDays = 14,
            markers = emptyList(),
            dayContextTagsByIso = emptyMap(),
            activeRegimenSummaryByDayIso = regimenByDay,
            hasMultiWeekRegimen = true,
        )
        val metricOv = GooseLongitudinalOverlayMath.buildMetricOverlay(metricPoints, snapshot, markersSnap)
        assertNotNull(metricOv)
        assertEquals(14, metricOv!!.depotPoints.size)
        assertEquals(1, metricOv.regimenSpans.size)
        assertEquals("Creatine 5g", metricOv.regimenSpans.single().label)
        assertTrue(metricOv.regimenSpans.single().endFraction > metricOv.regimenSpans.single().startFraction)

        // Enriched scrub readout carries depot context
        val baseReadout = ScrubReadout(primaryLabel = "OCT 8", contextLabel = "DEEP SLEEP", valueText = "1h 42m")
        val enriched = GooseLongitudinalOverlayMath.enrichReadoutWithDepot(baseReadout, metricOv, 0.5f)
        assertTrue("Expected compound name in enriched scrub context: ${enriched.contextLabel}", enriched.contextLabel.contains("Tirzepatide"))
    }

    // -------------------------------------------------------------------------
    // 2. Closed-Loop Food & Energy (FoodAdapter Energy Balance & Weigh-In Series)
    // -------------------------------------------------------------------------

    @Test
    fun foodEnergy_tdeeRailAndUnified30dHistoryComputeNormalizedCoordinates() = runBlocking {
        FoodAdapter.resetForTest()
        try {
            FoodAdapter.runtimeAvailable = { true }
            FoodAdapter.runtimeCall = { op, argsRaw ->
                when (op) {
                    "food.day" -> {
                        val d = JSONObject(argsRaw).optString("day")
                        val kcal = if (d == "2026-11-28") 2100.0 else 2750.0
                        """{"day":"$d","meals":[{"kind":"dinner","start":100,"entries":[],"totals":{"energy_kcal":$kcal}}],"totals":{"energy_kcal":$kcal}}"""
                    }
                    "energy.detail" -> {
                        val d = JSONObject(argsRaw).optString("day")
                        val total = if (d == "2026-11-28") 2300.0 else 2600.0
                        """{"today":"2026-11-30","day":"$d","selected":{"day":"$d","total":$total,"source":"measured"}}"""
                    }
                    "energy.plan" -> """{"measuredDays":21,"totalDays":28,"currentFormula":"mifflinStJeor"}"""
                    "body.snapshot" -> """{"weight":[{"day":"2026-11-28","value":76.2},{"day":"2026-11-29","value":75.9}]}"""
                    else -> null
                }
            }

            val d1 = (FoodAdapter.foodEnergy(
                FoodEnergyRequest(1L, "live", 1L, 1_764_500_000L, "2026-11-28", "UTC", "default", null),
            ) as Result.Ok).value
            val d2 = (FoodAdapter.foodEnergy(
                FoodEnergyRequest(1L, "live", 1L, 1_764_500_000L, "2026-11-29", "UTC", "default", null),
            ) as Result.Ok).value

            assertEquals(-200.0, d1.balanceKcal!!, 1e-6)
            assertEquals(150.0, d2.balanceKcal!!, 1e-6)
            assertEquals(21.0 / 28.0, d1.coverage!!, 1e-6)
            assertTrue("bmr_formula:mifflinStJeor" in d1.assumptions)

            val plan = (FoodAdapter.dietPlan(
                DietPlanRequest(1L, "live", 1L, 1_764_500_000L, "2026-11-29", "UTC", "wearer", 1L, "strap", emptyList()),
            ) as Result.Ok).value
            assertEquals(listOf(76.2, 75.9), plan.weighInsKg)
        } finally {
            FoodAdapter.resetForTest()
        }
    }

    // -------------------------------------------------------------------------
    // 3. AHEI Diet Quality Projection (Positives & Limit Components)
    // -------------------------------------------------------------------------

    @Test
    fun aheiButterfly_splitsPositivesRightAndLimitDeductionsLeftFromCenterZero() = runBlocking {
        FoodAdapter.resetForTest()
        try {
            FoodAdapter.runtimeAvailable = { true }
            FoodAdapter.runtimeCall = { op, _ ->
                if (op == "food.week") {
                    JSONObject()
                        .put("loggedDays", 6)
                        .put(
                            "score",
                            JSONObject()
                                .put("score", 72.0)
                                .put("loggedDays", 6)
                                .put("processedShare", 0.14)
                                .put(
                                    "parts",
                                    JSONArray()
                                        .put(JSONObject().put("component", "vegetables").put("points", 8.0))
                                        .put(JSONObject().put("component", "fishOmega3").put("points", 10.0))
                                        .put(JSONObject().put("component", "sugaryDrinks").put("points", 4.0))
                                        .put(JSONObject().put("component", "sodium").put("points", 10.0)),
                                ),
                        )
                        .toString()
                } else {
                    null
                }
            }

            val quality = (FoodAdapter.dietQuality(
                DietQualityRequest(1L, "live", 1L, 1_764_500_000L, "2026-11-29", "UTC", "male", "ahei", 7),
            ) as Result.Ok).value
            assertEquals(72.0, quality.ahei!!, 1e-6)
            assertEquals(6, quality.daysMeasured)
            assertEquals(0.14, quality.processedShare!!, 1e-6)
            assertEquals(listOf(8.0, 10.0, 4.0, 10.0), quality.components)
        } finally {
            FoodAdapter.resetForTest()
        }
    }

    // -------------------------------------------------------------------------
    // 4. Bloodwork Vector Trajectory Bullet + 14-Day Trailing Strap Pairing
    // -------------------------------------------------------------------------

    @Test
    fun bloodworkBulletGeometry_normalizesPreviousToLatestVectorAndPairs14dWearableTrails() {
        val std = ReferenceRange(min = 30.0, max = 130.0)
        val opt = ReferenceRange(min = 40.0, max = 80.0)

        // Backward-compatible 3-arg call
        val single = computeBiomarkerRangeFractions(value = 72.0, standardBand = std, optimalBand = opt)
        assertNull(single.previousFrac)
        assertTrue(single.markerFrac in single.optStart..single.optEnd)

        // 4-arg (prev -> latest) vector trajectory moving from 112 down to 72 (into optimal)
        val traj = computeBiomarkerRangeFractions(value = 72.0, standardBand = std, optimalBand = opt, previousValue = 112.0)
        val trajPrev = traj.previousFrac
        assertNotNull(trajPrev)
        assertTrue("Previous draw (112) must lie to the right of latest draw (72)", trajPrev!! > traj.markerFrac)
        assertTrue(trajPrev in 0f..1f)
        assertTrue(traj.markerFrac in traj.optStart..traj.optEnd)

        // Out-of-range previous draw still fits inside [0, 1]
        val extreme = computeBiomarkerRangeFractions(value = 72.0, standardBand = std, optimalBand = opt, previousValue = 220.0)
        val extremePrev = extreme.previousFrac
        assertNotNull(extremePrev)
        assertTrue(extremePrev!! > extreme.stdEnd)
        assertTrue(extremePrev <= 1f)

        // LabBookProjection.pairMarkerToWearable 14d trailing pairing for RHR, HRV, Sleep
        val markerSeries = listOf("2026-09-15" to 96.0, "2026-11-15" to 74.0)
        val rhrSeries = listOf("2026-09-10" to 56.0, "2026-09-14" to 54.0, "2026-11-10" to 50.0, "2026-11-15" to 48.0)
        val hrvSeries = listOf("2026-09-12" to 58.0, "2026-11-12" to 72.0, "2026-11-14" to 76.0)
        val sleepSeries = listOf("2026-11-14" to 450.0, "2026-11-15" to 480.0)

        val pairings = pairMarkerDrawsToWearableTrails(
            markerSeries = markerSeries,
            rhrSeries = rhrSeries,
            hrvSeries = hrvSeries,
            sleepMinutesSeries = sleepSeries,
            windowDays = 14,
        )
        assertEquals(2, pairings.size)
        // Sorted newest draw first
        val latest = pairings[0]
        assertEquals("2026-11-15", latest.drawDay)
        assertEquals(74.0, latest.markerValue, 1e-6)
        assertEquals(49.0, latest.rhr14dMeanBpm!!, 1e-6)
        assertEquals(74.0, latest.hrv14dMeanMs!!, 1e-6)
        assertEquals(7.75, latest.sleep14dMeanHours!!, 1e-6)
        assertEquals(2, latest.maxCoverageDays)

        val prior = pairings[1]
        assertEquals("2026-09-15", prior.drawDay)
        assertEquals(55.0, prior.rhr14dMeanBpm!!, 1e-6)
        assertEquals(58.0, prior.hrv14dMeanMs!!, 1e-6)
        assertNull(prior.sleep14dMeanHours)

        // Unit-safe display preserves safePreviousValue only when units match
        val panels = listOf(
            BiomarkerPanel("p1", "2026-09-15", "Lab", listOf(BiomarkerReading("apob", "ApoB", 96.0, "mg/dL", "2026-09-15", "Lab"))),
            BiomarkerPanel("p2", "2026-11-15", "Lab", listOf(BiomarkerReading("apob", "ApoB", 74.0, "mg/dL", "2026-11-15", "Lab"))),
        )
        val summary = buildUnitSafeBloodworkSummary(BiomarkerVault.computeLongitudinalDeltas(panels), panels)
        assertEquals(96.0, summary.rows.single().safePreviousValue!!, 1e-6)
    }

    // -------------------------------------------------------------------------
    // 5. BloodworkVault Routing + Reorg Lane B / Wave C Architecture Guards
    // -------------------------------------------------------------------------

    @Test
    fun bloodworkVaultRoute_roundTripsThroughRouterAndPassesStaticGuards() {
        val routeDefault = GooseRoute.BloodworkVault()
        val routeMarker = GooseRoute.BloodworkVault(initialMarkerKey = "apob")

        val router = GooseRouter(
            initialDoor = GooseDoor.Journal,
            initialJournalSegment = JournalSegment.Food,
            initialEpochDay = LocalDate.of(2026, 11, 28).toEpochDay(),
        )
        router.push(routeDefault)
        router.push(routeMarker)
        val encoded = router.stack.mapNotNull { encodeRoute(it.second) }
        val restored = encoded.mapNotNull { decodeRoute(it, emptyList()) }
        assertEquals(listOf<GooseRoute>(routeDefault, routeMarker), restored)
        router.clearStack()

        // Seed synthetic lab draws (ApoB 96 -> 74 mg/dL, Ferritin 118 ng/mL) and distinct Food dashboard/plan state.
        val seededFoodState = FoodDayState(
            generation = 1L,
            sourceRevision = 1L,
            dayISO = "2026-11-28",
            zoneID = "UTC",
            source = "core",
            missingReasons = emptyList(),
            mealIds = listOf("meal-salmon"),
            energyKcal = 2140.0,
            proteinG = 148.0,
            goalKcal = 2350.0,
            mealTimesSec = listOf(1_764_331_200L),
            fedState = listOf(1.0),
            traceEpochSec = listOf(1_764_331_200L),
            eatenKcal = listOf(2140.0),
            burnedKcal = listOf(2300.0),
            complete = false,
            undoTokens = emptyList(),
            meals = listOf(
                FoodMealSummary(
                    id = "meal-salmon",
                    title = "Wild salmon & quinoa",
                    epochSec = 1_764_331_200L,
                    kcal = 780.0,
                    proteinG = 54.0,
                    carbsG = 62.0,
                    fatG = 31.0,
                ),
            ),
            hasDietPlan = true,
        )
        var vaultPopulated by mutableStateOf(true)
        var selectedMarker by mutableStateOf<String?>("apob")
        lateinit var holderRef: SaveableStateHolder
        lateinit var foodSubTab: androidx.compose.runtime.MutableState<FoodChild>

        compose.setContent {
            GooseTheme {
                val holder = rememberSaveableStateHolder()
                holderRef = holder
                val top = router.topEntry
                if (top == null) {
                    holder.SaveableStateProvider(ROOT_TABS_STATE_KEY) {
                        foodSubTab = rememberSaveable { mutableStateOf(FoodChild.PLAN) }
                        // FoodDayPage is a section in the Journal page's scrolling list.
                        LazyColumn { item { FoodDayPage(seededFoodState) {} } }
                    }
                } else {
                    holder.SaveableStateProvider(top.first) {
                        val active = top.second as GooseRoute.BloodworkVault
                        val histories = if (vaultPopulated) {
                            mapOf(
                                "apob" to listOf(
                                    MarkerRead.Draw("ApoB", "2026-11-15", "74", "mg/dL", "-22 mg/dL vs 2026-09-15"),
                                    MarkerRead.Draw("ApoB", "2026-09-15", "96", "mg/dL", null),
                                ),
                                "ferritin" to listOf(
                                    MarkerRead.Draw("Ferritin", "2026-11-15", "118", "ng/mL", null),
                                ),
                            )
                        } else {
                            emptyMap()
                        }
                        MarkerLibrary(
                            read = MarkerRead(
                                histories = histories,
                                selected = selectedMarker ?: active.initialMarkerKey,
                                inspectable = setOf("apob"),
                            ),
                            send = { intent ->
                                if (intent is MarkerLibraryIntent.Select) {
                                    selectedMarker = if (selectedMarker == intent.key) null else intent.key
                                }
                            },
                        )
                    }
                }
            }
        }
        compose.waitForIdle()

        // The repeat button also names this meal. Check the detail row and repeat action separately.
        fun assertMeal() {
            compose.onNode(hasText("Wild salmon & quinoa") and hasClickAction()).performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("food_day_repeat_cta").performScrollTo().assertIsDisplayed()
        }
        assertMeal()
        compose.runOnIdle { assertEquals(FoodChild.PLAN, foodSubTab.value) }

        // Navigate to Bloodwork from the shell: exact lab values & longitudinal delta render cleanly.
        compose.runOnIdle { assertTrue(router.push(routeMarker)) }
        compose.waitForIdle()
        assertEquals(1, router.stack.size)
        compose.onNodeWithText("ApoB").assertIsDisplayed()
        compose.onNode(hasTestTag("marker.apob") and hasText("74 mg/dL")).assertIsDisplayed()
        compose.onNode(hasText("74 mg/dL") and !hasClickAction()).assertIsDisplayed()
        compose.onNodeWithText("-22 mg/dL vs 2026-09-15").assertIsDisplayed()
        compose.onNodeWithText("Ferritin").assertIsDisplayed()
        compose.onNodeWithText("118 ng/mL").assertIsDisplayed()

        // Back restores Food's prior Journal/Food door and PLAN sub-tab without duplicate overlay or stack reset.
        compose.runOnIdle { assertTrue(router.handleBack(holderRef)) }
        compose.waitForIdle()
        assertTrue(router.stack.isEmpty())
        assertEquals(GooseDoor.Journal, router.door)
        assertEquals(JournalSegment.Food, router.journalSegment)
        assertMeal()
        compose.runOnIdle { assertEquals(FoodChild.PLAN, foodSubTab.value) }

        // Negative control: opening an empty Bloodwork vault renders explicit "No results yet" with zero stale lab numbers,
        // and Back still retains Food's selection.
        compose.runOnIdle {
            vaultPopulated = false
            selectedMarker = null
            assertTrue(router.push(routeDefault))
        }
        compose.waitForIdle()
        compose.onNodeWithTag("markers.empty").assertIsDisplayed()
        compose.onNodeWithText("No results yet").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithText("74 mg/dL").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("118 ng/mL").fetchSemanticsNodes().size)

        compose.onNodeWithTag("markers.empty").let {
            compose.runOnIdle { assertTrue(router.handleBack(holderRef)) }
        }
        compose.waitForIdle()
        assertMeal()
        compose.runOnIdle { assertEquals(FoodChild.PLAN, foodSubTab.value) }
    }
}
