package com.noop.core

import com.noop.protocol.StandardHrContact
import org.json.JSONArray
import org.json.JSONObject

/**
 * What one packet from the strap brought, and when it reached the phone. [worn] is false from WRIST_OFF to WRIST_ON.
 * [contact] is what the strap said about skin with it, or last before it, and null when it has said nothing. What the two
 * are worth is not judged on the phone.
 */
data class HeartArrival(val bpm: Int?, val rr: List<Int>, val atMs: Long, val worn: Boolean, val contact: StandardHrContact? = null)

/** A heart rate that knows when it came (Swift `LiveReading`). */
data class LiveReading(val bpm: Int, val atMs: Long, val worn: Boolean, val contact: StandardHrContact? = null)

/**
 * The heart rate as a page may show it now. [bpm] is null once the last reading is too old, off the wrist or without skin.
 * The [stretches] of the chart are drawn one by one: between two there were no readings. [hrvMs] is null with [hrvMissing]
 * saying why. [beats] are the R-R intervals of the last stretch in milliseconds, oldest first, and none when [bpm] is null.
 */
data class LiveHeart(
    val bpm: Int? = null,
    val stretches: List<List<Point>> = emptyList(),
    val hrvMs: Double? = null,
    val hrvMissing: String? = null,
    val beats: List<Int> = emptyList(),
) {
    data class Point(val atMs: Long, val bpm: Int)
}

/**
 * The core's one rule for what is a live value (`live.read`): how old it may be, and that there is none off the wrist or
 * without skin contact. Blocking: off the main thread only.
 */
internal object CoreLive {
    /** The heart rate of the last reading, or null when it is not live any more. */
    fun bpm(last: LiveReading?): Int? = if (last == null) null else read(listOf(last), emptyList()).bpm

    /** Whether [reading] was a heart rate when it came. How long ago that is does not count here. */
    fun wasLive(reading: LiveReading): Boolean = read(listOf(reading), emptyList(), nowMs = reading.atMs).bpm != null

    /** [beats] are R-R intervals in milliseconds with the second they came in. */
    fun read(readings: List<LiveReading>, beats: List<Pair<Long, Int>>, nowMs: Long = System.currentTimeMillis()): LiveHeart {
        if (readings.isEmpty()) return LiveHeart()
        val args = JSONObject().put("now", nowMs / 1000.0)
            .put("readings", JSONArray(readings.map {
                JSONObject().put("bpm", it.bpm).put("at", it.atMs / 1000.0).put("worn", it.worn)
                    .also { reading -> it.contact?.let { said -> reading.put("contact", said.storageValue) } }
            }))
            .put("beats", JSONArray(beats.map { (ts, ms) -> JSONObject().put("ts", ts).put("rrMs", ms) }))
        // Without an answer nothing is known to be live, so nothing is shown as live.
        return runCatching { CoreRecord.askNow("live.read", args) }.getOrNull()?.let(::parse) ?: LiveHeart()
    }

    internal fun parse(json: JSONObject): LiveHeart {
        val stretches = json.optJSONArray("stretches") ?: JSONArray()
        val hrv = json.optJSONObject("hrv")
        return LiveHeart(
            bpm = if (json.isNull("bpm")) null else json.getInt("bpm"),
            stretches = List(stretches.length()) { i ->
                val points = stretches.getJSONArray(i)
                List(points.length()) { k ->
                    points.getJSONObject(k).let { LiveHeart.Point(Math.round(it.getDouble("at") * 1000.0), it.getInt("bpm")) }
                }
            },
            hrvMs = hrv?.takeUnless { it.isNull("ms") }?.getDouble("ms"),
            hrvMissing = when {
                hrv == null || !hrv.isNull("ms") -> null
                hrv.optBoolean("noisy") -> "Too noisy to read"
                hrv.isNull("missing") -> null
                else -> hrv.getInt("missing").let { "Needs $it more ${if (it == 1) "beat" else "beats"}" }
            },
        )
    }
}
