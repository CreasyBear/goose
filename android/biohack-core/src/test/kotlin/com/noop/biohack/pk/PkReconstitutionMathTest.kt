package com.noop.biohack.pk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PkReconstitutionMathTest {

    @Test
    fun vialReconstitutionComputesExactConcentrationDrawVolumeU100UnitsAndDosesPerVial() {
        // 10 mg vial + 2.0 mL diluent -> 5.0 mg/mL; 2.5 mg target -> 0.50 mL, 50 U-100 units, 4 doses/vial
        val res = PkReconstitutionMath.computeVialReconstitution(
            vialTotalMg = 10.0,
            diluentMl = 2.0,
            targetDoseMg = 2.5,
        )
        assertEquals(5.0, res.concentrationMgPerMl, 1e-9)
        assertEquals(0.50, res.drawMl, 1e-9)
        assertEquals(50.0, res.u100SyringeUnits, 1e-9)
        assertEquals(4.0, res.dosesPerVial, 1e-9)
        assertEquals(4, res.wholeDosesPerVial)
        assertEquals(0.5, res.mgPerTenU100Units, 1e-9)
        assertEquals("5 mg/mL", res.formatConcentration())
        assertEquals("0.5 mL", res.formatDrawMl())
        assertEquals("50 units", res.formatU100Units())
        assertEquals("4 doses / vial", res.formatDosesPerVial())

        // Fractional draw: 5 mg vial + 2.5 mL diluent -> 2.0 mg/mL; 0.25 mg target -> 0.125 mL, 12.5 U-100 units, 20 doses
        val micro = PkReconstitutionMath.computeVialReconstitution(
            vialTotalMg = 5.0,
            diluentMl = 2.5,
            targetDoseMg = 0.25,
        )
        assertEquals(2.0, micro.concentrationMgPerMl, 1e-9)
        assertEquals(0.125, micro.drawMl, 1e-9)
        assertEquals("0.125 mL", micro.formatDrawMl())
        assertEquals(12.5, micro.u100SyringeUnits, 1e-9)
        assertEquals(20.0, micro.dosesPerVial, 1e-9)
        assertEquals(20, micro.wholeDosesPerVial)
    }

    @Test
    fun unitPresetConversionComputesCanonicalMgMcgAndG() {
        // 200 mg capsule x 2 -> 400 mg / 400,000 ug / 0.4 g
        val caps = PkReconstitutionMath.computeUnitPresetTotal(unitStrengthMg = 200.0, count = 2.0)
        assertEquals(400.0, caps.totalMg, 1e-9)
        assertEquals(400_000.0, caps.totalMcg, 1e-6)
        assertEquals(0.4, caps.totalG, 1e-9)
        assertEquals(DoseQuantity(400.0, DoseUnit.MG), caps.toCanonicalQuantity(DoseUnit.MG))
        assertEquals("400 mg", caps.formatCompact(DoseUnit.MG))

        // 0.3 mg melatonin tablet x 1 -> 300 ug
        val mcgTablet = PkReconstitutionMath.computeUnitPresetTotal(unitStrengthMg = 0.3, count = 1.0)
        assertEquals(0.3, mcgTablet.totalMg, 1e-9)
        assertEquals(300.0, mcgTablet.totalMcg, 1e-9)
        assertEquals("300 µg", mcgTablet.formatCompact(DoseUnit.MCG))

        // 500 mg creatine capsule x 10 -> 5 g
        val grams = PkReconstitutionMath.computeUnitPresetTotal(unitStrengthMg = 500.0, count = 10.0)
        assertEquals(5_000.0, grams.totalMg, 1e-9)
        assertEquals(5.0, grams.totalG, 1e-9)
        assertEquals("5 g", grams.formatCompact(DoseUnit.G))

        // Click pen: 0.05 mg/click x 10 clicks -> 0.5 mg
        val pen = PkReconstitutionMath.computeUnitPresetTotal(unitStrengthMg = 0.05, count = 10.0)
        assertEquals(0.5, pen.totalMg, 1e-9)
    }

    @Test
    fun strictValidationRejectsZeroNegativeNaNAndInfiniteInputs() {
        val badValues = listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)
        for (bad in badValues) {
            assertThrowsIae("vialTotalMg=$bad") {
                PkReconstitutionMath.computeVialReconstitution(bad, 2.0, 2.5)
            }
            assertThrowsIae("diluentMl=$bad") {
                PkReconstitutionMath.computeVialReconstitution(10.0, bad, 2.5)
            }
            assertThrowsIae("targetDoseMg=$bad") {
                PkReconstitutionMath.computeVialReconstitution(10.0, 2.0, bad)
            }
            assertThrowsIae("unitStrengthMg=$bad") {
                PkReconstitutionMath.computeUnitPresetTotal(bad, 2.0)
            }
            assertThrowsIae("count=$bad") {
                PkReconstitutionMath.computeUnitPresetTotal(100.0, bad)
            }
            assertNull(PkReconstitutionMath.computeVialReconstitutionOrNull(bad, 2.0, 2.5))
            assertNull(PkReconstitutionMath.computeUnitPresetTotalOrNull(100.0, bad))
        }

        // Non-mass target unit rejected cleanly
        val res = PkReconstitutionMath.computeUnitPresetTotal(100.0, 2.0)
        assertThrowsIae("VOLUME unit") { res.toCanonicalQuantity(DoseUnit.ML) }
        assertThrowsIae("ACTIVITY unit") { res.toCanonicalQuantity(DoseUnit.IU) }
        assertTrue(PkReconstitutionMath.ARITHMETIC_DISCLAIMER.contains("Arithmetic conversion only"))
    }

    private fun assertThrowsIae(label: String, block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException for $label")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
