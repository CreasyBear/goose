package com.noop.ble

import com.noop.ingest.CaptureImporter
import com.noop.protocol.DataRangeReply
import com.noop.protocol.DeviceConfigReadProbe
import com.noop.protocol.DeviceFamily
import com.noop.protocol.Framing
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.time.Instant
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * The strap log on disk: every line of every app run, kept across restarts within a fixed size.
 *
 * WHY THIS EXISTS. [com.noop.ble.WhoopBleClient]'s log buffer lives in memory and dies with the process. It used to
 * be mirrored to SharedPreferences — the newest 2,000 lines, rewritten every 32 lines — and each launch rolled that
 * mirror into a ring of the last three runs, 1,000 lines each (#1263). A restart's cause survived only when
 * restarts were rare and the cause was recent. Three things were lost every time: the lines logged since the last
 * mirror (up to 31 — the seconds before the process is killed, the ones that explain it); everything but a run's
 * last 1,000 lines; and every run before the last three. On 21 Sep 2026 iOS killed NOOP for background CPU four
 * times in 28 minutes of one session, and the log saved afterwards began half an hour after the moment it was
 * saved for; Android keeps the same ring, so it loses the same way.
 *
 * Now each line is appended to its run's file as it is logged — one small write, which the kernel keeps even when
 * the process is killed a moment later. A run is split into segments of [SEGMENT_BYTES]; once all the segments
 * pass [BUDGET_BYTES], the oldest are deleted. So the log holds the newest ~2 MB — about 20,000 lines, some three
 * hours with a strap streaming heart rate — however often the app restarts, and a whole run rather than the last
 * 5,000 lines the buffer keeps. Exports render it exactly as the ring did: earlier runs oldest first, each under
 * its "previous app session" header, then the current run after [CURRENT_RUN_MARKER], so every tool that reads a
 * strap log reads it unchanged.
 *
 * Before the first unlock after a boot a phone can refuse the files — just when a restart after a reboot is logged —
 * so lines that cannot be written wait in memory, the newest within the budget, and go to disk the moment a file
 * opens.
 *
 * An export reads no file while a run is written: the open segment's lines are kept in memory and everything
 * before them is rendered once, again only when pruning deletes a file — the Test Centre readouts ask for the
 * lines on every new one (#1468).
 *
 * Twin of the Swift `StrapLogArchive` (Strand/BLE/StrapLogArchive.swift): same file names, sizes and rendering.
 * Thread-safe: the client logs from the GATT binder thread and the main looper.
 */
class StrapLogArchive(
    private val directory: File,
    private val budgetBytes: Long = BUDGET_BYTES,
    private val segmentBytes: Long = SEGMENT_BYTES,
    nowMs: Long = System.currentTimeMillis(),
    internal val asyncFlush: Boolean = false,
    private val flushIntervalMs: Long = DEFAULT_FLUSH_INTERVAL_MS,
    private val flushThresholdBytes: Int = DEFAULT_FLUSH_THRESHOLD_BYTES,
    private val ioExecutor: ScheduledExecutorService = sharedIoExecutor,
) {
    /** When this run began, unix milliseconds: the name its files sort by, and when the run before it ended. */
    val runStart: Long = nowMs

    /** Pre-encoded line queued for disk so UTF-8 conversion runs once per line, never twice. */
    private class PendingLine(val text: String, val bytes: ByteArray)

    /** Test seam for injecting stalled/failing streams without altering production file I/O. */
    @Volatile
    internal var streamFactory: (File) -> OutputStream = { file -> FileOutputStream(file, true) }

    /**
     * Lock hierarchy (M1): `ioLock` -> `queueLock` (NEVER acquire `ioLock` while holding `queueLock`).
     *
     * - [queueLock] protects ONLY the in-memory pending queue and async flush schedule with O(1)
     *   operations and is NEVER held across any disk syscall, so [append] on `goose-ble-gatt` never
     *   blocks waiting on flash I/O or segment pruning.
     * - [ioLock] serializes all disk I/O (file open/write/flush/close/prune) and export rendering.
     */
    private val queueLock = Any()
    private val ioLock = Any()

    // Protected by ioLock:
    private var out: BufferedOutputStream? = null
    private var segment = 0
    /** Bytes confirmed flushed to the open segment on disk. */
    private var segmentSize = 0L
    /** The open segment's lines, all confirmed flushed to disk, so an export reads nothing being written. */
    private val openLines = ArrayList<String>()
    /** Lines until the next attempt to open a file while none is open: every 64 lines, not on every line. */
    private var openAttemptIn = 0
    /** Everything before the open segment: the earlier runs as rendered lines (ending in the marker), and this
     *  run's closed segments. Null until an export needs it, and again when pruning deletes a file. */
    private var previousLines: List<String>? = null
    private val closedLines = ArrayList<String>()

    // Protected by queueLock:
    /** Lines not yet confirmed flushed to disk, all newer than [openLines]: either queued for the next
     *  async batch or waiting because storage refused them / a flush failed. */
    private val unwritten = ArrayDeque<PendingLine>()
    private var unwrittenBytes = 0L
    /** True if [unwritten] evicted oldest entries to stay within [budgetBytes] before reaching disk. */
    private var unwrittenClippedHead = false
    private var delayedFlushFuture: ScheduledFuture<*>? = null
    private var immediateFlushQueued = false

    /** Log one line: in [asyncFlush] mode enqueues onto the bounded in-memory buffer under [queueLock]
     *  and schedules a batched flush on [ioExecutor] (zero disk syscalls and never acquires [ioLock]
     *  on the caller's thread); in synchronous mode writes through the buffered stream immediately.
     *  Either way it is in this run's export. */
    fun append(line: String) {
        val encoded = (line + "\n").toByteArray(Charsets.UTF_8)
        val entry = PendingLine(line, encoded)
        if (!asyncFlush) {
            synchronized(ioLock) {
                synchronized(queueLock) {
                    unwritten.addLast(entry)
                    unwrittenBytes += encoded.size
                }
                drainAndWriteIoLocked(forceOpen = false, flushStream = true, clearScheduleFlags = false)
            }
            return
        }
        synchronized(queueLock) {
            unwritten.addLast(entry)
            unwrittenBytes += encoded.size
            enforceQueueBudgetLocked()
            scheduleAsyncFlushLocked()
        }
    }

    /** Synchronously drain every queued line and flush the underlying buffered stream to disk.
     *  Called on crash, disconnect, shutdown, and diagnostics export so final lines survive kills. */
    fun flushNow() = synchronized(ioLock) {
        synchronized(queueLock) {
            delayedFlushFuture?.cancel(false)
            delayedFlushFuture = null
            immediateFlushQueued = false
        }
        drainAndWriteIoLocked(forceOpen = true, flushStream = true, clearScheduleFlags = false)
    }

    private fun scheduleAsyncFlushLocked() {
        if (unwritten.isEmpty()) return
        if (unwrittenBytes >= flushThresholdBytes) {
            delayedFlushFuture?.cancel(false)
            delayedFlushFuture = null
            if (!immediateFlushQueued) {
                immediateFlushQueued = true
                if (runCatching { ioExecutor.execute(::drainFromExecutor) }.isFailure) {
                    immediateFlushQueued = false
                }
            }
        } else if (delayedFlushFuture == null && !immediateFlushQueued) {
            delayedFlushFuture = runCatching {
                ioExecutor.schedule(::drainFromExecutor, flushIntervalMs, TimeUnit.MILLISECONDS)
            }.getOrNull()
        }
    }

    private fun drainFromExecutor() = synchronized(ioLock) {
        val ioSucceeded = drainAndWriteIoLocked(
            forceOpen = false,
            flushStream = true,
            clearScheduleFlags = true,
        )
        // If new lines arrived under queueLock while disk I/O was running and I/O succeeded,
        // ensure another flush is scheduled so they cannot sit stranded.
        if (ioSucceeded && asyncFlush) {
            synchronized(queueLock) {
                if (unwritten.isNotEmpty()) scheduleAsyncFlushLocked()
            }
        }
    }

    /** Caller holds [queueLock]. Drops oldest queued entries beyond [budgetBytes]. */
    private fun enforceQueueBudgetLocked(): Boolean {
        if (unwrittenBytes <= budgetBytes) return false
        var clipped = false
        while (unwrittenBytes > budgetBytes && unwritten.isNotEmpty()) {
            unwrittenBytes -= unwritten.removeFirst().bytes.size
            clipped = true
        }
        if (clipped) unwrittenClippedHead = true
        return clipped
    }

    /**
     * Caller holds [ioLock] (never [queueLock]). Re-prepends any unflushed [staged] lines and
     * unattempted tail of [batch] back to the front of [unwritten] in chronological order so a
     * failed write/flush never drops lines from disk-retry eligibility (L1).
     */
    private fun reprependFailedBatchIoLocked(
        staged: List<PendingLine>,
        batch: List<PendingLine>,
        nextIndex: Int,
    ) {
        var clipped = false
        synchronized(queueLock) {
            for (i in batch.lastIndex downTo nextIndex) {
                val entry = batch[i]
                unwritten.addFirst(entry)
                unwrittenBytes += entry.bytes.size
            }
            for (i in staged.lastIndex downTo 0) {
                val entry = staged[i]
                unwritten.addFirst(entry)
                unwrittenBytes += entry.bytes.size
            }
            clipped = enforceQueueBudgetLocked() || unwrittenClippedHead
            if (clipped && segment == 0 && openLines.isEmpty()) {
                unwrittenClippedHead = false
            }
        }
        // Nothing of this run on disk yet: its first file then starts at segment 1, which reads as a clipped head.
        if (clipped && segment == 0 && openLines.isEmpty()) segment = 1
    }

    /**
     * Drain pending lines under [queueLock] (O(1) snapshot) and write+flush them to disk under
     * [ioLock] without holding [queueLock] across any syscall (M1). Staged lines are committed to
     * [openLines] ONLY after [BufferedOutputStream.flush] succeeds (L1).
     *
     * @return true if disk I/O succeeded (or queue was empty), false if storage refused open/write/flush.
     */
    private fun drainAndWriteIoLocked(
        forceOpen: Boolean,
        flushStream: Boolean,
        clearScheduleFlags: Boolean,
    ): Boolean {
        val batch: ArrayList<PendingLine>
        val hadClippedHead: Boolean
        synchronized(queueLock) {
            if (clearScheduleFlags) {
                delayedFlushFuture = null
                immediateFlushQueued = false
            }
            hadClippedHead = unwrittenClippedHead
            if (unwritten.isEmpty()) {
                batch = ArrayList(0)
            } else {
                batch = ArrayList(unwritten.size)
                while (unwritten.isNotEmpty()) batch.add(unwritten.removeFirst())
                unwrittenBytes = 0L
                unwrittenClippedHead = false
            }
        }
        if (hadClippedHead && segment == 0 && openLines.isEmpty()) segment = 1

        if (batch.isEmpty()) {
            if (flushStream && out != null) {
                if (runCatching { out!!.flush() }.isFailure) {
                    runCatching { out?.close() }
                    out = null
                    openAttemptIn = 63
                    return false
                }
            }
            return true
        }

        if (out == null) {
            if (!forceOpen && openAttemptIn > 0) {
                openAttemptIn -= 1
                reprependFailedBatchIoLocked(emptyList(), batch, 0)
                return false
            }
            if (forceOpen) openAttemptIn = 0
            openSegment()
            if (out == null) {
                openAttemptIn = 63
                reprependFailedBatchIoLocked(emptyList(), batch, 0)
                return false
            }
        }

        val staged = ArrayList<PendingLine>(batch.size)
        var stagedBytes = 0L

        fun commitStaged(): Boolean {
            if (staged.isEmpty()) return true
            val stream = out ?: return false
            if (runCatching { stream.flush() }.isFailure) {
                runCatching { stream.close() }
                out = null
                openAttemptIn = 63
                return false
            }
            segmentSize += stagedBytes
            for (item in staged) openLines.add(item.text)
            staged.clear()
            stagedBytes = 0L
            return true
        }

        var index = 0
        while (index < batch.size) {
            val entry = batch[index]
            val bytes = entry.bytes
            // Commit staged lines before BufferedOutputStream would auto-flush mid-batch so a
            // subsequent flush failure never retries bytes already flushed to disk.
            if (staged.isNotEmpty() && stagedBytes + bytes.size > BUFFER_BYTES) {
                if (!commitStaged()) {
                    reprependFailedBatchIoLocked(staged, batch, index)
                    return false
                }
            }
            if ((openLines.isNotEmpty() || staged.isNotEmpty()) && segmentSize + stagedBytes + bytes.size > segmentBytes) {
                if (!commitStaged()) {
                    reprependFailedBatchIoLocked(staged, batch, index)
                    return false
                }
                closeSegment()
                openSegment()
                if (out == null) {
                    openAttemptIn = 63
                    reprependFailedBatchIoLocked(staged, batch, index)
                    return false
                }
            }
            if (runCatching { out!!.write(bytes) }.isFailure) {
                runCatching { out?.close() }
                out = null
                openAttemptIn = 63
                reprependFailedBatchIoLocked(staged, batch, index)
                return false
            }
            staged.add(entry)
            stagedBytes += bytes.size
            index += 1
        }

        if (flushStream && staged.isNotEmpty()) {
            if (!commitStaged()) {
                reprependFailedBatchIoLocked(staged, batch, index)
                return false
            }
        }
        return true
    }

    /** The whole log as an export shows it: earlier runs, the marker, then this run. */
    fun exportText(): String = exportLines().joinToString("\n").let { text ->
        // The ring's text form ended its previous-sessions block in a newline after the marker even when this
        // run was empty, which the line form cannot carry.
        if (text.endsWith(CURRENT_RUN_MARKER)) text + "\n" else text
    }

    /** The same log as lines, for readouts that filter it without building one string. */
    fun exportLines(): List<String> = synchronized(ioLock) {
        ensureRendered()
        val previous = previousLines.orEmpty()
        val pendingSnapshot = synchronized(queueLock) {
            ArrayList<String>(unwritten.size).apply {
                for (pending in unwritten) add(pending.text)
            }
        }
        ArrayList<String>(previous.size + closedLines.size + openLines.size + pendingSnapshot.size).apply {
            addAll(previous)
            addAll(closedLines)
            addAll(openLines)
            addAll(pendingSnapshot)
        }
    }

    /** Keep the ring's lines when the log first moves to disk: written once, before every run, as they were. */
    fun importLegacy(lines: List<String>) {
        if (lines.isEmpty()) return
        synchronized(ioLock) {
            val file = File(directory, LEGACY_FILE_NAME)
            if (file.exists()) return
            runCatching { file.writeText(lines.joinToString("\n") + "\n") }
            previousLines = null
        }
    }

    // ── Files ───────────────────────────────────────────────────────────────────────────────────────────

    /** One file: a segment of a run, or the carried-over ring ([run] null). */
    private data class LogFile(val file: File, val run: Long?, val index: Int)

    /** Every file, oldest first: the carried-over ring, then each run's segments in order. */
    private fun files(): List<LogFile> =
        (directory.listFiles() ?: emptyArray()).mapNotNull { f ->
            if (f.name == LEGACY_FILE_NAME) return@mapNotNull LogFile(f, null, 0)
            val parts = f.name.removeSuffix(".log").split("-")
            val run = parts.getOrNull(0)?.toLongOrNull()
            val index = parts.getOrNull(1)?.toIntOrNull()
            if (!f.name.endsWith(".log") || parts.size != 2 || run == null || index == null) null
            else LogFile(f, run, index)
        }.sortedWith(compareBy({ it.run ?: -1L }, { it.index }))

    private fun openSegment() {
        runCatching {
            directory.mkdirs()
            val file = File(directory, fileName(runStart, segment))
            out = BufferedOutputStream(streamFactory(file), BUFFER_BYTES)
        }
        prune()
    }

    private fun closeSegment() {
        runCatching { out?.flush() }
        runCatching { out?.close() }
        out = null
        if (previousLines != null) closedLines.addAll(openLines)
        segment += 1
        segmentSize = 0
        openLines.clear()
    }

    /** Delete the oldest files until everything fits the budget — never the segment being written. */
    private fun prune() {
        val open = fileName(runStart, segment)
        val all = files().toMutableList()
        var total = all.sumOf { it.file.length() }
        while (total > budgetBytes) {
            val oldest = all.firstOrNull { it.file.name != open } ?: break
            total -= oldest.file.length()
            oldest.file.delete()
            all.remove(oldest)
            previousLines = null
        }
    }

    // ── Rendering ───────────────────────────────────────────────────────────────────────────────────────

    private fun ensureRendered() {
        if (previousLines != null) return
        val open = fileName(runStart, segment)
        val legacy = ArrayList<String>()
        val runs = ArrayList<Run>()
        closedLines.clear()
        for (f in files()) {
            if (f.file.name == open) continue
            val lines = linesOf(f.file)
            when {
                f.run == null -> legacy.addAll(lines)
                f.run == runStart -> closedLines.addAll(lines)
                runs.lastOrNull()?.start == f.run -> runs.last().lines.addAll(lines)
                else -> runs.add(Run(f.run, ArrayList(lines), f.index > 0))
            }
        }
        previousLines = render(legacy, runs, runStart)
    }

    /** One earlier run: when it began, its lines, and whether its first segments were pruned. */
    data class Run(val start: Long, val lines: MutableList<String>, val clipped: Boolean)

    companion object {
        /** How much of the log is kept, all runs together. */
        const val BUDGET_BYTES: Long = 2L * 1024 * 1024
        /** The size at which a run's file is closed and the next begun — what the oldest runs are deleted by. */
        const val SEGMENT_BYTES: Long = 256L * 1024
        /** Async batch flush cadence (2.5s) and size trigger (8 KB) for T2-1. */
        const val DEFAULT_FLUSH_INTERVAL_MS: Long = 2_500L
        const val DEFAULT_FLUSH_THRESHOLD_BYTES: Int = 8 * 1024
        private const val BUFFER_BYTES: Int = 8 * 1024
        /** Dedicated single-threaded daemon IO executor shared by async archives off `goose-ble-gatt`. */
        private val sharedIoExecutor: ScheduledExecutorService by lazy {
            ScheduledThreadPoolExecutor(1) { r ->
                Thread(r, "goose-strap-log-io").apply { isDaemon = true }
            }.apply { removeOnCancelPolicy = true }
        }
        /** Separates the earlier runs from the current one in an export, as the ring's exports did. */
        const val CURRENT_RUN_MARKER = "===== current app session ====="
        /** Lines carried over from the SharedPreferences ring the first time this runs: rendered first. */
        const val LEGACY_FILE_NAME = "legacy.log"

        fun fileName(run: Long, segment: Int): String = String.format(java.util.Locale.US, "%013d-%04d.log", run, segment)

        /** The ring's lines as its export printed them: each stored run already carries its own header; a tail
         *  the ring had not rolled yet gets the header its roll would have written, now. */
        fun legacyRingLines(generations: List<List<String>>, tail: List<String>, nowMs: Long): List<String> {
            val lines = generations.flatten().toMutableList()
            if (tail.isNotEmpty()) {
                lines.add(header(tail.size, clipped = false, rolledAt = nowMs))
                lines.addAll(tail)
            }
            return lines
        }

        /** One earlier run's header. Byte-identical to the ring's, which the log tools parse; the time is UTC,
         *  to the second. */
        fun header(lines: Int, clipped: Boolean, rolledAt: Long): String {
            val rolled = Instant.ofEpochSecond(rolledAt / 1000).toString()
            val count = "$lines line(s)" + if (clipped) ", head clipped" else ""
            return "===== previous app session, $count, rolled at $rolled (this launch) ====="
        }

        /** The earlier runs as an export prints them, ending in the current-run marker; empty when there are
         *  none. A run's "rolled at" is when the run after it began — the moment the ring used to roll it. */
        fun render(legacy: List<String>, runs: List<Run>, currentStart: Long): List<String> {
            if (legacy.isEmpty() && runs.isEmpty()) return emptyList()
            val out = ArrayList<String>(shareableHistory(legacy))
            runs.forEachIndexed { i, run ->
                val next = runs.getOrNull(i + 1)?.start ?: currentStart
                val lines = shareableHistory(run.lines, run.clipped)
                out.add(header(lines.size, run.clipped, next))
                out.addAll(lines)
            }
            out.add(CURRENT_RUN_MARKER)
            return out
        }

        private val logStamp = Regex("""^\d{2}:\d{2}:\d{2}\s""")
        private val recordField = Regex("""\brecord[ \t]*=[ \t]*\[""")
        private val standaloneProbe = Regex("""^#103[ \t]+DEVICE-CONFIG READ PROBE""")
        // The PII redactor can replace byte pairs with bullets, invalidating the archived frame.
        private val archivedHex = Regex("[0-9a-fA-F•]+")
        private val dumpWhitespace = Regex("""\s+""")
        private const val RAW_FRAME = "raw frame (#900 — [seq][result] provenance):"

        /** Earlier versions wrote a complete #103 exchange as one timestamped multiline entry. The
         * imported ring may start mid-entry, so also withhold detached config record lines. */
        private fun shareableHistory(lines: List<String>, clipped: Boolean = false): List<String> = buildList {
            var atClippedHead = clipped
            var inProbe = false
            var pendingFrameHeader: String? = null
            for (line in lines) {
                if (logStamp.containsMatchIn(line) || line.startsWith("===== ")) {
                    atClippedHead = false
                    inProbe = false
                    pendingFrameHeader = null
                }
                if (line.trimEnd().endsWith("Device-config read probe (#103):") || standaloneProbe.containsMatchIn(line.trimStart())) {
                    inProbe = true
                }
                if (inProbe) continue
                if (("GET_FF_VALUE(128)" in line || "GET_DEVICE_CONFIG_VALUE(121)" in line) && recordField.containsMatchIn(line)) continue
                if (RAW_FRAME in line) {
                    val payload = line.substringAfter(RAW_FRAME).trim()
                    if (payload.isEmpty()) {
                        pendingFrameHeader = line
                        continue
                    }
                    pendingFrameHeader = null
                    if (!shareableLegacyFrame(payload)) continue
                } else if (pendingFrameHeader != null) {
                    if (line.isBlank()) continue
                    val header = pendingFrameHeader
                    pendingFrameHeader = null
                    if (!shareableLegacyFrame(line.trim())) continue
                    add(header)
                } else if (atClippedHead) {
                    val payload = line.filterNot(Char::isWhitespace)
                    if (looksLikeDetachedDump(line, payload) && !shareableLegacyFrame(payload)) continue
                }
                add(line)
            }
        }

        /** Recognize damaged dumps before verification. In prose, a word such as "cleared" also
         * contains many hex letters, so keep the original token boundaries for this decision. */
        private fun looksLikeDetachedDump(line: String, payload: String): Boolean {
            if (archivedHex.matches(payload)) return true
            val tokens = line.trim().split(dumpWhitespace)
            if ((tokens.size >= 4 || tokens.first().equals("AA", ignoreCase = true)) &&
                tokens.all { it.length in 1..2 && it.all { ch -> ch.isLetterOrDigit() || ch == '•' } }
            ) return true

            // A packed or grouped run of at least four bytes can still look like a frame after a
            // digit is lost. Count hex digits in long runs, intact hex groups and damaged numeric groups.
            val hexDigits = tokens.sumOf { token ->
                val digits = token.count { it.digitToIntOrNull(16) != null || it == '•' }
                if (token.length >= 8 || digits == token.length || token.any(Char::isDigit)) digits else 0
            }
            return payload.length >= 8 && hexDigits > payload.length / 2
        }

        /** An archived #900 dump carries no opcode label. Keep it only when its verified envelope
         * identifies another command. Prior redaction or clipping can make the bytes undecodable. */
        private fun shareableLegacyFrame(hex: String): Boolean {
            val frame = CaptureImporter.hexToBytes(hex) ?: return false
            val family = DeviceFamily.entries.firstOrNull { Framing.frameCrcOk(frame, it) } ?: return false
            val offset = DataRangeReply.commandOffset(family)
            if (offset >= frame.size - 4 || !DataRangeReply.isCommandResponsePacketType(frame[offset - 2].toInt() and 0xff, family)) return false
            return !DeviceConfigReadProbe.isReadOnlyOpcode(frame[offset].toInt() and 0xff)
        }

        private fun linesOf(file: File): List<String> {
            val text = runCatching { file.readText() }.getOrDefault("")
            if (text.isEmpty()) return emptyList()
            val lines = text.split("\n")
            return if (lines.last().isEmpty()) lines.dropLast(1) else lines
        }
    }
}
