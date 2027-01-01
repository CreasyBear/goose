package com.noop.core

import com.noop.data.toCoreJson
import com.noop.data.WorkoutRow
import com.noop.biohack.format.GooseReadout
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.logicalDay
import android.content.Context
import android.util.Log
import com.noop.BuildConfig
import com.noop.NoopApplication
import com.noop.analytics.EffortScore
import com.noop.analytics.SleepProvenance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

internal fun NightRef.toJson() = JSONObject()
    .put("endTs", endTs).put("groupEndTs", groupEndTs).put("groupStartTs", groupStartTs)
    .put("logicalDay", logicalDay).put("originKind", originKind).put("ownerId", ownerId).put("startTs", startTs)

internal fun parseNightRef(json: JSONObject?): NightRef? {
    if (json == null) return null
    fun long(key: String) = when (val value = json.opt(key)) {
        is Long -> value
        is Int -> value.toLong()
        else -> null
    }
    return NightRef(
        json.opt("ownerId") as? String ?: return null,
        long("startTs") ?: return null, long("endTs") ?: return null,
        json.opt("originKind") as? String ?: return null,
        json.opt("logicalDay") as? String ?: return null,
        long("groupStartTs") ?: return null, long("groupEndTs") ?: return null,
    ).takeIf { it.valid }
}

data class RecordRef(val kind: String, val ownerId: String, val recordId: String, val timestamp: Long) {
    internal fun toJson() = JSONObject().put("kind", kind).put("ownerId", ownerId)
        .put("recordId", recordId).put("timestamp", timestamp)
}

