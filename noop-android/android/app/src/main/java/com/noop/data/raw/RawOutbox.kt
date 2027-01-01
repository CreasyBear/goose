package com.noop.data.raw

import com.noop.core.runCatchingCancellable
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteFullException
import com.noop.ble.ClockRef
import com.noop.data.ArchivalGuardStatus
import com.noop.data.ExportReceipt
import com.noop.data.ExportReceiptSink
import com.noop.data.LifecyclePruneResult
import com.noop.data.OneStore
import com.noop.data.PruneFaultHook
import com.noop.data.PruneFaultPoint
import com.noop.data.PruneOutcome
import com.noop.data.PruningCoverageRecord
import com.noop.data.PruningReason
import com.noop.data.PruningStore
import com.noop.data.SqliteStorageLifecycle
import com.noop.data.StorageLifecycleConstants
import com.noop.data.StorageLifecycleException
import com.noop.data.StoreOpenHelper
import com.noop.data.StoragePressureSnapshot
import com.noop.stability.DbMaintenanceResult
import com.noop.stability.SqliteMaintenance
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Metadata for one durably archived raw BLE history batch in [RawOutboxStore] (issue #65).
 *
 * Parity with `RawBatchMeta` in `Packages/WhoopStore/Sources/WhoopStore/RawOutbox.swift`, extended
 * with explicit [clockOffsetMs], [sha256Hex] (SHA-256 of the uncompressed packed frame bytes),
 * [syncedAt], and strap [family] ("whoop4" / "whoop5") for deterministic export and replay.
 */
data class RawBatchMeta(
    val batchId: String,
    val deviceId: String,
    val clockRef: ClockRef,
    val clockOffsetMs: Long = (clockRef.wall.toLong() - clockRef.device.toLong()) * 1000L,
    val capturedAt: Long,
    val startTs: Long,
    val endTs: Long,
    val frameCount: Int,
    val byteSize: Int,
    val sha256Hex: String = "",
    val syncedAt: Long? = null,
    val family: String = "whoop5",
) {
    /**
     * Canonical SHA-256 digest covering immutable raw capture identity, timestamps, framing counts,
     * and the full packed-frames SHA-256. Excludes mutable `syncedAt`.
     */
    fun contentDigestSha256(): String = StorageLifecycleConstants.sha256HexUtf8(
        "raw_outbox|$batchId|$deviceId|$capturedAt|${clockRef.device}|${clockRef.wall}|" +
            "$clockOffsetMs|$startTs|$endTs|$frameCount|$byteSize|${sha256Hex.lowercase()}|$family",
    )

    /** Builds an exact [ExportReceipt] for this immutable raw batch after lossless raw archival delivery. */
    fun toExportReceipt(exportedAtMs: Long, exportId: String): ExportReceipt = ExportReceipt(
        store = PruningStore.RAW_OUTBOX,
        rowKey = batchId,
        contentSha256 = contentDigestSha256(),
        exportedThroughMs = StorageLifecycleConstants.secondsToMillisChecked(capturedAt),
        exportedAtMs = exportedAtMs,
        exportId = exportId,
    )
}

/**
 * Measured SQLite allocation breakdown separating live non-freelist bytes and stored compressed
 * payload from reclaimable SQLite freelist pages.
 */
data class RawStorageAllocation(
    val physicalFileBytes: Long,
    val liveAllocatedBytes: Long,
    val reclaimableFreelistBytes: Long,
    val liveCompressedPayloadBytes: Long,
    val pageSize: Long = 0L,
    val pageCount: Long = 0L,
    val freelistCount: Long = 0L,
    val autoVacuumMode: Int = 0,
    val walFileBytes: Long = 0L,
)

/**
 * Durability-first local raw BLE frame outbox (issue #65, extended by W6.3 bounded lifecycle).
 *
 * - [enqueueRawBatch] compresses and durably commits raw frames (`fsync`/WAL-checkpointed) BEFORE
 *   returning, so history ACK 23 is never eligible until the bytes are safely on disk.
 * - [rawFrames] decompresses, verifies SHA-256 integrity, and unpacks the exact frame bytes.
 * - [pendingRawBatches] returns unsynced batches oldest-first up to `limit`.
 * - [markRawBatchSynced] stamps `syncedAt` (unix seconds); note `syncedAt` alone does NOT grant
 *   archival pruning eligibility without a matching completed-export receipt in `export_watermark`.
 * - [pruneRawWithLifecycle] enforces soft-blocking for unexported captures, exported-first hard
 *   emergency bounds, and atomic `BEGIN IMMEDIATE` deletion + append-only `pruning_coverage`.
 */
interface RawOutboxStore : ExportReceiptSink {
    override val supportedStores: Set<PruningStore> get() = setOf(PruningStore.RAW_OUTBOX)

    suspend fun enqueueRawBatch(meta: RawBatchMeta, frames: List<ByteArray>): RawBatchMeta
    suspend fun rawFrames(batchId: String): List<ByteArray>
    suspend fun pendingRawBatches(limit: Int): List<RawBatchMeta>
    suspend fun markRawBatchSynced(batchId: String, at: Long)
    suspend fun pruneRaw(now: Long, keepWindowSeconds: Long, maxUnsyncedBytes: Long): Int
    suspend fun allBatches(): List<RawBatchMeta>
    suspend fun batchMeta(batchId: String): RawBatchMeta?
    fun runMaintenance(): DbMaintenanceResult

    /**
     * Runs a single non-blocking `PRAGMA wal_checkpoint(PASSIVE)` suitable for end-of-offload-session
     * or maintenance flushing (replaces per-chunk `wal_checkpoint(FULL)` storms).
     */
    fun checkpointPassive() {}

    /**
     * Safely prunes decoded & SHA-256-verified raw outbox batches strictly older than [minAgeSeconds]
     * (default 7 days) unless an explicit [acquisitionExportHold] is active, recording an atomic
     * W6.3 `pruning_coverage` tombstone (`retention_decoded_age`) in the same `BEGIN IMMEDIATE`
     * transaction and reclaiming duplicate flash without ever deleting unsynced/undecoded batches.
     */
    suspend fun pruneDecodedAged(
        nowMs: Long,
        minAgeSeconds: Long = DECODED_AUTO_PRUNE_AGE_SECONDS,
        acquisitionExportHold: Boolean = false,
        maxBatchVictims: Int = StorageLifecycleConstants.DEFAULT_BOUNDED_PRUNE_LIMIT,
        operationId: String? = null,
    ): Int = 0

    override fun recordExportReceipts(receipts: List<ExportReceipt>): Int = 0
    fun exportReceipts(): List<ExportReceipt> = emptyList()
    fun pruningCoverage(): List<PruningCoverageRecord> = emptyList()
    fun allocatedDiskBytes(): Long = 0L

    /** Live/freelist/physical storage breakdown for pressure & reclamation decisions. */
    fun storageAllocation(): RawStorageAllocation {
        val bytes = allocatedDiskBytes().coerceAtLeast(0L)
        return RawStorageAllocation(
            physicalFileBytes = bytes,
            liveAllocatedBytes = bytes,
            reclaimableFreelistBytes = 0L,
            liveCompressedPayloadBytes = bytes,
        )
    }

    /** Bounded page reclamation (`incremental_vacuum` + WAL truncate) returning refreshed allocation. */
    fun reclaimPages(
        maxPages: Int = StorageLifecycleConstants.DEFAULT_RECLAIM_MAX_PAGES,
        freeDiskBytes: Long = Long.MAX_VALUE,
    ): RawStorageAllocation = storageAllocation()

    /** True while unrecoverable storage exhaustion blocks new raw capture admission. */
    val isStorageExhausted: Boolean get() = false

    /**
     * Verified fail-closed recovery transition out of storage exhaustion.
     * Clears exhaustion ONLY when verified [freeDiskBytes] is at or above [floorBytes],
     * raw allocation is within [hardRawCapBytes], and a durable SQLite write/checkpoint probe succeeds.
     */
    fun tryRecoverFromStorageExhaustion(
        freeDiskBytes: Long,
        floorBytes: Long = StorageLifecycleConstants.DISK_FLOOR_BYTES,
        hardRawCapBytes: Long = StorageLifecycleConstants.HARD_RAW_CAP_BYTES,
    ): Boolean = !isStorageExhausted

    fun archivalGuardStatus(
        nowMs: Long,
        keepWindowSeconds: Long,
        maxRawBytes: Long,
        pressure: StoragePressureSnapshot,
    ): ArchivalGuardStatus = ArchivalGuardStatus.Clean

    suspend fun pruneRawWithLifecycle(
        nowMs: Long,
        keepWindowSeconds: Long,
        maxRawBytes: Long,
        pressure: StoragePressureSnapshot,
        operationId: String,
        emergencyRecoveryTargetBytes: Long = 0L,
        maxBatchVictims: Int = StorageLifecycleConstants.DEFAULT_BOUNDED_PRUNE_LIMIT,
        freeDiskBytesProvider: (() -> Long)? = null,
    ): LifecyclePruneResult {
        val pruned = pruneRaw(now = nowMs / 1000L, keepWindowSeconds = keepWindowSeconds, maxUnsyncedBytes = maxRawBytes)
        return LifecyclePruneResult.Committed(
            PruneOutcome(
                store = PruningStore.RAW_OUTBOX,
                operationId = operationId,
                deletedCount = pruned.toLong(),
                coverageRecords = emptyList(),
                guardStatus = ArchivalGuardStatus.Clean,
            ),
        )
    }

    companion object {
        /** Default retention before decoded & verified raw chunks become eligible for automatic pruning (7 days). */
        const val DECODED_AUTO_PRUNE_AGE_SECONDS: Long = 7L * 86_400L
    }
}

private data class RawCandidateRow(
    val batchId: String,
    val capturedAtMs: Long,
    val byteSize: Long,
    val compressedBytes: Long,
    val receiptThroughMs: Long?,
) {
    val isExported: Boolean get() = receiptThroughMs != null
}

private data class RawPrunePlan(
    val guardStatus: ArchivalGuardStatus,
    val victimIds: List<String>,
    val coverageRecords: List<PruningCoverageRecord>,
)

private fun buildRawPrunePlan(
    rows: List<RawCandidateRow>,
    nowMs: Long,
    keepWindowSeconds: Long,
    maxRawBytes: Long,
    pressure: StoragePressureSnapshot,
    emergencyRecoveryTargetBytes: Long,
    maxBatchVictims: Int,
): RawPrunePlan {
    if (nowMs < 0L) throw StorageLifecycleException("invalid_now_ms")
    if (keepWindowSeconds < 0L) throw StorageLifecycleException("invalid_keep_window")
    if (maxRawBytes < 0L) throw StorageLifecycleException("invalid_max_raw_bytes")
    if (maxBatchVictims <= 0) throw StorageLifecycleException("invalid_max_batch_victims")

    val keepWindowMs = StorageLifecycleConstants.secondsToMillisChecked(keepWindowSeconds)
    val ageCutoffMs = nowMs - keepWindowMs

    val ageCandidateIds = rows
        .asSequence()
        .filter { it.capturedAtMs < ageCutoffMs }
        .map { it.batchId }
        .toHashSet()

    val orderedNewestFirst = rows.sortedWith(
        compareByDescending<RawCandidateRow> { it.capturedAtMs }.thenByDescending { it.batchId },
    )
    var cumulativeBytes = 0L
    val capCandidateIds = HashSet<String>()
    for (row in orderedNewestFirst) {
        cumulativeBytes += row.byteSize.coerceAtLeast(0L)
        if (cumulativeBytes > maxRawBytes) {
            capCandidateIds.add(row.batchId)
        }
    }

    val ordinaryCandidates = rows.filter { it.batchId in ageCandidateIds || it.batchId in capCandidateIds }
    val unexportedOrdinary = ordinaryCandidates.filter { !it.isExported }
    val allUnexported = rows.filter { !it.isExported }

    val guardStatus = when {
        pressure.isRawHardPressure || pressure.isUnshrinkableAllocation -> ArchivalGuardStatus.HardCapWarning(
            unexportedRows = allUnexported.size.toLong(),
            oldestTs = allUnexported.minOfOrNull { it.capturedAtMs },
            bytes = allUnexported.sumOf { it.compressedBytes.coerceAtLeast(0L) },
            freeDiskBytes = pressure.freeDiskBytes,
            hardRawCapBytes = pressure.hardRawCapBytes,
        )
        unexportedOrdinary.isNotEmpty() -> ArchivalGuardStatus.ArchivalRecommended(
            unexportedRows = unexportedOrdinary.size.toLong(),
            oldestTs = unexportedOrdinary.minOf { it.capturedAtMs },
            bytes = unexportedOrdinary.sumOf { it.byteSize.coerceAtLeast(0L) },
        )
        else -> ArchivalGuardStatus.Clean
    }

    val oldestFirstOrder = compareBy<RawCandidateRow> { it.capturedAtMs }.thenBy { it.batchId }

    if (!pressure.isRawHardPressure || (pressure.isUnshrinkableLowDisk && !pressure.isOverRawCap)) {
        // Ordinary retention (and unshrinkable physical/low-disk state): NEVER delete unexported
        // batches; prune only exported victims.
        val exportedAge = rows
            .filter { it.isExported && it.batchId in ageCandidateIds }
            .sortedWith(oldestFirstOrder)
            .take(maxBatchVictims)
        val remainingBudget = (maxBatchVictims - exportedAge.size).coerceAtLeast(0)
        val exportedCapOnly = rows
            .filter { it.isExported && it.batchId !in ageCandidateIds && it.batchId in capCandidateIds }
            .sortedWith(oldestFirstOrder)
            .take(remainingBudget)

        val coverage = ArrayList<PruningCoverageRecord>(2)
        if (exportedAge.isNotEmpty()) {
            coverage.add(rawCoverageFor(exportedAge, PruningReason.RETENTION_AGE, nowMs))
        }
        if (exportedCapOnly.isNotEmpty()) {
            coverage.add(rawCoverageFor(exportedCapOnly, PruningReason.RETENTION_BYTE_CAP_EXPORTED, nowMs))
        }
        return RawPrunePlan(
            guardStatus = guardStatus,
            victimIds = (exportedAge + exportedCapOnly).map { it.batchId },
            coverageRecords = coverage,
        )
    }

    // Hard emergency pressure: prune eligible exported batches FIRST, then minimum bounded unexported set,
    // accounting for ACTUAL stored compressedBytes (not uncompressed byteSize).
    val diskDeficit = if (pressure.isBelowDiskFloor && !pressure.isUnshrinkableLowDisk) {
        (pressure.floorBytes - pressure.freeDiskBytes) + emergencyRecoveryTargetBytes.coerceAtLeast(0L)
    } else {
        0L
    }
    val rawDeficit = if (pressure.isOverRawCap) {
        (pressure.rawAllocatedBytes - pressure.hardRawCapBytes) + emergencyRecoveryTargetBytes.coerceAtLeast(0L)
    } else {
        0L
    }
    val neededBytes = maxOf(diskDeficit, rawDeficit, 1L)

    val exportedSorted = rows.filter { it.isExported }.sortedWith(oldestFirstOrder)
    val unexportedSorted = rows.filter { !it.isExported }.sortedWith(oldestFirstOrder)

    val selectedExported = ArrayList<RawCandidateRow>()
    var reclaimedEstimate = 0L
    var taken = 0
    for (row in exportedSorted) {
        if (taken >= maxBatchVictims) break
        if (reclaimedEstimate >= neededBytes && row.batchId !in ageCandidateIds) break
        selectedExported.add(row)
        reclaimedEstimate += row.compressedBytes.coerceAtLeast(1L)
        taken++
    }

    val selectedUnexported = ArrayList<RawCandidateRow>()
    if (reclaimedEstimate < neededBytes && taken < maxBatchVictims) {
        for (row in unexportedSorted) {
            if (taken >= maxBatchVictims || reclaimedEstimate >= neededBytes) break
            selectedUnexported.add(row)
            reclaimedEstimate += row.compressedBytes.coerceAtLeast(1L)
            taken++
        }
    }

    val coverage = ArrayList<PruningCoverageRecord>(2)
    if (selectedExported.isNotEmpty()) {
        coverage.add(rawCoverageFor(selectedExported, PruningReason.EMERGENCY_DISK_FLOOR_EXPORTED, nowMs))
    }
    if (selectedUnexported.isNotEmpty()) {
        coverage.add(rawCoverageFor(selectedUnexported, PruningReason.EMERGENCY_DISK_FLOOR_UNEXPORTED, nowMs))
    }

    return RawPrunePlan(
        guardStatus = guardStatus,
        victimIds = (selectedExported + selectedUnexported).map { it.batchId },
        coverageRecords = coverage,
    )
}

private fun rawCoverageFor(
    victims: List<RawCandidateRow>,
    reason: PruningReason,
    nowMs: Long,
): PruningCoverageRecord {
    val minTs = victims.minOf { it.capturedAtMs }
    val maxTs = victims.maxOf { it.capturedAtMs }
    val exportedThrough = if (reason.isUnexportedReason) {
        null
    } else {
        val maxReceipt = victims.maxOf { checkNotNull(it.receiptThroughMs) }
        maxOf(maxReceipt, maxTs)
    }
    return PruningCoverageRecord(
        store = PruningStore.RAW_OUTBOX,
        droppedFromMs = minTs,
        droppedToMs = maxTs,
        count = victims.size.toLong(),
        reason = reason,
        prunedAtMs = nowMs,
        exportedThroughMs = exportedThrough,
    )
}

/**
 * Dedicated Android SQLite implementation of [RawOutboxStore] with WAL + `PRAGMA synchronous=NORMAL`
 * + `PRAGMA wal_autocheckpoint=1000` (matching `noop-core.sqlite`).
 *
 * Raw chunks commit to the WAL inside `BEGIN IMMEDIATE` strictly BEFORE strap ACK 23 is eligible, and that one
 * commit is synced to the disk ([enqueueRawBatch]): once the strap is told, it may free the chunk, and a phone that
 * dies must not take ours with it. Everything else relies on WAL auto-checkpointing + end-of-session
 * [checkpointPassive].
 *
 * Stored in its own app-private SQLite database ([DEFAULT_DB_NAME]) so it has zero external
 * dependencies, works both on Android devices and in offline JVM/Robolectric tests, and never
 * alters the shared `noop-core.sqlite` schema checked by `SchemaOracleTest`.
 */
class SqliteRawOutbox(
    context: Context,
    private val dbName: String = DEFAULT_DB_NAME,
) : RawOutboxStore, AutoCloseable {

    private val dbFile = context.applicationContext.getDatabasePath(dbName)
    private val helper = if (dbName == DEFAULT_DB_NAME) store.helper(context) else OpenHelper(context.applicationContext, dbName)
    private val lock get() = helper.lock
    private val autoOpSeq = AtomicLong(0L)
    private val passiveCheckpointCalls = AtomicInteger(0)

    internal val passiveCheckpointCount: Int
        get() = passiveCheckpointCalls.get()

    internal fun activeSynchronousMode(): Int = synchronized(lock) {
        val db = helper.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            db.rawQuery("PRAGMA synchronous", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else -1
            }
        } finally {
            db.endTransaction()
        }
    }

    internal fun activeWalAutocheckpoint(): Int = synchronized(lock) {
        val db = helper.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            db.rawQuery("PRAGMA wal_autocheckpoint", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else -1
            }
        } finally {
            db.endTransaction()
        }
    }

    /** Latched fail-closed when unrecoverable storage exhaustion blocks new raw capture admission. */
    @Volatile
    var storageExhaustedAdmissionBlock: Boolean = false

    /** Latched when low-disk reclamation/pruning failed to physically shrink this SQLite file. */
    @Volatile
    private var unshrinkableLowDiskLatched: Boolean = false

    override val isStorageExhausted: Boolean
        get() = storageExhaustedAdmissionBlock

    /** Safety/test toggle controlling whether legacy `auto_vacuum = NONE` DBs may attempt bounded `VACUUM`. */
    @Volatile
    internal var allowFullVacuumReclaim: Boolean = true

    /** Test-only fault hook injected inside [tryRecoverFromStorageExhaustion] write probe. */
    @Volatile
    internal var recoveryProbeFaultHook: (() -> Unit)? = null

    /** Test-only fault injection hook operating inside real SQLite transactions (L02, L05). */
    @Volatile
    internal var pruneFaultHook: PruneFaultHook? = null

    /** Test-only statement ordering toggle to falsify rollback in both DELETE/INSERT orders (L02). */
    @Volatile
    internal var insertCoverageBeforeDelete: Boolean = false

    /** Test-only hook invoked inside the open BEGIN IMMEDIATE writer transaction before commit (L01). */
    @Volatile
    internal var insideImmediateTxHook: ((SQLiteDatabase) -> Unit)? = null

    override suspend fun enqueueRawBatch(meta: RawBatchMeta, frames: List<ByteArray>): RawBatchMeta {
        if (storageExhaustedAdmissionBlock) {
            throw IOException("raw-outbox-storage-exhausted")
        }
        val packed = RawOutboxCodec.packFrames(frames)
        val computedSha = RawOutboxCodec.sha256Hex(packed)
        if (meta.sha256Hex.isNotEmpty() && !meta.sha256Hex.equals(computedSha, ignoreCase = true)) {
            throw IllegalArgumentException(
                "RawBatchMeta sha256Hex mismatch for ${meta.batchId}: expected ${meta.sha256Hex}, computed $computedSha",
            )
        }
        val blob = RawOutboxCodec.zlibCompressWithLength(packed)
        val resolved = meta.copy(
            frameCount = if (meta.frameCount == 0 && frames.isNotEmpty()) frames.size else meta.frameCount,
            byteSize = if (meta.byteSize == 0 && frames.any { it.isNotEmpty() }) frames.sumOf { it.size } else meta.byteSize,
            sha256Hex = computedSha,
        )

        synchronized(lock) {
            try {
                val db = helper.writableDatabase
                inSyncedTransaction(db) {
                    val values = ContentValues().apply {
                        put("batchId", resolved.batchId)
                        put("deviceId", resolved.deviceId)
                        put("capturedAt", resolved.capturedAt)
                        put("deviceClockRef", resolved.clockRef.device)
                        put("wallClockRef", resolved.clockRef.wall)
                        put("clockOffsetMs", resolved.clockOffsetMs)
                        put("startTs", resolved.startTs)
                        put("endTs", resolved.endTs)
                        put("frameCount", resolved.frameCount)
                        put("byteSize", resolved.byteSize)
                        put("sha256Hex", resolved.sha256Hex)
                        put("family", resolved.family)
                        put("framesBlob", blob)
                        if (resolved.syncedAt != null) put("syncedAt", resolved.syncedAt) else putNull("syncedAt")
                    }
                    // ON CONFLICT(batchId) DO NOTHING: matches RawOutbox.swift idempotency contract.
                    db.insertWithOnConflict(TABLE_RAW_BATCH, null, values, SQLiteDatabase.CONFLICT_IGNORE)
                }
            } catch (full: SQLiteFullException) {
                storageExhaustedAdmissionBlock = true
                throw IOException("raw-outbox-storage-exhausted", full)
            }
        }
        return resolved
    }

    /**
     * A commit that a phone which dies in the next instant cannot lose. FULL syncs the log at the end of it. The
     * caller holds [lock], as every writer here does, so NORMAL is back before anyone else writes. SQLite refuses to
     * change it inside a transaction. Twin of Swift `WhoopStore.durableWrite`.
     */
    private fun <T> inSyncedTransaction(db: SQLiteDatabase, block: () -> T): T {
        db.execSQL("PRAGMA synchronous = FULL")
        try {
            return SqliteStorageLifecycle.inImmediateTransaction(db, block)
        } finally {
            db.execSQL(EVERYDAY_SYNC)
        }
    }

    override suspend fun rawFrames(batchId: String): List<ByteArray> = synchronized(lock) {
        val db = helper.readableDatabase
        db.rawQuery(
            "SELECT framesBlob, sha256Hex FROM $TABLE_RAW_BATCH WHERE batchId = ?",
            arrayOf(batchId),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return emptyList()
            val blob = cursor.getBlob(0)
            val storedSha = cursor.getString(1) ?: ""
            val raw = RawOutboxCodec.zlibDecompressWithLength(blob)
            if (storedSha.isNotEmpty()) {
                val actualSha = RawOutboxCodec.sha256Hex(raw)
                if (!storedSha.equals(actualSha, ignoreCase = true)) {
                    throw IOException(
                        "Raw outbox integrity check failed for batch $batchId: expected $storedSha, got $actualSha",
                    )
                }
            }
            RawOutboxCodec.unpackFrames(raw)
        }
    }

    override suspend fun pendingRawBatches(limit: Int): List<RawBatchMeta> = synchronized(lock) {
        if (limit <= 0) return emptyList()
        val db = helper.readableDatabase
        db.rawQuery(
            """
            SELECT batchId, deviceId, capturedAt, deviceClockRef, wallClockRef, clockOffsetMs,
                   startTs, endTs, frameCount, byteSize, sha256Hex, syncedAt, family
            FROM $TABLE_RAW_BATCH
            WHERE syncedAt IS NULL
            ORDER BY capturedAt ASC, rowid ASC
            LIMIT ?
            """.trimIndent(),
            arrayOf(limit.toString()),
        ).use { cursor -> readMetaList(cursor) }
    }

    override suspend fun markRawBatchSynced(batchId: String, at: Long) {
        synchronized(lock) {
            val db = helper.writableDatabase
            // Zero-write idempotent fast path on chunk redelivery: if syncedAt is already stamped
            // (or batchId does not exist), skip the write transaction so zero WAL bytes are appended.
            val skipWrite = db.rawQuery(
                "SELECT syncedAt FROM $TABLE_RAW_BATCH WHERE batchId = ?",
                arrayOf(batchId),
            ).use { c -> !c.moveToFirst() || !c.isNull(0) }
            if (skipWrite) return
            SqliteStorageLifecycle.inImmediateTransaction(db) {
                val values = ContentValues().apply { put("syncedAt", at) }
                db.update(TABLE_RAW_BATCH, values, "batchId = ? AND syncedAt IS NULL", arrayOf(batchId))
            }
        }
    }

    override fun recordExportReceipts(receipts: List<ExportReceipt>): Int = synchronized(lock) {
        if (receipts.isEmpty()) return 0
        val db = helper.writableDatabase
        val count = SqliteStorageLifecycle.inImmediateTransaction(db) {
            SqliteStorageLifecycle.insertExportReceipts(db, receipts, OWNED_STORES)
        }
        checkpointPassiveLocked(db)
        count
    }

    override fun exportReceipts(): List<ExportReceipt> = synchronized(lock) {
        SqliteStorageLifecycle.readAllExportReceipts(helper.readableDatabase, OWNED_STORES)
    }

    override fun pruningCoverage(): List<PruningCoverageRecord> = synchronized(lock) {
        SqliteStorageLifecycle.readCoverageRecords(helper.readableDatabase, OWNED_STORES)
    }

    override fun allocatedDiskBytes(): Long = storageAllocation().liveAllocatedBytes

    override fun storageAllocation(): RawStorageAllocation = synchronized(lock) {
        storageAllocationLocked(helper.readableDatabase)
    }

    override fun reclaimPages(maxPages: Int, freeDiskBytes: Long): RawStorageAllocation = synchronized(lock) {
        reclaimPagesLocked(helper.writableDatabase, maxPages, freeDiskBytes)
    }

    override fun tryRecoverFromStorageExhaustion(
        freeDiskBytes: Long,
        floorBytes: Long,
        hardRawCapBytes: Long,
    ): Boolean = synchronized(lock) {
        if (!storageExhaustedAdmissionBlock) return@synchronized true
        if (freeDiskBytes < floorBytes) return@synchronized false
        try {
            val db = helper.writableDatabase
            val stats = reclaimPagesLocked(
                db = db,
                maxPages = StorageLifecycleConstants.DEFAULT_RECLAIM_MAX_PAGES,
                freeDiskBytes = freeDiskBytes,
            )
            if (stats.liveAllocatedBytes > hardRawCapBytes || stats.physicalFileBytes > hardRawCapBytes) {
                return@synchronized false
            }
            SqliteStorageLifecycle.inImmediateTransaction(db) {
                recoveryProbeFaultHook?.invoke()
                val values = ContentValues().apply {
                    put("id", 1)
                    put("probedAtMs", System.currentTimeMillis())
                }
                db.insertWithOnConflict(TABLE_RECOVERY_PROBE, null, values, SQLiteDatabase.CONFLICT_REPLACE)
                db.delete(TABLE_RECOVERY_PROBE, "id = 1", null)
            }
            checkpointPassiveLocked(db)
            storageExhaustedAdmissionBlock = false
            unshrinkableLowDiskLatched = false
            true
        } catch (_: Throwable) {
            storageExhaustedAdmissionBlock = true
            false
        }
    }

    override fun archivalGuardStatus(
        nowMs: Long,
        keepWindowSeconds: Long,
        maxRawBytes: Long,
        pressure: StoragePressureSnapshot,
    ): ArchivalGuardStatus = synchronized(lock) {
        val db = helper.readableDatabase
        val rows = readCandidateRows(db)
        buildRawPrunePlan(
            rows = rows,
            nowMs = nowMs,
            keepWindowSeconds = keepWindowSeconds,
            maxRawBytes = maxRawBytes,
            pressure = pressure,
            emergencyRecoveryTargetBytes = 0L,
            maxBatchVictims = StorageLifecycleConstants.DEFAULT_BOUNDED_PRUNE_LIMIT,
        ).guardStatus
    }

    override suspend fun pruneRaw(now: Long, keepWindowSeconds: Long, maxUnsyncedBytes: Long): Int {
        val nowMs = StorageLifecycleConstants.secondsToMillisChecked(now)
        val opId = "raw_prune:${nowMs}:${autoOpSeq.incrementAndGet()}"
        val pressure = StoragePressureSnapshot(
            freeDiskBytes = StorageLifecycleConstants.DISK_FLOOR_BYTES,
            rawAllocatedBytes = 0L,
            hardRawCapBytes = maxUnsyncedBytes.coerceAtLeast(0L),
        )
        return when (
            val result = pruneRawWithLifecycle(
                nowMs = nowMs,
                keepWindowSeconds = keepWindowSeconds,
                maxRawBytes = maxUnsyncedBytes,
                pressure = pressure,
                operationId = opId,
            )
        ) {
            is LifecyclePruneResult.Committed -> result.outcome.deletedCount.toInt()
            is LifecyclePruneResult.Blocked -> 0
            is LifecyclePruneResult.StorageFailure -> throw StorageLifecycleException(result.category)
        }
    }

    override suspend fun pruneRawWithLifecycle(
        nowMs: Long,
        keepWindowSeconds: Long,
        maxRawBytes: Long,
        pressure: StoragePressureSnapshot,
        operationId: String,
        emergencyRecoveryTargetBytes: Long,
        maxBatchVictims: Int,
        freeDiskBytesProvider: (() -> Long)?,
    ): LifecyclePruneResult = synchronized(lock) {
        if (operationId.isBlank()) {
            return@synchronized LifecyclePruneResult.StorageFailure(
                store = PruningStore.RAW_OUTBOX,
                operationId = operationId,
                category = "blank_operation_id",
            )
        }
        val db = try {
            helper.writableDatabase
        } catch (t: Throwable) {
            return@synchronized LifecyclePruneResult.StorageFailure(
                store = PruningStore.RAW_OUTBOX,
                operationId = operationId,
                category = SqliteStorageLifecycle.classifyWriteFailure(t),
            )
        }

        // Reclaim freelist/WAL pages BEFORE evaluating hard-pressure victims so reusable pages and
        // already-checkpointed WAL frames are returned to the OS first and never trigger false or
        // repeated deletion of new unexported captures.
        val preStats = storageAllocationLocked(db)
        val shouldAttemptPreReclaim = (preStats.freelistCount > 0L || preStats.walFileBytes > 0L) && (
            pressure.isRawHardPressure ||
                pressure.isPhysicalFileOverRawCap ||
                preStats.physicalFileBytes > pressure.hardRawCapBytes
            )
        val postPreReclaimStats = if (shouldAttemptPreReclaim) {
            reclaimPagesLocked(
                db = db,
                maxPages = StorageLifecycleConstants.DEFAULT_RECLAIM_MAX_PAGES,
                freeDiskBytes = pressure.freeDiskBytes,
            )
        } else {
            preStats
        }
        if (postPreReclaimStats.physicalFileBytes < preStats.physicalFileBytes) {
            unshrinkableLowDiskLatched = false
        }
        val refreshedFreeDiskBytes: Long? = if (shouldAttemptPreReclaim) {
            if (freeDiskBytesProvider != null) {
                runCatchingCancellable { freeDiskBytesProvider() }.getOrNull()?.coerceAtLeast(0L)
            } else {
                val reclaimedPhysical = (preStats.physicalFileBytes - postPreReclaimStats.physicalFileBytes).coerceAtLeast(0L)
                if (reclaimedPhysical > 0L) {
                    if (Long.MAX_VALUE - pressure.freeDiskBytes < reclaimedPhysical) {
                        Long.MAX_VALUE
                    } else {
                        pressure.freeDiskBytes + reclaimedPhysical
                    }
                } else {
                    null
                }
            }
        } else {
            null
        }
        val effectivePressure = resolveEffectivePressure(
            requested = pressure,
            beforeReclaim = preStats,
            afterReclaim = postPreReclaimStats,
            attemptedReclaim = shouldAttemptPreReclaim,
            refreshedFreeDiskBytes = refreshedFreeDiskBytes,
        )
        if (effectivePressure.isUnshrinkableLowDisk) {
            unshrinkableLowDiskLatched = true
        }

        val committedOutcome: PruneOutcome?
        try {
            committedOutcome = SqliteStorageLifecycle.inImmediateTransaction(db) {
                val existing = SqliteStorageLifecycle.committedCoverageForOperation(db, operationId, OWNED_STORES)
                if (existing.isNotEmpty()) {
                    val guard = buildRawPrunePlan(
                        rows = readCandidateRows(db),
                        nowMs = nowMs,
                        keepWindowSeconds = keepWindowSeconds,
                        maxRawBytes = maxRawBytes,
                        pressure = effectivePressure,
                        emergencyRecoveryTargetBytes = emergencyRecoveryTargetBytes,
                        maxBatchVictims = maxBatchVictims,
                    ).guardStatus
                    return@inImmediateTransaction PruneOutcome(
                        store = PruningStore.RAW_OUTBOX,
                        operationId = operationId,
                        deletedCount = existing.sumOf { it.count },
                        coverageRecords = existing,
                        guardStatus = guard,
                        alreadyCommitted = true,
                    )
                }

                val rows = readCandidateRows(db)
                val plan = buildRawPrunePlan(
                    rows = rows,
                    nowMs = nowMs,
                    keepWindowSeconds = keepWindowSeconds,
                    maxRawBytes = maxRawBytes,
                    pressure = effectivePressure,
                    emergencyRecoveryTargetBytes = emergencyRecoveryTargetBytes,
                    maxBatchVictims = maxBatchVictims,
                )

                if (plan.victimIds.isEmpty()) {
                    insideImmediateTxHook?.invoke(db)
                    return@inImmediateTransaction if (
                        plan.guardStatus is ArchivalGuardStatus.ArchivalRecommended ||
                        effectivePressure.isUnshrinkableAllocation
                    ) {
                        null // signal Blocked outside transaction
                    } else {
                        PruneOutcome(
                            store = PruningStore.RAW_OUTBOX,
                            operationId = operationId,
                            deletedCount = 0L,
                            coverageRecords = emptyList(),
                            guardStatus = plan.guardStatus,
                        )
                    }
                }

                if (insertCoverageBeforeDelete) {
                    SqliteStorageLifecycle.insertCoverageRecords(db, operationId, plan.coverageRecords, OWNED_STORES)
                    pruneFaultHook?.maybeFail(PruneFaultPoint.AFTER_COVERAGE_INSERT_BEFORE_DELETE)
                    val deleted = deleteBatches(db, plan.victimIds)
                    if (deleted != plan.victimIds.size) {
                        throw StorageLifecycleException("deleted_count_mismatch")
                    }
                } else {
                    val deleted = deleteBatches(db, plan.victimIds)
                    if (deleted != plan.victimIds.size) {
                        throw StorageLifecycleException("deleted_count_mismatch")
                    }
                    pruneFaultHook?.maybeFail(PruneFaultPoint.AFTER_DELETE_BEFORE_COVERAGE_INSERT)
                    SqliteStorageLifecycle.insertCoverageRecords(db, operationId, plan.coverageRecords, OWNED_STORES)
                }

                insideImmediateTxHook?.invoke(db)
                pruneFaultHook?.maybeFail(PruneFaultPoint.AFTER_BOTH_BEFORE_COMMIT)

                PruneOutcome(
                    store = PruningStore.RAW_OUTBOX,
                    operationId = operationId,
                    deletedCount = plan.victimIds.size.toLong(),
                    coverageRecords = plan.coverageRecords,
                    guardStatus = plan.guardStatus,
                )
            }
        } catch (t: Throwable) {
            val category = SqliteStorageLifecycle.classifyWriteFailure(t)
            if (category == "storage_exhausted") {
                storageExhaustedAdmissionBlock = true
            }
            return@synchronized LifecyclePruneResult.StorageFailure(
                store = PruningStore.RAW_OUTBOX,
                operationId = operationId,
                category = category,
                committedOutcome = null,
            )
        }

        if (effectivePressure.isUnshrinkableAllocation) {
            storageExhaustedAdmissionBlock = true
        }

        if (committedOutcome == null) {
            val guard = archivalGuardStatus(nowMs, keepWindowSeconds, maxRawBytes, effectivePressure)
            return@synchronized LifecyclePruneResult.Blocked(
                store = PruningStore.RAW_OUTBOX,
                operationId = operationId,
                guardStatus = guard,
            )
        }

        try {
            pruneFaultHook?.maybeFail(PruneFaultPoint.AFTER_COMMIT_BEFORE_RESULT)
            if (committedOutcome.deletedCount > 0L && !committedOutcome.alreadyCommitted) {
                pruneFaultHook?.maybeFail(PruneFaultPoint.POST_COMMIT_CHECKPOINT)
                checkpointPassiveLocked(db)
            }
        } catch (t: Throwable) {
            val category = if (t is StorageLifecycleException) {
                t.category
            } else {
                "post_commit_checkpoint_failed"
            }
            return@synchronized LifecyclePruneResult.StorageFailure(
                store = PruningStore.RAW_OUTBOX,
                operationId = operationId,
                category = category,
                committedOutcome = committedOutcome,
            )
        }

        // Best-effort bounded page reclamation AFTER durable commit + checkpoint so freed pages
        // return to the OS immediately without delaying or masking the committed outcome.
        if (committedOutcome.deletedCount > 0L && !committedOutcome.alreadyCommitted) {
            val postCommitStats = runCatchingCancellable {
                reclaimPagesLocked(
                    db = db,
                    maxPages = StorageLifecycleConstants.DEFAULT_RECLAIM_MAX_PAGES,
                    freeDiskBytes = effectivePressure.freeDiskBytes,
                )
            }.getOrNull()
            if (postCommitStats != null) {
                val unshrinkableOverCap =
                    postCommitStats.liveAllocatedBytes <= effectivePressure.hardRawCapBytes &&
                        postCommitStats.physicalFileBytes > effectivePressure.hardRawCapBytes
                val postCommitFreeBytes = freeDiskBytesProvider?.let { provider ->
                    runCatchingCancellable { provider() }.getOrNull()?.coerceAtLeast(0L)
                } ?: effectivePressure.freeDiskBytes
                val unshrinkableLowDisk =
                    (postCommitFreeBytes < effectivePressure.floorBytes || effectivePressure.storageExhaustedObserved) &&
                        postCommitStats.physicalFileBytes >= postPreReclaimStats.physicalFileBytes &&
                        (postCommitStats.reclaimableFreelistBytes > 0L || postCommitStats.autoVacuumMode == 0)
                if (unshrinkableOverCap || unshrinkableLowDisk) {
                    storageExhaustedAdmissionBlock = true
                }
                if (unshrinkableLowDisk) {
                    unshrinkableLowDiskLatched = true
                }
            }
        }

        LifecyclePruneResult.Committed(committedOutcome)
    }

    override suspend fun allBatches(): List<RawBatchMeta> = synchronized(lock) {
        val db = helper.readableDatabase
        db.rawQuery(
            """
            SELECT batchId, deviceId, capturedAt, deviceClockRef, wallClockRef, clockOffsetMs,
                   startTs, endTs, frameCount, byteSize, sha256Hex, syncedAt, family
            FROM $TABLE_RAW_BATCH
            ORDER BY capturedAt ASC, rowid ASC
            """.trimIndent(),
            null,
        ).use { cursor -> readMetaList(cursor) }
    }

    override suspend fun batchMeta(batchId: String): RawBatchMeta? = synchronized(lock) {
        val db = helper.readableDatabase
        db.rawQuery(
            """
            SELECT batchId, deviceId, capturedAt, deviceClockRef, wallClockRef, clockOffsetMs,
                   startTs, endTs, frameCount, byteSize, sha256Hex, syncedAt, family
            FROM $TABLE_RAW_BATCH
            WHERE batchId = ?
            """.trimIndent(),
            arrayOf(batchId),
        ).use { cursor -> readMetaList(cursor).firstOrNull() }
    }

    override fun runMaintenance(): DbMaintenanceResult = synchronized(lock) {
        SqliteMaintenance.run(helper.writableDatabase, dbName)
    }

    override fun checkpointPassive() {
        synchronized(lock) {
            checkpointPassiveLocked(helper.writableDatabase)
        }
    }

    override suspend fun pruneDecodedAged(
        nowMs: Long,
        minAgeSeconds: Long,
        acquisitionExportHold: Boolean,
        maxBatchVictims: Int,
        operationId: String?,
    ): Int = synchronized(lock) {
        if (nowMs < 0L) throw StorageLifecycleException("invalid_now_ms")
        if (minAgeSeconds < 0L) throw StorageLifecycleException("invalid_keep_window")
        if (maxBatchVictims <= 0) throw StorageLifecycleException("invalid_max_batch_victims")
        if (acquisitionExportHold) return@synchronized 0

        val effectiveOpId = operationId?.takeIf { it.isNotBlank() }
            ?: "raw_decoded_prune:${nowMs}:${autoOpSeq.incrementAndGet()}"
        val minAgeMs = StorageLifecycleConstants.secondsToMillisChecked(minAgeSeconds)
        val cutoffMs = nowMs - minAgeMs
        val cutoffSecExclusive = Math.floorDiv(cutoffMs + 999L, 1_000L)
        val db = helper.writableDatabase
        var alreadyCommitted = false
        val deleted = SqliteStorageLifecycle.inImmediateTransaction(db) {
            val existing = SqliteStorageLifecycle.committedCoverageForOperation(db, effectiveOpId, OWNED_STORES)
            if (existing.isNotEmpty()) {
                alreadyCommitted = true
                return@inImmediateTransaction existing.sumOf { it.count }.toInt()
            }
            val victimIds = ArrayList<String>()
            var minCapturedMs = Long.MAX_VALUE
            var maxCapturedMs = Long.MIN_VALUE
            // Filter valid 64-char hex SHA-256 directly in SQL before LIMIT so malformed rows
            // cannot starve eligible decoded batches.
            db.rawQuery(
                """
                SELECT batchId, capturedAt
                FROM $TABLE_RAW_BATCH
                WHERE syncedAt IS NOT NULL
                  AND capturedAt < ?
                  AND length(sha256Hex) = 64
                  AND lower(sha256Hex) NOT GLOB '*[^0-9a-f]*'
                ORDER BY capturedAt ASC, batchId ASC
                LIMIT ?
                """.trimIndent(),
                arrayOf(cutoffSecExclusive.toString(), maxBatchVictims.toString()),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val batchId = cursor.getString(0)
                    val capturedAtMs = StorageLifecycleConstants.secondsToMillisChecked(cursor.getLong(1))
                    victimIds.add(batchId)
                    if (capturedAtMs < minCapturedMs) minCapturedMs = capturedAtMs
                    if (capturedAtMs > maxCapturedMs) maxCapturedMs = capturedAtMs
                }
            }
            if (victimIds.isEmpty()) return@inImmediateTransaction 0
            val count = deleteBatches(db, victimIds)
            if (count != victimIds.size) {
                throw StorageLifecycleException("deleted_count_mismatch")
            }
            val coverage = PruningCoverageRecord(
                store = PruningStore.RAW_OUTBOX,
                droppedFromMs = minCapturedMs,
                droppedToMs = maxCapturedMs,
                count = count.toLong(),
                reason = PruningReason.RETENTION_DECODED_AGE,
                prunedAtMs = nowMs,
                exportedThroughMs = null,
            )
            SqliteStorageLifecycle.insertCoverageRecords(db, effectiveOpId, listOf(coverage), OWNED_STORES)
            count
        }
        if (deleted > 0 && !alreadyCommitted) {
            checkpointPassiveLocked(db)
            try {
                reclaimPagesLocked(
                    db = db,
                    maxPages = StorageLifecycleConstants.DEFAULT_RECLAIM_MAX_PAGES,
                    freeDiskBytes = Long.MAX_VALUE,
                )
            } catch (_: Throwable) {
                // Best-effort reclamation after commit; never mask the committed deletion count.
            }
        }
        deleted
    }

    override fun close() {
        synchronized(lock) {
            helper.close()
        }
    }

    private fun deleteBatches(db: SQLiteDatabase, batchIds: List<String>): Int {
        var deleted = 0
        for (chunk in batchIds.chunked(SQLITE_BIND_CHUNK)) {
            val placeholders = chunk.joinToString(",") { "?" }
            deleted += db.delete(TABLE_RAW_BATCH, "batchId IN ($placeholders)", chunk.toTypedArray())
        }
        return deleted
    }

    private fun readCandidateRows(db: SQLiteDatabase): List<RawCandidateRow> {
        val receipts = if (SqliteStorageLifecycle.hasTable(db, SqliteStorageLifecycle.TABLE_EXPORT_WATERMARK)) {
            SqliteStorageLifecycle.loadReceiptMap(db, PruningStore.RAW_OUTBOX)
        } else {
            emptyMap()
        }
        val out = ArrayList<RawCandidateRow>()
        db.rawQuery(
            """
            SELECT batchId, deviceId, capturedAt, deviceClockRef, wallClockRef, clockOffsetMs,
                   startTs, endTs, frameCount, byteSize, sha256Hex, syncedAt, family, LENGTH(framesBlob)
            FROM $TABLE_RAW_BATCH
            ORDER BY capturedAt ASC, batchId ASC
            """.trimIndent(),
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val meta = RawBatchMeta(
                    batchId = cursor.getString(0),
                    deviceId = cursor.getString(1),
                    capturedAt = cursor.getLong(2),
                    clockRef = ClockRef(device = cursor.getInt(3), wall = cursor.getInt(4)),
                    clockOffsetMs = cursor.getLong(5),
                    startTs = cursor.getLong(6),
                    endTs = cursor.getLong(7),
                    frameCount = cursor.getInt(8),
                    byteSize = cursor.getInt(9),
                    sha256Hex = cursor.getString(10) ?: "",
                    syncedAt = if (cursor.isNull(11)) null else cursor.getLong(11),
                    family = cursor.getString(12) ?: "whoop5",
                )
                val compressedBytes = cursor.getLong(13).coerceAtLeast(0L)
                val capturedAtMs = StorageLifecycleConstants.secondsToMillisChecked(meta.capturedAt)
                val receiptThrough = receipts[meta.batchId to meta.contentDigestSha256()]
                out.add(
                    RawCandidateRow(
                        batchId = meta.batchId,
                        capturedAtMs = capturedAtMs,
                        byteSize = meta.byteSize.toLong(),
                        compressedBytes = compressedBytes,
                        receiptThroughMs = receiptThrough,
                    ),
                )
            }
        }
        return out
    }

    private fun resolveEffectivePressure(
        requested: StoragePressureSnapshot,
        beforeReclaim: RawStorageAllocation,
        afterReclaim: RawStorageAllocation,
        attemptedReclaim: Boolean,
        refreshedFreeDiskBytes: Long? = null,
    ): StoragePressureSnapshot {
        val callerProvidedMeasuredStats = requested.rawReclaimableFreelistBytes > 0L ||
            requested.rawPhysicalFileBytes != requested.rawAllocatedBytes ||
            requested.rawAllocatedBytes == beforeReclaim.liveAllocatedBytes ||
            requested.rawAllocatedBytes == beforeReclaim.physicalFileBytes
        val effectiveFreeDiskBytes = refreshedFreeDiskBytes?.coerceAtLeast(0L) ?: requested.freeDiskBytes
        val belowFloor = effectiveFreeDiskBytes < requested.floorBytes
        val unshrinkableBelowFloor = belowFloor && (
            requested.rawPhysicalUnshrinkable ||
                unshrinkableLowDiskLatched ||
                (attemptedReclaim &&
                    afterReclaim.reclaimableFreelistBytes > 0L &&
                    afterReclaim.physicalFileBytes >= beforeReclaim.physicalFileBytes) ||
                (afterReclaim.autoVacuumMode == 0 && afterReclaim.reclaimableFreelistBytes > 0L)
            )
        return if (callerProvidedMeasuredStats) {
            requested.copy(
                freeDiskBytes = effectiveFreeDiskBytes,
                rawAllocatedBytes = afterReclaim.liveAllocatedBytes,
                rawPhysicalFileBytes = afterReclaim.physicalFileBytes,
                rawReclaimableFreelistBytes = afterReclaim.reclaimableFreelistBytes,
                rawPhysicalUnshrinkable = unshrinkableBelowFloor,
            )
        } else if (refreshedFreeDiskBytes != null || unshrinkableBelowFloor != requested.rawPhysicalUnshrinkable) {
            requested.copy(
                freeDiskBytes = effectiveFreeDiskBytes,
                rawPhysicalUnshrinkable = unshrinkableBelowFloor,
            )
        } else {
            requested
        }
    }

    private fun storageAllocationLocked(db: SQLiteDatabase): RawStorageAllocation {
        fun pragmaLong(pragma: String): Long = runCatching {
            db.rawQuery("PRAGMA $pragma", null).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
        }.getOrDefault(0L)

        val pageSize = pragmaLong("page_size").coerceAtLeast(0L)
        val pageCount = pragmaLong("page_count").coerceAtLeast(0L)
        val freelistCount = pragmaLong("freelist_count").coerceAtLeast(0L)
        val autoVacuumMode = pragmaLong("auto_vacuum").toInt()
        val liveCompressed = runCatching {
            db.rawQuery("SELECT COALESCE(SUM(LENGTH(framesBlob)), 0) FROM $TABLE_RAW_BATCH", null).use { c ->
                if (c.moveToFirst()) c.getLong(0).coerceAtLeast(0L) else 0L
            }
        }.getOrDefault(0L)
        val physicalFileBytes = SqliteMaintenance.measureDbFileBytes(dbFile.absolutePath).coerceAtLeast(0L)
        val walFile = java.io.File("${dbFile.absolutePath}-wal")
        val walFileBytes = if (walFile.exists()) walFile.length().coerceAtLeast(0L) else 0L
        val reclaimableFreelistBytes = (freelistCount * pageSize).coerceAtLeast(0L)
        val liveAllocatedBytes = if (physicalFileBytes > 0L) {
            (physicalFileBytes - reclaimableFreelistBytes).coerceAtLeast(0L)
        } else {
            liveCompressed
        }
        return RawStorageAllocation(
            physicalFileBytes = physicalFileBytes,
            liveAllocatedBytes = liveAllocatedBytes,
            reclaimableFreelistBytes = reclaimableFreelistBytes,
            liveCompressedPayloadBytes = liveCompressed,
            pageSize = pageSize,
            pageCount = pageCount,
            freelistCount = freelistCount,
            autoVacuumMode = autoVacuumMode,
            walFileBytes = walFileBytes,
        )
    }

    private fun reclaimPagesLocked(
        db: SQLiteDatabase,
        maxPages: Int,
        freeDiskBytes: Long,
    ): RawStorageAllocation {
        val safePages = maxPages.coerceAtLeast(1)
        val before = storageAllocationLocked(db)
        if (!db.inTransaction()) {
            try {
                if (before.autoVacuumMode == 2 && before.freelistCount > 0L) {
                    runCatching {
                        db.rawQuery("PRAGMA incremental_vacuum($safePages)", null).use { c ->
                            while (c.moveToNext()) Unit
                        }
                    }.onFailure {
                        runCatching { db.execSQL("PRAGMA incremental_vacuum($safePages)") }
                    }
                    runCatching {
                        db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
                    }
                } else if (
                    before.autoVacuumMode != 2 &&
                    before.freelistCount > 0L &&
                    allowFullVacuumReclaim &&
                    freeDiskBytes >= StorageLifecycleConstants.DISK_FLOOR_BYTES &&
                    before.physicalFileBytes <= BOUNDED_VACUUM_MAX_BYTES &&
                    before.physicalFileBytes * 2L <= freeDiskBytes
                ) {
                    db.execSQL("PRAGMA auto_vacuum = INCREMENTAL")
                    db.execSQL("VACUUM")
                    runCatching {
                        db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
                    }
                } else {
                    val walFile = java.io.File("${dbFile.absolutePath}-wal")
                    if (walFile.exists() && walFile.length() > 0L) {
                        runCatching {
                            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
                        }
                    }
                }
            } catch (full: SQLiteFullException) {
                storageExhaustedAdmissionBlock = true
            } catch (_: Throwable) {
                // Non-fatal reclamation failure leaves allocation measurement accurate for caller.
            }
        }
        return storageAllocationLocked(db)
    }

    private fun checkpointPassiveLocked(db: SQLiteDatabase) {
        passiveCheckpointCalls.incrementAndGet()
        db.rawQuery("PRAGMA wal_checkpoint(PASSIVE)", null).use { c ->
            c.moveToFirst()
        }
    }

    private fun readMetaList(cursor: Cursor): List<RawBatchMeta> {
        val out = ArrayList<RawBatchMeta>(cursor.count)
        while (cursor.moveToNext()) {
            out.add(
                RawBatchMeta(
                    batchId = cursor.getString(0),
                    deviceId = cursor.getString(1),
                    capturedAt = cursor.getLong(2),
                    clockRef = ClockRef(device = cursor.getInt(3), wall = cursor.getInt(4)),
                    clockOffsetMs = cursor.getLong(5),
                    startTs = cursor.getLong(6),
                    endTs = cursor.getLong(7),
                    frameCount = cursor.getInt(8),
                    byteSize = cursor.getInt(9),
                    sha256Hex = cursor.getString(10) ?: "",
                    syncedAt = if (cursor.isNull(11)) null else cursor.getLong(11),
                    family = cursor.getString(12) ?: "whoop5",
                ),
            )
        }
        return out
    }

    private class OpenHelper(context: Context, dbName: String) :
        StoreOpenHelper(context, dbName, DB_VERSION) {

        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            // Enable INCREMENTAL auto_vacuum on fresh DBs or Android-default FULL (1) DBs so
            // page reclamation runs in bounded PRAGMA incremental_vacuum(N) steps.
            val autoVacuum = runCatching {
                db.rawQuery("PRAGMA auto_vacuum", null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            }.getOrDefault(0)
            val pageCount = runCatching {
                db.rawQuery("PRAGMA page_count", null).use { c -> if (c.moveToFirst()) c.getLong(0) else 1L }
            }.getOrDefault(1L)
            if (pageCount == 0L || autoVacuum == 1) {
                runCatching {
                    db.rawQuery("PRAGMA auto_vacuum = INCREMENTAL", null).use { it.moveToFirst() }
                }.onFailure {
                    runCatching { db.execSQL("PRAGMA auto_vacuum = INCREMENTAL") }
                }
            }
            db.enableWriteAheadLogging()
            // NORMAL synchronous mode under WAL matches noop-core.sqlite: safe against app/process death. A phone
            // that dies can lose the last commits, which is why [enqueueRawBatch] syncs its own.
            db.execSQL(EVERYDAY_SYNC)
            db.rawQuery("PRAGMA wal_autocheckpoint = 1000", null).use { it.moveToFirst() }
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS $TABLE_RAW_BATCH (
                    batchId TEXT PRIMARY KEY NOT NULL,
                    deviceId TEXT NOT NULL,
                    capturedAt INTEGER NOT NULL,
                    deviceClockRef INTEGER NOT NULL,
                    wallClockRef INTEGER NOT NULL,
                    clockOffsetMs INTEGER NOT NULL,
                    startTs INTEGER NOT NULL,
                    endTs INTEGER NOT NULL,
                    frameCount INTEGER NOT NULL,
                    byteSize INTEGER NOT NULL,
                    sha256Hex TEXT NOT NULL,
                    family TEXT NOT NULL DEFAULT 'whoop5',
                    framesBlob BLOB NOT NULL,
                    syncedAt INTEGER
                )
                """.trimIndent(),
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_rawBatch_pending ON $TABLE_RAW_BATCH(syncedAt, capturedAt)",
            )
            ensureRecoveryProbeTable(db)
            SqliteStorageLifecycle.ensureTables(db, OWNED_STORES)
        }

        override fun onOpen(db: SQLiteDatabase) {
            super.onOpen(db)
            if (!db.isReadOnly) {
                ensureRecoveryProbeTable(db)
                SqliteStorageLifecycle.ensureTables(db, OWNED_STORES)
            }
        }

        private fun ensureRecoveryProbeTable(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS $TABLE_RECOVERY_PROBE (id INTEGER PRIMARY KEY CHECK(id = 1), probedAtMs INTEGER NOT NULL)",
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // Version 1 initial schema; additive lifecycle tables ensured in onOpen.
        }
    }

    companion object {
        const val DEFAULT_DB_NAME = "noop_raw_outbox.db"
        const val TABLE_RAW_BATCH = "rawBatch"
        internal const val TABLE_RECOVERY_PROBE = "_storage_recovery_probe"
        internal val OWNED_STORES: Set<PruningStore> = setOf(PruningStore.RAW_OUTBOX)
        private const val DB_VERSION = 1
        private const val EVERYDAY_SYNC = "PRAGMA synchronous = NORMAL"
        private const val SQLITE_BIND_CHUNK = 500
        private const val BOUNDED_VACUUM_MAX_BYTES: Long = 32L * 1024L * 1024L
        private val store = OneStore(DEFAULT_DB_NAME, ::OpenHelper)
    }
}

/**
 * Pure JVM in-memory [RawOutboxStore] backed by [RawOutboxCodec]. Runs the exact same pack,
 * raw-DEFLATE compression, SHA-256 verification, export-receipt gating, and bounded lifecycle
 * pruning semantics as [SqliteRawOutbox] without needing an Android Context.
 */
class InMemoryRawOutbox : RawOutboxStore {
    private data class Entry(
        val seq: Long,
        var meta: RawBatchMeta,
        val framesBlob: ByteArray,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private val receipts = LinkedHashMap<Triple<PruningStore, String, String>, ExportReceipt>()
    private val coverage = ArrayList<PruningCoverageRecord>()
    private val committedOps = LinkedHashMap<String, List<PruningCoverageRecord>>()
    private var nextSeq = 0L
    private val autoOpSeq = AtomicLong(0L)

    @Volatile
    var storageExhaustedAdmissionBlock: Boolean = false

    override val isStorageExhausted: Boolean
        get() = storageExhaustedAdmissionBlock

    override fun tryRecoverFromStorageExhaustion(
        freeDiskBytes: Long,
        floorBytes: Long,
        hardRawCapBytes: Long,
    ): Boolean = synchronized(lock) {
        if (!storageExhaustedAdmissionBlock) return@synchronized true
        if (freeDiskBytes < floorBytes) return@synchronized false
        if (allocatedDiskBytes() > hardRawCapBytes) return@synchronized false
        storageExhaustedAdmissionBlock = false
        true
    }

    override suspend fun enqueueRawBatch(meta: RawBatchMeta, frames: List<ByteArray>): RawBatchMeta =
        synchronized(lock) {
            if (storageExhaustedAdmissionBlock) {
                throw IOException("raw-outbox-storage-exhausted")
            }
            val packed = RawOutboxCodec.packFrames(frames)
            val computedSha = RawOutboxCodec.sha256Hex(packed)
            if (meta.sha256Hex.isNotEmpty() && !meta.sha256Hex.equals(computedSha, ignoreCase = true)) {
                throw IllegalArgumentException(
                    "RawBatchMeta sha256Hex mismatch for ${meta.batchId}: expected ${meta.sha256Hex}, computed $computedSha",
                )
            }
            val blob = RawOutboxCodec.zlibCompressWithLength(packed)
            val resolved = meta.copy(
                frameCount = if (meta.frameCount == 0 && frames.isNotEmpty()) frames.size else meta.frameCount,
                byteSize = if (meta.byteSize == 0 && frames.any { it.isNotEmpty() }) frames.sumOf { it.size } else meta.byteSize,
                sha256Hex = computedSha,
            )
            entries.putIfAbsent(resolved.batchId, Entry(++nextSeq, resolved, blob))
            entries.getValue(resolved.batchId).meta
        }

    override suspend fun rawFrames(batchId: String): List<ByteArray> = synchronized(lock) {
        val entry = entries[batchId] ?: return emptyList()
        val raw = RawOutboxCodec.zlibDecompressWithLength(entry.framesBlob)
        if (entry.meta.sha256Hex.isNotEmpty()) {
            val actualSha = RawOutboxCodec.sha256Hex(raw)
            if (!entry.meta.sha256Hex.equals(actualSha, ignoreCase = true)) {
                throw IOException("Raw outbox integrity check failed for batch $batchId")
            }
        }
        RawOutboxCodec.unpackFrames(raw)
    }

    override suspend fun pendingRawBatches(limit: Int): List<RawBatchMeta> = synchronized(lock) {
        if (limit <= 0) return emptyList()
        entries.values
            .filter { it.meta.syncedAt == null }
            .sortedWith(compareBy<Entry> { it.meta.capturedAt }.thenBy { it.seq })
            .take(limit)
            .map { it.meta }
    }

    override suspend fun markRawBatchSynced(batchId: String, at: Long) = synchronized(lock) {
        val entry = entries[batchId] ?: return
        if (entry.meta.syncedAt != null) return
        entry.meta = entry.meta.copy(syncedAt = at)
    }

    override fun recordExportReceipts(receipts: List<ExportReceipt>): Int = synchronized(lock) {
        var count = 0
        for (r in receipts) {
            if (r.store != PruningStore.RAW_OUTBOX) {
                throw StorageLifecycleException("receipt_store_not_owned_by_sidecar")
            }
            val key = Triple(r.store, r.rowKey, r.contentSha256)
            this.receipts.putIfAbsent(key, r)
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

    override fun allocatedDiskBytes(): Long = synchronized(lock) {
        entries.values.sumOf { it.framesBlob.size.toLong() }
    }

    override fun archivalGuardStatus(
        nowMs: Long,
        keepWindowSeconds: Long,
        maxRawBytes: Long,
        pressure: StoragePressureSnapshot,
    ): ArchivalGuardStatus = synchronized(lock) {
        buildRawPrunePlan(
            rows = candidateRowsLocked(),
            nowMs = nowMs,
            keepWindowSeconds = keepWindowSeconds,
            maxRawBytes = maxRawBytes,
            pressure = pressure,
            emergencyRecoveryTargetBytes = 0L,
            maxBatchVictims = StorageLifecycleConstants.DEFAULT_BOUNDED_PRUNE_LIMIT,
        ).guardStatus
    }

    override suspend fun pruneRaw(now: Long, keepWindowSeconds: Long, maxUnsyncedBytes: Long): Int {
        val nowMs = StorageLifecycleConstants.secondsToMillisChecked(now)
        val opId = "raw_prune:${nowMs}:${autoOpSeq.incrementAndGet()}"
        val pressure = StoragePressureSnapshot(
            freeDiskBytes = StorageLifecycleConstants.DISK_FLOOR_BYTES,
            rawAllocatedBytes = 0L,
            hardRawCapBytes = maxUnsyncedBytes.coerceAtLeast(0L),
        )
        return when (
            val result = pruneRawWithLifecycle(
                nowMs = nowMs,
                keepWindowSeconds = keepWindowSeconds,
                maxRawBytes = maxUnsyncedBytes,
                pressure = pressure,
                operationId = opId,
            )
        ) {
            is LifecyclePruneResult.Committed -> result.outcome.deletedCount.toInt()
            is LifecyclePruneResult.Blocked -> 0
            is LifecyclePruneResult.StorageFailure -> throw StorageLifecycleException(result.category)
        }
    }

    override suspend fun pruneRawWithLifecycle(
        nowMs: Long,
        keepWindowSeconds: Long,
        maxRawBytes: Long,
        pressure: StoragePressureSnapshot,
        operationId: String,
        emergencyRecoveryTargetBytes: Long,
        maxBatchVictims: Int,
        freeDiskBytesProvider: (() -> Long)?,
    ): LifecyclePruneResult = synchronized(lock) {
        if (operationId.isBlank()) {
            return@synchronized LifecyclePruneResult.StorageFailure(
                store = PruningStore.RAW_OUTBOX,
                operationId = operationId,
                category = "blank_operation_id",
            )
        }
        val existing = committedOps[operationId]
        if (existing != null) {
            val guard = buildRawPrunePlan(
                rows = candidateRowsLocked(),
                nowMs = nowMs,
                keepWindowSeconds = keepWindowSeconds,
                maxRawBytes = maxRawBytes,
                pressure = pressure,
                emergencyRecoveryTargetBytes = emergencyRecoveryTargetBytes,
                maxBatchVictims = maxBatchVictims,
            ).guardStatus
            return@synchronized LifecyclePruneResult.Committed(
                PruneOutcome(
                    store = PruningStore.RAW_OUTBOX,
                    operationId = operationId,
                    deletedCount = existing.sumOf { it.count },
                    coverageRecords = existing,
                    guardStatus = guard,
                    alreadyCommitted = true,
                ),
            )
        }

        val plan = buildRawPrunePlan(
            rows = candidateRowsLocked(),
            nowMs = nowMs,
            keepWindowSeconds = keepWindowSeconds,
            maxRawBytes = maxRawBytes,
            pressure = pressure,
            emergencyRecoveryTargetBytes = emergencyRecoveryTargetBytes,
            maxBatchVictims = maxBatchVictims,
        )
        if (plan.victimIds.isEmpty()) {
            return@synchronized if (
                plan.guardStatus is ArchivalGuardStatus.ArchivalRecommended ||
                pressure.isUnshrinkableAllocation
            ) {
                LifecyclePruneResult.Blocked(
                    store = PruningStore.RAW_OUTBOX,
                    operationId = operationId,
                    guardStatus = plan.guardStatus,
                )
            } else {
                LifecyclePruneResult.Committed(
                    PruneOutcome(
                        store = PruningStore.RAW_OUTBOX,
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
            if (entries.remove(id) != null) deleted++
        }
        coverage.addAll(plan.coverageRecords)
        committedOps[operationId] = plan.coverageRecords
        LifecyclePruneResult.Committed(
            PruneOutcome(
                store = PruningStore.RAW_OUTBOX,
                operationId = operationId,
                deletedCount = deleted,
                coverageRecords = plan.coverageRecords,
                guardStatus = plan.guardStatus,
            ),
        )
    }

    override suspend fun allBatches(): List<RawBatchMeta> = synchronized(lock) {
        entries.values
            .sortedWith(compareBy<Entry> { it.meta.capturedAt }.thenBy { it.seq })
            .map { it.meta }
    }

    override suspend fun batchMeta(batchId: String): RawBatchMeta? = synchronized(lock) {
        entries[batchId]?.meta
    }

    override fun runMaintenance(): DbMaintenanceResult = DbMaintenanceResult(
        dbName = "in_memory_raw_outbox",
        quickCheckOk = true,
        quickCheckMessage = "ok",
        walCheckpointed = true,
        optimized = true,
        sizeBytes = synchronized(lock) { entries.values.sumOf { it.framesBlob.size.toLong() } },
    )

    override suspend fun pruneDecodedAged(
        nowMs: Long,
        minAgeSeconds: Long,
        acquisitionExportHold: Boolean,
        maxBatchVictims: Int,
        operationId: String?,
    ): Int = synchronized(lock) {
        if (nowMs < 0L) throw StorageLifecycleException("invalid_now_ms")
        if (minAgeSeconds < 0L) throw StorageLifecycleException("invalid_keep_window")
        if (maxBatchVictims <= 0) throw StorageLifecycleException("invalid_max_batch_victims")
        if (acquisitionExportHold) return@synchronized 0

        val effectiveOpId = operationId?.takeIf { it.isNotBlank() }
            ?: "raw_decoded_prune:${nowMs}:${autoOpSeq.incrementAndGet()}"
        committedOps[effectiveOpId]?.let { existing ->
            return@synchronized existing.sumOf { it.count }.toInt()
        }

        val minAgeMs = StorageLifecycleConstants.secondsToMillisChecked(minAgeSeconds)
        val cutoffMs = nowMs - minAgeMs
        val victims = entries.values
            .asSequence()
            .filter { e ->
                e.meta.syncedAt != null &&
                    StorageLifecycleConstants.isLowercaseSha256Hex(e.meta.sha256Hex.lowercase()) &&
                    StorageLifecycleConstants.secondsToMillisChecked(e.meta.capturedAt) < cutoffMs
            }
            .sortedWith(compareBy<Entry> { it.meta.capturedAt }.thenBy { it.meta.batchId })
            .take(maxBatchVictims)
            .toList()
        if (victims.isEmpty()) return@synchronized 0
        var deleted = 0
        var minCapturedMs = Long.MAX_VALUE
        var maxCapturedMs = Long.MIN_VALUE
        for (entry in victims) {
            if (entries.remove(entry.meta.batchId) != null) {
                deleted++
                val tsMs = StorageLifecycleConstants.secondsToMillisChecked(entry.meta.capturedAt)
                if (tsMs < minCapturedMs) minCapturedMs = tsMs
                if (tsMs > maxCapturedMs) maxCapturedMs = tsMs
            }
        }
        if (deleted > 0) {
            val record = PruningCoverageRecord(
                store = PruningStore.RAW_OUTBOX,
                droppedFromMs = minCapturedMs,
                droppedToMs = maxCapturedMs,
                count = deleted.toLong(),
                reason = PruningReason.RETENTION_DECODED_AGE,
                prunedAtMs = nowMs,
                exportedThroughMs = null,
            )
            coverage.add(record)
            committedOps[effectiveOpId] = listOf(record)
        }
        deleted
    }

    private fun candidateRowsLocked(): List<RawCandidateRow> = entries.values.map { entry ->
        val meta = entry.meta
        val digest = meta.contentDigestSha256()
        val receipt = receipts[Triple(PruningStore.RAW_OUTBOX, meta.batchId, digest)]
        RawCandidateRow(
            batchId = meta.batchId,
            capturedAtMs = StorageLifecycleConstants.secondsToMillisChecked(meta.capturedAt),
            byteSize = meta.byteSize.toLong(),
            compressedBytes = entry.framesBlob.size.toLong(),
            receiptThroughMs = receipt?.exportedThroughMs,
        )
    }
}
