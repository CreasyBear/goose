package com.noop.ble.ledger

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.noop.data.ArchivalGuardStatus
import com.noop.data.ExportReceipt
import com.noop.data.ExportReceiptSink
import com.noop.data.LifecyclePruneResult
import com.noop.data.PersistedCoverageRow
import com.noop.data.PruneFaultHook
import com.noop.data.PruneFaultPoint
import com.noop.data.PruneOutcome
import com.noop.data.PruningCoverageRecord
import com.noop.data.PruningReason
import com.noop.data.PruningStore
import com.noop.data.SqliteStorageLifecycle
import com.noop.data.StorageLifecycleConstants
import com.noop.data.StorageLifecycleException
import com.noop.data.StoragePressureSnapshot
import com.noop.protocol.PacketStreamKey
import com.noop.stability.DbMaintenanceResult
import com.noop.stability.SqliteMaintenance
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.SortedMap
import java.util.TreeMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.round

/**
 * Idempotent MAC address and WHOOP serial redactor for link-ledger persistence and JSON exports
 * (issues #89-#91).
 *
 * Guarantee: `redact(redact(s)) == redact(s)` for all strings `s`, and [findPiiLeaks] detects any
 * raw MAC address or WHOOP serial that would violate export hygiene.
 */
object LinkLedgerRedactor {
    private val RAW_COLON_MAC = Regex("([0-9A-Fa-f]{2})(?::[0-9A-Fa-f]{2}){4}:([0-9A-Fa-f]{2})")
    private val RAW_HYPHEN_MAC = Regex("([0-9A-Fa-f]{2})(?:-[0-9A-Fa-f]{2}){4}-([0-9A-Fa-f]{2})")
    private val RAW_WHOOP_SERIAL = Regex("WHOOP (\\d[0-9A-Za-z]{5,})")
    private val RAW_ADOPTED_WHOOP_ID = Regex("whoop-([0-9A-Za-z]{2})([0-9A-Za-z]{4,})(?![0-9A-Za-z:])")
    private val RAW_ADOPTED_OURA_ID = Regex("oura-([0-9A-Za-z]{2})([0-9A-Za-z]{4,})(?![0-9A-Za-z:])")
    private val RAW_SERIAL_KV = Regex("(serial=)([0-9A-Za-z]{6,})", RegexOption.IGNORE_CASE)
    private val RAW_BARE_WHOOP_SERIAL = Regex("\\b([45][A-Z][0-9A-Z]{6,12})\\b")

    private val LEAK_COLON_MAC = Regex("[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}")
    private val LEAK_HYPHEN_MAC = Regex("[0-9A-Fa-f]{2}-[0-9A-Fa-f]{2}-[0-9A-Fa-f]{2}-[0-9A-Fa-f]{2}-[0-9A-Fa-f]{2}-[0-9A-Fa-f]{2}")
    private val LEAK_WHOOP_SERIAL = Regex("WHOOP (\\d[0-9A-Za-z]{5,})")
    private val LEAK_BARE_WHOOP_SERIAL = Regex("\\b[45][A-Z][0-9A-Z]{6,12}\\b")

    /**
     * Strip raw MAC addresses and WHOOP serials idempotently.
     */
    fun redact(raw: String): String =
        raw
            .replace(RAW_COLON_MAC) { m -> "${m.groupValues[1].uppercase(Locale.US)}:XX:XX:XX:XX:${m.groupValues[2].uppercase(Locale.US)}" }
            .replace(RAW_HYPHEN_MAC) { m -> "${m.groupValues[1].uppercase(Locale.US)}-XX-XX-XX-XX-${m.groupValues[2].uppercase(Locale.US)}" }
            .replace(RAW_WHOOP_SERIAL, "WHOOP <serial>")
            .replace(RAW_ADOPTED_WHOOP_ID) { m ->
                val tail = m.groupValues[2]
                if (tail.any { it.isDigit() }) "whoop-${m.groupValues[1]}..." else m.value
            }
            .replace(RAW_ADOPTED_OURA_ID) { m ->
                val tail = m.groupValues[2]
                if (tail.any { it.isDigit() }) "oura-${m.groupValues[1]}..." else m.value
            }
            .replace(RAW_SERIAL_KV, "$1<serial>")
            .replace(RAW_BARE_WHOOP_SERIAL) { m ->
                val token = m.groupValues[1]
                if (token.any { it.isDigit() }) "<serial>" else token
            }

    /** Return human-readable leak categories present in [text], or empty list if clean. */
    fun findPiiLeaks(text: String): List<String> {
        val leaks = ArrayList<String>()
        if (LEAK_COLON_MAC.containsMatchIn(text)) leaks.add("colon_mac")
        if (LEAK_HYPHEN_MAC.containsMatchIn(text)) leaks.add("hyphen_mac")
        if (LEAK_WHOOP_SERIAL.containsMatchIn(text)) leaks.add("whoop_serial")
        if (LEAK_BARE_WHOOP_SERIAL.containsMatchIn(text)) leaks.add("bare_whoop_serial")
        return leaks
    }
}

/**
 * Internal device key for the ledger and capability tables (C3).
 *
 * [LinkLedgerRedactor] keeps only the first and last address octets, which is right for display and wrong as
 * a key: two straps sharing those octets would merge. The key is a truncated SHA-256 of the normalised id, so
 * distinct ids stay distinct. It is never exported: with the display mask beside it, the hash would give the
 * masked octets back to anyone willing to try them.
 */
object LinkDeviceKey {
    fun of(deviceId: String): String = "dev_" + sha256Hex(deviceId.trim().uppercase(Locale.US).ifBlank { "unknown" }).take(16)

    /** One-way fingerprint of an advertised name, for the changed/unchanged comparison only. */
    fun nameHash(advertisedName: String): String = sha256Hex(advertisedName.trim()).take(16)

    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}

/** Values of the v2 identity columns. Strings, because they are stored and exported as written. */
object LinkIdentity {
    const val HELLO_NONE = "none"
    const val HELLO_PENDING = "pending"
    const val HELLO_DECODED = "decoded"
    const val HELLO_UNKNOWN_SHAPE = "unknown_shape"

    const val FW_SOURCE_HELLO = "hello"
    const val FW_SOURCE_DIS = "dis"
    const val FW_SOURCE_NONE = "none"

    const val BOND_REFUSAL_SMP_AUTH = "smp_auth"
    const val BOND_REFUSAL_HELLO_UNANSWERED = "hello_unanswered"

    const val DIS_NOT_ATTEMPTED = "not_attempted"
    const val DIS_COMPLETE = "complete"
    const val DIS_PARTIAL = "partial"
    const val DIS_REFUSED = "refused"
    const val DIS_NO_SERVICE = "no_service"

    const val DIS_READ_UNBONDED = "unbonded"
    const val DIS_READ_BONDED = "bonded"

    const val VARIANT_UNRESOLVED = "unresolved"
    const val DISCONNECT_PROCESS_DEATH = "process-death"
    const val SERIAL_PREFIX_CHARS = 3
}

/**
 * Per-link diagnostic ledger record (issues #89-#91; identity columns added in schema v2).
 */
data class LinkLedgerRecord(
    val linkId: String,
    val startedAtMs: Long,
    val endedAtMs: Long? = null,
    val redactedDeviceId: String,
    val firmwareVersion: String? = null,
    val hardwareFamily: String = "unknown",
    val bondState: String = "BOND_NONE",
    val helloShapeBytes: Int? = null,
    val clockOffsetMs: Long? = null,
    val clockRttMs: Long? = null,
    val historyServed: Boolean = false,
    val historyRecords: Int = 0,
    val rrUnitRatio: Double? = null,
    val rrUnitVerdict: RrUnitVerdict? = null,
    val packetTypeCounts: Map<String, Int> = emptyMap(),
    val disconnectReason: String? = null,
    val gapCount: Int = 0,
    val deviceKey: String = LinkDeviceKey.of(redactedDeviceId),
    val helloState: String = LinkIdentity.HELLO_NONE,
    val helloHexWindow: String? = null,
    val helloPrepBits: Long? = null,
    val fwSource: String = LinkIdentity.FW_SOURCE_NONE,
    val firmwareChangedFrom: String? = null,
    /** Null when there was no earlier name to compare with. The name itself is never stored. */
    val advertisedNameChanged: Boolean? = null,
    val bondRefusal: String? = null,
    val disState: String = LinkIdentity.DIS_NOT_ATTEMPTED,
    val disReadBond: String? = null,
    val disModel: String? = null,
    val disHwRev: String? = null,
    val disFwRev: String? = null,
    val disSerialPrefix: String? = null,
    val variant: String = LinkIdentity.VARIANT_UNRESOLVED,
    /** Verified framed packets by raw type byte (#100). Empty on rows written before schema v3. */
    val packetInventory: PacketInventory = PacketInventory.EMPTY,
    /** Outcome status of the post-SET_CLOCK GET_CLOCK readback (#95). Null when no post-SET readback landed. */
    val clockStatus: ClockOffsetReason? = null,
    /** Measured elapsed ms of the stored fully reported R-R window (#96). */
    val rrWindowMs: Long? = null,
    /** Beat count summed in the stored fully reported R-R window (#96). */
    val rrBeatCount: Int? = null,
    /** Local private stream arm/disarm observations (#104) and armed intervals (#105). Never exported to redacted share JSON. */
    val streamArm: StreamArmLog = StreamArmLog.EMPTY,
) {
    /** Return a redacted, canonically sorted copy safe for storage and JSON export. */
    fun sanitized(): LinkLedgerRecord {
        val sortedCounts: SortedMap<String, Int> = TreeMap()
        for ((k, v) in packetTypeCounts) {
            if (v > 0) sortedCounts[LinkLedgerRedactor.redact(k)] = v
        }
        val cleanRrRatio = rrUnitRatio?.let { round(it * 1_000_000.0) / 1_000_000.0 }?.takeIf { it.isFinite() }
        val cleanRrWindowMs = rrWindowMs?.takeIf { it >= RrUnitVerifier.REPORT_WINDOW_MS }
        val cleanRrBeatCount = rrBeatCount?.takeIf { it > 0 }
        val hasCompleteRr = cleanRrRatio != null &&
            rrUnitVerdict != null &&
            cleanRrWindowMs != null &&
            cleanRrBeatCount != null
        return copy(
            linkId = LinkLedgerRedactor.redact(linkId),
            redactedDeviceId = LinkLedgerRedactor.redact(redactedDeviceId.ifBlank { "unknown" }),
            firmwareVersion = firmwareVersion?.let { LinkLedgerRedactor.redact(it) },
            hardwareFamily = LinkLedgerRedactor.redact(hardwareFamily.ifBlank { "unknown" }),
            bondState = LinkLedgerRedactor.redact(bondState.ifBlank { "BOND_NONE" }),
            historyRecords = historyRecords.coerceAtLeast(0),
            rrUnitRatio = if (hasCompleteRr) cleanRrRatio else null,
            rrUnitVerdict = if (hasCompleteRr) rrUnitVerdict else null,
            rrWindowMs = if (hasCompleteRr) cleanRrWindowMs else null,
            rrBeatCount = if (hasCompleteRr) cleanRrBeatCount else null,
            packetTypeCounts = sortedCounts,
            disconnectReason = disconnectReason?.let { LinkLedgerRedactor.redact(it) },
            gapCount = gapCount.coerceAtLeast(0),
            firmwareChangedFrom = firmwareChangedFrom?.let { LinkLedgerRedactor.redact(it) },
            disModel = disModel?.let { LinkLedgerRedactor.redact(it) },
            disHwRev = disHwRev?.let { LinkLedgerRedactor.redact(it) },
            disFwRev = disFwRev?.let { LinkLedgerRedactor.redact(it) },
            disSerialPrefix = disSerialPrefix?.trim()?.take(LinkIdentity.SERIAL_PREFIX_CHARS)?.ifEmpty { null },
            packetInventory = packetInventory.canonical(),
            streamArm = StreamArmCodec.canonical(streamArm),
        )
    }

    /**
     * Canonical SHA-256 digest of this exact persisted link revision (including private persisted
     * fields so any subsequent mutation to the row invalidates prior export receipts).
     */
    fun contentDigestSha256(): String {
        val clean = sanitized()
        val exportedJson = LinkLedgerExport.toRedactedJson(listOf(clean))
        val privateSuffix = "|${clean.deviceKey}|${clean.helloHexWindow.orEmpty()}|${StreamArmCodec.encode(clean.streamArm)}"
        return StorageLifecycleConstants.sha256HexUtf8("link_ledger|$exportedJson$privateSuffix")
    }

    /** Builds an exact [ExportReceipt] for a closed link revision. */
    fun toExportReceipt(exportedAtMs: Long, exportId: String): ExportReceipt {
        if (endedAtMs == null) throw StorageLifecycleException("cannot_receipt_open_link")
        val clean = sanitized()
        return ExportReceipt(
            store = PruningStore.LINK_LEDGER,
            rowKey = clean.linkId,
            contentSha256 = clean.contentDigestSha256(),
            exportedThroughMs = clean.startedAtMs,
            exportedAtMs = exportedAtMs,
            exportId = exportId,
        )
    }
}

/**
 * Result of lifecycle-safe guarded in-place transactional link ledger restore.
 */
sealed interface LinkRestoreResult {
    data class Imported(
        val importedLinkCount: Int,
        val replacedExportedCount: Int,
        val importedCapabilityCount: Int,
        val coverageRecords: List<PruningCoverageRecord>,
    ) : LinkRestoreResult

    data class RefusedUnexportedLocalData(
        val unexportedRowCount: Int,
        val oldestUnexportedTsMs: Long,
    ) : LinkRestoreResult

    data object IgnoredInvalid : LinkRestoreResult
}

/**
 * Persistent/in-memory store for per-link diagnostic [LinkLedgerRecord]s (#89-#91, W6.3 lifecycle).
 */
interface LinkLedgerStore : ExportReceiptSink {
    override val supportedStores: Set<PruningStore> get() = setOf(PruningStore.LINK_LEDGER)

