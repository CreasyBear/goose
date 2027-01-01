package com.noop.stability

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.StatFs
import com.noop.biohack.BiohackStore
import com.noop.ble.ledger.LinkLedgerStore
import com.noop.ble.offload.HighRateChunkArchive
import com.noop.ble.offload.HistoryOffloadLedger
import com.noop.ble.offload.SqliteHistoryOffloadLedger
import com.noop.data.ArchivalGuardStatus
import com.noop.data.LifecyclePruneResult
import com.noop.data.PruningCoverageRecord
import com.noop.data.PruningStore
import com.noop.data.StorageLifecycleConstants
import com.noop.data.StoragePressureSnapshot
import com.noop.data.raw.RawOutboxStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import com.noop.core.runCatchingCancellable

/**
 * Outcome of running SQLite WAL checkpoint, query-planner optimization, and integrity quick-check
 * against one local Goose database.
 */
data class DbMaintenanceResult(
    val dbName: String,
    val quickCheckOk: Boolean,
    val quickCheckMessage: String = if (quickCheckOk) "ok" else "failed",
    val walCheckpointed: Boolean = true,
    val optimized: Boolean = true,
    val sizeBytes: Long = 0L,
)

/**
 * Shared zero-duplication SQLite maintenance runner used by [com.noop.data.raw.SqliteRawOutbox],
 * [com.noop.ble.ledger.SqliteLinkLedger], and [com.noop.biohack.CoreBiohackStore] (`biohack.maintenance`).
 */
