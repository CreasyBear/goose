package com.noop.concierge

import android.content.Context
import com.noop.food.FoodPhotoEncoder
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Lifecycle state for a locally queued meal/capture job.
 * Resolution produces an unconfirmed draft payload (`READY`) — committing to the food log always
 * requires an explicit user tap in the Action Card review sheet.
 */
enum class CaptureQueueStatus {
    QUEUED_OFFLINE,
    PROCESSING,
    READY,
    FAILED,
}

/**
 * One persisted entry in `filesDir/concierge_queue/queue.json`.
 */
data class CaptureQueueEntry(
    val jobId: String,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val dayKey: String,
    val status: CaptureQueueStatus,
    val photoFileName: String,
    val photoBytes: Long,
    val retryCount: Int = 0,
    val errorMessage: String? = null,
    val resolvedJson: String? = null,
    val note: String? = null,
)

/**
 * Atomic, file-backed offline capture queue under `filesDir/concierge_queue/`.
 *
 * Mirrors `FoodPhotoStore.swift`'s atomic file-backed pattern with **0 DB migrations**,
 * excluded from `.noopbak` backups, and **zero background network or WorkManager work**:
 * - Manifest stored as `queue.json` written atomically via `.tmp` + rename.
 * - Downscaled JPEG photos (`<=1280px`, 70% JPEG) stored as `{jobId}.jpg`.
 * - Enforces a hard cap of [MAX_ITEMS] (20) entries and [MAX_TOTAL_BYTES] (10 MB) total photo bytes.
 * - Auto-sweeps entries older than [EXPIRY_MS] (7 days) and any orphan `.jpg` / `.tmp` files.
 * - Survives process restarts cleanly and cleans up `{jobId}.jpg` on [remove].
 */
