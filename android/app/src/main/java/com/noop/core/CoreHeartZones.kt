package com.noop.core

import org.json.JSONObject

/**
 * The five heart-rate zones of a day (`read.heartRateZones`), between the resting and the maximum heart rate its strain
 * is scored with, so that one rate has one zone live, in a session, in a day, in a cue and in a buzz. Blocking; call off
 * the main thread.
 */
object CoreHeartZones {
    /** Zone [number] from [lower] beats (inclusive) to [upper], where the next one starts; zone 5 holds all above. */
    data class Zone(
        val number: Int, val lower: Double, val upper: Double, val lowerShare: Double, val upperShare: Double,
        val firstBpm: Int, val lastBpm: Int,
    )

    data class Zones(
        val zones: List<Zone>, val restingHr: Double, val maxHr: Double,
        val resting: CoreRead.RestingHeartRate? = null,
    ) {
        /** 1 to 5, or null below zone 1. A limit is not exact in binary, so a rate standing on it has reached it. */
        fun zoneNumber(bpm: Double): Int? = zones.lastOrNull { bpm >= it.lower - 1e-9 }?.number
    }

    fun forDayResult(day: String, cache: CoreReadCache = CoreReadCache.shared): ReadResult<Zones> {
        if (!CoreRuntime.available) {
            return CoreJniReply.fail(CoreStoreError.Unavailable, op = "read.heartRateZones", wireCode = "unavailable")
        }
        return CoreJniReply.cachedRead(
            key = CoreReadCache.key("read.heartRateZones", day),
            cache = cache,
            estimateBytes = { 512L },
            ttlMs = { if (CoreRead.includesLogicalToday(day)) CoreRead.TIME_SENSITIVE_DAY_TTL_MS else null },
        ) {
            val args = JSONObject().put("day", day).toString()
            CoreJniReply.decodeObject(
                op = "read.heartRateZones",
                call = { CoreRuntime.call("read.heartRateZones", args) },
            ) { o ->
                ReadResult.Ready(parseObject(o))
            }
        }
    }

    /** Null when a rate is missing (there are then no zones) and when it could not be read; see [forDayResult]. */
    fun forDay(day: String): Zones? = forDayResult(day).valueOrNull()

    fun forWorkoutResult(startSec: Long, cache: CoreReadCache = CoreReadCache.shared): ReadResult<Zones> {
        if (!CoreRuntime.available) {
            return CoreJniReply.fail(CoreStoreError.Unavailable, op = "read.heartRateZones", wireCode = "unavailable")
        }
        return CoreJniReply.cachedRead(
            key = CoreReadCache.key("read.heartRateZones", "workout:$startSec"),
            cache = cache,
            estimateBytes = { 512L },
            ttlMs = { CoreRead.TIME_SENSITIVE_DAY_TTL_MS },
        ) {
            val args = JSONObject().put("workoutStart", startSec).toString()
            CoreJniReply.decodeObject(
                op = "read.heartRateZones",
                call = { CoreRuntime.call("read.heartRateZones", args) },
            ) { o ->
                ReadResult.Ready(parseObject(o))
            }
        }
    }

    /**
     * The zones of a workout that began at [startSec] (unix seconds), running or not: those of the day it began on, so they
     * stay the same when it runs past midnight. Null as [forDay].
     */
    fun forWorkout(startSec: Long): Zones? = forWorkoutResult(startSec).valueOrNull()

    internal fun parse(json: String): Zones? {
        if (json == "null") return null
        return parseObject(JSONObject(json))
    }

    private fun parseObject(o: JSONObject): Zones {
        val set = o.getJSONObject("zones")
        val zones = set.getJSONArray("zones")
        return Zones(
            (0 until zones.length()).map { i ->
                val z = zones.getJSONObject(i)
                Zone(
                    z.getInt("number"), z.getDouble("lower"), z.getDouble("upper"), z.getDouble("lowerPct"),
                    z.getDouble("upperPct"), z.getInt("firstBpm"), z.getInt("lastBpm"),
                )
            },
            set.getDouble("restingHR"), set.getDouble("maxHR"),
            o.optJSONObject("restingHeartRate")?.let(CoreRead::parseRestingHeartRate),
        )
    }
}
