package com.noop.biohack

import com.noop.analytics.LabMarkerCategory
import com.noop.analytics.MarkerCatalog
import com.noop.core.runCatchingCancellable
import com.noop.data.LabMarkerRow
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import com.noop.domain.GooseSessionClocks
import com.noop.ingest.CsvTable
import com.noop.ingest.LabMarkerCsvImport
import com.noop.ingest.WhoopBiomarkerExportParser
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
 * - Idempotent import by source, panel and reading. Lab Book rows use the explicit draw instant
 *   or the legacy UTC-noon key for a day-only report.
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
        /** Only explicit instants from the input. A date alone never identifies a second draw. */
        val drawTimes: Map<String, Long> = emptyMap(),
        /** The day projection is still available to legacy readers, but may never authorize a write. */
        val hasConflicts: Boolean = false,
    ) {
        val readingCount: Int get() = panels.sumOf { it.readings.size }
    }

    data class UnifiedBiomarkerSnapshot(
        val panels: List<BiomarkerPanel>,
        val biohackPanelCount: Int,
        val coreLabReadingCount: Int,
        val totalUniqueReadings: Int,
    )

    enum class ImportStatus { COMPLETE, PARTIAL, REFUSED, UNCONFIRMED }

    enum class MirrorStatus {
        NOT_NEEDED, NOT_ATTEMPTED, CURRENT, UPDATED, FAILED, PROJECTION_FAILED, UNCONFIRMED, CONFLICT,
    }

    /** Counts describe confirmed differences from the pre-import snapshot, never the parser's totals. */
    data class UnifiedImportOutcome(
        val format: CsvImportFormat,
        val panelsSavedToVault: Int,
        val rowsMirroredToCore: Int,
        val readingCount: Int,
        val skippedRows: Int,
        val notMeasuredRows: Int,
        val status: ImportStatus,
        val mirror: MirrorStatus,
        val unchangedReadings: Int,
        val invalidInput: Boolean = false,
    )

    internal fun refusal(parsed: ParsedBiomarkerImport): UnifiedImportOutcome? {
        if (!parsed.hasConflicts && parsed.readingCount > 0) return null
        return UnifiedImportOutcome(
            format = parsed.format,
            panelsSavedToVault = 0, rowsMirroredToCore = 0, readingCount = 0,
            skippedRows = parsed.skippedRows, notMeasuredRows = parsed.notMeasuredRows,
            status = ImportStatus.REFUSED,
            mirror = if (parsed.hasConflicts) MirrorStatus.CONFLICT else MirrorStatus.NOT_ATTEMPTED,
            unchangedReadings = 0, invalidInput = !parsed.hasConflicts,
        )
    }

    private val emptyCsv = ParsedBiomarkerImport(CsvImportFormat.BIOHACK_VAULT_CSV, BRIDGE_SOURCE_ID, emptyList(), emptyList())
    private val labHeaders = setOf("marker", "biomarker", "analyte", "test", "lab", "measurement", "panel",
        "labname", "testname", "markername")

    /** The preview and both submission paths must reject unreadable input without exposing parser errors. */
    internal fun parseForImport(csvText: String, deviceId: String = DEFAULT_LAB_DEVICE_ID): ParsedBiomarkerImport =
        runCatchingCancellable { parseAnyBiomarkerCsv(csvText, deviceId) }.getOrDefault(emptyCsv)

    /** One CSV table, one interpretation per source row. A blood pressure pair emits two markers. */
    fun parseAnyBiomarkerCsv(
        csvText: String,
        deviceId: String = DEFAULT_LAB_DEVICE_ID,
    ): ParsedBiomarkerImport {
        if (csvText.isBlank()) return emptyCsv
        val table = CsvTable.fromText(csvText)
        if (WhoopBiomarkerExportParser.matches(table)) {
            val result = WhoopBiomarkerExportParser.parse(table, LabMarkerCsvImport.MAX_ROWS)
            return prepareBatch(result, deviceId, CsvImportFormat.WHOOP_EXPORT, WhoopBiomarkerExportParser.SOURCE_ID)
        }
        // A name and amount can also describe a purchase or food, even when the name matches a marker.
        if (table.normalizedHeaders.none { header -> header.split('_').any { it in labHeaders } }) {
            return ParsedBiomarkerImport(CsvImportFormat.LAB_CSV, LabMarkerCsvImport.SOURCE_ID,
                emptyList(), emptyList(), skippedRows = table.rows.size)
        }
        val result = LabMarkerCsvImport.parse(table, LabMarkerCsvImport.MAX_ROWS, CsvTable.detectDelimiter(csvText))
        return if (result.acceptedRows.any { it.vaultName != null }) {
            prepareBatch(result, deviceId, CsvImportFormat.BIOHACK_VAULT_CSV, BRIDGE_SOURCE_ID)
        } else {
            prepareBatch(result, deviceId, CsvImportFormat.LAB_CSV, LabMarkerCsvImport.SOURCE_ID)
        }
    }

    private data class Draw(val day: String, val lab: String, val instant: Long?)
    private data class Candidate(val reading: BiomarkerReading, val row: LabMarkerCsvImport.LabMarkerCsvRow)

    /** Compare every accepted observation before either the vault or Lab Book projection can lose one. */
    private fun prepareBatch(
        result: LabMarkerCsvImport.LabMarkerCsvResult, deviceId: String, format: CsvImportFormat, source: String,
    ): ParsedBiomarkerImport {
        val defaultLab = when (format) {
            CsvImportFormat.WHOOP_EXPORT -> "WHOOP Biomarker Export"
            CsvImportFormat.LAB_CSV -> "Lab CSV"
            CsvImportFormat.BIOHACK_VAULT_CSV -> "Local Lab Panel"
        }
        val draws = linkedMapOf<Draw, MutableMap<String, Candidate>>()
        val timed = mutableMapOf<Pair<String, Long>, Draw>()
        val dayPanels = mutableMapOf<Pair<String, String>, Draw>()
        val byDay = mutableMapOf<Pair<String, String>, Draw>()
        var conflict = false
        for (row in result.acceptedRows) {
            if (row.packedUnit.isNotEmpty() && !BiomarkerVault.areUnitsCompatible(row.unit, row.packedUnit)) conflict = true
            val lab = row.labName.ifBlank { defaultLab }
            val draw = Draw(row.day, lab, row.drawTime)
            val reading = csvReading(row, if (format == CsvImportFormat.BIOHACK_VAULT_CSV) row.labName else lab)
            val key = resolveLabBookKeyAndCategory(reading).first
            val previous = byDay.putIfAbsent(key to row.day, draw)
            if (previous != null) {
                // Two explicitly named labs can have separate date-only panels. A missing time
                // cannot establish a second draw next to a timed reading.
                if ((previous.instant == null) != (draw.instant == null)) conflict = true
                if (draw.instant == null && previous.lab != lab &&
                    (previous.lab == defaultLab || lab == defaultLab)) conflict = true
            }
            // Both persistent keys must distinguish these draws. Two lab names can have
            // the same vault slug, and two offset timestamps can describe one instant.
            val slot = if (row.drawTime == null) {
                dayPanels.putIfAbsent(key to deterministicVaultPanelId(source, row.day, lab), draw)
            } else {
                timed.putIfAbsent(key to row.drawTime, draw)
            }
            if (slot != null && slot != draw) conflict = true
            val cells = draws.getOrPut(draw) { linkedMapOf() }
            val old = cells.put(key, Candidate(reading, row))
            if (old != null && (old.reading != reading || old.row.note != row.note || old.row.category != row.category)) {
                conflict = true
            }
        }
        val drawTimes = mutableMapOf<String, Long>()
        val panels = draws.entries.sortedBy { it.key.day }.mapIndexed { index, (draw, cells) ->
            val id = "panel_${draw.day}_${index + 1}"
            draw.instant?.let { drawTimes[id] = it }
            BiomarkerPanel(id, draw.day, draw.lab, cells.values.map { it.reading })
        }
        val labRows = if (format == CsvImportFormat.WHOOP_EXPORT) {
            csvRowsToLabMarkerRows(draws.values.flatMap { cells -> cells.values.map { it.row } }, deviceId, source)
        } else {
            panelsToLabMarkerRows(panels, deviceId, source, drawTimes)
        }
        return ParsedBiomarkerImport(
            format, source, panels, labRows, result.skippedRows, result.notMeasured, drawTimes, hasConflicts = conflict,
        )
    }

    private fun csvReading(row: LabMarkerCsvImport.LabMarkerCsvRow, lab: String): BiomarkerReading {
        val spec = BiomarkerVault.specFor(row.vaultName ?: row.markerKey)
        val definition = MarkerCatalog.definition(row.markerKey)
        val key = spec?.key ?: definition?.key ?: BiomarkerVault.canonicalMarkerKey(row.vaultName ?: row.markerKey)
        val display = spec?.displayName ?: definition?.displayName ?: row.vaultName ?: humanizeMarkerKey(key)
        return BiomarkerReading(key, display, row.value, row.unit, row.day, lab, row.qualifier)
    }

    // panelsToLabMarkerRows stores the operator separately from the numeric bound.
    private fun labQualifier(row: LabMarkerRow): String {
        val operators = listOf("<=", ">=", "<", ">", "≤", "≥")
        val text = row.valueText.orEmpty().trim()
        val note = row.note.orEmpty().substringAfterLast(" · ").trim().removePrefix("qualifier:")
        return operators.firstOrNull { text.startsWith(it) } ?: note.takeIf { it in operators }.orEmpty()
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
                    qualifier = labQualifier(row),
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
     * Keep an explicit draw instant when supplied. Day-only reports retain the existing UTC-noon key.
     */
    fun panelsToLabMarkerRows(
        panels: List<BiomarkerPanel>,
        deviceId: String = DEFAULT_LAB_DEVICE_ID,
        source: String = BRIDGE_SOURCE_ID,
        drawTimes: Map<String, Long> = emptyMap(),
    ): List<LabMarkerRow> {
        val byNaturalKey = LinkedHashMap<String, LabMarkerRow>()
        for (panel in panels.sortedWith(compareBy<BiomarkerPanel> { it.date }.thenBy { it.panelId })) {
            for (reading in panel.readings) {
                if (!reading.value.isFinite()) continue
                val day = normalizeIsoDay(reading.date.ifBlank { panel.date }) ?: continue
                val instant = drawTimes[panel.panelId]
                val takenAt = instant ?: utcNoonEpochSec(day) ?: continue
                val (labKey, category) = resolveLabBookKeyAndCategory(reading)
                if (labKey.isEmpty()) continue
                val naturalKey = "$deviceId|$labKey|$takenAt|$source"
                val deterministicId = "bridge_${slugToken(source)}_${labKey}_${day}" + instantSuffix(instant)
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
        // Normalize each persisted draw separately. The day/unit key can suppress a mirror,
        // but must never collapse two primary panel IDs.
        val primary = biohackPanels.distinctBy { it.panelId }.map { panel ->
            val normalized = BiomarkerVault.mergePanelsUnitSafe(listOf(panel), emptyList())
            panel.copy(readings = normalized.flatMap { it.readings })
        }
        val primaryKeys = primary.flatMap { it.readings }.mapTo(hashSetOf(), BiomarkerVault::readingDedupKey)
        val secondary = BiomarkerVault.mergePanelsUnitSafe(emptyList(), corePanels).mapNotNull { panel ->
            val extra = panel.readings.filterNot { BiomarkerVault.readingDedupKey(it) in primaryKeys }
            if (extra.isEmpty()) null else panel.copy(readings = extra)
        }
        val merged = (primary + secondary).sortedBy { it.date }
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
                runCatchingCancellable { repo.labMarkersByCategory(devId, category.raw) }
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
        return persistImport(parseForImport(csvText, deviceId), store, repo)
    }

    private data class PanelPlan(val changes: Map<BiomarkerPanel, Int>, val unchanged: Int)

    /** A CSV may add to an existing draw, but cannot authorize a correction. Null means ambiguous. */
    private fun planImport(parsed: ParsedBiomarkerImport, before: Map<String, BiomarkerPanel>): PanelPlan? {
        val incoming = foldPanelsByDeterministicId(emptyList(), parsed.panels, parsed.sourceId, parsed.drawTimes)
        // A slug collision or an unzoned time must not silently fold two observations into one.
        if (incoming.sumOf { it.readings.size } != parsed.readingCount) return null
        // Older imports retained only a day. A time on just one side cannot identify a second draw.
        val timed = hashSetOf<Pair<String, String>>()
        val dayOnly = hashSetOf<Pair<String, String>>()
        for (panel in before.values + incoming) {
            val dayId = deterministicVaultPanelId(parsed.sourceId, panel.date, panel.labName)
            val keys = when {
                panel.panelId == dayId -> dayOnly
                panel.panelId.startsWith("${dayId}_at_") -> timed
                else -> continue
            }
            panel.readings.forEach { keys.add(dayId to resolveLabBookKeyAndCategory(it).first) }
        }
        val changes = linkedMapOf<BiomarkerPanel, Int>()
        var unchanged = 0
        for (panel in incoming) {
            val prior = before[panel.panelId]
            // A changed unit on the same marker is a competing reading, even if its mirror is missing.
            val priorRows = prior?.readings.orEmpty().associateBy { resolveLabBookKeyAndCategory(it).first }
            if (priorRows.size != prior?.readings.orEmpty().size || priorRows.values.any { !it.value.isFinite() }) return null
            val dayId = deterministicVaultPanelId(parsed.sourceId, panel.date, panel.labName)
            var changed = 0
            for (reading in panel.readings) {
                val key = resolveLabBookKeyAndCategory(reading).first
                if ((dayId to key) in timed && (dayId to key) in dayOnly) return null
                val old = priorRows[key]
                when {
                    old == null -> changed++
                    old == reading -> unchanged++
                    else -> return null
                }
            }
            if (changed > 0) changes[mergeIntoExistingVaultPanel(prior, panel)] = changed
        }
        return PanelPlan(changes, unchanged)
    }

    /** One admitted import. Never replay a panel to discover whether its first call committed. */
    internal suspend fun persistImport(
        parsed: ParsedBiomarkerImport,
        store: BiohackStore,
        repo: WhoopRepository,
        current: () -> Boolean = { !com.noop.sample.inSample() && !GooseSessionClocks.current().capture().isSample },
    ): UnifiedImportOutcome {
        var panelsSaved = 0
        var saved = 0
        var unchanged = 0
        fun outcome(status: ImportStatus, mirror: MirrorStatus = MirrorStatus.NOT_ATTEMPTED, mirrored: Int = 0) =
            UnifiedImportOutcome(parsed.format, panelsSaved, mirrored, saved, parsed.skippedRows, parsed.notMeasuredRows,
                status, mirror, unchanged)

        currentCoroutineContext().ensureActive()
        refusal(parsed)?.let { return it }
        if (!current()) return outcome(ImportStatus.REFUSED)
        val existing = runCatchingCancellable { store.listBiomarkerPanels() }.getOrNull()
            ?: return outcome(ImportStatus.REFUSED)
        val before = existing.associateBy { it.panelId }
        fun conflict() = outcome(ImportStatus.REFUSED, MirrorStatus.CONFLICT)
        if (before.size != existing.size) return conflict()
        val plan = planImport(parsed, before) ?: return conflict()
        val changes = plan.changes
        unchanged = plan.unchanged

        // The raw writer replaces on either the primary or the natural key. Admit neither write until
        // both stores have been checked, including rows left by older imports without a matching panel.
        if (!current()) return outcome(ImportStatus.REFUSED)
        val mirrorBefore = mirrorSnapshot(parsed.labRows, repo)
        if (mirrorBefore.uncertain) return outcome(ImportStatus.REFUSED, MirrorStatus.UNCONFIRMED)
        if (mirrorBefore.conflicts.isNotEmpty()) {
            // A named draw from a different lab can coexist in the vault, even when the Lab Book
            // only has one date-only slot. Leave that slot intact and disclose the missing mirror.
            val known = existing.filter { it.panelId == deterministicVaultPanelId(parsed.sourceId, it.date, it.labName) }
                .flatMap { panelsToLabMarkerRows(listOf(it), parsed.labRows.first().deviceId, parsed.sourceId) }.toSet()
            for ((row, old) in mirrorBefore.conflicts) {
                val priorLab = old.note.orEmpty().substringBefore(" · qualifier:")
                val newLab = row.note.orEmpty().substringBefore(" · qualifier:")
                if (old !in known || priorLab == newLab || priorLab.isBlank() || newLab.isBlank() ||
                    old.source != BRIDGE_SOURCE_ID || old.takenAt != row.takenAt) return conflict()
            }
        }

        val attempted = mutableListOf<BiomarkerPanel>()
        for (panel in changes.keys) {
            currentCoroutineContext().ensureActive()
            if (!current()) break
            attempted.add(panel)
            if (runCatchingCancellable { store.saveBiomarkerPanel(panel) }.isFailure) break
        }
        currentCoroutineContext().ensureActive()
        if (attempted.isNotEmpty()) {
            // A single read also resolves lost replies, silent refusals and earlier commits in a failed batch.
            if (!current()) return outcome(ImportStatus.UNCONFIRMED)
            val after = runCatchingCancellable { store.listBiomarkerPanels().associateBy { it.panelId } }.getOrNull()
                ?: return outcome(ImportStatus.UNCONFIRMED)
            var uncertain = false
            for (panel in attempted) {
                val actual = after[panel.panelId]
                if (actual == panel) {
                    panelsSaved++
                    saved += changes.getValue(panel)
                } else if (actual != before[panel.panelId]) uncertain = true
            }
            if (uncertain) return outcome(ImportStatus.UNCONFIRMED)
        }
        if (panelsSaved != changes.size) {
            return outcome(if (saved > 0) ImportStatus.PARTIAL else ImportStatus.REFUSED)
        }

        // The two databases do not share a transaction. Never replace a row that changed while
        // the vault panels were being saved.
        if (panelsSaved > 0 && (!current() || mirrorSnapshot(parsed.labRows, repo) != mirrorBefore)) {
            return outcome(ImportStatus.UNCONFIRMED, MirrorStatus.UNCONFIRMED)
        }
        val (result, mirrored) = reconcileMirror(parsed.labRows, repo, current, mirrorBefore)
        // The raw projection has one slot per instant. Keep its established last-row rule
        // while reporting when the vault contains more draws than the Lab Book can represent.
        val mirror = if (parsed.readingCount > parsed.labRows.size &&
            (result == MirrorStatus.CURRENT || result == MirrorStatus.UPDATED)) MirrorStatus.CONFLICT else result
        val status = when {
            mirror == MirrorStatus.UNCONFIRMED || mirror == MirrorStatus.NOT_ATTEMPTED -> ImportStatus.UNCONFIRMED
            mirror == MirrorStatus.FAILED || mirror == MirrorStatus.PROJECTION_FAILED || mirror == MirrorStatus.CONFLICT ||
                parsed.skippedRows > 0 -> ImportStatus.PARTIAL
            else -> ImportStatus.COMPLETE
        }
        return outcome(status, mirror, mirrored)
    }

    private data class MirrorSnapshot(
        val raw: Map<LabMarkerRow, LabMarkerRow>,
        val projected: Set<LabMarkerRow>,
        val uncertain: Boolean,
        val conflicts: Map<LabMarkerRow, LabMarkerRow>,
    )

    /** Compare the natural-key rows and the latest numeric cells independently. The DAO owns projection writes. */
    private suspend fun mirrorSnapshot(rows: List<LabMarkerRow>, repo: WhoopRepository): MirrorSnapshot {
        val raw = mutableMapOf<LabMarkerRow, LabMarkerRow>()
        val projected = mutableSetOf<LabMarkerRow>()
        val conflicts = mutableMapOf<LabMarkerRow, LabMarkerRow>()
        var uncertain = false
        for ((key, group) in rows.groupBy { it.deviceId to it.markerKey }) {
            currentCoroutineContext().ensureActive()
            val history = runCatchingCancellable { repo.labMarkersByKey(key.first, key.second) }.getOrNull()
            if (history == null) {
                uncertain = true
                continue
            }
            val byDay = history.groupBy { it.day }
            val byId = history.associateBy { it.id }
            val byNaturalKey = history.associateBy { it.source to it.takenAt }
            if (history.size != byId.size || history.size != byNaturalKey.size) uncertain = true
            val series = runCatchingCancellable {
                repo.metricSeries(WhoopDao.LAB_BOOK_SOURCE_ID, key.second, group.minOf { it.day }, group.maxOf { it.day })
            }.getOrNull()?.associateBy { it.day }
            if (series == null) uncertain = true
            for (row in group) {
                val stored = byDay[row.day].orEmpty()
                val match = byNaturalKey[row.source to row.takenAt]
                val sameId = byId[row.id]
                if (sameId != null && sameId != match) {
                    conflicts[row] = sameId
                    continue
                }
                if (match == null) continue
                if (match.copy(id = row.id) != row) {
                    conflicts[row] = match
                    continue
                }
                raw[row] = match
                val latest = stored.filter { it.value != null }.maxOfOrNull { it.takenAt }
                val values = stored.filter { it.takenAt == latest }.mapNotNull { it.value }.distinct()
                // Different sources can tie at noon. Do not rewrite an ambiguous latest value.
                if (values.size != 1) uncertain = true
                else if (series?.get(row.day)?.value == values.single()) projected.add(row)
            }
        }
        return MirrorSnapshot(raw, projected, uncertain, conflicts)
    }

    private suspend fun reconcileMirror(
        rows: List<LabMarkerRow>, repo: WhoopRepository, current: () -> Boolean, before: MirrorSnapshot,
    ): Pair<MirrorStatus, Int> {
        if (rows.isEmpty()) return MirrorStatus.NOT_NEEDED to 0
        if (!current()) return MirrorStatus.NOT_ATTEMPTED to 0
        val pending = rows.filterNot { it in before.projected || it in before.conflicts }
        if (pending.isEmpty()) return (if (before.conflicts.isEmpty()) MirrorStatus.CURRENT else MirrorStatus.CONFLICT) to 0
        currentCoroutineContext().ensureActive()
        if (!current()) return MirrorStatus.NOT_ATTEMPTED to 0
        // insertLabMarkersRaw commits separately from each projection. Never infer rollback from an exception.
        // A projection repair must retain the original row ID even if a legacy producer minted it.
        val write = runCatchingCancellable { repo.upsertLabMarkers(pending.map { before.raw[it] ?: it }) }
        currentCoroutineContext().ensureActive()
        if (!current()) return MirrorStatus.UNCONFIRMED to 0
        val after = mirrorSnapshot(pending, repo)
        val changed = (after.raw.keys - before.raw.keys).size
        val status = when {
            after.uncertain -> MirrorStatus.UNCONFIRMED
            !after.raw.keys.containsAll(pending) -> MirrorStatus.FAILED
            !after.projected.containsAll(pending) -> MirrorStatus.PROJECTION_FAILED
            write.isFailure -> MirrorStatus.UNCONFIRMED
            before.conflicts.isNotEmpty() -> MirrorStatus.CONFLICT
            else -> MirrorStatus.UPDATED
        }
        return status to changed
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
        drawTimes: Map<String, Long> = emptyMap(),
    ): List<BiomarkerPanel> {
        val mergedById = LinkedHashMap<String, BiomarkerPanel>()
        for (existing in existingPanels) {
            mergedById[existing.panelId] = existing
        }
        val touchedIds = LinkedHashSet<String>()
        for (panel in incomingPanels) {
            val panelId = deterministicVaultPanelId(sourceId, panel.date, panel.labName) + instantSuffix(drawTimes[panel.panelId])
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

    private fun csvRowsToLabMarkerRows(
        rows: List<LabMarkerCsvImport.LabMarkerCsvRow>,
        deviceId: String,
        source: String,
    ): List<LabMarkerRow> = rows.mapNotNull { r ->
        if (!r.value.isFinite()) return@mapNotNull null
        val epoch = r.drawTime ?: utcNoonEpochSec(r.day) ?: return@mapNotNull null
        LabMarkerRow(
            id = "bridge_${slugToken(source)}_${r.markerKey}_${r.day}" + instantSuffix(r.drawTime),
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

    private fun instantSuffix(epoch: Long?) = epoch?.let { "_at_$it" }.orEmpty()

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
