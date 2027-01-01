package com.noop.ble.offload

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.util.Log
import com.noop.ble.ledger.LinkLedgerRedactor
import com.noop.data.ArchivalGuardStatus
import com.noop.data.ExportReceipt
import com.noop.data.ExportSnapshotDescriptor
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
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Dedicated SQLite implementation of [HistoryOffloadLedger] (`noop_history_offload.db`,
 * `DB_VERSION = 1`, WAL + `PRAGMA synchronous=NORMAL`), completely independent of
 * `noop_link_ledger.db` (`LinkLedger.kt`) and `noop-core.sqlite`.
 *
 * When [asyncWrites] is enabled (production BLE path, RC-H6 T3-2), all non-barrier ledger writes
 * (`enqueueCloseOrphans`, `startAttempt`, `updateRangeBefore`, `markChunkWithheld`, `markChunkAck`,
 * `finishAttempt`, `upsertHistoryServedLatch`, `enqueueOrdered`) enqueue in O(1) under [queueLock]
 * (never acquiring [lock] across SQLite I/O) and execute strictly in FIFO order on a dedicated
 * single-thread IO executor (`goose-offload-ledger-io`), guaranteeing zero synchronous SQLite I/O
 * on `goose-ble-gatt`. [appendChunk] drains prior queued writes and commits durably under [lock]
 * before returning to `HistorySync`, which goes on without the row when that fails.
 *
 * A write that the disk refuses waits with all after it, and is tried again before the next write or read. While one waits,
 * every reader here throws: what stands in the file then is not how the last sync ended.
 */
