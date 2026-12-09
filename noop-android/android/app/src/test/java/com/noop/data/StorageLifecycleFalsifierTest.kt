package com.noop.data

import com.noop.ble.gatt.GattOps

import android.os.Looper
import android.app.Application
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import com.noop.biohack.InMemoryBiohackStore
import com.noop.ble.Backfiller
import com.noop.ble.ClockRef
import com.noop.ble.WhoopBleClient
import com.noop.ble.ledger.InMemoryLinkLedger
import com.noop.ble.ledger.LinkDeviceKey
import com.noop.ble.ledger.LinkLedgerDb
import com.noop.ble.ledger.LinkLedgerExport
import com.noop.ble.ledger.LinkLedgerRecord
import com.noop.ble.ledger.LinkLedgerRedactor
import com.noop.ble.ledger.LinkRestoreResult
import com.noop.ble.ledger.SqliteLinkLedger
import com.noop.ble.offload.HistoryOffloadLedger
import com.noop.ble.offload.HistoryOffloadLedgerExport
import com.noop.ble.offload.InMemoryHistoryOffloadLedger
import com.noop.ble.offload.OffloadAttempt
import com.noop.ble.offload.OffloadAttemptFinish
import com.noop.ble.offload.OffloadChunkRow
import com.noop.ble.offload.OffloadEnd
import com.noop.ble.offload.OffloadMode
import com.noop.ble.offload.RawArchiveResult
import com.noop.ble.offload.RawOutboxChunkArchive
import com.noop.ble.offload.SqliteHistoryOffloadLedger
import com.noop.data.export.AcquisitionExport
import com.noop.data.export.AcquisitionRows
import com.noop.data.raw.InMemoryRawOutbox
import com.noop.data.raw.RawBatchMeta
import com.noop.data.raw.RawOutboxCodec
import com.noop.data.raw.SqliteRawOutbox
import com.noop.protocol.CommandNumber
import com.noop.protocol.Crc
import com.noop.protocol.DeviceFamily
import com.noop.protocol.MetadataType
import com.noop.stability.GooseMaintenanceEngine
import com.noop.prefs.NoopPrefs
import com.noop.ui.device.runProductionAcquisitionExport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.SyncFailedException
import java.security.MessageDigest
import java.util.Random
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * Twelve deterministic JVM falsifiers (L01–L12) proving the W6.3 (#65) bounded raw-storage
 * lifecycle, atomic pruning coverage, exact export receipts, redaction preflight, BLE/ACK-23
 * invariance, and zero `noop-core.sqlite` / Swift schema mutation contracts.
 *
 * Uses real file-backed SQLite databases, deterministic clocks, deterministic fault hooks,
 * and zero wall-clock sleeps.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class StorageLifecycleFalsifierTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val app get() = RuntimeEnvironment.getApplication()
    private val nowMs = 1_800_000_000_000L
    private val nowSec = nowMs / 1_000L
    private val dayMs = 86_400_000L
    private val daySec = 86_400L

    private val t1Ms = nowMs - 100L * dayMs
    private val t2Ms = nowMs - 95L * dayMs
    private val t3Ms = nowMs - 2L * dayMs
    private val t4Ms = nowMs - 1L * dayMs

    private val framesA = listOf(byteArrayOf(0xAA.toByte(), 0x0C, 0x00, 0x01, 0x02, 0x03))
    private val framesB = listOf(byteArrayOf(0xAA.toByte(), 0x0C, 0x00, 0x04, 0x05, 0x06))

    @After
    fun tearDownObserver() {
        SqliteStorageLifecycle.pathOpenObserver = null
    }

    private fun uniqueDb(prefix: String): String = "${prefix}_${UUID.randomUUID()}.db"

    private fun rawMeta(
        id: String,
        capturedAtSec: Long,
        byteSize: Int = 100,
        syncedAtSec: Long? = null,
    ) = RawBatchMeta(
        batchId = id,
        deviceId = "dev_synthetic",
        clockRef = ClockRef(device = 1_000, wall = capturedAtSec.toInt()),
        capturedAt = capturedAtSec,
        startTs = capturedAtSec - 60L,
        endTs = capturedAtSec,
        frameCount = framesA.size,
        byteSize = byteSize,
        syncedAt = syncedAtSec,
        family = "whoop5",
    )

    private fun linkRow(
        id: String,
        startedAtMs: Long,
        endedAtMs: Long? = startedAtMs + 5_000L,
        historyRecords: Int = 10,
    ) = LinkLedgerRecord(
        linkId = id,
        startedAtMs = startedAtMs,
        endedAtMs = endedAtMs,
        redactedDeviceId = "AA:XX:XX:XX:XX:FF",
        firmwareVersion = "50.41.1.0",
        hardwareFamily = "whoop5",
        bondState = "BOND_BONDED_ENCRYPTED",
        historyServed = true,
        historyRecords = historyRecords,
        disconnectReason = if (endedAtMs != null) "intentional" else null,
    )

    private fun offloadAttempt(
        sessionSeq: Int,
        startedAtMs: Long,
        closed: Boolean = true,
    ) = OffloadAttempt(
        deviceKey = LinkDeviceKey.of("AA:BB:CC:DD:EE:FF"),
        linkId = "link-$sessionSeq",
        sessionSeq = sessionSeq,
        trigger = "manual",
        family = "whoop5",
        firmware = "50.41.1.0",
        fwSource = "hello",
        mode = OffloadMode.PEEK,
        startedAtMs = startedAtMs,
        endedAtMs = if (closed) startedAtMs + 10_000L else null,
        end = if (closed) OffloadEnd.STRAP_ENDED else null,
    )

    private fun chunkRow(attemptId: Long, idx: Int, trim: Long = idx.toLong(), frames: Int = 2) = OffloadChunkRow(
        attemptId = attemptId,
        idx = idx,
        endTokenHex = "%016x".format(trim),
        trim = trim,
        secondWord = 0L,
        endUnix = 1_760_000_000L + idx,
        frames = frames,
        bytes = frames * 124,
        receivedCount = frames,
        rawBatchId = "hist-syn-$trim-${"a".repeat(8)}",
        rawSha256 = "a".repeat(64),
    )

    private fun emptyRows(): AcquisitionRows = object : AcquisitionRows {
        override suspend fun hr(from: Long, to: Long, limit: Int) = emptyList<HrTimedRow>()
        override suspend fun rr(from: Long, to: Long, limit: Int) = emptyList<RrTimedRow>()
    }

    private fun cleanLinkJson(): String = LinkLedgerExport.toRedactedJson(emptyList())
    private fun cleanOffloadJson(): String = HistoryOffloadLedgerExport.toRedactedJson(emptyList())

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun targetOf(
        out: OutputStream,
        onCommitDurable: () -> Unit = {},
    ): ExportPublicationTarget = object : ExportPublicationTarget {
        override val outputStream: OutputStream = out
        override fun commitDurable() {
            out.flush()
            onCommitDurable()
        }
        override fun close() {
            out.close()
        }
    }

    private fun destinationOf(
        outProvider: () -> OutputStream?,
        onCommitDurable: () -> Unit = {},
        onDeletePartial: () -> Unit = {},
    ): ExportPublicationDestination = object : ExportPublicationDestination {
        override fun openTarget(): ExportPublicationTarget? {
            val stream = outProvider() ?: return null
            return targetOf(stream, onCommitDurable)
        }
        override fun deletePartialOnFailure() = onDeletePartial()
    }

    /** Generates a realistic ~40 KiB compressible raw batch whose zlib payload is ~6-8 KiB (>5x compression). */
    private fun realisticCompressibleFrames(seed: Int, rawBytes: Int = 40_960, saltBytes: Int = 6_144): List<ByteArray> {
        val buf = ByteArray(rawBytes)
        val rng = Random(seed.toLong() * 31_337L + 7L)
        val salt = ByteArray(saltBytes)
        rng.nextBytes(salt)
        salt.copyInto(buf, 0)
        // Remaining bytes simulate structured periodic sensor samples (compressible).
        for (i in saltBytes until rawBytes) {
            buf[i] = ((i / 16 + seed) and 0x0F).toByte()
        }
        return listOf(buf)
    }

    private fun unzipOrdered(zipBytes: ByteArray): LinkedHashMap<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                out[entry.name] = zis.readBytes()
                zis.closeEntry()
            }
        }
        return out
    }

    // ============================================================================================
    // L01 — Atomic prune + tombstone on all three sidecars + isolation & BEGIN IMMEDIATE lock
    // ============================================================================================
    @Test
    fun l01_atomicPruneAndTombstoneAcrossAllThreeSidecars() = runBlocking {
        val amplePressure = StoragePressureSnapshot(
            freeDiskBytes = StorageLifecycleConstants.DISK_FLOOR_BYTES + 100_000_000L,
            rawAllocatedBytes = 10_000L,
            hardRawCapBytes = StorageLifecycleConstants.HARD_RAW_CAP_BYTES,
        )

        // 1. RawOutbox
        val rawDbName = uniqueDb("l01_raw")
        val rawDbFile = app.getDatabasePath(rawDbName)
        SqliteRawOutbox(app, rawDbName).use { raw ->
            val a = raw.enqueueRawBatch(rawMeta("a", t1Ms / 1000L, byteSize = 100), framesA) // qualifies age AND cap
            val b = raw.enqueueRawBatch(rawMeta("b", t2Ms / 1000L, byteSize = 100), framesA) // qualifies age
            val c = raw.enqueueRawBatch(rawMeta("c", t3Ms / 1000L, byteSize = 100), framesA) // qualifies cap only
            val s = raw.enqueueRawBatch(rawMeta("s", t4Ms / 1000L, byteSize = 100), framesB) // survivor
            raw.recordExportReceipts(
                listOf(a, b, c, s).map { it.toExportReceipt(exportedAtMs = nowMs - 1_000L, exportId = "exp-l01") },
            )

            var readerSawPreCommitOnly = false
            var competingWriterBlocked = false
            raw.insideImmediateTxHook = {
                // Second read-only connection sees ONLY pre-commit state (4 rows, 0 coverage).
                SQLiteDatabase.openDatabase(rawDbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { reader ->
                    val batchCount = reader.rawQuery("SELECT COUNT(*) FROM rawBatch", null).use { cur ->
                        cur.moveToFirst(); cur.getInt(0)
                    }
                    val covCount = reader.rawQuery("SELECT COUNT(*) FROM pruning_coverage", null).use { cur ->
                        cur.moveToFirst(); cur.getInt(0)
                    }
                    readerSawPreCommitOnly = (batchCount == 4 && covCount == 0)
                }
                // Competing writer cannot enter BEGIN IMMEDIATE while immediate tx holds writer lock.
                SQLiteDatabase.openDatabase(rawDbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { writer2 ->
                    writer2.rawQuery("PRAGMA busy_timeout = 0", null).use { it.moveToFirst() }
                    try {
                        writer2.execSQL("BEGIN IMMEDIATE")
                        writer2.execSQL("ROLLBACK")
                    } catch (_: SQLiteDatabaseLockedException) {
                        competingWriterBlocked = true
                    } catch (_: SQLiteException) {
                        competingWriterBlocked = true
                    }
                }
            }

            // Cap = 150 -> s(100) survives; a,b qualify for age (< now-30d); c qualifies for cap only.
            val res = raw.pruneRawWithLifecycle(
                nowMs = nowMs,
                keepWindowSeconds = 30L * daySec,
                maxRawBytes = 150L,
                pressure = amplePressure,
                operationId = "op-l01-raw",
            )
            assertTrue(readerSawPreCommitOnly)
            assertTrue("Competing writer must be blocked while BEGIN IMMEDIATE holds lock", competingWriterBlocked)
            val committed = res as LifecyclePruneResult.Committed
            assertEquals(3L, committed.outcome.deletedCount)
            assertEquals(listOf("s"), raw.allBatches().map { it.batchId })
            assertArrayEquals(framesB[0], raw.rawFrames("s")[0])
            assertEquals(2, committed.outcome.coverageRecords.size)
            assertEquals(
                PruningCoverageRecord(PruningStore.RAW_OUTBOX, t1Ms, t2Ms, 2L, PruningReason.RETENTION_AGE, nowMs, t2Ms),
                committed.outcome.coverageRecords[0],
            )
            assertEquals(
                PruningCoverageRecord(PruningStore.RAW_OUTBOX, t3Ms, t3Ms, 1L, PruningReason.RETENTION_BYTE_CAP_EXPORTED, nowMs, t3Ms),
                committed.outcome.coverageRecords[1],
            )
            // Second connection now sees complete post-commit state.
            SQLiteDatabase.openDatabase(rawDbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { reader ->
                val batchCount = reader.rawQuery("SELECT COUNT(*) FROM rawBatch", null).use { it.moveToFirst(); it.getInt(0) }
                val covCount = reader.rawQuery("SELECT COUNT(*) FROM pruning_coverage", null).use { it.moveToFirst(); it.getInt(0) }
                assertEquals(1, batchCount)
                assertEquals(2, covCount)
            }
        }

        // 2. LinkLedger
        val linkDbName = uniqueDb("l01_link")
        val linkDbFile = app.getDatabasePath(linkDbName)
        SqliteLinkLedger(app, linkDbName).use { ledger ->
            val a = ledger.upsert(linkRow("a", t1Ms))
            val b = ledger.upsert(linkRow("b", t2Ms))
            val c = ledger.upsert(linkRow("c", t3Ms))
            val s = ledger.upsert(linkRow("s", t4Ms))
            ledger.recordExportReceipts(listOf(a, b, c, s).map { it.toExportReceipt(nowMs - 1_000L, "exp-l01") })

            var readerSawPreCommit = false
            ledger.insideImmediateTxHook = {
                SQLiteDatabase.openDatabase(linkDbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { reader ->
                    val rows = reader.rawQuery("SELECT COUNT(*) FROM linkLedger", null).use { it.moveToFirst(); it.getInt(0) }
                    val cov = reader.rawQuery("SELECT COUNT(*) FROM pruning_coverage", null).use { it.moveToFirst(); it.getInt(0) }
                    readerSawPreCommit = (rows == 4 && cov == 0)
                }
            }
            val res = ledger.pruneWithLifecycle(
                nowMs = nowMs,
                maxRecords = 1,
                maxAgeMs = 90L * dayMs,
                pressure = amplePressure,
                operationId = "op-l01-link",
            )
            assertTrue(readerSawPreCommit)
            val committed = res as LifecyclePruneResult.Committed
            assertEquals(3L, committed.outcome.deletedCount)
            assertEquals(listOf(s), ledger.all())
            assertEquals(
                listOf(
                    PruningCoverageRecord(PruningStore.LINK_LEDGER, t1Ms, t2Ms, 2L, PruningReason.RETENTION_AGE, nowMs, t2Ms),
                    PruningCoverageRecord(PruningStore.LINK_LEDGER, t3Ms, t3Ms, 1L, PruningReason.RETENTION_ROW_CAP, nowMs, t3Ms),
                ),
                committed.outcome.coverageRecords,
            )
        }

        // 3. HistoryOffloadLedger (parent + child chunks, age/count overlap without double count)
        val offloadDbName = uniqueDb("l01_offload")
        val offloadDbFile = app.getDatabasePath(offloadDbName)
        SqliteHistoryOffloadLedger(app, offloadDbName, clockMs = { nowMs }).use { offload ->
            val idA = offload.startAttempt(offloadAttempt(1, t1Ms, closed = false)) // qualifies age AND count, has 2 chunks
            assertTrue(offload.appendChunk(chunkRow(idA, 1, trim = 10)))
            assertTrue(offload.appendChunk(chunkRow(idA, 2, trim = 20)))
            offload.finishAttempt(idA, OffloadAttemptFinish(t1Ms + 5_000L, OffloadEnd.STRAP_ENDED, recordsDecoded = 4, frames = 4, bytes = 496, chunks = 2))

            val idB = offload.startAttempt(offloadAttempt(2, t2Ms, closed = true)) // qualifies age
            val idC = offload.startAttempt(offloadAttempt(3, t3Ms, closed = false)) // qualifies count only, has 1 chunk
            assertTrue(offload.appendChunk(chunkRow(idC, 1, trim = 30)))
            offload.finishAttempt(idC, OffloadAttemptFinish(t3Ms + 5_000L, OffloadEnd.STRAP_ENDED, recordsDecoded = 2, frames = 2, bytes = 248, chunks = 1))

            val idS = offload.startAttempt(offloadAttempt(4, t4Ms, closed = true)) // survivor

            val allReceipts = listOf(idA, idB, idC, idS)
                .mapNotNull { offload.attemptWithChunks(it) }
                .flatMap { it.toExportReceipts(nowMs - 1_000L, "exp-l01") }
            offload.recordExportReceipts(allReceipts)

            var readerSawPreCommit = false
            offload.insideImmediateTxHook = {
                SQLiteDatabase.openDatabase(offloadDbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { reader ->
                    val att = reader.rawQuery("SELECT COUNT(*) FROM offloadAttempt", null).use { it.moveToFirst(); it.getInt(0) }
                    val chk = reader.rawQuery("SELECT COUNT(*) FROM offloadChunk", null).use { it.moveToFirst(); it.getInt(0) }
                    val cov = reader.rawQuery("SELECT COUNT(*) FROM pruning_coverage", null).use { it.moveToFirst(); it.getInt(0) }
                    readerSawPreCommit = (att == 4 && chk == 3 && cov == 0)
                }
            }

            val res = offload.pruneWithLifecycle(
                nowMs = nowMs,
                maxAttempts = 1,
                maxAgeMs = 90L * dayMs,
                pressure = amplePressure,
                operationId = "op-l01-offload",
            )
            assertTrue(readerSawPreCommit)
            val committed = res as LifecyclePruneResult.Committed
            assertEquals(3L, committed.outcome.deletedCount) // a, b, c (no double count!)
            assertEquals(3L, committed.outcome.childDeletedCount) // 2 chunks on a + 1 chunk on c
            assertEquals(listOf(idS), offload.recentAttempts(10).map { it.id })
            assertEquals(
                listOf(
                    PruningCoverageRecord(PruningStore.HISTORY_OFFLOAD_ATTEMPT, t1Ms, t2Ms, 2L, PruningReason.RETENTION_AGE, nowMs, t2Ms),
                    PruningCoverageRecord(PruningStore.HISTORY_OFFLOAD_CHUNK, t1Ms, t1Ms, 2L, PruningReason.RETENTION_AGE, nowMs, t1Ms),
                    PruningCoverageRecord(PruningStore.HISTORY_OFFLOAD_ATTEMPT, t3Ms, t3Ms, 1L, PruningReason.RETENTION_ROW_CAP, nowMs, t3Ms),
                    PruningCoverageRecord(PruningStore.HISTORY_OFFLOAD_CHUNK, t3Ms, t3Ms, 1L, PruningReason.RETENTION_ROW_CAP, nowMs, t3Ms),
                ),
                committed.outcome.coverageRecords,
            )
        }
    }

    @Test
    fun l01b_ordinaryExportedLedgerPruningRespectsBoundedVictimAndChunkBudget() = runBlocking {
        val amplePressure = StoragePressureSnapshot(
            freeDiskBytes = StorageLifecycleConstants.DISK_FLOOR_BYTES + 100_000_000L,
            rawAllocatedBytes = 10_000L,
        )

        // 1. LinkLedger: 7 exported rows (3 aged AND over cap, 4 cap-only) with maxBatchVictims = 3.
        for (store in listOf(SqliteLinkLedger(app, uniqueDb("l01b_link")), InMemoryLinkLedger())) {
            try {
                val aged = (1..3).map { i -> store.upsert(linkRow("aged-$i", t1Ms + i * 1_000L)) }
                val capOnly = (1..4).map { i -> store.upsert(linkRow("cap-$i", t3Ms + i * 1_000L)) }
                val survivor = store.upsert(linkRow("keep-newest", t4Ms))
                store.recordExportReceipts(
                    (aged + capOnly + survivor).map { it.toExportReceipt(nowMs - 1_000L, "exp-l01b-link") },
                )

                // Pass 1 (budget = 3): deletes 3 aged rows (deduplicated from cap), leaves 4 cap + 1 survivor!
                val p1 = store.pruneWithLifecycle(
                    nowMs = nowMs,
                    maxRecords = 1,
                    maxAgeMs = 90L * dayMs,
                    pressure = amplePressure,
                    operationId = "op-l01b-link-1",
                    maxBatchVictims = 3,
                ) as LifecyclePruneResult.Committed
                assertEquals(3L, p1.outcome.deletedCount)
                assertEquals(5, store.count())
                assertEquals(1, p1.outcome.coverageRecords.size)
                assertEquals(PruningReason.RETENTION_AGE, p1.outcome.coverageRecords.single().reason)
                assertEquals(3L, p1.outcome.coverageRecords.single().count)

                // Pass 2 (budget = 3): deletes 3 of 4 remaining cap-only rows, leaves 1 cap-only + 1 survivor!
                val p2 = store.pruneWithLifecycle(
                    nowMs = nowMs,
                    maxRecords = 1,
                    maxAgeMs = 90L * dayMs,
                    pressure = amplePressure,
                    operationId = "op-l01b-link-2",
                    maxBatchVictims = 3,
                ) as LifecyclePruneResult.Committed
                assertEquals(3L, p2.outcome.deletedCount)
                assertEquals(2, store.count())
                assertEquals(PruningReason.RETENTION_ROW_CAP, p2.outcome.coverageRecords.single().reason)
                assertEquals(3L, p2.outcome.coverageRecords.single().count)

                // Pass 3 (budget = 3): finishes final 1 cap-only row, leaving only keep-newest!
                val p3 = store.pruneWithLifecycle(
                    nowMs = nowMs,
                    maxRecords = 1,
                    maxAgeMs = 90L * dayMs,
                    pressure = amplePressure,
                    operationId = "op-l01b-link-3",
                    maxBatchVictims = 3,
                ) as LifecyclePruneResult.Committed
                assertEquals(1L, p3.outcome.deletedCount)
                assertEquals(listOf("keep-newest"), store.all().map { it.linkId })
                assertEquals(7L, store.pruningCoverage().sumOf { it.count })
            } finally {
                if (store is AutoCloseable) store.close()
            }
        }

        // 2. HistoryOffloadLedger (SQLite & InMemory): 5 exported attempts x 3 chunks (15 chunks total),
        //    with maxBatchVictims = 10 and maxDeletedChunks = 7 -> deletes 2 attempts (6 chunks) per pass!
        val offloadStores: List<HistoryOffloadLedger> = listOf(
            SqliteHistoryOffloadLedger(app, uniqueDb("l01b_off"), clockMs = { nowMs }),
            InMemoryHistoryOffloadLedger(clockMs = { nowMs }),
        )
        for (offload in offloadStores) {
            try {
                val ids = ArrayList<Long>()
                for (i in 1..5) {
                    val ts = if (i <= 2) t1Ms + i * 1_000L else t3Ms + i * 1_000L
                    val id = offload.startAttempt(offloadAttempt(i, ts, closed = false))
                    for (c in 1..3) assertTrue(offload.appendChunk(chunkRow(id, c, trim = (i * 10 + c).toLong())))
                    offload.finishAttempt(
                        id,
                        OffloadAttemptFinish(ts + 5_000L, OffloadEnd.STRAP_ENDED, recordsDecoded = 6, frames = 6, bytes = 744, chunks = 3),
                    )
                    ids.add(id)
                }
                val keepId = offload.startAttempt(offloadAttempt(6, t4Ms, closed = true))
                val receipts = (ids + keepId)
                    .mapNotNull { offload.attemptWithChunks(it) }
                    .flatMap { it.toExportReceipts(nowMs - 1_000L, "exp-l01b-off") }
                offload.recordExportReceipts(receipts)

                // Pass 1: chunk budget = 7 allows only 2 attempts (6 chunks; 3rd would be 9 > 7).
                val p1 = offload.pruneWithLifecycle(
                    nowMs = nowMs,
                    maxAttempts = 1,
                    maxAgeMs = 90L * dayMs,
                    pressure = amplePressure,
                    operationId = "op-l01b-off-1",
                    maxBatchVictims = 10,
                    maxDeletedChunks = 7,
                ) as LifecyclePruneResult.Committed
                assertEquals(2L, p1.outcome.deletedCount)
                assertEquals(6L, p1.outcome.childDeletedCount)
                assertEquals(4, offload.recentAttempts(20).size) // 3 remaining backlog + keepId
                assertEquals(
                    listOf(
                        PruningCoverageRecord(PruningStore.HISTORY_OFFLOAD_ATTEMPT, t1Ms + 1_000L, t1Ms + 2_000L, 2L, PruningReason.RETENTION_AGE, nowMs, t1Ms + 2_000L),
                        PruningCoverageRecord(PruningStore.HISTORY_OFFLOAD_CHUNK, t1Ms + 1_000L, t1Ms + 2_000L, 6L, PruningReason.RETENTION_AGE, nowMs, t1Ms + 2_000L),
                    ),
                    p1.outcome.coverageRecords,
                )

                // Pass 2: next 2 cap-only attempts (6 chunks), leaving 1 backlog + keepId.
                val p2 = offload.pruneWithLifecycle(
                    nowMs = nowMs,
                    maxAttempts = 1,
                    maxAgeMs = 90L * dayMs,
                    pressure = amplePressure,
                    operationId = "op-l01b-off-2",
                    maxBatchVictims = 10,
                    maxDeletedChunks = 7,
                ) as LifecyclePruneResult.Committed
                assertEquals(2L, p2.outcome.deletedCount)
                assertEquals(6L, p2.outcome.childDeletedCount)
                assertEquals(2, offload.recentAttempts(20).size)
                assertTrue(p2.outcome.coverageRecords.all { it.reason == PruningReason.RETENTION_ROW_CAP })

                // Pass 3: final 1 cap-only attempt (3 chunks), leaving only keepId.
                val p3 = offload.pruneWithLifecycle(
                    nowMs = nowMs,
                    maxAttempts = 1,
                    maxAgeMs = 90L * dayMs,
                    pressure = amplePressure,
                    operationId = "op-l01b-off-3",
                    maxBatchVictims = 10,
                    maxDeletedChunks = 7,
                ) as LifecyclePruneResult.Committed
                assertEquals(1L, p3.outcome.deletedCount)
                assertEquals(3L, p3.outcome.childDeletedCount)
                assertEquals(listOf(keepId), offload.recentAttempts(20).map { it.id })
                val cov = offload.pruningCoverage()
                assertEquals(5L, cov.filter { it.store == PruningStore.HISTORY_OFFLOAD_ATTEMPT }.sumOf { it.count })
                assertEquals(15L, cov.filter { it.store == PruningStore.HISTORY_OFFLOAD_CHUNK }.sumOf { it.count })
            } finally {
                if (offload is AutoCloseable) offload.close()
            }
        }

        // 3. HistoryOffloadLedger first-attempt chunk budget enforcement (P2 #8):
        //    an oversized 8-chunk attempt under maxDeletedChunks = 7 must NEVER delete 8 chunks in one pass!
        val oversizedOffloadStores: List<HistoryOffloadLedger> = listOf(
            SqliteHistoryOffloadLedger(app, uniqueDb("l01b_off_oversized"), clockMs = { nowMs }),
            InMemoryHistoryOffloadLedger(clockMs = { nowMs }),
        )
        for (offload in oversizedOffloadStores) {
            try {
                val bigId = offload.startAttempt(offloadAttempt(1, t1Ms, closed = false))
                for (c in 1..8) assertTrue(offload.appendChunk(chunkRow(bigId, c, trim = (100 + c).toLong())))
                offload.finishAttempt(
                    bigId,
                    OffloadAttemptFinish(t1Ms + 5_000L, OffloadEnd.STRAP_ENDED, recordsDecoded = 16, frames = 16, bytes = 1984, chunks = 8),
                )
                val secondId = offload.startAttempt(offloadAttempt(2, t2Ms, closed = false))
                for (c in 1..2) assertTrue(offload.appendChunk(chunkRow(secondId, c, trim = (200 + c).toLong())))
                offload.finishAttempt(
                    secondId,
                    OffloadAttemptFinish(t2Ms + 5_000L, OffloadEnd.STRAP_ENDED, recordsDecoded = 4, frames = 4, bytes = 496, chunks = 2),
                )
                val keepId = offload.startAttempt(offloadAttempt(3, t4Ms, closed = true))

                val receipts = listOf(bigId, secondId, keepId)
                    .mapNotNull { offload.attemptWithChunks(it) }
                    .flatMap { it.toExportReceipts(nowMs - 1_000L, "exp-l01b-oversized") }
                offload.recordExportReceipts(receipts)

                // Pass 1 (maxDeletedChunks = 7): folds 7 oldest chunks of the 8-chunk attempt (NEVER 8!).
                val p1 = offload.pruneWithLifecycle(
                    nowMs = nowMs,
                    maxAttempts = 1,
                    maxAgeMs = 90L * dayMs,
                    pressure = amplePressure,
                    operationId = "op-l01b-oversized-1",
                    maxBatchVictims = 10,
                    maxDeletedChunks = 7,
                ) as LifecyclePruneResult.Committed
                assertEquals(0L, p1.outcome.deletedCount)
                assertEquals(7L, p1.outcome.childDeletedCount)
                assertEquals(1, offload.attemptWithChunks(bigId)!!.chunkRows.size)
                assertEquals(listOf(8), offload.attemptWithChunks(bigId)!!.chunkRows.map { it.idx })
                assertEquals(
                    listOf(
                        PruningCoverageRecord(PruningStore.HISTORY_OFFLOAD_CHUNK, t1Ms, t1Ms, 7L, PruningReason.RETENTION_AGE, nowMs, t1Ms),
                    ),
                    p1.outcome.coverageRecords,
                )

                // Pass 2 (maxDeletedChunks = 7): finishes oversized attempt (1 chunk) + second attempt (2 chunks) = 3 <= 7!
                val p2 = offload.pruneWithLifecycle(
                    nowMs = nowMs,
                    maxAttempts = 1,
                    maxAgeMs = 90L * dayMs,
                    pressure = amplePressure,
                    operationId = "op-l01b-oversized-2",
                    maxBatchVictims = 10,
                    maxDeletedChunks = 7,
                ) as LifecyclePruneResult.Committed
                assertEquals(2L, p2.outcome.deletedCount)
                assertEquals(3L, p2.outcome.childDeletedCount)
                assertEquals(listOf(keepId), offload.recentAttempts(10).map { it.id })
                val cov = offload.pruningCoverage()
                assertEquals(2L, cov.filter { it.store == PruningStore.HISTORY_OFFLOAD_ATTEMPT }.sumOf { it.count })
                assertEquals(10L, cov.filter { it.store == PruningStore.HISTORY_OFFLOAD_CHUNK }.sumOf { it.count })
            } finally {
                if (offload is AutoCloseable) offload.close()
            }
        }
    }

    // ============================================================================================
    // L02 — Rollback at all crash windows, SQL abort trigger, idempotent retry, append-only
    // ============================================================================================
    @Test
    fun l02_rollbackAtAllCrashWindowsIdempotentRetryAndAppendOnlyEnforcement() = runBlocking {
        val pressure = StoragePressureSnapshot(
            freeDiskBytes = StorageLifecycleConstants.DISK_FLOOR_BYTES + 100_000_000L,
            rawAllocatedBytes = 10_000L,
        )

        // --- A. RawOutbox rollback at all 3 pre-commit windows + trigger abort + post-commit checkpoint ---
        val rawDbName = uniqueDb("l02_raw")
        val rawDbFile = app.getDatabasePath(rawDbName)
        SqliteRawOutbox(app, rawDbName).use { raw ->
            val a = raw.enqueueRawBatch(rawMeta("a", t1Ms / 1000L), framesA)
            val s = raw.enqueueRawBatch(rawMeta("s", t4Ms / 1000L), framesB)
            raw.recordExportReceipts(listOf(a, s).map { it.toExportReceipt(nowMs - 1_000L, "exp-l02") })
        }

        val crashCases = listOf(
            Triple(false, PruneFaultPoint.AFTER_DELETE_BEFORE_COVERAGE_INSERT, "op-raw-crash-a"),
            Triple(true, PruneFaultPoint.AFTER_COVERAGE_INSERT_BEFORE_DELETE, "op-raw-crash-b"),
            Triple(false, PruneFaultPoint.AFTER_BOTH_BEFORE_COMMIT, "op-raw-crash-c"),
        )
        for ((insertFirst, faultPoint, opId) in crashCases) {
            SqliteRawOutbox(app, rawDbName).use { raw ->
                raw.insertCoverageBeforeDelete = insertFirst
                raw.pruneFaultHook = PruneFaultHook { pt ->
                    if (pt == faultPoint) throw IOException("simulated-crash-$faultPoint")
                }
                val res = raw.pruneRawWithLifecycle(nowMs, 30L * daySec, 1_000_000L, pressure, opId)
                assertTrue("Expected StorageFailure at $faultPoint", res is LifecyclePruneResult.StorageFailure)
                assertNull((res as LifecyclePruneResult.StorageFailure).committedOutcome)
            }
            // Reopen file-backed DB and verify zero partial mutation!
            SqliteRawOutbox(app, rawDbName).use { reopened ->
                assertEquals(listOf("a", "s"), reopened.allBatches().map { it.batchId })
                assertArrayEquals(framesA[0], reopened.rawFrames("a")[0])
                assertTrue(reopened.pruningCoverage().isEmpty())
                assertEquals(2, reopened.exportReceipts().size)
            }
        }

        // Real SQLite trigger aborting coverage INSERT must roll back DELETE cleanly!
        SQLiteDatabase.openDatabase(rawDbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL(
                "CREATE TRIGGER fail_cov_insert BEFORE INSERT ON pruning_coverage BEGIN SELECT RAISE(ABORT, 'disk_full_trigger'); END",
            )
        }
        SqliteRawOutbox(app, rawDbName).use { raw ->
            val res = raw.pruneRawWithLifecycle(nowMs, 30L * daySec, 1_000_000L, pressure, "op-raw-trigger")
            assertTrue(res is LifecyclePruneResult.StorageFailure)
            assertEquals(listOf("a", "s"), raw.allBatches().map { it.batchId })
            assertTrue(raw.pruningCoverage().isEmpty())
        }
        SQLiteDatabase.openDatabase(rawDbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("DROP TRIGGER fail_cov_insert")
        }

        // Post-commit checkpoint failure must NOT be reported as 0 pruned; retry with same opId is idempotent!
        SqliteRawOutbox(app, rawDbName).use { raw ->
            raw.pruneFaultHook = PruneFaultHook { pt ->
                if (pt == PruneFaultPoint.POST_COMMIT_CHECKPOINT) throw IOException("checkpoint-io-err")
            }
            val res = raw.pruneRawWithLifecycle(nowMs, 30L * daySec, 1_000_000L, pressure, "op-raw-commit-1")
            val failure = res as LifecyclePruneResult.StorageFailure
            assertEquals("post_commit_checkpoint_failed", failure.category)
            assertNotNull("Committed outcome must be surfaced honestly", failure.committedOutcome)
            assertEquals(1L, failure.committedOutcome!!.deletedCount)
        }
        // Reopen and retry SAME operationId -> idempotent, zero extra deletions, exact 1 coverage record!
        SqliteRawOutbox(app, rawDbName).use { reopened ->
            val retry = reopened.pruneRawWithLifecycle(nowMs, 30L * daySec, 1_000_000L, pressure, "op-raw-commit-1")
            val committed = retry as LifecyclePruneResult.Committed
            assertTrue(committed.outcome.alreadyCommitted)
            assertEquals(1L, committed.outcome.deletedCount)
            assertEquals(1, reopened.pruningCoverage().size)
            assertEquals(listOf("s"), reopened.allBatches().map { it.batchId })
        }

        // Append-only triggers block UPDATE and DELETE on pruning_coverage!
        SQLiteDatabase.openDatabase(rawDbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            try {
                db.execSQL("UPDATE pruning_coverage SET count = 99")
                fail("UPDATE on pruning_coverage must fail")
            } catch (_: SQLiteException) {
                // expected
            }
            try {
                db.execSQL("DELETE FROM pruning_coverage")
                fail("DELETE on pruning_coverage must fail")
            } catch (_: SQLiteException) {
                // expected
            }
        }

        // --- B. LinkLedger & HistoryOffloadLedger rollback at all 3 windows + idempotent retry ---
        val linkDbName = uniqueDb("l02_link")
        SqliteLinkLedger(app, linkDbName).use { ledger ->
            val a = ledger.upsert(linkRow("a", t1Ms))
            val s = ledger.upsert(linkRow("s", t4Ms))
            ledger.recordExportReceipts(listOf(a, s).map { it.toExportReceipt(nowMs - 1_000L, "exp-l02") })
        }
        for ((insertFirst, faultPoint, opId) in crashCases) {
            SqliteLinkLedger(app, linkDbName).use { ledger ->
                ledger.insertCoverageBeforeDelete = insertFirst
                ledger.pruneFaultHook = PruneFaultHook { pt -> if (pt == faultPoint) throw IOException("crash") }
                assertTrue(ledger.pruneWithLifecycle(nowMs, 10, 90L * dayMs, pressure, opId) is LifecyclePruneResult.StorageFailure)
            }
            SqliteLinkLedger(app, linkDbName).use { reopened ->
                assertEquals(listOf("a", "s"), reopened.all().map { it.linkId })
                assertTrue(reopened.pruningCoverage().isEmpty())
            }
        }
        SqliteLinkLedger(app, linkDbName).use { ledger ->
            ledger.pruneFaultHook = PruneFaultHook { pt ->
                if (pt == PruneFaultPoint.AFTER_COMMIT_BEFORE_RESULT) throw IOException("delivery-cut")
            }
            val failRes = ledger.pruneWithLifecycle(nowMs, 10, 90L * dayMs, pressure, "op-link-commit") as LifecyclePruneResult.StorageFailure
            assertEquals(1L, failRes.committedOutcome!!.deletedCount)
        }
        SqliteLinkLedger(app, linkDbName).use { reopened ->
            val retry = reopened.pruneWithLifecycle(nowMs, 10, 90L * dayMs, pressure, "op-link-commit") as LifecyclePruneResult.Committed
            assertTrue(retry.outcome.alreadyCommitted)
            assertEquals(1, reopened.pruningCoverage().size)
            assertEquals(listOf("s"), reopened.all().map { it.linkId })
        }

        val offloadDbName = uniqueDb("l02_offload")
        SqliteHistoryOffloadLedger(app, offloadDbName, clockMs = { nowMs }).use { offload ->
            val idA = offload.startAttempt(offloadAttempt(1, t1Ms, closed = false))
            assertTrue(offload.appendChunk(chunkRow(idA, 1, trim = 1)))
            offload.finishAttempt(idA, OffloadAttemptFinish(t1Ms + 5_000L, OffloadEnd.STRAP_ENDED, recordsDecoded = 2, frames = 2, bytes = 248, chunks = 1))
            val idS = offload.startAttempt(offloadAttempt(2, t4Ms, closed = true))
            val receipts = listOf(idA, idS).mapNotNull { offload.attemptWithChunks(it) }.flatMap { it.toExportReceipts(nowMs - 1_000L, "exp-l02") }
            offload.recordExportReceipts(receipts)
        }
        for ((insertFirst, faultPoint, opId) in crashCases) {
            SqliteHistoryOffloadLedger(app, offloadDbName, clockMs = { nowMs }).use { offload ->
                offload.insertCoverageBeforeDelete = insertFirst
                offload.pruneFaultHook = PruneFaultHook { pt -> if (pt == faultPoint) throw IOException("crash") }
                assertTrue(offload.pruneWithLifecycle(nowMs, 10, 90L * dayMs, pressure, opId) is LifecyclePruneResult.StorageFailure)
            }
            SqliteHistoryOffloadLedger(app, offloadDbName, clockMs = { nowMs }).use { reopened ->
                assertEquals(2, reopened.recentAttempts(10).size)
                assertTrue(reopened.pruningCoverage().isEmpty())
            }
        }
        // Maintenance engine must surface checkpoint failure honestly (NOT 0 pruned!).
        SqliteRawOutbox(app, uniqueDb("l02_maint_raw")).use { raw ->
            val a = raw.enqueueRawBatch(rawMeta("a", t1Ms / 1000L), framesA)
            raw.recordExportReceipts(listOf(a.toExportReceipt(nowMs - 1_000L, "exp-maint")))
            raw.pruneFaultHook = PruneFaultHook { pt ->
                if (pt == PruneFaultPoint.POST_COMMIT_CHECKPOINT) throw IOException("chk-fail")
            }
            val maintRes = GooseMaintenanceEngine.runWithLifecycle(
                nowMs = nowMs,
                rawOutbox = raw,
                linkLedger = InMemoryLinkLedger(),
                biohackStore = InMemoryBiohackStore(),
                cacheDir = tempFolder.newFolder("l02_cache"),
                filesDir = tempFolder.newFolder("l02_files"),
                freeDiskBytesProvider = { 300L * 1024L * 1024L },
            )
            assertEquals(1, maintRes.snapshot.rawOutboxPruned)
            assertFalse(maintRes.snapshot.allDbIntegrityOk)
            assertTrue(maintRes.snapshot.pruneFailures.contains("raw_outbox:post_commit_checkpoint_failed"))
        }
    }

    // ============================================================================================
    // L03 — Unexported ordinary retention is soft-blocked (syncedAt / building ZIP do not unblock)
    // ============================================================================================
    @Test
    fun l03_unexportedOrdinaryRetentionIsSoftBlocked() = runBlocking {
        val pressure = StoragePressureSnapshot(
            freeDiskBytes = 300L * 1024L * 1024L,
            rawAllocatedBytes = 50_000L,
        )
        SqliteRawOutbox(app, uniqueDb("l03_raw")).use { raw ->
            SqliteLinkLedger(app, uniqueDb("l03_link")).use { link ->
                SqliteHistoryOffloadLedger(app, uniqueDb("l03_offload"), clockMs = { nowMs }).use { offload ->
                    // Raw: old batch with imported/non-null syncedAt (NO receipt!) + exported eligible neighbor.
                    raw.enqueueRawBatch(rawMeta("raw-unexp", t1Ms / 1000L, byteSize = 120), framesA)
                    raw.markRawBatchSynced("raw-unexp", at = (t1Ms / 1000L) + 60L)
                    val rawExp = raw.enqueueRawBatch(rawMeta("raw-exp", t2Ms / 1000L, byteSize = 80), framesB)
                    raw.recordExportReceipts(listOf(rawExp.toExportReceipt(nowMs - 1_000L, "exp-l03")))

                    // Link: old unexported closed + old open active + exported eligible neighbor.
                    link.upsert(linkRow("link-unexp", t1Ms))
                    link.upsert(linkRow("link-open", t1Ms, endedAtMs = null))
                    val linkExp = link.upsert(linkRow("link-exp", t2Ms))
                    link.recordExportReceipts(listOf(linkExp.toExportReceipt(nowMs - 1_000L, "exp-l03")))

                    // Offload: old unexported closed + old open active + exported eligible neighbor.
                    val offUnexp = offload.startAttempt(offloadAttempt(1, t1Ms, closed = true))
                    val offOpen = offload.startAttempt(offloadAttempt(2, t1Ms, closed = false))
                    val offExp = offload.startAttempt(offloadAttempt(3, t2Ms, closed = true))
                    offload.recordExportReceipts(offload.attemptWithChunks(offExp)!!.toExportReceipts(nowMs - 1_000L, "exp-l03"))

                    // Merely building an AcquisitionExport ZIP (without SAF publication / raw frames) must NOT unblock!
                    AcquisitionExport.writeZip(
                        out = ByteArrayOutputStream(),
                        rows = emptyRows(),
                        toS = nowSec,
                        linkLedgerJson = { link.exportRedactedJson() },
                        offloadLedgerJson = { offload.exportRedactedJson() },
                        appVersion = "1.0.0-test",
                        coverage = { emptyList() },
                    )

                    val guard = GooseMaintenanceEngine.evaluateArchivalGuard(
                        nowMs = nowMs,
                        rawOutbox = raw,
                        linkLedger = link,
                        historyOffloadLedger = offload,
                        freeDiskBytes = pressure.freeDiskBytes,
                        rawAllocatedBytes = pressure.rawAllocatedBytes,
                    )
                    assertTrue(guard.archivalRequired)
                    val rawGuard = guard.perStore[PruningStore.RAW_OUTBOX] as ArchivalGuardStatus.ArchivalRecommended
                    assertEquals(1L, rawGuard.unexportedRows)
                    assertEquals(t1Ms, rawGuard.oldestTs)
                    assertEquals(120L, rawGuard.bytes)

                    val runRes = GooseMaintenanceEngine.runWithLifecycle(
                        nowMs = nowMs,
                        rawOutbox = raw,
                        linkLedger = link,
                        historyOffloadLedger = offload,
                        biohackStore = InMemoryBiohackStore(),
                        cacheDir = tempFolder.newFolder("l03_cache"),
                        filesDir = tempFolder.newFolder("l03_files"),
                        freeDiskBytesProvider = { pressure.freeDiskBytes },
                        rawAllocatedBytesProvider = { pressure.rawAllocatedBytes },
                    )

                    // Exported neighbors pruned cleanly; unexported + active rows remain intact!
                    assertEquals(listOf("raw-unexp"), raw.allBatches().map { it.batchId })
                    assertArrayEquals(framesA[0], raw.rawFrames("raw-unexp")[0])
                    assertEquals(setOf("link-unexp", "link-open"), link.all().map { it.linkId }.toSet())
                    assertEquals(setOf(offUnexp, offOpen), offload.recentAttempts(10).map { it.id }.toSet())
                    // Zero unexported coverage emitted!
                    assertTrue(runRes.committedCoverage.all { it.exportedThroughMs != null })
                    assertTrue(runRes.snapshot.archivalRequired)

                    // Running again when ONLY unexported candidates remain returns Blocked with 0 deletions & 0 new coverage!
                    val covBefore = raw.pruningCoverage().size
                    val blocked = raw.pruneRawWithLifecycle(nowMs, 30L * daySec, 1_000_000L, pressure, "op-l03-again")
                    assertTrue(blocked is LifecyclePruneResult.Blocked)
                    assertEquals(covBefore, raw.pruningCoverage().size)
                }
            }
        }
    }

    // ============================================================================================
    // L04 — Exported normal prune, exact boundaries, stable tie-break & checked unit conversion
    // ============================================================================================
    @Test
    fun l04_exportedNormalPruneExactBoundariesAndCheckedUnits() = runBlocking {
        val keepWindowSec = 30L * daySec
        val cutoffSec = nowSec - keepWindowSec
        val cutoffMs = cutoffSec * 1_000L
        val pressure = StoragePressureSnapshot(300L * 1024L * 1024L, 10_000L)

        SqliteRawOutbox(app, uniqueDb("l04_raw")).use { raw ->
            val below = raw.enqueueRawBatch(rawMeta("a", cutoffSec - 1L, byteSize = 100), framesA) // strictly < cutoff -> pruned
            val exact = raw.enqueueRawBatch(rawMeta("b", cutoffSec, byteSize = 100), framesA) // exact == cutoff -> kept!
            val dup1 = raw.enqueueRawBatch(rawMeta("c", nowSec - 10L, byteSize = 100), framesA) // same ts, key "c"
            val dup2 = raw.enqueueRawBatch(rawMeta("d", nowSec - 10L, byteSize = 100), framesA) // same ts, key "d" (newer key)
            raw.recordExportReceipts(listOf(below, exact, dup1, dup2).map { it.toExportReceipt(nowMs, "exp-l04") })

            // Cap = 200 -> keeps 2 newest: dup2 ("d") + dup1 ("c") survive; exact ("b") hits cap, below ("a") hits age!
            val res = raw.pruneRawWithLifecycle(nowMs, keepWindowSec, 200L, pressure, "op-l04-1") as LifecyclePruneResult.Committed
            assertEquals(listOf("c", "d"), raw.allBatches().map { it.batchId })
            assertEquals(
                listOf(
                    PruningCoverageRecord(PruningStore.RAW_OUTBOX, (cutoffSec - 1L) * 1000L, (cutoffSec - 1L) * 1000L, 1L, PruningReason.RETENTION_AGE, nowMs, (cutoffSec - 1L) * 1000L),
                    PruningCoverageRecord(PruningStore.RAW_OUTBOX, cutoffMs, cutoffMs, 1L, PruningReason.RETENTION_BYTE_CAP_EXPORTED, nowMs, cutoffMs),
                ),
                res.outcome.coverageRecords,
            )

            // Cap = 100 -> stable tie-break on identical timestamp keeps "d", drops "c".
            val tieRes = raw.pruneRawWithLifecycle(nowMs, keepWindowSec, 100L, pressure, "op-l04-2") as LifecyclePruneResult.Committed
            assertEquals(listOf("d"), raw.allBatches().map { it.batchId })
            assertEquals(1L, tieRes.outcome.deletedCount)

            // Empty pass appends ZERO new coverage rows.
            val covCountBefore = raw.pruningCoverage().size
            val emptyRes = raw.pruneRawWithLifecycle(nowMs, keepWindowSec, 10_000L, pressure, "op-l04-empty") as LifecyclePruneResult.Committed
            assertEquals(0L, emptyRes.outcome.deletedCount)
            assertTrue(emptyRes.outcome.coverageRecords.isEmpty())
            assertEquals(covCountBefore, raw.pruningCoverage().size)
        }

        // Exact age boundary on LinkLedger (same UTC instant in ms vs raw seconds).
        SqliteLinkLedger(app, uniqueDb("l04_link")).use { link ->
            val below = link.upsert(linkRow("a", cutoffMs - 1L))
            val exact = link.upsert(linkRow("b", cutoffMs))
            link.recordExportReceipts(listOf(below, exact).map { it.toExportReceipt(nowMs, "exp-l04-link") })
            val res = link.pruneWithLifecycle(nowMs, maxRecords = 10, maxAgeMs = keepWindowSec * 1_000L, pressure = pressure, operationId = "op-l04-link")
            val committed = res as LifecyclePruneResult.Committed
            assertEquals(1L, committed.outcome.deletedCount)
            assertEquals(listOf("b"), link.all().map { it.linkId })
            assertEquals(cutoffMs - 1L, committed.outcome.coverageRecords.single().droppedToMs)
        }

        // Invalid / overflow seconds rejected loudly (never silently wrapped).
        for (badSec in listOf(-1L, Long.MAX_VALUE, Long.MAX_VALUE / 1_000L + 1L)) {
            try {
                StorageLifecycleConstants.secondsToMillisChecked(badSec)
                fail("Expected StorageLifecycleException for badSec=$badSec")
            } catch (_: StorageLifecycleException) {
                // expected
            }
        }
    }

    // ============================================================================================
    // L05 — Hard emergency, exact 200 MiB / 256 MiB boundaries, exported-first, ENOSPC safety
    // ============================================================================================
    @Test
    fun l05_hardEmergencyExportedFirstOrderingAndStorageFullSafety() = runBlocking {
        val floor = StorageLifecycleConstants.DISK_FLOOR_BYTES // 209_715_200L
        val cap = StorageLifecycleConstants.HARD_RAW_CAP_BYTES // 268_435_456L
        assertEquals(209_715_200L, floor)
        assertEquals(268_435_456L, cap)

        // Table-driven exact boundary verification: equality is NOT hard pressure!
        val cases = listOf(
            Triple(floor - 1L, cap, true),
            Triple(floor, cap, false),
            Triple(floor + 1L, cap, false),
            Triple(floor, cap - 1L, false),
            Triple(floor, cap + 1L, true),
        )
        SqliteRawOutbox(app, uniqueDb("l05_bounds")).use { raw ->
            for ((freeDisk, rawAlloc, expectHard) in cases) {
                val snap = StoragePressureSnapshot(freeDisk, rawAlloc, floor, cap)
                val status = raw.archivalGuardStatus(nowMs, 30L * daySec, cap, snap)
                assertEquals(
                    "free=$freeDisk raw=$rawAlloc expectedHard=$expectHard",
                    expectHard,
                    status is ArchivalGuardStatus.HardCapWarning,
                )
            }
        }

        // Exported-first ordering + minimum bounded unexported loss under over-cap (even with ample free disk!),
        // accounting for ACTUAL stored compressedBytes (not inflated uncompressed byteSize!).
        SqliteRawOutbox(app, uniqueDb("l05_emerg")).use { raw ->
            val payload1 = listOf(ByteArray(120) { i -> ((i * 37 + 1) and 0xFF).toByte() })
            val payload2 = listOf(ByteArray(120) { i -> ((i * 53 + 2) and 0xFF).toByte() })
            val payload3 = listOf(ByteArray(120) { i -> ((i * 71 + 3) and 0xFF).toByte() })
            val payload4 = listOf(ByteArray(120) { i -> ((i * 89 + 4) and 0xFF).toByte() })
            val expOld = raw.enqueueRawBatch(rawMeta("exp-1", t1Ms / 1000L, byteSize = 120), payload1)
            raw.recordExportReceipts(listOf(expOld.toExportReceipt(nowMs - 1_000L, "exp-l05")))
            raw.enqueueRawBatch(rawMeta("unexp-1", t2Ms / 1000L, byteSize = 120), payload2)
            raw.enqueueRawBatch(rawMeta("unexp-2", t3Ms / 1000L, byteSize = 120), payload3)
            raw.enqueueRawBatch(rawMeta("unexp-3", t4Ms / 1000L, byteSize = 120), payload4)

            val oneBatchCompressed = raw.storageAllocation().liveCompressedPayloadBytes / 4L
            // Deficit slightly over 1 batch's compressed size -> deletes exp-1 FIRST, then ONLY unexp-1; keeps unexp-2 & unexp-3!
            val deficit = oneBatchCompressed + 20L
            val overCapPressure = StoragePressureSnapshot(
                freeDiskBytes = floor + 100_000_000L,
                rawAllocatedBytes = cap + deficit,
                floorBytes = floor,
                hardRawCapBytes = cap,
            )
            val preStatus = raw.archivalGuardStatus(nowMs, 30L * daySec, cap, overCapPressure)
            assertTrue(preStatus is ArchivalGuardStatus.HardCapWarning)

            val res = raw.pruneRawWithLifecycle(nowMs, 30L * daySec, cap, overCapPressure, "op-l05-emerg") as LifecyclePruneResult.Committed
            assertEquals(listOf("unexp-2", "unexp-3"), raw.allBatches().map { it.batchId })
            assertEquals(2, res.outcome.coverageRecords.size)
            assertEquals(PruningReason.EMERGENCY_DISK_FLOOR_EXPORTED, res.outcome.coverageRecords[0].reason)
            assertEquals(1L, res.outcome.coverageRecords[0].count)
            assertNotNull(res.outcome.coverageRecords[0].exportedThroughMs)
            assertEquals(PruningReason.EMERGENCY_DISK_FLOOR_UNEXPORTED, res.outcome.coverageRecords[1].reason)
            assertEquals(1L, res.outcome.coverageRecords[1].count)
            assertNull(res.outcome.coverageRecords[1].exportedThroughMs)

            // Even when freeDisk provider does not increase, maintenance does ONE bounded step and does NOT loop through all captures.
            var freeCalls = 0
            val maintRes = GooseMaintenanceEngine.runWithLifecycle(
                nowMs = nowMs,
                rawOutbox = raw,
                linkLedger = InMemoryLinkLedger(),
                biohackStore = InMemoryBiohackStore(),
                cacheDir = tempFolder.newFolder("l05_cache"),
                filesDir = tempFolder.newFolder("l05_files"),
                freeDiskBytesProvider = { freeCalls++; floor - 50L }, // deficit = 50B -> deletes only 1 batch (unexp-2), leaves unexp-3!
                rawAllocatedBytesProvider = { 500L },
                operationIdPrefix = "op-l05-maint",
            )
            assertTrue(freeCalls >= 2)
            assertEquals(listOf("unexp-3"), raw.allBatches().map { it.batchId })
            assertEquals(1, maintRes.snapshot.rawOutboxPruned)
        }

        // Real file-backed repeated-pass test #1: auto_vacuum = INCREMENTAL + realistic >5x compression!
        // Note: an open SQLite WAL DB has ~106 KiB fixed baseline (schema pages + 32 KiB -shm), so use
        // a 160 KiB cap and seed 12 realistic compressible batches (~480 KiB raw -> ~80 KiB compressed,
        // growing the real file well past 160 KiB) so Pass 1 shrinks physical file <= cap with survivors!
        val smallCapBytes = 160L * 1024L // 160 KiB cap
        SqliteRawOutbox(app, uniqueDb("l05_incr_repeat")).use { raw ->
            for (i in 1..12) {
                val frames = realisticCompressibleFrames(seed = i, rawBytes = 40_960, saltBytes = 10_240)
                raw.enqueueRawBatch(
                    rawMeta("comp-$i", (t4Ms / 1000L) - (20 - i) * 60L, byteSize = frames.sumOf { it.size }),
                    frames,
                )
            }
            val before = raw.reclaimPages(freeDiskBytes = floor + 100_000_000L)
            assertEquals("Fresh SqliteRawOutbox must enable INCREMENTAL auto_vacuum (2)", 2, before.autoVacuumMode)
            assertTrue(
                "Expected realistic compression (>3x): raw=${12 * 40_960} compressed=${before.liveCompressedPayloadBytes}",
                before.liveCompressedPayloadBytes * 3L < 12L * 40_960L,
            )
            assertTrue("Expected real file allocation over 160 KiB cap, got ${before.physicalFileBytes}", before.physicalFileBytes > smallCapBytes)

            // Pass 1 via GooseMaintenanceEngine with REAL SQLite allocation (no synthetic override!).
            val pass1 = GooseMaintenanceEngine.runWithLifecycle(
                nowMs = nowMs,
                rawOutbox = raw,
                linkLedger = InMemoryLinkLedger(),
                biohackStore = InMemoryBiohackStore(),
                cacheDir = tempFolder.newFolder("l05_incr_c1"),
                filesDir = tempFolder.newFolder("l05_incr_f1"),
                freeDiskBytesProvider = { floor + 100_000_000L },
                rawMaxUnsyncedBytes = smallCapBytes,
                operationIdPrefix = "op-l05-incr-p1",
            )
            assertTrue("Pass 1 must prune enough compressed batches to reclaim below cap", pass1.snapshot.rawOutboxPruned >= 1)
            assertTrue("Pass 1 must keep newer unexported survivors", raw.allBatches().isNotEmpty())
            val afterPass1 = raw.storageAllocation()
            assertTrue(
                "INCREMENTAL vacuum + WAL truncate must shrink real physical file <= cap (before=$before, after=$afterPass1, cap=$smallCapBytes)",
                afterPass1.physicalFileBytes <= smallCapBytes && afterPass1.liveAllocatedBytes <= smallCapBytes,
            )

            // New unexported capture arrives (small enough to stay within cap).
            raw.enqueueRawBatch(rawMeta("fresh-capture", nowSec - 10L, byteSize = 6), framesB)
            val countBeforePass2 = raw.allBatches().size
            val covBeforePass2 = raw.pruningCoverage().size

            // Pass 2 must delete ZERO new unexported captures!
            val pass2 = GooseMaintenanceEngine.runWithLifecycle(
                nowMs = nowMs + 60_000L,
                rawOutbox = raw,
                linkLedger = InMemoryLinkLedger(),
                biohackStore = InMemoryBiohackStore(),
                cacheDir = tempFolder.newFolder("l05_incr_c2"),
                filesDir = tempFolder.newFolder("l05_incr_f2"),
                freeDiskBytesProvider = { floor + 100_000_000L },
                rawMaxUnsyncedBytes = smallCapBytes,
                operationIdPrefix = "op-l05-incr-p2",
            )
            assertEquals("Pass 2 must NOT delete new unexported captures", 0, pass2.snapshot.rawOutboxPruned)
            assertEquals(countBeforePass2, raw.allBatches().size)
            assertTrue(raw.allBatches().any { it.batchId == "fresh-capture" })
            assertEquals(covBeforePass2, raw.pruningCoverage().size)
        }

        // Real file-backed repeated-pass test #2: legacy auto_vacuum = NONE where physical file stays stuck over cap!
        val legacyDbName = uniqueDb("l05_legacy_freelist")
        val legacyDbFile = app.getDatabasePath(legacyDbName)
        legacyDbFile.parentFile?.mkdirs()
        // Pre-create a legacy DB with auto_vacuum = NONE (0) before opening with SqliteRawOutbox.
        SQLiteDatabase.openOrCreateDatabase(legacyDbFile, null).use { pre ->
            pre.execSQL("PRAGMA auto_vacuum = NONE")
            pre.execSQL("VACUUM")
            pre.execSQL("CREATE TABLE _legacy_seed (x INTEGER)")
            pre.execSQL("DROP TABLE _legacy_seed")
        }
        SqliteRawOutbox(app, legacyDbName).use { raw ->
            raw.allowFullVacuumReclaim = false // simulate unsafe/blocked full VACUUM -> freelist stays unshrinkable
            for (i in 1..12) {
                val frames = realisticCompressibleFrames(seed = 100 + i, rawBytes = 40_960, saltBytes = 10_240)
                raw.enqueueRawBatch(
                    rawMeta("leg-$i", (t4Ms / 1000L) - (20 - i) * 60L, byteSize = frames.sumOf { it.size }),
                    frames,
                )
            }
            assertEquals(0, raw.storageAllocation().autoVacuumMode)
            assertTrue(raw.reclaimPages(freeDiskBytes = floor + 100_000_000L).physicalFileBytes > smallCapBytes)

            // Pass 1 trims live allocation below cap, leaving freelist pages while physical file stays > cap.
            val pass1 = GooseMaintenanceEngine.runWithLifecycle(
                nowMs = nowMs,
                rawOutbox = raw,
                linkLedger = InMemoryLinkLedger(),
                biohackStore = InMemoryBiohackStore(),
                cacheDir = tempFolder.newFolder("l05_leg_c1"),
                filesDir = tempFolder.newFolder("l05_leg_f1"),
                freeDiskBytesProvider = { floor + 100_000_000L },
                rawMaxUnsyncedBytes = smallCapBytes,
                operationIdPrefix = "op-l05-leg-p1",
            )
            assertTrue(pass1.snapshot.rawOutboxPruned >= 1)
            assertTrue("Survivors must remain after live allocation drops below cap", raw.allBatches().isNotEmpty())
            val afterP1 = raw.storageAllocation()
            assertTrue("Expected freelist pages retained in legacy NONE DB", afterP1.reclaimableFreelistBytes > 0L)
            assertTrue("Live allocation must be <= cap (got ${afterP1.liveAllocatedBytes})", afterP1.liveAllocatedBytes <= smallCapBytes)
            assertTrue("Physical file remains high-water > cap (got ${afterP1.physicalFileBytes})", afterP1.physicalFileBytes > smallCapBytes)
            assertTrue("Unshrinkable physical high-water must block admission cleanly", raw.isStorageExhausted)

            val survivorsAfterP1 = raw.allBatches().map { it.batchId }
            val covAfterP1 = raw.pruningCoverage().size

            // Pass 2 must NOT keep deleting surviving unexported captures to chase the unchanged high-water file size!
            val pass2 = GooseMaintenanceEngine.runWithLifecycle(
                nowMs = nowMs + 60_000L,
                rawOutbox = raw,
                linkLedger = InMemoryLinkLedger(),
                biohackStore = InMemoryBiohackStore(),
                cacheDir = tempFolder.newFolder("l05_leg_c2"),
                filesDir = tempFolder.newFolder("l05_leg_f2"),
                freeDiskBytesProvider = { floor + 100_000_000L },
                rawMaxUnsyncedBytes = smallCapBytes,
                operationIdPrefix = "op-l05-leg-p2",
            )
            assertEquals("Repeated pass must NOT delete surviving unexported captures", 0, pass2.snapshot.rawOutboxPruned)
            assertTrue(pass2.rawPruneResult is LifecyclePruneResult.Blocked)
            assertTrue(pass2.preflightGuard.overall is ArchivalGuardStatus.HardCapWarning)
            assertEquals(survivorsAfterP1, raw.allBatches().map { it.batchId })
            assertEquals(covAfterP1, raw.pruningCoverage().size)
            assertTrue(raw.isStorageExhausted)
        }

        // Real file-backed L05 test #3a: disk floor recovers during reclamation -> ZERO unexported victims deleted!
        for (viaEngine in listOf(true, false)) {
            SqliteRawOutbox(app, uniqueDb("l05_floor_recover_$viaEngine")).use { raw ->
                val exportedOld = (1..10).map { i ->
                    val frames = realisticCompressibleFrames(seed = 200 + i, rawBytes = 40_960, saltBytes = 10_240)
                    raw.enqueueRawBatch(
                        rawMeta("exp-reclaim-$i", (t1Ms / 1000L) + i * 60L, byteSize = frames.sumOf { it.size }),
                        frames,
                    )
                }
                raw.recordExportReceipts(exportedOld.map { it.toExportReceipt(nowMs - 1_000L, "exp-reclaim") })
                val keptUnexported = (1..4).map { i ->
                    val frames = realisticCompressibleFrames(seed = 300 + i, rawBytes = 40_960, saltBytes = 10_240)
                    raw.enqueueRawBatch(
                        rawMeta("keep-unexp-$i", (t4Ms / 1000L) - (10 - i) * 60L, byteSize = frames.sumOf { it.size }),
                        frames,
                    )
                }
                // Delete exported rows with post-commit checkpoint fault so real freelist pages remain pending reclamation.
                raw.pruneFaultHook = PruneFaultHook { pt ->
                    if (pt == PruneFaultPoint.POST_COMMIT_CHECKPOINT) throw IOException("skip-post-commit-reclaim")
                }
                val setupRes = raw.pruneRawWithLifecycle(
                    nowMs = nowMs,
                    keepWindowSeconds = 30L * daySec,
                    maxRawBytes = cap,
                    pressure = StoragePressureSnapshot(floor + 100_000_000L, 0L, floor, cap),
                    operationId = "op-l05-setup-freelist-$viaEngine",
                )
                assertTrue(setupRes is LifecyclePruneResult.StorageFailure)
                raw.pruneFaultHook = null

                val beforeReclaim = raw.storageAllocation()
                assertTrue(
                    "Expected real reclaimable freelist pages before maintenance (got $beforeReclaim)",
                    beforeReclaim.reclaimableFreelistBytes >= 32_768L,
                )
                val initialPhysical = beforeReclaim.physicalFileBytes
                val deficitBelowFloor = 16_384L // 16 KiB below floor BEFORE reclamation; freeing >= 32 KiB restores floor!
                val dynamicFreeDiskProvider = {
                    val currentPhysical = raw.storageAllocation().physicalFileBytes
                    val freedBytes = (initialPhysical - currentPhysical).coerceAtLeast(0L)
                    (floor - deficitBelowFloor) + freedBytes
                }
                assertTrue(dynamicFreeDiskProvider() < floor)

                val covBefore = raw.pruningCoverage().size
                if (viaEngine) {
                    val runRes = GooseMaintenanceEngine.runWithLifecycle(
                        nowMs = nowMs,
                        rawOutbox = raw,
                        linkLedger = InMemoryLinkLedger(),
                        biohackStore = InMemoryBiohackStore(),
                        cacheDir = tempFolder.newFolder("l05_rec_c"),
                        filesDir = tempFolder.newFolder("l05_rec_f"),
                        freeDiskBytesProvider = dynamicFreeDiskProvider,
                        rawMaxUnsyncedBytes = cap,
                        operationIdPrefix = "op-l05-floor-rec-eng",
                    )
                    assertEquals("Disk floor recovered during reclamation -> 0 unexported victims deleted", 0, runRes.snapshot.rawOutboxPruned)
                    assertTrue("Post-reclamation disk floor must be healthy", runRes.snapshot.diskFloorOk)
                    assertTrue(runRes.preflightGuard.overall is ArchivalGuardStatus.Clean)
                } else {
                    val stalePrePressure = StoragePressureSnapshot(
                        freeDiskBytes = dynamicFreeDiskProvider(),
                        rawAllocatedBytes = beforeReclaim.liveAllocatedBytes,
                        floorBytes = floor,
                        hardRawCapBytes = cap,
                        rawPhysicalFileBytes = beforeReclaim.physicalFileBytes,
                        rawReclaimableFreelistBytes = beforeReclaim.reclaimableFreelistBytes,
                    )
                    val pruneRes = raw.pruneRawWithLifecycle(
                        nowMs = nowMs,
                        keepWindowSeconds = 30L * daySec,
                        maxRawBytes = cap,
                        pressure = stalePrePressure,
                        operationId = "op-l05-floor-rec-direct",
                        freeDiskBytesProvider = dynamicFreeDiskProvider,
                    ) as LifecyclePruneResult.Committed
                    assertEquals("Direct RawOutbox prune must re-sample free disk after reclaim -> 0 deleted", 0L, pruneRes.outcome.deletedCount)
                }
                assertTrue("Reclamation must restore free disk >= floor", dynamicFreeDiskProvider() >= floor)
                assertEquals(keptUnexported.map { it.batchId }, raw.allBatches().map { it.batchId })
                assertEquals("Zero new coverage records emitted when floor recovers via reclamation", covBefore, raw.pruningCoverage().size)
                assertFalse(raw.isStorageExhausted)
            }
        }

        // Real file-backed L05 test #3b: persistent low-disk legacy auto_vacuum = NONE freelist below 256 MiB cap
        // across two consecutive passes (+ process restart Pass 3) -> physical recovery fails, admission blocks
        // cleanly, and subsequent passes preserve all remaining unexported captures (zero repeated-loss loop!).
        val lowDiskLegacyDb = uniqueDb("l05_legacy_lowdisk")
        val lowDiskLegacyFile = app.getDatabasePath(lowDiskLegacyDb)
        lowDiskLegacyFile.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(lowDiskLegacyFile, null).use { pre ->
            pre.execSQL("PRAGMA auto_vacuum = NONE")
            pre.execSQL("VACUUM")
            pre.execSQL("CREATE TABLE _legacy_lowdisk_seed (x INTEGER)")
            pre.execSQL("DROP TABLE _legacy_lowdisk_seed")
        }
        val survivorsAfterPass1: List<String>
        val covAfterPass1: Int
        SqliteRawOutbox(app, lowDiskLegacyDb).use { raw ->
            // Note: keep allowFullVacuumReclaim = true (production default) — full VACUUM is disabled below disk floor!
            for (i in 1..12) {
                val frames = realisticCompressibleFrames(seed = 400 + i, rawBytes = 40_960, saltBytes = 10_240)
                raw.enqueueRawBatch(
                    rawMeta("lowdisk-$i", (t4Ms / 1000L) - (20 - i) * 60L, byteSize = frames.sumOf { it.size }),
                    frames,
                )
            }
            // Truncate any seed WAL first so beforeP1 reflects the clean baseline physical file size.
            val beforeP1 = raw.reclaimPages(freeDiskBytes = floor + 100_000_000L)
            assertEquals(0, beforeP1.autoVacuumMode)
            assertEquals(0L, beforeP1.walFileBytes)
            assertTrue("Legacy DB physical size must be well below 256 MiB raw cap", beforeP1.physicalFileBytes < cap)

            val persistentLowDiskProvider = {
                val curPhysical = raw.storageAllocation().physicalFileBytes
                val freed = (beforeP1.physicalFileBytes - curPhysical).coerceAtLeast(0L)
                (floor - 24_576L) + freed
            }

            // Pass 1: below disk floor, physical recovery fails on auto_vacuum = NONE -> admission blocks cleanly!
            val pass1 = GooseMaintenanceEngine.runWithLifecycle(
                nowMs = nowMs,
                rawOutbox = raw,
                linkLedger = InMemoryLinkLedger(),
                biohackStore = InMemoryBiohackStore(),
                cacheDir = tempFolder.newFolder("l05_lowdisk_c1"),
                filesDir = tempFolder.newFolder("l05_lowdisk_f1"),
                freeDiskBytesProvider = persistentLowDiskProvider,
                rawMaxUnsyncedBytes = cap,
                operationIdPrefix = "op-l05-lowdisk-p1",
            )
            assertTrue("Pass 1 bounded prune should leave surviving unexported captures", raw.allBatches().isNotEmpty())
            val afterP1 = raw.storageAllocation()
            assertTrue("Pass 1 must leave trapped freelist pages in legacy NONE DB", afterP1.reclaimableFreelistBytes > 0L)
            assertTrue(
                "Legacy NONE DB below floor cannot physically shrink (before=${beforeP1.physicalFileBytes}, after=${afterP1.physicalFileBytes})",
                afterP1.physicalFileBytes >= beforeP1.physicalFileBytes,
            )
            assertTrue("Physical size remains below 256 MiB raw cap", afterP1.physicalFileBytes < cap)
            assertTrue("Unshrinkable low-disk DB must latch admission block cleanly", raw.isStorageExhausted)
            assertEquals(
                RawArchiveResult.Failed("raw-outbox-storage-exhausted"),
                RawOutboxChunkArchive(raw).archive(rawMeta("blocked-after-p1", nowSec, byteSize = 6), framesA),
            )

            survivorsAfterPass1 = raw.allBatches().map { it.batchId }
            covAfterPass1 = raw.pruningCoverage().size
            assertTrue(pass1.snapshot.rawOutboxPruned >= 1)

            // Pass 2: persistent low disk -> ZERO additional unexported captures deleted, admission remains blocked!
            val pass2 = GooseMaintenanceEngine.runWithLifecycle(
                nowMs = nowMs + 60_000L,
                rawOutbox = raw,
                linkLedger = InMemoryLinkLedger(),
                biohackStore = InMemoryBiohackStore(),
                cacheDir = tempFolder.newFolder("l05_lowdisk_c2"),
                filesDir = tempFolder.newFolder("l05_lowdisk_f2"),
                freeDiskBytesProvider = persistentLowDiskProvider,
                rawMaxUnsyncedBytes = cap,
                operationIdPrefix = "op-l05-lowdisk-p2",
            )
            assertEquals("Pass 2 must preserve remaining unexported captures (zero repeated-loss loop)", 0, pass2.snapshot.rawOutboxPruned)
            assertTrue("Pass 2 must report Blocked on unshrinkable low-disk DB", pass2.rawPruneResult is LifecyclePruneResult.Blocked)
            assertTrue(pass2.preflightGuard.overall is ArchivalGuardStatus.HardCapWarning)
            assertEquals(survivorsAfterPass1, raw.allBatches().map { it.batchId })
            assertEquals(covAfterPass1, raw.pruningCoverage().size)
            assertTrue(raw.isStorageExhausted)
        }
        // Pass 3 (fresh reopened instance simulating process restart): persisted NONE + freelist STILL preserves survivors!
        SqliteRawOutbox(app, lowDiskLegacyDb).use { reopened ->
            val pass3 = GooseMaintenanceEngine.runWithLifecycle(
                nowMs = nowMs + 120_000L,
                rawOutbox = reopened,
                linkLedger = InMemoryLinkLedger(),
                biohackStore = InMemoryBiohackStore(),
                cacheDir = tempFolder.newFolder("l05_lowdisk_c3"),
                filesDir = tempFolder.newFolder("l05_lowdisk_f3"),
                freeDiskBytesProvider = { floor - 24_576L },
                rawMaxUnsyncedBytes = cap,
                operationIdPrefix = "op-l05-lowdisk-p3",
            )
            assertEquals("Reopened Pass 3 must still preserve remaining unexported captures", 0, pass3.snapshot.rawOutboxPruned)
            assertTrue(pass3.rawPruneResult is LifecyclePruneResult.Blocked)
            assertEquals(survivorsAfterPass1, reopened.allBatches().map { it.batchId })
            assertEquals(covAfterPass1, reopened.pruningCoverage().size)
            assertTrue(reopened.isStorageExhausted)
        }

        // Injected SQLiteFullException during prune rolls back originals, latches exhaustion, and stops admission cleanly (no uncaught crash!).
        SqliteRawOutbox(app, uniqueDb("l05_enospc")).use { raw ->
            raw.enqueueRawBatch(rawMeta("survive-1", t1Ms / 1000L, byteSize = 100), framesA)
            raw.pruneFaultHook = PruneFaultHook { pt ->
                if (pt == PruneFaultPoint.AFTER_DELETE_BEFORE_COVERAGE_INSERT) {
                    throw SQLiteFullException("database or disk is full")
                }
            }
            val hardPressure = StoragePressureSnapshot(floor - 100L, cap + 100L, floor, cap)
            val failed = raw.pruneRawWithLifecycle(nowMs, 30L * daySec, cap, hardPressure, "op-l05-enospc")
            val storageFail = failed as LifecyclePruneResult.StorageFailure
            assertEquals("storage_exhausted", storageFail.category)
            assertNull(storageFail.committedOutcome)
            // Original data survived rollback and zero coverage added!
            assertEquals(listOf("survive-1"), raw.allBatches().map { it.batchId })
            assertTrue(raw.pruningCoverage().isEmpty())
            assertTrue(raw.storageExhaustedAdmissionBlock)

            // Subsequent RawOutboxChunkArchive admission fails cleanly -> ACK withheld!
            val archive = RawOutboxChunkArchive(raw)
            val archRes = archive.archive(rawMeta("hist-dev-1", t4Ms / 1000L, byteSize = 6), framesA)
            assertEquals(RawArchiveResult.Failed("raw-outbox-storage-exhausted"), archRes)
        }
    }

    // ============================================================================================
    // L06 — Cancelled / failed SAF delivery advances ZERO watermarks; post-linearization safety
    // ============================================================================================
    @Test
    fun l06_cancelledOrFailedSafDeliveryAdvancesNoWatermark() = runBlocking {
        val secretMarker = "AA:BB:CC:DD:EE:FF-Owner-Secret-Strap"
        SqliteLinkLedger(app, uniqueDb("l06_link")).use { link ->
            val rec = link.upsert(linkRow("link-1", t1Ms))
            val descriptor = AcquisitionExport.buildSnapshotDescriptor(
                exportId = "exp-l06",
                exportedAtMs = nowMs,
                exportedLinkRecords = listOf(rec),
                exportedOffloadAttempts = emptyList(),
            )

            suspend fun stageValidZip(out: OutputStream): Pair<String, ExportSnapshotDescriptor> {
                AcquisitionExport.writeZip(
                    out = out,
                    rows = emptyRows(),
                    toS = nowSec,
                    linkLedgerJson = { link.exportRedactedJson() },
                    offloadLedgerJson = null,
                    appVersion = "1.0.0-test",
                    coverage = { emptyList() },
                )
                return "ok" to descriptor
            }

            // 1. Picker null
            val resPickerNull = ExportPublicationSeam.publish(
                tempFile = File(tempFolder.root, "l06_1.tmp"),
                stageArchive = ::stageValidZip,
                destination = destinationOf(outProvider = { null }),
                receiptSinks = listOf(link),
            )
            assertEquals(ExportPublicationResult.PickerCancelled, resPickerNull)
            assertTrue(link.exportReceipts().isEmpty())

            // 2. Open failure, 3. Write failure after N bytes, 4. Flush failure, 5. commitDurable (fsync) failure, 6. Close failure
            val streamFailures = listOf(
                "open" to destinationOf(
                    outProvider = { throw IOException("open failed $secretMarker") },
                ),
                "write" to destinationOf(
                    outProvider = {
                        object : OutputStream() {
                            var written = 0
                            override fun write(b: Int) { if (++written > 16) throw IOException("write failed $secretMarker") }
                            override fun write(b: ByteArray, off: Int, len: Int) {
                                written += len
                                if (written > 16) throw IOException("write failed $secretMarker")
                            }
                        }
                    },
                ),
                "flush" to destinationOf(
                    outProvider = {
                        object : FilterOutputStream(ByteArrayOutputStream()) {
                            override fun flush() = throw IOException("flush failed $secretMarker")
                        }
                    },
                ),
                "commitDurable" to destinationOf(
                    outProvider = { ByteArrayOutputStream() },
                    onCommitDurable = { throw SyncFailedException("fsync failed $secretMarker") },
                ),
                "close" to destinationOf(
                    outProvider = {
                        object : FilterOutputStream(ByteArrayOutputStream()) {
                            override fun close() = throw IOException("close failed $secretMarker")
                        }
                    },
                ),
            )
            for ((label, dest) in streamFailures) {
                val res = ExportPublicationSeam.publish(
                    tempFile = File(tempFolder.root, "l06_$label.tmp"),
                    stageArchive = ::stageValidZip,
                    destination = dest,
                    receiptSinks = listOf(link),
                )
                val failed = res as ExportPublicationResult.Failed
                assertFalse("Error must never leak secret marker ($label)", failed.category.contains(secretMarker))
                assertTrue("Zero receipts allowed on $label failure", link.exportReceipts().isEmpty())
                if (label != "open") assertTrue("Partial cleanup must be attempted on $label", failed.partialCleanupAttempted)
            }

            // 7. Coroutine cancellation during copy (after temp ZIP completed normally) -> zero receipts & cleanup!
            var cleanedOnCopyCancel = false
            var cancelledCaught = false
            val copyJob = launch {
                try {
                    ExportPublicationSeam.publish(
                        tempFile = File(tempFolder.root, "l06_copy_cancel.tmp"),
                        stageArchive = ::stageValidZip,
                        destination = destinationOf(
                            outProvider = {
                                object : OutputStream() {
                                    override fun write(b: Int) { cancel("cancelled during copy") }
                                    override fun write(b: ByteArray, off: Int, len: Int) { cancel("cancelled during copy") }
                                }
                            },
                            onDeletePartial = { cleanedOnCopyCancel = true },
                        ),
                        receiptSinks = listOf(link),
                    )
                } catch (_: CancellationException) {
                    cancelledCaught = true
                }
            }
            copyJob.join()
            assertTrue(cancelledCaught)
            assertTrue(cleanedOnCopyCancel)
            assertTrue(link.exportReceipts().isEmpty())

            // 8. Cancellation observed right BEFORE success decision (after flush+sync+close) -> zero receipts & cleanup!
            var cleanedOnPreDecisionCancel = false
            var preDecisionCaught = false
            val preJob = launch {
                try {
                    ExportPublicationSeam.publish(
                        tempFile = File(tempFolder.root, "l06_pre_decision.tmp"),
                        stageArchive = ::stageValidZip,
                        destination = destinationOf(
                            outProvider = {
                                object : FilterOutputStream(ByteArrayOutputStream()) {
                                    override fun close() {
                                        super.close()
                                        cancel("cancelled before decision")
                                    }
                                }
                            },
                            onDeletePartial = { cleanedOnPreDecisionCancel = true },
                        ),
                        receiptSinks = listOf(link),
                    )
                } catch (_: CancellationException) {
                    preDecisionCaught = true
                }
            }
            preJob.join()
            assertTrue(preDecisionCaught)
            assertTrue(cleanedOnPreDecisionCancel)
            assertTrue(link.exportReceipts().isEmpty())

            // 9. Real file-backed destination: fd.sync() + close() complete BEFORE any receipt commits, and file reopens cleanly!
            val realZipFile = File(tempFolder.root, "l06_real_synced.zip")
            var receiptsBeforeSync = -1
            var receiptsAfterSyncBeforeClose = -1
            var receiptsInsideClose = -1
            val realFileRes = ExportPublicationSeam.publish(
                tempFile = File(tempFolder.root, "l06_real.tmp"),
                stageArchive = ::stageValidZip,
                destination = FileExportPublicationDestination(
                    file = realZipFile,
                    onBeforeCommitDurable = { receiptsBeforeSync = link.exportReceipts().size },
                    onAfterCommitDurable = { receiptsAfterSyncBeforeClose = link.exportReceipts().size },
                    onBeforeClose = { receiptsInsideClose = link.exportReceipts().size },
                ),
                receiptSinks = listOf(link),
            )
            assertTrue(realFileRes is ExportPublicationResult.Published)
            assertEquals("Zero receipts before commitDurable()", 0, receiptsBeforeSync)
            assertEquals("Zero receipts before target close()", 0, receiptsAfterSyncBeforeClose)
            assertEquals("Zero receipts inside close()", 0, receiptsInsideClose)
            assertEquals("Receipt must commit strictly after sync + close", 1, link.exportReceipts().size)
            assertTrue(realZipFile.isFile && realZipFile.length() > 0L)
            val reopenedEntries = unzipOrdered(realZipFile.readBytes())
            assertTrue(reopenedEntries.containsKey(AcquisitionExport.FILE_MANIFEST))
            assertTrue(reopenedEntries.containsKey(AcquisitionExport.FILE_LEDGER))

            // 10. Cancellation AFTER linearization point -> completed SAF artifact is NOT deleted!
            var deletedAfterLinearization = false
            var postResult: ExportPublicationResult<String>? = null
            val postJob = launch {
                postResult = ExportPublicationSeam.publish(
                    tempFile = File(tempFolder.root, "l06_post_lin.tmp"),
                    stageArchive = ::stageValidZip,
                    destination = destinationOf(
                        outProvider = { ByteArrayOutputStream() },
                        onDeletePartial = { deletedAfterLinearization = true },
                    ),
                    receiptSinks = listOf(link),
                    afterLinearizationHook = { cancel("late cancellation after SAF close") },
                )
            }
            postJob.join()
            assertFalse("Delivered SAF artifact must NEVER be deleted after linearization", deletedAfterLinearization)
            assertTrue(postResult is ExportPublicationResult.Published)
        }
    }

    // ============================================================================================
    // L07 — Successful export covers exact membership, never inferred prefix, raw stays unexported
    // ============================================================================================
    @Test
    fun l07_successfulExportCoversExactMembershipNeverInferredPrefix() = runBlocking {
        val rawDb = uniqueDb("l07_raw")
        val linkDb = uniqueDb("l07_link")
        val offloadDb = uniqueDb("l07_offload")
        val pressure = StoragePressureSnapshot(300L * 1024L * 1024L, 10_000L)

        SqliteRawOutbox(app, rawDb).use { raw ->
            SqliteLinkLedger(app, linkDb).use { link ->
                SqliteHistoryOffloadLedger(app, offloadDb, clockMs = { nowMs }).use { offload ->
                    // Seed raw batch (current AcquisitionExport includes NO raw frames!).
                    raw.enqueueRawBatch(rawMeta("raw-1", t1Ms / 1000L, byteSize = 100), framesA)

                    // Seed 2 closed links; link-mut will be mutated from rev A -> rev B while building.
                    link.upsert(linkRow("link-stable", t1Ms, historyRecords = 5))
                    val linkRevA = link.upsert(linkRow("link-mut", t2Ms, historyRecords = 5))

                    // Seed 201 closed offload attempts; default export exports newest 200 (omitting #1!).
                    val attemptIds = (1..201).map { i ->
                        offload.startAttempt(offloadAttempt(i, t1Ms + i * 1_000L, closed = true))
                    }
                    val omittedOldestId = attemptIds.first()
                    val rawDbFile = app.getDatabasePath(rawDb)
                    val linkDbFile = app.getDatabasePath(linkDb)
                    val offloadDbFile = app.getDatabasePath(offloadDb)

                    // Exercise the ACTUAL production export helper from GooseLocalBackupScreen.kt end-to-end!
                    val destZip = File(tempFolder.root, "l07_production_export.zip")
                    val pubRes = runProductionAcquisitionExport(
                        context = app,
                        rows = emptyRows(),
                        toS = nowSec,
                        destination = FileExportPublicationDestination(destZip),
                        linkLedger = link,
                        offloadLedger = offload,
                        hasCurrentLinkLedger = { true },
                        hasCurrentOffloadLedger = { true },
                        coverage = { SqliteStorageLifecycle.readAllSidecarCoverage(rawDbFile, linkDbFile, offloadDbFile) },
                        appVersion = "1.0.0-test",
                        exportedAtMs = nowMs,
                        exportId = "exp-l07",
                        afterSnapshotHook = {
                            // While staging, insert a backdated row AND mutate link-mut from rev A -> rev B!
                            link.upsert(linkRow("link-backdated", t1Ms - 5_000L))
                            link.upsert(linkRevA.copy(historyRecords = 99))
                        },
                    )
                    val published = pubRes as ExportPublicationResult.Published
                    assertFalse(published.descriptor.includesRawFrames)
                    assertTrue(published.descriptor.receiptsFor(PruningStore.RAW_OUTBOX).isEmpty())

                    // Verify actual serialized ZIP contains exact 200 offload attempts (omitting 201st) and pre-mutation links!
                    val zipEntries = unzipOrdered(destZip.readBytes())
                    val exportedOffloadJson = JSONObject(zipEntries.getValue(AcquisitionExport.FILE_OFFLOAD_LEDGER).toString(Charsets.UTF_8))
                    assertEquals(200, exportedOffloadJson.getInt("attempt_count"))
                    val exportedLinks = LinkLedgerExport.fromJson(zipEntries.getValue(AcquisitionExport.FILE_LEDGER).toString(Charsets.UTF_8))
                    assertEquals(setOf("link-stable", "link-mut"), exportedLinks.map { it.linkId }.toSet())
                    assertEquals(5, exportedLinks.first { it.linkId == "link-mut" }.historyRecords)

                    // 1. ALL raw batches stay unexported under AcquisitionExport!
                    assertTrue(raw.exportReceipts().isEmpty())
                    assertTrue(raw.pruneRawWithLifecycle(nowMs, 30L * daySec, 1_000_000L, pressure, "op-l07-raw") is LifecyclePruneResult.Blocked)
                    assertEquals(listOf("raw-1"), raw.allBatches().map { it.batchId })

                    // 2. Link: ONLY unchanged link-stable is prunable; backdated row and mutated rev B stay unexported!
                    val linkPrune = link.pruneWithLifecycle(nowMs, maxRecords = 0, maxAgeMs = 0L, pressure = pressure, operationId = "op-l07-link") as LifecyclePruneResult.Committed
                    assertEquals(1L, linkPrune.outcome.deletedCount)
                    assertEquals(setOf("link-backdated", "link-mut"), link.all().map { it.linkId }.toSet())

                    // 3. Offload: newest 200 are prunable; omitted 201st attempt stays unexported!
                    val offPrune = offload.pruneWithLifecycle(nowMs, maxAttempts = 0, maxAgeMs = 0L, pressure = pressure, operationId = "op-l07-off") as LifecyclePruneResult.Committed
                    assertEquals(200L, offPrune.outcome.deletedCount)
                    assertEquals(listOf(omittedOldestId), offload.recentAttempts(10).map { it.id })

                    // 4. Receipt recording is idempotent & survives reopen.
                    val countBefore = link.exportReceipts().size
                    link.recordExportReceipts(published.descriptor.receiptsFor(PruningStore.LINK_LEDGER))
                    assertEquals(countBefore, link.exportReceipts().size)
                }
            }
        }
        SqliteLinkLedger(app, linkDb).use { reopened ->
            assertTrue(reopened.exportReceipts().isNotEmpty())
        }

        // 5. Partial sidecar receipt failure retains delivered artifact and leaves failed sidecar unexported.
        SqliteLinkLedger(app, uniqueDb("l07_partial_link")).use { okLink ->
            val rec = okLink.upsert(linkRow("link-ok", t1Ms))
            val offloadAttemptSample = offloadAttempt(1, t1Ms, closed = true).copy(id = 7L)
            val desc = AcquisitionExport.buildSnapshotDescriptor(
                exportId = "exp-l07-partial",
                exportedAtMs = nowMs,
                exportedLinkRecords = listOf(rec),
                exportedOffloadAttempts = listOf(offloadAttemptSample),
            )
            val failingOffloadSink = object : ExportReceiptSink {
                override val supportedStores = setOf(PruningStore.HISTORY_OFFLOAD_ATTEMPT, PruningStore.HISTORY_OFFLOAD_CHUNK)
                override fun recordExportReceipts(receipts: List<ExportReceipt>): Int = throw IOException("sidecar io error")
            }
            var artifactDeleted = false
            val partial = ExportPublicationSeam.publish(
                tempFile = File(tempFolder.root, "l07_partial.tmp"),
                stageArchive = { out ->
                    AcquisitionExport.writeZip(out, emptyRows(), nowSec, ::cleanLinkJson, null, "1.0.0-test", coverage = { emptyList() }) to desc
                },
                destination = destinationOf(
                    outProvider = { ByteArrayOutputStream() },
                    onDeletePartial = { artifactDeleted = true },
                ),
                receiptSinks = listOf(okLink, failingOffloadSink),
            )
            assertFalse("Completed SAF artifact must be retained when local receipt commit fails", artifactDeleted)
            val incomplete = partial as ExportPublicationResult.PublishedWithIncompleteReceipts
            assertEquals(1, okLink.exportReceipts().size)
            assertTrue(PruningStore.HISTORY_OFFLOAD_ATTEMPT in incomplete.failedStores)
        }
    }

    // ============================================================================================
    // L08 — Redaction preflight rejects EVERY forbidden coverage channel BEFORE byte 0
    // ============================================================================================
    @Test
    fun l08_redactionPreflightRejectsEveryForbiddenCoverageChannel() = runBlocking {
        class CountingSink : OutputStream() {
            var bytes = 0L
            override fun write(b: Int) { bytes++ }
            override fun write(b: ByteArray, off: Int, len: Int) { bytes += len }
        }

        val forbiddenPayloads: List<Triple<String, String?, String>> = listOf(
            Triple("colon_mac", "AA:BB:CC:DD:EE:FF", """[{"store":"raw_outbox","dropped_from":1000,"dropped_to":2000,"count":1,"reason":"AA:BB:CC:DD:EE:FF","pruned_at_ms":3000,"exported_through_ms":null}]"""),
            Triple("hyphen_mac", "11-22-33-44-55-66", """[{"store":"raw_outbox","dropped_from":1000,"dropped_to":2000,"count":1,"reason":"11-22-33-44-55-66","pruned_at_ms":3000,"exported_through_ms":null}]"""),
            Triple("whoop_serial", "WHOOP 5AM987654", """[{"store":"WHOOP 5AM987654","dropped_from":1000,"dropped_to":2000,"count":1,"reason":"retention_age","pruned_at_ms":3000,"exported_through_ms":2000}]"""),
            Triple("bare_serial", "5AM1234567", """[{"store":"raw_outbox","dropped_from":1000,"dropped_to":2000,"count":1,"reason":"5AM1234567","pruned_at_ms":3000,"exported_through_ms":null}]"""),
            Triple("unicode_escaped_mac", "AA:BB:CC:DD:EE:FF", """[{"store":"raw_outbox","dropped_from":1000,"dropped_to":2000,"count":1,"reason":"\u0041A:BB:CC:DD:EE:FF","pruned_at_ms":3000,"exported_through_ms":null}]"""),
            Triple("device_name_marker", "Owner-Custom-Strap-Name", """[{"store":"raw_outbox","dropped_from":1000,"dropped_to":2000,"count":1,"reason":"Owner-Custom-Strap-Name","pruned_at_ms":3000,"exported_through_ms":null}]"""),
            Triple("raw_frame_hex", "aa1800ff28020f010203", """[{"store":"raw_outbox","dropped_from":1000,"dropped_to":2000,"count":1,"reason":"aa1800ff28020f010203","pruned_at_ms":3000,"exported_through_ms":null}]"""),
            Triple("device_key", "dev_0123456789abcdef", """[{"store":"dev_0123456789abcdef","dropped_from":1000,"dropped_to":2000,"count":1,"reason":"retention_age","pruned_at_ms":3000,"exported_through_ms":2000}]"""),
            Triple("masked_mac", "AA:XX:XX:XX:XX:FF", """[{"store":"raw_outbox","dropped_from":1000,"dropped_to":2000,"count":1,"reason":"AA:XX:XX:XX:XX:FF","pruned_at_ms":3000,"exported_through_ms":null}]"""),
            Triple("extra_id", "extra-id-999", """[{"id":1,"store":"raw_outbox","dropped_from":1000,"dropped_to":2000,"count":1,"reason":"retention_age","pruned_at_ms":3000,"exported_through_ms":2000}]"""),
            Triple("operation_id", "op-secret", """[{"operation_id":"op-secret","store":"raw_outbox","dropped_from":1000,"dropped_to":2000,"count":1,"reason":"retention_age","pruned_at_ms":3000,"exported_through_ms":2000}]"""),
            Triple("duplicate_key", null, """[{"store":"raw_outbox","store":"raw_outbox","dropped_from":1000,"dropped_to":2000,"count":1,"reason":"retention_age","pruned_at_ms":3000,"exported_through_ms":2000}]"""),
            Triple("non_integer", "1000.5", """[{"store":"raw_outbox","dropped_from":1000.5,"dropped_to":2000,"count":1,"reason":"retention_age","pruned_at_ms":3000,"exported_through_ms":2000}]"""),
            Triple("bad_nullability", null, """[{"store":"raw_outbox","dropped_from":1000,"dropped_to":2000,"count":1,"reason":"retention_age","pruned_at_ms":3000,"exported_through_ms":null}]"""),
        )

        for ((label, secretToken, badJson) in forbiddenPayloads) {
            val sink = CountingSink()
            try {
                AcquisitionExport.writeZip(
                    out = sink,
                    rows = emptyRows(),
                    toS = nowSec,
                    linkLedgerJson = ::cleanLinkJson,
                    offloadLedgerJson = ::cleanOffloadJson,
                    appVersion = "1.0.0-test",
                    coverage = { emptyList() },
                    rawCoverageJson = { badJson },
                )
                fail("Expected preflight abort for $label")
            } catch (e: Exception) {
                assertEquals("Must abort BEFORE byte 0 for $label", 0L, sink.bytes)
                if (secretToken != null) {
                    assertFalse("Error message must NOT reflect offending value '$secretToken': ${e.message}", e.message.orEmpty().contains(secretToken))
                }
                assertTrue(LinkLedgerRedactor.findPiiLeaks(e.message.orEmpty()).isEmpty())
            }
        }

        // Unsafe exception text thrown by coverage provider must NOT leak into error message and must write 0 bytes!
        val unsafeMarker = "Owner-Custom-Strap-Name-AA:BB:CC:DD:EE:FF"
        val sink = CountingSink()
        try {
            AcquisitionExport.writeZip(
                out = sink,
                rows = emptyRows(),
                toS = nowSec,
                linkLedgerJson = ::cleanLinkJson,
                offloadLedgerJson = ::cleanOffloadJson,
                appVersion = "1.0.0-test",
                coverage = { throw RuntimeException("DB failed on $unsafeMarker") },
            )
            fail("Expected abort on throwing coverage provider")
        } catch (e: Exception) {
            assertEquals(0L, sink.bytes)
            assertFalse(e.message.orEmpty().contains(unsafeMarker))
            assertTrue(LinkLedgerRedactor.findPiiLeaks(e.message.orEmpty()).isEmpty())
        }
    }

    // ============================================================================================
    // L09 — Manifest schema v2, actual durable history, duplicate shapes, honesty count & fail-closed
    // ============================================================================================
    @Test
    fun l09_manifestSchemaV2ActualDurableHistoryAndHonestyCount() = runBlocking {
        val rawDbName = uniqueDb("l09_raw")
        val linkDbName = uniqueDb("l09_link")
        val offloadDbName = uniqueDb("l09_offload")
        val rawDbFile = app.getDatabasePath(rawDbName)
        val linkDbFile = app.getDatabasePath(linkDbName)
        val offloadDbFile = app.getDatabasePath(offloadDbName)

        // 1. Empty history -> coverage: [], unexported_pruned_count: 0, schema_version: 2.
        val emptyZip = ByteArrayOutputStream()
        AcquisitionExport.writeZip(
            out = emptyZip,
            rows = emptyRows(),
            toS = nowSec,
            linkLedgerJson = ::cleanLinkJson,
            offloadLedgerJson = ::cleanOffloadJson,
            appVersion = "1.0.0-test",
            coverage = { SqliteStorageLifecycle.readAllSidecarCoverage(rawDbFile, linkDbFile, offloadDbFile) },
        )
        val emptyEntries = unzipOrdered(emptyZip.toByteArray())
        val emptyManifest = JSONObject(emptyEntries.getValue(AcquisitionExport.FILE_MANIFEST).toString(Charsets.UTF_8))
        assertEquals(2, emptyManifest.getInt("schema_version"))
        assertEquals(0, emptyManifest.getJSONArray("coverage").length())
        assertEquals(0L, emptyManifest.getLong("unexported_pruned_count"))

        // 2. Populate actual committed coverage across all 3 sidecars:
        //    - Exported normal link loss (count 3, outside 24h CSV window)
        //    - Unexported emergency raw loss (count 2, exported_through_ms = null)
        //    - Two distinct records with identical 7-field exported shape (count 1 each, exported)
        //    - Unexported chunk_detail_fold (5 records of count 1 = 5)
        SqliteRawOutbox(app, rawDbName).use { raw ->
            val p1 = listOf(ByteArray(120) { i -> ((i * 19 + 1) and 0xFF).toByte() })
            val p2 = listOf(ByteArray(120) { i -> ((i * 29 + 2) and 0xFF).toByte() })
            val p3 = listOf(ByteArray(120) { i -> ((i * 41 + 3) and 0xFF).toByte() })
            raw.enqueueRawBatch(rawMeta("e1", t1Ms / 1000L, byteSize = 120), p1)
            raw.enqueueRawBatch(rawMeta("e2", t2Ms / 1000L, byteSize = 120), p2)
            raw.enqueueRawBatch(rawMeta("keep", t4Ms / 1000L, byteSize = 120), p3)
            val oneCompressed = raw.storageAllocation().liveCompressedPayloadBytes / 3L
            val hard = StoragePressureSnapshot(
                freeDiskBytes = StorageLifecycleConstants.DISK_FLOOR_BYTES + 100_000_000L,
                rawAllocatedBytes = StorageLifecycleConstants.HARD_RAW_CAP_BYTES + oneCompressed + 20L,
            )
            val res = raw.pruneRawWithLifecycle(nowMs, 30L * daySec, StorageLifecycleConstants.HARD_RAW_CAP_BYTES, hard, "op-l09-raw-emerg")
            assertEquals(2L, (res as LifecyclePruneResult.Committed).outcome.deletedCount)
        }
        SqliteLinkLedger(app, linkDbName).use { link ->
            val l1 = link.upsert(linkRow("l1", t1Ms))
            val l2 = link.upsert(linkRow("l2", t1Ms))
            val l3 = link.upsert(linkRow("l3", t1Ms))
            link.recordExportReceipts(listOf(l1, l2, l3).map { it.toExportReceipt(nowMs - dayMs, "exp-l09") })
            val p = StoragePressureSnapshot(300L * 1024L * 1024L, 0L)
            link.pruneWithLifecycle(nowMs, maxRecords = 2, maxAgeMs = 90L * dayMs, pressure = p, operationId = "op-l09-link-1")
            // Two distinct records sharing identical 7-field shape (different operation_id):
            val d1 = link.upsert(linkRow("dup-a", t2Ms))
            link.recordExportReceipts(listOf(d1.toExportReceipt(t2Ms, "exp-l09-d1")))
            link.pruneWithLifecycle(nowMs, maxRecords = 10, maxAgeMs = 90L * dayMs, pressure = p, operationId = "op-l09-dup-1")
            val d2 = link.upsert(linkRow("dup-b", t2Ms))
            link.recordExportReceipts(listOf(d2.toExportReceipt(t2Ms, "exp-l09-d2")))
            link.pruneWithLifecycle(nowMs, maxRecords = 10, maxAgeMs = 90L * dayMs, pressure = p, operationId = "op-l09-dup-2")
        }
        SqliteHistoryOffloadLedger(app, offloadDbName, clockMs = { nowMs }).use { offload ->
            val id = offload.startAttempt(offloadAttempt(1, t3Ms, closed = false))
            for (i in 1..(HistoryOffloadLedger.MAX_CHUNK_ROWS_PER_ATTEMPT + 5)) {
                assertTrue(offload.appendChunk(chunkRow(id, i, trim = i.toLong(), frames = 1)))
            }
        }

        val snapshotCoverage = SqliteStorageLifecycle.readAllSidecarCoverage(rawDbFile, linkDbFile, offloadDbFile)
        // 1 raw emergency (count=2) + 1 link (count=3) + 2 distinct identical-shape link (count=1 each) + 5 chunk folds (count=1 each) = 9 records!
        assertEquals(9, snapshotCoverage.size)

        val out1 = ByteArrayOutputStream()
        val res1 = AcquisitionExport.writeZip(out1, emptyRows(), nowSec, ::cleanLinkJson, ::cleanOffloadJson, "1.0.0-test", coverage = { snapshotCoverage })
        val out2 = ByteArrayOutputStream()
        val res2 = AcquisitionExport.writeZip(out2, emptyRows(), nowSec, ::cleanLinkJson, ::cleanOffloadJson, "1.0.0-test", coverage = { snapshotCoverage })
        assertArrayEquals("Repeated exports over same snapshot must be byte-identical", out1.toByteArray(), out2.toByteArray())
        assertEquals(res1, res2)
        assertEquals(7L, res1.unexportedPrunedCount) // 2 raw emergency + 5 chunk folds = 7!

        val entries = unzipOrdered(out1.toByteArray())
        val manifestText = entries.getValue(AcquisitionExport.FILE_MANIFEST).toString(Charsets.UTF_8)
        val manifest = JSONObject(manifestText)
        assertEquals(2, manifest.getInt("schema_version"))
        assertEquals(7L, manifest.getLong("unexported_pruned_count"))
        val covArr = manifest.getJSONArray("coverage")
        assertEquals(9, covArr.length())
        for (i in 0 until covArr.length()) {
            val obj = covArr.getJSONObject(i)
            assertEquals(PruningCoverageRecord.ALLOWED_JSON_KEYS, obj.keys().asSequence().toSet())
            assertFalse(obj.has("id"))
            assertFalse(obj.has("operation_id"))
            assertFalse(obj.has("part"))
        }
        // Two distinct identical-shape link records both preserved (not collapsed)!
        val matchingDupShapes = (0 until covArr.length())
            .map { covArr.getJSONObject(it) }
            .count { it.getString("store") == "link_ledger" && it.getLong("dropped_from") == t2Ms && it.getLong("count") == 1L }
        assertEquals(2, matchingDupShapes)

        // Later successful export NEVER resets unexported_pruned_count!
        SqliteRawOutbox(app, rawDbName).use { raw ->
            val kept = raw.allBatches().single()
            raw.recordExportReceipts(listOf(kept.toExportReceipt(nowMs + 10_000L, "exp-later")))
        }
        val laterOut = ByteArrayOutputStream()
        val laterRes = AcquisitionExport.writeZip(
            laterOut, emptyRows(), nowSec + 10L, ::cleanLinkJson, ::cleanOffloadJson, "1.0.0-test",
            coverage = { SqliteStorageLifecycle.readAllSidecarCoverage(rawDbFile, linkDbFile, offloadDbFile) },
        )
        assertEquals(7L, laterRes.unexportedPrunedCount)

        // Existing schema.json stays its 7-column CSV contract.
        val schemaObj = JSONObject(entries.getValue(AcquisitionExport.FILE_SCHEMA).toString(Charsets.UTF_8))
        assertEquals(7, schemaObj.getJSONArray("columns").length())

        // Corrupt existing coverage DB file must ABORT (never silently return [] or null!).
        val corruptDb = File(tempFolder.root, "corrupt_raw.db").apply { writeText("not a sqlite db") }
        try {
            AcquisitionExport.writeZip(
                ByteArrayOutputStream(), emptyRows(), nowSec, ::cleanLinkJson, null, "1.0.0-test",
                coverage = { SqliteStorageLifecycle.readCoverageFromDatabaseFile(corruptDb, setOf(PruningStore.RAW_OUTBOX)) },
            )
            fail("Corrupt existing coverage store must abort export")
        } catch (_: StorageLifecycleException) {
            // expected
        }

        // Caller-level test: populated sidecar coverage flows through REAL production export helper into ZIP manifest!
        val prodDestZip = File(tempFolder.root, "l09_prod_coverage.zip")
        val prodRes = runProductionAcquisitionExport(
            context = app,
            rows = emptyRows(),
            toS = nowSec,
            destination = FileExportPublicationDestination(prodDestZip),
            linkLedger = InMemoryLinkLedger(),
            offloadLedger = InMemoryHistoryOffloadLedger(),
            hasCurrentLinkLedger = { false },
            hasCurrentOffloadLedger = { false },
            coverage = { SqliteStorageLifecycle.readAllSidecarCoverage(rawDbFile, linkDbFile, offloadDbFile) },
            appVersion = "1.0.0-test",
            exportedAtMs = nowMs,
            exportId = "exp-l09-prod",
        ) as ExportPublicationResult.Published
        assertEquals(9, prodRes.artifactResult.coverageCount)
        assertEquals(7L, prodRes.artifactResult.unexportedPrunedCount)
        val prodManifest = JSONObject(
            unzipOrdered(prodDestZip.readBytes()).getValue(AcquisitionExport.FILE_MANIFEST).toString(Charsets.UTF_8),
        )
        assertEquals(9, prodManifest.getJSONArray("coverage").length())
        assertEquals(7L, prodManifest.getLong("unexported_pruned_count"))

        // Production helper also fails closed BEFORE opening/writing destination when a coverage store is unreadable!
        val corruptDestZip = File(tempFolder.root, "l09_corrupt_dest.zip")
        val corruptRes = runProductionAcquisitionExport(
            context = app,
            rows = emptyRows(),
            toS = nowSec,
            destination = FileExportPublicationDestination(corruptDestZip),
            linkLedger = InMemoryLinkLedger(),
            offloadLedger = InMemoryHistoryOffloadLedger(),
            hasCurrentLinkLedger = { false },
            hasCurrentOffloadLedger = { false },
            coverage = { SqliteStorageLifecycle.readCoverageFromDatabaseFile(corruptDb, setOf(PruningStore.RAW_OUTBOX)) },
            appVersion = "1.0.0-test",
            exportedAtMs = nowMs,
            exportId = "exp-l09-corrupt",
        ) as ExportPublicationResult.Failed
        assertEquals("coverage_store_unreadable", corruptRes.category)
        assertFalse("Destination must not be created when coverage preflight aborts", corruptDestZip.exists())
    }

    // ============================================================================================
    // L10 — Omission / replacement / restore honesty & SQLite vs InMemory parity
    // ============================================================================================
    @Test
    fun l10_omissionReplacementRestoreHonestyAndModelParity() = runBlocking {
        // 1. RawOutboxChunkArchive: identical retry idempotent; conflicting immutable payload rejected without overwriting!
        SqliteRawOutbox(app, uniqueDb("l10_raw")).use { raw ->
            val sink = RawOutboxChunkArchive(raw)
            val baseMeta = rawMeta("hist-dev-100", nowSec, byteSize = framesA.sumOf { it.size })
            val first = sink.archive(baseMeta, framesA)
            assertTrue(first is RawArchiveResult.Durable)
            val retry = sink.archive(baseMeta, framesA)
            assertEquals(first, retry)
            // Construct two distinct frame lists sharing the same resolved batchId via direct enqueue conflict test:
            val existingId = (first as RawArchiveResult.Durable).receipt.batchId
            raw.enqueueRawBatch(baseMeta.copy(batchId = existingId, deviceId = "other-dev", byteSize = 999), framesB)
            // Original evidence stays untouched!
            assertArrayEquals(framesA[0], raw.rawFrames(existingId)[0])
            assertEquals("dev_synthetic", raw.batchMeta(existingId)!!.deviceId)
        }

        // 2. HistoryOffloadLedger (SQLite & InMemory parity): identical chunk retry idempotent; conflicting chunk rejected;
        //    5 chunks past 4,096 fold with 5 chunk_detail_fold coverage records; active open attempt never pruned!
        val offloadStores: List<HistoryOffloadLedger> = listOf(
            SqliteHistoryOffloadLedger(app, uniqueDb("l10_off"), clockMs = { nowMs }),
            InMemoryHistoryOffloadLedger(clockMs = { nowMs }),
        )
        for (store in offloadStores) {
            try {
                val openId = store.startAttempt(offloadAttempt(1, t1Ms, closed = false))
                val c1 = chunkRow(openId, 1, trim = 10, frames = 2)
                assertTrue(store.appendChunk(c1))
                // Identical retry -> idempotent true, totals unchanged.
                assertTrue(store.appendChunk(c1))
                assertEquals(1, store.attemptWithChunks(openId)!!.chunks)
                assertEquals(2, store.attemptWithChunks(openId)!!.frames)
                // Conflicting immutable payload for same (attemptId, idx) -> rejected false, original preserved!
                assertFalse(store.appendChunk(c1.copy(frames = 99, rawSha256 = "b".repeat(64))))
                assertEquals(2, store.attemptWithChunks(openId)!!.chunkRows.single().frames)
                assertEquals("a".repeat(64), store.attemptWithChunks(openId)!!.chunkRows.single().rawSha256)

                // Active open attempt is protected even when old & over count cap (SQLite == InMemory parity!).
                val pressure = StoragePressureSnapshot(300L * 1024L * 1024L, 0L)
                val pruneOpen = store.pruneWithLifecycle(nowMs, maxAttempts = 0, maxAgeMs = 0L, pressure = pressure, operationId = "op-open")
                assertEquals(0L, (pruneOpen as LifecyclePruneResult.Committed).outcome.deletedCount)
                assertNotNull(store.attemptWithChunks(openId))
            } finally {
                if (store is AutoCloseable) store.close()
            }
        }

        // 3. LinkLedger: active open link protected in BOTH SQLite & InMemory; mutable upsert invalidates receipt without inventing coverage.
        val linkStores = listOf(SqliteLinkLedger(app, uniqueDb("l10_link")), InMemoryLinkLedger())
        for (store in linkStores) {
            try {
                store.upsert(linkRow("open-old", t1Ms, endedAtMs = null))
                val closed = store.upsert(linkRow("closed-1", t2Ms, historyRecords = 10))
                store.recordExportReceipts(listOf(closed.toExportReceipt(nowMs, "exp-l10")))
                // Mutate closed row -> invalidates receipt WITHOUT creating any pruning coverage record!
                store.upsert(closed.copy(historyRecords = 42))
                assertTrue(store.pruningCoverage().isEmpty())
                val pressure = StoragePressureSnapshot(300L * 1024L * 1024L, 0L)
                val blocked = store.pruneWithLifecycle(nowMs, maxRecords = 0, maxAgeMs = 0L, pressure = pressure, operationId = "op-l10-mut")
                assertTrue(blocked is LifecyclePruneResult.Blocked)
                assertEquals(setOf("open-old", "closed-1"), store.all().map { it.linkId }.toSet())
            } finally {
                if (store is AutoCloseable) store.close()
            }
        }

        // 4. Older link restore image against receiver with later coverage & unexported row -> refuses without erasing coverage!
        val backupFile = File(tempFolder.root, "l10_older_backup.db")
        SqliteLinkLedger(app, uniqueDb("l10_sender")).use { sender ->
            sender.upsert(linkRow("backup-old", t1Ms))
            sender.snapshotTo(backupFile)
        }
        SqliteLinkLedger(app, uniqueDb("l10_receiver")).use { receiver ->
            val oldExp = receiver.upsert(linkRow("exp-pruned", t1Ms))
            receiver.recordExportReceipts(listOf(oldExp.toExportReceipt(t1Ms, "exp-rec")))
            receiver.pruneWithLifecycle(nowMs, 10, 90L * dayMs, StoragePressureSnapshot(300L * 1024L * 1024L, 0L), "op-rec-cov")
            assertEquals(1, receiver.pruningCoverage().size)

            val newerUnexported = receiver.upsert(linkRow("newer-local", t4Ms))
            // Refuses silent overwrite of unexported newer row AND preserves receiver's pruning_coverage!
            val refused = receiver.restoreFrom(backupFile, nowMs = nowMs)
            assertTrue(refused is LinkRestoreResult.RefusedUnexportedLocalData)
            assertEquals(listOf("newer-local"), receiver.all().map { it.linkId })
            assertEquals(1, receiver.pruningCoverage().size)

            // Once exported, in-place transactional restore succeeds, preserves prior coverage, AND appends restore_replace_exported!
            receiver.recordExportReceipts(listOf(newerUnexported.toExportReceipt(nowMs, "exp-newer")))
            val imported = receiver.restoreFrom(backupFile, nowMs = nowMs, operationId = "op-rec-restore")
            assertTrue(imported is LinkRestoreResult.Imported)
            assertEquals(listOf("backup-old"), receiver.all().map { it.linkId })
            assertEquals(2, receiver.pruningCoverage().size)
            assertTrue(receiver.pruningCoverage().any { it.reason == PruningReason.RESTORE_REPLACE_EXPORTED })
        }

        // 5. Idempotent coverage event replay across repeated restores of the SAME backup (P2 #5):
        //    Sender has 2 distinct coverage events with identical 7-field projections; restoring the same
        //    backup multiple times keeps both distinct events without duplicating historical loss counts!
        val covBackupFile = File(tempFolder.root, "l10_cov_replay_backup.db")
        val ampleP = StoragePressureSnapshot(300L * 1024L * 1024L, 0L)
        SqliteLinkLedger(app, uniqueDb("l10_cov_sender")).use { sender ->
            val d1 = sender.upsert(linkRow("dup-shape-1", t2Ms))
            sender.recordExportReceipts(listOf(d1.toExportReceipt(t2Ms, "exp-dup-1")))
            sender.pruneWithLifecycle(nowMs, maxRecords = 10, maxAgeMs = 90L * dayMs, pressure = ampleP, operationId = "op-sender-dup-1")
            val d2 = sender.upsert(linkRow("dup-shape-2", t2Ms))
            sender.recordExportReceipts(listOf(d2.toExportReceipt(t2Ms, "exp-dup-2")))
            sender.pruneWithLifecycle(nowMs, maxRecords = 10, maxAgeMs = 90L * dayMs, pressure = ampleP, operationId = "op-sender-dup-2")
            sender.upsert(linkRow("sender-survivor", t4Ms))
            assertEquals(2, sender.pruningCoverage().size)
            sender.snapshotTo(covBackupFile)
        }
        val replayReceiverDb = uniqueDb("l10_cov_receiver")
        SqliteLinkLedger(app, replayReceiverDb).use { receiver ->
            val r1 = receiver.restoreFrom(covBackupFile, nowMs = nowMs, operationId = "op-replay-1")
            assertTrue(r1 is LinkRestoreResult.Imported)
            assertEquals("Both distinct identical-shape events must be imported", 2, receiver.pruningCoverage().size)
            assertEquals(2L, receiver.pruningCoverage().sumOf { it.count })

            // Re-restore the EXACT SAME backup twice with fresh operationIds -> ZERO duplicated coverage!
            val r2 = receiver.restoreFrom(covBackupFile, nowMs = nowMs + 1_000L, operationId = "op-replay-2")
            assertTrue(r2 is LinkRestoreResult.Imported)
            val r3 = receiver.restoreFrom(covBackupFile, nowMs = nowMs + 2_000L, operationId = "op-replay-3")
            assertTrue(r3 is LinkRestoreResult.Imported)
            assertEquals("Repeated restore must NOT duplicate historical coverage counts", 2, receiver.pruningCoverage().size)
            assertEquals(2L, receiver.pruningCoverage().sumOf { it.count })

            // Verify 7-field public manifest remains untouched (no internal origin_event_id leaked!).
            val outZip = ByteArrayOutputStream()
            AcquisitionExport.writeZip(
                out = outZip,
                rows = emptyRows(),
                toS = nowSec,
                linkLedgerJson = { receiver.exportRedactedJson() },
                offloadLedgerJson = null,
                appVersion = "1.0.0-test",
                coverage = { receiver.pruningCoverage() },
            )
            val manifest = JSONObject(unzipOrdered(outZip.toByteArray()).getValue(AcquisitionExport.FILE_MANIFEST).toString(Charsets.UTF_8))
            val covArr = manifest.getJSONArray("coverage")
            assertEquals(2, covArr.length())
            for (i in 0 until covArr.length()) {
                assertEquals(PruningCoverageRecord.ALLOWED_JSON_KEYS, covArr.getJSONObject(i).keys().asSequence().toSet())
                assertFalse(covArr.getJSONObject(i).has("origin_event_id"))
            }
        }
    }

    // ============================================================================================
    // L11 — Zero BLE / ACK-23 regression + hasCurrentAcquisitionLedger version pin
    // ============================================================================================
    @Test
    fun l11_zeroBleAndAck23Regression() = runBlocking {
        class RecordingOps(private val family: DeviceFamily) : GattOps {
            val writes = mutableListOf<ByteArray>()
            val ack23Count: Int
                get() = writes.count { value ->
                    val idx = if (family == DeviceFamily.WHOOP5) 10 else 6
                    value.size > idx && (value[idx].toInt() and 0xFF) == CommandNumber.HISTORICAL_DATA_RESULT.rawValue
                }
            override fun writeCharacteristicCompat(ch: BluetoothGattCharacteristic, value: ByteArray, writeType: Int): Boolean {
                writes += value.copyOf(); return true
            }
            override fun writeDescriptorCompat(descriptor: BluetoothGattDescriptor, value: ByteArray) = true
            override fun readCharacteristicCompat(ch: BluetoothGattCharacteristic) = true
            override fun setCharacteristicNotificationCompat(ch: BluetoothGattCharacteristic, enable: Boolean) = true
            override fun requestMtuCompat(mtu: Int) = true
            override fun readRemoteRssiCompat() = true
            override fun discoverServicesCompat() = true
            override fun requestConnectionPriorityCompat(priority: Int) = true
            override fun setPreferredPhyCompat(txPhy: Int, rxPhy: Int, phyOptions: Int) {}
        }

        fun setField(c: WhoopBleClient, name: String, value: Any?) {
            com.noop.ble.BleTestAccess.setField(c, name, value)
        }
        fun getField(c: WhoopBleClient, name: String): Any? =
            com.noop.ble.BleTestAccess.getField<Any?>(c, name)
        fun completeWrites(c: WhoopBleClient) {
            val queue = getField(c, "writeQueue") as java.util.Queue<*>
            var guard = 0
            while ((queue.isNotEmpty() || getField(c, "pendingRetry") != null) && guard++ < 1000) {
                setField(c, "writeInFlight", false)
                com.noop.ble.BleTestAccess.invokeMethod(c, "drainWriteQueue", emptyArray())
            }
            setField(c, "writeInFlight", false)
        }
        fun putU32(f: ByteArray, off: Int, v: Long) {
            for (k in 0..3) f[off + k] = ((v shr (8 * k)) and 0xFF).toByte()
        }
        fun whoop4Frame(inner: ByteArray): ByteArray {
            val len = inner.size + 4
            val out = ByteArray(inner.size + 8)
            out[0] = 0xAA.toByte()
            out[1] = (len and 0xFF).toByte()
            out[2] = ((len shr 8) and 0xFF).toByte()
            out[3] = Crc.crc8(byteArrayOf(out[1], out[2])).toByte()
            inner.copyInto(out, 4)
            putU32(out, len, Crc.crc32(inner))
            return out
        }
        fun whoop5Frame(size: Int, fill: (ByteArray) -> Unit): ByteArray {
            val f = ByteArray(size)
            fill(f)
            f[0] = 0xAA.toByte()
            f[1] = 0x01
            val decl = size - 8
            f[2] = (decl and 0xFF).toByte()
            f[3] = ((decl shr 8) and 0xFF).toByte()
            val h = Crc.crc16Modbus(f, 0, 6)
            f[6] = (h and 0xFF).toByte()
            f[7] = ((h shr 8) and 0xFF).toByte()
            putU32(f, size - 4, Crc.crc32(f, 8, size - 4))
            return f
        }
        fun syntheticChunk(family: DeviceFamily, trim: Long): List<ByteArray> {
            val unix = 1_700_000_000L + trim
            return if (family == DeviceFamily.WHOOP5) {
                listOf(
                    whoop5Frame(33) { it[8] = 56; it[10] = MetadataType.HISTORY_START.rawValue.toByte() },
                    whoop5Frame(40) { it[8] = 47; it[9] = 1; it[11] = (trim and 0xFF).toByte() },
                    whoop5Frame(33) {
                        it[8] = 56; it[10] = MetadataType.HISTORY_END.rawValue.toByte()
                        putU32(it, 11, unix); putU32(it, 21, trim)
                    },
                )
            } else {
                listOf(
                    whoop4Frame(ByteArray(3 + 14).also { it[0] = 49; it[2] = MetadataType.HISTORY_START.rawValue.toByte() }),
                    whoop4Frame(ByteArray(3 + 20).also { it[0] = 47; it[1] = 1; it[3] = (trim and 0xFF).toByte() }),
                    whoop4Frame(ByteArray(3 + 18).also {
                        it[0] = 49; it[2] = MetadataType.HISTORY_END.rawValue.toByte()
                        putU32(it, 3, unix); putU32(it, 13, trim)
                    }),
                )
            }
        }
        fun emptyHistoryEnd(family: DeviceFamily, trim: Long): ByteArray {
            val unix = 1_700_000_000L + trim
            return if (family == DeviceFamily.WHOOP5) {
                whoop5Frame(33) {
                    it[8] = 56; it[10] = MetadataType.HISTORY_END.rawValue.toByte()
                    putU32(it, 11, unix); putU32(it, 21, trim)
                }
            } else {
                whoop4Frame(ByteArray(3 + 18).also {
                    it[0] = 49; it[2] = MetadataType.HISTORY_END.rawValue.toByte()
                    putU32(it, 3, unix); putU32(it, 13, trim)
                })
            }
        }

        // Verify default ACK gate is OFF, and maintenance/export/guard generate ZERO BLE writes & never flip ACK pref!
        NoopPrefs.setHistoryAckEnabled(app, false)
        assertFalse(NoopPrefs.historyAckEnabled(app))

        for (family in listOf(DeviceFamily.WHOOP4, DeviceFamily.WHOOP5)) {
            val ops = RecordingOps(family)
            val offloadDbName = uniqueDb("l11_off_${family.name}")
            SqliteRawOutbox(app, uniqueDb("l11_raw_${family.name}")).use { raw ->
                SqliteLinkLedger(app, uniqueDb("l11_link_${family.name}")).use { link ->
                    SqliteHistoryOffloadLedger(app, offloadDbName).use { offload ->
                        val client = WhoopBleClient(app, bleLooper = Looper.getMainLooper())
                        setField(client, "gatt", Shadow.newInstanceOf(BluetoothGatt::class.java))
                        setField(client, "gattOps", ops)
                        setField(client, "cmdCharacteristic", BluetoothGattCharacteristic(UUID.randomUUID(), 0, 0))
                        setField(client, "connectedFamily", family)
                        client.coreBankedForAck = { true }
                        client.rawOutbox = raw
                        client.historyOffloadLedger = offload

                        // Run guard, maintenance, and export while recording BLE transport -> ZERO BLE writes!
                        GooseMaintenanceEngine.evaluateArchivalGuard(nowMs, raw, link, offload, 300L * 1024L * 1024L)
                        GooseMaintenanceEngine.runWithLifecycle(
                            nowMs, raw, link, InMemoryBiohackStore(),
                            tempFolder.newFolder("l11_c_${family.name}"),
                            tempFolder.newFolder("l11_f_${family.name}"),
                            historyOffloadLedger = offload,
                            freeDiskBytesProvider = { 300L * 1024L * 1024L },
                        )
                        AcquisitionExport.writeZip(ByteArrayOutputStream(), emptyRows(), nowSec, ::cleanLinkJson, ::cleanOffloadJson, "1.0.0-test", coverage = { emptyList() })
                        assertEquals("Maintenance/export/guard must produce 0 BLE writes", 0, ops.writes.size)
                        assertFalse("ACK 23 preference must stay OFF", NoopPrefs.historyAckEnabled(app))

                        // Exhausted raw outbox with ACK ON must withhold ACK 23 even on subsequent empty HISTORY_END!
                        NoopPrefs.setHistoryAckEnabled(app, true)
                        try {
                            raw.storageExhaustedAdmissionBlock = true
                            val backfiller = getField(client, "backfiller") as Backfiller
                            val genCounter = getField(client, "offloadGeneration") as java.util.concurrent.atomic.AtomicInteger
                            val gen1 = genCounter.incrementAndGet()
                            val attempt = offload.startAttempt(offloadAttempt(1, nowMs, closed = false))
                            setField(client, "backfilling", true)
                            setField(client, "activeOffloadAttemptId", attempt)
                            setField(client, "activeOffloadMode", OffloadMode.ACK)
                            setField(client, "offloadAckRevision", NoopPrefs.historyAckRevision())
                            backfiller.begin(family, attemptId = attempt, generation = gen1)
                            // Feed a raw chunk then HISTORY_END -> storage exhaustion fails raw archive -> 0 ACKs!
                            for (f in syntheticChunk(family, 100L)) backfiller.ingest(f)
                            completeWrites(client)
                            // Subsequent empty HISTORY_END must STILL withhold ACK!
                            backfiller.ingest(emptyHistoryEnd(family, 101L))
                            completeWrites(client)
                            assertEquals("Storage exhaustion must withhold ALL opcode-23 ACKs ($family)", 0, ops.ack23Count)

                            // Production recovery refuses while disk is still below floor!
                            assertFalse(
                                "Recovery must fail closed while disk is below floor",
                                raw.tryRecoverFromStorageExhaustion(freeDiskBytes = StorageLifecycleConstants.DISK_FLOOR_BYTES - 1L),
                            )
                            assertTrue(raw.isStorageExhausted)

                            // Production recovery refuses if durable SQLite write probe throws SQLiteFullException!
                            raw.recoveryProbeFaultHook = { throw SQLiteFullException("probe disk full") }
                            assertFalse(
                                "Recovery must stay latched fail-closed when durable probe fails",
                                raw.tryRecoverFromStorageExhaustion(freeDiskBytes = StorageLifecycleConstants.DISK_FLOOR_BYTES),
                            )
                            assertTrue(raw.isStorageExhausted)
                            raw.recoveryProbeFaultHook = null

                            // Real production recovery transition succeeds once disk floor is healthy & durable probe commits!
                            assertTrue(
                                "Verified recovery transition must succeed when floor is healthy & probe commits",
                                raw.tryRecoverFromStorageExhaustion(freeDiskBytes = StorageLifecycleConstants.DISK_FLOOR_BYTES),
                            )
                            assertFalse(raw.isStorageExhausted)

                            // Once storage recovers via production transition, owner-enabled ACK 23 succeeds ONLY after durable raw commit!
                            val gen2 = genCounter.incrementAndGet()
                            val attempt2 = offload.startAttempt(offloadAttempt(2, nowMs + 1_000L, closed = false))
                            setField(client, "backfilling", true)
                            setField(client, "activeOffloadAttemptId", attempt2)
                            setField(client, "activeOffloadMode", OffloadMode.ACK)
                            setField(client, "offloadAckRevision", NoopPrefs.historyAckRevision())
                            backfiller.begin(family, attemptId = attempt2, generation = gen2)
                            for (f in syntheticChunk(family, 102L)) backfiller.ingest(f)
                            completeWrites(client)
                            assertEquals("Recovered durable raw commit with ACK ON must send 1 ACK ($family)", 1, ops.ack23Count)
                            assertEquals(1, raw.allBatches().size)
                        } finally {
                            NoopPrefs.setHistoryAckEnabled(app, false)
                        }

                        // Verify hasCurrentAcquisitionLedger version pin preserved (link v5, offload v1)!
                        assertEquals(5, LinkLedgerDb.DB_VERSION)
                        assertEquals(1, SqliteHistoryOffloadLedger.DB_VERSION)
                        assertEquals(5, link.db.readableDatabase.version)
                        SQLiteDatabase.openDatabase(app.getDatabasePath(offloadDbName).path, null, SQLiteDatabase.OPEN_READONLY).use { ro ->
                            assertEquals(1, ro.version)
                        }
                    }
                }
            }
        }
    }

    // ============================================================================================
    // L12 — Zero noop-core.sqlite / Swift schema modification (live guard + byte-identity oracle)
    // ============================================================================================
    @Test
    fun l12_zeroCoreSqliteAndSwiftSchemaModification() = runBlocking {
        // 1. Place valid SQLite core sentinel at filesDir/core/noop-core.sqlite with `v92-ts-source` marker + sentinel rows.
        val coreDir = File(app.filesDir, "core").apply { mkdirs() }
        val coreFile = File(coreDir, "noop-core.sqlite")
        for (suffix in listOf("", "-wal", "-shm", "-journal")) File(coreFile.path + suffix).delete()

        SQLiteDatabase.openOrCreateDatabase(coreFile, null).use { coreDb ->
            coreDb.execSQL("CREATE TABLE grdb_migrations (identifier TEXT NOT NULL PRIMARY KEY)")
            coreDb.execSQL("INSERT INTO grdb_migrations(identifier) VALUES ('v92-ts-source')")
            coreDb.execSQL("CREATE TABLE heartRate (ts INTEGER PRIMARY KEY, bpm INTEGER NOT NULL, ts_source TEXT NOT NULL)")
            coreDb.execSQL("INSERT INTO heartRate(ts, bpm, ts_source) VALUES (1799999900, 62, 'phone-receipt')")
        }
        val beforeBytes = coreFile.readBytes()
        val beforeSha = sha256(beforeBytes)

        // 2. Instrument path open observer to fail ANY lifecycle open/write against noop-core.sqlite!
        val observedPaths = mutableListOf<Pair<String, Boolean>>()
        SqliteStorageLifecycle.pathOpenObserver = { path, writable ->
            observedPaths += path to writable
            if (path.endsWith("noop-core.sqlite")) {
                throw SecurityException("FORBIDDEN lifecycle access to noop-core.sqlite")
            }
        }

        // Prove the guard is live by injecting a forbidden call!
        var guardFired = false
        try {
            SqliteStorageLifecycle.pathOpenObserver?.invoke(coreFile.absolutePath, true)
        } catch (_: SecurityException) {
            guardFired = true
        }
        assertTrue("Core write guard must be live", guardFired)
        observedPaths.clear()

        // 3. Run sidecar creation/migration, guard, publication, normal & emergency prune, and restore/refusal.
        val rawName = uniqueDb("l12_raw")
        val linkName = uniqueDb("l12_link")
        val offloadName = uniqueDb("l12_offload")
        val backupFile = File(tempFolder.root, "l12_backup.db")

        SqliteRawOutbox(app, rawName).use { raw ->
            SqliteLinkLedger(app, linkName).use { link ->
                SqliteHistoryOffloadLedger(app, offloadName, clockMs = { nowMs }).use { offload ->
                    raw.enqueueRawBatch(rawMeta("b1", t1Ms / 1000L, byteSize = 100), framesA)
                    val l = link.upsert(linkRow("l1", t1Ms))
                    val oId = offload.startAttempt(offloadAttempt(1, t1Ms, closed = true))
                    link.snapshotTo(backupFile)

                    val desc = AcquisitionExport.buildSnapshotDescriptor(
                        "exp-l12", nowMs, listOf(l), listOfNotNull(offload.attemptWithChunks(oId)),
                    )
                    ExportPublicationSeam.publish(
                        tempFile = File(tempFolder.root, "l12_exp.tmp"),
                        stageArchive = { out ->
                            AcquisitionExport.writeZip(out, emptyRows(), nowSec, ::cleanLinkJson, ::cleanOffloadJson, "1.0.0-test", coverage = { emptyList() }) to desc
                        },
                        destination = destinationOf(outProvider = { ByteArrayOutputStream() }),
                        receiptSinks = listOf(raw, link, offload),
                    )
                    GooseMaintenanceEngine.runWithLifecycle(
                        nowMs, raw, link, InMemoryBiohackStore(),
                        tempFolder.newFolder("l12_cache"),
                        tempFolder.newFolder("l12_files"),
                        historyOffloadLedger = offload,
                        freeDiskBytesProvider = { StorageLifecycleConstants.DISK_FLOOR_BYTES - 1L },
                        rawAllocatedBytesProvider = { StorageLifecycleConstants.HARD_RAW_CAP_BYTES + 10L },
                    )
                    link.upsert(linkRow("unexp-local", t4Ms))
                    assertTrue(link.restoreFrom(backupFile, nowMs) is LinkRestoreResult.RefusedUnexportedLocalData)
                    assertEquals(0, raw.allBatches().size) // emergency pruned b1
                }
            }
        }

        // 4. Verify ONLY the three sidecars were opened by lifecycle and core sentinel is 100% byte-identical!
        assertTrue(observedPaths.isNotEmpty())
        assertTrue(
            "Lifecycle touched unexpected path: $observedPaths",
            observedPaths.all { (p, _) -> p.endsWith(rawName) || p.endsWith(linkName) || p.endsWith(offloadName) },
        )
        assertEquals(beforeSha, sha256(coreFile.readBytes()))
        assertArrayEquals(beforeBytes, coreFile.readBytes())
        assertFalse(File("${coreFile.path}-wal").exists())
        assertFalse(File("${coreFile.path}-shm").exists())
        assertFalse(File("${coreFile.path}-journal").exists())
        SQLiteDatabase.openDatabase(coreFile.path, null, SQLiteDatabase.OPEN_READONLY).use { coreRo ->
            val mig = coreRo.rawQuery("SELECT identifier FROM grdb_migrations", null).use { c ->
                c.moveToFirst(); c.getString(0)
            }
            assertEquals("v92-ts-source", mig)
            val bpm = coreRo.rawQuery("SELECT bpm FROM heartRate WHERE ts = 1799999900", null).use { c ->
                c.moveToFirst(); c.getInt(0)
            }
            assertEquals(62, bpm)
        }

        // 5. Pin Swift Database.swift and SchemaOracleTests.swift untouched by sidecars
        //    (v92-ts-source retained; Phase 3C intentionally added v93-cold-tier-and-indexes; R5-06 added the data-only
        //    v94-rr-whoop5-sentinel mark; no sidecar tables).
        val mainJavaRoot = System.getProperty("noop.mainJavaRoot")?.let(::File)
        if (mainJavaRoot != null && mainJavaRoot.isDirectory) {
            val noopAndroidRoot = mainJavaRoot.parentFile?.parentFile?.parentFile?.parentFile?.parentFile
            if (noopAndroidRoot != null) {
                val dbSwift = File(noopAndroidRoot, "Packages/WhoopStore/Sources/WhoopStore/Database.swift")
                val oracleSwift = File(noopAndroidRoot, "Packages/WhoopStore/Tests/WhoopStoreTests/SchemaOracleTests.swift")
                if (dbSwift.isFile) {
                    val text = dbSwift.readText()
                    assertTrue("Database.swift must retain v92-ts-source", text.contains("v92-ts-source"))
                    assertFalse("Database.swift must NOT contain a v94 sidecar migration",
                        text.replace("v94-rr-whoop5-sentinel", "").contains("v94-"))
                    assertFalse("Database.swift must NOT add pruning_coverage", text.contains("pruning_coverage"))
                    assertFalse("Database.swift must NOT add export_watermark", text.contains("export_watermark"))
                }
                if (oracleSwift.isFile) {
                    val text = oracleSwift.readText()
                    assertFalse("SchemaOracleTests.swift must NOT reference pruning_coverage", text.contains("pruning_coverage"))
                }
            }
        }
    }
}
