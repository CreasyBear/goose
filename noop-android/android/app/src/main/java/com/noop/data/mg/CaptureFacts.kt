package com.noop.data.mg

import android.util.Log
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * What is known of a recording and does not stand in its own bytes: whose strap it was, when it began, what became of it. It stands
 * in a small file beside the recording and nowhere else, so an index that is lost takes no recording with it. Null when there is no
 * such file, or none that can be read.
 */
internal fun readFacts(file: File): JSONObject? = try {
    if (file.isFile) JSONObject(file.readText()) else null
} catch (e: IOException) { unreadable(e) } catch (e: JSONException) { unreadable(e) }

private fun unreadable(e: Exception): JSONObject? { Log.w("CaptureFacts", "what is known of a recording cannot be read", e); return null }

internal fun writeFacts(file: File, facts: JSONObject) = atomicSidecar(file) { it.write(facts.toString().toByteArray()) }

internal fun JSONObject.textOrNull(key: String): String? = if (isNull(key)) null else getString(key)

/**
 * The ECG captures: `<id>.r17` has the frames as they came, `<id>.json` what is known of them, and `deleted.json` which strips the
 * user has deleted, with whether anything of them is still to be removed.
 */
internal class ClaspCaptureFiles(private val folder: File) {
    private val marks = File(folder, "deleted.json")
    private fun raw(id: String) = File(folder, "$id.r17")
    private fun facts(id: String) = File(folder, "$id.json")
    private fun write(e: JournalEntry, state: String) =
        writeFacts(facts(e.id), JSONObject().put("device", e.device).put("started", e.startedMs).put("state", state))

    @Synchronized fun open(e: JournalEntry) = write(e, OPEN)

    @Synchronized fun setState(id: String, state: String) {
        if (!raw(id).isFile) return
        val known = readFacts(facts(id)) ?: JSONObject().put("device", "").put("started", raw(id).lastModified())
        writeFacts(facts(id), known.put("state", state))
    }

    /** One that an earlier version kept in the index alone. What stands in a file already is newer. */
    @Synchronized fun take(e: JournalEntry, state: String) {
        if (raw(e.id).isFile && readFacts(facts(e.id))?.optString("device").isNullOrEmpty()) write(e, state)
    }

    /**
     * The captures of [device] that are not saved yet. The frames do not name their strap, so one of which nothing is known goes to
     * the strap that asks first: a strip under the wrong strap can still be read, and one that nobody asks for is lost.
     */
    @Synchronized fun unfinished(device: String): List<JournalEntry> =
        folder.listFiles().orEmpty().filter { it.extension == "r17" }.mapNotNull { raw ->
            val id = raw.nameWithoutExtension
            val known = readFacts(facts(id))
            when {
                known == null -> JournalEntry(id, device, raw.lastModified(), isFoundAgain = true)
                known.optString("state") != OPEN || known.optString("device") != device -> null
                else -> JournalEntry(id, device, known.optLong("started"))
            }
        }.sortedBy { it.startedMs }

    @Synchronized fun mark(ids: Map<String, Boolean>) {
        if (ids.isEmpty()) return
        val all = readFacts(marks) ?: JSONObject()
        for ((id, isPending) in ids) all.put(id, isPending)
        writeFacts(marks, all)
    }

    @Synchronized fun unmark(id: String) {
        val all = readFacts(marks) ?: return
        all.remove(id)
        writeFacts(marks, all)
    }

    @Synchronized fun marked(): Map<String, Boolean> =
        readFacts(marks)?.let { all -> all.keys().asSequence().associateWith { all.optBoolean(it) } }.orEmpty()

    private companion object { const val OPEN = "open" }
}
