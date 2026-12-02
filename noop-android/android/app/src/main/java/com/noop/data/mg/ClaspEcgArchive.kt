package com.noop.data.mg

import android.content.Context
import android.database.SQLException
import com.noop.core.CoreEcg
import com.noop.core.CoreRead
import kotlinx.coroutines.Dispatchers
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
    private val readDetail: (String) -> CoreEcg.Detail? = CoreEcg::reading,
) {
    private val mutations = Mutex()
    private val committedTombstones = MutableStateFlow<Set<String>>(emptySet())
    val deletions = committedTombstones.asStateFlow()
    val tombstonedIds = committedTombstones.onSubscription {
        // Purge clears only the pending flag. Merge durable IDs with any deletion committed during this read.
        val persisted = index.deletedIds()
        committedTombstones.update { it + persisted }
    }

    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        mutations.withLock {
            index.markDeleted(id)
            committedTombstones.update { it + id }
            val remaining = purge(id)
            for (pending in index.pendingDeletions()) {
                try { purge(pending) } catch (e: Exception) {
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
            val deleted = try { index.isDeleted(id) } catch (_: SQLException) { return@withLock null }
            if (deleted) null else readDetail(id)?.let { use(it) }
        }
    }

    suspend fun recoverDeletions() = withContext(Dispatchers.IO) {
        mutations.withLock { for (id in index.pendingDeletions()) purge(id) }
    }

    private suspend fun purge(id: String): List<CoreEcg.Reading> {
        openCore()
        val remaining = deleteReading(id) ?: throw IOException("Could not remove ECG reading")
        // Only app-generated capture UUIDs own files. Imported IDs are opaque database keys.
        if (runCatching { java.util.UUID.fromString(id).toString() == id }.getOrDefault(false)) {
            val template = "beat_" + id.replace("-","")
            for (name in listOf("$id.r17","$template.hea","$template.dat")) {
                val file = File(directory(),name)
                if (file.exists() && !file.delete()) throw IOException("Could not remove capture file")
            }
        }
        index.finishDeletion(id)
        return remaining
    }

    private fun directory() = File(context.filesDir,"clasp-ecg").apply {
        if (!isDirectory && !mkdirs()) throw IOException("Cannot open ECG archive")
    }
    fun journal(entry: JournalEntry) = ClaspEcgRawJournal(File(directory(),entry.id+".r17"))

    suspend fun prepare(entry: JournalEntry) {
        openCore()
        check(File(directory(),entry.id+".r17").createNewFile())
        index.openJournal(entry)
    }

    suspend fun commit(entry: JournalEntry): Boolean = mutations.withLock {
        if (index.isDeleted(entry.id)) { purge(entry.id); return@withLock false }
        commitReading(entry)
    }

    private suspend fun commitReading(entry: JournalEntry): Boolean {
        val frames = journal(entry).replay()
        val decoded = frames.map { frame ->
            frame.receivedMs to requireNotNull(Whoop5Ecg.r17FromFrame(frame.raw))
        }
        val window = ClaspReadingWindow.select(decoded)
        if (window == null) {
            index.journalState(entry.id,"empty")
            return false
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
