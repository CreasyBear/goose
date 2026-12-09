package com.noop.core

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.noop.biohack.SqliteBiohackStore
import com.noop.data.GooseBackupPrefsCodec
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipFile

/** Verify the actual ZIP members before publishing a backup or handing it to the native importer. */
internal object DoseArchive {
    const val CORE = "noop-backup.sqlite"
    const val PREPARED = "prepared-core.sqlite"
    const val SWAP_MARKER = "prepare-dose-swap"
    private const val SETTINGS = "settings.json"
    private const val MANIFEST = "manifest.json"
    private const val JOURNAL = SqliteBiohackStore.DEFAULT_DB_NAME
    private val prefs = GooseBackupPrefsCodec.ENTRY_NAME

    class Oversize(val entry: String) : IOException()

    fun pending(context: Context) = File(context.filesDir, "dose-archive-restore")

    internal fun optionalMetadata(file: File): JSONObject? {
        if (!file.isFile) return null
        return try { JSONObject(file.readText()) } catch (_: org.json.JSONException) { null }
    }

    /** A plain SQLite backup and old archives without a journal use the original core-only importer. */
    fun validate(archive: File, dir: File, allowOversize: Boolean, expectedDigest: String? = null): Boolean {
        val magic = ByteArray(4)
        archive.inputStream().use { it.read(magic) }
        if (magic[0] != 80.toByte() || magic[1] != 75.toByte()) {
            if (expectedDigest != null) throw IOException("The backup is incomplete.")
            return false
        }
        dir.mkdirs()
        val extras = File(dir, "restored-extras").apply { mkdirs() }
        ZipFile(archive).use { zip ->
            val relevant = setOf(SETTINGS, MANIFEST, CORE, JOURNAL, prefs, CoreBackup.LINK_LEDGER_ENTRY, "defaults.plist")
            // Swift's archive reader selects by basename, including archives made inside a subdirectory.
            val members = zip.entries().asSequence().filterNot { it.isDirectory }
                .groupBy { it.name.substringAfterLast('/') }.filterKeys { it in relevant }
            if (members.values.any { it.size != 1 }) throw IOException("Duplicate backup member.")
            fun extract(name: String, dest: File, limit: Long): File? {
                val entry = members[name]?.single() ?: return null
                if (entry.size !in 0..limit) throw Oversize(name)
                zip.getInputStream(entry).use { input ->
                    dest.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var size = 0L
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            size += n
                            if (size > limit || size > entry.size) throw Oversize(name)
                            output.write(buffer, 0, n)
                        }
                        if (size != entry.size) throw IOException("Incomplete backup member.")
                        output.fd.sync()
                    }
                }
                return dest
            }
            fun metadata(name: String, dest: File, limit: Long = 1048576): JSONObject? =
                extract(name, dest, limit)?.let(::optionalMetadata)
            val manifest = metadata(MANIFEST, File(dir, MANIFEST))
            val settings = metadata(SETTINGS, File(dir, "restored-settings.json"))
            val meta = metadata(prefs, File(extras, prefs), 8388608)
            val claimed = listOfNotNull(expectedDigest, manifest?.optString(CoreBackup.JOURNAL_DIGEST)?.ifBlank { null },
                settings?.optString(CoreBackup.JOURNAL_DIGEST)?.ifBlank { null }, meta?.optString(CoreBackup.JOURNAL_DIGEST)?.ifBlank { null })
            if (JOURNAL !in members && claimed.isEmpty()) return false
            val journal = extract(JOURNAL, File(extras, JOURNAL), 134217728) ?: throw IOException("Missing dose journal.")
            CoreBackup.validateJournal(journal)
            if (claimed.isNotEmpty()) {
                val digest = CoreBackup.digest(journal)
                if (claimed.any { it != digest } || meta?.optString(CoreBackup.JOURNAL_DIGEST) != digest) throw IOException("Dose journal differs from its saved copy.")
                val core = extract(CORE, File(dir, CORE), if (allowOversize) Long.MAX_VALUE else 5368709120L)
                    ?: throw IOException("Missing core database.")
                try {
                    if (CoreBackup.journalFoodCut(core, journal) != meta.optString(CoreBackup.FOOD_CUT).ifBlank { null })
                        throw IOException("The food and dose journal come from different saves.")
                } finally { core.delete() }
            }
            extract("defaults.plist", File(extras, "defaults.plist"), 8388608)
            extract(CoreBackup.LINK_LEDGER_ENTRY, File(extras, CoreBackup.LINK_LEDGER_ENTRY), 134217728)
            return true
        }
    }

    /** Called before opening either database, only when a validated replacement survived process death. */
    fun resume(context: Context) {
        val dir = pending(context)
        val candidate = File(dir, PREPARED)
        if (!candidate.isFile) return
        val journal = File(dir, "restored-extras/$JOURNAL")
        val expected = File(dir, SWAP_MARKER).readText()
        check(expected == CoreBackup.digest(journal)) { "The staged dose journal has changed." }
        CoreBackup.validateJournal(journal)
        SQLiteDatabase.openDatabase(candidate.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            check(db.isDatabaseIntegrityOk) { "The staged core is unreadable." }
        }
        val metadata = optionalMetadata(File(dir, "restored-extras/$prefs"))
        metadata?.optString(CoreBackup.JOURNAL_DIGEST)?.takeIf { it.isNotBlank() }?.let { advertised ->
            check(advertised == expected && CoreBackup.journalFoodCut(candidate, journal) ==
                metadata.optString(CoreBackup.FOOD_CUT).ifBlank { null }) { "The staged food and dose journal differ." }
        }
        val dest = File(context.filesDir, "core/noop-core.sqlite")
        val temp = File.createTempFile("restore-", ".sqlite", dest.parentFile)
        try {
            candidate.inputStream().use { input -> temp.outputStream().use { out -> input.copyTo(out); out.fd.sync() } }
            for (suffix in listOf("-wal", "-shm", "-journal")) Files.deleteIfExists(File(dest.path + suffix).toPath())
            Files.move(temp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            val result = CoreBackup.finalizeImport(context, dir, CoreBackup.Result.Imported)
            check(result !is CoreBackup.Result.Failed) { "Restart to finish restoring the saved journal." }
            retire(dir)
        } finally { temp.delete() }
    }

    private const val FAILED_NOTE = "dose-archive-restore-failed.txt"

    /** Set when a staged restore could not finish; cleared by the next successful restore or by the owner. */
    fun failedRestoreNote(context: Context): String? =
        File(context.filesDir, FAILED_NOTE).takeIf { it.isFile }?.readText()

    fun clearFailedRestoreNote(context: Context) { File(context.filesDir, FAILED_NOTE).delete() }

    /** App start must never die on a staged restore that cannot finish: drop it, leave a note, and open. */
    fun resumeOrSetAside(context: Context) {
        try {
            resume(context)
        } catch (e: Exception) {
            android.util.Log.e("DoseArchive", "Staged restore could not finish; dropped", e)
            // The staged copy holds a whole store: keep only a small note so the next restore has room.
            File(context.filesDir, FAILED_NOTE).writeText(
                "The last restore did not finish and was cancelled. Your data may be only partly restored. Restore again from your backup.",
            )
            pending(context).deleteRecursively()
        }
    }

    fun retire(dir: File) {
        File(dir.parentFile, FAILED_NOTE).delete()
        val completed = File(dir.parentFile, "completed-dose-archive")
        completed.deleteRecursively()
        Files.move(dir.toPath(), completed.toPath(), StandardCopyOption.ATOMIC_MOVE)
        completed.deleteRecursively()
    }
}
