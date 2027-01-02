package com.noop.biohack.pk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM verification of `V12` unit-family type safety (`PK-F07`) and non-kinetic catalog
 * `halfLifeHours == null` refusal (`PK-F08`) in `:biohack-core`.
 *
 * Numerical solver and curve reference vectors (`V01`–`V12`) live in `NoopCoreTests/CorePkTests.swift`
 * and `:app` `CorePkTest.kt`.
 */
class PkReferenceVectorsTest {

    @Test
    fun v12_unitFamilyTypeSafetyAndNonKineticCatalogContract() {
        // PK-F07: Intra-family mass exact conversion & addition
        val sum = DoseQuantity(500.0, DoseUnit.MCG) + DoseQuantity(0.5, DoseUnit.MG)
        assertEquals(DoseUnit.MCG, sum.unit)
        assertEquals(1000.0, sum.amount, 1e-12)
        assertEquals(1.0, sum.toCanonical(), 1e-12)
        assertEquals(5000.0, DoseQuantity(5.0, DoseUnit.G).toCanonical(), 1e-12)
        assertEquals(0.0005, DoseQuantity(500.0, DoseUnit.MCG).convertTo(DoseUnit.G).amount, 1e-12)

        // PK-F07: Cross-family arithmetic structurally rejected
        val iuErr = assertThrows(IllegalArgumentException::class.java) {
            DoseQuantity(200.0, DoseUnit.MG) + DoseQuantity(4000.0, DoseUnit.IU)
        }
        assertTrue(iuErr.message!!.contains("Illegal cross-family dose sum"))

        assertThrows(IllegalArgumentException::class.java) {
            DoseQuantity(100.0, DoseUnit.MG) + DoseQuantity(250.0, DoseUnit.ML)
        }

        // PK-F08: Tissue-stored, homeostatic, and saturation compounds refuse plasma half-life
        val nonKineticSpecs = listOf(
            ClinicalCatalog.VITAMIN_D3,
            ClinicalCatalog.OMEGA_3,
            ClinicalCatalog.ELECTROLYTES_SODIUM,
            ClinicalCatalog.MAGNESIUM_GLYCINATE,
            ClinicalCatalog.MAGNESIUM_L_THREONATE,
            ClinicalCatalog.CREATINE_MONOHYDRATE,
            ClinicalCatalog.ETHANOL,
        )
        for (spec in nonKineticSpecs) {
            assertNull("${spec.id} must have halfLifeHours == null", spec.halfLifeHours)
        }
    }
}
