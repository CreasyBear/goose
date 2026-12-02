package com.noop.analytics

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.exp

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

    @Test
    fun csvFormatsDeterministicLfRowsAndEmptyCellsForNulls() {
        val hrvBase = TermBaseline(
            mean = 4.0, spread = 0.10, nValid = 20, nightsSinceUpdate = 0,
            status = BaselineStatusCode.TRUSTED, domain = BaselineDomain.LN_MS,
        )
        val rhrBase = TermBaseline(
            mean = 56.0, spread = 4.0 / 1.253, nValid = 20, nightsSinceUpdate = 0,
            status = BaselineStatusCode.TRUSTED, domain = BaselineDomain.LINEAR,
        )
        val scored = ChargeProvenanceBuilder.build(
            ChargeProvenanceBuilder.Context(
                day = "2026-04-16",
                anchorDay = "2026-04-15",
                inputs = ChargeInputs(
                    hrvMs = exp(4.0),
                    rhrBpm = 56.0,
                    restQuality = 0.85,
                    hrvBaseline = hrvBase,
                    rhrBaseline = rhrBase,
                ),
                challengers = ChargeChallengerSummary(
                    lnRmssd7v60 = ChargeChallengerSummary.LnRmssd7v60(0.31, "within", 0, 7, 60, 4.03, 4.00, 0.10),
                    madDeadzone = ChargeChallengerSummary.MadDeadzone(-0.20, 56.0, 20, 20, 0),
                ),
            ),
        ).provenance

        val calibrating = ChargeProvenanceBuilder.build(
            ChargeProvenanceBuilder.Context(
                day = "2026-04-15",
                anchorDay = "2026-04-14",
                inputs = ChargeInputs(
                    hrvMs = exp(4.0),
                    rhrBpm = 56.0,
                    hrvBaseline = TermBaseline(4.0, 0.10, 2, 0, BaselineStatusCode.CALIBRATING, BaselineDomain.LN_MS),
                ),
            ),
        ).provenance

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
