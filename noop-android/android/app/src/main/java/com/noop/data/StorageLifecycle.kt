package com.noop.data

import com.noop.ble.ledger.LinkLedgerRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * Shared binary constants and checked time conversion for bounded raw-storage lifecycle (W6.3, #65).
 */
object StorageLifecycleConstants {
    /** Binary 200 MiB free-disk floor (209,715,200 bytes). Equality is NOT below floor. */
    const val DISK_FLOOR_BYTES: Long = 200L * 1024L * 1024L

    /** Binary 256 MiB raw storage hard cap (268,435,456 bytes). Equality is NOT over cap. */
    const val HARD_RAW_CAP_BYTES: Long = 256L * 1024L * 1024L

    /** Maximum parent victims per single BEGIN IMMEDIATE prune chunk. */
    const val DEFAULT_BOUNDED_PRUNE_LIMIT: Int = 500

    /** Maximum child chunk rows deleted per single BEGIN IMMEDIATE offload prune chunk. */
    const val DEFAULT_BOUNDED_CHUNK_PRUNE_LIMIT: Int = 5_000

    /** Maximum SQLite freelist pages reclaimed in one bounded incremental_vacuum pass. */
    const val DEFAULT_RECLAIM_MAX_PAGES: Int = 4_096

    /** Checked UTC Unix seconds -> milliseconds conversion; rejects negative or overflow values. */
    fun secondsToMillisChecked(seconds: Long): Long {
        if (seconds < 0L || seconds > Long.MAX_VALUE / 1_000L) {
            throw StorageLifecycleException("invalid_timestamp_seconds")
        }
        return seconds * 1_000L
    }

    /** Checked non-negative Long addition for aggregate counts; rejects overflow. */
    fun addCountChecked(a: Long, b: Long): Long {
        if (a < 0L || b < 0L || a > Long.MAX_VALUE - b) {
            throw StorageLifecycleException("count_overflow")
        }
        return a + b
    }

    /** Canonical lowercase 64-hex SHA-256 of UTF-8 text. */
    fun sha256HexUtf8(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val hex = "0123456789abcdef"
        val chars = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }

    fun isLowercaseSha256Hex(value: String): Boolean =
        value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }
}

/**
 * Typed fail-closed lifecycle exception whose message is always a safe category token (never PII,
 * file paths, device names, MACs, serials, or raw frames).
 */
class StorageLifecycleException(
    val category: String,
    cause: Throwable? = null,
) : IllegalStateException("Storage lifecycle error: $category", cause)

/**
 * Closed set of Kotlin-owned storage domains covered by durable pruning coverage and export receipts.
 */
enum class PruningStore(val wireName: String) {
    RAW_OUTBOX("raw_outbox"),
    LINK_LEDGER("link_ledger"),
    HISTORY_OFFLOAD_ATTEMPT("history_offload_attempt"),
    HISTORY_OFFLOAD_CHUNK("history_offload_chunk"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy { it.wireName }

        fun fromWireName(wire: String): PruningStore =
            BY_WIRE[wire] ?: throw StorageLifecycleException("unknown_pruning_store")
    }
}

typealias LifecycleStore = PruningStore

/**
 * Closed set of allowlisted pruning/folding reasons. No free-text overrides exist.
 */
