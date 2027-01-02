package com.noop.core

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.noop.biohack.BiohackStoreProvider
import com.noop.data.GooseBackupPrefsCodec
import com.noop.data.StoreFile
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.zip.ZipFile

/** Verify the actual ZIP members before publishing a backup or handing it to the native importer. */
internal object DoseArchive {
    const val CORE = "noop-backup.sqlite"
    const val PREPARED = "prepared-core.sqlite"
    const val SWAP_MARKER = "prepare-dose-swap"
    private const val PENDING_OPERATION = "restore-operation.json"
    private const val ROLLBACK_DIR = "dose-archive-rollback"
    private const val ROLLBACK_CORE = "old-core.sqlite"
    private const val ROLLBACK_JOURNAL = "old-journal.sqlite"
    private const val ROLLBACK_META = "rollback-meta.json"
    private const val ROLLBACK_DEFAULTS = "old-defaults.plist"
    private const val SETTINGS = "settings.json"
    private const val MANIFEST = "manifest.json"
    private const val JOURNAL = BiohackStoreProvider.DEFAULT_DB_NAME
    private val prefs = GooseBackupPrefsCodec.ENTRY_NAME
    private val SQLITE_MAGIC = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

    /** Process-wide quarantine latched when a post-swap rollback itself failed. */
    private val recoveryQuarantined = java.util.concurrent.atomic.AtomicBoolean(false)

    class Oversize(val entry: String) : IOException()

    fun pending(context: Context) = File(context.filesDir, "dose-archive-restore")
    internal fun rollbackDir(context: Context) = File(context.filesDir, ROLLBACK_DIR)

    /** The live core store's path. Its contents are read only through [CoreStoreFile]; this path is for file moves. */
    internal fun coreFile(context: Context) = CoreStoreFile.file(context)
    internal fun journalFile(context: Context) = context.getDatabasePath(JOURNAL)

    internal fun isRecoveryQuarantined(context: Context? = null): Boolean =
        recoveryQuarantined.get() || (context != null && hasArmedRollback(context))

    internal fun markRecoveryQuarantined() {
        recoveryQuarantined.set(true)
    }

    internal fun clearRecoveryQuarantineForTest() {
        recoveryQuarantined.set(false)
    }

