package com.noop.data.export

import com.noop.ble.ledger.LinkLedgerExport
import com.noop.ble.ledger.LinkLedgerRecord
import com.noop.ble.ledger.LinkLedgerRedactor
import com.noop.ble.offload.HistoryOffloadLedgerExport
import com.noop.ble.offload.HistoryServedLatchState
import com.noop.ble.offload.OffloadAttempt
import com.noop.data.CoveragePreflightAudit
import com.noop.data.ExportPublicationDestination
import com.noop.data.ExportPublicationResult
import com.noop.data.ExportPublicationSeam
import com.noop.data.ExportReceipt
import com.noop.data.ExportReceiptSink
import com.noop.data.ExportSnapshotDescriptor
import com.noop.data.HrTimedRow
import com.noop.data.PruningCoverageRecord
import com.noop.data.PruningStore
import com.noop.data.RrTimedRow
import com.noop.data.StorageLifecycleConstants
import com.noop.data.StorageLifecycleException
import com.noop.data.TsStorageSource
import com.noop.data.raw.RawBundleExport
import com.noop.data.raw.SchemaColumnSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.BufferedWriter
import java.io.File
import java.io.FilterOutputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.Writer
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TreeMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Windowed row supplier for acquisition export. Host binds to WhoopRepository; tests bind a generator. */
interface AcquisitionRows {
    suspend fun hr(from: Long, to: Long, limit: Int): List<HrTimedRow>
    suspend fun rr(from: Long, to: Long, limit: Int): List<RrTimedRow>
}

/** Row counts and per-stream `ts_source` breakdown emitted into `hr_rr_24h.csv`. */
data class AcquisitionCsvStats(
    val hr: Int,
    val hrAlt: Int,
    val rr: Int,
    /** stream -> ts_source -> rows. Keys sorted. */
    val tsSourceCounts: Map<String, Map<String, Int>>,
)

/** Summary returned after a deterministic acquisition archive has been written. */
data class AcquisitionExportResult(
    val csv: AcquisitionCsvStats,
    /** Digests for every ZIP entry except `manifest.json`. */
    val files: Map<String, FileDigest>,
    val coverageCount: Int = 0,
    val unexportedPrunedCount: Long = 0L,
) {
    data class FileDigest(val bytes: Long, val sha256: String)
}

/**
 * Immutable snapshot of diagnostic ledger rows captured once before archive staging so the
 * serialized archive entries and [ExportSnapshotDescriptor] receipts cover the exact same rows.
 */
data class AcquisitionExportSnapshot(
    val linkRecords: List<LinkLedgerRecord>,
    val offloadAttempts: List<OffloadAttempt>?,
    val offloadLatches: List<HistoryServedLatchState> = emptyList(),
)

/**
 * Pure-Kotlin acquisition record bundler (`#107` `wo-export` + W6.3 `#65`, `F-D0-14`).
 *
 * Emits one deterministic local `.zip` archive containing:
 * - [FILE_CSV] (`hr_rr_24h.csv`): 24-hour half-open `[toS - 86400, toS)` measured HR (`hr`),
 *   coexisting alternate HR (`hr_alt`), and R-R (`rr`) rows carrying `ts_source` and `recv_ms`.
 * - [FILE_LEDGER] (`ledger.json`): redacted link-ledger JSON.
 * - [FILE_OFFLOAD_LEDGER] (`offload_ledger.json`): redacted history-offload ledger JSON when supplied.
 * - [FILE_SCHEMA] (`schema.json`): Open mHealth-aligned column contract verified 1:1 against [CSV_HEADER].
 * - [FILE_MANIFEST] (`manifest.json`): canonical JSON manifest (schema v2) with SHA-256 digests,
 *   byte sizes, counts, `ts_source_counts`, redaction metadata, canonical `coverage` array, and
 *   nonnegative `unexported_pruned_count`.
 */
