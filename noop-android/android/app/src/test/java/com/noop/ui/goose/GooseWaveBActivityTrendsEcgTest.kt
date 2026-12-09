package com.noop.ui.goose


import com.noop.ui.GooseLogic
import com.noop.ui.StrainTargetBand
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import com.noop.ui.strain.GooseWorkoutHrMath
import com.noop.analytics.EffortScore
import com.noop.analytics.RouteMath
import com.noop.core.CoreTrainingSession
import com.noop.data.WorkoutRow
import com.noop.location.RoutePoint
import com.noop.mgcore.BeatInterval
import com.noop.ui.device.buildEcgTachogramModel
import com.noop.ui.device.ecgWindowStartCenteredAtFraction
import com.noop.ui.trends.attachGhostOverlayToSeries
import com.noop.ui.trends.toggleGhostTraceMetric
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate

/**
 * Targeted unit & structural regression tests for RC-H11 Wave B (`rc-h11-b`, Item `#165`):
 * - Move 1: 1-tap ghost trace co-movement overlay state & daily/bucketed alignment
 * - Move 2: 24h cumulative Borg 0–21 strain chronograph math & authoritative calibration
 * - Move 3: Modality-aware workouts (HRR BPM edges, Strength ledger, GPS route scrub) & live %HRR parity
 * - Move 4: 30s R-R beat-interval tachogram normalization, dropout gaps & >20% ΔRR descriptive ticks
 * - Token, honesty, copy & 2-layer drawWithCache structural guards
 */
class GooseWaveBActivityTrendsEcgTest {

    private fun locateGooseDir(): File {
        val candidates = listOf(
            File("src/main/java/com/noop/ui/goose"),
            File("app/src/main/java/com/noop/ui/goose"),
            File("android/app/src/main/java/com/noop/ui/goose"),
            File("noop-android/android/app/src/main/java/com/noop/ui/goose"),
        )
        return requireNotNull(candidates.firstOrNull { it.isDirectory }) {
            "Unable to locate com/noop/ui/goose directory"
        }
    }

    // -------------------------------------------------------------------------
    // Move 1: Ghost Trace Co-Movement Overlay
    // -------------------------------------------------------------------------

    @Test
    fun ghostTraceSelectionTogglesCleanlyAndRejectsPrimarySelfOverlay() {
        assertEquals(
            GooseMetricKey.Hrv,
            toggleGhostTraceMetric(primary = GooseMetricKey.Charge, currentGhost = null, tapped = GooseMetricKey.Hrv),
        )
        assertNull(
            toggleGhostTraceMetric(primary = GooseMetricKey.Charge, currentGhost = GooseMetricKey.Hrv, tapped = GooseMetricKey.Hrv),
        )
        assertEquals(
            GooseMetricKey.RestingHr,
            toggleGhostTraceMetric(primary = GooseMetricKey.Charge, currentGhost = GooseMetricKey.Hrv, tapped = GooseMetricKey.RestingHr),
        )
        assertNull(
            toggleGhostTraceMetric(primary = GooseMetricKey.Charge, currentGhost = GooseMetricKey.Hrv, tapped = GooseMetricKey.Charge),
        )
    }

