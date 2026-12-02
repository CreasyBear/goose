package com.noop.biohack

import com.noop.analytics.LabMarkerCategory
import com.noop.analytics.MarkerCatalog
import com.noop.data.LabMarkerRow
import com.noop.data.WhoopRepository
import com.noop.ingest.LabMarkerCsvImport
import com.noop.ingest.WhoopBiomarkerExportParser
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

/**
 * Unified, zero-migration bridge between Goose's local Biohack Vault (`goose_biohack.sqlite`
 * `biomarker_panels`) and the shared SwiftCore Lab Book (`noop-core.sqlite` `labMarker` ->
 * `metricSeries:"lab-book"`).
 *
 * Guarantees:
 * - Zero `noop-core.sqlite` schema changes: writes strictly through [WhoopRepository.upsertLabMarkers]
 *   and reads via [WhoopRepository.labMarkersByCategory] (which routes through `CoreLabMarkers.read`).
 * - Strict unit-safety: units are stored VERBATIM; never converts between distinct physical units
 *   (e.g. `mg/dL` vs `mmol/L`, `ng/mL` vs `nmol/L`, `%` vs `mmol/mol`).
 * - Idempotent deduplication: deterministic UTC-noon `takenAt` + natural key `(deviceId, markerKey,
 *   takenAt, source)` on `labMarker` and deterministic `(canonicalMarkerKey, date, canonicalUnitToken)`
 *   on unified read/merge.
 */
object BiomarkerCoreBridge {

    /** Canonical strap device id under which Lab Book rows live (matches `LabBookScreen` & `LabMarkerCsvImport`). */
    const val DEFAULT_LAB_DEVICE_ID: String = "my-whoop"

    /** Provenance source id for readings mirrored from Goose Biomarker Vault into `labMarker`. */
    const val BRIDGE_SOURCE_ID: String = "goose-biohack"

    /** Character cap for pasted CSV preview/import to prevent UI stalls and excessive memory use. */
    const val MAX_PASTE_CHARS: Int = 512 * 1024

