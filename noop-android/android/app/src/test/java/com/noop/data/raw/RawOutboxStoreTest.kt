package com.noop.data.raw

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.noop.ble.ClockRef
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.UUID

/**
 * Storage and pruning parity tests for [SqliteRawOutbox] and [InMemoryRawOutbox], mirroring
 * `RawOutboxTests.swift` and `PruneTests.swift` plus persistence-across-reopen and tamper checks
 * (issue #65).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class RawOutboxStoreTest {

    private val frames = listOf(
        byteArrayOf(0xAA.toByte(), 0x18, 0x00, 0xFF.toByte(), 0x28, 0x02, 0x0F, 0x01, 0x02, 0x03),
        byteArrayOf(0xAA.toByte(), 0x0C, 0x00, 0xFC.toByte(), 0x24, 0x24, 0x03, 0x0A),
        byteArrayOf(), // empty frame must survive the round-trip
    )

    private fun meta(
        id: String,
        capturedAt: Long = 5000L,
        byteSize: Int = frames.sumOf { it.size },
        frameCount: Int = frames.size,
    ) = RawBatchMeta(
        batchId = id,
        deviceId = "dev1",
        clockRef = ClockRef(device = 31538447, wall = 1736365593),
        clockOffsetMs = (1736365593L - 31538447L) * 1000L + 250L,
        capturedAt = capturedAt,
        startTs = 1736365593L,
        endTs = 1736365600L,
        frameCount = frameCount,
        byteSize = byteSize,
        family = "whoop5",
    )

    private fun freshSqlite(): Pair<String, SqliteRawOutbox> {
        val dbName = "test_raw_outbox_${UUID.randomUUID()}.db"
        return dbName to SqliteRawOutbox(RuntimeEnvironment.getApplication(), dbName)
    }

    private fun runAgainstBothStores(block: suspend (RawOutboxStore) -> Unit) = runBlocking {
        val (_, sqlite) = freshSqlite()
        try {
            block(sqlite)
        } finally {
            sqlite.close()
        }
        block(InMemoryRawOutbox())
    }

    @Test
    fun enqueueThenRawFramesRoundTrips() = runAgainstBothStores { store ->
        val stored = store.enqueueRawBatch(meta("b1"), frames)
        assertEquals(64, stored.sha256Hex.length)
        val got = store.rawFrames("b1")
        assertEquals(frames.size, got.size)
        for (i in frames.indices) assertArrayEquals("frame[$i]", frames[i], got[i])
    }

    @Test
    fun rawFramesUnknownBatchIsEmpty() = runAgainstBothStores { store ->
        assertTrue(store.rawFrames("nope").isEmpty())
    }

    @Test
    fun pendingExcludesSyncedAndRespectsLimitAndOrder() = runAgainstBothStores { store ->
        store.enqueueRawBatch(meta("old", capturedAt = 100), frames)
        store.enqueueRawBatch(meta("mid", capturedAt = 200), frames)
        store.enqueueRawBatch(meta("new", capturedAt = 300), frames)
        store.markRawBatchSynced("mid", at = 999L)

        val pending = store.pendingRawBatches(limit = 10)
        assertEquals(listOf("old", "new"), pending.map { it.batchId })

        val limited = store.pendingRawBatches(limit = 1)
        assertEquals(listOf("old"), limited.map { it.batchId })
    }

    @Test
    fun metaRoundTripsThroughPendingWithAllFields() = runAgainstBothStores { store ->
        val input = meta("b1")
        val stored = store.enqueueRawBatch(input, frames)
        val pending = store.pendingRawBatches(limit = 10)
        assertEquals(1, pending.size)
        assertEquals(stored, pending[0])
        assertEquals(input.clockOffsetMs, pending[0].clockOffsetMs)
        assertEquals(input.clockRef, pending[0].clockRef)
        assertEquals(RawOutboxCodec.sha256Hex(RawOutboxCodec.packFrames(frames)), pending[0].sha256Hex)
    }

    @Test
    fun duplicateBatchIdIsIdempotentOnConflictDoNothing() = runAgainstBothStores { store ->
        store.enqueueRawBatch(meta("dup", capturedAt = 100), frames)
        store.enqueueRawBatch(meta("dup", capturedAt = 999), listOf(byteArrayOf(0x01, 0x02)))
        val got = store.rawFrames("dup")
        assertEquals(frames.size, got.size)
        assertArrayEquals(frames[0], got[0])
        assertEquals(100L, store.batchMeta("dup")!!.capturedAt)
    }

    @Test
    fun prunePolicy1AgedSyncedAndPolicy2OldestByteCap() = runAgainstBothStores { store ->
        // Policy 1: aged batch with verified export receipt is pruned; fresh exported and unexported are kept.
        val aged = store.enqueueRawBatch(meta("aged", capturedAt = 10, byteSize = 100), frames)
        val fresh = store.enqueueRawBatch(meta("fresh", capturedAt = 20, byteSize = 100), frames)
        store.enqueueRawBatch(meta("unsynced", capturedAt = 30, byteSize = 100), frames)
        store.markRawBatchSynced("aged", at = 1000L)
        store.markRawBatchSynced("fresh", at = 9500L)

        // Without a completed-export receipt, syncedAt alone must NOT authorize pruning (W6.3 L03).
        assertEquals(0, store.pruneRaw(now = 10_000L, keepWindowSeconds = 1000L, maxUnsyncedBytes = 1_000_000L))
        assertEquals(listOf("aged", "fresh", "unsynced"), store.allBatches().map { it.batchId })

        // Grant legitimate export receipts for aged + fresh via the archival receipt seam.
        store.recordExportReceipts(
            listOf(
                aged.toExportReceipt(exportedAtMs = 1_000_000L, exportId = "exp-1"),
                fresh.toExportReceipt(exportedAtMs = 9_500_000L, exportId = "exp-1"),
            ),
        )
        // Age cutoff = 10_000 - 9_985 = 15s -> aged (capturedAt=10 < 15) pruned; fresh (20 >= 15) kept.
        assertEquals(1, store.pruneRaw(now = 10_000L, keepWindowSeconds = 9_985L, maxUnsyncedBytes = 1_000_000L))
        assertEquals(listOf("fresh", "unsynced"), store.allBatches().map { it.batchId })

        // Policy 2: under ordinary retention, exported oldest beyond cap is evicted while unexported stays protected.
        store.enqueueRawBatch(meta("newest", capturedAt = 40, byteSize = 100), frames)
        // Total 300B, cap 200B -> newest(100) + unsynced(100) survive; exported fresh(100) evicted.
        assertEquals(1, store.pruneRaw(now = 10_000L, keepWindowSeconds = 9_985L, maxUnsyncedBytes = 200L))
        assertEquals(listOf("unsynced", "newest"), store.allBatches().map { it.batchId })

        // Unexported batches over cap are soft-blocked under ordinary retention (zero silent deletion).
        assertEquals(0, store.pruneRaw(now = 10_000L, keepWindowSeconds = 9_985L, maxUnsyncedBytes = 100L))
        assertEquals(listOf("unsynced", "newest"), store.allBatches().map { it.batchId })

        // Durable pruning coverage recorded both exported deletions.
        assertEquals(2, store.pruningCoverage().size)
    }

    @Test
    fun sqliteOutboxSurvivesCloseAndReopenAndDetectsTampering() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val (dbName, first) = freshSqlite()
        val stored = first.enqueueRawBatch(meta("durable-1", capturedAt = 1234L), frames)
        first.close()

        val reopened = SqliteRawOutbox(ctx, dbName)
        try {
            val loadedMeta = reopened.batchMeta("durable-1")
            assertNotNull(loadedMeta)
            assertEquals(stored, loadedMeta)
            val loadedFrames = reopened.rawFrames("durable-1")
            assertEquals(frames.size, loadedFrames.size)
            for (i in frames.indices) assertArrayEquals(frames[i], loadedFrames[i])
        } finally {
            reopened.close()
        }

        // Tamper with stored sha256Hex directly in SQLite and verify rawFrames fails loudly.
        val dbFile = ctx.getDatabasePath(dbName)
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { rawDb ->
            rawDb.execSQL(
                "UPDATE ${SqliteRawOutbox.TABLE_RAW_BATCH} SET sha256Hex = ? WHERE batchId = ?",
                arrayOf("0".repeat(64), "durable-1"),
            )
        }
        val tampered = SqliteRawOutbox(ctx, dbName)
        try {
            tampered.rawFrames("durable-1")
            fail("Expected IOException on sha256 integrity mismatch")
        } catch (_: IOException) {
            // expected
        } finally {
            tampered.close()
        }
    }

    @Test
    fun sqliteOutboxUsesNormalSynchronousAndSkipsPerChunkFullCheckpoints() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val (dbName, outbox) = freshSqlite()
        try {
            // WAL + PRAGMA synchronous = NORMAL (1) + wal_autocheckpoint = 1000 (no FULL fsync storm).
            assertEquals("synchronous must be NORMAL (1) under WAL", 1, outbox.activeSynchronousMode())
            assertEquals("wal_autocheckpoint must be 1000", 1000, outbox.activeWalAutocheckpoint())

            // Enqueuing chunks and marking synced must perform ZERO checkpoints per chunk.
            outbox.enqueueRawBatch(meta("c1", capturedAt = 1_000L), frames)
            outbox.enqueueRawBatch(meta("c2", capturedAt = 1_060L), frames)
            outbox.markRawBatchSynced("c1", at = 1_100L)
            assertEquals("enqueueRawBatch/markRawBatchSynced must not run per-chunk checkpoints", 0, outbox.passiveCheckpointCount)

            // Explicit end-of-session passive checkpoint runs once cleanly.
            outbox.checkpointPassive()
            assertEquals(1, outbox.passiveCheckpointCount)
        } finally {
            outbox.close()
        }

        // Committed rows survive reopen cleanly.
        SqliteRawOutbox(ctx, dbName).use { reopened ->
            assertEquals(listOf("c1", "c2"), reopened.allBatches().map { it.batchId })
            assertEquals(frames.size, reopened.rawFrames("c1").size)
        }
    }

    @Test
    fun pruneDecodedAgedReclaimsVerifiedDecodedOlderThanSevenDaysUnlessHoldActive() = runAgainstBothStores { store ->
        val daySec = 86_400L
        val nowSec = 1_800_000_000L
        val nowMs = nowSec * 1_000L

        // Decoded & older than 7 days -> eligible when hold is inactive.
        store.enqueueRawBatch(meta("decoded-old", capturedAt = nowSec - 8L * daySec), frames)
        store.markRawBatchSynced("decoded-old", at = nowSec - 7L * daySec)
        // Decoded at exact 7-day boundary -> kept (strictly older than 7d required).
        store.enqueueRawBatch(meta("decoded-boundary", capturedAt = nowSec - 7L * daySec), frames)
        store.markRawBatchSynced("decoded-boundary", at = nowSec - 6L * daySec)
        // Decoded & recent (2 days old) -> kept.
        store.enqueueRawBatch(meta("decoded-fresh", capturedAt = nowSec - 2L * daySec), frames)
        store.markRawBatchSynced("decoded-fresh", at = nowSec - daySec)
        // Undecoded & older than 7 days -> NEVER auto-pruned.
        store.enqueueRawBatch(meta("undecoded-old", capturedAt = nowSec - 15L * daySec), frames)

        // Acquisition/research export hold blocks automatic pruning completely.
        assertEquals(
            0,
            store.pruneDecodedAged(nowMs = nowMs, acquisitionExportHold = true),
        )
        assertEquals(4, store.allBatches().size)

        // Without hold: only decoded-old is pruned; boundary, fresh, and undecoded-old survive.
        val pruned = store.pruneDecodedAged(
            nowMs = nowMs,
            acquisitionExportHold = false,
            operationId = "op-decoded-1",
        )
        assertEquals(1, pruned)
        assertEquals(
            listOf("undecoded-old", "decoded-boundary", "decoded-fresh"),
            store.allBatches().map { it.batchId },
        )

        // W6.3 pruning_coverage tombstone is recorded atomically and passes preflight validation.
        val coverage = store.pruningCoverage()
        assertEquals(1, coverage.size)
        val record = coverage.single()
        assertEquals(com.noop.data.PruningStore.RAW_OUTBOX, record.store)
        assertEquals(com.noop.data.PruningReason.RETENTION_DECODED_AGE, record.reason)
        assertEquals(1L, record.count)
        assertEquals(null, record.exportedThroughMs)
        com.noop.data.CoveragePreflightAudit.validateRecords(coverage)

        // Idempotent retry with the same operationId performs zero additional deletions or coverage rows.
        assertEquals(
            1,
            store.pruneDecodedAged(
                nowMs = nowMs,
                acquisitionExportHold = false,
                operationId = "op-decoded-1",
            ),
        )
        assertEquals(1, store.pruningCoverage().size)
    }

    @Test
    fun pruneDecodedAgedFiltersCorruptShaInSqlBeforeLimit() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val (dbName, outbox) = freshSqlite()
        val daySec = 86_400L
        val nowSec = 1_800_000_000L
        try {
            outbox.enqueueRawBatch(meta("corrupt-older", capturedAt = nowSec - 20L * daySec), frames)
            outbox.markRawBatchSynced("corrupt-older", at = nowSec - 19L * daySec)
            outbox.enqueueRawBatch(meta("valid-newer", capturedAt = nowSec - 10L * daySec), frames)
            outbox.markRawBatchSynced("valid-newer", at = nowSec - 9L * daySec)

            // Corrupt the older row's sha256Hex in SQLite so it is ineligible.
            val dbFile = ctx.getDatabasePath(dbName)
            SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { rawDb ->
                rawDb.execSQL(
                    "UPDATE ${SqliteRawOutbox.TABLE_RAW_BATCH} SET sha256Hex = 'bad-sha' WHERE batchId = 'corrupt-older'",
                )
            }

            // Even with maxBatchVictims = 1, SQL-side SHA filtering selects valid-newer without starvation.
            val pruned = outbox.pruneDecodedAged(
                nowMs = nowSec * 1_000L,
                acquisitionExportHold = false,
                maxBatchVictims = 1,
            )
            assertEquals(1, pruned)
            assertEquals(listOf("corrupt-older"), outbox.allBatches().map { it.batchId })
        } finally {
            outbox.close()
        }
    }

    @Test
    fun markRawBatchSyncedIsZeroWriteIdempotentWhenAlreadyStamped() = runBlocking {
        val (_, outbox) = freshSqlite()
        try {
            outbox.enqueueRawBatch(meta("idemp-1", capturedAt = 1_000L), frames)
            outbox.markRawBatchSynced("idemp-1", at = 2_000L)
            val bytesAfterFirstSync = outbox.allocatedDiskBytes()

            // Redelivering/re-stamping an already-synced batch writes ZERO WAL bytes and keeps first syncedAt.
            outbox.markRawBatchSynced("idemp-1", at = 9_999L)
            assertEquals(bytesAfterFirstSync, outbox.allocatedDiskBytes())
            assertEquals(2_000L, outbox.batchMeta("idemp-1")?.syncedAt)
        } finally {
            outbox.close()
        }
    }

    @Test
    fun legacyPruningCoverageCheckConstraintUpgradesAtomicallyPreservingPriorRows() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val dbName = "legacy_cov_upgrade_${UUID.randomUUID()}.db"
        val dbFile = ctx.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()

        // Seed a legacy v1 noop_raw_outbox.db with the pre-R2 pruning_coverage CHECK constraint
        // (without 'retention_decoded_age') and one pre-existing append-only coverage row.
        val daySec = 86_400L
        val nowSec = 1_800_000_000L
        val nowMs = nowSec * 1_000L
        val oldTsSec = nowSec - 10L * daySec
        val packed = RawOutboxCodec.packFrames(frames)
        val sha = RawOutboxCodec.sha256Hex(packed)
        val blob = RawOutboxCodec.zlibCompressWithLength(packed)

        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            db.version = 1
            db.execSQL(
                """
                CREATE TABLE rawBatch (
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
                """
                CREATE TABLE pruning_coverage (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    operation_id TEXT NOT NULL CHECK(typeof(operation_id) = 'text' AND length(trim(operation_id)) > 0),
                    part INTEGER NOT NULL CHECK(typeof(part) = 'integer' AND part >= 0),
                    store TEXT NOT NULL CHECK(store IN ('raw_outbox')),
                    dropped_from INTEGER NOT NULL CHECK(typeof(dropped_from) = 'integer' AND dropped_from >= 0),
                    dropped_to INTEGER NOT NULL CHECK(typeof(dropped_to) = 'integer' AND dropped_to >= dropped_from),
                    count INTEGER NOT NULL CHECK(typeof(count) = 'integer' AND count > 0),
                    reason TEXT NOT NULL CHECK(reason IN (
                        'retention_age','retention_row_cap','retention_byte_cap_exported',
                        'emergency_disk_floor_exported','emergency_disk_floor_unexported',
                        'chunk_detail_fold','restore_replace_exported'
                    )),
                    pruned_at_ms INTEGER NOT NULL CHECK(typeof(pruned_at_ms) = 'integer' AND pruned_at_ms >= 0),
                    exported_through_ms INTEGER,
                    origin_event_id TEXT,
                    UNIQUE(operation_id, part),
                    CHECK(
                        (exported_through_ms IS NULL AND reason IN ('emergency_disk_floor_unexported','chunk_detail_fold'))
                        OR
                        (typeof(exported_through_ms) = 'integer'
                         AND exported_through_ms >= dropped_to
                         AND reason NOT IN ('emergency_disk_floor_unexported','chunk_detail_fold'))
                    )
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TRIGGER pruning_coverage_no_update
                BEFORE UPDATE ON pruning_coverage BEGIN
                    SELECT RAISE(ABORT, 'pruning_coverage is append-only');
                END
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TRIGGER pruning_coverage_no_delete
                BEFORE DELETE ON pruning_coverage BEGIN
                    SELECT RAISE(ABORT, 'pruning_coverage is append-only');
                END
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO pruning_coverage (
                    operation_id, part, store, dropped_from, dropped_to, count, reason, pruned_at_ms, exported_through_ms, origin_event_id
                ) VALUES ('legacy-op-1', 0, 'raw_outbox', 1000, 2000, 3, 'retention_age', 3000, 2500, 'evt:legacy-1')
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO rawBatch (
                    batchId, deviceId, capturedAt, deviceClockRef, wallClockRef, clockOffsetMs,
                    startTs, endTs, frameCount, byteSize, sha256Hex, family, framesBlob, syncedAt
                ) VALUES (?, 'dev1', ?, 1, 2, 0, ?, ?, ?, ?, ?, 'whoop5', ?, ?)
                """.trimIndent(),
                arrayOf("legacy-decoded-old", oldTsSec, oldTsSec, oldTsSec, frames.size, frames.sumOf { it.size }, sha, blob, oldTsSec + 60L),
            )
        }

        // Reopen through SqliteRawOutbox -> triggers atomic in-place CHECK upgrade in onOpen.
        SqliteRawOutbox(ctx, dbName).use { outbox ->
            val beforeCov = outbox.pruningCoverage()
            assertEquals(1, beforeCov.size)
            assertEquals(com.noop.data.PruningReason.RETENTION_AGE, beforeCov.single().reason)
            assertEquals(3L, beforeCov.single().count)

            // Decoded 7d prune now succeeds and appends a RETENTION_DECODED_AGE coverage row.
            val pruned = outbox.pruneDecodedAged(nowMs = nowMs, acquisitionExportHold = false, operationId = "op-after-upgrade")
            assertEquals(1, pruned)
            val afterCov = outbox.pruningCoverage()
            assertEquals(2, afterCov.size)
            assertEquals(com.noop.data.PruningReason.RETENTION_AGE, afterCov[0].reason)
            assertEquals(com.noop.data.PruningReason.RETENTION_DECODED_AGE, afterCov[1].reason)
            assertEquals(null, afterCov[1].exportedThroughMs)
        }

        // Verify user_version stayed 1, origin_event_id survived, and append-only triggers remain active.
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            assertEquals(1, db.version)
            db.rawQuery("SELECT origin_event_id FROM pruning_coverage WHERE operation_id = 'legacy-op-1'", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("evt:legacy-1", c.getString(0))
            }
            try {
                db.execSQL("DELETE FROM pruning_coverage")
                fail("append-only delete trigger must remain active after upgrade")
            } catch (_: android.database.sqlite.SQLiteException) {
                // expected
            }
        }
    }
}