enum class PruningReason(
    val wireName: String,
    val isUnexportedReason: Boolean,
) {
    RETENTION_AGE("retention_age", isUnexportedReason = false),
    RETENTION_ROW_CAP("retention_row_cap", isUnexportedReason = false),
    RETENTION_BYTE_CAP_EXPORTED("retention_byte_cap_exported", isUnexportedReason = false),
    RETENTION_DECODED_AGE("retention_decoded_age", isUnexportedReason = true),
    EMERGENCY_DISK_FLOOR_EXPORTED("emergency_disk_floor_exported", isUnexportedReason = false),
    EMERGENCY_DISK_FLOOR_UNEXPORTED("emergency_disk_floor_unexported", isUnexportedReason = true),
    CHUNK_DETAIL_FOLD("chunk_detail_fold", isUnexportedReason = true),
    RESTORE_REPLACE_EXPORTED("restore_replace_exported", isUnexportedReason = false),
    ;

    fun isCompatibleWith(store: PruningStore): Boolean = when (this) {
        CHUNK_DETAIL_FOLD -> store == PruningStore.HISTORY_OFFLOAD_CHUNK
        RETENTION_BYTE_CAP_EXPORTED,
        RETENTION_DECODED_AGE,
        -> store == PruningStore.RAW_OUTBOX
        RESTORE_REPLACE_EXPORTED -> store == PruningStore.LINK_LEDGER
        RETENTION_ROW_CAP -> store != PruningStore.RAW_OUTBOX
        RETENTION_AGE,
        EMERGENCY_DISK_FLOOR_EXPORTED,
        EMERGENCY_DISK_FLOOR_UNEXPORTED,
        -> true
    }

    companion object {
        private val BY_WIRE = entries.associateBy { it.wireName }

        fun fromWireName(wire: String): PruningReason =
            BY_WIRE[wire] ?: throw StorageLifecycleException("unknown_pruning_reason")
    }
}

/**
 * Closed 7-field pruning coverage record persisted append-only inside each owning sidecar DB and
 * projected into `AcquisitionExport` manifest v2.
 *
 * Strictly zero internal IDs, free text, MACs, serials, device names, keys, or raw frames.
 */
data class PruningCoverageRecord(
    val store: PruningStore,
    val droppedFromMs: Long,
    val droppedToMs: Long,
    val count: Long,
    val reason: PruningReason,
    val prunedAtMs: Long,
    val exportedThroughMs: Long?,
) {
    init {
        if (droppedFromMs < 0L) throw StorageLifecycleException("invalid_dropped_from")
        if (droppedToMs < droppedFromMs) throw StorageLifecycleException("invalid_dropped_range")
        if (count <= 0L) throw StorageLifecycleException("invalid_coverage_count")
        if (prunedAtMs < 0L) throw StorageLifecycleException("invalid_pruned_at")
        if (!reason.isCompatibleWith(store)) {
            throw StorageLifecycleException("incompatible_store_reason")
        }
        if (reason.isUnexportedReason) {
            if (exportedThroughMs != null) {
                throw StorageLifecycleException("unexported_reason_must_have_null_export_time")
            }
        } else {
            if (exportedThroughMs == null || exportedThroughMs < droppedToMs) {
                throw StorageLifecycleException("exported_reason_requires_valid_export_time")
            }
        }
    }

    /** Exact 7-key canonical JSON projection matching the manifest v2 schema. */
    fun toCanonicalMap(): Map<String, Any?> = linkedMapOf(
        "count" to count,
        "dropped_from" to droppedFromMs,
        "dropped_to" to droppedToMs,
        "exported_through_ms" to exportedThroughMs,
        "pruned_at_ms" to prunedAtMs,
        "reason" to reason.wireName,
        "store" to store.wireName,
    )

    companion object {
        val ALLOWED_JSON_KEYS: Set<String> = setOf(
            "store",
            "dropped_from",
            "dropped_to",
            "count",
            "reason",
            "pruned_at_ms",
            "exported_through_ms",
        )

        /**
         * Canonical deterministic ordering across sidecars (null `exported_through_ms` ordered first).
         * Does NOT deduplicate distinct records that happen to share identical 7-field shapes.
         */
        val CANONICAL_COMPARATOR: Comparator<PruningCoverageRecord> =
            compareBy<PruningCoverageRecord> { it.store.wireName }
                .thenBy { it.droppedFromMs }
                .thenBy { it.droppedToMs }
                .thenBy { it.prunedAtMs }
                .thenBy { it.reason.wireName }
                .thenBy { it.count }
                .thenBy(nullsFirst(naturalOrder())) { it.exportedThroughMs }
    }
}

/**
 * Measured disk and raw-store allocation input sampled BEFORE destructive maintenance work.
 *
 * Separates live non-freelist allocated bytes ([rawAllocatedBytes]) from reclaimable SQLite
 * freelist pages ([rawReclaimableFreelistBytes]) and total physical DB+WAL+SHM file size
 * ([rawPhysicalFileBytes]) so an unshrinkable high-water file size never drives repeated
 * unexported deletion loops.
 */
