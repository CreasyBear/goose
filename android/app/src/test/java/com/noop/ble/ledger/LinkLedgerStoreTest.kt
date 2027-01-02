package com.noop.ble.ledger

import android.app.Application
import com.noop.protocol.PacketStreamKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * Storage, durability across reopen, idempotent MAC/serial redaction, and canonical JSON round-trip
 * tests for [SqliteLinkLedger] and [InMemoryLinkLedger] (issues #89-#91).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class LinkLedgerStoreTest {

    private fun freshSqlite(): Pair<String, SqliteLinkLedger> {
        val dbName = "test_link_ledger_${UUID.randomUUID()}.db"
        return dbName to SqliteLinkLedger(RuntimeEnvironment.getApplication(), dbName)
    }

    private fun runAgainstBoth(block: (LinkLedgerStore) -> Unit) {
        val (_, sqlite) = freshSqlite()
        try {
            block(sqlite)
        } finally {
            sqlite.close()
        }
        block(InMemoryLinkLedger())
    }

    private fun sampleRecord(
        linkId: String = "link-1",
        startedAtMs: Long = 1_800_000_000_000L,
        deviceId: String = "DE:AD:BE:EF:12:34",
    ) = LinkLedgerRecord(
        linkId = linkId,
        startedAtMs = startedAtMs,
        endedAtMs = startedAtMs + 45_000L,
        redactedDeviceId = deviceId,
        firmwareVersion = "50.41.1.0",
        hardwareFamily = "whoop5",
        bondState = "BOND_BONDED_ENCRYPTED",
        helloShapeBytes = 107,
        clockOffsetMs = -84L,
        clockRttMs = 190L,
        clockStatus = ClockOffsetReason.VALID,
        historyServed = true,
        historyRecords = 128,
        rrUnitRatio = 1.000412,
        rrUnitVerdict = RrUnitVerdict.MS_1000,
        rrWindowMs = 300_000L,
        rrBeatCount = 300,
        packetTypeCounts = mapOf("STD_HR_2A37" to 45, "COMMAND_RESPONSE" to 4, "HISTORICAL_DATA" to 128),
        disconnectReason = "intentional",
        gapCount = 0,
    )

    @Test
    fun upsertFindAllRecentAndRedactedExportMatchAcrossStores() = runAgainstBoth { store ->
        val r1 = store.upsert(sampleRecord("link-a", startedAtMs = 1000L, deviceId = "AA:BB:CC:DD:EE:FF"))
        val r2 = store.upsert(sampleRecord("link-b", startedAtMs = 2000L, deviceId = "WHOOP 5AM987654"))

        assertEquals(2, store.count())
        assertEquals("AA:XX:XX:XX:XX:FF", r1.redactedDeviceId)
        assertEquals("WHOOP <serial>", r2.redactedDeviceId)
        assertEquals(r1, store.findById("link-a"))
        assertEquals(r2, store.findById("link-b"))
        assertNull(store.findById("missing"))

        // all() is ascending by (startedAtMs, linkId); recent() is descending.
        assertEquals(listOf("link-a", "link-b"), store.all().map { it.linkId })
        assertEquals(listOf("link-b"), store.recent(1).map { it.linkId })

        val json = store.exportRedactedJson()
        assertTrue(LinkLedgerRedactor.findPiiLeaks(json).isEmpty())
        assertFalse(json.contains("AA:BB:CC:DD:EE:FF"))
        assertFalse(json.contains("5AM987654"))

        // The device key is internal and never exported; a parsed record derives one from the display id.
        assertFalse(json.contains("dev_"))
        assertTrue(json.contains("\"format\": \"goose-link-ledger-v2\""))
        val parsed = LinkLedgerExport.fromJson(json)
        assertEquals(store.all().map { it.copy(deviceKey = LinkDeviceKey.of(it.redactedDeviceId)) }, parsed)
        assertEquals(json, LinkLedgerExport.toRedactedJson(parsed))
    }

    @Test
    fun identityColumnsRoundTripAndTheSerialIsNeverMoreThanThreeCharacters() = runAgainstBoth { store ->
        val saved = store.upsert(
            sampleRecord("link-id", startedAtMs = 7000L).copy(
                helloState = LinkIdentity.HELLO_UNKNOWN_SHAPE,
                helloHexWindow = "01520300000080a44b6b00000000",
                helloShapeBytes = 109,
                fwSource = LinkIdentity.FW_SOURCE_DIS,
                advertisedNameChanged = true,
                bondRefusal = LinkIdentity.BOND_REFUSAL_SMP_AUTH,
                disState = LinkIdentity.DIS_COMPLETE,
                disReadBond = LinkIdentity.DIS_READ_UNBONDED,
                disModel = "MG",
                disHwRev = "WS50_r03",
                disFwRev = "50.41.1.0",
                disSerialPrefix = "5AM1234567",
                variant = "MG",
            ),
        )
        assertEquals("5AM", saved.disSerialPrefix)
        val loaded = store.findById("link-id")!!
        assertEquals(saved, loaded)
        assertEquals("5AM", loaded.disSerialPrefix)
        assertEquals("unknown_shape", loaded.helloState)
        assertEquals(true, loaded.advertisedNameChanged)
        val json = store.exportRedactedJson()
        assertFalse(json.contains("5AM1234567"))
        assertTrue(LinkLedgerRedactor.findPiiLeaks(json).isEmpty())
    }

    @Test
    fun twoAddressesSharingFirstAndLastOctetsKeepDistinctDeviceKeys() {
        val a = LinkSessionAccumulator("link-a", 1000L, deviceId = "AA:11:22:33:44:FF", hardwareFamily = "whoop5")
        val b = LinkSessionAccumulator("link-b", 2000L, deviceId = "AA:55:66:77:88:FF", hardwareFamily = "whoop5")
        // The display mask is the same string for both, which is exactly why it is not the key.
        assertEquals(a.snapshot().redactedDeviceId, b.snapshot().redactedDeviceId)
        assertTrue(a.deviceKey != b.deviceKey)
        assertTrue(a.deviceKey.matches(Regex("dev_[0-9a-f]{16}")))
        // Case and padding do not fork one strap into two.
        assertEquals(LinkDeviceKey.of("aa:11:22:33:44:ff "), a.deviceKey)
        assertFalse(a.deviceKey.contains("11"  + ":"))
    }

    @Test
    fun firmwareChangedFromIsSetOnceAndSurvivesLaterUpserts() = runAgainstBoth { store ->
        store.upsert(sampleRecord("link-1", startedAtMs = 5000L).copy(endedAtMs = null, disconnectReason = null))
        assertTrue(store.setFirmwareChangedFromOnce("link-1", "50.41.1.0"))
        assertFalse("a second change on the same link is ignored", store.setFirmwareChangedFromOnce("link-1", "49.0.0.0"))
        // The end-of-link upsert was snapshotted without the change: it must not erase it.
        val ended = store.upsert(sampleRecord("link-1", startedAtMs = 5000L).copy(firmwareChangedFrom = null))
        assertEquals("50.41.1.0", ended.firmwareChangedFrom)
        assertEquals("50.41.1.0", store.findById("link-1")?.firmwareChangedFrom)
        assertFalse(store.setFirmwareChangedFromOnce("no-such-link", "1.0.0.0"))
    }

    @Test
    fun orphanOpenRowsCloseAsProcessDeathAndClosedRowsAreUntouched() = runAgainstBoth { store ->
        store.upsert(sampleRecord("open", startedAtMs = 1000L).copy(endedAtMs = null, disconnectReason = null))
        val closed = store.upsert(sampleRecord("closed", startedAtMs = 2000L))
        assertEquals(1, store.closeOrphans())
        val orphan = store.findById("open")!!
        assertEquals(1000L, orphan.endedAtMs)   // nothing later is known, so it ends where it started
        assertEquals("process-death", orphan.disconnectReason)
        assertEquals(closed, store.findById("closed"))
        assertEquals(0, store.closeOrphans())
    }

    @Test
    fun v1DatabaseUpgradesInPlaceKeepingItsRowsAndDropsTheLegacyCapabilityFile() {
        val ctx = RuntimeEnvironment.getApplication()
        val dbName = "test_link_ledger_v1_${UUID.randomUUID()}.db"
        // A schema-v1 file exactly as the previous release wrote it, with one finished link.
        ctx.openOrCreateDatabase(dbName, 0, null).use { db ->
            db.execSQL(
                """
                CREATE TABLE linkLedger (
                    linkId TEXT PRIMARY KEY NOT NULL, startedAtMs INTEGER NOT NULL, endedAtMs INTEGER,
                    redactedDeviceId TEXT NOT NULL, firmwareVersion TEXT, hardwareFamily TEXT NOT NULL,
                    bondState TEXT NOT NULL, helloShapeBytes INTEGER, clockOffsetMs INTEGER, clockRttMs INTEGER,
                    historyServed INTEGER NOT NULL DEFAULT 0, historyRecords INTEGER NOT NULL DEFAULT 0,
                    rrUnitRatio REAL, rrUnitVerdict TEXT, packetTypeCountsJson TEXT NOT NULL DEFAULT '{}',
                    disconnectReason TEXT, gapCount INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent(),
            )
            // A pre-existing additive column must not prevent the rest of the upgrade.
            db.execSQL("ALTER TABLE linkLedger ADD COLUMN deviceKey TEXT")
            db.execSQL(
                "INSERT INTO linkLedger (linkId, startedAtMs, endedAtMs, redactedDeviceId, firmwareVersion, hardwareFamily, " +
                    "bondState, helloShapeBytes, historyServed, historyRecords, packetTypeCountsJson, disconnectReason, gapCount) " +
                    "VALUES ('old-link', 1000, 2000, 'AA:XX:XX:XX:XX:FF', '50.41.1.0', 'whoop5', 'BOND_BONDED_ENCRYPTED', 107, 1, 9, " +
                    "'{\"STD_HR_2A37\":4}', 'intentional', 1)",
            )
            db.version = 1
        }
        ctx.openOrCreateDatabase(LinkLedgerDb.LEGACY_CAPABILITY_DB_NAME, 0, null).close()
        assertTrue(ctx.getDatabasePath(LinkLedgerDb.LEGACY_CAPABILITY_DB_NAME).exists())

        val ledger = SqliteLinkLedger(ctx, dbName)
        try {
            val old = ledger.findById("old-link")!!
            assertEquals("50.41.1.0", old.firmwareVersion)
            assertEquals(107, old.helloShapeBytes)
            assertEquals(9, old.historyRecords)
            assertEquals(mapOf("STD_HR_2A37" to 4), old.packetTypeCounts)
            assertEquals("intentional", old.disconnectReason)
            // v2 columns read back as their defaults on a row that predates them.
            assertEquals(LinkIdentity.HELLO_NONE, old.helloState)
            assertEquals(LinkIdentity.FW_SOURCE_NONE, old.fwSource)
            assertEquals(LinkIdentity.DIS_NOT_ATTEMPTED, old.disState)
            assertEquals(LinkIdentity.VARIANT_UNRESOLVED, old.variant)
            assertNull(old.firmwareChangedFrom)
            assertEquals(LinkDeviceKey.of("AA:XX:XX:XX:XX:FF"), old.deviceKey)

            // And the upgraded file takes v2 rows and capability rows.
            ledger.upsert(sampleRecord("new-link", startedAtMs = 3000L).copy(variant = "MG", helloState = "decoded"))
            assertEquals(2, ledger.count())
            val caps = SqliteFirmwareCapabilityStore(ledger)
            caps.recordObservation(
                FirmwareCapabilityObservation(
                    deviceKey = "dev_0000000000000001", redactedDeviceId = "AA:XX:XX:XX:XX:FF",
                    fwSource = LinkIdentity.FW_SOURCE_HELLO, firmwareVersion = "50.41.1.0",
                    hardwareFamily = "whoop5", observedAtMs = 3000L,
                ),
            )
            assertEquals(1, caps.all().size)
            assertEquals(5, ledger.db.readableDatabase.version)
            // v3/v4/v5: the old row has no inventory, time-base, or stream-arm fields, and none are invented for it.
            assertEquals(PacketInventory.EMPTY, old.packetInventory)
            assertNull(old.clockStatus)
            assertNull(old.rrWindowMs)
            assertNull(old.rrBeatCount)
            assertEquals(StreamArmLog.EMPTY, old.streamArm)
        } finally {
            ledger.close()
        }
        assertFalse("legacy capability file is deleted", ctx.getDatabasePath(LinkLedgerDb.LEGACY_CAPABILITY_DB_NAME).exists())
    }

    private val inventory = PacketInventory(
        types = mapOf(40 to PacketSeen(1201L, 1_800_000_100_500L, 1_800_000_160_000L), 99 to PacketSeen(2L, 1_800_000_120_000L, 1_800_000_121_000L)),
        streams = mapOf(PacketStreamKey(43, 17) to PacketSeen(60L, 1_800_000_110_000L, 1_800_000_140_000L)),
        overflow = PacketSeen(3L, 1_800_000_125_000L, 1_800_000_126_000L),
    )

    @Test
    fun packetInventoryRoundTripsIdenticallyInBothStoresAndThroughTheExport() = runAgainstBoth { store ->
        val saved = store.upsert(sampleRecord("link-inv", startedAtMs = 1_800_000_100_000L).copy(packetInventory = inventory))
        assertEquals(inventory, saved.packetInventory)
        val loaded = store.findById("link-inv")!!
        assertEquals(saved, loaded)
        // The name-keyed counters are a separate cell with their old shape.
        assertEquals(mapOf("STD_HR_2A37" to 45, "COMMAND_RESPONSE" to 4, "HISTORICAL_DATA" to 128), loaded.packetTypeCounts)
        val json = store.exportRedactedJson()
        assertTrue(json.contains("\"unknown_types\":[99]"))
        assertEquals(listOf(loaded.copy(deviceKey = LinkDeviceKey.of(loaded.redactedDeviceId))), LinkLedgerExport.fromJson(json))
        assertEquals(json, LinkLedgerExport.toRedactedJson(LinkLedgerExport.fromJson(json)))
    }

    @Test
    fun closingOrphansLeavesTheirInventoryAlone() = runAgainstBoth { store ->
        store.upsert(sampleRecord("open", startedAtMs = 1000L).copy(endedAtMs = null, disconnectReason = null, packetInventory = inventory))
        assertEquals(1, store.closeOrphans())
        val orphan = store.findById("open")!!
        assertEquals(1_800_000_160_000L, orphan.endedAtMs)
        assertEquals("process-death", orphan.disconnectReason)
        assertEquals(inventory, orphan.packetInventory)
        assertEquals(orphan.endedAtMs, LinkLedgerExport.fromJson(store.exportRedactedJson()).single().endedAtMs)
    }

    /** A schema-v2 file as W1.2 wrote it: v1 columns, the identity columns and the capability table. */
    private fun createV2Image(db: android.database.sqlite.SQLiteDatabase, counts: String) {
        db.execSQL(
            "CREATE TABLE linkLedger (linkId TEXT PRIMARY KEY NOT NULL, startedAtMs INTEGER NOT NULL, endedAtMs INTEGER, " +
                "redactedDeviceId TEXT NOT NULL, firmwareVersion TEXT, hardwareFamily TEXT NOT NULL, bondState TEXT NOT NULL, " +
                "helloShapeBytes INTEGER, clockOffsetMs INTEGER, clockRttMs INTEGER, historyServed INTEGER NOT NULL DEFAULT 0, " +
                "historyRecords INTEGER NOT NULL DEFAULT 0, rrUnitRatio REAL, rrUnitVerdict TEXT, " +
                "packetTypeCountsJson TEXT NOT NULL DEFAULT '{}', disconnectReason TEXT, gapCount INTEGER NOT NULL DEFAULT 0)",
        )
        for ((column, type) in LinkLedgerDb.V2_LINK_COLUMNS) db.execSQL("ALTER TABLE linkLedger ADD COLUMN $column $type")
        db.execSQL(
            "CREATE TABLE firmwareCapability (deviceKey TEXT NOT NULL, fwSource TEXT NOT NULL, firmwareVersion TEXT NOT NULL, " +
                "redactedDeviceId TEXT NOT NULL, hardwareFamily TEXT NOT NULL, firstSeenAtMs INTEGER NOT NULL, lastSeenAtMs INTEGER NOT NULL, " +
                "helloShapeBytes INTEGER, observedLinkCount INTEGER NOT NULL DEFAULT 0, rrUnitVerdict TEXT, " +
                "liveHrServed TEXT NOT NULL DEFAULT 'unknown', historyServed TEXT NOT NULL DEFAULT 'unknown', " +
                "helloDecoded TEXT NOT NULL DEFAULT 'unknown', encryptedBond TEXT NOT NULL DEFAULT 'unknown', " +
                "clockReadback TEXT NOT NULL DEFAULT 'unknown', certificateEventsSeen TEXT NOT NULL DEFAULT 'unknown', " +
                "evidenceJson TEXT NOT NULL DEFAULT '{}', PRIMARY KEY (deviceKey, fwSource, firmwareVersion))",
        )
        db.execSQL(
            "INSERT INTO linkLedger (linkId, startedAtMs, endedAtMs, redactedDeviceId, firmwareVersion, hardwareFamily, bondState, " +
                "packetTypeCountsJson, disconnectReason, helloState, fwSource, variant) VALUES " +
                "('w12-link', 1000, 2000, 'AA:XX:XX:XX:XX:FF', '50.41.1.0', 'whoop5', 'BOND_BONDED_ENCRYPTED', '$counts', 'intentional', 'decoded', 'hello', 'MG')",
        )
        db.execSQL(
            "INSERT INTO firmwareCapability (deviceKey, fwSource, firmwareVersion, redactedDeviceId, hardwareFamily, firstSeenAtMs, lastSeenAtMs, " +
                "observedLinkCount, liveHrServed) VALUES ('dev_0000000000000001', 'hello', '50.41.1.0', 'AA:XX:XX:XX:XX:FF', 'whoop5', 1000, 2000, 1, 'yes')",
        )
        db.version = 2
    }

    @Test
    fun v2DatabaseUpgradesToV5KeepingEveryLegacyCountAndInventingNothing() {
        val ctx = RuntimeEnvironment.getApplication()
        val dbName = "test_link_ledger_v2_${UUID.randomUUID()}.db"
        // Includes a digit key, as a hand-edited or early row might: it stays a legacy count, with no time.
        val legacy = "{\"40\":12,\"COMMAND_RESPONSE\":4,\"METADATA\":2,\"STD_HR_2A37\":5}"
        ctx.openOrCreateDatabase(dbName, 0, null).use { createV2Image(it, legacy) }
        val ledger = SqliteLinkLedger(ctx, dbName)
        try {
            assertEquals(5, ledger.db.readableDatabase.version)
            val old = ledger.findById("w12-link")!!
            assertEquals(mapOf("40" to 12, "COMMAND_RESPONSE" to 4, "METADATA" to 2, "STD_HR_2A37" to 5), old.packetTypeCounts)
            assertEquals("no inventory, no time, no raw id is made up for a W1.2 row", PacketInventory.EMPTY, old.packetInventory)
            assertEquals("decoded", old.helloState)
            assertEquals("MG", old.variant)
            // The raw cell took the column default.
            ledger.db.readableDatabase.rawQuery("SELECT packetInventoryJson, packetTypeCountsJson FROM linkLedger", null).use {
                it.moveToFirst()
                assertEquals("{}", it.getString(0))
                assertEquals(legacy, it.getString(1))
            }
            // Capability rows and the W1.2 evidence rule are unchanged.
            val caps = SqliteFirmwareCapabilityStore(ledger)
            assertEquals(TriState.YES, caps.find("dev_0000000000000001", "hello", "50.41.1.0")!!.liveHrServed)
            // Running the upgrade against an already-upgraded file is a no-op.
            ledger.close()
            SqliteLinkLedger(ctx, dbName).use { again -> assertEquals(old, again.findById("w12-link")) }
            // And the upgraded file takes v3 rows.
            SqliteLinkLedger(ctx, dbName).use { again ->
                val saved = again.upsert(sampleRecord("w13-link", startedAtMs = 3000L).copy(packetInventory = inventory))
                assertEquals(saved, again.findById("w13-link"))
                assertEquals(old, again.findById("w12-link"))
            }
        } finally {
            ledger.close()
        }
    }

    @Test
    fun oneMalformedInventoryCellDegradesOnlyItsOwnRow() {
        val (_, ledger) = freshSqlite()
        try {
            val good = ledger.upsert(sampleRecord("good", startedAtMs = 1000L).copy(packetInventory = inventory))
            val bad = ledger.upsert(sampleRecord("bad", startedAtMs = 2000L).copy(packetInventory = inventory))
            for (cell in listOf("garbage", "[1,2]", "{\"t\":{\"40\":{\"n\":-1,\"f\":1,\"l\":2}}}", "")) {
                ledger.db.writableDatabase.execSQL("UPDATE linkLedger SET packetInventoryJson = ? WHERE linkId = 'bad'", arrayOf(cell))
                assertEquals(listOf(bad.copy(packetInventory = PacketInventory.EMPTY), good), ledger.recent(10))
                assertEquals(listOf(good, bad.copy(packetInventory = PacketInventory.EMPTY)), ledger.all())
                assertEquals(PacketInventory.EMPTY, ledger.findById("bad")!!.packetInventory)
                assertTrue(ledger.exportRedactedJson().contains("\"record_count\": 2"))
            }
        } finally {
            ledger.close()
        }
    }

    @Test
    fun writesUseWalWithFullSync() {
        val (_, ledger) = freshSqlite()
        try {
            ledger.upsert(sampleRecord("link-1"))
            val db = ledger.db.writableDatabase
            assertEquals("wal", db.rawQuery("PRAGMA journal_mode", null).use { it.moveToFirst(); it.getString(0) }.lowercase())
            // Asked inside a transaction, so the answer comes from the connection that commits writes.
            db.beginTransaction()
            val synchronous = try {
                db.rawQuery("PRAGMA synchronous", null).use { it.moveToFirst(); it.getInt(0) }
            } finally {
                db.endTransaction()
            }
            assertEquals("2 = FULL", 2, synchronous)
        } finally {
            ledger.close()
        }
    }

    @Test
    fun upsertReplacesExistingLinkIdCleanly() = runAgainstBoth { store ->
        store.upsert(sampleRecord("link-1", startedAtMs = 5000L).copy(endedAtMs = null, disconnectReason = null))
        val updated = store.upsert(
            sampleRecord("link-1", startedAtMs = 5000L).copy(
                endedAtMs = 9000L,
                disconnectReason = "status=19",
                gapCount = 2,
            ),
        )
        assertEquals(1, store.count())
        val loaded = store.findById("link-1")
        assertEquals(updated, loaded)
        assertEquals("status=19", loaded?.disconnectReason)
        assertEquals(2, loaded?.gapCount)
    }

    @Test
    fun sqliteLedgerPersistsAcrossCloseAndReopen() {
        val ctx = RuntimeEnvironment.getApplication()
        val (dbName, first) = freshSqlite()
        val saved = first.upsert(sampleRecord("durable-link", startedAtMs = 1_800_000_000_000L))
        first.close()

        val reopened = SqliteLinkLedger(ctx, dbName)
        try {
            val loaded = reopened.findById("durable-link")
            assertNotNull(loaded)
            assertEquals(saved, loaded)
            assertEquals(firstJsonOf(saved), reopened.exportRedactedJson())
        } finally {
            reopened.close()
        }
    }

    private fun firstJsonOf(record: LinkLedgerRecord): String =
        LinkLedgerExport.toRedactedJson(listOf(record))

    @Test
    fun redactorStripsMacAndSerialIdempotently() {
        val inputs = listOf(
            "aa:bb:cc:dd:ee:ff",
            "11-22-33-44-55-66",
            "WHOOP 5AM123456",
            "WHOOP 4A9876543",
            "whoop-5AM123456",
            "oura-A1B2C3D4",
            "serial=5AM998877",
            "bare 5AM1234567 and 4A1122334",
            "dev AA:BB:CC:DD:EE:FF WHOOP 4A1234567 serial=BB5AP9999",
        )
        for (input in inputs) {
            val once = LinkLedgerRedactor.redact(input)
            val twice = LinkLedgerRedactor.redact(once)
            assertEquals("Redaction must be idempotent for '$input'", once, twice)
            assertTrue("Leaks remained in '$once'", LinkLedgerRedactor.findPiiLeaks(once).isEmpty())
        }
        assertEquals("AA:XX:XX:XX:XX:FF", LinkLedgerRedactor.redact("aa:bb:cc:dd:ee:ff"))
        assertEquals("11-XX-XX-XX-XX-66", LinkLedgerRedactor.redact("11-22-33-44-55-66"))
        assertEquals("WHOOP <serial>", LinkLedgerRedactor.redact("WHOOP 5AM123456"))
    }

    @Test
    fun v4TimeBaseColumnsRoundTripAndEnforceAllOrNoneRrInvariant() = runAgainstBoth { store ->
        val valid = store.upsert(
            sampleRecord("link-v4-valid", startedAtMs = 1_800_000_010_000L).copy(
                clockOffsetMs = 1_700L,
                clockRttMs = 42L,
                clockStatus = ClockOffsetReason.VALID,
                rrUnitRatio = 0.976,
                rrUnitVerdict = RrUnitVerdict.INCONCLUSIVE,
                rrWindowMs = 300_000L,
                rrBeatCount = 300,
            ),
        )
        assertEquals(valid, store.findById("link-v4-valid"))
        val sentinel = store.upsert(
            sampleRecord("link-v4-zero", startedAtMs = 1_800_000_020_000L).copy(
                clockOffsetMs = null,
                clockRttMs = 55L,
                clockStatus = ClockOffsetReason.SENTINEL_ZERO_CLOCK,
                // Partial R-R (ratio without windowMs) and negative beat count must be wiped to all-null.
                rrUnitRatio = 1.0,
                rrUnitVerdict = RrUnitVerdict.MS_1000,
                rrWindowMs = -10L,
                rrBeatCount = -1,
            ),
        )
        assertNull(sentinel.clockOffsetMs)
        assertEquals(55L, sentinel.clockRttMs)
        assertEquals(ClockOffsetReason.SENTINEL_ZERO_CLOCK, sentinel.clockStatus)
        assertNull(sentinel.rrUnitRatio)
        assertNull(sentinel.rrUnitVerdict)
        assertNull(sentinel.rrWindowMs)
        assertNull(sentinel.rrBeatCount)
        assertEquals(sentinel, store.findById("link-v4-zero"))

        val json = store.exportRedactedJson()
        assertTrue(json.contains("\"clock_status\": \"sentinel_zero_clock\""))
        assertTrue(json.contains("\"rr_window_ms\": 300000"))
        assertTrue(json.contains("\"rr_beat_count\": 300"))
        val parsed = LinkLedgerExport.fromJson(json)
        assertEquals(store.all().map { it.copy(deviceKey = LinkDeviceKey.of(it.redactedDeviceId)) }, parsed)
        assertEquals(json, LinkLedgerExport.toRedactedJson(parsed))
    }

    @Test
    fun v3DatabaseUpgradesToV5AndRestoreFromV2AndV3BackupsSucceeds() {
        val ctx = RuntimeEnvironment.getApplication()
        val v3Name = "test_link_ledger_v3_${UUID.randomUUID()}.db"
        ctx.openOrCreateDatabase(v3Name, 0, null).use { db ->
            createV2Image(db, "{\"COMMAND_RESPONSE\":2}")
            db.execSQL("ALTER TABLE linkLedger ADD COLUMN packetInventoryJson TEXT NOT NULL DEFAULT '{}'")
            db.version = 3
        }
        val upgraded = SqliteLinkLedger(ctx, v3Name)
        try {
            assertEquals(5, upgraded.db.readableDatabase.version)
            val old = upgraded.findById("w12-link")!!
            assertNull(old.clockStatus)
            assertNull(old.rrWindowMs)
            assertNull(old.rrBeatCount)
            assertEquals(mapOf("COMMAND_RESPONSE" to 2), old.packetTypeCounts)
            assertEquals(StreamArmLog.EMPTY, old.streamArm)
        } finally {
            upgraded.close()
        }

        // Restore v2 and v3 sidecars directly into a v5 database via restoreFrom().
        for (backupVersion in listOf(2, 3)) {
            val backupFile = java.io.File(ctx.cacheDir, "backup_v${backupVersion}_${UUID.randomUUID()}.db")
            android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(backupFile, null).use { db ->
                createV2Image(db, "{\"STD_HR_2A37\":7}")
                if (backupVersion == 3) {
                    db.execSQL("ALTER TABLE linkLedger ADD COLUMN packetInventoryJson TEXT NOT NULL DEFAULT '{}'")
                }
                db.version = backupVersion
            }
            val (_, target) = freshSqlite()
            try {
                val existing = target.upsert(sampleRecord("receiver-v5", startedAtMs = 9_000L))
                // Without an export receipt, restore refuses to silently overwrite unexported local rows (W6.3 L10).
                assertTrue(target.restoreFrom(backupFile) is LinkRestoreResult.RefusedUnexportedLocalData)
                assertEquals(listOf("receiver-v5"), target.all().map { it.linkId })

                // Once exported, guarded transactional restore replaces exported local rows with coverage.
                target.recordExportReceipts(listOf(existing.toExportReceipt(exportedAtMs = 10_000L, exportId = "exp-v$backupVersion")))
                assertTrue(target.restoreFrom(backupFile, nowMs = 11_000L) is LinkRestoreResult.Imported)
                assertEquals(5, target.db.readableDatabase.version)
                val restored = target.all().single()
                assertEquals("w12-link", restored.linkId)
                assertNull(restored.clockStatus)
                assertNull(restored.rrWindowMs)
                assertNull(restored.rrBeatCount)
                assertEquals(StreamArmLog.EMPTY, restored.streamArm)
                assertEquals(1, target.pruningCoverage().size)
                // Accepts new v5 writes after restore.
                val after = target.upsert(sampleRecord("after-restore", startedAtMs = 10_000L))
                assertEquals(ClockOffsetReason.VALID, target.findById(after.linkId)?.clockStatus)
            } finally {
                target.close()
                backupFile.delete()
            }
        }
    }

    private val sampleStreamArm = StreamArmLog(
        previouslyArmed = setOf(ArmStream.REALTIME_HR, ArmStream.REALTIME_IMU),
        requests = listOf(
            ArmRequestRecord(
                ordinal = 1,
                stream = ArmStream.REALTIME_HR,
                atMs = 1_800_000_000_000L,
                packets = 20L,
                durationMs = 10_000L,
                closeReason = StreamArm.CLOSE_WINDOW,
            ),
        ),
        intervals = listOf(
            RawArmedInterval(
                ordinal = 1,
                stream = ArmStream.REALTIME_HR,
                startMs = 1_800_000_000_000L,
                endMs = 1_800_000_060_000L,
                lastObsMs = 1_800_000_059_000L,
                closeReason = StreamArm.CLOSE_DISARM,
            ),
        ),
    )

    @Test
    fun streamArmRoundTripsPrivatelyAcrossStoresAndNeverLeaksIntoRedactedExport() = runAgainstBoth { store ->
        val baseline = sampleRecord("link-stream-arm", startedAtMs = 1_800_000_000_000L)
        val baselineJson = LinkLedgerExport.toRedactedJson(listOf(baseline))

        val saved = store.upsert(baseline.copy(streamArm = sampleStreamArm))
        assertEquals(sampleStreamArm, saved.streamArm)
        val loaded = store.findById("link-stream-arm")!!
        assertEquals(saved, loaded)
        assertEquals(sampleStreamArm, loaded.streamArm)

        // Redacted share JSON stays byte-for-byte identical to the baseline row (zero interval/sleep leak).
        val exported = store.exportRedactedJson()
        assertEquals(baselineJson, exported)
        assertFalse(exported.contains("streamArm"))
        assertFalse(exported.contains("stream_arm"))
        assertFalse(exported.contains("1800000059000"))
    }

    @Test
    fun closingOrphansCensorsOpenStreamArmIntervalsUsingLastObsMsAndIgnoresUnrelatedTraffic() = runAgainstBoth { store ->
        val openLog = StreamArmLog(
            previouslyArmed = setOf(ArmStream.REALTIME_HR),
            requests = listOf(
                ArmRequestRecord(
                    ordinal = 1,
                    stream = ArmStream.REALTIME_HR,
                    atMs = 1_800_000_002_000L,
                    packets = 5L,
                    durationMs = null,
                    closeReason = null,
                ),
            ),
            intervals = listOf(
                RawArmedInterval(
                    ordinal = 1,
                    stream = ArmStream.REALTIME_HR,
                    startMs = 1_800_000_002_000L,
                    endMs = null,
                    lastObsMs = 1_800_000_012_000L,
                    closeReason = null,
                ),
            ),
        )
        // Unrelated EVENT (type 48) arrived much later at +60s; open armed interval must still close at lastObsMs (+12s).
        val unrelatedInventory = PacketInventory(
            types = mapOf(
                40 to PacketSeen(5L, 1_800_000_003_000L, 1_800_000_012_000L),
                48 to PacketSeen(1L, 1_800_000_060_000L, 1_800_000_060_000L),
            ),
        )
        store.upsert(
            sampleRecord("orphan-arm", startedAtMs = 1_800_000_000_000L).copy(
                endedAtMs = null,
                disconnectReason = null,
                packetInventory = unrelatedInventory,
                streamArm = openLog,
            ),
        )
        assertEquals(1, store.closeOrphans())
        val closed = store.findById("orphan-arm")!!
        assertEquals(1_800_000_060_000L, closed.endedAtMs)
        assertEquals(LinkIdentity.DISCONNECT_PROCESS_DEATH, closed.disconnectReason)
        val req = closed.streamArm.requests.single()
        assertEquals(10_000L, req.durationMs)
        assertEquals(StreamArm.CLOSE_PROCESS_DEATH, req.closeReason)
        val iv = closed.streamArm.intervals.single()
        assertEquals(1_800_000_012_000L, iv.endMs)
        assertEquals(StreamArm.CLOSE_PROCESS_DEATH, iv.closeReason)
        // Idempotent second call.
        assertEquals(0, store.closeOrphans())
        assertEquals(closed, store.findById("orphan-arm"))
    }

    @Test
    fun v4DatabaseUpgradesToV5WithIdempotentColumnGuardAndRestoreFromV1ThroughV5Succeeds() {
        val ctx = RuntimeEnvironment.getApplication()
        for (preAdded in listOf(false, true)) {
            val v4Name = "test_link_ledger_v4_${UUID.randomUUID()}.db"
            ctx.openOrCreateDatabase(v4Name, 0, null).use { db ->
                createV2Image(db, "{\"COMMAND_RESPONSE\":2}")
                db.execSQL("ALTER TABLE linkLedger ADD COLUMN packetInventoryJson TEXT NOT NULL DEFAULT '{}'")
                for ((col, type) in LinkLedgerDb.V4_LINK_COLUMNS) {
                    db.execSQL("ALTER TABLE linkLedger ADD COLUMN $col $type")
                }
                db.execSQL(
                    "UPDATE linkLedger SET clockStatus = 'valid', clockOffsetMs = -84, clockRttMs = 42, " +
                        "rrUnitRatio = 1.024, rrUnitVerdict = 'TICKS_1024', rrWindowMs = 300000, rrBeatCount = 300",
                )
                if (preAdded) {
                    db.execSQL("ALTER TABLE linkLedger ADD COLUMN streamArmJson TEXT NOT NULL DEFAULT '{}'")
                    db.execSQL("UPDATE linkLedger SET streamArmJson = ?", arrayOf(StreamArmCodec.encode(sampleStreamArm)))
                }
                db.version = 4
            }
            SqliteLinkLedger(ctx, v4Name).use { upgraded ->
                assertEquals(5, upgraded.db.readableDatabase.version)
                val old = upgraded.findById("w12-link")!!
                assertEquals(mapOf("COMMAND_RESPONSE" to 2), old.packetTypeCounts)
                assertEquals(ClockOffsetReason.VALID, old.clockStatus)
                assertEquals(-84L, old.clockOffsetMs)
                assertEquals(42L, old.clockRttMs)
                assertEquals(RrUnitVerdict.TICKS_1024, old.rrUnitVerdict)
                assertEquals(300_000L, old.rrWindowMs)
                assertEquals(300, old.rrBeatCount)
                assertEquals(if (preAdded) sampleStreamArm else StreamArmLog.EMPTY, old.streamArm)
                assertEquals(TriState.YES, SqliteFirmwareCapabilityStore(upgraded).all().single().liveHrServed)
                val saved = upgraded.upsert(sampleRecord("w24-new").copy(streamArm = sampleStreamArm))
                assertEquals(sampleStreamArm, upgraded.findById(saved.linkId)!!.streamArm)
            }
        }

        // 2) restoreFrom() across every historical schema version 1..5.
        for (backupVersion in 1..5) {
            val backupFile = java.io.File(ctx.cacheDir, "backup_all_v${backupVersion}_${UUID.randomUUID()}.db")
            android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(backupFile, null).use { db ->
                if (backupVersion == 1) {
                    db.execSQL(
                        "CREATE TABLE linkLedger (linkId TEXT PRIMARY KEY NOT NULL, startedAtMs INTEGER NOT NULL, endedAtMs INTEGER, " +
                            "redactedDeviceId TEXT NOT NULL, firmwareVersion TEXT, hardwareFamily TEXT NOT NULL, bondState TEXT NOT NULL, " +
                            "helloShapeBytes INTEGER, clockOffsetMs INTEGER, clockRttMs INTEGER, historyServed INTEGER NOT NULL DEFAULT 0, " +
                            "historyRecords INTEGER NOT NULL DEFAULT 0, rrUnitRatio REAL, rrUnitVerdict TEXT, " +
                            "packetTypeCountsJson TEXT NOT NULL DEFAULT '{}', disconnectReason TEXT, gapCount INTEGER NOT NULL DEFAULT 0)",
                    )
                    db.execSQL(
                        "INSERT INTO linkLedger (linkId, startedAtMs, endedAtMs, redactedDeviceId, firmwareVersion, hardwareFamily, bondState, " +
                            "packetTypeCountsJson, disconnectReason) VALUES " +
                            "('w12-link', 1000, 2000, 'AA:XX:XX:XX:XX:FF', '50.41.1.0', 'whoop5', 'BOND_BONDED_ENCRYPTED', '{\"STD_HR_2A37\":7}', 'intentional')",
                    )
                } else {
                    createV2Image(db, "{\"STD_HR_2A37\":7}")
                    if (backupVersion >= 3) {
                        db.execSQL("ALTER TABLE linkLedger ADD COLUMN packetInventoryJson TEXT NOT NULL DEFAULT '{}'")
                    }
                    if (backupVersion >= 4) {
                        for ((col, type) in LinkLedgerDb.V4_LINK_COLUMNS) {
                            db.execSQL("ALTER TABLE linkLedger ADD COLUMN $col $type")
                        }
                    }
                    if (backupVersion >= 5) {
                        db.execSQL("ALTER TABLE linkLedger ADD COLUMN streamArmJson TEXT NOT NULL DEFAULT '{}'")
                        db.execSQL(
                            "UPDATE linkLedger SET streamArmJson = ? WHERE linkId = 'w12-link'",
                            arrayOf(StreamArmCodec.encode(sampleStreamArm)),
                        )
                    }
                }
                db.version = backupVersion
            }
            val (_, target) = freshSqlite()
            try {
                val existing = target.upsert(sampleRecord("receiver-v5", startedAtMs = 9_000L))
                target.recordExportReceipts(listOf(existing.toExportReceipt(exportedAtMs = 10_000L, exportId = "exp-all-v$backupVersion")))
                assertTrue(target.restoreFrom(backupFile, nowMs = 11_000L) is LinkRestoreResult.Imported)
                assertEquals("restored v$backupVersion", 5, target.db.readableDatabase.version)
                val restored = target.all().single()
                assertEquals("w12-link", restored.linkId)
                assertEquals(mapOf("STD_HR_2A37" to 7), restored.packetTypeCounts)
                if (backupVersion > 1) assertEquals(TriState.YES, SqliteFirmwareCapabilityStore(target).all().single().liveHrServed)
                val expectedArm = if (backupVersion >= 5) sampleStreamArm else StreamArmLog.EMPTY
                assertEquals("streamArm for v$backupVersion", expectedArm, restored.streamArm)
            } finally {
                target.close()
                backupFile.delete()
            }
        }
    }

    @Test
    fun silentOrphanKeepsAcceptedArmPrivateAndCensorsAtItsStart() = runAgainstBoth { store ->
        val epoch = 1_800_000_000_000L
        val row = sampleRecord("silent", epoch).copy(endedAtMs = null, disconnectReason = null)
        val armAt = epoch + 42_123L
        val arm = RawArmedInterval(1, ArmStream.REALTIME_HR, armAt, null, armAt, null)
        store.upsert(row.copy(streamArm = StreamArmLog(intervals = listOf(arm))))
        assertEquals(1, store.closeOrphans())
        val closed = store.all().single()
        assertEquals(epoch, closed.endedAtMs)
        assertEquals(arm.copy(endMs = armAt, closeReason = StreamArm.CLOSE_PROCESS_DEATH), closed.streamArm.intervals.single())
        assertFalse(store.exportRedactedJson().contains(armAt.toString()))
        assertEquals(
            LinkLedgerExport.toRedactedJson(listOf(row.copy(endedAtMs = epoch, disconnectReason = LinkIdentity.DISCONNECT_PROCESS_DEATH))),
            store.exportRedactedJson(),
        )
    }

    @Test
    fun oneMalformedStreamArmCellDegradesOnlyItsOwnRow() {
        val (_, ledger) = freshSqlite()
        try {
            val good = ledger.upsert(sampleRecord("good-arm", startedAtMs = 1_000L).copy(streamArm = sampleStreamArm))
            ledger.upsert(sampleRecord("bad-arm", startedAtMs = 2_000L).copy(streamArm = sampleStreamArm))
            for (cell in listOf("not-json", "[1,2]", "{\"r\":[{\"o\":-1}]}", "{\"i\":[{\"o\":1,\"s\":\"bad\",\"t\":10,\"l\":10}]}", "")) {
                ledger.db.writableDatabase.execSQL("UPDATE linkLedger SET streamArmJson = ? WHERE linkId = 'bad-arm'", arrayOf(cell))
                assertEquals(StreamArmLog.EMPTY, ledger.findById("bad-arm")!!.streamArm)
                assertEquals(good, ledger.findById("good-arm"))
                assertEquals(2, ledger.all().size)
            }
        } finally {
            ledger.close()
        }
    }
}
