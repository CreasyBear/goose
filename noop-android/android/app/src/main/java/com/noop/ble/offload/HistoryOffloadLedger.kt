package com.noop.ble.offload

import com.noop.ble.ledger.LinkLedgerRedactor
import com.noop.data.ArchivalGuardStatus
import com.noop.data.ExportReceipt
import com.noop.data.ExportReceiptSink
import com.noop.data.ExportSnapshotDescriptor
import com.noop.data.LifecyclePruneResult
import com.noop.data.PruneOutcome
import com.noop.data.PruningCoverageRecord
import com.noop.data.PruningReason
import com.noop.data.PruningStore
import com.noop.data.StorageLifecycleConstants
import com.noop.data.StorageLifecycleException
import com.noop.data.StoragePressureSnapshot
import com.noop.protocol.DataRangeReply
import com.noop.protocol.Framing
import com.noop.protocol.DataRangeReply.ClockValidity
import com.noop.protocol.DataRangeReply.RingFault
import com.noop.stability.DbMaintenanceResult
import org.json.JSONArray
import org.json.JSONObject
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.round

/**
 * Immutable serializable snapshot of a `GET_DATA_RANGE` observation captured before or after an
 * offload attempt. Never carries personal data, serials, or raw MACs.
 */
data class RangeSnapshot(
    val parseMode: String,
    val revision: Int? = null,
    val readPage: Long? = null,
    val writePage: Long? = null,
    val trimPage: Long? = null,
    val wrapState: Long? = null,
    val capacityPages: Long? = null,
    val recordEstimate: Long? = null,
    val backlogPages: Long? = null,
    val estMin: Long? = null,
    val ringFault: String? = null,
    val newestUnix: Long? = null,
    val newestValidity: String? = null,
    val oldestUnix: Long? = null,
) {
    fun isValidStructuredRing(): Boolean {
        val cap = capacityPages ?: return false
        val trim = trimPage ?: return false
        val write = writePage ?: return false
        if (parseMode != DataRangeReply.MODE_STRUCTURED || revision != 1 || ringFault != null ||
            cap <= 0L || trim !in 0L until cap || write !in 0L until cap
        ) return false
        val pages = if (write >= trim) write - trim else cap - trim + write
        return backlogPages == pages && (estMin == null || estMin >= 0L)
    }

    fun toJsonObject(): JSONObject = JSONObject().apply {
        put("parse_mode", parseMode)
        put("revision", revision ?: JSONObject.NULL)
        put("read_page", readPage ?: JSONObject.NULL)
        put("write_page", writePage ?: JSONObject.NULL)
        put("trim_page", trimPage ?: JSONObject.NULL)
        put("wrap_state", wrapState ?: JSONObject.NULL)
        put("capacity_pages", capacityPages ?: JSONObject.NULL)
        put("record_estimate", recordEstimate ?: JSONObject.NULL)
        put("backlog_pages", backlogPages ?: JSONObject.NULL)
        put("est_min", estMin ?: JSONObject.NULL)
        put("ring_fault", ringFault ?: JSONObject.NULL)
        put("newest_unix", newestUnix ?: JSONObject.NULL)
        put("newest_validity", newestValidity ?: JSONObject.NULL)
        put("oldest_unix", oldestUnix ?: JSONObject.NULL)
    }

    fun toJson(): String = toJsonObject().toString()

    companion object {
        fun from(result: DataRangeReply.Result?): RangeSnapshot? = when (result) {
            is DataRangeReply.Result.Structured -> RangeSnapshot(
                parseMode = result.parseMode,
                revision = result.revision,
                readPage = result.readPage,
                writePage = result.writePage,
                trimPage = result.trimPage,
                wrapState = result.wrapState,
                capacityPages = result.capacityPages,
                recordEstimate = result.recordEstimate,
                backlogPages = result.backlogPages,
                estMin = result.estimatedBacklogMinutes,
                ringFault = result.ringFault?.name,
                newestUnix = if (result.newestPageClock.isPublishableNewest) result.newestPageClock.seconds else null,
                newestValidity = result.newestPageClock.validity.name,
                oldestUnix = null,
            )
            is DataRangeReply.Result.HeuristicFallback -> RangeSnapshot(
                parseMode = result.parseMode,
                revision = result.revision,
                backlogPages = null,
                estMin = null,
                newestUnix = result.newestUnix,
                oldestUnix = result.oldestUnix,
            )
            null,
            is DataRangeReply.Result.Pending,
            is DataRangeReply.Result.Failed,
            is DataRangeReply.Result.Malformed,
            -> null
        }

        fun fromJson(json: String?): RangeSnapshot? {
            if (json.isNullOrBlank()) return null
            return runCatching { fromJsonObject(JSONObject(json)) }.getOrNull()
        }

        fun fromJsonObject(o: JSONObject): RangeSnapshot = RangeSnapshot(
            parseMode = o.getString("parse_mode"),
            revision = o.optNullableInt("revision"),
            readPage = o.optNullableLong("read_page"),
            writePage = o.optNullableLong("write_page"),
            trimPage = o.optNullableLong("trim_page"),
            wrapState = o.optNullableLong("wrap_state"),
            capacityPages = o.optNullableLong("capacity_pages"),
            recordEstimate = o.optNullableLong("record_estimate"),
            backlogPages = o.optNullableLong("backlog_pages"),
            estMin = o.optNullableLong("est_min"),
            ringFault = o.optNullableString("ring_fault"),
            newestUnix = o.optNullableLong("newest_unix"),
            newestValidity = o.optNullableString("newest_validity"),
            oldestUnix = o.optNullableLong("oldest_unix"),
        )
    }
}

/**
 * One per-chunk ledger row belonging to an [OffloadAttempt].
 *
 * [expectedCount] is `null` in production (serialized as `"unavailable"` in JSON, never `0`).
 */