data class StoragePressureSnapshot(
    val freeDiskBytes: Long,
    val rawAllocatedBytes: Long,
    val floorBytes: Long = StorageLifecycleConstants.DISK_FLOOR_BYTES,
    val hardRawCapBytes: Long = StorageLifecycleConstants.HARD_RAW_CAP_BYTES,
    val storageExhaustedObserved: Boolean = false,
    val rawPhysicalFileBytes: Long = rawAllocatedBytes,
    val rawReclaimableFreelistBytes: Long = 0L,
    val rawPhysicalUnshrinkable: Boolean = false,
) {
    init {
        if (freeDiskBytes < 0L) throw StorageLifecycleException("negative_free_disk_bytes")
        if (rawAllocatedBytes < 0L) throw StorageLifecycleException("negative_raw_allocated_bytes")
        if (floorBytes < 0L) throw StorageLifecycleException("negative_floor_bytes")
        if (hardRawCapBytes < 0L) throw StorageLifecycleException("negative_hard_cap_bytes")
        if (rawPhysicalFileBytes < 0L) throw StorageLifecycleException("negative_raw_physical_bytes")
        if (rawReclaimableFreelistBytes < 0L) throw StorageLifecycleException("negative_raw_freelist_bytes")
    }

    /** Free space strictly below floor; exact equality is NOT below floor. */
    val isBelowDiskFloor: Boolean get() = freeDiskBytes < floorBytes

    /** Live non-freelist raw allocation strictly above cap; exact equality is NOT over cap. */
    val isOverRawCap: Boolean get() = rawAllocatedBytes > hardRawCapBytes

    /** Total physical raw DB+WAL+SHM file size strictly above cap. */
    val isPhysicalFileOverRawCap: Boolean get() = rawPhysicalFileBytes > hardRawCapBytes

    /**
     * Live raw allocation is already within cap, yet the physical file on disk remains above cap
     * after reclamation (e.g. unshrinkable legacy freelist). Must surface cleanly and block
     * admission rather than repeatedly deleting new unexported captures.
     */
    val isUnshrinkablePhysicalOverCap: Boolean get() = !isOverRawCap && isPhysicalFileOverRawCap

    /**
     * Free disk is below floor and the raw SQLite file could not be physically shrunk by
     * reclamation (e.g. legacy `auto_vacuum = NONE` where full `VACUUM` is disabled below floor).
     * Must block admission and preserve remaining unexported captures across subsequent passes.
     */
    val isUnshrinkableLowDisk: Boolean get() = isBelowDiskFloor && rawPhysicalUnshrinkable

    /** True whenever physical file reclamation cannot reduce raw storage footprint on disk. */
    val isUnshrinkableAllocation: Boolean get() = isUnshrinkablePhysicalOverCap || isUnshrinkableLowDisk

    /** Hard pressure for raw store (floor breach, live raw cap breach, or observed exhaustion). */
    val isRawHardPressure: Boolean get() = isBelowDiskFloor || isOverRawCap || storageExhaustedObserved

    /** Hard pressure for diagnostic ledgers (floor breach or observed exhaustion; raw cap alone is not). */
    val isDiskHardPressure: Boolean get() = isBelowDiskFloor || storageExhaustedObserved
}

/**
 * Read-only archival guard query status returned before/during maintenance.
 */
sealed interface ArchivalGuardStatus {
    val archivalRequired: Boolean get() = this !is Clean

    val wireLevel: String
        get() = when (this) {
            Clean -> "clean"
            is ArchivalRecommended -> "archival_recommended"
            is HardCapWarning -> "hard_cap_warning"
        }

    data object Clean : ArchivalGuardStatus

    data class ArchivalRecommended(
        val unexportedRows: Long,
        val oldestTs: Long,
        val bytes: Long,
    ) : ArchivalGuardStatus {
        init {
            if (unexportedRows <= 0L) throw StorageLifecycleException("invalid_unexported_rows")
            if (oldestTs < 0L) throw StorageLifecycleException("invalid_oldest_ts")
            if (bytes < 0L) throw StorageLifecycleException("invalid_guard_bytes")
        }
    }

