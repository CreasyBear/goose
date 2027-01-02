package com.noop.analytics

import com.noop.core.CoreSleepEpochs
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Deterministic local CSV formatter & strict round-trip parser for staged sleep nights (W5.3, #67).
 * UTF-8 without BOM, `\n` line endings, `Locale.US` numeric formatting, empty cell for null.
 *
 * Supports:
 *   1. Full 17-column staged-night export schema pinned by `sleep_provenance/schema.json`.
 *   2. Compact 9-column S11 epoch-record schema (`epoch_start_s,epoch_end_s,stage,confidence,hr_bpm,motion_g,rsa_regularity,skin_temp_c,band_sleep_state`).
 */
object SleepStagedCsv {
    val HEADER_COLUMNS: List<String> = listOf(
        "night_start_s",
        "night_end_s",
        "wake_day",
        "source",
        "method",
        "engine",
        "epoch_index",
        "epoch_start_s",
        "epoch_local",
        "stage",
        "state",
        "confidence",
        "hr_bpm",
        "motion",
        "rsa_regularity",
        "skin_temp_c",
        "band_state",
    )

    val EPOCH_HEADER_COLUMNS: List<String> = listOf(
        "epoch_start_s",
        "epoch_end_s",
        "stage",
        "confidence",
        "hr_bpm",
        "motion_g",
        "rsa_regularity",
        "skin_temp_c",
        "band_sleep_state",
    )

    private val VALID_STAGES = setOf("wake", "light", "deep", "rem", "asleep", "none", "unsure", "unscored", "awake")
    private val VALID_STATES = setOf(
        "scored", "unsure", "unscored",
        "excluded_off_wrist", "excluded_hr_flag", "excluded_rr_overcount", "excluded_on_wrist",
    )
    private val VALID_SOURCES = setOf("detector", "edited_restaged", "edited_reclipped", "manual", "imported", "legacy")

    data class Row(
        val nightStartS: Long,
        val nightEndS: Long,
        val wakeDay: String,
        val source: String,
        val method: String?,
        val engine: Int?,
        val epochIndex: Int,
        val epochStartS: Long,
        val epochLocal: String,
        val stage: String,
        val state: String,
        val confidence: Double?,
        val hrBpm: Double?,
        val motion: Double?,
        val rsaRegularity: Double?,
        val skinTempC: Double?,
        val bandState: Int?,
    )

    data class EpochRecord(
        val epochStartS: Long,
        val epochEndS: Long,
        val stage: String,
        val confidence: Double?,
        val hrBpm: Double?,
        val motionG: Double?,
        val rsaRegularity: Double?,
        val skinTempC: Double?,
        val bandSleepState: Int?,
    )

    fun stageWire(code: Int): String = when (code) {
        0 -> "wake"
        1 -> "light"
        2 -> "deep"
        3 -> "rem"
        5 -> "asleep"
        else -> "none"
    }

    fun format(nights: List<Pair<String, CoreSleepEpochs.Night>>, zone: ZoneId): String {
        val sb = StringBuilder()
        sb.append(HEADER_COLUMNS.joinToString(",")).append('\n')
        var previousNightEnd = Long.MIN_VALUE
        for ((wakeDay, night) in nights.sortedBy { it.second.startTs }) {
            require(night.epochS == 30 && night.n > 0 && night.endTs > night.startTs)
            require(night.startTs >= previousNightEnd) { "Overlapping nights" }
            previousNightEnd = night.endTs
            require(night.n.toLong() == (night.endTs - night.startTs + 29L) / 30L)
            for (i in 0 until night.n) {
                val epStart = night.startTs + i.toLong() * night.epochS.toLong()
                val localIso = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(
                    Instant.ofEpochSecond(epStart).atZone(zone),
                )
                val kind = SleepEpochKind.fromCode(night.kind.getOrElse(i) { 0 })
                val unscored = kind == SleepEpochKind.UNSCORED || kind.isExcluded
                val stageStr = if (unscored) "none" else stageWire(night.stage[i])
                val confQ = night.confQ.getOrElse(i) { -1 }
                val confVal: Double? = if (confQ >= 0 && (kind == SleepEpochKind.SCORED || kind == SleepEpochKind.UNSURE)) {
                    confQ / 1000.0
                } else null
                val cells = listOf(
                    night.startTs.toString(),
                    night.endTs.toString(),
                    cell(wakeDay),
                    cell(night.source),
                    cell(night.method),
                    night.engine?.toString() ?: "",
                    i.toString(),
                    epStart.toString(),
                    cell(localIso),
                    stageStr,
                    kind.wire,
                    confVal?.let { String.format(Locale.US, "%.3f", it) } ?: "",
                    numCompact(night.hr?.getOrNull(i).takeUnless { unscored }),
                    numCompact(night.motion?.getOrNull(i).takeUnless { unscored }),
                    numCompact(night.rsa?.getOrNull(i).takeUnless { unscored }),
                    numCompact(night.skinC?.getOrNull(i).takeUnless { unscored }),
                    night.band?.getOrNull(i).takeUnless { unscored }?.toString() ?: "",
                )
                sb.append(cells.joinToString(",")).append('\n')
            }
        }
        return sb.toString()
    }

    fun parse(text: String): List<Row> {
        val lines = records(text)
        require(lines.isNotEmpty()) { "Empty CSV" }
        val header = splitCsvLine(lines[0])
        require(header == HEADER_COLUMNS) { "Unexpected CSV header" }
        val out = ArrayList<Row>(lines.size - 1)
        var lastNightStart = Long.MIN_VALUE
        var lastNightEnd = Long.MIN_VALUE
        var lastEpochIndex = -1
        for (lineIdx in 1 until lines.size) {
            val cols = splitCsvLine(lines[lineIdx])
            require(cols.size == HEADER_COLUMNS.size) { "Column count mismatch at line $lineIdx" }
            val nStart = cols[0].toLongOrNull() ?: error("Invalid night_start_s")
            val nEnd = cols[1].toLongOrNull() ?: error("Invalid night_end_s")
            require(nEnd > nStart) { "Invalid night bounds" }
            val wakeDay = cols[2]
            require(LocalDate.parse(wakeDay).toString() == wakeDay) { "Invalid wake_day" }
            val source = cols[3]
            require(source in VALID_SOURCES) { "Invalid source: $source" }
            val method = cols[4].takeIf { it.isNotEmpty() }
            val engine = cols[5].takeIf { it.isNotEmpty() }?.let { it.toIntOrNull() ?: error("Invalid engine") }
            val epIdx = cols[6].toIntOrNull() ?: error("Invalid epoch_index")
            val epStart = cols[7].toLongOrNull() ?: error("Invalid epoch_start_s")
            require(epStart >= nStart && epStart < nEnd && epIdx >= 0 &&
                Math.addExact(nStart, epIdx * 30L) == epStart) { "Invalid epoch position" }
            if (out.isNotEmpty() && nStart == lastNightStart) {
                require(nEnd == lastNightEnd && epIdx == lastEpochIndex + 1) { "Invalid epoch sequence" }
            } else {
                require(nStart >= lastNightEnd && epIdx == 0) { "Out-of-order or overlapping night" }
            }
            lastNightStart = nStart
            lastNightEnd = nEnd
            lastEpochIndex = epIdx
            val epLocal = cols[8]
            require(OffsetDateTime.parse(epLocal).toEpochSecond() == epStart) { "Invalid epoch_local" }
            val stage = cols[9]
            val state = cols[10]
            require(stage in VALID_STAGES) { "Invalid stage: $stage" }
            require(state in VALID_STATES) { "Invalid state: $state" }
            val conf = parseOptDouble(cols[11])
            val unknown = state == "unscored" || state.startsWith("excluded_")
            require(unknown == (stage == "none" || stage == "unscored")) { "Stage and state disagree" }
            require(conf == null || (!unknown && conf in 0.0..1.0)) { "Invalid confidence" }
            val hr = parseOptDouble(cols[12])
            val motion = parseOptDouble(cols[13])
            val rsa = parseOptDouble(cols[14])
            val skin = parseOptDouble(cols[15])
            val band = cols[16].takeIf { it.isNotEmpty() }?.let { it.toIntOrNull() ?: error("Invalid band_state") }
            if (unknown) require(hr == null && motion == null && rsa == null && skin == null && band == null) {
                "Unscored/excluded epoch must not carry features"
            }
            out.add(Row(nStart, nEnd, wakeDay, source, method, engine, epIdx, epStart, epLocal, stage, state, conf, hr, motion, rsa, skin, band))
        }
        return out
    }

    /** Compact S11 9-column epoch CSV formatter. */
    fun formatEpochRecords(records: List<EpochRecord>): String {
        val sb = StringBuilder()
        sb.append(EPOCH_HEADER_COLUMNS.joinToString(",")).append('\n')
        for (r in records) {
            val cells = listOf(
                r.epochStartS.toString(),
                r.epochEndS.toString(),
                r.stage,
                numCompact(r.confidence),
                numCompact(r.hrBpm),
                numCompact(r.motionG),
                numCompact(r.rsaRegularity),
                numCompact(r.skinTempC),
                r.bandSleepState?.toString() ?: "",
            )
            sb.append(cells.joinToString(",")).append('\n')
        }
        return sb.toString()
    }

    /** Strict S11 9-column epoch CSV parser: rejects malformed, out-of-order, overlapping, nonfinite, or unscored-with-confidence rows. */
    fun parseEpochRecords(text: String): List<EpochRecord> {
        val lines = records(text)
        require(lines.isNotEmpty()) { "Empty CSV" }
        require(splitCsvLine(lines[0]) == EPOCH_HEADER_COLUMNS) { "Unexpected S11 header" }
        val out = ArrayList<EpochRecord>(lines.size - 1)
        var prevEnd = Long.MIN_VALUE
        for (lineIdx in 1 until lines.size) {
            val cols = splitCsvLine(lines[lineIdx])
            require(cols.size == EPOCH_HEADER_COLUMNS.size) { "Column count mismatch" }
            val s = cols[0].toLongOrNull() ?: error("Invalid epoch_start_s")
            val e = cols[1].toLongOrNull() ?: error("Invalid epoch_end_s")
            require(e > s && s >= prevEnd) { "Invalid or overlapping bounds" }
            prevEnd = e
            val stage = cols[2]
            require(stage in VALID_STAGES) { "Invalid stage: $stage" }
            val conf = parseOptDouble(cols[3])
            if (stage == "unscored" || stage == "none") require(conf == null) { "Unscored row must have blank confidence" }
            if (conf != null) require(conf in 0.0..1.0) { "confidence out of range" }
            val hr = parseOptDouble(cols[4])
            val motion = parseOptDouble(cols[5])
            val rsa = parseOptDouble(cols[6])
            val skin = parseOptDouble(cols[7])
            val band = cols[8].takeIf { it.isNotEmpty() }?.let { it.toIntOrNull() ?: error("Invalid band_sleep_state") }
            if (stage == "unscored" || stage == "none") require(
                listOf(hr, motion, rsa, skin, band).all { it == null },
            ) { "Unscored row must not carry features" }
            out.add(EpochRecord(s, e, stage, conf, hr, motion, rsa, skin, band))
        }
        return out
    }

    private fun records(text: String): List<String> {
        require('\r' !in text && text.endsWith('\n')) { "Expected LF-terminated CSV" }
        return text.dropLast(1).split('\n')
    }

    private fun parseOptDouble(raw: String): Double? {
        if (raw.isEmpty()) return null
        val v = raw.toDoubleOrNull() ?: error("Invalid numeric field: $raw")
        require(v.isFinite()) { "Non-finite numeric field" }
        return v
    }

    private fun numCompact(v: Double?): String {
        if (v == null) return ""
        require(v.isFinite()) { "Non-finite numeric field" }
        if (v == 0.0) return "0"
        return v.toString().let { if (it.endsWith(".0")) it.dropLast(2) else it }
    }

    private fun cell(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        return if (raw.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
            "\"" + raw.replace("\"", "\"\"") + "\""
        } else raw
    }

    private fun splitCsvLine(line: String): List<String> {
        val res = ArrayList<String>()
        val cur = StringBuilder()
        var inQuotes = false
        var closedQuote = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                inQuotes && ch == '"' -> {
                    if (i + 1 < line.length && line[i + 1] == '"') {
                        cur.append('"')
                        i += 1
                    } else {
                        inQuotes = false
                        closedQuote = true
                    }
                }
                !inQuotes && ch == '"' -> {
                    require(cur.isEmpty() && !closedQuote) { "Unexpected quote in CSV" }
                    inQuotes = true
                }
                !inQuotes && ch == ',' -> {
                    res.add(cur.toString())
                    cur.setLength(0)
                    closedQuote = false
                }
                else -> {
                    require(!closedQuote) { "Unexpected text after a quoted field" }
                    cur.append(ch)
                }
            }
            i += 1
        }
        require(!inQuotes) { "Unterminated quote in CSV" }
        res.add(cur.toString())
        return res
    }
}
