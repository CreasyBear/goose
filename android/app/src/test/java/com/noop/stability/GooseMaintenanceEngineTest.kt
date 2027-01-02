package com.noop.stability

import android.app.Application
import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.ble.ClockRef
import com.noop.ble.ledger.InMemoryLinkLedger
import com.noop.ble.ledger.LinkLedgerRecord
import com.noop.ble.ledger.LinkLedgerRedactor
import com.noop.ble.ledger.LinkLedgerStore
import com.noop.ble.ledger.SqliteLinkLedger
import com.noop.data.raw.InMemoryRawOutbox
import com.noop.data.raw.RawBatchMeta
import com.noop.data.raw.SqliteRawOutbox
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class GooseMaintenanceEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val dayMs = 86_400_000L
    private val nowMs = 1_800_000_000_000L
    private val nowSec = nowMs / 1000L

    private fun sampleBatch(id: String, capturedAtSec: Long, byteSize: Int, syncedAtSec: Long? = null) = RawBatchMeta(
        batchId = id,
        deviceId = "whoop-dev",
        clockRef = ClockRef(device = 1_000, wall = capturedAtSec.toInt()),
        capturedAt = capturedAtSec,
        startTs = capturedAtSec - 60,
        endTs = capturedAtSec,
        frameCount = 2,
        byteSize = byteSize,
        syncedAt = syncedAtSec,
    )

    private fun sampleLedger(id: String, startedAtMs: Long) = LinkLedgerRecord(
        linkId = id,
        startedAtMs = startedAtMs,
        endedAtMs = startedAtMs + 5_000L,
        redactedDeviceId = "AA:BB:CC:DD:EE:FF",
        hardwareFamily = "whoop5",
        bondState = "BOND_BONDED_ENCRYPTED",
    )

    @Test
    fun `maintenance prunes aged raw outbox, caps link ledger, sweeps 7d cache temps, and persists clean health snapshot`() =
        runBlocking {
            val cacheDir = tempFolder.newFolder("cache")
            val filesDir = tempFolder.newFolder("files")

            // Seed RawOutbox: one aged exported (> 30d), one recent exported, one unsynced.
            val rawOutbox = InMemoryRawOutbox()
            val frame = listOf(byteArrayOf(0x01, 0x02, 0x03, 0x04))
            val agedRaw = rawOutbox.enqueueRawBatch(sampleBatch("aged-synced", nowSec - 40 * 86_400L, 100), frame)
            rawOutbox.markRawBatchSynced("aged-synced", nowSec - 35 * 86_400L)
            val freshRaw = rawOutbox.enqueueRawBatch(sampleBatch("fresh-synced", nowSec - 5 * 86_400L, 100), frame)
            rawOutbox.markRawBatchSynced("fresh-synced", nowSec - 2 * 86_400L)
            rawOutbox.enqueueRawBatch(sampleBatch("unsynced", nowSec - 1 * 86_400L, 100), frame)
            rawOutbox.recordExportReceipts(
                listOf(
                    agedRaw.toExportReceipt(exportedAtMs = nowMs - 35 * dayMs, exportId = "exp-maint"),
                    freshRaw.toExportReceipt(exportedAtMs = nowMs - 2 * dayMs, exportId = "exp-maint"),
                ),
            )

            // Seed LinkLedger: 2 aged (> 90d) + 5 recent (all exported), with cap = 3 so 2 aged + 2 overflow = 4 pruned.
            val ledger = InMemoryLinkLedger()
            val seededLinks = buildList {
                add(ledger.upsert(sampleLedger("aged-1", nowMs - 100 * dayMs)))
                add(ledger.upsert(sampleLedger("aged-2", nowMs - 95 * dayMs)))
                for (i in 1..5) {
                    add(ledger.upsert(sampleLedger("recent-$i", nowMs - (6 - i) * dayMs)))
                }
            }
            ledger.recordExportReceipts(seededLinks.map { it.toExportReceipt(exportedAtMs = nowMs - dayMs, exportId = "exp-maint") })

            // Seed cache temp files + protected files that must NEVER be touched.
            val logsDir = File(cacheDir, "logs").apply { mkdirs() }
            val oldLog = File(logsDir, "strap-old.txt").apply {
                writeText("stale log payload")
                setLastModified(nowMs - 10 * dayMs)
            }
            val freshLog = File(logsDir, "strap-fresh.txt").apply {
                writeText("fresh log")
                setLastModified(nowMs - 2 * dayMs)
            }
            val protectedBackupInCache = File(logsDir, "keep.noopbak").apply {
                writeText("backup")
                setLastModified(nowMs - 30 * dayMs)
            }
            val oldXiaomi = File(cacheDir, "xiaomi-12345.tmp").apply {
                writeText("xiaomi stale")
                setLastModified(nowMs - 8 * dayMs)
            }
            val freshXiaomi = File(cacheDir, "xiaomi-fresh.tmp").apply {
                writeText("xiaomi fresh")
                setLastModified(nowMs - 1 * dayMs)
            }
            val liveDbInFilesDir = File(filesDir, "noop-core.sqlite").apply {
                writeText("live sqlite bytes")
                setLastModified(nowMs - 100 * dayMs)
            }

            val snapshot = GooseMaintenanceEngine.run(
                nowMs = nowMs,
                rawOutbox = rawOutbox,
                linkLedger = ledger,
                biohackStore = InMemoryBiohackStore(),
                cacheDir = cacheDir,
                filesDir = filesDir,
                freeDiskBytesProvider = { 512L * 1024L * 1024L },
                ledgerMaxRecords = 3,
            )

            // RawOutbox pruned aged synced only
            assertEquals(1, snapshot.rawOutboxPruned)
            assertEquals(listOf("fresh-synced", "unsynced"), rawOutbox.allBatches().map { it.batchId })

            // LinkLedger pruned 2 aged + 2 overflow, keeping newest 3
            assertEquals(4, snapshot.linkLedgerPruned)
            assertEquals(3, ledger.count())
            assertEquals(listOf("recent-3", "recent-4", "recent-5"), ledger.all().map { it.linkId })

            // Temp sweep deleted ONLY stale logs & stale xiaomi-* files; protected files untouched
            assertEquals(2, snapshot.tempFilesDeleted)
            assertFalse(oldLog.exists())
            assertFalse(oldXiaomi.exists())
            assertTrue(freshLog.exists())
            assertTrue(freshXiaomi.exists())
            assertTrue(protectedBackupInCache.exists())
            assertTrue(liveDbInFilesDir.exists())

            // Health snapshot persisted atomically and carries zero PII/MACs/serials
            assertTrue(snapshot.diskFloorOk)
            assertTrue(snapshot.allDbIntegrityOk)
            val persistedFile = File(filesDir, GooseMaintenanceEngine.HEALTH_SNAPSHOT_FILE)
            assertTrue(persistedFile.exists())
            val rawJson = persistedFile.readText()
            assertTrue(LinkLedgerRedactor.findPiiLeaks(rawJson).isEmpty())
            val reloaded = GooseMaintenanceEngine.readSnapshot(filesDir)
            assertNotNull(reloaded)
            assertEquals(snapshot, reloaded)
        }

    @Test
    fun `temp sweep removes export staging left by a dead export after a day and nothing else in core-backup`() {
        val cacheDir = tempFolder.newFolder("cache-f9")
        val backup = File(cacheDir, "core-backup").apply { mkdirs() }
        val staleArchive = File(backup, "export-aaa.noopbak").apply { writeText("12345"); setLastModified(nowMs - 2 * dayMs) }
        val staleExtras = File(backup, "export-extras-aaa").apply { mkdirs() }
        File(staleExtras, "export-extras").apply { mkdirs() }.let { dir ->
            File(dir, "prefs.json").apply { writeText("abc"); setLastModified(nowMs - 2 * dayMs) }
        }
        staleExtras.setLastModified(nowMs - 2 * dayMs)
        val liveExport = File(backup, "export-bbb.noopbak").apply { writeText("live"); setLastModified(nowMs - 60_000L) }
        val restoreStaging = File(backup, "import.noopbak").apply { writeText("restore"); setLastModified(nowMs - 30 * dayMs) }

        val result = GooseMaintenanceEngine.sweepStaleTempFiles(cacheDir = cacheDir, nowMs = nowMs)

        assertEquals(2, result.deletedFiles)
        assertEquals(8L, result.reclaimedBytes)
        assertFalse(staleArchive.exists())
        assertFalse(staleExtras.exists())
        assertTrue(liveExport.exists())
        assertTrue(restoreStaging.exists())
    }

    @Test
    fun `sqlite stores support bounded retention and PRAGMA quick_check maintenance`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val raw = SqliteRawOutbox(ctx, "maint_raw_${UUID.randomUUID()}.db")
        val ledger = SqliteLinkLedger(ctx, "maint_ledger_${UUID.randomUUID()}.db")
        val biohack = FakeCoreBiohackSeam.openStore(ctx, "maint_biohack_${UUID.randomUUID()}.db")
        try {
            val frame = listOf(byteArrayOf(0x0A, 0x0B))
            raw.enqueueRawBatch(sampleBatch("b1", nowSec - 100, 16), frame)
            assertTrue(raw.runMaintenance().quickCheckOk)

            // Verify 2,000-record default cap & 90-day age cap parity on SQLite + InMemory
            for (store: LinkLedgerStore in listOf(ledger, InMemoryLinkLedger())) {
                val seeded = buildList {
                    add(store.upsert(sampleLedger("too-old", nowMs - 91 * dayMs)))
                    for (i in 1..10) {
                        add(store.upsert(sampleLedger("keep-$i", nowMs - (15 - i) * dayMs)))
                    }
                }
                store.recordExportReceipts(seeded.map { it.toExportReceipt(exportedAtMs = nowMs - dayMs, exportId = "exp-parity") })
                val pruned = store.pruneOldRecords(nowMs = nowMs, maxRecords = 4, maxAgeMs = LinkLedgerStore.DEFAULT_MAX_AGE_MS)
                assertEquals(7, pruned) // 1 aged + 6 overflow
                assertEquals(4, store.count())
                assertEquals(listOf("keep-7", "keep-8", "keep-9", "keep-10"), store.all().map { it.linkId })
                assertTrue(store.runMaintenance().quickCheckOk)
            }

            val bioMaint = biohack.runMaintenance()
            assertTrue(bioMaint.quickCheckOk)
            assertTrue(bioMaint.walCheckpointed)
            assertTrue(bioMaint.optimized)
        } finally {
            raw.close()
            ledger.close()
            biohack.close()
        }
    }

    @Test
    fun `firmware capability rows share the ledger file and are exempt from the 90-day link prune`() = runBlocking {
        val ctx = RuntimeEnvironment.getApplication()
        val ledger = SqliteLinkLedger(ctx, "maint_caps_${UUID.randomUUID()}.db")
        try {
            val caps = com.noop.ble.ledger.SqliteFirmwareCapabilityStore(ledger)
            val agedLink = ledger.upsert(sampleLedger("aged-link", nowMs - 200 * dayMs))
            ledger.recordExportReceipts(listOf(agedLink.toExportReceipt(exportedAtMs = nowMs - 100 * dayMs, exportId = "exp-cap")))
            caps.recordObservation(
                com.noop.ble.ledger.FirmwareCapabilityObservation(
                    deviceKey = "dev_00000000000000aa", redactedDeviceId = "AA:XX:XX:XX:XX:FF", fwSource = "hello",
                    firmwareVersion = "50.41.1.0", hardwareFamily = "whoop5", observedAtMs = nowMs - 200 * dayMs,
                    endOfLink = true,
                ),
            )
            val snapshot = GooseMaintenanceEngine.run(
                nowMs = nowMs,
                rawOutbox = InMemoryRawOutbox(),
                linkLedger = ledger,
                biohackStore = InMemoryBiohackStore(),
                cacheDir = tempFolder.newFolder("cache-caps"),
                filesDir = tempFolder.newFolder("files-caps"),
                freeDiskBytesProvider = { 512L * 1024L * 1024L },
            )
            assertEquals(1, snapshot.linkLedgerPruned)
            assertEquals(0, ledger.count())
            val kept = caps.all().single()
            assertEquals("50.41.1.0", kept.firmwareVersion)
            assertEquals(1, kept.observedLinkCount)
        } finally {
            ledger.close()
        }
    }

    @Test
    fun `disk floor flag trips false when free space drops below 200 MB`() = runBlocking {
        val cacheDir = tempFolder.newFolder("cache2")
        val filesDir = tempFolder.newFolder("files2")
        val snap = GooseMaintenanceEngine.run(
            nowMs = nowMs,
            rawOutbox = InMemoryRawOutbox(),
            linkLedger = InMemoryLinkLedger(),
            biohackStore = InMemoryBiohackStore(),
            cacheDir = cacheDir,
            filesDir = filesDir,
            freeDiskBytesProvider = { 120L * 1024L * 1024L },
        )
        assertFalse(snap.diskFloorOk)
    }

    @Test
    fun `maintenance actively prunes decoded 7d raw outbox batches by default and honors acquisition hold`() =
        runBlocking {
            val rawOutbox = InMemoryRawOutbox()
            val frame = listOf(byteArrayOf(0x01, 0x02, 0x03))
            rawOutbox.enqueueRawBatch(sampleBatch("decoded-10d", nowSec - 10 * 86_400L, 128), frame)
            rawOutbox.markRawBatchSynced("decoded-10d", nowSec - 9 * 86_400L)
            rawOutbox.enqueueRawBatch(sampleBatch("decoded-3d", nowSec - 3 * 86_400L, 128), frame)
            rawOutbox.markRawBatchSynced("decoded-3d", nowSec - 2 * 86_400L)
            rawOutbox.enqueueRawBatch(sampleBatch("undecoded-15d", nowSec - 15 * 86_400L, 128), frame)

            // 1. With acquisitionExportHold = true, decoded-10d is held.
            val heldSnap = GooseMaintenanceEngine.run(
                nowMs = nowMs,
                rawOutbox = rawOutbox,
                linkLedger = InMemoryLinkLedger(),
                biohackStore = InMemoryBiohackStore(),
                cacheDir = tempFolder.newFolder("cache-hold"),
                filesDir = tempFolder.newFolder("files-hold"),
                freeDiskBytesProvider = { 512L * 1024L * 1024L },
                acquisitionExportHold = true,
            )
            assertEquals(0, heldSnap.rawOutboxPruned)
            assertEquals(3, rawOutbox.allBatches().size)

            // 2. Default GooseMaintenanceEngine.run (acquisitionExportHold = false) prunes decoded-10d
            //    and records a W6.3 retention_decoded_age coverage tombstone.
            val activeSnap = GooseMaintenanceEngine.run(
                nowMs = nowMs,
                rawOutbox = rawOutbox,
                linkLedger = InMemoryLinkLedger(),
                biohackStore = InMemoryBiohackStore(),
                cacheDir = tempFolder.newFolder("cache-active"),
                filesDir = tempFolder.newFolder("files-active"),
                freeDiskBytesProvider = { 512L * 1024L * 1024L },
            )
            assertEquals(1, activeSnap.rawOutboxPruned)
            assertEquals(listOf("undecoded-15d", "decoded-3d"), rawOutbox.allBatches().map { it.batchId })
            val cov = rawOutbox.pruningCoverage()
            assertEquals(1, cov.size)
            assertEquals(com.noop.data.PruningReason.RETENTION_DECODED_AGE, cov.single().reason)
        }

    @Test
    fun `maintenance runs cold-tier compaction before core integrity check and persists summary cleanly`() =
        runBlocking {
            val callOrder = ArrayList<String>()
            val filesDir = tempFolder.newFolder("files-cold")
            val snap = GooseMaintenanceEngine.run(
                nowMs = nowMs,
                rawOutbox = InMemoryRawOutbox(),
                linkLedger = InMemoryLinkLedger(),
                biohackStore = InMemoryBiohackStore(),
                cacheDir = tempFolder.newFolder("cache-cold"),
                filesDir = filesDir,
                freeDiskBytesProvider = { 512L * 1024L * 1024L },
                coldCompactionProvider = {
                    callOrder.add("coldCompaction")
                    ColdCompactionSummary(
                        hoursCompacted = 12,
                        hotRowsDeleted = 120_000,
                        compressedBytes = 384_000L,
                    )
                },
                coreIntegrityProvider = {
                    callOrder.add("coreIntegrity")
                    DbMaintenanceResult(
                        dbName = "noop-core.sqlite",
                        quickCheckOk = true,
                        quickCheckMessage = "ok",
                        walCheckpointed = true,
                        optimized = true,
                        sizeBytes = 42_000_000L,
                    )
                },
            )
            assertEquals(listOf("coldCompaction", "coreIntegrity"), callOrder)
            assertEquals(12, snap.coldHoursCompacted)
            assertEquals(120_000, snap.coldHotRowsDeleted)
            assertEquals(384_000L, snap.coldCompressedBytes)
            assertTrue(snap.allDbIntegrityOk)

            val reloaded = GooseMaintenanceEngine.readSnapshot(filesDir)
            assertEquals(snap, reloaded)
            val rawJson = File(filesDir, GooseMaintenanceEngine.HEALTH_SNAPSHOT_FILE).readText()
            assertTrue(LinkLedgerRedactor.findPiiLeaks(rawJson).isEmpty())

            val parsed = com.noop.core.CoreIntegrity.parseColdCompaction(
                """{"ok":true,"hoursCompacted":3,"hotRowsDeleted":21600,"compressedBytes":28412}""",
            )
            assertNotNull(parsed)
            assertEquals(true, parsed!!.ok)
            assertEquals(3, parsed.hoursCompacted)
            assertEquals(21600, parsed.hotRowsDeleted)
            assertEquals(28412L, parsed.compressedBytes)
            assertEquals(null, com.noop.core.CoreIntegrity.parseColdCompaction("""{"ok":false,"error":"noStore"}"""))
        }

    @Test
    fun `worker cold-tier compaction is self-managing on by default and skipped in Safe Mode`() =
        runBlocking {
            val ctx = RuntimeEnvironment.getApplication()
            com.noop.CrashCapture.clearSafeMode(ctx)
            assertFalse(com.noop.CrashCapture.isSafeMode(ctx))

            // 1. Self-managing ON by default (zero user toggle): executes bounded (14d, 48h, nowSec).
            var invoked = 0
            var seenArgs: Triple<Int, Int, Long>? = null
            val provider = GooseMaintenanceWorker.coldCompactionProviderFor(ctx, nowMs) { d, h, s ->
                invoked++
                seenArgs = Triple(d, h, s)
                com.noop.core.CoreIntegrity.ColdCompactionResult(
                    ok = true, hoursCompacted = 4, hotRowsDeleted = 10_000, compressedBytes = 32_000L,
                )
            }
            val snap = GooseMaintenanceEngine.run(
                nowMs = nowMs,
                rawOutbox = InMemoryRawOutbox(),
                linkLedger = InMemoryLinkLedger(),
                biohackStore = InMemoryBiohackStore(),
                cacheDir = tempFolder.newFolder("cache-cold-auto"),
                filesDir = tempFolder.newFolder("files-cold-auto"),
                freeDiskBytesProvider = { 512L * 1024L * 1024L },
                coldCompactionProvider = provider,
            )
            assertEquals(1, invoked)
            assertEquals(Triple(14, 48, nowSec), seenArgs)
            assertEquals(4, snap.coldHoursCompacted)
            assertEquals(10_000, snap.coldHotRowsDeleted)
            assertEquals(32_000L, snap.coldCompressedBytes)

            // 2. Runner failure (ok = false) returns null without polluting snapshot counters.
            val failProvider = GooseMaintenanceWorker.coldCompactionProviderFor(ctx, nowMs) { _, _, _ ->
                com.noop.core.CoreIntegrity.ColdCompactionResult(
                    ok = false, hoursCompacted = 0, hotRowsDeleted = 0, compressedBytes = 0L,
                )
            }
            val failSnap = GooseMaintenanceEngine.run(
                nowMs = nowMs,
                rawOutbox = InMemoryRawOutbox(),
                linkLedger = InMemoryLinkLedger(),
                biohackStore = InMemoryBiohackStore(),
                cacheDir = tempFolder.newFolder("cache-cold-fail"),
                filesDir = tempFolder.newFolder("files-cold-fail"),
                freeDiskBytesProvider = { 512L * 1024L * 1024L },
                coldCompactionProvider = failProvider,
            )
            assertEquals(0, failSnap.coldHoursCompacted)
            assertEquals(0, failSnap.coldHotRowsDeleted)
            assertEquals(0L, failSnap.coldCompressedBytes)

            // 3. Safe Mode skips cold-tier compaction cleanly (0 invocations).
            repeat(CrashLoopGuard.DEFAULT_THRESHOLD) { i ->
                com.noop.CrashCapture.recordCrashAt(ctx, nowMs + i * 1_000L)
            }
            assertTrue(com.noop.CrashCapture.isSafeMode(ctx))
            try {
                var safeInvoked = 0
                val safeProvider = GooseMaintenanceWorker.coldCompactionProviderFor(ctx, nowMs) { _, _, _ ->
                    safeInvoked++
                    com.noop.core.CoreIntegrity.ColdCompactionResult(
                        ok = true, hoursCompacted = 4, hotRowsDeleted = 10_000, compressedBytes = 32_000L,
                    )
                }
                val safeSnap = GooseMaintenanceEngine.run(
                    nowMs = nowMs,
                    rawOutbox = InMemoryRawOutbox(),
                    linkLedger = InMemoryLinkLedger(),
                    biohackStore = InMemoryBiohackStore(),
                    cacheDir = tempFolder.newFolder("cache-cold-safe"),
                    filesDir = tempFolder.newFolder("files-cold-safe"),
                    freeDiskBytesProvider = { 512L * 1024L * 1024L },
                    coldCompactionProvider = safeProvider,
                )
                assertEquals(0, safeInvoked)
                assertEquals(0, safeSnap.coldHoursCompacted)
                assertEquals(0, safeSnap.coldHotRowsDeleted)
                assertEquals(0L, safeSnap.coldCompressedBytes)
            } finally {
                com.noop.CrashCapture.clearSafeMode(ctx)
            }
        }

    @After
    fun tearDownFakeBiohackSeam() {
        FakeCoreBiohackSeam.uninstall()
    }
}
