package com.noop.core

import android.content.Context
import com.noop.analytics.EffortScore
import com.noop.analytics.HeartRateRecovery
import com.noop.analytics.WorkoutTrim
import org.json.JSONArray
import org.json.JSONObject

/**
 * Read-only SwiftCore bridge for `read.workoutEffort` and `read.dayEffort` (W5.5).
 *
 * Zero JNI signature changes and zero database writes: rides `CoreRuntime.call(op, json)`.
 * Returns null without a loaded core or on any error.
 */
object CoreWorkoutEffort {

    data class WorkoutEffort(
        val effort: EffortScore.EffortResult,
        val analysisRecipe: Int,
        val peakHeld: Int?,
        val hrr60: Double?,
        val hrrEndHr: Double?,
        val hrrRefusalReason: HeartRateRecovery.Strict60Refusal?,
        val trim: WorkoutTrim.Result,
        /** The resting heart rate the workout was scored with and the nights it came from; null without one. */
        val restingHeartRate: CoreRead.RestingHeartRate? = null,
    )

    data class DayEffort(
        val day: String,
        val windowStart: Long,
        val windowEnd: Long,
        val effort: EffortScore.EffortResult,
        val analysisRecipe: Int,
        /** `[t, Effort 0–100]` every five minutes, the core's own score over `[windowStart, t)`; empty unless asked. */
        val curve: List<Pair<Long, Double>> = emptyList(),
    )

    fun readWorkoutResult(
        @Suppress("UNUSED_PARAMETER") context: Context,
        start: Long,
        end: Long,
        source: String = "",
        deviceId: String = "",
        sport: String = "",
        restingHr: Int? = null,
        isAuthoritativeCessation: Boolean = false,
        resumedAtTs: Long? = null,
        hasContinuousContact: Boolean = true,
    ): ReadResult<WorkoutEffort> {
        if (!CoreRuntime.available) {
            return CoreJniReply.fail(CoreStoreError.Unavailable, op = "read.workoutEffort", wireCode = "unavailable")
        }
        val body = CoreWearerBody.read() ?: return ReadResult.Missing
        val args = JSONObject()
            .put("start", start)
            .put("end", end)
            .put("source", source)
            .put("deviceId", deviceId)
            .put("sport", sport)
            .put("hrMaxOverride", body.maxHeartRate ?: 0)
            .put("age", body.ageYears ?: 0)
            .put("isAuthoritativeCessation", isAuthoritativeCessation)
            .put("hasContinuousContact", hasContinuousContact)
        if (restingHr != null) args.put("restingHr", restingHr)
        if (resumedAtTs != null) args.put("resumedAtTs", resumedAtTs)
        val payload = args.toString()
        return CoreJniReply.decodeObject(
            op = "read.workoutEffort",
            call = { CoreRuntime.call("read.workoutEffort", payload) },
        ) { o ->
            val effortObj = o.getJSONObject("effort")
            val trimObj = o.getJSONObject("trim")
            ReadResult.Ready(
                WorkoutEffort(
                    effort = parseEffortResult(effortObj),
                    analysisRecipe = o.optInt("analysisRecipe", 0),
                    peakHeld = if (o.isNull("peakHeld")) null else o.optInt("peakHeld"),
                    hrr60 = CoreMath.optDouble(o, "hrr60"),
                    hrrEndHr = CoreMath.optDouble(o, "hrrEndHr"),
                    hrrRefusalReason = HeartRateRecovery.Strict60Refusal.entries
                        .firstOrNull { it.raw == o.optString("hrrRefusalReason") },
                    trim = WorkoutTrim.Result(
                        start = trimObj.getLong("start"),
                        end = trimObj.getLong("end"),
                        trimmed = trimObj.getBoolean("trimmed"),
                    ),
                    restingHeartRate = o.optJSONObject("restingHeartRate")?.let(CoreRead::parseRestingHeartRate),
                ),
            )
        }
    }

    fun readWorkout(
        context: Context,
        start: Long,
        end: Long,
        source: String = "",
        deviceId: String = "",
        sport: String = "",
        restingHr: Int? = null,
        isAuthoritativeCessation: Boolean = false,
        resumedAtTs: Long? = null,
        hasContinuousContact: Boolean = true,
    ): WorkoutEffort? = readWorkoutResult(
        context = context,
        start = start,
        end = end,
        source = source,
        deviceId = deviceId,
        sport = sport,
        restingHr = restingHr,
        isAuthoritativeCessation = isAuthoritativeCessation,
        resumedAtTs = resumedAtTs,
        hasContinuousContact = hasContinuousContact,
    ).valueOrNull()

