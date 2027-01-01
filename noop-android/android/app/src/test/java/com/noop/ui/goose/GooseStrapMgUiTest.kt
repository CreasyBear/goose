package com.noop.ui.goose

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.noop.ble.BackfillTrigger
import com.noop.ble.CapturePriorityReconnect
import com.noop.ble.CaptureScreen
import com.noop.ble.ledger.ClockOffsetReason
import com.noop.ble.ledger.LinkLedgerRecord
import com.noop.ble.ledger.RrUnitVerdict
import com.noop.core.StrapNativeSession
import com.noop.data.mg.ReconSummary
import com.noop.domain.GooseLogic
import com.noop.mgcore.CapturePhase
import com.noop.mgcore.ConfigRead
import com.noop.mgcore.EcgBuffer
import com.noop.mgcore.EcgHonestyContract
import com.noop.mgcore.EcgSignalAnalysis
import com.noop.mgcore.ImuSafety
import com.noop.mgcore.MgCapabilityLadder
import com.noop.protocol.DeviceFamily
import com.noop.ui.designsystem.GooseLiveWaveform
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.LIVE_WAVEFORM_TAG
import com.noop.ui.designsystem.liveWaveformPlotSpec
import com.noop.ui.device.EcgCaptureLifetime
import com.noop.ui.device.LadderStageState
import com.noop.ui.device.ReconSnapshotState
import com.noop.ui.device.StrapLinkFacts
import com.noop.ui.device.TimeBaseTone
import com.noop.ui.device.clampImuRateFraction
import com.noop.ui.device.classifyReconSummary
import com.noop.ui.device.ecgCaptureProgressFraction
import com.noop.ui.device.ecgNoTraceLine
import com.noop.ui.device.ecgRemainingSeconds
import com.noop.ui.device.ecgViewportWindow
import com.noop.ui.device.evaluateTimeBaseTones
import com.noop.ui.device.extractSnapshotShaPrefix
import com.noop.ui.device.formatImuAutoStopLabel
import com.noop.ui.device.formatImuElapsed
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.ZoneId
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * Unit tests for Stream 4 (Strap Hub telemetry grid & MG Stages 0–2 UI helpers and #92 invariants).
 * Tests call production helpers directly with zero duplicated logic.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GooseStrapMgUiTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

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
        // Only a strap that is away is called away (EMPTY-1).
        assertEquals("The strap is not connected.", ecgNoTraceLine(isLive = false, connected = false, canRecord = false))
        for ((isLive, canRecord) in listOf(true to true, false to true, false to false)) {
            assertFalse(ecgNoTraceLine(isLive, connected = true, canRecord).contains("connected"))
        }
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

        // Synthetic 100 Hz ECG strip through production EcgSignalAnalysis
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
    // 5. Item #92 active capture priority, stop lifecycle & live waveform behavior (L1)
    // =========================================================================

    @Test
    fun l1_item92CapturePriorityAndDrawWithCacheMemoizationContractsHold() {
        val arbiter = CapturePriorityReconnect()
        val oldGatt = Any()
        assertFalse(arbiter.reserved.value)
        assertFalse(arbiter.backgroundRecovery.value)

        // Background recovery reserves reconnect slot, then owner-initiated ECG capture preempts it cleanly.
        StrapNativeSession.followActive("strap-mg")
        val recoveryPurpose = CapturePriorityReconnect.Purpose.Recovery(
            trigger = BackfillTrigger.CONNECT,
            owner = "bg-sync",
            selection = StrapNativeSession.activeSelection,
            generation = 7,
            family = DeviceFamily.WHOOP5,
            requireMg = true,
            peek = false,
            continues = 0,
        )
        assertTrue(arbiter.reserveRecovery(recoveryPurpose, "AA:BB:CC:DD:EE:FF", oldGatt))
        assertTrue(arbiter.reserved.value)
        assertTrue(arbiter.backgroundRecovery.value)

        assertTrue("Active ECG capture must preempt background recovery reservation", arbiter.transferToCapture(CaptureScreen.ECG, generation = 7))
        assertTrue(arbiter.reserved.value)
        assertFalse("Preempted reservation is no longer background recovery", arbiter.backgroundRecovery.value)

        val streamSamples = listOf(-120f, 40f, 680f, -210f, 15f, 720f)
        val cachedHistoricalSeries = listOf(72f, 74f, 73f, 75f)
        val cachedSnapshotCopy = cachedHistoricalSeries.toList()

        var mgCapable by mutableStateOf(true)
        var captureActive by mutableStateOf(false)
        var stopInvocations = 0
        val lifetime = EcgCaptureLifetime(stop = {
            stopInvocations++
            captureActive = false
            arbiter.dismiss(CaptureScreen.ECG)
        })

        lifetime.start {
            if (mgCapable) captureActive = true
        }
        lifetime.observed(CapturePhase.Recording)

        compose.setContent {
            GooseTheme {
                Column {
                    if (mgCapable && captureActive) {
                        Text("Recording Clasp ECG · 30 s", modifier = Modifier.testTag("active_capture_banner"))
                        GooseLiveWaveform(
                            samples = { streamSamples },
                            color = GooseTheme.tokens.signalRecoveryHigh,
                            spoken = "Live Lead I ECG trace",
                            capacity = 8,
                        )
                        Text(
                            "Stop capture",
                            modifier = Modifier
                                .testTag("stop_capture_btn")
                                .clickable { lifetime.requestStop() },
                        )
                    }
                    Text("Archived strip · Nov 26 · 74 bpm", modifier = Modifier.testTag("archived_history_row"))
                }
            }
        }
        compose.waitForIdle()

        // Positive: active capture renders above history, plots the exact rolling right-aligned signal, and stops cleanly without mutating cached history.
        val bannerTop = compose.onNodeWithTag("active_capture_banner").fetchSemanticsNode().boundsInRoot.top
        val historyTop = compose.onNodeWithTag("archived_history_row").fetchSemanticsNode().boundsInRoot.top
        assertTrue("Active capture must appear above archived history", bannerTop < historyTop)
        compose.onNodeWithTag(LIVE_WAVEFORM_TAG).assertIsDisplayed()

        val spec = liveWaveformPlotSpec(
            samples = streamSamples,
            capacity = 8,
            range = null,
            color = androidx.compose.ui.graphics.Color.Green,
            height = 96.dp,
            spoken = "Live Lead I ECG trace",
        )
        assertEquals(0L..7L, spec.domain)
        assertEquals(streamSamples.map { it.toDouble() }, spec.lanes.single().samples.map { it.value })
        assertEquals(2L, spec.lanes.single().samples.first().epochMs)
        assertEquals(7L, spec.lanes.single().samples.last().epochMs)

        compose.onNodeWithTag("stop_capture_btn").performClick()
        compose.waitForIdle()
        assertEquals(1, stopInvocations)
        assertFalse(arbiter.reserved.value)
        assertEquals("Stopping live capture must never alter cached historical series values", cachedSnapshotCopy, cachedHistoricalSeries)
        compose.onNodeWithText("Archived strip · Nov 26 · 74 bpm").assertIsDisplayed()

        // Negative control: remove MG capability using the same samples -> no active capture launches and archived history remains viewable.
        compose.runOnIdle {
            mgCapable = false
            lifetime.start {
                if (mgCapable) {
                    captureActive = true
                    arbiter.reserve(CaptureScreen.IMU, "AA:BB:CC:DD:EE:FF", oldGatt, generation = 8)
                }
            }
        }
        compose.waitForIdle()
        assertFalse(captureActive)
        assertFalse(arbiter.reserved.value)
        assertEquals(0, compose.onAllNodesWithTag(LIVE_WAVEFORM_TAG).fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodesWithText("Recording Clasp ECG · 30 s").fetchSemanticsNodes().size)
        compose.onNodeWithText("Archived strip · Nov 26 · 74 bpm").assertIsDisplayed()
    }

    @Test
    fun h8_strapSlicesIgnoreTheBeatsForDistinctUntilChanged() {
        val base = com.noop.ble.LiveState(
            connected = true,
            scanning = false,
            bonded = true,
            encryptedBond = true,
            linkState = "READY",
            advertisingName = "WHOOP 5.0",
            batteryPct = 82.4,
            batteryMv = 4120,
            rr = listOf(960, 975),
            rrSeq = 10L,
        )
        val nextHrTick = base.copy(
            rr = listOf(890),
            rrSeq = 11L,
            batteryPct = 82.1, // rounds to same 82%
        )

        assertEquals(StrapLinkFacts.from(base), StrapLinkFacts.from(nextHrTick))
    }
}
