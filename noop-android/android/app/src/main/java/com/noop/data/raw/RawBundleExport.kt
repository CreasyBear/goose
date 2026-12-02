package com.noop.data.raw

import com.noop.ble.ClockRef
import com.noop.ble.WhoopBleClient
import com.noop.core.CsvFormat
import com.noop.data.StreamBatch
import com.noop.protocol.BackfillCaptureJsonl
import com.noop.protocol.BackfillCaptureRecord
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import com.noop.protocol.extractHistoricalStreams
import com.noop.protocol.toHexLower
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor

/**
 * Deterministic four-file raw telemetry export bundle (issue #65):
 * - [FILE_MANIFEST] (`manifest.json`): SHA-256 digests, byte sizes, counts, and per-batch metadata.
 * - [FILE_FRAMES] (`frames.jsonl.gz`): deterministic RFC 1952 gzip over NOOP/whoop-rs capture JSONL lines.
 * - [FILE_DECODED_CSV] (`decoded.csv`): canonical long-format decoded sensor stream CSV.
 * - [FILE_SCHEMA] (`schema.json`): Open mHealth-aligned column schema (`unit`, `scale`,
 *   `conversion_id`, `evidence_tier`) checked 1:1 against [FILE_DECODED_CSV] headers.
 */
data class RawBundle(
    val files: Map<String, ByteArray>,
) {
    val manifestJson: ByteArray get() = files.getValue(RawBundleExport.FILE_MANIFEST)
    val framesJsonlGz: ByteArray get() = files.getValue(RawBundleExport.FILE_FRAMES)
    val decodedCsv: ByteArray get() = files.getValue(RawBundleExport.FILE_DECODED_CSV)
    val schemaJson: ByteArray get() = files.getValue(RawBundleExport.FILE_SCHEMA)

    fun writeTo(dir: File) {
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("Failed to create export bundle directory: ${dir.absolutePath}")
        }
        for ((name, bytes) in files.entries.sortedBy { it.key }) {
            File(dir, name).writeBytes(bytes)
        }
    }

    fun contentEquals(other: RawBundle): Boolean {
        if (files.keys != other.files.keys) return false
        return files.all { (name, bytes) -> bytes.contentEquals(other.files[name]) }
    }

    companion object {
        fun readFrom(dir: File): RawBundle {
            val map = LinkedHashMap<String, ByteArray>()
            for (name in RawBundleExport.ALL_FILES) {
                val f = File(dir, name)
                if (!f.isFile) throw IOException("Missing required bundle file: $name")
                map[name] = f.readBytes()
            }
            return RawBundle(map)
        }
    }
}

/** Result summary of importing a [RawBundle] into a [RawOutboxStore]. */
data class ImportedBundle(
    val sessionId: String,
    val deviceId: String,
    val batches: List<RawBatchMeta>,
    val frameCount: Int,
    val decodedRowCount: Int,
)

/** Open mHealth-aligned column specification for `schema.json` and exported sensor CSVs. */
data class SchemaColumnSpec(
    val name: String,
    val type: String,
    val nullable: Boolean,
    val unit: String,
    val scale: Double,
    val conversionId: String,
    val evidenceTier: String,
    val omhSchemaId: String?,
    val description: String,
)

/**
 * Deterministic raw bundle exporter and importer (issue #65).
 *
 * Guarantees:
 * 1. **Determinism**: identical outbox contents + `sessionId` always produce byte-equal
 *    `manifest.json`, `frames.jsonl.gz`, `decoded.csv`, and `schema.json` (no wall-clock timestamps,
 *    fixed GZIP header with zero mtime, canonical JSON key ordering, stable row sorting).
 * 2. **Round-trip fidelity**: `exportSession -> importBundle -> exportSession` produces byte-equal
 *    output across all four files.
 * 3. **Identifier redaction**: raw MAC addresses and WHOOP serial numbers are idempotently redacted
 *    before serialization and verified leak-free on both export and import.
 */
object RawBundleExport {
    const val FORMAT_ID = "goose-raw-bundle-v1"
    const val SCHEMA_VERSION = 1

    const val FILE_MANIFEST = "manifest.json"
    const val FILE_FRAMES = "frames.jsonl.gz"
    const val FILE_DECODED_CSV = "decoded.csv"
    const val FILE_SCHEMA = "schema.json"

    val ALL_FILES = listOf(FILE_DECODED_CSV, FILE_FRAMES, FILE_MANIFEST, FILE_SCHEMA)
    private val HASHED_FILES = listOf(FILE_DECODED_CSV, FILE_FRAMES, FILE_SCHEMA)

    const val WHOOP4_DATA_CHAR_UUID = "61080005-8d6d-82b8-614a-1c8cb0f8dcc6"
    const val WHOOP5_DATA_CHAR_UUID = "fd4b0005-cce1-4033-93ce-002d5875f58a"