data class OffloadChunkRow(
    val attemptId: Long,
    val idx: Int,
    val endTokenHex: String,
    val trim: Long,
    val secondWord: Long,
    val endUnix: Long,
    val frames: Int,
    val bytes: Int,
    val recordsByType: Map<String, Int> = emptyMap(),
    val recordsByLayout: Map<String, Int> = emptyMap(),
    val crcRejected: Int = 0,
    val layoutRejected: Int = 0,
    val implausibleByCause: Map<String, Int> = emptyMap(),
    val duplicatesInSession: Int = 0,
    val expectedCount: Int? = null,
    val receivedCount: Int = 0,
    val firstUnix: Long? = null,
    val lastUnix: Long? = null,
    val rawBatchId: String? = null,
    val rawSha256: String? = null,
    val withheldStep: String? = null,
    val withheldReason: String? = null,
    val ackDisposition: String? = null,
) {
    fun sanitized(): OffloadChunkRow = copy(
        endTokenHex = endTokenHex.lowercase(),
        frames = frames.coerceAtLeast(0),
        bytes = bytes.coerceAtLeast(0),
        recordsByType = canonicalIntMap(recordsByType),
        recordsByLayout = canonicalIntMap(recordsByLayout),
        crcRejected = crcRejected.coerceAtLeast(0),
        layoutRejected = layoutRejected.coerceAtLeast(0),
        implausibleByCause = canonicalIntMap(implausibleByCause),
        duplicatesInSession = duplicatesInSession.coerceAtLeast(0),
        receivedCount = receivedCount.coerceAtLeast(0),
        rawBatchId = rawBatchId?.let(LinkLedgerRedactor::redact),
        rawSha256 = rawSha256?.lowercase(),
        withheldStep = withheldStep?.let(LinkLedgerRedactor::redact),
        withheldReason = withheldReason?.let(LinkLedgerRedactor::redact),
        ackDisposition = ackDisposition?.let(LinkLedgerRedactor::redact),
    )

    /** Compares immutable capture/decode fields so conflicting same-key chunk overwrites are rejected (L10). */
    fun immutableContentEquals(other: OffloadChunkRow): Boolean {
        val a = sanitized()
        val b = other.sanitized()
        return a.attemptId == b.attemptId &&
            a.idx == b.idx &&
            a.endTokenHex == b.endTokenHex &&
            a.trim == b.trim &&
            a.secondWord == b.secondWord &&
            a.endUnix == b.endUnix &&
            a.frames == b.frames &&
            a.bytes == b.bytes &&
            a.recordsByType == b.recordsByType &&
            a.recordsByLayout == b.recordsByLayout &&
            a.crcRejected == b.crcRejected &&
            a.layoutRejected == b.layoutRejected &&
            a.implausibleByCause == b.implausibleByCause &&
            a.duplicatesInSession == b.duplicatesInSession &&
            a.expectedCount == b.expectedCount &&
            a.receivedCount == b.receivedCount &&
            a.firstUnix == b.firstUnix &&
            a.lastUnix == b.lastUnix &&
            a.rawBatchId == b.rawBatchId &&
            a.rawSha256 == b.rawSha256
    }

    /** Canonical SHA-256 digest of this persisted chunk row revision. */
    fun contentDigestSha256(): String {
        val c = sanitized()
        return StorageLifecycleConstants.sha256HexUtf8(
            "offload_chunk|${c.attemptId}|${c.idx}|${c.endTokenHex}|${c.trim}|${c.secondWord}|" +
                "${c.endUnix}|${c.frames}|${c.bytes}|${HistoryOffloadLedgerExport.intMapToJson(c.recordsByType)}|" +
                "${HistoryOffloadLedgerExport.intMapToJson(c.recordsByLayout)}|${c.crcRejected}|${c.layoutRejected}|" +
                "${HistoryOffloadLedgerExport.intMapToJson(c.implausibleByCause)}|${c.duplicatesInSession}|" +
                "${c.expectedCount}|${c.receivedCount}|${c.firstUnix}|${c.lastUnix}|${c.rawBatchId}|${c.rawSha256}|" +
                "${c.withheldStep}|${c.withheldReason}|${c.ackDisposition}",
        )
    }
}

/**
 * One offload attempt ledger row in `noop_history_offload.db`.
 */
data class OffloadAttempt(
    val id: Long = 0L,
    val deviceKey: String,
    val linkId: String? = null,
    val sessionSeq: Int,
    val trigger: String,
    val family: String,
    val firmware: String? = null,
    val fwSource: String? = null,
    val mode: OffloadMode,
    val startedAtMs: Long,
    val endedAtMs: Long? = null,
    val end: OffloadEnd? = null,
    val rangeBefore: RangeSnapshot? = null,
    val rangeAfter: RangeSnapshot? = null,
    val backlogPagesBefore: Long? = rangeBefore?.takeIf { it.isValidStructuredRing() }?.backlogPages,
    val backlogPagesAfter: Long? = rangeAfter?.takeIf { it.isValidStructuredRing() }?.backlogPages,
    val estMinBefore: Long? = rangeBefore?.takeIf { it.isValidStructuredRing() }?.estMin,
    val estMinAfter: Long? = rangeAfter?.takeIf { it.isValidStructuredRing() }?.estMin,
    val recordsDecoded: Int = 0,
    val frames: Int = 0,
    val bytes: Int = 0,
    val chunks: Int = 0,
    val chunksFolded: Int = 0,
    val endRepeats: Int = 0,
    val msSinceLastEnd: Long? = null,
    val acksSent: Int = 0,
    val recordsPerSec: Double? = null,
    val connPriority: String? = null,
    val phy: String? = null,
    val externalTrimDeltaPages: Long? = null,
    val summary: String? = null,
    val chunkRows: List<OffloadChunkRow> = emptyList(),
) {
    fun sanitized(): OffloadAttempt {
        val cleanRate = recordsPerSec
            ?.takeIf { it.isFinite() && it >= 0.0 }
            ?.let { round(it * 1_000.0) / 1_000.0 }
        return copy(
            deviceKey = LinkLedgerRedactor.redact(deviceKey.ifBlank { "dev_unknown" }),
            linkId = linkId?.let(LinkLedgerRedactor::redact),
            trigger = LinkLedgerRedactor.redact(trigger.ifBlank { "unknown" }),
            family = LinkLedgerRedactor.redact(family.ifBlank { "unknown" }),
            firmware = firmware?.let(LinkLedgerRedactor::redact),
            fwSource = fwSource?.let(LinkLedgerRedactor::redact),
            recordsDecoded = recordsDecoded.coerceAtLeast(0),
            frames = frames.coerceAtLeast(0),
            bytes = bytes.coerceAtLeast(0),
            chunks = chunks.coerceAtLeast(0),
            chunksFolded = chunksFolded.coerceAtLeast(0),
            endRepeats = endRepeats.coerceAtLeast(0),
            msSinceLastEnd = msSinceLastEnd?.coerceAtLeast(0L),
            acksSent = acksSent.coerceAtLeast(0),
            recordsPerSec = cleanRate,
            connPriority = connPriority?.let(LinkLedgerRedactor::redact),
            phy = phy?.let(LinkLedgerRedactor::redact),
            summary = summary?.let(LinkLedgerRedactor::redact),
            chunkRows = chunkRows.map { it.sanitized() }.sortedBy { it.idx },
        )
    }

    /** Canonical SHA-256 digest of this persisted attempt revision (header fields). */
    fun contentDigestSha256(): String {
        val a = sanitized()
        return StorageLifecycleConstants.sha256HexUtf8(
            "offload_attempt|${a.id}|${a.deviceKey}|${a.linkId}|${a.sessionSeq}|${a.trigger}|${a.family}|" +
                "${a.firmware}|${a.fwSource}|${a.mode.wireName}|${a.startedAtMs}|${a.endedAtMs}|${a.end?.wireName}|" +
                "${a.rangeBefore?.toJson()}|${a.rangeAfter?.toJson()}|${a.backlogPagesBefore}|${a.backlogPagesAfter}|" +
                "${a.estMinBefore}|${a.estMinAfter}|${a.recordsDecoded}|${a.frames}|${a.bytes}|${a.chunks}|" +
                "${a.chunksFolded}|${a.endRepeats}|${a.msSinceLastEnd}|${a.acksSent}|${a.recordsPerSec}|" +
                "${a.connPriority}|${a.phy}|${a.externalTrimDeltaPages}|${a.summary}",
        )
    }

    /**
     * Builds exact [ExportReceipt]s for this closed attempt AND every persisted child [chunkRows]
     * actually included in the delivered export.
     */
    fun toExportReceipts(exportedAtMs: Long, exportId: String): List<ExportReceipt> {
        if (end == null) throw StorageLifecycleException("cannot_receipt_open_attempt")
        val a = sanitized()
        val out = ArrayList<ExportReceipt>(1 + a.chunkRows.size)
        out.add(
            ExportReceipt(
                store = PruningStore.HISTORY_OFFLOAD_ATTEMPT,
                rowKey = ExportSnapshotDescriptor.offloadAttemptRowKey(a.id),
                contentSha256 = a.contentDigestSha256(),
                exportedThroughMs = a.startedAtMs,
                exportedAtMs = exportedAtMs,
                exportId = exportId,
            ),
        )
        for (c in a.chunkRows) {
            out.add(
                ExportReceipt(
                    store = PruningStore.HISTORY_OFFLOAD_CHUNK,
                    rowKey = ExportSnapshotDescriptor.offloadChunkRowKey(a.id, c.idx),
                    contentSha256 = c.contentDigestSha256(),
                    exportedThroughMs = a.startedAtMs,
                    exportedAtMs = exportedAtMs,
                    exportId = exportId,
                ),
            )
        }
        return out
    }
}

