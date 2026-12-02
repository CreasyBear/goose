package com.noop.vitals

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class Spo2HonestyGuardTest {

    @Test
    fun spo2WindowsAggregatesContiguousRunsWithin2sGapAndRequiresAtLeast5ValidSeconds() {
        val base = 1_760_000_000L
        val samples = listOf(
            // Window 1: 6 valid seconds with <= 2s gaps -> median of [95, 96, 97, 98, 98, 99] = 97.5
            Spo2HonestyGuard.CalibratedSpo2Sample(base + 0, 95.0),
            Spo2HonestyGuard.CalibratedSpo2Sample(base + 1, 97.0),
            Spo2HonestyGuard.CalibratedSpo2Sample(base + 3, 98.0), // 2s gap: allowed
            Spo2HonestyGuard.CalibratedSpo2Sample(base + 4, 96.0),
            Spo2HonestyGuard.CalibratedSpo2Sample(base + 6, 98.0), // 2s gap: allowed
            Spo2HonestyGuard.CalibratedSpo2Sample(base + 7, 99.0),
            // Gap of 5s (> 2s) breaks window
            // Short fragment: only 4 valid seconds -> MUST be dropped (< 5s minimum)
            Spo2HonestyGuard.CalibratedSpo2Sample(base + 12, 92.0),
            Spo2HonestyGuard.CalibratedSpo2Sample(base + 13, 92.0),
            Spo2HonestyGuard.CalibratedSpo2Sample(base + 14, 92.0),
            Spo2HonestyGuard.CalibratedSpo2Sample(base + 15, 92.0),
            // Gap of 4s (> 2s)
            // Window 2: 5 valid seconds -> median of [94, 95, 96, 96, 97] = 96.0
            Spo2HonestyGuard.CalibratedSpo2Sample(base + 20, 94.0),
            Spo2HonestyGuard.CalibratedSpo2Sample(base + 21, 96.0),
            Spo2HonestyGuard.CalibratedSpo2Sample(base + 22, 95.0),
            Spo2HonestyGuard.CalibratedSpo2Sample(base + 24, 97.0), // 2s gap: allowed
            Spo2HonestyGuard.CalibratedSpo2Sample(base + 25, 96.0),
            // Invalid sentinel (0.0) should be ignored
            Spo2HonestyGuard.CalibratedSpo2Sample(base + 26, 0.0),
        )

        val windows = Spo2HonestyGuard.spo2Windows(samples)
        assertEquals(2, windows.size)

        assertEquals(base + 0, windows[0].startEpochSec)
        assertEquals(base + 7, windows[0].endEpochSec)
        assertEquals(6, windows[0].validSeconds)
        assertEquals(97.5, windows[0].medianSpo2Pct, 1e-6)

        assertEquals(base + 20, windows[1].startEpochSec)
        assertEquals(base + 25, windows[1].endEpochSec)
        assertEquals(5, windows[1].validSeconds)
        assertEquals(96.0, windows[1].medianSpo2Pct, 1e-6)

        val night = Spo2HonestyGuard.evaluateNight(samples, spo2ToggleEnabled = true)
        assertEquals(Spo2HonestyGuard.Spo2NightState.VALID_CALIBRATED, night.state)
        assertEquals(Spo2HonestyGuard.Spo2Provenance.CALIBRATED_STRAP_FIRMWARE, night.provenance)
        assertEquals(96.75, night.spo2Pct!!, 1e-6)
        assertEquals(11, night.validSecondCount)
    }

    @Test
    fun distinctNightStatesAbsentZeroValidToggleOffAndImportedCsvOnlyArePreserved() {
        val base = 1_760_000_000L

        // 1. ABSENT: toggle ON, zero records received
        val absent = Spo2HonestyGuard.evaluateNight(
            strapSamples = emptyList(),
            spo2ToggleEnabled = true,
        )
        assertEquals(Spo2HonestyGuard.Spo2NightState.ABSENT, absent.state)
        assertNull(absent.spo2Pct)
        assertNull(absent.provenance)

        // 2. ZERO_VALID: toggle ON, records arrived but all zero / out-of-range / < 5s fragments
        val zeroValid = Spo2HonestyGuard.evaluateNight(
            strapSamples = listOf(
                Spo2HonestyGuard.CalibratedSpo2Sample(base + 0, 0.0),
                Spo2HonestyGuard.CalibratedSpo2Sample(base + 1, null),
                Spo2HonestyGuard.CalibratedSpo2Sample(base + 10, 97.0),
                Spo2HonestyGuard.CalibratedSpo2Sample(base + 11, 97.0),
                Spo2HonestyGuard.CalibratedSpo2Sample(base + 12, 97.0),
            ),
            spo2ToggleEnabled = true,
        )
        assertEquals(Spo2HonestyGuard.Spo2NightState.ZERO_VALID, zeroValid.state)
        assertNull(zeroValid.spo2Pct)
        assertEquals(5, zeroValid.totalInputRecords)
        assertEquals(0, zeroValid.validSecondCount)

        // 3. TOGGLE_OFF: SpO2 collection explicitly disabled
        val toggleOff = Spo2HonestyGuard.evaluateNight(
            strapSamples = emptyList(),
            spo2ToggleEnabled = false,
        )
        assertEquals(Spo2HonestyGuard.Spo2NightState.TOGGLE_OFF, toggleOff.state)
        assertNull(toggleOff.spo2Pct)

        // 4. IMPORTED_CSV_ONLY: no calibrated strap windows, historical WHOOP CSV value present
        val csvOnly = Spo2HonestyGuard.evaluateNight(
            strapSamples = emptyList(),
            spo2ToggleEnabled = true,
            importedCsvSpo2Pct = 97.0,
        )
        assertEquals(Spo2HonestyGuard.Spo2NightState.IMPORTED_CSV_ONLY, csvOnly.state)
        assertEquals(97.0, csvOnly.spo2Pct!!, 1e-6)
        assertEquals(Spo2HonestyGuard.Spo2Provenance.WHOOP_CSV_IMPORT, csvOnly.provenance)
    }

    @Test
    fun hardGuardPreventsUncalibratedRawOpticalRatiosFromFabricatingSpo2Pct() {
        val rawOptical = listOf(
            Spo2HonestyGuard.RawOpticalRatioSample(1_760_000_000L, redAc = 120.0, redDc = 24000.0, irAc = 200.0, irDc = 25000.0),
            Spo2HonestyGuard.RawOpticalRatioSample(1_760_000_001L, redAc = 122.0, redDc = 24000.0, irAc = 201.0, irDc = 25000.0),
        )

        // 1. Isolated research type computes relativeR cleanly, and has NO spo2Pct property or conversion method
        val r0 = rawOptical[0].relativeR
        assertNotNull(r0)
        assertEquals((120.0 / 24000.0) / (200.0 / 25000.0), r0!!, 1e-9)
        val rawMethodNames = Spo2HonestyGuard.RawOpticalRatioSample::class.java.declaredMethods.map { it.name }
        assertTrue(rawMethodNames.none { it.contains("spo2", ignoreCase = true) })
        val summaryMethodNames = Spo2HonestyGuard.RawOpticalResearchSummary::class.java.declaredMethods.map { it.name }
        assertTrue(summaryMethodNames.none { it.contains("spo2", ignoreCase = true) })

        // 2. Attempting to pass UNCALIBRATED_RAW_OPTICAL provenance into CalibratedSpo2Sample is rejected
        try {
            Spo2HonestyGuard.CalibratedSpo2Sample(
                timestampSec = 1_760_000_000L,
                spo2Pct = 98.0,
                provenance = Spo2HonestyGuard.Spo2Provenance.UNCALIBRATED_RAW_OPTICAL,
            )
            fail("Expected Spo2CalibrationViolationException")
        } catch (expected: Spo2HonestyGuard.Spo2CalibrationViolationException) {
            assertTrue(expected.message!!.contains("UNCALIBRATED_RAW_OPTICAL"))
        }

        // 3. Explicit fabrication traps reject both RawOpticalRatioSample and raw relativeR
        org.junit.Assert.assertThrows(Spo2HonestyGuard.Spo2CalibrationViolationException::class.java) {
            Spo2HonestyGuard.attemptFabricateSpo2FromRawOptical(rawOptical[0])
        }
        org.junit.Assert.assertThrows(Spo2HonestyGuard.Spo2CalibrationViolationException::class.java) {
            Spo2HonestyGuard.attemptFabricateSpo2FromRelativeR(r0)
        }

        // 4. Spo2NightResult constructor invariant rejects uncalibrated spo2Pct or non-null spo2Pct on missing states
        try {
            Spo2HonestyGuard.Spo2NightResult(
                state = Spo2HonestyGuard.Spo2NightState.VALID_CALIBRATED,
                spo2Pct = 97.5,
                provenance = Spo2HonestyGuard.Spo2Provenance.UNCALIBRATED_RAW_OPTICAL,
                windows = emptyList(),
                totalInputRecords = 0,
                validSecondCount = 0,
            )
            fail("Expected Spo2CalibrationViolationException")
        } catch (_: Spo2HonestyGuard.Spo2CalibrationViolationException) {
            // expected
        }

        try {
            Spo2HonestyGuard.Spo2NightResult(
                state = Spo2HonestyGuard.Spo2NightState.ABSENT,
                spo2Pct = 98.0,
                provenance = null,
                windows = emptyList(),
                totalInputRecords = 0,
                validSecondCount = 0,
            )
            fail("Expected IllegalArgumentException for non-null spo2Pct on ABSENT night")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        // 5. Passing raw optical samples into evaluateNight keeps spo2Pct strictly null while recording research summary
        val nightWithRawOptical = Spo2HonestyGuard.evaluateNight(
            strapSamples = emptyList(),
            spo2ToggleEnabled = true,
            rawOpticalResearchSamples = rawOptical,
        )
        assertEquals(Spo2HonestyGuard.Spo2NightState.ABSENT, nightWithRawOptical.state)
        assertNull(nightWithRawOptical.spo2Pct)
        assertNotNull(nightWithRawOptical.researchOpticalSummary)
        assertNotNull(nightWithRawOptical.researchOpticalSummary!!.medianRelativeR)
    }

    @Test
    fun toggleOffPrecedenceBeatsValidStrapWindowsAndImportedCsvExposesAgeDays() {
        val base = 1_760_000_000L
        val validSamples = (0 until 8).map { sec ->
            Spo2HonestyGuard.CalibratedSpo2Sample(base + sec, 97.0)
        }

        // Even when strapSamples contain qualifying windows, !spo2ToggleEnabled MUST return TOGGLE_OFF first
        val toggleOff = Spo2HonestyGuard.evaluateNight(
            strapSamples = validSamples,
            spo2ToggleEnabled = false,
            importedCsvSpo2Pct = 98.0,
            importedCsvAgeDays = 3,
        )
        assertEquals(Spo2HonestyGuard.Spo2NightState.TOGGLE_OFF, toggleOff.state)
        assertNull(toggleOff.spo2Pct)
        assertNull(toggleOff.provenance)
        assertTrue(toggleOff.windows.isEmpty())
        assertNull(toggleOff.ageDays)

        // IMPORTED_CSV_ONLY exposes freshness ageDays cleanly
        val csvOnly = Spo2HonestyGuard.evaluateNight(
            strapSamples = emptyList(),
            spo2ToggleEnabled = true,
            importedCsvSpo2Pct = 96.5,
            importedCsvAgeDays = 12,
        )
        assertEquals(Spo2HonestyGuard.Spo2NightState.IMPORTED_CSV_ONLY, csvOnly.state)
        assertEquals(96.5, csvOnly.spo2Pct!!, 1e-6)
        assertEquals(12, csvOnly.ageDays)

        // VALID_CALIBRATED leaves ageDays strictly null
        val calibrated = Spo2HonestyGuard.evaluateNight(
            strapSamples = validSamples,
            spo2ToggleEnabled = true,
            importedCsvSpo2Pct = 96.5,
            importedCsvAgeDays = 12,
        )
        assertEquals(Spo2HonestyGuard.Spo2NightState.VALID_CALIBRATED, calibrated.state)
        assertNull(calibrated.ageDays)
    }
}
