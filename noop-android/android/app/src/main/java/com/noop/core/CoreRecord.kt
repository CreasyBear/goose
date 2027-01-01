package com.noop.core

import com.noop.biohack.format.GooseFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.ZoneId

/**
 * What the wearer corrects or records: nights, naps and workouts (Swift `CoreRecordOps`). The core decides whether it can
 * be stored and says why not; the pages word its reason with [sentence]. Nothing here checks a time or a value itself.
 */
internal object CoreRecord {
    /** What a start and an end belong to (Swift `TimeWindowKind`). */
    enum class Kind(val wire: String) { NIGHT("night"), NAP("nap"), WORKOUT("workout") }

    /** Nothing was written. [reason] is the core's own word for why, [answer] what it sent with it. */
    class Refused(val reason: String, val answer: JSONObject? = null) : Exception(reason)

    /** Stands in for the native library in a JVM test. */
    @Volatile internal var callSeam: ((op: String, args: String) -> String?)? = null

    /** The core's answer, or null when nothing is stored there. A refusal and a store that cannot be asked are [Refused]. */
    suspend fun ask(op: String, args: JSONObject = JSONObject()): JSONObject? = withContext(Dispatchers.IO + com.noop.domain.GooseSessionClocks.element()) { askNow(op, args) }

    /** [ask], then the pages read again. */
    suspend fun write(op: String, args: JSONObject): JSONObject? =
        ask(op, args).also { if (callSeam == null) CoreRuntime.noteDataChanged() }

    /** Blocking (JNI and SQLite): off the main thread only. */
    fun askNow(op: String, args: JSONObject): JSONObject? {
        val wire = args.toString().asciiJsonForJni()
        val seam = callSeam
        if (seam == null && StorePort.ensureOpenBlocking(OpenRequest()).isErr) throw Refused("noStore")
        val raw = (if (seam != null) seam(op, wire) else CoreRuntime.call(op, wire)) ?: throw Refused("noAnswer")
        if (raw.trim() == "null") return null
        val answer = runCatching { JSONObject(raw) }.getOrNull() ?: throw Refused("noAnswer")
        if (answer.has("error")) throw Refused(answer.optString("error"), answer)
        return answer
    }

    /**
     * Whether [start] to [end] can be stored, as the write itself will decide: null when it can, else the reason. `askOverlap`
     * is a question and not a refusal. [night] is the sleep being changed. An answer the core could not give is null too,
     * because the write asks again.
     */
    suspend fun refusal(kind: Kind, start: Long, end: Long, night: NightRef? = null): Refused? {
        val args = JSONObject().put("kind", kind.wire).put("start", start).put("end", end)
        if (night != null) args.put("nightRef", night.toJson())
        val answer = runCatchingCancellable { ask("sleep.checkWindow", args) }.getOrNull() ?: return null
        return answer.optString("answer").takeIf { it.isNotEmpty() && it != "ok" }?.let { Refused(it, answer) }
    }

    /** One plain sentence for the reason the core gave. An unknown one still says that nothing was saved. */
    fun sentence(kind: Kind, refused: Throwable, zone: ZoneId = com.noop.domain.GooseSessionClocks.current().zone): String {
        val answer = (refused as? Refused)?.answer ?: (refused as? CoreWrite.WriteException)?.answer
        if (refused is StoreFailure) return when (refused.reason) {
            CoreStoreError.UnknownCommit -> "The store did not answer, so it is not certain that this was saved. Try again."
            CoreStoreError.Unavailable -> "The store is not open yet. Nothing was saved. Try again."
            CoreStoreError.Stale -> "The record changed. Refresh and try again."
            else -> NOT_SAVED
        }
        val other = answer?.optJSONObject("overlaps")?.let {
            GooseFormatter.timeRange(it.getLong("start"), it.getLong("end"), zone)
        }
        val a = when (kind) { Kind.NIGHT -> "A night"; Kind.NAP -> "A nap"; Kind.WORKOUT -> "An activity" }
        return when (val reason = (refused as? Refused)?.reason ?: answer?.optString("error")) {
            "endNotAfterStart" -> if (kind == Kind.NIGHT) "Wake time has to be after bedtime." else "The end has to be after the start."
            "endsInFuture" -> "$a can't end in the future."
            "tooLong" -> answer?.takeIf { it.has("maxSeconds") }
                ?.let { "$a can be at most ${it.getLong("maxSeconds") / 3600L} hours long." } ?: NOT_SAVED
            "overlapsSleep" -> "Another sleep is already recorded in those hours${other?.let { ": $it" }.orEmpty()}."
            "askOverlap" -> "This overlaps another activity${other?.let { ", $it" }.orEmpty()}. Tap save again to keep both."
            "sleepChanged" -> "This sleep has changed since the page opened. Close it and open it again."
            "outsideFragments" ->
                "This night is stored in parts, and those times would leave one part out. Keep the window across all parts."
            "originalUnreadable" -> "The night as it was first recorded can't be read, so it was not changed."
            "nothingToUndo" -> "There is no earlier version of this sleep to go back to."
            "askShort" -> "Under a minute was recorded. Tap End and save again to keep it, or discard it."
            "anotherRunning" -> "Another workout is still running. End or discard it first."
            "sameStart" -> "An activity of this type already starts at that time. Change one of the two start times."
            "alreadyEnded" -> "This workout was already ended."
            "unreadable" -> "The recorded workout can't be read. It has to be discarded before another can start."
            "outOfRange" -> {
                val low = number(answer, "low")
                val high = number(answer, "high")
                if (low == null || high == null) NOT_SAVED else "${field(answer?.optString("field"))} has to be $low to $high."
            }
            "workoutGone" -> "This activity is no longer stored."
            "noAnswer" -> "The store did not answer, so it is not certain that this was saved. Try again."
            else -> if (reason == "noStore") "The store is not open yet. Nothing was saved. Try again." else NOT_SAVED
        }
    }

    const val NOT_SAVED = "Nothing was saved. Try again."

    private fun field(name: String?) = when (name) {
        "rating" -> "Effort"
        "strain" -> "Strain"
        "avgHr" -> "Average heart rate"
        "energyKcal" -> "Energy"
        "distanceM" -> "Distance in metres"
        else -> "A value"
    }

    private fun number(answer: JSONObject?, key: String): String? =
        answer?.takeIf { it.has(key) && !it.isNull(key) }?.let { Math.round(it.getDouble(key)).toString() }
}
