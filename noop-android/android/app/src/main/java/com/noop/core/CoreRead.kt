package com.noop.core

import android.content.Context
import android.util.Log
import com.noop.BuildConfig
import com.noop.NoopApplication
import org.json.JSONArray
import org.json.JSONObject

/**
 * Fork (DX23876), Android plan E-2: what the screens read from the shared core's store. The core resolves each
 * value as the Apple screens do (imported values first, the core's own scores filling the gaps) and answers with a
 * small JSON document; this parses it. Every read blocks until the store answers, so call it off the main thread.
 * A read returns null or an empty list when the core is not in this build, no session runs, or nothing is stored.
 */
object CoreRead {
    @Volatile private var opened = false

    /** Whether a screen has opened the core's store in this process, so a background reader may use it. */
    val isOpen: Boolean get() = opened

    /** One day as the Today screen shows it. */
    data class WakeTarget(val sessionId: String, val endTs: Long)

    data class Day(
        val day: String,
        val charge: Double?, val effort: Double?, val rest: Double?,
        val sleepMinutes: Double?, val deepMinutes: Double?, val remMinutes: Double?, val lightMinutes: Double?,
        val efficiency: Double?, val restingHr: Int?, val hrv: Double?, val respRate: Double?, val spo2: Double?,
        val skinTempDev: Double?, val steps: Int?,
        /** Who supplied the scores' inputs, as the hero names them: names, or "#workoutFiles", "#nutrition", "#cached". */
        val heroSource: List<String> = emptyList(),
        /** Additive Core-6 contract fields populated by Wave 1A SwiftCore `read.day`. */
        val editedSleep: Boolean = false,
        val chargeConfidence: String? = null,
        val chargeBaselineNights: Int? = null,
        val feverFlagged: Boolean = false,
        val sleepSettled: Boolean = true,
        val wakeTarget: WakeTarget? = null,
    )

    /**
     * One night with its stages; times are epoch seconds. [stages] is the timeline (empty for an imported night
     * that stores totals only), [minutes] the stage totals by core name ("wake", "light", "deep", "rem"), summed
     * over the night's blocks as on iOS; null from a core that predates them.
     */
    data class Night(
        val startTs: Long, val endTs: Long, val efficiency: Double?, val restingHr: Int?, val hrv: Double?,
        val edited: Boolean, val stages: List<Stage>, val minutes: Map<String, Double>? = null,
    ) {
        data class Stage(val stage: String, val start: Long, val end: Long)
    }

    /** A sleep block off a day's main night (Swift `SleepNight.naps`); times are epoch seconds. */
    data class Nap(val startTs: Long, val endTs: Long, val asleepMinutes: Double)

    /** The mean heart rate of one five-minute stretch starting at [ts] (unix seconds). */
    data class HeartPoint(val ts: Long, val bpm: Double)

    /** One value of a metric on one day. */
    data class Point(val day: String, val value: Double, val stepSource: String? = null)

    /** The metrics a trend screen can chart; the name is the core's. */
    enum class Metric(val key: String) {
        Charge("charge"), Effort("effort"), Rest("rest"), Hrv("hrv"), RestingHr("restingHr"),
        SleepMinutes("sleepMinutes"), RespRate("respRate"), Spo2("spo2"), Steps("steps"), SkinTemp("skinTemp"), Weight("weight"),
    }

    /**
     * Opens the core's store for the screens: the same session the Bluetooth client feeds, started here under the
     * active strap's id when no strap has connected yet in this process. A demo build then fills an empty store
     * with the demo history. Blocks; call off the main thread before the first read.
     */
    @Synchronized
    fun open(context: Context) {
        // Synchronized, so a screen that reads while another is still opening waits for the session instead of
        // reading before it exists and getting nothing.
        if (opened || !CoreRuntime.available) return
        val app = context.applicationContext as NoopApplication
        // The session's strap is the Bluetooth client's to move (it follows a switch); this only starts it.
        CoreShadowHost.ensureStarted(app, app.activeDeviceId, followActive = false)
        if (BuildConfig.ENABLE_DEMO) Log.i("CoreRead", "demo days written=${CoreRuntime.seedDemo()}")
        opened = true
    }

    /**
     * Short validity TTL for time-dependent settledness fields (`sleepSettled` on today / unsettled nights)
     * so elapsed-time transitions across T+45 min never stay stale when `dataRevision` is unchanged (P2 #5).
     */
    internal const val TIME_SENSITIVE_DAY_TTL_MS: Long = 60_000L

    fun day(day: String): Day? {
        if (!CoreRuntime.available) return null
        return dayCached(day) { read { CoreRuntime.readDay(day) }?.let(::parseDay) }
    }

    internal fun dayCached(
        day: String,
        cache: CoreReadCache = CoreReadCache.shared,
        loader: () -> Day?,
    ): Day? = cache.getOrCompute(
        key = CoreReadCache.key("read.day", day),
        estimateBytes = { 512L },
        ttlMs = { resolved ->
            if (!resolved.sleepSettled || includesLogicalToday(day)) {
                TIME_SENSITIVE_DAY_TTL_MS
            } else {
                null
            }
        },
        loader = loader,
    )

    fun nights(from: Long, to: Long): List<Night> {
        if (!CoreRuntime.available) return emptyList()
        return CoreReadCache.shared.getOrCompute(
            key = CoreReadCache.key("read.nights", "$from..$to"),
            estimateBytes = { list -> 256L + list.size * 512L },
        ) { read { CoreRuntime.readNights(from, to) }?.let(::parseNights) }.orEmpty()
    }

