package com.noop.data

import com.noop.core.CoreHydratedStore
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
import java.sql.Connection
import java.sql.SQLException
import java.sql.Types
import java.util.Properties

// JDBC fixtures for the host contract and v92 schema constraints. The Swift writer is exercised by CoreWriteTests.
internal const val TEST_INSERT_HR =
    "INSERT INTO hrSample (deviceId, ts, bpm, synced, ts_source, recv_ms) " +
        "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(deviceId, ts) DO NOTHING"
internal const val TEST_INSERT_HR_ALT =
    "INSERT INTO hrSampleAlt (deviceId, ts, ts_source, bpm, recv_ms) " +
        "SELECT ?, ?, ?, ?, ? WHERE changes() = 0 AND EXISTS (" +
        "SELECT 1 FROM hrSample WHERE deviceId = ? AND ts = ? AND ts_source NOT IN (?, 'unknown-legacy')" +
        ") ON CONFLICT(deviceId, ts, ts_source) DO NOTHING"
internal const val TEST_INSERT_RR =
    "INSERT INTO rrInterval (deviceId, ts, rrMs, seq, synced, ord, srcChannel, tsSuspect, ts_source, recv_ms) " +
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(deviceId, ts, rrMs, seq) DO NOTHING"

class TsSourceStoreTest {
    private lateinit var db: Connection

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
    fun sqliteSchemaRejectsNullBogusAndInvalidRecvMsInsteadOfSilentIgnore() {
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
                execPrepared(TEST_INSERT_HR, bindings)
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
                execPrepared(TEST_INSERT_RR, bindings)
                fail("Expected SQLException for RR bindings: $bindings")
            } catch (_: SQLException) {
                // Expected.
            }
        }

        // Seed a valid primary row so the alternate INSERT's WHERE EXISTS matches and CHECK constraints fire.
        execPrepared(TEST_INSERT_HR, listOf<Any?>("alt-neg", 500L, 70, 0, "strap-clock-raw", null))
        val badAltBindings = listOf(
            listOf<Any?>("alt-neg", 500L, "unknown-legacy", 72, null, "alt-neg", 500L, "unknown-legacy"),
            listOf<Any?>("alt-neg", 500L, "phone-receipt", 72, null, "alt-neg", 500L, "phone-receipt"),
            listOf<Any?>("alt-neg", 500L, "phone-receipt", 72, 0L, "alt-neg", 500L, "phone-receipt"),
        )
        for (bindings in badAltBindings) {
            try {
                // The alternate must follow a no-change primary on this same connection.
                execPrepared(TEST_INSERT_HR, listOf("alt-neg", 500L, 70, 0, "strap-clock-raw", null))
                execPrepared(TEST_INSERT_HR_ALT, bindings)
                fail("Expected SQLException for hrSampleAlt bindings: $bindings")
            } catch (_: SQLException) {
                // Expected.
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
    fun strictTimedRowMappersRejectMissingAliasesNullsAndCoercions() {
        fun row(vararg pairs: Pair<String, Any?>): JSONObject {
            val values = JSONArray()
            for ((_, value) in pairs) {
                values.put(value ?: JSONObject.NULL)
            }
            return JSONObject().put("rows", JSONArray().put(values))
        }
        assertEquals(listOf(HrTimedRow(100, 60, "imported", null, false)),
            CoreHydratedStore.parseHrTimed(JSONObject("""{"rows":[[100,60,"imported",null,0]]}""")))
        assertEquals(listOf(RrTimedRow(100, 800, "imported", null)),
            CoreHydratedStore.parseRrTimed(JSONObject("""{"rows":[[100,800,"imported",null]]}""")))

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
        for (r in badHrRows) assertNull(r.toString(), CoreHydratedStore.parseHrTimed(r))

        val badRrRows = listOf(
            // Wrong column name rr_ms instead of rrMs
            JSONObject("""{"rows":[{"ts":100,"rr_ms":800,"ts_source":"imported","recv_ms":null}]}"""),
            // Invalid required columns and missing or malformed nullable receipt
            row("ts" to null, "rrMs" to 800, "ts_source" to "imported", "recv_ms" to null),
            row("ts" to 100L, "rrMs" to 800, "ts_source" to null, "recv_ms" to null),
            row("ts" to 100L, "rrMs" to 800, "ts_source" to "imported"),
            row("ts" to 100L, "rrMs" to 800.5, "ts_source" to "imported", "recv_ms" to null),
            row("ts" to 100L, "rrMs" to Long.MAX_VALUE, "ts_source" to "imported", "recv_ms" to null),
            row("ts" to 100L, "rrMs" to null, "ts_source" to "imported", "recv_ms" to null),
            row("ts" to 100L, "rrMs" to 800, "ts_source" to "imported", "recv_ms" to "999"),
        )
        for (r in badRrRows) assertNull(r.toString(), CoreHydratedStore.parseRrTimed(r))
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

}