    fun upsert(record: LinkLedgerRecord): LinkLedgerRecord
    fun findById(linkId: String): LinkLedgerRecord?
    fun all(): List<LinkLedgerRecord>
    fun recent(limit: Int = 100): List<LinkLedgerRecord>
    fun latestForDevice(deviceKey: String): LinkLedgerRecord?
    fun count(): Int

    /** Record the firmware this link replaced, once. A later call for the same link changes nothing. */
    fun setFirmwareChangedFromOnce(linkId: String, previousFirmware: String): Boolean

    /** Close rows a dead process left open at their last durable receipt, or start if none is known. */
    fun closeOrphans(): Int

    /**
     * Non-blocking orphan close for latency-critical BLE callback threads (RC-H6 T3-2).
     * Implementations backed by an ordered async IO writer enqueue this in strict FIFO order;
     * synchronous implementations run [closeOrphans] inline.
     */
    fun enqueueCloseOrphans() {
        closeOrphans()
    }

    /**
     * Drain all previously enqueued asynchronous ledger writes before export, disconnect
     * verification, or shutdown (RC-H6 T3-2). Synchronous implementations return `true` immediately.
     */
    fun flush(timeoutMs: Long = DEFAULT_FLUSH_TIMEOUT_MS): Boolean = true

    fun pruneOldRecords(
        nowMs: Long,
        maxRecords: Int = DEFAULT_MAX_RECORDS,
        maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
    ): Int
    fun runMaintenance(): DbMaintenanceResult
    fun exportRedactedJson(records: List<LinkLedgerRecord> = all()): String =
        LinkLedgerExport.toRedactedJson(records)

    override fun recordExportReceipts(receipts: List<ExportReceipt>): Int = 0
    fun exportReceipts(): List<ExportReceipt> = emptyList()
    fun pruningCoverage(): List<PruningCoverageRecord> = emptyList()

    fun archivalGuardStatus(
        nowMs: Long,
        maxRecords: Int = DEFAULT_MAX_RECORDS,
        maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
        pressure: StoragePressureSnapshot,
    ): ArchivalGuardStatus = ArchivalGuardStatus.Clean

    fun pruneWithLifecycle(
        nowMs: Long,
        maxRecords: Int = DEFAULT_MAX_RECORDS,
        maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
        pressure: StoragePressureSnapshot,
        operationId: String,
        maxBatchVictims: Int = StorageLifecycleConstants.DEFAULT_BOUNDED_PRUNE_LIMIT,
    ): LifecyclePruneResult {
        val pruned = pruneOldRecords(nowMs = nowMs, maxRecords = maxRecords, maxAgeMs = maxAgeMs)
        return LifecyclePruneResult.Committed(
            PruneOutcome(
                store = PruningStore.LINK_LEDGER,
                operationId = operationId,
                deletedCount = pruned.toLong(),
                coverageRecords = emptyList(),
                guardStatus = ArchivalGuardStatus.Clean,
            ),
        )
    }

    companion object {
        const val DEFAULT_MAX_RECORDS: Int = 2_000
        const val DEFAULT_MAX_AGE_MS: Long = 90L * 86_400_000L
        const val DEFAULT_FLUSH_TIMEOUT_MS: Long = 10_000L
        internal const val ESTIMATED_ROW_BYTES: Long = 512L
    }
}

private data class LinkCandidateRow(
    val linkId: String,
    val startedAtMs: Long,
    val isClosed: Boolean,
    val receiptThroughMs: Long?,
) {
    val isExported: Boolean get() = receiptThroughMs != null
}

private data class LinkPrunePlan(
    val guardStatus: ArchivalGuardStatus,
    val victimIds: List<String>,
    val coverageRecords: List<PruningCoverageRecord>,
)

private fun buildLinkPrunePlan(
    rows: List<LinkCandidateRow>,
    nowMs: Long,
    maxRecords: Int,
    maxAgeMs: Long,
    pressure: StoragePressureSnapshot,
    maxBatchVictims: Int,
): LinkPrunePlan {
    if (nowMs < 0L) throw StorageLifecycleException("invalid_now_ms")
    if (maxBatchVictims <= 0) throw StorageLifecycleException("invalid_max_victims")
    val safeMax = maxRecords.coerceAtLeast(0)

    // Active open links (endedAtMs == null) are NEVER selected for deletion.
    val closedRows = rows.filter { it.isClosed }
    val ageCandidateIds = if (maxAgeMs >= 0L) {
        val cutoffMs = nowMs - maxAgeMs
        closedRows.asSequence().filter { it.startedAtMs < cutoffMs }.map { it.linkId }.toHashSet()
    } else {
        emptySet()
    }

    val capCandidateIds = closedRows
        .sortedWith(compareByDescending<LinkCandidateRow> { it.startedAtMs }.thenByDescending { it.linkId })
        .drop(safeMax)
        .map { it.linkId }
        .toHashSet()

    val ordinaryCandidates = closedRows.filter { it.linkId in ageCandidateIds || it.linkId in capCandidateIds }
    val unexportedOrdinary = ordinaryCandidates.filter { !it.isExported }
    val allUnexportedClosed = closedRows.filter { !it.isExported }

    val guardStatus = when {
        pressure.isDiskHardPressure -> ArchivalGuardStatus.HardCapWarning(
            unexportedRows = allUnexportedClosed.size.toLong(),
            oldestTs = allUnexportedClosed.minOfOrNull { it.startedAtMs },
            bytes = allUnexportedClosed.size.toLong() * LinkLedgerStore.ESTIMATED_ROW_BYTES,
            freeDiskBytes = pressure.freeDiskBytes,
            hardRawCapBytes = pressure.hardRawCapBytes,
        )
        unexportedOrdinary.isNotEmpty() -> ArchivalGuardStatus.ArchivalRecommended(
            unexportedRows = unexportedOrdinary.size.toLong(),
            oldestTs = unexportedOrdinary.minOf { it.startedAtMs },
            bytes = unexportedOrdinary.size.toLong() * LinkLedgerStore.ESTIMATED_ROW_BYTES,
        )
        else -> ArchivalGuardStatus.Clean
    }

    val oldestFirstOrder = compareBy<LinkCandidateRow> { it.startedAtMs }.thenBy { it.linkId }

    if (!pressure.isDiskHardPressure) {
        // Shared bounded victim budget applied to ordinary exported retention as well (age ∪ count deduplicated).
        val exportedAge = closedRows
            .filter { it.isExported && it.linkId in ageCandidateIds }
            .sortedWith(oldestFirstOrder)
            .take(maxBatchVictims)
        val remainingBudget = (maxBatchVictims - exportedAge.size).coerceAtLeast(0)
        val exportedCapOnly = closedRows
            .filter { it.isExported && it.linkId !in ageCandidateIds && it.linkId in capCandidateIds }
            .sortedWith(oldestFirstOrder)
            .take(remainingBudget)

        val coverage = ArrayList<PruningCoverageRecord>(2)
        if (exportedAge.isNotEmpty()) {
            coverage.add(linkCoverageFor(exportedAge, PruningReason.RETENTION_AGE, nowMs))
        }
        if (exportedCapOnly.isNotEmpty()) {
            coverage.add(linkCoverageFor(exportedCapOnly, PruningReason.RETENTION_ROW_CAP, nowMs))
        }
        return LinkPrunePlan(
            guardStatus = guardStatus,
            victimIds = (exportedAge + exportedCapOnly).map { it.linkId },
            coverageRecords = coverage,
        )
    }

    // Hard disk-floor emergency: prune eligible exported closed rows first, then minimum bounded unexported set.
    val exportedSorted = closedRows.filter { it.isExported }.sortedWith(oldestFirstOrder)
    val unexportedSorted = closedRows.filter { !it.isExported }.sortedWith(oldestFirstOrder)

    val selectedExported = exportedSorted.take(maxBatchVictims)
    val remainingBudget = (maxBatchVictims - selectedExported.size).coerceAtLeast(0)
    val selectedUnexported = if (selectedExported.isEmpty() && remainingBudget > 0) {
        unexportedSorted.take(remainingBudget)
    } else {
        emptyList()
    }

    val coverage = ArrayList<PruningCoverageRecord>(2)
    if (selectedExported.isNotEmpty()) {
        coverage.add(linkCoverageFor(selectedExported, PruningReason.EMERGENCY_DISK_FLOOR_EXPORTED, nowMs))
    }
    if (selectedUnexported.isNotEmpty()) {
        coverage.add(linkCoverageFor(selectedUnexported, PruningReason.EMERGENCY_DISK_FLOOR_UNEXPORTED, nowMs))
    }
    return LinkPrunePlan(
        guardStatus = guardStatus,
        victimIds = (selectedExported + selectedUnexported).map { it.linkId },
        coverageRecords = coverage,
    )
}

private fun linkCoverageFor(
    victims: List<LinkCandidateRow>,
    reason: PruningReason,
    nowMs: Long,
): PruningCoverageRecord {
    val minTs = victims.minOf { it.startedAtMs }
    val maxTs = victims.maxOf { it.startedAtMs }
    val exportedThrough = if (reason.isUnexportedReason) {
        null
    } else {
        maxOf(victims.maxOf { checkNotNull(it.receiptThroughMs) }, maxTs)
    }
    return PruningCoverageRecord(
        store = PruningStore.LINK_LEDGER,
        droppedFromMs = minTs,
        droppedToMs = maxTs,
        count = victims.size.toLong(),
        reason = reason,
        prunedAtMs = nowMs,
        exportedThroughMs = exportedThrough,
    )
}

/**
 * Deterministic canonical JSON exporter & parser for [LinkLedgerRecord] collections (#89-#91).
 *
 * Guarantees:
 * - Idempotent MAC/serial redaction applied to every field.
 * - Fixed canonical key ordering and stable record sorting (`startedAtMs ASC, linkId ASC`).
 * - Fails closed if any unredacted identifier pattern survives serialization.
 */
object LinkLedgerExport {
    const val FORMAT_ID = "goose-link-ledger-v2"
    const val SCHEMA_VERSION = 2

    fun toRedactedJson(records: List<LinkLedgerRecord>): String {
        val sanitized = records
            .map { it.sanitized() }
            .sortedWith(compareBy<LinkLedgerRecord> { it.startedAtMs }.thenBy { it.linkId })

        val sb = StringBuilder(256 + sanitized.size * 384)
        sb.append("{\n")
        sb.append("  \"format\": ").append(jsonString(FORMAT_ID)).append(",\n")
        sb.append("  \"schema_version\": ").append(SCHEMA_VERSION).append(",\n")
        sb.append("  \"record_count\": ").append(sanitized.size).append(",\n")
        sb.append("  \"records\": [")
        if (sanitized.isNotEmpty()) sb.append('\n')
        sanitized.forEachIndexed { idx, r ->
            appendRecordJson(sb, r)
            if (idx + 1 < sanitized.size) sb.append(',')
            sb.append('\n')
        }
        sb.append(if (sanitized.isNotEmpty()) "  ]\n" else "]\n")
        sb.append("}\n")

        val out = sb.toString()
        val leaks = LinkLedgerRedactor.findPiiLeaks(out)
        if (leaks.isNotEmpty()) {
            throw IllegalStateException("Link ledger export aborted: unredacted identifier (${leaks.joinToString(",")})")
        }
        return out
    }