    private val RAW_COLON_MAC = Regex("([0-9A-Fa-f]{2})(?::[0-9A-Fa-f]{2}){4}:([0-9A-Fa-f]{2})")
    private val RAW_HYPHEN_MAC = Regex("([0-9A-Fa-f]{2})(?:-[0-9A-Fa-f]{2}){4}-([0-9A-Fa-f]{2})")
    private val RAW_WHOOP_SERIAL = Regex("WHOOP (\\d[0-9A-Za-z]{5,})")
    private val RAW_ADOPTED_WHOOP_ID = Regex("whoop-([0-9A-Za-z]{2})([0-9A-Za-z]{4,})(?![0-9A-Za-z:])")

    private val LEAK_COLON_MAC = Regex("[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}")
    private val LEAK_HYPHEN_MAC = Regex("[0-9A-Fa-f]{2}-[0-9A-Fa-f]{2}-[0-9A-Fa-f]{2}-[0-9A-Fa-f]{2}-[0-9A-Fa-f]{2}-[0-9A-Fa-f]{2}")
    private val LEAK_WHOOP_SERIAL = Regex("WHOOP (\\d[0-9A-Za-z]{5,})")

    private val UTC_FMT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            .withZone(ZoneOffset.UTC)

    /**
     * Canonical 18-column decoded sensor CSV schema aligned with NOOP's `RawSensorExport` and
     * annotated with Open mHealth vocabulary (`unit`, `scale`, `conversion_id`, `evidence_tier`,
     * `omh_schema_id`).
     */
    val CSV_COLUMNS: List<SchemaColumnSpec> = listOf(
        SchemaColumnSpec(
            name = "unix_s",
            type = "integer",
            nullable = false,
            unit = "s",
            scale = 1.0,
            conversionId = "whoop_ts_to_unix_s_v1",
            evidenceTier = "wire_verified",
            omhSchemaId = "omh:time-frame:1.0",
            description = "Wall-clock sample timestamp in Unix epoch seconds (UTC).",
        ),
        SchemaColumnSpec(
            name = "iso_utc",
            type = "string",
            nullable = false,
            unit = "ISO-8601",
            scale = 1.0,
            conversionId = "unix_s_to_iso8601_utc_v1",
            evidenceTier = "derived_deterministic",
            omhSchemaId = "omh:date-time:1.0",
            description = "UTC timestamp formatted as yyyy-MM-dd'T'HH:mm:ss'Z'.",
        ),
        SchemaColumnSpec(
            name = "stream",
            type = "string",
            nullable = false,
            unit = "categorical",
            scale = 1.0,
            conversionId = "noop_stream_discriminator_v1",
            evidenceTier = "wire_verified",
            omhSchemaId = "omh:modality:1.0",
            description = "Decoded sensor stream discriminator (hr, rr, gravity, steps, ppghr, spo2, skintemp, resp, band_sleep_state, event).",
        ),
        SchemaColumnSpec(
            name = "hr_bpm",
            type = "integer",
            nullable = true,
            unit = "beats/min",
            scale = 1.0,
            conversionId = "whoop_hr_u8_bpm_v1",
            evidenceTier = "wire_verified",
            omhSchemaId = "omh:heart-rate:2.0",
            description = "Strap-reported heart rate in beats per minute.",
        ),
        SchemaColumnSpec(
            name = "rr_ms",
            type = "integer",
            nullable = true,
            unit = "ms",
            scale = 1.0,
            conversionId = "whoop_rr_u16_ms_v1",
            evidenceTier = "wire_verified",
            omhSchemaId = "omh:rr-interval:1.0",
            description = "Inter-beat R-R interval in milliseconds.",
        ),
        SchemaColumnSpec(
            name = "grav_x",
            type = "number",
            nullable = true,
            unit = "g",
            scale = 0.00006103515625,
            conversionId = "whoop_gravity_i16_div16384_g_v1",
            evidenceTier = "wire_verified",
            omhSchemaId = "omh:acceleration:1.0",
            description = "Gravity vector X component in standard g (raw i16 LE / 16384).",
        ),
        SchemaColumnSpec(
            name = "grav_y",
            type = "number",
            nullable = true,
            unit = "g",
            scale = 0.00006103515625,
            conversionId = "whoop_gravity_i16_div16384_g_v1",
            evidenceTier = "wire_verified",
            omhSchemaId = "omh:acceleration:1.0",
            description = "Gravity vector Y component in standard g (raw i16 LE / 16384).",
        ),
        SchemaColumnSpec(
            name = "grav_z",
            type = "number",
            nullable = true,
            unit = "g",
            scale = 0.00006103515625,
            conversionId = "whoop_gravity_i16_div16384_g_v1",
            evidenceTier = "wire_verified",
            omhSchemaId = "omh:acceleration:1.0",
            description = "Gravity vector Z component in standard g (raw i16 LE / 16384).",
        ),
        SchemaColumnSpec(
            name = "step_counter",
            type = "integer",
            nullable = true,
            unit = "count",
            scale = 1.0,
            conversionId = "whoop_step_counter_u32_v1",
            evidenceTier = "wire_verified",
            omhSchemaId = "omh:step-count:2.0",
            description = "Cumulative strap step counter.",
        ),
        SchemaColumnSpec(
            name = "ppg_bpm",
            type = "integer",
            nullable = true,
            unit = "beats/min",
            scale = 1.0,
            conversionId = "noop_v26_ppg_autocorr_bpm_v1",
            evidenceTier = "derived_experimental",
            omhSchemaId = "omh:heart-rate:2.0",
            description = "Autocorrelation-derived heart rate from v26 optical PPG waveform.",
        ),
        SchemaColumnSpec(
            name = "ppg_conf",
            type = "number",
            nullable = true,
            unit = "ratio",
            scale = 1.0,
            conversionId = "noop_v26_ppg_autocorr_conf_v1",
            evidenceTier = "derived_experimental",
            omhSchemaId = "omh:unit-value:1.0",
            description = "Normalized autocorrelation confidence (0..1) for ppg_bpm.",
        ),
        SchemaColumnSpec(
            name = "spo2_red",
            type = "integer",
            nullable = true,
            unit = "adc_counts",
            scale = 1.0,
            conversionId = "whoop_spo2_red_raw_adc_v1",
            evidenceTier = "raw_uncalibrated",
            omhSchemaId = "omh:oxygen-saturation:2.0",
            description = "Uncalibrated red optical channel ADC reading.",
        ),
        SchemaColumnSpec(
            name = "spo2_ir",
            type = "integer",
            nullable = true,
            unit = "adc_counts",
            scale = 1.0,
            conversionId = "whoop_spo2_ir_raw_adc_v1",
            evidenceTier = "raw_uncalibrated",
            omhSchemaId = "omh:oxygen-saturation:2.0",
            description = "Uncalibrated infrared optical channel ADC reading.",
        ),
        SchemaColumnSpec(
            name = "skintemp_raw",
            type = "integer",
            nullable = true,
            unit = "degC",
            scale = 0.01,
            conversionId = "whoop_skintemp_centi_degc_v1",
            evidenceTier = "wire_verified",
            omhSchemaId = "omh:body-temperature:4.0",
            description = "Raw skin temperature integer in centi-degrees Celsius (degC = raw * 0.01).",
        ),
        SchemaColumnSpec(
            name = "resp_raw",
            type = "integer",
            nullable = true,
            unit = "breaths/min",
            scale = 1.0,
            conversionId = "whoop_resp_raw_v1",
            evidenceTier = "raw_uncalibrated",
            omhSchemaId = "omh:respiratory-rate:2.0",
            description = "Raw strap respiration channel encoding.",
        ),
        SchemaColumnSpec(
            name = "band_sleep_state",
            type = "integer",
            nullable = true,
            unit = "enum_code",
            scale = 1.0,
            conversionId = "whoop_v18_sleep_state_nibble_v1",
            evidenceTier = "wire_verified",
            omhSchemaId = "omh:sleep-episode:1.0",
            description = "Strap-reported sleep state nibble (0=wake, 1=still, 2=asleep, 3=up).",
        ),
        SchemaColumnSpec(
            name = "event_kind",
            type = "string",
            nullable = true,
            unit = "categorical",
            scale = 1.0,
            conversionId = "whoop_event_kind_v1",
            evidenceTier = "wire_verified",
            omhSchemaId = "omh:annotation:1.0",
            description = "Discrete strap event type identifier.",
        ),
        SchemaColumnSpec(
            name = "event_payload",
            type = "string",
            nullable = true,
            unit = "json",
            scale = 1.0,
            conversionId = "noop_event_payload_sorted_json_v1",
            evidenceTier = "wire_verified",
            omhSchemaId = "omh:annotation:1.0",
            description = "Canonical sorted-keys JSON object of residual event fields.",
        ),
    )