object SqliteMaintenance {
    fun run(db: SQLiteDatabase, dbName: String): DbMaintenanceResult {
        var walOk = false
        var optOk = false
        var quickOk = false
        var quickMsg = "unchecked"

        runCatching {
            db.rawQuery("PRAGMA optimize", null).use { it.moveToFirst() }
            optOk = true
        }.onFailure {
            runCatching {
                db.execSQL("PRAGMA optimize")
                optOk = true
            }
        }

        runCatching {
            val autoVacuum = db.rawQuery("PRAGMA auto_vacuum", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
            val freelist = db.rawQuery("PRAGMA freelist_count", null).use { c ->
                if (c.moveToFirst()) c.getLong(0) else 0L
            }
            if (autoVacuum == 2 && freelist > 0L) {
                val pages = StorageLifecycleConstants.DEFAULT_RECLAIM_MAX_PAGES
                runCatching {
                    db.rawQuery("PRAGMA incremental_vacuum($pages)", null).use { c ->
                        while (c.moveToNext()) Unit
                    }
                }.onFailure {
                    runCatching { db.execSQL("PRAGMA incremental_vacuum($pages)") }
                }
            }
        }

        runCatching {
            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            walOk = true
        }

        runCatching {
            val messages = ArrayList<String>()
            db.rawQuery("PRAGMA quick_check", null).use { cursor ->
                while (cursor.moveToNext()) {
                    messages.add(cursor.getString(0) ?: "")
                }
            }
            quickOk = messages.size == 1 && messages[0].equals("ok", ignoreCase = true)
            quickMsg = if (messages.isEmpty()) "empty quick_check" else messages.joinToString("; ")
        }.onFailure { err ->
            quickOk = false
            quickMsg = err.message ?: err.javaClass.simpleName
        }

        val sizeBytes = measureDbFileBytes(db.path)
        return DbMaintenanceResult(
            dbName = dbName,
            quickCheckOk = quickOk,
            quickCheckMessage = quickMsg,
            walCheckpointed = walOk,
            optimized = optOk,
            sizeBytes = sizeBytes,
        )
    }

    /** Sum main SQLite file plus `-wal` and `-shm` sidecars if present. */
    fun measureDbFileBytes(dbPath: String?): Long {
        if (dbPath.isNullOrBlank() || dbPath == ":memory:") return 0L
        return runCatching {
            val main = File(dbPath)
            val wal = File("$dbPath-wal")
            val shm = File("$dbPath-shm")
            (if (main.exists()) main.length() else 0L) +
                (if (wal.exists()) wal.length() else 0L) +
                (if (shm.exists()) shm.length() else 0L)
        }.getOrDefault(0L)
    }
}

/**
 * Outcome of sweeping stale temporary files under app cache (`cacheDir/logs/` and `cacheDir/xiaomi-*`).
 */
data class TempSweepResult(
    val deletedFiles: Int,
    val reclaimedBytes: Long,
)

/**
 * Outcome of bounded lossless >14d cold-tier compaction in `noop-core.sqlite`.
 */
data class ColdCompactionSummary(
    val hoursCompacted: Int = 0,
    val hotRowsDeleted: Int = 0,
    val compressedBytes: Long = 0L,
)

/**
 * Lightweight local health snapshot written to app-private `filesDir/goose_system_health.json`.
 *
 * Privacy invariant: strictly zero personal health rows, zero BLE MACs, and zero strap serials.
 */
data class SystemHealthSnapshot(
    val schemaVersion: Int = SCHEMA_VERSION,
    val capturedAtMs: Long,
    val rawOutboxPruned: Int,
    val linkLedgerPruned: Int,
    val tempFilesDeleted: Int,
    val tempBytesReclaimed: Long,
    val freeDiskBytes: Long,
    val diskFloorOk: Boolean,
    val dbResults: List<DbMaintenanceResult>,
    val allDbIntegrityOk: Boolean,
    val totalDbBytes: Long,
    val historyOffloadPruned: Int = 0,
    val archivalRequired: Boolean = false,
    val archivalGuardLevel: String = "clean",
    val pruneFailures: List<String> = emptyList(),
    val committedCoverageCount: Int = 0,
    val highRateFilesPruned: Int = 0,
    val highRateBytesReclaimed: Long = 0L,
    val coldHoursCompacted: Int = 0,
    val coldHotRowsDeleted: Int = 0,
    val coldCompressedBytes: Long = 0L,
) {
    fun toJson(): String {
        val root = JSONObject().apply {
            put("schemaVersion", schemaVersion)
            put("capturedAtMs", capturedAtMs)
            put("rawOutboxPruned", rawOutboxPruned)
            put("linkLedgerPruned", linkLedgerPruned)
            put("historyOffloadPruned", historyOffloadPruned)
            put("tempFilesDeleted", tempFilesDeleted)
            put("tempBytesReclaimed", tempBytesReclaimed)
            put("highRateFilesPruned", highRateFilesPruned)
            put("highRateBytesReclaimed", highRateBytesReclaimed)
            put("coldHoursCompacted", coldHoursCompacted)
            put("coldHotRowsDeleted", coldHotRowsDeleted)
            put("coldCompressedBytes", coldCompressedBytes)
            put("freeDiskBytes", freeDiskBytes)
            put("diskFloorOk", diskFloorOk)
            put("allDbIntegrityOk", allDbIntegrityOk)
            put("totalDbBytes", totalDbBytes)
            put("archivalRequired", archivalRequired)
            put("archivalGuardLevel", archivalGuardLevel)
            put("committedCoverageCount", committedCoverageCount)
            put(
                "pruneFailures",
                JSONArray().apply { pruneFailures.forEach { put(it) } },
            )
            put(
                "dbResults",
                JSONArray().apply {
                    dbResults.forEach { db ->
                        put(
                            JSONObject().apply {
                                put("dbName", db.dbName)
                                put("quickCheckOk", db.quickCheckOk)
                                put("quickCheckMessage", db.quickCheckMessage)
                                put("walCheckpointed", db.walCheckpointed)
                                put("optimized", db.optimized)
                                put("sizeBytes", db.sizeBytes)
                            },
                        )
                    }
                },
            )
        }
        return root.toString(2)
    }

    companion object {
        const val SCHEMA_VERSION = 1

        fun fromJson(json: String): SystemHealthSnapshot {
            val root = JSONObject(json)
            val arr = root.optJSONArray("dbResults") ?: JSONArray()
            val dbs = buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        DbMaintenanceResult(
                            dbName = o.getString("dbName"),
                            quickCheckOk = o.getBoolean("quickCheckOk"),
                            quickCheckMessage = o.optString("quickCheckMessage", ""),
                            walCheckpointed = o.optBoolean("walCheckpointed", true),
                            optimized = o.optBoolean("optimized", true),
                            sizeBytes = o.optLong("sizeBytes", 0L),
                        ),
                    )
                }
            }
            val failuresArr = root.optJSONArray("pruneFailures") ?: JSONArray()
            val failures = buildList(failuresArr.length()) {
                for (i in 0 until failuresArr.length()) add(failuresArr.getString(i))
            }
            return SystemHealthSnapshot(
                schemaVersion = root.optInt("schemaVersion", SCHEMA_VERSION),
                capturedAtMs = root.getLong("capturedAtMs"),
                rawOutboxPruned = root.optInt("rawOutboxPruned", 0),
                linkLedgerPruned = root.optInt("linkLedgerPruned", 0),
                tempFilesDeleted = root.optInt("tempFilesDeleted", 0),
                tempBytesReclaimed = root.optLong("tempBytesReclaimed", 0L),
                freeDiskBytes = root.optLong("freeDiskBytes", 0L),
                diskFloorOk = root.optBoolean("diskFloorOk", true),
                dbResults = dbs,
                allDbIntegrityOk = root.optBoolean("allDbIntegrityOk", dbs.all { it.quickCheckOk }),
                totalDbBytes = root.optLong("totalDbBytes", dbs.sumOf { it.sizeBytes }),
                historyOffloadPruned = root.optInt("historyOffloadPruned", 0),
                archivalRequired = root.optBoolean("archivalRequired", false),
                archivalGuardLevel = root.optString("archivalGuardLevel", "clean"),
                pruneFailures = failures,
                committedCoverageCount = root.optInt("committedCoverageCount", 0),
                highRateFilesPruned = root.optInt("highRateFilesPruned", 0),
                highRateBytesReclaimed = root.optLong("highRateBytesReclaimed", 0L),
                coldHoursCompacted = root.optInt("coldHoursCompacted", 0),
                coldHotRowsDeleted = root.optInt("coldHotRowsDeleted", 0),
                coldCompressedBytes = root.optLong("coldCompressedBytes", 0L),
            )
        }
    }
}

/**
 * Read-only preflight archival guard summary across owned stores (Codex §5.1).
 */
