package com.noop.ui.designsystem

import com.noop.ProcessWriterAdmission
import com.noop.corebridge.DataAndRecoveryAdapter
import com.noop.corebridge.RecoveryKind
import com.noop.corebridge.RecoverySnapshot
import com.noop.corebridge.SetupAction
import com.noop.corebridge.SetupAdapter
import com.noop.corebridge.SetupDecision
import com.noop.corebridge.SetupQuery
import com.noop.corebridge.admits
import com.noop.domain.logicalDay
import com.noop.ui.designsystem.components.GooseDialClock
import com.noop.ui.designsystem.instruments.BEAT_LOOM_GAP_THRESHOLD_MIN
import com.noop.ui.designsystem.instruments.BeatLoomSample
import com.noop.ui.designsystem.instruments.CausalPlotSpec
import com.noop.ui.designsystem.instruments.Core21InstrumentRegistry
import com.noop.ui.designsystem.instruments.PhosphorCurveSpec
import com.noop.ui.designsystem.instruments.applyMeasuredMask
import com.noop.ui.designsystem.instruments.breakBeatLoomSegments
import com.noop.ui.designsystem.instruments.computeBeatLoomGaps
import com.noop.ui.designsystem.instruments.suppressZeroGhostBaseline
import com.noop.ui.designsystem.instruments.unmeasuredMaskSpans
import com.noop.ui.device.EntrySession
import java.time.ZoneOffset
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM contract tests for the Core-21 v0.3 instruments:
 * - Hard `<14/14` calibration suppression on [CausalPlotSpec]
 * - Zero-gap bridging on `GooseTrendsCanvas` (`measuredMask`) and `GooseBeatLoomPlot` (`>2.5s`)
 * - Zero-level ghost baseline suppression on `GoosePhosphorRiver`
 * - Polar clock angle mapping on [GooseDialClock]
 * - Mounted renderer registry and the logical-day boundary
 */
class Core21InstrumentsContractTest {
    @Test
    fun onlyExplicitCurrentConsentCanFinishSetup() {
        val initial = SetupQuery(5, "2", consentAccepted = false, completed = false, checked = false)
        val opened = SetupAdapter.setup(initial)
        assertTrue(opened.requiresSetup)
        assertEquals(SetupDecision.Proceed, opened.decision(SetupAction.Sample, 5, "2"))
        assertEquals(SetupDecision.NeedsConsent, opened.decision(SetupAction.Skip, 5, "2"))
        assertEquals(SetupDecision.RecordConsent, opened.decision(SetupAction.AcceptTerms, 5, "2"))
        assertEquals(SetupDecision.Refused, opened.decision(SetupAction.AcceptTerms, 5, "3"))
        val checked = SetupAdapter.setup(initial.copy(checked = true))
        assertEquals(SetupDecision.RecordConsent, checked.decision(SetupAction.LiveSource, 5, "2"))
        assertEquals(SetupDecision.Refused, checked.decision(SetupAction.Complete, 5, "2"))
        val accepted = initial.copy(checked = true, consentAccepted = true)
        assertEquals(SetupDecision.Proceed, SetupAdapter.setup(accepted).decision(SetupAction.Complete, 5, "2"))
        assertEquals(SetupDecision.Refused, SetupAdapter.setup(accepted).decision(SetupAction.Skip, 6, "2"))
        assertFalse(SetupAdapter.setup(accepted.copy(completed = true)).requiresSetup)
        for (kind in RecoveryKind.entries) {
            val held = SetupAdapter.setup(accepted.copy(recovery = RecoverySnapshot(5, kind)))
            assertEquals(SetupDecision.Refused, held.decision(SetupAction.LiveSource, 5, "2"))
        }
    }

    @Test
    fun replacingTheStoreOrDismissingThePageRevokesTheOriginalSession() {
        val admission = ProcessWriterAdmission()
        val original = EntrySession(admission)
        assertTrue(original.current())
        admission.publishStoreGeneration(original.generation + 1)
        assertFalse(original.current())
        val shown = EntrySession(admission)
        assertTrue(shown.current())
        shown.detach()
        assertFalse(shown.current())
    }

    @Test
    fun recoveryOffersExpireOnChangeOfKindGenerationOrBusyState() {
        for (kind in listOf(RecoveryKind.Locked, RecoveryKind.Crash, RecoveryKind.SafeMode, RecoveryKind.Restart)) {
            val snapshot = RecoverySnapshot(11, kind)
            val shown = DataAndRecoveryAdapter.recoveryState(snapshot)
            assertTrue(shown.admits(snapshot))
            assertFalse(shown.admits(null))
            assertFalse(shown.admits(snapshot.copy(generation = 12)))
            assertFalse(shown.admits(snapshot.copy(busy = true)))
            assertFalse(DataAndRecoveryAdapter.recoveryState(snapshot.copy(busy = true)).admits(snapshot))
            for (next in RecoveryKind.entries.filter { it != kind }) assertFalse(shown.admits(snapshot.copy(kind = next)))
        }
        for (kind in listOf(RecoveryKind.JournalHold, RecoveryKind.RestoreHold, RecoveryKind.Update)) {
            val snapshot = RecoverySnapshot(11, kind)
            assertFalse(DataAndRecoveryAdapter.recoveryState(snapshot).admits(snapshot))
        }
    }


