package com.noop.core

import android.content.Context
import com.noop.data.DailyMetric
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/**
 * Fork (DX23876), Android parity plan 1.3: the daily rows as the iPhone's `Repository.days` holds them, read from the
 * shared core (`read.dailyRows`), so the classic screens can stop reading Room's own merge. Off by default
 * ([coreReads]) until a real-data comparison ([compare]) shows the two agree. Blocking; call off the main thread.
 */
object CoreDailyRows {
    const val CORE_READS_KEY = "core.dailyRows.reads"

    /** Always: the store is the core's (CORE-ONLY-PLAN), so its reads are the only ones. */
    @Suppress("UNUSED_PARAMETER")
    fun coreReads(context: Context): Boolean = true

    /**
     * Whether this install holds ANY day at all, as the core answers it (`CoreRead.hasAnyDay`, defined as
     * its own [rows] being non-empty). Today's first-run card asks this and nothing else: it used to ask
     * whether a Rest or Charge score existed, which a day of heart rate without a scored night does not
     * have, so it went on offering to pair a strap that was already streaming. iOS asks the same question
     * of the same merge (`repo.days.isEmpty`). Null without a core, which the caller reads as "say nothing".
     */
    fun hasAnyDayResult(cache: CoreReadCache = CoreReadCache.shared): ReadResult<Boolean> {
        if (!CoreRuntime.available) {
            return CoreJniReply.fail(CoreStoreError.Unavailable, op = "read.hasAnyDay", wireCode = "unavailable")
        }
        return CoreJniReply.cachedRead(
            key = CoreReadCache.key("read.hasAnyDay", "any"),
            cache = cache,
            estimateBytes = { 64L },
        ) {
            CoreJniReply.decodeObject(
                op = "read.hasAnyDay",
                call = { CoreRuntime.call("read.hasAnyDay", "{}") },
            ) { obj ->
                if (!obj.has("any") || obj.isNull("any")) {
                    CoreJniReply.fail(CoreStoreError.Decode, op = "read.hasAnyDay", wireCode = "missingField", cause = "Missing boolean 'any'")
                } else {
                    ReadResult.Ready(obj.getBoolean("any"))
                }
            }
        }
    }

    fun hasAnyDay(): Boolean? = hasAnyDayResult().valueOrNull()

    fun rowsResult(
        from: String,
        to: String,
        deviceId: String,
        cache: CoreReadCache = CoreReadCache.shared,
    ): ReadResult<List<DailyMetric>> {
        if (!CoreRuntime.available) {
            return CoreJniReply.fail(CoreStoreError.Unavailable, op = "read.dailyRows", wireCode = "unavailable")
        }
        return CoreJniReply.cachedRead(
            key = CoreReadCache.key("read.dailyRows", "$deviceId:$from..$to"),
            cache = cache,
            estimateBytes = { list -> 256L + list.size * 256L },
        ) {
            val payload = JSONObject().put("from", from).put("to", to).toString()
            CoreJniReply.decodeArray(
                op = "read.dailyRows",
                call = { CoreRuntime.call("read.dailyRows", payload) },
            ) { arr ->
                ReadResult.Ready(parseArray(arr, deviceId))
            }
        }
    }

    /** The core's merged rows between [from] and [to] (day keys), oldest first, tagged with [deviceId]; null without a core. */
    fun rows(from: String, to: String, deviceId: String): List<DailyMetric>? =
        rowsResult(from, to, deviceId).valueOrNull()

    internal fun rowsCached(
        from: String,
        to: String,
        deviceId: String,
        cache: CoreReadCache = CoreReadCache.shared,
        loader: () -> List<DailyMetric>?,
    ): List<DailyMetric>? = cache.getOrCompute(
        key = CoreReadCache.key("read.dailyRows", "$deviceId:$from..$to"),
        estimateBytes = { list -> 256L + list.size * 256L },
        loader = loader,
    )

