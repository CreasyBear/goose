package com.noop.core

import com.noop.data.mg.directorySync
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * A successful [add] appends the line before returning so another process can recover it. Every five arrivals
 * trigger a force. While storage is slow or refusing, more than five lines may still be exposed to power loss.
 *
 * It stores nothing. The readings go to the core from memory, and [Segment.stored] hears of each one that the core has.
 * What an earlier process left is asked again as it stands ([offerLeft]): a line is what the core is asked for one reading,
 * and the core stores a reading once, however often it is asked.
 */
internal class LiveWaiting(
    private val directory: File,
    private val scope: CoroutineScope,
    private val log: (String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val maxBytes: Long = MAX_BYTES,
    private val heldFiles: () -> Set<String> = { emptySet() },
    private val forceFile: (File, FileOutputStream?) -> Unit = ::syncFile,
) {
    /** One file. It goes once each of its readings is stored and the store has had the time to get them onto the disk. */
    inner class Segment internal constructor(internal val file: File, internal val beganMs: Long) {
        internal val generation = queueGeneration
        internal var waiting = 0
        internal var storedMs = 0L
        internal var dirty = 0
        internal var directoryPending = true
        internal var retry = false

        fun stored() = synchronized(lock) {
            waiting--
            storedMs = now()
        }
    }

    private class Line(val text: String, val op: String, val args: JSONObject) {
        val list: String? = LISTS.firstOrNull(args::has)

        /** Whether the core can be asked for both at once. The first reading of a connection says so, and begins a batch. */
        fun goesWith(next: Line) = list != null && op == next.op && list == next.list && !next.args.optBoolean("connected") &&
            args.optString("deviceId") == next.args.optString("deviceId") && args.optString("family") == next.args.optString("family")
    }

    private val lock = Any()
    private var queueGeneration = 0L
    private var segment: Segment? = null
    private var out: FileOutputStream? = null
    @Volatile internal var unsynced = 0
        private set
    // Only the single, non-suspending force and close may outlive the producing scope.
    // Keep its IO dispatcher. A cancelled producer must not cancel an already scheduled force.
    private val disk = CoroutineScope(scope.coroutineContext.minusKey(Job))
    private var forcing: Segment? = null
    private var retryScheduled = false
    private val closed = ArrayList<Segment>()
    private var refused = false
    @Volatile internal var refusedAppends = 0L
        private set
    enum class RetryReason { UnreadableFile, StoreRefused }
    @Volatile var retryReason: RetryReason? = null
        private set

    init {
        scope.coroutineContext[Job]?.invokeOnCompletion {
            synchronized(lock) {
                // A cancelled delay cannot be relied on to retry a refused force.
                allowRetry()
                close()
                requestForce()
            }
        }
    }

    /** Null when the disk took nothing. The reading then waits in memory alone. */
    fun add(op: String, args: JSONObject): Segment? = synchronized(lock) {
        try {
            if (!scope.isActive) throw IOException("collector stopped")
            val at = now()
            if (segment?.let { at < it.beganMs || at - it.beganMs >= SEGMENT_MS } == true) close()
            val to = segment ?: begin(at)
            val stream = checkNotNull(out)
            stream.write("${JSONObject().put("op", op).put("args", args)}\n".toByteArray())
            to.waiting++
            to.dirty++
            unsynced++
            if (unsynced >= LINES_PER_SYNC) requestForce()
            if (unsynced == LINES_PER_SYNC + 1) log("Live readings: more than five appends await sync")
            refused = false
            to
        } catch (e: IOException) {
            refusedAppends++
            if (!refused) log("Live readings: the phone could not write them down (${e.message}); they wait in memory")
            refused = true
            close()
            null
        }
    }

    data class Cutoff(val generation: Long, val timeNs: Long)

    /** The caller holds the store mutex. Rotate under the arrival lock, then release it before
     * asking the registry. Even an identical reading now goes into a different file. */
    fun boundary(): Pair<Cutoff, List<File>> = synchronized(lock) {
        close()
        val before = if (Files.notExists(directory.toPath())) emptyList() else
            directory.listFiles { file -> file.name.endsWith(SUFFIX) }?.toList() ?: throw IOException("Cannot list live readings")
        Cutoff(++queueGeneration, System.nanoTime()) to before
    }

    /** Check writability and freeze exact file/owner pairs. The device removal receipt
     * persists both queues and the closed motion windows in one decision. */
    fun prepareDrop(before: List<File>, isIts: (String) -> Boolean): Drop? {
        val selection = JSONObject()
        for (file in before) {
            if (Files.notExists(file.toPath())) continue // already stored and swept
            val ids = file.useLines { lines ->
                lines.mapNotNull { parsed(it)?.args?.optString("deviceId") }.filter(isIts).toSet()
            }
            if (ids.isNotEmpty()) selection.put(file.name, JSONArray(ids.toList()))
        }
        if (selection.length() == 0) return null
        Files.delete(File.createTempFile("erase-", ".tmp", directory).toPath())
        return Drop(directory, selection)
    }

    class Drop(val directory: File, val selection: JSONObject) {
        fun finish() {
            if (Files.notExists(directory.toPath())) return
            for (name in selection.keys()) {
                check(File(name).name == name && name.endsWith(SUFFIX))
                val file = File(directory, name)
                if (Files.notExists(file.toPath())) continue
                check(!Files.isSymbolicLink(file.toPath()))
                val owners = selection.getJSONArray(name)
                val ids = (0 until owners.length()).map { owners.getString(it) }.toSet()
                val all = file.readLines()
                val left = all.filterNot { text -> parsed(text)?.args?.optString("deviceId")?.let(ids::contains) == true }
                if (left.size < all.size) replace(directory, file, left)
            }
            directorySync(directory)
        }
    }

    /** Both queues contribute to the same receipt. Only the registry caller can
     * acknowledge their in-memory rows, while it still holds writer admission. */
    class Erasure {
        private val selections = mutableListOf<Drop>()
        val drops: List<Drop> get() = selections
        private val acknowledgements = mutableListOf<() -> Unit>()

        private fun stage(drop: Drop?, acknowledge: () -> Unit) {
            if (drop != null) selections += drop
            acknowledgements += acknowledge
        }

        fun registrySucceeded() {
            acknowledgements.forEach { it() }
            acknowledgements.clear()
        }

        companion object {
            /** A joint erasure waits for explicit registry acknowledgement, even when a
             * rejected admission returns normally. Single-queue callers have a throwing
             * Unit operation or an explicit Boolean result. */
            suspend fun <T> during(
                joint: Erasure?, drop: Drop?, acknowledge: () -> Unit, delete: suspend () -> T,
            ): T {
                joint?.stage(drop, acknowledge)
                val answer = delete()
                val result: Any? = answer
                if (joint == null && (result === Unit || result == true)) {
                    acknowledge()
                    drop?.finish()
                }
                return answer
            }
        }
    }

    /**
     * Asks the core for what an earlier process left, the oldest first. [ask] answers true once the core has it. False when
     * something waits still.
     */
    suspend fun offerLeft(ask: suspend (op: String, args: JSONObject) -> Boolean): Boolean {
        retryReason = null
        val held = runCatchingCancellable { heldFiles() }.getOrNull()
        if (held == null) {
            retryReason = RetryReason.UnreadableFile
            log("Live readings: unfinished deletion. Replay is paused.")
            return false
        }
        var isAll = true
        val over = synchronized(lock) { closed.map { it.file } }
        for (file in files().filterNot { "-$process-" in it.name || it in over }) {
            if (file.name in held) {
                retryReason = RetryReason.UnreadableFile
                isAll = false
                continue
            }
            val texts = runCatchingCancellable { file.readLines() }.getOrNull()
            if (texts == null) {
                retryReason = RetryReason.UnreadableFile
                isAll = false
                continue
            }
            // A line that a dying phone cut short is no reading.
            val lines = texts.mapNotNull(::parsed)
            if (lines.size < texts.size) log("Live readings: ${texts.size - lines.size} of an earlier start could not be read")
            val left = ArrayList<Line>()
            var from = 0
            while (from < lines.size) {
                var to = from + 1
                while (to < lines.size && to - from < LINES_PER_ASK && lines[to - 1].goesWith(lines[to])) to++
                val run = lines.subList(from, to)
                if (!ask(run.first().op, asOne(run))) left += run
                from = to
            }
            // The caller serializes replay with erasure. Forcing a previous process's file must not stall arrivals.
            if (left.isEmpty()) synchronized(lock) { closed += Segment(file, 0L).also { it.storedMs = now() } }
            else if (left.size < texts.size) replace(directory, file, left.map { it.text })
            if (left.isNotEmpty()) {
                if (retryReason == null) retryReason = RetryReason.StoreRefused
                isAll = false
            }
        }
        if (isAll) scope.launch {
            delay(AFTER_STORED_MS)
            synchronized(lock) { sweep() }
        }
        return isAll
    }

    private fun begin(at: Long): Segment {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("no folder")
        val previous = files()
        if (previous.sumOf { it.length() } >= maxBytes) throw IOException("the folder is full")
        // Keep replay order across boundaries within a millisecond and when the wall clock moves back.
        val last = previous.lastOrNull()?.name?.substringBefore('-')?.toLongOrNull()
        val stamp = if (last == null) at else maxOf(at, last + 1)
        val file = File(directory, String.format(Locale.ROOT, "%014d-%s-%s%s", stamp, process, UUID.randomUUID().toString().take(8), SUFFIX))
        out = FileOutputStream(file)
        return Segment(file, at).also { segment = it }
    }

    private fun close() {
        val stream = out ?: return
        val ending = checkNotNull(segment)
        closed += ending
        requestForce()
        segment = null
        out = null
        // At most the active writer and the worker's descriptor stay open, even if IO stalls across rotations.
        if (forcing !== ending) closeStream(stream)
        sweep()
    }

    private fun closeStream(stream: FileOutputStream) {
        try { stream.close() } catch (_: IOException) { log("Live readings: could not close the journal") }
    }

    /** Called under lock. Coalesce work in the existing segments, never a job or copy per reading. */
    private fun requestForce() {
        if (forcing != null || unsynced == 0) return
        val target = closed.firstOrNull { it.dirty > 0 && !it.retry }
            ?: segment?.takeIf { it.dirty > 0 && !it.retry } ?: return
        val stream = out.takeIf { target === segment }
        forcing = target
        disk.launch {
            // Count only the prefix already written when this force starts. Later writes need another pass.
            val count = synchronized(lock) { target.dirty }
            val complete = count == 0 || force(target, stream) || force(target, stream)
            synchronized(lock) {
                if (stream != null && stream !== out) closeStream(stream)
                forcing = null
                if (target.dirty > 0) {
                    if (complete) {
                        target.directoryPending = false
                        target.dirty -= count
                        unsynced -= count
                    } else if (target !== segment && Files.notExists(target.file.toPath())) {
                        // A completed erasure can remove a rotated journal before we reopen it.
                        retire(target)
                    } else {
                        target.retry = true
                        log("Live readings: sync failed, $unsynced appends still unconfirmed")
                        retryLater()
                    }
                }
                requestForce()
            }
        }
    }

    private fun force(target: Segment, stream: FileOutputStream?): Boolean = try {
        forceFile(target.file, stream)
        if (target.directoryPending) {
            directorySync(directory)
            directory.parentFile?.let { directorySync(it) }
        }
        true
    } catch (_: IOException) {
        false
    } catch (_: UnsupportedOperationException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun allowRetry() {
        closed.forEach { it.retry = false }
        segment?.retry = false
    }

    private fun retryLater() {
        if (retryScheduled || !scope.isActive) return
        retryScheduled = true
        scope.launch {
            delay(RETRY_MS)
            synchronized(lock) {
                retryScheduled = false
                allowRetry()
                requestForce()
            }
        }
    }

    private fun retire(done: Segment) {
        unsynced -= done.dirty
        done.dirty = 0
    }

    private fun sweep() {
        closed.removeAll { done ->
            val expired = done.waiting <= 0 && now() - done.storedMs >= AFTER_STORED_MS
            val removed = expired && (done.file.delete() || Files.notExists(done.file.toPath()))
            if (removed) retire(done)
            removed
        }
    }

    private fun files(): List<File> =
        directory.listFiles { file -> file.name.endsWith(SUFFIX) }.orEmpty().sortedBy { it.name }

    private fun asOne(run: List<Line>): JSONObject {
        val list = run.first().list ?: return run.first().args
        val all = JSONArray()
        for (line in run) line.args.getJSONArray(list).let { of -> for (at in 0 until of.length()) all.put(of.get(at)) }
        return JSONObject(run.first().args.toString()).put(list, all)
    }

    companion object {
        internal fun syncFile(file: File, stream: FileOutputStream?) {
            if (stream != null) stream.fd.sync()
            else {
                // Rotation behind a stalled force. Never create, truncate or follow a replacement link.
                FileChannel.open(file.toPath(), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { it.force(true) }
            }
        }

        private fun replace(directory: File, file: File, lines: List<String>) {
            if (lines.isEmpty()) {
                if (!file.delete() && file.exists()) throw IOException("could not remove ${file.name}")
                return
            }
            val next = File(directory, "${file.name}.next")
            check(!Files.isSymbolicLink(next.toPath()))
            FileOutputStream(next).use {
                it.write(lines.joinToString("\n", postfix = "\n").toByteArray())
                it.fd.sync()
            }
            if (!next.renameTo(file)) throw IOException("could not replace ${file.name}")
        }

        private fun parsed(text: String): Line? = runCatching {
            JSONObject(text).let { Line(text, it.getString("op"), it.getJSONObject("args")) }
        }.getOrNull()

        /** Marks the files of this process. A test gives it another name to be the next one. */
        @Volatile internal var process = UUID.randomUUID().toString().take(8)

        /** Trigger at the same count as the core's `CollectorPolicy.readingsPerSave`. */
        internal const val LINES_PER_SYNC = 5
        private const val RETRY_MS = 30_000L
        private const val SEGMENT_MS = 60_000L

        /** The store does not wait for the disk at each write. By now the phone has written it. */
        internal const val AFTER_STORED_MS = 120_000L
        private const val LINES_PER_ASK = 500
        private const val MAX_BYTES = 200_000_000L
        private const val SUFFIX = ".jsonl"
        private val LISTS = listOf("readings", "frames")
    }
}
