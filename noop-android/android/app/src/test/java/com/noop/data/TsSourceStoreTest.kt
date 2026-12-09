package com.noop.data

import com.noop.core.CoreDb
import com.noop.data.export.AcquisitionExport
import com.noop.data.export.AcquisitionRows
import com.noop.protocol.RrSourceChannel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.StringWriter
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import java.sql.Types
import java.util.Properties

class TsSourceStoreTest {
    private lateinit var db: Connection
    private lateinit var dao: WhoopDao
    private lateinit var repo: WhoopRepository

    @Before
    fun open() {
        db = org.sqlite.JDBC().connect("jdbc:sqlite::memory:", Properties())
        exec(
            "CREATE TABLE hrSample (" +
                "deviceId TEXT NOT NULL, ts INTEGER NOT NULL, bpm INTEGER NOT NULL, " +
                "synced INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (deviceId, ts))",
        )
        exec(
            "CREATE TABLE rrInterval (" +
                "deviceId TEXT NOT NULL, ts INTEGER NOT NULL, rrMs INTEGER NOT NULL, " +
                "seq INTEGER NOT NULL DEFAULT 0, synced INTEGER NOT NULL DEFAULT 0, " +
                "ord INTEGER, srcChannel INTEGER, tsSuspect INTEGER, transport INTEGER, " +
                "PRIMARY KEY (deviceId, ts, rrMs, seq))",
        )
        exec(
            "CREATE TABLE ppgHrSample (" +
                "deviceId TEXT NOT NULL, ts INTEGER NOT NULL, bpm REAL NOT NULL, conf REAL NOT NULL, " +
                "PRIMARY KEY (deviceId, ts))",
        )
        exec("CREATE INDEX rrInterval_source_suspect ON rrInterval (srcChannel, tsSuspect)")

        // Seed pre-v92 legacy rows before running v92-ts-source DDL.
        exec("INSERT INTO hrSample (deviceId, ts, bpm, synced) VALUES ('legacy-dev', 1736000001, 58, 1)")
        exec("INSERT INTO rrInterval (deviceId, ts, rrMs, seq, synced, ord, srcChannel) VALUES ('legacy-dev', 1736000001, 820, 0, 0, 0, 5)")

        val migration = File(findNoopAndroidRoot(), "Packages/WhoopStore/Sources/WhoopStore/Database.swift").readText()
            .substringAfter("registerMigration(\"v92-ts-source\")").substringBefore("return migrator")
        val ddl = Regex("\"\"\"([\\s\\S]*?)\"\"\"").findAll(migration).map { it.groupValues[1].trimIndent() }.toList()
        val (alterTables, createAlt) = ddl
        for (table in listOf("hrSample", "rrInterval")) {
            alterTables.replace("\\(table)", table).split(';').filter { it.isNotBlank() }.forEach(::exec)
        }
        exec(createAlt)

        dao = Proxy.newProxyInstance(WhoopDao::class.java.classLoader, arrayOf(WhoopDao::class.java)) { _, method, a ->
            val args = a ?: emptyArray()
            when (method.name) {
                "insertHr" -> {
                    @Suppress("UNCHECKED_CAST")
                    val rows = args[0] as List<HrSample>
                    val clock = args[1] as WriteClock
                    @Suppress("UNCHECKED_CAST")
                    val recvMs = args[2] as List<Long?>?
                    validateWriteClockReceiveTimes(clock, rows.size, recvMs)
                    val adjusted = args[3] as BooleanArray?
                    rows.mapIndexed { idx, row ->
                        val source = clock.wireTag(adjusted?.get(idx) == true)
                        val receipt = recvMs?.get(idx)
                        val changed = execPrepared(
                            CoreWhoopDao.SQL_INSERT_HR,
                            listOf(row.deviceId, row.ts, row.bpm, row.synced, source, receipt),
                        )
                        val primaryId = if (changed == 0) -1L else lastRowId()
                        execPrepared(CoreWhoopDao.SQL_INSERT_HR_ALT,
                            listOf(row.deviceId, row.ts, source, row.bpm, receipt, row.deviceId, row.ts, source))
                        primaryId
                    }
                }
                "hrDifferingSeconds" -> {
                    val sql = CoreWhoopDao.SQL_HR_DIFFERING_SECONDS
                        .replace(":deviceId", "?")
                        .replace(":from", "?")
                        .replace(":to", "?")
                    db.prepareStatement(sql).use { ps ->
                        ps.setString(1, args[0] as String)
                        ps.setLong(2, args[1] as Long)
                        ps.setLong(3, args[2] as Long)
                        ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
                    }
                }
                "insertRr" -> {
                    @Suppress("UNCHECKED_CAST")
                    val rows = args[0] as List<RrInterval>
                    val clock = args[1] as WriteClock
                    @Suppress("UNCHECKED_CAST")
                    val recvMs = args[2] as List<Long?>?
                    validateWriteClockReceiveTimes(clock, rows.size, recvMs)
                    val adjusted = args[3] as BooleanArray?
                    rows.mapIndexed { idx, r ->
                        val changed = execPrepared(
                            CoreWhoopDao.SQL_INSERT_RR,
                            listOf(
                                r.deviceId, r.ts, r.rrMs, r.seq, r.synced, r.ord, r.srcChannel, r.tsSuspect,
                                clock.wireTag(adjusted?.get(idx) == true), recvMs?.get(idx),
                            ),
                        )
                        if (changed == 0) -1L else lastRowId()
                    }
                }
                "promoteWhoop5RrSource" -> {
                    val sql = PROMOTE_WHOOP5_RR_SOURCE_SQL
                        .replace(":source", "?")
                        .replace(":ord", "?")
                        .replace(":deviceId", "?")
                        .replace(":ts", "?")
                        .replace(":rrMs", "?")
                        .replace(":seq", "?")
                    // Bind in placeholder appearance order of PROMOTE_WHOOP5_RR_SOURCE_SQL
                    val deviceId = args[0] as String
                    val ts = args[1] as Long
                    val rrMs = args[2] as Int
                    val seq = args[3] as Int
                    val ord = args[4] as Int
                    val source = args[5] as Int
                    db.prepareStatement(sql).use { ps ->
                        ps.setInt(1, source)
                        ps.setInt(2, ord)
                        ps.setString(3, deviceId)
                        ps.setLong(4, ts)
                        ps.setInt(5, rrMs)
                        ps.setInt(6, seq)
                        ps.setInt(7, source)
                        ps.setInt(8, source)
                        ps.executeUpdate()
                    }
                    Unit
                }
                "hrTimed" -> {
                    queryCoreRows(
                        HR_TIMED_SQL,
                        mapOf("deviceId" to args[0], "from" to args[1], "to" to args[2], "limit" to args[3]),
                    ).map(::rowHrTimed)
                }
                "rrTimed" -> {
                    queryCoreRows(
                        RR_TIMED_SQL,
                        mapOf("deviceId" to args[0], "from" to args[1], "to" to args[2], "limit" to args[3]),
                    ).map(::rowRrTimed)
                }
                "flagWhoop5RrFill", "flagWhoop5RrSentinel" -> Unit
                else -> throw AssertionError("unexpected DAO call ${method.name}")
            }
        } as WhoopDao

        repo = WhoopRepository(
            dao,
            object : WhoopRepository.Transactor {
                override suspend fun <R> run(block: suspend () -> R): R = block()
            },
        )
    }

