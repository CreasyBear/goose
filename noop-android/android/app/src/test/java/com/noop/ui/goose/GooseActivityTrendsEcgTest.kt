package com.noop.ui.goose

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.noop.core.CoreEcg
import com.noop.core.LiveHeart
import com.noop.data.WorkoutRow
import com.noop.data.mg.ClaspEcgArchive
import com.noop.data.mg.MgWaveIndexStore
import com.noop.domain.ChartMarkStyle
import com.noop.domain.ChartPoint
import com.noop.domain.DatasetKey
import com.noop.domain.GooseChartColorRole
import com.noop.domain.GooseChartSeries
import com.noop.domain.PointQuality
import com.noop.mgcore.BeatInterval
import com.noop.readmodel.MetricId
import com.noop.ui.MetricHistoryRead
import com.noop.ui.MetricPage
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.device.GooseEcgViewerScreen
import com.noop.ui.device.buildEcgTachogramModel
import com.noop.ui.device.ecgWindowStartCenteredAtFraction
import com.noop.ui.recovery.RecoveryRead
import com.noop.ui.strain.WORKOUT_PAGE_TAG
import com.noop.ui.strain.WorkoutActions
import com.noop.ui.strain.WorkoutContent
import com.noop.ui.strain.WorkoutPage
import com.noop.ui.strain.liveHeartTrace
import com.noop.ui.strain.liveHrRange
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.trends.attachGhostOverlayToSeries
import com.noop.ui.trends.toggleGhostTraceMetric
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.exp
import kotlin.math.pow