class ConciergeCaptureQueue internal constructor(
    val directory: File,
    private val clock: () -> Long,
    private val rename: (File, File) -> Boolean,
) {
    constructor(directory: File, clock: () -> Long = { System.currentTimeMillis() }) :
        this(directory, clock, File::renameTo)

    /**
     * Shared monitor keyed by canonical directory path so concurrent `forContext(ctx)` instances
     * (e.g. foreground capture vs background resolution/sweep) serialize cleanly on `queue.json`
     * and `.tmp` files with zero lost updates.
     */
    private val lock: Any = lockFor(directory)

    init {
        synchronized(lock) { recoverReplacementLocked() }
    }

    /**
     * Enqueue pre-encoded JPEG bytes locally (`<200ms`, zero network).
     * Evicts oldest entries if needed to stay within [MAX_ITEMS] and [MAX_TOTAL_BYTES].
     * Deferred photo cleanup ensures expired/evicted photos are never deleted before the updated
     * manifest has persisted atomically.
     * Returns `null` if [jpegBytes] is empty, exceeds [MAX_TOTAL_BYTES], [jobId] is invalid, or I/O fails.
     */
    fun enqueue(
        jpegBytes: ByteArray,
        dayKey: String,
        status: CaptureQueueStatus = CaptureQueueStatus.QUEUED_OFFLINE,
        note: String? = null,
        jobId: String = UUID.randomUUID().toString(),
        nowEpochMs: Long = clock(),
    ): CaptureQueueEntry? = synchronized(lock) {
        val sizeBytes = jpegBytes.size.toLong()
        if (sizeBytes <= 0L || sizeBytes > MAX_TOTAL_BYTES) return@synchronized null
        if (!isValidJobId(jobId)) return@synchronized null

        try {
            prepareDirectory()
            if (!recoverReplacementLocked()) return@synchronized null
            val entries = loadEntriesLocked().toMutableList()
            val filesToDeleteAfterPersist = mutableListOf<String>()
            filesToDeleteAfterPersist.addAll(sweepExpiredEntriesLocked(entries, nowEpochMs))

            entries.removeAll { it.jobId == jobId }

            // Enforce hard caps (20 items, 10 MB total) by evicting oldest entries first.
            entries.sortBy { it.createdAtEpochMs }
            while (entries.isNotEmpty() &&
                (entries.size >= MAX_ITEMS || totalBytesOf(entries) + sizeBytes > MAX_TOTAL_BYTES)
            ) {
                val evicted = entries.removeAt(0)
                filesToDeleteAfterPersist.add(evicted.photoFileName)
            }

            val fileName = "$jobId.jpg"
            val targetPhoto = File(directory, fileName)

            val entry = CaptureQueueEntry(
                jobId = jobId,
                createdAtEpochMs = nowEpochMs,
                updatedAtEpochMs = nowEpochMs,
                dayKey = dayKey,
                status = status,
                photoFileName = fileName,
                photoBytes = sizeBytes,
                retryCount = 0,
                errorMessage = null,
                resolvedJson = null,
                note = note?.takeIf { it.isNotBlank() },
            )
            entries.add(entry)
            if (targetPhoto.isFile) {
                replacePhotoLocked(entry.jobId, jpegBytes, entries)
            } else {
                writeAtomic(targetPhoto, jpegBytes)
                try {
                    persistEntriesLocked(entries)
                } catch (e: IOException) {
                    targetPhoto.delete()
                    throw e
                }
            }
            for (obsoleteFile in filesToDeleteAfterPersist) {
                if (obsoleteFile != fileName) {
                    File(directory, obsoleteFile).delete()
                }
            }
            entry
        } catch (_: IOException) {
            null
        }
    }

    /**
     * Downscale [sourcePhoto] via [FoodPhotoEncoder.encodeFile] (`<=1280px` 70% JPEG) and enqueue
     * locally with zero network calls.
     */
    fun enqueueFile(
        sourcePhoto: File,
        dayKey: String,
        status: CaptureQueueStatus = CaptureQueueStatus.QUEUED_OFFLINE,
        note: String? = null,
        jobId: String = UUID.randomUUID().toString(),
        nowEpochMs: Long = clock(),
    ): CaptureQueueEntry? {
        val bytes = FoodPhotoEncoder.encodeFile(sourcePhoto) ?: return null
        return enqueue(
            jpegBytes = bytes,
            dayKey = dayKey,
            status = status,
            note = note,
            jobId = jobId,
            nowEpochMs = nowEpochMs,
        )
    }

    /** List all active queued entries in chronological order (oldest first). */
    fun list(): List<CaptureQueueEntry> = synchronized(lock) {
        loadEntriesLocked().sortedBy { it.createdAtEpochMs }
    }

    /** Look up one queued entry by [jobId], or `null` if absent. */
    fun get(jobId: String): CaptureQueueEntry? = synchronized(lock) {
        if (!isValidJobId(jobId)) return@synchronized null
        loadEntriesLocked().firstOrNull { it.jobId == jobId }
    }

    /** Return the local photo [File] for [jobId] inside [directory]. */
    fun photoFile(jobId: String): File = synchronized(lock) {
        require(isValidJobId(jobId)) { "Invalid queue jobId." }
        val previous = File(directory, "$jobId$PREVIOUS_SUFFIX")
        if (previous.isFile && pendingManifest().exists() && !recoverReplacementLocked()) {
            // A second filesystem refusal can delay restoration of the canonical name.
            return@synchronized previous
        }
        File(directory, "$jobId.jpg")
    }

    /**
     * Update a queued entry's status (e.g. `QUEUED_OFFLINE` -> `PROCESSING` -> `READY` / `FAILED`)
     * atomically on disk. Returns the updated entry, or `null` if [jobId] was not found.
     */
    fun updateStatus(
        jobId: String,
        status: CaptureQueueStatus,
        resolvedJson: String? = null,
        errorMessage: String? = null,
        incrementRetry: Boolean = false,
        nowEpochMs: Long = clock(),
    ): CaptureQueueEntry? = synchronized(lock) {
        if (!isValidJobId(jobId)) return@synchronized null
        if (!recoverReplacementLocked()) return@synchronized null
        val entries = loadEntriesLocked().toMutableList()
        val idx = entries.indexOfFirst { it.jobId == jobId }
        if (idx < 0) return@synchronized null
        val cur = entries[idx]
        val updated = cur.copy(
            status = status,
            updatedAtEpochMs = nowEpochMs,
            retryCount = if (incrementRetry) cur.retryCount + 1 else cur.retryCount,
            errorMessage = errorMessage,
            resolvedJson = resolvedJson ?: cur.resolvedJson,
        )
        entries[idx] = updated
        try {
            persistEntriesLocked(entries)
            updated
        } catch (_: IOException) {
            null
        }
    }

    /**
     * Remove [jobId] from `queue.json` atomically and delete `{jobId}.jpg` (called on confirm or dismiss).
     * Persists the updated manifest before deleting the photo file so manifest and disk stay consistent.
     * Returns `true` if the entry or its photo existed and was removed.
     */
    fun remove(jobId: String): Boolean = synchronized(lock) {
        if (!isValidJobId(jobId)) return@synchronized false
        if (!recoverReplacementLocked()) return@synchronized false
        val entries = loadEntriesLocked().toMutableList()
        val removedEntry = entries.removeAll { it.jobId == jobId }
        if (removedEntry) {
            try {
                persistEntriesLocked(entries)
            } catch (_: IOException) {
                return@synchronized false
            }
        }
        val photoDeleted = File(directory, "$jobId.jpg").delete()
        File(directory, "$jobId.jpg.tmp").delete()
        removedEntry || photoDeleted
    }

    /**
     * Sweep entries older than [EXPIRY_MS] (7 days) along with their photo files, plus any
     * orphan `.jpg` or stale `.tmp` files in [directory] not referenced by the live manifest.
     * Persists the updated manifest before deleting expired photo files.
     * Returns the total number of expired entries and orphan files removed.
     */
    fun sweep(nowEpochMs: Long = clock()): Int = synchronized(lock) {
        if (!directory.isDirectory) return@synchronized 0
        if (!recoverReplacementLocked()) return@synchronized 0
        val entries = loadEntriesLocked().toMutableList()
        val expiredPhotoFiles = sweepExpiredEntriesLocked(entries, nowEpochMs)
        var expiredCount = 0
        if (expiredPhotoFiles.isNotEmpty()) {
            try {
                persistEntriesLocked(entries)
                for (fileName in expiredPhotoFiles) {
                    File(directory, fileName).delete()
                }
                expiredCount = expiredPhotoFiles.size
            } catch (_: IOException) {
                // Keep manifest and expired photo files consistent if manifest rewrite failed.
                return@synchronized 0
            }
        }

        val liveFileNames = entries.mapTo(HashSet()) { it.photoFileName }
        var orphanCount = 0
        val files = directory.listFiles().orEmpty()
        for (file in files) {
            if (!file.isFile) continue
            val name = file.name
            if (name == MANIFEST_NAME || name == NOMEDIA_NAME) continue
            if (name.endsWith(".jpg") && name !in liveFileNames) {
                if (file.delete()) orphanCount++
            } else if (name.endsWith(".tmp")) {
                if (file.delete()) orphanCount++
            }
        }
        expiredCount + orphanCount
    }

    /** Total bytes of all live queued photos recorded in the manifest. */
    fun totalPhotoBytes(): Long = synchronized(lock) {
        totalBytesOf(loadEntriesLocked())
    }

    /** Clear all queued entries and delete their photo files. */
    fun clear() = synchronized(lock) {
        if (!directory.isDirectory) return@synchronized
        val files = directory.listFiles().orEmpty()
        for (file in files) {
            if (file.isFile && file.name != NOMEDIA_NAME) {
                file.delete()
            }
        }
    }

    private fun manifestFile(): File = File(directory, MANIFEST_NAME)

    private fun prepareDirectory() {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Unable to create concierge queue directory: ${directory.absolutePath}")
        }
        val nomedia = File(directory, NOMEDIA_NAME)
        if (!nomedia.exists()) {
            try {
                nomedia.createNewFile()
            } catch (_: IOException) {
                // Non-fatal: .nomedia only hides photos from Android MediaStore
            }
        }
    }

    private fun sweepExpiredEntriesLocked(entries: MutableList<CaptureQueueEntry>, nowEpochMs: Long): List<String> {
        val expiredPhotos = mutableListOf<String>()
        val it = entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (nowEpochMs - entry.createdAtEpochMs > EXPIRY_MS) {
                expiredPhotos.add(entry.photoFileName)
                it.remove()
            }
        }
        return expiredPhotos
    }

    private fun totalBytesOf(entries: List<CaptureQueueEntry>): Long {
        var total = 0L
        for (e in entries) {
            total += e.photoBytes.coerceAtLeast(0L)
        }
        return total
    }

    private fun loadEntriesLocked(): List<CaptureQueueEntry> {
        val manifest = manifestFile()
        if (!manifest.isFile) return emptyList()
        val raw = try {
            manifest.readText(Charsets.UTF_8)
        } catch (_: IOException) {
            return emptyList()
        }
        return parseManifestJson(raw)
    }

    private fun persistEntriesLocked(entries: List<CaptureQueueEntry>) {
        val payload = encodeManifestJson(entries).toByteArray(Charsets.UTF_8)
        writeAtomic(manifestFile(), payload)
    }

    private fun pendingManifest() = File(directory, "$MANIFEST_NAME.tmp")

    /**
     * The directory lock permits one replacement at a time. Stage the entire next manifest
     * before parking the old photo. Renaming that manifest consumes the pending file and
     * commits the pair, even when both jobs have identical metadata. No other writer or
     * sweep may reuse/remove the pending file until the previous photo is accounted for.
     */
    private fun replacePhotoLocked(jobId: String, bytes: ByteArray, entries: List<CaptureQueueEntry>) {
        val pending = pendingManifest()
        val photo = File(directory, "$jobId.jpg")
        val previous = File(directory, "$jobId$PREVIOUS_SUFFIX")
        try {
            stage(pending, encodeManifestJson(entries).toByteArray(Charsets.UTF_8))
            writeAtomic(photo, bytes) {
                if (!photo.renameTo(previous)) throw IOException("Could not retain original photo")
            }
            publish(pending, manifestFile())
        } finally {
            // Leave both files for recovery if the rollback rename itself fails.
            if (previous.exists()) recoverReplacementLocked() else pending.delete()
        }
    }

    private fun recoverReplacementLocked(): Boolean {
        if (!directory.isDirectory) return true
        val files = directory.listFiles() ?: return false
        val backups = files.filter { it.name.endsWith(PREVIOUS_SUFFIX) }
        if (backups.isEmpty()) return true
        val previous = backups.singleOrNull() ?: return false
        val id = previous.name.removeSuffix(PREVIOUS_SUFFIX)
        if (!isValidJobId(id) || !previous.isFile) return false
        val pending = pendingManifest()
        val photo = File(directory, "$id.jpg")
        if (!pending.exists()) return manifestFile().isFile && photo.isFile && previous.delete()
        if (!pending.isFile || !previous.renameTo(photo)) return false
        pending.delete()
        return true
    }

    private fun writeAtomic(target: File, bytes: ByteArray, beforePublish: () -> Unit = {}) {
        prepareDirectory()
        val tmp = File(directory, "${target.name}.tmp")
        try {
            stage(tmp, bytes)
            beforePublish()
            publish(tmp, target)
        } finally {
            tmp.delete()
        }
    }

    private fun stage(tmp: File, bytes: ByteArray) {
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.flush()
            try {
                out.fd.sync()
            } catch (_: Exception) {
                // Some virtual/test filesystems do not support fsync
            }
        }
    }

    private fun publish(tmp: File, target: File) {
        try {
            if (!rename(tmp, target)) throw IOException("Could not atomically rename ${tmp.name} to ${target.name}")
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Atomic write failed for ${target.name}", e)
        }
    }

    companion object {
        const val DIR_NAME = "concierge_queue"
        const val MANIFEST_NAME = "queue.json"
        private const val PREVIOUS_SUFFIX = ".jpg.previous"
        private const val NOMEDIA_NAME = ".nomedia"
        const val MANIFEST_VERSION = 1

        /** Maximum number of queued capture items kept on disk. */
        const val MAX_ITEMS = 20

        /** Hard disk budget for all queued photos combined (10 MB). */
        const val MAX_TOTAL_BYTES = 10L * 1024L * 1024L

        /** Auto-expiry window for queued items and orphan photos (7 days). */
        const val EXPIRY_MS = 7L * 24L * 60L * 60L * 1_000L

        private val SAFE_JOB_ID_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")
        private val DIR_LOCKS = ConcurrentHashMap<String, Any>()

        private fun lockFor(dir: File): Any {
            val key = try {
                dir.canonicalPath
            } catch (_: IOException) {
                dir.absolutePath
            }
            return DIR_LOCKS.computeIfAbsent(key) { Any() }
        }

        /** Default queue directory under `filesDir/concierge_queue/` (excluded from `.noopbak`). */
        fun defaultDir(ctx: Context): File = File(ctx.applicationContext.filesDir, DIR_NAME)

        fun forContext(ctx: Context, clock: () -> Long = { System.currentTimeMillis() }): ConciergeCaptureQueue =
            ConciergeCaptureQueue(defaultDir(ctx), clock)

        /**
         * Reclaims any pending attachments left in `PROCESSING` when a capture host closed before
         * user confirmation (`DC-P3FBW-077`), returning them to `QUEUED_OFFLINE` without losing data.
         */
        fun retainPendingAcrossHostClose(
            queue: ConciergeCaptureQueue,
            dayKey: String? = null,
        ): List<CaptureQueueEntry> {
            val all = queue.list()
            for (entry in all) {
                if (entry.status == CaptureQueueStatus.PROCESSING) {
                    queue.updateStatus(entry.jobId, CaptureQueueStatus.QUEUED_OFFLINE)
                }
            }
            return queue.list().filter { dayKey == null || it.dayKey == dayKey }
        }

        internal fun isValidJobId(jobId: String): Boolean = SAFE_JOB_ID_REGEX.matches(jobId)

        internal fun encodeManifestJson(entries: List<CaptureQueueEntry>): String {
            val arr = JSONArray()
            for (e in entries) {
                val obj = JSONObject()
                    .put("jobId", e.jobId)
                    .put("createdAtEpochMs", e.createdAtEpochMs)
                    .put("updatedAtEpochMs", e.updatedAtEpochMs)
                    .put("dayKey", e.dayKey)
                    .put("status", e.status.name)
                    .put("photoFileName", e.photoFileName)
                    .put("photoBytes", e.photoBytes)
                    .put("retryCount", e.retryCount)
                if (e.errorMessage != null) obj.put("errorMessage", e.errorMessage)
                if (e.resolvedJson != null) obj.put("resolvedJson", e.resolvedJson)
                if (e.note != null) obj.put("note", e.note)
                arr.put(obj)
            }
            return JSONObject()
                .put("version", MANIFEST_VERSION)
                .put("items", arr)
                .toString()
        }

        internal fun parseManifestJson(raw: String): List<CaptureQueueEntry> {
            if (raw.isBlank()) return emptyList()
            val root = try {
                JSONObject(raw)
            } catch (_: Exception) {
                return emptyList()
            }
            val arr = root.optJSONArray("items") ?: return emptyList()
            val out = ArrayList<CaptureQueueEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val jobId = obj.optString("jobId").trim()
                if (!isValidJobId(jobId)) continue
                val statusName = obj.optString("status").trim()
                val status = CaptureQueueStatus.entries.firstOrNull { it.name == statusName }
                    ?: CaptureQueueStatus.QUEUED_OFFLINE
                val photoFileName = obj.optString("photoFileName").trim()
                    .takeIf { it == "$jobId.jpg" } ?: "$jobId.jpg"
                val createdAt = obj.optLong("createdAtEpochMs", 0L)
                val updatedAt = obj.optLong("updatedAtEpochMs", createdAt)
                val dayKey = obj.optString("dayKey", "")
                val photoBytes = obj.optLong("photoBytes", 0L).coerceAtLeast(0L)
                val retryCount = obj.optInt("retryCount", 0).coerceAtLeast(0)
                val errorMessage = if (obj.has("errorMessage") && !obj.isNull("errorMessage")) {
                    obj.optString("errorMessage").takeIf { it.isNotBlank() }
                } else null
                val resolvedJson = if (obj.has("resolvedJson") && !obj.isNull("resolvedJson")) {
                    obj.optString("resolvedJson").takeIf { it.isNotBlank() }
                } else null
                val note = if (obj.has("note") && !obj.isNull("note")) {
                    obj.optString("note").takeIf { it.isNotBlank() }
                } else null
                out.add(
                    CaptureQueueEntry(
                        jobId = jobId,
                        createdAtEpochMs = createdAt,
                        updatedAtEpochMs = updatedAt,
                        dayKey = dayKey,
                        status = status,
                        photoFileName = photoFileName,
                        photoBytes = photoBytes,
                        retryCount = retryCount,
                        errorMessage = errorMessage,
                        resolvedJson = resolvedJson,
                        note = note,
                    ),
                )
            }
            return out
        }
    }
}