data class MaintenanceArchivalGuardSummary(
    val overall: ArchivalGuardStatus,
    val perStore: Map<PruningStore, ArchivalGuardStatus>,
    val pressure: StoragePressureSnapshot,
) {
    val archivalRequired: Boolean get() = overall.archivalRequired
}

/**
 * Rich result of one [GooseMaintenanceEngine.runWithLifecycle] pass exposing preflight guard,
 * per-store typed prune results (never swallowing exceptions into 0), and committed coverage.
 */
data class MaintenanceRunResult(
    val snapshot: SystemHealthSnapshot,
    val preflightGuard: MaintenanceArchivalGuardSummary,
    val rawPruneResult: LifecyclePruneResult,
    val linkPruneResult: LifecyclePruneResult,
    val offloadPruneResult: LifecyclePruneResult?,
    val committedCoverage: List<PruningCoverageRecord>,
)

/**
 * Pure, testable daily self-healing maintenance engine for Goose (Item #24).
 *
 * Orchestrates:
 * 1. [RawOutboxStore.pruneRaw] (30d synced retention + 256 MB cap) + WAL truncate & quick-check.
 * 2. [LinkLedgerStore.pruneOldRecords] (2,000 records / 90d cap) + WAL truncate & quick-check.
 *    The prune is of link rows only: `firmwareCapability` lives in the same file, is keyed per firmware
 *    rather than per link, and is kept.
 * 3. [BiohackStore.runMaintenance] (WAL truncate, optimize, quick-check).
 * 4. Stale temporary file sweep in `cacheDir/logs/` and `cacheDir/xiaomi-*` older than 7 days, plus
 *    `cacheDir/core-backup/export-*` staging older than 1 day
 *    (never touches `filesDir`, live SQLite DBs, or `.noopbak` files).
 * 5. Free disk floor check (`>= 200 MB`) and atomic local snapshot persistence to
 *    `filesDir/goose_system_health.json` (zero personal health rows, zero MACs/serials).
 */
object GooseMaintenanceEngine {
    const val DEFAULT_RAW_KEEP_WINDOW_SECONDS: Long = 30L * 86_400L
    const val DEFAULT_RAW_MAX_UNSYNCED_BYTES: Long = StorageLifecycleConstants.HARD_RAW_CAP_BYTES
    const val DEFAULT_LEDGER_MAX_RECORDS: Int = 2_000
    const val DEFAULT_LEDGER_MAX_AGE_MS: Long = 90L * 86_400_000L
    const val DEFAULT_TEMP_MAX_AGE_MS: Long = 7L * 86_400_000L
    /** F9: leftover backup-export staging under `cacheDir/core-backup/` is swept after one day. */
    const val EXPORT_STAGING_MAX_AGE_MS: Long = 86_400_000L
    const val MIN_FREE_DISK_BYTES: Long = StorageLifecycleConstants.DISK_FLOOR_BYTES
    const val CRITICAL_FREE_DISK_BYTES: Long = 50L * 1024L * 1024L
    const val HEALTH_SNAPSHOT_FILE: String = "goose_system_health.json"

    private val PROTECTED_SUFFIXES = listOf(".db", ".sqlite", ".sqlite-wal", ".sqlite-shm", ".db-wal", ".db-shm", ".noopbak")

    /**
     * Read-only archival guard preflight across all owned stores BEFORE any destructive work.
     */
    fun evaluateArchivalGuard(
        nowMs: Long,
        rawOutbox: RawOutboxStore,
        linkLedger: LinkLedgerStore,
        historyOffloadLedger: HistoryOffloadLedger? = null,
        freeDiskBytes: Long,
        rawAllocatedBytes: Long? = null,
        rawKeepWindowSeconds: Long = DEFAULT_RAW_KEEP_WINDOW_SECONDS,
        rawMaxUnsyncedBytes: Long = DEFAULT_RAW_MAX_UNSYNCED_BYTES,
        ledgerMaxRecords: Int = DEFAULT_LEDGER_MAX_RECORDS,
        ledgerMaxAgeMs: Long = DEFAULT_LEDGER_MAX_AGE_MS,
        rawPhysicalUnshrinkable: Boolean = false,
    ): MaintenanceArchivalGuardSummary {
        val alloc = if (rawAllocatedBytes == null) rawOutbox.storageAllocation() else null
        val liveRawBytes = (rawAllocatedBytes ?: alloc!!.liveAllocatedBytes).coerceAtLeast(0L)
        val physicalRawBytes = (alloc?.physicalFileBytes ?: liveRawBytes).coerceAtLeast(0L)
        val freelistBytes = (alloc?.reclaimableFreelistBytes ?: 0L).coerceAtLeast(0L)
        val safeFreeBytes = freeDiskBytes.coerceAtLeast(0L)
        val unshrinkableLowDisk = rawPhysicalUnshrinkable || (
            safeFreeBytes < MIN_FREE_DISK_BYTES &&
                alloc != null &&
                alloc.autoVacuumMode == 0 &&
                freelistBytes > 0L
            )
        val pressure = StoragePressureSnapshot(
            freeDiskBytes = safeFreeBytes,
            rawAllocatedBytes = liveRawBytes,
            floorBytes = MIN_FREE_DISK_BYTES,
            hardRawCapBytes = rawMaxUnsyncedBytes.coerceAtLeast(0L),
            rawPhysicalFileBytes = physicalRawBytes,
            rawReclaimableFreelistBytes = freelistBytes,
            rawPhysicalUnshrinkable = unshrinkableLowDisk,
        )
        val perStore = LinkedHashMap<PruningStore, ArchivalGuardStatus>()
        perStore[PruningStore.RAW_OUTBOX] = rawOutbox.archivalGuardStatus(
            nowMs = nowMs,
            keepWindowSeconds = rawKeepWindowSeconds,
            maxRawBytes = rawMaxUnsyncedBytes,
            pressure = pressure,
        )
        perStore[PruningStore.LINK_LEDGER] = linkLedger.archivalGuardStatus(
            nowMs = nowMs,
            maxRecords = ledgerMaxRecords,
            maxAgeMs = ledgerMaxAgeMs,
            pressure = pressure,
        )
        if (historyOffloadLedger != null) {
            perStore[PruningStore.HISTORY_OFFLOAD_ATTEMPT] = historyOffloadLedger.archivalGuardStatus(
                nowMs = nowMs,
                maxAttempts = ledgerMaxRecords,
                maxAgeMs = ledgerMaxAgeMs,
                pressure = pressure,
            )
        }
        return MaintenanceArchivalGuardSummary(
            overall = aggregateGuardStatus(perStore.values, pressure),
            perStore = perStore,
            pressure = pressure,
        )
    }