    data class HardCapWarning(
        val unexportedRows: Long,
        val oldestTs: Long?,
        val bytes: Long,
        val freeDiskBytes: Long,
        val hardRawCapBytes: Long,
    ) : ArchivalGuardStatus {
        init {
            if (unexportedRows < 0L) throw StorageLifecycleException("invalid_unexported_rows")
            if (oldestTs != null && oldestTs < 0L) throw StorageLifecycleException("invalid_oldest_ts")
            if (bytes < 0L) throw StorageLifecycleException("invalid_guard_bytes")
            if (freeDiskBytes < 0L) throw StorageLifecycleException("negative_free_disk_bytes")
            if (hardRawCapBytes < 0L) throw StorageLifecycleException("negative_hard_cap_bytes")
        }
    }
}

/**
 * Exact durable membership receipt proving one specific row revision was serialized and delivered
 * to a completed export destination. Stored in each sidecar's `export_watermark` table.
 */
data class ExportReceipt(
    val store: PruningStore,
    val rowKey: String,
    val contentSha256: String,
    val exportedThroughMs: Long,
    val exportedAtMs: Long,
    val exportId: String,
) {
    init {
        if (rowKey.isBlank()) throw StorageLifecycleException("blank_receipt_row_key")
        if (!StorageLifecycleConstants.isLowercaseSha256Hex(contentSha256)) {
            throw StorageLifecycleException("invalid_receipt_sha256")
        }
        if (exportedThroughMs < 0L) throw StorageLifecycleException("invalid_exported_through_ms")
        if (exportedAtMs < 0L) throw StorageLifecycleException("invalid_exported_at_ms")
        if (exportId.isBlank()) throw StorageLifecycleException("blank_export_id")
    }
}

/**
 * Immutable membership descriptor captured alongside archive building BEFORE SAF delivery.
 * Building this descriptor writes ZERO receipts to any database.
 */
data class ExportSnapshotDescriptor(
    val exportId: String,
    val exportedAtMs: Long,
    val formatId: String,
    val includesRawFrames: Boolean,
    val receiptsByStore: Map<PruningStore, List<ExportReceipt>>,
) {
    init {
        if (exportId.isBlank()) throw StorageLifecycleException("blank_export_id")
        if (exportedAtMs < 0L) throw StorageLifecycleException("invalid_exported_at_ms")
        if (formatId.isBlank()) throw StorageLifecycleException("blank_format_id")
        if (!includesRawFrames && receiptsByStore[PruningStore.RAW_OUTBOX].orEmpty().isNotEmpty()) {
            throw StorageLifecycleException("raw_receipts_forbidden_without_raw_archive")
        }
        for ((store, list) in receiptsByStore) {
            for (r in list) {
                if (r.store != store) throw StorageLifecycleException("mismatched_receipt_store")
            }
        }
    }

    fun receiptsFor(store: PruningStore): List<ExportReceipt> = receiptsByStore[store].orEmpty()

    companion object {
        fun offloadAttemptRowKey(attemptId: Long): String = "attempt:$attemptId"
        fun offloadChunkRowKey(attemptId: Long, idx: Int): String = "chunk:$attemptId:$idx"
    }
}

/**
 * Per-sidecar writer seam that durably records verified export receipts in its own database.
 */
interface ExportReceiptSink {
    val supportedStores: Set<PruningStore>
    fun recordExportReceipts(receipts: List<ExportReceipt>): Int
}

/**
 * Opened publication target for one SAF or local export destination.
 *
 * Lifecycle strictly enforced by [ExportPublicationSeam.publish]:
 * `write -> outputStream.flush() -> commitDurable() -> close() -> cancellation check -> linearization -> receipts`.
 */
interface ExportPublicationTarget : AutoCloseable {
    val outputStream: OutputStream

    /**
     * Mandatory durable commit barrier (e.g., `FileDescriptor.sync()`).
     * Must propagate any flush or sync failure so [ExportPublicationSeam] linearizes ONLY
     * strictly after durable commit and close succeed.
     */
    fun commitDurable()
}

