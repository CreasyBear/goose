package com.noop.data.export

import com.noop.ble.ledger.LinkLedgerExport
import com.noop.ble.ledger.LinkLedgerRedactor
import com.noop.ble.offload.HistoryOffloadLedgerExport
import com.noop.data.HrTimedRow
import com.noop.data.RrTimedRow
import com.noop.data.TsStorageSource
import com.noop.data.raw.RawBundleExport
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.StringWriter
import java.nio.file.Files
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.security.MessageDigest
import java.util.TimeZone
import java.util.zip.ZipInputStream

/**
 * Pure-JVM unit tests for [AcquisitionExport] (`#107` `wo-export` + migration-free `#65`, `F-D0-14`).
 * Zero Robolectric, zero disk/repo writes, 100% synthetic fixtures.
 */
class AcquisitionExportTest {

    private val baseToS = 1_800_086_400L
    private val baseFromS = baseToS - AcquisitionExport.WINDOW_SECONDS

    private fun readResource(path: String): String {
        val stream = javaClass.classLoader!!.getResourceAsStream(path)
            ?: throw AssertionError("Missing test resource: $path")
        return stream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun fixtureLinkJson(): String =
        LinkLedgerExport.toRedactedJson(LinkLedgerExport.fromJson(readResource("ledger/connect.json")))

    private fun fixtureOffloadJson(): String = readResource("offload/complete.json")

    private fun unzipOrdered(zipBytes: ByteArray): LinkedHashMap<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                out[entry.name] = zis.readBytes()
                zis.closeEntry()
            }
        }
        return out
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun rowsFromLists(
        hr: List<HrTimedRow>,
        rr: List<RrTimedRow>,
    ): AcquisitionRows = object : AcquisitionRows {
        override suspend fun hr(from: Long, to: Long, limit: Int): List<HrTimedRow> =
            hr.filter { it.ts in from until to }
                .sortedWith(compareBy<HrTimedRow> { it.ts }.thenBy { if (it.alt) 1 else 0 }.thenBy { it.tsSource })
                .take(limit)

        override suspend fun rr(from: Long, to: Long, limit: Int): List<RrTimedRow> =
            rr.filter { it.ts in from until to }.take(limit)
    }

    /**
     * Generates a full 86,400 s synthetic day across all 5 [TsStorageSource] tags with a 4-hour
     * gap, coexisting `hrSampleAlt` rows, and R-R beats.
     */
    private fun generateFullDay(): Pair<List<HrTimedRow>, List<RrTimedRow>> {
        val hr = ArrayList<HrTimedRow>(80_000)
        val rr = ArrayList<RrTimedRow>(80_000)
        // Hours 0..3: strap-clock-raw; 4..7: strap-clock-corrected; 8..11: GAP (4 hours);
        // 12..15: phone-receipt; 16..19: imported; 20..23: unknown-legacy.
        for (offset in 0L until AcquisitionExport.WINDOW_SECONDS) {
            val hour = (offset / 3_600L).toInt()
            if (hour in 8..11) continue
            val ts = baseFromS + offset
            val (tag, rx) = when (hour) {
                in 0..3 -> TsStorageSource.STRAP_CLOCK_RAW.wireTag to null
                in 4..7 -> TsStorageSource.STRAP_CLOCK_CORRECTED.wireTag to null
                in 12..15 -> TsStorageSource.PHONE_RECEIPT.wireTag to (ts * 1_000L + 250L)
                in 16..19 -> TsStorageSource.IMPORTED.wireTag to null
                else -> TsStorageSource.UNKNOWN_LEGACY.wireTag to null
            }
            hr.add(HrTimedRow(ts = ts, bpm = 55 + (offset % 30).toInt(), tsSource = tag, recvMs = rx, alt = false))
            // Sprinkle coexisting alternate HR every 1,200 s on non-legacy hours.
            if (offset % 1_200L == 0L && tag != TsStorageSource.UNKNOWN_LEGACY.wireTag) {
                val altTag = if (tag == TsStorageSource.PHONE_RECEIPT.wireTag) {
                    TsStorageSource.STRAP_CLOCK_RAW.wireTag
                } else {
                    TsStorageSource.PHONE_RECEIPT.wireTag
                }
                val altRx = if (altTag == TsStorageSource.PHONE_RECEIPT.wireTag) ts * 1_000L + 750L else null
                hr.add(HrTimedRow(ts = ts, bpm = 58 + (offset % 25).toInt(), tsSource = altTag, recvMs = altRx, alt = true))
            }
            // Emit one R-R beat every second on active hours.
            rr.add(RrTimedRow(ts = ts, rrMs = 800 + (offset % 120).toInt(), tsSource = tag, recvMs = rx))
        }
        return hr to rr
    }

    @Test
    fun twentyFourHoursOfGeneratedRowsCarryTsSourceOnEveryRow() = runBlocking {
        val (hr, rr) = generateFullDay()
        val expectedHr = hr.count { !it.alt }
        val expectedAlt = hr.count { it.alt }
        val expectedRr = rr.size
        assertEquals(20 * 3_600, expectedHr)
        assertTrue(expectedAlt > 0)
        assertEquals(20 * 3_600, expectedRr)

        val baos = ByteArrayOutputStream()
        val result = AcquisitionExport.writeZip(
            out = baos,
            rows = rowsFromLists(hr, rr),
            toS = baseToS,
            linkLedgerJson = ::fixtureLinkJson,
            offloadLedgerJson = ::fixtureOffloadJson,
            appVersion = "1.0.0-test",
            coverage = { emptyList() },
        )

        assertEquals(expectedHr, result.csv.hr)
        assertEquals(expectedAlt, result.csv.hrAlt)
        assertEquals(expectedRr, result.csv.rr)

        val entries = unzipOrdered(baos.toByteArray())
        assertEquals(
            listOf(
                AcquisitionExport.FILE_CSV,
                AcquisitionExport.FILE_LEDGER,
                AcquisitionExport.FILE_OFFLOAD_LEDGER,
                AcquisitionExport.FILE_SCHEMA,
                AcquisitionExport.FILE_MANIFEST,
            ),
            entries.keys.toList(),
        )

        val csvText = entries.getValue(AcquisitionExport.FILE_CSV).toString(Charsets.UTF_8)
        val lines = csvText.split('\n').filter { it.isNotEmpty() }
        assertEquals(AcquisitionExport.CSV_HEADER, lines.first())
        assertEquals(1 + expectedHr + expectedAlt + expectedRr, lines.size)

        val seenSources = HashSet<String>()
        for (i in 1 until lines.size) {
            val cells = lines[i].split(',')
            assertEquals("Row $i must have exactly 7 columns", 7, cells.size)
            val tag = cells[5]
            assertTrue("Row $i has invalid ts_source '$tag'", tag in TsStorageSource.VALID_TAGS)
            seenSources.add(tag)
        }
        assertEquals(TsStorageSource.VALID_TAGS, seenSources)

        // Ledger entries parse as valid JSON objects.
        val linkObj = JSONObject(entries.getValue(AcquisitionExport.FILE_LEDGER).toString(Charsets.UTF_8))
        assertEquals(LinkLedgerExport.FORMAT_ID, linkObj.getString("format"))
        val offloadObj = JSONObject(entries.getValue(AcquisitionExport.FILE_OFFLOAD_LEDGER).toString(Charsets.UTF_8))
        assertEquals(HistoryOffloadLedgerExport.FORMAT_ID, offloadObj.getString("format"))
    }

    @Test
    fun headerEqualsCommittedSchemaJson() = runBlocking {
        val golden = readResource("acquisition_export/schema.json")
        val built = AcquisitionExport.buildSchemaJson()
        assertEquals("Committed schema.json must be byte-equal to buildSchemaJson()", golden, built)

        val schemaObj = JSONObject(golden)
        assertEquals(AcquisitionExport.FILE_CSV, schemaObj.getString("csv_file"))
        assertEquals("open-mhealth", schemaObj.getString("vocabulary"))
        val cols = schemaObj.getJSONArray("columns")
        val colNames = ArrayList<String>(cols.length())
        for (i in 0 until cols.length()) {
            val c = cols.getJSONObject(i)
            val name = c.getString("name")
            colNames.add(name)
            assertTrue("$name missing unit", c.getString("unit").isNotBlank())
            assertTrue("$name scale must be positive", c.getDouble("scale") > 0.0)
            assertTrue("$name missing conversion_id", c.getString("conversion_id").isNotBlank())
            assertTrue("$name missing evidence_tier", c.getString("evidence_tier").isNotBlank())
        }
        assertEquals(listOf("unix_s", "iso_utc", "stream", "hr_bpm", "rr_ms", "ts_source", "recv_ms"), colNames)

        // Validate against both populated CSV and header-only empty CSV.
        val populated = StringWriter()
        AcquisitionExport.writeCsv(
            out = populated,
            rows = rowsFromLists(
                hr = listOf(HrTimedRow(baseFromS, 62, TsStorageSource.STRAP_CLOCK_RAW.wireTag, null, false)),
                rr = listOf(RrTimedRow(baseFromS, 840, TsStorageSource.STRAP_CLOCK_RAW.wireTag, null)),
            ),
            toS = baseToS,
        )
        RawBundleExport.validateSchemaAgainstCsv(golden, populated.toString())
        assertEquals("1800000000,2027-01-15T08:00:00Z,hr,62,,strap-clock-raw,", populated.toString().lineSequence().elementAt(1))

        val empty = StringWriter()
        AcquisitionExport.writeCsv(out = empty, rows = rowsFromLists(emptyList(), emptyList()), toS = baseToS)
        RawBundleExport.validateSchemaAgainstCsv(golden, empty.toString())
    }

    @Test
    fun rawBundleSchemaIsByteUnchanged() {
        val baselineColumns = """
            unix_s|integer|s|1.0|whoop_ts_to_unix_s_v1|wire_verified|omh:time-frame:1.0|Wall-clock sample timestamp in Unix epoch seconds (UTC).
            iso_utc|string|ISO-8601|1.0|unix_s_to_iso8601_utc_v1|derived_deterministic|omh:date-time:1.0|UTC timestamp formatted as yyyy-MM-dd'T'HH:mm:ss'Z'.
            stream|string|categorical|1.0|noop_stream_discriminator_v1|wire_verified|omh:modality:1.0|Decoded sensor stream discriminator (hr, rr, gravity, steps, ppghr, spo2, skintemp, resp, band_sleep_state, event).
            hr_bpm|integer|beats/min|1.0|whoop_hr_u8_bpm_v1|wire_verified|omh:heart-rate:2.0|Strap-reported heart rate in beats per minute.
            rr_ms|integer|ms|1.0|whoop_rr_u16_ms_v1|wire_verified|omh:rr-interval:1.0|Inter-beat R-R interval in milliseconds.
            grav_x|number|g|6.103515625E-5|whoop_gravity_i16_div16384_g_v1|wire_verified|omh:acceleration:1.0|Gravity vector X component in standard g (raw i16 LE / 16384).
            grav_y|number|g|6.103515625E-5|whoop_gravity_i16_div16384_g_v1|wire_verified|omh:acceleration:1.0|Gravity vector Y component in standard g (raw i16 LE / 16384).
            grav_z|number|g|6.103515625E-5|whoop_gravity_i16_div16384_g_v1|wire_verified|omh:acceleration:1.0|Gravity vector Z component in standard g (raw i16 LE / 16384).
            step_counter|integer|count|1.0|whoop_step_counter_u32_v1|wire_verified|omh:step-count:2.0|Cumulative strap step counter.
            ppg_bpm|integer|beats/min|1.0|noop_v26_ppg_autocorr_bpm_v1|derived_experimental|omh:heart-rate:2.0|Autocorrelation-derived heart rate from v26 optical PPG waveform.
            ppg_conf|number|ratio|1.0|noop_v26_ppg_autocorr_conf_v1|derived_experimental|omh:unit-value:1.0|Normalized autocorrelation confidence (0..1) for ppg_bpm.
            spo2_red|integer|adc_counts|1.0|whoop_spo2_red_raw_adc_v1|raw_uncalibrated|omh:oxygen-saturation:2.0|Uncalibrated red optical channel ADC reading.
            spo2_ir|integer|adc_counts|1.0|whoop_spo2_ir_raw_adc_v1|raw_uncalibrated|omh:oxygen-saturation:2.0|Uncalibrated infrared optical channel ADC reading.
            skintemp_raw|integer|degC|0.01|whoop_skintemp_centi_degc_v1|wire_verified|omh:body-temperature:4.0|Raw skin temperature integer in centi-degrees Celsius (degC = raw * 0.01).
            resp_raw|integer|breaths/min|1.0|whoop_resp_raw_v1|raw_uncalibrated|omh:respiratory-rate:2.0|Raw strap respiration channel encoding.
            band_sleep_state|integer|enum_code|1.0|whoop_v18_sleep_state_nibble_v1|wire_verified|omh:sleep-episode:1.0|Strap-reported sleep state nibble (0=wake, 1=still, 2=asleep, 3=up).
            event_kind|string|categorical|1.0|whoop_event_kind_v1|wire_verified|omh:annotation:1.0|Discrete strap event type identifier.
            event_payload|string|json|1.0|noop_event_payload_sorted_json_v1|wire_verified|omh:annotation:1.0|Canonical sorted-keys JSON object of residual event fields.
        """.trimIndent().lines()
        val expected = buildString {
            append("{\n  \"columns\": [\n")
            for ((i, row) in baselineColumns.withIndex()) {
                val fields = row.split('|')
                val (name, type, unit, scale, conversion) = fields
                if (i > 0) append(",\n")
                append("    {\n")
                append("      \"conversion_id\": \"$conversion\",\n")
                append("      \"description\": \"${fields[7]}\",\n")
                append("      \"evidence_tier\": \"${fields[5]}\",\n")
                append("      \"name\": \"$name\",\n")
                append("      \"nullable\": ${i >= 3},\n")
                append("      \"omh_schema_id\": \"${fields[6]}\",\n")
                append("      \"scale\": $scale,\n")
                append("      \"type\": \"$type\",\n")
                append("      \"unit\": \"$unit\"\n")
                append("    }")
            }
            append("\n  ],\n  \"csv_file\": \"decoded.csv\",\n  \"schema_version\": 1,\n  \"vocabulary\": \"open-mhealth\"\n}\n")
        }
        assertEquals(expected, RawBundleExport.buildSchemaJson())
    }

    @Test
    fun absenceIsEmptyNeverZero() = runBlocking {
        val hr = listOf(
            // Stored bpm == 0 must be preserved verbatim; NULL recv_ms must render empty.
            HrTimedRow(baseFromS + 1L, 0, TsStorageSource.STRAP_CLOCK_RAW.wireTag, null, false),
            HrTimedRow(baseFromS + 2L, 68, TsStorageSource.PHONE_RECEIPT.wireTag, (baseFromS + 2L) * 1_000L + 5L, false),
            HrTimedRow(baseFromS + 2L, 71, TsStorageSource.STRAP_CLOCK_CORRECTED.wireTag, null, true),
        )
        val rr = listOf(
            RrTimedRow(baseFromS + 1L, 850, TsStorageSource.UNKNOWN_LEGACY.wireTag, null),
        )
        val sw = StringWriter()
        AcquisitionExport.writeCsv(sw, rowsFromLists(hr, rr), baseToS)
        val text = sw.toString()
        assertFalse("CSV must never contain literal 'null'", text.contains("null"))

        val lines = text.split('\n').filter { it.isNotEmpty() }
        assertEquals(5, lines.size)

        // Row 1: hr with bpm=0 and null recv_ms -> rr_ms empty, recv_ms empty, hr_bpm == "0"
        val r1 = lines[1].split(',')
        assertEquals("hr", r1[2])
        assertEquals("0", r1[3])
        assertEquals("", r1[4])
        assertEquals("strap-clock-raw", r1[5])
        assertEquals("", r1[6])

        // Row 2: rr -> hr_bpm empty, rr_ms == "850", recv_ms empty
        val r2 = lines[2].split(',')
        assertEquals("rr", r2[2])
        assertEquals("", r2[3])
        assertEquals("850", r2[4])
        assertEquals("unknown-legacy", r2[5])
        assertEquals("", r2[6])

        // Row 3: phone-receipt hr -> recv_ms present, rr_ms empty
        val r3 = lines[3].split(',')
        assertEquals("hr", r3[2])
        assertEquals("68", r3[3])
        assertEquals("", r3[4])
        assertEquals(((baseFromS + 2L) * 1_000L + 5L).toString(), r3[6])

        // Row 4: hr_alt with null recv_ms -> rr_ms empty, recv_ms empty
        val r4 = lines[4].split(',')
        assertEquals("hr_alt", r4[2])
        assertEquals("71", r4[3])
        assertEquals("", r4[4])
        assertEquals("strap-clock-corrected", r4[5])
        assertEquals("", r4[6])
    }

    @Test
    fun alternateObservationsCoexistBesidePrimary() = runBlocking {
        val tsSameBpm = baseFromS + 100L
        val tsDiffBpm = baseFromS + 101L
        val hr = listOf(
            // Same BPM (72), different source -> both survive as separate hr and hr_alt rows.
            HrTimedRow(tsSameBpm, 72, TsStorageSource.PHONE_RECEIPT.wireTag, tsSameBpm * 1_000L + 10L, false),
            HrTimedRow(tsSameBpm, 72, TsStorageSource.STRAP_CLOCK_RAW.wireTag, null, true),
            // Different BPM + two distinct alternates at same second.
            HrTimedRow(tsDiffBpm, 70, TsStorageSource.PHONE_RECEIPT.wireTag, tsDiffBpm * 1_000L + 10L, false),
            HrTimedRow(tsDiffBpm, 75, TsStorageSource.STRAP_CLOCK_RAW.wireTag, null, true),
            HrTimedRow(tsDiffBpm, 74, TsStorageSource.STRAP_CLOCK_CORRECTED.wireTag, null, true),
        )
        val sw = StringWriter()
        val stats = AcquisitionExport.writeCsv(sw, rowsFromLists(hr, emptyList()), baseToS)
        assertEquals(2, stats.hr)
        assertEquals(3, stats.hrAlt)

        val dataRows = sw.toString().split('\n').drop(1).filter { it.isNotEmpty() }.map { it.split(',') }
        assertEquals(5, dataRows.size)
        // Primary hr rows are unique per unix_s.
        val hrSeconds = dataRows.filter { it[2] == "hr" }.map { it[0] }
        assertEquals(hrSeconds.distinct(), hrSeconds)
        // At tsSameBpm: primary hr first, then hr_alt with same BPM 72.
        assertEquals(listOf("hr", "72", "phone-receipt"), listOf(dataRows[0][2], dataRows[0][3], dataRows[0][5]))
        assertEquals(listOf("hr_alt", "72", "strap-clock-raw"), listOf(dataRows[1][2], dataRows[1][3], dataRows[1][5]))
        // At tsDiffBpm: primary hr first, then alternates ordered by ts_source ASC.
        assertEquals(listOf("hr", "70", "phone-receipt"), listOf(dataRows[2][2], dataRows[2][3], dataRows[2][5]))
        assertEquals(listOf("hr_alt", "74", "strap-clock-corrected"), listOf(dataRows[3][2], dataRows[3][3], dataRows[3][5]))
        assertEquals(listOf("hr_alt", "75", "strap-clock-raw"), listOf(dataRows[4][2], dataRows[4][3], dataRows[4][5]))
    }

    @Test
    fun rowsAreOrderedAndPagedByHour() = runBlocking {
        val hrWindows = ArrayList<Pair<Long, Long>>()
        val rrWindows = ArrayList<Pair<Long, Long>>()
        val rows = object : AcquisitionRows {
            override suspend fun hr(from: Long, to: Long, limit: Int): List<HrTimedRow> {
                assertEquals(AcquisitionExport.PAGE_ROW_LIMIT, limit)
                hrWindows.add(from to to)
                // Return in reverse order inside each page to prove deterministic sorting.
                return listOf(
                    HrTimedRow(from + 10L, 71, TsStorageSource.STRAP_CLOCK_RAW.wireTag, null, true),
                    HrTimedRow(from + 10L, 70, TsStorageSource.PHONE_RECEIPT.wireTag, (from + 10L) * 1_000L + 1L, false),
                    HrTimedRow(from, 65, TsStorageSource.IMPORTED.wireTag, null, false),
                )
            }

            override suspend fun rr(from: Long, to: Long, limit: Int): List<RrTimedRow> {
                assertEquals(AcquisitionExport.PAGE_ROW_LIMIT, limit)
                rrWindows.add(from to to)
                return listOf(
                    RrTimedRow(from + 10L, 910, TsStorageSource.STRAP_CLOCK_RAW.wireTag, null),
                    RrTimedRow(from + 10L, 840, TsStorageSource.STRAP_CLOCK_RAW.wireTag, null),
                )
            }
        }

        val sw = StringWriter()
        AcquisitionExport.writeCsv(sw, rows, baseToS)

        assertEquals(24, hrWindows.size)
        assertEquals(24, rrWindows.size)
        assertEquals(hrWindows, rrWindows)
        for (i in 0 until 24) {
            val expectedFrom = baseFromS + i * AcquisitionExport.PAGE_SECONDS
            val expectedTo = expectedFrom + AcquisitionExport.PAGE_SECONDS
            assertEquals(expectedFrom to expectedTo, hrWindows[i])
        }
        assertEquals(baseFromS, hrWindows.first().first)
        assertEquals(baseToS, hrWindows.last().second)

        // Verify global (unix_s ASC, stream rank [hr < hr_alt < rr]) ordering and R-R emission preservation.
        val rank = mapOf("hr" to 0, "hr_alt" to 1, "rr" to 2)
        val data = sw.toString().split('\n').drop(1).filter { it.isNotEmpty() }.map { it.split(',') }
        var prevTs = Long.MIN_VALUE
        var prevRank = -1
        for (row in data) {
            val ts = row[0].toLong()
            val r = rank.getValue(row[2])
            assertTrue("Timestamps must be non-decreasing", ts >= prevTs)
            if (ts == prevTs) {
                assertTrue("Stream rank must be non-decreasing within a second", r >= prevRank)
            }
            prevTs = ts
            prevRank = r
        }
        // Within first page's from+10s, R-R query order (910 then 840) must be preserved.
        val firstRrPair = data.filter { it[0] == (baseFromS + 10L).toString() && it[2] == "rr" }.map { it[4] }
        assertEquals(listOf("910", "840"), firstRrPair)
    }

    @Test
    fun pageRowLimitRefusesInsteadOfTruncating() = runBlocking {
        val fullPageHr = object : AcquisitionRows {
            override suspend fun hr(from: Long, to: Long, limit: Int): List<HrTimedRow> =
                if (from == baseFromS) {
                    List(AcquisitionExport.PAGE_ROW_LIMIT) { i ->
                        HrTimedRow(from + (i % 3_600), 60, TsStorageSource.IMPORTED.wireTag, null, false)
                    }
                } else {
                    emptyList()
                }

            override suspend fun rr(from: Long, to: Long, limit: Int): List<RrTimedRow> = emptyList()
        }
        try {
            AcquisitionExport.writeCsv(StringWriter(), fullPageHr, baseToS)
            fail("Expected IllegalStateException when HR page reaches PAGE_ROW_LIMIT")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("page limit"))
        }

        val fullPageRr = object : AcquisitionRows {
            override suspend fun hr(from: Long, to: Long, limit: Int): List<HrTimedRow> = emptyList()
            override suspend fun rr(from: Long, to: Long, limit: Int): List<RrTimedRow> =
                if (from == baseFromS) {
                    List(AcquisitionExport.PAGE_ROW_LIMIT) { i ->
                        RrTimedRow(from + (i % 3_600), 800, TsStorageSource.IMPORTED.wireTag, null)
                    }
                } else {
                    emptyList()
                }
        }
        try {
            AcquisitionExport.writeCsv(StringWriter(), fullPageRr, baseToS)
            fail("Expected IllegalStateException when R-R page reaches PAGE_ROW_LIMIT")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("page limit"))
        }
    }

    @Test
    fun invalidProvenanceAndFormulaTagsFailClosed() = runBlocking {
        val badHrCases = listOf(
            HrTimedRow(baseFromS, 60, "bogus", null, false),
            HrTimedRow(baseFromS, 60, "=SUM(1,2)", null, false),
            HrTimedRow(baseFromS, 60, "+1", null, false),
            HrTimedRow(baseFromS, 60, "@cmd", null, false),
            HrTimedRow(baseFromS, 60, TsStorageSource.PHONE_RECEIPT.wireTag, null, false),
            HrTimedRow(baseFromS, 60, TsStorageSource.PHONE_RECEIPT.wireTag, 0L, false),
            HrTimedRow(baseFromS, 60, TsStorageSource.PHONE_RECEIPT.wireTag, -5L, false),
            HrTimedRow(baseFromS, 60, TsStorageSource.UNKNOWN_LEGACY.wireTag, baseFromS * 1_000L, false),
            HrTimedRow(baseFromS, 60, TsStorageSource.UNKNOWN_LEGACY.wireTag, null, true),
            HrTimedRow(baseFromS, 60, TsStorageSource.IMPORTED.wireTag, 0L, false),
        )
        for (bad in badHrCases) {
            try {
                AcquisitionExport.writeCsv(StringWriter(), rowsFromLists(listOf(bad), emptyList()), baseToS)
                fail("Expected IllegalStateException for HR row: $bad")
            } catch (_: IllegalStateException) {
                // expected
            }
        }

        val badRrCases = listOf(
            RrTimedRow(baseFromS, 800, "bogus", null),
            RrTimedRow(baseFromS, 800, "=SUM(1,2)", null),
            RrTimedRow(baseFromS, 800, TsStorageSource.PHONE_RECEIPT.wireTag, null),
            RrTimedRow(baseFromS, 800, TsStorageSource.PHONE_RECEIPT.wireTag, 0L),
            RrTimedRow(baseFromS, 800, TsStorageSource.UNKNOWN_LEGACY.wireTag, baseFromS * 1_000L),
        )
        for (bad in badRrCases) {
            try {
                AcquisitionExport.writeCsv(StringWriter(), rowsFromLists(emptyList(), listOf(bad)), baseToS)
                fail("Expected IllegalStateException for R-R row: $bad")
            } catch (_: IllegalStateException) {
                // expected
            }
        }

        // Row outside page window [pageFrom, pageTo) must also fail closed.
        val outOfWindow = object : AcquisitionRows {
            override suspend fun hr(from: Long, to: Long, limit: Int): List<HrTimedRow> =
                if (from == baseFromS) listOf(HrTimedRow(to, 60, TsStorageSource.IMPORTED.wireTag, null, false)) else emptyList()
            override suspend fun rr(from: Long, to: Long, limit: Int): List<RrTimedRow> = emptyList()
        }
        try {
            AcquisitionExport.writeCsv(StringWriter(), outOfWindow, baseToS)
            fail("Expected IllegalStateException for ts == pageTo (half-open violation)")
        } catch (_: IllegalStateException) {
            // expected
        }

        val dupPrimary = listOf(
            HrTimedRow(baseFromS + 5L, 70, TsStorageSource.IMPORTED.wireTag, null, false),
            HrTimedRow(baseFromS + 5L, 72, TsStorageSource.STRAP_CLOCK_RAW.wireTag, null, false),
        )
        try {
            AcquisitionExport.writeCsv(StringWriter(), rowsFromLists(dupPrimary, emptyList()), baseToS)
            fail("Expected IllegalStateException for duplicate primary HR rows")
        } catch (e: IllegalStateException) {
            assertEquals("Acquisition export duplicate primary HR row", e.message)
        }

        // Duplicate primary HR or duplicate (ts, ts_source) alt HR in the same page must fail closed.
        val dupAlt = listOf(
            HrTimedRow(baseFromS + 5L, 70, TsStorageSource.PHONE_RECEIPT.wireTag, (baseFromS + 5L) * 1_000L + 1L, false),
            HrTimedRow(baseFromS + 5L, 72, TsStorageSource.STRAP_CLOCK_RAW.wireTag, null, true),
            HrTimedRow(baseFromS + 5L, 75, TsStorageSource.STRAP_CLOCK_RAW.wireTag, null, true),
        )
        try {
            AcquisitionExport.writeCsv(StringWriter(), rowsFromLists(dupAlt, emptyList()), baseToS)
            fail("Expected IllegalStateException for duplicate (ts, ts_source) hr_alt rows")
        } catch (_: IllegalStateException) {
            // expected
        }
    }

    @Test
    fun ledgerEntriesAreValidJsonAndRoundTrip() = runBlocking {
        val linkText = fixtureLinkJson()
        val offloadText = fixtureOffloadJson()
        val baos = ByteArrayOutputStream()
        AcquisitionExport.writeZip(
            out = baos,
            rows = rowsFromLists(emptyList(), emptyList()),
            toS = baseToS,
            linkLedgerJson = { linkText },
            offloadLedgerJson = { offloadText },
            appVersion = "1.0.0-test",
            coverage = { emptyList() },
        )
        val entries = unzipOrdered(baos.toByteArray())
        val exportedLink = entries.getValue(AcquisitionExport.FILE_LEDGER).toString(Charsets.UTF_8)
        val parsedRecords = LinkLedgerExport.fromJson(exportedLink)
        assertEquals(1, parsedRecords.size)
        assertEquals(linkText, LinkLedgerExport.toRedactedJson(parsedRecords))

        val exportedOffload = entries.getValue(AcquisitionExport.FILE_OFFLOAD_LEDGER).toString(Charsets.UTF_8)
        val offloadObj = JSONObject(exportedOffload)
        assertEquals(HistoryOffloadLedgerExport.FORMAT_ID, offloadObj.getString("format"))
        assertEquals(1, offloadObj.getInt("attempt_count"))
        assertEquals(1, offloadObj.getJSONArray("attempts").length())
    }

    @Test
    fun bundleRefusesUnredactedIdentifierBeforeWritingAByte() = runBlocking {
        val cleanLink = fixtureLinkJson()
        val cleanOffload = fixtureOffloadJson()
        val poisonedStrings = listOf(
            cleanLink.replace("AA:XX:XX:XX:XX:FF", "AA:BB:CC:DD:EE:FF"),
            cleanLink.replace("AA:XX:XX:XX:XX:FF", "AA-BB-CC-DD-EE-FF"),
            cleanLink.replace("scenario-connect-1", "WHOOP 4A0123456"),
            cleanLink.replace("scenario-connect-1", "5A12345678"),
            // JSON unicode-escaped PII in values and keys must not bypass the leak gate.
            """{"format":"goose-link-ledger-v2","note":"AA\u003aBB\u003aCC\u003aDD\u003aEE\u003aFF"}""",
            """{"format":"goose-link-ledger-v2","note":"AA\u002dBB\u002dCC\u002dDD\u002dEE\u002dFF"}""",
            """{"format":"goose-link-ledger-v2","note":"WHOOP\u00204A0123456"}""",
            """{"format":"goose-link-ledger-v2","note":"\u0035A12345678"}""",
            """{"format":"goose-link-ledger-v2","AA\u003aBB\u003aCC\u003aDD\u003aEE\u003aFF":"v"}""",
            """{"format":"goose-link-ledger-v2","note":"first","note":"second"}""",
            """{"format":"goose-link-ledger-v2","note":/* comment */"text"}""",
            """{"format":"goose-link-ledger-v2","note":notJson}""",
            """{"format":"goose-link-ledger-v2","note":"bad\q"}""",
            """{"format":"goose-link-ledger-v2","note":"text",}""",
            """{"format":"goose-offload-ledger-v1"}""",
            """{"format":"goose-link-ledger-v2"}""" + '\u0000',
            // Trailing non-whitespace garbage or comments after a JSON object must be rejected as invalid JSON.
            "$cleanLink trailing-garbage",
            "$cleanLink /* comment */",
            "/* comment */ $cleanLink",
            "[]",
            "not valid json",
            "",
        )
        for (poisoned in poisonedStrings) {
            val baos = ByteArrayOutputStream()
            try {
                AcquisitionExport.writeZip(
                    out = baos,
                    rows = rowsFromLists(emptyList(), emptyList()),
                    toS = baseToS,
                    linkLedgerJson = { poisoned },
                    offloadLedgerJson = { cleanOffload },
                    appVersion = "1.0.0-test",
                    coverage = { emptyList() },
                )
                fail("Expected IllegalStateException for poisoned link ledger")
            } catch (_: IllegalStateException) {
                assertEquals("Zero bytes must be written on link-ledger rejection", 0, baos.size())
            }
        }

        val poisonedOffloads = listOf(
            cleanOffload.replace("device-1", "AA:BB:CC:DD:EE:FF"),
            cleanOffload.replace("device-1", "AA-BB-CC-DD-EE-FF"),
            cleanOffload.replace("device-1", "WHOOP 4A0123456"),
            cleanOffload.replace("device-1", "5A12345678"),
            """{"format":"goose-offload-ledger-v1","nested":["AA\u003aBB\u003aCC\u003aDD\u003aEE\u003aFF"]}""",
            """{"format":"goose-link-ledger-v2"}""",
            "$cleanOffload trailing-garbage",
            "{invalid",
            "",
        )
        for (poisoned in poisonedOffloads) {
            val baos = ByteArrayOutputStream()
            try {
                AcquisitionExport.writeZip(
                    out = baos,
                    rows = rowsFromLists(emptyList(), emptyList()),
                    toS = baseToS,
                    linkLedgerJson = { cleanLink },
                    offloadLedgerJson = { poisoned },
                    appVersion = "1.0.0-test",
                    coverage = { emptyList() },
                )
                fail("Expected IllegalStateException for poisoned offload ledger")
            } catch (_: IllegalStateException) {
                assertEquals("Zero bytes must be written on offload-ledger rejection", 0, baos.size())
            }
        }
        val privateDetail = "failed to read AA:BB:CC:DD:EE:FF"
        val failedSupplier = ByteArrayOutputStream()
        try {
            AcquisitionExport.writeZip(
                out = failedSupplier,
                rows = rowsFromLists(emptyList(), emptyList()),
                toS = baseToS,
                linkLedgerJson = { throw IOException(privateDetail) },
                offloadLedgerJson = null,
                appVersion = "1.0.0-test",
                coverage = { emptyList() },
            )
            fail("Expected an export failure")
        } catch (e: IllegalStateException) {
            assertEquals(0, failedSupplier.size())
            assertFalse(e.stackTraceToString().contains(privateDetail))
        }

        // Unredacted identifier in appVersion and out-of-range window bounds must also reject with 0 bytes.
        for (badApp in listOf("1.0-AA:BB:CC:DD:EE:FF", "1.0-WHOOP 4A0123456")) {
            val baos = ByteArrayOutputStream()
            try {
                AcquisitionExport.writeZip(
                    out = baos,
                    rows = rowsFromLists(emptyList(), emptyList()),
                    toS = baseToS,
                    linkLedgerJson = { cleanLink },
                    offloadLedgerJson = { cleanOffload },
                    appVersion = badApp,
                    coverage = { emptyList() },
                )
                fail("Expected IllegalStateException for poisoned appVersion '$badApp'")
            } catch (_: IllegalStateException) {
                assertEquals("Zero bytes must be written on appVersion rejection", 0, baos.size())
            }
        }
        for (badToS in listOf(Long.MIN_VALUE, Long.MAX_VALUE)) {
            val baos = ByteArrayOutputStream()
            try {
                AcquisitionExport.writeZip(
                    out = baos,
                    rows = rowsFromLists(emptyList(), emptyList()),
                    toS = badToS,
                    linkLedgerJson = { cleanLink },
                    offloadLedgerJson = { cleanOffload },
                    appVersion = "1.0.0-test",
                    coverage = { emptyList() },
                )
                fail("Expected IllegalArgumentException for out-of-range toS=$badToS")
            } catch (_: IllegalArgumentException) {
                assertEquals("Zero bytes must be written on invalid window rejection", 0, baos.size())
            }
        }
        // Valid JSON with surrounding RFC 8259 whitespace must still be accepted cleanly.
        val paddedOut = ByteArrayOutputStream()
        AcquisitionExport.writeZip(
            out = paddedOut,
            rows = rowsFromLists(emptyList(), emptyList()),
            toS = baseToS,
            linkLedgerJson = { "  $cleanLink \r\n\t " },
            offloadLedgerJson = { "\n$cleanOffload\n" },
            appVersion = "1.0.0-test",
            coverage = { emptyList() },
        )
        assertTrue(paddedOut.size() > 0)
    }

    @Test
    fun bundleTextCarriesNoIdentifier() = runBlocking {
        // Even if the backing deviceId is MAC-shaped, rows carry no deviceId column and bundle has zero leaks.
        val macDeviceId = "AA:BB:CC:DD:EE:FF"
        val scopedRows = object : AcquisitionRows {
            private val backing = mapOf(
                macDeviceId to listOf(
                    HrTimedRow(baseFromS + 5L, 64, TsStorageSource.STRAP_CLOCK_RAW.wireTag, null, false),
                ),
            )

            override suspend fun hr(from: Long, to: Long, limit: Int): List<HrTimedRow> =
                backing.getValue(macDeviceId).filter { it.ts in from until to }.take(limit)

            override suspend fun rr(from: Long, to: Long, limit: Int): List<RrTimedRow> =
                if (baseFromS + 5L in from until to) {
                    listOf(RrTimedRow(baseFromS + 5L, 900, TsStorageSource.STRAP_CLOCK_RAW.wireTag, null))
                } else {
                    emptyList()
                }
        }
        val baos = ByteArrayOutputStream()
        AcquisitionExport.writeZip(
            out = baos,
            rows = scopedRows,
            toS = baseToS,
            linkLedgerJson = ::fixtureLinkJson,
            offloadLedgerJson = ::fixtureOffloadJson,
            appVersion = "1.0.0-test",
            coverage = { emptyList() },
        )
        val entries = unzipOrdered(baos.toByteArray())
        for ((name, bytes) in entries) {
            val text = bytes.toString(Charsets.UTF_8)
            assertTrue("$name failed LinkLedgerRedactor leak scan", LinkLedgerRedactor.findPiiLeaks(text).isEmpty())
            assertFalse("$name leaked MAC deviceId", text.contains(macDeviceId))
        }
        val csvHeader = entries.getValue(AcquisitionExport.FILE_CSV).toString(Charsets.UTF_8).lineSequence().first()
        assertFalse("CSV header must not contain deviceId", csvHeader.contains("device"))
    }

    @Test
    fun manifestDigestsMatchEntriesAndBundleIsDeterministic() = runBlocking {
        val hr = listOf(
            HrTimedRow(baseFromS + 10L, 61, TsStorageSource.STRAP_CLOCK_RAW.wireTag, null, false),
            HrTimedRow(baseFromS + 10L, 63, TsStorageSource.PHONE_RECEIPT.wireTag, (baseFromS + 10L) * 1_000L + 5L, true),
            HrTimedRow(baseFromS + 20L, 65, TsStorageSource.UNKNOWN_LEGACY.wireTag, null, false),
        )
        val rr = listOf(
            RrTimedRow(baseFromS + 10L, 880, TsStorageSource.STRAP_CLOCK_RAW.wireTag, null),
            RrTimedRow(baseFromS + 20L, 890, TsStorageSource.IMPORTED.wireTag, null),
        )

        val out1 = ByteArrayOutputStream()
        val res1 = AcquisitionExport.writeZip(
            out = out1,
            rows = rowsFromLists(hr, rr),
            toS = baseToS,
            linkLedgerJson = ::fixtureLinkJson,
            offloadLedgerJson = ::fixtureOffloadJson,
            appVersion = "1.0.0-test",
            coverage = { emptyList() },
        )
        val out2 = ByteArrayOutputStream()
        val res2 = AcquisitionExport.writeZip(
            out = out2,
            rows = rowsFromLists(hr, rr),
            toS = baseToS,
            linkLedgerJson = ::fixtureLinkJson,
            offloadLedgerJson = ::fixtureOffloadJson,
            appVersion = "1.0.0-test",
            coverage = { emptyList() },
        )

        val bytes1 = out1.toByteArray()
        val bytes2 = out2.toByteArray()
        assertArrayEquals("Two runs with identical inputs must produce byte-identical ZIPs", bytes1, bytes2)
        assertEquals(res1, res2)

        // ZIP output must remain byte-identical across different JVM default timezones.
        val prevTz = TimeZone.getDefault()
        try {
            for (tzId in listOf("UTC", "America/New_York", "Asia/Singapore")) {
                TimeZone.setDefault(TimeZone.getTimeZone(tzId))
                val tzOut = ByteArrayOutputStream()
                AcquisitionExport.writeZip(
                    out = tzOut,
                    rows = rowsFromLists(hr, rr),
                    toS = baseToS,
                    linkLedgerJson = ::fixtureLinkJson,
                    offloadLedgerJson = ::fixtureOffloadJson,
                    appVersion = "1.0.0-test",
                    coverage = { emptyList() },
                )
                assertArrayEquals("ZIP bytes must not vary under timezone $tzId", bytes1, tzOut.toByteArray())
            }
        } finally {
            TimeZone.setDefault(prevTz)
        }

        val entries = unzipOrdered(bytes1)
        assertEquals(
            readResource("acquisition_export/schema.json"),
            entries.getValue(AcquisitionExport.FILE_SCHEMA).toString(Charsets.UTF_8),
        )
        ZipInputStream(ByteArrayInputStream(bytes1)).use { zip ->
            for (name in entries.keys) {
                val entry = zip.nextEntry ?: throw AssertionError("Missing ZIP entry $name")
                assertEquals(name, entry.name)
                assertEquals("ZIP timestamp for $name", 0L, entry.time)
            }
        }
        val manifest = JSONObject(entries.getValue(AcquisitionExport.FILE_MANIFEST).toString(Charsets.UTF_8))
        assertEquals(AcquisitionExport.FORMAT_ID, manifest.getString("format"))
        assertEquals(2, manifest.getInt("schema_version"))
        assertEquals(AcquisitionExport.SCHEMA_VERSION, manifest.getInt("schema_version"))
        assertEquals("1.0.0-test", manifest.getString("app_version"))
        assertTrue("coverage must be JSON array (never null)", manifest.has("coverage") && !manifest.isNull("coverage"))
        assertEquals(0, manifest.getJSONArray("coverage").length())
        assertEquals(0L, manifest.getLong("unexported_pruned_count"))
        assertFalse("manifest must not include wall-clock generated_at", manifest.has("generated_at"))

        val window = manifest.getJSONObject("window")
        assertEquals(baseFromS, window.getLong("from_unix_s"))
        assertEquals(baseToS, window.getLong("to_unix_s"))

        val filesObj = manifest.getJSONObject("files")
        assertEquals(entries.keys - AcquisitionExport.FILE_MANIFEST, filesObj.keys().asSequence().toSet())
        for (name in listOf(
            AcquisitionExport.FILE_CSV,
            AcquisitionExport.FILE_LEDGER,
            AcquisitionExport.FILE_OFFLOAD_LEDGER,
            AcquisitionExport.FILE_SCHEMA,
        )) {
            val raw = entries.getValue(name)
            val entryMeta = filesObj.getJSONObject(name)
            assertEquals("Byte count mismatch for $name", raw.size.toLong(), entryMeta.getLong("bytes"))
            assertEquals("SHA-256 mismatch for $name", sha256Hex(raw), entryMeta.getString("sha256"))
        }

        val counts = manifest.getJSONObject("counts")
        val tsSourceCounts = manifest.getJSONObject("ts_source_counts")
        val byStream = entries.getValue(AcquisitionExport.FILE_CSV).toString(Charsets.UTF_8)
            .lineSequence().drop(1).filter { it.isNotEmpty() }.map { it.split(',') }.groupBy { it[2] }
        assertEquals(byStream.keys, counts.keys().asSequence().toSet())
        assertEquals(byStream.keys, tsSourceCounts.keys().asSequence().toSet())
        for ((stream, records) in byStream) {
            val expected = records.groupingBy { it[5] }.eachCount()
            val actual = tsSourceCounts.getJSONObject(stream)
            assertEquals(expected, actual.keys().asSequence().associateWith { actual.getInt(it) })
            assertEquals(records.size, counts.getInt(stream))
        }

        // Deterministic UTC filename check.
        assertEquals("goose-acquisition-20270115-080000.zip", AcquisitionExport.fileName(1_800_000_000_000L))
    }

    @Test
    fun emptyTwentyFourHourWindowProducesHeaderOnlyAndValidBundle() = runBlocking {
        val baos = ByteArrayOutputStream()
        val result = AcquisitionExport.writeZip(
            out = baos,
            rows = rowsFromLists(emptyList(), emptyList()),
            toS = baseToS,
            linkLedgerJson = ::fixtureLinkJson,
            offloadLedgerJson = ::fixtureOffloadJson,
            appVersion = "1.0.0-test",
            coverage = { emptyList() },
        )
        assertEquals(0, result.csv.hr)
        assertEquals(0, result.csv.hrAlt)
        assertEquals(0, result.csv.rr)

        val entries = unzipOrdered(baos.toByteArray())
        val csvText = entries.getValue(AcquisitionExport.FILE_CSV).toString(Charsets.UTF_8)
        assertEquals("${AcquisitionExport.CSV_HEADER}\n", csvText)
        val schemaText = entries.getValue(AcquisitionExport.FILE_SCHEMA).toString(Charsets.UTF_8)
        RawBundleExport.validateSchemaAgainstCsv(schemaText, csvText)
        val manifest = JSONObject(entries.getValue(AcquisitionExport.FILE_MANIFEST).toString(Charsets.UTF_8))
        assertEquals(0, manifest.getJSONObject("counts").getInt("hr"))
        assertEquals(0, manifest.getJSONObject("counts").getInt("hr_alt"))
        assertEquals(0, manifest.getJSONObject("counts").getInt("rr"))
    }

    @Test
    fun omittedOffloadLedgerIsRecordedAsAbsent() = runBlocking {
        val baos = ByteArrayOutputStream()
        val result = AcquisitionExport.writeZip(
            out = baos,
            rows = rowsFromLists(emptyList(), emptyList()),
            toS = baseToS,
            linkLedgerJson = ::fixtureLinkJson,
            offloadLedgerJson = null,
            appVersion = "1.0.0-test",
            coverage = { emptyList() },
        )
        val entries = unzipOrdered(baos.toByteArray())
        assertFalse(entries.containsKey(AcquisitionExport.FILE_OFFLOAD_LEDGER))
        assertFalse(result.files.containsKey(AcquisitionExport.FILE_OFFLOAD_LEDGER))

        val manifest = JSONObject(entries.getValue(AcquisitionExport.FILE_MANIFEST).toString(Charsets.UTF_8))
        assertFalse(manifest.getJSONObject("files").has(AcquisitionExport.FILE_OFFLOAD_LEDGER))
        val ledgerFormats = manifest.getJSONObject("ledger_formats")
        assertEquals(LinkLedgerExport.FORMAT_ID, ledgerFormats.getString(AcquisitionExport.FILE_LEDGER))
        assertTrue(ledgerFormats.has(AcquisitionExport.FILE_OFFLOAD_LEDGER) && ledgerFormats.isNull(AcquisitionExport.FILE_OFFLOAD_LEDGER))
    }

    @Test
    fun exportOpensNoConnection() = runBlocking {
        val calls = ArrayList<URI>()
        val previous = ProxySelector.getDefault()
        ProxySelector.setDefault(
            object : ProxySelector() {
                override fun select(uri: URI): List<Proxy> {
                    calls.add(uri)
                    throw IOException("Network disabled in AcquisitionExportTest: $uri")
                }

                override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
                    if (uri != null) calls.add(uri)
                }
            },
        )
        try {
            val baos = ByteArrayOutputStream()
            AcquisitionExport.writeZip(
                out = baos,
                rows = rowsFromLists(
                    hr = listOf(HrTimedRow(baseFromS, 62, TsStorageSource.STRAP_CLOCK_RAW.wireTag, null, false)),
                    rr = listOf(RrTimedRow(baseFromS, 840, TsStorageSource.STRAP_CLOCK_RAW.wireTag, null)),
                ),
                toS = baseToS,
                linkLedgerJson = ::fixtureLinkJson,
                offloadLedgerJson = ::fixtureOffloadJson,
                appVersion = "1.0.0-test",
                coverage = { emptyList() },
            )
            assertTrue("Expected zero network calls, observed: $calls", calls.isEmpty())
        } finally {
            ProxySelector.setDefault(previous)
        }
    }

    @Test
    fun publishesAndReadsBackAnAcquisitionWithoutAndroidOrNativeStartup() = runBlocking {
        // The plain JVM runner cannot start the Android bridge. Exercise the exporter directly.
        val sampleTs = baseFromS + 42L
        val receiptMs = sampleTs * 1_000L + 12L
        val syntheticRows = rowsFromLists(
            hr = listOf(HrTimedRow(sampleTs, 63, TsStorageSource.STRAP_CLOCK_RAW.wireTag, null, false)),
            rr = listOf(RrTimedRow(sampleTs, 875, TsStorageSource.PHONE_RECEIPT.wireTag, receiptMs)),
        )

        val scratchDir = Files.createTempDirectory("goose-acq-export-test").toFile()
        try {
            // 1. Positive: export the two-row synthetic acquisition through ChosenDocument and open via consumer.
            var publishedBytes = ByteArray(0)
            val okDocument = ChosenDocument(
                directory = scratchDir,
                read = { ByteArrayInputStream(publishedBytes) },
                open = {
                    object : ByteArrayOutputStream() {
                        override fun close() {
                            super.close()
                            publishedBytes = toByteArray()
                        }
                    }
                },
            )
            val summary = okDocument.make {
                val staging = ByteArrayOutputStream()
                val res = AcquisitionExport.writeZip(
                    out = staging,
                    rows = syntheticRows,
                    toS = baseToS,
                    linkLedgerJson = ::fixtureLinkJson,
                    offloadLedgerJson = ::fixtureOffloadJson,
                    appVersion = "1.0.0-test",
                    coverage = { emptyList() },
                )
                staging.toByteArray() to res
            }
            assertEquals(1, summary.csv.hr)
            assertEquals(1, summary.csv.rr)
            assertTrue("Expected non-empty published ZIP archive", publishedBytes.isNotEmpty())

            val unzipped = unzipOrdered(publishedBytes)
            val schemaText = unzipped.getValue(AcquisitionExport.FILE_SCHEMA).toString(Charsets.UTF_8)
            val csvText = unzipped.getValue(AcquisitionExport.FILE_CSV).toString(Charsets.UTF_8)
            RawBundleExport.validateSchemaAgainstCsv(schemaText, csvText)

            val csvRows = csvText.lineSequence().drop(1).filter { it.isNotEmpty() }.toList()
            assertEquals(2, csvRows.size)
            assertEquals("$sampleTs,2027-01-15T08:00:42Z,hr,63,,strap-clock-raw,", csvRows[0])
            assertEquals("$sampleTs,2027-01-15T08:00:42Z,rr,,875,phone-receipt,$receiptMs", csvRows[1])

            // 2. Negative control: inject an OutputStream write failure; exporter reports an explicit IOException
            //    and publishes zero incomplete deliverable bytes.
            val failedDeliverable = ByteArrayOutputStream()
            var opens = 0
            val failingDocument = ChosenDocument(
                directory = scratchDir,
                read = { ByteArrayInputStream(failedDeliverable.toByteArray()) },
                open = {
                    // A real provider truncates on open. Fail after a partial write, then allow rollback.
                    failedDeliverable.reset()
                    if (++opens > 1) failedDeliverable else object : OutputStream() {
                        override fun write(b: Int) {
                            failedDeliverable.write(b)
                            throw IOException("simulated output sink write failure")
                        }
                    }
                },
            )
            try {
                failingDocument.make {
                    val staging = ByteArrayOutputStream()
                    val res = AcquisitionExport.writeZip(
                        out = staging,
                        rows = syntheticRows,
                        toS = baseToS,
                        linkLedgerJson = ::fixtureLinkJson,
                        offloadLedgerJson = ::fixtureOffloadJson,
                        appVersion = "1.0.0-test",
                        coverage = { emptyList() },
                    )
                    staging.toByteArray() to res
                }
                fail("Expected IOException when output stream fails during publication")
            } catch (expected: IOException) {
                assertTrue(expected.message.orEmpty().contains("simulated output sink write failure"))
                assertEquals("The partial document was reopened for rollback", 2, opens)
                assertEquals("Failing export must publish zero incomplete bytes", 0, failedDeliverable.size())
            }
        } finally {
            scratchDir.deleteRecursively()
        }
    }
}