data class OffloadAttemptFinish(
    val endedAtMs: Long,
    val end: OffloadEnd,
    val rangeAfter: RangeSnapshot? = null,
    val backlogPagesAfter: Long? = rangeAfter?.takeIf { it.isValidStructuredRing() }?.backlogPages,
    val estMinAfter: Long? = rangeAfter?.takeIf { it.isValidStructuredRing() }?.estMin,
    val recordsDecoded: Int,
    val frames: Int,
    val bytes: Int,
    val chunks: Int,
    val endRepeats: Int = 0,
    val msSinceLastEnd: Long? = null,
    val acksSent: Int = 0,
    val recordsPerSec: Double? = null,
    val connPriority: String? = null,
    val phy: String? = null,
    val externalTrimDeltaPages: Long? = null,
    val summary: String? = null,
)

/**
 * Read-only seam over the history offload ledger (consumed by Strap Hub UI and W2.5).
 */
interface HistoryOffloadLedgerReader {
    fun latestAttemptForDevice(deviceKey: String): OffloadAttempt?
    fun latestAttempt(): OffloadAttempt?
    fun recentAttempts(limit: Int = 50, deviceKey: String? = null): List<OffloadAttempt>
    fun attemptWithChunks(attemptId: Long): OffloadAttempt?
    fun historyServedLatch(deviceKey: String): HistoryServedLatchState?
    fun allLatches(): List<HistoryServedLatchState>
    fun exportRedactedJson(deviceKey: String? = null, limit: Int = 200): String =
        HistoryOffloadLedgerExport.toRedactedJson(
            attempts = recentAttempts(limit = limit, deviceKey = deviceKey)
                .map { attemptWithChunks(it.id) ?: it },
            latches = if (deviceKey != null) listOfNotNull(historyServedLatch(deviceKey)) else allLatches(),
        )
}

/**
 * Persistent/in-memory offload ledger (`noop_history_offload.db` v1), completely independent of
 * `noop_link_ledger.db` (`LinkLedger.kt`).
 */
interface HistoryOffloadLedger : HistoryOffloadLedgerReader, ExportReceiptSink {
    override val supportedStores: Set<PruningStore>
        get() = setOf(PruningStore.HISTORY_OFFLOAD_ATTEMPT, PruningStore.HISTORY_OFFLOAD_CHUNK)

    fun startAttempt(attempt: OffloadAttempt): Long
    fun updateRangeBefore(attemptId: Long, rangeBefore: RangeSnapshot)
    fun appendChunk(chunk: OffloadChunkRow): Boolean
    fun markChunkWithheld(attemptId: Long, idx: Int, step: String, reason: String)
    fun markChunkAck(attemptId: Long, idx: Int, disposition: AckDisposition)
    fun finishAttempt(attemptId: Long, finish: OffloadAttemptFinish)
    fun upsertHistoryServedLatch(state: HistoryServedLatchState)
    fun closeOrphans(nowMs: Long): Int

    /**
     * Non-blocking orphan close for latency-critical BLE callback threads (RC-H6 T3-2).
     * Implementations backed by an ordered async IO writer enqueue this in strict FIFO order
     * ahead of subsequent writes; synchronous implementations execute [closeOrphans] inline.
     */
    fun enqueueCloseOrphans(nowMs: Long) {
        closeOrphans(nowMs)
    }

    /**
     * Enqueue a composite read-modify-write block (e.g. attempt finalization + latch update)
     * in strict FIFO order relative to prior ledger writes (RC-H6 T3-2). What it writes is saved
     * together or not at all. Synchronous implementations run [block] inline.
     */
    fun enqueueOrdered(block: () -> Unit) {
        block()
    }

    /**
     * Drain all previously enqueued asynchronous ledger writes before export, disconnect
     * verification, or shutdown (RC-H6 T3-2). Synchronous implementations return `true` immediately.
     */
    fun flush(timeoutMs: Long = DEFAULT_FLUSH_TIMEOUT_MS): Boolean = true
    fun prune(
        nowMs: Long,
        maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
        maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
    ): Int
    fun runMaintenance(): DbMaintenanceResult

    override fun recordExportReceipts(receipts: List<ExportReceipt>): Int = 0
    fun exportReceipts(): List<ExportReceipt> = emptyList()
    fun pruningCoverage(): List<PruningCoverageRecord> = emptyList()

    fun archivalGuardStatus(
        nowMs: Long,
        maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
        maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
        pressure: StoragePressureSnapshot,
    ): ArchivalGuardStatus = ArchivalGuardStatus.Clean

    fun pruneWithLifecycle(
        nowMs: Long,
        maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
        maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
        pressure: StoragePressureSnapshot,
        operationId: String,
        maxBatchVictims: Int = StorageLifecycleConstants.DEFAULT_BOUNDED_PRUNE_LIMIT,
        maxDeletedChunks: Int = StorageLifecycleConstants.DEFAULT_BOUNDED_CHUNK_PRUNE_LIMIT,
    ): LifecyclePruneResult {
        val pruned = prune(nowMs = nowMs, maxAttempts = maxAttempts, maxAgeMs = maxAgeMs)
        return LifecyclePruneResult.Committed(
            PruneOutcome(
                store = PruningStore.HISTORY_OFFLOAD_ATTEMPT,
                operationId = operationId,
                deletedCount = pruned.toLong(),
                coverageRecords = emptyList(),
                guardStatus = ArchivalGuardStatus.Clean,
            ),
        )
    }

    companion object {
        const val MAX_CHUNK_ROWS_PER_ATTEMPT: Int = 4_096
        const val DEFAULT_MAX_ATTEMPTS: Int = 2_000
        const val DEFAULT_MAX_AGE_MS: Long = 90L * 86_400_000L
        const val DEFAULT_FLUSH_TIMEOUT_MS: Long = 10_000L
        internal const val ESTIMATED_ATTEMPT_BYTES: Long = 512L
        internal const val ESTIMATED_CHUNK_BYTES: Long = 256L
    }
}

internal data class OffloadCandidateAttempt(
    val attemptId: Long,
    val startedAtMs: Long,
    val isClosed: Boolean,
    val childChunkCount: Long,
    val attemptReceiptThroughMs: Long?,
    val chunkMaxReceiptThroughMs: Long?,
    val allChunksExported: Boolean,
) {
    val isFullyExported: Boolean
        get() = attemptReceiptThroughMs != null && (childChunkCount == 0L || allChunksExported)
}

internal data class OffloadPrunePlan(
    val guardStatus: ArchivalGuardStatus,
    val victimAttemptIds: List<Long>,
    val expectedDeletedChunks: Long,
    val coverageRecords: List<PruningCoverageRecord>,
    val partialChunkTrim: Pair<Long, Int>? = null,
)

