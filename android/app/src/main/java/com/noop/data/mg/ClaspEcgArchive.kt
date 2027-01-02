package com.noop.data.mg

import com.noop.core.runCatchingCancellable
import android.content.Context
import android.database.SQLException
import com.noop.core.CoreEcg
import com.noop.core.CoreRead
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.noop.core.CoreRuntime
import com.noop.mgcore.*
import com.noop.protocol.Whoop5Ecg
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

internal class ClaspEcgArchive(private val context: Context, val index: MgWaveIndexStore,
    private val openCore: () -> Unit = {
        if (!CoreRuntime.available) throw IOException("ECG archive unavailable")
        CoreRead.open(context)
    },
    private val saveReading: (JSONObject) -> Boolean = { body ->
        CoreRuntime.call("ecg.save",body.toString())?.let { JSONObject(it).optBoolean("saved") } == true
    },
    private val deleteReading: (String) -> List<CoreEcg.Reading>? = CoreEcg::delete,
    private val finishDelete: (String) -> CoreEcg.Files? = CoreEcg::finishDelete,
    private val readDetail: (String) -> CoreEcg.Detail? = CoreEcg::reading,
    private val slot: JournalSlot = processSlot,
    private val writeRecord: (ClaspEcgRawJournal, Long, ClaspEcgRawJournal.Frame) -> Unit = ClaspEcgRawJournal::appendAt,
) {
    // A replacement BLE client shares the same single 256 KiB allowance and deletion lock.
    // After a refusal keep only the sealed queue, never the old client's coroutine.
    internal class JournalSlot {
        class Writer(val queue: ClaspJournalQueue, val job: Job?)
        val current = AtomicReference<Writer?>()
        val mutations = Mutex()

        fun discard(id: String) {
            val writer = current.getAndUpdate { it?.takeUnless { active -> active.queue.entry.id == id } }
            if (writer?.queue?.entry?.id == id) writer.queue.discardDeleted()
        }
    }
    private companion object { val processSlot = JournalSlot() }
    private val mutations = slot.mutations
    private val committedTombstones = MutableStateFlow<Set<String>>(emptySet())
    val deletions = committedTombstones.asStateFlow()
    val tombstonedIds = committedTombstones.onSubscription {
        // Purge clears only the pending flag. Merge durable IDs with any deletion committed during this read.
        val persisted = index.deletedIds()
        committedTombstones.update { it + persisted }
    }

    /** Hides a strip at once. Its files stay for as long as the core can bring it back, and go with the first [recoverDeletions] after that. */
    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        mutations.withLock {
            withContext(NonCancellable) {
                index.markDeleted(id)
                slot.discard(id)
                committedTombstones.update { it + id }
            }
            openCore()
            val remaining = deleteReading(id) ?: throw IOException("Could not remove ECG reading")
            for (pending in index.pendingDeletions()) {
                try { settle(pending) } catch (e: Exception) {
                    if (e !is IOException && e !is SQLException) throw e
                    // Its durable tombstone still hides the row until a later purge succeeds.
                }
            }
            visibleReadings(remaining)
        }
    }

    suspend fun visibleReadings(rows: List<CoreEcg.Reading>) = visibleReadings(rows, index.deletedIds())

    fun visibleReadings(rows: List<CoreEcg.Reading>, tombstones: Set<String>) =
        rows.filterNot { it.id in tombstones }

    suspend fun <T> withReading(id: String, use: suspend (CoreEcg.Detail) -> T): T? = withContext(Dispatchers.IO) {
        mutations.withLock {
            if (index.isDeleted(id)) null else readDetail(id)?.let { use(it) }
        }
    }

    /** Before the strips are listed: one whose delete was undone shows again, and one whose time is over loses its files. */
    suspend fun recoverDeletions() = withContext(Dispatchers.IO) {
        mutations.withLock { for (id in index.pendingDeletions()) settle(id) }
    }

    private suspend fun settle(id: String) {
        slot.discard(id)
        openCore()
        when (finishDelete(id) ?: throw IOException("Could not remove ECG reading")) {
            CoreEcg.Files.HELD -> return
            CoreEcg.Files.BACK -> {
                index.unmarkDeleted(id)
                committedTombstones.update { it - id }
                return
            }
            CoreEcg.Files.GONE -> Unit
        }
        // Only app-generated capture UUIDs own files. Imported IDs are opaque database keys.
        if (runCatchingCancellable { java.util.UUID.fromString(id).toString() == id }.getOrDefault(false)) {
            val template = "beat_" + id.replace("-","")
            for (name in listOf("$id.r17","$id.json","$template.hea","$template.dat")) {
                val file = File(directory(),name)
                if (file.exists() && !file.delete()) throw IOException("Could not remove capture file")
            }
        }
        index.finishDeletion(id)
    }

    private fun directory() = File(context.filesDir,"clasp-ecg").apply {
        if (!isDirectory && !mkdirs()) throw IOException("Cannot open ECG archive")
    }
    fun journal(entry: JournalEntry) = ClaspEcgRawJournal(File(directory(),entry.id+".r17"))

    suspend fun prepare(entry: JournalEntry) {
        openCore()
        mutations.withLock {
            // A new start is also an opportunity to finish the previous raw journal.
            // Publishing a strip still requires recovery by its own device.
            slot.current.get()?.takeIf { it.job == null }?.let { retryLocked(it.queue.entry) }
        }
        index.openJournal(entry)
        check(File(directory(),entry.id+".r17").createNewFile())
    }

    suspend fun write(queue: ClaspJournalQueue) {
        val entry = queue.entry
        val writer = JournalSlot.Writer(queue, currentCoroutineContext().job)
        if (!slot.current.compareAndSet(null, writer)) {
            queue.close("Finishing the previous ECG recording")
            return
        }
        try {
            queue.writeTo { offset, frame ->
                mutations.withLock {
                    if (slot.current.get() !== writer) return@withLock
                    if (index.isDeleted(entry.id)) {
                        slot.discard(entry.id)
                        return@withLock
                    }
                    writeRecord(journal(entry), offset, frame)
                }
            }
        } finally {
            slot.current.compareAndSet(writer, if (queue.hasPending) JournalSlot.Writer(queue, null) else null)
        }
    }

    suspend fun commit(entry: JournalEntry): Boolean {
        slot.current.get()?.takeIf { it.queue.entry.id == entry.id }?.job?.join()
        return mutations.withLock { commitLocked(entry) }
    }

    private suspend fun retryLocked(entry: JournalEntry) {
        val writer = slot.current.get()?.takeIf { it.queue.entry.id == entry.id } ?: return
        if (index.isDeleted(entry.id)) {
            slot.discard(entry.id)
            return
        }
        val queue = writer.queue
        if (writer.job != null || queue.entry != entry) throw IOException("ECG recording owner unavailable")
        try {
            queue.drain { offset, frame -> writeRecord(journal(entry), offset, frame) }
        } catch (e: Exception) {
            if (e !is IOException && e !is SecurityException && e !is SQLException) throw e
            throw IOException(queue.failure, e)
        }
        slot.current.compareAndSet(writer, null)
    }

    private suspend fun commitLocked(entry: JournalEntry): Boolean {
        if (index.isDeleted(entry.id)) { settle(entry.id); return false }
        retryLocked(entry)
        if (entry.isFoundAgain) {
            // The raw file stays after its strip is saved, so nothing but the core can say that this one is.
            openCore()
            if (readDetail(entry.id) != null) { index.journalState(entry.id,"saved"); return false }
        }
        return commitReading(entry)
    }

    private val compared = ConcurrentHashMap.newKeySet<String>()

    /** Compares each saved strip that the index has no comparison of, as after it was lost, so that the pool stands for all of them. */
    suspend fun compareAll() = withContext(Dispatchers.IO) {
        openCore()
        val known = index.comparedIds()
        for (strip in CoreEcg.readings().orEmpty()) if (strip.id !in known && compared.add(strip.id)) withReading(strip.id) {
            compareClaspReading(strip.id,EcgSignalAnalysis.analyze(EcgBuffer(100,EcgHonestyContract.R17_RATE,it.samples)),it.samples.size/100.0,index)
        }
    }

    private suspend fun commitReading(entry: JournalEntry): Boolean {
        val frames = journal(entry).replay()
        val decoded = frames.map { frame ->
            val packet = Whoop5Ecg.r17FromFrame(frame.raw)?.takeIf { it.packetType == 43 }
                ?: throw IOException("Unreadable ECG recording")
            frame.receivedMs to packet
        }
        val window = ClaspReadingWindow.select(decoded)
        if (window == null) {
            // A dispatched capture may have stopped between two syncs. Keep its verified
            // prefix under the original owner, distinct from a START that was never sent.
            index.journalState(entry.id,"incomplete")
            throw IOException("Recording incomplete. No finished ECG strip was saved.")
        }
        val last = window.terminal
        val samples = window.samples()
        val packets = JSONArray()
        for ((sequence, packet) in window.slots) {
            packets.put(JSONObject().put("sequence",sequence).put("strapSeconds",packet?.strapSeconds)
                .put("strapSubseconds",packet?.subseconds).put("isPlaceholder",packet == null)
                .put("samples",JSONArray(packet?.samples.orEmpty())))
        }
        val body = JSONObject().put("id",entry.id).put("deviceId",entry.device)
            .put("startTs",window.startMs/1000).put("endTs",window.endMs/1000)
            .put("strapTerminalTs",last.strapSeconds).put("resultCode",last.arrhythmiaCheckResultRaw)
            .put("averageHr",last.averageHR.takeIf { it > 0 }).put("quality",last.signalQualityRaw)
            .put("variabilityRaw",last.variabilityRaw)
            .put("unreadableMask",last.unreadable.raw).put("interruptions",window.interruptions).put("packets",packets)
        openCore()
        if (!saveReading(body))
            throw IOException("Could not save ECG reading")
        val analysis = EcgSignalAnalysis.analyze(EcgBuffer(100,EcgHonestyContract.R17_RATE,samples))
        compareClaspReading(entry.id,analysis,samples.size/100.0,index)
        val template = analysis.template
        if (template.isNotEmpty()) {
            val name = "beat_"+entry.id.replace("-","")
            val counts = EcgBuffer(100,EcgHonestyContract.R17_RATE,template.map { it.roundToInt() })
            File(directory(),"$name.dat").outputStream().use { stream ->
                for (value in counts.samples) {
                    val v = requireNotNull(value)
                    repeat(4) { stream.write(v ushr (8*it)) }
                }
                stream.fd.sync()
            }
            File(directory(),"$name.hea").writeText(EcgExportFormatter.wfdbHeader(name,counts))
        }
        index.journalState(entry.id,"saved")
        return true
    }
}