    @Test
    fun registryListsFourteenPrimitivesAndSixMountedInstruments() {
        assertEquals(14, Core21InstrumentRegistry.core14.size)
        assertEquals(6, Core21InstrumentRegistry.instruments.size)
        assertFalse("GooseSpacetimeDial" in Core21InstrumentRegistry.instruments)
        assertEquals(20, Core21InstrumentRegistry.all.distinct().size)
    }

    @Test
    fun causalPlotSuppressesStatisticsBelowFourteenNights() {
        val base = CausalPlotSpec(
            id = "melatonin",
            spoken = "Melatonin ER",
            title = "Melatonin ER",
            calibrated = false,
            currentN = 8,
            requiredN = 14,
            withCount = 8,
            withoutCount = 80,
            gapCount = 2,
        )
        assertTrue(base.isSuppressed)
        assertTrue(base.copy(calibrated = true, currentN = 13).isSuppressed)
        assertTrue(base.copy(calibrated = false, currentN = 14).isSuppressed)
        assertFalse(base.copy(calibrated = true, currentN = 14).isSuppressed)
        assertFalse(base.copy(calibrated = true, currentN = 68).isSuppressed)
    }

    @Test
    fun trendsMeasuredMaskNeverBridgesUnmeasuredDays() {
        val values = listOf(55f, 58f, 60f, 62f, 61f, 59f)
        val mask = listOf(true, true, false, false, true, false)
        val masked = applyMeasuredMask(values, mask)
        assertEquals(55f, masked[0])
        assertEquals(58f, masked[1])
        assertNull(masked[2])
        assertNull(masked[3])
        assertEquals(61f, masked[4])
        assertNull(masked[5])
        assertEquals(listOf(2..3, 5..5), unmeasuredMaskSpans(mask))
    }

    @Test
    fun beatLoomBreaksGapsOverTwoPointFiveSecondsAndIgnoresMicroJitter() {
        val samples = listOf(
            BeatLoomSample(minute = 0f, rrMs = 950f),
            BeatLoomSample(minute = 0.02f, rrMs = 960f), // 1.2s — continuous
            BeatLoomSample(minute = 0.04f, rrMs = 970f, isGapAfter = true),
            BeatLoomSample(minute = 0.50f, rrMs = 1020f), // 27.6s gap — must break
            BeatLoomSample(minute = 0.52f, rrMs = 1010f),
        )
        val microOnly = listOf(0.01f..(0.01f + BEAT_LOOM_GAP_THRESHOLD_MIN * 0.5f))
        val gaps = computeBeatLoomGaps(samples, microOnly)
        assertEquals(1, gaps.size)
        assertEquals(0.04f, gaps.single().start, 1e-4f)
        assertEquals(0.50f, gaps.single().endInclusive, 1e-4f)

        val segments = breakBeatLoomSegments(samples, gaps)
        assertEquals(2, segments.size)
        assertEquals(3, segments[0].size)
        assertEquals(2, segments[1].size)
    }

    @Test
    fun phosphorRiverBreaksZeroGhostBaselinesUnlessSteadyBackground() {
        val acute = PhosphorCurveSpec(
            id = "caffeine",
            label = "Caffeine",
            readout = "42.2 mg",
            color = GooseDarkTokens.sigCaffeine,
            samples = listOf(0f to 0f, 1f to 0f, 3f to 50f, 12f to 10f, 20f to 0f),
            isSteadyBackground = false,
        )
        val cleaned = suppressZeroGhostBaseline(acute)
        assertNull(cleaned[0].second)
        assertNull(cleaned[1].second)
        assertEquals(50f, cleaned[2].second)
        assertEquals(10f, cleaned[3].second)
        assertNull(cleaned[4].second)

        val steady = acute.copy(id = "sema", isSteadyBackground = true)
        assertEquals(steady.samples, suppressZeroGhostBaseline(steady))
    }

    @Test
    fun timelineChangesDayAtFourAndKeepsTheEarlyHoursTogether() {
        val before = ZonedDateTime.parse("2026-12-20T02:30:00+08:00[Australia/Perth]")
        val previous = before.toLocalDate().minusDays(1)
        assertEquals(previous, logicalDay(before, rolloverHour = 4))
        assertEquals(previous, logicalDay(before.plusMinutes(90).minusSeconds(1), rolloverHour = 4))
        assertEquals(before.toLocalDate(), logicalDay(before.plusMinutes(90), rolloverHour = 4))
    }

    @Test
    fun dialClockMapsCardinalsAndLogicalDaySweep() {
        // Clockwise from the top, starting at noon.
        assertEquals(0.0, GooseDialClock.angle(minutes = 12 * 60.0), 1e-4)
        assertEquals(90.0, GooseDialClock.angle(minutes = 18 * 60.0), 1e-4)
        assertEquals(180.0, GooseDialClock.angle(minutes = 0.0), 1e-4)
        assertEquals(270.0, GooseDialClock.angle(minutes = 6 * 60.0), 1e-4)

        // 04:00 to 02:30 the following day, in UTC seconds.
        val arc = GooseDialClock.arcs(4 * 3_600L, 26 * 3_600L + 30 * 60, ZoneOffset.UTC).single()
        assertEquals(240.0, arc.start, 1e-4)
        assertEquals(337.5, arc.sweep, 1e-4)
    }
}