internal fun buildOffloadPrunePlan(
    rows: List<OffloadCandidateAttempt>,
    nowMs: Long,
    maxAttempts: Int,
    maxAgeMs: Long,
    pressure: StoragePressureSnapshot,
    maxBatchVictims: Int,
    maxDeletedChunks: Int = StorageLifecycleConstants.DEFAULT_BOUNDED_CHUNK_PRUNE_LIMIT,
): OffloadPrunePlan {
    if (nowMs < 0L) throw StorageLifecycleException("invalid_now_ms")
    if (maxBatchVictims <= 0) throw StorageLifecycleException("invalid_max_victims")
    if (maxDeletedChunks <= 0) throw StorageLifecycleException("invalid_max_deleted_chunks")
    val safeMax = maxAttempts.coerceAtLeast(0)

    // Active open attempts (end == null) are NEVER selected for deletion (SQLite + InMemory parity).
    val closedRows = rows.filter { it.isClosed }
    val ageCandidateIds = if (maxAgeMs >= 0L) {
        val cutoffMs = nowMs - maxAgeMs
        closedRows.asSequence().filter { it.startedAtMs < cutoffMs }.map { it.attemptId }.toHashSet()
    } else {
        emptySet()
    }

    val capCandidateIds = closedRows
        .sortedWith(compareByDescending<OffloadCandidateAttempt> { it.startedAtMs }.thenByDescending { it.attemptId })
        .drop(safeMax)
        .map { it.attemptId }
        .toHashSet()

    val ordinaryCandidates = closedRows.filter { it.attemptId in ageCandidateIds || it.attemptId in capCandidateIds }
    val unexportedOrdinary = ordinaryCandidates.filter { !it.isFullyExported }
    val allUnexportedClosed = closedRows.filter { !it.isFullyExported }

    fun estimateBytes(list: List<OffloadCandidateAttempt>): Long = list.sumOf {
        HistoryOffloadLedger.ESTIMATED_ATTEMPT_BYTES + it.childChunkCount * HistoryOffloadLedger.ESTIMATED_CHUNK_BYTES
    }

    val guardStatus = when {
        pressure.isDiskHardPressure -> ArchivalGuardStatus.HardCapWarning(
            unexportedRows = allUnexportedClosed.size.toLong(),
            oldestTs = allUnexportedClosed.minOfOrNull { it.startedAtMs },
            bytes = estimateBytes(allUnexportedClosed),
            freeDiskBytes = pressure.freeDiskBytes,
            hardRawCapBytes = pressure.hardRawCapBytes,
        )
        unexportedOrdinary.isNotEmpty() -> ArchivalGuardStatus.ArchivalRecommended(
            unexportedRows = unexportedOrdinary.size.toLong(),
            oldestTs = unexportedOrdinary.minOf { it.startedAtMs },
            bytes = estimateBytes(unexportedOrdinary),
        )
        else -> ArchivalGuardStatus.Clean
    }

    val oldestFirst = compareBy<OffloadCandidateAttempt> { it.startedAtMs }.thenBy { it.attemptId }

    fun appendGroupCoverage(
        victims: List<OffloadCandidateAttempt>,
        reason: PruningReason,
        out: MutableList<PruningCoverageRecord>,
    ) {
        if (victims.isEmpty()) return
        val minTs = victims.minOf { it.startedAtMs }
        val maxTs = victims.maxOf { it.startedAtMs }
        val attemptExported = if (reason.isUnexportedReason) {
            null
        } else {
            maxOf(victims.maxOf { checkNotNull(it.attemptReceiptThroughMs) }, maxTs)
        }
        out.add(
            PruningCoverageRecord(
                store = PruningStore.HISTORY_OFFLOAD_ATTEMPT,
                droppedFromMs = minTs,
                droppedToMs = maxTs,
                count = victims.size.toLong(),
                reason = reason,
                prunedAtMs = nowMs,
                exportedThroughMs = attemptExported,
            ),
        )
        val withChunks = victims.filter { it.childChunkCount > 0L }
        if (withChunks.isNotEmpty()) {
            val chunkCount = withChunks.sumOf { it.childChunkCount }
            val chunkMinTs = withChunks.minOf { it.startedAtMs }
            val chunkMaxTs = withChunks.maxOf { it.startedAtMs }
            val chunkExported = if (reason.isUnexportedReason) {
                null
            } else {
                val maxReceipt = withChunks.maxOf { it.chunkMaxReceiptThroughMs ?: it.attemptReceiptThroughMs ?: chunkMaxTs }
                maxOf(maxReceipt, chunkMaxTs)
            }
            out.add(
                PruningCoverageRecord(
                    store = PruningStore.HISTORY_OFFLOAD_CHUNK,
                    droppedFromMs = chunkMinTs,
                    droppedToMs = chunkMaxTs,
                    count = chunkCount,
                    reason = reason,
                    prunedAtMs = nowMs,
                    exportedThroughMs = chunkExported,
                ),
            )
        }
    }

    fun appendPartialChunkCoverage(
        row: OffloadCandidateAttempt,
        trimmedChunks: Int,
        reason: PruningReason,
        out: MutableList<PruningCoverageRecord>,
    ) {
        if (trimmedChunks <= 0) return
        val chunkExported = if (reason.isUnexportedReason) {
            null
        } else {
            val maxReceipt = row.chunkMaxReceiptThroughMs ?: row.attemptReceiptThroughMs ?: row.startedAtMs
            maxOf(maxReceipt, row.startedAtMs)
        }
        out.add(
            PruningCoverageRecord(
                store = PruningStore.HISTORY_OFFLOAD_CHUNK,
                droppedFromMs = row.startedAtMs,
                droppedToMs = row.startedAtMs,
                count = trimmedChunks.toLong(),
                reason = reason,
                prunedAtMs = nowMs,
                exportedThroughMs = chunkExported,
            ),
        )
    }

    fun selectWithinBudget(
        candidates: List<OffloadCandidateAttempt>,
        alreadyTakenAttempts: Int,
        alreadyTakenChunks: Long,
    ): List<OffloadCandidateAttempt> {
        val out = ArrayList<OffloadCandidateAttempt>()
        var attempts = alreadyTakenAttempts
        var chunks = alreadyTakenChunks
        for (row in candidates) {
            if (attempts >= maxBatchVictims) break
            val nextChunks = chunks + row.childChunkCount
            if (nextChunks > maxDeletedChunks.toLong()) break
            out.add(row)
            attempts++
            chunks = nextChunks
        }
        return out
    }

    if (!pressure.isDiskHardPressure) {
        // Deduplicate age ∪ count and apply shared bounded parent + child chunk work budget so
        // ordinary retention passes never perform unbounded single-transaction deletions.
        val exportedAgeCandidates = closedRows
            .filter { it.isFullyExported && it.attemptId in ageCandidateIds }
            .sortedWith(oldestFirst)
        val exportedAge = selectWithinBudget(
            candidates = exportedAgeCandidates,
            alreadyTakenAttempts = 0,
            alreadyTakenChunks = 0L,
        )
        if (exportedAge.isEmpty()) {
            val oversizedAge = exportedAgeCandidates.firstOrNull()
            if (oversizedAge != null && oversizedAge.childChunkCount > maxDeletedChunks.toLong()) {
                val coverage = ArrayList<PruningCoverageRecord>(1)
                appendPartialChunkCoverage(oversizedAge, maxDeletedChunks, PruningReason.RETENTION_AGE, coverage)
                return OffloadPrunePlan(
                    guardStatus = guardStatus,
                    victimAttemptIds = emptyList(),
                    expectedDeletedChunks = maxDeletedChunks.toLong(),
                    coverageRecords = coverage,
                    partialChunkTrim = oversizedAge.attemptId to maxDeletedChunks,
                )
            }
        }
        val exportedCapCandidates = closedRows
            .filter { it.isFullyExported && it.attemptId !in ageCandidateIds && it.attemptId in capCandidateIds }
            .sortedWith(oldestFirst)
        val exportedCapOnly = selectWithinBudget(
            candidates = exportedCapCandidates,
            alreadyTakenAttempts = exportedAge.size,
            alreadyTakenChunks = exportedAge.sumOf { it.childChunkCount },
        )
        if (exportedAge.isEmpty() && exportedCapOnly.isEmpty()) {
            val oversizedCap = exportedCapCandidates.firstOrNull()
            if (oversizedCap != null && oversizedCap.childChunkCount > maxDeletedChunks.toLong()) {
                val coverage = ArrayList<PruningCoverageRecord>(1)
                appendPartialChunkCoverage(oversizedCap, maxDeletedChunks, PruningReason.RETENTION_ROW_CAP, coverage)
                return OffloadPrunePlan(
                    guardStatus = guardStatus,
                    victimAttemptIds = emptyList(),
                    expectedDeletedChunks = maxDeletedChunks.toLong(),
                    coverageRecords = coverage,
                    partialChunkTrim = oversizedCap.attemptId to maxDeletedChunks,
                )
            }
        }

        val coverage = ArrayList<PruningCoverageRecord>(4)
        appendGroupCoverage(exportedAge, PruningReason.RETENTION_AGE, coverage)
        appendGroupCoverage(exportedCapOnly, PruningReason.RETENTION_ROW_CAP, coverage)
        val victims = exportedAge + exportedCapOnly
        return OffloadPrunePlan(
            guardStatus = guardStatus,
            victimAttemptIds = victims.map { it.attemptId },
            expectedDeletedChunks = victims.sumOf { it.childChunkCount },
            coverageRecords = coverage,
        )
    }

    // Hard disk-floor emergency: exported closed attempts first, then minimum bounded unexported set.
    val exportedSorted = closedRows.filter { it.isFullyExported }.sortedWith(oldestFirst)
    val unexportedSorted = closedRows.filter { !it.isFullyExported }.sortedWith(oldestFirst)

    val selectedExported = selectWithinBudget(exportedSorted, 0, 0L)
    if (selectedExported.isEmpty()) {
        val oversizedExported = exportedSorted.firstOrNull()
        if (oversizedExported != null && oversizedExported.childChunkCount > maxDeletedChunks.toLong()) {
            val coverage = ArrayList<PruningCoverageRecord>(1)
            appendPartialChunkCoverage(oversizedExported, maxDeletedChunks, PruningReason.EMERGENCY_DISK_FLOOR_EXPORTED, coverage)
            return OffloadPrunePlan(
                guardStatus = guardStatus,
                victimAttemptIds = emptyList(),
                expectedDeletedChunks = maxDeletedChunks.toLong(),
                coverageRecords = coverage,
                partialChunkTrim = oversizedExported.attemptId to maxDeletedChunks,
            )
        }
    }
    val selectedUnexported = if (selectedExported.isEmpty()) {
        selectWithinBudget(unexportedSorted, 0, 0L)
    } else {
        emptyList()
    }
    if (selectedExported.isEmpty() && selectedUnexported.isEmpty()) {
        val oversizedUnexported = unexportedSorted.firstOrNull()
        if (oversizedUnexported != null && oversizedUnexported.childChunkCount > maxDeletedChunks.toLong()) {
            val coverage = ArrayList<PruningCoverageRecord>(1)
            appendPartialChunkCoverage(oversizedUnexported, maxDeletedChunks, PruningReason.EMERGENCY_DISK_FLOOR_UNEXPORTED, coverage)
            return OffloadPrunePlan(
                guardStatus = guardStatus,
                victimAttemptIds = emptyList(),
                expectedDeletedChunks = maxDeletedChunks.toLong(),
                coverageRecords = coverage,
                partialChunkTrim = oversizedUnexported.attemptId to maxDeletedChunks,
            )
        }
    }

    val coverage = ArrayList<PruningCoverageRecord>(4)
    appendGroupCoverage(selectedExported, PruningReason.EMERGENCY_DISK_FLOOR_EXPORTED, coverage)
    appendGroupCoverage(selectedUnexported, PruningReason.EMERGENCY_DISK_FLOOR_UNEXPORTED, coverage)
    val victims = selectedExported + selectedUnexported
    return OffloadPrunePlan(
        guardStatus = guardStatus,
        victimAttemptIds = victims.map { it.attemptId },
        expectedDeletedChunks = victims.sumOf { it.childChunkCount },
        coverageRecords = coverage,
    )
}

