package com.noop.core

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CancellationException

/**
 * Room has no writer in this build. Keep its SQLite files together under their original names
 * and publish only a receipt. The live store is files/core/noop-core.sqlite.
 */
object CoreRoomAdoption {
    private const val TAG = "CoreRoomAdoption"
    private const val PREFS = "forge"
    private const val KEY_ADOPTED_AT = "coreRoomAdoptedAt"

    internal const val ROOM_DB_NAME = "noop_whoop.db"
    internal const val LEGACY_DB_NAME = "noop_whoop-legacy.db"
    internal const val KEEP_MS = 30L * 24 * 60 * 60 * 1000

    private val SIDECARS = listOf("-wal", "-shm", "-journal")

    sealed interface Outcome {
        data object NotNeeded : Outcome
        data class Adopted(val copiedRows: Int) : Outcome
        data class Failed(val why: String) : Outcome
    }

    private fun recovery(context: Context) = Recovery(context.getDatabasePath(ROOM_DB_NAME)) {
        // Only the old, renamed copy can have this stamp. It never authorises removing a new source.
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_ADOPTED_AT, 0L)
    }

    /** Called off the main thread under the activity's existing live writer admission. */
    @Synchronized
    fun adoptIfNeeded(context: Context, nowMs: Long = System.currentTimeMillis()): Outcome {
        val outcome = recovery(context).adopt(nowMs) { importRoom(context, it) }
        if (outcome is Outcome.Adopted) {
            CoreRuntime.noteDataChanged()
            Log.i(TAG, "adopted Room: ${outcome.copiedRows} rows")
        }
        return outcome
    }

    private fun importRoom(context: Context, room: File): Outcome {
        if (!CoreRuntime.available) return Outcome.Failed("noCore")
        if (!CoreShadowHost.openStore(context)) return Outcome.Failed("noStore")
        val answer = CoreRuntime.call("store.adoptRoom", JSONObject().put("path", room.path).toString())
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: return Outcome.Failed("noAnswer").also { Log.e(TAG, "the core gave no answer") }
        if (!answer.optBoolean("ok")) {
            val why = answer.optString("error", "unknown")
            Log.e(TAG, "adoption failed: $why ${answer.optString("detail")}")
            return Outcome.Failed(why)
        }
        val copied = answer.optJSONObject("copied") ?: return Outcome.Failed("noAnswer")
        return Outcome.Adopted(copied.keys().asSequence().sumOf { copied.getInt(it) })
    }

    /** Read-only on startup. Expiry work also goes through the foreground writer. */
    fun pending(context: Context): Boolean = recovery(context).pending(System.currentTimeMillis())

    internal fun shouldDeleteLegacy(adoptedAtMs: Long, nowMs: Long): Boolean =
        adoptedAtMs > 0 && nowMs >= adoptedAtMs && nowMs - adoptedAtMs >= KEEP_MS

    fun legacyBytes(context: Context): Long = recovery(context).legacyBytes()

    @Synchronized
    fun deleteLegacy(context: Context): Boolean = recovery(context).deleteLegacy()

    internal class Recovery(
        private val room: File,
        private val sync: (File) -> Unit = { directory ->
            FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
        },
        private val oldStamp: () -> Long,
    ) {
        private val dir = requireNotNull(room.parentFile)
        private val legacy = File(dir, LEGACY_DB_NAME)
        private val ready = File(dir, "$ROOM_DB_NAME.imported")
        private val done = File(dir, "$ROOM_DB_NAME.adopted")
        private val removing = File(dir, "$ROOM_DB_NAME.removing")

        private fun File.parts() = SIDECARS.map { File(path + it) } + this

        // Only ENOENT means missing. A directory, link or unreadable entry cannot stand in for a database.
        private fun File.stat(ignoreDirectory: Boolean = false): BasicFileAttributes? = try {
            Files.readAttributes(toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                .takeUnless { ignoreDirectory && it.isDirectory }
                ?.also { check(it.isRegularFile) }
        } catch (_: NoSuchFileException) {
            null
        }

        private sealed interface State {
            data object Fresh : State
            data object Import : State
            data object Removing : State
            data class Publish(val rows: Int) : State
            data class Kept(val file: File, val since: Long) : State
        }

        // Capture after SQLite detaches, since it can checkpoint the WAL on close. Never reopen
        // the retained file just to probe it. Check the data-bearing sidecars as well as the main file.
        private fun stamp(): List<String> = room.parts().map { file ->
            file.stat()?.let { "${it.size()}:${it.lastModifiedTime().toMillis()}" } ?: "-"
        }

        private fun state(): State {
            val actual = stamp()
            // An obstruction at an unused destination (e.g. a directory at legacy-wal)
            // is not a sidecar. Never move into it or delete it.
            val oldPrimary = legacy.stat()
            val previous = legacy.parts().filter { it.stat(ignoreDirectory = oldPrimary == null) != null }
            val receipts = listOf(done, ready, removing).filter { it.stat() != null }
            if (previous.isNotEmpty()) {
                // The old mover could stamp success with the primary on one side and a WAL on
                // the other. There is no safe way to infer which database owns a stray WAL.
                check(actual.all { it == "-" } && receipts.isEmpty() && oldPrimary != null && oldPrimary.size() > 0)
                return State.Kept(legacy, oldStamp().also { check(it > 0) })
            }
            if (receipts.isEmpty()) {
                if (actual.all { it == "-" }) return State.Fresh
                check(room.length() > 0)
                return State.Import
            }
            val receipt = receipts.single()
            check(receipt.length() in 1L..512L)
            val record = receipt.readLines()
            val rows = record.first().toInt()
            val since = record[1].toLong()
            val retained = record.drop(2)
            check(rows >= 0 && since > 0 && retained.size == actual.size)
            if (receipt == removing) {
                check(actual.indices.all { actual[it] == "-" || actual[it] == retained[it] })
                return State.Removing
            }
            check(room.length() > 0 && actual == retained)
            return if (receipt == ready) State.Publish(rows) else State.Kept(room, since)
        }

        fun pending(now: Long): Boolean = try {
            when (val current = state()) {
                State.Fresh -> false
                is State.Kept -> shouldDeleteLegacy(current.since, now)
                else -> true
            }
        } catch (_: Exception) {
            true
        }

        private fun move(from: File, to: File) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
            try {
                sync(dir)
            } catch (failure: Exception) {
                // Keep the already synced receipt pending if publication could not be confirmed.
                if (to == done) Files.move(done.toPath(), ready.toPath(), StandardCopyOption.ATOMIC_MOVE)
                throw failure
            }
        }

        fun adopt(now: Long, importRoom: (File) -> Outcome): Outcome {
            try {
                val current = state()
                when (current) {
                    State.Fresh -> return Outcome.NotNeeded
                    State.Removing -> {
                        remove(room)
                        return Outcome.NotNeeded
                    }
                    is State.Kept -> {
                        if (shouldDeleteLegacy(current.since, now)) remove(current.file)
                        return Outcome.NotNeeded
                    }
                    State.Import, is State.Publish -> Unit
                }
                // Establish that the receipt directory is writable before asking the core to commit.
                check(now > 0)
                val temp = File.createTempFile("room-adoption-", ".tmp", dir)
                val rows: Int
                try {
                    rows = if (current is State.Publish) current.rows else {
                        val answer = importRoom(room)
                        if (answer !is Outcome.Adopted) return answer
                        answer.copiedRows
                    }
                    // Re-date the receipt on retry. A long interruption must not consume retention.
                    check(rows >= 0 && state() == current)
                    val record = (listOf(rows, now) + stamp()).joinToString("\n")
                    FileOutputStream(temp).use {
                        it.write(record.toByteArray())
                        it.fd.sync()
                    }
                    move(temp, ready)
                } finally {
                    temp.delete()
                }
                check(state() == State.Publish(rows))
                move(ready, done)
                check(state() == State.Kept(room, now))
                return Outcome.Adopted(rows)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                return Outcome.Failed("roomRecovery:${e.javaClass.simpleName}")
            }
        }

        fun legacyBytes(): Long = runCatching {
            (state() as? State.Kept)?.file?.parts()?.sumOf { it.length() } ?: 0L
        }.getOrDefault(0L)

        fun deleteLegacy(): Boolean = runCatching {
            when (val current = state()) {
                State.Fresh -> true
                is State.Kept -> {
                    remove(current.file)
                    true
                }
                else -> false
            }
        }.getOrDefault(false)

        private fun remove(file: File) {
            if (file == room && done.stat() != null) move(done, removing)
            for (part in file.parts()) Files.deleteIfExists(part.toPath())
            sync(dir)
            if (file == room) {
                Files.delete(removing.toPath())
                sync(dir)
            }
        }
    }
}
