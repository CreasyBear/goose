package com.noop.biohack

import kotlin.math.abs

enum class BiomarkerBand(val label: String) {
    OPTIMAL("OPTIMAL"),
    STANDARD("STANDARD"),
    OUT_OF_RANGE("OUT OF RANGE"),
}

data class ReferenceRange(
    val min: Double? = null,
    val max: Double? = null,
) {
    fun contains(value: Double): Boolean {
        val aboveMin = min == null || value >= min
        val belowMax = max == null || value <= max
        return aboveMin && belowMax
    }

    fun format(unit: String): String = when {
        min != null && max != null -> "${fmtNum(min)}–${fmtNum(max)} $unit"
        max != null -> "≤${fmtNum(max)} $unit"
        min != null -> "≥${fmtNum(min)} $unit"
        else -> unit
    }

    private fun fmtNum(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString()
        else String.format(java.util.Locale.US, "%.1f", v)
}

data class BiomarkerSpec(
    val key: String,
    val displayName: String,
    val unit: String,
    val standardBand: ReferenceRange,
    val optimalBand: ReferenceRange,
    val aliases: Set<String> = emptySet(),
    val category: String = "Metabolic",
)

data class BiomarkerReading(
    val markerKey: String,
    val displayName: String,
    val value: Double,
    val unit: String,
    val date: String,
    val labName: String = "",
    val qualifier: String = "",
)

data class BiomarkerPanel(
    val panelId: String,
    val date: String,
    val labName: String,
    val readings: List<BiomarkerReading>,
)

data class BiomarkerLongitudinalDelta(
    val markerKey: String,
    val displayName: String,
    val unit: String,
    val latestDate: String,
    val latestValue: Double,
    val latestBand: BiomarkerBand,
    val previousDate: String?,
    val previousValue: Double?,
    val absoluteDelta: Double?,
    val percentDelta: Double?,
    val spec: BiomarkerSpec?,
)

/**
 * Local offline Bloodwork Biomarker Vault with optimal vs standard reference bands,
 * CSV parser adapter, and longitudinal panel delta tracking.
 */
object BiomarkerVault {

    /** Hard row cap on CSV imports to prevent unbounded memory use (matches `LabMarkerCsvImport.MAX_ROWS`). */
    const val MAX_CSV_ROWS: Int = 50_000

    internal val CATALOG: List<BiomarkerSpec> = listOf(
        BiomarkerSpec(
            key = "apob",
            displayName = "ApoB",
            unit = "mg/dL",
            standardBand = ReferenceRange(min = 0.0, max = 130.0),
            optimalBand = ReferenceRange(min = 0.0, max = 80.0),
            aliases = setOf("apob", "apo b", "apolipoprotein b", "apolipoprotein-b"),
            category = "Lipids",
        ),
        BiomarkerSpec(
            key = "hs_crp",
            displayName = "hs-CRP",
            unit = "mg/L",
            standardBand = ReferenceRange(min = 0.0, max = 3.0),
            optimalBand = ReferenceRange(min = 0.0, max = 1.0),
            aliases = setOf("hscrp", "hs-crp", "hs crp", "high sensitivity crp", "c-reactive protein", "crp"),
            category = "Inflammation",
        ),
        BiomarkerSpec(
            key = "ferritin",
            displayName = "Ferritin",
            unit = "ng/mL",
            standardBand = ReferenceRange(min = 30.0, max = 400.0),
            optimalBand = ReferenceRange(min = 70.0, max = 150.0),
            aliases = setOf("ferritin", "serum ferritin"),
            category = "Iron",
        ),
        BiomarkerSpec(
            key = "vitamin_d",
            displayName = "Vitamin D",
            unit = "ng/mL",
            standardBand = ReferenceRange(min = 30.0, max = 100.0),
            optimalBand = ReferenceRange(min = 50.0, max = 80.0),
            aliases = setOf("vitamin d", "vit d", "25-oh vitamin d", "25-hydroxy vitamin d", "vitamin_d"),
            category = "Micronutrients",
        ),
        BiomarkerSpec(
            key = "free_t",
            displayName = "Free Testosterone",
            unit = "pg/mL",
            standardBand = ReferenceRange(min = 47.0, max = 244.0),
            optimalBand = ReferenceRange(min = 120.0, max = 220.0),
            aliases = setOf("free t", "free testosterone", "testosterone free", "free_t"),
            category = "Hormones",
        ),
        BiomarkerSpec(
            key = "hba1c",
            displayName = "HbA1c",
            unit = "%",
            standardBand = ReferenceRange(min = 4.0, max = 5.6),
            optimalBand = ReferenceRange(min = 4.5, max = 5.1),
            aliases = setOf("hba1c", "a1c", "hemoglobin a1c", "glycated hemoglobin"),
            category = "Glycemic",
        ),
        BiomarkerSpec(
            key = "omega_3",
            displayName = "Omega-3 Index",
            unit = "%",
            standardBand = ReferenceRange(min = 4.0, max = 12.0),
            optimalBand = ReferenceRange(min = 8.0, max = 12.0),
            aliases = setOf("omega-3", "omega 3", "omega-3 index", "omega3", "omega_3"),
            category = "Lipids",
        ),
        BiomarkerSpec(
            key = "cortisol",
            displayName = "AM Cortisol",
            unit = "ug/dL",
            standardBand = ReferenceRange(min = 6.2, max = 19.4),
            optimalBand = ReferenceRange(min = 10.0, max = 16.0),
            aliases = setOf("cortisol", "am cortisol", "morning cortisol", "serum cortisol"),
            category = "Hormones",
        ),
    )

    private val byKey: Map<String, BiomarkerSpec> = CATALOG.associateBy { it.key }
    private val byAlias: Map<String, BiomarkerSpec> = buildMap {
        CATALOG.forEach { spec ->
            put(normalizeToken(spec.key), spec)
            put(normalizeToken(spec.displayName), spec)
            spec.aliases.forEach { put(normalizeToken(it), spec) }
        }
    }

    fun specFor(markerKeyOrName: String): BiomarkerSpec? {
        byKey[markerKeyOrName]?.let { return it }
        byAlias[normalizeToken(markerKeyOrName)]?.let { return it }
        val trimmed = markerKeyOrName.trim()
        if (trimmed.startsWith("custom_", ignoreCase = true)) {
            val stripped = trimmed.substring(7)
            byKey[stripped]?.let { return it }
            byAlias[normalizeToken(stripped)]?.let { return it }
        }
        return null
    }

    /**
     * Canonical comparison token for a measurement unit.
     * Normalizes whitespace, casing, and Greek/micro symbols (`µ`/`μ` -> `u`) ONLY;
     * never converts between distinct physical units (e.g. `mg/dL` vs `mmol/L`, `ng/mL` vs `nmol/L`).
     */
    fun canonicalUnitToken(unit: String): String {
        val trimmed = unit.trim()
        if (trimmed.isEmpty()) return ""
        val sb = StringBuilder(trimmed.length)
        var lastWasSpace = false
        for (ch in trimmed) {
            when {
                ch.isWhitespace() -> if (!lastWasSpace) {
                    sb.append(' ')
                    lastWasSpace = true
                }
                ch == '\u00B5' || ch == '\u03BC' -> {
                    sb.append('u')
                    lastWasSpace = false
                }
                else -> {
                    sb.append(ch.lowercaseChar())
                    lastWasSpace = false
                }
            }
        }
        return sb.toString()
    }

    /** Strict unit compatibility check (never cross-unit converts or accepts blank units). */
    fun areUnitsCompatible(unitA: String, unitB: String): Boolean {
        val a = canonicalUnitToken(unitA)
        val b = canonicalUnitToken(unitB)
        return a.isNotEmpty() && b.isNotEmpty() && a == b
    }

    /**
     * Resolves a marker key or display name to its canonical vault key when curated, or a
     * stable lowercase snake_case key (preserving `% -> pct` and underscore word boundaries,
     * matching `LabMarkerCsvImport.customKey`) for non-curated / Lab Book markers.
     */
    fun canonicalMarkerKey(markerKeyOrName: String): String {
        specFor(markerKeyOrName)?.let { return it.key }
        val trimmed = markerKeyOrName.trim().lowercase(java.util.Locale.US)
        if (trimmed.isEmpty()) return ""
        val sb = StringBuilder(trimmed.length + 4)
        var lastWasUnderscore = false
        for (i in trimmed.indices) {
            val ch = trimmed[i]
            when {
                ch == '%' -> {
                    if (sb.isNotEmpty() && !lastWasUnderscore) sb.append('_')
                    sb.append("pct")
                    lastWasUnderscore = false
                    if (i + 1 < trimmed.length && (trimmed[i + 1] in 'a'..'z' || trimmed[i + 1] in '0'..'9')) {
                        sb.append('_')
                        lastWasUnderscore = true
                    }
                }
                ch in 'a'..'z' || ch in '0'..'9' -> {
                    sb.append(ch)
                    lastWasUnderscore = false
                }
                else -> if (!lastWasUnderscore) {
                    sb.append('_')
                    lastWasUnderscore = true
                }
            }
        }
        return sb.toString().trim('_')
    }

    /**
     * Canonical identity key ignoring the `custom_` namespace prefix used by `LabMarkerCsvImport`,
     * so `"Fasting Insulin"` (`fasting_insulin`) and `custom_fasting_insulin` fold onto one history.
     */
    internal fun normalizedMarkerIdentity(markerKeyOrName: String): String {
        val canon = canonicalMarkerKey(markerKeyOrName)
        return canon.removePrefix("custom_").ifEmpty { canon }
    }

    /**
     * Deterministic, unit-safe deduplication key `(normalizedMarkerIdentity, date, canonicalUnitToken)`.
     * Including the canonical unit token ensures readings in distinct units on the same day
     * never silently overwrite each other.
     */
    fun readingDedupKey(reading: BiomarkerReading): String =
        "${normalizedMarkerIdentity(reading.markerKey.ifBlank { reading.displayName })}|${reading.date.trim()}|${canonicalUnitToken(reading.unit)}"

    /**
     * Merges biomarker panels from a primary store (e.g. `goose_biohack.sqlite`) and a secondary
     * store (e.g. `CoreLabMarkers` / `labMarker`) with strict unit-safe idempotent deduplication.
     * Primary readings take precedence on exact `(marker, date, unit)` match and preserve
     * primary-before-secondary panel ordering on identical dates.
     */
    fun mergePanelsUnitSafe(
        primaryPanels: List<BiomarkerPanel>,
        secondaryPanels: List<BiomarkerPanel>,
    ): List<BiomarkerPanel> {
        val seenKeys = LinkedHashSet<String>()
        // Key by (date, tier: 0 = primary, 1 = secondary, labName) so primary vault panels are
        // never shadowed by secondary panels regardless of alphabetical lab name ordering.
        val grouped = LinkedHashMap<Triple<String, Int, String>, MutableList<BiomarkerReading>>()

        fun ingest(panels: List<BiomarkerPanel>, tier: Int) {
            for (panel in panels.sortedWith(compareBy<BiomarkerPanel> { it.date }.thenBy { it.panelId })) {
                for (raw in panel.readings) {
                    if (!raw.value.isFinite() || raw.date.isBlank()) continue
                    val canonKey = normalizedMarkerIdentity(raw.markerKey.ifBlank { raw.displayName })
                    if (canonKey.isEmpty()) continue
                    val spec = specFor(canonKey)
                    val normalized = raw.copy(
                        markerKey = spec?.key ?: canonKey,
                        displayName = spec?.displayName ?: raw.displayName.ifBlank { canonKey },
                        unit = raw.unit.trim(),
                        date = raw.date.trim(),
                        labName = raw.labName.ifBlank { panel.labName },
                    )
                    val dedup = readingDedupKey(normalized)
                    if (seenKeys.add(dedup)) {
                        val lab = normalized.labName.ifBlank { panel.labName.ifBlank { "Local Lab Panel" } }
                        grouped.getOrPut(Triple(normalized.date, tier, lab)) { mutableListOf() }.add(normalized)
                    }
                }
            }
        }

        ingest(primaryPanels, tier = 0)
        ingest(secondaryPanels, tier = 1)

        return grouped.entries
            .sortedWith(
                compareBy<Map.Entry<Triple<String, Int, String>, MutableList<BiomarkerReading>>> { it.key.first }
                    .thenBy { it.key.second }
                    .thenBy { it.key.third },
            )
            .mapIndexed { idx, (key, readings) ->
                val (date, _, lab) = key
                BiomarkerPanel(
                    panelId = "unified_${date}_${idx + 1}",
                    date = date,
                    labName = lab,
                    readings = readings.sortedBy { it.markerKey },
                )
            }
    }

    /**
     * Selects the single canonical representative reading for a marker on one calendar date when
     * multiple same-day entries exist (e.g. dual-store distinct units on the same draw date).
     * Prefers: (1) spec-unit-compatible reading, (2) non-blank unit, (3) primary/earlier entry.
     */
    fun selectCanonicalReadingForDate(
        sameDayReadings: List<BiomarkerReading>,
        spec: BiomarkerSpec?,
    ): BiomarkerReading {
        require(sameDayReadings.isNotEmpty()) { "sameDayReadings must not be empty" }
        if (sameDayReadings.size == 1) return sameDayReadings.first()
        if (spec != null) {
            sameDayReadings.firstOrNull { areUnitsCompatible(it.unit, spec.unit) }?.let { return it }
        }
        return sameDayReadings.firstOrNull { it.unit.isNotBlank() } ?: sameDayReadings.first()
    }

    fun classify(markerKeyOrName: String, value: Double): BiomarkerBand {
        val spec = specFor(markerKeyOrName) ?: return BiomarkerBand.STANDARD
        return when {
            spec.optimalBand.contains(value) -> BiomarkerBand.OPTIMAL
            spec.standardBand.contains(value) -> BiomarkerBand.STANDARD
            else -> BiomarkerBand.OUT_OF_RANGE
        }
    }

    /**
     * Parses a local bloodwork CSV into chronologically ordered [BiomarkerPanel]s.
     *
     * Supported headers (case-insensitive, flexible column order):
     * `date` (or `drawn_date`, `collection_date`), `marker` (or `biomarker`, `name`, `test`),
     * `value` (or `result`), `unit` (or `units`), optional `lab` (or `panel`).
     */
    fun parseCsv(csvText: String): List<BiomarkerPanel> {
        val lines = csvText.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toList()
        if (lines.size < 2) return emptyList()

        val header = splitCsvLine(lines.first()).map { normalizeToken(it) }
        val dateIdx = header.indexOfFirst { it in setOf("date", "drawndate", "collectiondate", "paneldate") }
        val markerIdx = header.indexOfFirst { it in setOf("marker", "biomarker", "name", "test", "analyte") }
        val valueIdx = header.indexOfFirst { it in setOf("value", "result", "numericvalue") }
        val unitIdx = header.indexOfFirst { it in setOf("unit", "units") }
        val labIdx = header.indexOfFirst { it in setOf("lab", "labname", "panel", "provider") }

        if (dateIdx < 0 || markerIdx < 0 || valueIdx < 0) return emptyList()

        val grouped = LinkedHashMap<Pair<String, String>, MutableList<BiomarkerReading>>()
        for ((rowIdx, line) in lines.drop(1).withIndex()) {
            if (rowIdx >= MAX_CSV_ROWS) break
            val cols = splitCsvLine(line)
            if (cols.size <= maxOf(dateIdx, markerIdx, valueIdx)) continue
            val date = cols[dateIdx].trim()
            val rawMarker = cols[markerIdx].trim()
            val rawValue = cols[valueIdx].trim()
            if (date.isEmpty() || rawMarker.isEmpty() || rawValue.isEmpty()) continue

            val (qualifier, numericValue) = parseNumericWithQualifier(rawValue) ?: continue
            val spec = specFor(rawMarker)
            val markerKey = spec?.key ?: canonicalMarkerKey(rawMarker)
            if (markerKey.isEmpty()) continue
            val displayName = spec?.displayName ?: rawMarker
            val unit = if (unitIdx >= 0) cols.getOrNull(unitIdx)?.trim().orEmpty() else ""
            val lab = cols.getOrNull(labIdx)?.trim().orEmpty()

            val reading = BiomarkerReading(
                markerKey = markerKey,
                displayName = displayName,
                value = numericValue,
                unit = unit,
                date = date,
                labName = lab,
                qualifier = qualifier,
            )
            grouped.getOrPut(date to lab) { mutableListOf() }.add(reading)
        }

        return grouped.entries
            .sortedBy { it.key.first }
            .mapIndexed { idx, (key, readings) ->
                val (date, lab) = key
                BiomarkerPanel(
                    panelId = "panel_${date}_${idx + 1}",
                    date = date,
                    labName = lab.ifBlank { "Local Lab Panel" },
                    readings = readings,
                )
            }
    }

    /**
     * Computes latest value, band classification, and longitudinal delta against the previous draw
     * for every biomarker present across [panels].
     */
    fun computeLongitudinalDeltas(panels: List<BiomarkerPanel>): List<BiomarkerLongitudinalDelta> {
        val byMarker = LinkedHashMap<String, MutableList<BiomarkerReading>>()
        panels.sortedBy { it.date }.forEach { panel ->
            panel.readings.forEach { reading ->
                val list = byMarker.getOrPut(reading.markerKey) { mutableListOf() }
                list.add(reading)
            }
        }
        return byMarker.entries.map { (key, list) ->
            val spec = specFor(key)
            // Collapse same-date readings (e.g. dual-store distinct units on the same draw date)
            // to one canonical representative per date so a same-day alternate unit never becomes
            // `previous` and poisons unit-safety or shadows the spec/primary reading.
            val byDate = LinkedHashMap<String, MutableList<BiomarkerReading>>()
            for (r in list) {
                byDate.getOrPut(r.date) { mutableListOf() }.add(r)
            }
            val perDate = byDate.entries
                .sortedBy { it.key }
                .map { (_, dayReadings) -> selectCanonicalReadingForDate(dayReadings, spec) }
            val latest = perDate.last()
            val prev = if (perDate.size >= 2) perDate[perDate.size - 2] else null
            val absDelta = prev?.let { latest.value - it.value }
            val pctDelta = if (prev != null && abs(prev.value) > 1e-9) {
                ((latest.value - prev.value) / abs(prev.value)) * 100.0
            } else null
            BiomarkerLongitudinalDelta(
                markerKey = key,
                displayName = spec?.displayName ?: latest.displayName,
                unit = latest.unit.trim(),
                latestDate = latest.date,
                latestValue = latest.value,
                latestBand = classify(key, latest.value),
                previousDate = prev?.date,
                previousValue = prev?.value,
                absoluteDelta = absDelta,
                percentDelta = pctDelta,
                spec = spec,
            )
        }
    }

    private fun parseNumericWithQualifier(raw: String): Pair<String, Double>? {
        val trimmed = raw.trim()
        val qualifier = when {
            trimmed.startsWith("<=") -> "<="
            trimmed.startsWith(">=") -> ">="
            trimmed.startsWith("<") -> "<"
            trimmed.startsWith(">") -> ">"
            else -> ""
        }
        val numStr = trimmed.removePrefix(qualifier).trim().replace(",", "")
        if (numStr.any { it == 'f' || it == 'F' || it == 'd' || it == 'D' }) return null
        val num = numStr.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
        return qualifier to num
    }

    private fun normalizeToken(raw: String): String =
        raw.lowercase(java.util.Locale.US).filter { it.isLetterOrDigit() }

    private fun splitCsvLine(line: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' -> {
                    if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                        cur.append('"')
                        i++
                    } else {
                        inQuotes = !inQuotes
                    }
                }
                c == ',' && !inQuotes -> {
                    out.add(cur.toString())
                    cur.setLength(0)
                }
                else -> cur.append(c)
            }
            i++
        }
        out.add(cur.toString())
        return out
    }
}
