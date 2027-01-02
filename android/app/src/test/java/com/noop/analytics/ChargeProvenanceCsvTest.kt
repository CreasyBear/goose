package com.noop.analytics

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChargeProvenanceCsvTest {

    @Test
    fun csvHeaderMatchesCommittedSchemaJsonExactly() {
        val stream = javaClass.classLoader!!.getResourceAsStream("charge_provenance/schema.json")
        assertNotNull("charge_provenance/schema.json missing from test resources", stream)
        val schema = JSONObject(stream!!.bufferedReader(Charsets.UTF_8).readText())
        val colsArr = schema.getJSONArray("columns")
        val schemaCols = (0 until colsArr.length()).map { colsArr.getString(it) }

        assertEquals(schemaCols, ChargeProvenanceCsv.HEADER_COLUMNS)
        assertEquals(1, schema.getInt("schema_version"))
        assertEquals("UTF-8", schema.getString("encoding"))
        assertEquals("\n", schema.getString("line_ending"))
        assertEquals("en_US", schema.getString("locale"))
    }

    private fun provenance(
        day: String,
        state: String,
        reason: String,
        reasonDetail: ChargeReasonDetail? = null,
        modelVersion: String? = null,
        constantsFingerprint: String? = null,
        scoreRaw: Double? = null,
        displayInt: Int? = null,
        band: String? = null,
        anchorDay: String? = null,
        challengers: ChargeChallengerSummary? = null,
    ) = ChargeProvenance(
        day = day,
        state = state,
        modelVersion = modelVersion,
        modelOrdinal = null,
        constantsFingerprint = constantsFingerprint,
        scoreRaw = scoreRaw,
        preCapRaw = null,
        displayInt = displayInt,
        band = band,
        reason = reason,
        reasonCode = 0,
        reasonDetail = reasonDetail,
        confidence = "high",
        confidenceCode = 0,
        lowCausesMask = 0,
        lowCauses = emptyList(),
        flagsMask = 0,
        flags = emptyList(),
        compositeZ = null,
        anchorDay = anchorDay,
        hrvEpochDay = null,
        recoveryEpochDay = null,
        evidence = ChargeEvidence.EMPTY,
        terms = emptyList(),
        challengers = challengers,
    )

    /**
     * The formatter on two hand-built rows (the builder that produced them from model inputs was never called in
     * production and is gone; `ToolsAndMoreStore.exportChargeProvenanceCsv` formats stored rows).
     */
    @Test
    fun csvFormatsDeterministicLfRowsAndEmptyCellsForNulls() {
        val scored = provenance(
            day = "2026-04-16",
            state = "scored",
            reason = "ok",
            modelVersion = "recovery-v1",
            constantsFingerprint = ChargeModelConstants.V1.fingerprint,
            scoreRaw = 58.0,
            displayInt = 58,
            band = "yellow",
            anchorDay = "2026-04-15",
            challengers = ChargeChallengerSummary(
                lnRmssd7v60 = ChargeChallengerSummary.LnRmssd7v60(0.31, "within", 0, 7, 60, 4.03, 4.00, 0.10),
                madDeadzone = ChargeChallengerSummary.MadDeadzone(-0.20, 56.0, 20, 20, 0),
            ),
        )
        val calibrating = provenance(
            day = "2026-04-15",
            state = "refused",
            reason = "hrv_baseline_calibrating",
            reasonDetail = ChargeReasonDetail(have = 2, need = 4),
            anchorDay = "2026-04-14",
        )

        // Feed out-of-order; formatter must sort ascending by day with LF line endings and no BOM.
        val csv = ChargeProvenanceCsv.format(listOf(scored, calibrating))
        assertFalse("CSV must not contain CR", csv.contains('\r'))
        assertFalse("CSV must not carry UTF-8 BOM", csv.startsWith("\uFEFF"))
        assertTrue("CSV must terminate with LF", csv.endsWith("\n"))

        val lines = csv.trimEnd('\n').split('\n')
        assertEquals(3, lines.size)
        val header = lines[0].split(',')
        val row1 = lines[1].split(',')
        val row2 = lines[2].split(',')
        assertEquals(ChargeProvenanceCsv.HEADER_COLUMNS.size, header.size)
        assertEquals(header.size, row1.size)
        assertEquals(header.size, row2.size)

        // Row 1 is 2026-04-15 (calibrating)
        assertEquals("2026-04-15", row1[header.indexOf("day")])
        assertEquals("hrv_baseline_calibrating", row1[header.indexOf("reason")])
        assertEquals("2", row1[header.indexOf("reason_have")])
        assertEquals("4", row1[header.indexOf("reason_need")])
        assertEquals("", row1[header.indexOf("score_raw")])

        // Row 2 is 2026-04-16 (scored)
        assertEquals("2026-04-16", row2[header.indexOf("day")])
        assertEquals("recovery-v1", row2[header.indexOf("model")])
        assertEquals(ChargeModelConstants.V1.fingerprint, row2[header.indexOf("fingerprint")])
        assertEquals("58", row2[header.indexOf("display_int")])
        assertEquals("yellow", row2[header.indexOf("band")])
        assertEquals("within", row2[header.indexOf("challenger_lnrmssd_7v60_band")])
        assertEquals("", row2[header.indexOf("resp_x")])
    }
}
