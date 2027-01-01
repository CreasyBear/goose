package com.noop.testcentre

import android.content.Context
import com.noop.core.LiveWaiting
import com.noop.mgcore.ImuPayload
import com.noop.mgcore.ImuRecord
import com.noop.protocol.Whoop5RawImu
import com.noop.data.mg.atomicSidecar
import com.noop.data.mg.directorySync
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Stores decoded NOOPIMU2 100 Hz IMU in fixed UTC half-hour segments owned by one capture session. */
class ImuSessionFileStore(private val context: Context) {
    data class Stats(val bytes: Long, val coveredSeconds: Int, val firstTs: Long?)
    data class ExportSegment(val name: String, val data: ByteArray, val startTs: Long, val endTs: Long,
                             val sampleCount: Int)
    private val prefs = context.getSharedPreferences("imu-session-windows", Context.MODE_PRIVATE)
    private val directory = File(context.filesDir, "raw-imu-sessions").apply { mkdirs() }
    private val receipt = File(context.noBackupFilesDir, "imu-device-erasure.json")

    fun start(id: String, deviceId: String, fromMs: Long) = synchronized(lock) {
        check(id !in reserved())
        prefs.edit().putStringSet("ids", ids() + id).putString("$id.device", deviceId)
            .putString("$id.capture", UUID.randomUUID().toString())
            .putLong("$id.from", fromMs / 1_000L).putLong("$id.fromMs", fromMs)
            .remove("$id.to").remove("$id.toMs").apply()
        sessionDir(id).mkdirs()
    }

    fun complete(id: String, toMs: Long) = synchronized(lock) {
        flushSession(id)
        if (id in ids()) prefs.edit().putLong("$id.to", toMs / 1_000L).putLong("$id.toMs", toMs).apply()
    }

    fun register(id: String, deviceId: String, fromMs: Long, toMs: Long) = synchronized(lock) {
        start(id, deviceId, fromMs); complete(id, toMs)
    }

    /** Remove routing only. Files are removed separately so callers can keep deletion retryable. */
    fun remove(id: String) = synchronized(lock) {
        check(id !in reserved())
        pending.keys.filter { it.startsWith("$id/") }.forEach(pending::remove)
        seen.keys.filter { it.startsWith(sessionDir(id).absolutePath + File.separator) }.forEach(seen::remove)
        prefs.edit().putStringSet("ids", ids() - id).remove("$id.device").remove("$id.capture").remove("$id.from")
            .remove("$id.fromMs").remove("$id.to").remove("$id.toMs").apply()
    }

    /** True while a bounded capture is active or still missing seconds recoverable from strap history. */
    fun needsHighThroughput(deviceId: String): Boolean = synchronized(lock) {
        ids().any { id ->
            if (prefs.getString("$id.device", null) != deviceId) return@any false
            if (!prefs.contains("$id.to")) return@any true
            val fromMs = prefs.getLong("$id.fromMs", prefs.getLong("$id.from", 0L) * 1_000L)
            val toMs = prefs.getLong("$id.toMs", prefs.getLong("$id.to", 0L) * 1_000L)
            val baseFrom = (fromMs + 999L) / 1_000L
            val to = toMs / 1_000L - 1L
            if (baseFrom > to) return@any false
            val present = buildSet {
                segmentFiles(id).forEach { addAll(timestamps(it)) }
                pending.filterKeys { it.startsWith("$id/") }.values.flatten().forEach { add(it.ts) }
            }
            // Match export's one-second producer-start allowance, without hiding any later gap.
            val first = present.minOrNull()?.takeIf { it <= baseFrom + 1 } ?: baseFrom
            (first..to).any { it !in present }
        }
    }

    /** Only this exact offer can resume. A missing registry answer can only be resolved by keeping the files. */
    internal data class Cleanup(val token: String, val confirmed: Boolean)

    private fun readPlan(): JSONObject? =
        if (Files.notExists(receipt.toPath(), LinkOption.NOFOLLOW_LINKS)) null else JSONObject(receipt.readText())

    private fun JSONObject.offer() = Cleanup(getString("token"), getBoolean("confirmed"))

    private fun reserved() = readPlan()?.getJSONObject("sessions")?.keys()?.asSequence()?.toSet().orEmpty()

    internal fun cleanup(): Cleanup? = synchronized(lock) { readPlan()?.offer() }

    /** A stop between a registry commit and its receipt leaves the result unknown.
     * Hold those exact files until cleanup or an explicit decision to keep them.
     * Other files and new live inserts can continue. */
    internal fun heldFiles(queue: String): Set<String> = synchronized(lock) {
        val plan = readPlan() ?: return@synchronized emptySet()
        plan.optJSONObject("queues")?.optJSONObject(queue)?.keys()?.asSequence()?.toSet().orEmpty()
    }

