package com.noop.ui.recovery

import com.noop.analytics.ChargeEvidence
import com.noop.analytics.ChargeProvenance
import com.noop.analytics.ChargeReason
import com.noop.analytics.ChargeReasonDetail
import com.noop.analytics.ChargeRecalSnapshot
import com.noop.analytics.ChargeTermBaselineProvenance
import com.noop.analytics.ChargeTermProvenance
import com.noop.analytics.ChargeTermSensitivity
import com.noop.analytics.LowConfidenceCauses
import com.noop.analytics.TermQuality
import com.noop.core.CoreRead
import com.noop.prefs.TemperatureUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class R3RecoveryZeroDebtTest {

    private fun baseProv(
        state: String = "stored",
        modelVersion: String? = "recovery-v1",
        reason: ChargeReason = ChargeReason.SCORED,
        reasonDetail: ChargeReasonDetail? = null,
        confidence: String = "solid",
        lowCausesMask: Int = 0,
        evidence: ChargeEvidence = ChargeEvidence.EMPTY,
        terms: List<ChargeTermProvenance> = emptyList(),
        anchorDay: String? = null,
        recalSnapshot: ChargeRecalSnapshot? = null,
    ) = ChargeProvenance(
        day = "2026-12-01",
        state = state,
        modelVersion = modelVersion,
        modelOrdinal = 1,
        constantsFingerprint = null,
        scoreRaw = if (reason == ChargeReason.SCORED) 75.0 else null,
        preCapRaw = null,
        displayInt = if (reason == ChargeReason.SCORED) 75 else null,
        band = "high",
        reason = reason.wire,
        reasonCode = reason.storageCode,
        reasonDetail = reasonDetail,
        confidence = confidence,
        confidenceCode = 0,
        lowCausesMask = lowCausesMask,
        lowCauses = emptyList(),
        flagsMask = 0,
        flags = emptyList(),
        compositeZ = null,
        anchorDay = anchorDay,
        hrvEpochDay = null,
        recoveryEpochDay = null,
        evidence = evidence,
        terms = terms,
        challengers = null,
        recalSnapshot = recalSnapshot,
    )

    @Test
    fun versionTagAndShortDatesAreSentenceCase() {
        assertEquals("Recovery-v1", GooseChargeProvenanceText.versionTag(baseProv(state = "stored", modelVersion = "recovery-v1")))
        assertEquals("Legacy", GooseChargeProvenanceText.versionTag(baseProv(state = "legacy")))
        assertEquals("Imported", GooseChargeProvenanceText.versionTag(baseProv(state = "imported")))
        assertNull(GooseChargeProvenanceText.versionTag(baseProv(state = "none")))
        assertEquals("12 Nov", GooseChargeProvenanceText.formatShortDate("2026-11-12"))
        assertEquals("", recoveryScoreSourceLine(baseProv(state = "imported", confidence = "none")))
        assertEquals("solid confidence", recoveryScoreSourceLine(baseProv(state = "imported", confidence = "solid")))
    }

    @Test
    fun recoveryAlwaysCarriesOneCleanSourceFooter() {
        assertEquals("Imported", recoverySourceFooter(baseProv(state = "imported", confidence = "none"), null))
        assertEquals("Imported · solid confidence", recoverySourceFooter(baseProv(state = "imported", confidence = "solid"), null))
        val importedDay = CoreRead.Day(
            day = "2026-12-01", charge = 75.0, effort = null, rest = null, sleepMinutes = null, deepMinutes = null,
            remMinutes = null, lightMinutes = null, efficiency = null, restingHr = null, hrv = null, respRate = null,
            spo2 = null, skinTempDev = null, steps = null, heroSource = listOf("whoop"),
        )
        // F4: no score provenance on an imported day still names the source, never an empty band.
        assertEquals("Imported", recoverySourceFooter(null, importedDay))
        assertNull(recoverySourceFooter(null, importedDay.copy(heroSource = emptyList())))
        val footer = recoverySourceFooter(baseProv(state = "imported", confidence = "none"), importedDay)!!
        assertFalse(footer.contains("none confidence"))
        assertEquals(1, Regex("Imported").findAll(footer).count())
    }

    @Test
    fun lowConfidenceCausesAndMissingChargeRowsAreSentenceCase() {
        val singleCauses = listOf(
            LowConfidenceCauses.HRV_OVERCOUNT_DIAGNOSTIC to "HRV over-count",
            LowConfidenceCauses.RESP_ESTIMATED to "Resp estimated",
            LowConfidenceCauses.BASELINE_STALE to "Baseline stale",
            LowConfidenceCauses.IMPORT_SEEDED to "Import-seeded",
        )
        for ((mask, expected) in singleCauses) {
            val lines = GooseChargeProvenanceText.lowConfidenceCauseLines(baseProv(confidence = "low", lowCausesMask = mask))
            assertEquals(listOf(expected), lines)
        }

        val allMask = LowConfidenceCauses.HRV_WINDOWS_BELOW_FLOOR or
            LowConfidenceCauses.STAGING_COVERAGE_BELOW_FLOOR or
            LowConfidenceCauses.CORRECTED_BEATS_ABOVE_CAP or
            LowConfidenceCauses.BASELINE_STALE
        val capped = GooseChargeProvenanceText.lowConfidenceCauseLines(
            baseProv(
                confidence = "low",
                lowCausesMask = allMask,
                evidence = ChargeEvidence(hrvWindowsValid = 2, stagingCoverage = 0.55, correctedBeatFrac = 0.21),
            ),
        )
        assertEquals(listOf("HRV windows 2 / 5", "Staging 55% / 80%", "Corrected beats 21% / 15% +1"), capped)

        assertEquals("Sleep" to "Not detected", GooseChargeProvenanceText.missingChargeRow(baseProv(reason = ChargeReason.NO_SLEEP)))
        assertEquals("Strap" to "Off wrist", GooseChargeProvenanceText.missingChargeRow(baseProv(reason = ChargeReason.OFF_WRIST)))
        assertEquals("Sleep" to "Syncing", GooseChargeProvenanceText.missingChargeRow(baseProv(reason = ChargeReason.SLEEP_UNSETTLED)))
        assertEquals("HRV" to "No value", GooseChargeProvenanceText.missingChargeRow(baseProv(reason = ChargeReason.HRV_MISSING)))
        assertEquals("HRV" to "Refused · over-count", GooseChargeProvenanceText.missingChargeRow(baseProv(reason = ChargeReason.HRV_REFUSED_OVERCOUNT)))
        assertEquals("HRV baseline" to "Stale", GooseChargeProvenanceText.missingChargeRow(baseProv(reason = ChargeReason.LOW_CONFIDENCE, lowCausesMask = LowConfidenceCauses.BASELINE_STALE)))
        assertEquals("Coverage" to "Low confidence", GooseChargeProvenanceText.missingChargeRow(baseProv(reason = ChargeReason.LOW_CONFIDENCE)))
        assertEquals("Resting HR" to "No value", GooseChargeProvenanceText.missingChargeRow(baseProv(reason = ChargeReason.RHR_MISSING)))
        assertEquals(
            "HRV baseline" to "2 / 4 nights",
            GooseChargeProvenanceText.missingChargeRow(baseProv(reason = ChargeReason.HRV_BASELINE_CALIBRATING, reasonDetail = ChargeReasonDetail(2, 4))),
        )
        assertEquals(
            "HRV baseline" to "1 / 4 nights · reset 20 Nov",
            GooseChargeProvenanceText.missingChargeRow(baseProv(reason = ChargeReason.HRV_BASELINE_RECALIBRATING, reasonDetail = ChargeReasonDetail(1, 4, "2026-11-20"))),
        )
        assertEquals("Score" to "Not computed", GooseChargeProvenanceText.missingChargeRow(baseProv(reason = ChargeReason.REFUSED_OTHER)))
    }

    @Test
    fun baselinesPanelAndTelemetryLabelsCarryZeroAllCapsJargon() {
        val hrvTerm = ChargeTermProvenance(
            id = "hrv",
            unit = "ms",
            quality = TermQuality.MEASURED.wire,
            qualityCode = 0,
            value = 64.0,
            baseline = ChargeTermBaselineProvenance(
                meanFold = 4.1,
                meanDisplay = 62.0,
                spread = 0.1,
                sigmaFold = 0.1,
                sigmaDisplayPlus = 7.0,
                domain = "ln",
                nightsUsed = 28,
                ageDays = 0,
                status = "trusted",
            ),
            rawZ = 0.42,
            saturatedZ = 0.42,
            nominalWeight = 0.4,
            effectiveWeight = 0.4,
            sensitivity = ChargeTermSensitivity(plus1Sigma = 4.5, minus1Sigma = -4.5),
        )
        val drawer = GooseChargeProvenanceText.driverTelemetryLines(hrvTerm, TemperatureUnit.CELSIUS)
        assertEquals("Baseline  62 ± 7 ms   28 nights · trusted", drawer.baselineLine)
        assertEquals("Z  +0.42   Weight  0.40", drawer.zWeightLine)
        assertEquals("Input  Measured", drawer.inputLine)

        assertEquals("Personal baselines", GooseChargeProvenanceText.baselinesPanelTrailing(baseProv()))
        assertEquals("Anchor 23 Nov", GooseChargeProvenanceText.baselinesPanelTrailing(baseProv(anchorDay = "2026-11-23")))
        assertEquals(
            "Since reset 12 Nov",
            GooseChargeProvenanceText.baselinesPanelTrailing(
                baseProv(recalSnapshot = ChargeRecalSnapshot("2026-11-12", null, null, null, null)),
            ),
        )

        val rows = GooseChargeProvenanceText.baselinesPanelRows(baseProv(terms = listOf(hrvTerm)), TemperatureUnit.CELSIUS)
        assertEquals(1, rows.size)
        assertEquals("28 · trusted", rows[0].statusText)

        assertEquals("Measured", GooseChargeProvenanceText.inputQualityLabel(TermQuality.MEASURED.wire))
        assertEquals("Estimated · R-R", GooseChargeProvenanceText.inputQualityLabel(TermQuality.ESTIMATED_RR.wire))
        assertEquals("Estimated · stages", GooseChargeProvenanceText.inputQualityLabel(TermQuality.ESTIMATED_STAGES.wire))
        assertEquals("No baseline", GooseChargeProvenanceText.inputQualityLabel(TermQuality.NO_BASELINE.wire))
        assertEquals("Refused", GooseChargeProvenanceText.inputQualityLabel(TermQuality.REFUSED.wire))
        assertEquals("Absent", GooseChargeProvenanceText.inputQualityLabel(TermQuality.ABSENT.wire))

        val combined = listOfNotNull(drawer.baselineLine, drawer.zWeightLine, drawer.inputLine, rows[0].statusText).joinToString(" ")
        assertFalse(combined.contains("NIGHTS · TRUSTED"))
        assertFalse(combined.contains("INPUT  MEASURED"))
    }
}