    fun fromJson(json: String): List<LinkLedgerRecord> {
        val root = JSONObject(json)
        val format = root.optString("format", "")
        if (format != FORMAT_ID) {
            throw IllegalArgumentException("Unsupported link ledger format: '$format'")
        }
        val arr = root.getJSONArray("records")
        val out = ArrayList<LinkLedgerRecord>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val counts = TreeMap<String, Int>()
            val countsObj = o.optJSONObject("packet_type_counts")
            if (countsObj != null) {
                val keys = countsObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    counts[k] = countsObj.getInt(k)
                }
            }
            out.add(
                LinkLedgerRecord(
                    linkId = o.getString("link_id"),
                    startedAtMs = o.getLong("started_at_ms"),
                    endedAtMs = if (o.isNull("ended_at_ms")) null else o.getLong("ended_at_ms"),
                    redactedDeviceId = o.getString("redacted_device_id"),
                    firmwareVersion = if (o.isNull("firmware_version")) null else o.getString("firmware_version"),
                    hardwareFamily = o.getString("hardware_family"),
                    bondState = o.getString("bond_state"),
                    helloShapeBytes = if (o.isNull("hello_shape_bytes")) null else o.getInt("hello_shape_bytes"),
                    clockOffsetMs = if (o.isNull("clock_offset_ms")) null else o.getLong("clock_offset_ms"),
                    clockRttMs = if (o.isNull("clock_rtt_ms")) null else o.getLong("clock_rtt_ms"),
                    historyServed = o.getBoolean("history_served"),
                    historyRecords = o.getInt("history_records"),
                    rrUnitRatio = if (o.isNull("rr_unit_ratio")) null else o.getDouble("rr_unit_ratio"),
                    rrUnitVerdict = if (o.isNull("rr_unit_verdict")) null else RrUnitVerdict.fromWireTag(o.getString("rr_unit_verdict")),
                    packetTypeCounts = counts,
                    disconnectReason = if (o.isNull("disconnect_reason")) null else o.getString("disconnect_reason"),
                    gapCount = o.getInt("gap_count"),
                    helloState = o.getString("hello_state"),
                    helloHexWindow = o.optStringOrNull("hello_hex_window"),
                    helloPrepBits = if (o.isNull("hello_prep_bits")) null else o.getLong("hello_prep_bits"),
                    fwSource = o.getString("fw_source"),
                    firmwareChangedFrom = o.optStringOrNull("firmware_changed_from"),
                    advertisedNameChanged = if (o.isNull("advertised_name_changed")) null else o.getBoolean("advertised_name_changed"),
                    bondRefusal = o.optStringOrNull("bond_refusal"),
                    disState = o.getString("dis_state"),
                    disReadBond = o.optStringOrNull("dis_read_bond"),
                    disModel = o.optStringOrNull("dis_model"),
                    disHwRev = o.optStringOrNull("dis_hw_rev"),
                    disFwRev = o.optStringOrNull("dis_fw_rev"),
                    disSerialPrefix = o.optStringOrNull("dis_serial_prefix")?.take(LinkIdentity.SERIAL_PREFIX_CHARS),
                    variant = o.getString("variant"),
                    // Absent in every export written before W1.3.
                    packetInventory = decodeExportedInventory(o.optJSONObject("packet_inventory")),
                    // Absent in exports written before W4.2/W4.3 (schema v4).
                    clockStatus = o.optStringOrNull("clock_status")?.let { ClockOffsetReason.fromCode(it) },
                    rrWindowMs = if (o.isNull("rr_window_ms")) null else o.getLong("rr_window_ms"),
                    rrBeatCount = if (o.isNull("rr_beat_count")) null else o.getInt("rr_beat_count"),
                ),
            )
        }
        return out
    }

    private fun JSONObject.seen(): PacketSeen =
        PacketSeen(getLong("count"), getLong("first_seen_ms"), getLong("last_seen_ms"))

    private fun decodeExportedInventory(obj: JSONObject?): PacketInventory {
        if (obj == null) return PacketInventory.EMPTY
        return runCatching {
            val types = TreeMap<Int, PacketSeen>()
            obj.optJSONArray("types")?.let { arr ->
                for (i in 0 until arr.length()) arr.getJSONObject(i).let { types[it.getInt("type")] = it.seen() }
            }
            val streams = TreeMap<PacketStreamKey, PacketSeen>()
            obj.optJSONArray("streams")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.getJSONObject(i).let { streams[PacketStreamKey(it.getInt("type"), it.getInt("rev"))] = it.seen() }
                }
            }
            PacketInventory(types, streams, obj.optJSONObject("overflow")?.seen()).canonical()
        }.getOrDefault(PacketInventory.EMPTY)
    }

    /**
     * Read one `packetInventoryJson` cell. A cell that is not the stored shape (bad JSON, a wrong value
     * type, a count below one, a first time after its last) reads as [PacketInventory.EMPTY] for that row
     * and never throws, so one damaged row cannot take the whole query down. The caps are applied again.
     */
    internal fun decodePacketInventoryJson(json: String?): PacketInventory {
        if (json.isNullOrBlank()) return PacketInventory.EMPTY
        return runCatching {
            val root = JSONObject(json)
            fun seen(o: JSONObject): PacketSeen {
                // The typed getters coerce a string or a fraction; only whole JSON numbers are accepted.
                for (k in listOf("n", "f", "l")) require(o.get(k).let { it is Int || it is Long })
                return PacketSeen(o.getLong("n"), o.getLong("f"), o.getLong("l")).also { require(it.valid) }
            }
            fun wireByte(text: String): Int {
                require(text.length in 1..3 && text.all { it in '0'..'9' })
                return text.toInt().also { require(it in 0..255) }
            }
            val types = TreeMap<Int, PacketSeen>()
            root.optJSONObject("t")?.let { t ->
                for (k in t.keys()) types[wireByte(k)] = seen(t.getJSONObject(k))
            }
            val streams = TreeMap<PacketStreamKey, PacketSeen>()
            root.optJSONObject("s")?.let { st ->
                for (k in st.keys()) {
                    val parts = k.split('.')
                    require(parts.size == 2)
                    streams[PacketStreamKey(wireByte(parts[0]), wireByte(parts[1]))] = seen(st.getJSONObject(k))
                }
            }
            for (k in listOf("o", "s", "t")) require(!root.has(k) || root.get(k) is JSONObject)
            PacketInventory(types, streams, root.optJSONObject("o")?.let(::seen)).canonical()
        }.getOrDefault(PacketInventory.EMPTY)
    }

    /** The `packet_inventory` export value: numbers from the row, names and tiers from [PacketSensorMap]. */
    private fun encodeExportedInventory(inventory: PacketInventory): String {
        val inv = inventory.canonical()
        fun times(s: PacketSeen) = "\"first_seen_ms\":${s.firstSeenMs},\"last_seen_ms\":${s.lastSeenMs}"
        val overflow = inv.overflow?.let { "{\"count\":${it.count},${times(it)}}" } ?: "null"
        val streams = inv.streams.entries.joinToString(",") { (key, s) ->
            val d = PacketSensorMap.describeStream(key)
            "{\"count\":${s.count},\"domain\":${jsonString(d.domain.tag)},\"evidence\":${jsonString(d.evidence.tag)}," +
                "${times(s)},\"name\":${jsonString(d.name)},\"rev\":${key.rev},\"type\":${key.type}}"
        }
        val types = inv.types.entries.joinToString(",") { (type, s) ->
            val d = PacketSensorMap.describe(type)
            "{\"class\":${jsonString(d.packetClass.tag)},\"count\":${s.count},\"domain\":${jsonString(d.domain.tag)}," +
                "\"evidence\":${jsonString(d.evidence.tag)},${times(s)},\"name\":${jsonString(d.name)},\"type\":$type}"
        }
        return "{\"overflow\":$overflow,\"streams\":[$streams],\"types\":[$types]," +
            "\"unknown_types\":[${inv.unknownTypes.joinToString(",")}]}"
    }

    private fun JSONObject.optStringOrNull(key: String): String? = if (isNull(key)) null else getString(key)

    internal fun encodePacketCountsJson(counts: Map<String, Int>): String {
        val sorted = TreeMap<String, Int>()
        for ((k, v) in counts) if (v > 0) sorted[k] = v
        val sb = StringBuilder("{")
        var first = true
        for ((k, v) in sorted) {
            if (!first) sb.append(',')
            first = false
            sb.append(jsonString(k)).append(':').append(v)
        }
        sb.append('}')
        return sb.toString()
    }

    internal fun decodePacketCountsJson(json: String?): Map<String, Int> {
        if (json.isNullOrBlank()) return emptyMap()
        val obj = JSONObject(json)
        val out = TreeMap<String, Int>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            out[k] = obj.getInt(k)
        }
        return out
    }

    /** Keys in byte order. The device key is deliberately absent (see [LinkDeviceKey]). */
    private fun appendRecordJson(sb: StringBuilder, r: LinkLedgerRecord) {
        fun str(v: String?) = v?.let(::jsonString) ?: "null"
        val fields = listOf(
            "advertised_name_changed" to (r.advertisedNameChanged?.toString() ?: "null"),
            "bond_refusal" to str(r.bondRefusal),
            "bond_state" to jsonString(r.bondState),
            "clock_offset_ms" to (r.clockOffsetMs?.toString() ?: "null"),
            "clock_rtt_ms" to (r.clockRttMs?.toString() ?: "null"),
            "clock_status" to str(r.clockStatus?.code),
            "dis_fw_rev" to str(r.disFwRev),
            "dis_hw_rev" to str(r.disHwRev),
            "dis_model" to str(r.disModel),
            "dis_read_bond" to str(r.disReadBond),
            "dis_serial_prefix" to str(r.disSerialPrefix),
            "dis_state" to jsonString(r.disState),
            "disconnect_reason" to str(r.disconnectReason),
            "ended_at_ms" to (r.endedAtMs?.toString() ?: "null"),
            "firmware_changed_from" to str(r.firmwareChangedFrom),
            "firmware_version" to str(r.firmwareVersion),
            "fw_source" to jsonString(r.fwSource),
            "gap_count" to r.gapCount.toString(),
            "hardware_family" to jsonString(r.hardwareFamily),
            // Keep the legacy field readable, but never share a raw byte window from an unknown shape.
            "hello_hex_window" to "null",
            "hello_prep_bits" to (r.helloPrepBits?.toString() ?: "null"),
            "hello_shape_bytes" to (r.helloShapeBytes?.toString() ?: "null"),
            "hello_state" to jsonString(r.helloState),
            "history_records" to r.historyRecords.toString(),
            "history_served" to r.historyServed.toString(),
            "link_id" to jsonString(r.linkId),
            "packet_inventory" to encodeExportedInventory(r.packetInventory),
            "packet_type_counts" to encodePacketCountsJson(r.packetTypeCounts),
            "redacted_device_id" to jsonString(r.redactedDeviceId),
            "rr_beat_count" to (r.rrBeatCount?.toString() ?: "null"),
            "rr_unit_ratio" to formatRatio(r.rrUnitRatio),
            "rr_unit_verdict" to (r.rrUnitVerdict?.let { jsonString(it.wireTag) } ?: "null"),
            "rr_window_ms" to (r.rrWindowMs?.toString() ?: "null"),
            "started_at_ms" to r.startedAtMs.toString(),
            "variant" to jsonString(r.variant),
        )
        sb.append("    {\n")
        fields.forEachIndexed { i, (k, v) ->
            sb.append("      \"").append(k).append("\": ").append(v).append(if (i + 1 < fields.size) ",\n" else "\n")
        }
        sb.append("    }")
    }

    private fun formatRatio(ratio: Double?): String {
        if (ratio == null || !ratio.isFinite()) return "null"
        return String.format(Locale.US, "%.6f", ratio)
            .trimEnd('0')
            .let { if (it.endsWith('.')) "${it}0" else it }
    }

    internal fun jsonString(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                    else sb.append(ch)
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }
}

/**
 * The one acquisition database, `noop_link_ledger.db`: `linkLedger`, `firmwareCapability`, and
 * additive W6.3 lifecycle tables (`pruning_coverage`, `export_watermark`) at schema v5.
 *
 * WAL with `synchronous=FULL` so durable pruning coverage and export receipts commit atomically
 * with power-loss durability. `DB_VERSION` remains 5 for read-only compatibility with
 * `hasCurrentAcquisitionLedger`. Never touches `noop-core.sqlite`.
 */