object AcquisitionExport {
    const val FORMAT_ID = "goose-acquisition-export-v1"
    const val SCHEMA_VERSION = 2

    const val FILE_CSV = "hr_rr_24h.csv"
    const val FILE_LEDGER = "ledger.json"
    const val FILE_OFFLOAD_LEDGER = "offload_ledger.json"
    const val FILE_SCHEMA = "schema.json"
    const val FILE_MANIFEST = "manifest.json"

    const val WINDOW_SECONDS = 86_400L
    internal const val PAGE_SECONDS = 3_600L
    internal const val PAGE_ROW_LIMIT = 50_000

    const val STREAM_HR = "hr"
    const val STREAM_HR_ALT = "hr_alt"
    const val STREAM_RR = "rr"

    private val REDACTION_LEAK_CLASSES = listOf(
        "colon_mac",
        "hyphen_mac",
        "whoop_serial",
        "bare_whoop_serial",
    )

    private val HR_ORDER = Comparator<HrTimedRow> { a, b ->
        val timeOrder = a.ts.compareTo(b.ts)
        if (timeOrder != 0) timeOrder else if (a.alt != b.alt) a.alt.compareTo(b.alt)
        else a.tsSource.compareTo(b.tsSource)
    }
    private val JSON_NUMBER = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")

