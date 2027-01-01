package com.noop.biohack.pk

import com.noop.biohack.DoseEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Pure-JVM verification of `:biohack-core` PK domain models, `USER_OVERRIDE` provenance rules,
 * epistemic copy guard (`PK-F09`), non-finite parameter validation, and capture-offset timezone attribution.
 *
 * Solver, superposition, ribbon, multi-compound, and biometric overlay assertions live in
 * `NoopCoreTests/CorePkTests.swift` and `:app` `CorePkTest.kt`.
 */
class PkPropertyAndLedgerTest {

    @Test
    fun personalUserOverrideHalfLifeTagsProvenanceAndRejectsNonKineticCompounds() {
        val personalCaffeine = ClinicalCatalog.CAFFEINE.withUserOverrideHalfLife(8.0)
        assertEquals(8.0, personalCaffeine.halfLifeHours!!, 1e-9)
        assertEquals(PkProvenanceTier.USER_OVERRIDE, personalCaffeine.provenance.sourceTier)
        assertTrue(personalCaffeine.isUserOverride)

        // Refuses half-life override on non-kinetic or ethanol compounds
        assertThrows(IllegalArgumentException::class.java) {
            ClinicalCatalog.VITAMIN_D3.withUserOverrideHalfLife(10.0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ClinicalCatalog.ETHANOL.withUserOverrideHalfLife(2.0)
        }
    }

    @Test
    fun pkF09_catalogHasAll20CitedCompoundsAndZeroProhibitedEpistemicClaims() {
        assertEquals(20, ClinicalCatalog.ALL.size)
        assertEquals(20, ClinicalCatalog.ALL.map { it.id }.toSet().size)

        // Verify category counts (3 Nutrition/Timing + 4 GLP-1 + 13 Supplements/Nootropics)
        assertEquals(3, ClinicalCatalog.byCategory(PkCompoundCategory.NUTRITION_TIMING).size)
        assertEquals(4, ClinicalCatalog.byCategory(PkCompoundCategory.GLP1_INCRETIN).size)
        assertEquals(13, ClinicalCatalog.byCategory(PkCompoundCategory.SUPPLEMENT_NOOTROPIC).size)

        // Verify legacy IDs & aliases resolve cleanly
        assertEquals("creatine_monohydrate", ClinicalCatalog.findByIdOrAlias("creatine")?.id)
        assertEquals("melatonin_ir", ClinicalCatalog.findByIdOrAlias("melatonin")?.id)
        assertEquals("magnesium_l_threonate", ClinicalCatalog.findByIdOrAlias("magnesium_l_threonate")?.id)
        assertEquals("omega_3", ClinicalCatalog.findByIdOrAlias("omega_3")?.id)
        assertEquals("nicotine_buccal", ClinicalCatalog.findByIdOrAlias("nicotine")?.id)
        assertEquals("vitamin_d3", ClinicalCatalog.findByIdOrAlias("vitamin_d")?.id)

        // Prohibited patterns: fabricated CYP fold multipliers, sobriety guarantees, prescriptive dosing
        val forbiddenPatterns = listOf(
            Regex("""\b0\.\d+\s*x\b""", RegexOption.IGNORE_CASE),
            Regex("""\b1\.[89]\d*\s*x\b""", RegexOption.IGNORE_CASE),
            Regex("""safe to drive""", RegexOption.IGNORE_CASE),
            Regex("""sober by""", RegexOption.IGNORE_CASE),
            Regex("""\btake \d+\s*(mg|mcg|g|iu)\b""", RegexOption.IGNORE_CASE),
            Regex("""increase your dose""", RegexOption.IGNORE_CASE),
            Regex("""stop taking""", RegexOption.IGNORE_CASE),
            Regex("""receptor occupancy""", RegexOption.IGNORE_CASE),
        )

        val allTexts = ClinicalCatalog.ALL.flatMap { spec ->
            assertTrue("${spec.id} must have primary citation", spec.provenance.citation.isNotBlank())
            assertTrue("${spec.id} must have qualitative notes", spec.qualitativeNotes.isNotBlank())
            listOf(spec.name, spec.qualitativeNotes, spec.provenance.citation)
        } + listOf(PkEthanolModel.EPISTEMIC_DISCLAIMER, "Projected if adherent")

        for (text in allTexts) {
            for (pattern in forbiddenPatterns) {
                assertFalse(
                    "Epistemic guard violation ($pattern) in: $text",
                    pattern.containsMatchIn(text),
                )
            }
        }
    }

    @Test
    fun l3d_nonFiniteModelParametersAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            KineticModel.SaturableEthanol(zeroOrderBetaGdLPerHour = Double.POSITIVE_INFINITY)
        }
        assertThrows(IllegalArgumentException::class.java) {
            TitrationStep(0, DoseQuantity(1.0, DoseUnit.MG), intervalHours = Double.NaN, durationDays = 7)
        }
    }

    @Test
    fun westwardTimezoneShiftPreservesCaptureOffsetOnDoseEventAndDoseInput() {
        val utc = ZoneOffset.UTC
        val deviceWestwardMinus8 = ZoneOffset.ofHours(-8)
        val d1 = LocalDate.of(2026, 10, 10)
        val ev1 = DoseEvent(
            id = "tz_w1",
            compoundId = ClinicalCatalog.SEMAGLUTIDE_SC.id,
            compoundName = ClinicalCatalog.SEMAGLUTIDE_SC.name,
            doseMg = 0.25,
            takenAtEpochSec = d1.atTime(6, 0).toEpochSecond(utc),
            halfLifeHours = 165.0,
            doseAmount = 0.25,
            doseUnit = DoseUnit.MG,
            utcOffsetSeconds = 0,
        )
        assertEquals(utc, ev1.captureZoneOr(deviceWestwardMinus8))
        val input1 = ev1.toPkDoseInput()
        assertEquals(0, input1.utcOffsetSeconds)
        assertEquals(utc, input1.captureZoneOr(deviceWestwardMinus8))
    }
}
