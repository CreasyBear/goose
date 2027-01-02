package com.noop.biohack

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull

/** Every row of every table of a journal: the table, the row's key, and what each column holds, with its SQLite type. */
internal typealias Records = Map<String, Map<String, Map<String, String?>>>

/**
 * A dose journal as the builds 0.2.0 to 0.2.2 left it on a phone: made up, with a record in every table. It is the file that the
 * core's own tripwire opens (`Packages/GooseBiohack/Tests/Fixtures/journal-v5-sample.sql`).
 */
internal object V5Journal {
    fun write(file: File) {
        file.parentFile?.mkdirs()
        val lines = InstrumentationRegistry.getInstrumentation().context.assets.open("journal-v5-sample.sql")
            .bufferedReader().use { it.readLines() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            lines.filter { it.isNotBlank() && !it.startsWith("--") }.forEach { db.execSQL(it) }
        }
    }

    fun records(file: File): Records = BiohackFileGate.journal.kotlinSide {
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.texts("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'").associateWith { table ->
                val key = db.texts("SELECT name FROM pragma_table_info('$table') WHERE pk > 0 ORDER BY pk")
                val rows = mutableMapOf<String, Map<String, String?>>()
                db.rawQuery("SELECT * FROM $table", null).use { c ->
                    while (c.moveToNext()) {
                        val row = (0 until c.columnCount).associate { c.getColumnName(it) to c.cell(it) }
                        rows[key.joinToString("|") { row[it].orEmpty() }] = row
                    }
                }
                rows
            }
        }
    }

    /** Every record of [old] is in [now], and each of its columns holds what it held, but for those in [except] (`table.column`). */
    fun assertKept(old: Records, now: Records, except: Set<String> = emptySet()) {
        for ((table, rows) in old) for ((key, row) in rows) {
            val found = now[table]?.get(key)
            assertNotNull("$table $key is gone", found)
            for ((column, value) in row) {
                if ("$table.$column" !in except) assertEquals("$table $key $column", value, found!![column])
            }
        }
    }

    /** The keys of the records that [now] has and [old] has not, by table. */
    fun added(old: Records, now: Records): Map<String, Set<String>> =
        now.mapValues { (table, rows) -> rows.keys - old[table].orEmpty().keys }.filterValues { it.isNotEmpty() }

    private fun SQLiteDatabase.texts(sql: String): List<String> =
        rawQuery(sql, null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

    private fun Cursor.cell(index: Int): String? = when (getType(index)) {
        Cursor.FIELD_TYPE_NULL -> null
        Cursor.FIELD_TYPE_INTEGER -> "integer ${getLong(index)}"
        Cursor.FIELD_TYPE_FLOAT -> "real ${getDouble(index)}"
        else -> "text ${getString(index)}"
    }
}