    private fun save(plan: JSONObject) = atomicSidecar(receipt) { it.write(plan.toString().toByteArray()) }

    private fun checkedDirectory(id: String): File {
        check(id.isNotBlank() && id != "." && id != ".." && File(id).name == id)
        return sessionDir(id).also { check(it.canonicalFile.parentFile == directory.canonicalFile && !Files.isSymbolicLink(it.toPath())) }
    }

    private fun window(id: String) = JSONArray()
        .put(checkNotNull(prefs.getString("$id.device", null)))
        .put(prefs.getString("$id.capture", ""))
        .put(prefs.getLong("$id.from", Long.MIN_VALUE))
        .put(prefs.getLong("$id.to", Long.MAX_VALUE)).toString()

    internal fun checkClosed(devices: Set<String>) = synchronized(lock) {
        check(readPlan() == null)
        for (id in ids()) {
            if (checkNotNull(prefs.getString("$id.device", null)) in devices) check(prefs.contains("$id.to"))
        }
    }

    /** No routing change or unlink before the registry answers. Reserve only closed windows. */
    internal fun prepareErasure(devices: Set<String>, drops: List<LiveWaiting.Drop> = emptyList()): Cleanup? = synchronized(lock) {
        checkClosed(devices)
        val sessions = JSONObject()
        for (id in ids()) {
            if (checkNotNull(prefs.getString("$id.device", null)) !in devices) continue
            checkedDirectory(id)
            flushSession(id)
            sessions.put(id, window(id))
        }
        if (sessions.length() == 0 && drops.isEmpty()) return@synchronized null
        val queues = JSONObject()
        for (drop in drops) {
            val name = drop.directory.name
            check(!queues.has(name) && drop.directory == queueDirectory(name))
            queues.put(name, drop.selection)
        }
        val plan = JSONObject().put("token", UUID.randomUUID().toString())
            .put("confirmed", false).put("sessions", sessions).put("queues", queues)
        save(plan)
        plan.offer()
    }

    private fun queueDirectory(name: String): File {
        check(name == "live-waiting" || name == "live-waiting-plain")
        return File(context.filesDir, name).also { check(!Files.isSymbolicLink(it.toPath())) }
    }

    internal fun confirmErasure(expected: Cleanup) = synchronized(lock) {
        val plan = checkNotNull(readPlan())
        check(!expected.confirmed && plan.offer() == expected)
        save(plan.put("confirmed", true))
        plan.offer()
    }

