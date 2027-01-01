package com.noop.ui.goose

import com.noop.domain.GooseDayProvenance
import com.noop.domain.GooseLogic
import com.noop.domain.WhoopBridgeImportState


import com.noop.data.DailyMetric
import com.noop.data.ImportSummary
import com.noop.data.WhoopRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies Phase 2A 900-day WHOOP CSV bridge mapping, provenance badge resolution
 * (`whoop_csv_import` vs `goose_mg_live`), and lossless 0–21 Day Strain fidelity using
 * strictly synthetic CSV payloads.
 */
class GooseWhoopBridgeTest {

    @Test
    fun strainScaleHelperMatchesWhoopCsvImporterForwardAndInverse() {
        val samples = listOf(0.0, 4.2, 10.5, 13.8, 18.6, 20.4, 21.0)
        for (raw in samples) {
            val effort = GooseLogic.whoopStrainToStoredEffort(raw)
            val recovered = GooseLogic.effortToWhoopStrain(effort)!!
            assertEquals(raw, recovered, 1e-9)
            assertEquals(String.format(java.util.Locale.US, "%.1f", raw), GooseLogic.formatStrainFromEffort(effort))
        }
    }

    @Test
    fun provenanceDistinguishesWhoopCsvImportFromMgLiveWithImportedPrecedence() {
        assertEquals("whoop_csv_import", GooseDayProvenance.WhoopCsvImport.storageKey)
        assertEquals("WHOOP CSV Import", GooseDayProvenance.WhoopCsvImport.badgeLabel)
        assertEquals("goose_mg_live", GooseDayProvenance.MgLive.storageKey)
        assertEquals("MG Live", GooseDayProvenance.MgLive.badgeLabel)

        // Imported row wins over computed row on the same day (mirrors CoreRead / daysMerged)
        assertEquals(
            GooseDayProvenance.WhoopCsvImport,
            GooseLogic.resolveDayProvenance(hasImportedWhoopRow = true, hasComputedRow = true),
        )
        assertEquals(
            GooseDayProvenance.WhoopCsvImport,
            GooseLogic.resolveDayProvenance(hasImportedWhoopRow = true, hasComputedRow = false),
        )
        assertEquals(
            GooseDayProvenance.MgLive,
            GooseLogic.resolveDayProvenance(hasImportedWhoopRow = false, hasComputedRow = true),
        )
        assertEquals(
            GooseDayProvenance.MgLive,
            GooseLogic.resolveDayProvenance(
                hasImportedWhoopRow = false,
                hasComputedRow = false,
                heroSources = listOf("WHOOP"),
            ),
        )
        assertNull(
            GooseLogic.resolveDayProvenance(hasImportedWhoopRow = false, hasComputedRow = false),
        )

        // DailyMetric namespace mapping
        val importedRow = DailyMetric(deviceId = WhoopRepository.WHOOP_SOURCE, day = "2025-01-11")
        val liveRow = DailyMetric(deviceId = "whoop-mg-1234-noop", day = "2026-11-24")
        val healthConnectRow = DailyMetric(deviceId = WhoopRepository.HEALTH_CONNECT_SOURCE, day = "2026-11-24")
        assertEquals(GooseDayProvenance.WhoopCsvImport, GooseLogic.provenanceForDailyMetric(importedRow))
        assertEquals(GooseDayProvenance.MgLive, GooseLogic.provenanceForDailyMetric(liveRow))
        assertNull(GooseLogic.provenanceForDailyMetric(healthConnectRow))
        assertNull(GooseLogic.provenanceForDailyMetric(null))
    }

    @Test
    fun bridgeStatusAndCountsReflectImportingImportedAndFailureStates() {
        val importing = WhoopBridgeImportState(importing = true)
        assertTrue(GooseLogic.formatBridgeStatus(importing).contains("Importing"))

        val imported900 = WhoopBridgeImportState(
            importing = false,
            storedWhoopDays = 912,
            importedWhoopCsvDays = 900,
            storedWhoopWorkouts = 420,
            earliestDay = "2024-06-01",
            latestDay = "2026-11-20",
        )
        val statusText = GooseLogic.formatBridgeStatus(imported900)
        assertEquals("900 WHOOP CSV days · 420 workouts\n2024-06-01 – 2026-11-20", statusText)

        val liveOnly = WhoopBridgeImportState(
            storedWhoopDays = 14,
            importedWhoopCsvDays = 0,
        )
        assertTrue(GooseLogic.formatBridgeStatus(liveOnly).contains("14 MG Live days"))

        val summary = ImportSummary(
            source = "WHOOP",
            counts = linkedMapOf("dailyMetric" to 900, "sleepSession" to 895, "workout" to 420, "journal" to 1200),
            firstDay = "2024-06-01",
            lastDay = "2026-11-20",
            message = "Imported 3415 WHOOP rows.",
        )
        val formattedCounts = GooseLogic.formatBridgeCounts(summary)
        assertTrue(formattedCounts.contains("900 days"))
        assertTrue(formattedCounts.contains("895 sleeps"))
        assertTrue(formattedCounts.contains("420 workouts"))
        assertTrue(formattedCounts.contains("1200 journal"))
        assertTrue(formattedCounts.contains("2024-06-01 – 2026-11-20"))

        val failure = ImportSummary.failure("WHOOP", "No WHOOP CSVs found.")
        assertEquals("No WHOOP CSVs found.", GooseLogic.formatBridgeCounts(failure))
    }
}