    val CSV_HEADER: String = CSV_COLUMNS.joinToString(",") { it.name }

    /**
     * Idempotently redact raw MAC addresses and WHOOP serial identifiers so exported bundles never
     * expose personal hardware identifiers.
     *
     * Property: `redactIdentifier(redactIdentifier(s)) == redactIdentifier(s)`.
     */
    fun redactIdentifier(raw: String): String =
        raw
            .replace(RAW_COLON_MAC, "$1:XX:XX:XX:XX:$2")
            .replace(RAW_HYPHEN_MAC, "$1-XX-XX-XX-XX-$2")
            .replace(RAW_WHOOP_SERIAL, "WHOOP <serial>")
            .replace(RAW_ADOPTED_WHOOP_ID) { match ->
                val tail = match.groupValues[2]
                if (tail.any { it.isDigit() }) "whoop-${match.groupValues[1]}..." else match.value
            }

    /** Return names of any bundle files containing an unredacted MAC address or WHOOP serial. */
    fun findPiiLeaks(files: Map<String, ByteArray>): List<String> {
        val leaks = ArrayList<String>()
        for ((name, bytes) in files.entries.sortedBy { it.key }) {
            val text = if (name.endsWith(".gz")) {
                String(RawOutboxCodec.gunzip(bytes), Charsets.UTF_8)
            } else {
                String(bytes, Charsets.UTF_8)
            }
            if (LEAK_COLON_MAC.containsMatchIn(text) ||
                LEAK_HYPHEN_MAC.containsMatchIn(text) ||
                LEAK_WHOOP_SERIAL.containsMatchIn(text)
            ) {
                leaks.add(name)
            }
        }
        return leaks
    }