/**
 * Deterministic canonical redacted JSON exporter and parser for `goose-offload-ledger-v1`.
 *
 * Guarantees:
 * - Zero raw MACs, serials, advertised names, raw hello windows, or personal sample values.
 * - Fails closed (`IllegalStateException`) if [LinkLedgerRedactor.findPiiLeaks] detects any leak.
 * - Emits `expected_count: "unavailable"` whenever `chunk.expectedCount == null`.
 * - Omits internal `deviceKey` hashes? Keeps only opaque `dev_<16hex>` device keys (never raw MACs/serials).
 */
object HistoryOffloadLedgerExport {
    const val FORMAT_ID = "goose-offload-ledger-v1"
    const val SCHEMA_VERSION = 1

    fun toRedactedJson(
        attempts: List<OffloadAttempt>,
        latches: List<HistoryServedLatchState> = emptyList(),
    ): String {
        val sortedAttempts = attempts
            .map { it.sanitized() }
            .sortedWith(compareBy<OffloadAttempt> { it.startedAtMs }.thenBy { it.id })
        val deviceAliases = (sortedAttempts.map { it.deviceKey } + latches.map { it.deviceKey })
            .distinct().sorted().withIndex().associate { (i, key) -> key to "device-${i + 1}" }
        val linkAliases = sortedAttempts.mapNotNull { it.linkId }.distinct().withIndex()
            .associate { (i, key) -> key to "link-${i + 1}" }
        val sortedLatches = latches
            .sortedWith(compareBy<HistoryServedLatchState> { it.deviceKey }.thenBy { it.firmware })

        val root = JSONObject().apply {
            put("format", FORMAT_ID)
            put("schema_version", SCHEMA_VERSION)
            put("attempt_count", sortedAttempts.size)
            put(
                "history_served_latches",
                JSONArray().apply {
                    for (l in sortedLatches) {
                        put(
                            JSONObject().apply {
                                put("device_key", deviceAliases.getValue(l.deviceKey))
                                put("firmware", shareFirmware(l.firmware) ?: "unknown")
                                put("verdict", l.verdict.wireName)
                                put("since_ms", l.sinceMs ?: JSONObject.NULL)
                                put("qualifying_attempts", l.qualifyingAttempts)
                            },
                        )
                    }
                },
            )
            put(
                "attempts",
                JSONArray().apply {
                    for (a in sortedAttempts) {
                        put(attemptToJson(a, deviceAliases.getValue(a.deviceKey), linkAliases[a.linkId]))
                    }
                },
            )
        }
        val json = root.toString(2)
        val leaks = LinkLedgerRedactor.findPiiLeaks(json)
        check(leaks.isEmpty()) { "HistoryOffloadLedgerExport refused PII leak: $leaks" }
        return json
    }

    private val firmwareVersion = Regex("[0-9]{1,5}(?:\\.[0-9]{1,5}){1,4}")
    private val tokenHex = Regex("[0-9a-f]{16}")
    private val digestHex = Regex("[0-9a-f]{64}")
    private val layoutName = Regex("v[0-9]{1,3}")
    private val triggers = setOf("periodic", "connect", "foreground", "manual", "strap", "auto_continue", "auto-continue", "backfill", "replay")
    private val recordTypes = (0..255).mapTo(mutableSetOf("short"), Framing::typeName)
    // Rows of before the core alone judged a block have the first, and the names of the steps. Since then every impossible time is
    // `unclassified`, and a held block has the core's own word (`HistoryHeldReason`).
    private val causes = setOf("lost_rtc", "far_past", "future", "outside_session_window", "unclassified")
    private val durabilitySteps = setOf("DECODED_ROWS", "REJECTED_ARCHIVE", "RAW_ARCHIVE", "END_CURSOR")
    private val ackDispositions = AckDisposition.entries.mapTo(mutableSetOf()) { it.wireName }
    private val withheldReasons = setOf(
        "invalid-end-token", "decoded-insert-failed", "core-not-banked", "rejected-archive-failed",
        "raw-archive-not-configured", "raw-outbox-fsync-failed", "ledger-append-failed", "cursor-store-failed",
        "raw-archive-content-conflict", "raw-archive-receipt-invalid",
        "frame-threw", "frame-broken", "frame-missed", "frame-lost",
    )
    /** A name of a reason and nothing else: letters alone, with none of a person or a strap. */
    private val heldReason = Regex("[a-z]{2,16}([A-Z][a-z]{1,16}){1,4}")