    suspend fun run(
        nowMs: Long,
        rawOutbox: RawOutboxStore,
        linkLedger: LinkLedgerStore,
        /** Null while the dose journal does not open: everything else is still looked after. */
        biohackStore: BiohackStore?,
        cacheDir: File,
        filesDir: File,
        freeDiskBytesProvider: () -> Long = { availableDiskBytes(filesDir) },
        extraDbBytesProvider: () -> Long = { measureCoreDbBytes(filesDir) },
        coreIntegrityProvider: () -> DbMaintenanceResult? = { null },
        coldCompactionProvider: () -> ColdCompactionSummary? = { null },
        rawKeepWindowSeconds: Long = DEFAULT_RAW_KEEP_WINDOW_SECONDS,
        rawMaxUnsyncedBytes: Long = DEFAULT_RAW_MAX_UNSYNCED_BYTES,
        ledgerMaxRecords: Int = DEFAULT_LEDGER_MAX_RECORDS,
        ledgerMaxAgeMs: Long = DEFAULT_LEDGER_MAX_AGE_MS,
        tempMaxAgeMs: Long = DEFAULT_TEMP_MAX_AGE_MS,
        historyOffloadLedger: HistoryOffloadLedger? = null,
        rawAllocatedBytesProvider: (() -> Long)? = null,
        acquisitionExportHold: Boolean = false,
        rawDecodedKeepWindowSeconds: Long = RawOutboxStore.DECODED_AUTO_PRUNE_AGE_SECONDS,
    ): SystemHealthSnapshot = runWithLifecycle(
        nowMs = nowMs,
        rawOutbox = rawOutbox,
        linkLedger = linkLedger,
        biohackStore = biohackStore,
        cacheDir = cacheDir,
        filesDir = filesDir,
        freeDiskBytesProvider = freeDiskBytesProvider,
        extraDbBytesProvider = extraDbBytesProvider,
        coreIntegrityProvider = coreIntegrityProvider,
        coldCompactionProvider = coldCompactionProvider,
        rawKeepWindowSeconds = rawKeepWindowSeconds,
        rawMaxUnsyncedBytes = rawMaxUnsyncedBytes,
        ledgerMaxRecords = ledgerMaxRecords,
        ledgerMaxAgeMs = ledgerMaxAgeMs,
        tempMaxAgeMs = tempMaxAgeMs,
        historyOffloadLedger = historyOffloadLedger,
        rawAllocatedBytesProvider = rawAllocatedBytesProvider,
        acquisitionExportHold = acquisitionExportHold,
        rawDecodedKeepWindowSeconds = rawDecodedKeepWindowSeconds,
    ).snapshot

