package com.noop.data.raw

import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.floor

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

/** The columns of the decoded sensor CSV and the `schema.json` that describes them, for [com.noop.data.export.AcquisitionExport]. */
object RawBundleExport {
    const val SCHEMA_VERSION = 1

    const val FILE_DECODED_CSV = "decoded.csv"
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