    private val FILE_TS_FMT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)
            .withZone(ZoneOffset.UTC)

    private fun rawCol(name: String): SchemaColumnSpec =
        RawBundleExport.CSV_COLUMNS.first { it.name == name }

    /**
     * 7-column Open mHealth-aligned schema for [FILE_CSV].
     * First five columns reuse [RawBundleExport.CSV_COLUMNS] metadata; `ts_source` and `recv_ms`
     * carry v92 storage provenance.
     */
    val CSV_COLUMNS: List<SchemaColumnSpec> = listOf(
        rawCol("unix_s"),
        rawCol("iso_utc"),
        rawCol("stream").copy(
            description = "Stored sensor stream discriminator (hr, hr_alt, rr).",
        ),
        rawCol("hr_bpm"),
        rawCol("rr_ms").copy(
            description = "Stored inter-beat R-R interval in nominal milliseconds (verbatim; no export-time tick conversion).",
        ),
        SchemaColumnSpec(
            name = "ts_source",
            type = "string",
            nullable = false,
            unit = "categorical",
            scale = 1.0,
            conversionId = "goose_ts_source_tag_v1",
            evidenceTier = "derived_deterministic",
            omhSchemaId = null,
            description = "Stored v92 timestamp provenance tag (phone-receipt, strap-clock-corrected, strap-clock-raw, imported, unknown-legacy).",
        ),
        SchemaColumnSpec(
            name = "recv_ms",
            type = "integer",
            nullable = true,
            unit = "ms",
            scale = 1.0,
            conversionId = "phone_wall_clock_epoch_ms_v1",
            evidenceTier = "phone_observed",
            omhSchemaId = null,
            description = "Phone wall-clock receipt timestamp in Unix epoch milliseconds when recorded; empty when absent.",
        ),
    )

    val CSV_HEADER: String = CSV_COLUMNS.joinToString(",") { it.name }

    fun fileName(nowMs: Long): String =
        "goose-acquisition-${FILE_TS_FMT.format(Instant.ofEpochMilli(nowMs))}.zip"

    fun buildSchemaJson(): String = RawBundleExport.buildSchemaJson(CSV_COLUMNS, FILE_CSV)

    /**
     * Streams header and rows for half-open `[toS - WINDOW_SECONDS, toS)` to [out], one
     * [PAGE_SECONDS]-wide page at a time (24 disjoint ascending pages).
     *
     * Refuses silent truncation when any page reaches [PAGE_ROW_LIMIT] and fails closed on
     * out-of-window timestamps, unknown `ts_source` tags, or v92 `recv_ms` invariant violations.
     */
    suspend fun writeCsv(out: Writer, rows: AcquisitionRows, toS: Long): AcquisitionCsvStats {
        validateWindowBounds(toS)
        val fromS = toS - WINDOW_SECONDS
        out.write(CSV_HEADER)
        out.write('\n'.code)

        var hrCount = 0
        var hrAltCount = 0
        var rrCount = 0
        val tsSourceCounts = linkedMapOf(
            STREAM_HR to TreeMap<String, Int>(),
            STREAM_HR_ALT to TreeMap<String, Int>(),
            STREAM_RR to TreeMap<String, Int>(),
        )

        val pageCount = (WINDOW_SECONDS / PAGE_SECONDS).toInt()
        for (page in 0 until pageCount) {
            currentCoroutineContext().ensureActive()
            val pageFrom = fromS + page * PAGE_SECONDS
            val pageTo = pageFrom + PAGE_SECONDS

            val hrRows = readSource("HR rows") { rows.hr(pageFrom, pageTo, PAGE_ROW_LIMIT) }
            val rrRows = readSource("R-R rows") { rows.rr(pageFrom, pageTo, PAGE_ROW_LIMIT) }
            if (hrRows.size >= PAGE_ROW_LIMIT || rrRows.size >= PAGE_ROW_LIMIT) {
                throw IllegalStateException("Acquisition export page limit exceeded")
            }

            var previousHr: HrTimedRow? = null
            var hrOrdered = true
            for (row in hrRows) {
                if (row.ts < pageFrom || row.ts >= pageTo) {
                    throw IllegalStateException("Acquisition export HR row outside page window")
                }
                validateProvenance(row.tsSource, row.recvMs, isAlt = row.alt)
                if (hrOrdered && previousHr != null && HR_ORDER.compare(previousHr, row) > 0) hrOrdered = false
                previousHr = row
            }
            val hrSorted = if (hrOrdered) hrRows else hrRows.sortedWith(HR_ORDER)
            previousHr = null
            for (row in hrSorted) {
                if (previousHr != null && previousHr.ts == row.ts && previousHr.alt == row.alt) {
                    if (!row.alt) error("Acquisition export duplicate primary HR row")
                    if (previousHr.tsSource == row.tsSource) error("Acquisition export duplicate alt HR row")
                }
                previousHr = row
            }

            var previousRrTs = pageFrom
            var rrOrdered = true
            for (row in rrRows) {
                if (row.ts < pageFrom || row.ts >= pageTo) {
                    throw IllegalStateException("Acquisition export R-R row outside page window")
                }
                validateProvenance(row.tsSource, row.recvMs, isAlt = false)
                if (row.ts < previousRrTs) rrOrdered = false
                previousRrTs = row.ts
            }
            val rrSorted = if (rrOrdered) rrRows else rrRows.sortedBy { it.ts }

            var hi = 0
            var ri = 0
            while (hi < hrSorted.size || ri < rrSorted.size) {
                val emitHr = when {
                    hi >= hrSorted.size -> false
                    ri >= rrSorted.size -> true
                    else -> hrSorted[hi].ts <= rrSorted[ri].ts
                }
                if (emitHr) {
                    val row = hrSorted[hi++]
                    val stream = if (row.alt) STREAM_HR_ALT else STREAM_HR
                    if (row.alt) hrAltCount++ else hrCount++
                    incrementCount(tsSourceCounts.getValue(stream), row.tsSource)
                    writeRow(
                        out = out,
                        ts = row.ts,
                        stream = stream,
                        hrBpm = row.bpm,
                        rrMs = null,
                        tsSource = row.tsSource,
                        recvMs = row.recvMs,
                    )
                } else {
                    val row = rrSorted[ri++]
                    rrCount++
                    incrementCount(tsSourceCounts.getValue(STREAM_RR), row.tsSource)
                    writeRow(
                        out = out,
                        ts = row.ts,
                        stream = STREAM_RR,
                        hrBpm = null,
                        rrMs = row.rrMs,
                        tsSource = row.tsSource,
                        recvMs = row.recvMs,
                    )
                }
            }
        }

        out.flush()
        return AcquisitionCsvStats(
            hr = hrCount,
            hrAlt = hrAltCount,
            rr = rrCount,
            tsSourceCounts = tsSourceCounts.mapValues { (_, counts) -> LinkedHashMap(counts) },
        )
    }

    /**
     * Builds an immutable [ExportSnapshotDescriptor] covering ONLY the exact closed diagnostic
     * revisions actually included in an acquisition export.
     *
     * Under the current acquisition archive format (`hr_rr_24h.csv` + redacted ledgers), ZERO
     * raw frame batches are exported, so `includesRawFrames = false` and zero `RAW_OUTBOX`
     * receipts are ever granted (Codex P1-04, L07).
     */
    fun buildSnapshotDescriptor(
        exportId: String,
        exportedAtMs: Long,
        exportedLinkRecords: List<LinkLedgerRecord>,
        exportedOffloadAttempts: List<OffloadAttempt>,
    ): ExportSnapshotDescriptor {
        val linkReceipts = exportedLinkRecords
            .filter { it.endedAtMs != null }
            .map { it.toExportReceipt(exportedAtMs = exportedAtMs, exportId = exportId) }
        val offloadAttemptReceipts = ArrayList<ExportReceipt>()
        val offloadChunkReceipts = ArrayList<ExportReceipt>()
        for (attempt in exportedOffloadAttempts) {
            if (attempt.end == null) continue
            for (r in attempt.toExportReceipts(exportedAtMs = exportedAtMs, exportId = exportId)) {
                when (r.store) {
                    PruningStore.HISTORY_OFFLOAD_ATTEMPT -> offloadAttemptReceipts.add(r)
                    PruningStore.HISTORY_OFFLOAD_CHUNK -> offloadChunkReceipts.add(r)
                    else -> Unit
                }
            }
        }
        return ExportSnapshotDescriptor(
            exportId = exportId,
            exportedAtMs = exportedAtMs,
            formatId = FORMAT_ID,
            includesRawFrames = false,
            receiptsByStore = linkedMapOf(
                PruningStore.LINK_LEDGER to linkReceipts,
                PruningStore.HISTORY_OFFLOAD_ATTEMPT to offloadAttemptReceipts,
                PruningStore.HISTORY_OFFLOAD_CHUNK to offloadChunkReceipts,
            ),
        )
    }

    /**
     * Authoritative production acquisition-export publication pipeline routing through
     * [ExportPublicationSeam]:
     * 1. Captures ONE immutable [AcquisitionExportSnapshot] of link records and selected offload attempts.
     * 2. Serializes those exact lists into the archive alongside an explicit [coverage] source
     *    (failing closed before byte 0 if coverage is unreadable or fails preflight).
     * 3. Builds [ExportSnapshotDescriptor] from those exact lists (`includesRawFrames = false`,
     *    zero `RAW_OUTBOX` receipts).
     * 4. Commits diagnostic receipts strictly after durable destination sync + close succeed.
     */
    suspend fun publishSnapshot(
        tempFile: File,
        rows: AcquisitionRows,
        toS: Long,
        appVersion: String,
        exportId: String,
        exportedAtMs: Long,
        snapshotProvider: () -> AcquisitionExportSnapshot,
        coverage: () -> List<PruningCoverageRecord>,
        destination: ExportPublicationDestination,
        receiptSinks: List<ExportReceiptSink>,
        afterLinearizationHook: (() -> Unit)? = null,
    ): ExportPublicationResult<AcquisitionExportResult> = ExportPublicationSeam.publish(
        tempFile = tempFile,
        stageArchive = { tmpOut ->
            val snapshot = snapshotProvider()
            val linkJson = LinkLedgerExport.toRedactedJson(snapshot.linkRecords)
            val offloadJson = snapshot.offloadAttempts?.let { attempts ->
                HistoryOffloadLedgerExport.toRedactedJson(
                    attempts = attempts,
                    latches = snapshot.offloadLatches,
                )
            }
            val descriptor = buildSnapshotDescriptor(
                exportId = exportId,
                exportedAtMs = exportedAtMs,
                exportedLinkRecords = snapshot.linkRecords,
                exportedOffloadAttempts = snapshot.offloadAttempts.orEmpty(),
            )
            val result = writeZip(
                out = tmpOut,
                rows = rows,
                toS = toS,
                linkLedgerJson = { linkJson },
                offloadLedgerJson = offloadJson?.let { json -> { json } },
                appVersion = appVersion,
                coverage = coverage,
            )
            result to descriptor
        },
        destination = destination,
        receiptSinks = receiptSinks,
        afterLinearizationHook = afterLinearizationHook,
    )

    /**
     * Writes the complete deterministic acquisition archive to [out].
     *
     * Pre-flight validation runs BEFORE byte 0 is written to [out]: ledger JSONs are produced,
     * parsed, format-checked, and leak-scanned via [LinkLedgerRedactor.findPiiLeaks]; `schema.json`
     * is built, checked against [CSV_HEADER], and leak-scanned; and pruning coverage is loaded from
     * the explicit [coverage] provider (never silently defaulting to empty), schema/enum/allowlist
     * validated, canonically ordered, and raw+decoded leak-scanned. Any violation throws with 0
     * bytes written to [out] and zero PII echoed in the error message.
     */
    suspend fun writeZip(
        out: OutputStream,
        rows: AcquisitionRows,
        toS: Long,
        linkLedgerJson: () -> String,
        offloadLedgerJson: (() -> String)?,
        appVersion: String,
        coverage: () -> List<PruningCoverageRecord>,
        rawCoverageJson: (() -> String)? = null,
    ): AcquisitionExportResult {
        validateWindowBounds(toS)
        checkNoPii("app_version", appVersion)
        checkNoPii("app_version", RawBundleExport.encodeCanonicalJson(appVersion))
        val linkText = readSource(FILE_LEDGER, linkLedgerJson)
        JsonTextAudit(FILE_LEDGER, linkText).check(LinkLedgerExport.FORMAT_ID)
        val offloadText = offloadLedgerJson?.let {
            readSource(FILE_OFFLOAD_LEDGER, it).also { text ->
                JsonTextAudit(FILE_OFFLOAD_LEDGER, text).check(HistoryOffloadLedgerExport.FORMAT_ID)
            }
        }
        val schemaText = buildSchemaJson()
        JsonTextAudit(FILE_SCHEMA, schemaText).check()
        RawBundleExport.validateSchemaAgainstCsv(schemaText, "$CSV_HEADER\n")

        // Strict coverage preflight BEFORE byte 0 of ZIP output (Codex §6.2, L08, L09).
        val validatedCoverage = if (rawCoverageJson != null) {
            val rawText = readSource("coverage", rawCoverageJson)
            CoveragePreflightAudit.parseAndValidateCoverageArrayJson(rawText)
        } else {
            val loaded = readSource("coverage", coverage)
            CoveragePreflightAudit.validateRecords(loaded)
            loaded
        }.sortedWith(PruningCoverageRecord.CANONICAL_COMPARATOR)

        val serializedCoverageArray = RawBundleExport.encodeCanonicalJson(
            validatedCoverage.map { it.toCanonicalMap() },
        )
        // Re-audit serialized coverage JSON (schema allowlist + raw & decoded leak scan) before byte 0.
        CoveragePreflightAudit.parseAndValidateCoverageArrayJson(serializedCoverageArray)
        val unexportedPrunedCount = validatedCoverage
            .filter { it.exportedThroughMs == null }
            .fold(0L) { acc, record -> StorageLifecycleConstants.addCountChecked(acc, record.count) }

        val archiveSink = object : FilterOutputStream(out) {
            override fun write(b: ByteArray, off: Int, len: Int) = this.out.write(b, off, len)
            override fun close() = Unit
        }
        return ZipOutputStream(archiveSink).use { zos ->
            val files = LinkedHashMap<String, AcquisitionExportResult.FileDigest>()
            val (csvDigest, csvStats) = writeStreamedEntry(zos, FILE_CSV) { entryOut ->
                writeCsv(BufferedWriter(OutputStreamWriter(entryOut, Charsets.UTF_8), 8192), rows, toS)
            }
            files[FILE_CSV] = csvDigest
            files[FILE_LEDGER] = writeBytesEntry(zos, FILE_LEDGER, linkText.toByteArray(Charsets.UTF_8))
            if (offloadText != null) {
                files[FILE_OFFLOAD_LEDGER] =
                    writeBytesEntry(zos, FILE_OFFLOAD_LEDGER, offloadText.toByteArray(Charsets.UTF_8))
            }
            files[FILE_SCHEMA] = writeBytesEntry(zos, FILE_SCHEMA, schemaText.toByteArray(Charsets.UTF_8))

            val manifestText = buildManifestJson(
                appVersion = appVersion,
                fromS = toS - WINDOW_SECONDS,
                toS = toS,
                csvStats = csvStats,
                files = files,
                linkFormat = LinkLedgerExport.FORMAT_ID,
                offloadFormat = HistoryOffloadLedgerExport.FORMAT_ID.takeIf { offloadText != null },
                coverage = validatedCoverage,
                unexportedPrunedCount = unexportedPrunedCount,
            )
            JsonTextAudit(FILE_MANIFEST, manifestText).check(FORMAT_ID)
            zos.putNextEntry(ZipEntry(FILE_MANIFEST).apply { time = 0L })
            zos.write(manifestText.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.finish()
            zos.flush()
            AcquisitionExportResult(
                csv = csvStats,
                files = files,
                coverageCount = validatedCoverage.size,
                unexportedPrunedCount = unexportedPrunedCount,
            )
        }
    }

    private fun validateWindowBounds(toS: Long) {
        if (toS < Instant.MIN.epochSecond + WINDOW_SECONDS || toS > Instant.MAX.epochSecond) {
            throw IllegalArgumentException("Acquisition export window out of range")
        }
    }

    private inline fun <T> readSource(name: String, read: () -> T): T = try {
        read()
    } catch (e: CancellationException) {
        throw e
    } catch (e: StorageLifecycleException) {
        throw e
    } catch (_: Exception) {
        error("Acquisition export could not read $name")
    }

    private fun checkNoPii(name: String, text: String) {
        if (LinkLedgerRedactor.findPiiLeaks(text).isNotEmpty()) {
            error("Acquisition export aborted: unredacted identifier in $name")
        }
    }

    // Android's org.json accepts non-JSON tokens and replaces duplicate members before inspection.
    private class JsonTextAudit(private val name: String, private val text: String) {
        private var pos = 0

        fun check(expectedFormat: String? = null) {
            checkNoPii(name, text)
            if (!Charsets.UTF_8.newEncoder().canEncode(text)) invalid()
            objectValue(0, expectedFormat)
            space()
            if (pos != text.length) invalid()
        }

        private fun objectValue(depth: Int, expectedFormat: String? = null) {
            expect('{')
            val keys = HashSet<String>()
            if (!take('}')) {
                do {
                    val key = string()
                    if (!keys.add(key)) invalid()
                    expect(':')
                    if (expectedFormat != null && key == "format") {
                        if (string() != expectedFormat) invalid()
                    } else {
                        value(depth + 1)
                    }
                } while (take(','))
                expect('}')
            }
            if (expectedFormat != null && "format" !in keys) invalid()
        }

        private fun value(depth: Int) {
            if (depth > 64) invalid()
            space()
            when (text.getOrNull(pos) ?: invalid()) {
                '{' -> objectValue(depth)
                '[' -> {
                    pos++
                    if (!take(']')) {
                        do {
                            value(depth + 1)
                        } while (take(','))
                        expect(']')
                    }
                }
                '"' -> string()
                't' -> literal("true")
                'f' -> literal("false")
                'n' -> literal("null")
                '-', in '0'..'9' -> {
                    val number = JSON_NUMBER.matchAt(text, pos) ?: invalid()
                    pos = number.range.last + 1
                }
                else -> invalid()
            }
        }

        private fun string(): String {
            expect('"')
            var segmentStart = pos
            var decoded: StringBuilder? = null
            while (pos < text.length) {
                val ch = text[pos++]
                when {
                    ch == '"' -> {
                        val result = decoded?.append(text, segmentStart, pos - 1)?.toString()
                            ?: text.substring(segmentStart, pos - 1)
                        checkNoPii(name, result)
                        return result
                    }
                    ch == '\\' -> {
                        val builder = decoded ?: StringBuilder().also { decoded = it }
                        builder.append(text, segmentStart, pos - 1)
                        val escaped = text.getOrNull(pos++) ?: invalid()
                        builder.append(when (escaped) {
                            '"', '\\', '/' -> escaped
                            'b' -> '\b'
                            'f' -> '\u000c'
                            'n' -> '\n'
                            'r' -> '\r'
                            't' -> '\t'
                            'u' -> unicodeEscape()
                            else -> invalid()
                        })
                        segmentStart = pos
                    }
                    ch < ' ' -> invalid()
                }
            }
            invalid()
        }

        private fun unicodeEscape(): Char {
            var code = 0
            repeat(4) {
                val digit = when (val ch = text.getOrNull(pos++) ?: invalid()) {
                    in '0'..'9' -> ch - '0'
                    in 'a'..'f' -> ch - 'a' + 10
                    in 'A'..'F' -> ch - 'A' + 10
                    else -> invalid()
                }
                code = (code shl 4) or digit
            }
            return code.toChar()
        }

        private fun literal(token: String) {
            if (!text.startsWith(token, pos)) invalid()
            pos += token.length
        }

        private fun space() {
            while (pos < text.length) {
                when (text[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }

        private fun take(ch: Char): Boolean {
            space()
            if (text.getOrNull(pos) != ch) return false
            pos++
            return true
        }

        private fun expect(ch: Char) {
            if (!take(ch)) invalid()
        }

        private fun invalid(): Nothing = error("Acquisition export aborted: invalid $name")
    }

    private fun validateProvenance(tsSource: String, recvMs: Long?, isAlt: Boolean) {
        if (tsSource !in TsStorageSource.VALID_TAGS) {
            throw IllegalStateException("Acquisition export invalid ts_source")
        }
        if (isAlt && tsSource == TsStorageSource.UNKNOWN_LEGACY.wireTag) {
            throw IllegalStateException("Acquisition export invalid alt ts_source")
        }
        if (tsSource == TsStorageSource.PHONE_RECEIPT.wireTag && (recvMs == null || recvMs <= 0L)) {
            throw IllegalStateException("Acquisition export phone-receipt requires positive recv_ms")
        }
        if (tsSource == TsStorageSource.UNKNOWN_LEGACY.wireTag && recvMs != null) {
            throw IllegalStateException("Acquisition export unknown-legacy requires null recv_ms")
        }
        if (recvMs != null && recvMs <= 0L) {
            throw IllegalStateException("Acquisition export recv_ms must be positive")
        }
    }

    private fun incrementCount(map: MutableMap<String, Int>, key: String) {
        map[key] = (map[key] ?: 0) + 1
    }

    private fun writeRow(
        out: Writer,
        ts: Long,
        stream: String,
        hrBpm: Int?,
        rrMs: Int?,
        tsSource: String,
        recvMs: Long?,
    ) {
        out.write(ts.toString())
        out.write(','.code)
        out.write(DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochSecond(ts)))
        out.write(','.code)
        out.write(stream)
        out.write(','.code)
        if (hrBpm != null) out.write(hrBpm.toString())
        out.write(','.code)
        if (rrMs != null) out.write(rrMs.toString())
        out.write(','.code)
        out.write(tsSource)
        out.write(','.code)
        if (recvMs != null) out.write(recvMs.toString())
        out.write('\n'.code)
    }

    private fun buildManifestJson(
        appVersion: String,
        fromS: Long,
        toS: Long,
        csvStats: AcquisitionCsvStats,
        files: Map<String, AcquisitionExportResult.FileDigest>,
        linkFormat: String,
        offloadFormat: String?,
        coverage: List<PruningCoverageRecord>,
        unexportedPrunedCount: Long,
    ): String {
        val fileMap = LinkedHashMap<String, Any?>(files.size)
        for ((name, digest) in files) {
            fileMap[name] = linkedMapOf<String, Any?>(
                "bytes" to digest.bytes,
                "sha256" to digest.sha256,
            )
        }
        val ledgerFormats = linkedMapOf<String, Any?>(
            FILE_LEDGER to linkFormat,
            FILE_OFFLOAD_LEDGER to offloadFormat,
        )
        val root = linkedMapOf<String, Any?>(
            "app_version" to appVersion,
            "counts" to linkedMapOf<String, Any?>(
                STREAM_HR to csvStats.hr,
                STREAM_HR_ALT to csvStats.hrAlt,
                STREAM_RR to csvStats.rr,
            ),
            "coverage" to coverage.map { it.toCanonicalMap() },
            "files" to fileMap,
            "format" to FORMAT_ID,
            "ledger_formats" to ledgerFormats,
            "redaction" to linkedMapOf<String, Any?>(
                "leak_classes" to REDACTION_LEAK_CLASSES,
                "result" to "clean",
                "scanner" to "link-ledger-redactor",
            ),
            "schema_version" to SCHEMA_VERSION,
            "ts_source_counts" to csvStats.tsSourceCounts,
            "unexported_pruned_count" to unexportedPrunedCount,
            "window" to linkedMapOf<String, Any?>(
                "from_unix_s" to fromS,
                "to_unix_s" to toS,
            ),
        )
        return RawBundleExport.encodeCanonicalJson(root) + "\n"
    }

    private inline fun <T> writeStreamedEntry(
        zos: ZipOutputStream,
        name: String,
        writeBody: (OutputStream) -> T,
    ): Pair<AcquisitionExportResult.FileDigest, T> {
        val entry = ZipEntry(name).apply { time = 0L }
        zos.putNextEntry(entry)
        val md = MessageDigest.getInstance("SHA-256")
        val counter = CountingOutputStream(zos)
        val digestOut = DigestOutputStream(counter, md)
        val result = writeBody(digestOut)
        digestOut.flush()
        zos.closeEntry()
        return AcquisitionExportResult.FileDigest(
            bytes = counter.count,
            sha256 = md.digest().toHexLower(),
        ) to result
    }

    private fun writeBytesEntry(
        zos: ZipOutputStream,
        name: String,
        bytes: ByteArray,
    ): AcquisitionExportResult.FileDigest = writeStreamedEntry(zos, name) { entryOut ->
        entryOut.write(bytes)
    }.first

    private class CountingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        var count: Long = 0L
            private set

        override fun write(b: Int) {
            out.write(b)
            count += 1L
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            count += len.toLong()
        }
    }

    private fun ByteArray.toHexLower(): String {
        val chars = CharArray(size * 2)
        val hex = "0123456789abcdef"
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }
}
