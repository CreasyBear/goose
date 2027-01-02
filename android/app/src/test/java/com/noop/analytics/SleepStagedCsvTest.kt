package com.noop.analytics

import com.noop.core.CoreSleepEpochs
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.time.ZoneId

class SleepStagedCsvTest {
    private fun schemaJson(): JSONObject {
        val url = javaClass.classLoader!!.getResource("sleep_provenance/schema.json")
            ?: error("Missing sleep_provenance/schema.json")
        return JSONObject(File(url.toURI()).readText())
    }

    @Test
    fun headerMatchesSchemaJsonVerbatim() {
        val schema = schemaJson()
        assertEquals(1, schema.getInt("schema_version"))
        val cols = schema.getJSONArray("columns")
        val expected = (0 until cols.length()).map { cols.getString(it) }
        assertEquals(expected, SleepStagedCsv.HEADER_COLUMNS)

        val epCols = schema.getJSONArray("epoch_record_columns")
        val expectedEp = (0 until epCols.length()).map { epCols.getString(it) }
        assertEquals(expectedEp, SleepStagedCsv.EPOCH_HEADER_COLUMNS)
    }

    @Test
    fun s11ExactEpochRecordRoundTripAndBlankVsZero() {
        val records = listOf(
            SleepStagedCsv.EpochRecord(1700000010L, 1700000040L, "wake", 0.875, 60.0, 0.0, 0.25, 33.5, 0),
            SleepStagedCsv.EpochRecord(1700000040L, 1700000070L, "unsure", 0.4, 61.0, 0.01, null, 33.75, 1),
            SleepStagedCsv.EpochRecord(1700000070L, 1700000100L, "unscored", null, null, null, null, null, null),
            SleepStagedCsv.EpochRecord(1700000100L, 1700000130L, "light", 0.75, 58.0, 0.005, 0.5, 34.0, 2),
        )
        val expected = listOf(
            "epoch_start_s,epoch_end_s,stage,confidence,hr_bpm,motion_g,rsa_regularity,skin_temp_c,band_sleep_state",
            "1700000010,1700000040,wake,0.875,60,0,0.25,33.5,0",
            "1700000040,1700000070,unsure,0.4,61,0.01,,33.75,1",
            "1700000070,1700000100,unscored,,,,,,",
            "1700000100,1700000130,light,0.75,58,0.005,0.5,34,2",
        ).joinToString("\n") + "\n"

        val encoded = SleepStagedCsv.formatEpochRecords(records)
        assertEquals(expected, encoded)
        val parsed = SleepStagedCsv.parseEpochRecords(encoded)
        assertEquals(records, parsed)
        assertEquals(encoded, SleepStagedCsv.formatEpochRecords(parsed))

        // Mutation of row 3's confidence from blank to 0 must refuse.
        val mutated = encoded.replace(
            "1700000070,1700000100,unscored,,,,,,",
            "1700000070,1700000100,unscored,0,,,,,",
        )
        try {
            SleepStagedCsv.parseEpochRecords(mutated)
            fail("Expected malformed unscored row with confidence=0 to throw")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun fullStagedNightCsvRoundTripsDstAndEditedSource() {
        val ny = ZoneId.of("America/New_York")
        // 2024-11-03 DST fall-back: 1730613570 (01:59:30 EDT -04:00) -> 1730613600 (01:00:00 EST -05:00)
        val night = CoreSleepEpochs.Night(
            startTs = 1730613570L,
            endTs = 1730613690L,
            epochS = 30,
            n = 4,
            source = "detector",
            method = "v3",
            engine = 5300,
            state = "stored",
            sidecar = "ok",
            stage = listOf(0, 1, 2, 4),
            kind = listOf(0, 1, 0, 9),
            confQ = listOf(875, 420, 910, -1),
            motion = listOf(0.0, 0.01, 0.002, null),
            band = listOf(0, 2, 2, null),
            hr = listOf(60.0, 56.5, 52.0, null),
            rsa = listOf(0.25, null, 0.62, null),
            skinC = listOf(33.5, 33.6, 33.7, null),
        )
        val editedNight = CoreSleepEpochs.Night(
            startTs = 1730700000L,
            endTs = 1730700060L,
            epochS = 30,
            n = 2,
            source = "edited_reclipped",
            method = null,
            engine = 5300,
            state = "edited",
            sidecar = "absent",
            stage = listOf(1, 4),
            kind = listOf(0, 9),
            confQ = listOf(-1, -1),
            motion = null,
            band = null,
            hr = null,
            rsa = null,
            skinC = null,
        )

        val csv = SleepStagedCsv.format(listOf("2024-11-03" to night, "2024-11-04" to editedNight), ny)
        assertTrue(!csv.contains("\r"))
        val rows = SleepStagedCsv.parse(csv)
        assertEquals(6, rows.size)
        // DST offset changes from -04:00 to -05:00 across epoch 0 -> epoch 1
        assertTrue(rows[0].epochLocal.endsWith("-04:00"))
        assertTrue(rows[1].epochLocal.endsWith("-05:00"))
        // Unscored epoch emits stage=none and null confidence
        assertEquals("none", rows[3].stage)
        assertEquals("unscored", rows[3].state)
        assertNull(rows[3].confidence)
        // Edited night emits source=edited_reclipped and null confidence
        assertEquals("edited_reclipped", rows[4].source)
        assertNull(rows[4].confidence)
        assertNull(rows[4].method)
    }

    @Test
    fun preservesSubMicroUnitMotionAndRejectsAmbiguousCsv() {
        val row = SleepStagedCsv.EpochRecord(100L, 130L, "light", null, null, 0.0000000123456789, null, null, null)
        val csv = SleepStagedCsv.formatEpochRecords(listOf(row))
        assertEquals(listOf(row), SleepStagedCsv.parseEpochRecords(csv))
        assertEquals(csv, SleepStagedCsv.formatEpochRecords(SleepStagedCsv.parseEpochRecords(csv)))
        val malformed = csv.replace(",light,", ",li\"ght\",")
        runCatching { SleepStagedCsv.parseEpochRecords(malformed) }.onSuccess { fail("embedded quote must throw") }
    }

    @Test
    fun rejectsMalformedOverlapAndNonFinite() {
        val badHeader = "wrong,header\n1,2\n"
        runCatching { SleepStagedCsv.parseEpochRecords(badHeader) }.onSuccess { fail("bad header must throw") }

        val overlap = listOf(
            SleepStagedCsv.EPOCH_HEADER_COLUMNS.joinToString(","),
            "100,130,wake,0.8,60,0,0.2,33.5,0",
            "120,150,light,0.8,58,0,0.3,33.5,2",
        ).joinToString("\n") + "\n"
        runCatching { SleepStagedCsv.parseEpochRecords(overlap) }.onSuccess { fail("overlap must throw") }

        val nanRow = listOf(
            SleepStagedCsv.EPOCH_HEADER_COLUMNS.joinToString(","),
            "100,130,wake,NaN,60,0,0.2,33.5,0",
        ).joinToString("\n") + "\n"
        runCatching { SleepStagedCsv.parseEpochRecords(nanRow) }.onSuccess { fail("NaN must throw") }
    }
}