    suspend fun runWithLifecycle(
        nowMs: Long,
        rawOutbox: RawOutboxStore,
        linkLedger: LinkLedgerStore,
        /** Null while the dose journal does not open: everything else is still looked after. */
        biohackStore: BiohackStore?,
        cacheDir: File,
        filesDir: File,
        freeDiskBytesProvider: () -> Long = { availableDiskBytes(filesDir) },
        extraDbBytesProvider: () -> Long = { measureCoreDbBytes(filesDir) },
        coreIntegrityProvider: () -> DbMaintenanceResult? = { null },
        coldCompactionProvider: () -> ColdCompactionSummary? = { null },
        rawKeepWindowSeconds: Long = DEFAULT_RAW_KEEP_WINDOW_SECONDS,
        rawMaxUnsyncedBytes: Long = DEFAULT_RAW_MAX_UNSYNCED_BYTES,
        ledgerMaxRecords: Int = DEFAULT_LEDGER_MAX_RECORDS,
        ledgerMaxAgeMs: Long = DEFAULT_LEDGER_MAX_AGE_MS,
        tempMaxAgeMs: Long = DEFAULT_TEMP_MAX_AGE_MS,
        historyOffloadLedger: HistoryOffloadLedger? = null,
        rawAllocatedBytesProvider: (() -> Long)? = null,
        operationIdPrefix: String = "maint:$nowMs",
        acquisitionExportHold: Boolean = true,
        rawDecodedKeepWindowSeconds: Long = RawOutboxStore.DECODED_AUTO_PRUNE_AGE_SECONDS,
    ): MaintenanceRunResult {
        // 1. Sweep eligible disposable cache & bounded high-rate sidecar archive FIRST, reclaim raw
        //    freelist pages if present, then re-sample actual disk & live raw allocation AFTER
        //    reclamation and BEFORE any store pruning.
        val tempSweep = sweepStaleTempFiles(cacheDir = cacheDir, nowMs = nowMs, maxAgeMs = tempMaxAgeMs)
        val highRatePrune = runCatchingCancellable {
            HighRateChunkArchive.prune(
                root = File(filesDir, HighRateChunkArchive.DIRECTORY_NAME),
                nowMs = nowMs,
            )
        }.getOrDefault(HighRateChunkArchive.Companion.PruneResult(0, 0L, 0L))
        var preFreeBytes = runCatchingCancellable { freeDiskBytesProvider() }.getOrDefault(0L).coerceAtLeast(0L)
        var rawPhysicalUnshrinkable = false
        if (rawAllocatedBytesProvider == null) {
            runCatchingCancellable {
                val initial = rawOutbox.storageAllocation()
                if (initial.reclaimableFreelistBytes > 0L || initial.walFileBytes > 0L) {
                    val afterReclaim = rawOutbox.reclaimPages(freeDiskBytes = preFreeBytes)
                    preFreeBytes = runCatchingCancellable { freeDiskBytesProvider() }.getOrDefault(preFreeBytes).coerceAtLeast(0L)
                    if (preFreeBytes < MIN_FREE_DISK_BYTES &&
                        afterReclaim.reclaimableFreelistBytes > 0L &&
                        afterReclaim.physicalFileBytes >= initial.physicalFileBytes
                    ) {
                        rawPhysicalUnshrinkable = true
                    }
                }
            }
        }
        val preRawAllocatedOverride = rawAllocatedBytesProvider?.let { provider ->
            runCatchingCancellable { provider() }.getOrDefault(0L).coerceAtLeast(0L)
        }

        val preflightGuard = evaluateArchivalGuard(
            nowMs = nowMs,
            rawOutbox = rawOutbox,
            linkLedger = linkLedger,
            historyOffloadLedger = historyOffloadLedger,
            freeDiskBytes = preFreeBytes,
            rawAllocatedBytes = preRawAllocatedOverride,
            rawKeepWindowSeconds = rawKeepWindowSeconds,
            rawMaxUnsyncedBytes = rawMaxUnsyncedBytes,
            ledgerMaxRecords = ledgerMaxRecords,
            ledgerMaxAgeMs = ledgerMaxAgeMs,
            rawPhysicalUnshrinkable = rawPhysicalUnshrinkable,
        )
        val prePressure = preflightGuard.pressure

        // 2. Bounded lifecycle-guarded store pruning (never swallow exceptions into 0!).
        val rawPruneResult = try {
            rawOutbox.pruneRawWithLifecycle(
                nowMs = nowMs,
                keepWindowSeconds = rawKeepWindowSeconds,
                maxRawBytes = rawMaxUnsyncedBytes,
                pressure = prePressure,
                operationId = "$operationIdPrefix:raw_outbox",
                freeDiskBytesProvider = freeDiskBytesProvider,
            )
        } catch (t: Throwable) {
            LifecyclePruneResult.StorageFailure(
                store = PruningStore.RAW_OUTBOX,
                operationId = "$operationIdPrefix:raw_outbox",
                category = "prune_exception",
            )
        }
        // Safe 7-day automatic reclamation of decoded & SHA-256-verified raw outbox chunks
        // (active on devices via GooseMaintenanceEngine.run unless acquisitionExportHold is set).
        val decodedCoverageBeforeCount = if (!acquisitionExportHold) {
            runCatchingCancellable { rawOutbox.pruningCoverage().size }.getOrDefault(0)
        } else {
            0
        }
        val rawDecodedPruned = if (!acquisitionExportHold) {
            runCatchingCancellable {
                rawOutbox.pruneDecodedAged(
                    nowMs = nowMs,
                    minAgeSeconds = rawDecodedKeepWindowSeconds,
                    acquisitionExportHold = false,
                    operationId = "$operationIdPrefix:raw_outbox_decoded",
                )
            }.getOrDefault(0)
        } else {
            0
        }
        val rawDecodedCoverage: List<PruningCoverageRecord> = if (rawDecodedPruned > 0) {
            runCatchingCancellable {
                rawOutbox.pruningCoverage().drop(decodedCoverageBeforeCount)
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val rawMaint = runCatchingCancellable { rawOutbox.runMaintenance() }.getOrElse { err ->
            DbMaintenanceResult(
                dbName = "noop_raw_outbox.db",
                quickCheckOk = false,
                quickCheckMessage = err.message ?: err.javaClass.simpleName,
                walCheckpointed = false,
                optimized = false,
            )
        }

        // Recheck disk pressure after raw prune+maintenance, attempt verified recovery if exhausted.
        val postRawFreeBytes = runCatchingCancellable { freeDiskBytesProvider() }.getOrDefault(preFreeBytes).coerceAtLeast(0L)
        if (rawOutbox.isStorageExhausted) {
            runCatchingCancellable {
                rawOutbox.tryRecoverFromStorageExhaustion(
                    freeDiskBytes = postRawFreeBytes,
                    floorBytes = MIN_FREE_DISK_BYTES,
                    hardRawCapBytes = rawMaxUnsyncedBytes.coerceAtLeast(0L),
                )
            }
        }
        val postRawAlloc = if (rawAllocatedBytesProvider == null) {
            runCatchingCancellable { rawOutbox.storageAllocation() }.getOrNull()
        } else {
            null
        }
        val postRawAllocated = rawAllocatedBytesProvider?.let { provider ->
            runCatchingCancellable { provider() }.getOrDefault(prePressure.rawAllocatedBytes).coerceAtLeast(0L)
        } ?: postRawAlloc?.liveAllocatedBytes ?: prePressure.rawAllocatedBytes
        val ledgerPressure = StoragePressureSnapshot(
            freeDiskBytes = postRawFreeBytes,
            rawAllocatedBytes = postRawAllocated,
            floorBytes = MIN_FREE_DISK_BYTES,
            hardRawCapBytes = rawMaxUnsyncedBytes.coerceAtLeast(0L),
            rawPhysicalFileBytes = postRawAlloc?.physicalFileBytes ?: postRawAllocated,
            rawReclaimableFreelistBytes = postRawAlloc?.reclaimableFreelistBytes ?: 0L,
        )

        val linkPruneResult = try {
            linkLedger.pruneWithLifecycle(
                nowMs = nowMs,
                maxRecords = ledgerMaxRecords,
                maxAgeMs = ledgerMaxAgeMs,
                pressure = ledgerPressure,
                operationId = "$operationIdPrefix:link_ledger",
            )
        } catch (_: Throwable) {
            LifecyclePruneResult.StorageFailure(
                store = PruningStore.LINK_LEDGER,
                operationId = "$operationIdPrefix:link_ledger",
                category = "prune_exception",
            )
        }
        val ledgerMaint = runCatchingCancellable { linkLedger.runMaintenance() }.getOrElse { err ->
            DbMaintenanceResult(
                dbName = "noop_link_ledger.db",
                quickCheckOk = false,
                quickCheckMessage = err.message ?: err.javaClass.simpleName,
                walCheckpointed = false,
                optimized = false,
            )
        }

        val biohackMaint = runCatchingCancellable {
            biohackStore?.runMaintenance() ?: DbMaintenanceResult(
                dbName = "goose_biohack.sqlite",
                quickCheckOk = false,
                quickCheckMessage = "the dose journal does not open",
                walCheckpointed = false,
                optimized = false,
            )
        }.getOrElse { err ->
            DbMaintenanceResult(
                dbName = "goose_biohack.sqlite",
                quickCheckOk = false,
                quickCheckMessage = err.message ?: err.javaClass.simpleName,
                walCheckpointed = false,
                optimized = false,
            )
        }

        val coldCompaction = runCatchingCancellable { coldCompactionProvider() }.getOrNull() ?: ColdCompactionSummary()

        val coreMaint = runCatchingCancellable { coreIntegrityProvider() }.getOrElse { err ->
            DbMaintenanceResult(
                dbName = "noop-core.sqlite",
                quickCheckOk = false,
                quickCheckMessage = err.message ?: err.javaClass.simpleName,
                walCheckpointed = false,
                optimized = false,
                sizeBytes = measureCoreDbBytes(filesDir),
            )
        }

        val offloadPruneResult = if (historyOffloadLedger != null) {
            try {
                historyOffloadLedger.pruneWithLifecycle(
                    nowMs = nowMs,
                    maxAttempts = ledgerMaxRecords,
                    maxAgeMs = ledgerMaxAgeMs,
                    pressure = ledgerPressure,
                    operationId = "$operationIdPrefix:history_offload",
                )
            } catch (_: Throwable) {
                LifecyclePruneResult.StorageFailure(
                    store = PruningStore.HISTORY_OFFLOAD_ATTEMPT,
                    operationId = "$operationIdPrefix:history_offload",
                    category = "prune_exception",
                )
            }
        } else {
            null
        }
        val offloadMaint = if (historyOffloadLedger != null) {
            runCatchingCancellable { historyOffloadLedger.runMaintenance() }.getOrElse { err ->
                DbMaintenanceResult(
                    dbName = SqliteHistoryOffloadLedger.DEFAULT_DB_NAME,
                    quickCheckOk = false,
                    quickCheckMessage = err.message ?: err.javaClass.simpleName,
                    walCheckpointed = false,
                    optimized = false,
                )
            }
        } else {
            null
        }

        val allPruneResults = listOfNotNull(rawPruneResult, linkPruneResult, offloadPruneResult)
        val pruneFailures = ArrayList<String>()
        val committedCoverage = ArrayList<PruningCoverageRecord>()
        for (res in allPruneResults) {
            when (res) {
                is LifecyclePruneResult.Committed -> committedCoverage.addAll(res.outcome.coverageRecords)
                is LifecyclePruneResult.Blocked -> Unit
                is LifecyclePruneResult.StorageFailure -> {
                    pruneFailures.add("${res.store.wireName}:${res.category}")
                    res.committedOutcome?.let { committedCoverage.addAll(it.coverageRecords) }
                }
            }
        }
        committedCoverage.addAll(rawDecodedCoverage)

        fun committedCount(res: LifecyclePruneResult?): Int = when (res) {
            is LifecyclePruneResult.Committed -> res.outcome.deletedCount.toInt()
            is LifecyclePruneResult.StorageFailure -> res.committedOutcome?.deletedCount?.toInt() ?: 0
            is LifecyclePruneResult.Blocked, null -> 0
        }

        val finalFreeBytes = runCatchingCancellable { freeDiskBytesProvider() }.getOrDefault(postRawFreeBytes).coerceAtLeast(0L)
        val dbResults = buildList {
            add(rawMaint)
            add(ledgerMaint)
            if (offloadMaint != null) add(offloadMaint)
            add(biohackMaint)
            if (coreMaint != null) add(coreMaint)
        }
        val extraDbBytes = if (coreMaint != null) 0L else runCatchingCancellable { extraDbBytesProvider() }.getOrDefault(0L).coerceAtLeast(0L)
        val snapshot = SystemHealthSnapshot(
            capturedAtMs = nowMs,
            rawOutboxPruned = committedCount(rawPruneResult) + rawDecodedPruned,
            linkLedgerPruned = committedCount(linkPruneResult),
            tempFilesDeleted = tempSweep.deletedFiles,
            tempBytesReclaimed = tempSweep.reclaimedBytes,
            freeDiskBytes = finalFreeBytes,
            diskFloorOk = finalFreeBytes >= MIN_FREE_DISK_BYTES,
            dbResults = dbResults,
            allDbIntegrityOk = dbResults.all { it.quickCheckOk } && pruneFailures.isEmpty(),
            totalDbBytes = dbResults.sumOf { it.sizeBytes.coerceAtLeast(0L) } + extraDbBytes,
            historyOffloadPruned = committedCount(offloadPruneResult),
            archivalRequired = preflightGuard.archivalRequired,
            archivalGuardLevel = preflightGuard.overall.wireLevel,
            pruneFailures = pruneFailures,
            committedCoverageCount = committedCoverage.size,
            highRateFilesPruned = highRatePrune.deletedFiles,
            highRateBytesReclaimed = highRatePrune.reclaimedBytes,
            coldHoursCompacted = coldCompaction.hoursCompacted,
            coldHotRowsDeleted = coldCompaction.hotRowsDeleted,
            coldCompressedBytes = coldCompaction.compressedBytes,
        )
        writeSnapshot(filesDir, snapshot)
        return MaintenanceRunResult(
            snapshot = snapshot,
            preflightGuard = preflightGuard,
            rawPruneResult = rawPruneResult,
            linkPruneResult = linkPruneResult,
            offloadPruneResult = offloadPruneResult,
            committedCoverage = committedCoverage.sortedWith(PruningCoverageRecord.CANONICAL_COMPARATOR),
        )
    }

    private fun aggregateGuardStatus(
        statuses: Collection<ArchivalGuardStatus>,
        pressure: StoragePressureSnapshot,
    ): ArchivalGuardStatus {
        val hardWarnings = statuses.filterIsInstance<ArchivalGuardStatus.HardCapWarning>()
        if (hardWarnings.isNotEmpty() || pressure.isRawHardPressure) {
            var rows = 0L
            var bytes = 0L
            var oldest: Long? = null
            for (s in statuses) {
                when (s) {
                    is ArchivalGuardStatus.HardCapWarning -> {
                        rows += s.unexportedRows
                        bytes += s.bytes
                        if (s.oldestTs != null && (oldest == null || s.oldestTs < oldest)) oldest = s.oldestTs
                    }
                    is ArchivalGuardStatus.ArchivalRecommended -> {
                        rows += s.unexportedRows
                        bytes += s.bytes
                        if (oldest == null || s.oldestTs < oldest) oldest = s.oldestTs
                    }
                    ArchivalGuardStatus.Clean -> Unit
                }
            }
            return ArchivalGuardStatus.HardCapWarning(
                unexportedRows = rows,
                oldestTs = oldest,
                bytes = bytes,
                freeDiskBytes = pressure.freeDiskBytes,
                hardRawCapBytes = pressure.hardRawCapBytes,
            )
        }
        val recommended = statuses.filterIsInstance<ArchivalGuardStatus.ArchivalRecommended>()
        if (recommended.isNotEmpty()) {
            return ArchivalGuardStatus.ArchivalRecommended(
                unexportedRows = recommended.sumOf { it.unexportedRows },
                oldestTs = recommended.minOf { it.oldestTs },
                bytes = recommended.sumOf { it.bytes },
            )
        }
        return ArchivalGuardStatus.Clean
    }

    /**
     * Sweep ONLY stale temp files in `cacheDir/logs/` and `cacheDir/xiaomi-*` older than [maxAgeMs], and backup
     * export staging `cacheDir/core-backup/export-*` older than [EXPORT_STAGING_MAX_AGE_MS].
     *
     * Safety invariants:
     * - Never scans or deletes outside `cacheDir/logs/`, `cacheDir/xiaomi-*` and `cacheDir/core-backup/export-*`.
     * - Never deletes `.db`, `.sqlite`, `-wal`, `-shm`, or `.noopbak` files even if placed inside cache, except
     *   export staging copies under `core-backup/export-*`.
     * - Never touches `filesDir`.
     */
    fun sweepStaleTempFiles(
        cacheDir: File,
        nowMs: Long,
        maxAgeMs: Long = DEFAULT_TEMP_MAX_AGE_MS,
    ): TempSweepResult {
        if (!cacheDir.exists() || !cacheDir.isDirectory) return TempSweepResult(0, 0L)
        val cutoffMs = nowMs - maxAgeMs.coerceAtLeast(0L)
        var deleted = 0
        var reclaimed = 0L

        fun isProtected(file: File): Boolean {
            val lower = file.name.lowercase()
            return PROTECTED_SUFFIXES.any { lower.endsWith(it) }
        }

        fun sweepTree(target: File, deleteRootDirIfEmpty: Boolean) {
            if (!target.exists()) return
            if (target.isFile) {
                if (!isProtected(target) && target.lastModified() < cutoffMs) {
                    val len = target.length().coerceAtLeast(0L)
                    if (target.delete()) {
                        deleted++
                        reclaimed += len
                    }
                }
                return
            }
            if (target.isDirectory) {
                val children = target.listFiles() ?: return
                for (child in children) {
                    sweepTree(child, deleteRootDirIfEmpty = true)
                }
                if (deleteRootDirIfEmpty && target.listFiles()?.isEmpty() == true && target.lastModified() < cutoffMs) {
                    target.delete()
                }
            }
        }

        // 1. Stale files inside cacheDir/logs/ (keep the logs directory itself)
        val logsDir = File(cacheDir, "logs")
        if (logsDir.exists() && logsDir.isDirectory) {
            sweepTree(logsDir, deleteRootDirIfEmpty = false)
        }

        // 2. Stale cacheDir/xiaomi-* files or directories
        val cacheChildren = cacheDir.listFiles() ?: emptyArray()
        for (child in cacheChildren) {
            if (child.name.startsWith("xiaomi-")) {
                sweepTree(child, deleteRootDirIfEmpty = true)
            }
        }

        // 3. F9: `cacheDir/core-backup/export-*` staging a process death left behind mid-export (`CoreBackup`
        // removes it in `finally` otherwise). A copy, never the live store, so the protected suffixes do not apply;
        // a day is far past any real export. Restore staging (`import.noopbak`, `restored-*`) is never matched.
        val exportCutoffMs = nowMs - EXPORT_STAGING_MAX_AGE_MS
        File(cacheDir, "core-backup").listFiles()?.forEach { staged ->
            if (!staged.name.startsWith("export-") || staged.lastModified() >= exportCutoffMs) return@forEach
            val files = staged.walkBottomUp().filter { it.isFile }.toList()
            val bytes = files.sumOf { it.length().coerceAtLeast(0L) }
            if (staged.deleteRecursively()) {
                deleted += files.size
                reclaimed += bytes
            }
        }

        return TempSweepResult(deletedFiles = deleted, reclaimedBytes = reclaimed)
    }

    fun writeSnapshot(filesDir: File, snapshot: SystemHealthSnapshot) {
        runCatching {
            if (!filesDir.exists()) filesDir.mkdirs()
            val target = File(filesDir, HEALTH_SNAPSHOT_FILE)
            val tmp = File(filesDir, "$HEALTH_SNAPSHOT_FILE.tmp")
            tmp.writeText(snapshot.toJson(), Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(snapshot.toJson(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    fun readSnapshot(filesDir: File): SystemHealthSnapshot? = runCatching {
        val target = File(filesDir, HEALTH_SNAPSHOT_FILE)
        if (!target.exists() || !target.isFile) return@runCatching null
        SystemHealthSnapshot.fromJson(target.readText(Charsets.UTF_8))
    }.getOrNull()

    fun measureCoreDbBytes(filesDir: File): Long =
        SqliteMaintenance.measureDbFileBytes(File(filesDir, "core/noop-core.sqlite").absolutePath)

    fun measureAllKnownDbBytes(context: Context): Long {
        val app = context.applicationContext
        val core = measureCoreDbBytes(app.filesDir)
        val raw = SqliteMaintenance.measureDbFileBytes(app.getDatabasePath("noop_raw_outbox.db").absolutePath)
        val ledger = SqliteMaintenance.measureDbFileBytes(app.getDatabasePath("noop_link_ledger.db").absolutePath)
        val offload = SqliteMaintenance.measureDbFileBytes(
            app.getDatabasePath(SqliteHistoryOffloadLedger.DEFAULT_DB_NAME).absolutePath,
        )
        val biohack = SqliteMaintenance.measureDbFileBytes(app.getDatabasePath("goose_biohack.sqlite").absolutePath)
        return core + raw + ledger + offload + biohack
    }

    fun availableDiskBytes(dir: File): Long = runCatching {
        if (!dir.exists()) dir.mkdirs()
        StatFs(dir.absolutePath).availableBytes
    }.getOrDefault(0L)
}