    @Test
    fun attachGhostOverlayAlignsDailyAndBucketedPointsAndPreservesGaps() {
        val d1 = LocalDate.of(2026, 11, 20)
        val d2 = LocalDate.of(2026, 11, 21)
        val d3 = LocalDate.of(2026, 11, 22)
        val base = GooseChartSeries(
            datasetKey = DatasetKey("strap", "charge", "30D", "UTC", 1L),
            kicker = "CHARGE",
            title = "Recovery & HRV",
            unit = "%",
            colorRole = GooseChartColorRole.RECOVERY,
            markStyle = ChartMarkStyle.LINE,
            points = listOf(
                ChartPoint("2026-11-20", 0.0, day = d1, endDay = d1, value = 72.0),
                ChartPoint("2026-11-21", 0.5, day = d2, endDay = d2, value = 65.0),
                ChartPoint("2026-11-22", 1.0, day = d3, endDay = d3, value = 80.0),
            ),
            restSummaryValue = "72%",
            restSummaryTag = "AVG",
            restLegendText = "30D",
        )

        val overlaid = attachGhostOverlayToSeries(
            base = base,
            ghostMetric = GooseMetricKey.Hrv,
            ghostRawHistory = listOf(d1 to 64.0, d3 to 82.0),
        )
        assertEquals("HRV", overlaid.secondaryLabel)
        assertEquals("ms", overlaid.secondaryUnit)
        assertTrue(overlaid.datasetKey.windowKey.endsWith(":ghost:hrv"))
        assertTrue(overlaid.restLegendText!!.startsWith("VS HRV"))
        assertEquals(64.0, overlaid.points[0].secondaryValue!!, 1e-6)
        assertNull(overlaid.points[1].secondaryValue)
        assertEquals(82.0, overlaid.points[2].secondaryValue!!, 1e-6)
        assertEquals(PointQuality.GAP, overlaid.secondaryPoints[1].quality)

        // Bucketed span averages multiple ghost days inside [day..endDay]
        val bucketedBase = base.copy(
            isBucketedAggregate = true,
            points = listOf(
                ChartPoint("W1", 0.5, day = d1, endDay = d3, value = 72.0),
            ),
        )
        val bucketedOverlay = attachGhostOverlayToSeries(
            base = bucketedBase,
            ghostMetric = GooseMetricKey.Hrv,
            ghostRawHistory = listOf(d1 to 60.0, d2 to 70.0, d3 to 80.0),
        )
        assertEquals(70.0, bucketedOverlay.points.single().secondaryValue!!, 1e-6)

        // Non-overlapping ghost history leaves base untouched
        val untouched = attachGhostOverlayToSeries(
            base = base,
            ghostMetric = GooseMetricKey.Hrv,
            ghostRawHistory = listOf(LocalDate.of(2025, 1, 1) to 55.0),
        )
        assertEquals(base, untouched)
    }

    // -------------------------------------------------------------------------
    // Move 2: 24h Cumulative Strain Chronograph Math
    // -------------------------------------------------------------------------

    @Test
    fun cumulativeStrainChronographIsMonotonicCalibratedAndMarksWorkoutBands() {
        val dayStart = 1_760_000_000L
        val dayEnd = dayStart + 86_400L
        val window = EpochWindow(dayStart, dayEnd)
        val workoutStart = dayStart + 10 * 3600L
        val workoutEnd = workoutStart + 3600L

        val hrSamples = buildList {
            for (m in 0 until 600 step 5) add(TimedDatum(dayStart + m * 60L, 58.0))
            for (m in 600..660 step 5) add(TimedDatum(dayStart + m * 60L, 165.0))
            for (m in 780..1200 step 5) add(TimedDatum(dayStart + m * 60L, 64.0))
        }
        // The core's prefix scores (`read.dayEffort` curve): 0 until eligible, a workout climb, a prefix whose tail
        // credit dips, one above the stored day, and the day's own Effort last.
        val curve = (1..288).map { k ->
            val ts = dayStart + k * 300L
            ts to when {
                k < 120 -> 0.0
                k < 132 -> (k - 119) * 5.0
                k == 140 -> 58.0
                k == 200 -> 70.0
                else -> 60.0
            }
        }
        val workout = WorkoutRow(
            deviceId = "strap-1",
            startTs = workoutStart,
            endTs = workoutEnd,
            sport = "Running",
            source = "manual",
            avgHr = 165,
            maxHr = 178,
            strain = 62.0,
            energyKcal = 550.0,
            durationS = 3600.0,
        )
        val target = StrainTargetBand(min = 10.0, max = 14.0, guidance = "Build steadily.")
        val model = computeCumulativeStrainChronograph(
            curve = curve,
            hrPoints = hrSamples,
            dayWindow = window,
            workouts = listOf(workout),
            target = target,
            authoritativeDayStrain0To21 = 13.4,
        )

        assertTrue("Expected non-empty cumulative trace", model.points.size >= 10)
        // Strictly monotonic non-decreasing across entire 24h day
        for (i in 1 until model.points.size) {
            assertTrue(
                "Strain must be monotonic non-decreasing at index $i",
                model.points[i].strain21 >= model.points[i - 1].strain21 - 1e-9,
            )
        }
        // Never above the day's Strain, and ends on it exactly (60 × 0.21 = 12.6 rises to 13.4 only at the end)
        assertTrue(model.points.all { it.strain21 <= 13.4 })
        assertEquals("13.4", GooseLogic.formatStrain(model.points.last().strain21))
        assertEquals(13.4, model.points.last().strain21, 0.0)
        assertEquals(dayEnd, model.points.last().ts)
        // Each point carries the last heart rate at or before it
        assertEquals(165.0, model.points.first { it.ts == dayStart + 630 * 60L }.bpm, 0.0)
        assertEquals(13.4, model.finalStrain21!!, 1e-6)
        // Workout band mapped accurately to 10/24..11/24
        assertEquals(1, model.workoutBands.size)
        assertEquals(10f / 24f, model.workoutBands.single().startFrac, 1e-3f)
        assertEquals(11f / 24f, model.workoutBands.single().endFrac, 1e-3f)

        // Scrub index resolver locates closest fraction
        assertEquals(0, resolveStrainChronographScrubIndex(0f, model.points))
        assertEquals(model.points.lastIndex, resolveStrainChronographScrubIndex(1f, model.points))
        assertNull(resolveStrainChronographScrubIndex(Float.NaN, model.points))
    }

