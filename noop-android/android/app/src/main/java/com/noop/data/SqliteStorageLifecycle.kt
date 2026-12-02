package com.noop.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteFullException
import com.noop.ble.ledger.SqliteLinkLedger
import com.noop.ble.offload.SqliteHistoryOffloadLedger
import com.noop.data.raw.SqliteRawOutbox
import java.io.File
import java.util.UUID

/**
 * Internal persisted coverage row carrying a stable [originEventId] across backup/restore replays.
 * [originEventId] is strictly internal and is NEVER projected into the 7-field public manifest.
 */
internal data class PersistedCoverageRow(
    val originEventId: String,
    val record: PruningCoverageRecord,
)

/**
 * Android SQLite lifecycle DDL, `BEGIN IMMEDIATE` transaction helpers, append-only
 * `pruning_coverage` read/write helpers, and `export_watermark` receipt persistence shared across
 * the three Kotlin-owned sidecars (`noop_raw_outbox.db`, `noop_link_ledger.db`,
 * `noop_history_offload.db`).
 *
 * Never touches `noop-core.sqlite` or bumps existing sidecar `user_version` numbers so read-only
 * version checks (`hasCurrentAcquisitionLedger`) remain 100% compatible.
 */
object SqliteStorageLifecycle {
    const val TABLE_PRUNING_COVERAGE = "pruning_coverage"
    const val TABLE_EXPORT_WATERMARK = "export_watermark"
    private const val COL_ORIGIN_EVENT_ID = "origin_event_id"

    /**
     * Optional test-only path guard: invoked before any sidecar lifecycle DB open so L12 can
     * prove no lifecycle write/open-for-write ever targets `noop-core.sqlite`.
     */
    @Volatile
    internal var pathOpenObserver: ((path: String, writable: Boolean) -> Unit)? = null