    /**
     * Normalizes SpO2 readings once into `[50.0, 100.0]` percentage scale:
     * - Fractional ratios (`(0.0, 1.0]`, e.g. `0.97` from Apple Health / HealthKit) -> `97.0`.
     * - Already-percent values (`[50.0, 100.0]`, e.g. `97.0`) -> `97.0` (idempotent).
     * - Non-finite or out-of-range values -> `null`.
     */
    internal fun normalizeSpo2Pct(raw: Double?): Double? {
        if (raw == null || !raw.isFinite() || raw <= 0.0) return null
        val pct = if (raw <= 1.0) raw * 100.0 else raw
        return pct.takeIf { it in 50.0..100.0 }
    }

    internal fun parse(json: String, deviceId: String): List<DailyMetric>? {
        val a = runCatching { JSONArray(json) }.getOrNull() ?: return null
        return runCatching { parseArray(a, deviceId) }.getOrNull()
    }

    private fun parseArray(a: JSONArray, deviceId: String): List<DailyMetric> =
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            fun d(k: String) = if (o.has(k) && !o.isNull(k)) o.getDouble(k) else null
            fun n(k: String) = if (o.has(k) && !o.isNull(k)) o.getInt(k) else null
            DailyMetric(
                deviceId = deviceId, day = o.getString("day"), totalSleepMin = d("totalSleepMin"), efficiency = d("efficiency"),
                deepMin = d("deepMin"), remMin = d("remMin"), lightMin = d("lightMin"), disturbances = n("disturbances"),
                restingHr = n("restingHr"), avgHrv = d("avgHrv"), recovery = d("recovery"), strain = d("strain"),
                exerciseCount = n("exerciseCount"), spo2Pct = normalizeSpo2Pct(d("spo2Pct")), skinTempDevC = d("skinTempDevC"),
                respRateBpm = d("respRateBpm"), steps = n("steps"), activeKcalEst = d("activeKcalEst"),
                spo2Red = n("spo2Red"), spo2Ir = n("spo2Ir"),
                avgSdnn = d("avgSdnn"), skinTempC = d("skinTempC"),
                sleepHrOnly = if (o.has("sleepHrOnly") && !o.isNull("sleepHrOnly")) o.getBoolean("sleepHrOnly") else null,
            )
        }

    /** One field of one day where the two reads disagree. */
    data class Deviation(val day: String, val field: String, val room: String, val core: String)

    /** Every (day, field) where Room's merge and the core's differ beyond rounding; a day only one side has counts once. */
    fun compare(room: List<DailyMetric>, core: List<DailyMetric>): List<Deviation> {
        val r = room.associateBy { it.day }; val c = core.associateBy { it.day }
        val out = mutableListOf<Deviation>()
        for (day in (r.keys + c.keys).toSortedSet()) {
            val a = r[day]; val b = c[day]
            if (a == null || b == null) { out += Deviation(day, "row", if (a == null) "–" else "present", if (b == null) "–" else "present"); continue }
            fun cmp(name: String, x: Any?, y: Any?) {
                val same = when {
                    x == null || y == null -> x == y
                    x is Number && y is Number -> abs(x.toDouble() - y.toDouble()) <= 1e-6 * maxOf(1.0, abs(x.toDouble()))
                    else -> x == y
                }
                if (!same) out += Deviation(day, name, x.toString(), y.toString())
            }
            cmp("totalSleepMin", a.totalSleepMin, b.totalSleepMin); cmp("efficiency", a.efficiency, b.efficiency)
            cmp("deepMin", a.deepMin, b.deepMin); cmp("remMin", a.remMin, b.remMin); cmp("lightMin", a.lightMin, b.lightMin)
            cmp("disturbances", a.disturbances, b.disturbances); cmp("restingHr", a.restingHr, b.restingHr)
            cmp("avgHrv", a.avgHrv, b.avgHrv); cmp("recovery", a.recovery, b.recovery); cmp("strain", a.strain, b.strain)
            cmp("exerciseCount", a.exerciseCount, b.exerciseCount); cmp("spo2Pct", a.spo2Pct, b.spo2Pct)
            cmp("skinTempDevC", a.skinTempDevC, b.skinTempDevC); cmp("respRateBpm", a.respRateBpm, b.respRateBpm)
            cmp("steps", a.steps, b.steps); cmp("avgSdnn", a.avgSdnn, b.avgSdnn); cmp("skinTempC", a.skinTempC, b.skinTempC)
        }
        return out
    }
}