    fun naps(from: Long, to: Long): List<Nap> {
        if (!CoreRuntime.available) return emptyList()
        return CoreReadCache.shared.getOrCompute(
            key = CoreReadCache.key("read.naps", "$from..$to"),
            estimateBytes = { list -> 128L + list.size * 64L },
        ) { read { CoreRuntime.readNaps(from, to) }?.let(::parseNaps) }.orEmpty()
    }

    fun series(metric: Metric, from: String, to: String): List<Point> {
        if (!CoreRuntime.available) return emptyList()
        return CoreReadCache.shared.getOrCompute(
            key = CoreReadCache.key("read.series", "${metric.key}:$from..$to"),
            estimateBytes = { list -> 128L + list.size * 48L },
            ttlMs = { if (metric == Metric.Effort && includesLogicalToday(to)) TIME_SENSITIVE_DAY_TTL_MS else null },
        ) { read { CoreRuntime.readSeries(metric.key, from, to) }?.let(::parseSeries) }.orEmpty()
    }

    /**
     * Today's Effort in the series is the live score, which moves with every heart-rate write while the data
     * revision does not, so a range that ends on today expires on the same 60 s rule as `day()`. The logical
     * day (rolls at 04:00) is the calendar day or the one before it, so a range ending on either counts.
     */
    internal fun includesLogicalToday(to: String): Boolean =
        to >= java.time.LocalDate.parse(CoreReadCache.dayBoundaryProvider()).minusDays(1).toString()

    fun heartRate(from: Long, to: Long): List<HeartPoint> {
        if (!CoreRuntime.available) return emptyList()
        return CoreReadCache.shared.getOrCompute(
            key = CoreReadCache.key("read.heartRate", "$from..$to"),
            estimateBytes = { list -> 128L + list.size * 32L },
        ) { read { CoreRuntime.readHeartRate(from, to) }?.let(::parseHeartRate) }.orEmpty()
    }

    private inline fun read(call: () -> String?): String? = if (CoreRuntime.available) call() else null

    // The core leaves a missing value out of the document rather than writing null; both read as null here.
    private fun JSONObject.double(key: String): Double? = if (has(key) && !isNull(key)) getDouble(key) else null
    private fun JSONObject.int(key: String): Int? = if (has(key) && !isNull(key)) getInt(key) else null

    internal fun parseDay(json: String): Day? {
        if (json == "null") return null
        val o = JSONObject(json)
        return Day(
            day = o.getString("day"),
            charge = o.double("charge"), effort = o.double("effort"), rest = o.double("rest"),
            sleepMinutes = o.double("sleepMinutes"), deepMinutes = o.double("deepMinutes"),
            remMinutes = o.double("remMinutes"), lightMinutes = o.double("lightMinutes"),
            efficiency = o.double("efficiency"), restingHr = o.int("restingHr"), hrv = o.double("hrv"),
            respRate = o.double("respRate"), spo2 = o.double("spo2"), skinTempDev = o.double("skinTempDev"),
            steps = o.int("steps"),
            heroSource = o.optJSONArray("heroSource")?.let { a -> (0 until a.length()).map(a::getString) }.orEmpty(),
            editedSleep = o.optBoolean("editedSleep", false),
            chargeConfidence = if (o.has("chargeConfidence") && !o.isNull("chargeConfidence")) {
                o.optString("chargeConfidence").takeIf { it.isNotEmpty() }
            } else null,
            chargeBaselineNights = o.int("chargeBaselineNights"),
            feverFlagged = o.optBoolean("feverFlagged", false),
            sleepSettled = o.optBoolean("sleepSettled", true),
            wakeTarget = o.optJSONObject("wakeTarget")?.let { WakeTarget(it.getString("sessionId"), it.getLong("endTs")) },
        )
    }

    internal fun parseNights(json: String): List<Night> {
        val a = JSONArray(json)
        return (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            val stages = o.getJSONArray("stages").let { s ->
                (0 until s.length()).map { j ->
                    val st = s.getJSONObject(j)
                    Night.Stage(st.getString("stage"), st.getLong("start"), st.getLong("end"))
                }
            }
            val minutes = o.optJSONObject("minutes")?.let { m ->
                listOf("wake", "light", "deep", "rem").associateWith { m.optDouble(it, 0.0) }
            }
            Night(o.getLong("startTs"), o.getLong("endTs"), o.double("efficiency"), o.int("restingHr"),
                  o.double("hrv"), o.getBoolean("edited"), stages, minutes)
        }
    }

    internal fun parseNaps(json: String): List<Nap> {
        val a = JSONArray(json)
        return (0 until a.length()).map { i ->
            a.getJSONObject(i).let { Nap(it.getLong("startTs"), it.getLong("endTs"), it.getDouble("asleepMinutes")) }
        }
    }

    internal fun parseSeries(json: String): List<Point> {
        val a = JSONArray(json)
        return (0 until a.length()).map { i -> a.getJSONObject(i).let { Point(it.getString("day"), it.getDouble("value"), it.optString("stepSource").takeIf(String::isNotEmpty)) } }
    }

    internal fun parseHeartRate(json: String): List<HeartPoint> {
        val a = JSONArray(json)
        return (0 until a.length()).map { i -> a.getJSONObject(i).let { HeartPoint(it.getLong("ts"), it.getDouble("bpm")) } }
    }
}