    /**
     * Additive, idempotent lifecycle table + append-only trigger creation for one owning sidecar.
     * Safe to invoke from both `onCreate` and writable `onOpen` without modifying `user_version`
     * or altering existing rows.
     */
    fun ensureTables(db: SQLiteDatabase, allowedStores: Set<PruningStore>) {
        if (db.isReadOnly) return
        pathOpenObserver?.invoke(db.path.orEmpty(), true)
        require(allowedStores.isNotEmpty()) { "allowedStores must not be empty" }
        val storeListSql = allowedStores.sortedBy { it.wireName }.joinToString(",") { "'${it.wireName}'" }

        val coverageTableSql = """
            CREATE TABLE IF NOT EXISTS $TABLE_PRUNING_COVERAGE (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                operation_id TEXT NOT NULL CHECK(typeof(operation_id) = 'text' AND length(trim(operation_id)) > 0),
                part INTEGER NOT NULL CHECK(typeof(part) = 'integer' AND part >= 0),
                store TEXT NOT NULL CHECK(store IN ($storeListSql)),
                dropped_from INTEGER NOT NULL CHECK(typeof(dropped_from) = 'integer' AND dropped_from >= 0),
                dropped_to INTEGER NOT NULL CHECK(typeof(dropped_to) = 'integer' AND dropped_to >= dropped_from),
                count INTEGER NOT NULL CHECK(typeof(count) = 'integer' AND count > 0),
                reason TEXT NOT NULL CHECK(reason IN (
                    'retention_age','retention_row_cap','retention_byte_cap_exported',
                    'retention_decoded_age',
                    'emergency_disk_floor_exported','emergency_disk_floor_unexported',
                    'chunk_detail_fold','restore_replace_exported'
                )),
                pruned_at_ms INTEGER NOT NULL CHECK(typeof(pruned_at_ms) = 'integer' AND pruned_at_ms >= 0),
                exported_through_ms INTEGER,
                origin_event_id TEXT,
                UNIQUE(operation_id, part),
                CHECK(
                    (exported_through_ms IS NULL AND reason IN ('emergency_disk_floor_unexported','chunk_detail_fold','retention_decoded_age'))
                    OR
                    (typeof(exported_through_ms) = 'integer'
                     AND exported_through_ms >= dropped_to
                     AND reason NOT IN ('emergency_disk_floor_unexported','chunk_detail_fold','retention_decoded_age'))
                )
            )
            """.trimIndent()
        // Upgrade pre-existing sidecar pruning_coverage CHECK constraints in place without bumping user_version.
        if (PruningStore.RAW_OUTBOX in allowedStores && hasTable(db, TABLE_PRUNING_COVERAGE)) {
            val existingDdl = db.rawQuery(
                "SELECT sql FROM sqlite_master WHERE type = 'table' AND name = ?",
                arrayOf(TABLE_PRUNING_COVERAGE),
            ).use { c -> if (c.moveToFirst()) c.getString(0).orEmpty() else "" }
            if (existingDdl.isNotEmpty() && !existingDdl.contains("'retention_decoded_age'")) {
                db.beginTransaction()
                try {
                    val hasOriginCol = hasColumn(db, TABLE_PRUNING_COVERAGE, COL_ORIGIN_EVENT_ID)
                    db.execSQL("DROP TRIGGER IF EXISTS pruning_coverage_no_update")
                    db.execSQL("DROP TRIGGER IF EXISTS pruning_coverage_no_delete")
                    db.execSQL("ALTER TABLE $TABLE_PRUNING_COVERAGE RENAME TO _pruning_coverage_old")
                    db.execSQL(coverageTableSql)
                    if (hasOriginCol) {
                        db.execSQL(
                            """
                            INSERT INTO $TABLE_PRUNING_COVERAGE (
                                id, operation_id, part, store, dropped_from, dropped_to,
                                count, reason, pruned_at_ms, exported_through_ms, $COL_ORIGIN_EVENT_ID
                            )
                            SELECT id, operation_id, part, store, dropped_from, dropped_to,
                                   count, reason, pruned_at_ms, exported_through_ms, $COL_ORIGIN_EVENT_ID
                            FROM _pruning_coverage_old
                            """.trimIndent(),
                        )
                    } else {
                        db.execSQL(
                            """
                            INSERT INTO $TABLE_PRUNING_COVERAGE (
                                id, operation_id, part, store, dropped_from, dropped_to,
                                count, reason, pruned_at_ms, exported_through_ms
                            )
                            SELECT id, operation_id, part, store, dropped_from, dropped_to,
                                   count, reason, pruned_at_ms, exported_through_ms
                            FROM _pruning_coverage_old
                            """.trimIndent(),
                        )
                    }
                    db.execSQL("DROP TABLE _pruning_coverage_old")
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS idx_pruning_coverage_op ON $TABLE_PRUNING_COVERAGE(operation_id, part)",
                    )
                    db.execSQL(
                        "CREATE UNIQUE INDEX IF NOT EXISTS idx_pruning_coverage_origin ON $TABLE_PRUNING_COVERAGE($COL_ORIGIN_EVENT_ID) WHERE $COL_ORIGIN_EVENT_ID IS NOT NULL",
                    )
                    db.execSQL(
                        """
                        CREATE TRIGGER IF NOT EXISTS pruning_coverage_no_update
                        BEFORE UPDATE ON $TABLE_PRUNING_COVERAGE BEGIN
                            SELECT RAISE(ABORT, 'pruning_coverage is append-only');
                        END
                        """.trimIndent(),
                    )
                    db.execSQL(
                        """
                        CREATE TRIGGER IF NOT EXISTS pruning_coverage_no_delete
                        BEFORE DELETE ON $TABLE_PRUNING_COVERAGE BEGIN
                            SELECT RAISE(ABORT, 'pruning_coverage is append-only');
                        END
                        """.trimIndent(),
                    )
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
        }
        db.execSQL(coverageTableSql)
        if (!hasColumn(db, TABLE_PRUNING_COVERAGE, COL_ORIGIN_EVENT_ID)) {
            db.execSQL("ALTER TABLE $TABLE_PRUNING_COVERAGE ADD COLUMN $COL_ORIGIN_EVENT_ID TEXT")
        }
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_pruning_coverage_op ON $TABLE_PRUNING_COVERAGE(operation_id, part)",
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_pruning_coverage_origin ON $TABLE_PRUNING_COVERAGE($COL_ORIGIN_EVENT_ID) WHERE $COL_ORIGIN_EVENT_ID IS NOT NULL",
        )
        db.execSQL(
            """
            CREATE TRIGGER IF NOT EXISTS pruning_coverage_no_update
            BEFORE UPDATE ON $TABLE_PRUNING_COVERAGE BEGIN
                SELECT RAISE(ABORT, 'pruning_coverage is append-only');
            END
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TRIGGER IF NOT EXISTS pruning_coverage_no_delete
            BEFORE DELETE ON $TABLE_PRUNING_COVERAGE BEGIN
                SELECT RAISE(ABORT, 'pruning_coverage is append-only');
            END
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_EXPORT_WATERMARK (
                store TEXT NOT NULL CHECK(store IN ($storeListSql)),
                row_key TEXT NOT NULL CHECK(typeof(row_key) = 'text' AND length(trim(row_key)) > 0),
                content_sha256 TEXT NOT NULL CHECK(typeof(content_sha256) = 'text' AND length(content_sha256) = 64),
                exported_through_ms INTEGER NOT NULL CHECK(typeof(exported_through_ms) = 'integer' AND exported_through_ms >= 0),
                exported_at_ms INTEGER NOT NULL CHECK(typeof(exported_at_ms) = 'integer' AND exported_at_ms >= 0),
                export_id TEXT NOT NULL CHECK(typeof(export_id) = 'text' AND length(trim(export_id)) > 0),
                PRIMARY KEY(store, row_key, content_sha256)
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_export_watermark_lookup ON $TABLE_EXPORT_WATERMARK(store, row_key)",
        )
    }

    /**
     * Runs [block] inside a SQLite `BEGIN IMMEDIATE` transaction (`beginTransactionNonExclusive` on
     * Android's SQLiteDatabase) after asserting crash-safe durability (`PRAGMA synchronous >= NORMAL`
     * under WAL mode matching `noop-core.sqlite`, or `>= FULL` in non-WAL rollback journal mode).
     */
    fun <T> inImmediateTransaction(db: SQLiteDatabase, block: () -> T): T {
        pathOpenObserver?.invoke(db.path.orEmpty(), true)
        check(!db.inTransaction()) { "Nested BEGIN IMMEDIATE transaction is forbidden" }
        db.beginTransactionNonExclusive()
        try {
            val sync = db.rawQuery("PRAGMA synchronous", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
            val minSync = if (db.isWriteAheadLoggingEnabled) 1 else 2
            if (sync < minSync) {
                throw StorageLifecycleException("insufficient_sqlite_durability")
            }
            val result = block()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Checks if [operationId] already committed coverage rows; returns them if present so retry
     * after post-commit interruption is strictly idempotent.
     */
    fun committedCoverageForOperation(
        db: SQLiteDatabase,
        operationId: String,
        allowedStores: Set<PruningStore>,
    ): List<PruningCoverageRecord> {
        if (operationId.isBlank()) throw StorageLifecycleException("blank_operation_id")
        return db.rawQuery(
            """
            SELECT store, dropped_from, dropped_to, count, reason, pruned_at_ms, exported_through_ms
            FROM $TABLE_PRUNING_COVERAGE
            WHERE operation_id = ?
            ORDER BY part ASC, id ASC
            """.trimIndent(),
            arrayOf(operationId),
        ).use { cursor -> readValidatedCoverageCursor(cursor, allowedStores) }
    }

    /**
     * Inserts validated coverage records inside an already-active `BEGIN IMMEDIATE` transaction.
     */
    fun insertCoverageRecords(
        db: SQLiteDatabase,
        operationId: String,
        records: List<PruningCoverageRecord>,
        allowedStores: Set<PruningStore>,
        startPart: Int = 0,
    ) {
        if (operationId.isBlank()) throw StorageLifecycleException("blank_operation_id")
        for ((offset, record) in records.withIndex()) {
            if (record.store !in allowedStores) {
                throw StorageLifecycleException("store_not_owned_by_sidecar")
            }
            val values = ContentValues().apply {
                put("operation_id", operationId)
                put("part", startPart + offset)
                put("store", record.store.wireName)
                put("dropped_from", record.droppedFromMs)
                put("dropped_to", record.droppedToMs)
                put("count", record.count)
                put("reason", record.reason.wireName)
                put("pruned_at_ms", record.prunedAtMs)
                if (record.exportedThroughMs != null) {
                    put("exported_through_ms", record.exportedThroughMs)
                } else {
                    putNull("exported_through_ms")
                }
                put(COL_ORIGIN_EVENT_ID, "evt:${UUID.randomUUID()}")
            }
            db.insertOrThrow(TABLE_PRUNING_COVERAGE, null, values)
        }
    }

    /**
     * Inserts idempotent export membership receipts inside an already-active `BEGIN IMMEDIATE` tx.
     */
    fun insertExportReceipts(
        db: SQLiteDatabase,
        receipts: List<ExportReceipt>,
        allowedStores: Set<PruningStore>,
    ): Int {
        var insertedOrPresent = 0
        for (receipt in receipts) {
            if (receipt.store !in allowedStores) {
                throw StorageLifecycleException("receipt_store_not_owned_by_sidecar")
            }
            val values = ContentValues().apply {
                put("store", receipt.store.wireName)
                put("row_key", receipt.rowKey)
                put("content_sha256", receipt.contentSha256)
                put("exported_through_ms", receipt.exportedThroughMs)
                put("exported_at_ms", receipt.exportedAtMs)
                put("export_id", receipt.exportId)
            }
            db.insertWithOnConflict(TABLE_EXPORT_WATERMARK, null, values, SQLiteDatabase.CONFLICT_IGNORE)
            insertedOrPresent++
        }
        return insertedOrPresent
    }

    /**
     * Loads exact `(row_key, content_sha256) -> max(exported_through_ms)` receipt map for [store]
     * inside the active transaction.
     */
    fun loadReceiptMap(
        db: SQLiteDatabase,
        store: PruningStore,
    ): Map<Pair<String, String>, Long> {
        val out = HashMap<Pair<String, String>, Long>()
        db.rawQuery(
            """
            SELECT row_key, content_sha256, exported_through_ms
            FROM $TABLE_EXPORT_WATERMARK
            WHERE store = ?
            """.trimIndent(),
            arrayOf(store.wireName),
        ).use { c ->
            while (c.moveToNext()) {
                val key = c.getString(0)
                val sha = c.getString(1)
                val ts = c.getLong(2)
                val pair = key to sha
                val prev = out[pair]
                if (prev == null || ts > prev) out[pair] = ts
            }
        }
        return out
    }

    fun readAllExportReceipts(db: SQLiteDatabase, allowedStores: Set<PruningStore>): List<ExportReceipt> {
        if (!hasTable(db, TABLE_EXPORT_WATERMARK)) return emptyList()
        val out = ArrayList<ExportReceipt>()
        db.rawQuery(
            """
            SELECT store, row_key, content_sha256, exported_through_ms, exported_at_ms, export_id
            FROM $TABLE_EXPORT_WATERMARK
            ORDER BY store ASC, row_key ASC, content_sha256 ASC
            """.trimIndent(),
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val store = PruningStore.fromWireName(c.getString(0))
                if (store !in allowedStores) throw StorageLifecycleException("unexpected_receipt_store")
                out.add(
                    ExportReceipt(
                        store = store,
                        rowKey = c.getString(1),
                        contentSha256 = c.getString(2),
                        exportedThroughMs = c.getLong(3),
                        exportedAtMs = c.getLong(4),
                        exportId = c.getString(5),
                    ),
                )
            }
        }
        return out
    }

    fun readCoverageRecords(db: SQLiteDatabase, allowedStores: Set<PruningStore>): List<PruningCoverageRecord> {
        if (!hasTable(db, TABLE_PRUNING_COVERAGE)) return emptyList()
        return db.rawQuery(
            """
            SELECT store, dropped_from, dropped_to, count, reason, pruned_at_ms, exported_through_ms
            FROM $TABLE_PRUNING_COVERAGE
            ORDER BY id ASC
            """.trimIndent(),
            null,
        ).use { c -> readValidatedCoverageCursor(c, allowedStores) }
    }

    /**
     * Reads committed `pruning_coverage` rows along with their stable internal [origin_event_id]
     * so backup/restore replays are strictly idempotent without collapsing distinct events that
     * share identical 7-field public projections.
     */
    internal fun readCoverageRowsWithOrigin(
        db: SQLiteDatabase,
        allowedStores: Set<PruningStore>,
    ): List<PersistedCoverageRow> {
        if (!hasTable(db, TABLE_PRUNING_COVERAGE)) return emptyList()
        val hasOrigin = hasColumn(db, TABLE_PRUNING_COVERAGE, COL_ORIGIN_EVENT_ID)
        val sql = if (hasOrigin) {
            """
            SELECT store, dropped_from, dropped_to, count, reason, pruned_at_ms, exported_through_ms,
                   operation_id, part, $COL_ORIGIN_EVENT_ID
            FROM $TABLE_PRUNING_COVERAGE
            ORDER BY id ASC
            """.trimIndent()
        } else {
            """
            SELECT store, dropped_from, dropped_to, count, reason, pruned_at_ms, exported_through_ms,
                   operation_id, part
            FROM $TABLE_PRUNING_COVERAGE
            ORDER BY id ASC
            """.trimIndent()
        }
        return db.rawQuery(sql, null).use { cursor ->
            val out = ArrayList<PersistedCoverageRow>()
            while (cursor.moveToNext()) {
                val record = readOneValidatedCoverageRow(cursor, allowedStores)
                val opId = cursor.getString(7)
                val part = cursor.getInt(8)
                val origin = if (hasOrigin && !cursor.isNull(9)) {
                    cursor.getString(9).takeIf { it.isNotBlank() }
                } else {
                    null
                } ?: "legacy:$opId:$part"
                out.add(PersistedCoverageRow(originEventId = origin, record = record))
            }
            out
        }
    }

    /**
     * Replays staged coverage rows into [db] inside an active `BEGIN IMMEDIATE` transaction,
     * skipping any row whose [PersistedCoverageRow.originEventId] already exists in [db].
     */
    internal fun replayRestoredCoverageRows(
        db: SQLiteDatabase,
        rows: List<PersistedCoverageRow>,
        allowedStores: Set<PruningStore>,
    ): Int {
        var inserted = 0
        for (row in rows) {
            val cov = row.record
            if (cov.store !in allowedStores) {
                throw StorageLifecycleException("store_not_owned_by_sidecar")
            }
            val alreadyPresent = db.rawQuery(
                """
                SELECT 1 FROM $TABLE_PRUNING_COVERAGE
                WHERE $COL_ORIGIN_EVENT_ID = ?
                   OR ($COL_ORIGIN_EVENT_ID IS NULL AND ('legacy:' || operation_id || ':' || part) = ?)
                LIMIT 1
                """.trimIndent(),
                arrayOf(row.originEventId, row.originEventId),
            ).use { it.moveToFirst() }
            if (alreadyPresent) continue

            val values = ContentValues().apply {
                put("operation_id", "restored:${row.originEventId}")
                put("part", 0)
                put("store", cov.store.wireName)
                put("dropped_from", cov.droppedFromMs)
                put("dropped_to", cov.droppedToMs)
                put("count", cov.count)
                put("reason", cov.reason.wireName)
                put("pruned_at_ms", cov.prunedAtMs)
                if (cov.exportedThroughMs != null) put("exported_through_ms", cov.exportedThroughMs)
                else putNull("exported_through_ms")
                put(COL_ORIGIN_EVENT_ID, row.originEventId)
            }
            val rowId = db.insertWithOnConflict(
                TABLE_PRUNING_COVERAGE,
                null,
                values,
                SQLiteDatabase.CONFLICT_IGNORE,
            )
            if (rowId != -1L) inserted++
        }
        return inserted
    }

    /**
     * Reads actual committed `pruning_coverage` rows from an existing sidecar file in read-only mode.
     *
     * - Absent file legitimately contributes `emptyList()`.
     * - Existing file lacking the additive table (pre-migration) contributes `emptyList()`.
     * - Existing unreadable/corrupt file or malformed row FAILS LOUDLY with [StorageLifecycleException]
     *   (never silently substituting `[]`).
     */
    fun readCoverageFromDatabaseFile(
        dbFile: File,
        allowedStores: Set<PruningStore>,
    ): List<PruningCoverageRecord> {
        if (!dbFile.exists()) return emptyList()
        pathOpenObserver?.invoke(dbFile.absolutePath, false)
        return try {
            SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                readCoverageRecords(db, allowedStores)
            }
        } catch (e: StorageLifecycleException) {
            throw e
        } catch (_: Exception) {
            throw StorageLifecycleException("coverage_store_unreadable")
        }
    }

    /**
     * Reads and canonically sorts actual committed `pruning_coverage` rows across all three owned
     * sidecar files. Preserves distinct duplicate-shape records.
     */
    fun readAllSidecarCoverage(
        rawDbFile: File,
        linkDbFile: File,
        offloadDbFile: File,
    ): List<PruningCoverageRecord> {
        val all = ArrayList<PruningCoverageRecord>()
        all.addAll(readCoverageFromDatabaseFile(rawDbFile, setOf(PruningStore.RAW_OUTBOX)))
        all.addAll(readCoverageFromDatabaseFile(linkDbFile, setOf(PruningStore.LINK_LEDGER)))
        all.addAll(
            readCoverageFromDatabaseFile(
                offloadDbFile,
                setOf(PruningStore.HISTORY_OFFLOAD_ATTEMPT, PruningStore.HISTORY_OFFLOAD_CHUNK),
            ),
        )
        return all.sortedWith(PruningCoverageRecord.CANONICAL_COMPARATOR)
    }

    fun readAllSidecarCoverage(context: Context): List<PruningCoverageRecord> {
        val app = context.applicationContext
        return readAllSidecarCoverage(
            rawDbFile = app.getDatabasePath(SqliteRawOutbox.DEFAULT_DB_NAME),
            linkDbFile = app.getDatabasePath(SqliteLinkLedger.DEFAULT_DB_NAME),
            offloadDbFile = app.getDatabasePath(SqliteHistoryOffloadLedger.DEFAULT_DB_NAME),
        )
    }

    fun classifyWriteFailure(error: Throwable): String = when (error) {
        is StorageLifecycleException -> error.category
        is SQLiteFullException -> "storage_exhausted"
        else -> {
            val msg = error.message.orEmpty().lowercase()
            if (msg.contains("full") || msg.contains("enospc") || msg.contains("no space")) {
                "storage_exhausted"
            } else {
                "sqlite_write_failed"
            }
        }
    }

    fun hasTable(db: SQLiteDatabase, tableName: String): Boolean =
        db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1",
            arrayOf(tableName),
        ).use { it.moveToFirst() }

    private fun hasColumn(db: SQLiteDatabase, tableName: String, columnName: String): Boolean =
        db.rawQuery("PRAGMA table_info($tableName)", null).use { c ->
            while (c.moveToNext()) {
                if (c.getString(1) == columnName) return@use true
            }
            false
        }

    private fun readValidatedCoverageCursor(
        cursor: Cursor,
        allowedStores: Set<PruningStore>,
    ): List<PruningCoverageRecord> {
        val out = ArrayList<PruningCoverageRecord>()
        while (cursor.moveToNext()) {
            out.add(readOneValidatedCoverageRow(cursor, allowedStores))
        }
        return out
    }

    private fun readOneValidatedCoverageRow(
        cursor: Cursor,
        allowedStores: Set<PruningStore>,
    ): PruningCoverageRecord {
        if (cursor.getType(0) != Cursor.FIELD_TYPE_STRING ||
            cursor.getType(1) != Cursor.FIELD_TYPE_INTEGER ||
            cursor.getType(2) != Cursor.FIELD_TYPE_INTEGER ||
            cursor.getType(3) != Cursor.FIELD_TYPE_INTEGER ||
            cursor.getType(4) != Cursor.FIELD_TYPE_STRING ||
            cursor.getType(5) != Cursor.FIELD_TYPE_INTEGER ||
            (cursor.getType(6) != Cursor.FIELD_TYPE_NULL && cursor.getType(6) != Cursor.FIELD_TYPE_INTEGER)
        ) {
            throw StorageLifecycleException("malformed_coverage_record")
        }
        val store = PruningStore.fromWireName(cursor.getString(0))
        if (store !in allowedStores) {
            throw StorageLifecycleException("unexpected_coverage_store")
        }
        val reason = PruningReason.fromWireName(cursor.getString(4))
        val exportedThrough = if (cursor.isNull(6)) null else cursor.getLong(6)
        return PruningCoverageRecord(
            store = store,
            droppedFromMs = cursor.getLong(1),
            droppedToMs = cursor.getLong(2),
            count = cursor.getLong(3),
            reason = reason,
            prunedAtMs = cursor.getLong(5),
            exportedThroughMs = exportedThrough,
        )
    }
}