    /** Build canonical deterministic `schema.json` text. */
    fun buildSchemaJson(): String = buildSchemaJson(CSV_COLUMNS, FILE_DECODED_CSV)

    /** Build canonical deterministic `schema.json` text for [columns] and [csvFile]. */
    fun buildSchemaJson(columns: List<SchemaColumnSpec>, csvFile: String): String {
        val cols = columns.map { c ->
            linkedMapOf<String, Any?>(
                "conversion_id" to c.conversionId,
                "description" to c.description,
                "evidence_tier" to c.evidenceTier,
                "name" to c.name,
                "nullable" to c.nullable,
                "omh_schema_id" to c.omhSchemaId,
                "scale" to c.scale,
                "type" to c.type,
                "unit" to c.unit,
            )
        }
        val root = linkedMapOf<String, Any?>(
            "columns" to cols,
            "csv_file" to csvFile,
            "schema_version" to SCHEMA_VERSION,
            "vocabulary" to "open-mhealth",
        )
        return encodeCanonicalJson(root) + "\n"
    }

    /**
     * Validate that `schema.json` matches the header row of `decoded.csv` 1:1 in exact order and
     * that every column declares non-empty `unit`, `scale`, `conversion_id`, and `evidence_tier`.
     */
    fun validateSchemaAgainstCsv(schemaJsonText: String, decodedCsvText: String) {
        val firstLine = decodedCsvText.lineSequence().firstOrNull()?.trimEnd('\r')
            ?: throw IllegalArgumentException("decoded.csv is empty")
        val csvHeaders = firstLine.split(",")
        val obj = JSONObject(schemaJsonText)
        val cols = obj.getJSONArray("columns")
        val schemaNames = ArrayList<String>(cols.length())
        for (i in 0 until cols.length()) {
            val col = cols.getJSONObject(i)
            val name = col.optString("name", "")
            val unit = col.optString("unit", "")
            val conversionId = col.optString("conversion_id", "")
            val evidenceTier = col.optString("evidence_tier", "")
            if (name.isBlank()) throw IllegalArgumentException("schema.json column[$i] missing name")
            if (unit.isBlank()) throw IllegalArgumentException("schema.json column '$name' missing unit")
            if (!col.has("scale") || col.isNull("scale")) {
                throw IllegalArgumentException("schema.json column '$name' missing scale")
            }
            val scale = col.getDouble("scale")
            if (!scale.isFinite() || scale <= 0.0) {
                throw IllegalArgumentException("schema.json column '$name' has invalid scale: $scale")
            }
            if (conversionId.isBlank()) {
                throw IllegalArgumentException("schema.json column '$name' missing conversion_id")
            }
            if (evidenceTier.isBlank()) {
                throw IllegalArgumentException("schema.json column '$name' missing evidence_tier")
            }
            schemaNames.add(name)
        }
        if (csvHeaders != schemaNames) {
            throw IllegalArgumentException(
                "schema.json columns do not match decoded.csv headers: schema=$schemaNames csv=$csvHeaders",
            )
        }
    }