internal class LinkLedgerDb(private val appContext: Context, val dbName: String) :
    SQLiteOpenHelper(appContext, dbName, null, DB_VERSION) {

    val lock = Any()

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
        db.rawQuery("PRAGMA synchronous = FULL", null).use { it.moveToFirst() }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_LINK_LEDGER (
                linkId TEXT PRIMARY KEY NOT NULL,
                startedAtMs INTEGER NOT NULL,
                endedAtMs INTEGER,
                redactedDeviceId TEXT NOT NULL,
                firmwareVersion TEXT,
                hardwareFamily TEXT NOT NULL,
                bondState TEXT NOT NULL,
                helloShapeBytes INTEGER,
                clockOffsetMs INTEGER,
                clockRttMs INTEGER,
                historyServed INTEGER NOT NULL DEFAULT 0,
                historyRecords INTEGER NOT NULL DEFAULT 0,
                rrUnitRatio REAL,
                rrUnitVerdict TEXT,
                packetTypeCountsJson TEXT NOT NULL DEFAULT '{}',
                disconnectReason TEXT,
                gapCount INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_linkLedger_startedAt ON $TABLE_LINK_LEDGER(startedAtMs, linkId)",
        )
        upgradeToV2(db)
        upgradeToV3(db)
        upgradeToV4(db)
        upgradeToV5(db)
        SqliteStorageLifecycle.ensureTables(db, SqliteLinkLedger.OWNED_STORES)
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (!db.isReadOnly) {
            SqliteStorageLifecycle.ensureTables(db, SqliteLinkLedger.OWNED_STORES)
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) upgradeToV2(db)
        if (oldVersion < 3) upgradeToV3(db)
        if (oldVersion < 4) upgradeToV4(db)
        if (oldVersion < 5) upgradeToV5(db)
    }

    private fun linkColumns(db: SQLiteDatabase): Set<String> =
        db.rawQuery("PRAGMA table_info($TABLE_LINK_LEDGER)", null).use { columns ->
            buildSet { while (columns.moveToNext()) add(columns.getString(1)) }
        }

    /**
     * v4 to v5: local private `#104` stream re-arm observations and `#105` armed intervals in
     * `streamArmJson`. Additive column defaulting to `{}`; never projected into redacted share JSON.
     */
    private fun upgradeToV5(db: SQLiteDatabase) {
        if (V5_STREAM_ARM_COLUMN !in linkColumns(db)) {
            db.execSQL("ALTER TABLE $TABLE_LINK_LEDGER ADD COLUMN $V5_STREAM_ARM_COLUMN TEXT NOT NULL DEFAULT '{}'")
        }
    }

    /**
     * v3 to v4: explicit post-SET_CLOCK status (`clockStatus`) and measured tumbling R-R window
     * evidence (`rrWindowMs`, `rrBeatCount`) (#95, #96). Additive nullable columns; older rows read
     * back as null with no invented backfill.
     */
    private fun upgradeToV4(db: SQLiteDatabase) {
        val existing = linkColumns(db)
        for ((column, type) in V4_LINK_COLUMNS) {
            if (column !in existing) db.execSQL("ALTER TABLE $TABLE_LINK_LEDGER ADD COLUMN $column $type")
        }
    }

    /**
     * v2 to v3: the packet inventory (#100) in its own column. `packetTypeCountsJson` keeps its flat
     * name-to-count shape, so a v2 reader's rows and the capability verdict read exactly as before.
     * Existing rows take the empty default: no count or time is invented for a link already recorded.
     */
    private fun upgradeToV3(db: SQLiteDatabase) {
        if (V3_INVENTORY_COLUMN !in linkColumns(db)) {
            db.execSQL("ALTER TABLE $TABLE_LINK_LEDGER ADD COLUMN $V3_INVENTORY_COLUMN TEXT NOT NULL DEFAULT '{}'")
        }
    }

    /** v1 to v2: identity columns on the link row, and the capability table moves into this file. */
    private fun upgradeToV2(db: SQLiteDatabase) {
        val existing = linkColumns(db)
        for ((column, type) in V2_LINK_COLUMNS) {
            if (column !in existing) db.execSQL("ALTER TABLE $TABLE_LINK_LEDGER ADD COLUMN $column $type")
        }
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_CAPABILITIES (
                deviceKey TEXT NOT NULL,
                fwSource TEXT NOT NULL,
                firmwareVersion TEXT NOT NULL,
                redactedDeviceId TEXT NOT NULL,
                hardwareFamily TEXT NOT NULL,
                firstSeenAtMs INTEGER NOT NULL,
                lastSeenAtMs INTEGER NOT NULL,
                helloShapeBytes INTEGER,
                observedLinkCount INTEGER NOT NULL DEFAULT 0,
                rrUnitVerdict TEXT,
                liveHrServed TEXT NOT NULL DEFAULT 'unknown',
                historyServed TEXT NOT NULL DEFAULT 'unknown',
                helloDecoded TEXT NOT NULL DEFAULT 'unknown',
                encryptedBond TEXT NOT NULL DEFAULT 'unknown',
                clockReadback TEXT NOT NULL DEFAULT 'unknown',
                certificateEventsSeen TEXT NOT NULL DEFAULT 'unknown',
                evidenceJson TEXT NOT NULL DEFAULT '{}',
                PRIMARY KEY (deviceKey, fwSource, firmwareVersion)
            )
            """.trimIndent(),
        )
        // The v1 capability file held OR-merged booleans keyed by the display mask. Its rows are re-derived
        // within one link, so they are dropped with the file rather than migrated.
        runCatching { appContext.deleteDatabase(LEGACY_CAPABILITY_DB_NAME) }
    }

    companion object {
        const val TABLE_LINK_LEDGER = "linkLedger"
        const val TABLE_CAPABILITIES = "firmwareCapability"
        const val LEGACY_CAPABILITY_DB_NAME = "noop_firmware_capabilities.db"
        const val DB_VERSION = 5
        const val V3_INVENTORY_COLUMN = "packetInventoryJson"
        const val V5_STREAM_ARM_COLUMN = "streamArmJson"
        val V4_LINK_COLUMNS = listOf(
            "clockStatus" to "TEXT",
            "rrWindowMs" to "INTEGER",
            "rrBeatCount" to "INTEGER",
        )
        val V2_LINK_COLUMNS = listOf(
            "deviceKey" to "TEXT",
            "helloState" to "TEXT",
            "helloHexWindow" to "TEXT",
            "helloPrepBits" to "INTEGER",
            "fwSource" to "TEXT",
            "firmwareChangedFrom" to "TEXT",
            "advertisedNameChanged" to "INTEGER",
            "bondRefusal" to "TEXT",
            "disState" to "TEXT",
            "disReadBond" to "TEXT",
            "disModel" to "TEXT",
            "disHwRev" to "TEXT",
            "disFwRev" to "TEXT",
            "disSerialPrefix" to "TEXT",
            "variant" to "TEXT",
        )
    }
}

/**
 * SQLite implementation of [LinkLedgerStore] over [LinkLedgerDb] (#89-#91).
 *
 * When [asyncWrites] is enabled (RC-H6 T3-2), [upsert] and [enqueueCloseOrphans] execute in strict
 * FIFO order on a dedicated single-thread IO executor (`goose-link-ledger-io`) so latency-critical
 * BLE callback threads never block on SQLite. Every read/export/prune/snapshot/restore/close
 * flushes pending writes first.
 */
class SqliteLinkLedger(
    context: Context,
    private val dbName: String = DEFAULT_DB_NAME,
    private val asyncWrites: Boolean = false,
) : LinkLedgerStore, AutoCloseable {

    internal val db = if (dbName == DEFAULT_DB_NAME) sharedDatabase(context.applicationContext)
        else LinkLedgerDb(context.applicationContext, dbName)
    private val file = context.getDatabasePath(dbName)
    private val helper get() = db
    // Lock order invariant: always `lock` (SQLite I/O) -> `queueLock` (O(1) queue). Never reversed.
    private val lock get() = db.lock
    private val queueLock = Any()
    private val pendingWrites = ArrayDeque<() -> Unit>()
    private var drainScheduled = false
    private val drainingDepth = ThreadLocal.withInitial { 0 }
    private val autoOpSeq = AtomicLong(0L)
    private val closed = AtomicBoolean(false)
    private val writerThreadId = AtomicLong(-1L)
    private val writeExecutor: ExecutorService? = if (asyncWrites) {
        Executors.newSingleThreadExecutor { r ->
            Thread(
                {
                    writerThreadId.set(Thread.currentThread().id)
                    r.run()
                },
                "goose-link-ledger-io",
            ).apply { isDaemon = true }
        }
    } else {
        null
    }

    /** Test-only fault injection hook operating inside real SQLite transactions (L02, L05). */
    @Volatile
    internal var pruneFaultHook: PruneFaultHook? = null

    /** Test-only statement ordering toggle to falsify rollback in both DELETE/INSERT orders (L02). */
    @Volatile
    internal var insertCoverageBeforeDelete: Boolean = false

    /** Test-only hook invoked inside the open BEGIN IMMEDIATE writer transaction before commit (L01). */
    @Volatile
    internal var insideImmediateTxHook: ((SQLiteDatabase) -> Unit)? = null

    private fun isOnWriterThread(): Boolean {
        val id = writerThreadId.get()
        return id != -1L && Thread.currentThread().id == id
    }

    private fun isDrainingOnThisThread(): Boolean = (drainingDepth.get() ?: 0) > 0

    private fun enqueueAsync(op: () -> Unit) {
        val exec = writeExecutor
        if (exec == null || isOnWriterThread() || isDrainingOnThisThread()) {
            op()
            return
        }
        if (closed.get() || exec.isShutdown) return
        var schedule = false
        synchronized(queueLock) {
            pendingWrites.addLast(op)
            if (!drainScheduled) {
                drainScheduled = true
                schedule = true
            }
        }
        if (schedule) {
            val submitted = runCatching { exec.execute(::drainFromExecutor) }.isSuccess
            if (!submitted) {
                synchronized(queueLock) { drainScheduled = false }
            }
        }
    }

    private fun drainFromExecutor() {
        drainQueuedWritesLocked()
        val reschedule = synchronized(queueLock) {
            if (pendingWrites.isNotEmpty() && !closed.get()) {
                true
            } else {
                drainScheduled = false
                false
            }
        }
        if (reschedule) {
            val exec = writeExecutor
            if (exec == null || runCatching { exec.execute(::drainFromExecutor) }.isFailure) {
                synchronized(queueLock) { drainScheduled = false }
            }
        }
    }

    private fun drainQueuedWritesLocked() = synchronized(lock) {
        val prevDepth = drainingDepth.get() ?: 0
        drainingDepth.set(prevDepth + 1)
        try {
            while (true) {
                val next = synchronized(queueLock) {
                    if (pendingWrites.isEmpty()) null else pendingWrites.removeFirst()
                } ?: break
                runCatching(next)
            }
        } finally {
            if (prevDepth == 0) drainingDepth.remove() else drainingDepth.set(prevDepth)
        }
    }

    override fun enqueueCloseOrphans() {
        enqueueAsync { closeOrphansSync() }
    }

    override fun flush(timeoutMs: Long): Boolean {
        val exec = writeExecutor ?: return true
        if (isOnWriterThread() || isDrainingOnThisThread()) return true
        val waitMs = timeoutMs.coerceAtLeast(0L)
        if (closed.get() || exec.isShutdown) {
            return runCatching { exec.awaitTermination(waitMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        }
        val barrier = CountDownLatch(1)
        var schedule = false
        val alreadyClosed = synchronized(queueLock) {
            if (closed.get() || exec.isShutdown) {
                true
            } else {
                pendingWrites.addLast { barrier.countDown() }
                if (!drainScheduled) {
                    drainScheduled = true
                    schedule = true
                }
                false
            }
        }
        if (alreadyClosed) {
            return runCatching { exec.awaitTermination(waitMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        }
        if (schedule) {
            val submitted = runCatching { exec.execute(::drainFromExecutor) }.isSuccess
            if (!submitted) {
                synchronized(queueLock) { drainScheduled = false }
                return false
            }
        }
        return runCatching { barrier.await(waitMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
    }

    override fun upsert(record: LinkLedgerRecord): LinkLedgerRecord {
        val clean = record.sanitized()
        val exec = writeExecutor
        if (exec != null && !isOnWriterThread() && !isDrainingOnThisThread()) {
            enqueueAsync { upsertSync(clean) }
            return clean
        }
        return upsertSync(clean)
    }

    /**
     * Synchronous write path for cross-table callers such as [SqliteFirmwareCapabilityStore]
     * operating inside an already-open [db] transaction (RC-H6 L3): bypasses async enqueue so
     * link + capability updates remain atomic even when `asyncWrites = true`.
     */
    internal fun upsertInTransaction(record: LinkLedgerRecord): LinkLedgerRecord =
        upsertSync(record.sanitized())

    private fun upsertSync(initialClean: LinkLedgerRecord): LinkLedgerRecord {
        var clean = initialClean
        synchronized(lock) {
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                // Set-once: a later upsert of the same link never clears or replaces the recorded change.
                existingFirmwareChangedFrom(db, clean.linkId)?.let { clean = clean.copy(firmwareChangedFrom = it) }
                val c = clean
                val values = ContentValues().apply {
                    put("linkId", c.linkId)
                    put("startedAtMs", c.startedAtMs)
                    put("endedAtMs", c.endedAtMs)
                    put("redactedDeviceId", c.redactedDeviceId)
                    put("firmwareVersion", c.firmwareVersion)
                    put("hardwareFamily", c.hardwareFamily)
                    put("bondState", c.bondState)
                    put("helloShapeBytes", c.helloShapeBytes)
                    put("clockOffsetMs", c.clockOffsetMs)
                    put("clockRttMs", c.clockRttMs)
                    put("historyServed", if (c.historyServed) 1 else 0)
                    put("historyRecords", c.historyRecords)
                    put("rrUnitRatio", c.rrUnitRatio)
                    put("rrUnitVerdict", c.rrUnitVerdict?.wireTag)
                    put("packetTypeCountsJson", LinkLedgerExport.encodePacketCountsJson(c.packetTypeCounts))
                    put("disconnectReason", c.disconnectReason)
                    put("gapCount", c.gapCount)
                    put("deviceKey", c.deviceKey)
                    put("helloState", c.helloState)
                    put("helloHexWindow", c.helloHexWindow)
                    put("helloPrepBits", c.helloPrepBits)
                    put("fwSource", c.fwSource)
                    put("firmwareChangedFrom", c.firmwareChangedFrom)
                    put("advertisedNameChanged", c.advertisedNameChanged?.let { if (it) 1 else 0 })
                    put("bondRefusal", c.bondRefusal)
                    put("disState", c.disState)
                    put("disReadBond", c.disReadBond)
                    put("disModel", c.disModel)
                    put("disHwRev", c.disHwRev)
                    put("disFwRev", c.disFwRev)
                    put("disSerialPrefix", c.disSerialPrefix)
                    put("variant", c.variant)
                    put(LinkLedgerDb.V3_INVENTORY_COLUMN, c.packetInventory.toCanonicalJson())
                    put("clockStatus", c.clockStatus?.code)
                    put("rrWindowMs", c.rrWindowMs)
                    put("rrBeatCount", c.rrBeatCount)
                    put(LinkLedgerDb.V5_STREAM_ARM_COLUMN, StreamArmCodec.encode(c.streamArm))
                }
                check(db.insertWithOnConflict(TABLE_LINK_LEDGER, null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        return clean
    }

    private fun existingFirmwareChangedFrom(db: SQLiteDatabase, linkId: String): String? =
        db.rawQuery("SELECT firmwareChangedFrom FROM $TABLE_LINK_LEDGER WHERE linkId = ?", arrayOf(linkId))
            .use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null }

    override fun setFirmwareChangedFromOnce(linkId: String, previousFirmware: String): Boolean {
        flush()
        return synchronized(lock) {
            setFirmwareChangedFromOnce(helper.writableDatabase, linkId, previousFirmware)
        }
    }

    /** The statement itself, for [SqliteFirmwareCapabilityStore] to run inside its own transaction. */
    internal fun setFirmwareChangedFromOnce(db: SQLiteDatabase, linkId: String, previousFirmware: String): Boolean {
        val values = ContentValues().apply { put("firmwareChangedFrom", LinkLedgerRedactor.redact(previousFirmware)) }
        return db.update(
            TABLE_LINK_LEDGER, values, "linkId = ? AND firmwareChangedFrom IS NULL",
            arrayOf(LinkLedgerRedactor.redact(linkId)),
        ) > 0
    }

    override fun closeOrphans(): Int {
        flush()
        return closeOrphansSync()
    }

    private fun closeOrphansSync(): Int = synchronized(lock) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val open = db.rawQuery(
                "SELECT linkId, startedAtMs, ${LinkLedgerDb.V3_INVENTORY_COLUMN}, ${LinkLedgerDb.V5_STREAM_ARM_COLUMN} " +
                    "FROM $TABLE_LINK_LEDGER WHERE endedAtMs IS NULL",
                null,
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        val id = cursor.getString(0)
                        val startedAtMs = cursor.getLong(1)
                        val inventory = LinkLedgerExport.decodePacketInventoryJson(cursor.getString(2))
                        val existingStreamArm = StreamArmCodec.decode(cursor.getString(3))
                        val orphanEndedAtMs = inventory.lastReceiptAtOrAfter(startedAtMs)
                        val censored = StreamArm.censorOrphan(existingStreamArm, orphanEndedAtMs)
                        add(Triple(id, orphanEndedAtMs, StreamArmCodec.encode(censored)))
                    }
                }
            }
            val count = db.compileStatement(
                "UPDATE $TABLE_LINK_LEDGER SET endedAtMs = ?, disconnectReason = ?, ${LinkLedgerDb.V5_STREAM_ARM_COLUMN} = ? " +
                    "WHERE linkId = ? AND endedAtMs IS NULL",
            ).use { stmt ->
                stmt.bindString(2, LinkIdentity.DISCONNECT_PROCESS_DEATH)
                var closed = 0
                for ((id, endedAtMs, streamArmJson) in open) {
                    stmt.bindLong(1, endedAtMs)
                    stmt.bindString(3, streamArmJson)
                    stmt.bindString(4, id)
                    closed += stmt.executeUpdateDelete()
                }
                closed
            }
            db.setTransactionSuccessful()
            count
        } finally {
            db.endTransaction()
        }
    }

    override fun findById(linkId: String): LinkLedgerRecord? {
        flush()
        return synchronized(lock) {
            val cleanId = LinkLedgerRedactor.redact(linkId)
            helper.readableDatabase.rawQuery(
                "$SELECT_COLUMNS FROM $TABLE_LINK_LEDGER WHERE linkId = ?",
                arrayOf(cleanId),
            ).use { cursor -> readRecords(cursor).firstOrNull() }
        }
    }

    override fun all(): List<LinkLedgerRecord> {
        flush()
        return synchronized(lock) {
            helper.readableDatabase.rawQuery(
                "$SELECT_COLUMNS FROM $TABLE_LINK_LEDGER ORDER BY startedAtMs ASC, linkId ASC",
                null,
            ).use { cursor -> readRecords(cursor) }
        }
    }

    override fun recent(limit: Int): List<LinkLedgerRecord> {
        flush()
        return synchronized(lock) {
            if (limit <= 0) return emptyList()
            helper.readableDatabase.rawQuery(
                "$SELECT_COLUMNS FROM $TABLE_LINK_LEDGER ORDER BY startedAtMs DESC, linkId DESC LIMIT ?",
                arrayOf(limit.toString()),
            ).use { cursor -> readRecords(cursor) }
        }
    }

    override fun latestForDevice(deviceKey: String): LinkLedgerRecord? {
        flush()
        return synchronized(lock) {
            helper.readableDatabase.rawQuery(
                "$SELECT_COLUMNS FROM $TABLE_LINK_LEDGER WHERE deviceKey = ? ORDER BY startedAtMs DESC, linkId DESC LIMIT 1",
                arrayOf(deviceKey),
            ).use { cursor -> readRecords(cursor).firstOrNull() }
        }
    }

    override fun count(): Int {
        flush()
        return synchronized(lock) {
            helper.readableDatabase.rawQuery("SELECT COUNT(*) FROM $TABLE_LINK_LEDGER", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
        }
    }

    override fun recordExportReceipts(receipts: List<ExportReceipt>): Int {
        flush()
        return synchronized(lock) {
            if (receipts.isEmpty()) return 0
            val writable = helper.writableDatabase
            SqliteStorageLifecycle.inImmediateTransaction(writable) {
                SqliteStorageLifecycle.insertExportReceipts(writable, receipts, OWNED_STORES)
            }
        }
    }

    override fun exportReceipts(): List<ExportReceipt> {
        flush()
        return synchronized(lock) {
            SqliteStorageLifecycle.readAllExportReceipts(helper.readableDatabase, OWNED_STORES)
        }
    }

    override fun pruningCoverage(): List<PruningCoverageRecord> {
        flush()
        return synchronized(lock) {
            SqliteStorageLifecycle.readCoverageRecords(helper.readableDatabase, OWNED_STORES)
        }
    }

    override fun archivalGuardStatus(
        nowMs: Long,
        maxRecords: Int,
        maxAgeMs: Long,
        pressure: StoragePressureSnapshot,
    ): ArchivalGuardStatus {
        flush()
        return synchronized(lock) {
            val rows = readCandidateRows(helper.readableDatabase)
            buildLinkPrunePlan(
                rows = rows,
                nowMs = nowMs,
                maxRecords = maxRecords,
                maxAgeMs = maxAgeMs,
                pressure = pressure,
                maxBatchVictims = StorageLifecycleConstants.DEFAULT_BOUNDED_PRUNE_LIMIT,
            ).guardStatus
        }
    }

    /** Prunes closed, eligible `linkLedger` rows only. Capability rows are per firmware and kept. */
    override fun pruneOldRecords(nowMs: Long, maxRecords: Int, maxAgeMs: Long): Int {
        val opId = "link_prune:${nowMs}:${autoOpSeq.incrementAndGet()}"
        val pressure = StoragePressureSnapshot(
            freeDiskBytes = StorageLifecycleConstants.DISK_FLOOR_BYTES,
            rawAllocatedBytes = 0L,
        )
        return when (
            val result = pruneWithLifecycle(
                nowMs = nowMs,
                maxRecords = maxRecords,
                maxAgeMs = maxAgeMs,
                pressure = pressure,
                operationId = opId,
            )
        ) {
            is LifecyclePruneResult.Committed -> result.outcome.deletedCount.toInt()
            is LifecyclePruneResult.Blocked -> 0
            is LifecyclePruneResult.StorageFailure -> throw StorageLifecycleException(result.category)
        }
    }

    override fun pruneWithLifecycle(
        nowMs: Long,
        maxRecords: Int,
        maxAgeMs: Long,
        pressure: StoragePressureSnapshot,
        operationId: String,
        maxBatchVictims: Int,
    ): LifecyclePruneResult {
        flush()
        return synchronized(lock) {
        if (operationId.isBlank()) {
            return@synchronized LifecyclePruneResult.StorageFailure(
                store = PruningStore.LINK_LEDGER,
                operationId = operationId,
                category = "blank_operation_id",
            )
        }
        val writable = try {
            helper.writableDatabase
        } catch (t: Throwable) {
            return@synchronized LifecyclePruneResult.StorageFailure(
                store = PruningStore.LINK_LEDGER,
                operationId = operationId,
                category = SqliteStorageLifecycle.classifyWriteFailure(t),
            )
        }

        val committedOutcome: PruneOutcome?
        try {
            committedOutcome = SqliteStorageLifecycle.inImmediateTransaction(writable) {
                val existing = SqliteStorageLifecycle.committedCoverageForOperation(writable, operationId, OWNED_STORES)
                if (existing.isNotEmpty()) {
                    val guard = buildLinkPrunePlan(
                        rows = readCandidateRows(writable),
                        nowMs = nowMs,
                        maxRecords = maxRecords,
                        maxAgeMs = maxAgeMs,
                        pressure = pressure,
                        maxBatchVictims = maxBatchVictims,
                    ).guardStatus
                    return@inImmediateTransaction PruneOutcome(
                        store = PruningStore.LINK_LEDGER,
                        operationId = operationId,
                        deletedCount = existing.sumOf { it.count },
                        coverageRecords = existing,
                        guardStatus = guard,
                        alreadyCommitted = true,
                    )
                }

                val rows = readCandidateRows(writable)
                val plan = buildLinkPrunePlan(
                    rows = rows,
                    nowMs = nowMs,
                    maxRecords = maxRecords,
                    maxAgeMs = maxAgeMs,
                    pressure = pressure,
                    maxBatchVictims = maxBatchVictims,
                )
                if (plan.victimIds.isEmpty()) {
                    insideImmediateTxHook?.invoke(writable)
                    return@inImmediateTransaction if (plan.guardStatus is ArchivalGuardStatus.ArchivalRecommended) {
                        null
                    } else {
                        PruneOutcome(
                            store = PruningStore.LINK_LEDGER,
                            operationId = operationId,
                            deletedCount = 0L,
                            coverageRecords = emptyList(),
                            guardStatus = plan.guardStatus,
                        )
                    }
                }

                if (insertCoverageBeforeDelete) {
                    SqliteStorageLifecycle.insertCoverageRecords(writable, operationId, plan.coverageRecords, OWNED_STORES)
                    pruneFaultHook?.maybeFail(PruneFaultPoint.AFTER_COVERAGE_INSERT_BEFORE_DELETE)
                    val deleted = deleteLinks(writable, plan.victimIds)
                    if (deleted != plan.victimIds.size) {
                        throw StorageLifecycleException("deleted_count_mismatch")
                    }
                } else {
                    val deleted = deleteLinks(writable, plan.victimIds)
                    if (deleted != plan.victimIds.size) {
                        throw StorageLifecycleException("deleted_count_mismatch")
                    }
                    pruneFaultHook?.maybeFail(PruneFaultPoint.AFTER_DELETE_BEFORE_COVERAGE_INSERT)
                    SqliteStorageLifecycle.insertCoverageRecords(writable, operationId, plan.coverageRecords, OWNED_STORES)
                }

                insideImmediateTxHook?.invoke(writable)
                pruneFaultHook?.maybeFail(PruneFaultPoint.AFTER_BOTH_BEFORE_COMMIT)

                PruneOutcome(
                    store = PruningStore.LINK_LEDGER,
                    operationId = operationId,
                    deletedCount = plan.victimIds.size.toLong(),
                    coverageRecords = plan.coverageRecords,
                    guardStatus = plan.guardStatus,
                )
            }
        } catch (t: Throwable) {
            return@synchronized LifecyclePruneResult.StorageFailure(
                store = PruningStore.LINK_LEDGER,
                operationId = operationId,
                category = SqliteStorageLifecycle.classifyWriteFailure(t),
                committedOutcome = null,
            )
        }

        if (committedOutcome == null) {
            val guard = archivalGuardStatus(nowMs, maxRecords, maxAgeMs, pressure)
            return@synchronized LifecyclePruneResult.Blocked(
                store = PruningStore.LINK_LEDGER,
                operationId = operationId,
                guardStatus = guard,
            )
        }

        try {
            pruneFaultHook?.maybeFail(PruneFaultPoint.AFTER_COMMIT_BEFORE_RESULT)
        } catch (t: Throwable) {
            return@synchronized LifecyclePruneResult.StorageFailure(
                store = PruningStore.LINK_LEDGER,
                operationId = operationId,
                category = SqliteStorageLifecycle.classifyWriteFailure(t),
                committedOutcome = committedOutcome,
            )
        }

        LifecyclePruneResult.Committed(committedOutcome)
        }
    }

    private fun deleteLinks(db: SQLiteDatabase, linkIds: List<String>): Int {
        var deleted = 0
        for (chunk in linkIds.chunked(SQLITE_BIND_CHUNK)) {
            val placeholders = chunk.joinToString(",") { "?" }
            deleted += db.delete(TABLE_LINK_LEDGER, "linkId IN ($placeholders)", chunk.toTypedArray())
        }
        return deleted
    }

    private fun readCandidateRows(db: SQLiteDatabase): List<LinkCandidateRow> {
        val receipts = if (SqliteStorageLifecycle.hasTable(db, SqliteStorageLifecycle.TABLE_EXPORT_WATERMARK)) {
            SqliteStorageLifecycle.loadReceiptMap(db, PruningStore.LINK_LEDGER)
        } else {
            emptyMap()
        }
        val records = db.rawQuery(
            "$SELECT_COLUMNS FROM $TABLE_LINK_LEDGER ORDER BY startedAtMs ASC, linkId ASC",
            null,
        ).use { readRecords(it) }
        return records.map { r ->
            val receiptThrough = if (r.endedAtMs != null) {
                receipts[r.linkId to r.contentDigestSha256()]
            } else {
                null
            }
            LinkCandidateRow(
                linkId = r.linkId,
                startedAtMs = r.startedAtMs,
                isClosed = r.endedAtMs != null,
                receiptThroughMs = receiptThrough,
            )
        }
    }

    override fun runMaintenance(): DbMaintenanceResult {
        flush()
        return synchronized(lock) {
            SqliteMaintenance.run(helper.writableDatabase, dbName)
        }
    }

    /** A checkpointed file image, copied while no other app connection can checkpoint or write. */
    internal fun snapshotTo(staged: File) {
        flush()
        synchronized(lock) {
            if (!file.isFile) return@synchronized
            try {
                helper.writableDatabase.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { c ->
                    check(c.moveToFirst() && c.getInt(0) == 0) { "Link ledger WAL checkpoint busy" }
                }
                file.copyTo(staged, overwrite = true)
            } catch (e: Exception) {
                staged.delete()
                throw e
            }
        }
    }

    /**
     * Lifecycle-safe guarded in-place transactional restore (Codex P2-03, L10).
     *
     * Never performs whole-file replacement that would erase receiver `pruning_coverage` or
     * silently overwrite unexported local link rows:
     * - Invalid, corrupt, or future-version sidecars leave the receiver untouched ([LinkRestoreResult.IgnoredInvalid]).
     * - If any displaced receiver link row lacks a matching export receipt (or is still open),
     *   restore refuses cleanly ([LinkRestoreResult.RefusedUnexportedLocalData]) with zero mutations.
     * - Otherwise imports staged links & capabilities in ONE `BEGIN IMMEDIATE` transaction,
     *   preserving receiver's append-only `pruning_coverage` and recording `restore_replace_exported`
     *   for any displaced exported receiver rows.
     */
    internal fun restoreFrom(
        staged: File,
        nowMs: Long = System.currentTimeMillis(),
        operationId: String = "link_restore:${nowMs}:${autoOpSeq.incrementAndGet()}",
    ): LinkRestoreResult {
        if (!staged.isFile) return LinkRestoreResult.IgnoredInvalid
        val stagedSnapshot = try {
            readValidatedStagedSnapshot(staged)
        } catch (_: Exception) {
            return LinkRestoreResult.IgnoredInvalid
        } ?: return LinkRestoreResult.IgnoredInvalid

        flush()
        return synchronized(lock) {
            val writable = helper.writableDatabase
            val result = SqliteStorageLifecycle.inImmediateTransaction(writable) {
                val existingLinks = writable.rawQuery(
                    "$SELECT_COLUMNS FROM $TABLE_LINK_LEDGER ORDER BY startedAtMs ASC, linkId ASC",
                    null,
                ).use { readRecords(it) }
                val existingReceipts = SqliteStorageLifecycle.loadReceiptMap(writable, PruningStore.LINK_LEDGER)
                val stagedById = stagedSnapshot.links.associateBy { it.linkId }

                val displacedUnexported = ArrayList<LinkLedgerRecord>()
                val displacedExported = ArrayList<LinkCandidateRow>()
                for (local in existingLinks) {
                    val incoming = stagedById[local.linkId]
                    val identical = incoming != null && incoming.contentDigestSha256() == local.contentDigestSha256()
                    if (identical) continue
                    val receiptThrough = if (local.endedAtMs != null) {
                        existingReceipts[local.linkId to local.contentDigestSha256()]
                    } else {
                        null
                    }
                    if (receiptThrough == null) {
                        displacedUnexported.add(local)
                    } else {
                        displacedExported.add(
                            LinkCandidateRow(
                                linkId = local.linkId,
                                startedAtMs = local.startedAtMs,
                                isClosed = true,
                                receiptThroughMs = receiptThrough,
                            ),
                        )
                    }
                }

                if (displacedUnexported.isNotEmpty()) {
                    return@inImmediateTransaction LinkRestoreResult.RefusedUnexportedLocalData(
                        unexportedRowCount = displacedUnexported.size,
                        oldestUnexportedTsMs = displacedUnexported.minOf { it.startedAtMs },
                    )
                }

                val coverage = ArrayList<PruningCoverageRecord>(1)
                if (displacedExported.isNotEmpty()) {
                    val cov = linkCoverageFor(displacedExported, PruningReason.RESTORE_REPLACE_EXPORTED, nowMs)
                    coverage.add(cov)
                    SqliteStorageLifecycle.insertCoverageRecords(writable, operationId, coverage, OWNED_STORES)
                    val deleted = deleteLinks(writable, displacedExported.map { it.linkId })
                    if (deleted != displacedExported.size) {
                        throw StorageLifecycleException("deleted_count_mismatch")
                    }
                }

                for (link in stagedSnapshot.links) {
                    val clean = link.sanitized()
                    check(
                        writable.insertWithOnConflict(
                            TABLE_LINK_LEDGER,
                            null,
                            recordContentValues(clean),
                            SQLiteDatabase.CONFLICT_REPLACE,
                        ) != -1L,
                    )
                }

                if (stagedSnapshot.version >= 2) {
                    writable.delete(LinkLedgerDb.TABLE_CAPABILITIES, null, null)
                    for (capValues in stagedSnapshot.capabilityRows) {
                        check(
                            writable.insertWithOnConflict(
                                LinkLedgerDb.TABLE_CAPABILITIES,
                                null,
                                capValues,
                                SQLiteDatabase.CONFLICT_REPLACE,
                            ) != -1L,
                        )
                    }
                }

                if (stagedSnapshot.receipts.isNotEmpty()) {
                    SqliteStorageLifecycle.insertExportReceipts(writable, stagedSnapshot.receipts, OWNED_STORES)
                }

                // Idempotently replay staged coverage rows by stable internal origin_event_id so
                // re-restoring the same backup never duplicates historical loss counts while keeping
                // distinct events with identical 7-field public projections distinct.
                SqliteStorageLifecycle.replayRestoredCoverageRows(
                    db = writable,
                    rows = stagedSnapshot.coverage,
                    allowedStores = OWNED_STORES,
                )

                LinkRestoreResult.Imported(
                    importedLinkCount = stagedSnapshot.links.size,
                    replacedExportedCount = displacedExported.size,
                    importedCapabilityCount = stagedSnapshot.capabilityRows.size,
                    coverageRecords = coverage,
                )
            }
            if (result is LinkRestoreResult.Imported) {
                runCatching {
                    writable.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
                }
            }
            result
        }
    }

    private data class StagedRestoreSnapshot(
        val version: Int,
        val links: List<LinkLedgerRecord>,
        val capabilityRows: List<ContentValues>,
        val receipts: List<ExportReceipt>,
        val coverage: List<PersistedCoverageRow>,
    )

    private fun readValidatedStagedSnapshot(staged: File): StagedRestoreSnapshot? {
        SQLiteDatabase.openDatabase(staged.path, null, SQLiteDatabase.OPEN_READONLY).use { restored ->
            val version = restored.version
            if (version !in 1..LinkLedgerDb.DB_VERSION) return null
            restored.rawQuery("PRAGMA quick_check", null).use {
                if (!it.moveToFirst() || it.getString(0) != "ok") return null
            }
            val select = when (version) {
                5 -> SELECT_COLUMNS
                4 -> SELECT_V4_COLUMNS
                3 -> SELECT_V3_COLUMNS
                2 -> SELECT_V2_COLUMNS
                else -> "SELECT $BASE_COLUMNS"
            }
            val links = restored.rawQuery("$select FROM $TABLE_LINK_LEDGER ORDER BY startedAtMs ASC, linkId ASC", null)
                .use { cursor -> readRecordsForVersion(cursor, version) }

            val caps = ArrayList<ContentValues>()
            if (version >= 2) {
                restored.rawQuery(SqliteFirmwareCapabilityStore.SELECT, null).use { c ->
                    while (c.moveToNext()) {
                        caps.add(
                            ContentValues().apply {
                                put("deviceKey", c.getString(0))
                                put("fwSource", c.getString(1))
                                put("firmwareVersion", c.getString(2))
                                put("redactedDeviceId", c.getString(3))
                                put("hardwareFamily", c.getString(4))
                                put("firstSeenAtMs", c.getLong(5))
                                put("lastSeenAtMs", c.getLong(6))
                                if (c.isNull(7)) putNull("helloShapeBytes") else put("helloShapeBytes", c.getInt(7))
                                put("observedLinkCount", c.getInt(8))
                                if (c.isNull(9)) putNull("rrUnitVerdict") else put("rrUnitVerdict", c.getString(9))
                                put("liveHrServed", c.getString(10))
                                put("historyServed", c.getString(11))
                                put("helloDecoded", c.getString(12))
                                put("encryptedBond", c.getString(13))
                                put("clockReadback", c.getString(14))
                                put("certificateEventsSeen", c.getString(15))
                                put("evidenceJson", c.getString(16))
                            },
                        )
                    }
                }
            }
            val receipts = SqliteStorageLifecycle.readAllExportReceipts(restored, OWNED_STORES)
            val coverage = SqliteStorageLifecycle.readCoverageRowsWithOrigin(restored, OWNED_STORES)
            return StagedRestoreSnapshot(version, links, caps, receipts, coverage)
        }
    }

    private fun recordContentValues(c: LinkLedgerRecord): ContentValues = ContentValues().apply {
        put("linkId", c.linkId)
        put("startedAtMs", c.startedAtMs)
        put("endedAtMs", c.endedAtMs)
        put("redactedDeviceId", c.redactedDeviceId)
        put("firmwareVersion", c.firmwareVersion)
        put("hardwareFamily", c.hardwareFamily)
        put("bondState", c.bondState)
        put("helloShapeBytes", c.helloShapeBytes)
        put("clockOffsetMs", c.clockOffsetMs)
        put("clockRttMs", c.clockRttMs)
        put("historyServed", if (c.historyServed) 1 else 0)
        put("historyRecords", c.historyRecords)
        put("rrUnitRatio", c.rrUnitRatio)
        put("rrUnitVerdict", c.rrUnitVerdict?.wireTag)
        put("packetTypeCountsJson", LinkLedgerExport.encodePacketCountsJson(c.packetTypeCounts))
        put("disconnectReason", c.disconnectReason)
        put("gapCount", c.gapCount)
        put("deviceKey", c.deviceKey)
        put("helloState", c.helloState)
        put("helloHexWindow", c.helloHexWindow)
        put("helloPrepBits", c.helloPrepBits)
        put("fwSource", c.fwSource)
        put("firmwareChangedFrom", c.firmwareChangedFrom)
        put("advertisedNameChanged", c.advertisedNameChanged?.let { if (it) 1 else 0 })
        put("bondRefusal", c.bondRefusal)
        put("disState", c.disState)
        put("disReadBond", c.disReadBond)
        put("disModel", c.disModel)
        put("disHwRev", c.disHwRev)
        put("disFwRev", c.disFwRev)
        put("disSerialPrefix", c.disSerialPrefix)
        put("variant", c.variant)
        put(LinkLedgerDb.V3_INVENTORY_COLUMN, c.packetInventory.toCanonicalJson())
        put("clockStatus", c.clockStatus?.code)
        put("rrWindowMs", c.rrWindowMs)
        put("rrBeatCount", c.rrBeatCount)
        put(LinkLedgerDb.V5_STREAM_ARM_COLUMN, StreamArmCodec.encode(c.streamArm))
    }

    private fun readRecordsForVersion(cursor: Cursor, version: Int): List<LinkLedgerRecord> {
        val out = ArrayList<LinkLedgerRecord>(cursor.count)
        fun str(i: Int): String? = if (i >= cursor.columnCount || cursor.isNull(i)) null else cursor.getString(i)
        while (cursor.moveToNext()) {
            val redactedDeviceId = cursor.getString(3)
            out.add(
                LinkLedgerRecord(
                    linkId = cursor.getString(0),
                    startedAtMs = cursor.getLong(1),
                    endedAtMs = if (cursor.isNull(2)) null else cursor.getLong(2),
                    redactedDeviceId = redactedDeviceId,
                    firmwareVersion = str(4),
                    hardwareFamily = cursor.getString(5),
                    bondState = cursor.getString(6),
                    helloShapeBytes = if (cursor.isNull(7)) null else cursor.getInt(7),
                    clockOffsetMs = if (cursor.isNull(8)) null else cursor.getLong(8),
                    clockRttMs = if (cursor.isNull(9)) null else cursor.getLong(9),
                    historyServed = cursor.getInt(10) != 0,
                    historyRecords = cursor.getInt(11),
                    rrUnitRatio = if (cursor.isNull(12)) null else cursor.getDouble(12),
                    rrUnitVerdict = str(13)?.let { RrUnitVerdict.fromWireTag(it) },
                    packetTypeCounts = LinkLedgerExport.decodePacketCountsJson(cursor.getString(14)),
                    disconnectReason = str(15),
                    gapCount = cursor.getInt(16),
                    deviceKey = if (version >= 2) str(17) ?: LinkDeviceKey.of(redactedDeviceId) else LinkDeviceKey.of(redactedDeviceId),
                    helloState = if (version >= 2) str(18) ?: LinkIdentity.HELLO_NONE else LinkIdentity.HELLO_NONE,
                    helloHexWindow = if (version >= 2) str(19) else null,
                    helloPrepBits = if (version >= 2 && !cursor.isNull(20)) cursor.getLong(20) else null,
                    fwSource = if (version >= 2) str(21) ?: LinkIdentity.FW_SOURCE_NONE else LinkIdentity.FW_SOURCE_NONE,
                    firmwareChangedFrom = if (version >= 2) str(22) else null,
                    advertisedNameChanged = if (version >= 2 && !cursor.isNull(23)) cursor.getInt(23) != 0 else null,
                    bondRefusal = if (version >= 2) str(24) else null,
                    disState = if (version >= 2) str(25) ?: LinkIdentity.DIS_NOT_ATTEMPTED else LinkIdentity.DIS_NOT_ATTEMPTED,
                    disReadBond = if (version >= 2) str(26) else null,
                    disModel = if (version >= 2) str(27) else null,
                    disHwRev = if (version >= 2) str(28) else null,
                    disFwRev = if (version >= 2) str(29) else null,
                    disSerialPrefix = if (version >= 2) str(30)?.take(LinkIdentity.SERIAL_PREFIX_CHARS) else null,
                    variant = if (version >= 2) str(31) ?: LinkIdentity.VARIANT_UNRESOLVED else LinkIdentity.VARIANT_UNRESOLVED,
                    packetInventory = if (version >= 3) LinkLedgerExport.decodePacketInventoryJson(str(32)) else PacketInventory.EMPTY,
                    clockStatus = if (version >= 4) str(33)?.let { ClockOffsetReason.fromCode(it) } else null,
                    rrWindowMs = if (version >= 4 && !cursor.isNull(34)) cursor.getLong(34) else null,
                    rrBeatCount = if (version >= 4 && !cursor.isNull(35)) cursor.getInt(35) else null,
                    streamArm = if (version >= 5) StreamArmCodec.decode(str(36)) else StreamArmLog.EMPTY,
                ),
            )
        }
        return out
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val exec = writeExecutor
        if (exec != null) {
            drainQueuedWritesLocked()
            runCatching { exec.shutdown() }
            if (!isOnWriterThread()) {
                runCatching {
                    exec.awaitTermination(LinkLedgerStore.DEFAULT_FLUSH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
            }
        }
        synchronized(lock) {
            helper.close()
        }
    }

    private fun readRecords(cursor: Cursor): List<LinkLedgerRecord> {
        val out = ArrayList<LinkLedgerRecord>(cursor.count)
        fun str(i: Int): String? = if (cursor.isNull(i)) null else cursor.getString(i)
        while (cursor.moveToNext()) {
            val redactedDeviceId = cursor.getString(3)
            out.add(
                LinkLedgerRecord(
                    linkId = cursor.getString(0),
                    startedAtMs = cursor.getLong(1),
                    endedAtMs = if (cursor.isNull(2)) null else cursor.getLong(2),
                    redactedDeviceId = redactedDeviceId,
                    firmwareVersion = str(4),
                    hardwareFamily = cursor.getString(5),
                    bondState = cursor.getString(6),
                    helloShapeBytes = if (cursor.isNull(7)) null else cursor.getInt(7),
                    clockOffsetMs = if (cursor.isNull(8)) null else cursor.getLong(8),
                    clockRttMs = if (cursor.isNull(9)) null else cursor.getLong(9),
                    historyServed = cursor.getInt(10) != 0,
                    historyRecords = cursor.getInt(11),
                    rrUnitRatio = if (cursor.isNull(12)) null else cursor.getDouble(12),
                    rrUnitVerdict = str(13)?.let { RrUnitVerdict.fromWireTag(it) },
                    packetTypeCounts = LinkLedgerExport.decodePacketCountsJson(cursor.getString(14)),
                    disconnectReason = str(15),
                    gapCount = cursor.getInt(16),
                    // Rows written by schema v1 have no v2 values: they read back as the defaults.
                    deviceKey = str(17) ?: LinkDeviceKey.of(redactedDeviceId),
                    helloState = str(18) ?: LinkIdentity.HELLO_NONE,
                    helloHexWindow = str(19),
                    helloPrepBits = if (cursor.isNull(20)) null else cursor.getLong(20),
                    fwSource = str(21) ?: LinkIdentity.FW_SOURCE_NONE,
                    firmwareChangedFrom = str(22),
                    advertisedNameChanged = if (cursor.isNull(23)) null else cursor.getInt(23) != 0,
                    bondRefusal = str(24),
                    disState = str(25) ?: LinkIdentity.DIS_NOT_ATTEMPTED,
                    disReadBond = str(26),
                    disModel = str(27),
                    disHwRev = str(28),
                    disFwRev = str(29),
                    disSerialPrefix = str(30)?.take(LinkIdentity.SERIAL_PREFIX_CHARS),
                    variant = str(31) ?: LinkIdentity.VARIANT_UNRESOLVED,
                    packetInventory = LinkLedgerExport.decodePacketInventoryJson(str(32)),
                    clockStatus = str(33)?.let { ClockOffsetReason.fromCode(it) },
                    rrWindowMs = if (cursor.isNull(34)) null else cursor.getLong(34),
                    rrBeatCount = if (cursor.isNull(35)) null else cursor.getInt(35),
                    streamArm = StreamArmCodec.decode(str(36)),
                ),
            )
        }
        return out
    }

    companion object {
        const val DEFAULT_DB_NAME = "noop_link_ledger.db"
        const val TABLE_LINK_LEDGER = LinkLedgerDb.TABLE_LINK_LEDGER
        internal val OWNED_STORES: Set<PruningStore> = setOf(PruningStore.LINK_LEDGER)
        private const val SQLITE_BIND_CHUNK = 500
        private var defaultDatabase: LinkLedgerDb? = null
        private var defaultPath: File? = null

        @Synchronized
        private fun sharedDatabase(app: Context): LinkLedgerDb {
            val path = app.getDatabasePath(DEFAULT_DB_NAME)
            if (path == defaultPath) defaultDatabase?.let { return it }
            return LinkLedgerDb(app, DEFAULT_DB_NAME).also {
                defaultDatabase = it
                defaultPath = path
            }
        }

        private const val BASE_COLUMNS =
            "linkId, startedAtMs, endedAtMs, redactedDeviceId, firmwareVersion, hardwareFamily, " +
                "bondState, helloShapeBytes, clockOffsetMs, clockRttMs, historyServed, historyRecords, " +
                "rrUnitRatio, rrUnitVerdict, packetTypeCountsJson, disconnectReason, gapCount"
        private val SELECT_V2_COLUMNS = "SELECT $BASE_COLUMNS, " + LinkLedgerDb.V2_LINK_COLUMNS.joinToString(", ") { it.first }
        private val SELECT_V3_COLUMNS = "$SELECT_V2_COLUMNS, ${LinkLedgerDb.V3_INVENTORY_COLUMN}"
        private val SELECT_V4_COLUMNS = "$SELECT_V3_COLUMNS, " + LinkLedgerDb.V4_LINK_COLUMNS.joinToString(", ") { it.first }
        private val SELECT_COLUMNS = "$SELECT_V4_COLUMNS, ${LinkLedgerDb.V5_STREAM_ARM_COLUMN}"
    }
}

/**
 * Pure JVM thread-safe in-memory [LinkLedgerStore] with exact behavioral parity to
 * [SqliteLinkLedger].
 */
class InMemoryLinkLedger : LinkLedgerStore {
    private val lock = Any()
    private val records = LinkedHashMap<String, LinkLedgerRecord>()
    private val receipts = LinkedHashMap<Triple<PruningStore, String, String>, ExportReceipt>()
    private val coverage = ArrayList<PruningCoverageRecord>()
    private val committedOps = LinkedHashMap<String, List<PruningCoverageRecord>>()
    private val autoOpSeq = AtomicLong(0L)

    override fun upsert(record: LinkLedgerRecord): LinkLedgerRecord {
        var clean = record.sanitized()
        synchronized(lock) {
            records[clean.linkId]?.firmwareChangedFrom?.let { clean = clean.copy(firmwareChangedFrom = it) }
            records[clean.linkId] = clean
        }
        return clean
    }

    override fun setFirmwareChangedFromOnce(linkId: String, previousFirmware: String): Boolean = synchronized(lock) {
        val id = LinkLedgerRedactor.redact(linkId)
        val row = records[id]?.takeIf { it.firmwareChangedFrom == null } ?: return false
        records[id] = row.copy(firmwareChangedFrom = LinkLedgerRedactor.redact(previousFirmware))
        true
    }

    override fun closeOrphans(): Int = synchronized(lock) {
        val open = records.values.filter { it.endedAtMs == null }
        for (r in open) {
            val orphanEndedAtMs = r.packetInventory.lastReceiptAtOrAfter(r.startedAtMs)
            records[r.linkId] = r.copy(
                endedAtMs = orphanEndedAtMs,
                disconnectReason = LinkIdentity.DISCONNECT_PROCESS_DEATH,
                streamArm = StreamArm.censorOrphan(r.streamArm, orphanEndedAtMs),
            )
        }
        open.size
    }

    override fun findById(linkId: String): LinkLedgerRecord? = synchronized(lock) {
        records[LinkLedgerRedactor.redact(linkId)]
    }

    override fun all(): List<LinkLedgerRecord> = synchronized(lock) {
        records.values.sortedWith(compareBy<LinkLedgerRecord> { it.startedAtMs }.thenBy { it.linkId })
    }

    override fun recent(limit: Int): List<LinkLedgerRecord> = synchronized(lock) {
        if (limit <= 0) return emptyList()
        records.values
            .sortedWith(compareByDescending<LinkLedgerRecord> { it.startedAtMs }.thenByDescending { it.linkId })
            .take(limit)
    }

    override fun latestForDevice(deviceKey: String): LinkLedgerRecord? = synchronized(lock) {
        records.values.asSequence().filter { it.deviceKey == deviceKey }
            .maxWithOrNull(compareBy<LinkLedgerRecord> { it.startedAtMs }.thenBy { it.linkId })
    }

    override fun count(): Int = synchronized(lock) { records.size }

    override fun recordExportReceipts(receipts: List<ExportReceipt>): Int = synchronized(lock) {
        var count = 0
        for (r in receipts) {
            if (r.store != PruningStore.LINK_LEDGER) {
                throw StorageLifecycleException("receipt_store_not_owned_by_sidecar")
            }
            this.receipts.putIfAbsent(Triple(r.store, r.rowKey, r.contentSha256), r)
            count++
        }
        count
    }

    override fun exportReceipts(): List<ExportReceipt> = synchronized(lock) {
        receipts.values.sortedWith(compareBy<ExportReceipt> { it.rowKey }.thenBy { it.contentSha256 })
    }

    override fun pruningCoverage(): List<PruningCoverageRecord> = synchronized(lock) {
        coverage.toList()
    }

    override fun archivalGuardStatus(
        nowMs: Long,
        maxRecords: Int,
        maxAgeMs: Long,
        pressure: StoragePressureSnapshot,
    ): ArchivalGuardStatus = synchronized(lock) {
        buildLinkPrunePlan(
            rows = candidateRowsLocked(),
            nowMs = nowMs,
            maxRecords = maxRecords,
            maxAgeMs = maxAgeMs,
            pressure = pressure,
            maxBatchVictims = StorageLifecycleConstants.DEFAULT_BOUNDED_PRUNE_LIMIT,
        ).guardStatus
    }

    override fun pruneOldRecords(nowMs: Long, maxRecords: Int, maxAgeMs: Long): Int {
        val opId = "link_prune:${nowMs}:${autoOpSeq.incrementAndGet()}"
        val pressure = StoragePressureSnapshot(
            freeDiskBytes = StorageLifecycleConstants.DISK_FLOOR_BYTES,
            rawAllocatedBytes = 0L,
        )
        return when (
            val result = pruneWithLifecycle(
                nowMs = nowMs,
                maxRecords = maxRecords,
                maxAgeMs = maxAgeMs,
                pressure = pressure,
                operationId = opId,
            )
        ) {
            is LifecyclePruneResult.Committed -> result.outcome.deletedCount.toInt()
            is LifecyclePruneResult.Blocked -> 0
            is LifecyclePruneResult.StorageFailure -> throw StorageLifecycleException(result.category)
        }
    }

    override fun pruneWithLifecycle(
        nowMs: Long,
        maxRecords: Int,
        maxAgeMs: Long,
        pressure: StoragePressureSnapshot,
        operationId: String,
        maxBatchVictims: Int,
    ): LifecyclePruneResult = synchronized(lock) {
        if (operationId.isBlank()) {
            return@synchronized LifecyclePruneResult.StorageFailure(
                store = PruningStore.LINK_LEDGER,
                operationId = operationId,
                category = "blank_operation_id",
            )
        }
        val existing = committedOps[operationId]
        if (existing != null) {
            val guard = buildLinkPrunePlan(
                rows = candidateRowsLocked(),
                nowMs = nowMs,
                maxRecords = maxRecords,
                maxAgeMs = maxAgeMs,
                pressure = pressure,
                maxBatchVictims = maxBatchVictims,
            ).guardStatus
            return@synchronized LifecyclePruneResult.Committed(
                PruneOutcome(
                    store = PruningStore.LINK_LEDGER,
                    operationId = operationId,
                    deletedCount = existing.sumOf { it.count },
                    coverageRecords = existing,
                    guardStatus = guard,
                    alreadyCommitted = true,
                ),
            )
        }

        val plan = buildLinkPrunePlan(
            rows = candidateRowsLocked(),
            nowMs = nowMs,
            maxRecords = maxRecords,
            maxAgeMs = maxAgeMs,
            pressure = pressure,
            maxBatchVictims = maxBatchVictims,
        )
        if (plan.victimIds.isEmpty()) {
            return@synchronized if (plan.guardStatus is ArchivalGuardStatus.ArchivalRecommended) {
                LifecyclePruneResult.Blocked(
                    store = PruningStore.LINK_LEDGER,
                    operationId = operationId,
                    guardStatus = plan.guardStatus,
                )
            } else {
                LifecyclePruneResult.Committed(
                    PruneOutcome(
                        store = PruningStore.LINK_LEDGER,
                        operationId = operationId,
                        deletedCount = 0L,
                        coverageRecords = emptyList(),
                        guardStatus = plan.guardStatus,
                    ),
                )
            }
        }
        var deleted = 0L
        for (id in plan.victimIds) {
            if (records.remove(id) != null) deleted++
        }
        coverage.addAll(plan.coverageRecords)
        committedOps[operationId] = plan.coverageRecords
        LifecyclePruneResult.Committed(
            PruneOutcome(
                store = PruningStore.LINK_LEDGER,
                operationId = operationId,
                deletedCount = deleted,
                coverageRecords = plan.coverageRecords,
                guardStatus = plan.guardStatus,
            ),
        )
    }

    private fun candidateRowsLocked(): List<LinkCandidateRow> = records.values.map { r ->
        val receiptThrough = if (r.endedAtMs != null) {
            receipts[Triple(PruningStore.LINK_LEDGER, r.linkId, r.contentDigestSha256())]?.exportedThroughMs
        } else {
            null
        }
        LinkCandidateRow(
            linkId = r.linkId,
            startedAtMs = r.startedAtMs,
            isClosed = r.endedAtMs != null,
            receiptThroughMs = receiptThrough,
        )
    }

    override fun runMaintenance(): DbMaintenanceResult = DbMaintenanceResult(
        dbName = "in_memory_link_ledger",
        quickCheckOk = true,
        quickCheckMessage = "ok",
        walCheckpointed = true,
        optimized = true,
        sizeBytes = 0L,
    )
}

/**
 * Thread-safe per-connection accumulator used by `WhoopBleClient` to build a [LinkLedgerRecord]
 * across the link lifecycle without interfering with BLE transport timing.
 *
 * The raw device id is hashed into [deviceKey] here and otherwise only kept redacted; a DIS serial is cut
 * to its three-character prefix on the way in.
 */
class LinkSessionAccumulator(
    linkId: String,
    startedAtMs: Long,
    deviceId: String,
    hardwareFamily: String,
    initialBondState: String = "BOND_NONE",
    /** The monotonic clock at [startedAtMs]; receipt times are projected from this pair. */
    private val startedElapsedMs: Long = 0L,
    previouslyArmedStreams: Set<ArmStream> = emptySet(),
    streamArmObserveWindowMs: Long = StreamArm.OBSERVE_WINDOW_MS,
) {
    private val lock = Any()
    val linkId: String = LinkLedgerRedactor.redact(linkId)
    val deviceKey: String = LinkDeviceKey.of(deviceId)
    private val startedAtMs = startedAtMs
    private var endedAtMs: Long? = null
    private val redactedDeviceId = LinkLedgerRedactor.redact(deviceId.ifBlank { "unknown" })
    private var firmwareVersion: String? = null
    private var hardwareFamily = hardwareFamily.ifBlank { "unknown" }
    private var bondState = initialBondState
    private var helloShapeBytes: Int? = null
    private var clockOffsetMs: Long? = null
    private var clockRttMs: Long? = null
    private var clockStatus: ClockOffsetReason? = null
    private var historyServed: Boolean = false
    private var historyRecords: Int = 0
    private var rrUnitRatio: Double? = null
    private var rrUnitVerdict: RrUnitVerdict? = null
    private var rrWindowMs: Long? = null
    private var rrBeatCount: Int? = null
    private val packetTypeCounts = TreeMap<String, Int>()
    private val packets = PacketInventoryCounter()
    private val streamArmTracker = StreamArmTracker(previouslyArmedStreams, streamArmObserveWindowMs)
    private var lastCheckpointElapsedMs = startedElapsedMs
    /** Set while one inventory checkpoint is queued on the writer, so a burst of frames queues one write. */
    val checkpointQueued = java.util.concurrent.atomic.AtomicBoolean(false)
    private var disconnectReason: String? = null
    private var gapCount: Int = 0
    private val rrCollector = RrUnitWindowCollector()
    private var rrAwaitingWearEvidence = false
    internal val clockOffsetTracker = ClockSyncExchangeTracker()
    private var helloState = LinkIdentity.HELLO_NONE
    private var helloHexWindow: String? = null
    private var helloPrepBits: Long? = null
    private var fwSource = LinkIdentity.FW_SOURCE_NONE
    private var firmwareChangedFrom: String? = null
    private var advertisedNameChanged: Boolean? = null
    private var bondRefusal: String? = null
    private var disState = LinkIdentity.DIS_NOT_ATTEMPTED
    private var disReadBond: String? = null
    private var disModel: String? = null
    private var disHwRev: String? = null
    private var disFwRev: String? = null
    private var disSerialPrefix: String? = null
    private var variant = LinkIdentity.VARIANT_UNRESOLVED
    // Inputs to the history verdict only; not columns.
    private var historyRequested = false
    private var historyReplyFrames = 0
    private var historyRequestTimedOut = false

    fun setHardwareFamily(family: String) = synchronized(lock) {
        if (family.isNotBlank()) hardwareFamily = family
    }

    fun setBondState(state: String) = synchronized(lock) {
        bondState = state
    }

    /** Why the bond did not happen. The first reason on a link stands. */
    fun setBondRefusal(reason: String) = synchronized(lock) {
        if (bondRefusal == null) bondRefusal = reason
    }

    /**
     * A firmware string and where it came from. A hello-decoded version is the strap's own report and
     * replaces a DIS one; a DIS version never replaces a hello one.
     */
    fun setFirmware(version: String, source: String) = synchronized(lock) {
        if (version.isBlank()) return@synchronized
        if (source == LinkIdentity.FW_SOURCE_DIS && fwSource == LinkIdentity.FW_SOURCE_HELLO) return@synchronized
        firmwareVersion = version
        fwSource = source
    }

    /** Set once per link; later calls are ignored. */
    fun setFirmwareChangedFrom(previousFirmware: String) = synchronized(lock) {
        if (firmwareChangedFrom == null && previousFirmware.isNotBlank()) firmwareChangedFrom = previousFirmware
    }

    fun setAdvertisedNameChanged(changed: Boolean) = synchronized(lock) {
        advertisedNameChanged = changed
    }

    /** Decoded 107-byte hello. Terminal for the link: nothing later downgrades it. */
    fun setHelloDecoded(lengthBytes: Int, preparationBits: Long?) = synchronized(lock) {
        helloState = LinkIdentity.HELLO_DECODED
        helloShapeBytes = lengthBytes
        helloPrepBits = preparationBits
        helloHexWindow = null
    }

    internal fun hasDecodedHello(): Boolean = synchronized(lock) { helloState == LinkIdentity.HELLO_DECODED }

    /** F07 pending reply: a wait state. Moves `none` to `pending` and touches nothing else. */
    fun setHelloPending() = synchronized(lock) {
        if (helloState == LinkIdentity.HELLO_NONE) helloState = LinkIdentity.HELLO_PENDING
    }

    /** A reply whose shape is not decoded: its length and bounded window are the evidence. Never firmware. */
    fun setHelloUnknownShape(lengthBytes: Int, hexWindow: String?) = synchronized(lock) {
        if (helloState == LinkIdentity.HELLO_DECODED) return@synchronized
        helloState = LinkIdentity.HELLO_UNKNOWN_SHAPE
        if (lengthBytes >= 0) helloShapeBytes = lengthBytes
        helloHexWindow = hexWindow
    }

    /** Which bond state the DIS read ran in, as soon as the first read is issued. */
    fun setDisAttempt(bonded: Boolean) = synchronized(lock) {
        disReadBond = if (bonded) LinkIdentity.DIS_READ_BONDED else LinkIdentity.DIS_READ_UNBONDED
        if (disState == LinkIdentity.DIS_NOT_ATTEMPTED) disState = LinkIdentity.DIS_PARTIAL
    }

    fun setDisState(state: String) = synchronized(lock) {
        disState = state
    }

    /** DIS strings as they land; null leaves a field alone. The serial is cut to its prefix here. */
    fun setDis(
        model: String? = null,
        hwRev: String? = null,
        fwRev: String? = null,
        serial: String? = null,
        variant: String? = null,
    ) = synchronized(lock) {
        model?.takeIf { it.isNotBlank() }?.let { disModel = it }
        hwRev?.takeIf { it.isNotBlank() }?.let { disHwRev = it }
        fwRev?.takeIf { it.isNotBlank() }?.let { disFwRev = it }
        serial?.trim()?.take(LinkIdentity.SERIAL_PREFIX_CHARS)?.takeIf { it.isNotEmpty() }?.let { disSerialPrefix = it }
        variant?.takeIf { it.isNotBlank() }?.let { this.variant = it }
    }

    /**
     * Record a post-`SET_CLOCK` readback (#95). Pre-`SET_CLOCK` probes are ignored; a valid
     * measurement updates offset/RTT/status (latest valid wins); an invalid measurement stores
     * `offset = null`, measured RTT, and `clockStatus = reason` without overwriting an already-valid
     * reading on this link. Returns `true` when the row changed.
     */
    fun recordClockMeasurement(measurement: ClockOffsetMeasurement): Boolean = synchronized(lock) {
        if (!measurement.postSetClock) return@synchronized false
        if (measurement.valid) {
            val changed = clockOffsetMs != measurement.offsetMs ||
                clockRttMs != measurement.rttMs ||
                clockStatus != ClockOffsetReason.VALID
            clockOffsetMs = measurement.offsetMs
            clockRttMs = measurement.rttMs
            clockStatus = ClockOffsetReason.VALID
            changed
        } else if (clockStatus != ClockOffsetReason.VALID) {
            val changed = clockOffsetMs != null ||
                clockRttMs != measurement.rttMs ||
                clockStatus != measurement.reason
            clockOffsetMs = null
            clockRttMs = measurement.rttMs
            clockStatus = measurement.reason
            changed
        } else {
            false
        }
    }

    fun recordPacketType(typeName: String, count: Int = 1) = synchronized(lock) {
        if (typeName.isNotBlank() && count > 0) {
            packetTypeCounts[typeName] = (packetTypeCounts[typeName] ?: 0) + count
        }
    }

    /**
     * A monotonic reading as a time on this link: the wall time at link start plus the monotonic time
     * since. A wall-clock step in either direction during the link changes nothing here.
     */
    fun receiptWallMs(elapsedMs: Long): Long = startedAtMs + maxOf(0L, elapsedMs - startedElapsedMs)

    /**
     * Record a GATT stack-accepted stream arm/disarm request (#104, #105). A link that has ended
     * records nothing and returns false.
     */
    fun recordStreamRequestAccepted(
        req: StreamRequest,
        wallMs: Long,
        elapsedMs: Long,
        acceptanceEpoch: Long = 0L,
    ): Boolean = synchronized(lock) {
        if (endedAtMs != null) return@synchronized false
        streamArmTracker.onAcceptedRequest(req, maxOf(wallMs, startedAtMs), elapsedMs, acceptanceEpoch)
        true
    }

    /** Streams currently armed (open `#105` interval) on this link. */
    fun currentlyArmedStreams(): Set<ArmStream> = synchronized(lock) {
        streamArmTracker.currentlyArmedStreams()
    }

    /**
     * Count one verified framed packet (#100) by its raw type byte and feed live frames to the
     * stream-arm observer (#104, #105). A link that has ended records nothing and returns false.
     *
     * @return true when the open row is due a checkpoint: [checkpointIntervalMs] of monotonic time since
     * the last one, this frame is the first of an unknown type (or the first into the overflow counter),
     * or an open `#104` observation window just closed.
     */
    fun recordFramedPacket(
        type: Int,
        stream: PacketStreamKey?,
        rxWallMs: Long,
        rxElapsedMs: Long,
        checkpointIntervalMs: Long = PacketInventory.CHECKPOINT_INTERVAL_MS,
        firstFragmentElapsedMs: Long = rxElapsedMs,
        replayedOffload: Boolean = false,
        firstFragmentAcceptanceEpoch: Long = 0L,
        eligibleImu: Boolean = true,
    ): Boolean = synchronized(lock) {
        if (endedAtMs != null) return@synchronized false
        val anchoredWallMs = maxOf(rxWallMs, startedAtMs)
        val notable = packets.record(type, stream, anchoredWallMs)
        val armWindowClosed = streamArmTracker.onVerifiedLiveFrame(
            outerType = type,
            innerStream = stream?.rev,
            rxWallMs = anchoredWallMs,
            rxElapsedMs = rxElapsedMs,
            firstFragmentElapsedMs = firstFragmentElapsedMs,
            replayedOffload = replayedOffload,
            firstFragmentAcceptanceEpoch = firstFragmentAcceptanceEpoch,
            eligibleImu = eligibleImu,
        )
        val due = notable || armWindowClosed || rxElapsedMs - lastCheckpointElapsedMs >= checkpointIntervalMs
        if (due) lastCheckpointElapsedMs = rxElapsedMs
        due
    }

    fun isFinished(): Boolean = synchronized(lock) { endedAtMs != null }

    /** The open row, or null once the link has ended: a late checkpoint must not rewrite a closed row. */
    fun snapshotIfOpen(): LinkLedgerRecord? = synchronized(lock) { if (endedAtMs != null) null else snapshotLocked() }

    fun recordHistoryServed(recordsCount: Int) = synchronized(lock) {
        if (recordsCount > 0) {
            historyServed = true
            historyRecords += recordsCount
        }
    }

    /** The history request was written to the strap. */
    fun recordHistoryRequested() = synchronized(lock) { historyRequested = true }

    /** Any frame the strap sent in answer to the history request: its command response or an offload frame. */
    fun recordHistoryReplyFrame() = synchronized(lock) { historyReplyFrames += 1 }

    /** The request's idle window ran out with nothing received. */
    fun recordHistoryRequestTimedOut() = synchronized(lock) { historyRequestTimedOut = true }

    /**
     * Feed one monotonic-timestamped `0x2A37` sample into the tumbling 300 s collector (#96).
     * Persists all four R-R fields atomically only when a window closes with `fullyReported == true`,
     * and returns `true` when the row changed.
     */
    fun recordLiveRrPacket(
        rxAtMs: Long,
        hrBpm: Int?,
        rrRawValues: List<Int>,
        contactDetected: Boolean = false,
    ): Boolean = synchronized(lock) {
        if (rrAwaitingWearEvidence && !contactDetected) return@synchronized false
        rrAwaitingWearEvidence = false
        val gapsBefore = rrCollector.gapCount()
        val result = rrCollector.addPacket(rxAtMs, hrBpm, rrRawValues)
        val newGaps = rrCollector.gapCount() - gapsBefore
        if (newGaps > 0) gapCount += newGaps
        if (result != null && result.fullyReported) {
            rrUnitRatio = result.ratio
            rrUnitVerdict = result.verdict
            rrWindowMs = result.elapsedMs
            rrBeatCount = result.beatCount
            true
        } else {
            false
        }
    }

    /** Break the active candidate R-R window (malformed 0x2A37, contact loss, or live WRIST_OFF). */
    fun invalidateRrWindow(reason: String, requireWearEvidence: Boolean = false) = synchronized(lock) {
        if (requireWearEvidence) rrAwaitingWearEvidence = true
        rrCollector.invalidate(reason)
    }

    fun recordRrWristEvent(worn: Boolean) = synchronized(lock) {
        rrAwaitingWearEvidence = !worn
        rrCollector.invalidate(if (worn) "wrist_on" else "wrist_off")
    }

    fun recordGap(count: Int = 1) = synchronized(lock) {
        if (count > 0) gapCount += count
    }

    fun finish(endedAtMs: Long, disconnectReason: String, endedElapsedMs: Long? = null): LinkLedgerRecord = synchronized(lock) {
        if (this.endedAtMs != null) return@synchronized snapshotLocked()
        this.endedAtMs = endedAtMs
        this.disconnectReason = disconnectReason
        val closeElapsedMs = endedElapsedMs ?: (startedElapsedMs + maxOf(0L, endedAtMs - startedAtMs))
        val streamCloseReason = when (disconnectReason) {
            StreamArm.CLOSE_SUPERSEDED -> StreamArm.CLOSE_SUPERSEDED
            LinkIdentity.DISCONNECT_PROCESS_DEATH -> StreamArm.CLOSE_PROCESS_DEATH
            else -> StreamArm.CLOSE_DISCONNECT
        }
        streamArmTracker.onLinkClosed(wallMs = endedAtMs, elapsedMs = closeElapsedMs, reason = streamCloseReason)
        snapshotLocked()
    }

    fun snapshot(): LinkLedgerRecord = synchronized(lock) { snapshotLocked() }

    /**
     * What this link has shown about its firmware so far, or null while no firmware is known.
     * [endOfLink] is the one observation that counts the link and may say `history: no`.
     */
    fun capabilityObservation(observedAtMs: Long, endOfLink: Boolean): FirmwareCapabilityObservation? = synchronized(lock) {
        FirmwareCapabilityEvidence.observe(
            record = snapshotLocked(),
            history = HistoryAssessment(historyRequested, historyReplyFrames, historyRequestTimedOut),
            observedAtMs = observedAtMs,
            endOfLink = endOfLink,
        )
    }

    private fun snapshotLocked(): LinkLedgerRecord = LinkLedgerRecord(
        linkId = linkId,
        startedAtMs = startedAtMs,
        endedAtMs = endedAtMs,
        redactedDeviceId = redactedDeviceId,
        firmwareVersion = firmwareVersion,
        hardwareFamily = hardwareFamily,
        bondState = bondState,
        helloShapeBytes = helloShapeBytes,
        clockOffsetMs = clockOffsetMs,
        clockRttMs = clockRttMs,
        historyServed = historyServed,
        historyRecords = historyRecords,
        rrUnitRatio = rrUnitRatio,
        rrUnitVerdict = rrUnitVerdict,
        packetTypeCounts = TreeMap(packetTypeCounts),
        disconnectReason = disconnectReason,
        gapCount = gapCount,
        deviceKey = deviceKey,
        helloState = helloState,
        helloHexWindow = helloHexWindow,
        helloPrepBits = helloPrepBits,
        fwSource = fwSource,
        firmwareChangedFrom = firmwareChangedFrom,
        advertisedNameChanged = advertisedNameChanged,
        bondRefusal = bondRefusal,
        disState = disState,
        disReadBond = disReadBond,
        disModel = disModel,
        disHwRev = disHwRev,
        disFwRev = disFwRev,
        disSerialPrefix = disSerialPrefix,
        variant = variant,
        packetInventory = packets.snapshot(),
        clockStatus = clockStatus,
        rrWindowMs = rrWindowMs,
        rrBeatCount = rrBeatCount,
        streamArm = streamArmTracker.snapshot(),
    ).sanitized()
}