    internal fun copyFileWithSync(src: File, dest: File) {
        dest.parentFile?.mkdirs()
        val temp = File.createTempFile("copy-", ".sqlite", dest.parentFile)
        try {
            src.inputStream().use { input ->
                temp.outputStream().use { out ->
                    input.copyTo(out)
                    out.fd.sync()
                }
            }
            Files.move(temp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            temp.delete()
        }
    }

    /** Opens [file] with Android's SQLite: a copy, or a store the core's library cannot have open (see [CoreStoreFile]). */
    internal fun verifySqliteReadable(file: File) {
        checkSqliteHeader(file)
        StoreFile.open(file.path, SQLiteDatabase.OPEN_READONLY).use { db ->
            if (!db.isDatabaseIntegrityOk) {
                throw IOException("SQLite integrity check failed for ${file.name}")
            }
        }
    }

    /** The file is at least a header long and starts with SQLite's magic: plain reads, no SQLite. */
    internal fun checkSqliteHeader(file: File) {
        if (!file.isFile || file.length() < 16L) {
            throw IOException("SQLite image is missing or truncated: ${file.name}")
        }
        val header = ByteArray(16)
        file.inputStream().use { input ->
            if (input.read(header) != 16 || !header.contentEquals(SQLITE_MAGIC)) {
                throw IOException("File is not a valid SQLite database: ${file.name}")
            }
        }
    }

    /** Moves a verified snapshot [temp] over [dest] in one rename, dropping sidecars that belonged to the old [dest]. */
    internal fun placeSnapshot(temp: File, dest: File) {
        for (suffix in listOf("-wal", "-shm", "-journal")) {
            Files.deleteIfExists(File(dest.path + suffix).toPath())
        }
        Files.move(temp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /**
     * Produces a consistent, standalone SQLite rollback image at [dest] (Finding #2).
     *
     * Prefers `VACUUM INTO` (captures the latest committed WAL state into a self-contained database
     * even if another connection holds an older read snapshot). When falling back to
     * `PRAGMA wal_checkpoint(TRUNCATE)`, strictly verifies `busy == 0 && log == checkpointed` and
     * zero residual WAL bytes before copying — failing loudly before any live file is touched if
     * consistency cannot be guaranteed.
     */
    internal fun snapshotDatabaseForRollback(
        src: File,
        dest: File,
        forceLegacyFallback: Boolean = false,
    ) {
        if (!src.isFile || src.length() < 16L) {
            throw IOException("Cannot snapshot missing or empty SQLite store: ${src.name}")
        }
        dest.parentFile?.mkdirs()
        val temp = File.createTempFile("snap-", ".sqlite", dest.parentFile)
        temp.delete() // VACUUM INTO requires target not to exist yet.
        try {
            var captured = false
            val tryVacuum = !forceLegacyFallback && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R
            if (tryVacuum) {
                try {
                    StoreFile.open(src.path, SQLiteDatabase.OPEN_READONLY).use { db ->
                        db.execSQL("VACUUM INTO ?", arrayOf(temp.absolutePath))
                    }
                    captured = temp.isFile && temp.length() >= 16L
                } catch (e: android.database.sqlite.SQLiteException) {
                    temp.delete()
                    val msg = e.message.orEmpty().lowercase(java.util.Locale.US)
                    val unsupported = msg.contains("near \"into\"") || msg.contains("syntax error") || msg.contains("not supported")
                    if (!unsupported) throw IOException("VACUUM INTO rollback snapshot failed: ${e.message}", e)
                }
            }
            if (!captured) {
                try {
                    val flags = SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING
                    StoreFile.open(src.path, flags).use { db ->
                        db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { c ->
                            if (!c.moveToFirst()) {
                                throw IOException("WAL checkpoint returned no status row for ${src.name}")
                            }
                            val busy = c.getInt(0)
                            val logFrames = c.getInt(1)
                            val checkpointedFrames = c.getInt(2)
                            if (busy != 0 || logFrames != checkpointedFrames) {
                                throw IOException(
                                    "WAL checkpoint busy or incomplete for ${src.name} " +
                                        "(busy=$busy, log=$logFrames, checkpointed=$checkpointedFrames)",
                                )
                            }
                        }
                    }
                } catch (e: android.database.sqlite.SQLiteException) {
                    throw IOException("WAL checkpoint failed for ${src.name}: ${e.message}", e)
                }
                val walFile = File("${src.path}-wal")
                if (walFile.isFile && walFile.length() > 0L) {
                    throw IOException("Residual non-empty WAL remained after checkpoint for ${src.name} (${walFile.length()} bytes)")
                }
                copyFileWithSync(src, temp)
            } else {
                java.io.FileOutputStream(temp, true).use { it.fd.sync() }
            }
            verifySqliteReadable(temp)
            for (suffix in listOf("-wal", "-shm", "-journal")) {
                Files.deleteIfExists(File(dest.path + suffix).toPath())
            }
            Files.move(temp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            temp.delete()
        }
    }

    enum class RestoreCommitPhase {
        ARMED,
        ROLLING_BACK,
        COMMITTED,
        SETTLED,
        ROLLED_BACK,
        QUARANTINED,
    }

    /** The settings files that a restore writes. They go back with the two stores, and the debt of the scoring is in the first. */
    private val SETTINGS_FILES = listOf(com.noop.prefs.NoopPrefs.NAME, com.noop.prefs.ProfileStore.PREFS, com.noop.ble.PuffinExperiment.PREFS)

    /** In records that an older build made, which kept only these keys of the first file. */
    private const val SCORING_PREF_PREFIX = "noop.score."

    /** The core's own settings, as a file. A restore replaces it with the backup's. */
    internal fun coreDefaults(context: Context) = File(context.filesDir, "core-home/config/defaults.plist")

    private fun settingsOf(context: Context, file: String) = context.getSharedPreferences(file, Context.MODE_PRIVATE)

    /** Every setting of [SETTINGS_FILES], by file. */
    private fun snapshotSettings(context: Context): JSONObject {
        val files = JSONObject()
        for (file in SETTINGS_FILES) {
            val items = org.json.JSONArray()
            for ((key, value) in settingsOf(context, file).all) {
                val item = JSONObject().put("k", key)
                when (value) {
                    is Long -> item.put("t", "long").put("v", value)
                    is Int -> item.put("t", "int").put("v", value)
                    is Float -> item.put("t", "float").put("v", value.toRawBits())
                    is Boolean -> item.put("t", "bool").put("v", value)
                    is String -> item.put("t", "string").put("v", value)
                    is Set<*> -> item.put("t", "stringSet").put("v", org.json.JSONArray(value.filterIsInstance<String>().sorted()))
                    else -> continue
                }
                items.put(item)
            }
            files.put(file, items)
        }
        return files
    }

    /** Puts the settings back as [meta] has them. It can run again after a stop. */
    private fun restoreSettings(context: Context, dir: File, meta: JSONObject) {
        val files = meta.optJSONObject("priorSettings")
        if (files != null) {
            for (file in SETTINGS_FILES) files.optJSONArray(file)?.let { putBack(settingsOf(context, file), it) }
        } else {
            meta.optJSONArray("priorScoringPrefs")?.let { putBack(settingsOf(context, com.noop.prefs.NoopPrefs.NAME), it, SCORING_PREF_PREFIX) }
        }
        if (meta.has("coreDefaultsExisted")) {
            val live = coreDefaults(context)
            if (meta.getBoolean("coreDefaultsExisted")) copyFileWithSync(File(dir, ROLLBACK_DEFAULTS), live)
            else Files.deleteIfExists(live.toPath())
        }
    }

    /** [items] take the place of all that is in [prefs] under [prefix]. */
    private fun putBack(prefs: android.content.SharedPreferences, items: org.json.JSONArray, prefix: String = "") {
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith(prefix) }.forEach(editor::remove)
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            val key = item.getString("k")
            when (item.getString("t")) {
                "long" -> editor.putLong(key, item.getLong("v"))
                "int" -> editor.putInt(key, item.getInt("v"))
                "float" -> editor.putFloat(key, Float.fromBits(item.getInt("v")))
                "bool" -> editor.putBoolean(key, item.getBoolean("v"))
                "string" -> editor.putString(key, item.getString("v"))
                "stringSet" -> {
                    val values = item.getJSONArray("v")
                    editor.putStringSet(key, (0 until values.length()).mapTo(linkedSetOf()) { values.getString(it) })
                }
            }
        }
        check(editor.commit()) { "The settings from before the restore were not written." }
    }

    internal fun ensureCommittedScoringGeneration(context: Context, targetGeneration: Long) {
        while (com.noop.prefs.NoopPrefs.scoringStoreGeneration(context) < targetGeneration) {
            com.noop.prefs.NoopPrefs.bumpScoringStoreGenerationSync(context)
        }
    }

    private fun writeMetaAtomic(metaFile: File, meta: JSONObject) {
        val metaTemp = File.createTempFile("meta-", ".json", metaFile.parentFile)
        try {
            metaTemp.outputStream().use { out ->
                out.write(meta.toString().toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            Files.move(metaTemp.toPath(), metaFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            syncDirectory(checkNotNull(metaFile.parentFile))
        } finally {
            metaTemp.delete()
        }
    }

    /** Preflight target free space covering `db + WAL + SHM + staging + anchor`. */
    internal fun requiredSwapSpaceBytes(vararg files: File): Long {
        var total = 0L
        for (file in files) {
            if (file.isFile) {
                total += file.length()
                val wal = File("${file.path}-wal")
                val shm = File("${file.path}-shm")
                if (wal.isFile) total += wal.length()
                if (shm.isFile) total += shm.length()
            }
        }
        // Reserve room for staging + anchor + headroom.
        return total * 3L + (4L * 1024L * 1024L)
    }

    internal fun checkFreeSpace(targetDir: File, requiredBytes: Long) {
        val dir = if (targetDir.exists()) targetDir else (targetDir.parentFile ?: targetDir)
        val usable = dir.usableSpace
        if (usable > 0L && usable < requiredBytes) {
            throw IOException("Insufficient disk space for safe swap (available=$usable, required=$requiredBytes).")
        }
    }

    /** Computes a portable file identity string `(length, lastModified)` for the durable `ARMED` marker. */
    private fun fileIdentity(file: File): String =
        if (!file.isFile) "absent" else "${file.length()}:${file.lastModified()}"

    /**
     * Captures a durable, consistent rollback copy of BOTH the live core database AND live dose
     * journal, and of the settings that a restore writes, before any of them is modified.
     *
     * Preflights free space, prefers Swift's migration-free `biohack.backupSnapshot` under
     * `SCOPED_RESTORE_EXCLUSIVE` (checking `walBusy == 0 && integrityOk` + SHA-256), `fsync`s anchor
     * and marker, explicitly records `oldExists`, and refuses new restores whenever an earlier
     * rollback image is still armed or quarantined unless [allowExistingArmed] is explicitly set.
     */
    internal fun captureRollbackSnapshot(
        context: Context,
        forceLegacyWalCheckpoint: Boolean = false,
        allowExistingArmed: Boolean = false,
        operationId: String = java.util.UUID.randomUUID().toString(),
        kind: String = "NOOPBAK_RESTORE",
        stagedFile: File? = null,
        coreSnapshotter: (File, File) -> Unit = { _, dest -> CoreStoreFile.snapshotTo(context, dest, forceLegacyWalCheckpoint) },
        journalSnapshotter: (Context, File, File) -> Unit = { ctx, src, dest ->
            val snapshotted = if (!forceLegacyWalCheckpoint && CoreBiohack.available) {
                runCatching {
                    val admission = com.noop.NoopApplication.writerAdmissionOrNull(ctx)
                    val scoped = admission?.currentScopedRestoreToken()
                    if (scoped != null) {
                        val res = kotlinx.coroutines.runBlocking {
                            CoreBiohack.backupSnapshot(src.absolutePath, dest.absolutePath, ticket(src, scoped))
                        }
                        check(res.created && res.walBusy == 0 && res.integrityOk) {
                            "backupSnapshot refused (created=${res.created}, walBusy=${res.walBusy}, integrityOk=${res.integrityOk})"
                        }
                        val actualSha = CoreBackup.digest(dest)
                        val expectedSha = res.sha256Hex
                        check(expectedSha.isNullOrBlank() || actualSha.equals(expectedSha, ignoreCase = true)) {
                            "backupSnapshot SHA-256 mismatch"
                        }
                        true
                    } else {
                        false
                    }
                }.getOrDefault(false)
            } else {
                false
            }
            if (snapshotted && dest.isFile) {
                java.io.FileOutputStream(dest, true).use { it.fd.sync() }
                verifySqliteReadable(dest)
            } else {
                dest.delete()
                snapshotDatabaseForRollback(src, dest, forceLegacyWalCheckpoint)
            }
        },
    ): File {
        val dir = rollbackDir(context)
        val metaFile = File(dir, ROLLBACK_META)
        val existingMeta = optionalMetadata(metaFile)
        val alreadyArmed = existingMeta?.optBoolean("armed", false) == true
        if (alreadyArmed || recoveryQuarantined.get()) {
            if (allowExistingArmed && alreadyArmed) {
                return dir
            }
            throw IllegalStateException("A previous restore rollback image is still armed or quarantined; reconcile before starting a new restore.")
        }

        val liveCore = coreFile(context)
        val liveJournal = journalFile(context)
        checkFreeSpace(context.filesDir, requiredSwapSpaceBytes(liveCore, liveJournal))

        deleteChecked(dir)
        check(dir.mkdirs()) { "Could not create rollback directory." }
        syncDirectory(context.filesDir)

        val coreExisted = liveCore.isFile
        if (coreExisted) {
            coreSnapshotter(liveCore, File(dir, ROLLBACK_CORE))
        }

        val journalAnchor = File(dir, ROLLBACK_JOURNAL)
        val journalExisted = liveJournal.isFile
        if (journalExisted) {
            // Swift `biohack.backupSnapshot` acquires swiftSide itself when available; fallback uses kotlinSide.
            if (CoreBiohack.available && !forceLegacyWalCheckpoint &&
                com.noop.NoopApplication.writerAdmissionOrNull(context)?.currentScopedRestoreToken() != null
            ) {
                journalSnapshotter(context, liveJournal, journalAnchor)
            } else {
                com.noop.biohack.BiohackFileGate.journal.kotlinSide { journalSnapshotter(context, liveJournal, journalAnchor) }
            }
        }
        val anchorDigest = if (journalExisted && journalAnchor.isFile) CoreBackup.digest(journalAnchor) else "absent"
        val stagedDigest = if (stagedFile != null && stagedFile.isFile) {
            java.io.FileOutputStream(stagedFile, true).use { it.fd.sync() }
            CoreBackup.digest(stagedFile)
        } else {
            "absent"
        }

        val defaults = coreDefaults(context)
        if (defaults.isFile) copyFileWithSync(defaults, File(dir, ROLLBACK_DEFAULTS))

        val priorGen = com.noop.prefs.NoopPrefs.scoringStoreGeneration(context)
        val storeGen = com.noop.NoopApplication.writerAdmissionOrNull(context)?.currentGeneration() ?: priorGen
        val meta = JSONObject()
            .put("operationId", operationId)
            .put("kind", kind)
            .put("oldFileId", fileIdentity(liveJournal))
            .put("newFileId", stagedFile?.let(::fileIdentity) ?: "pending")
            .put("expectedGeneration", storeGen)
            .put("nextGeneration", storeGen + 1L)
            .put("oldExists", journalExisted)
            .put("anchorDigest", anchorDigest)
            .put("stagedDigest", stagedDigest)
            .put("commitPhase", RestoreCommitPhase.ARMED.name)
            .put("coreExisted", coreExisted)
            .put("journalExisted", journalExisted)
            .put("armed", true)
            .put("targetScoringStoreGeneration", priorGen + 1L)
            .put("priorSettings", snapshotSettings(context))
            .put("coreDefaultsExisted", defaults.isFile)
        writeMetaAtomic(metaFile, meta)
        return dir
    }

    /** What a call to the core about [journal] shows while a restore has the stores to itself. */
    internal fun ticket(journal: File, scoped: com.noop.ProcessWriterAdmission.ScopedRestoreToken) = CoreRuntime.BiohackAdmission.Ticket(
        dbPath = journal.absolutePath,
        openMode = CoreRuntime.BiohackAdmission.OpenMode.SCOPED_RESTORE_EXCLUSIVE,
        operationId = scoped.operationId,
        expectedGeneration = scoped.expectedGeneration,
        scopedRestoreToken = scoped.token,
    )

    /** True when an armed rollback snapshot is present from an active or interrupted swap. */
    internal fun hasArmedRollback(context: Context): Boolean =
        optionalMetadata(File(rollbackDir(context), ROLLBACK_META))?.optBoolean("armed", false) == true

    /** Operation token of the currently armed rollback snapshot, or null when none is armed. */
    internal fun armedOperationId(context: Context): String? {
        val meta = optionalMetadata(File(rollbackDir(context), ROLLBACK_META)) ?: return null
        if (!meta.optBoolean("armed", false)) return null
        return meta.optString("operationId").takeIf { it.isNotBlank() }
    }

    /**
     * Returns the durable unfinished restore operation ID if any armed, committed-pending, settled-unretired,
     * or staged replacement operation exists on disk (`DC-DUR-008`). Checked under the journal write lock
     * before overwriting scratch or arming a new restore.
     */
    internal fun unfinishedOperationId(context: Context): String? {
        val meta = optionalMetadata(File(rollbackDir(context), ROLLBACK_META))
        if (meta != null && meta.optBoolean("armed", false)) {
            return meta.optString("operationId").takeIf { it.isNotBlank() } ?: "legacy-armed"
        }
        val pendingDir = pending(context)
        val pendingOpFile = File(pendingDir, PENDING_OPERATION)
        if (pendingOpFile.isFile) {
            return optionalMetadata(pendingOpFile)?.optString("operationId")?.takeIf { it.isNotBlank() }
                ?: "legacy-pending"
        }
        if (File(pendingDir, PREPARED).exists() || File(pendingDir, SWAP_MARKER).exists()) {
            return "legacy-pending"
        }
        return null
    }

    /** Durable phase of the active rollback operation, or null if unarmed. */
    internal fun commitPhase(context: Context): RestoreCommitPhase? {
        val meta = optionalMetadata(File(rollbackDir(context), ROLLBACK_META)) ?: return null
        if (!meta.optBoolean("armed", false)) return null
        return when (meta.optString("commitPhase")) {
            RestoreCommitPhase.COMMITTED.name -> RestoreCommitPhase.COMMITTED
            RestoreCommitPhase.SETTLED.name -> RestoreCommitPhase.SETTLED
            RestoreCommitPhase.ROLLED_BACK.name -> RestoreCommitPhase.ROLLED_BACK
            RestoreCommitPhase.ROLLING_BACK.name -> RestoreCommitPhase.ROLLING_BACK
            RestoreCommitPhase.QUARANTINED.name -> RestoreCommitPhase.QUARANTINED
            else -> RestoreCommitPhase.ARMED
        }
    }

    /** Persists explicit `QUARANTINED` phase on the marker (distinct from `ROLLED_BACK`). */
    internal fun markPhaseQuarantined(context: Context, reason: String) {
        recoveryQuarantined.set(true)
        val marker = File(rollbackDir(context), ROLLBACK_META)
        val meta = optionalMetadata(marker) ?: return
        meta.put("commitPhase", RestoreCommitPhase.QUARANTINED.name)
        meta.put("quarantineReason", reason)
        runCatching { writeMetaAtomic(marker, meta) }
    }

    internal fun bindPreparedPair(context: Context, operationId: String) {
        val file = File(pending(context), PENDING_OPERATION)
        if (file.exists()) {
            check(optionalMetadata(file)?.optString("operationId") == operationId) {
                "The prepared pair belongs to a different restore."
            }
        } else {
            writeMetaAtomic(file, JSONObject().put("operationId", operationId))
        }
    }

    /** The native importer refused before replacing either store. */
    internal fun finishUnswappedRestore(context: Context, operationId: String): Boolean = finishTerminalRecovery {
        val marker = File(rollbackDir(context), ROLLBACK_META)
        val meta = checkNotNull(optionalMetadata(marker))
        check(meta.optString("operationId") == operationId && commitPhase(context) == RestoreCommitPhase.ARMED)
        meta.put("commitPhase", RestoreCommitPhase.ROLLED_BACK.name)
        writeMetaAtomic(marker, meta)
        retireTerminal(context, meta)
    }

    /**
     * Durably fsyncs `commitPhase = COMMITTED` together with staged member identities and owed post-commit
     * sidecar set under [expectedOperationId] BEFORE mutating `NoopPrefs` scoring generation (`DC-DUR-010`).
     * Retains `targetScoringStoreGeneration` for legacy and new replay convergence.
     */
    internal fun markRestoreCommitted(
        context: Context,
        expectedOperationId: String? = null,
        stagingDir: File? = null,
    ): Long {
        val dir = rollbackDir(context)
        val metaFile = File(dir, ROLLBACK_META)
        val meta = optionalMetadata(metaFile)
            ?: throw IOException("Cannot commit restore: rollback metadata is missing.")
        check(meta.optBoolean("armed", false)) { "Cannot commit restore: rollback image is not armed." }
        if (expectedOperationId != null) {
            val actualOp = meta.optString("operationId")
            check(actualOp == expectedOperationId) {
                "Cannot commit restore: operationId mismatch (expected=$expectedOperationId actual=$actualOp)."
            }
        }
        val targetGen = if (meta.has("targetScoringStoreGeneration")) {
            meta.optLong("targetScoringStoreGeneration")
        } else {
            com.noop.prefs.NoopPrefs.scoringStoreGeneration(context) + 1L
        }
        check(commitPhase(context) == RestoreCommitPhase.ARMED) {
            "Restore already has a terminal decision."
        }
        val pendingDir = pending(context)
        val sourceDir = stagingDir ?: pendingDir
        if (sourceDir != pendingDir) {
            stagePostCommitSidecarsIntoPending(sourceDir, pendingDir)
        }
        val operationId = meta.optString("operationId").ifBlank { expectedOperationId.orEmpty() }
        if (pendingDir.isDirectory && operationId.isNotBlank()) {
            bindPreparedPair(context, operationId)
        }
        val candidate = File(pendingDir, PREPARED)
        if (candidate.isFile) {
            val journal = preparedJournal(pendingDir)
            meta.put("preparedJournalDigest", File(pendingDir, SWAP_MARKER).readText())
            check(CoreBackup.digest(journal) == meta.getString("preparedJournalDigest")) {
                "The staged dose journal has changed."
            }
            meta.put("preparedCoreDigest", CoreBackup.digest(candidate))
        }

        val (stagedMembers, owedSidecars) = inspectStagedSidecarManifest(pendingDir)
        meta.put("sidecarSchemaVersion", 2)
        meta.put("stagedMembers", stagedMembers)
        meta.put("owedSidecars", owedSidecars)
        if (!meta.has("sidecarReceipts")) {
            meta.put("sidecarReceipts", JSONObject())
        }
        meta.put("commitPhase", RestoreCommitPhase.COMMITTED.name)
        meta.put("targetScoringStoreGeneration", targetGen)
        writeMetaAtomic(metaFile, meta)
        return targetGen
    }

    private fun stagePostCommitSidecarsIntoPending(sourceDir: File, pendingDir: File) {
        val settingsSrc = File(sourceDir, "restored-settings.json")
        val extrasSrc = File(sourceDir, "restored-extras")
        if (!settingsSrc.isFile && !extrasSrc.isDirectory) return
        pendingDir.mkdirs()
        if (settingsSrc.isFile) {
            copyFileWithSync(settingsSrc, File(pendingDir, "restored-settings.json"))
        }
        if (extrasSrc.isDirectory) {
            val destExtras = File(pendingDir, "restored-extras").apply { mkdirs() }
            for (name in listOf("defaults.plist", prefs, CoreBackup.LINK_LEDGER_ENTRY)) {
                val child = File(extrasSrc, name)
                if (child.isFile) copyFileWithSync(child, File(destExtras, name))
            }
        }
        syncDirectory(pendingDir)
    }

    private fun inspectStagedSidecarManifest(pendingDir: File): Pair<JSONObject, org.json.JSONArray> {
        val stagedMembers = JSONObject()
        val owedSidecars = org.json.JSONArray()
        fun recordMember(memberKey: String, file: File, owedKind: String? = null) {
            if (!file.isFile) return
            if (owedKind == "defaults_plist" && file.length() == 0L) return
            java.io.FileOutputStream(file, true).use { it.fd.sync() }
            val sha = CoreBackup.digest(file)
            stagedMembers.put(
                memberKey,
                JSONObject()
                    .put("sha256", sha)
                    .put("size", file.length()),
            )
            if (owedKind != null) owedSidecars.put(owedKind)
        }
        recordMember(PREPARED, File(pendingDir, PREPARED))
        recordMember(JOURNAL, preparedJournal(pendingDir))
        recordMember(CoreBackup.LINK_LEDGER_ENTRY, File(pendingDir, "restored-extras/${CoreBackup.LINK_LEDGER_ENTRY}"), "link_ledger")
        recordMember("restored-settings.json", File(pendingDir, "restored-settings.json"), "settings")
        recordMember("defaults.plist", File(pendingDir, "restored-extras/defaults.plist"), "defaults_plist")
        recordMember(prefs, File(pendingDir, "restored-extras/$prefs"), "goose_prefs")
        return stagedMembers to owedSidecars
    }

    internal fun recordSidecarReceipt(
        context: Context,
        expectedOperationId: String,
        kind: String,
        receipt: JSONObject,
    ) {
        val metaFile = File(rollbackDir(context), ROLLBACK_META)
        val meta = checkNotNull(optionalMetadata(metaFile)) { "Rollback metadata missing while recording $kind receipt." }
        check(meta.optString("operationId") == expectedOperationId) {
            "Operation mismatch while recording $kind receipt."
        }
        val receipts = meta.optJSONObject("sidecarReceipts") ?: JSONObject()
        receipts.put(kind, receipt)
        meta.put("sidecarReceipts", receipts)
        writeMetaAtomic(metaFile, meta)
    }

    /**
     * Atomically rolls BOTH live core AND live dose journal back to their pre-restore all-old
     * images, and the settings to what they were, clearing WAL/SHM sidecars,
     * verifying both restored images, and remounting the biohack store.
     *
     * If `commitPhase == COMMITTED` was already durably fsynced, completes roll-forward idempotently
     * instead of overwriting committed all-new stores with old images.
     *
     * Returns `true` ONLY when BOTH stores are verified and remounted. On ANY failure, latches
     * [recoveryQuarantined] and preserves [rollbackDir] intact so recovery can retry and no
     * mixed-store state is ever exposed to live writers.
     */
    internal fun rollbackToAllOld(
        context: Context,
        replaceCoreFile: (File, File) -> Unit = ::copyFileWithSync,
        replaceJournalFile: (File, File) -> Unit = ::copyFileWithSync,
        remountJournal: (() -> Unit) -> Unit = { block -> com.noop.biohack.BiohackStoreProvider.replaceMountedDatabase(block) },
        verifyCore: (File) -> Unit = { _ -> CoreStoreFile.verify(context) },
        verifyJournal: (File) -> Unit = CoreBackup::validateJournal,
        retirePending: (File) -> Unit = ::retire,
        deleteCoreFile: (File) -> Unit = { Files.deleteIfExists(it.toPath()) },
    ): Boolean {
        val dir = rollbackDir(context)
        val meta = optionalMetadata(File(dir, ROLLBACK_META)) ?: return false
        if (!meta.optBoolean("armed", false)) return false

        if (commitPhase(context) == RestoreCommitPhase.COMMITTED || commitPhase(context) == RestoreCommitPhase.SETTLED) {
            return finishCommittedRestore(context, remountJournal)
        }
        if (commitPhase(context) == RestoreCommitPhase.ROLLED_BACK) {
            return finishTerminalRecovery { retireTerminal(context, meta, retirePending) }
        }

        val coreExisted = meta.optBoolean("coreExisted", false)
        val journalExisted = meta.optBoolean("journalExisted", false)

        return try {
            checkImages(dir, meta, isDeep = false)
            // A restart during rollback must keep restoring the old pair even if PREPARED survives.
            meta.put("commitPhase", RestoreCommitPhase.ROLLING_BACK.name)
            writeMetaAtomic(File(dir, ROLLBACK_META), meta)
            // 1. Roll back and verify core database. From here the core's open session points at a file that is gone.
            val liveCore = coreFile(context)
            CoreStoreFile.replacing()
            for (suffix in listOf("-wal", "-shm", "-journal")) {
                deleteCoreFile(File(liveCore.path + suffix))
            }
            if (coreExisted) {
                val oldCore = File(dir, ROLLBACK_CORE)
                check(oldCore.isFile) { "Rollback core image is missing." }
                replaceCoreFile(oldCore, liveCore)
                for (suffix in listOf("-wal", "-shm", "-journal")) {
                    deleteCoreFile(File(liveCore.path + suffix))
                }
                verifyCore(liveCore)
            } else {
                deleteCoreFile(liveCore)
            }

            // 2. Roll back, verify, and remount dose journal.
            val liveJournal = journalFile(context)
            remountJournal {
                for (suffix in listOf("-wal", "-shm", "-journal")) {
                    Files.deleteIfExists(File(liveJournal.path + suffix).toPath())
                }
                if (journalExisted) {
                    val oldJournal = File(dir, ROLLBACK_JOURNAL)
                    check(oldJournal.isFile) { "Rollback journal image is missing." }
                    replaceJournalFile(oldJournal, liveJournal)
                    for (suffix in listOf("-wal", "-shm", "-journal")) {
                        Files.deleteIfExists(File(liveJournal.path + suffix).toPath())
                    }
                    verifyJournal(liveJournal)
                } else {
                    Files.deleteIfExists(liveJournal.toPath())
                }
            }
            // 3. The settings that the restore wrote over, and with them what the old stores still have to have scored.
            restoreSettings(context, dir, meta)
            com.noop.biohack.BiohackMutationSignal.noteCommitted()
            meta.put("commitPhase", RestoreCommitPhase.ROLLED_BACK.name)
            writeMetaAtomic(File(dir, ROLLBACK_META), meta)
            retireTerminal(context, meta, retirePending)
            // Only once nothing can throw any more: a rollback that ends in quarantine keeps "did not finish".
            CoreStoreFile.latch.settle(CoreStoreLatch.Outcome.ROLLED_BACK)
            true
        } catch (failure: Exception) {
            android.util.Log.e("DoseArchive", "Atomic rollback to all-old failed; keeping quarantine & rollback snapshot durable", failure)
            // Once both stores are back only the cleaning up can have failed. The next start does that again: to call it a
            // rollback that failed would have it look for images that may be gone already.
            if (commitPhase(context) != RestoreCommitPhase.ROLLED_BACK) {
                markPhaseQuarantined(context, failure.message ?: failure.javaClass.simpleName)
            }
            recoveryQuarantined.set(true)
            false
        }
    }

    /**
     * Throws unless the image of each old store is there and is the one that was taken. Before anything live is touched: the
     * live store's `-wal` goes first when an image is put back, and without the image that would be a loss. [isDeep] reads every
     * page as well, which takes long for a large store. Putting an image back reads all of it anyway ([rollbackToAllOld]).
     */
    private fun checkImages(dir: File, meta: JSONObject, isDeep: Boolean) {
        fun look(image: File) = if (isDeep) verifySqliteReadable(image) else checkSqliteHeader(image)
        if (meta.optBoolean("coreExisted", false)) look(File(dir, ROLLBACK_CORE))
        if (meta.optBoolean("journalExisted", false)) {
            val image = File(dir, ROLLBACK_JOURNAL)
            val taken = meta.optString("anchorDigest")
            if (taken.isNotBlank() && CoreBackup.digest(image) != taken) throw IOException("The image of the old journal has changed.")
            look(image)
        }
    }

    private fun preparedJournal(dir: File) = File(dir, "restored-extras/$JOURNAL")

    /**
     * Used by both recovery entry points, including an exception after the commit decision (`DC-DUR-013`).
     * Verifies/repairs the committed database pair and scoring generation, drains owed post-commit sidecar debt
     * (treating legacy `COMMITTED` records without `sidecarSchemaVersion >= 2` via legacy verification),
     * persists `SETTLED` metadata, and only then runs [retireTerminal].
     */
    internal fun finishCommittedRestore(
        context: Context,
        remountJournal: (() -> Unit) -> Unit = { block -> com.noop.biohack.BiohackStoreProvider.replaceMountedDatabase(block) },
        replaceCoreFile: (File, File) -> Unit = { source, destination -> replaceDatabase(source, destination) },
    ): Boolean = finishTerminalRecovery {
        val metaFile = File(rollbackDir(context), ROLLBACK_META)
        val meta = checkNotNull(optionalMetadata(metaFile))
        val phase = meta.optString("commitPhase")
        check(meta.optBoolean("armed") && (phase == RestoreCommitPhase.COMMITTED.name || phase == RestoreCommitPhase.SETTLED.name))
        val dir = pending(context)
        checkPendingOperation(dir, meta)
        val liveCore = coreFile(context)
        val liveJournal = journalFile(context)
        fun verifyLivePair() {
            CoreStoreFile.verify(context)
            // A phone that had none, and a backup without one. The start that follows makes it.
            if (!meta.optBoolean("journalExisted", true) && !meta.has("preparedJournalDigest") && !liveJournal.exists()) return
            com.noop.biohack.BiohackFileGate.journal.kotlinSide {
                verifySqliteReadable(liveJournal)
                CoreBackup.validateJournal(liveJournal)
            }
        }
        try {
            verifyLivePair()
        } catch (unreadable: Exception) {
            android.util.Log.w("DoseArchive", "Committed pair failed verification; checking the prepared copy", unreadable)
            val core = File(dir, PREPARED)
            val journal = verifyPreparedPair(dir, core, meta)
            CoreStoreFile.replacing()
            replaceCoreFile(core, liveCore)
            remountJournal { replaceDatabase(journal, liveJournal) }
            verifyLivePair()
            CoreStoreFile.latch.settle(CoreStoreLatch.Outcome.REPAIRED)
        }
        val targetGen = meta.optLong(
            "targetScoringStoreGeneration",
            com.noop.prefs.NoopPrefs.scoringStoreGeneration(context),
        )
        ensureCommittedScoringGeneration(context, targetGen)

        if (phase == RestoreCommitPhase.COMMITTED.name) {
            if (meta.optInt("sidecarSchemaVersion", 1) >= 2) {
                val operationId = meta.optString("operationId")
                CoreBackup.drainCommittedSidecars(context, dir, operationId, meta)
            }
            val refreshedMeta = checkNotNull(optionalMetadata(metaFile))
            refreshedMeta.put("commitPhase", RestoreCommitPhase.SETTLED.name)
            writeMetaAtomic(metaFile, refreshedMeta)
            takenBackWasRead(context)
            retireTerminal(context, refreshedMeta)
        } else {
            takenBackWasRead(context)
            retireTerminal(context, meta)
        }
    }

    private inline fun finishTerminalRecovery(finish: () -> Unit): Boolean = try {
        finish()
        true
    } catch (failure: Exception) {
        android.util.Log.e("DoseArchive", "Could not finish restore recovery; keeping quarantine active", failure)
        markRecoveryQuarantined()
        false
    }

    private fun verifyPreparedPair(dir: File, candidate: File, terminal: JSONObject? = null): File {
        val journal = preparedJournal(dir)
        val expected = terminal?.optString("preparedJournalDigest")?.takeIf { it.isNotBlank() }
            ?: File(dir, SWAP_MARKER).readText()
        check(expected == CoreBackup.digest(journal)) { "The staged dose journal has changed." }
        verifySqliteReadable(journal)
        CoreBackup.validateJournal(journal)
        verifySqliteReadable(candidate)
        terminal?.optString("preparedCoreDigest")?.takeIf { it.isNotBlank() }?.let { digest ->
            check(digest == CoreBackup.digest(candidate)) { "The staged core does not match the committed operation." }
        }
        val metadata = optionalMetadata(File(dir, "restored-extras/$prefs"))
        metadata?.optString(CoreBackup.JOURNAL_DIGEST)?.takeIf { it.isNotBlank() }?.let { advertised ->
            check(advertised == expected && CoreBackup.journalFoodCut(candidate, journal) ==
                metadata.optString(CoreBackup.FOOD_CUT).ifBlank { null }) { "The staged food and dose journal differ." }
        }
        return journal
    }

    private fun replaceDatabase(source: File, destination: File) {
        for (suffix in listOf("-wal", "-shm", "-journal")) {
            Files.deleteIfExists(File(destination.path + suffix).toPath())
        }
        copyFileWithSync(source, destination)
        syncDirectory(checkNotNull(destination.parentFile))
    }

    private fun checkPendingOperation(dir: File, meta: JSONObject) {
        val marker = File(dir, PENDING_OPERATION)
        check(!marker.exists() || optionalMetadata(marker)?.optString("operationId") == meta.getString("operationId")) {
            "The prepared pair belongs to a different restore."
        }
    }

    private fun retireTerminal(context: Context, meta: JSONObject, retirePending: (File) -> Unit = ::retire) {
        val dir = pending(context)
        checkPendingOperation(dir, meta)
        Files.deleteIfExists(File(dir, SWAP_MARKER).toPath())
        retirePending(dir)
        val operationId = meta.optString("operationId").takeIf { it.isNotBlank() }
        check(clearRollbackSnapshot(context, operationId)) { "Could not retire the matching rollback record." }
    }

    /** Keep the terminal record visible throughout cleanup, even if deleting an old image fails. */
    internal fun clearRollbackSnapshot(context: Context, expectedOperationId: String? = null): Boolean {
        val dir = rollbackDir(context)
        val marker = File(dir, ROLLBACK_META)
        if (expectedOperationId != null && (pending(context).exists() ||
                optionalMetadata(marker)?.optString("operationId") != expectedOperationId)) return false
        if (dir.exists()) {
            val files = dir.listFiles() ?: return false
            if (files.any { it != marker && !it.deleteRecursively() }) return false
            if (marker.exists() && !marker.delete()) return false
            syncDirectory(dir)
        }
        recoveryQuarantined.set(false)
        return true
    }

    internal fun optionalMetadata(file: File): JSONObject? {
        if (!file.isFile) return null
        return try { JSONObject(file.readText()) } catch (_: org.json.JSONException) { null }
    }

    /**
     * Whether the backup has a dose journal to put in place, checked and unpacked to [dir]. False for a plain SQLite backup and an old
     * archive, which have none, and for one with nothing in it that the user entered. The journal of this phone stays then.
     */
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
            return hasEntries(journal)
        }
    }

    /** Without the core nothing is restored, and nothing can say it of a journal. */
    internal fun hasEntries(journal: File): Boolean = !CoreBiohack.available || CoreBiohack.journalHasEntries(journal.path)

    /** Called before opening either database, only when a validated replacement survived process death. */
    fun resume(context: Context) = resumeWithFinalizer(context)

    /** Explicit reconciliation of an existing armed/staged restore operation (never starts a new restore). */
    fun reconcileArmedRestore(
        context: Context,
        finalize: (Context, File, CoreBackup.Result) -> CoreBackup.Result = CoreBackup::finalizePairBeforeCommit,
        rollback: (Context) -> Boolean = { ctx -> rollbackToAllOld(ctx) },
    ): Boolean = resumeOrSetAside(context, finalize = finalize, rollback = rollback)

    internal fun resumeWithFinalizer(
        context: Context,
        finalize: (Context, File, CoreBackup.Result) -> CoreBackup.Result = CoreBackup::finalizePairBeforeCommit,
        rollback: (Context) -> Boolean = { ctx -> rollbackToAllOld(ctx) },
    ) {
        val dir = pending(context)
        val candidate = File(dir, PREPARED)
        val admission = com.noop.NoopApplication.writerAdmissionOrNull(context)
        // Closed startup barrier: block UI, workers, DoseDueLoop, and seed/prefs migration BEFORE inspecting recovery.
        admission?.closeStartupBarrier()
        var barrierSafeToOpen = false
        try {
        when (commitPhase(context)) {
            RestoreCommitPhase.COMMITTED, RestoreCommitPhase.SETTLED -> check(finishCommittedRestore(context)) {
                "Committed restore could not be verified."
            }
            RestoreCommitPhase.ROLLED_BACK -> {
                noteTakenBack(context)
                val meta = checkNotNull(optionalMetadata(File(rollbackDir(context), ROLLBACK_META)))
                retireTerminal(context, meta)
            }
            // Quarantined is a rollback that failed. Nobody has written to either store since the images were taken, and a
            // rollback copies from them, so it may run at every start until it works: a full phone gets its space back.
            RestoreCommitPhase.ROLLING_BACK, RestoreCommitPhase.QUARANTINED -> {
                noteTakenBack(context)
                check(rollback(context)) { "Interrupted rollback snapshot could not be restored cleanly." }
            }
            RestoreCommitPhase.ARMED, null -> {
                val pendingMarker = File(dir, PENDING_OPERATION)
                if (pendingMarker.exists()) {
                    val pendingOpId = optionalMetadata(pendingMarker)?.optString("operationId")?.takeIf { it.isNotBlank() }
                    val armedOpId = armedOperationId(context)
                    check(hasArmedRollback(context) && pendingOpId != null && pendingOpId == armedOpId) {
                        "The prepared pair has no matching rollback record."
                    }
                }
                if (!candidate.isFile) {
                    if (hasArmedRollback(context)) {
                        noteTakenBack(context)
                        check(rollback(context)) { "Armed rollback snapshot could not be restored cleanly." }
                    } else if (isRecoveryQuarantined(context)) {
                        retire(dir)
                        recoveryQuarantined.set(false)
                    }
                    barrierSafeToOpen = true
                    return
                }
                verifyPreparedPair(dir, candidate)
                captureRollbackSnapshot(context, allowExistingArmed = true)
                val opId = checkNotNull(armedOperationId(context))
                bindPreparedPair(context, opId)
                val dest = coreFile(context)
                CoreStoreFile.replacing()
                replaceDatabase(candidate, dest)
                CoreStoreFile.verify(context)
                val result = finalize(context, dir, CoreBackup.Result.Imported)
                check(result !is CoreBackup.Result.Failed) { "Restart to finish restoring the saved journal." }
                val liveJournal = journalFile(context)
                if (preparedJournal(dir).isFile || liveJournal.exists()) {
                    com.noop.biohack.BiohackFileGate.journal.kotlinSide { CoreBackup.validateJournal(liveJournal) }
                }
                markRestoreCommitted(context, expectedOperationId = opId, stagingDir = dir)
                check(finishCommittedRestore(context)) { "Committed restore could not be verified." }
            }
        }
        barrierSafeToOpen = true
        } finally {
            if (barrierSafeToOpen && !recoveryQuarantined.get()) {
                admission?.openStartupBarrier()
            }
        }
    }

    /** What is on the phone after a restore that stopped half way and could not be put right at the start ([RestoreWayOut]). */
    internal data class StoppedRestore(
        /** Both stores are the backup's (`COMMITTED`), and were not found readable. */
        val backupIsInPlace: Boolean,
        /** The images of both old stores are there and whole. */
        val hasDataFromBefore: Boolean,
        /** The room that is needed to put them back, when the phone has less. */
        val needBytes: Long?,
        /** Neither the live store of the strap nor its old image can be read, so [setAside] leaves the app without nights. */
        val opensWithoutNights: Boolean = false,
    )

    /** Null when no restore keeps the stores closed. It reads both images whole, so never on the main thread. */
    internal fun stoppedRestore(context: Context): StoppedRestore? {
        if (!isRecoveryQuarantined(context)) return null
        val dir = rollbackDir(context)
        val meta = optionalMetadata(File(dir, ROLLBACK_META))?.takeIf { it.optBoolean("armed", false) }
        val isWhole = meta != null && runCatching { checkImages(dir, meta, isDeep = true) }.isSuccess
        // One image after the other is copied beside the live file and then takes its place.
        val need = maxOf(File(dir, ROLLBACK_CORE).length(), File(dir, ROLLBACK_JOURNAL).length()) + (4L * 1024L * 1024L)
        return StoppedRestore(
            backupIsInPlace = commitPhase(context) == RestoreCommitPhase.COMMITTED ||
                commitPhase(context) == RestoreCommitPhase.SETTLED,
            hasDataFromBefore = isWhole,
            needBytes = need.takeIf { context.filesDir.usableSpace < it },
            opensWithoutNights = !isWhole && runCatching { CoreStoreFile.cannotOpen(context) }.getOrDefault(false) && wholeOldCore(context) == null,
        )
    }

    /** The image of the old strap's store, when it can be read to its end. */
    private fun wholeOldCore(context: Context): File? =
        File(rollbackDir(context), ROLLBACK_CORE).takeIf { image -> runCatching { verifySqliteReadable(image) }.isSuccess }

    /**
     * Has the next start put both old stores back, before anything opens one. For a backup that is in place and cannot be read:
     * nobody has written to it, because the app has not got past its start with it.
     */
    internal fun goBackAtNextStart(context: Context) {
        val marker = File(rollbackDir(context), ROLLBACK_META)
        val meta = checkNotNull(optionalMetadata(marker)) { "There is no record of a restore." }
        check(meta.optBoolean("armed", false)) { "No restore is under way." }
        checkImages(rollbackDir(context), meta, isDeep = false)
        writeMetaAtomic(marker, meta.put("commitPhase", RestoreCommitPhase.ROLLING_BACK.name))
    }

    /**
     * Puts the images of the old stores, their record and what was unpacked of the backup in a folder of their own. The next start
     * knows of no restore, and opens what is there.
     *
     * It must be able to: the page of a strap's store that does not open has no way out. So a live one that cannot be read goes to
     * that folder too. Its old image takes its place if that one is whole, else the app starts without nights and can restore a
     * backup. Nothing is deleted. The dose journal has its own card for that, and stays.
     *
     * It throws with nothing moved when nobody can say whether the live store opens, and when the app would start without nights and the
     * user was not asked that ([isAskedWithoutNights]).
     */
    internal fun setAside(context: Context, nowMs: Long, isAskedWithoutNights: Boolean) {
        val isLiveUnreadable = CoreStoreFile.cannotOpen(context)
        val old = if (isLiveUnreadable) wholeOldCore(context) else null
        check(!isLiveUnreadable || old != null || isAskedWithoutNights) { "Nobody was asked whether to open without nights." }
        val aside = File(context.filesDir, "restore-set-aside-$nowMs")
        check(aside.mkdirs() || aside.isDirectory) { "There is no place to keep the files of the restore." }
        if (isLiveUnreadable) {
            val live = coreFile(context)
            CoreStoreFile.replacing()
            for (suffix in listOf("", "-wal", "-shm", "-journal")) {
                val file = File(live.path + suffix)
                if (file.exists()) Files.move(file.toPath(), File(aside, file.name).toPath(), StandardCopyOption.ATOMIC_MOVE)
            }
            if (old != null) {
                // Moved, not copied: a full phone has no room for a copy.
                checkNotNull(live.parentFile).mkdirs()
                Files.move(old.toPath(), live.toPath(), StandardCopyOption.ATOMIC_MOVE)
                optionalMetadata(File(rollbackDir(context), ROLLBACK_META))?.let { restoreSettings(context, rollbackDir(context), it) }
            }
            live.parentFile?.takeIf { it.isDirectory }?.let(::syncDirectory)
        }
        // The record last. A start that finds it without the rest takes the restore back, as if this had not begun.
        for (dir in listOf(pending(context), rollbackDir(context))) {
            if (dir.exists()) Files.move(dir.toPath(), File(aside, dir.name).toPath(), StandardCopyOption.ATOMIC_MOVE)
        }
        syncDirectory(aside)
        syncDirectory(context.filesDir)
        takenBackWasRead(context)
    }

    /** Every file of a restore that stopped half way, and both live stores, each with its name in an archive. */
    internal fun filesOfStoppedRestore(context: Context): List<Pair<String, File>> {
        val live = listOf(coreFile(context), journalFile(context)).flatMap { file -> listOf(file, File(file.path + "-wal")) }
            .filter { it.isFile }.map { "now/${it.name}" to it }
        fun all(name: String, dir: File) = dir.walk().filter { it.isFile }.map { "$name/${it.relativeTo(dir).path}" to it }.toList()
        return live + all("from-before", rollbackDir(context)) + all("from-the-backup", pending(context))
    }

    /** It is there when a start has taken a restore back and nobody has been told yet. What it says is the formatter's. */
    private const val TAKEN_BACK_NOTE = "dose-archive-restore-failed.txt"

    /** The same for this start alone: a full phone has no room for the note. */
    @Volatile
    private var takenBackNow = false

    /**
     * The user asked for a backup and finds their data from before it. The first page of this start says why. It is noted before the
     * record of the restore goes: a start that ends in between leaves nothing else that knows of it.
     */
    private fun noteTakenBack(context: Context) {
        takenBackNow = true
        runCatching { File(context.filesDir, TAKEN_BACK_NOTE).writeText("taken back") }
            .onFailure { android.util.Log.w("DoseArchive", "the note of the restore was not written", it) }
    }

    /** Whether a restore was taken back and the user has not read it yet ([takenBackWasRead]). */
    fun wasTakenBack(context: Context): Boolean = takenBackNow || File(context.filesDir, TAKEN_BACK_NOTE).isFile

    fun takenBackWasRead(context: Context) {
        takenBackNow = false
        File(context.filesDir, TAKEN_BACK_NOTE).delete()
    }

    /**
     * App start must never die on a staged restore that cannot finish.
     *
     * If rollback succeeds (or no live files were armed), deletes pending staging and leaves a note for the first page.
     * If rollback FAILS while an armed rollback snapshot exists, keeps BOTH recovery evidence
     * (`rollbackDir` + `pending`) durable and latches quarantine so no live writer can open a mixed pair.
     */
    fun resumeOrSetAside(
        context: Context,
        finalize: (Context, File, CoreBackup.Result) -> CoreBackup.Result = CoreBackup::finalizePairBeforeCommit,
        rollback: (Context) -> Boolean = { ctx -> rollbackToAllOld(ctx) },
    ): Boolean {
        return try {
            resumeWithFinalizer(context, finalize = finalize, rollback = rollback)
            true
        } catch (e: Exception) {
            android.util.Log.e("DoseArchive", "Staged restore could not finish", e)
            // A terminal operation keeps its evidence on failure and is retried by explicit recovery.
            val recovered = when (commitPhase(context)) {
                RestoreCommitPhase.COMMITTED,
                RestoreCommitPhase.SETTLED,
                RestoreCommitPhase.ROLLED_BACK,
                RestoreCommitPhase.QUARANTINED -> false
                RestoreCommitPhase.ARMED -> {
                    noteTakenBack(context)
                    runCatching { rollback(context) }.getOrDefault(false)
                }
                RestoreCommitPhase.ROLLING_BACK -> false
                null -> !File(pending(context), PENDING_OPERATION).exists() &&
                    runCatching { retire(pending(context)) }.isSuccess
            }
            if (recovered) {
                if (!recoveryQuarantined.get()) {
                    com.noop.NoopApplication.writerAdmissionOrNull(context)?.openStartupBarrier()
                }
                noteTakenBack(context)
            } else {
                // A decision that was made stays on disk, so the next start goes on from it: forward, or only cleaning up.
                when (commitPhase(context)) {
                    RestoreCommitPhase.COMMITTED,
                    RestoreCommitPhase.SETTLED,
                    RestoreCommitPhase.ROLLED_BACK -> markRecoveryQuarantined()
                    else -> markPhaseQuarantined(context, e.message ?: e.javaClass.simpleName)
                }
            }
            recovered
        }
    }

    fun retire(dir: File) {
        val completed = File(dir.parentFile, "completed-dose-archive")
        deleteChecked(completed)
        if (dir.exists()) {
            Files.move(dir.toPath(), completed.toPath(), StandardCopyOption.ATOMIC_MOVE)
            // The original name must stay gone across a restart before dropping the terminal record.
            syncDirectory(checkNotNull(dir.parentFile))
            deleteChecked(completed)
        }
    }

    private fun syncDirectory(dir: File) {
        FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
    }

    private fun deleteChecked(file: File) {
        check(file.deleteRecursively()) { "Could not clean up ${file.name}." }
    }
}

/**
 * The only way Kotlin reads the live core store `files/core/noop-core.sqlite`. The Swift core keeps that file open in its own
 * SQLite for the whole session (`ShadowSession.start` opens it and nothing closes it before the process ends), and two SQLite
 * libraries must never have one file open at once: file locks are per process, so Android's SQLite would not see the core's
 * locks, its close would drop every lock the process holds on the file, a read-only open can still reset the core's `-shm`,
 * and a read-write one can checkpoint and delete the core's `-wal` under it.
 *
 * So while the core's library is loaded in this process ([viaCore]) each read here is one core call on the core's own SQLite
 * (`CoreStoreFile` in `CoreStoreFile.swift`), and Android's SQLite opens only copies, which nothing else has open. Without the core
 * library (JVM tests) nothing else can have the file open, and Android's SQLite reads it as it always did.
 */
internal object CoreStoreFile {
    /** Test stand-in for the core: answers the `storeFile.*` calls in place of JNI. */
    @Volatile
    internal var callSeam: ((op: String, args: String) -> String?)? = null

    fun file(context: Context): File = File(context.filesDir, "core/noop-core.sqlite")

    /** The process's "store replaced, restart required" latch ([CoreStoreLatch]): set before every replace of this file. */
    val latch: CoreStoreLatch get() = CoreStoreLatch.process

    /**
     * Called immediately before Kotlin replaces or deletes the live store or its `-wal`/`-shm`. While the core's session has
     * it open ([CoreRuntime.running]) that session's later writes would reach the old file, so the latch is set. Before the
     * session starts (start-up recovery) nothing holds the old file and the app opens the new one: nothing to latch.
     */
    fun replacing() {
        if (CoreRuntime.running) latch.replacing()
    }

    private val viaCore: Boolean get() = callSeam != null || CoreRuntime.available

    private fun call(op: String, args: JSONObject): JSONObject {
        val seam = callSeam
        val raw = (if (seam != null) seam(op, args.toString()) else CoreRuntime.call(op, args.toString()))
            ?: throw IOException("$op: no answer from the core")
        val answer = JSONObject(raw)
        if (answer.has("error")) throw IOException("$op: ${answer.optString("error")} ${answer.optString("detail")}".trim())
        return answer
    }

    /** The live store's `PRAGMA integrity_check(1)` on the core's own SQLite: the check [DoseArchive.verifySqliteReadable] makes of a copy. */
    fun verify(context: Context) {
        val live = file(context)
        if (!viaCore) return DoseArchive.verifySqliteReadable(live)
        // No plain read of the file here: closing any descriptor on it drops every lock the process holds on it, the
        // session's included. A stat opens nothing, and integrity_check fails a file that is not SQLite.
        if (!live.isFile) throw IOException("SQLite image is missing: ${live.name}")
        val answer = call("storeFile.verify", JSONObject().put("path", live.path))
        if (!answer.optBoolean("ok")) {
            throw IOException("SQLite integrity check failed for ${live.name}: ${answer.optString("integrity")}")
        }
    }

    /**
     * Whether nothing of the live store can be read, because of the file itself or because there is none. A store that opens and has
     * a fault somewhere is not that. Throws when nobody can say.
     */
    fun cannotOpen(context: Context): Boolean {
        val live = file(context)
        if (!live.isFile) return true
        if (!viaCore) return runCatching { DoseArchive.checkSqliteHeader(live) }.isFailure
        val answer = call("storeFile.verify", JSONObject().put("path", live.path))
        if (answer.optBoolean("notRead")) throw IOException("nobody can say whether ${live.name} opens: ${answer.optString("integrity")}")
        return answer.optBoolean("cannotOpen")
    }

    /**
     * A consistent copy of the live store, verified, then moved over [dest] in one rename (the restore's rollback image). The
     * core takes it with SQLite's online backup, on any Android version: no `VACUUM INTO`, and no checkpoint of the live file.
     */
    fun snapshotTo(context: Context, dest: File, forceLegacyFallback: Boolean = false) {
        val live = file(context)
        if (!viaCore) return DoseArchive.snapshotDatabaseForRollback(live, dest, forceLegacyFallback)
        if (!live.isFile || live.length() < 16L) throw IOException("Cannot snapshot missing or empty SQLite store: ${live.name}")
        dest.parentFile?.mkdirs()
        val temp = File.createTempFile("snap-", ".sqlite", dest.parentFile)
        temp.delete() // The core's backup creates it.
        try {
            call("storeFile.snapshot", JSONObject().put("path", live.path).put("dest", temp.path))
            java.io.FileOutputStream(temp, true).use { it.fd.sync() }
            DoseArchive.verifySqliteReadable(temp) // a copy: only this code has it open
            DoseArchive.placeSnapshot(temp, dest)
        } finally {
            temp.delete()
        }
    }

    /**
     * Each `foodLogEntry` row named in [ids] that exists, as (column name, the text `Cursor.getString` gives or null) pairs, in
     * the store's column order. The backup's food cut hashes these ([CoreBackup.foodCut]).
     */
    fun foodRows(context: Context, ids: List<String>): Map<String, List<Pair<String, String?>>> {
        if (!viaCore) return CoreBackup.imageFoodRows(file(context), ids)
        val answer = call("storeFile.foodRows", JSONObject().put("path", file(context).path).put("ids", org.json.JSONArray(ids)))
        val rows = answer.getJSONArray("rows")
        val found = LinkedHashMap<String, List<Pair<String, String?>>>()
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val columns = row.optJSONArray("columns") ?: continue
            found[row.getString("id")] = List(columns.length()) { c ->
                val column = columns.getJSONArray(c)
                column.getString(0) to (if (column.isNull(1)) null else column.getString(1))
            }
        }
        return found
    }
}