    /**
     * Export raw batches from [outbox] into a deterministic four-file [RawBundle].
     *
     * Batches are ordered deterministically by `(capturedAt ASC, batchId ASC)`. All identifiers
     * (`sessionId`, `deviceId`, `batchId`) are idempotently redacted before emission.
     */
    suspend fun exportSession(
        outbox: RawOutboxStore,
        sessionId: String,
        batchIds: List<String>? = null,
    ): RawBundle {
        val redactedSessionId = redactIdentifier(sessionId)
        val selected = if (batchIds != null) {
            batchIds.mapNotNull { outbox.batchMeta(it) }
        } else {
            outbox.allBatches()
        }.sortedWith(compareBy<RawBatchMeta> { it.capturedAt }.thenBy { redactIdentifier(it.batchId) })

        val jsonlLines = ArrayList<String>()
        val csvRows = ArrayList<CsvRow>()
        val streamCounts = linkedMapOf(
            "band_sleep_state" to 0,
            "event" to 0,
            "gravity" to 0,
            "hr" to 0,
            "ppghr" to 0,
            "resp" to 0,
            "rr" to 0,
            "skintemp" to 0,
            "spo2" to 0,
            "steps" to 0,
        )
        val batchManifestEntries = ArrayList<Map<String, Any?>>(selected.size)
        var totalFrames = 0

        for (meta in selected) {
            val frames = outbox.rawFrames(meta.batchId)
            val family = familyFromTag(meta.family)
            val charUuid = characteristicForFamily(family)
            val redactedBatchId = redactIdentifier(meta.batchId)
            val redactedDeviceId = redactIdentifier(meta.deviceId)
            val packedSha = RawOutboxCodec.sha256Hex(RawOutboxCodec.packFrames(frames))

            for (frame in frames) {
                val parsed = Framing.parseFrame(frame, family)
                val sanitizedParsed = sanitizeMap(parsed.parsed)
                val record = BackfillCaptureRecord(
                    capturedAtMs = meta.capturedAt * 1000L,
                    sessionId = redactedSessionId,
                    characteristic = charUuid,
                    typeName = parsed.typeName,
                    crcOk = parsed.crcOk,
                    offload = WhoopBleClient.isOffloadFrame(frame, family),
                    size = frame.size,
                    parsed = sanitizedParsed,
                    hex = frame.toHexLower(),
                    rejectReason = parsed.rejectReason,
                )
                jsonlLines.add(BackfillCaptureJsonl.encode(record))
                totalFrames++
            }

            if (frames.isNotEmpty()) {
                val deterministicWallNow = maxOf(meta.clockRef.wall.toLong(), meta.endTs, meta.capturedAt)
                val decoded = extractHistoricalStreams(
                    rawFrames = frames,
                    deviceClockRef = meta.clockRef.device,
                    wallClockRef = meta.clockRef.wall,
                    family = family,
                    wallNow = deterministicWallNow,
                    ppgHrSubLagInterp = false,
                )
                appendDecodedRows(decoded, csvRows, streamCounts)
            }

            batchManifestEntries.add(
                linkedMapOf<String, Any?>(
                    "batch_id" to redactedBatchId,
                    "byte_size" to frames.sumOf { it.size },
                    "captured_at" to meta.capturedAt,
                    "characteristic" to charUuid,
                    "clock_offset_ms" to meta.clockOffsetMs,
                    "device_clock_ref" to meta.clockRef.device,
                    "device_id" to redactedDeviceId,
                    "end_ts" to meta.endTs,
                    "family" to familyTag(family),
                    "frame_count" to frames.size,
                    "raw_sha256" to packedSha,
                    "start_ts" to meta.startTs,
                    "synced_at" to meta.syncedAt,
                    "wall_clock_ref" to meta.clockRef.wall,
                ),
            )
        }

        // Deterministic sort of decoded CSV rows: ts ASC, streamOrder ASC, full line ASC.
        csvRows.sortWith(compareBy<CsvRow> { it.ts }.thenBy { it.streamOrder }.thenBy { it.line })
        val decodedCsvText = buildString {
            append(CSV_HEADER).append('\n')
            for (r in csvRows) append(r.line).append('\n')
        }
        val decodedCsvBytes = decodedCsvText.toByteArray(Charsets.UTF_8)

        val schemaJsonText = buildSchemaJson()
        validateSchemaAgainstCsv(schemaJsonText, decodedCsvText)
        val schemaJsonBytes = schemaJsonText.toByteArray(Charsets.UTF_8)

        val framesJsonlText = if (jsonlLines.isEmpty()) "" else jsonlLines.joinToString("\n") + "\n"
        val framesJsonlGzBytes = RawOutboxCodec.gzipDeterministic(framesJsonlText.toByteArray(Charsets.UTF_8))

        val sessionDeviceId = selected.firstOrNull()?.let { redactIdentifier(it.deviceId) } ?: "unknown"
        val fileMetadata = linkedMapOf<String, Any?>(
            FILE_DECODED_CSV to linkedMapOf<String, Any?>(
                "byte_size" to decodedCsvBytes.size,
                "sha256" to RawOutboxCodec.sha256Hex(decodedCsvBytes),
            ),
            FILE_FRAMES to linkedMapOf<String, Any?>(
                "byte_size" to framesJsonlGzBytes.size,
                "sha256" to RawOutboxCodec.sha256Hex(framesJsonlGzBytes),
            ),
            FILE_SCHEMA to linkedMapOf<String, Any?>(
                "byte_size" to schemaJsonBytes.size,
                "sha256" to RawOutboxCodec.sha256Hex(schemaJsonBytes),
            ),
        )
        val manifestRoot = linkedMapOf<String, Any?>(
            "batches" to batchManifestEntries,
            "counts" to linkedMapOf<String, Any?>(
                "batches" to selected.size,
                "decoded_rows" to csvRows.size,
                "frames" to totalFrames,
                "streams" to streamCounts,
            ),
            "device_id" to sessionDeviceId,
            "files" to fileMetadata,
            "format" to FORMAT_ID,
            "schema_version" to SCHEMA_VERSION,
            "session_id" to redactedSessionId,
        )
        val manifestBytes = (encodeCanonicalJson(manifestRoot) + "\n").toByteArray(Charsets.UTF_8)

        val files = linkedMapOf(
            FILE_DECODED_CSV to decodedCsvBytes,
            FILE_FRAMES to framesJsonlGzBytes,
            FILE_MANIFEST to manifestBytes,
            FILE_SCHEMA to schemaJsonBytes,
        )
        val leaks = findPiiLeaks(files)
        if (leaks.isNotEmpty()) {
            throw IllegalStateException("Export aborted: unredacted identifier detected in ${leaks.joinToString(",")}")
        }
        return RawBundle(files)
    }