    fun readDayResult(
        @Suppress("UNUSED_PARAMETER") context: Context,
        day: String,
        restingHr: Int? = null,
        dismissedWorkouts: List<String> = emptyList(),
        curve: Boolean = false,
    ): ReadResult<DayEffort> {
        if (!CoreRuntime.available) {
            return CoreJniReply.fail(CoreStoreError.Unavailable, op = "read.dayEffort", wireCode = "unavailable")
        }
        val body = CoreWearerBody.read() ?: return ReadResult.Missing
        val args = JSONObject()
            .put("day", day)
            .put("hrMaxOverride", body.maxHeartRate ?: 0)
            .put("age", body.ageYears ?: 0)
            .put("curve", curve)
        if (restingHr != null) args.put("restingHr", restingHr)
        if (dismissedWorkouts.isNotEmpty()) {
            args.put("dismissedWorkouts", JSONArray().apply { dismissedWorkouts.forEach { put(it) } })
        }
        val payload = args.toString()
        return CoreJniReply.decodeObject(
            op = "read.dayEffort",
            call = { CoreRuntime.call("read.dayEffort", payload) },
        ) { o ->
            ReadResult.Ready(
                DayEffort(
                    day = o.getString("day"),
                    windowStart = o.getLong("windowStart"),
                    windowEnd = o.getLong("windowEnd"),
                    effort = parseEffortResult(o.getJSONObject("effort")),
                    analysisRecipe = o.optInt("analysisRecipe", 0),
                    curve = o.optJSONArray("curve")?.let { a ->
                        (0 until a.length()).map { a.getJSONArray(it).let { p -> p.getLong(0) to p.getDouble(1) } }
                    }.orEmpty(),
                ),
            )
        }
    }

    fun readDay(
        context: Context,
        day: String,
        restingHr: Int? = null,
        dismissedWorkouts: List<String> = emptyList(),
        curve: Boolean = false,
    ): DayEffort? = readDayResult(
        context = context,
        day = day,
        restingHr = restingHr,
        dismissedWorkouts = dismissedWorkouts,
        curve = curve,
    ).valueOrNull()

    internal fun parseEffortResult(o: JSONObject): EffortScore.EffortResult {
        val rejObj = o.optJSONObject("rejected")
        val rejected = buildMap {
            if (rejObj != null) {
                for (k in rejObj.keys()) put(k, rejObj.optInt(k, 0))
            }
        }
        val refusalRaw = if (o.isNull("refusal")) null else o.optString("refusal").ifEmpty { null }
        val refusal = refusalRaw?.let { raw -> EffortScore.Refusal.entries.firstOrNull { it.raw == raw } }
        val zoneSec = if (!o.has("zoneSeconds") || o.isNull("zoneSeconds")) null else {
            val arr = o.getJSONArray("zoneSeconds")
            (0 until arr.length()).map { arr.getLong(it) }
        }
        val zoneMin = if (!o.has("zoneMinutes") || o.isNull("zoneMinutes")) null else {
            val arr = o.getJSONArray("zoneMinutes")
            (0 until arr.length()).map { arr.getDouble(it) }
        }
        return EffortScore.EffortResult(
            recipeId = o.optString("recipeId", EffortScore.EFFORT_RECIPE_ID),
            value = CoreMath.optDouble(o, "value"),
            refusal = refusal,
            load = CoreMath.optDouble(o, "load"),
            hrMax = o.optDouble("hrMax", 0.0),
            hrMaxSource = o.optString("hrMaxSource", "missing"),
            restingHR = o.optDouble("restingHR", 0.0),
            restingHRSource = o.optString("restingHRSource", "missing"),
            samplesTotal = o.optInt("samplesTotal", 0),
            samplesDistinct = o.optInt("samplesDistinct", 0),
            samplesUsed = o.optInt("samplesUsed", 0),
            rejectedKnown = o.optInt("rejectedKnown", 0),
            excludedUnknown = o.optInt("excludedUnknown", 0),
            ungatedSamples = o.optInt("ungatedSamples", 0),
            rejected = rejected,
            uncountedLowIntensity = o.optInt("uncountedLowIntensity", 0),
            creditedSeconds = o.optLong("creditedSeconds", 0L),
            coveredSeconds = o.optLong("coveredSeconds", 0L),
            windowSeconds = o.optLong("windowSeconds", 0L),
            creditedMinutes = o.optDouble("creditedMinutes", 0.0),
            coveredMinutes = o.optDouble("coveredMinutes", 0.0),
            gapCount = o.optInt("gapCount", 0),
            uncreditedGapSeconds = o.optLong("uncreditedGapSeconds", 0L),
            uncreditedGapMinutes = o.optDouble("uncreditedGapMinutes", 0.0),
            coverage = CoreMath.optDouble(o, "coverage"),
            lowCoverage = o.optBoolean("lowCoverage", false),
            zoneScheme = o.optString("zoneScheme", EffortScore.ZoneScheme.HRR50.raw),
            zoneSeconds = zoneSec,
            zoneMinutes = zoneMin,
        )
    }

    internal val voiceAvailable: Boolean
        get() = CoreRuntime.available

    internal fun voiceBegin(args: JSONObject) {
        if (!CoreRuntime.available) return
        CoreRuntime.call("workout.voice.begin", args.toString())
    }

    internal fun voiceTick(args: JSONObject): JSONObject? {
        if (!CoreRuntime.available) return null
        return CoreRuntime.call("workout.voice.tick", args.toString())
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
    }

    internal fun voiceAutoPauseAction(args: JSONObject): String? {
        if (!CoreRuntime.available) return null
        return CoreRuntime.call("workout.voice.autoPause", args.toString())
            ?.let { runCatching { JSONObject(it).optString("action").ifEmpty { null } }.getOrNull() }
    }

    internal fun voiceSportInfo(sport: String): JSONObject? =
        CoreRuntime.call("workout.voice.sport", JSONObject().put("sport", sport).toString())
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
}
