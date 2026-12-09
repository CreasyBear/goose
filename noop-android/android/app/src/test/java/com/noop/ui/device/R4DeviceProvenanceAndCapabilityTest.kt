package com.noop.ui.device

import com.noop.mgcore.CapabilityRow
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.glossary.GooseSourceLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

class R4DeviceProvenanceAndCapabilityTest {

    @Test
    fun strapHubCapabilityRowsUsePlainLanguageWhileDiagnosticsKeepEngineeringTerms() {
        val raw = listOf(
            CapabilityRow("0  Passive Recon", "No read-back", canStart = true, canReturn = true),
            CapabilityRow("1  Clasp ECG", "R17 · 100 Hz", canStart = false, canReturn = true),
            CapabilityRow("2  IMU Sessions", "6 axes · 100 Hz", canStart = true, canReturn = false),
        )
        val hubRow0Idle = presentMgCapabilityRow(0, raw[0], status = null, reconState = ReconSnapshotState.NONE, needsStopReturn = false, engineeringLabels = false)
        assertEquals("1. Live heart rate & wear", hubRow0Idle.title)
        assertEquals("No reading yet", hubRow0Idle.verdict)

        val hubRow0Verified = presentMgCapabilityRow(0, raw[0], status = null, reconState = ReconSnapshotState.VERIFIED, needsStopReturn = false, engineeringLabels = false)
        assertEquals("Verified", hubRow0Verified.verdict)

        val hubRow1 = presentMgCapabilityRow(1, raw[1], status = null, reconState = ReconSnapshotState.NONE, needsStopReturn = false, engineeringLabels = false)
        assertEquals("2. Clasp ECG", hubRow1.title)
        assertEquals("Filtered ECG · 100 Hz", hubRow1.verdict)

        val engRow0 = presentMgCapabilityRow(0, raw[0], status = null, reconState = ReconSnapshotState.NONE, needsStopReturn = false, engineeringLabels = true)
        val engRow1 = presentMgCapabilityRow(1, raw[1], status = null, reconState = ReconSnapshotState.NONE, needsStopReturn = false, engineeringLabels = true)
        assertEquals("1. Passive Recon", engRow0.title)
        assertEquals("No read-back", engRow0.verdict)
        assertEquals("2. Clasp ECG", engRow1.title)
        assertEquals("R17 · 100 Hz", engRow1.verdict)
    }

    @Test
    fun importedAndLocalHistoryProvenanceFormatsHonestSyncStatus() {
        val formats12h = GooseDateFormats(is24Hour = false, locale = Locale.US)
        val nightEnd = Instant.parse("2026-12-07T07:15:00Z").epochSecond
        val imported = LocalBiometricHistoryProvenance(
            hasLocalHistory = true,
            isImported = true,
            latestDay = LocalDate.of(2026, 12, 7),
            latestNightEndSec = nightEnd,
        )
        val fallbackLabel = imported.formatFallbackTimeLabel(formats12h, ZoneOffset.UTC)
        assertEquals("Dec 7 · 7:15\u00A0AM", fallbackLabel)
        assertEquals(
            "Imported · Dec 7 · 7:15\u00A0AM",
            GooseSourceLabel.formatSyncOrImportStatus(
                lastSyncEpochSec = null,
                nowEpochSec = nightEnd + 3600L,
                isImported = imported.isImported,
                fallbackTimeLabel = fallbackLabel,
            ),
        )
        assertEquals(
            "Offline · imported",
            GooseSourceLabel.formatTopBarOfflineBadge(
                lastSyncEpochSec = null,
                nowEpochSec = nightEnd + 3600L,
                provenanceNote = "Offline · imported",
            ),
        )
    }

    @Test
    fun aboutNoticeOmitsIosOnlyDependenciesFromMitComponents() {
        val mitSection = GooseLegalNoticesCatalog.sections.first { it.category == "MIT License Components" }
        assertFalse(mitSection.body.contains("GRDB.swift"))
        assertFalse(mitSection.body.contains("ZIPFoundation"))
        assertFalse(mitSection.body.contains("MarkdownUI"))
        assertTrue(mitSection.body.contains("OpenStrap"))
        assertTrue(mitSection.body.contains("llama.cpp"))
    }
}