    /**
     * Verify integrity, schema consistency, and PII redaction of [bundle], then import all raw
     * batches into [targetOutbox].
     */
    suspend fun importBundle(
        bundle: RawBundle,
        targetOutbox: RawOutboxStore,
    ): ImportedBundle {
        for (required in ALL_FILES) {
            if (!bundle.files.containsKey(required)) {
                throw IOException("Bundle missing required file: $required")
            }
        }
        val leaks = findPiiLeaks(bundle.files)
        if (leaks.isNotEmpty()) {
            throw IllegalArgumentException("Bundle rejected: unredacted identifier in ${leaks.joinToString(",")}")
        }

        val manifestText = String(bundle.manifestJson, Charsets.UTF_8)
        val manifest = JSONObject(manifestText)
        val format = manifest.optString("format", "")
        if (format != FORMAT_ID) {
            throw IllegalArgumentException("Unsupported bundle format: '$format'")
        }

        // Verify SHA-256 digests and byte sizes for every content file.
        val filesObj = manifest.getJSONObject("files")
        for (name in HASHED_FILES) {
            val entry = filesObj.getJSONObject(name)
            val expectedSha = entry.getString("sha256")
            val expectedSize = entry.getInt("byte_size")
            val actualBytes = bundle.files.getValue(name)
            if (actualBytes.size != expectedSize) {
                throw IOException(
                    "Bundle file size mismatch for $name: expected $expectedSize, got ${actualBytes.size}",
                )
            }
            val actualSha = RawOutboxCodec.sha256Hex(actualBytes)
            if (!expectedSha.equals(actualSha, ignoreCase = true)) {
                throw IOException(
                    "Bundle SHA-256 mismatch for $name: expected $expectedSha, got $actualSha",
                )
            }
        }

        // Verify schema.json matches decoded.csv headers and column metadata.
        val schemaText = String(bundle.schemaJson, Charsets.UTF_8)
        val decodedCsvText = String(bundle.decodedCsv, Charsets.UTF_8)
        validateSchemaAgainstCsv(schemaText, decodedCsvText)

        // Parse frames.jsonl.gz.
        val jsonlText = String(RawOutboxCodec.gunzip(bundle.framesJsonlGz), Charsets.UTF_8)
        val rawLines = jsonlText.lineSequence().filter { it.isNotBlank() }.toList()
        val parsedFrames = ArrayList<ByteArray>(rawLines.size)
        for ((index, line) in rawLines.withIndex()) {
            val obj = JSONObject(line)
            val hex = obj.getString("hex")
            parsedFrames.add(decodeHex(hex, "frames.jsonl.gz line ${index + 1}"))
        }

        val countsObj = manifest.getJSONObject("counts")
        val expectedTotalFrames = countsObj.getInt("frames")
        if (parsedFrames.size != expectedTotalFrames) {
            throw IOException(
                "Frame count mismatch: manifest declares $expectedTotalFrames, frames.jsonl.gz has ${parsedFrames.size}",
            )
        }

        val batchesArr = manifest.getJSONArray("batches")
        val importedMetas = ArrayList<RawBatchMeta>(batchesArr.length())
        var cursor = 0
        for (i in 0 until batchesArr.length()) {
            val b = batchesArr.getJSONObject(i)
            val frameCount = b.getInt("frame_count")
            if (cursor + frameCount > parsedFrames.size) {
                throw IOException("Manifest batch[$i] frame_count $frameCount exceeds available frames")
            }
            val batchFrames = parsedFrames.subList(cursor, cursor + frameCount).toList()
            cursor += frameCount

            val expectedRawSha = b.getString("raw_sha256")
            val actualRawSha = RawOutboxCodec.sha256Hex(RawOutboxCodec.packFrames(batchFrames))
            if (!expectedRawSha.equals(actualRawSha, ignoreCase = true)) {
                throw IOException(
                    "Batch raw_sha256 mismatch for ${b.getString("batch_id")}: expected $expectedRawSha, got $actualRawSha",
                )
            }

            val syncedAt = if (b.isNull("synced_at")) null else b.getLong("synced_at")
            val meta = RawBatchMeta(
                batchId = b.getString("batch_id"),
                deviceId = b.getString("device_id"),
                clockRef = ClockRef(
                    device = b.getInt("device_clock_ref"),
                    wall = b.getInt("wall_clock_ref"),
                ),
                clockOffsetMs = b.getLong("clock_offset_ms"),
                capturedAt = b.getLong("captured_at"),
                startTs = b.getLong("start_ts"),
                endTs = b.getLong("end_ts"),
                frameCount = frameCount,
                byteSize = b.getInt("byte_size"),
                sha256Hex = expectedRawSha,
                syncedAt = syncedAt,
                family = b.optString("family", "whoop5"),
            )
            val stored = targetOutbox.enqueueRawBatch(meta, batchFrames)
            if (syncedAt != null) {
                targetOutbox.markRawBatchSynced(stored.batchId, syncedAt)
            }
            importedMetas.add(stored.copy(syncedAt = syncedAt))
        }
        if (cursor != parsedFrames.size) {
            throw IOException("Trailing unowned frames in frames.jsonl.gz: consumed $cursor of ${parsedFrames.size}")
        }

        val csvRowCount = decodedCsvText.lineSequence().drop(1).count { it.isNotBlank() }
        val expectedCsvRows = countsObj.getInt("decoded_rows")
        if (csvRowCount != expectedCsvRows) {
            throw IOException("decoded.csv row count mismatch: expected $expectedCsvRows, got $csvRowCount")
        }

        return ImportedBundle(
            sessionId = manifest.getString("session_id"),
            deviceId = manifest.getString("device_id"),
            batches = importedMetas,
            frameCount = parsedFrames.size,
            decodedRowCount = csvRowCount,
        )
    }

