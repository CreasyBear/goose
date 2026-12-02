package com.noop.ui.goose

import com.noop.analytics.SleepEpochKind
import com.noop.analytics.SleepProvenanceState
import com.noop.core.CoreRead
import com.noop.core.CoreSleepEpochs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class GooseSleepPolishTest {

    @Test
    fun stageRibbonSegmentsPreserveExactProportionsAndDropZeroStages() {
        val segs = GooseSleepProvenanceText.stageRibbonSegments(
            deepMin = 90.0,
            remMin = 90.0,
            lightMin = 240.0,
            awakeMin = 30.0,
            unknownMin = 0.0,
        )
        assertEquals(listOf("deep", "rem", "light", "awake"), segs.map { it.key })
        assertEquals(0.20f, segs[0].fraction, 0.001f)
        assertEquals(0.20f, segs[1].fraction, 0.001f)
        assertEquals(0.5333f, segs[2].fraction, 0.001f)
        assertEquals(0.0667f, segs[3].fraction, 0.001f)
        assertEquals(1.0f, segs.sumOf { it.fraction.toDouble() }.toFloat(), 0.001f)

        val withUnknown = GooseSleepProvenanceText.stageRibbonSegments(
            deepMin = 60.0,
            remMin = 60.0,
            lightMin = 120.0,
            awakeMin = 0.0,
            unknownMin = 60.0,
        )
        assertEquals(listOf("deep", "rem", "light", "unknown"), withUnknown.map { it.key })
        assertEquals(0.20f, withUnknown.last().fraction, 0.001f)

        assertTrue(GooseSleepProvenanceText.stageRibbonSegments(0.0, 0.0, 0.0, 0.0, 0.0).isEmpty())
    }

    @Test
    fun h1_unscoredMinutesAreNotDoubleCountedAgainstReconciledAwakeMinutes() {
        // 480m window = 420m Light + 60m Unscored (0m scored wake)
        val startTs = 1_700_000_000L
        val lightEndTs = startTs + 420L * 60L
        val endTs = startTs + 480L * 60L
        val night = CoreRead.Night(
            startTs = startTs,
            endTs = endTs,
            efficiency = 0.875,
            restingHr = 50,
            hrv = 65.0,
            edited = false,
            stages = listOf(
                CoreRead.Night.Stage("light", startTs, lightEndTs),
                CoreRead.Night.Stage("unscored", lightEndTs, endTs),
            ),
        )
        val summary = GooseSleepSummary.of(night)
        val breakdown = GooseLogic.reconcileSleepBreakdown(night = night, day = null, summary = summary)
        val unknownMin = night.stages
            .filter { resolveHypnogramStage(it.stage) == HypnogramStage.UNKNOWN }
            .sumOf { (it.end - it.start) / 60.0 }

        // reconcileSleepBreakdown reports awakeMin = inBed - asleep = 60m (which includes unknownMin)
        assertEquals(60.0, breakdown.awakeMin, 0.001)
        assertEquals(60.0, unknownMin, 0.001)

        // Net scoredAwakeMin must be 0.0m, yielding strictly 87.5% Light + 12.5% Unscored + 0% Awake
        val scoredAwakeMin = GooseSleepProvenanceText.scoredAwakeMinutes(breakdown.awakeMin, unknownMin)
        assertEquals(0.0, scoredAwakeMin, 0.001)

        val totalForBars = breakdown.deepMin + breakdown.remMin + breakdown.lightMin + scoredAwakeMin + unknownMin
        assertEquals(480.0, totalForBars, 0.001)
        assertEquals(0.875, breakdown.lightMin / totalForBars, 0.0001)
        assertEquals(0.125, unknownMin / totalForBars, 0.0001)
        assertEquals(0.0, scoredAwakeMin / totalForBars, 0.0001)

        val segs = GooseSleepProvenanceText.stageRibbonSegments(
            deepMin = breakdown.deepMin,
            remMin = breakdown.remMin,
            lightMin = breakdown.lightMin,
            awakeMin = scoredAwakeMin,
            unknownMin = unknownMin,
        )
        assertEquals(listOf("light", "unknown"), segs.map { it.key })
        assertEquals(0.875f, segs[0].fraction, 0.0001f)
        assertEquals(0.125f, segs[1].fraction, 0.0001f)
    }

    @Test
    fun h1_reconcileDisplayedStageTotalsNeverRendersUnstagedNightMinutesAsAwake() {
        val startTs = 1_700_000_000L
        val endTs = startTs + 420L * 60L

        // Case 1: Real night.minutes DTO with explicit wake=20m + 50m unstaged gap (rawAwakeMin=70m)
        val partialNight = CoreRead.Night(
            startTs = startTs,
            endTs = endTs,
            efficiency = 0.785,
            restingHr = 50,
            hrv = 65.0,
            edited = false,
            stages = emptyList(),
            minutes = mapOf("wake" to 20.0, "light" to 180.0, "deep" to 80.0, "rem" to 70.0),
        )
        val res1 = GooseSleepProvenanceText.reconcileDisplayedStageTotals(
            night = partialNight,
            rawAwakeMin = 70.0,
            stageUnknownMin = 0.0,
        )
        assertEquals(20.0, res1.awakeMin, 0.001)
        assertEquals(50.0, res1.unknownMin, 0.001)

        // Case 2: Unstaged night.minutes carrying "unknown" or "asleep" with empty stages
        val unknownOnlyNight = partialNight.copy(
            endTs = startTs + 360L * 60L,
            minutes = mapOf("unknown" to 360.0),
        )
        val res2 = GooseSleepProvenanceText.reconcileDisplayedStageTotals(
            night = unknownOnlyNight,
            rawAwakeMin = 360.0,
            stageUnknownMin = 0.0,
        )
        assertEquals(0.0, res2.awakeMin, 0.001)
        assertEquals(360.0, res2.unknownMin, 0.001)

        val asleepOnlyNight = partialNight.copy(
            endTs = startTs + 360L * 60L,
            minutes = mapOf("asleep" to 360.0),
        )
        val res2b = GooseSleepProvenanceText.reconcileDisplayedStageTotals(
            night = asleepOnlyNight,
            rawAwakeMin = 360.0,
            stageUnknownMin = 0.0,
        )
        assertEquals(0.0, res2b.awakeMin, 0.001)
        assertEquals(360.0, res2b.unknownMin, 0.001)

        // Case 3: Empty minutes map + empty stages -> unstaged, never 100% Awake
        val emptyMapNight = partialNight.copy(minutes = emptyMap())
        val res3 = GooseSleepProvenanceText.reconcileDisplayedStageTotals(
            night = emptyMapNight,
            rawAwakeMin = 360.0,
            stageUnknownMin = 0.0,
        )
        assertEquals(0.0, res3.awakeMin, 0.001)
        assertEquals(360.0, res3.unknownMin, 0.001)

        // Case 4 (Round 3 H1): Timed WAKE stages (30m) + 0m UNKNOWN with minutes["wake"] == 0.0
        // must NEVER relabel timed Wake segments as Unscored.
        val timedWakeNight = CoreRead.Night(
            startTs = startTs,
            endTs = startTs + 380L * 60L,
            efficiency = 0.921,
            restingHr = 50,
            hrv = 65.0,
            edited = false,
            stages = listOf(
                CoreRead.Night.Stage("light", startTs, startTs + 180L * 60L),
                CoreRead.Night.Stage("deep", startTs + 180L * 60L, startTs + 270L * 60L),
                CoreRead.Night.Stage("rem", startTs + 270L * 60L, startTs + 350L * 60L),
                CoreRead.Night.Stage("wake", startTs + 350L * 60L, startTs + 380L * 60L),
            ),
            minutes = mapOf("wake" to 0.0, "light" to 180.0, "deep" to 90.0, "rem" to 80.0),
        )
        val res4 = GooseSleepProvenanceText.reconcileDisplayedStageTotals(
            night = timedWakeNight,
            rawAwakeMin = 30.0,
            stageUnknownMin = 0.0,
        )
        assertEquals(30.0, res4.awakeMin, 0.001)
        assertEquals(0.0, res4.unknownMin, 0.001)

        // Case 5 (Round 4 H1): Disjoint 5m timed Wake + 10m totals wake (rawAwakeMin = 15.0)
        // with night.stages non-empty must stay 15.0m Awake + 0.0m Unscored (never 10 Awake + 5 Unscored).
        val disjointWakeNight = CoreRead.Night(
            startTs = startTs,
            endTs = startTs + 365L * 60L,
            efficiency = 0.959,
            restingHr = 50,
            hrv = 65.0,
            edited = false,
            stages = listOf(
                CoreRead.Night.Stage("light", startTs, startTs + 180L * 60L),
                CoreRead.Night.Stage("deep", startTs + 180L * 60L, startTs + 270L * 60L),
                CoreRead.Night.Stage("rem", startTs + 270L * 60L, startTs + 350L * 60L),
                CoreRead.Night.Stage("wake", startTs + 350L * 60L, startTs + 355L * 60L),
            ),
            minutes = mapOf("wake" to 10.0, "light" to 180.0, "deep" to 90.0, "rem" to 80.0),
        )
        val res5 = GooseSleepProvenanceText.reconcileDisplayedStageTotals(
            night = disjointWakeNight,
            rawAwakeMin = 15.0,
            stageUnknownMin = 0.0,
        )
        assertEquals(15.0, res5.awakeMin, 0.001)
        assertEquals(0.0, res5.unknownMin, 0.001)
    }

    @Test
    fun h2_sleepHeaderStatusTagAndEyebrowDistinguishWhoopCsvFromGenericTotalsOnlyAndImported() {
        assertEquals(
            "SETTLING",
            GooseSleepProvenanceText.sleepHeaderStatusTag(
                isSettling = true,
                isEdited = true,
                isTotalsOnlyCsv = true,
                dayProvenance = GooseDayProvenance.WhoopCsvImport,
            ),
        )
        assertEquals(
            "EDITED",
            GooseSleepProvenanceText.sleepHeaderStatusTag(
                isSettling = false,
                isEdited = true,
                isTotalsOnlyCsv = true,
                dayProvenance = GooseDayProvenance.WhoopCsvImport,
            ),
        )
        // WHOOP CSV ONLY when dayProvenance == WhoopCsvImport
        assertEquals(
            "WHOOP CSV",
            GooseSleepProvenanceText.sleepHeaderStatusTag(
                isSettling = false,
                isEdited = false,
                isTotalsOnlyCsv = true,
                dayProvenance = GooseDayProvenance.WhoopCsvImport,
            ),
        )
        assertEquals(
            "WHOOP CSV",
            GooseSleepProvenanceText.sleepHeaderStatusTag(
                isSettling = false,
                isEdited = false,
                isTotalsOnlyCsv = false,
                dayProvenance = GooseDayProvenance.WhoopCsvImport,
                sleepProvenanceState = SleepProvenanceState.IMPORTED,
            ),
        )
        // Generic totals-only IMPORTED without WHOOP CSV provenance -> "IMPORTED" (never "WHOOP CSV")
        assertEquals(
            "IMPORTED",
            GooseSleepProvenanceText.sleepHeaderStatusTag(
                isSettling = false,
                isEdited = false,
                isTotalsOnlyCsv = true,
                dayProvenance = null,
                sleepProvenanceState = SleepProvenanceState.IMPORTED,
            ),
        )
        assertEquals(
            "IMPORTED",
            GooseSleepProvenanceText.sleepHeaderStatusTag(
                isSettling = false,
                isEdited = false,
                isTotalsOnlyCsv = true,
                dayProvenance = GooseDayProvenance.MgLive,
                sleepProvenanceState = SleepProvenanceState.IMPORTED,
            ),
        )
        // Totals-only without IMPORTED or WHOOP CSV -> "STAGE TOTALS" (never "WHOOP CSV")
        assertEquals(
            "STAGE TOTALS",
            GooseSleepProvenanceText.sleepHeaderStatusTag(
                isSettling = false,
                isEdited = false,
                isTotalsOnlyCsv = true,
                dayProvenance = null,
                sleepProvenanceState = null,
            ),
        )
        assertNull(
            GooseSleepProvenanceText.sleepHeaderStatusTag(
                isSettling = false,
                isEdited = false,
                isTotalsOnlyCsv = false,
                dayProvenance = GooseDayProvenance.MgLive,
                sleepProvenanceState = SleepProvenanceState.STORED,
            ),
        )

        // Stage totals eyebrow
        assertNull(GooseSleepProvenanceText.stageTotalsEyebrow(false, GooseDayProvenance.WhoopCsvImport, SleepProvenanceState.IMPORTED))
        assertEquals(
            "STAGE TOTALS · WHOOP CSV",
            GooseSleepProvenanceText.stageTotalsEyebrow(true, GooseDayProvenance.WhoopCsvImport, SleepProvenanceState.IMPORTED),
        )
        assertEquals(
            "STAGE TOTALS · IMPORTED",
            GooseSleepProvenanceText.stageTotalsEyebrow(true, null, SleepProvenanceState.IMPORTED),
        )
        assertEquals(
            "STAGE TOTALS · IMPORTED",
            GooseSleepProvenanceText.stageTotalsEyebrow(true, GooseDayProvenance.MgLive, SleepProvenanceState.IMPORTED),
        )
        assertEquals(
            "STAGE TOTALS",
            GooseSleepProvenanceText.stageTotalsEyebrow(true, null, null),
        )
    }

    @Test
    fun coverageFractionAndPartialThresholdFlagDropoutsAccurately() {
        assertNull(GooseSleepProvenanceText.coverageFraction(null, 1000))
        assertNull(GooseSleepProvenanceText.coverageFraction(500, 0))
        assertEquals(1.0f, GooseSleepProvenanceText.coverageFraction(1200, 1000)!!, 0.001f)
        assertEquals(0.45f, GooseSleepProvenanceText.coverageFraction(450, 1000)!!, 0.001f)

        assertTrue(GooseSleepProvenanceText.isCoveragePartial(0.69f))
        assertFalse(GooseSleepProvenanceText.isCoveragePartial(0.70f))
        assertFalse(GooseSleepProvenanceText.isCoveragePartial(0.98f))
        assertFalse(GooseSleepProvenanceText.isCoveragePartial(null))
    }

    @Test
    fun overnightHrCalibrationExcludesOffWristEpochsAndFallsBackCleanly() {
        val night = CoreRead.Night(
            startTs = 1_000L,
            endTs = 1_120L,
            efficiency = 0.90,
            restingHr = 50,
            hrv = 65.0,
            edited = false,
            stages = listOf(CoreRead.Night.Stage("light", 1_000L, 1_120L)),
        )
        val epochs = CoreSleepEpochs.Night(
            source = "v3",
            method = "v3",
            engine = 5300,
            state = "stored",
            sidecar = "none",
            startTs = 1_000L,
            endTs = 1_120L,
            epochS = 30,
            n = 4,
            stage = listOf(1, 2, 1, 1),
            kind = listOf(
                SleepEpochKind.SCORED.code,
                SleepEpochKind.SCORED.code,
                SleepEpochKind.EXCLUDED_OFF_WRIST.code,
                SleepEpochKind.UNSCORED.code,
            ),
            confQ = listOf(900, 880, 0, 0),
            hr = listOf(48.0, 56.0, 195.0, 22.0), // Excluded/unscored spikes must NOT pollute calibration
            motion = listOf(0.01, 0.08, 0.95, 0.00),
            rsa = listOf(0.42, 0.78, 0.01, 0.01),
            skinC = listOf(33.8, 34.4, 25.0, 25.0),
            band = listOf(2, 0, 2, 0),
        )
        val prepared = GooseSleepEpochScrubMath.prepare(night, epochs, emptyList())
        val cal = GooseSleepProvenanceText.overnightHrCalibration(prepared)
        assertNotNull(cal)
        assertEquals(48.0, cal!!.minBpm, 0.001)
        assertEquals(56.0, cal.maxBpm, 0.001)

        // Fallback 5m HR when epochs are absent
        val fallbackPts = listOf(
            CoreRead.HeartPoint(1_000L, 46.0),
            CoreRead.HeartPoint(1_060L, 62.0),
        )
        val fallbackPrepared = GooseSleepEpochScrubMath.prepare(night, null, fallbackPts)
        val fallbackCal = GooseSleepProvenanceText.overnightHrCalibration(fallbackPrepared)
        assertNotNull(fallbackCal)
        assertEquals(46.0, fallbackCal!!.minBpm, 0.001)
        assertEquals(62.0, fallbackCal.maxBpm, 0.001)

        val emptyPrepared = GooseSleepEpochScrubMath.prepare(night, null, emptyList())
        assertNull(GooseSleepProvenanceText.overnightHrCalibration(emptyPrepared))
    }

    @Test
    fun m1_activeHrCurveAnchorLocksStrictlyToEpochCenterOrFallbackPointAndNeverDrawsOverGaps() {
        val night = CoreRead.Night(
            startTs = 1_000L,
            endTs = 1_120L,
            efficiency = 0.90,
            restingHr = 50,
            hrv = 65.0,
            edited = false,
            stages = listOf(CoreRead.Night.Stage("light", 1_000L, 1_120L)),
        )
        val epochs = CoreSleepEpochs.Night(
            source = "v3",
            method = "v3",
            engine = 5300,
            state = "stored",
            sidecar = "none",
            startTs = 1_000L,
            endTs = 1_120L,
            epochS = 30,
            n = 4,
            stage = listOf(1, 2, 1, 1),
            kind = listOf(
                SleepEpochKind.SCORED.code,
                SleepEpochKind.SCORED.code,
                SleepEpochKind.EXCLUDED_OFF_WRIST.code,
                SleepEpochKind.UNSCORED.code,
            ),
            confQ = listOf(900, 880, 0, 0),
            hr = listOf(51.0, null, 180.0, 44.0),
            motion = listOf(0.01, 0.02, 0.50, 0.00),
            rsa = listOf(0.50, 0.60, 0.01, 0.01),
            skinC = listOf(34.0, 34.1, 25.0, 25.0),
            band = listOf(2, 2, 0, 0),
        )
        val fallbackPts = listOf(CoreRead.HeartPoint(1_035L, 53.0))
        val prepared = GooseSleepEpochScrubMath.prepare(night, epochs, fallbackPts)

        // Epoch 0 (start 1000, center 1015, hr 51.0) -> locked strictly to tCenter = 1015
        val r0 = GooseSleepEpochScrubMath.readoutAtTimestamp(prepared, 1_000L, ZoneOffset.UTC)
        val anchor0 = GooseSleepProvenanceText.activeHrCurveAnchor(prepared, r0)
        assertNotNull(anchor0)
        assertEquals(1_015L, anchor0!!.timestampS)
        assertEquals(51.0, anchor0.bpm, 0.001)

        // Epoch 1 has null epochs.hr -> must return null even though fallbackPts has a nearby HR point
        val r1 = GooseSleepEpochScrubMath.readoutAtTimestamp(prepared, 1_030L, ZoneOffset.UTC)
        assertNull(GooseSleepProvenanceText.activeHrCurveAnchor(prepared, r1))

        // Epoch 2 (EXCLUDED) & Epoch 3 (UNSCORED) -> must return null
        val r2 = GooseSleepEpochScrubMath.readoutAtTimestamp(prepared, 1_060L, ZoneOffset.UTC)
        val r3 = GooseSleepEpochScrubMath.readoutAtTimestamp(prepared, 1_090L, ZoneOffset.UTC)
        assertNull(GooseSleepProvenanceText.activeHrCurveAnchor(prepared, r2))
        assertNull(GooseSleepProvenanceText.activeHrCurveAnchor(prepared, r3))

        // Fallback HR mode (epochs == null) -> locks strictly to nearest fallback point timestamp & bpm
        val fbPrepared = GooseSleepEpochScrubMath.prepare(night, null, fallbackPts)
        val rFb = GooseSleepEpochScrubMath.readoutAtTimestamp(fbPrepared, 1_000L, ZoneOffset.UTC)
        val fbAnchor = GooseSleepProvenanceText.activeHrCurveAnchor(fbPrepared, rFb)
        assertNotNull(fbAnchor)
        assertEquals(1_035L, fbAnchor!!.timestampS)
        assertEquals(53.0, fbAnchor.bpm, 0.001)

        // M1: Fallback branch must return null when targetTs is inside UNSCORED or EXCLUDED overlay spans
        // AND must skip fallback samples located inside masked overlay spans.
        val maskedSpans = listOf(
            GooseSleepProvenanceText.OverlaySpan(1_020L, 1_060L, SleepEpochKind.EXCLUDED_OFF_WRIST),
            GooseSleepProvenanceText.OverlaySpan(1_080L, 1_110L, SleepEpochKind.UNSCORED),
        )
        val mixedFallback = listOf(
            CoreRead.HeartPoint(1_010L, 49.0),
            CoreRead.HeartPoint(1_040L, 199.0), // inside EXCLUDED_OFF_WRIST -> must be skipped
            CoreRead.HeartPoint(1_090L, 21.0),  // inside UNSCORED -> must be skipped
            CoreRead.HeartPoint(1_115L, 55.0),
        )
        val maskedPrepared = GooseSleepEpochScrubMath.prepare(night, null, mixedFallback)

        // targetTs inside EXCLUDED_OFF_WRIST -> null
        val rInExcluded = GooseSleepEpochScrubMath.readoutAtTimestamp(maskedPrepared, 1_035L, ZoneOffset.UTC)
        assertNull(GooseSleepProvenanceText.activeHrCurveAnchor(maskedPrepared, rInExcluded, maskedSpans))

        // targetTs inside UNSCORED -> null
        val rInUnscored = GooseSleepEpochScrubMath.readoutAtTimestamp(maskedPrepared, 1_095L, ZoneOffset.UTC)
        assertNull(GooseSleepProvenanceText.activeHrCurveAnchor(maskedPrepared, rInUnscored, maskedSpans))

        // targetTs at 1_018 (outside masked span, closer to 1_040 if unmasked, but 1_040 is masked!) -> must lock to 1_010 (49.0)
        val rNearMasked = GooseSleepEpochScrubMath.readoutAtTimestamp(maskedPrepared, 1_018L, ZoneOffset.UTC)
        val nearAnchor = GooseSleepProvenanceText.activeHrCurveAnchor(maskedPrepared, rNearMasked, maskedSpans)
        assertNotNull(nearAnchor)
        assertEquals(1_010L, nearAnchor!!.timestampS)
        assertEquals(49.0, nearAnchor.bpm, 0.001)

        // maskedFallbackHrSegments must drop masked points and split across masked spans
        val segs = GooseSleepProvenanceText.maskedFallbackHrSegments(mixedFallback, maskedSpans)
        assertEquals(2, segs.size)
        assertEquals(listOf(1_010L), segs[0].map { it.ts })
        assertEquals(listOf(1_115L), segs[1].map { it.ts })

        // overnightHrCalibration must also ignore fallback points inside masked overlay spans
        val maskedCal = GooseSleepProvenanceText.overnightHrCalibration(maskedPrepared, maskedSpans)
        assertNotNull(maskedCal)
        assertEquals(49.0, maskedCal!!.minBpm, 0.001)
        assertEquals(55.0, maskedCal.maxBpm, 0.001)
    }

    @Test
    fun h3_fiveTrackAndBandReadoutsMapTrueStrapStatesAndNeverLeakExcludedValues() {
        val epochs = CoreSleepEpochs.Night(
            source = "v3",
            method = "v3",
            engine = 5300,
            state = "stored",
            sidecar = "none",
            startTs = 1_000L,
            endTs = 1_120L,
            epochS = 30,
            n = 4,
            stage = listOf(1, 2, 1, 1),
            kind = listOf(
                SleepEpochKind.SCORED.code,
                SleepEpochKind.SCORED.code,
                SleepEpochKind.EXCLUDED_OFF_WRIST.code,
                SleepEpochKind.UNSCORED.code,
            ),
            confQ = listOf(900, 880, 0, 0),
            hr = listOf(48.0, 56.0, 195.0, 22.0),
            motion = listOf(0.01, 0.08, 0.95, 0.00),
            rsa = listOf(0.42, 0.78, 0.01, 0.01),
            skinC = listOf(33.8, 34.4, 25.0, 25.0),
            band = listOf(2, 0, 2, 0),
        )

        // At rest -> min–max across scorable epochs only
        assertEquals(
            "48–56 bpm",
            GooseSleepProvenanceText.trackLaneReadout(GooseSleepProvenanceText.SleepTrackLaneKind.HR, null, epochs, epochs.hr),
        )
        assertEquals(
            "0.01–0.08 g",
            GooseSleepProvenanceText.trackLaneReadout(GooseSleepProvenanceText.SleepTrackLaneKind.MOTION, null, epochs, epochs.motion),
        )
        assertEquals(
            "0.42–0.78",
            GooseSleepProvenanceText.trackLaneReadout(GooseSleepProvenanceText.SleepTrackLaneKind.RSA, null, epochs, epochs.rsa),
        )
        assertEquals(
            "33.8–34.4 °C",
            GooseSleepProvenanceText.trackLaneReadout(GooseSleepProvenanceText.SleepTrackLaneKind.SKIN_TEMP, null, epochs, epochs.skinC),
        )
        assertNull(GooseSleepProvenanceText.bandLaneReadout(null))

        // Scrubbing live scorable values
        assertEquals(
            "52 bpm",
            GooseSleepProvenanceText.trackLaneReadout(
                GooseSleepProvenanceText.SleepTrackLaneKind.HR,
                ValueState.Measured(52.4),
                epochs,
                epochs.hr,
            ),
        )
        assertEquals(
            "0.04 g",
            GooseSleepProvenanceText.trackLaneReadout(
                GooseSleepProvenanceText.SleepTrackLaneKind.MOTION,
                ValueState.Measured(0.04),
                epochs,
                epochs.motion,
            ),
        )

        // H3: Honest v18 band sleep_state `(sb >> 4) & 3` mapping (0=WAKE, 1=STILL, 2=ASLEEP, 3=UP)
        assertEquals("WAKE", GooseSleepProvenanceText.bandLaneReadout(ValueState.Measured(0.0)))
        assertEquals("STILL", GooseSleepProvenanceText.bandLaneReadout(ValueState.Measured(1.0)))
        assertEquals("ASLEEP", GooseSleepProvenanceText.bandLaneReadout(ValueState.Measured(2.0)))
        assertEquals("UP", GooseSleepProvenanceText.bandLaneReadout(ValueState.Measured(3.0)))
        assertEquals("—", GooseSleepProvenanceText.bandLaneReadout(ValueState.Measured(9.0)))

        // C06 non-leakage on excluded / unscored epochs
        assertEquals(
            "EXCLUDED",
            GooseSleepProvenanceText.trackLaneReadout(
                GooseSleepProvenanceText.SleepTrackLaneKind.HR,
                ValueState.Excluded(ExclusionReason.OFF_WRIST),
                epochs,
                epochs.hr,
            ),
        )
        assertEquals(
            "UNSCORED",
            GooseSleepProvenanceText.trackLaneReadout(
                GooseSleepProvenanceText.SleepTrackLaneKind.SKIN_TEMP,
                ValueState.Unscored,
                epochs,
                epochs.skinC,
            ),
        )
        assertEquals("EXCLUDED", GooseSleepProvenanceText.bandLaneReadout(ValueState.Excluded(ExclusionReason.ON_WRIST_FLAG)))
        assertEquals("UNSCORED", GooseSleepProvenanceText.bandLaneReadout(ValueState.Unscored))
    }

    @Test
    fun editAndNapSheetDurationPreviewsAndDeltasFormatClearly() {
        val start = 1_700_000_000L
        val end = start + 8L * 3600L + 15L * 60L
        assertEquals("8h 15m in bed", GooseSleepProvenanceText.formatSleepEditDurationPreview(start, end))
        assertNull(GooseSleepProvenanceText.formatSleepEditDelta(start, end, start, end))
        assertEquals("+15m", GooseSleepProvenanceText.formatSleepEditDelta(start, end, start, end + 900L))
        assertEquals("−10m", GooseSleepProvenanceText.formatSleepEditDelta(start, end, start + 600L, end))

        assertEquals("45m nap duration", GooseSleepProvenanceText.formatNapDurationPreview(start, start + 45L * 60L))
        assertEquals("1h 30m nap duration", GooseSleepProvenanceText.formatNapDurationPreview(start, start + 90L * 60L))
    }
}
