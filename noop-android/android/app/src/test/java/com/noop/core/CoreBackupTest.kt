package com.noop.core

import android.app.Application
import com.noop.ble.ledger.ArmRequestRecord
import com.noop.ble.ledger.ArmStream
import com.noop.ble.ledger.ClockOffsetReason
import com.noop.ble.ledger.LinkLedgerRecord
import com.noop.ble.ledger.LinkRestoreResult
import com.noop.ble.ledger.PacketInventory
import com.noop.ble.ledger.PacketSeen
import com.noop.ble.ledger.RawArmedInterval
import com.noop.ble.ledger.RrUnitVerdict
import com.noop.ble.ledger.SqliteLinkLedger
import com.noop.ble.ledger.StreamArm
import com.noop.ble.ledger.StreamArmLog
import com.noop.data.DataBackup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class CoreBackupTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun theCoreResultLinesParse() {
        assertEquals(CoreBackup.Result.Done, CoreBackup.parse("done"))
        assertEquals(CoreBackup.Result.Imported, CoreBackup.parse("imported"))
        assertEquals(CoreBackup.Result.TooLarge("whoop.sqlite"), CoreBackup.parse("tooLarge:whoop.sqlite"))
        assertEquals(CoreBackup.Result.Failed("foreignBackup"), CoreBackup.parse("failed:foreignBackup"))
        assertEquals(CoreBackup.Result.Failed("noCore"), CoreBackup.parse(null))
    }

    private fun link(id: String, startedAtMs: Long) = LinkLedgerRecord(
        linkId = id, startedAtMs = startedAtMs, endedAtMs = startedAtMs + 1_000L,
        redactedDeviceId = "AA:XX:XX:XX:XX:FF", firmwareVersion = "50.41.1.0", hardwareFamily = "whoop5",
    )

    private fun ledgerFile() = RuntimeEnvironment.getApplication().getDatabasePath(CoreBackup.LINK_LEDGER_ENTRY)

    private fun clearLedger() {
        for (suffix in listOf("", "-wal", "-shm", "-journal")) File(ledgerFile().path + suffix).delete()
    }

    @Test fun theLinkLedgerIsStagedAsOneCheckpointedFileAndRestoredOverTheReceiversOwn() {
        val ctx = RuntimeEnvironment.getApplication()
        clearLedger()
        val extras = tmp.newFolder("export-extras")
        val streamArm = StreamArmLog(
            requests = listOf(ArmRequestRecord(1, ArmStream.REALTIME_HR, 2_000L, 20L, 10_000L, StreamArm.CLOSE_WINDOW)),
            intervals = listOf(RawArmedInterval(1, ArmStream.REALTIME_HR, 2_000L, 60_000L, 58_000L, StreamArm.CLOSE_DISCONNECT)),
        )
        // The sender's SQLite helper is still open with the WAL when backup runs.
        SqliteLinkLedger(ctx).use {
            it.upsert(link("sent-1", 1_000L).copy(
                endedAtMs = 301_000L,
                clockOffsetMs = 1_700L, clockRttMs = 42L, clockStatus = ClockOffsetReason.VALID,
                rrUnitRatio = 1.024, rrUnitVerdict = RrUnitVerdict.TICKS_1024,
                rrWindowMs = 300_000L, rrBeatCount = 300,
                streamArm = streamArm,
            ))
            it.upsert(link("sent-2", 2_000L))
            CoreBackup.stageExportSidecars(ctx, extras)
        }
        val staged = File(extras, CoreBackup.LINK_LEDGER_ENTRY)
        assertTrue("ledger staged as a sidecar", staged.isFile)
        assertTrue(staged.readBytes().copyOfRange(0, 15).toString(Charsets.US_ASCII) == "SQLite format 3")

        // The receiver has its own exported ledger row (W6.3 guarded restore replaces exported rows with coverage).
        clearLedger()
        SqliteLinkLedger(ctx).use {
            val own = it.upsert(link("receiver-old", 9_000L))
            it.recordExportReceipts(listOf(own.toExportReceipt(exportedAtMs = 10_000L, exportId = "exp-rec")))
        }

        CoreBackup.applyRestoredSidecars(ctx, extras)

        assertFalse("WAL is checkpointed and cleaned after restore close", File(ledgerFile().path + "-wal").exists())
        assertFalse(File(ledgerFile().path + "-shm").exists())
        SqliteLinkLedger(ctx).use { restored ->
            // Both rows are in the one staged file: the checkpoint folded the WAL in before the copy.
            assertEquals(listOf("sent-1", "sent-2"), restored.all().map { it.linkId })
            assertEquals(1, restored.pruningCoverage().size)
            val measured = checkNotNull(restored.findById("sent-1"))
            assertEquals(5, restored.db.readableDatabase.version)
            assertEquals(1_700L, measured.clockOffsetMs)
            assertEquals(42L, measured.clockRttMs)
            assertEquals(ClockOffsetReason.VALID, measured.clockStatus)
            assertEquals(1.024, measured.rrUnitRatio!!, 0.000001)
            assertEquals(RrUnitVerdict.TICKS_1024, measured.rrUnitVerdict)
            assertEquals(300_000L, measured.rrWindowMs)
            assertEquals(300, measured.rrBeatCount)
            assertEquals(streamArm, measured.streamArm)
        }
        clearLedger()
    }

    @Test fun aMissingOrCorruptLedgerSidecarIsSkippedAndTheReceiversLedgerStays() {
        val ctx = RuntimeEnvironment.getApplication()
        clearLedger()
        SqliteLinkLedger(ctx).use { it.upsert(link("receiver-own", 5_000L)) }

        // Absent: a backup from before the sidecar existed, or one whose sender never linked.
        val empty = tmp.newFolder("restored-empty")
        CoreBackup.applyRestoredSidecars(ctx, empty)
        SqliteLinkLedger(ctx).use { assertEquals(listOf("receiver-own"), it.all().map { r -> r.linkId }) }

        // Corrupt: not a SQLite file, and one too short to carry a header.
        for (bytes in listOf(
            "this is not a database, whatever its name".toByteArray(), ByteArray(4),
            "SQLite format 3\u0000but there are no pages".toByteArray(),
        )) {
            val extras = tmp.newFolder()
            File(extras, CoreBackup.LINK_LEDGER_ENTRY).writeBytes(bytes)
            CoreBackup.applyRestoredSidecars(ctx, extras)
            SqliteLinkLedger(ctx).use { assertEquals(listOf("receiver-own"), it.all().map { r -> r.linkId }) }
        }
        val foreign = tmp.newFolder("foreign-sqlite")
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(File(foreign, CoreBackup.LINK_LEDGER_ENTRY), null).use { db ->
            db.execSQL("CREATE TABLE linkLedger (linkId TEXT PRIMARY KEY)")
            db.version = 1
        }
        CoreBackup.applyRestoredSidecars(ctx, foreign)
        SqliteLinkLedger(ctx).use { assertEquals(listOf("receiver-own"), it.all().map { r -> r.linkId }) }
        assertFalse(CoreBackup.restoreSqliteSidecar(File(empty, "absent.db"), File(tmp.root, "dest.db")))
        clearLedger()
    }

    private val inventory = PacketInventory(types = mapOf(40 to PacketSeen(7L, 1_100L, 1_900L), 99 to PacketSeen(1L, 1_500L, 1_500L)))

    private fun base(db: android.database.sqlite.SQLiteDatabase, linkId: String) {
        db.execSQL(
            "CREATE TABLE linkLedger (linkId TEXT PRIMARY KEY NOT NULL, startedAtMs INTEGER NOT NULL, endedAtMs INTEGER, " +
                "redactedDeviceId TEXT NOT NULL, firmwareVersion TEXT, hardwareFamily TEXT NOT NULL, bondState TEXT NOT NULL, " +
                "helloShapeBytes INTEGER, clockOffsetMs INTEGER, clockRttMs INTEGER, historyServed INTEGER NOT NULL DEFAULT 0, " +
                "historyRecords INTEGER NOT NULL DEFAULT 0, rrUnitRatio REAL, rrUnitVerdict TEXT, " +
                "packetTypeCountsJson TEXT NOT NULL DEFAULT '{}', disconnectReason TEXT, gapCount INTEGER NOT NULL DEFAULT 0)",
        )
        db.execSQL(
            "INSERT INTO linkLedger (linkId, startedAtMs, endedAtMs, redactedDeviceId, hardwareFamily, bondState, packetTypeCountsJson) " +
                "VALUES ('$linkId', 1000, 2000, 'AA:XX:XX:XX:XX:FF', 'whoop5', 'BOND_NONE', '{\"COMMAND_RESPONSE\":4,\"STD_HR_2A37\":5}')",
        )
    }

    private fun v2Extras(db: android.database.sqlite.SQLiteDatabase, capabilityTable: Boolean = true) {
        for (column in listOf("deviceKey", "helloState", "helloHexWindow", "fwSource", "firmwareChangedFrom", "bondRefusal",
            "disState", "disReadBond", "disModel", "disHwRev", "disFwRev", "disSerialPrefix", "variant")) {
            db.execSQL("ALTER TABLE linkLedger ADD COLUMN $column TEXT")
        }
        db.execSQL("ALTER TABLE linkLedger ADD COLUMN helloPrepBits INTEGER")
        db.execSQL("ALTER TABLE linkLedger ADD COLUMN advertisedNameChanged INTEGER")
        if (capabilityTable) db.execSQL(
            """
            CREATE TABLE firmwareCapability (
                deviceKey TEXT NOT NULL, fwSource TEXT NOT NULL, firmwareVersion TEXT NOT NULL,
                redactedDeviceId TEXT NOT NULL, hardwareFamily TEXT NOT NULL, firstSeenAtMs INTEGER NOT NULL,
                lastSeenAtMs INTEGER NOT NULL, helloShapeBytes INTEGER, observedLinkCount INTEGER NOT NULL DEFAULT 0,
                rrUnitVerdict TEXT, liveHrServed TEXT NOT NULL DEFAULT 'unknown', historyServed TEXT NOT NULL DEFAULT 'unknown',
                helloDecoded TEXT NOT NULL DEFAULT 'unknown', encryptedBond TEXT NOT NULL DEFAULT 'unknown',
                clockReadback TEXT NOT NULL DEFAULT 'unknown', certificateEventsSeen TEXT NOT NULL DEFAULT 'unknown',
                evidenceJson TEXT NOT NULL DEFAULT '{}', PRIMARY KEY (deviceKey, fwSource, firmwareVersion)
            )
            """.trimIndent(),
        )
    }

    private fun sidecar(name: String, build: (android.database.sqlite.SQLiteDatabase) -> Unit): File {
        val extras = tmp.newFolder(name)
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(File(extras, CoreBackup.LINK_LEDGER_ENTRY), null).use(build)
        return extras
    }

    private fun receiverHolds(vararg ids: String) =
        SqliteLinkLedger(RuntimeEnvironment.getApplication()).use { assertEquals(ids.toList(), it.all().map { r -> r.linkId }) }

    @Test fun v1ThroughV4SidecarsRestoreAndUpgradeKeepingTheirLegacyCounts() {
        val ctx = RuntimeEnvironment.getApplication()
        val legacy = mapOf("COMMAND_RESPONSE" to 4, "STD_HR_2A37" to 5)
        for ((version, extras) in listOf(
            1 to sidecar("v1") { base(it, "from-v1"); it.version = 1 },
            2 to sidecar("v2") { base(it, "from-v2"); v2Extras(it); it.version = 2 },
            3 to sidecar("v3") {
                base(it, "from-v3"); v2Extras(it)
                it.execSQL("ALTER TABLE linkLedger ADD COLUMN packetInventoryJson TEXT NOT NULL DEFAULT '{}'")
                it.version = 3
            },
            4 to sidecar("v4") {
                base(it, "from-v4"); v2Extras(it)
                it.execSQL("ALTER TABLE linkLedger ADD COLUMN packetInventoryJson TEXT NOT NULL DEFAULT '{}'")
                for ((col, type) in com.noop.ble.ledger.LinkLedgerDb.V4_LINK_COLUMNS) {
                    it.execSQL("ALTER TABLE linkLedger ADD COLUMN $col $type")
                }
                it.version = 4
            },
        )) {
            clearLedger()
            SqliteLinkLedger(ctx).use {
                val own = it.upsert(link("receiver-own", 5_000L))
                it.recordExportReceipts(listOf(own.toExportReceipt(exportedAtMs = 6_000L, exportId = "exp-v$version")))
            }
            CoreBackup.applyRestoredSidecars(ctx, extras)
            SqliteLinkLedger(ctx).use { restored ->
                val row = restored.all().single()
                assertEquals("from-v$version", row.linkId)
                assertEquals(legacy, row.packetTypeCounts)
                assertEquals("a v$version row has no inventory and none is invented", PacketInventory.EMPTY, row.packetInventory)
                assertEquals(5, restored.db.readableDatabase.version)
                assertEquals(StreamArmLog.EMPTY, row.streamArm)
                restored.upsert(link("after", 9_000L).copy(packetInventory = inventory))
                assertEquals(inventory, restored.findById("after")!!.packetInventory)
            }
        }
        clearLedger()
    }

    @Test fun aV3SidecarRestoresItsPacketInventoryExactly() {
        val extras = sidecar("v3") { db ->
            base(db, "sent-v3")
            v2Extras(db)
            db.execSQL("ALTER TABLE linkLedger ADD COLUMN packetInventoryJson TEXT NOT NULL DEFAULT '{}'")
            db.execSQL("UPDATE linkLedger SET packetInventoryJson = ?", arrayOf(inventory.toCanonicalJson()))
            db.version = 3
        }
        val ctx = RuntimeEnvironment.getApplication()
        clearLedger()
        SqliteLinkLedger(ctx).use {
            val own = it.upsert(link("receiver-own", 5_000L))
            it.recordExportReceipts(listOf(own.toExportReceipt(exportedAtMs = 6_000L, exportId = "exp-v3")))
        }
        CoreBackup.applyRestoredSidecars(ctx, extras)
        SqliteLinkLedger(ctx).use {
            val row = it.all().single()
            assertEquals("sent-v3", row.linkId)
            assertEquals(inventory, row.packetInventory)
            assertEquals(StreamArmLog.EMPTY, row.streamArm)
        }
        clearLedger()
    }

    @Test fun aFutureOrWronglyShapedSidecarLeavesTheReceiversLedgerAlone() {
        val ctx = RuntimeEnvironment.getApplication()
        clearLedger()
        SqliteLinkLedger(ctx).use { it.upsert(link("receiver-own", 5_000L).copy(packetInventory = inventory)) }
        val rejected = listOf(
            // A newer build's schema: this build could not read it back.
            sidecar("v99") { base(it, "future"); v2Extras(it); it.execSQL("ALTER TABLE linkLedger ADD COLUMN packetInventoryJson TEXT NOT NULL DEFAULT '{}'"); it.version = 99 },
            sidecar("v6") {
                base(it, "next"); v2Extras(it)
                it.execSQL("ALTER TABLE linkLedger ADD COLUMN packetInventoryJson TEXT NOT NULL DEFAULT '{}'")
                for ((col, type) in com.noop.ble.ledger.LinkLedgerDb.V4_LINK_COLUMNS) {
                    it.execSQL("ALTER TABLE linkLedger ADD COLUMN $col $type")
                }
                it.execSQL("ALTER TABLE linkLedger ADD COLUMN streamArmJson TEXT NOT NULL DEFAULT '{}'")
                it.version = 6
            },
            sidecar("v0") { base(it, "unversioned"); it.version = 0 },
            // Claims v5 without the v5 streamArmJson column.
            sidecar("v5-no-stream-arm") {
                base(it, "fake-v5"); v2Extras(it)
                it.execSQL("ALTER TABLE linkLedger ADD COLUMN packetInventoryJson TEXT NOT NULL DEFAULT '{}'")
                for ((col, type) in com.noop.ble.ledger.LinkLedgerDb.V4_LINK_COLUMNS) {
                    it.execSQL("ALTER TABLE linkLedger ADD COLUMN $col $type")
                }
                it.version = 5
            },
            // Claims v4 without the v4 time-base columns.
            sidecar("v4-no-timebase") { base(it, "fake-v4"); v2Extras(it); it.execSQL("ALTER TABLE linkLedger ADD COLUMN packetInventoryJson TEXT NOT NULL DEFAULT '{}'"); it.version = 4 },
            // Claims v3 without the v3 column.
            sidecar("v3-no-inventory") { base(it, "fake-v3"); v2Extras(it); it.version = 3 },
            // Claims v2 without the identity columns, and v2 without the capability table.
            sidecar("v2-no-identity") { base(it, "fake-v2"); it.version = 2 },
            sidecar("v2-no-capability") { base(it, "fake-v2b"); v2Extras(it, capabilityTable = false); it.version = 2 },
            sidecar("v2-partial-capability") {
                base(it, "fake-v2c")
                v2Extras(it, capabilityTable = false)
                it.execSQL("CREATE TABLE firmwareCapability (firmwareVersion TEXT)")
                it.version = 2
            },
        )
        for (extras in rejected) {
            CoreBackup.applyRestoredSidecars(ctx, extras)
            receiverHolds("receiver-own")
            SqliteLinkLedger(ctx).use { assertEquals(extras.name, inventory, it.all().single().packetInventory) }
        }
        clearLedger()
    }

    @Test fun nothingIsStagedWhenNoLinkWasEverRecorded() {
        clearLedger()
        val extras = tmp.newFolder("export-none")
        CoreBackup.stageExportSidecars(RuntimeEnvironment.getApplication(), extras)
        assertFalse(File(extras, CoreBackup.LINK_LEDGER_ENTRY).exists())
        assertFalse("staging must not create the database", ledgerFile().exists())
    }

    @Test fun unexportedLocalLinkDataSurfacesExplicitRefusalOutcomeAndRetainsStagedSidecar() {
        val ctx = RuntimeEnvironment.getApplication()
        clearLedger()
        CoreBackup.pendingLinkSidecarFile(ctx).delete()

        val backupDir = tmp.newFolder("backup-stage")
        val extras = File(backupDir, "restored-extras").apply { mkdirs() }
        SqliteLinkLedger(ctx).use { sender ->
            sender.upsert(link("from-backup", 1_000L))
            CoreBackup.stageExportSidecars(ctx, extras)
        }
        assertTrue(File(extras, CoreBackup.LINK_LEDGER_ENTRY).isFile)

        // Receiver has unexported local link data -> CoreBackup must NOT swallow RefusedUnexportedLocalData!
        clearLedger()
        val localRow = SqliteLinkLedger(ctx).use { receiver ->
            receiver.upsert(link("local-unexported", 9_000L))
        }

        val result = CoreBackup.finalizeImport(ctx, backupDir, CoreBackup.Result.Imported)
        assertTrue(
            "Expected ImportedWithLinkSidecarPreserved, got $result",
            result is CoreBackup.Result.ImportedWithLinkSidecarPreserved,
        )
        val preserved = result as CoreBackup.Result.ImportedWithLinkSidecarPreserved
        assertEquals(1, preserved.linkSidecarRestoreOutcome.unexportedRowCount)
        assertEquals(9_000L, preserved.linkSidecarRestoreOutcome.oldestUnexportedTsMs)
        assertEquals(preserved.linkSidecarRestoreOutcome, result.linkSidecarRestoreOutcome)

        // Local unexported link row stayed intact and was NOT overwritten.
        SqliteLinkLedger(ctx).use { receiver ->
            assertEquals(listOf("local-unexported"), receiver.all().map { it.linkId })
            assertTrue(receiver.pruningCoverage().isEmpty())
        }

        // Staged link sidecar context was retained outside restored-extras before cleanup.
        val retainedFile = preserved.preservedStagedLinkSidecar
        assertTrue("Staged link sidecar should be retained for retry after export", retainedFile != null && retainedFile.isFile)

        // Once the wearer exports the local row, retrying restore from the retained sidecar succeeds cleanly!
        SqliteLinkLedger(ctx).use { receiver ->
            receiver.recordExportReceipts(listOf(localRow.toExportReceipt(exportedAtMs = 10_000L, exportId = "exp-after-refusal")))
            val retryRes = receiver.restoreFrom(retainedFile!!, nowMs = 11_000L, operationId = "op-retry-retained")
            assertTrue(retryRes is LinkRestoreResult.Imported)
            assertEquals(listOf("from-backup"), receiver.all().map { it.linkId })
        }
        retainedFile?.delete()
        clearLedger()
    }

    @Test fun dataBackupAndForgeBackupPreserveLinkSidecarRefusalDetail() {
        val ctx = RuntimeEnvironment.getApplication()
        clearLedger()
        CoreBackup.pendingLinkSidecarFile(ctx).delete()

        val backupDir = tmp.newFolder("backup-stage-propagate")
        val extras = File(backupDir, "restored-extras").apply { mkdirs() }
        SqliteLinkLedger(ctx).use { sender ->
            sender.upsert(link("from-backup", 1_000L))
            CoreBackup.stageExportSidecars(ctx, extras)
        }

        clearLedger()
        SqliteLinkLedger(ctx).use { receiver ->
            receiver.upsert(link("local-unexp-1", 8_000L))
            receiver.upsert(link("local-unexp-2", 9_000L))
        }

        val coreResult = CoreBackup.finalizeImport(ctx, backupDir, CoreBackup.Result.Imported)
        val preserved = coreResult as CoreBackup.Result.ImportedWithLinkSidecarPreserved

        // 1. DataBackup.mapImportResult preserves refusal outcome, retained sidecar, and user-facing reason.
        val dataResult = DataBackup.mapImportResult(coreResult) as DataBackup.ImportResult.NeedsRestart
        assertEquals(preserved.linkSidecarRestoreOutcome, dataResult.linkSidecarRefused)
        assertEquals(2, dataResult.linkSidecarRefused?.unexportedRowCount)
        assertEquals(8_000L, dataResult.linkSidecarRefused?.oldestUnexportedTsMs)
        assertEquals(preserved.preservedStagedLinkSidecar, dataResult.preservedStagedLinkSidecar)
        assertNotNull(dataResult.refusalReason)
        assertTrue(dataResult.refusalReason!!.contains("2 unexported records"))

        val cleanDataResult = DataBackup.mapImportResult(CoreBackup.Result.Imported) as DataBackup.ImportResult.NeedsRestart
        assertNull(cleanDataResult.linkSidecarRefused)
        assertNull(cleanDataResult.preservedStagedLinkSidecar)
        assertNull(cleanDataResult.refusalReason)

        preserved.preservedStagedLinkSidecar?.delete()
        clearLedger()
    }

    @Test fun biohackSidecarIsSnapshottedConsistentlyViaVacuumInto() {
        val ctx = RuntimeEnvironment.getApplication()
        val liveFile = ctx.getDatabasePath(com.noop.biohack.SqliteBiohackStore.DEFAULT_DB_NAME)
        val extras = tmp.newFolder("biohack-export-extras")

        val store = com.noop.biohack.BiohackStoreProvider.get(ctx)
        store.clearAll()
        val compound = com.noop.biohack.StackCompound(
            id = "p2c_creatine",
            name = "Creatine Test",
            defaultDoseMg = 5000.0,
            halfLifeHours = 3.0,
            timingLabel = "Post-workout",
        )
        store.upsertStackCompound(compound)
        store.saveMetabolicLog(
            com.noop.biohack.MetabolicDayLog(
                date = "2026-11-30",
                lastMealEpochSec = 1_796_000_000L,
                bedtimeEpochSec = 1_796_014_400L,
                notes = "p2c vacuum snapshot test",
            ),
        )
        assertTrue("live biohack sqlite must exist", liveFile.isFile && liveFile.length() > 0L)

        // Stage export sidecars while SqliteBiohackStore remains open.
        CoreBackup.stageExportSidecars(ctx, extras)
        val staged = File(extras, com.noop.biohack.SqliteBiohackStore.DEFAULT_DB_NAME)
        assertTrue("staged biohack snapshot must exist", staged.isFile && staged.length() >= 16L)
        assertEquals(
            "SQLite format 3",
            staged.readBytes().copyOfRange(0, 15).toString(Charsets.US_ASCII),
        )
        assertFalse("standalone VACUUM INTO snapshot has no -wal sidecar", File("${staged.path}-wal").exists())

        // Verify staged SQLite passes PRAGMA quick_check and holds the exact committed rows.
        android.database.sqlite.SQLiteDatabase.openDatabase(
            staged.absolutePath,
            null,
            android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
        ).use { db ->
            db.rawQuery("PRAGMA quick_check(1)", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("ok", c.getString(0))
            }
            db.rawQuery("SELECT COUNT(*) FROM stack_items WHERE id = ?", arrayOf("p2c_creatine")).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1, c.getInt(0))
            }
            db.rawQuery("SELECT COUNT(*) FROM metabolic_logs WHERE id = ?", arrayOf("2026-11-30")).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1, c.getInt(0))
            }
        }
        store.clearAll()
    }

    @Test fun biohackSnapshotHandlesPreExistingFileSingleQuotePathAndApi26Fallback() {
        val ctx = RuntimeEnvironment.getApplication()
        val dbName = "biohack_p2c_${java.util.UUID.randomUUID()}.sqlite"
        val liveFile = ctx.getDatabasePath(dbName)
        val store = com.noop.biohack.SqliteBiohackStore(ctx, dbName)
        try {
            store.upsertStackCompound(
                com.noop.biohack.StackCompound(
                    id = "mag_quote_test",
                    name = "Mg Glycinate",
                    defaultDoseMg = 300.0,
                    halfLifeHours = 4.0,
                    timingLabel = "Bedtime",
                ),
            )
            assertTrue(liveFile.isFile && liveFile.length() > 0L)

            fun assertValidBiohackSnapshot(file: File) {
                assertTrue("snapshot must exist: ${file.path}", file.isFile && file.length() >= 16L)
                android.database.sqlite.SQLiteDatabase.openDatabase(
                    file.absolutePath,
                    null,
                    android.database.sqlite.SQLiteDatabase.OPEN_READONLY,
                ).use { db ->
                    db.rawQuery("PRAGMA quick_check(1)", null).use { c ->
                        assertTrue(c.moveToFirst())
                        assertEquals("ok", c.getString(0))
                    }
                    db.rawQuery("SELECT COUNT(*) FROM stack_items WHERE id = ?", arrayOf("mag_quote_test")).use { c ->
                        assertTrue(c.moveToFirst())
                        assertEquals(1, c.getInt(0))
                    }
                }
            }

            // 1. Pre-existing staged file is cleanly deleted & overwritten via VACUUM INTO.
            val preExisting = File(tmp.newFolder("preexisting"), "goose_biohack.sqlite")
            preExisting.writeText("stale-non-sqlite-garbage")
            assertTrue(store.snapshotTo(preExisting))
            assertValidBiohackSnapshot(preExisting)

            // 2. Destination path containing a single quote succeeds cleanly via parameter binding.
            val quotedDir = tmp.newFolder("owner's backup")
            val quotedStaged = File(quotedDir, "goose_biohack.sqlite")
            assertTrue(store.snapshotTo(quotedStaged))
            assertValidBiohackSnapshot(quotedStaged)

            // 3. API 26-29 fallback (PRAGMA wal_checkpoint(TRUNCATE) + copyTo under lock) succeeds cleanly.
            store.forceLegacySnapshotFallback = true
            val legacyStaged = File(tmp.newFolder("legacy-api26"), "goose_biohack.sqlite")
            assertTrue(store.snapshotTo(legacyStaged))
            assertValidBiohackSnapshot(legacyStaged)
            store.forceLegacySnapshotFallback = false

            // 4. Direct CoreBackup.snapshotSqliteFileViaVacuumInto covers both VACUUM INTO and legacy fallback.
            val directVacuum = File(tmp.newFolder("direct-vacuum"), "goose_biohack.sqlite")
            assertTrue(CoreBackup.snapshotSqliteFileViaVacuumInto(liveFile, directVacuum, forceLegacyFallback = false))
            assertValidBiohackSnapshot(directVacuum)

            val directLegacy = File(tmp.newFolder("direct-legacy"), "goose_biohack.sqlite")
            assertTrue(CoreBackup.snapshotSqliteFileViaVacuumInto(liveFile, directLegacy, forceLegacyFallback = true))
            assertValidBiohackSnapshot(directLegacy)
        } finally {
            store.close()
            for (suffix in listOf("", "-wal", "-shm", "-journal")) File(liveFile.path + suffix).delete()
        }
    }
}
