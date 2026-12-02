package com.noop.data.raw

import com.noop.ble.ClockRef
import com.noop.protocol.Crc
import com.noop.protocol.decodeHistorical
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

/**
 * Deterministic raw bundle export -> import -> re-export round-trip proof (issue #65).
 *
 * Uses committed synthetic WHOOP fixtures + synthetic raw MAC/serial identifiers to prove:
 * 1. `manifest.json` records accurate SHA-256 digests and counts for every emitted file.
 * 2. `frames.jsonl.gz` decompresses to valid NOOP/whoop-rs capture JSONL lines.
 * 3. `schema.json` declares Open mHealth `unit`, `scale`, `conversion_id`, and `evidence_tier`
 *    for every column and matches `decoded.csv` headers 1:1.
 * 4. `exportSession -> importBundle (into fresh store) -> exportSession` is BYTE-EQUAL across
 *    all four files (both in-memory and written to disk).
 * 5. Raw MAC addresses and WHOOP serials are redacted and never leak in any emitted file.
 */
class RawBundleExportRoundTripTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun hex(s: String): ByteArray =
        ByteArray(s.length / 2) { ((s[it * 2].digitToInt(16) shl 4) or s[it * 2 + 1].digitToInt(16)).toByte() }

    private fun putU32(f: ByteArray, off: Int, v: Long) {
        for (k in 0..3) f[off + k] = ((v shr (8 * k)) and 0xFF).toByte()
    }

    private fun whoop5SyntheticFrame(seq: Int): ByteArray {
        val f = ByteArray(40)
        f[0] = 0xAA.toByte()
        f[1] = 0x01
        val decl = f.size - 8
        f[2] = (decl and 0xFF).toByte()
        f[3] = ((decl shr 8) and 0xFF).toByte()
        f[8] = 47
        f[9] = 1
        f[11] = (seq and 0xFF).toByte()
        val h = Crc.crc16Modbus(f, 0, 6)
        f[6] = (h and 0xFF).toByte()
        f[7] = ((h shr 8) and 0xFF).toByte()
        putU32(f, f.size - 4, Crc.crc32(f, 8, f.size - 4))
        return f
    }

    /** Committed synthetic/test-vector WHOOP 4 v25 records (identical to Whoop4HistoricalV25Test). */
    private val whoop4V25Frames = listOf(
        "aa50000c2f1900006800007dff2a6a20430900433103007e026502ba026c022eff70f996f879fad6fd8300d6017e0267027201be00290258030e05c507f00c030ead11cb15791500d2553c9003000000d6393716",
        "aa50000c2f1900016800007eff2a6a283e0900a0ad03007a0e880698018bfff5fb61eee9f2a7fa2bfe1af5fdf618fdf0f9c2fb0804510a14046a004dffd0ff6dfdddfd670183014e071a3f9003000000587bbabf",
        "aa50000c2f1900026800007fff2a6a38390900729103003608a2fd0104850d4f1bd21aa60f080d850edb116b0f160b7d063f06ab04d5041704a4045f04f003f5ffd7ff7efe73ffa8b2333e9003010000fa54e5e9",
    ).map { hex(it) }

    private suspend fun seedSyntheticSession(outbox: RawOutboxStore) {
        val v25Ts0 = decodeHistorical(whoop4V25Frames[0], com.noop.protocol.DeviceFamily.WHOOP4)!!["unix"] as Long
        val v25Ts2 = decodeHistorical(whoop4V25Frames[2], com.noop.protocol.DeviceFamily.WHOOP4)!!["unix"] as Long

        // Intentionally embed raw synthetic MAC + WHOOP serial to prove redaction everywhere.
        val rawDeviceId = "whoop-AA:BB:CC:DD:EE:FF"
        outbox.enqueueRawBatch(
            RawBatchMeta(
                batchId = "hist-whoop-AA:BB:CC:DD:EE:FF-100",
                deviceId = rawDeviceId,
                clockRef = ClockRef(device = v25Ts0.toInt(), wall = v25Ts0.toInt()),
                clockOffsetMs = 0L,
                capturedAt = v25Ts2 + 10L,
                startTs = v25Ts0,
                endTs = v25Ts2,
                frameCount = whoop4V25Frames.size,
                byteSize = whoop4V25Frames.sumOf { it.size },
                family = "whoop4",
            ),
            whoop4V25Frames,
        )

        val mgFrames = listOf(whoop5SyntheticFrame(1), whoop5SyntheticFrame(2))
        outbox.enqueueRawBatch(
            RawBatchMeta(
                batchId = "hist-WHOOP 4B1234567-200",
                deviceId = rawDeviceId,
                clockRef = ClockRef(device = v25Ts2.toInt() + 100, wall = v25Ts2.toInt() + 105),
                clockOffsetMs = 5_000L,
                capturedAt = v25Ts2 + 120L,
                startTs = v25Ts2 + 100L,
                endTs = v25Ts2 + 105L,
                frameCount = mgFrames.size,
                byteSize = mgFrames.sumOf { it.size },
                family = "whoop5",
            ),
            mgFrames,
        )
        outbox.markRawBatchSynced("hist-whoop-AA:BB:CC:DD:EE:FF-100", at = v25Ts2 + 60L)
    }

    @Test
    fun exportImportReExportIsByteEqualAndPreservesRedaction() = runBlocking {
        val source = InMemoryRawOutbox()
        seedSyntheticSession(source)

        val rawSessionId = "session-AA:BB:CC:DD:EE:FF-WHOOP 4B1234567"
        val firstExport = RawBundleExport.exportSession(source, sessionId = rawSessionId)

        // 1. All 4 files exist and have zero PII leaks.
        assertEquals(RawBundleExport.ALL_FILES.toSet(), firstExport.files.keys)
        assertTrue(
            "bundle must contain zero raw MACs or serials",
            RawBundleExport.findPiiLeaks(firstExport.files).isEmpty(),
        )
        for ((name, bytes) in firstExport.files) {
            val text = if (name.endsWith(".gz")) {
                String(RawOutboxCodec.gunzip(bytes), Charsets.UTF_8)
            } else {
                String(bytes, Charsets.UTF_8)
            }
            assertFalse("$name leaked raw MAC", text.contains("AA:BB:CC:DD:EE:FF"))
            assertFalse("$name leaked raw serial", text.contains("WHOOP 4B1234567"))
        }

        // 2. Verify manifest.json hashes & counts.
        val manifest = JSONObject(String(firstExport.manifestJson, Charsets.UTF_8))
        assertEquals(RawBundleExport.FORMAT_ID, manifest.getString("format"))
        assertEquals("session-AA:XX:XX:XX:XX:FF-WHOOP <serial>", manifest.getString("session_id"))
        assertEquals("whoop-AA:XX:XX:XX:XX:FF", manifest.getString("device_id"))
        val counts = manifest.getJSONObject("counts")
        assertEquals(2, counts.getInt("batches"))
        assertEquals(5, counts.getInt("frames"))
        assertEquals(3, counts.getInt("decoded_rows"))
        assertEquals(3, counts.getJSONObject("streams").getInt("gravity"))

        // 3. Verify frames.jsonl.gz lines follow NOOP/whoop-rs capture JSONL schema.
        val jsonlLines = String(RawOutboxCodec.gunzip(firstExport.framesJsonlGz), Charsets.UTF_8)
            .lineSequence().filter { it.isNotBlank() }.toList()
        assertEquals(5, jsonlLines.size)
        val firstLine = JSONObject(jsonlLines[0])
        assertTrue(firstLine.has("captured_at_ms"))
        assertEquals("session-AA:XX:XX:XX:XX:FF-WHOOP <serial>", firstLine.getString("session_id"))
        assertEquals(RawBundleExport.WHOOP4_DATA_CHAR_UUID, firstLine.getString("characteristic"))
        assertEquals("HISTORICAL_DATA", firstLine.getString("type_name"))
        assertTrue(firstLine.getBoolean("crc_ok"))
        assertTrue(firstLine.getBoolean("offload"))
        assertEquals(84, firstLine.getInt("size"))
        assertTrue(firstLine.has("parsed"))
        assertTrue(firstLine.getString("hex").startsWith("aa50000c2f19"))

        // 4. Verify schema.json Open mHealth vocabulary & 1:1 match with decoded.csv headers.
        val schemaText = String(firstExport.schemaJson, Charsets.UTF_8)
        val decodedCsvText = String(firstExport.decodedCsv, Charsets.UTF_8)
        RawBundleExport.validateSchemaAgainstCsv(schemaText, decodedCsvText)
        val schemaObj = JSONObject(schemaText)
        assertEquals("open-mhealth", schemaObj.getString("vocabulary"))
        assertEquals(18, schemaObj.getJSONArray("columns").length())

        // 5. Write to disk -> read from disk -> import into fresh outbox -> re-export -> BYTE-EQUAL!
        val bundleDir = tempFolder.newFolder("bundle-roundtrip")
        firstExport.writeTo(bundleDir)
        val loadedFromDisk = RawBundle.readFrom(bundleDir)

        val destination = InMemoryRawOutbox()
        val imported = RawBundleExport.importBundle(loadedFromDisk, destination)
        assertEquals(2, imported.batches.size)
        assertEquals(5, imported.frameCount)
        assertEquals(3, imported.decodedRowCount)

        val secondExport = RawBundleExport.exportSession(destination, sessionId = imported.sessionId)
        for (name in RawBundleExport.ALL_FILES) {
            assertArrayEquals(
                "export -> import -> re-export must be byte-equal for $name",
                firstExport.files.getValue(name),
                secondExport.files.getValue(name),
            )
        }
        assertTrue("whole bundle contentEquals", firstExport.contentEquals(secondExport))
    }

    @Test
    fun redactionIsIdempotentAcrossIdentifierShapes() {
        val samples = listOf(
            "whoop-AA:BB:CC:DD:EE:FF",
            "whoop-11-22-33-44-55-66",
            "WHOOP 4B9876543",
            "whoop-4B9876543",
            "my-whoop",
        )
        for (s in samples) {
            val once = RawBundleExport.redactIdentifier(s)
            val twice = RawBundleExport.redactIdentifier(once)
            assertEquals("redaction must be idempotent for '$s'", once, twice)
        }
    }

    @Test
    fun importRejectsTamperedContentAndSchemaMismatch() = runBlocking {
        val source = InMemoryRawOutbox()
        seedSyntheticSession(source)
        val valid = RawBundleExport.exportSession(source, sessionId = "sess-1")

        // Mutate one byte of decoded.csv -> SHA-256 check in importBundle must reject it.
        val tamperedCsv = valid.decodedCsv.copyOf().also { it[it.size - 1] = 'X'.code.toByte() }
        val tamperedBundle = RawBundle(valid.files + (RawBundleExport.FILE_DECODED_CSV to tamperedCsv))
        try {
            RawBundleExport.importBundle(tamperedBundle, InMemoryRawOutbox())
            fail("Expected IOException for tampered decoded.csv")
        } catch (_: IOException) {
            // expected
        }

        // Schema header mismatch must fail loudly.
        try {
            RawBundleExport.validateSchemaAgainstCsv(
                String(valid.schemaJson, Charsets.UTF_8),
                "wrong_col1,wrong_col2\n1,2\n",
            )
            fail("Expected IllegalArgumentException for CSV header / schema mismatch")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