/**
 * Fork (DX23876), Android plan E-2: what the screens read from the shared core's store. The core resolves each
 * value as the Apple screens do (imported values first, the core's own scores filling the gaps) and answers with a
 * small JSON document; this parses it. Every read blocks until the store answers, so call it off the main thread.
 * Request-scoped `*Result` methods return [ReadResult] (`Ready`, `Missing`, `Failed`) without process-wide fault state.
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
        val nightRef: NightRef? = null,
        /** "red", "yellow" or "green" for [charge], as the core judges it; null without one. */
        val recoveryBand: String? = null,
        /** Set when the day has no resting heart rate of its own and its strain was scored with the nights around it. */
        val effortRestingHeartRate: RestingHeartRate? = null,
        /** Why there is no strain, when [effort] is null and the core knows. */
        val effortRefusal: EffortScore.Refusal? = null,
        /**
         * Where each score comes from, "strap", "imported" or "otherDevice"; null when there is no such score. On a day
         * with both, the strap's is shown.
         */
        val chargeSource: String? = null,
        val effortSource: String? = null,
        val restSource: String? = null,
        /** Set when the day also holds this score from another source, which is not shown. */
        val chargeAlsoFrom: String? = null,
        val effortAlsoFrom: String? = null,
        val restAlsoFrom: String? = null,
        /** The name of the other device of an "otherDevice" score. */
        val chargeDevice: String? = null,
        val effortDevice: String? = null,
        /** Goose's own scores of this day are still to come: a score here is not the last word, a missing one is not "none". */
        val scoresBeingWorkedOut: Boolean = false,
        /** Where [hrv] and [restingHr] are from and what they rest on, or why they are missing. Null on a day without a night. */
        val hrvReading: NightReading? = null,
        val restingHrReading: NightReading? = null,
        /** Source of the resolved oxygen percentage, when the core supplied one. */
        val spo2Source: String? = null,
    )

    /**
     * How a figure of the night stands. [source] is as for the scores, null when there is no figure. [minutes] are those of the
     * night with enough readings in them, of the [minutesNeeded]; null when nobody counted, which is not zero. [missing] is the
     * core's word (`MissingFigure`): "too_few_clean_beats", "too_few_readings", "no_readings", "beats_counted_twice".
     */
    data class NightReading(val source: String?, val minutes: Int?, val minutesNeeded: Int, val missing: String?)

    /**
     * The average heart rate of a day: of its [hours] with enough minutes in them, null under [hoursNeeded] of them. [missing] is
     * "too_few_hours" or "no_readings".
     */
    data class DayHeartRate(val averageBpm: Double?, val hours: Int, val hoursNeeded: Int, val isToday: Boolean, val missing: String?)

    enum class WorkoutAverageSource { Stored, Measured }

    /**
     * The average and the peak of a workout, and the [percent] of its minutes that have a reading. [missing] says why there is no
     * average: "too_little_of_the_session" under [percentNeeded], or "no_readings".
     */
    data class WorkoutHeartRate(
        val averageBpm: Int?, val peakBpm: Int?, val percent: Int, val percentNeeded: Int, val missing: String?,
        val averageSource: WorkoutAverageSource? = null, val peakAt: Long? = null,
    )

    /**
     * The resting heart rate a score or the zones stand on. [source] is "night" (the day's own night) or
     * "nightsAround" ([nights] nights from [firstNight] to [lastNight] stand in).
     */
    data class RestingHeartRate(
        val bpm: Double, val source: String, val nights: Int, val firstNight: String, val lastNight: String,
    )

    /**
     * One night with its stages; times are epoch seconds. [stages] is the timeline (empty for an imported night
     * that stores totals only), [minutes] the stage totals by core name ("wake", "light", "deep", "rem"), summed
     * over the night's blocks as on iOS; null from a core that predates them.
     */
    data class Night(
        val startTs: Long, val endTs: Long, val efficiency: Double?, val restingHr: Int?, val hrv: Double?,
        val edited: Boolean, val stages: List<Stage>, val minutes: Map<String, Double>? = null,
        val nightRef: NightRef? = null,
        val actionBlocks: List<SleepBlock> = emptyList(),
        /** The day the wearer woke on. */
        val dayIso: String = "",
        /** Minutes in bed without a stage, and the part of them that was sleep. */
        val unstagedMinutes: Double = 0.0,
        val unstagedAsleepMinutes: Double = 0.0,
        /** False while last night is still arriving: its figures are not final. */
        val settled: Boolean = true,
    ) {
        data class Stage(val stage: String, val start: Long, val end: Long)
    }

    /** The night the wearer woke from on a day and the one of the calendar day before, as the core chooses them. */
    /** The lowest five minutes asleep of a night, a point of [heartRate]: its mean and when it starts. */
    data class LowestHeartRate(val bpm: Double, val at: Long)

    /**
     * What a page shows and compares of a day's night (Swift `CoreRead.NightFigures`): also of a night stored as totals
     * alone ([hasHours] false), which has no [Night]. Such a night has no awake time and no lowest heart rate.
     */
    data class NightFigures(
        val dayIso: String,
        val asleepMinutes: Double?, val deepMinutes: Double?, val remMinutes: Double?, val lightMinutes: Double?,
        val awakeMinutes: Double?, val restingHr: Int?, val hrv: Double?,
        val lowestHeartRate: LowestHeartRate?, val hasHours: Boolean, val source: String?,
    )

    /** [figures] and [figuresBefore] are null only when no sleep is stored for their day. */
    data class NightOfDay(
        val night: Night?, val nightBefore: Night?,
        val lowest: LowestHeartRate? = null,
        val figures: NightFigures? = null, val figuresBefore: NightFigures? = null,
    ) {
        /** [lowest] when [candidate] is [night]: the core answers for the day's own night only. */
        fun lowestOf(candidate: Night?): LowestHeartRate? =
            lowest.takeIf { candidate != null && candidate.startTs == night?.startTs && candidate.endTs == night.endTs }
    }

    data class SleepBlock(val detectedStartTs: Long, val startTs: Long, val endTs: Long)

    /** A sleep block off a day's main night (Swift `SleepNight.naps`); times are epoch seconds. */
    data class Nap(
        val startTs: Long, val endTs: Long, val asleepMinutes: Double, val nightRef: NightRef? = null,
        /** False when the strap read nothing during the nap: [asleepMinutes] then means "not measured". */
        val measured: Boolean = true,
        /** What the nap adds to a sum of the day's sleep: never the minutes the night already holds. */
        val countedMinutes: Double = asleepMinutes,
    )

    /** The mean heart rate of one five-minute stretch starting at [ts] (unix seconds). */
    data class HeartPoint(val ts: Long, val bpm: Double)

    /** One value of a metric on one day. */
    data class Point(
        val day: String, val value: Double, val stepSource: String? = null,
        /** The day or its night is not over: drawn as unfinished, and left out of an average. */
        val isOpen: Boolean = false,
        /** Where a Recovery, Strain or Rest comes from, "strap", "imported" or "otherDevice"; null for a measurement. */
        val source: String? = null,
        /** Set when the day also holds this score from another source, which is not shown. */
        val alsoFrom: String? = null,
        /** The name of the "otherDevice". */
        val device: String? = null,
        /** Goose's own score of this day is still to come: hand it to `GooseSourceLabel.scoreSource`. */
        val isBeingWorkedOut: Boolean = false,
    )

    /**
     * The strain that suits a day, 0 to 21 (`read.strainTarget`), from its settled Recovery.
     * Null on an unscored or calibrating day, or while its night is still arriving — never an invented placeholder.
     */
    data class StrainTarget(val low: Double, val high: Double) {
        companion object {
            /**
             * Strain target for a settled [recovery] score (0–100), matching Swift `StrainTarget(recovery:)`.
             * Returns null when [recovery] is null or non-finite.
             */
            fun ofRecovery(recovery: Double?): StrainTarget? {
                if (recovery == null || !recovery.isFinite()) return null
                return when (com.noop.domain.GooseLogic.recoveryTier(recovery)) {
                    com.noop.domain.RecoveryTier.High -> StrainTarget(14.0, 18.0)
                    com.noop.domain.RecoveryTier.Medium -> StrainTarget(10.0, 14.0)
                    com.noop.domain.RecoveryTier.Low -> StrainTarget(0.0, 10.0)
                    com.noop.domain.RecoveryTier.Calibrating -> null
                }
            }
        }
    }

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
        val listed = CoreShadowHost.ensureStarted(app, app.activeDeviceId, followActive = false)
        // Done only once the store is open. After a failed open (a moment-long one during the first open, or a store
        // that stays shut) the next screen read asks again; inside a cooldown that answer is at once. When the store
        // opens, the next call runs the follow-up a failure skipped: the devices, Rest mode (both in `ensureStarted`)
        // and the demo seed.
        if (!CoreRuntime.running) return
        if (BuildConfig.ENABLE_DEMO) Log.i("CoreRead", "demo days written=${CoreRuntime.seedDemo()}")
        // Without the list of straps a read would leave out every strap but the active one, so the next one asks again.
        opened = listed
    }

    /**
     * Short validity TTL for time-dependent settledness fields (`sleepSettled` on today / unsettled nights)
     * so elapsed-time transitions across T+45 min never stay stale when `dataRevision` is unchanged (P2 #5).
     */
    internal const val TIME_SENSITIVE_DAY_TTL_MS: Long = 60_000L

    fun dayResult(day: String, cache: CoreReadCache = CoreReadCache.shared): ReadResult<Day> {
        if (!CoreRuntime.available) {
            return CoreJniReply.fail(CoreStoreError.Unavailable, op = "read.day", wireCode = "unavailable")
        }
        val base = CoreJniReply.cachedRead(
            key = CoreReadCache.key("read.day", day),
            cache = cache,
            estimateBytes = { 512L },
            ttlMs = { resolved ->
                if (!resolved.sleepSettled || includesLogicalToday(day)) {
                    TIME_SENSITIVE_DAY_TTL_MS
                } else {
                    null
                }
            },
        ) {
            answeredObject("read.day", { CoreRuntime.readDay(day) }) { obj ->
                ReadResult.Ready(parseDayObject(obj))
            }
        }
        return when (base) {
            is ReadResult.Ready -> ReadResult.Ready(withDevices(base.value, cache))
            ReadResult.Missing -> ReadResult.Missing
            is ReadResult.Failed -> base
        }
    }

    fun day(day: String): Day? = dayResult(day).valueOrNull()

    fun dayHeartRateResult(day: String): ReadResult<DayHeartRate> {
        if (!CoreRuntime.available) {
            return CoreJniReply.fail(CoreStoreError.Unavailable, op = "read.dayHeartRate", wireCode = "unavailable")
        }
        val args = JSONObject().put("day", day).toString()
        return answeredObject("read.dayHeartRate", { CoreRuntime.call("read.dayHeartRate", args) }) { o ->
            ReadResult.Ready(
                DayHeartRate(o.double("averageBpm"), o.getInt("hours"), o.getInt("hoursNeeded"), o.getBoolean("isToday"), o.text("missing")),
            )
        }
    }

    /** Null when the core could not be asked or could not read it. Blocking. */
    fun dayHeartRate(day: String): DayHeartRate? = dayHeartRateResult(day).valueOrNull()

    fun strainTargetResult(day: String): ReadResult<StrainTarget> {
        if (!CoreRuntime.available) {
            return CoreJniReply.fail(CoreStoreError.Unavailable, op = "read.strainTarget", wireCode = "unavailable")
        }
        val args = JSONObject().put("day", day).toString()
        return answeredObject("read.strainTarget", { CoreRuntime.call("read.strainTarget", args) }) { o ->
            val low = o.double("low") ?: return@answeredObject ReadResult.Missing
            val high = o.double("high") ?: return@answeredObject ReadResult.Missing
            ReadResult.Ready(StrainTarget(low, high))
        }
    }

    /**
     * The strain that suits [day], 0 to 21 (`read.strainTarget`), from the settled Recovery that the day shows.
     * Null on a day without one, while its night is still arriving, or when the core could not read it. Blocking.
     */
    fun strainTarget(day: String): StrainTarget? = strainTargetResult(day).valueOrNull()

    fun workoutHeartRateResult(row: WorkoutRow): ReadResult<WorkoutHeartRate> {
        if (!CoreRuntime.available) {
            return CoreJniReply.fail(CoreStoreError.Unavailable, op = "read.workoutHeartRate", wireCode = "unavailable")
        }
        val args = JSONObject().put("workout", CoreWorkoutRows.json(row)).toString()
        return answeredObject("read.workoutHeartRate", { CoreRuntime.call("read.workoutHeartRate", args) }) { o ->
            ReadResult.Ready(parseWorkoutHeartRate(o))
        }
    }

    internal fun parseWorkoutHeartRate(o: JSONObject): WorkoutHeartRate = WorkoutHeartRate(
        averageBpm = o.int("averageBpm"), peakBpm = o.int("peakBpm"),
        percent = o.getInt("percent"), percentNeeded = o.getInt("percentNeeded"), missing = o.text("missing"),
        averageSource = when (o.text("averageSource")) {
            "measured" -> WorkoutAverageSource.Measured
            "stored" -> WorkoutAverageSource.Stored
            null -> null
            else -> throw IllegalArgumentException("Unknown workout average source")
        },
        peakAt = if (o.isNull("peakAt")) null else o.getLong("peakAt"),
    )

    /** [row] as a list hands it over. Null when the core could not be asked or could not read it. Blocking. */
    fun workoutHeartRate(row: WorkoutRow): WorkoutHeartRate? = workoutHeartRateResult(row).valueOrNull()

    fun isBeingWorkedOutResult(day: String): ReadResult<Boolean> {
        if (!CoreRuntime.available) {
            return CoreJniReply.fail(CoreStoreError.Unavailable, op = "read.scores", wireCode = "unavailable")
        }
        val args = JSONObject().put("from", day).put("to", day).toString()
        return answeredArray("read.scores", { CoreRuntime.call("read.scores", args) }) { days ->
            ReadResult.Ready(days.length() > 0 && days.getJSONObject(0).getBoolean("isBeingWorkedOut"))
        }
    }

    /**
     * Whether Goose's own scores of [day] are still to come, from `read.scores`, which answers also for a day that has no
     * row yet. False when it could not be read; use [isBeingWorkedOutResult] to distinguish failures. Blocking.
     */
    fun isBeingWorkedOut(day: String): Boolean = isBeingWorkedOutResult(day).valueOrNull() ?: false

    /** `read.day` carries no device name, so a score from another device takes it from that day's point, which has it. */
    private fun withDevices(day: Day, cache: CoreReadCache = CoreReadCache.shared): Day {
        fun device(source: String?, metric: Metric) =
            if (source != "otherDevice") null else seriesResult(metric, day.day, day.day, cache).valueOrNull()?.firstOrNull()?.device
        return day.copy(
            chargeDevice = device(day.chargeSource, Metric.Charge),
            effortDevice = device(day.effortSource, Metric.Effort),
        )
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

    fun nightsResult(from: Long, to: Long, cache: CoreReadCache = CoreReadCache.shared): ReadResult<List<Night>> {
        if (!CoreRuntime.available) {
            return CoreJniReply.fail(CoreStoreError.Unavailable, op = "read.nights", wireCode = "unavailable")
        }
        return CoreJniReply.cachedRead(
            key = CoreReadCache.key("read.nights", "$from..$to"),
            cache = cache,
            estimateBytes = { list -> 256L + list.size * 512L },
        ) {
            answeredArray("read.nights", { CoreRuntime.readNights(from, to) }) { arr ->
                ReadResult.Ready(parseNightsArray(arr))
            }
        }
    }

    fun nights(from: Long, to: Long): List<Night> = nightsResult(from, to).valueOrNull().orEmpty()

    fun nightOfDayResult(day: String, cache: CoreReadCache = CoreReadCache.shared): ReadResult<NightOfDay> {
        if (!CoreRuntime.available) {
            return CoreJniReply.fail(CoreStoreError.Unavailable, op = "read.nightOfDay", wireCode = "unavailable")
        }
        return CoreJniReply.cachedRead(
            key = CoreReadCache.key("read.nightOfDay", day),
            cache = cache,
            estimateBytes = { 2048L },
            ttlMs = { if (includesLogicalToday(day)) TIME_SENSITIVE_DAY_TTL_MS else null },
        ) {
            val args = JSONObject().put("day", day).toString()
            answeredObject("read.nightOfDay", { CoreRuntime.call("read.nightOfDay", args) }) { obj ->
                ReadResult.Ready(parseNightOfDayObject(obj))
            }
        }
    }

    /** Null when the core could not be asked or could not read it; a day without a night has [NightOfDay.night] null. */
    fun nightOfDay(day: String): NightOfDay? = nightOfDayResult(day).valueOrNull()

    fun nightsRecordedResult(day: String): ReadResult<Int> {
        if (!CoreRuntime.available) {
            return CoreJniReply.fail(CoreStoreError.Unavailable, op = "read.nightsRecorded", wireCode = "unavailable")
        }
        val args = JSONObject().put("day", day).toString()
        return answeredObject("read.nightsRecorded", { CoreRuntime.call("read.nightsRecorded", args) }) { obj ->
            ReadResult.Ready(obj.getInt("nights"))
        }
    }

    /** How many nights are recorded up to [day]'s, that one included. Null when the core could not say. */
    fun nightsRecorded(day: String): Int? = nightsRecordedResult(day).valueOrNull()

    /**
     * One side of a [MonthChange]. [mean] is null when it would rest on fewer than [needed] days; [leftOut] counts its rest and
     * sick days.
     */
    data class MonthSide(val mean: Double?, val days: Int, val leftOut: Int, val needed: Int = 0)

    /** The last 30 days of one measurement against the 90 before them. [change] is null without both means. */
    data class MonthChange(val recent: MonthSide, val earlier: MonthSide, val change: Double?)

    /** By [Metric.key]. [needed] is the fewest days a mean rests on. */
    data class MonthChanges(val needed: Int, val metrics: Map<String, MonthChange>)

    fun monthChangesResult(day: String): ReadResult<MonthChanges> =
        when (val answer = changeAnswerResult("read.monthChange", day)) {
            is ReadResult.Ready -> runCatching {
                MonthChanges(answer.value.getInt("needed"), changes(answer.value))
            }.fold(
                onSuccess = { ReadResult.Ready(it) },
                onFailure = { CoreJniReply.fail(CoreStoreError.Decode, op = "read.monthChange", wireCode = "decodeFailed", cause = it.message) },
            )
            ReadResult.Missing -> ReadResult.Missing
            is ReadResult.Failed -> answer
        }

    /** `read.monthChange`, the last of the 30 days being [day]. Null when the core could not say. */
    fun monthChanges(day: String): MonthChanges? = monthChangesResult(day).valueOrNull()

    fun weekChangesResult(day: String): ReadResult<Map<String, MonthChange>> =
        when (val answer = changeAnswerResult("read.weekChange", day)) {
            is ReadResult.Ready -> runCatching { changes(answer.value) }.fold(
                onSuccess = { ReadResult.Ready(it) },
                onFailure = { CoreJniReply.fail(CoreStoreError.Decode, op = "read.weekChange", wireCode = "decodeFailed", cause = it.message) },
            )
            ReadResult.Missing -> ReadResult.Missing
            is ReadResult.Failed -> answer
        }

    /**
     * `read.weekChange`: the last 7 days to [day] against the 30 before them, by [Metric.key]. Null when the core could not
     * say, which is also when the rest and sick days could not be read.
     */
    fun weekChanges(day: String): Map<String, MonthChange>? = weekChangesResult(day).valueOrNull()

    private fun changeAnswerResult(op: String, day: String): ReadResult<JSONObject> {
        if (!CoreRuntime.available) {
            return CoreJniReply.fail(CoreStoreError.Unavailable, op = op, wireCode = "unavailable")
        }
        val args = JSONObject().put("day", day).toString()
        return answeredObject(op, { CoreRuntime.call(op, args) }) { obj ->
            ReadResult.Ready(obj)
        }
    }

    private fun changes(json: JSONObject): Map<String, MonthChange> {
        fun side(o: JSONObject) = MonthSide(o.double("mean"), o.getInt("days"), o.getInt("leftOut"), o.getInt("needed"))
        val metrics = json.getJSONObject("metrics")
        return metrics.keys().asSequence().associateWith {
            val row = metrics.getJSONObject(it)
            MonthChange(side(row.getJSONObject("recent")), side(row.getJSONObject("earlier")), row.double("change"))
        }
    }

    /** A workout's energy as the core gives it. [withoutHeartRate] is what a page has to say beside it. */
    data class WorkoutEnergy(val kcal: Double, val withoutHeartRate: Boolean) {
        val readout: GooseReadout get() = GooseFormatter.energy(kcal, estimated = withoutHeartRate)
    }

    fun workoutEnergyResult(row: WorkoutRow): ReadResult<WorkoutEnergy> =
        energyOfResult("read.workoutEnergy", JSONObject().put("workout", row.toCoreJson()))

    /** Of a stored workout. Null when nothing can price it or the core could not say. */
    fun workoutEnergy(row: WorkoutRow): WorkoutEnergy? = workoutEnergyResult(row).valueOrNull()

    fun runningWorkoutEnergyResult(): ReadResult<WorkoutEnergy> =
        energyOfResult("read.runningWorkoutEnergy", JSONObject())

    /** Of the running workout by now. Null when none runs, nothing can price it, or the core could not say. */
    fun runningWorkoutEnergy(): WorkoutEnergy? = runningWorkoutEnergyResult().valueOrNull()

    private fun energyOfResult(op: String, args: JSONObject): ReadResult<WorkoutEnergy> {
        if (!CoreRuntime.available) {
            return CoreJniReply.fail(CoreStoreError.Unavailable, op = op, wireCode = "unavailable")
        }
        return answeredObject(op, { CoreRuntime.call(op, args.toString().asciiJsonForJni()) }) { obj ->
            ReadResult.Ready(WorkoutEnergy(obj.getDouble("kcal"), obj.getBoolean("withoutHeartRate")))
        }
    }

    fun daysLeftOutResult(from: String, to: String): ReadResult<Set<String>> {
        if (!CoreRuntime.available) {
            return CoreJniReply.fail(CoreStoreError.Unavailable, op = "read.daysLeftOut", wireCode = "unavailable")
        }
        val args = JSONObject().put("from", from).put("to", to).toString()
        return answeredArray("read.daysLeftOut", { CoreRuntime.call("read.daysLeftOut", args) }) { days ->
            ReadResult.Ready((0 until days.length()).mapTo(HashSet()) { days.getString(it) })
        }
    }

    /**
     * The rest and sick days from [from] to [to], which no usual range or comparison learns from. Null when the core
     * could not say: that is not "none".
     */
    fun daysLeftOut(from: String, to: String): Set<String>? = daysLeftOutResult(from, to).valueOrNull()

    fun napsResult(from: Long, to: Long, cache: CoreReadCache = CoreReadCache.shared): ReadResult<List<Nap>> {
        if (!CoreRuntime.available) {
            return CoreJniReply.fail(CoreStoreError.Unavailable, op = "read.naps", wireCode = "unavailable")
        }
        return CoreJniReply.cachedRead(
            key = CoreReadCache.key("read.naps", "$from..$to"),
            cache = cache,
            estimateBytes = { list -> 128L + list.size * 64L },
        ) {
            answeredArray("read.naps", { CoreRuntime.readNaps(from, to) }) { arr ->
                ReadResult.Ready(parseNapsArray(arr))
            }
        }
    }

    fun naps(from: Long, to: Long): List<Nap> = napsResult(from, to).valueOrNull().orEmpty()

    internal fun sleepProvenanceResult(ref: NightRef): ReadResult<SleepProvenance> =
        readSleepResult("read.sleepProvenance", ref) { obj ->
            ReadResult.Ready(CoreSleepProvenance.parseProvenanceObjectStrict(obj))
        }

    internal suspend fun sleepProvenanceAsync(ref: NightRef): ReadResult<SleepProvenance> =
        withContext(Dispatchers.IO) { sleepProvenanceResult(ref) }

    internal fun sleepProvenance(ref: NightRef): SleepProvenance? =
        sleepProvenanceResult(ref).valueOrNull()

    internal fun sleepEpochsResult(ref: NightRef, includeFeatures: Boolean): ReadResult<CoreSleepEpochs.Response> =
        readSleepResult("read.sleepEpochs", ref, includeFeatures) { obj ->
            ReadResult.Ready(CoreSleepProvenance.parseEpochsObjectStrict(obj))
        }

    internal suspend fun sleepEpochsAsync(ref: NightRef, includeFeatures: Boolean): ReadResult<CoreSleepEpochs.Response> =
        withContext(Dispatchers.IO) { sleepEpochsResult(ref, includeFeatures) }

    internal fun sleepEpochs(ref: NightRef, includeFeatures: Boolean): CoreSleepEpochs.Response? =
        sleepEpochsResult(ref, includeFeatures).valueOrNull()

    /**
     * Request-scoped sleep detail read (`DC-DUR-074`, `DC-DUR-075`).
     * Splits invalid [NightRef] ([CoreStoreError.Invalid]) from unavailable runtime ([CoreStoreError.Unavailable])
     * explicitly before JNI dispatch.
     */
    internal fun <T> readSleepResult(
        op: String,
        ref: NightRef,
        features: Boolean = false,
        parse: (JSONObject) -> ReadResult<T>,
    ): ReadResult<T> {
        if (!ref.valid) {
            return CoreJniReply.fail(
                error = CoreStoreError.Invalid,
                op = op,
                wireCode = "invalidNightRef",
                cause = "Invalid NightRef for ${ref.logicalDay}",
            )
        }
        if (!CoreRuntime.available) {
            return CoreJniReply.fail(
                error = CoreStoreError.Unavailable,
                op = op,
                wireCode = "unavailable",
                cause = "CoreRuntime unavailable",
            )
        }
        val args = JSONObject().put("day", ref.logicalDay).put("nightRef", ref.toJson())
        if (features) args.put("features", true)
        return answeredObject(op, { CoreRuntime.call(op, args.toString().asciiJsonForJni()) }, parse)
    }

    fun seriesResult(
        metric: Metric,
        from: String,
        to: String,
        cache: CoreReadCache = CoreReadCache.shared,
    ): ReadResult<List<Point>> {
        if (!CoreRuntime.available) {
            return CoreJniReply.fail(CoreStoreError.Unavailable, op = "read.series", wireCode = "unavailable")
        }
        return CoreJniReply.cachedRead(
            key = CoreReadCache.key("read.series", "${metric.key}:$from..$to"),
            cache = cache,
            estimateBytes = { list -> 128L + list.size * 48L },
            ttlMs = { if (metric == Metric.Effort && includesLogicalToday(to)) TIME_SENSITIVE_DAY_TTL_MS else null },
        ) {
            answeredArray("read.series", { CoreRuntime.readSeries(metric.key, from, to) }) { arr ->
                ReadResult.Ready(parseSeriesArray(arr))
            }
        }
    }

    fun series(metric: Metric, from: String, to: String): List<Point> =
        seriesResult(metric, from, to).valueOrNull().orEmpty()

    /**
     * Today's Effort in the series is the live score, which moves with every heart-rate write while the data
     * revision does not, so a range that ends on today expires on the same 60 s rule as `day()`. The logical
     * day (rolls at 04:00) is the calendar day or the one before it, so a range ending on either counts.
     */
    internal fun includesLogicalToday(to: String): Boolean =
        to >= java.time.LocalDate.parse(CoreReadCache.dayBoundaryProvider()).minusDays(1).toString()

    fun heartRateResult(
        from: Long,
        to: Long,
        cache: CoreReadCache = CoreReadCache.shared,
    ): ReadResult<List<HeartPoint>> {
        if (!CoreRuntime.available) {
            return CoreJniReply.fail(CoreStoreError.Unavailable, op = "read.heartRate", wireCode = "unavailable")
        }
        return CoreJniReply.cachedRead(
            key = CoreReadCache.key("read.heartRate", "$from..$to"),
            cache = cache,
            estimateBytes = { list -> 128L + list.size * 32L },
        ) {
            answeredArray("read.heartRate", { CoreRuntime.readHeartRate(from, to) }) { arr ->
                ReadResult.Ready(parseHeartRateArray(arr))
            }
        }
    }

    fun heartRate(from: Long, to: Long): List<HeartPoint> =
        heartRateResult(from, to).valueOrNull().orEmpty()

    private inline fun <T> answeredObject(
        op: String,
        call: () -> String?,
        parse: (JSONObject) -> ReadResult<T>,
    ): ReadResult<T> = CoreJniReply.decodeObject(op, call, parse)

    private inline fun <T> answeredArray(
        op: String,
        call: () -> String?,
        parse: (JSONArray) -> ReadResult<T>,
    ): ReadResult<T> = CoreJniReply.decodeArray(op, call, parse)

    // The core leaves a missing value out of the document rather than writing null; both read as null here.
    private fun JSONObject.double(key: String): Double? = if (has(key) && !isNull(key)) getDouble(key) else null
    private fun JSONObject.int(key: String): Int? = if (has(key) && !isNull(key)) getInt(key) else null
    private fun JSONObject.text(key: String): String? =
        if (has(key) && !isNull(key)) optString(key).takeIf(String::isNotEmpty) else null

    internal fun parseDay(json: String): Day? {
        if (json == "null") return null
        return parseDayObject(JSONObject(json))
    }

    internal fun parseDayObject(o: JSONObject): Day {
        // The days Recovery is compared with could not be told: the confidence and night count then say nothing.
        val chargeInputsUnknown = o.text("chargeInputError") != null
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
            chargeConfidence = if (chargeInputsUnknown) null else o.text("chargeConfidence"),
            chargeBaselineNights = if (chargeInputsUnknown) null else o.int("chargeBaselineNights"),
            feverFlagged = o.optBoolean("feverFlagged", false),
            sleepSettled = o.optBoolean("sleepSettled", false),
            wakeTarget = o.optJSONObject("wakeTarget")?.let { WakeTarget(it.getString("sessionId"), it.getLong("endTs")) },
            nightRef = parseNightRef(o.optJSONObject("nightRef")),
            recoveryBand = o.text("recoveryBand"),
            effortRestingHeartRate = o.optJSONObject("effortRestingHeartRate")?.let(::parseRestingHeartRate),
            effortRefusal = o.text("effortRefusal")?.let { raw -> EffortScore.Refusal.entries.firstOrNull { it.raw == raw } },
            chargeSource = o.text("chargeSource"),
            effortSource = o.text("effortSource"),
            restSource = o.text("restSource"),
            chargeAlsoFrom = o.text("chargeAlsoFrom"),
            effortAlsoFrom = o.text("effortAlsoFrom"),
            restAlsoFrom = o.text("restAlsoFrom"),
            // Left out of the answer when false.
            scoresBeingWorkedOut = o.optBoolean("scoresBeingWorkedOut", false),
            hrvReading = o.optJSONObject("hrvReading")?.let(::parseNightReading),
            restingHrReading = o.optJSONObject("restingHrReading")?.let(::parseNightReading),
            spo2Source = (o.opt("spo2Source") as? String)?.takeIf(String::isNotBlank),
        )
    }

    private fun parseNightReading(o: JSONObject) =
        NightReading(o.text("source"), o.int("minutes"), o.getInt("minutesNeeded"), o.text("missing"))

    internal fun parseRestingHeartRate(o: JSONObject) = RestingHeartRate(
        o.getDouble("bpm"), o.getString("source"), o.getInt("nights"), o.getString("firstNight"), o.getString("lastNight"),
    )

    internal fun parseNight(o: JSONObject): Night {
        val stages = o.getJSONArray("stages").let { s ->
            (0 until s.length()).map { j ->
                val st = s.getJSONObject(j)
                Night.Stage(st.getString("stage"), st.getLong("start"), st.getLong("end"))
            }
        }
        val minutes = o.optJSONObject("minutes")?.let { m ->
            listOf("wake", "light", "deep", "rem").associateWith { m.optDouble(it, 0.0) }
        }
        val actionBlocks = o.optJSONArray("actionBlocks")?.let { blocks ->
            List(blocks.length()) { j ->
                val row = blocks.getJSONObject(j)
                SleepBlock(row.getLong("detectedStartTs"), row.getLong("startTs"), row.getLong("endTs"))
            }
        }.orEmpty()
        return Night(
            o.getLong("startTs"), o.getLong("endTs"), o.double("efficiency"), o.int("restingHr"), o.double("hrv"),
            o.getBoolean("edited"), stages, minutes, parseNightRef(o.optJSONObject("nightRef")), actionBlocks,
            dayIso = o.optString("dayIso"),
            unstagedMinutes = o.optDouble("unstagedMinutes", 0.0),
            unstagedAsleepMinutes = o.optDouble("unstagedAsleepMinutes", 0.0),
            settled = o.optBoolean("settled", false),
        )
    }

    internal fun parseNights(json: String): List<Night> = parseNightsArray(JSONArray(json))

    internal fun parseNightsArray(a: JSONArray): List<Night> =
        (0 until a.length()).map { i -> parseNight(a.getJSONObject(i)) }

    internal fun parseNightOfDay(json: String): NightOfDay = parseNightOfDayObject(JSONObject(json))

    internal fun parseNightOfDayObject(o: JSONObject): NightOfDay {
        fun lowest(key: String) = o.optJSONObject(key)?.let { LowestHeartRate(it.getDouble("bpm"), it.getLong("at")) }
        fun figures(key: String) = o.optJSONObject(key)?.let { f ->
            NightFigures(
                f.getString("dayIso"),
                f.double("asleepMinutes"), f.double("deepMinutes"), f.double("remMinutes"), f.double("lightMinutes"),
                f.double("awakeMinutes"), f.int("restingHr"), f.double("hrv"),
                f.optJSONObject("lowestHeartRate")?.let { LowestHeartRate(it.getDouble("bpm"), it.getLong("at")) },
                f.getBoolean("hasHours"), f.optString("source").takeIf { it.isNotEmpty() },
            )
        }
        return NightOfDay(
            o.optJSONObject("night")?.let(::parseNight), o.optJSONObject("nightBefore")?.let(::parseNight),
            lowest("lowestHeartRate"), figures("figures"), figures("figuresBefore"),
        )
    }

    internal fun parseNaps(json: String): List<Nap> = parseNapsArray(JSONArray(json))

    internal fun parseNapsArray(a: JSONArray): List<Nap> =
        (0 until a.length()).map { i ->
            a.getJSONObject(i).let {
                val asleep = it.getDouble("asleepMinutes")
                Nap(
                    it.getLong("startTs"), it.getLong("endTs"), asleep, parseNightRef(it.optJSONObject("nightRef")),
                    measured = it.optBoolean("measured", true),
                    countedMinutes = it.optDouble("countedMinutes", asleep),
                )
            }
        }

    internal fun parseSeries(json: String): List<Point> = parseSeriesArray(JSONArray(json))

    internal fun parseSeriesArray(a: JSONArray): List<Point> =
        (0 until a.length()).map { i ->
            a.getJSONObject(i).let {
                Point(
                    it.getString("day"), it.getDouble("value"), it.text("stepSource"),
                    isOpen = it.optBoolean("isOpen", false), source = it.text("source"),
                    alsoFrom = it.text("alsoFrom"), device = it.text("device"),
                    isBeingWorkedOut = it.optBoolean("isBeingWorkedOut", false),
                )
            }
        }

    internal fun parseHeartRate(json: String): List<HeartPoint> = parseHeartRateArray(JSONArray(json))

    internal fun parseHeartRateArray(a: JSONArray): List<HeartPoint> =
        (0 until a.length()).map { i -> a.getJSONObject(i).let { HeartPoint(it.getLong("ts"), it.getDouble("bpm")) } }
}