    @After
    fun close() {
        db.close()
    }

    @Test
    fun migratedLegacyRowsReadUnknownLegacyAndNullRecvMs() {
        db.createStatement().use { st ->
            st.executeQuery("SELECT bpm, synced, ts_source, recv_ms FROM hrSample WHERE deviceId = 'legacy-dev'").use { rs ->
                assertTrue(rs.next())
                assertEquals(58, rs.getInt(1))
                assertEquals(1, rs.getInt(2))
                assertEquals("unknown-legacy", rs.getString(3))
                assertNull(rs.getObject(4))
            }
            st.executeQuery("SELECT rrMs, srcChannel, ts_source, recv_ms FROM rrInterval WHERE deviceId = 'legacy-dev'").use { rs ->
                assertTrue(rs.next())
                assertEquals(820, rs.getInt(1))
                assertEquals(5, rs.getInt(2))
                assertEquals("unknown-legacy", rs.getString(3))
                assertNull(rs.getObject(4))
            }
        }
    }

    @Test
    fun coreWhoopDaoSqlRejectsNullBogusAndInvalidRecvMsInsteadOfSilentIgnore() {
        val badHrBindings = listOf(
            listOf<Any?>("d", 10L, 60, 0, null, null),
            listOf<Any?>("d", 11L, 60, 0, "", null),
            listOf<Any?>("d", 12L, 60, 0, "bogus", null),
            listOf<Any?>("d", 13L, 60, 0, "phone-receipt", null),
            listOf<Any?>("d", 14L, 60, 0, "phone-receipt", 0L),
            listOf<Any?>("d", 15L, 60, 0, "unknown-legacy", 1736000015000L),
        )
        for (bindings in badHrBindings) {
            try {
                execPrepared(CoreWhoopDao.SQL_INSERT_HR, bindings)
                fail("Expected SQLException for HR bindings: $bindings")
            } catch (_: SQLException) {
                // Expected: ON CONFLICT(...) DO NOTHING must NOT swallow NOT NULL / CHECK failures.
            }
        }

        val badRrBindings = listOf(
            listOf<Any?>("d", 10L, 800, 0, 0, 0, 5, null, null, null),
            listOf<Any?>("d", 11L, 800, 0, 0, 0, 5, null, "bogus", null),
            listOf<Any?>("d", 12L, 800, 0, 0, 0, 5, null, "phone-receipt", null),
            listOf<Any?>("d", 13L, 800, 0, 0, 0, 5, null, "phone-receipt", 0L),
        )
        for (bindings in badRrBindings) {
            try {
                execPrepared(CoreWhoopDao.SQL_INSERT_RR, bindings)
                fail("Expected SQLException for RR bindings: $bindings")
            } catch (_: SQLException) {
                // Expected.
            }
        }

        // Seed a valid primary row so SQL_INSERT_HR_ALT's WHERE EXISTS matches and CHECK constraints fire.
        execPrepared(CoreWhoopDao.SQL_INSERT_HR, listOf<Any?>("alt-neg", 500L, 70, 0, "strap-clock-raw", null))
        val badAltBindings = listOf(
            listOf<Any?>("alt-neg", 500L, "unknown-legacy", 72, null, "alt-neg", 500L, "unknown-legacy"),
            listOf<Any?>("alt-neg", 500L, "phone-receipt", 72, null, "alt-neg", 500L, "phone-receipt"),
            listOf<Any?>("alt-neg", 500L, "phone-receipt", 72, 0L, "alt-neg", 500L, "phone-receipt"),
        )
        for (bindings in badAltBindings) {
            try {
                // The alternate must follow a no-change primary on this same connection.
                execPrepared(CoreWhoopDao.SQL_INSERT_HR, listOf("alt-neg", 500L, 70, 0, "strap-clock-raw", null))
                execPrepared(CoreWhoopDao.SQL_INSERT_HR_ALT, bindings)
                fail("Expected SQLException for hrSampleAlt bindings: $bindings")
            } catch (_: SQLException) {
                // Expected.
            }
        }
    }