    private data class CsvRow(val ts: Long, val streamOrder: Int, val line: String)

    private fun appendDecodedRows(
        batch: StreamBatch,
        out: MutableList<CsvRow>,
        counts: MutableMap<String, Int>,
    ) {
        for (s in batch.hr) {
            counts["hr"] = (counts["hr"] ?: 0) + 1
            out += CsvRow(s.ts, 0, csvLine("hr", s.ts, 0 to s.bpm.toString()))
        }
        for (s in batch.rr) {
            counts["rr"] = (counts["rr"] ?: 0) + 1
            out += CsvRow(s.ts, 1, csvLine("rr", s.ts, 1 to s.rrMs.toString()))
        }
        for (s in batch.gravity) {
            counts["gravity"] = (counts["gravity"] ?: 0) + 1
            out += CsvRow(
                s.ts,
                2,
                csvLine("gravity", s.ts, 2 to fmtNum(s.x), 3 to fmtNum(s.y), 4 to fmtNum(s.z)),
            )
        }
        for (s in batch.steps) {
            counts["steps"] = (counts["steps"] ?: 0) + 1
            out += CsvRow(s.ts, 3, csvLine("steps", s.ts, 5 to s.counter.toString()))
        }
        for (s in batch.ppgHr) {
            counts["ppghr"] = (counts["ppghr"] ?: 0) + 1
            out += CsvRow(s.ts, 4, csvLine("ppghr", s.ts, 6 to s.bpm.toString(), 7 to fmtNum(s.conf)))
        }
        for (s in batch.spo2) {
            counts["spo2"] = (counts["spo2"] ?: 0) + 1
            out += CsvRow(s.ts, 5, csvLine("spo2", s.ts, 8 to s.red.toString(), 9 to s.ir.toString()))
        }
        for (s in batch.skinTemp) {
            counts["skintemp"] = (counts["skintemp"] ?: 0) + 1
            out += CsvRow(s.ts, 6, csvLine("skintemp", s.ts, 10 to s.raw.toString()))
        }
        for (s in batch.resp) {
            counts["resp"] = (counts["resp"] ?: 0) + 1
            out += CsvRow(s.ts, 7, csvLine("resp", s.ts, 11 to s.raw.toString()))
        }
        for (s in batch.sleepState) {
            counts["band_sleep_state"] = (counts["band_sleep_state"] ?: 0) + 1
            out += CsvRow(s.ts, 8, csvLine("band_sleep_state", s.ts, 12 to s.state.toString()))
        }
        for (s in batch.events) {
            counts["event"] = (counts["event"] ?: 0) + 1
            out += CsvRow(
                s.ts,
                9,
                csvLine(
                    "event",
                    s.ts,
                    13 to csvField(redactIdentifier(s.kind)),
                    14 to csvField(redactIdentifier(s.payloadJSON)),
                ),
            )
        }
    }