    /** Retry only the reserved directories, even if the device disappeared or was paired again. */
    internal fun resolveErasure(expected: Cleanup) = synchronized(lock) {
        val plan = checkNotNull(readPlan())
        check(plan.offer() == expected)
        if (expected.confirmed) {
            val queues = plan.optJSONObject("queues") ?: JSONObject()
            for (name in queues.keys()) {
                LiveWaiting.Drop(queueDirectory(name), queues.getJSONObject(name)).finish()
            }
            val sessions = plan.getJSONObject("sessions")
            val owned = sessions.keys().asSequence().toSortedSet()
            val routed = ids()
            val edit = prefs.edit().putStringSet("ids", routed - owned)
            for (id in owned) {
                checkedDirectory(id)
                if (id in routed) {
                    check(prefs.contains("$id.to") && window(id) == sessions.getString(id))
                }
                edit.remove("$id.device").remove("$id.capture").remove("$id.from").remove("$id.fromMs")
                    .remove("$id.to").remove("$id.toMs")
            }
            // Force a write even after a failed commit changed SharedPreferences in memory.
            check(edit.putString("lastCleanup", UUID.randomUUID().toString()).commit())
            for (id in owned) {
                pending.keys.filter { it.startsWith("$id/") }.forEach(pending::remove)
                val dir = checkedDirectory(id)
                seen.keys.filter { it.startsWith(dir.absolutePath + File.separator) }.forEach(seen::remove)
                if (Files.notExists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
                for (part in checkNotNull(dir.listFiles())) {
                    check(Files.isRegularFile(part.toPath(), LinkOption.NOFOLLOW_LINKS) && part.extension == "imus")
                    Files.delete(part.toPath())
                }
                Files.delete(dir.toPath())
            }
            directorySync(directory)
        }
        Files.delete(receipt.toPath())
        directorySync(checkNotNull(receipt.parentFile))
    }

    fun stats(id: String, from: Long, to: Long): Stats = synchronized(lock) {
        // Coverage needs timestamps, not decoded 6-axis payloads. Reuse the per-file timestamp index
        // instead of inflating every .imus block on each one-second UI refresh.
        val covered = buildSet {
            segmentFiles(id).forEach { file -> addAll(timestamps(file).filter { it in from..to }) }
            pending.filterKeys { it.startsWith("$id/") }.values.flatten()
                .forEach { record -> if (record.ts in from..to) add(record.ts) }
        }
        val disk = segmentFiles(id).sumOf { it.length() }
        val pendingBytes = pending.filterKeys { it.startsWith("$id/") }.values.flatten()
            .sumOf { it.columns.size.toLong() * 2 + RECORD_HEADER_BYTES }
        Stats(disk + pendingBytes, covered.size, covered.minOrNull())
    }

    fun append(deviceId: String, frame: ByteArray, receivedAtMs: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        val decoded = Whoop5RawImu.decode(frame) ?: return 0
        val columns = Whoop5RawImu.rawColumns(frame) ?: return 0
        val ts = decoded.baseTs
        var writes = 0
        for (id in ids()) {
            if (prefs.getString("$id.device", null) != deviceId) continue
            val from = prefs.getLong("$id.from", Long.MAX_VALUE)
            val to = if (prefs.contains("$id.to")) prefs.getLong("$id.to", Long.MIN_VALUE) else Long.MAX_VALUE
            if (ts !in from..to) continue
            val bucket = bucketStart(ts); val file = segmentFile(id, bucket)
            if (!timestamps(file).add(ts)) continue
            val key = "$id/$bucket"
            pending.getOrPut(key) { mutableListOf() } += ImuRecord(ts, receivedAtMs, columns)
            if (pending[key]!!.size >= BLOCK_SECONDS) flushKey(key)
            writes++
        }
        writes
    }

    /** Exact selected interval, still in the canonical decoded .imus format. */
    fun exportSegments(id: String, from: Long, to: Long): List<ExportSegment> = synchronized(lock) {
        flushSession(id)
        readRecords(id, from, to, includePending = false).distinctBy { it.ts }.sortedBy { it.ts }
            .groupBy { bucketStart(it.ts) }.toSortedMap().map { (bucket, records) ->
                ExportSegment("imu-${utcName(bucket)}.imus", ImuPayload.encode(bucket, records), records.first().ts,
                    records.last().ts, records.size * SAMPLE_RATE)
            }
    }

    private fun readRecords(id: String, from: Long, to: Long, includePending: Boolean): List<ImuRecord> {
        val rows = segmentFiles(id).flatMap { ImuPayload.legacyRecords(it) }.filter { it.ts in from..to }.toMutableList()
        if (includePending) rows += pending.filterKeys { it.startsWith("$id/") }.values.flatten().filter { it.ts in from..to }
        return rows
    }

    private fun flushSession(id: String) = pending.keys.filter { it.startsWith("$id/") }.toList().forEach(::flushKey)
    private fun flushKey(key: String) {
        val records = pending[key].orEmpty(); if (records.isEmpty()) return
        val id = key.substringBefore('/'); val bucket = key.substringAfter('/').toLong()
        val file = segmentFile(id, bucket)
        file.parentFile?.mkdirs()
        ImuPayload.appendBlock(file,bucket,records)
        pending.remove(key)
    }

    private fun timestamps(file: File): MutableSet<Long> = seen.getOrPut(file.absolutePath) {
        ImuPayload.legacyRecords(file).mapTo(mutableSetOf()) { it.ts }
    }
    private fun ids() = prefs.getStringSet("ids", emptySet()).orEmpty()
    private fun sessionDir(id: String) = File(directory, id)
    private fun segmentFiles(id: String) = sessionDir(id).listFiles { f -> f.isFile && f.extension == "imus" }
        .orEmpty().sortedBy { it.name }
    private fun segmentFile(id: String, bucket: Long) = File(sessionDir(id), "imu-${utcName(bucket)}.imus")

    companion object {
        private val lock = Any(); private val seen = mutableMapOf<String, MutableSet<Long>>()
        private val pending = mutableMapOf<String, MutableList<ImuRecord>>()
        const val SAMPLE_RATE = 100; const val AXES = 6; const val BLOCK_SECONDS = 30
        const val SEGMENT_SECONDS = 30 * 60L; const val PAYLOAD_BYTES = SAMPLE_RATE * AXES * 2
        private const val RECORD_HEADER_BYTES = 20L
        internal fun bucketStart(ts: Long) = Math.floorDiv(ts, SEGMENT_SECONDS) * SEGMENT_SECONDS
        internal fun utcName(ts: Long): String = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.ofEpochSecond(ts))
    }
}