/**
 * Controllable destination seam matching the production SAF publication lifecycle:
 * open -> write -> flush -> commitDurable -> close -> cancellation check -> published decision -> receipt commits.
 */
interface ExportPublicationDestination {
    /** Returns null when the user cancelled the document picker. */
    fun openTarget(): ExportPublicationTarget?

    /** Best-effort cleanup of an unpublished/partial destination document. */
    fun deletePartialOnFailure()
}

/**
 * Real file-backed [ExportPublicationDestination] performing `flush()` + `FileDescriptor.sync()`
 * in [ExportPublicationTarget.commitDurable] before closing.
 */
class FileExportPublicationDestination(
    private val file: File,
    private val onBeforeCommitDurable: (() -> Unit)? = null,
    private val onAfterCommitDurable: (() -> Unit)? = null,
    private val onBeforeClose: (() -> Unit)? = null,
) : ExportPublicationDestination {
    override fun openTarget(): ExportPublicationTarget {
        file.parentFile?.mkdirs()
        val fos = FileOutputStream(file)
        return object : ExportPublicationTarget {
            override val outputStream: OutputStream = fos

            override fun commitDurable() {
                onBeforeCommitDurable?.invoke()
                fos.flush()
                fos.fd.sync()
                onAfterCommitDurable?.invoke()
            }

            override fun close() {
                onBeforeClose?.invoke()
                fos.close()
            }
        }
    }

    override fun deletePartialOnFailure() {
        runCatching { file.delete() }
    }
}

sealed interface ExportPublicationResult<out T> {
    data class Published<T>(
        val artifactResult: T,
        val descriptor: ExportSnapshotDescriptor,
        val committedReceiptsByStore: Map<PruningStore, Int>,
    ) : ExportPublicationResult<T>

    /**
     * SAF delivery succeeded and closed cleanly, so the artifact is retained, but one or more
     * local sidecar receipt commits failed. Failed sidecars remain conservatively unexported.
     */
    data class PublishedWithIncompleteReceipts<T>(
        val artifactResult: T,
        val descriptor: ExportSnapshotDescriptor,
        val committedReceiptsByStore: Map<PruningStore, Int>,
        val failedStores: Set<PruningStore>,
    ) : ExportPublicationResult<T>

    data object PickerCancelled : ExportPublicationResult<Nothing>

    data class Failed(
        val category: String,
        val partialCleanupAttempted: Boolean,
    ) : ExportPublicationResult<Nothing>
}

/**
 * Authoritative publication boundary separating temp archive staging from SAF delivery and
 * post-delivery durable receipt commits (Codex §4.4, L06, L07).
 *
 * Guarantees:
 * - Zero receipts written during archive staging or temp-file close.
 * - Zero receipts written on picker cancellation, open failure, partial write, flush failure,
 *   durable-sync (`commitDurable`) failure, close failure, or coroutine cancellation observed
 *   BEFORE the publication linearization point.
 * - Cancellation observed AFTER the linearization point (destination flushed + durably synced +
 *   closed + pre-decision check passed) never deletes the completed artifact or mislabels it as
 *   an incomplete SAF write.
 * - Failed receipt commit on one sidecar retains the completed artifact and keeps only failed
 *   sidecars unexported.
 */
