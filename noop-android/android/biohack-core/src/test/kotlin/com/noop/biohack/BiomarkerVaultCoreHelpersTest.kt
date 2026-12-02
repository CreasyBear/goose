package com.noop.biohack

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BiomarkerVaultCoreHelpersTest {

    @Test
    fun canonicalUnitTokenNormalizesMicroSignAndCasingWithoutCrossUnitConversion() {
        assertEquals("mg/dl", BiomarkerVault.canonicalUnitToken("  MG/dL "))
        assertEquals("ug/dl", BiomarkerVault.canonicalUnitToken("µg/dL"))
        assertEquals("ug/dl", BiomarkerVault.canonicalUnitToken("μg/dL"))
        assertEquals("ug/dl", BiomarkerVault.canonicalUnitToken("ug/dL"))
        assertEquals("", BiomarkerVault.canonicalUnitToken("   "))

        assertTrue(BiomarkerVault.areUnitsCompatible("µg/dL", "ug/dL"))
        assertTrue(BiomarkerVault.areUnitsCompatible("MG/DL", "mg/dL"))
        assertFalse(BiomarkerVault.areUnitsCompatible("mg/dL", "mmol/L"))
        assertFalse(BiomarkerVault.areUnitsCompatible("ng/mL", "nmol/L"))
        assertFalse(BiomarkerVault.areUnitsCompatible("%", "mmol/mol"))
        assertFalse(BiomarkerVault.areUnitsCompatible("", "mg/dL"))
    }

    @Test
    fun canonicalMarkerKeyMapsCrpCustomPrefixesAndPercentTokensConsistently() {
        assertEquals("hs_crp", BiomarkerVault.canonicalMarkerKey("crp"))
        assertEquals("hs_crp", BiomarkerVault.canonicalMarkerKey("hs-CRP"))
        assertEquals("apob", BiomarkerVault.canonicalMarkerKey("custom_apob"))
        assertEquals("free_t", BiomarkerVault.canonicalMarkerKey("custom_free_testosterone"))
        assertEquals("omega_3", BiomarkerVault.canonicalMarkerKey("custom_omega_3_index"))
        assertEquals("cortisol", BiomarkerVault.canonicalMarkerKey("custom_am_cortisol"))
        assertEquals("bp_systolic", BiomarkerVault.canonicalMarkerKey("bp_systolic"))
        assertEquals("custom_xyz", BiomarkerVault.canonicalMarkerKey("custom_xyz"))
        assertEquals("fasting_insulin", BiomarkerVault.canonicalMarkerKey("Fasting Insulin"))
        assertEquals("lymph_pct", BiomarkerVault.canonicalMarkerKey("LYMPH %"))
        assertNull(BiomarkerVault.specFor("custom_xyz"))
        assertNotNull(BiomarkerVault.specFor("crp"))

        // H1 regression: Vault custom key and LabMarkerCsvImport custom_* key share identical dedup key
        val vaultReading = BiomarkerReading("fasting_insulin", "Fasting Insulin", 4.2, "uIU/mL", "2026-10-15")
        val labReading = BiomarkerReading("custom_fasting_insulin", "Fasting Insulin", 4.2, "uIU/mL", "2026-10-15")
        assertEquals(BiomarkerVault.readingDedupKey(vaultReading), BiomarkerVault.readingDedupKey(labReading))
    }

    @Test
    fun mergePanelsUnitSafeDeduplicatesIdenticalReadingsAndPreservesDistinctUnits() {
        val vaultPanels = listOf(
            BiomarkerPanel(
                panelId = "vault_1",
                date = "2026-10-15",
                labName = "Biohack Lab",
                readings = listOf(
                    BiomarkerReading("hs_crp", "hs-CRP", 0.5, "mg/L", "2026-10-15", "Biohack Lab"),
                    BiomarkerReading("vitamin_d", "Vitamin D", 60.0, "ng/mL", "2026-10-15", "Biohack Lab"),
                ),
            ),
        )
        val corePanels = listOf(
            BiomarkerPanel(
                panelId = "core_1",
                date = "2026-10-15",
                labName = "Lab Book",
                readings = listOf(
                    BiomarkerReading("crp", "C-reactive protein (CRP)", 0.5, "mg/L", "2026-10-15", "Lab Book"),
                    BiomarkerReading("vitamin_d", "Vitamin D", 150.0, "nmol/L", "2026-10-15", "Lab Book"),
                    BiomarkerReading("ldl", "LDL cholesterol", 2.1, "mmol/L", "2026-10-15", "Lab Book"),
                ),
            ),
        )

        val merged = BiomarkerVault.mergePanelsUnitSafe(vaultPanels, corePanels)
        val allReadings = merged.flatMap { it.readings }
        assertEquals(4, allReadings.size)
        assertEquals(1, allReadings.count { it.markerKey == "hs_crp" })
        assertEquals(2, allReadings.count { it.markerKey == "vitamin_d" })
        assertEquals(setOf("ng/mL", "nmol/L"), allReadings.filter { it.markerKey == "vitamin_d" }.map { it.unit }.toSet())
        assertEquals(1, allReadings.count { it.markerKey == "ldl" })

        // Idempotent under repeated merge
        val mergedAgain = BiomarkerVault.mergePanelsUnitSafe(merged, corePanels)
        assertEquals(allReadings.size, mergedAgain.flatMap { it.readings }.size)
    }

    @Test
    fun parseCsvRejectsNonFiniteNumbersAndJavaFloatSuffixes() {
        // H3 regression: NaN, Infinity, -Infinity, 1e999, 5f must never produce readings
        val hostileCsv = """
            date,marker,value,unit,lab
            2026-11-01,ApoB,NaN,mg/dL,Lab X
            2026-11-01,hs-CRP,Infinity,mg/L,Lab X
            2026-11-01,Ferritin,-Infinity,ng/mL,Lab X
            2026-11-01,Vitamin D,1e999,ng/mL,Lab X
            2026-11-01,HbA1c,5.1f,%,Lab X
            2026-11-01,Omega-3 Index,9.2,%,Lab X
        """.trimIndent()
        val panels = BiomarkerVault.parseCsv(hostileCsv)
        assertEquals(1, panels.size)
        val readings = panels.single().readings
        assertEquals(1, readings.size)
        assertEquals("omega_3", readings.single().markerKey)
        assertEquals(9.2, readings.single().value, 1e-6)
    }

    @Test
    fun sameDayDistinctUnitReadingsPreservePrimaryPrecedenceAndDoNotPoisonDelta() {
        // M2 regression: primary "Biohack Lab" sorts alphabetically before secondary "Lab Book CSV",
        // yet primary/spec ng/mL must remain canonical for 2026-10-20 and previous must be 2026-05-12.
        val primary = listOf(
            BiomarkerPanel(
                panelId = "p_old",
                date = "2026-05-12",
                labName = "Biohack Lab",
                readings = listOf(BiomarkerReading("vitamin_d", "Vitamin D", 38.0, "ng/mL", "2026-05-12", "Biohack Lab")),
            ),
            BiomarkerPanel(
                panelId = "p_new",
                date = "2026-10-20",
                labName = "Biohack Lab",
                readings = listOf(BiomarkerReading("vitamin_d", "Vitamin D", 64.0, "ng/mL", "2026-10-20", "Biohack Lab")),
            ),
        )
        val secondary = listOf(
            BiomarkerPanel(
                panelId = "c_new",
                date = "2026-10-20",
                labName = "Lab Book CSV",
                readings = listOf(BiomarkerReading("vitamin_d", "Vitamin D", 160.0, "nmol/L", "2026-10-20", "Lab Book CSV")),
            ),
        )

        val merged = BiomarkerVault.mergePanelsUnitSafe(primary, secondary)
        val deltas = BiomarkerVault.computeLongitudinalDeltas(merged)
        val vitD = deltas.single { it.markerKey == "vitamin_d" }

        assertEquals("2026-10-20", vitD.latestDate)
        assertEquals(64.0, vitD.latestValue, 1e-6)
        assertEquals("ng/mL", vitD.unit)
        assertEquals(BiomarkerBand.OPTIMAL, vitD.latestBand)
        assertEquals("2026-05-12", vitD.previousDate)
        assertEquals(38.0, vitD.previousValue!!, 1e-6)
        assertEquals(26.0, vitD.absoluteDelta!!, 1e-6)
    }
}