class SqliteHistoryOffloadLedger(
    context: Context,
    private val dbName: String = DEFAULT_DB_NAME,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val asyncWrites: Boolean = false,
) : HistoryOffloadLedger, AutoCloseable {

    private val helper = if (dbName == DEFAULT_DB_NAME) store.helper(context) else OpenHelper(context.applicationContext, dbName)
    // Lock order invariant: always `lock` (SQLite I/O) -> `queueLock` (O(1) queue). Never reversed.
    private val lock get() = helper.lock
    private val queueLock = Any()
    private val pendingWrites = ArrayDeque<() -> Unit>()
    /** Each is told when every write from before it has run, or waits because the disk refused it. */
    private val waiters = ArrayDeque<CountDownLatch>()
    @Volatile private var isWriteRefused = false
    private var drainScheduled = false
    private val drainingDepth = ThreadLocal.withInitial { 0 }
    private val autoOpSeq = AtomicLong(0L)
    private val closed = AtomicBoolean(false)
    private val writerThreadId = AtomicLong(-1L)
    private val lastAllocatedClockMs = AtomicLong(0L)
    private val nextAsyncAttemptId = AtomicLong(0L)
    private val instanceNonce: Long = asyncInstanceSeq.incrementAndGet().toLong() and 0x3FFL
    private val writeExecutor: ExecutorService? = if (asyncWrites) {
        Executors.newSingleThreadExecutor { r ->
            Thread(
                {
                    writerThreadId.set(Thread.currentThread().id)
                    r.run()
                },
                "goose-offload-ledger-io",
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

    private fun allocateAsyncAttemptId(requestedId: Long): Long {
        if (requestedId > 0L) {
            nextAsyncAttemptId.updateAndGet { prev -> maxOf(prev, requestedId) }
            return requestedId
        }
        // Guard against backward wall-clock jumps via monotonic high-water clockMs (RC-H6 L5).
        // 43-bit ms epoch (valid to year 2248) | 10-bit per-instance nonce | 10-bit per-ms sequence.
        val monoMs = lastAllocatedClockMs.updateAndGet { prev -> maxOf(prev, clockMs().coerceAtLeast(1L)) }
        val floor = ((monoMs and 0x7FF_FFFF_FFFFL) shl 20) or (instanceNonce shl 10)
        return nextAsyncAttemptId.updateAndGet { prev -> maxOf(prev + 1L, floor) }
    }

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
            // A refused write is not tried in a circle: the next write or reader starts it again.
            if ((waiters.isNotEmpty() || (pendingWrites.isNotEmpty() && !isWriteRefused)) && !closed.get()) {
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
            isWriteRefused = false
            while (true) {
                val next = synchronized(queueLock) { pendingWrites.firstOrNull() } ?: break
                val failure = runCatching(next).exceptionOrNull()
                if (failure != null) {
                    Log.w(TAG, "a write to the record of the syncs failed", failure)
                    if (canSucceedLater(failure)) { isWriteRefused = true; break }
                }
                synchronized(queueLock) { pendingWrites.removeFirst() }
            }
        } finally {
            if (prevDepth == 0) drainingDepth.remove() else drainingDepth.set(prevDepth)
            synchronized(queueLock) { waiters.forEach { it.countDown() }; waiters.clear() }
        }
    }

    /** The disk can take it another time. A row that does not fit the table never goes in. */
    private fun canSucceedLater(failure: Throwable) = failure is SQLiteException && failure !is SQLiteConstraintException

    /** Before a read. What is in the file is not how things stand while a write waits. */
    private fun awaitWrites() =
        check(flush() && synchronized(lock) { !isWriteRefused }) { "The record of the last sync is not written yet" }

    override fun enqueueCloseOrphans(nowMs: Long) {
        enqueueAsync { closeOrphansSync(nowMs) }
    }

    override fun enqueueOrdered(block: () -> Unit) {
        enqueueAsync { inOneSave(block) }
    }

    /**
     * All that [block] writes here is saved, or none of it, and it is on the disk before this returns: a phone that loses its power right
     * after a sync still knows how that ended. What it throws means that nothing was saved.
     */
    private fun inOneSave(block: () -> Unit) = synchronized(lock) {
        val db = helper.writableDatabase
        db.execSQL("PRAGMA synchronous = FULL")
        try {
            db.beginTransaction()
            try {
                block()
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } finally {
            // Nothing is lost when this one is refused: the writes after it only take longer.
            runCatching { db.execSQL(EVERYDAY_SYNC) }
        }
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
                waiters.addLast(barrier)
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
        return runCatching { barrier.await(waitMs, TimeUnit.MILLISECONDS) }.getOrDefault(false) && !isWriteRefused
    }

    override fun startAttempt(attempt: OffloadAttempt): Long {
        val exec = writeExecutor
        if (exec != null && !isOnWriterThread() && !isDrainingOnThisThread()) {
            if (closed.get() || exec.isShutdown) return 0L
            val assignedId = allocateAsyncAttemptId(attempt.id)
            val stamped = attempt.copy(id = assignedId)
            enqueueAsync { startAttemptSync(stamped) }
            return assignedId
        }
        return startAttemptSync(attempt)
    }

    private fun startAttemptSync(attempt: OffloadAttempt): Long = synchronized(lock) {
        val clean = attempt.sanitized()
        val db = helper.writableDatabase
        val rowId: Long
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                if (clean.id > 0L) put("id", clean.id)
                put("deviceKey", clean.deviceKey)
                putNullableString("linkId", clean.linkId)
                put("sessionSeq", clean.sessionSeq)
                put("trigger", clean.trigger)
                put("family", clean.family)
                putNullableString("firmware", clean.firmware)
                putNullableString("fwSource", clean.fwSource)
                put("mode", clean.mode.wireName)
                put("startedAtMs", clean.startedAtMs)
                putNullableLong("endedAtMs", clean.endedAtMs)
                putNullableString("end", clean.end?.wireName)
                putNullableString("rangeBeforeJson", clean.rangeBefore?.toJson())
                putNullableString("rangeAfterJson", clean.rangeAfter?.toJson())
                putNullableLong("backlogPagesBefore", clean.backlogPagesBefore)
                putNullableLong("backlogPagesAfter", clean.backlogPagesAfter)
                putNullableLong("estMinBefore", clean.estMinBefore)
                putNullableLong("estMinAfter", clean.estMinAfter)
                put("recordsDecoded", clean.recordsDecoded)
                put("frames", clean.frames)
                put("bytes", clean.bytes)
                put("chunks", clean.chunks)
                put("chunksFolded", clean.chunksFolded)
                put("endRepeats", clean.endRepeats)
                putNullableLong("msSinceLastEnd", clean.msSinceLastEnd)
                put("acksSent", clean.acksSent)
                putNullableDouble("recordsPerSec", clean.recordsPerSec)
                putNullableString("connPriority", clean.connPriority)
                putNullableString("phy", clean.phy)
                putNullableLong("externalTrimDeltaPages", clean.externalTrimDeltaPages)
                putNullableString("summary", clean.summary)
            }
            rowId = db.insertOrThrow(TABLE_ATTEMPT, null, values)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        rowId
    }

    override fun updateRangeBefore(attemptId: Long, rangeBefore: RangeSnapshot) {
        enqueueAsync { updateRangeBeforeSync(attemptId, rangeBefore) }
    }

    private fun updateRangeBeforeSync(attemptId: Long, rangeBefore: RangeSnapshot) = synchronized(lock) {
        val db = helper.writableDatabase
        val valid = rangeBefore.takeIf { it.isValidStructuredRing() }
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put("rangeBeforeJson", rangeBefore.toJson())
                putNullableLong("backlogPagesBefore", valid?.backlogPages)
                putNullableLong("estMinBefore", valid?.estMin)
            }
            db.update(TABLE_ATTEMPT, values, "id = ?", arrayOf(attemptId.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun appendChunk(chunk: OffloadChunkRow): Boolean {
        if (closed.get()) return false
        return synchronized(lock) {
            if (writeExecutor != null && !isDrainingOnThisThread()) {
                drainQueuedWritesLocked()
            }
            appendChunkSync(chunk)
        }
    }

    private fun appendChunkSync(chunk: OffloadChunkRow): Boolean = synchronized(lock) {
        val clean = chunk.sanitized()
        runCatching {
            val db = helper.writableDatabase
            SqliteStorageLifecycle.inImmediateTransaction(db) {
                val (chunks, startedAtMs) = db.rawQuery(
                    "SELECT chunks, startedAtMs FROM $TABLE_ATTEMPT WHERE id = ? AND end IS NULL",
                    arrayOf(clean.attemptId.toString()),
                ).use {
                    if (it.moveToFirst()) it.getInt(0) to it.getLong(1) else error("No open offload attempt")
                }
                val existingChunk = readChunk(db, clean.attemptId, clean.idx)
                if (existingChunk != null) {
                    // Identical retry is idempotent; conflicting immutable payload is rejected without replacing evidence (L10).
                    if (!existingChunk.immutableContentEquals(clean)) {
                        error("Conflicting immutable chunk payload")
                    }
                    return@inImmediateTransaction true
                }
                check(clean.idx == chunks + 1) { "Non-sequential history chunk" }
                if (chunks < HistoryOffloadLedger.MAX_CHUNK_ROWS_PER_ATTEMPT) {
                    val values = ContentValues().apply {
                        put("attemptId", clean.attemptId)
                        put("idx", clean.idx)
                        put("endTokenHex", clean.endTokenHex)
                        put("trim", clean.trim)
                        put("secondWord", clean.secondWord)
                        put("endUnix", clean.endUnix)
                        put("frames", clean.frames)
                        put("bytes", clean.bytes)
                        put("recordsByTypeJson", HistoryOffloadLedgerExport.intMapToJson(clean.recordsByType).toString())
                        put("recordsByLayoutJson", HistoryOffloadLedgerExport.intMapToJson(clean.recordsByLayout).toString())
                        put("crcRejected", clean.crcRejected)
                        put("layoutRejected", clean.layoutRejected)
                        put("implausibleByCauseJson", HistoryOffloadLedgerExport.intMapToJson(clean.implausibleByCause).toString())
                        put("duplicatesInSession", clean.duplicatesInSession)
                        putNullableInt("expectedCount", clean.expectedCount)
                        put("receivedCount", clean.receivedCount)
                        putNullableLong("firstUnix", clean.firstUnix)
                        putNullableLong("lastUnix", clean.lastUnix)
                        putNullableString("rawBatchId", clean.rawBatchId)
                        putNullableString("rawSha256", clean.rawSha256)
                        putNullableString("withheldStep", clean.withheldStep)
                        putNullableString("withheldReason", clean.withheldReason)
                        putNullableString("ackDisposition", clean.ackDisposition)
                    }
                    check(db.insertOrThrow(TABLE_CHUNK, null, values) != -1L)
                    db.execSQL(
                        "UPDATE $TABLE_ATTEMPT SET chunks = chunks + 1, frames = frames + ?, bytes = bytes + ? WHERE id = ?",
                        arrayOf(clean.frames, clean.bytes, clean.attemptId),
                    )
                } else {
                    // Capped at MAX_CHUNK_ROWS_PER_ATTEMPT: fold excess into attempt totals + chunksFolded
                    // AND atomically record unexported `chunk_detail_fold` coverage in the SAME transaction (P2-02, L10).
                    val foldOpId = "chunk_fold:${clean.attemptId}:${clean.idx}"
                    val foldCoverage = PruningCoverageRecord(
                        store = PruningStore.HISTORY_OFFLOAD_CHUNK,
                        droppedFromMs = startedAtMs,
                        droppedToMs = startedAtMs,
                        count = 1L,
                        reason = PruningReason.CHUNK_DETAIL_FOLD,
                        prunedAtMs = maxOf(clockMs(), startedAtMs),
                        exportedThroughMs = null,
                    )
                    db.execSQL(
                        "UPDATE $TABLE_ATTEMPT SET chunks = chunks + 1, chunksFolded = chunksFolded + 1, frames = frames + ?, bytes = bytes + ? WHERE id = ?",
                        arrayOf(clean.frames, clean.bytes, clean.attemptId),
                    )
                    SqliteStorageLifecycle.insertCoverageRecords(
                        db = db,
                        operationId = foldOpId,
                        records = listOf(foldCoverage),
                        allowedStores = OWNED_STORES,
                    )
                }
                true
            }
        }.getOrDefault(false)
    }

    override fun markChunkWithheld(attemptId: Long, idx: Int, step: String, reason: String) {
        enqueueAsync { markChunkWithheldSync(attemptId, idx, step, reason) }
    }

    private fun markChunkWithheldSync(attemptId: Long, idx: Int, step: String, reason: String) {
        synchronized(lock) {
            val values = ContentValues().apply {
                put("withheldStep", step)
                put("withheldReason", reason)
            }
            helper.writableDatabase.update(TABLE_CHUNK, values, "attemptId = ? AND idx = ?", arrayOf(attemptId.toString(), idx.toString()))
        }
    }

    override fun markChunkAck(attemptId: Long, idx: Int, disposition: AckDisposition) {
        enqueueAsync { markChunkAckSync(attemptId, idx, disposition) }
    }

    private fun markChunkAckSync(attemptId: Long, idx: Int, disposition: AckDisposition) = synchronized(lock) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            var prevDisp: String? = null
            db.rawQuery(
                "SELECT ackDisposition FROM $TABLE_CHUNK WHERE attemptId = ? AND idx = ?",
                arrayOf(attemptId.toString(), idx.toString()),
            ).use { c ->
                if (c.moveToFirst() && !c.isNull(0)) prevDisp = c.getString(0)
            }
            val values = ContentValues().apply { put("ackDisposition", disposition.wireName) }
            db.update(
                TABLE_CHUNK,
                values,
                "attemptId = ? AND idx = ?",
                arrayOf(attemptId.toString(), idx.toString()),
            )
            if (disposition == AckDisposition.SENT && prevDisp != AckDisposition.SENT.wireName) {
                db.execSQL(
                    "UPDATE $TABLE_ATTEMPT SET acksSent = acksSent + 1 WHERE id = ?",
                    arrayOf(attemptId),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun finishAttempt(attemptId: Long, finish: OffloadAttemptFinish) {
        enqueueAsync { finishAttemptSync(attemptId, finish) }
    }

    private fun finishAttemptSync(attemptId: Long, finish: OffloadAttemptFinish) = synchronized(lock) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put("endedAtMs", finish.endedAtMs)
                put("end", finish.end.wireName)
                putNullableString("rangeAfterJson", finish.rangeAfter?.toJson())
                putNullableLong("backlogPagesAfter", finish.backlogPagesAfter)
                putNullableLong("estMinAfter", finish.estMinAfter)
                put("recordsDecoded", finish.recordsDecoded.coerceAtLeast(0))
                put("endRepeats", finish.endRepeats.coerceAtLeast(0))
                putNullableLong("msSinceLastEnd", finish.msSinceLastEnd?.coerceAtLeast(0L))
                putNullableDouble(
                    "recordsPerSec",
                    finish.recordsPerSec?.takeIf { it.isFinite() && it >= 0.0 },
                )
                putNullableString("connPriority", finish.connPriority?.let(LinkLedgerRedactor::redact))
                putNullableString("phy", finish.phy?.let(LinkLedgerRedactor::redact))
                putNullableLong("externalTrimDeltaPages", finish.externalTrimDeltaPages)
                putNullableString("summary", finish.summary?.let(LinkLedgerRedactor::redact))
            }
            val persistedTotals = db.rawQuery(
                "SELECT frames, bytes, chunks, acksSent FROM $TABLE_ATTEMPT WHERE id = ? AND end IS NULL",
                arrayOf(attemptId.toString()),
            ).use { c ->
                if (!c.moveToFirst()) {
                    // Finished already, or put aside with a damaged file. What is saved together with this is saved all the same.
                    db.setTransactionSuccessful()
                    return@synchronized
                }
                intArrayOf(c.getInt(0), c.getInt(1), c.getInt(2), c.getInt(3))
            }
            values.put("frames", maxOf(persistedTotals[0], finish.frames))
            values.put("bytes", maxOf(persistedTotals[1], finish.bytes))
            values.put("chunks", maxOf(persistedTotals[2], finish.chunks))
            values.put("acksSent", maxOf(persistedTotals[3], finish.acksSent))
            db.update(TABLE_ATTEMPT, values, "id = ?", arrayOf(attemptId.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun upsertHistoryServedLatch(state: HistoryServedLatchState) {
        enqueueAsync { upsertHistoryServedLatchSync(state) }
    }

    private fun upsertHistoryServedLatchSync(state: HistoryServedLatchState) = synchronized(lock) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put("deviceKey", LinkLedgerRedactor.redact(state.deviceKey))
                put("firmware", LinkLedgerRedactor.redact(state.firmware))
                put("verdict", state.verdict.wireName)
                putNullableLong("sinceMs", state.sinceMs)
                put("qualifyingAttempts", state.qualifyingAttempts.coerceAtLeast(0))
            }
            db.insertWithOnConflict(TABLE_LATCH, null, values, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun closeOrphans(nowMs: Long): Int {
        flush()
        return closeOrphansSync(nowMs)
    }

    private fun closeOrphansSync(nowMs: Long): Int = synchronized(lock) {
        val db = helper.writableDatabase
        val updated: Int
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put("endedAtMs", nowMs)
                put("end", OffloadEnd.ORPHANED.wireName)
            }
            updated = db.update(TABLE_ATTEMPT, values, "end IS NULL OR endedAtMs IS NULL", null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        updated
    }

    override fun recordExportReceipts(receipts: List<ExportReceipt>): Int {
        flush()
        return synchronized(lock) {
            if (receipts.isEmpty()) return 0
            val db = helper.writableDatabase
            SqliteStorageLifecycle.inImmediateTransaction(db) {
                SqliteStorageLifecycle.insertExportReceipts(db, receipts, OWNED_STORES)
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
        maxAttempts: Int,
        maxAgeMs: Long,
        pressure: StoragePressureSnapshot,
    ): ArchivalGuardStatus {
        flush()
        return synchronized(lock) {
            buildOffloadPrunePlan(
                rows = readCandidateRows(helper.readableDatabase),
                nowMs = nowMs,
                maxAttempts = maxAttempts,
                maxAgeMs = maxAgeMs,
                pressure = pressure,
                maxBatchVictims = StorageLifecycleConstants.DEFAULT_BOUNDED_PRUNE_LIMIT,
                maxDeletedChunks = StorageLifecycleConstants.DEFAULT_BOUNDED_CHUNK_PRUNE_LIMIT,
            ).guardStatus
        }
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
    ): LifecyclePruneResult {
        flush()
        return synchronized(lock) {
        if (operationId.isBlank()) {
            return@synchronized LifecyclePruneResult.StorageFailure(
                store = PruningStore.HISTORY_OFFLOAD_ATTEMPT,
                operationId = operationId,
                category = "blank_operation_id",
            )
        }
        val db = try {
            helper.writableDatabase
        } catch (t: Throwable) {
            return@synchronized LifecyclePruneResult.StorageFailure(
                store = PruningStore.HISTORY_OFFLOAD_ATTEMPT,
                operationId = operationId,
                category = SqliteStorageLifecycle.classifyWriteFailure(t),
            )
        }

        val committedOutcome: PruneOutcome?
        try {
            committedOutcome = SqliteStorageLifecycle.inImmediateTransaction(db) {
                val existing = SqliteStorageLifecycle.committedCoverageForOperation(db, operationId, OWNED_STORES)
                if (existing.isNotEmpty()) {
                    val guard = buildOffloadPrunePlan(
                        rows = readCandidateRows(db),
                        nowMs = nowMs,
                        maxAttempts = maxAttempts,
                        maxAgeMs = maxAgeMs,
                        pressure = pressure,
                        maxBatchVictims = maxBatchVictims,
                        maxDeletedChunks = maxDeletedChunks,
                    ).guardStatus
                    val attemptCount = existing.filter { it.store == PruningStore.HISTORY_OFFLOAD_ATTEMPT }.sumOf { it.count }
                    val chunkCount = existing.filter { it.store == PruningStore.HISTORY_OFFLOAD_CHUNK }.sumOf { it.count }
                    return@inImmediateTransaction PruneOutcome(
                        store = PruningStore.HISTORY_OFFLOAD_ATTEMPT,
                        operationId = operationId,
                        deletedCount = attemptCount,
                        childDeletedCount = chunkCount,
                        coverageRecords = existing,
                        guardStatus = guard,
                        alreadyCommitted = true,
                    )
                }

                val rows = readCandidateRows(db)
                val plan = buildOffloadPrunePlan(
                    rows = rows,
                    nowMs = nowMs,
                    maxAttempts = maxAttempts,
                    maxAgeMs = maxAgeMs,
                    pressure = pressure,
                    maxBatchVictims = maxBatchVictims,
                    maxDeletedChunks = maxDeletedChunks,
                )
                if (plan.victimAttemptIds.isEmpty() && plan.partialChunkTrim == null) {
                    insideImmediateTxHook?.invoke(db)
                    return@inImmediateTransaction if (plan.guardStatus is ArchivalGuardStatus.ArchivalRecommended) {
                        null
                    } else {
                        PruneOutcome(
                            store = PruningStore.HISTORY_OFFLOAD_ATTEMPT,
                            operationId = operationId,
                            deletedCount = 0L,
                            childDeletedCount = 0L,
                            coverageRecords = emptyList(),
                            guardStatus = plan.guardStatus,
                        )
                    }
                }

                if (insertCoverageBeforeDelete) {
                    SqliteStorageLifecycle.insertCoverageRecords(db, operationId, plan.coverageRecords, OWNED_STORES)
                    pruneFaultHook?.maybeFail(PruneFaultPoint.AFTER_COVERAGE_INSERT_BEFORE_DELETE)
                    val (delAttempts, delChunks) = deleteAttemptsAndChunks(db, plan.victimAttemptIds, plan.partialChunkTrim)
                    if (delAttempts != plan.victimAttemptIds.size.toLong() || delChunks != plan.expectedDeletedChunks) {
                        throw StorageLifecycleException("deleted_count_mismatch")
                    }
                } else {
                    val (delAttempts, delChunks) = deleteAttemptsAndChunks(db, plan.victimAttemptIds, plan.partialChunkTrim)
                    if (delAttempts != plan.victimAttemptIds.size.toLong() || delChunks != plan.expectedDeletedChunks) {
                        throw StorageLifecycleException("deleted_count_mismatch")
                    }
                    pruneFaultHook?.maybeFail(PruneFaultPoint.AFTER_DELETE_BEFORE_COVERAGE_INSERT)
                    SqliteStorageLifecycle.insertCoverageRecords(db, operationId, plan.coverageRecords, OWNED_STORES)
                }

                insideImmediateTxHook?.invoke(db)
                pruneFaultHook?.maybeFail(PruneFaultPoint.AFTER_BOTH_BEFORE_COMMIT)

                PruneOutcome(
                    store = PruningStore.HISTORY_OFFLOAD_ATTEMPT,
                    operationId = operationId,
                    deletedCount = plan.victimAttemptIds.size.toLong(),
                    childDeletedCount = plan.expectedDeletedChunks,
                    coverageRecords = plan.coverageRecords,
                    guardStatus = plan.guardStatus,
                )
            }
        } catch (t: Throwable) {
            return@synchronized LifecyclePruneResult.StorageFailure(
                store = PruningStore.HISTORY_OFFLOAD_ATTEMPT,
                operationId = operationId,
                category = SqliteStorageLifecycle.classifyWriteFailure(t),
                committedOutcome = null,
            )
        }

        if (committedOutcome == null) {
            val guard = archivalGuardStatus(nowMs, maxAttempts, maxAgeMs, pressure)
            return@synchronized LifecyclePruneResult.Blocked(
                store = PruningStore.HISTORY_OFFLOAD_ATTEMPT,
                operationId = operationId,
                guardStatus = guard,
            )
        }

        try {
            pruneFaultHook?.maybeFail(PruneFaultPoint.AFTER_COMMIT_BEFORE_RESULT)
        } catch (t: Throwable) {
            return@synchronized LifecyclePruneResult.StorageFailure(
                store = PruningStore.HISTORY_OFFLOAD_ATTEMPT,
                operationId = operationId,
                category = SqliteStorageLifecycle.classifyWriteFailure(t),
                committedOutcome = committedOutcome,
            )
        }

        LifecyclePruneResult.Committed(committedOutcome)
        }
    }

    private fun deleteAttemptsAndChunks(
        db: SQLiteDatabase,
        attemptIds: List<Long>,
        partialChunkTrim: Pair<Long, Int>? = null,
    ): Pair<Long, Long> {
        var deletedAttempts = 0L
        var deletedChunks = 0L
        for (chunk in attemptIds.chunked(SQLITE_BIND_CHUNK)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val args = chunk.map { it.toString() }.toTypedArray()
            deletedChunks += db.delete(TABLE_CHUNK, "attemptId IN ($placeholders)", args).toLong()
            deletedAttempts += db.delete(TABLE_ATTEMPT, "id IN ($placeholders)", args).toLong()
        }
        if (partialChunkTrim != null) {
            val (attemptId, trimCount) = partialChunkTrim
            deletedChunks += db.delete(
                TABLE_CHUNK,
                "attemptId = ? AND idx IN (SELECT idx FROM $TABLE_CHUNK WHERE attemptId = ? ORDER BY idx ASC LIMIT ?)",
                arrayOf(attemptId.toString(), attemptId.toString(), trimCount.toString()),
            ).toLong()
        }
        return deletedAttempts to deletedChunks
    }

    private fun readCandidateRows(db: SQLiteDatabase): List<OffloadCandidateAttempt> {
        val hasWatermarks = SqliteStorageLifecycle.hasTable(db, SqliteStorageLifecycle.TABLE_EXPORT_WATERMARK)
        val attemptReceipts = if (hasWatermarks) {
            SqliteStorageLifecycle.loadReceiptMap(db, PruningStore.HISTORY_OFFLOAD_ATTEMPT)
        } else {
            emptyMap()
        }
        val chunkReceipts = if (hasWatermarks) {
            SqliteStorageLifecycle.loadReceiptMap(db, PruningStore.HISTORY_OFFLOAD_CHUNK)
        } else {
            emptyMap()
        }
        val attempts = db.rawQuery("$SELECT_ATTEMPT ORDER BY startedAtMs ASC, id ASC", null).use { c ->
            val out = ArrayList<OffloadAttempt>(c.count)
            while (c.moveToNext()) out.add(readAttempt(c))
            out
        }
        return attempts.map { a ->
            val chunks = readChunks(db, a.id)
            val attemptReceipt = if (a.end != null) {
                attemptReceipts[ExportSnapshotDescriptor.offloadAttemptRowKey(a.id) to a.contentDigestSha256()]
            } else {
                null
            }
            var allChunksExported = true
            var maxChunkReceipt: Long? = null
            if (a.end != null) {
                for (ch in chunks) {
                    val cr = chunkReceipts[
                        ExportSnapshotDescriptor.offloadChunkRowKey(a.id, ch.idx) to ch.contentDigestSha256(),
                    ]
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
    }

    override fun runMaintenance(): DbMaintenanceResult {
        flush()
        return synchronized(lock) {
            SqliteMaintenance.run(helper.writableDatabase, dbName)
        }
    }

    override fun latestAttemptForDevice(deviceKey: String): OffloadAttempt? {
        awaitWrites()
        return synchronized(lock) {
            val db = helper.readableDatabase
            val attempt = db.rawQuery(
                "$SELECT_ATTEMPT WHERE deviceKey = ? ORDER BY startedAtMs DESC, id DESC LIMIT 1",
                arrayOf(deviceKey),
            ).use { c -> if (c.moveToFirst()) readAttempt(c) else null } ?: return null
            attempt.copy(chunkRows = readChunks(db, attempt.id))
        }
    }

    override fun latestAttempt(): OffloadAttempt? {
        awaitWrites()
        return synchronized(lock) {
            val db = helper.readableDatabase
            val attempt = db.rawQuery(
                "$SELECT_ATTEMPT ORDER BY startedAtMs DESC, id DESC LIMIT 1",
                null,
            ).use { c -> if (c.moveToFirst()) readAttempt(c) else null } ?: return null
            attempt.copy(chunkRows = readChunks(db, attempt.id))
        }
    }

    override fun recentAttempts(limit: Int, deviceKey: String?): List<OffloadAttempt> {
        awaitWrites()
        return synchronized(lock) {
            if (limit <= 0) return emptyList()
            val db = helper.readableDatabase
            val sql = if (deviceKey != null) {
                "$SELECT_ATTEMPT WHERE deviceKey = ? ORDER BY startedAtMs DESC, id DESC LIMIT ?"
            } else {
                "$SELECT_ATTEMPT ORDER BY startedAtMs DESC, id DESC LIMIT ?"
            }
            val args = if (deviceKey != null) arrayOf(deviceKey, limit.toString()) else arrayOf(limit.toString())
            db.rawQuery(sql, args).use { c ->
                val out = ArrayList<OffloadAttempt>(c.count)
                while (c.moveToNext()) out.add(readAttempt(c))
                out
            }
        }
    }

    override fun attemptWithChunks(attemptId: Long): OffloadAttempt? {
        awaitWrites()
        return synchronized(lock) {
            val db = helper.readableDatabase
            val attempt = db.rawQuery(
                "$SELECT_ATTEMPT WHERE id = ?",
                arrayOf(attemptId.toString()),
            ).use { c -> if (c.moveToFirst()) readAttempt(c) else null } ?: return null
            attempt.copy(chunkRows = readChunks(db, attemptId))
        }
    }

    override fun historyServedLatch(deviceKey: String): HistoryServedLatchState? {
        awaitWrites()
        return synchronized(lock) {
            val db = helper.readableDatabase
            db.rawQuery(
                "SELECT deviceKey, firmware, verdict, sinceMs, qualifyingAttempts FROM $TABLE_LATCH WHERE deviceKey = ?",
                arrayOf(deviceKey),
            ).use { c ->
                if (!c.moveToFirst()) return null
                readLatch(c)
            }
        }
    }

    override fun allLatches(): List<HistoryServedLatchState> {
        awaitWrites()
        return synchronized(lock) {
            val db = helper.readableDatabase
            db.rawQuery(
                "SELECT deviceKey, firmware, verdict, sinceMs, qualifyingAttempts FROM $TABLE_LATCH ORDER BY deviceKey ASC, firmware ASC",
                null,
            ).use { c ->
                val out = ArrayList<HistoryServedLatchState>(c.count)
                while (c.moveToNext()) out.add(readLatch(c))
                out
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val exec = writeExecutor
        if (exec != null) {
            drainQueuedWritesLocked()
            runCatching { exec.shutdown() }
            if (!isOnWriterThread()) {
                runCatching {
                    exec.awaitTermination(HistoryOffloadLedger.DEFAULT_FLUSH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
            }
        }
        synchronized(lock) { helper.close() }
    }

    private fun readChunk(db: SQLiteDatabase, attemptId: Long, idx: Int): OffloadChunkRow? =
        db.rawQuery(
            """
            SELECT attemptId, idx, endTokenHex, trim, secondWord, endUnix, frames, bytes,
                   recordsByTypeJson, recordsByLayoutJson, crcRejected, layoutRejected,
                   implausibleByCauseJson, duplicatesInSession, expectedCount, receivedCount,
                   firstUnix, lastUnix, rawBatchId, rawSha256, withheldStep, withheldReason,
                   ackDisposition
            FROM $TABLE_CHUNK
            WHERE attemptId = ? AND idx = ?
            LIMIT 1
            """.trimIndent(),
            arrayOf(attemptId.toString(), idx.toString()),
        ).use { c ->
            if (!c.moveToFirst()) return null
            OffloadChunkRow(
                attemptId = c.getLong(0),
                idx = c.getInt(1),
                endTokenHex = c.getString(2),
                trim = c.getLong(3),
                secondWord = c.getLong(4),
                endUnix = c.getLong(5),
                frames = c.getInt(6),
                bytes = c.getInt(7),
                recordsByType = HistoryOffloadLedgerExport.intMapFromJson(c.getNullableString(8)),
                recordsByLayout = HistoryOffloadLedgerExport.intMapFromJson(c.getNullableString(9)),
                crcRejected = c.getInt(10),
                layoutRejected = c.getInt(11),
                implausibleByCause = HistoryOffloadLedgerExport.intMapFromJson(c.getNullableString(12)),
                duplicatesInSession = c.getInt(13),
                expectedCount = c.getNullableInt(14),
                receivedCount = c.getInt(15),
                firstUnix = c.getNullableLong(16),
                lastUnix = c.getNullableLong(17),
                rawBatchId = c.getNullableString(18),
                rawSha256 = c.getNullableString(19),
                withheldStep = c.getNullableString(20),
                withheldReason = c.getNullableString(21),
                ackDisposition = c.getNullableString(22),
            )
        }

    private fun readAttempt(c: Cursor): OffloadAttempt = OffloadAttempt(
        id = c.getLong(0),
        deviceKey = c.getString(1),
        linkId = c.getNullableString(2),
        sessionSeq = c.getInt(3),
        trigger = c.getString(4),
        family = c.getString(5),
        firmware = c.getNullableString(6),
        fwSource = c.getNullableString(7),
        mode = OffloadMode.fromWireName(c.getString(8)),
        startedAtMs = c.getLong(9),
        endedAtMs = c.getNullableLong(10),
        end = OffloadEnd.fromWireName(c.getNullableString(11)),
        rangeBefore = RangeSnapshot.fromJson(c.getNullableString(12)),
        rangeAfter = RangeSnapshot.fromJson(c.getNullableString(13)),
        backlogPagesBefore = c.getNullableLong(14),
        backlogPagesAfter = c.getNullableLong(15),
        estMinBefore = c.getNullableLong(16),
        estMinAfter = c.getNullableLong(17),
        recordsDecoded = c.getInt(18),
        frames = c.getInt(19),
        bytes = c.getInt(20),
        chunks = c.getInt(21),
        chunksFolded = c.getInt(22),
        endRepeats = c.getInt(23),
        msSinceLastEnd = c.getNullableLong(24),
        acksSent = c.getInt(25),
        recordsPerSec = c.getNullableDouble(26),
        connPriority = c.getNullableString(27),
        phy = c.getNullableString(28),
        externalTrimDeltaPages = c.getNullableLong(29),
        summary = c.getNullableString(30),
    )

    private fun readChunks(db: SQLiteDatabase, attemptId: Long): List<OffloadChunkRow> =
        db.rawQuery(
            """
            SELECT attemptId, idx, endTokenHex, trim, secondWord, endUnix, frames, bytes,
                   recordsByTypeJson, recordsByLayoutJson, crcRejected, layoutRejected,
                   implausibleByCauseJson, duplicatesInSession, expectedCount, receivedCount,
                   firstUnix, lastUnix, rawBatchId, rawSha256, withheldStep, withheldReason,
                   ackDisposition
            FROM $TABLE_CHUNK
            WHERE attemptId = ?
            ORDER BY idx ASC
            """.trimIndent(),
            arrayOf(attemptId.toString()),
        ).use { c ->
            val out = ArrayList<OffloadChunkRow>(c.count)
            while (c.moveToNext()) {
                out.add(
                    OffloadChunkRow(
                        attemptId = c.getLong(0),
                        idx = c.getInt(1),
                        endTokenHex = c.getString(2),
                        trim = c.getLong(3),
                        secondWord = c.getLong(4),
                        endUnix = c.getLong(5),
                        frames = c.getInt(6),
                        bytes = c.getInt(7),
                        recordsByType = HistoryOffloadLedgerExport.intMapFromJson(c.getNullableString(8)),
                        recordsByLayout = HistoryOffloadLedgerExport.intMapFromJson(c.getNullableString(9)),
                        crcRejected = c.getInt(10),
                        layoutRejected = c.getInt(11),
                        implausibleByCause = HistoryOffloadLedgerExport.intMapFromJson(c.getNullableString(12)),
                        duplicatesInSession = c.getInt(13),
                        expectedCount = c.getNullableInt(14),
                        receivedCount = c.getInt(15),
                        firstUnix = c.getNullableLong(16),
                        lastUnix = c.getNullableLong(17),
                        rawBatchId = c.getNullableString(18),
                        rawSha256 = c.getNullableString(19),
                        withheldStep = c.getNullableString(20),
                        withheldReason = c.getNullableString(21),
                        ackDisposition = c.getNullableString(22),
                    ),
                )
            }
            out
        }

    private fun readLatch(c: Cursor): HistoryServedLatchState = HistoryServedLatchState(
        deviceKey = c.getString(0),
        firmware = c.getString(1),
        verdict = HistoryServedVerdict.fromWireName(c.getString(2)),
        sinceMs = c.getNullableLong(3),
        qualifyingAttempts = c.getInt(4),
    )

    internal fun activeSynchronousMode(): Int {
        flush()
        return synchronized(lock) {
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
    }

    private class OpenHelper(context: Context, dbName: String) :
        StoreOpenHelper(context, dbName, DB_VERSION) {

        init { setWriteAheadLoggingEnabled(true) }

        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.setForeignKeyConstraintsEnabled(true)
            db.enableWriteAheadLogging()
            // NORMAL synchronous mode under WAL matches noop-core.sqlite: crash-safe against
            // app/process death without per-transaction flash fsync() stalls during offload.
            db.execSQL(EVERYDAY_SYNC)
            db.rawQuery("PRAGMA wal_autocheckpoint = 1000", null).use { it.moveToFirst() }
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS $TABLE_ATTEMPT (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    deviceKey TEXT NOT NULL,
                    linkId TEXT,
                    sessionSeq INTEGER NOT NULL,
                    trigger TEXT NOT NULL,
                    family TEXT NOT NULL,
                    firmware TEXT,
                    fwSource TEXT,
                    mode TEXT NOT NULL,
                    startedAtMs INTEGER NOT NULL,
                    endedAtMs INTEGER,
                    end TEXT,
                    rangeBeforeJson TEXT,
                    rangeAfterJson TEXT,
                    backlogPagesBefore INTEGER,
                    backlogPagesAfter INTEGER,
                    estMinBefore INTEGER,
                    estMinAfter INTEGER,
                    recordsDecoded INTEGER NOT NULL DEFAULT 0,
                    frames INTEGER NOT NULL DEFAULT 0,
                    bytes INTEGER NOT NULL DEFAULT 0,
                    chunks INTEGER NOT NULL DEFAULT 0,
                    chunksFolded INTEGER NOT NULL DEFAULT 0,
                    endRepeats INTEGER NOT NULL DEFAULT 0,
                    msSinceLastEnd INTEGER,
                    acksSent INTEGER NOT NULL DEFAULT 0,
                    recordsPerSec REAL,
                    connPriority TEXT,
                    phy TEXT,
                    externalTrimDeltaPages INTEGER,
                    summary TEXT
                )
                """.trimIndent(),
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_offloadAttempt_device_started ON $TABLE_ATTEMPT(deviceKey, startedAtMs DESC)",
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS $TABLE_CHUNK (
                    attemptId INTEGER NOT NULL,
                    idx INTEGER NOT NULL,
                    endTokenHex TEXT NOT NULL,
                    trim INTEGER NOT NULL,
                    secondWord INTEGER NOT NULL,
                    endUnix INTEGER NOT NULL,
                    frames INTEGER NOT NULL,
                    bytes INTEGER NOT NULL,
                    recordsByTypeJson TEXT NOT NULL DEFAULT '{}',
                    recordsByLayoutJson TEXT NOT NULL DEFAULT '{}',
                    crcRejected INTEGER NOT NULL DEFAULT 0,
                    layoutRejected INTEGER NOT NULL DEFAULT 0,
                    implausibleByCauseJson TEXT NOT NULL DEFAULT '{}',
                    duplicatesInSession INTEGER NOT NULL DEFAULT 0,
                    expectedCount INTEGER,
                    receivedCount INTEGER NOT NULL DEFAULT 0,
                    firstUnix INTEGER,
                    lastUnix INTEGER,
                    rawBatchId TEXT,
                    rawSha256 TEXT,
                    withheldStep TEXT,
                    withheldReason TEXT,
                    ackDisposition TEXT,
                    PRIMARY KEY (attemptId, idx),
                    FOREIGN KEY (attemptId) REFERENCES $TABLE_ATTEMPT(id) ON DELETE CASCADE
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS $TABLE_LATCH (
                    deviceKey TEXT PRIMARY KEY NOT NULL,
                    firmware TEXT NOT NULL,
                    verdict TEXT NOT NULL,
                    sinceMs INTEGER,
                    qualifyingAttempts INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent(),
            )
            SqliteStorageLifecycle.ensureTables(db, OWNED_STORES)
        }

        override fun onOpen(db: SQLiteDatabase) {
            super.onOpen(db)
            if (!db.isReadOnly) {
                SqliteStorageLifecycle.ensureTables(db, OWNED_STORES)
            }
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // Version 1 initial schema; additive lifecycle tables ensured in onOpen.
        }
    }

    companion object {
        private const val TAG = "HistoryOffloadLedger"
        private const val EVERYDAY_SYNC = "PRAGMA synchronous = NORMAL"

        const val DEFAULT_DB_NAME = "noop_history_offload.db"
        private val store = OneStore(DEFAULT_DB_NAME, ::OpenHelper)
        const val TABLE_ATTEMPT = "offloadAttempt"
        const val TABLE_CHUNK = "offloadChunk"
        const val TABLE_LATCH = "historyServedLatch"
        const val DB_VERSION = 1
        internal val OWNED_STORES: Set<PruningStore> = setOf(
            PruningStore.HISTORY_OFFLOAD_ATTEMPT,
            PruningStore.HISTORY_OFFLOAD_CHUNK,
        )
        private const val SQLITE_BIND_CHUNK = 500
        private val asyncInstanceSeq = AtomicInteger(
            runCatching { SecureRandom().nextInt(1024) }
                .getOrElse { (System.nanoTime() xor (System.currentTimeMillis() shl 4)).toInt() and 0x3FF },
        )

        private const val SELECT_ATTEMPT = """
            SELECT id, deviceKey, linkId, sessionSeq, trigger, family, firmware, fwSource, mode,
                   startedAtMs, endedAtMs, end, rangeBeforeJson, rangeAfterJson,
                   backlogPagesBefore, backlogPagesAfter, estMinBefore, estMinAfter,
                   recordsDecoded, frames, bytes, chunks, chunksFolded, endRepeats,
                   msSinceLastEnd, acksSent, recordsPerSec, connPriority, phy,
                   externalTrimDeltaPages, summary
            FROM $TABLE_ATTEMPT
        """
    }
}

private fun ContentValues.putNullableString(key: String, value: String?) {
    if (value != null) put(key, value) else putNull(key)
}

private fun ContentValues.putNullableLong(key: String, value: Long?) {
    if (value != null) put(key, value) else putNull(key)
}

private fun ContentValues.putNullableInt(key: String, value: Int?) {
    if (value != null) put(key, value) else putNull(key)
}

private fun ContentValues.putNullableDouble(key: String, value: Double?) {
    if (value != null) put(key, value) else putNull(key)
}

private fun Cursor.getNullableString(idx: Int): String? = if (isNull(idx)) null else getString(idx)
private fun Cursor.getNullableLong(idx: Int): Long? = if (isNull(idx)) null else getLong(idx)
private fun Cursor.getNullableInt(idx: Int): Int? = if (isNull(idx)) null else getInt(idx)
private fun Cursor.getNullableDouble(idx: Int): Double? = if (isNull(idx)) null else getDouble(idx)