object ExportPublicationSeam {
    suspend fun <T> publish(
        tempFile: File,
        stageArchive: suspend (OutputStream) -> Pair<T, ExportSnapshotDescriptor>,
        destination: ExportPublicationDestination,
        receiptSinks: List<ExportReceiptSink>,
        afterLinearizationHook: (() -> Unit)? = null,
    ): ExportPublicationResult<T> {
        var published = false
        var openedDestination = false
        var cleanupAttempted = false
        try {
            // 1. Stage immutable archive + snapshot descriptor into private temp file.
            // Zero receipts are written in this stage.
            val (artifactResult, descriptor) = tempFile.outputStream().buffered().use { tmpOut ->
                stageArchive(tmpOut)
            }
            currentCoroutineContext().ensureActive()

            // 2. Acquire SAF/local destination target. Picker null -> zero receipts, clean cancel.
            val target = destination.openTarget()
                ?: return ExportPublicationResult.PickerCancelled
            openedDestination = true

            // 3. Cancellation-aware copy -> explicit flush -> mandatory commitDurable() -> explicit close().
            var primaryError: Throwable? = null
            try {
                val destOut = target.outputStream
                tempFile.inputStream().use { input ->
                    val buf = ByteArray(8192)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        destOut.write(buf, 0, n)
                    }
                }
                destOut.flush()
                currentCoroutineContext().ensureActive()
                target.commitDurable()
            } catch (t: Throwable) {
                primaryError = t
                throw t
            } finally {
                try {
                    target.close()
                } catch (closeErr: Throwable) {
                    if (primaryError != null) {
                        primaryError.addSuppressed(closeErr)
                    } else {
                        throw closeErr
                    }
                }
            }

            // 4. Explicit pre-decision cancellation check (linearization boundary).
            currentCoroutineContext().ensureActive()

            // === LINEARIZATION POINT: destination flushed, durably synced, and closed cleanly ===
            published = true
            afterLinearizationHook?.invoke()

            // 5. Commit receipts independently per sidecar. Never delete the delivered artifact if
            // local receipt bookkeeping fails or cancellation arrives after publication.
            val committed = LinkedHashMap<PruningStore, Int>()
            val failedStores = LinkedHashSet<PruningStore>()
            for (sink in receiptSinks) {
                val relevant = sink.supportedStores
                    .flatMap { store -> descriptor.receiptsFor(store) }
                if (relevant.isEmpty()) continue
                try {
                    val count = sink.recordExportReceipts(relevant)
                    for (store in sink.supportedStores) {
                        val storeCount = relevant.count { it.store == store }
                        if (storeCount > 0) {
                            committed[store] = (committed[store] ?: 0) + minOf(count, storeCount)
                        }
                    }
                } catch (_: Exception) {
                    for (store in sink.supportedStores) {
                        if (relevant.any { it.store == store }) failedStores.add(store)
                    }
                }
            }

            return if (failedStores.isEmpty()) {
                ExportPublicationResult.Published(
                    artifactResult = artifactResult,
                    descriptor = descriptor,
                    committedReceiptsByStore = committed,
                )
            } else {
                ExportPublicationResult.PublishedWithIncompleteReceipts(
                    artifactResult = artifactResult,
                    descriptor = descriptor,
                    committedReceiptsByStore = committed,
                    failedStores = failedStores,
                )
            }
        } catch (cancelled: CancellationException) {
            if (!published && openedDestination) {
                runCatching { destination.deletePartialOnFailure() }
            }
            throw cancelled
        } catch (e: StorageLifecycleException) {
            if (!published && openedDestination) {
                cleanupAttempted = true
                runCatching { destination.deletePartialOnFailure() }
            }
            return ExportPublicationResult.Failed(
                category = e.category,
                partialCleanupAttempted = cleanupAttempted,
            )
        } catch (_: Exception) {
            if (!published && openedDestination) {
                cleanupAttempted = true
                runCatching { destination.deletePartialOnFailure() }
            }
            return ExportPublicationResult.Failed(
                category = "export_delivery_failed",
                partialCleanupAttempted = cleanupAttempted,
            )
        } finally {
            runCatching { tempFile.delete() }
        }
    }
}

/**
 * Committed outcome of one atomic sidecar prune operation.
 */
data class PruneOutcome(
    val store: PruningStore,
    val operationId: String,
    val deletedCount: Long,
    val childDeletedCount: Long = 0L,
    val coverageRecords: List<PruningCoverageRecord>,
    val guardStatus: ArchivalGuardStatus,
    val alreadyCommitted: Boolean = false,
)

/**
 * Typed prune result distinguishing committed prune, soft-blocked retention, and storage failure.
 */
sealed interface LifecyclePruneResult {
    data class Committed(val outcome: PruneOutcome) : LifecyclePruneResult

    data class Blocked(
        val store: PruningStore,
        val operationId: String,
        val guardStatus: ArchivalGuardStatus,
    ) : LifecyclePruneResult