/**
 * Targeted unit & structural regression tests for RC-H11 Wave B (`rc-h11-b`, Item `#165`):
 * - Move 1: 1-tap ghost trace co-movement overlay state & daily/bucketed alignment
 * - Move 2: 24h cumulative Borg 0–21 strain chronograph math & authoritative calibration
 * - Move 3: Modality-aware workouts (HRR BPM edges, Strength ledger, GPS route scrub) & live %HRR parity
 * - Move 4: 30s R-R beat-interval tachogram normalization, dropout gaps & >20% ΔRR descriptive ticks
 * - Token, honesty, copy & 2-layer drawWithCache structural guards
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GooseActivityTrendsEcgTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

    private fun collectAllSemanticsStrings(root: SemanticsNode): List<String> {
        val out = mutableListOf<String>()
        fun walk(node: SemanticsNode) {
            node.config.getOrNull(SemanticsProperties.Text)?.forEach { out += it.text }
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.forEach { out += it }
            node.children.forEach(::walk)
        }
        walk(root)
        return out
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

    private fun <T : Any> androidx.compose.ui.semantics.SemanticsConfiguration.getOrNull(
        key: androidx.compose.ui.semantics.SemanticsPropertyKey<T>,
    ): T? = if (contains(key)) get(key) else null

    @Test
    fun waveBFilesPassCopyHonestyScrollAndTwoLayerDrawWithCacheGuards() {
        val app = RuntimeEnvironment.getApplication()
        val bannedCopy = Regex("""\btap\s+to\b""", RegexOption.IGNORE_CASE)
        val diagnosticWords = Regex("""\b(AFib|atrial\s+fibrillation|arrhythmia|REGULAR_SINUS_LIKE)\b""", RegexOption.IGNORE_CASE)

        // 1. Metric history page: seeded 7-day HRV series with range selector, recovery context overlay, and scroll to final item.
        val anchor = LocalDate.of(2026, 11, 20)
        val populatedSlots = (0L..4L).map { offset ->
            val day = anchor.minusDays(4L - offset)
            val ms = 62.0 + offset * 4.0 // 62, 66, 70, 74, 78 -> oldest recorded is Nov 16 (62 ms), latest is Nov 20 (78 ms)
            MetricHistoryRead.Slot(
                day = day,
                date = "Nov ${day.dayOfMonth}",
                value = ms,
                number = "${ms.toInt()}",
                formatted = "${ms.toInt()} ms",
                note = "From your strap · Recovery 81%",
                dose = offset == 2L,
            )
        }
        val populatedMetric = MetricHistoryRead(
            metric = MetricId.Hrv,
            title = "HRV",
            unit = "ms",
            date = "Nov 20",
            through = anchor,
            canAdvance = false,
            days = 14,
            ranges = listOf(7, 14, 30, 90),
            state = MetricHistoryRead.State.Ready,
            slots = populatedSlots,
            source = "From your strap · RMSSD only. SDNN is excluded.",
            mean = "70 ms",
            delta = "+4 ms",
            band = 64.0 to 76.0,
            bandText = "64 ms to 76 ms",
            highest = LocalDate.of(2026, 11, 20),
            lowest = LocalDate.of(2026, 11, 16),
            median = "70 ms",
            percentile = "90th",
            recovery = "81%",
        )
        val missingMetric = MetricHistoryRead(
            metric = MetricId.Hrv,
            title = "HRV",
            unit = "ms",
            date = "Nov 20",
            through = anchor,
            canAdvance = false,
            days = 14,
            ranges = listOf(7, 14, 30, 90),
            state = MetricHistoryRead.State.Missing,
            slots = emptyList(),
        )

        val syntheticSamples = List(3000) { idx ->
            val phase = idx % 80
            val qrs = (900.0 * exp(-((phase - 20.0) / 2.2).pow(2.0))).toInt()
            qrs - 80
        }
        val seededEcgReading = CoreEcg.Reading(
            id = "ecg-present",
            startTs = 1_763_640_000L,
            category = "recorded",
            title = "30 s Lead I strip",
            tone = "neutral",
            averageHr = 75,
            variability = 42,
            seconds = 30,
            wrist = "Left",
            resultCode = 0,
            quality = 96,
            missingSegments = 0,
            interruptions = 0,
            status = "complete",
            unreadable = emptyList(),
        )
        val missingEcgReading = seededEcgReading.copy(id = "ecg-absent")
        val ecgArchive = ClaspEcgArchive(
            context = app,
            index = MgWaveIndexStore(app),
            openCore = {},
            readDetail = { id ->
                if (id == "ecg-present") CoreEcg.Detail(seededEcgReading, syntheticSamples, analysis = null) else null
            },
        )

        val workoutStart = 1_763_630_000L
        val populatedWorkoutRow = WorkoutRow(
            deviceId = "strap-1",
            startTs = workoutStart,
            endTs = workoutStart + 2_700L,
            sport = "Trail Run",
            source = "strap",
            durationS = 2_700.0,
            energyKcal = 540.0,
            avgHr = 156,
            maxHr = 178,
            strain = 60.0,
        )
        val placed = SemanticsMatcher("is placed") { it.layoutInfo.isPlaced }
        val populatedWorkoutPage = WorkoutPage(
            row = populatedWorkoutRow,
            day = anchor,
            today = anchor,
            now = workoutStart + 3_600L,
            zone = ZoneOffset.UTC,
            read = RecoveryRead.Loading,
            count = 1,
            first = workoutStart,
        )
        val emptyWorkoutPage = WorkoutPage(
            row = populatedWorkoutRow.copy(strain = null, energyKcal = null, avgHr = null, maxHr = null),
            day = anchor,
            today = anchor,
            now = workoutStart + 3_600L,
            zone = ZoneOffset.UTC,
            read = RecoveryRead.NotLoaded,
            count = 0,
            first = null,
        )

        // WorkoutHrSeries live heart trace positive & empty negative control
        val populatedHeart = LiveHeart(
            bpm = 158,
            stretches = listOf(
                listOf(
                    LiveHeart.Point(atMs = 1_000L, bpm = 142),
                    LiveHeart.Point(atMs = 11_000L, bpm = 158),
                ),
            ),
        )
        val liveTrace = liveHeartTrace(populatedHeart, fromMs = 1_000L)
        assertEquals(2, liveTrace.size)
        assertEquals(142.0, liveTrace.first().value!!, 1e-6)
        assertEquals(158.0, liveTrace.last().value!!, 1e-6)
        assertNotNull(liveHrRange(listOf(142f, 158f)))
        assertTrue(liveHeartTrace(LiveHeart(), fromMs = 1_000L).isEmpty())
        assertNull(liveHrRange(emptyList()))

        var mode by mutableStateOf("metric_ready")
        compose.setContent {
            GooseTheme {
                when (mode) {
                    "metric_ready" -> MetricPage(populatedMetric) {}
                    "metric_missing" -> MetricPage(missingMetric) {}
                    "ecg_ready" -> GooseEcgViewerScreen(
                        reading = seededEcgReading,
                        archive = ecgArchive,
                        onBack = {},
                        contextTags = listOf("Post-run"),
                        onDelete = {},
                    )
                    "ecg_missing" -> GooseEcgViewerScreen(
                        reading = missingEcgReading,
                        archive = ecgArchive,
                        onBack = {},
                        onDelete = {},
                    )
                    "workout_ready" -> WorkoutContent(populatedWorkoutPage, WorkoutActions())
                    "workout_missing" -> WorkoutContent(emptyWorkoutPage, WorkoutActions())
                }
            }
        }
        compose.waitForIdle()

        // Metric ready assertions + scroll to final item
        compose.onNodeWithText("HRV").assertIsDisplayed()
        val headline = hasAnyAncestor(hasTestTag("metricHistory.value"))
        compose.onNode(headline and hasContentDescription("78 ms")).assertIsDisplayed()
        compose.onNode(headline and hasText("ms")).assertIsDisplayed()
        compose.onNodeWithText("Usual 64 ms to 76 ms").assertIsDisplayed()
        val history = compose.onNodeWithTag("screen.metricHistory")
        history.performScrollToNode(hasText("All readings (5)"))
        compose.onNodeWithText("All readings (5)").performClick()
        compose.waitForIdle()
        history.performScrollToNode(hasText("Where this came from"))
        compose.onNodeWithText("Where this came from").assertIsDisplayed()
        val metricTexts = collectAllSemanticsStrings(compose.onRoot().fetchSemanticsNode())
        assertTrue(metricTexts.none { bannedCopy.containsMatchIn(it) })

        // Metric negative control: remove data -> honest "No reading", zero stale values or band overlay
        compose.runOnIdle { mode = "metric_missing" }
        compose.waitForIdle()
        compose.onNodeWithText("No reading").assertIsDisplayed()
        assertEquals(0, compose.onAllNodes(hasContentDescription("78 ms")).fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("78 ms").fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("Usual 64 ms to 76 ms").fetchSemanticsNodes().size)

        // ECG ready assertions: honest waveform & beat analytics without diagnostic arrhythmia labels
        compose.runOnIdle { mode = "ecg_ready" }
        // Archive decoding runs on IO. The loading bar alone cannot prove a strip reached the viewer.
        compose.waitUntil(5_000L) { compose.onAllNodesWithTag("ecg_strip").fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("ecg_strip").assertIsDisplayed()
        compose.onNode(hasContentDescription("Clasp ECG 30 s strip")).assertIsDisplayed()
        val ecgTexts = collectAllSemanticsStrings(compose.onRoot().fetchSemanticsNode())
        assertTrue("Loaded ECG strip must expose waveform/tachogram content", ecgTexts.size > 4)
        assertTrue("Zero banned 'tap to' copy on ECG viewer", ecgTexts.none { bannedCopy.containsMatchIn(it) })
        assertTrue("Zero diagnostic arrhythmia labels on ECG viewer", ecgTexts.none { diagnosticWords.containsMatchIn(it) })

        // ECG negative control: missing strip -> honest "Strip unavailable" without stale strip cards
        compose.runOnIdle { mode = "ecg_missing" }
        compose.waitUntil(5_000L) { compose.onAllNodesWithText("Strip unavailable").fetchSemanticsNodes().size == 1 }
        compose.onNodeWithText("Strip unavailable").assertIsDisplayed()
        compose.onNodeWithTag("ecg_strip").assertDoesNotExist()
        assertEquals(0, compose.onAllNodesWithText("Post-run").fetchSemanticsNodes().size)

        // Workout ready assertions + negative control when session & HR fail to load
        compose.runOnIdle { mode = "workout_ready" }
        compose.waitForIdle()
        val workout = hasAnyAncestor(hasTestTag(WORKOUT_PAGE_TAG))
        compose.onNode(workout and hasText("Trail Run") and hasTestTag("header.title") and placed).assertIsDisplayed()
        // The figure speaks its session status with the value. The fixture starts at 09:13:20 UTC,
        // lasts 2,700 seconds, and has effort 60/100 on the stored scale.
        val strain = hasContentDescription("Strain, 09:13 to 09:58, 45 min, 12.6 of 21")
        compose.onNode(workout and strain and placed).assertIsDisplayed()
        val workoutTexts = collectAllSemanticsStrings(compose.onRoot().fetchSemanticsNode())
        assertTrue(workoutTexts.none { bannedCopy.containsMatchIn(it) })

        compose.runOnIdle { mode = "workout_missing" }
        compose.waitForIdle()
        compose.onNodeWithText("This session did not load").assertIsDisplayed()
        assertEquals(0, compose.onAllNodes(hasContentDescription("12.6 of 21", substring = true)).fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("12.6 of 21", substring = true).fetchSemanticsNodes().size)
    }
}
