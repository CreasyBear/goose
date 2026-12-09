package com.noop.ui.goose


import com.noop.ui.GooseDrilldownRoute
import com.noop.ui.GooseDrilldownRouter
import com.noop.ui.GooseNavEvent
import com.noop.ui.NativeGooseDestination
import com.noop.ui.trends.GooseLongitudinalOverlayMath
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.nutrition.*

import com.noop.ui.biohack.*
import com.noop.biohack.BiomarkerPanel
import com.noop.biohack.BiomarkerReading
import com.noop.biohack.BiomarkerVault
import com.noop.biohack.PkMultiWeekStepMarkersSnapshot
import com.noop.biohack.PkOverlaySnapshot
import com.noop.biohack.ReferenceRange
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkBiometricDayPoint
import com.noop.biohack.pk.PkBiometricOverlaySummary
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkForecastTail
import com.noop.biohack.pk.PkSamplePoint
import com.noop.core.CoreBody
import com.noop.core.CoreEnergyDetail
import com.noop.core.CoreFood
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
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
class GooseReorgBWaveCTest {

    private fun locateGooseDir(): File {
        val candidates = listOf(
            File("src/main/java/com/noop/ui/goose"),
            File("app/src/main/java/com/noop/ui/goose"),
            File("android/app/src/main/java/com/noop/ui/goose"),
            File("noop-android/android/app/src/main/java/com/noop/ui/goose"),
        )
        val dir = candidates.firstOrNull { it.isDirectory }
        assertNotNull("Unable to locate com/noop/ui/goose directory", dir)
        return dir!!
    }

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
            compoundId = PkCompoundCatalog.TIRZEPATIDE_SC.id,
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
            compound = PkCompoundCatalog.TIRZEPATIDE_SC,
            windowStartDayIso = start.toString(),
            windowEndDayIso = start.plusDays(13).toString(),
            windowDays = 30,
            lookbackStartEpochSec = 1_756_000_000L,
            overlay = PkBiometricOverlaySummary(
                compoundId = PkCompoundCatalog.TIRZEPATIDE_SC.id,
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
        assertEquals(PkCompoundCatalog.TIRZEPATIDE_SC.name, model.compoundName)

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
    // 2. Closed-Loop Food & Energy (3-Route TDEE Rail & Unified 30D History)
    // -------------------------------------------------------------------------

    @Test
    fun foodEnergy_tdeeRailAndUnified30dHistoryComputeNormalizedCoordinates() {
        val corridor = TdeeCorridorSummary(
            formulaRow = TdeeCorridorEntry("FORMULA TDEE", "Mifflin · Light", "2,350 kcal/d", 2350.0),
            strapRow = TdeeCorridorEntry("MG STRAP MEASURED", "21/28d measured", "2,520 kcal/d", 2520.0),
            adaptiveRow = TdeeCorridorEntry("ADAPTIVE FOOD + SCALE", "24 complete days", "2,440 ± 90 kcal/d", 2440.0),
            spreadLine = "170 kcal spread",
            tefLine = "TEF ~210 kcal/d",
            strapBiasLine = "Strap reads +3% above food+scale",
            adaptiveLowKcal = 2350.0,
            adaptiveHighKcal = 2530.0,
        )
        val rail = GooseFoodEnergyModels.computeTdeeCalibrationRailGeometry(corridor)
        assertNotNull(rail)
        assertNotNull(rail!!.formulaFrac)
        assertNotNull(rail.strapFrac)
        assertNotNull(rail.adaptiveCenterFrac)
        assertNotNull(rail.adaptiveLowFrac)
        assertNotNull(rail.adaptiveHighFrac)
        assertTrue(rail.adaptiveLowFrac!! < rail.adaptiveCenterFrac!!)
        assertTrue(rail.adaptiveCenterFrac!! < rail.adaptiveHighFrac!!)
        assertTrue(rail.formulaFrac!! < rail.strapFrac!!)

        // Unified 30D Intake vs Burn + Scale Weight
        val detail = CoreEnergyDetail.Detail(
            day = "2026-11-29",
            today = "2026-11-30",
            comparison = "sevenDay",
            selected = null,
            points = emptyList(),
            bands = emptyList(),
            comparisonPoints = emptyList(),
            comparisonCaption = null,
            comparisonUnavailable = null,
            movementKcal = null,
            trainingKcal = null,
            usualTotal = 2400.0,
            summaries = listOf(
                CoreEnergyDetail.Summary(
                    day = "2026-11-28", total = 2300.0, active = 650.0, basal = 1650.0, bmr24h = 1650.0,
                    projectedLow = null, projectedHigh = null, source = "measured", sourceLabel = "Strap",
                    confidence = "high", confidenceLabel = "High", compactLine = null,
                ),
                CoreEnergyDetail.Summary(
                    day = "2026-11-29", total = 2600.0, active = 950.0, basal = 1650.0, bmr24h = 1650.0,
                    projectedLow = null, projectedHigh = null, source = "measured", sourceLabel = "Strap",
                    confidence = "high", confidenceLabel = "High", compactLine = null,
                ),
            ),
            intake = mapOf("2026-11-28" to 2100.0, "2026-11-29" to 2750.0),
        )
        val body = CoreBody.Snapshot(
            weight = listOf(
                CoreBody.Reading("2026-11-28", 76.2, "manual", "w1", 1_764_288_000L),
                CoreBody.Reading("2026-11-29", 75.9, "manual", "w2", 1_764_374_400L),
            ),
            weighIns = emptyList(),
            bodyFat = emptyList(),
            height = null,
            measured = emptyList(),
            unmeasured = emptyList(),
            changes = emptyList(),
            weightChangeKg = -0.3,
            navyEstimate = null,
            navyMissing = emptyList(),
        )
        val unified = GooseFoodEnergyModels.buildUnifiedEnergyHistory30d(detail, body)
        assertEquals(2, unified.days.size)
        val d1 = unified.days[0]
        val d2 = unified.days[1]
        assertEquals(-200.0, d1.netBalanceKcal!!, 1e-6)
        assertEquals(150.0, d2.netBalanceKcal!!, 1e-6)
        assertEquals(76.2, d1.scaleWeightKg!!, 1e-6)
        assertEquals(75.9, d2.scaleWeightKg!!, 1e-6)
        assertNotNull(unified.weightDomainKg)
        assertTrue(unified.burnMaxKcal >= 2750.0)
    }

    // -------------------------------------------------------------------------
    // 3. AHEI-2010 Center-Zero Diverging Butterfly Chart Math
    // -------------------------------------------------------------------------

    @Test
    fun aheiButterfly_splitsPositivesRightAndLimitDeductionsLeftFromCenterZero() {
        val score = CoreFood.Score(
            score = 72.0,
            loggedDays = 6,
            processedShare = 0.14,
            parts = listOf(
                CoreFood.ScorePart("vegetables", points = 8.0, amountPerDay = 4.2),
                CoreFood.ScorePart("fishOmega3", points = 10.0, amountPerDay = 300.0),
                CoreFood.ScorePart("sugaryDrinks", points = 4.0, amountPerDay = 1.0), // deduction = -6.0
                CoreFood.ScorePart("sodium", points = 10.0, amountPerDay = 1800.0),   // deduction = 0.0
            ),
        )
        val ledger = GooseFoodPlanModels.buildAheiLedger(score, male = true)
        val bars = GooseFoodPlanModels.buildAheiButterflyBars(ledger)
        assertEquals(4, bars.size)

        val fish = bars.first { it.component == "fishOmega3" }
        assertFalse(fish.isDeduction)
        assertEquals(0.5f, fish.barStartFrac, 1e-5f)
        assertEquals(1.0f, fish.barEndFrac, 1e-5f)
        assertEquals("+10", fish.signedPointsText)

        val veg = bars.first { it.component == "vegetables" }
        assertFalse(veg.isDeduction)
        assertEquals(0.5f, veg.barStartFrac, 1e-5f)
        assertEquals(0.9f, veg.barEndFrac, 1e-5f)

        val sugary = bars.first { it.component == "sugaryDrinks" }
        assertTrue(sugary.isDeduction)
        assertEquals(0.2f, sugary.barStartFrac, 1e-5f)
        assertEquals(0.5f, sugary.barEndFrac, 1e-5f)
        assertEquals("-6", sugary.signedPointsText)

        val sodium = bars.first { it.component == "sodium" }
        assertTrue(sodium.isDeduction)
        assertEquals(0.5f, sodium.barStartFrac, 1e-5f)
        assertEquals(0.5f, sodium.barEndFrac, 1e-5f)
        assertEquals("0", sodium.signedPointsText)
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
    fun bloodworkVaultRoute_roundTripsThroughDrilldownRouterAndPassesStaticGuards() {
        val routeDefault = GooseDrilldownRoute.BloodworkVault()
        val routeMarker = GooseDrilldownRoute.BloodworkVault(initialMarkerKey = "apob")

        assertEquals(NativeGooseDestination.BLOODWORK_VAULT, GooseDrilldownRouter.resolveNativeDestination(routeDefault))
        assertEquals(NativeGooseDestination.BLOODWORK_VAULT, GooseDrilldownRouter.resolveNativeDestination(routeMarker))

        val stack = GooseDrilldownRouter.navigate(emptyList(), GooseNavEvent.Push(routeDefault))
        val stack2 = GooseDrilldownRouter.navigate(stack, GooseNavEvent.Push(routeMarker))
        val restored = GooseDrilldownRouter.deserializeStack(GooseDrilldownRouter.serializeStack(stack2))
        assertEquals(stack2, restored)
        assertEquals(routeDefault, GooseDrilldownRouter.navigate(restored, GooseNavEvent.Pop).last())

        // Static hygiene & subtractive architecture guards across all Lane B / Wave C touched files
        val dir = locateGooseDir()
        assertFalse("Duplicate GoosePkBiometricOverlayChart.kt must be deleted", File(dir, "GoosePkBiometricOverlayChart.kt").exists())

        val foodEnergySrc = waveDSource(dir, "GooseFoodEnergyScreen.kt")
        assertFalse("BurnRateOscilloscopePanel must be deleted", foodEnergySrc.contains("fun BurnRateOscilloscopePanel"))
        assertFalse("Redundant MEAL TIMING & RHR NADIR card must be deleted", foodEnergySrc.contains("MEAL TIMING & RHR NADIR"))
        assertFalse("CorridorTableRow must be replaced by spatial rail", foodEnergySrc.contains("fun CorridorTableRow"))
        assertFalse("Legacy 3-way EnergyHistory30dPanel must be deleted", foodEnergySrc.contains("fun EnergyHistory30dPanel"))
        assertFalse("Zero vertical gradients on Food/Energy charts", foodEnergySrc.contains("verticalGradient"))
        assertTrue("Food/Energy must host DayClockProfile", foodEnergySrc.contains("DayClockProfile("))

        val foodPlanSrc = waveDSource(dir, "GooseFoodPlanTab.kt")
        assertTrue("GooseFoodPlanTab must virtualize into LazyColumn or GoosePageShell", foodPlanSrc.contains("GoosePageShell(") || foodPlanSrc.contains("LazyColumn("))
        assertFalse("GooseFoodPlanTab must not block nutrients with INACTIVE panel", foodPlanSrc.contains("trailing = \"INACTIVE\""))
        assertTrue("GooseFoodPlanTab must render GooseDivergingEffectBar for AHEI", foodPlanSrc.contains("GooseDivergingEffectBar("))
        assertFalse("Zero vertical gradients in GooseFoodPlanTab", foodPlanSrc.contains("verticalGradient"))

        val bloodworkSrc = File(dir.parentFile, "biohack/BloodworkScreen.kt").readText(Charsets.UTF_8)
        assertTrue("BloodworkScreen must draw the range on the shared proportion track", bloodworkSrc.contains("GooseProportionTrack("))
        assertFalse("BloodworkScreen must not use raw runCatching in suspend code", bloodworkSrc.contains("runCatching {"))
        assertTrue("BloodworkScreen must pair draws off-Main via LabBookProjection", bloodworkSrc.contains("pairMarkerDrawsToWearableTrails("))

        val chartPrimSrc = File(dir, "GooseChartPrimitives.kt").readText(Charsets.UTF_8)
        assertFalse("Zero vertical gradients in GooseChartPrimitives", chartPrimSrc.contains("verticalGradient"))
        assertTrue("GooseChartPrimitives must render LongitudinalExposureOverlay", chartPrimSrc.contains("drawLongitudinalOverlay("))
    }
}