    data class StorageFailure(
        val store: PruningStore,
        val operationId: String,
        val category: String,
        /** Non-null ONLY when DELETE+coverage committed before a post-commit checkpoint failed. */
        val committedOutcome: PruneOutcome? = null,
    ) : LifecyclePruneResult
}

/**
 * Deterministic transaction-bound fault injection points for real SQLite rollback & idempotency
 * falsifiers (L02, L05).
 */
enum class PruneFaultPoint {
    AFTER_DELETE_BEFORE_COVERAGE_INSERT,
    AFTER_COVERAGE_INSERT_BEFORE_DELETE,
    AFTER_BOTH_BEFORE_COMMIT,
    AFTER_COMMIT_BEFORE_RESULT,
    POST_COMMIT_CHECKPOINT,
}

fun interface PruneFaultHook {
    fun maybeFail(point: PruneFaultPoint)
}

/**
 * Pure-Kotlin strict RFC 8259 coverage JSON preflight validator and leak firewall (Codex §6.2, L08).
 *
 * Rejects before ZIP byte 0:
 * - Any raw-text or decoded-string PII leak detected by [LinkLedgerRedactor.findPiiLeaks]
 * - Any extra or missing JSON key outside the exact 7 allowlisted keys
 * - Duplicate JSON object keys
 * - Non-integer / floating / non-finite / negative numbers
 * - Unknown store or reason enum values (including arbitrary device names, hex frames, masked MACs, device keys)
 * - Incompatible store/reason pairs or forbidden `exported_through_ms` nullability
 */
object CoveragePreflightAudit {
    private val INT_REGEX = Regex("-?(?:0|[1-9][0-9]*)")

    fun validateRecords(records: List<PruningCoverageRecord>) {
        for (record in records) {
            // Re-validate invariants in case of reflection/deserialization.
            PruningCoverageRecord(
                store = record.store,
                droppedFromMs = record.droppedFromMs,
                droppedToMs = record.droppedToMs,
                count = record.count,
                reason = record.reason,
                prunedAtMs = record.prunedAtMs,
                exportedThroughMs = record.exportedThroughMs,
            )
        }
    }

    /**
     * Strictly parses and validates a JSON array of coverage records before byte 0 of export.
     * Throws [StorageLifecycleException] with a safe category token (never echoing offending text).
     */
    fun parseAndValidateCoverageArrayJson(json: String): List<PruningCoverageRecord> {
        checkNoPiiRaw(json)
        if (!Charsets.UTF_8.newEncoder().canEncode(json)) {
            throw StorageLifecycleException("coverage_invalid_utf8")
        }
        return StrictCoverageArrayParser(json).parse()
    }

    private fun checkNoPiiRaw(text: String) {
        if (LinkLedgerRedactor.findPiiLeaks(text).isNotEmpty()) {
            throw StorageLifecycleException("coverage_pii_leak")
        }
    }

    private class StrictCoverageArrayParser(private val text: String) {
        private var pos = 0

        fun parse(): List<PruningCoverageRecord> {
            expect('[')
            val out = ArrayList<PruningCoverageRecord>()
            if (!take(']')) {
                do {
                    out.add(parseRecordObject())
                } while (take(','))
                expect(']')
            }
            space()
            if (pos != text.length) invalid("coverage_trailing_content")
            return out
        }

