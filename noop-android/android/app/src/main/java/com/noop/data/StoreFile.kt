package com.noop.data

import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes

/**
 * Goose never lets Android delete a store. Android's own error handler deletes a database that it finds damaged, so every open of a
 * store file with Android's SQLite is made here, with one that deletes nothing: the file stays, and the damage is thrown.
 */
object StoreFile {
    private const val ASIDE = ".damaged-"

    internal val keepsTheFile = DatabaseErrorHandler { db -> Log.w("StoreFile", "damaged, and kept as it is: ${db.path}") }

    /**
     * [flags] are those of [SQLiteDatabase.openDatabase]. A damaged file throws `SQLiteDatabaseCorruptException`, here or, opened to read
     * only, at the first read.
     */
    fun open(path: String, flags: Int): SQLiteDatabase = SQLiteDatabase.openDatabase(path, null, flags, keepsTheFile)

    private val besides = listOf("-wal", "-journal", "-shm")

    /**
     * Gives a damaged file another name, with everything SQLite keeps beside it. The log goes first: SQLite deletes one that it finds
     * beside a new file. The file itself goes last, so where it is missing beside its log, the phone died half way ([isHalfAside]), and
     * this goes on under the same name. False when the phone could not do it.
     */
    internal fun putAside(file: File): Boolean {
        var atMs = begunAsideAtMs(file) ?: System.currentTimeMillis()
        while (File("${file.path}$ASIDE$atMs").exists()) atMs++
        val aside = File("${file.path}$ASIDE$atMs")
        val isMoved = besides.all { part ->
            val from = File(file.path + part)
            !from.exists() || from.renameTo(File(aside.path + part))
        } && (if (file.exists()) file.renameTo(aside) else runCatching { aside.createNewFile() }.getOrDefault(false))
        Log.w("StoreFile", "damaged, and " + (if (isMoved) "put aside" else "could not be put aside") + ": ${file.path}")
        return isMoved
    }

    /** Whether [file] was being put aside when the phone died. It is still there, without its log. */
    internal fun isHalfAside(file: File): Boolean = begunAsideAtMs(file) != null

    private fun begunAsideAtMs(file: File): Long? {
        val names = file.parentFile?.list().orEmpty().filter { it.startsWith(file.name + ASIDE) }
        return besides.firstNotNullOfOrNull { part ->
            names.firstOrNull { it.endsWith(part) && it.removeSuffix(part) !in names }
                ?.removeSuffix(part)?.substringAfter(ASIDE)?.toLongOrNull()
        }
    }

    /** When the store of this [name] was last put aside because it was damaged, and null when it never was. */
    fun putAsideAtMs(context: Context, name: String): Long? {
        val file = context.getDatabasePath(name)
        return file.parentFile?.list().orEmpty().mapNotNull { it.substringAfter("${file.name}$ASIDE", "").toLongOrNull() }.maxOrNull()
    }

    /** What the store of this [name] takes on the disk, with what was put aside of it. */
    fun sizeBytes(context: Context, name: String): Long {
        val file = context.getDatabasePath(name)
        return file.parentFile?.listFiles().orEmpty().filter { it.isFile && it.name.startsWith(file.name) }.sumOf { it.length() }
    }

    /** Which file stands at [file] on disk, by its inode/device key, or null when unlinked or unreadable. */
    internal fun standingAt(file: File): Any? = runCatching {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java).fileKey()
    }.getOrNull()
}

/**
 * The same rule for a store that Android's SQLite keeps open: the strap's three ledgers and the index of the MG waves. Goose goes on
 * without what one of them knew, and none of them may stop a sync. So a damaged file is put aside whole and a new one begins. The
 * call that met the damage fails like any other, and the next one has the new file. That there was an older one is not forgotten:
 * [StoreFile.putAsideAtMs].
 */
abstract class StoreOpenHelper private constructor(
    context: Context, name: String, version: Int, private val damage: Damage,
) : SQLiteOpenHelper(context, name, null, version, damage) {
    constructor(context: Context, name: String, version: Int) : this(context, name, version, Damage())

    private class Damage : DatabaseErrorHandler {
        @Volatile var isFound = false
        override fun onCorruption(db: SQLiteDatabase) { isFound = true }
    }

    private val file = context.getDatabasePath(name)
    private var isLookedAt = false
    private var hasOpened = false
    private var openedAt: Any? = null

    /** Held by whoever uses the file, from asking for it until done. So nobody has it open while it is put aside. */
    val lock = Any()

    override fun close() = synchronized(lock) {
        hasOpened = false
        openedAt = null
        isLookedAt = false
        super.close()
    }

    /**
     * False once the file this helper opened has been unlinked or replaced on disk: an open descriptor
     * would otherwise keep reading the deleted inode. Before any connection is opened, no descriptor is held.
     */
    internal fun matchesOnDisk(target: File): Boolean = synchronized(lock) {
        target == file && (!hasOpened || (target.exists() && StoreFile.standingAt(target) == openedAt))
    }

    override fun getWritableDatabase(): SQLiteDatabase = orANewOne { super.getWritableDatabase() }

    override fun getReadableDatabase(): SQLiteDatabase = orANewOne { super.getReadableDatabase() }

    /** For what can be done twice: a file that turns out damaged on the way is put aside, and [action] runs once more, on the new one. */
    fun <T> twiceAtMost(action: (SQLiteDatabase) -> T): T = synchronized(lock) {
        try {
            action(writableDatabase)
        } catch (_: SQLiteDatabaseCorruptException) {
            damage.isFound = true
            action(writableDatabase)
        }
    }

    private fun openTracked(open: () -> SQLiteDatabase): SQLiteDatabase {
        val db = open()
        hasOpened = true
        openedAt = StoreFile.standingAt(file)
        return db
    }

    private fun orANewOne(open: () -> SQLiteDatabase): SQLiteDatabase = synchronized(lock) {
        if (hasOpened && (!file.exists() || StoreFile.standingAt(file) != openedAt)) close()
        if (!isLookedAt) {
            isLookedAt = true
            if (StoreFile.isHalfAside(file)) damage.isFound = true
        }
        if (damage.isFound) putAside()
        try {
            openTracked(open)
        } catch (_: SQLiteDatabaseCorruptException) {
            damage.isFound = true
            putAside()
            openTracked(open)
        }
    }

    /** Where the phone cannot do it, the file goes on saying that it is damaged, and the next call tries again. */
    private fun putAside() {
        close()
        if (!StoreFile.putAside(file)) throw SQLiteDatabaseCorruptException("damaged, and could not be put aside: ${file.name}")
        damage.isFound = false
    }
}

/**
 * The one helper of a store in this process, whoever asks. A second one would delete the log of a new file by its name, when it
 * closes the old one that was put aside.
 */
internal class OneStore<T : StoreOpenHelper>(private val name: String, private val make: (Context, String) -> T) {
    private var open: Pair<File, T>? = null

    @Synchronized
    fun helper(context: Context): T {
        val app = context.applicationContext
        val file = app.getDatabasePath(name)
        val existing = open
        if (existing != null) {
            if (existing.first == file && existing.second.matchesOnDisk(file)) {
                return existing.second
            }
            runCatching { existing.second.close() }
            open = null
        }
        return make(app, name).also { open = file to it }
    }
}
