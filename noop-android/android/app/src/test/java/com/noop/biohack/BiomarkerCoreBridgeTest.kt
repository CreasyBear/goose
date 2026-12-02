package com.noop.biohack

import com.noop.analytics.LabMarkerCategory
import com.noop.data.LabMarkerRow
import com.noop.ingest.LabMarkerCsvImport
import com.noop.ingest.WhoopBiomarkerExportParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class BiomarkerCoreBridgeTest {

    @Test
    fun mergeUnifiedPanelsDeduplicatesMirroredReadingsAndPreservesDistinctUnits() {
        val vaultPanels = listOf(
            BiomarkerPanel(
                panelId = "vault_2026-10-20",
                date = "2026-10-20",
                labName = "Local Panel",
                readings = listOf(
                    BiomarkerReading("apob", "ApoB", 76.0, "mg/dL", "2026-10-20", "Local Panel"),
                    BiomarkerReading("hs_crp", "hs-CRP", 0.4, "mg/L", "2026-10-20", "Local Panel"),
                    BiomarkerReading("vitamin_d", "Vitamin D", 64.0, "ng/mL", "2026-10-20", "Local Panel"),
                ),
            ),
        )

        val coreRows = listOf(
            LabMarkerRow(
                id = "bridge_apob_1",
                deviceId = BiomarkerCoreBridge.DEFAULT_LAB_DEVICE_ID,
                markerKey = "custom_apob",
                category = LabMarkerCategory.BLOOD_PANEL.raw,
                day = "2026-10-20",
                takenAt = BiomarkerCoreBridge.utcNoonEpochSec("2026-10-20")!!,
                value = 76.0,
                unit = "mg/dL",
                source = BiomarkerCoreBridge.BRIDGE_SOURCE_ID,
            ),
            LabMarkerRow(
                id = "bridge_crp_1",
                deviceId = BiomarkerCoreBridge.DEFAULT_LAB_DEVICE_ID,
                markerKey = "crp",
                category = LabMarkerCategory.BLOOD_PANEL.raw,
                day = "2026-10-20",
                takenAt = BiomarkerCoreBridge.utcNoonEpochSec("2026-10-20")!!,
                value = 0.4,
                unit = "mg/L",
                source = LabMarkerCsvImport.SOURCE_ID,
            ),
            LabMarkerRow(
                id = "core_vitd_si",
                deviceId = BiomarkerCoreBridge.DEFAULT_LAB_DEVICE_ID,
                markerKey = "vitamin_d",
                category = LabMarkerCategory.BLOOD_PANEL.raw,
                day = "2026-10-20",
                takenAt = BiomarkerCoreBridge.utcNoonEpochSec("2026-10-20")!!,
                value = 160.0,
                unit = "nmol/L",
                source = LabMarkerCsvImport.SOURCE_ID,
            ),
            LabMarkerRow(
                id = "core_qual",
                deviceId = BiomarkerCoreBridge.DEFAULT_LAB_DEVICE_ID,
                markerKey = "custom_note",
                category = LabMarkerCategory.APPOINTMENT_NOTE.raw,
                day = "2026-10-20",
                takenAt = BiomarkerCoreBridge.utcNoonEpochSec("2026-10-20")!!,
                value = null,
                valueText = "Fasted 12h",
                unit = "",
                source = "manual",
            ),
            LabMarkerRow(
                id = "core_ldl",
                deviceId = BiomarkerCoreBridge.DEFAULT_LAB_DEVICE_ID,
                markerKey = "ldl",
                category = LabMarkerCategory.BLOOD_PANEL.raw,
                day = "2026-10-20",
                takenAt = BiomarkerCoreBridge.utcNoonEpochSec("2026-10-20")!!,
                value = 2.3,
                unit = "mmol/L",
                source = LabMarkerCsvImport.SOURCE_ID,
            ),
        )

        val snapshot = BiomarkerCoreBridge.mergeUnifiedPanels(vaultPanels, coreRows)
        val readings = snapshot.panels.flatMap { it.readings }

        assertEquals(1, snapshot.biohackPanelCount)
        assertEquals(4, snapshot.coreLabReadingCount)
        assertEquals(5, snapshot.totalUniqueReadings)
        assertEquals(1, readings.count { it.markerKey == "apob" })
        assertEquals(1, readings.count { it.markerKey == "hs_crp" })
        assertEquals(2, readings.count { it.markerKey == "vitamin_d" })
        assertEquals(setOf("ng/mL", "nmol/L"), readings.filter { it.markerKey == "vitamin_d" }.map { it.unit }.toSet())
        assertEquals(1, readings.count { it.markerKey == "ldl" })
    }

    @Test
    fun panelsToLabMarkerRowsIsDeterministicIdempotentAndUnitVerbatim() {
        val panel = BiomarkerPanel(
            panelId = "p1",
            date = "2026-11-01",
            labName = "Synthetic Lab",
            readings = listOf(
                BiomarkerReading("hs_crp", "hs-CRP", 0.6, "mg/L", "2026-11-01", "Synthetic Lab", "<"),
                BiomarkerReading("vitamin_d", "Vitamin D", 140.0, "nmol/L", "2026-11-01", "Synthetic Lab"),
                BiomarkerReading("apob", "ApoB", 78.0, "", "2026-11-01", "Synthetic Lab"),
            ),
        )

        val first = BiomarkerCoreBridge.panelsToLabMarkerRows(listOf(panel))
        val second = BiomarkerCoreBridge.panelsToLabMarkerRows(listOf(panel))
        assertEquals(first, second)
        assertEquals(3, first.size)

        val byKey = first.associateBy { it.markerKey }
        assertEquals("mg/L", byKey["crp"]!!.unit)
        assertEquals("nmol/L", byKey["vitamin_d"]!!.unit)
        assertEquals("", byKey["custom_apob"]!!.unit)
        assertEquals(BiomarkerCoreBridge.utcNoonEpochSec("2026-11-01"), byKey["crp"]!!.takenAt)
    }

    @Test
    fun parseAnyBiomarkerCsvSupportsWhoopExportStandardLabCsvAndVaultCsv() {
        val whoopCsv = """
            "Biomarker Name","Value","Status","Recorded On Date"
            "hs-CRP","0.7 mg/L","Optimal","10/15/26"
            "Ferritin","112 ng/mL","Optimal","10/15/26"
            "Vitamin D","--","No Data Available","--"
        """.trimIndent()
        val whoopParsed = BiomarkerCoreBridge.parseAnyBiomarkerCsv(whoopCsv)
        assertEquals(BiomarkerCoreBridge.CsvImportFormat.WHOOP_EXPORT, whoopParsed.format)
        assertEquals(WhoopBiomarkerExportParser.SOURCE_ID, whoopParsed.sourceId)
        assertEquals(2, whoopParsed.readingCount)
        assertEquals(1, whoopParsed.notMeasuredRows)
        assertEquals(2, whoopParsed.labRows.size)
        assertTrue(whoopParsed.panels.flatMap { it.readings }.any { it.markerKey == "hs_crp" && it.unit == "mg/L" })

        val labCsv = """
            taken_at,test_name,reading,units
            15/01/2026,Blood Pressure,118/76,mmHg
            15/01/2026,LDL-C,"2,4",mmol/L
        """.trimIndent()
        val labParsed = BiomarkerCoreBridge.parseAnyBiomarkerCsv(labCsv)
        assertEquals(BiomarkerCoreBridge.CsvImportFormat.LAB_CSV, labParsed.format)
        assertEquals(LabMarkerCsvImport.SOURCE_ID, labParsed.sourceId)
        assertEquals(3, labParsed.readingCount)
        assertEquals(setOf("bp_systolic", "bp_diastolic", "ldl"), labParsed.panels.flatMap { it.readings }.map { it.markerKey }.toSet())

        val vaultCsv = """
            date,marker,value,unit,lab
            2026-11-01,hs-CRP,<0.4,mg/L,Lab Alpha
            2026-11-01,ApoB,74,,Lab Alpha
        """.trimIndent()
        val vaultParsed = BiomarkerCoreBridge.parseAnyBiomarkerCsv(vaultCsv)
        assertEquals(BiomarkerCoreBridge.CsvImportFormat.BIOHACK_VAULT_CSV, vaultParsed.format)
        val apob = vaultParsed.panels.flatMap { it.readings }.first { it.markerKey == "apob" }
        assertEquals("", apob.unit)
        val crp = vaultParsed.panels.flatMap { it.readings }.first { it.markerKey == "hs_crp" }
        assertEquals("<", crp.qualifier)
        assertFalse(vaultParsed.labRows.isEmpty())
    }

    @Test
    fun parseAnyBiomarkerCsvProducesZeroDuplicateLabRowsForAliasesAndMultiWordCustomMarkers() {
        // H1 regression: curated aliases & multi-word / % custom markers must each produce
        // exactly 1 panel reading, 1 labMarker row, and 1 unified UI reading after round-trip.
        val csv = """
            date,marker,value,unit,lab
            2026-10-15,Apolipoprotein B,82,mg/dL,Local Lab
            2026-10-15,Free T,155,pg/mL,Local Lab
            2026-10-15,Cortisol,13.5,ug/dL,Local Lab
            2026-10-15,Omega-3,8.9,%,Local Lab
            2026-10-15,Fasting Insulin,4.1,uIU/mL,Local Lab
            2026-10-15,LYMPH %,31.2,%,Local Lab
        """.trimIndent()
        val parsed = BiomarkerCoreBridge.parseAnyBiomarkerCsv(csv)
        assertEquals(6, parsed.readingCount)
        assertEquals(6, parsed.labRows.size)
        assertEquals(
            setOf(
                "custom_apob",
                "custom_free_testosterone",
                "custom_am_cortisol",
                "custom_omega_3_index",
                "custom_fasting_insulin",
                "custom_lymph_pct",
            ),
            parsed.labRows.map { it.markerKey }.toSet(),
        )

        // Unified merge of Vault panels + mirrored labRows must yield strictly 6 unique readings (zero duplicates)
        val unified = BiomarkerCoreBridge.mergeUnifiedPanels(parsed.panels, parsed.labRows)
        assertEquals(6, unified.totalUniqueReadings)
    }

    @Test
    fun readTextCappedRejectsOversizedStreamsAndNonFiniteCsvNeverCrashesJsonCodec() {
        // H3 regression
        val small = "date,marker,value,unit\n2026-11-01,ApoB,74,mg/dL"
        val readOk = BiomarkerCoreBridge.readTextCapped(ByteArrayInputStream(small.toByteArray()), maxBytes = 1024L)
        assertEquals(small, readOk)

        val oversized = ByteArray(128) { 'a'.code.toByte() }
        assertNull(BiomarkerCoreBridge.readTextCapped(ByteArrayInputStream(oversized), maxBytes = 64L))

        val nanCsv = """
            date,marker,value,unit,lab
            2026-11-01,ApoB,NaN,mg/dL,Lab X
            2026-11-01,hs-CRP,Infinity,mg/L,Lab X
            2026-11-01,Ferritin,110,ng/mL,Lab X
        """.trimIndent()
        val parsed = BiomarkerCoreBridge.parseAnyBiomarkerCsv(nanCsv)
        assertEquals(1, parsed.readingCount)
        // Must encode cleanly without org.json.JSONException
        val encoded = BiohackJsonCodec.encodePanel(parsed.panels.single())
        assertNotNull(encoded)
        assertEquals(1, BiohackJsonCodec.decodePanel(encoded).readings.size)
    }

    @Test
    fun mergeIntoExistingVaultPanelPreservesEarlierSameDayMarkersWhileStayingIdempotent() {
        // M1 regression: importing Lipid panel then Iron panel on the same day & lab preserves both.
        val lipidPanel = BiomarkerPanel(
            panelId = "vault_goose_biohack_2026-11-01_local_lab",
            date = "2026-11-01",
            labName = "Local Lab",
            readings = listOf(BiomarkerReading("apob", "ApoB", 78.0, "mg/dL", "2026-11-01", "Local Lab")),
        )
        val ironPanel = BiomarkerPanel(
            panelId = "vault_goose_biohack_2026-11-01_local_lab",
            date = "2026-11-01",
            labName = "Local Lab",
            readings = listOf(BiomarkerReading("ferritin", "Ferritin", 112.0, "ng/mL", "2026-11-01", "Local Lab")),
        )
        val merged = BiomarkerCoreBridge.mergeIntoExistingVaultPanel(lipidPanel, ironPanel)
        assertEquals(setOf("apob", "ferritin"), merged.readings.map { it.markerKey }.toSet())

        // Re-importing updated ApoB updates in place without dropping Ferritin or duplicating ApoB
        val updatedLipid = lipidPanel.copy(
            readings = listOf(BiomarkerReading("apob", "ApoB", 74.0, "mg/dL", "2026-11-01", "Local Lab")),
        )
        val reimported = BiomarkerCoreBridge.mergeIntoExistingVaultPanel(merged, updatedLipid)
        assertEquals(2, reimported.readings.size)
        assertEquals(74.0, reimported.readings.first { it.markerKey == "apob" }.value, 1e-6)
        assertEquals(112.0, reimported.readings.first { it.markerKey == "ferritin" }.value, 1e-6)
    }

    @Test
    fun standardDateMarkerCsvCanonicalizesMarkerCatalogAliasesWithoutDuplicates() {
        // R2 M1 regression: standard `date,marker,value,unit` CSV containing MarkerCatalog aliases
        // and display names must map onto canonical MarkerCatalog keys (never duplicating into custom_<alias>).
        val csv = """
            date,marker,value,unit
            2026-10-15,LDL-C,2.4,mmol/L
            2026-10-15,Glucose,5.1,mmol/L
            2026-10-15,Hemoglobin,145,g/L
            2026-10-15,B12,480,ng/L
            2026-10-15,Cholesterol,4.9,mmol/L
            2026-10-15,HDL-C,1.5,mmol/L
        """.trimIndent()
        val parsed = BiomarkerCoreBridge.parseAnyBiomarkerCsv(csv)
        assertEquals(6, parsed.readingCount)
        assertEquals(6, parsed.labRows.size)
        assertEquals(
            setOf("ldl", "fasting_glucose", "haemoglobin", "vitamin_b12", "total_cholesterol", "hdl"),
            parsed.labRows.map { it.markerKey }.toSet(),
        )
        assertTrue(parsed.labRows.all { it.category == LabMarkerCategory.BLOOD_PANEL.raw })
        assertTrue(parsed.labRows.none { it.markerKey.startsWith("custom_") })

        // Same CSV with both "LDL-C" and "LDL cholesterol" on the same date folds cleanly to 1 `ldl` reading
        val aliasPairCsv = """
            date,marker,value,unit
            2026-10-15,LDL-C,2.4,mmol/L
            2026-10-15,LDL cholesterol,2.5,mmol/L
        """.trimIndent()
        val aliasParsed = BiomarkerCoreBridge.parseAnyBiomarkerCsv(aliasPairCsv)
        assertEquals(1, aliasParsed.readingCount)
        assertEquals(1, aliasParsed.labRows.size)
        assertEquals("ldl", aliasParsed.labRows.single().markerKey)
        assertEquals(2.5, aliasParsed.labRows.single().value!!, 1e-6)

        // Round-trip unified merge produces strictly 6 unique readings
        val unified = BiomarkerCoreBridge.mergeUnifiedPanels(parsed.panels, parsed.labRows)
        assertEquals(6, unified.totalUniqueReadings)
    }

    @Test
    fun foldPanelsByDeterministicIdMergesIntraImportSlugCollisionsWithoutOverwrite() {
        // R2 L1 regression: "Lab-A" and "Lab A" on the same date hash to the same deterministic panelId
        val panel1 = BiomarkerPanel(
            panelId = "tmp_1",
            date = "2026-11-01",
            labName = "Lab-A",
            readings = listOf(BiomarkerReading("apob", "ApoB", 76.0, "mg/dL", "2026-11-01", "Lab-A")),
        )
        val panel2 = BiomarkerPanel(
            panelId = "tmp_2",
            date = "2026-11-01",
            labName = "Lab A",
            readings = listOf(BiomarkerReading("ferritin", "Ferritin", 110.0, "ng/mL", "2026-11-01", "Lab A")),
        )
        val folded = BiomarkerCoreBridge.foldPanelsByDeterministicId(
            existingPanels = emptyList(),
            incomingPanels = listOf(panel1, panel2),
            sourceId = BiomarkerCoreBridge.BRIDGE_SOURCE_ID,
        )
        assertEquals(1, folded.size)
        assertEquals(setOf("apob", "ferritin"), folded.single().readings.map { it.markerKey }.toSet())
    }
}