    @Test
    fun cumulativeStrainChronographDoesNotFabricateCurveWithoutHrSamples() {
        val window = EpochWindow(1_760_000_000L, 1_760_086_400L)
        val target = StrainTargetBand(min = 8.0, max = 12.0, guidance = "Light day.")
        val empty = computeCumulativeStrainChronograph(
            curve = listOf(window.endS to 45.0),
            hrPoints = emptyList(),
            dayWindow = window,
            workouts = emptyList(),
            target = target,
            authoritativeDayStrain0To21 = 9.5,
        )
        assertTrue(empty.points.isEmpty())
        assertEquals(9.5, empty.finalStrain21!!, 1e-6)
        assertEquals(8.0, empty.targetMin, 1e-6)
        assertEquals(12.0, empty.targetMax, 1e-6)
    }

    // -------------------------------------------------------------------------
    // Move 3: Modality-Aware Workouts & Live %HRR Parity
    // -------------------------------------------------------------------------

    @Test
    fun workoutZoneBpmEdgesAndLiveHrrZonesMatchPostWorkoutModel() {
        val hrrModel = GooseWorkoutHrMath.ZoneModel(
            maxHr = 190.0,
            restingHr = 50.0,
            scheme = EffortScore.ZoneScheme.HRR50,
        )
        val edges = workoutZoneBpmEdges(hrrModel)
        assertNotNull(edges)
        assertEquals(6, edges!!.size)
        // 50 + {0.5, 0.6, 0.7, 0.8, 0.9, 1.0} * 140 = 120, 134, 148, 162, 176, 190
        assertEquals(listOf(120.0, 134.0, 148.0, 162.0, 176.0, 190.0), edges)

        // Non-HRR model returns null edges so CoreTrainingSession falls back cleanly
        assertNull(workoutZoneBpmEdges(GooseWorkoutHrMath.ZoneModel(maxHr = 190.0)))

        // Live %HRR parity: 150 bpm -> Z3 under HRR50 (148..162)
        assertEquals(3, GooseWorkoutHrMath.zoneForBpm(150.0, hrrModel))
        assertTrue(GooseWorkoutHrMath.intensityTag(150.0, hrrModel).contains("HRR"))
        assertNull(GooseWorkoutHrMath.zoneForBpm(110.0, hrrModel))
    }

    @Test
    fun routeTrackPrefersTimestampedPointsAndComputesScrubLinkedPace() {
        val startTs = 1_760_000_000L
        val pts = listOf(
            RoutePoint(lat = -33.8688, lon = 151.2093, tMs = startTs * 1000L),
            RoutePoint(lat = -33.8678, lon = 151.2093, tMs = (startTs + 30L) * 1000L),
            RoutePoint(lat = -33.8668, lon = 151.2093, tMs = (startTs + 60L) * 1000L),
            RoutePoint(lat = -33.8658, lon = 151.2093, tMs = (startTs + 90L) * 1000L),
        )
        val resolved = resolveRouteTrackPoints(pts, routePolyline = null, startTs = startTs, endTs = startTs + 90L)
        assertEquals(4, resolved.size)
        assertEquals(startTs + 30L, resolved[1].tsSec)

        val scrub = resolveRouteScrubState(
            points = resolved,
            scrubTsSec = startTs + 32L,
            workoutStartTs = startTs,
            durationS = 90.0,
            recordedDistanceM = null,
        )
        assertEquals(1, scrub.activeIndex)
        assertEquals(30L, scrub.elapsedSec)
        assertNotNull(scrub.paceSecPerKm)
        assertTrue(scrub.paceSecPerKm!! in 180.0..400.0)

        // Polyline fallback interpolates timestamps linearly
        val encoded = RouteMath.encode(pts.map { RouteMath.LatLng(it.lat, it.lon) })
        val fromPoly = resolveRouteTrackPoints(null, encoded, startTs = startTs, endTs = startTs + 90L)
        assertEquals(4, fromPoly.size)
        assertEquals(startTs, fromPoly.first().tsSec)
        assertEquals(startTs + 90L, fromPoly.last().tsSec)
    }