    /**
     * Reads UTF-8 text from [stream] up to [maxBytes]. Returns `null` if the stream exceeds
     * [maxBytes], preventing unbounded OOM reads from generic SAF document selections.
     */
    fun readTextCapped(
        stream: InputStream,
        maxBytes: Long = LabMarkerCsvImport.MAX_BYTES,
    ): String? {
        require(maxBytes >= 0L) { "maxBytes must be >= 0" }
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val read = stream.read(buf)
            if (read < 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buf, 0, read)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    enum class CsvImportFormat(val label: String) {
        WHOOP_EXPORT("WHOOP Export"),
        LAB_CSV("Lab CSV"),
        BIOHACK_VAULT_CSV("Biomarker CSV"),
    }

    data class ParsedBiomarkerImport(
        val format: CsvImportFormat,
        val sourceId: String,
        val panels: List<BiomarkerPanel>,
        val labRows: List<LabMarkerRow>,
        val skippedRows: Int = 0,
        val notMeasuredRows: Int = 0,
    ) {
        val readingCount: Int get() = panels.sumOf { it.readings.size }
    }

    data class UnifiedBiomarkerSnapshot(
        val panels: List<BiomarkerPanel>,
        val biohackPanelCount: Int,
        val coreLabReadingCount: Int,
        val totalUniqueReadings: Int,
    )

    data class UnifiedImportOutcome(
        val format: CsvImportFormat,
        val panelsSavedToVault: Int,
        val rowsMirroredToCore: Int,
        val readingCount: Int,
        val skippedRows: Int,
        val notMeasuredRows: Int,
    )

    /**
     * Parses any supported biomarker CSV format:
     * 1. WHOOP Biomarker Export (`WhoopBiomarkerExportParser`: `"Biomarker Name","Value","Status","Recorded On Date"`)
     * 2. Generic Lab Book CSV (`LabMarkerCsvImport`: BP `120/80` split, decimal commas, EU/US dates, `MarkerCatalog`)
     * 3. Goose Biomarker Vault CSV (`BiomarkerVault.parseCsv`: `<`/`>` qualifiers, `lab` column, verbatim blank units)
     */
    fun parseAnyBiomarkerCsv(
        csvText: String,
        deviceId: String = DEFAULT_LAB_DEVICE_ID,
    ): ParsedBiomarkerImport {
        if (csvText.isBlank()) {
            return ParsedBiomarkerImport(
                format = CsvImportFormat.BIOHACK_VAULT_CSV,
                sourceId = BRIDGE_SOURCE_ID,
                panels = emptyList(),
                labRows = emptyList(),
            )
        }

        // 1. Vendor-gated WHOOP biomarker export
        if (WhoopBiomarkerExportParser.matches(csvText)) {
            val result = WhoopBiomarkerExportParser.parse(csvText)
            val panels = csvRowsToPanels(
                rows = result.rows,
                labName = "WHOOP Biomarker Export",
                panelPrefix = "whoop_bio",
            )
            val labRows = csvRowsToLabMarkerRows(
                rows = result.rows,
                deviceId = deviceId,
                source = WhoopBiomarkerExportParser.SOURCE_ID,
            )
            return ParsedBiomarkerImport(
                format = CsvImportFormat.WHOOP_EXPORT,
                sourceId = WhoopBiomarkerExportParser.SOURCE_ID,
                panels = panels,
                labRows = labRows,
                skippedRows = result.skippedRows,
                notMeasuredRows = result.notMeasured,
            )
        }

        // 2. Parse with both BiomarkerVault (preserves verbatim blank units, lab column, `<`/`>` qualifiers)
        //    and LabMarkerCsvImport (handles BP pairs, EU decimal commas, DD/MM/YYYY dates, Lab Book aliases).
        val vaultPanels = BiomarkerVault.parseCsv(csvText).mapNotNull(::normalizePanelDates)
        val labResult = LabMarkerCsvImport.parse(csvText)
        val labOnlyPanels = csvRowsToPanels(
            rows = labResult.rows,
            labName = "Lab CSV",
            panelPrefix = "lab_csv",
        )

        val mergedPanels = when {
            vaultPanels.isEmpty() -> labOnlyPanels
            labOnlyPanels.isEmpty() -> vaultPanels
            else -> mergeVaultAndLabImportPanels(vaultPanels, labOnlyPanels)
        }
        val format = if (vaultPanels.isEmpty() && labOnlyPanels.isNotEmpty()) {
            CsvImportFormat.LAB_CSV
        } else {
            CsvImportFormat.BIOHACK_VAULT_CSV
        }
        val sourceId = if (format == CsvImportFormat.LAB_CSV) {
            LabMarkerCsvImport.SOURCE_ID
        } else {
            BRIDGE_SOURCE_ID
        }

        // Derive labMarker rows strictly from the deduplicated mergedPanels so every imported CSV
        // row produces at most ONE canonical labMarker row (preventing divergent custom_* duplicates).
        val labRows = panelsToLabMarkerRows(
            panels = mergedPanels,
            deviceId = deviceId,
            source = sourceId,
        )

        return ParsedBiomarkerImport(
            format = format,
            sourceId = sourceId,
            panels = mergedPanels,
            labRows = labRows,
            skippedRows = if (vaultPanels.isEmpty()) labResult.skippedRows else 0,
            notMeasuredRows = labResult.notMeasured,
        )
    }

    /**
     * Converts numeric [LabMarkerRow] records from `CoreLabMarkers` / `WhoopRepository` into
     * chronologically ordered [BiomarkerPanel]s while preserving units verbatim.
     */
    fun labMarkerRowsToPanels(rows: List<LabMarkerRow>): List<BiomarkerPanel> {
        val grouped = LinkedHashMap<Pair<String, String>, MutableList<BiomarkerReading>>()
        rows.sortedWith(compareBy<LabMarkerRow> { it.day }.thenBy { it.takenAt }.thenBy { it.markerKey })
            .forEach { row ->
                val value = row.value?.takeIf { it.isFinite() } ?: return@forEach
                val isoDay = normalizeIsoDay(row.day) ?: return@forEach
                val spec = BiomarkerVault.specFor(row.markerKey)
                val markerKey = spec?.key ?: BiomarkerVault.canonicalMarkerKey(row.markerKey)
                if (markerKey.isEmpty()) return@forEach
                val displayName = spec?.displayName
                    ?: MarkerCatalog.definition(row.markerKey)?.displayName
                    ?: humanizeMarkerKey(row.markerKey)
                val labLabel = sourceDisplayName(row.source)
                val reading = BiomarkerReading(
                    markerKey = markerKey,
                    displayName = displayName,
                    value = value,
                    unit = row.unit.trim(),
                    date = isoDay,
                    labName = labLabel,
                    qualifier = "",
                )
                grouped.getOrPut(isoDay to labLabel) { mutableListOf() }.add(reading)
            }

        return grouped.entries
            .sortedWith(compareBy<Map.Entry<Pair<String, String>, MutableList<BiomarkerReading>>> { it.key.first }.thenBy { it.key.second })
            .mapIndexed { idx, (key, readings) ->
                val (day, lab) = key
                BiomarkerPanel(
                    panelId = "corelab_${day}_${slugToken(lab)}_${idx + 1}",
                    date = day,
                    labName = lab,
                    readings = readings,
                )
            }
    }

    /**
     * Converts [BiomarkerPanel]s from `goose_biohack.sqlite` into idempotent [LabMarkerRow]s
     * suitable for [WhoopRepository.upsertLabMarkers] (`noop-core.sqlite` `labMarker` -> `metricSeries:"lab-book"`).
     *
     * Units are copied VERBATIM (never converted). `takenAt` is pinned to UTC noon so repeated
     * mirroring updates in place under `UNIQUE(deviceId, markerKey, takenAt, source)`.
     */
    fun panelsToLabMarkerRows(
        panels: List<BiomarkerPanel>,
        deviceId: String = DEFAULT_LAB_DEVICE_ID,
        source: String = BRIDGE_SOURCE_ID,
    ): List<LabMarkerRow> {
        val byNaturalKey = LinkedHashMap<String, LabMarkerRow>()
        for (panel in panels.sortedWith(compareBy<BiomarkerPanel> { it.date }.thenBy { it.panelId })) {
            for (reading in panel.readings) {
                if (!reading.value.isFinite()) continue
                val day = normalizeIsoDay(reading.date.ifBlank { panel.date }) ?: continue
                val takenAt = utcNoonEpochSec(day) ?: continue
                val (labKey, category) = resolveLabBookKeyAndCategory(reading)
                if (labKey.isEmpty()) continue
                val naturalKey = "$deviceId|$labKey|$takenAt|$source"
                val deterministicId = "bridge_${slugToken(source)}_${labKey}_${day}"
                val note = buildList {
                    val lab = reading.labName.ifBlank { panel.labName }.trim()
                    if (lab.isNotEmpty()) add(lab)
                    if (reading.qualifier.isNotBlank()) add("qualifier:${reading.qualifier.trim()}")
                }.joinToString(" · ").ifEmpty { null }
                byNaturalKey[naturalKey] = LabMarkerRow(
                    id = deterministicId,
                    deviceId = deviceId,
                    markerKey = labKey,
                    category = category.raw,
                    day = day,
                    takenAt = takenAt,
                    value = reading.value,
                    valueText = null,
                    unit = reading.unit.trim(),
                    source = source,
                    note = note,
                    referenceText = null,
                )
            }
        }
        return byNaturalKey.values.sortedWith(compareBy<LabMarkerRow> { it.day }.thenBy { it.markerKey })
    }

    /**
     * Pure unified merge of `BiohackStore` panels + `CoreLabMarkers` rows with strict unit-safe
     * deduplication. Primary Biohack Vault panels take precedence on identical `(marker, day, unit)`
     * keys while distinct units on the same day are preserved without silent overwrite.
     */
    fun mergeUnifiedPanels(
        biohackPanels: List<BiomarkerPanel>,
        coreLabRows: List<LabMarkerRow>,
    ): UnifiedBiomarkerSnapshot {
        val corePanels = labMarkerRowsToPanels(coreLabRows)
        val merged = BiomarkerVault.mergePanelsUnitSafe(
            primaryPanels = biohackPanels,
            secondaryPanels = corePanels,
        )
        val numericCoreCount = coreLabRows.count { it.value != null && it.value.isFinite() }
        return UnifiedBiomarkerSnapshot(
            panels = merged,
            biohackPanelCount = biohackPanels.size,
            coreLabReadingCount = numericCoreCount,
            totalUniqueReadings = merged.sumOf { it.readings.size },
        )
    }

    /**
     * Loads and unifies all biomarker readings across `goose_biohack.sqlite` and `CoreLabMarkers`
     * (`noop-core.sqlite` `labMarker`). Call from `Dispatchers.IO`.
     */
    suspend fun loadUnifiedSnapshot(
        store: BiohackStore,
        repo: WhoopRepository,
        deviceIds: List<String> = listOf(DEFAULT_LAB_DEVICE_ID),
    ): UnifiedBiomarkerSnapshot {
        val biohackPanels = store.listBiomarkerPanels()
        val distinctIds = deviceIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            .ifEmpty { listOf(DEFAULT_LAB_DEVICE_ID) }
        val coreRows = mutableListOf<LabMarkerRow>()
        for (devId in distinctIds) {
            for (category in LabMarkerCategory.entries) {
                runCatching { repo.labMarkersByCategory(devId, category.raw) }
                    .getOrNull()
                    ?.let(coreRows::addAll)
            }
        }
        return mergeUnifiedPanels(biohackPanels = biohackPanels, coreLabRows = coreRows)
    }

    /**
     * Parses any supported CSV (WHOOP Biomarker Export, Lab Book CSV, or Biomarker Vault CSV),
     * persists panels into [store] (`goose_biohack.sqlite`), and idempotently mirrors rows into
     * [repo] (`noop-core.sqlite` `labMarker` -> `metricSeries:"lab-book"`). Call from `Dispatchers.IO`.
     */
    suspend fun importCsvUnified(
        csvText: String,
        store: BiohackStore,
        repo: WhoopRepository,
        deviceId: String = DEFAULT_LAB_DEVICE_ID,
    ): UnifiedImportOutcome {
        val parsed = parseAnyBiomarkerCsv(csvText, deviceId = deviceId)
        if (parsed.panels.isEmpty() && parsed.labRows.isEmpty()) {
            return UnifiedImportOutcome(
                format = parsed.format,
                panelsSavedToVault = 0,
                rowsMirroredToCore = 0,
                readingCount = 0,
                skippedRows = parsed.skippedRows,
                notMeasuredRows = parsed.notMeasuredRows,
            )
        }

        // Persist into goose_biohack.sqlite with deterministic panel IDs, folding both against
        // existing store panels AND any intra-import panelId collisions (e.g. "Lab-A" vs "Lab A").
        val deterministicPanels = foldPanelsByDeterministicId(
            existingPanels = store.listBiomarkerPanels(),
            incomingPanels = parsed.panels,
            sourceId = parsed.sourceId,
        )
        deterministicPanels.forEach(store::saveBiomarkerPanel)

        val mirroredCount = if (parsed.labRows.isNotEmpty()) {
            runCatching {
                repo.upsertLabMarkers(parsed.labRows)
                parsed.labRows.size
            }.getOrDefault(0)
        } else {
            0
        }

        return UnifiedImportOutcome(
            format = parsed.format,
            panelsSavedToVault = deterministicPanels.size,
            rowsMirroredToCore = mirroredCount,
            readingCount = parsed.readingCount,
            skippedRows = parsed.skippedRows,
            notMeasuredRows = parsed.notMeasuredRows,
        )
    }

    /**
     * Mirrors existing non-empty [panels] from `goose_biohack.sqlite` into `noop-core.sqlite`
     * `labMarker` (and `metricSeries:"lab-book"`) idempotently. Call from `Dispatchers.IO`.
     */
    suspend fun mirrorPanelsToCore(
        panels: List<BiomarkerPanel>,
        repo: WhoopRepository,
        deviceId: String = DEFAULT_LAB_DEVICE_ID,
        source: String = BRIDGE_SOURCE_ID,
    ): Int {
        val rows = panelsToLabMarkerRows(panels = panels, deviceId = deviceId, source = source)
        if (rows.isEmpty()) return 0
        repo.upsertLabMarkers(rows)
        return rows.size
    }

    /**
     * Folds [incomingPanels] into [existingPanels] keyed by [deterministicVaultPanelId], updating
     * a mutable map incrementally so both cross-import AND intra-import `panelId` collisions
     * (e.g. `"Lab-A"` and `"Lab A"` on the same date) merge unit-safely instead of overwriting.
     */
    internal fun foldPanelsByDeterministicId(
        existingPanels: List<BiomarkerPanel>,
        incomingPanels: List<BiomarkerPanel>,
        sourceId: String,
    ): List<BiomarkerPanel> {
        val mergedById = LinkedHashMap<String, BiomarkerPanel>()
        for (existing in existingPanels) {
            mergedById[existing.panelId] = existing
        }
        val touchedIds = LinkedHashSet<String>()
        for (panel in incomingPanels) {
            val panelId = deterministicVaultPanelId(sourceId, panel.date, panel.labName)
            val merged = mergeIntoExistingVaultPanel(mergedById[panelId], panel.copy(panelId = panelId))
            mergedById[panelId] = merged
            touchedIds.add(panelId)
        }
        return touchedIds.mapNotNull { mergedById[it] }
    }

    /**
     * Unit-safe merge of an [incoming] panel into an [existing] panel sharing the same deterministic
     * `panelId`. Incoming readings overwrite matching `readingDedupKey` entries (idempotent re-import)
     * while preserving earlier distinct markers on the same draw date and lab.
     */
    internal fun mergeIntoExistingVaultPanel(
        existing: BiomarkerPanel?,
        incoming: BiomarkerPanel,
    ): BiomarkerPanel {
        if (existing == null) return incoming
        val byDedupKey = LinkedHashMap<String, BiomarkerReading>()
        for (r in existing.readings) {
            if (!r.value.isFinite()) continue
            byDedupKey[BiomarkerVault.readingDedupKey(r)] = r
        }
        for (r in incoming.readings) {
            if (!r.value.isFinite()) continue
            byDedupKey[BiomarkerVault.readingDedupKey(r)] = r
        }
        return incoming.copy(
            readings = byDedupKey.values.sortedBy { it.markerKey },
        )
    }

    private fun mergeVaultAndLabImportPanels(
        vaultPanels: List<BiomarkerPanel>,
        labPanels: List<BiomarkerPanel>,
    ): List<BiomarkerPanel> {
        val existingByMarkerDay = LinkedHashSet<String>()
        for (panel in vaultPanels) {
            for (r in panel.readings) {
                val identity = BiomarkerVault.canonicalMarkerKey(r.markerKey.ifBlank { r.displayName })
                    .removePrefix("custom_")
                existingByMarkerDay.add("$identity|${r.date.trim()}")
            }
        }
        val extraPanels = labPanels.mapNotNull { panel ->
            val extras = panel.readings.filter { r ->
                val identity = BiomarkerVault.canonicalMarkerKey(r.markerKey.ifBlank { r.displayName })
                    .removePrefix("custom_")
                "$identity|${r.date.trim()}" !in existingByMarkerDay
            }
            if (extras.isEmpty()) null else panel.copy(readings = extras)
        }
        if (extraPanels.isEmpty()) return vaultPanels
        return BiomarkerVault.mergePanelsUnitSafe(vaultPanels, extraPanels)
    }

    private fun csvRowsToPanels(
        rows: List<LabMarkerCsvImport.LabMarkerCsvRow>,
        labName: String,
        panelPrefix: String,
    ): List<BiomarkerPanel> {
        if (rows.isEmpty()) return emptyList()
        val grouped = LinkedHashMap<String, MutableList<BiomarkerReading>>()
        rows.sortedWith(compareBy<LabMarkerCsvImport.LabMarkerCsvRow> { it.day }.thenBy { it.markerKey })
            .forEach { r ->
                if (!r.value.isFinite()) return@forEach
                val spec = BiomarkerVault.specFor(r.markerKey)
                val markerKey = spec?.key ?: BiomarkerVault.canonicalMarkerKey(r.markerKey)
                val displayName = spec?.displayName
                    ?: MarkerCatalog.definition(r.markerKey)?.displayName
                    ?: humanizeMarkerKey(r.markerKey)
                grouped.getOrPut(r.day) { mutableListOf() }.add(
                    BiomarkerReading(
                        markerKey = markerKey,
                        displayName = displayName,
                        value = r.value,
                        unit = r.unit.trim(),
                        date = r.day,
                        labName = labName,
                        qualifier = "",
                    ),
                )
            }
        return grouped.entries.sortedBy { it.key }.map { (day, readings) ->
            BiomarkerPanel(
                panelId = "${panelPrefix}_${day}",
                date = day,
                labName = labName,
                readings = readings,
            )
        }
    }

    private fun csvRowsToLabMarkerRows(
        rows: List<LabMarkerCsvImport.LabMarkerCsvRow>,
        deviceId: String,
        source: String,
    ): List<LabMarkerRow> = rows.mapNotNull { r ->
        if (!r.value.isFinite()) return@mapNotNull null
        val epoch = utcNoonEpochSec(r.day) ?: return@mapNotNull null
        LabMarkerRow(
            id = "bridge_${slugToken(source)}_${r.markerKey}_${r.day}",
            deviceId = deviceId,
            markerKey = r.markerKey,
            category = r.category.raw,
            day = r.day,
            takenAt = epoch,
            value = r.value,
            valueText = null,
            unit = r.unit.trim(),
            source = source,
            note = r.note,
            referenceText = null,
        )
    }

    private fun resolveLabBookKeyAndCategory(reading: BiomarkerReading): Pair<String, LabMarkerCategory> {
        val rawKey = reading.markerKey.trim()
        MarkerCatalog.definition(rawKey)?.let { return it.key to it.category }
        val vaultKey = BiomarkerVault.canonicalMarkerKey(rawKey.ifBlank { reading.displayName })
        return when (vaultKey) {
            "hs_crp" -> "crp" to LabMarkerCategory.BLOOD_PANEL
            "ferritin" -> "ferritin" to LabMarkerCategory.BLOOD_PANEL
            "vitamin_d" -> "vitamin_d" to LabMarkerCategory.BLOOD_PANEL
            "hba1c" -> "hba1c" to LabMarkerCategory.BLOOD_PANEL
            "apob" -> "custom_apob" to LabMarkerCategory.BLOOD_PANEL
            "free_t" -> "custom_free_testosterone" to LabMarkerCategory.BLOOD_PANEL
            "omega_3" -> "custom_omega_3_index" to LabMarkerCategory.BLOOD_PANEL
            "cortisol" -> "custom_am_cortisol" to LabMarkerCategory.BLOOD_PANEL
            else -> {
                MarkerCatalog.definition(vaultKey)?.let { return it.key to it.category }
                val clean = if (vaultKey.startsWith("custom_")) vaultKey else "custom_$vaultKey"
                clean to LabMarkerCategory.OTHER
            }
        }
    }

    private fun normalizePanelDates(panel: BiomarkerPanel): BiomarkerPanel? {
        val panelDay = normalizeIsoDay(panel.date) ?: return null
        val byDedupKey = LinkedHashMap<String, BiomarkerReading>()
        for (r in panel.readings) {
            if (!r.value.isFinite()) continue
            val day = normalizeIsoDay(r.date.ifBlank { panelDay }) ?: continue
            val canonicalized = if (BiomarkerVault.specFor(r.markerKey) == null) {
                val resolved = LabMarkerCsvImport.resolveMarker(r.displayName.ifBlank { r.markerKey })
                val def = resolved.key?.let(MarkerCatalog::definition)
                if (def != null) {
                    r.copy(
                        markerKey = def.key,
                        displayName = def.displayName,
                        date = day,
                    )
                } else {
                    r.copy(date = day)
                }
            } else {
                r.copy(date = day)
            }
            byDedupKey[BiomarkerVault.readingDedupKey(canonicalized)] = canonicalized
        }
        val readings = byDedupKey.values.toList()
        if (readings.isEmpty()) return null
        return panel.copy(date = panelDay, readings = readings)
    }

    private fun normalizeIsoDay(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.length >= 10) {
            val head = trimmed.substring(0, 10)
            runCatching { LocalDate.parse(head) }.getOrNull()?.let { return it.toString() }
        }
        return runCatching { LocalDate.parse(trimmed).toString() }.getOrNull()
    }

    internal fun utcNoonEpochSec(isoDay: String): Long? {
        val date = runCatching { LocalDate.parse(isoDay.trim()) }.getOrNull() ?: return null
        return date.atTime(12, 0).toEpochSecond(ZoneOffset.UTC)
    }

    private fun deterministicVaultPanelId(sourceId: String, date: String, labName: String): String =
        "vault_${slugToken(sourceId)}_${date}_${slugToken(labName).ifEmpty { "panel" }}"

    private fun sourceDisplayName(source: String): String = when (source.trim().lowercase(Locale.US)) {
        WhoopBiomarkerExportParser.SOURCE_ID -> "WHOOP Biomarker Export"
        LabMarkerCsvImport.SOURCE_ID -> "Lab Book CSV"
        BRIDGE_SOURCE_ID -> "Biomarker Vault"
        "manual" -> "Lab Book Manual"
        else -> source.trim().ifEmpty { "Lab Book" }
    }

    private fun humanizeMarkerKey(key: String): String =
        key.removePrefix("custom_")
            .split('_')
            .filter { it.isNotEmpty() }
            .joinToString(" ") { part ->
                part.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }
            }
            .ifEmpty { key }

    private fun slugToken(raw: String): String =
        raw.trim().lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
}