        private fun parseRecordObject(): PruningCoverageRecord {
            expect('{')
            val seen = HashSet<String>()
            var storeStr: String? = null
            var droppedFrom: Long? = null
            var droppedTo: Long? = null
            var count: Long? = null
            var reasonStr: String? = null
            var prunedAtMs: Long? = null
            var exportedThroughMs: Long? = null
            var hasExportedThrough = false

            if (!take('}')) {
                do {
                    val key = readString()
                    if (!seen.add(key)) invalid("coverage_duplicate_key")
                    if (key !in PruningCoverageRecord.ALLOWED_JSON_KEYS) {
                        invalid("coverage_forbidden_key")
                    }
                    expect(':')
                    when (key) {
                        "store" -> storeStr = readString()
                        "reason" -> reasonStr = readString()
                        "dropped_from" -> droppedFrom = readNonNegativeLong()
                        "dropped_to" -> droppedTo = readNonNegativeLong()
                        "count" -> count = readNonNegativeLong()
                        "pruned_at_ms" -> prunedAtMs = readNonNegativeLong()
                        "exported_through_ms" -> {
                            hasExportedThrough = true
                            exportedThroughMs = readNullableNonNegativeLong()
                        }
                        else -> invalid("coverage_forbidden_key")
                    }
                } while (take(','))
                expect('}')
            }

            if (seen.size != PruningCoverageRecord.ALLOWED_JSON_KEYS.size || !hasExportedThrough) {
                invalid("coverage_missing_required_keys")
            }
            val store = PruningStore.fromWireName(storeStr ?: invalid("coverage_missing_store"))
            val reason = PruningReason.fromWireName(reasonStr ?: invalid("coverage_missing_reason"))
            return PruningCoverageRecord(
                store = store,
                droppedFromMs = droppedFrom ?: invalid("coverage_missing_dropped_from"),
                droppedToMs = droppedTo ?: invalid("coverage_missing_dropped_to"),
                count = count ?: invalid("coverage_missing_count"),
                reason = reason,
                prunedAtMs = prunedAtMs ?: invalid("coverage_missing_pruned_at"),
                exportedThroughMs = exportedThroughMs,
            )
        }

        private fun readNullableNonNegativeLong(): Long? {
            space()
            return if (text.startsWith("null", pos)) {
                pos += 4
                null
            } else {
                readNonNegativeLong()
            }
        }

        private fun readNonNegativeLong(): Long {
            space()
            val match = INT_REGEX.matchAt(text, pos) ?: invalid("coverage_invalid_integer")
            val nextIdx = match.range.last + 1
            // Reject floating-point or scientific notation suffixes like 1.5 or 1e5.
            val trailing = text.getOrNull(nextIdx)
            if (trailing == '.' || trailing == 'e' || trailing == 'E') {
                invalid("coverage_non_integer_number")
            }
            pos = nextIdx
            val parsed = match.value.toLongOrNull() ?: invalid("coverage_integer_overflow")
            if (parsed < 0L) invalid("coverage_negative_integer")
            return parsed
        }

        private fun readString(): String {
            expect('"')
            var segmentStart = pos
            var decoded: StringBuilder? = null
            while (pos < text.length) {
                val ch = text[pos++]
                when {
                    ch == '"' -> {
                        val result = decoded?.append(text, segmentStart, pos - 1)?.toString()
                            ?: text.substring(segmentStart, pos - 1)
                        checkNoPiiRaw(result)
                        return result
                    }
                    ch == '\\' -> {
                        val builder = decoded ?: StringBuilder().also { decoded = it }
                        builder.append(text, segmentStart, pos - 1)
                        val escaped = text.getOrNull(pos++) ?: invalid("coverage_unterminated_escape")
                        builder.append(
                            when (escaped) {
                                '"', '\\', '/' -> escaped
                                'b' -> '\b'
                                'f' -> '\u000c'
                                'n' -> '\n'
                                'r' -> '\r'
                                't' -> '\t'
                                'u' -> unicodeEscape()
                                else -> invalid("coverage_invalid_escape")
                            },
                        )
                        segmentStart = pos
                    }
                    ch < ' ' -> invalid("coverage_control_char")
                }
            }
            invalid("coverage_unterminated_string")
        }

        private fun unicodeEscape(): Char {
            var code = 0
            repeat(4) {
                val digit = when (val ch = text.getOrNull(pos++) ?: invalid("coverage_truncated_unicode")) {
                    in '0'..'9' -> ch - '0'
                    in 'a'..'f' -> ch - 'a' + 10
                    in 'A'..'F' -> ch - 'A' + 10
                    else -> invalid("coverage_invalid_unicode")
                }
                code = (code shl 4) or digit
            }
            return code.toChar()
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
            if (!take(ch)) invalid("coverage_malformed_json")
        }

        private fun invalid(category: String): Nothing = throw StorageLifecycleException(category)
    }
}