    @Test
    fun strengthLedgerSummaryAggregatesTonnageDensityLoadAndWorkingE1rm() {
        val detail = CoreTrainingSession.Output(
            id = "strap:1:Strength Training",
            canonicalId = "c1",
            title = "Upper",
            source = "hevy_csv",
            kind = "strength",
            startTs = 1000L,
            endTs = 4600L,
            durationS = 3600.0,
            notes = null,
            avgHr = 128,
            maxHr = 152,
            distanceM = null,
            energyKcal = 310.0,
            summary = CoreTrainingSession.Summary(
                workingSets = 6,
                exerciseCount = 2,
                volumeSets = 6,
                ratedSets = 4,
                volumeKg = 2400.0,
                bodyweightVolumeKg = 600.0,
                unpricedBodyweightSets = 0,
                meanRPE = 8.0,
                densityKgPerMinute = 50.0,
            ),
            groups = listOf(
                listOf(
                    CoreTrainingSession.Exercise(
                        title = "Bench Press",
                        kind = "barbell",
                        notes = null,
                        primary = "Chest",
                        secondary = emptyList(),
                        workingSets = 3,
                        topSetKg = 100.0,
                        sets = listOf(
                            CoreTrainingSession.Set(0, "warmup", false, 60.0, 8, null, null, null, null, null, 76.0, null),
                            CoreTrainingSession.Set(1, "normal", true, 100.0, 5, null, null, null, null, 8.5, 116.7, null),
                        ),
                    ),
                    CoreTrainingSession.Exercise(
                        title = "Pull Up",
                        kind = "bodyweight",
                        notes = null,
                        primary = "Back",
                        secondary = emptyList(),
                        workingSets = 3,
                        topSetKg = null,
                        sets = emptyList(),
                    ),
                ),
            ),
            heartRate = emptyList(),
            zoneMinutes = null,
            bucketSeconds = 10,
            rating = CoreTrainingSession.Rating("r1", 8.0, 480.0, "post", 60.0, 4700L),
        )
        val ledger = buildStrengthLedgerSummary(detail)
        assertEquals(3000.0, ledger.tonnageKg, 1e-6)
        assertEquals(50.0, ledger.densityKgPerMin!!, 1e-6)
        assertEquals(480.0, ledger.loadAu!!, 1e-6)
        assertEquals(2, ledger.rows.size)
        assertTrue(ledger.rows[0].isSuperset)
        assertEquals(116.7, ledger.rows[0].bestE1rmKg!!, 1e-6)
        assertNull(ledger.rows[1].bestE1rmKg)
    }

    // -------------------------------------------------------------------------
    // Move 4: 30s R-R Beat-Interval Tachogram Scrubber
    // -------------------------------------------------------------------------

    @Test
    fun ecgTachogramNormalizesBeatsShadesDropoutsAndFlagsAdjacentDeltaRrOver20PctOnly() {
        val hz = 100
        // 30s strip (3000 samples) with a 2s dropout gap at samples 1000..1199 (10s..12s)
        val samples = List<Int?>(3000) { idx -> if (idx in 1000..1199) null else 100 }
        val intervals = listOf(
            BeatInterval(endMs = 1800.0, ms = 800.0),
            BeatInterval(endMs = 2620.0, ms = 820.0), // +2.5% -> normal
            BeatInterval(endMs = 3700.0, ms = 1080.0), // +31.7% adjacent -> flagged >20%
            // Beat after dropout gap (10s..12s): NOT adjacent to 3700ms -> must NOT flag >20%
            BeatInterval(endMs = 13500.0, ms = 600.0),
            BeatInterval(endMs = 14120.0, ms = 620.0), // +3.3% -> normal
        )
        val model = buildEcgTachogramModel(intervals, samples, hz)
        assertEquals(5, model.beats.size)
        assertEquals(1, model.dropouts.size)
        assertEquals(1000f / 3000f, model.dropouts.single().startFraction, 1e-4f)
        assertEquals(1200f / 3000f, model.dropouts.single().endFraction, 1e-4f)
        assertEquals(1, model.stepOver20Count)
        assertFalse(model.beats[0].deltaRrStepOver20Pct)
        assertFalse(model.beats[1].deltaRrStepOver20Pct)
        assertTrue(model.beats[2].deltaRrStepOver20Pct)
        assertTrue(model.beats[2].connectedToPrevious)
        // Beat across dropout gap breaks polyline & does not falsely flag successive ΔRR
        assertFalse(model.beats[3].connectedToPrevious)
        assertFalse(model.beats[3].deltaRrStepOver20Pct)

        // Centered viewport window jump (LTR & RTL)
        assertEquals(1300, ecgWindowStartCenteredAtFraction(0.5f, sampleCount = 3000, windowSize = 400, isRtl = false))
        assertEquals(0, ecgWindowStartCenteredAtFraction(0.0f, sampleCount = 3000, windowSize = 400, isRtl = false))
        assertEquals(2600, ecgWindowStartCenteredAtFraction(1.0f, sampleCount = 3000, windowSize = 400, isRtl = false))
        assertEquals(2600, ecgWindowStartCenteredAtFraction(0.0f, sampleCount = 3000, windowSize = 400, isRtl = true))
    }

