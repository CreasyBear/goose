package com.noop.data

import android.app.Application
import com.noop.core.CoreDb
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #1911: the per-column size expression and the table list, pinned without a Room runtime.
 *
 * The estimate itself needs an open database and the JVM unit tests have none, so what is reachable here
 * is the part that actually drifts: the SQL shape, the key set that has to match Apple's verbatim for
 * the two meta.json blocks to be comparable at all, per-table missing-table isolation (pre-v93 DBs),
 * and physical hot-row counting alongside `coldHourBlock` (zero double-counting).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class StorageFootprintTermTest {

    private fun rowOf(vararg cols: Pair<String, Any?>): CoreDb.Row {
        val index = LinkedHashMap<String, Int>()
        val values = JSONArray()
        cols.forEachIndexed { i, (name, value) ->
            index[name] = i
            values.put(value ?: org.json.JSONObject.NULL)
        }
        return CoreDb.Row(index, values)
    }

    /**
     * `typeof()` at runtime, not the declared type, and byte length via `CAST(... AS BLOB)`.
     *
     * Both matter and both are easy to "simplify" away. SQLite is dynamically typed, so a column declared
     * INTEGER can hold text; and `length()` on text counts CHARACTERS while the store spends bytes, so a
     * multi-byte value would be under-counted by exactly the amount that makes it worth counting.
     */
    @Test fun `the term measures bytes at runtime, not declared width`() {
        val term = StorageFootprint.rowSizeTerm("samples")
        assertTrue(term, term.contains("typeof(`samples`)"))
        assertTrue(term, term.contains("length(CAST(`samples` AS BLOB))"))
        assertTrue(term, term.contains("IS NULL THEN 0"))
        assertTrue("a numeric column still costs something", term.contains("ELSE 8"))
    }

    /**
     * The key set is a cross-platform contract: Apple pins it in `WhoopStoreTests.ReadTests`, and the two
     * meta.json blocks are only comparable while both sides report the same keys.
     */
    @Test fun `the table list matches the Apple key set`() {
        val expected = listOf(
            "hr", "rr", "events", "battery", "spo2", "skinTemp", "resp", "gravity",
            "steps", "ppgHr", "sleepState", "ppgWaveform", "ecgWaveform", "v18Aux",
            "coldHourBlock",
        )
        assertEquals(expected.sorted(), StorageFootprint.STORAGE_TABLES.map { it.first }.sorted())
        // ALL blob tables, named rather than counted: a footprint that omits one cannot attribute the
        // bytes it was collected to explain (ECG #2847 and compressed >14d coldHourBlock blocks).
        for (blob in listOf("ppgWaveformSample", "ecgWaveformSample", "coldHourBlock")) {
            assertTrue("the blob table $blob must be in the list at all",
                       StorageFootprint.STORAGE_TABLES.any { it.second == blob })
        }
    }

    @Test fun `missing coldHourBlock table skips only coldHourBlock and preserves other table estimates`() {
        val rowCounts = mapOf(
            "hr" to 100,
            "events" to 50,
            "ppgWaveform" to 10,
        )
        val result = StorageFootprint.estimateBlocking(rowCounts, sampleRows = 500) { sql, _ ->
            when {
                sql.contains("`coldHourBlock`") -> throw CoreDb.SqlException("sql: no such table: coldHourBlock")
                sql == "SELECT COUNT(*) FROM `hrSample`" -> listOf(rowOf("c" to 100L))
                sql.startsWith("PRAGMA table_info(") -> listOf(rowOf("name" to "ts"), rowOf("name" to "payload"))
                sql.contains("FROM `hrSample`") -> listOf(rowOf("avg" to 32.0))
                sql.contains("FROM `event`") -> listOf(rowOf("avg" to 64.0))
                sql.contains("FROM `ppgWaveformSample`") -> listOf(rowOf("avg" to 120.0))
                else -> emptyList()
            }
        }
        assertEquals(3_200, result["hr"])
        assertEquals(3_200, result["events"])
        assertEquals(1_200, result["ppgWaveform"])
        assertFalse("missing coldHourBlock must be omitted, not reported as 0", result.containsKey("coldHourBlock"))
    }

    @Test fun `compacted hot tables use physical on-disk row counts instead of hydrated logical counts`() {
        val countQueries = mutableListOf<String>()
        // Logical counts returned by WhoopRepository.storageRowCounts():
        // - hr has 1,000,000 logical rows (10,000 physical hot + 990,000 compacted in coldHourBlock)
        // - gravity has 500,000 logical rows (0 physical hot — 100% compacted into coldHourBlock)
        // - events is NOT compacted (50 physical rows; must NOT trigger a redundant COUNT(*) scan)
        val logicalCounts = mapOf(
            "hr" to 1_000_000,
            "gravity" to 500_000,
            "events" to 50,
            "rr" to 0,
        )
        val result = StorageFootprint.estimateBlocking(logicalCounts, sampleRows = 500) { sql, _ ->
            if (sql.startsWith("SELECT COUNT(*)")) countQueries += sql
            when {
                sql == "SELECT COUNT(*) FROM `hrSample`" -> listOf(rowOf("c" to 10_000L))
                sql == "SELECT COUNT(*) FROM `gravitySample`" -> listOf(rowOf("c" to 0L))
                sql == "SELECT COUNT(*) FROM `coldHourBlock`" -> listOf(rowOf("c" to 500L))
                sql.startsWith("PRAGMA table_info(") -> listOf(rowOf("name" to "ts"), rowOf("name" to "payload"))
                sql.contains("FROM `hrSample`") -> listOf(rowOf("avg" to 32.0))
                sql.contains("FROM `event`") -> listOf(rowOf("avg" to 40.0))
                sql.contains("FROM `coldHourBlock`") -> listOf(rowOf("avg" to 4_000.0))
                else -> emptyList()
            }
        }
        // Physical hr bytes = 10,000 * 32 = 320,000 (NOT 1,000,000 * 32 = 32,000,000!)
        assertEquals(320_000, result["hr"])
        // Fully compacted gravity has 0 physical hot rows -> omitted from hot table bytes
        assertFalse("fully compacted hot table with 0 physical rows must be omitted", result.containsKey("gravity"))
        // Cold compressed bytes = 500 * 4,000 = 2,000,000
        assertEquals(2_000_000, result["coldHourBlock"])
        // Uncompacted events reuses rowCounts directly = 50 * 40 = 2,000 without COUNT(*)
        assertEquals(2_000, result["events"])
        assertFalse("uncompacted table must reuse passed rowCounts", countQueries.any { it.contains("event") })
        assertFalse("zero-count compacted table must skip COUNT(*)", countQueries.any { it.contains("rrInterval") })
    }
}
