package com.noop.ui.goose


import com.noop.ui.GooseLogic
import com.noop.ui.strain.matches
import com.noop.ble.ledger.ClockOffsetReason
import com.noop.ble.ledger.LinkLedgerRecord
import com.noop.ble.ledger.RrUnitVerdict
import com.noop.data.mg.ReconSummary
import com.noop.mgcore.CapturePhase
import com.noop.mgcore.ConfigRead
import com.noop.mgcore.EcgBuffer
import com.noop.mgcore.EcgHonestyContract
import com.noop.mgcore.EcgSignalAnalysis
import com.noop.mgcore.ImuSafety
import com.noop.mgcore.MgCapabilityLadder
import com.noop.ui.device.LadderStageState
import com.noop.ui.device.MoreStrapStatusSlice
import com.noop.ui.device.ReconSnapshotState
import com.noop.ui.device.StrapConnectionUiSlice
import com.noop.ui.device.StrapHubLinkSlice
import com.noop.ui.device.TimeBaseTone
import com.noop.ui.device.clampImuRateFraction
import com.noop.ui.device.classifyReconSummary
import com.noop.ui.device.computeTimelineWindowSpanPx
import com.noop.ui.device.ecgCaptureProgressFraction
import com.noop.ui.device.ecgInstantaneousBpm
import com.noop.ui.device.ecgRemainingSeconds
import com.noop.ui.device.ecgViewportWindow
import com.noop.ui.device.ecgVisiblePeakFractions
import com.noop.ui.device.ecgWindowStartFromFraction
import com.noop.ui.device.evaluateTimeBaseTones
import com.noop.ui.device.extractSnapshotShaPrefix
import com.noop.ui.device.formatImuAutoStopLabel
import com.noop.ui.device.formatImuElapsed
import com.noop.ui.device.formatMoreStrapSubtitle
import com.noop.ui.device.formatReconCapturedAt
import com.noop.ui.device.formatRrCellSubLabel
import com.noop.ui.device.groupReconRows
import com.noop.ui.device.historyBacklogRemainingFraction
import com.noop.ui.device.isReconActivelyRunning
import com.noop.ui.device.resolveLadderStageState
import com.noop.ui.device.visibleConnectionLogCount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.ZoneId
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * Unit tests for Stream 4 (Strap Hub telemetry grid & MG Stages 0–2 UI helpers and #92 invariants).
 * Tests call production helpers directly with zero duplicated logic.
 */
class GooseStrapMgUiTest {

    private val nov26 = 1_795_680_000_000L

    private fun ledgerRow(
        clockOffsetMs: Long? = null,
        clockRttMs: Long? = null,
        clockStatus: ClockOffsetReason? = null,
        rrUnitRatio: Double? = null,
        rrUnitVerdict: RrUnitVerdict? = null,
        rrWindowMs: Long? = null,
    ) = LinkLedgerRecord(
        linkId = "link-s4",
        startedAtMs = nov26,
        endedAtMs = nov26 + 310_000L,
        redactedDeviceId = "AA:XX:XX:XX:XX:FF",
        hardwareFamily = "whoop5",
        clockOffsetMs = clockOffsetMs,
        clockRttMs = clockRttMs,
        clockStatus = clockStatus,
        rrUnitRatio = rrUnitRatio,
        rrUnitVerdict = rrUnitVerdict,
        rrWindowMs = rrWindowMs,
    )

    // =========================================================================
    // 1. Strap Hub TIME BASE semantic tones (H2), HISTORY backlog & CONNECTION LOG
    // =========================================================================

    @Test
    fun timeBaseTonesHighlightSettledUnsettledAndAnomalousCells() {
        val emptyReadout = GooseLogic.strapTimeBaseReadout(null)
        val emptyTones = evaluateTimeBaseTones(null, emptyReadout)
        assertEquals(TimeBaseTone.UNSETTLED, emptyTones.offset)
        assertEquals(TimeBaseTone.UNSETTLED, emptyTones.rtt)
        assertEquals(TimeBaseTone.UNSETTLED, emptyTones.rr)
        assertTrue(emptyTones.caption.contains("AWAITING"))

        val settledMsRow = ledgerRow(
            clockOffsetMs = 1_250L,
            clockRttMs = 38L,
            clockStatus = ClockOffsetReason.VALID,
            rrUnitRatio = 1.000,
            rrUnitVerdict = RrUnitVerdict.MS_1000,
            rrWindowMs = 300_000L,
        )
        val settledMsTones = evaluateTimeBaseTones(settledMsRow, GooseLogic.strapTimeBaseReadout(settledMsRow))
        assertEquals(TimeBaseTone.SETTLED, settledMsTones.offset)
        assertEquals(TimeBaseTone.SETTLED, settledMsTones.rtt)
        assertEquals(TimeBaseTone.SETTLED, settledMsTones.rr)
        assertTrue(settledMsTones.caption.contains("MONOTONIC RTT LOCKED"))
        assertTrue(settledMsTones.caption.contains("SETTLED"))

        val settledTicksRow = ledgerRow(
            clockOffsetMs = -40L,
            clockRttMs = 55L,
            clockStatus = ClockOffsetReason.VALID,
            rrUnitRatio = 1.024,
            rrUnitVerdict = RrUnitVerdict.TICKS_1024,
            rrWindowMs = 301_000L,
        )
        val settledTicksTones = evaluateTimeBaseTones(settledTicksRow, GooseLogic.strapTimeBaseReadout(settledTicksRow))
        assertEquals(TimeBaseTone.SETTLED, settledTicksTones.rr)

        val badClockRow = ledgerRow(
            clockOffsetMs = null,
            clockRttMs = 12_500L,
            clockStatus = ClockOffsetReason.EXCESSIVE_RTT,
            rrUnitRatio = 0.960,
            rrUnitVerdict = RrUnitVerdict.INCONCLUSIVE,
            rrWindowMs = 300_000L,
        )
        val badClockTones = evaluateTimeBaseTones(badClockRow, GooseLogic.strapTimeBaseReadout(badClockRow))
        assertEquals(TimeBaseTone.WARNING, badClockTones.offset)
        assertEquals(TimeBaseTone.WARNING, badClockTones.rtt)
        assertEquals(TimeBaseTone.WARNING, badClockTones.rr)
        assertTrue(badClockTones.caption.contains("ANOMALOUS"))
    }

    @Test
    fun h2_timeBaseFollowsStoredInconclusiveVerdictEvenForInBandRatio() {
        // Completed 300 s window whose ratio (1.000) is inside the MS_1000 band, but stored ledger verdict
        // is INCONCLUSIVE (e.g. HR consistency mismatch). Must NEVER be promoted to SETTLED or accumulating.
        val inBandInconclusive = ledgerRow(
            clockOffsetMs = 200L,
            clockRttMs = 32L,
            clockStatus = ClockOffsetReason.VALID,
            rrUnitRatio = 1.000,
            rrUnitVerdict = RrUnitVerdict.INCONCLUSIVE,
            rrWindowMs = 300_000L,
        )
        val tones = evaluateTimeBaseTones(inBandInconclusive, GooseLogic.strapTimeBaseReadout(inBandInconclusive))
        assertEquals(TimeBaseTone.SETTLED, tones.offset)
        assertEquals(TimeBaseTone.SETTLED, tones.rtt)
        assertEquals(TimeBaseTone.WARNING, tones.rr)
        assertTrue("Expected INCONCLUSIVE in caption: ${tones.caption}", tones.caption.contains("INCONCLUSIVE"))
        assertFalse("Must never label INCONCLUSIVE window as SETTLED: ${tones.caption}", tones.caption.contains("SETTLED"))
        assertFalse("Must never label completed INCONCLUSIVE window as ACCUMULATING: ${tones.caption}", tones.caption.contains("ACCUMULATING"))

        // Same check for 1.024 in-band ratio with INCONCLUSIVE verdict and pending clock readback.
        val pendingClockInconclusive = ledgerRow(
            rrUnitRatio = 1.024,
            rrUnitVerdict = RrUnitVerdict.INCONCLUSIVE,
            rrWindowMs = 305_000L,
        )
        val pendingTones = evaluateTimeBaseTones(
            pendingClockInconclusive,
            GooseLogic.strapTimeBaseReadout(pendingClockInconclusive),
        )
        assertEquals(TimeBaseTone.WARNING, pendingTones.rr)
        assertTrue(pendingTones.caption.contains("INCONCLUSIVE"))
        assertFalse(pendingTones.caption.contains("SETTLED"))
        assertFalse(pendingTones.caption.contains("ACCUMULATING"))

        // In-band ratio with null stored verdict must stay UNSETTLED (never promoted to SETTLED).
        val nullVerdict = ledgerRow(
            clockOffsetMs = 0L,
            clockRttMs = 25L,
            clockStatus = ClockOffsetReason.VALID,
            rrUnitRatio = 1.000,
            rrUnitVerdict = null,
            rrWindowMs = 300_000L,
        )
        val nullVerdictTones = evaluateTimeBaseTones(nullVerdict, GooseLogic.strapTimeBaseReadout(nullVerdict))
        assertEquals(TimeBaseTone.UNSETTLED, nullVerdictTones.rr)
        assertEquals("300 S · UNSETTLED", nullVerdictTones.rrSub)

        // Clock anomaly (EXCESSIVE_RTT) + completed 300 s INCONCLUSIVE R-R window (1.010 ratio):
        // BOTH the clock warning caption AND visible INCONCLUSIVE R-R verdict text must be returned!
        val clockAndRrConflict = ledgerRow(
            clockOffsetMs = null,
            clockRttMs = 12_400L,
            clockStatus = ClockOffsetReason.EXCESSIVE_RTT,
            rrUnitRatio = 1.010,
            rrUnitVerdict = RrUnitVerdict.INCONCLUSIVE,
            rrWindowMs = 300_000L,
        )
        val conflictTones = evaluateTimeBaseTones(
            clockAndRrConflict,
            GooseLogic.strapTimeBaseReadout(clockAndRrConflict),
        )
        assertEquals(TimeBaseTone.WARNING, conflictTones.offset)
        assertEquals(TimeBaseTone.WARNING, conflictTones.rtt)
        assertEquals(TimeBaseTone.WARNING, conflictTones.rr)
        assertTrue("Expected clock warning caption: ${conflictTones.caption}", conflictTones.caption.contains("CLOCK CHECK ANOMALOUS"))
        assertTrue("Expected RTT OVER 10 S in caption: ${conflictTones.caption}", conflictTones.caption.contains("RTT OVER 10 S"))
        assertEquals("300 S · INCONCLUSIVE", conflictTones.rrSub)

        // Settled unit labels and incomplete accumulating window label
        assertEquals(
            "300 S · MS",
            formatRrCellSubLabel(ledgerRow(rrUnitVerdict = RrUnitVerdict.MS_1000), "300 S", TimeBaseTone.SETTLED),
        )
        assertEquals(
            "301 S · 1024 TICKS",
            formatRrCellSubLabel(ledgerRow(rrUnitVerdict = RrUnitVerdict.TICKS_1024), "301 S", TimeBaseTone.SETTLED),
        )
        assertEquals(
            "120 S · ACCUMULATING",
            formatRrCellSubLabel(ledgerRow(rrWindowMs = 120_000L), "", TimeBaseTone.UNSETTLED),
        )
    }

    @Test
    fun historyBacklogFractionGuardsZeroNullAndClampsSafely() {
        assertNull(historyBacklogRemainingFraction(null, 10L))
        assertNull(historyBacklogRemainingFraction(10L, null))
        assertNull(historyBacklogRemainingFraction(0L, 0L))
        assertNull(historyBacklogRemainingFraction(-5L, 2L))
        assertEquals(1.0f, historyBacklogRemainingFraction(120L, 120L)!!, 1e-6f)
        assertEquals(0.0f, historyBacklogRemainingFraction(30L, 0L)!!, 1e-6f)
        assertEquals(0.25f, historyBacklogRemainingFraction(100L, 25L)!!, 1e-6f)
        assertEquals(1.0f, historyBacklogRemainingFraction(50L, 90L)!!, 1e-6f)
        assertEquals(0.0f, historyBacklogRemainingFraction(50L, -10L)!!, 1e-6f)
    }

    @Test
    fun connectionLogCollapseShowsLatestFiveAndExpandsCleanly() {
        assertEquals(0, visibleConnectionLogCount(-3, expanded = false))
        assertEquals(0, visibleConnectionLogCount(0, expanded = false))
        assertEquals(3, visibleConnectionLogCount(3, expanded = false))
        assertEquals(5, visibleConnectionLogCount(5, expanded = false))
        assertEquals(5, visibleConnectionLogCount(256, expanded = false))
        assertEquals(256, visibleConnectionLogCount(256, expanded = true))
    }

    // =========================================================================
    // 2. MG Stage 0 Passive Recon grouping, SHA prefix & H1 partial/verified state
    // =========================================================================

    @Test
    fun stage0ReconRowsGroupDeviceConfigAndFeatureFlagsCleanly() {
        val rows = listOf(
            ConfigRead(115, "count", "2"),
            ConfigRead(116, "enable_raw_data_w_ecg", "0"),
            ConfigRead(121, "enable_raw_data_w_ecg", "00"),
            ConfigRead(121, "hr_broadcast", "01"),
            ConfigRead(117, "count", "1"),
            ConfigRead(118, "feature_labrador", "0"),
            ConfigRead(128, "feature_labrador", "01"),
        )
        val grouped = groupReconRows(rows)
        assertEquals(2, grouped.deviceConfig.size)
        assertTrue(grouped.deviceConfig.all { it.opcode == 121 })
        assertEquals(3, grouped.featureFlags.size)
        assertEquals(setOf(116, 118, 128), grouped.featureFlags.map { it.opcode }.toSet())
        assertEquals(2, grouped.other.size)
        assertEquals(setOf(115, 117), grouped.other.map { it.opcode }.toSet())

        val snapshot = MgCapabilityLadder.snapshot(rows)
        val sha = extractSnapshotShaPrefix(snapshot)
        assertNotNull("Expected 12-char SHA prefix from real MgCapabilityLadder.snapshot", sha)
        assertEquals(12, sha!!.length)

        val combined = "${MgCapabilityLadder.partial(1, 2)} · $snapshot"
        assertEquals(sha, extractSnapshotShaPrefix(combined))
        assertNull(extractSnapshotShaPrefix(MgCapabilityLadder.partial(1, 2)))
        assertNull(extractSnapshotShaPrefix(null))
    }

    @Test
    fun h1_partialReconAndRunningStatusNeverMisreportVerifiedOrReading() {
        val rows = listOf(
            ConfigRead(121, "enable_raw_data_w_ecg", "00"),
            ConfigRead(128, "feature_labrador", "01"),
        )
        val completeSnapshot = MgCapabilityLadder.snapshot(rows)!!

        // Empty summary -> NONE
        assertEquals(ReconSnapshotState.NONE, classifyReconSummary(ReconSummary(null, null)))

        // Partial verdict with zero saved rows -> PARTIAL (never VERIFIED)
        val partialOnly = ReconSummary(MgCapabilityLadder.partial(1, 4), null, emptyList(), null)
        assertEquals(ReconSnapshotState.PARTIAL, classifyReconSummary(partialOnly))
        assertEquals(
            LadderStageState.PARTIAL,
            resolveLadderStageState(0, classifyReconSummary(partialOnly), false, false, false, false),
        )

        // Partial verdict alongside an older saved snapshot -> still PARTIAL (never VERIFIED)
        val partialWithOlder = ReconSummary(
            snapshot = "${MgCapabilityLadder.partial(1, 4)} · $completeSnapshot",
            pagesPerHour = 12.5,
            rows = rows,
            capturedAtMs = nov26,
        )
        assertEquals(ReconSnapshotState.PARTIAL, classifyReconSummary(partialWithOlder))

        // Arbitrary non-null text without stored rows or SHA digest -> NONE (never VERIFIED)
        val bogus = ReconSummary("SNAPSHOT · 2 KEYS", null, emptyList(), null)
        assertEquals(ReconSnapshotState.NONE, classifyReconSummary(bogus))

        // Real saved snapshot with stored rows & digest -> VERIFIED
        val verified = ReconSummary(completeSnapshot, 8.0, rows, nov26)
        assertEquals(ReconSnapshotState.VERIFIED, classifyReconSummary(verified))
        assertEquals(
            LadderStageState.VERIFIED,
            resolveLadderStageState(0, classifyReconSummary(verified), false, false, false, false),
        )

        // "Reading…" reserved strictly for active run ("Reading strap"), never idle or failure status
        assertTrue(isReconActivelyRunning("Reading strap"))
        assertFalse(isReconActivelyRunning(null))
        assertFalse(isReconActivelyRunning("Snapshot unavailable"))
        assertFalse(isReconActivelyRunning(""))
    }

    @Test
    fun stage0TimestampAndLadderStatesFormatCleanly() {
        assertEquals("—", formatReconCapturedAt(null, ZoneId.of("UTC")))
        assertEquals("—", formatReconCapturedAt(0L, ZoneId.of("UTC")))
        // 2025-10-09T08:53:20Z
        assertEquals("Oct 9 · 08:53", formatReconCapturedAt(1_760_000_000_000L, ZoneId.of("UTC"), GooseDateFormats(is24Hour = true, locale = java.util.Locale.US)))
        assertEquals("9 Oct · 08:53", formatReconCapturedAt(1_760_000_000_000L, ZoneId.of("UTC"), GooseDateFormats(is24Hour = true, locale = java.util.Locale.UK)))

        assertEquals(LadderStageState.IDLE, resolveLadderStageState(0, ReconSnapshotState.NONE, false, false, false, false))
        assertEquals(LadderStageState.PARTIAL, resolveLadderStageState(0, ReconSnapshotState.PARTIAL, false, false, false, false))
        assertEquals(LadderStageState.VERIFIED, resolveLadderStageState(0, ReconSnapshotState.VERIFIED, false, false, false, false))
        assertEquals(LadderStageState.ACTIVE, resolveLadderStageState(1, ReconSnapshotState.VERIFIED, true, false, false, false))
        assertEquals(LadderStageState.STOP_PENDING, resolveLadderStageState(1, ReconSnapshotState.VERIFIED, false, true, false, false))
        assertEquals(LadderStageState.ACTIVE, resolveLadderStageState(2, ReconSnapshotState.VERIFIED, false, false, true, false))
        assertEquals(LadderStageState.STOP_PENDING, resolveLadderStageState(2, ReconSnapshotState.VERIFIED, false, false, false, true))
    }

    // =========================================================================
    // 3. Stage 1 Clasp ECG capture & viewer math
    // =========================================================================

    @Test
    fun ecgCaptureProgressAndRemainingSecondsAreGuarded() {
        assertNull(ecgCaptureProgressFraction(CapturePhase.Idle, 0))
        assertNull(ecgCaptureProgressFraction(CapturePhase.Persisting, 45))
        assertNull(ecgCaptureProgressFraction(CapturePhase.Completed, 45))
        assertNull(ecgCaptureProgressFraction(CapturePhase.Recording, 10, durationSeconds = 0))

        assertEquals(0.0f, ecgCaptureProgressFraction(CapturePhase.Arming, 0)!!, 1e-6f)
        assertEquals(0.5f, ecgCaptureProgressFraction(CapturePhase.Recording, 22, durationSeconds = 44)!!, 1e-6f)
        assertEquals(1.0f, ecgCaptureProgressFraction(CapturePhase.Recording, 60, durationSeconds = 45)!!, 1e-6f)
        assertEquals(45, ecgRemainingSeconds(0))
        assertEquals(15, ecgRemainingSeconds(30))
        assertEquals(0, ecgRemainingSeconds(60))
    }

    @Test
    fun ecgViewerBpmViewportAndPeakFractionMathGuardAllEdgeCases() {
        assertNull(ecgInstantaneousBpm(null))
        assertNull(ecgInstantaneousBpm(0.0))
        assertNull(ecgInstantaneousBpm(-800.0))
        assertNull(ecgInstantaneousBpm(Double.NaN))
        assertNull(ecgInstantaneousBpm(Double.POSITIVE_INFINITY))
        assertEquals(60, ecgInstantaneousBpm(1000.0))
        assertEquals(75, ecgInstantaneousBpm(800.0))
        assertEquals(120, ecgInstantaneousBpm(500.0))

        val emptyVp = ecgViewportWindow(sampleCount = 0, hz = 100, windowSeconds = 4, requestedStart = 10, requestedSelected = 5)
        assertEquals(0, emptyVp.windowSize)
        assertEquals(0, emptyVp.maxWindowStart)
        assertEquals(0, emptyVp.clampedStart)
        assertEquals(0, emptyVp.clampedSelected)

        val shortVp = ecgViewportWindow(sampleCount = 200, hz = 100, windowSeconds = 4, requestedStart = 50, requestedSelected = 250)
        assertEquals(200, shortVp.windowSize)
        assertEquals(0, shortVp.maxWindowStart)
        assertEquals(0, shortVp.clampedStart)
        assertEquals(199, shortVp.clampedSelected)

        val fullVp = ecgViewportWindow(sampleCount = 3000, hz = 100, windowSeconds = 4, requestedStart = 500, requestedSelected = 650)
        assertEquals(400, fullVp.windowSize)
        assertEquals(2600, fullVp.maxWindowStart)
        assertEquals(500, fullVp.clampedStart)
        assertEquals(650, fullVp.clampedSelected)

        assertEquals(0, ecgWindowStartFromFraction(Float.NaN, 3000, 400))
        assertEquals(0, ecgWindowStartFromFraction(-0.5f, 3000, 400))
        assertEquals(1300, ecgWindowStartFromFraction(0.5f, 3000, 400))
        assertEquals(2600, ecgWindowStartFromFraction(1.5f, 3000, 400))
        assertEquals(0, ecgWindowStartFromFraction(0.5f, 200, 400))

        // Timeline viewport highlight span in both LTR and RTL (M-RTL)
        val (ltrStart0, ltrEnd0) = computeTimelineWindowSpanPx(0f, 0.2f, 300f, isRtl = false)
        assertEquals(0f, ltrStart0, 1e-4f)
        assertEquals(60f, ltrEnd0, 1e-4f)

        val (rtlStart0, rtlEnd0) = computeTimelineWindowSpanPx(0f, 0.2f, 300f, isRtl = true)
        assertEquals(240f, rtlStart0, 1e-4f)
        assertEquals(300f, rtlEnd0, 1e-4f)

        val (ltrStartEnd, ltrEndEnd) = computeTimelineWindowSpanPx(0.8f, 1.0f, 300f, isRtl = false)
        assertEquals(240f, ltrStartEnd, 1e-4f)
        assertEquals(300f, ltrEndEnd, 1e-4f)

        val (rtlStartEnd, rtlEndEnd) = computeTimelineWindowSpanPx(0.8f, 1.0f, 300f, isRtl = true)
        assertEquals(0f, rtlStartEnd, 1e-4f)
        assertEquals(60f, rtlEndEnd, 1e-4f)

        // Swapped / out-of-range / zero-width guards keep startX <= endX inside 0f..width
        val (clampedLo, clampedHi) = computeTimelineWindowSpanPx(1.2f, -0.3f, 200f, isRtl = true)
        assertEquals(0f, clampedLo, 1e-4f)
        assertEquals(200f, clampedHi, 1e-4f)
        assertEquals(0f to 0f, computeTimelineWindowSpanPx(0.1f, 0.5f, 0f, isRtl = true))
        assertEquals(0f to 0f, computeTimelineWindowSpanPx(Float.NaN, 0.5f, -10f, isRtl = false))

        // Synthetic 100 Hz ECG strip through production EcgSignalAnalysis -> ecgVisiblePeakFractions
        val hz = 100
        val total = 1000 // 10 s
        val synth = List<Int?>(total) { i ->
            var v = 0.0
            for (sec in 1..9) {
                val dt = (i.toDouble() / hz) - sec.toDouble()
                v += 1500.0 * exp(-0.5 * (dt / 0.015) * (dt / 0.015))
            }
            v.roundToInt()
        }
        val analysis = EcgSignalAnalysis.analyze(EcgBuffer(hz, EcgHonestyContract.R17_RATE, synth))
        assertTrue("Synthetic strip should detect R-peaks", analysis.peaks.size >= 7)

        val visibleFracs = ecgVisiblePeakFractions(analysis.peaks, windowStartSample = 200, windowSizeSamples = 400, hz = hz)
        assertTrue("4s window [2s..6s] should contain R-peaks", visibleFracs.size >= 3)
        assertTrue(visibleFracs.all { it in 0f..1f })
        assertTrue(ecgVisiblePeakFractions(analysis.peaks, 0, 1, hz).isEmpty())
        assertTrue(ecgVisiblePeakFractions(analysis.peaks, 0, 400, 0).isEmpty())
    }

    // =========================================================================
    // 4. Stage 2 IMU elapsed timer, arrival rate clamping & auto-stop labels
    // =========================================================================

    @Test
    fun imuElapsedRateClampingAndAutoStopLabelsAreSafe() {
        assertEquals("0:00:00", formatImuElapsed(-5L))
        assertEquals("0:00:00", formatImuElapsed(0L))
        assertEquals("0:12:34", formatImuElapsed(754L))
        assertEquals("1:01:01", formatImuElapsed(3661L))

        assertEquals(0f, clampImuRateFraction(-10), 1e-6f)
        assertEquals(0f, clampImuRateFraction(0), 1e-6f)
        assertEquals(0.5f, clampImuRateFraction(60), 1e-6f)
        assertEquals(100f / 120f, clampImuRateFraction(100), 1e-5f)
        assertEquals(1f, clampImuRateFraction(120), 1e-6f)
        assertEquals(1f, clampImuRateFraction(200), 1e-6f)
        assertEquals(0f, clampImuRateFraction(100, ceilingHz = 0), 1e-6f)

        assertEquals(listOf("30m", "2h", "4h", "6h"), ImuSafety.minutes.map(::formatImuAutoStopLabel))
    }

    // =========================================================================
    // 5. Item #92 & structural drawWithCache memoization verification (L1)
    // =========================================================================

    private fun stripComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        val n = source.length
        while (i < n) {
            val c = source[i]
            val next = if (i + 1 < n) source[i + 1] else '\u0000'
            when {
                c == '/' && next == '/' -> {
                    i += 2
                    while (i < n && source[i] != '\n') i++
                }
                c == '/' && next == '*' -> {
                    i += 2
                    var depth = 1
                    while (i < n && depth > 0) {
                        if (source[i] == '\n') out.append('\n')
                        if (source[i] == '/' && i + 1 < n && source[i + 1] == '*') {
                            depth++; i += 2
                        } else if (source[i] == '*' && i + 1 < n && source[i + 1] == '/') {
                            depth--; i += 2
                        } else {
                            i++
                        }
                    }
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    /**
     * Verifies every `.drawWithCache` call in [source] is directly wrapped in `remember(...) { ... }`
     * and that none of [forbiddenKeys] appear in that `remember(...)` key list.
     */
    private fun findDrawWithCacheMemoizationViolations(
        fileName: String,
        source: String,
        forbiddenKeys: Set<String>,
    ): List<String> {
        val code = stripComments(source)
        val violations = mutableListOf<String>()

        // Index all `remember(<keys>) { <body...> }` spans in the file.
        data class RememberSpan(val keys: String, val bodyStart: Int, val bodyEnd: Int)
        val rememberSpans = mutableListOf<RememberSpan>()
        val rememberRegex = Regex("""\bremember\s*\(""")
        for (m in rememberRegex.findAll(code)) {
            val parenStart = m.range.last
            var pDepth = 0
            var idx = parenStart
            while (idx < code.length) {
                when (code[idx]) {
                    '(' -> pDepth++
                    ')' -> {
                        pDepth--
                        if (pDepth == 0) break
                    }
                }
                idx++
            }
            if (idx >= code.length || pDepth != 0) continue
            val keys = code.substring(parenStart + 1, idx)
            var braceStart = idx + 1
            while (braceStart < code.length && code[braceStart].isWhitespace()) braceStart++
            if (braceStart >= code.length || code[braceStart] != '{') continue
            var bDepth = 0
            var bIdx = braceStart
            while (bIdx < code.length) {
                when (code[bIdx]) {
                    '{' -> bDepth++
                    '}' -> {
                        bDepth--
                        if (bDepth == 0) break
                    }
                }
                bIdx++
            }
            if (bIdx < code.length && bDepth == 0) {
                rememberSpans += RememberSpan(keys = keys, bodyStart = braceStart, bodyEnd = bIdx)
            }
        }

        val drawWithCacheRegex = Regex("""\.drawWithCache\s*\{""")
        val matches = drawWithCacheRegex.findAll(code).toList()
        if (matches.isEmpty()) {
            violations += "$fileName: expected at least one .drawWithCache block"
            return violations
        }
        val identRegex = Regex("""\b[A-Za-z_][A-Za-z0-9_]*\b""")
        for (m in matches) {
            val pos = m.range.first
            val enclosing = rememberSpans
                .filter { pos in it.bodyStart..it.bodyEnd }
                .minByOrNull { it.bodyEnd - it.bodyStart }
            if (enclosing == null) {
                violations += "$fileName: .drawWithCache at offset $pos is NOT wrapped in remember(...) { ... }"
            } else {
                val keyIdents = identRegex.findAll(enclosing.keys).map { it.value }.toSet()
                val bad = keyIdents.intersect(forbiddenKeys)
                if (bad.isNotEmpty()) {
                    violations += "$fileName: remember(${enclosing.keys.trim()}) wrapping .drawWithCache captures dynamic key(s) $bad"
                }
            }
        }
        return violations
    }

    @Test
    fun l1_item92CapturePriorityAndDrawWithCacheMemoizationContractsHold() {
        val candidateDirs = listOf(
            File("src/main/java/com/noop/ui/goose"),
            File("app/src/main/java/com/noop/ui/goose"),
            File("android/app/src/main/java/com/noop/ui/goose"),
            File("noop-android/android/app/src/main/java/com/noop/ui/goose"),
        )
        val gooseDir = candidateDirs.firstOrNull { it.isDirectory }
        assertNotNull("Unable to locate com/noop/ui/goose directory", gooseDir)

        val uiDir = gooseDir!!.parentFile
        val deviceDir = File(uiDir, "device")

        val ecgSrc = File(deviceDir, "EcgCaptureSheet.kt").readText(Charsets.UTF_8)
        assertTrue(ecgSrc.contains("ble.capturePriority.reserved.collectAsStateWithLifecycle()"))
        assertTrue(ecgSrc.contains("ble.cancelCaptureReplacement(CaptureScreen.ECG)"))
        assertTrue(ecgSrc.contains("controller.recoverOnOpen()"))
        assertTrue(ecgSrc.contains("ble.reconnectForCapture(CaptureScreen.ECG)"))
        assertTrue(ecgSrc.contains("reconnectAction == CaptureReconnect.AVAILABLE"))

        val imuSrc = File(deviceDir, "ImuSessionScreen.kt").readText(Charsets.UTF_8)
        assertTrue(imuSrc.contains("ble.capturePriority.reserved.collectAsStateWithLifecycle()"))
        assertTrue(imuSrc.contains("ble.cancelCaptureReplacement(CaptureScreen.IMU)"))
        assertTrue(imuSrc.contains("ble.reconnectForCapture(CaptureScreen.IMU)"))
        assertTrue(imuSrc.contains("reconnectAction == CaptureReconnect.AVAILABLE"))

        val viewerSrc = File(deviceDir, "EcgViewerScreen.kt").readText(Charsets.UTF_8)
        assertFalse("Blind Material3 Slider replaced by scrubbable R-R chart", viewerSrc.contains("Slider("))
        assertTrue(viewerSrc.contains("GooseScrubbableChart("))
        assertTrue(viewerSrc.contains("GooseLiveWaveform("))

        val ladderSrc = File(deviceDir, "MgCapabilityLadder.kt").readText(Charsets.UTF_8)
        assertTrue(ladderSrc.contains("encryptedBond && variant.isMG"))
        assertFalse("MgCapabilityLadder must not collect raw 1 Hz vm.live directly", ladderSrc.contains("vm.live.collectAsState()"))
        assertTrue(ladderSrc.contains("ble.mgRecon.start()"))

        // Production drawWithCache memoization lives in designsystem/Telemetry.kt (feature files have zero raw drawWithCache)
        assertFalse("EcgViewerScreen delegates drawing to designsystem", viewerSrc.contains(".drawWithCache"))
        assertFalse("ImuSessionScreen delegates drawing to designsystem", imuSrc.contains(".drawWithCache"))
        val telemetrySrc = File(uiDir, "designsystem/Telemetry.kt").readText(Charsets.UTF_8)
        val telemetryViolations = findDrawWithCacheMemoizationViolations(
            fileName = "Telemetry.kt",
            source = telemetrySrc,
            forbiddenKeys = setOf("cursor", "selected", "windowStart", "sliderState", "rates", "state", "elapsed"),
        )
        assertTrue("Telemetry.kt drawWithCache violations: $telemetryViolations", telemetryViolations.isEmpty())

        // Negative fixtures prove the validator fails if remember(...) is removed or dynamic keys leak in
        val bareDrawWithCache = """
            @Composable fun Bad() {
                Spacer(Modifier.fillMaxSize().drawWithCache { onDrawBehind {} })
            }
        """.trimIndent()
        assertFalse(
            "Bare drawWithCache without remember(...) must fail",
            findDrawWithCacheMemoizationViolations("Bad.kt", bareDrawWithCache, setOf("cursor")).isEmpty(),
        )

        val cursorKeyLeak = """
            @Composable fun Bad(samples: List<Int?>, cursor: Int?) {
                val m = remember(samples, cursor) {
                    Modifier.fillMaxSize().drawWithCache { onDrawBehind {} }
                }
            }
        """.trimIndent()
        assertFalse(
            "drawWithCache remember(...) capturing cursor must fail",
            findDrawWithCacheMemoizationViolations("Bad.kt", cursorKeyLeak, setOf("cursor")).isEmpty(),
        )
    }

    @Test
    fun h8_strapSlicesIgnore1HzHeartRateAndRrTicksForDistinctUntilChanged() {
        val base = com.noop.ble.LiveState(
            connected = true,
            scanning = false,
            bonded = true,
            encryptedBond = true,
            linkState = "READY",
            advertisingName = "WHOOP 5.0",
            batteryPct = 82.4,
            batteryMv = 4120,
            heartRate = 62,
            rrRecent = listOf(960, 975),
            rrSeq = 10L,
        )
        val nextHrTick = base.copy(
            heartRate = 68,
            rrRecent = listOf(960, 975, 890),
            rrSeq = 11L,
            batteryPct = 82.1, // rounds to same 82%
        )

        assertEquals(StrapHubLinkSlice.from(base), StrapHubLinkSlice.from(nextHrTick))
        assertEquals(StrapConnectionUiSlice.from(base), StrapConnectionUiSlice.from(nextHrTick))

        val moreSliceA = MoreStrapStatusSlice(
            connected = base.connected,
            scanning = base.scanning,
            batteryPctRounded = base.batteryPct?.roundToInt(),
            linkState = base.linkState,
        )
        val moreSliceB = MoreStrapStatusSlice(
            connected = nextHrTick.connected,
            scanning = nextHrTick.scanning,
            batteryPctRounded = nextHrTick.batteryPct?.roundToInt(),
            linkState = nextHrTick.linkState,
        )
        assertEquals(moreSliceA, moreSliceB)
        assertEquals("Connected · 82% · READY", formatMoreStrapSubtitle(moreSliceA))
        assertEquals(
            "Scanning · Connect or sync strap",
            formatMoreStrapSubtitle(MoreStrapStatusSlice(false, true, null, "SCANNING")),
        )
        assertEquals(
            "Offline · Connect or sync strap",
            formatMoreStrapSubtitle(MoreStrapStatusSlice(false, false, null, "IDLE")),
        )
    }
}