    // -------------------------------------------------------------------------
    // Guards: Banned Copy, ECG Honesty, Scroll Axis Gate & 2-Layer Cache
    // -------------------------------------------------------------------------

    @Test
    fun waveBFilesPassCopyHonestyScrollAndTwoLayerDrawWithCacheGuards() {
        val dir = locateGooseDir()
        val uiDir = dir.parentFile
        val strainDir = File(uiDir, "strain")
        val waveBFiles = listOf(
            File(uiDir, "trends/MetricHistoryScreen.kt"),
            File(uiDir, "device/EcgViewerScreen.kt"),
        )
        val strainFiles = listOf(
            "StrainDayScreen.kt",
            "StrainDayContent.kt",
            "StrainDayCurve.kt",
            "WorkoutDetailScreen.kt",
            "WorkoutSessionContent.kt",
            "WorkoutHrSeries.kt",
            "WorkoutModality.kt",
        )
        val bannedCopy = Regex("""\btap\s+to\b""", RegexOption.IGNORE_CASE)
        for (file in waveBFiles) {
            val src = file.readText(Charsets.UTF_8)
            assertFalse("Banned 'tap to' copy found in ${file.name}", bannedCopy.containsMatchIn(src))
        }
        for (name in strainFiles) {
            val src = File(strainDir, name).readText(Charsets.UTF_8)
            assertFalse("Banned 'tap to' copy found in $name", bannedCopy.containsMatchIn(src))
        }

        // ECG honesty guard: zero diagnostic arrhythmia terminology in viewer
        val ecgSrc = File(uiDir, "device/EcgViewerScreen.kt").readText(Charsets.UTF_8)
        val diagnosticWords = Regex("""\b(AFib|atrial\s+fibrillation|arrhythmia|REGULAR_SINUS_LIKE)\b""", RegexOption.IGNORE_CASE)
        assertFalse("Diagnostic rhythm label forbidden in EcgViewerScreen.kt", diagnosticWords.containsMatchIn(ecgSrc))
        assertTrue("EcgViewerScreen must scrub beat intervals via GooseScrubbableChart", ecgSrc.contains("GooseScrubbableChart("))
        assertFalse("EcgViewerScreen must not use blind Material3 Slider", ecgSrc.contains("Slider("))

        // Shared 2-layer drawWithCache + drawBehind chart primitive powers Workout HR chart & Strain chronograph
        val chartPrimSrc = File(dir, "GooseChartPrimitives.kt").readText(Charsets.UTF_8)
        assertTrue("GooseChartPrimitives must memoize static drawWithCache", chartPrimSrc.contains("drawWithCache"))
        assertTrue("GooseChartPrimitives must draw crosshair in onDrawBehind", chartPrimSrc.contains("onDrawBehind"))
        assertTrue("Shared chart scrubs through gooseScrubGesture", chartPrimSrc.contains("gooseScrubGesture("))
        val hrSeriesSrc = File(strainDir, "WorkoutHrSeries.kt").readText(Charsets.UTF_8)
        assertFalse("WorkoutHrSeries must not use custom Canvas", hrSeriesSrc.contains("Canvas("))
        val strainCurveSrc = File(strainDir, "StrainDayCurve.kt").readText(Charsets.UTF_8)
        assertFalse("StrainDayCurve must not use custom Canvas", strainCurveSrc.contains("Canvas("))
    }
}