    private fun csvLine(stream: String, ts: Long, vararg set: Pair<Int, String>): String {
        val sb = StringBuilder(96)
        sb.append(ts).append(',').append(UTC_FMT.format(Instant.ofEpochSecond(ts))).append(',').append(stream)
        for (i in 0 until 15) {
            sb.append(',')
            for ((idx, value) in set) {
                if (idx == i) {
                    sb.append(value)
                    break
                }
            }
        }
        return sb.toString()
    }

    private fun fmtNum(v: Double): String =
        if (v == floor(v) && abs(v) < 1e12) v.toLong().toString() else v.toString()

    private fun csvField(raw: String): String = CsvFormat.escapeSpreadsheetCell(raw)

    private fun sanitizeMap(input: Map<String, Any?>): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>(input.size)
        for ((k, v) in input) {
            out[k] = sanitizeValue(v)
        }
        return out
    }

    private fun sanitizeValue(v: Any?): Any? = when (v) {
        is String -> redactIdentifier(v)
        is Map<*, *> -> v.entries.associate { (mk, mv) -> mk.toString() to sanitizeValue(mv) }
        is List<*> -> v.map { sanitizeValue(it) }
        else -> v
    }

    private fun familyFromTag(tag: String): DeviceFamily =
        if (tag.equals("whoop4", ignoreCase = true)) DeviceFamily.WHOOP4 else DeviceFamily.WHOOP5

    private fun familyTag(family: DeviceFamily): String =
        if (family == DeviceFamily.WHOOP4) "whoop4" else "whoop5"

    private fun characteristicForFamily(family: DeviceFamily): String =
        if (family == DeviceFamily.WHOOP4) WHOOP4_DATA_CHAR_UUID else WHOOP5_DATA_CHAR_UUID

    private fun decodeHex(hex: String, context: String): ByteArray {
        val s = hex.trim()
        if (s.length % 2 != 0) throw IOException("Odd-length hex in $context")
        val out = ByteArray(s.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(s[i * 2], 16)
            val lo = Character.digit(s[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) throw IOException("Invalid hex char in $context")
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    /** Deterministic canonical JSON serializer with lexicographically sorted object keys. */
    internal fun encodeCanonicalJson(value: Any?): String = buildString {
        appendCanonical(value, indent = 0)
    }

    private fun StringBuilder.appendCanonical(value: Any?, indent: Int) {
        when (value) {
            null -> append("null")
            is Boolean -> append(value)
            is Int, is Long -> append(value)
            is Double -> {
                if (!value.isFinite()) append("null")
                else if (value == floor(value) && abs(value) < 1e12) append(value.toLong()).append(".0")
                else append(value.toString())
            }
            is String -> appendQuoted(value)
            is Map<*, *> -> {
                val sorted = value.entries.sortedBy { it.key.toString() }
                if (sorted.isEmpty()) {
                    append("{}")
                } else {
                    append("{\n")
                    val childIndent = indent + 2
                    for ((i, entry) in sorted.withIndex()) {
                        if (i > 0) append(",\n")
                        repeat(childIndent) { append(' ') }
                        appendQuoted(entry.key.toString())
                        append(": ")
                        appendCanonical(entry.value, childIndent)
                    }
                    append('\n')
                    repeat(indent) { append(' ') }
                    append('}')
                }
            }
            is List<*> -> {
                if (value.isEmpty()) {
                    append("[]")
                } else {
                    append("[\n")
                    val childIndent = indent + 2
                    for ((i, item) in value.withIndex()) {
                        if (i > 0) append(",\n")
                        repeat(childIndent) { append(' ') }
                        appendCanonical(item, childIndent)
                    }
                    append('\n')
                    repeat(indent) { append(' ') }
                    append(']')
                }
            }
            else -> appendQuoted(value.toString())
        }
    }

    private fun StringBuilder.appendQuoted(s: String) {
        append('"')
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        append(ch)
                    }
                }
            }
        }
        append('"')
    }
}