    @Test
    fun repositoryRejectsLargeBatchOver500RowsWithBadTailBeforeWritingAnyRow() = runBlocking {
        val base = 1736800000L
        val rows = (0 until 502).map { i ->
            val rx: Long? = if (i == 501) null else (base + i) * 1000L + 123L
            HrRow(ts = base + i, bpm = 65, recvMs = rx)
        }
        try {
            repo.insert(StreamBatch(hr = rows), deviceId = "big-batch", clock = WriteClock.PHONE_RECEIPT)
            fail("Expected IllegalArgumentException for missing recvMs at index 501")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
        db.createStatement().use { st ->
            st.executeQuery("SELECT COUNT(*) FROM hrSample WHERE deviceId = 'big-batch'").use { rs ->
                assertTrue(rs.next())
                assertEquals(0, rs.getInt(1))
            }
        }
    }

    @Test
    fun repositoryRejectsPhoneReceiptWithoutPositiveRecvMsBeforeSql() = runBlocking {
        try {
            repo.insert(
                StreamBatch(hr = listOf(HrRow(ts = 100L, bpm = 65, recvMs = null))),
                deviceId = "d",
                clock = WriteClock.PHONE_RECEIPT,
            )
            fail("Expected IllegalArgumentException for missing recvMs")
        } catch (_: IllegalArgumentException) {
            // Expected
        }

        try {
            repo.insertHr(
                listOf(HrSample("d", 100L, 65)),
                clock = WriteClock.PHONE_RECEIPT,
                recvMs = listOf(0L),
            )
            fail("Expected IllegalArgumentException for non-positive recvMs")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun duplicateHrIgnoredAndRrPromotionPreservesWriteOnceProvenance() = runBlocking {
        val rxMs = 1736000500321L
        val first = repo.insert(
            StreamBatch(
                hr = listOf(HrRow(1736000500L, 70, recvMs = rxMs)),
                rr = listOf(RrRow(1736000500L, 800, RrSourceChannel.WHOOP5_STANDARD, recvMs = rxMs)),
            ),
            deviceId = "strap",
            clock = WriteClock.PHONE_RECEIPT,
        )
        assertEquals(1, first.hr)
        assertEquals(1, first.rr)

        val second = repo.insert(
            StreamBatch(
                hr = listOf(HrRow(1736000500L, 74)),
                rr = listOf(RrRow(1736000500L, 800, RrSourceChannel.WHOOP5_HISTORICAL)),
            ),
            deviceId = "strap",
            clock = WriteClock.STRAP_CLOCK_RAW,
        )
        assertEquals(0, second.hr)
        assertEquals(0, second.rr)

        db.createStatement().use { st ->
            st.executeQuery("SELECT bpm, ts_source, recv_ms FROM hrSample WHERE deviceId = 'strap'").use { rs ->
                assertTrue(rs.next())
                assertEquals(70, rs.getInt(1))
                assertEquals("phone-receipt", rs.getString(2))
                assertEquals(rxMs, rs.getLong(3))
            }
            st.executeQuery("SELECT srcChannel, ts_source, recv_ms FROM rrInterval WHERE deviceId = 'strap'").use { rs ->
                assertTrue(rs.next())
                assertEquals(RrSourceChannel.WHOOP5_HISTORICAL.code, rs.getInt(1))
                assertEquals("phone-receipt", rs.getString(2))
                assertEquals(rxMs, rs.getLong(3))
            }
        }
    }

    @Test
    fun dualValueCoexistenceBothOrdersAndLegacyPrimaryIsolation() = runBlocking {
        val base = 1736200000L
        val liveRows = (0L until 10L).map { i ->
            HrRow(ts = base + i, bpm = 70 + i.toInt(), recvMs = (base + i) * 1000L + 450L)
        }
        val historyRows = (0L until 10L).map { i ->
            val delta = if (i == 2L || i == 5L || i == 8L) 3 else 0
            HrRow(ts = base + i, bpm = 70 + i.toInt() + delta)
        }

        // Order 1: live-first, history-second.
        assertEquals(10, repo.insert(StreamBatch(hr = liveRows), "devA", WriteClock.PHONE_RECEIPT).hr)
        assertEquals(0, repo.insert(StreamBatch(hr = historyRows), "devA", WriteClock.STRAP_CLOCK_RAW).hr)
        // Idempotent replay
        assertEquals(0, repo.insert(StreamBatch(hr = historyRows), "devA", WriteClock.STRAP_CLOCK_RAW).hr)
        assertEquals(3, repo.hrDifferingSeconds("devA", base, base + 9L))

        // Order 2: history-first, live-second.
        assertEquals(10, repo.insert(StreamBatch(hr = historyRows), "devB", WriteClock.STRAP_CLOCK_RAW).hr)
        assertEquals(0, repo.insert(StreamBatch(hr = liveRows), "devB", WriteClock.PHONE_RECEIPT).hr)
        assertEquals(3, repo.hrDifferingSeconds("devB", base, base + 9L))

        for ((id, primary, alternate) in listOf(Triple("devA", liveRows, historyRows), Triple("devB", historyRows, liveRows))) {
            db.createStatement().use { st ->
                st.executeQuery("""
                    SELECT h.ts, h.bpm, h.ts_source, h.recv_ms, a.bpm, a.ts_source, a.recv_ms
                    FROM hrSample h JOIN hrSampleAlt a USING (deviceId, ts)
                    WHERE h.deviceId = '$id' ORDER BY h.ts
                """.trimIndent()).use { rs ->
                    for (i in primary.indices) {
                        assertTrue(rs.next())
                        assertEquals(primary[i].ts, rs.getLong(1))
                        assertEquals(primary[i].bpm, rs.getInt(2))
                        assertEquals(if (primary[i].recvMs == null) "strap-clock-raw" else "phone-receipt", rs.getString(3))
                        assertEquals(primary[i].recvMs, (rs.getObject(4) as Number?)?.toLong())
                        assertEquals(alternate[i].bpm, rs.getInt(5))
                        assertEquals(if (alternate[i].recvMs == null) "strap-clock-raw" else "phone-receipt", rs.getString(6))
                        assertEquals(alternate[i].recvMs, (rs.getObject(7) as Number?)?.toLong())
                    }
                    assertTrue(!rs.next())
                }
            }
        }

        // Legacy primary writes ZERO side rows.
        assertEquals(0, repo.insert(StreamBatch(hr = listOf(HrRow(1736000001L, 99))), "legacy-dev", WriteClock.STRAP_CLOCK_RAW).hr)
        db.createStatement().use { st ->
            st.executeQuery("SELECT COUNT(*) FROM hrSampleAlt WHERE deviceId = 'legacy-dev'").use { rs ->
                assertTrue(rs.next())
                assertEquals(0, rs.getInt(1))
            }
        }

        // Two distinct differing alt sources on one second still count ONCE via COUNT(DISTINCT a.ts).
        val multiTs = base + 500L
        assertEquals(
            1,
            repo.insert(
                StreamBatch(hr = listOf(HrRow(multiTs, 70, recvMs = multiTs * 1000L + 100L))),
                "devMulti",
                WriteClock.PHONE_RECEIPT,
            ).hr,
        )
        assertEquals(0, repo.insert(StreamBatch(hr = listOf(HrRow(multiTs, 74))), "devMulti", WriteClock.STRAP_CLOCK_RAW).hr)
        assertEquals(0, repo.insert(StreamBatch(hr = listOf(HrRow(multiTs, 76))), "devMulti", WriteClock.STRAP_CLOCK_CORRECTED).hr)
        assertEquals(1, repo.hrDifferingSeconds("devMulti", multiTs, multiTs))
    }

    @Test
    fun perRowHistoryClockSurvivesKeyAssignmentAndReachesSql() = runBlocking {
        val raw = 1_736_100_000L
        val corrected = raw + 1000
        repo.insert(StreamBatch(
            hr = listOf(HrRow(raw, 65), HrRow(corrected, 66, clockAdjusted = true)),
            rr = listOf(RrRow(raw, 800), RrRow(corrected, 820, clockAdjusted = true)),
        ), "mixed", WriteClock.STRAP_CLOCK_RAW)
        for (table in listOf("hrSample", "rrInterval")) {
            db.createStatement().use { st ->
                st.executeQuery("SELECT ts, ts_source, recv_ms FROM $table WHERE deviceId = 'mixed' ORDER BY ts").use { rs ->
                    assertTrue(rs.next())
                    assertEquals(raw, rs.getLong(1))
                    assertEquals("strap-clock-raw", rs.getString(2))
                    assertNull(rs.getObject(3))
                    assertTrue(rs.next())
                    assertEquals(corrected, rs.getLong(1))
                    assertEquals("strap-clock-corrected", rs.getString(2))
                    assertNull(rs.getObject(3))
                    assertTrue(!rs.next())
                }
            }
        }
    }

    @Test
    fun crossTwinEnumAndSchemaOracleParity() {
        val repoRoot = findNoopAndroidRoot()
        val swiftEnumFile = File(repoRoot, "Packages/WhoopStore/Sources/WhoopStore/TimestampSource.swift")
        assertTrue("Expected Swift TimestampSource.swift at ${swiftEnumFile.path}", swiftEnumFile.exists())
        val swiftText = swiftEnumFile.readText()
        fun swiftTags(type: String): Set<String> = Regex("""=\s*"([a-z-]+)"""")
            .findAll(swiftText.substringAfter("enum $type:").substringBefore("\n\n"))
            .map { it.groupValues[1] }.toSet()
        assertEquals(TsStorageSource.VALID_TAGS, swiftTags("TimestampSource"))
        assertEquals(WriteClock.VALID_TAGS, swiftTags("WriteClock"))

        val oracleFile = File(repoRoot, "Packages/WhoopStore/Tests/WhoopStoreTests/Resources/schema_oracle.json")
        assertTrue("Expected schema_oracle.json at ${oracleFile.path}", oracleFile.exists())
        val oracle = JSONObject(oracleFile.readText())
        val sources = oracle.getJSONObject("timestampSources")
        fun tags(name: String): Set<String> = sources.getJSONArray(name).let { values ->
            (0 until values.length()).map { values.getString(it) }.toSet()
        }
        assertEquals(tags("stored"), TsStorageSource.VALID_TAGS)
        assertEquals(tags("writable"), WriteClock.VALID_TAGS)
        val migrations = oracle.getJSONArray("grdbMigrations")
        val migrationList = (0 until migrations.length()).map { migrations.getString(it) }
        assertTrue("schema_oracle.json must register v92-ts-source", migrationList.contains("v92-ts-source"))

        val tables = oracle.getJSONObject("tables")
        for (tableName in listOf("hrSample", "rrInterval")) {
            val cols = tables.getJSONObject(tableName).getJSONArray("columns")
            val byName = (0 until cols.length()).associate {
                val c = cols.getJSONObject(it)
                c.getString("name") to c
            }
            assertEquals("'unknown-legacy'", byName.getValue("ts_source").getString("default"))
            assertTrue(byName.containsKey("recv_ms"))
        }
        assertTrue(tables.has("hrSampleAlt"))
    }

    @Test
    fun timedReadsReturnLegacyRowsAsUnknownLegacyWithNullRecvMs() = runBlocking {
        val hr = repo.hrTimed("legacy-dev", 1736000000L, 1736000010L, limit = 100)
        assertEquals(1, hr.size)
        assertEquals(HrTimedRow(1736000001L, 58, "unknown-legacy", null, alt = false), hr[0])

        val rr = repo.rrTimed("legacy-dev", 1736000000L, 1736000010L, limit = 100)
        assertEquals(1, rr.size)
        assertEquals(RrTimedRow(1736000001L, 820, "unknown-legacy", null), rr[0])
    }

    @Test
    fun timedHrReadReturnsPrimaryThenAlternateInBothArrivalOrders() = runBlocking {
        val tsSameBpm = 1736300000L
        val tsDiffBpm = 1736300001L
        val tsPpgOnly = 1736300002L
        val rx0 = tsSameBpm * 1000L + 111L
        val rx1 = tsDiffBpm * 1000L + 222L

        val liveBatch = StreamBatch(
            hr = listOf(
                HrRow(tsSameBpm, 72, recvMs = rx0),
                HrRow(tsDiffBpm, 70, recvMs = rx1),
            ),
        )
        val histBatch = StreamBatch(
            hr = listOf(
                // Same BPM (72) with different source must coexist in hrSampleAlt!
                HrRow(tsSameBpm, 72),
                HrRow(tsDiffBpm, 74),
            ),
        )

        // Arrival order 1: live first, history second.
        repo.insert(liveBatch, "order-live-first", WriteClock.PHONE_RECEIPT)
        repo.insert(histBatch, "order-live-first", WriteClock.STRAP_CLOCK_RAW)
        // Seed ppgHrSample on both an existing second and a PPG-only second — must be excluded!
        exec("INSERT INTO ppgHrSample (deviceId, ts, bpm, conf) VALUES ('order-live-first', $tsSameBpm, 88.0, 0.9)")
        exec("INSERT INTO ppgHrSample (deviceId, ts, bpm, conf) VALUES ('order-live-first', $tsPpgOnly, 91.0, 0.9)")

        val rowsLiveFirst = repo.hrTimed("order-live-first", tsSameBpm, tsPpgOnly + 1L, limit = 100)
        assertEquals(
            listOf(
                HrTimedRow(tsSameBpm, 72, "phone-receipt", rx0, alt = false),
                HrTimedRow(tsSameBpm, 72, "strap-clock-raw", null, alt = true),
                HrTimedRow(tsDiffBpm, 70, "phone-receipt", rx1, alt = false),
                HrTimedRow(tsDiffBpm, 74, "strap-clock-raw", null, alt = true),
            ),
            rowsLiveFirst,
        )

        // Arrival order 2: history first, live second.
        repo.insert(histBatch, "order-hist-first", WriteClock.STRAP_CLOCK_RAW)
        repo.insert(liveBatch, "order-hist-first", WriteClock.PHONE_RECEIPT)
        exec("INSERT INTO ppgHrSample (deviceId, ts, bpm, conf) VALUES ('order-hist-first', $tsPpgOnly, 91.0, 0.9)")

        val rowsHistFirst = repo.hrTimed("order-hist-first", tsSameBpm, tsPpgOnly + 1L, limit = 100)
        assertEquals(
            listOf(
                HrTimedRow(tsSameBpm, 72, "strap-clock-raw", null, alt = false),
                HrTimedRow(tsSameBpm, 72, "phone-receipt", rx0, alt = true),
                HrTimedRow(tsDiffBpm, 74, "strap-clock-raw", null, alt = false),
                HrTimedRow(tsDiffBpm, 70, "phone-receipt", rx1, alt = true),
            ),
            rowsHistFirst,
        )
    }

    @Test
    fun storeToCsvCarriesStoredProvenanceEndToEnd() = runBlocking {
        val toS = 1_736_486_400L
        val fromS = toS - AcquisitionExport.WINDOW_SECONDS
        val dev = "e2e-strap"

        val rxLive = (fromS + 10L) * 1_000L + 333L
        // Seed rows across window: before fromS (excluded), inside window across sources + alt, and at toS (excluded half-open).
        repo.insert(
            StreamBatch(
                hr = listOf(HrRow(fromS - 1L, 55), HrRow(fromS, 60), HrRow(toS, 99)),
                rr = listOf(
                    RrRow(fromS - 1L, 910, RrSourceChannel.WHOOP5_HISTORICAL),
                    RrRow(fromS, 1024, RrSourceChannel.WHOOP5_HISTORICAL),
                    RrRow(toS, 930, RrSourceChannel.WHOOP5_HISTORICAL),
                ),
            ),
            deviceId = dev,
            clock = WriteClock.STRAP_CLOCK_RAW,
        )
        repo.insert(
            StreamBatch(
                hr = listOf(HrRow(fromS + 10L, 64, recvMs = rxLive)),
                rr = listOf(
                    RrRow(fromS + 10L, 840, RrSourceChannel.WHOOP5_STANDARD, recvMs = rxLive),
                    RrRow(fromS + 10L, 810, RrSourceChannel.WHOOP5_STANDARD, recvMs = rxLive),
                ),
            ),
            deviceId = dev,
            clock = WriteClock.PHONE_RECEIPT,
        )
        // Coexisting alternate HR at fromS + 10s (clockAdjusted -> strap-clock-corrected).
        repo.insert(
            StreamBatch(hr = listOf(HrRow(fromS + 10L, 66, clockAdjusted = true))),
            deviceId = dev,
            clock = WriteClock.STRAP_CLOCK_RAW,
        )
        repo.insert(
            StreamBatch(hr = listOf(HrRow(fromS, 120)), rr = listOf(RrRow(fromS, 720))),
            deviceId = "AA:BB:CC:DD:EE:FF",
            clock = WriteClock.IMPORTED,
        )
        // Excluded R-R rows: srcChannel = 2 (SPO2_IBI duplicate) and tsSuspect = 1.
        exec(
            "INSERT INTO rrInterval (deviceId, ts, rrMs, seq, synced, ord, srcChannel, tsSuspect, ts_source, recv_ms) " +
                "VALUES ('$dev', ${fromS + 20L}, 777, 0, 0, 0, 2, NULL, 'strap-clock-raw', NULL)",
        )
        exec(
            "INSERT INTO rrInterval (deviceId, ts, rrMs, seq, synced, ord, srcChannel, tsSuspect, ts_source, recv_ms) " +
                "VALUES ('$dev', ${fromS + 20L}, 500, 0, 0, 1, 5, 1, 'strap-clock-raw', NULL)",
        )

        val supplier = object : AcquisitionRows {
            override suspend fun hr(from: Long, to: Long, limit: Int): List<HrTimedRow> =
                repo.hrTimed(dev, from, to, limit)

            override suspend fun rr(from: Long, to: Long, limit: Int): List<RrTimedRow> =
                repo.rrTimed(dev, from, to, limit)
        }
        val sw = StringWriter()
        val stats = AcquisitionExport.writeCsv(sw, supplier, toS)
        assertEquals(2, stats.hr)
        assertEquals(1, stats.hrAlt)
        assertEquals(3, stats.rr)

        val lines = sw.toString().split('\n').filter { it.isNotEmpty() }
        assertEquals(AcquisitionExport.CSV_HEADER, lines[0])
        assertEquals(7, lines.size)
        val rows = lines.drop(1).map { it.split(',') }
        assertTrue(rows.all { it.size == 7 })

        val liveS = (fromS + 10L).toString()
        assertEquals(
            listOf(
                listOf(fromS.toString(), "hr", "60", "", "strap-clock-raw", ""),
                listOf(fromS.toString(), "rr", "", "1024", "strap-clock-raw", ""),
                listOf(liveS, "hr", "64", "", "phone-receipt", rxLive.toString()),
                listOf(liveS, "hr_alt", "66", "", "strap-clock-corrected", ""),
                listOf(liveS, "rr", "", "840", "phone-receipt", rxLive.toString()),
                listOf(liveS, "rr", "", "810", "phone-receipt", rxLive.toString()),
            ),
            rows.map { listOf(it[0]) + it.drop(2) },
        )
    }

    @Test
    fun strictTimedRowMappersRejectMissingAliasesNullsAndCoercions() {
        fun row(vararg pairs: Pair<String, Any?>): CoreDb.Row {
            val cols = LinkedHashMap<String, Int>()
            val arr = JSONArray()
            pairs.forEachIndexed { idx, (k, v) ->
                cols[k] = idx
                arr.put(v ?: JSONObject.NULL)
            }
            return CoreDb.Row(cols, arr)
        }

        val badHrRows = listOf(
            // Missing recv_ms alias
            row("ts" to 100L, "bpm" to 60, "ts_source" to "imported", "alt" to 0),
            // NULL required ts / bpm / ts_source / alt
            row("ts" to null, "bpm" to 60, "ts_source" to "imported", "recv_ms" to null, "alt" to 0),
            row("ts" to 100L, "bpm" to null, "ts_source" to "imported", "recv_ms" to null, "alt" to 0),
            row("ts" to 100L, "bpm" to 60, "ts_source" to null, "recv_ms" to null, "alt" to 0),
            row("ts" to 100L, "bpm" to 60, "ts_source" to "imported", "recv_ms" to null, "alt" to null),
            // Float / string / boolean / overflow coercion in integer or string columns
            row("ts" to 100L, "bpm" to 60.5, "ts_source" to "imported", "recv_ms" to null, "alt" to 0),
            row("ts" to 100L, "bpm" to Long.MAX_VALUE, "ts_source" to "imported", "recv_ms" to null, "alt" to 0),
            row("ts" to 100L, "bpm" to 60, "ts_source" to 42, "recv_ms" to null, "alt" to 0),
            row("ts" to 100L, "bpm" to 60, "ts_source" to "imported", "recv_ms" to "123", "alt" to 0),
            row("ts" to 100L, "bpm" to 60, "ts_source" to "imported", "recv_ms" to 1.5, "alt" to 0),
            row("ts" to 100L, "bpm" to 60, "ts_source" to "imported", "recv_ms" to null, "alt" to true),
            // Non-boolean alt integer
            row("ts" to 100L, "bpm" to 60, "ts_source" to "imported", "recv_ms" to null, "alt" to 2),
        )
        for (r in badHrRows) {
            try {
                rowHrTimed(r)
                fail("Expected IllegalStateException for malformed HrTimedRow")
            } catch (_: IllegalStateException) {
                // expected
            }
        }

        val badRrRows = listOf(
            // Wrong column name rr_ms instead of rrMs
            row("ts" to 100L, "rr_ms" to 800, "ts_source" to "imported", "recv_ms" to null),
            // Invalid required columns and missing or malformed nullable receipt
            row("ts" to null, "rrMs" to 800, "ts_source" to "imported", "recv_ms" to null),
            row("ts" to 100L, "rrMs" to 800, "ts_source" to null, "recv_ms" to null),
            row("ts" to 100L, "rrMs" to 800, "ts_source" to "imported"),
            row("ts" to 100L, "rrMs" to 800.5, "ts_source" to "imported", "recv_ms" to null),
            row("ts" to 100L, "rrMs" to Long.MAX_VALUE, "ts_source" to "imported", "recv_ms" to null),
            row("ts" to 100L, "rrMs" to null, "ts_source" to "imported", "recv_ms" to null),
            row("ts" to 100L, "rrMs" to 800, "ts_source" to "imported", "recv_ms" to "999"),
        )
        for (r in badRrRows) {
            try {
                rowRrTimed(r)
                fail("Expected IllegalStateException for malformed RrTimedRow")
            } catch (_: IllegalStateException) {
                // expected
            }
        }
    }

    private fun queryCoreRows(sql: String, params: Map<String, Any?>): List<CoreDb.Row> {
        val (boundSql, boundArgs) = CoreDb.bind(sql, params)
        return db.prepareStatement(boundSql).use { ps ->
            boundArgs.forEachIndexed { idx, value ->
                val p = idx + 1
                when (value) {
                    null -> ps.setNull(p, Types.NULL)
                    is String -> ps.setString(p, value)
                    is Int -> ps.setInt(p, value)
                    is Long -> ps.setLong(p, value)
                    else -> ps.setObject(p, value)
                }
            }
            ps.executeQuery().use { rs ->
                val meta = rs.metaData
                val colCount = meta.columnCount
                val cols = LinkedHashMap<String, Int>(colCount)
                for (c in 1..colCount) cols[meta.getColumnLabel(c)] = c - 1
                val out = ArrayList<CoreDb.Row>()
                while (rs.next()) {
                    val arr = JSONArray()
                    for (c in 1..colCount) {
                        val v = rs.getObject(c)
                        arr.put(v ?: JSONObject.NULL)
                    }
                    out.add(CoreDb.Row(cols, arr))
                }
                out
            }
        }
    }

    private fun findNoopAndroidRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "Packages/WhoopStore/Sources/WhoopStore/TimestampSource.swift").exists()) return dir
            if (File(dir, "noop-android/Packages/WhoopStore/Sources/WhoopStore/TimestampSource.swift").exists()) {
                return File(dir, "noop-android")
            }
            dir = dir.parentFile
        }
        throw AssertionError("Could not locate noop-android root from ${System.getProperty("user.dir")}")
    }

    private fun exec(sql: String) {
        db.createStatement().use { it.execute(sql) }
    }

    private fun execPrepared(sql: String, args: List<Any?>): Int =
        db.prepareStatement(sql).use { ps ->
            args.forEachIndexed { idx, value ->
                val p = idx + 1
                when (value) {
                    null -> ps.setNull(p, Types.NULL)
                    is String -> ps.setString(p, value)
                    is Int -> ps.setInt(p, value)
                    is Long -> ps.setLong(p, value)
                    else -> ps.setObject(p, value)
                }
            }
            ps.executeUpdate()
        }

    private fun lastRowId(): Long =
        db.createStatement().use { st ->
            st.executeQuery("SELECT last_insert_rowid()").use { rs ->
                if (rs.next()) rs.getLong(1) else -1L
            }
        }
}