    private fun shareFirmware(value: String?): String? = value?.takeIf(firmwareVersion::matches)

    private fun attemptToJson(a: OffloadAttempt, deviceAlias: String, linkAlias: String?): JSONObject = JSONObject().apply {
        put("id", a.id)
        put("device_key", deviceAlias)
        put("link_id", linkAlias ?: JSONObject.NULL)
        put("session_seq", a.sessionSeq)
        put("trigger", a.trigger.takeIf { it in triggers } ?: "unknown")
        put("family", a.family.takeIf { it == "whoop4" || it == "whoop5" } ?: "unknown")
        put("firmware", shareFirmware(a.firmware) ?: JSONObject.NULL)
        put("fw_source", a.fwSource.takeIf { it == "hello" || it == "dis" || it == "none" } ?: JSONObject.NULL)
        put("mode", a.mode.wireName)
        put("started_at_ms", a.startedAtMs)
        put("ended_at_ms", a.endedAtMs ?: JSONObject.NULL)
        put("end", a.end?.wireName ?: JSONObject.NULL)
        put("range_before", a.rangeBefore?.let(::shareRange) ?: JSONObject.NULL)
        put("range_after", a.rangeAfter?.let(::shareRange) ?: JSONObject.NULL)
        put("backlog_pages_before", a.backlogPagesBefore ?: JSONObject.NULL)
        put("backlog_pages_after", a.backlogPagesAfter ?: JSONObject.NULL)
        put("est_min_before", a.estMinBefore ?: JSONObject.NULL)
        put("est_min_after", a.estMinAfter ?: JSONObject.NULL)
        put("records_decoded", a.recordsDecoded)
        put("frames", a.frames)
        put("bytes", a.bytes)
        put("chunks", a.chunks)
        put("chunks_folded", a.chunksFolded)
        put("end_repeats", a.endRepeats)
        put("ms_since_last_end", a.msSinceLastEnd ?: JSONObject.NULL)
        put("acks_sent", a.acksSent)
        put("records_per_sec", a.recordsPerSec ?: JSONObject.NULL)
        put("conn_priority", a.connPriority.takeIf { it == "HIGH" || it == "BALANCED" || it == "LOW_POWER" } ?: JSONObject.NULL)
        put("phy", a.phy.takeIf { it == "LE_1M" || it == "LE_2M" || it == "LE_CODED" } ?: JSONObject.NULL)
        put("external_trim_delta_pages", a.externalTrimDeltaPages ?: JSONObject.NULL)
        put("summary", a.summary?.let { OffloadSummary.format(a.mode, a.recordsDecoded, a.acksSent, a.rangeBefore, a.rangeAfter) } ?: JSONObject.NULL)
        put(
            "chunk_rows",
            JSONArray().apply {
                for (c in a.chunkRows) {
                    put(chunkToJson(c))
                }
            },
        )
    }

    private fun shareRange(range: RangeSnapshot): Any {
        if (range.parseMode != DataRangeReply.MODE_STRUCTURED && range.parseMode != DataRangeReply.MODE_HEURISTIC) {
            return JSONObject.NULL
        }
        return range.copy(
            ringFault = range.ringFault?.takeIf { label -> RingFault.entries.any { it.name == label } },
            newestValidity = range.newestValidity?.takeIf { label -> ClockValidity.entries.any { it.name == label } },
        ).toJsonObject()
    }

    private fun chunkToJson(c: OffloadChunkRow): JSONObject = JSONObject().apply {
        put("attempt_id", c.attemptId)
        put("idx", c.idx)
        put("end_token_hex", c.endTokenHex.takeIf(tokenHex::matches).orEmpty())
        put("trim", c.trim)
        put("second_word", c.secondWord)
        put("end_unix", c.endUnix)
        put("frames", c.frames)
        put("bytes", c.bytes)
        put("records_by_type", intMapToJson(c.recordsByType.filterKeys { it in recordTypes }))
        put("records_by_layout", intMapToJson(c.recordsByLayout.filterKeys(layoutName::matches)))
        put("crc_rejected", c.crcRejected)
        put("layout_rejected", c.layoutRejected)
        put("implausible_by_cause", intMapToJson(c.implausibleByCause.filterKeys { it in causes }))
        put("duplicates_in_session", c.duplicatesInSession)
        put("expected_count", c.expectedCount ?: "unavailable")
        put("received_count", c.receivedCount)
        put("first_unix", c.firstUnix ?: JSONObject.NULL)
        put("last_unix", c.lastUnix ?: JSONObject.NULL)
        val digest = c.rawSha256?.takeIf(digestHex::matches)
        put("raw_batch_id", if (c.rawBatchId != null && digest != null) "hist-${c.trim}-${digest.take(8)}" else JSONObject.NULL)
        put("raw_sha256", digest ?: JSONObject.NULL)
        put("withheld_step", c.withheldStep?.takeIf { it in durabilitySteps } ?: JSONObject.NULL)
        put("withheld_reason", c.withheldReason?.takeIf { it in withheldReasons || heldReason.matches(it) } ?: JSONObject.NULL)
        put("ack_disposition", c.ackDisposition?.takeIf { it in ackDispositions } ?: JSONObject.NULL)
    }

    fun intMapToJson(map: Map<String, Int>): JSONObject = JSONObject().apply {
        for ((k, v) in canonicalIntMap(map)) {
            put(k, v)
        }
    }

    fun intMapFromJson(json: String?): Map<String, Int> {
        if (json.isNullOrBlank()) return emptyMap()
        return runCatching {
            val o = JSONObject(json)
            val out = TreeMap<String, Int>()
            val keys = o.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = o.optInt(k, 0)
                if (v > 0) out[k] = v
            }
            out
        }.getOrDefault(emptyMap())
    }
}

/**
 * Pure JVM in-memory [HistoryOffloadLedger] with fault-injection toggles (`failNextAppend`,
 * `failAllAppends`) for deterministic durability barrier tests.
 */
class InMemoryHistoryOffloadLedger(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : HistoryOffloadLedger {
    private val lock = Any()
    private var nextId = 1L
    private val attempts = LinkedHashMap<Long, OffloadAttempt>()
    private val chunksByAttempt = HashMap<Long, ArrayList<OffloadChunkRow>>()
    private val latches = HashMap<String, HistoryServedLatchState>()
    private val receipts = LinkedHashMap<Triple<PruningStore, String, String>, ExportReceipt>()
    private val coverage = ArrayList<PruningCoverageRecord>()
    private val committedOps = LinkedHashMap<String, List<PruningCoverageRecord>>()
    private val autoOpSeq = AtomicLong(0L)

    @Volatile var failNextAppend: Boolean = false
    @Volatile var failAllAppends: Boolean = false

    override fun startAttempt(attempt: OffloadAttempt): Long = synchronized(lock) {
        val id = if (attempt.id > 0L && !attempts.containsKey(attempt.id)) {
            nextId = maxOf(nextId, attempt.id + 1L)
            attempt.id
        } else {
            nextId++
        }
        val stored = attempt.copy(id = id, chunkRows = emptyList()).sanitized()
        attempts[id] = stored
        chunksByAttempt[id] = ArrayList()
        id
    }

    override fun updateRangeBefore(attemptId: Long, rangeBefore: RangeSnapshot) = synchronized(lock) {
        val existing = attempts[attemptId] ?: return
        val valid = rangeBefore.takeIf { it.isValidStructuredRing() }
        attempts[attemptId] = existing.copy(
            rangeBefore = rangeBefore,
            backlogPagesBefore = valid?.backlogPages,
            estMinBefore = valid?.estMin,
        )
    }

    override fun appendChunk(chunk: OffloadChunkRow): Boolean = synchronized(lock) {
        if (failAllAppends) return false
        if (failNextAppend) {
            failNextAppend = false
            return false
        }
        val existing = attempts[chunk.attemptId] ?: return false
        if (existing.end != null) return false
        val list = chunksByAttempt.getOrPut(chunk.attemptId) { ArrayList() }
        val clean = chunk.sanitized()
        val existingIdx = list.indexOfFirst { it.idx == clean.idx }
        if (existingIdx >= 0) {
            // Identical retry is idempotent; conflicting immutable content is rejected without overwriting (L10).
            return list[existingIdx].immutableContentEquals(clean)
        }
        if (clean.idx != existing.chunks + 1) return false
        if (list.size < HistoryOffloadLedger.MAX_CHUNK_ROWS_PER_ATTEMPT) {
            list.add(clean)
            attempts[chunk.attemptId] = existing.copy(
                chunks = existing.chunks + 1,
                frames = existing.frames + clean.frames,
                bytes = existing.bytes + clean.bytes,
            )
        } else {
            val foldOpId = "chunk_fold:${clean.attemptId}:${clean.idx}"
            val foldRecord = PruningCoverageRecord(
                store = PruningStore.HISTORY_OFFLOAD_CHUNK,
                droppedFromMs = existing.startedAtMs,
                droppedToMs = existing.startedAtMs,
                count = 1L,
                reason = PruningReason.CHUNK_DETAIL_FOLD,
                prunedAtMs = maxOf(clockMs(), existing.startedAtMs),
                exportedThroughMs = null,
            )
            attempts[chunk.attemptId] = existing.copy(
                chunks = existing.chunks + 1,
                chunksFolded = existing.chunksFolded + 1,
                frames = existing.frames + clean.frames,
                bytes = existing.bytes + clean.bytes,
            )
            if (foldOpId !in committedOps) {
                coverage.add(foldRecord)
                committedOps[foldOpId] = listOf(foldRecord)
            }
        }
        true
    }

    override fun markChunkWithheld(attemptId: Long, idx: Int, step: String, reason: String) {
        synchronized(lock) {
            val list = chunksByAttempt[attemptId] ?: return
            val pos = list.indexOfFirst { it.idx == idx }
            if (pos >= 0) list[pos] = list[pos].copy(withheldStep = step, withheldReason = reason).sanitized()
        }
    }

    override fun markChunkAck(attemptId: Long, idx: Int, disposition: AckDisposition) = synchronized(lock) {
        val list = chunksByAttempt[attemptId] ?: return
        val pos = list.indexOfFirst { it.idx == idx }
        if (pos >= 0) {
            val prev = list[pos]
            list[pos] = prev.copy(ackDisposition = disposition.wireName)
            if (disposition == AckDisposition.SENT && prev.ackDisposition != AckDisposition.SENT.wireName) {
                attempts[attemptId]?.let { a ->
                    attempts[attemptId] = a.copy(acksSent = a.acksSent + 1)
                }
            }
        }
    }

    override fun finishAttempt(attemptId: Long, finish: OffloadAttemptFinish) = synchronized(lock) {
        val existing = attempts[attemptId] ?: return
        attempts[attemptId] = existing.copy(
            endedAtMs = finish.endedAtMs,
            end = finish.end,
            rangeAfter = finish.rangeAfter,
            backlogPagesAfter = finish.backlogPagesAfter,
            estMinAfter = finish.estMinAfter,
            recordsDecoded = finish.recordsDecoded,
            frames = maxOf(existing.frames, finish.frames),
            bytes = maxOf(existing.bytes, finish.bytes),
            chunks = maxOf(existing.chunks, finish.chunks),
            endRepeats = finish.endRepeats,
            msSinceLastEnd = finish.msSinceLastEnd,
            acksSent = finish.acksSent,
            recordsPerSec = finish.recordsPerSec,
            connPriority = finish.connPriority,
            phy = finish.phy,
            externalTrimDeltaPages = finish.externalTrimDeltaPages,
            summary = finish.summary,
        ).sanitized()
    }

    override fun upsertHistoryServedLatch(state: HistoryServedLatchState) = synchronized(lock) {
        latches[state.deviceKey] = state
    }

    override fun closeOrphans(nowMs: Long): Int = synchronized(lock) {
        var closed = 0
        for ((id, a) in attempts.entries.toList()) {
            if (a.end == null || a.endedAtMs == null) {
                attempts[id] = a.copy(
                    endedAtMs = a.endedAtMs ?: nowMs,
                    end = OffloadEnd.ORPHANED,
                )
                closed++
            }
        }
        closed
    }

    override fun recordExportReceipts(receipts: List<ExportReceipt>): Int = synchronized(lock) {
        var count = 0
        for (r in receipts) {
            if (r.store !in supportedStores) {
                throw StorageLifecycleException("receipt_store_not_owned_by_sidecar")
            }
            this.receipts.putIfAbsent(Triple(r.store, r.rowKey, r.contentSha256), r)
            count++
        }
        count
    }

    override fun exportReceipts(): List<ExportReceipt> = synchronized(lock) {
        receipts.values.sortedWith(compareBy<ExportReceipt> { it.store.wireName }.thenBy { it.rowKey }.thenBy { it.contentSha256 })
    }

    override fun pruningCoverage(): List<PruningCoverageRecord> = synchronized(lock) {
        coverage.toList()
    }

    override fun archivalGuardStatus(
        nowMs: Long,
        maxAttempts: Int,
        maxAgeMs: Long,
        pressure: StoragePressureSnapshot,
    ): ArchivalGuardStatus = synchronized(lock) {
        buildOffloadPrunePlan(
            rows = candidateRowsLocked(),
            nowMs = nowMs,
            maxAttempts = maxAttempts,
            maxAgeMs = maxAgeMs,
            pressure = pressure,
            maxBatchVictims = StorageLifecycleConstants.DEFAULT_BOUNDED_PRUNE_LIMIT,
            maxDeletedChunks = StorageLifecycleConstants.DEFAULT_BOUNDED_CHUNK_PRUNE_LIMIT,
        ).guardStatus
    }

    override fun prune(nowMs: Long, maxAttempts: Int, maxAgeMs: Long): Int {
        val opId = "offload_prune:${nowMs}:${autoOpSeq.incrementAndGet()}"
        val pressure = StoragePressureSnapshot(
            freeDiskBytes = StorageLifecycleConstants.DISK_FLOOR_BYTES,
            rawAllocatedBytes = 0L,
        )
        return when (
            val result = pruneWithLifecycle(
                nowMs = nowMs,
                maxAttempts = maxAttempts,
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
        maxAttempts: Int,
        maxAgeMs: Long,
        pressure: StoragePressureSnapshot,
        operationId: String,
        maxBatchVictims: Int,
        maxDeletedChunks: Int,
    ): LifecyclePruneResult = synchronized(lock) {
        if (operationId.isBlank()) {
            return@synchronized LifecyclePruneResult.StorageFailure(
                store = PruningStore.HISTORY_OFFLOAD_ATTEMPT,
                operationId = operationId,
                category = "blank_operation_id",
            )
        }
        val existing = committedOps[operationId]
        if (existing != null) {
            val guard = buildOffloadPrunePlan(
                rows = candidateRowsLocked(),
                nowMs = nowMs,
                maxAttempts = maxAttempts,
                maxAgeMs = maxAgeMs,
                pressure = pressure,
                maxBatchVictims = maxBatchVictims,
                maxDeletedChunks = maxDeletedChunks,
            ).guardStatus
            val attemptCount = existing.filter { it.store == PruningStore.HISTORY_OFFLOAD_ATTEMPT }.sumOf { it.count }
            val chunkCount = existing.filter { it.store == PruningStore.HISTORY_OFFLOAD_CHUNK }.sumOf { it.count }
            return@synchronized LifecyclePruneResult.Committed(
                PruneOutcome(
                    store = PruningStore.HISTORY_OFFLOAD_ATTEMPT,
                    operationId = operationId,
                    deletedCount = attemptCount,
                    childDeletedCount = chunkCount,
                    coverageRecords = existing,
                    guardStatus = guard,
                    alreadyCommitted = true,
                ),
            )
        }

        val plan = buildOffloadPrunePlan(
            rows = candidateRowsLocked(),
            nowMs = nowMs,
            maxAttempts = maxAttempts,
            maxAgeMs = maxAgeMs,
            pressure = pressure,
            maxBatchVictims = maxBatchVictims,
            maxDeletedChunks = maxDeletedChunks,
        )
        if (plan.victimAttemptIds.isEmpty() && plan.partialChunkTrim == null) {
            return@synchronized if (plan.guardStatus is ArchivalGuardStatus.ArchivalRecommended) {
                LifecyclePruneResult.Blocked(
                    store = PruningStore.HISTORY_OFFLOAD_ATTEMPT,
                    operationId = operationId,
                    guardStatus = plan.guardStatus,
                )
            } else {
                LifecyclePruneResult.Committed(
                    PruneOutcome(
                        store = PruningStore.HISTORY_OFFLOAD_ATTEMPT,
                        operationId = operationId,
                        deletedCount = 0L,
                        childDeletedCount = 0L,
                        coverageRecords = emptyList(),
                        guardStatus = plan.guardStatus,
                    ),
                )
            }
        }

        var deletedAttempts = 0L
        var deletedChunks = 0L
        for (id in plan.victimAttemptIds) {
            if (attempts.remove(id) != null) {
                deletedAttempts++
                deletedChunks += chunksByAttempt.remove(id)?.size?.toLong() ?: 0L
            }
        }
        plan.partialChunkTrim?.let { (attemptId, trimCount) ->
            val list = chunksByAttempt[attemptId]
            if (list != null && trimCount > 0) {
                val sorted = list.sortedBy { it.idx }
                val toRemove = minOf(trimCount, sorted.size)
                val remaining = sorted.drop(toRemove)
                list.clear()
                list.addAll(remaining)
                deletedChunks += toRemove.toLong()
            }
        }
        coverage.addAll(plan.coverageRecords)
        committedOps[operationId] = plan.coverageRecords
        LifecyclePruneResult.Committed(
            PruneOutcome(
                store = PruningStore.HISTORY_OFFLOAD_ATTEMPT,
                operationId = operationId,
                deletedCount = deletedAttempts,
                childDeletedCount = deletedChunks,
                coverageRecords = plan.coverageRecords,
                guardStatus = plan.guardStatus,
            ),
        )
    }

    private fun candidateRowsLocked(): List<OffloadCandidateAttempt> = attempts.values.map { a ->
        val chunks = chunksByAttempt[a.id].orEmpty()
        val attemptReceipt = if (a.end != null) {
            receipts[
                Triple(
                    PruningStore.HISTORY_OFFLOAD_ATTEMPT,
                    ExportSnapshotDescriptor.offloadAttemptRowKey(a.id),
                    a.contentDigestSha256(),
                ),
            ]?.exportedThroughMs
        } else {
            null
        }
        var allChunksExported = true
        var maxChunkReceipt: Long? = null
        if (a.end != null) {
            for (c in chunks) {
                val cr = receipts[
                    Triple(
                        PruningStore.HISTORY_OFFLOAD_CHUNK,
                        ExportSnapshotDescriptor.offloadChunkRowKey(a.id, c.idx),
                        c.contentDigestSha256(),
                    ),
                ]?.exportedThroughMs
                if (cr == null) {
                    allChunksExported = false
                    break
                }
                if (maxChunkReceipt == null || cr > maxChunkReceipt) maxChunkReceipt = cr
            }
        } else {
            allChunksExported = false
        }
        OffloadCandidateAttempt(
            attemptId = a.id,
            startedAtMs = a.startedAtMs,
            isClosed = a.end != null,
            childChunkCount = chunks.size.toLong(),
            attemptReceiptThroughMs = attemptReceipt,
            chunkMaxReceiptThroughMs = maxChunkReceipt,
            allChunksExported = allChunksExported,
        )
    }

    override fun runMaintenance(): DbMaintenanceResult = DbMaintenanceResult(
        dbName = "in_memory_history_offload",
        quickCheckOk = true,
        quickCheckMessage = "ok",
        walCheckpointed = true,
        optimized = true,
        sizeBytes = 0L,
    )

    override fun latestAttemptForDevice(deviceKey: String): OffloadAttempt? = synchronized(lock) {
        attempts.values
            .filter { it.deviceKey == deviceKey }
            .maxWithOrNull(compareBy<OffloadAttempt> { it.startedAtMs }.thenBy { it.id })
            ?.let { it.copy(chunkRows = chunksByAttempt[it.id].orEmpty().sortedBy { c -> c.idx }) }
    }

    override fun latestAttempt(): OffloadAttempt? = synchronized(lock) {
        attempts.values
            .maxWithOrNull(compareBy<OffloadAttempt> { it.startedAtMs }.thenBy { it.id })
            ?.let { it.copy(chunkRows = chunksByAttempt[it.id].orEmpty().sortedBy { c -> c.idx }) }
    }

    override fun recentAttempts(limit: Int, deviceKey: String?): List<OffloadAttempt> = synchronized(lock) {
        if (limit <= 0) return emptyList()
        attempts.values
            .asSequence()
            .filter { deviceKey == null || it.deviceKey == deviceKey }
            .sortedWith(compareByDescending<OffloadAttempt> { it.startedAtMs }.thenByDescending { it.id })
            .take(limit)
            .toList()
    }

    override fun attemptWithChunks(attemptId: Long): OffloadAttempt? = synchronized(lock) {
        val a = attempts[attemptId] ?: return null
        a.copy(chunkRows = chunksByAttempt[attemptId].orEmpty().sortedBy { it.idx })
    }

    override fun historyServedLatch(deviceKey: String): HistoryServedLatchState? = synchronized(lock) {
        latches[deviceKey]
    }

    override fun allLatches(): List<HistoryServedLatchState> = synchronized(lock) {
        latches.values.sortedWith(compareBy<HistoryServedLatchState> { it.deviceKey }.thenBy { it.firmware })
    }
}

private fun canonicalIntMap(raw: Map<String, Int>): Map<String, Int> {
    val sorted = TreeMap<String, Int>()
    for ((k, v) in raw) {
        if (v > 0) sorted[LinkLedgerRedactor.redact(k)] = v
    }
    return sorted
}

private fun JSONObject.optNullableInt(key: String): Int? =
    (opt(key) as? Number)?.toLong()?.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }?.toInt()

private fun JSONObject.optNullableLong(key: String): Long? = (opt(key) as? Number)?.toLong()

private fun JSONObject.optNullableString(key: String): String? = opt(key) as? String
