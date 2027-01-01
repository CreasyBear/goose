package com.noop.core

import android.util.Log
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Typed Kotlin bridge for the two Wave-2A `goose.*` spacetime ops in `Packages/NoopCoreJNI/Sources/NoopCore/CoreGoose.swift`:
 * - `goose.spacetimeMicro`
 * - `goose.phaseLock`
 *
 * Every entry point is `suspend` and crosses into [Dispatchers.IO] itself around its `CoreRuntime.call` site,
 * matching [CoreGoose] and `tools/perf/p07_main_thread.py`. Lives in `com.noop.core` with zero imports from `com.noop.ui`.
 */
object CoreGooseSpacetime {
    const val SPACETIME_MICRO = "goose.spacetimeMicro"
    const val PHASE_LOCK = "goose.phaseLock"

    private const val TAG = "CoreGooseSpacetime"

    /** Whether the native core is loaded or a unit-test seam is installed. */
    val available: Boolean
        get() = callSeam != null || CoreRuntime.available

    @Volatile
    internal var callSeam: ((op: String, args: String) -> String?)? = null

    suspend fun spacetimeMicro(input: SpacetimeMicroArgs): SpacetimeMicroWire = withContext(Dispatchers.IO) {
        timed(SPACETIME_MICRO, { encode(input) }, { CoreRuntime.call(SPACETIME_MICRO, it) }) { decodeSpacetimeMicro(it) }
    }

    suspend fun phaseLock(input: PhaseLockArgs): PhaseLockWire = withContext(Dispatchers.IO) {
        timed(PHASE_LOCK, { encode(input) }, { CoreRuntime.call(PHASE_LOCK, it) }) { decodePhaseLock(it) }
    }

    private inline fun <T> timed(
        op: String,
        encode: () -> JSONObject,
        call: (args: String) -> String?,
        decode: (JSONObject) -> T,
    ): T {
        if (!available) throw CoreGooseException("$op: native core unavailable")
        val t0 = System.nanoTime()
        val args = encode().toString()
        val t1 = System.nanoTime()
        val seam = callSeam
        val raw = (if (seam != null) seam(op, args) else call(args)) ?: throw CoreGooseException("$op: no answer")
        val t2 = System.nanoTime()
        val root = try {
            JSONObject(raw)
        } catch (e: Exception) {
            throw CoreGooseException("$op: answer is not JSON (${e.message})")
        }
        root.optString("error").takeIf { root.has("error") }?.let { throw CoreGooseException("$op: $it") }
        val out = try {
            decode(root)
        } catch (e: Exception) {
            throw CoreGooseException("$op: undecodable answer (${e.message})")
        }
        val t3 = System.nanoTime()
        Log.i(
            TAG,
            "$op args=${args.length}B encode=${ms(t1 - t0)}ms call=${ms(t2 - t1)}ms answer=${raw.length}B " +
                "decode=${ms(t3 - t2)}ms",
        )
        return out
    }

    private fun ms(nanos: Long): String = String.format(Locale.US, "%.3f", nanos / 1e6)

    // ---- Wire DTOs matching CoreGoose.swift ----

    enum class MicroStageWire(val wire: String) {
        DEEP("deep"),
        REM("rem"),
        LIGHT("light"),
        AWAKE("awake"),
        UNKNOWN("unknown"),
        ;

        companion object {
            fun fromWire(raw: String?): MicroStageWire =
                entries.firstOrNull { it.wire.equals(raw, ignoreCase = true) } ?: UNKNOWN
        }
    }

    enum class PhaseLockTriggerWire(val wire: String) {
        CHRONO("CHRONO"),
        SLEEP_ONSET("SLEEP_ONSET"),
        DINNER("DINNER"),
        LAST_CAFFEINE("LAST_CAF"),
        HR_NADIR("HR_NADIR"),
        ;

        companion object {
            fun fromWire(raw: String?): PhaseLockTriggerWire =
                entries.firstOrNull { it.wire.equals(raw, ignoreCase = true) } ?: SLEEP_ONSET
        }
    }

    data class RawRrArg(val epochSec: Double, val rrMs: Double)
    data class RawHrArg(val epochSec: Long, val bpm: Double)
    data class MicroSleepEpochWire(val offsetSec: Double, val durationSec: Double, val stage: MicroStageWire)
    data class MicroClearanceWire(
        val label: String,
        val unit: String,
        val samples: List<Double>,
        val isAlcohol: Boolean = false,
    )

    data class TraceInputArg(
        val title: String? = null,
        val subtitle: String? = null,
        val windowStartSec: Long,
        val windowDurationSec: Double? = null,
        val rawRr: List<RawRrArg>? = null,
        val rawHr: List<RawHrArg>? = null,
        val epochs: List<MicroSleepEpochWire>? = null,
        val clearance: MicroClearanceWire? = null,
        val isDemo: Boolean? = null,
    )

    data class SpacetimeMicroArgs(
        val demo: Boolean? = null,
        val windowStartSec: Long,
        val windowDurationSec: Double? = null,
        val title: String? = null,
        val subtitle: String? = null,
        val rawRr: List<RawRrArg>? = null,
        val rawHr: List<RawHrArg>? = null,
        val epochs: List<MicroSleepEpochWire>? = null,
        val clearance: MicroClearanceWire? = null,
        val compare: TraceInputArg? = null,
        val offsetSec: Double? = null,
        val scheduleDurationSec: Double? = null,
        val doses: List<CoreGooseWire.DoseRecord>? = null,
        val mealEpochsSec: List<Long>? = null,
    )

    data class MicroRrBeatWire(val offsetSec: Double, val rrMs: Double, val deltaLogRr: Double)
    data class MicroSignalGapWire(val startOffsetSec: Double, val endOffsetSec: Double)

    data class MicroNightTraceWire(
        val title: String,
        val subtitle: String,
        val windowStartSec: Long,
        val windowDurationSec: Double,
        val beats: List<MicroRrBeatWire>,
        val gaps: List<MicroSignalGapWire>,
        val epochs: List<MicroSleepEpochWire>,
        val hrPerMin: List<Double?>,
        val clearance: MicroClearanceWire?,
        val summaryRmssdMs: Double?,
        val isDemo: Boolean,
    )

    data class MicroContactPrintWire(
        val epochSec: Long,
        val offsetSec: Double,
        val stage: MicroStageWire,
        val primaryHrBpm: Double?,
        val compareHrBpm: Double?,
        val primaryRmssdMs: Double?,
        val compareRmssdMs: Double?,
        val primaryLoad: Double?,
        val primaryLoadLabel: String?,
        val primaryLoadUnit: String?,
        val compareLoad: Double?,
        val compareLoadLabel: String?,
        val compareLoadUnit: String?,
        val isNoSignalGap: Boolean,
    )

    data class PhaseEngineBeatEventWire(
        val delaySec: Double,
        val isPrimary: Boolean,
        val rrMs: Double,
    )

    data class SpacetimeMicroWire(
        val primary: MicroNightTraceWire,
        val compare: MicroNightTraceWire?,
        val contactPrint: MicroContactPrintWire?,
        val phaseSchedule: List<PhaseEngineBeatEventWire>?,
    )

    data class PhaseLockNightArg(
        val dayIso: String,
        val triggerEpochs: Map<PhaseLockTriggerWire, Long>,
        val restingHrBpm: Double? = null,
        val hrvMs: Double? = null,
        val sleepMinutes: Double? = null,
        val nadirEpochSec: Long? = null,
        val hrEpochs: List<Long>,
        val hrBpms: List<Double>,
    )

    data class PhaseLockArgs(
        val trigger: PhaseLockTriggerWire? = null,
        val nights: List<PhaseLockNightArg>? = null,
        val isSummaryAnchor: Boolean? = null,
        val trendsInputs: CoreGooseWire.TrendsInputs? = null,
        val days: Int? = null,
        val todayInputs: CoreGooseWire.TodayInputs? = null,
        val doses: List<CoreGooseWire.DoseRecord>? = null,
        val mealEpochsSec: List<Long>? = null,
        val zone: CoreGooseWire.ZoneRecord? = null,
    )

    data class PhaseLockWire(
        val trigger: PhaseLockTriggerWire,
        val historicalCurves: List<FloatArray>,
        val latestCurve: FloatArray,
        val latestNadirRelMin: Int?,
        val medianNadirRelMin: Int?,
        val nadirDeltaMin: Int?,
        val latestNadirBpm: Double?,
        val validNightCount: Int,
        val totalNightCount: Int,
        val isSummaryAnchor: Boolean,
        val minBpm: Float,
        val maxBpm: Float,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is PhaseLockWire) return false
            return trigger == other.trigger &&
                historicalCurves.size == other.historicalCurves.size &&
                historicalCurves.indices.all { historicalCurves[it].contentEquals(other.historicalCurves[it]) } &&
                latestCurve.contentEquals(other.latestCurve) &&
                latestNadirRelMin == other.latestNadirRelMin &&
                medianNadirRelMin == other.medianNadirRelMin &&
                nadirDeltaMin == other.nadirDeltaMin &&
                latestNadirBpm == other.latestNadirBpm &&
                validNightCount == other.validNightCount &&
                totalNightCount == other.totalNightCount &&
                isSummaryAnchor == other.isSummaryAnchor &&
                minBpm == other.minBpm &&
                maxBpm == other.maxBpm
        }

        override fun hashCode(): Int {
            var h = trigger.hashCode()
            h = 31 * h + historicalCurves.size
            h = 31 * h + latestCurve.contentHashCode()
            h = 31 * h + validNightCount
            h = 31 * h + totalNightCount
            return h
        }
    }

    // ---- Encoders ----

    fun encode(a: SpacetimeMicroArgs): JSONObject = JSONObject()
        .putIf("demo", a.demo)
        .put("windowStartSec", a.windowStartSec)
        .optNum("windowDurationSec", a.windowDurationSec)
        .putIf("title", a.title)
        .putIf("subtitle", a.subtitle)
        .putIf("rawRr", a.rawRr?.let { JSONArray(it.map { r -> JSONObject().num("epochSec", r.epochSec).num("rrMs", r.rrMs) }) })
        .putIf("rawHr", a.rawHr?.let { JSONArray(it.map { h -> JSONObject().put("epochSec", h.epochSec).num("bpm", h.bpm) }) })
        .putIf("epochs", a.epochs?.let { JSONArray(it.map(::encodeEpoch)) })
        .putIf("clearance", a.clearance?.let(::encodeClearance))
        .putIf("compare", a.compare?.let(::encodeTraceInput))
        .optNum("offsetSec", a.offsetSec)
        .optNum("scheduleDurationSec", a.scheduleDurationSec)
        .putIf("doses", a.doses?.let { JSONArray(it.map(CoreGooseWire::encode)) })
        .putIf("mealEpochsSec", a.mealEpochsSec?.let { JSONArray(it) })

    private fun encodeTraceInput(t: TraceInputArg): JSONObject = JSONObject()
        .putIf("title", t.title)
        .putIf("subtitle", t.subtitle)
        .put("windowStartSec", t.windowStartSec)
        .optNum("windowDurationSec", t.windowDurationSec)
        .putIf("rawRr", t.rawRr?.let { JSONArray(it.map { r -> JSONObject().num("epochSec", r.epochSec).num("rrMs", r.rrMs) }) })
        .putIf("rawHr", t.rawHr?.let { JSONArray(it.map { h -> JSONObject().put("epochSec", h.epochSec).num("bpm", h.bpm) }) })
        .putIf("epochs", t.epochs?.let { JSONArray(it.map(::encodeEpoch)) })
        .putIf("clearance", t.clearance?.let(::encodeClearance))
        .putIf("isDemo", t.isDemo)

    private fun encodeEpoch(e: MicroSleepEpochWire): JSONObject = JSONObject()
        .num("offsetSec", e.offsetSec)
        .num("durationSec", e.durationSec)
        .put("stage", e.stage.wire)

    private fun encodeClearance(c: MicroClearanceWire): JSONObject = JSONObject()
        .put("label", c.label)
        .put("unit", c.unit)
        .put("samples", JSONArray(c.samples.map(::numberValue)))
        .put("isAlcohol", c.isAlcohol)

    fun encode(a: PhaseLockArgs): JSONObject = JSONObject()
        .putIf("trigger", a.trigger?.wire)
        .putIf("nights", a.nights?.let { JSONArray(it.map(::encodePhaseNight)) })
        .putIf("isSummaryAnchor", a.isSummaryAnchor)
        .putIf("trendsInputs", a.trendsInputs?.let(CoreGooseWire::encode))
        .putIf("days", a.days)
        .putIf("todayInputs", a.todayInputs?.let(CoreGooseWire::encode))
        .putIf("doses", a.doses?.let { JSONArray(it.map(CoreGooseWire::encode)) })
        .putIf("mealEpochsSec", a.mealEpochsSec?.let { JSONArray(it) })
        .putIf("zone", a.zone?.let(CoreGooseWire::encode))

    private fun encodePhaseNight(n: PhaseLockNightArg): JSONObject {
        val triggers = JSONObject()
        n.triggerEpochs.forEach { (k, v) -> triggers.put(k.wire, v) }
        return JSONObject()
            .put("dayIso", n.dayIso)
            .put("triggerEpochs", triggers)
            .optNum("restingHrBpm", n.restingHrBpm)
            .optNum("hrvMs", n.hrvMs)
            .optNum("sleepMinutes", n.sleepMinutes)
            .putIf("nadirEpochSec", n.nadirEpochSec)
            .put("hrEpochs", JSONArray(n.hrEpochs))
            .put("hrBpms", JSONArray(n.hrBpms.map(::numberValue)))
    }

    fun encode(w: SpacetimeMicroWire): JSONObject = JSONObject()
        .put("primary", encodeMicroTrace(w.primary))
        .putIf("compare", w.compare?.let(::encodeMicroTrace))
        .putIf("contactPrint", w.contactPrint?.let(::encodeContactPrint))
        .putIf("phaseSchedule", w.phaseSchedule?.let {
            JSONArray(it.map { b -> JSONObject().num("delaySec", b.delaySec).put("isPrimary", b.isPrimary).num("rrMs", b.rrMs) })
        })

    private fun encodeMicroTrace(t: MicroNightTraceWire): JSONObject = JSONObject()
        .put("title", t.title)
        .put("subtitle", t.subtitle)
        .put("windowStartSec", t.windowStartSec)
        .num("windowDurationSec", t.windowDurationSec)
        .put("beats", JSONArray(t.beats.map { JSONObject().num("offsetSec", it.offsetSec).num("rrMs", it.rrMs).num("deltaLogRr", it.deltaLogRr) }))
        .put("gaps", JSONArray(t.gaps.map { JSONObject().num("startOffsetSec", it.startOffsetSec).num("endOffsetSec", it.endOffsetSec) }))
        .put("epochs", JSONArray(t.epochs.map(::encodeEpoch)))
        .put("hrPerMin", JSONArray(t.hrPerMin.map { v -> v?.let(::numberValue) ?: JSONObject.NULL }))
        .putIf("clearance", t.clearance?.let(::encodeClearance))
        .optNum("summaryRmssdMs", t.summaryRmssdMs)
        .put("isDemo", t.isDemo)

    private fun encodeContactPrint(c: MicroContactPrintWire): JSONObject = JSONObject()
        .put("epochSec", c.epochSec)
        .num("offsetSec", c.offsetSec)
        .put("stage", c.stage.wire)
        .optNum("primaryHrBpm", c.primaryHrBpm)
        .optNum("compareHrBpm", c.compareHrBpm)
        .optNum("primaryRmssdMs", c.primaryRmssdMs)
        .optNum("compareRmssdMs", c.compareRmssdMs)
        .optNum("primaryLoad", c.primaryLoad)
        .putIf("primaryLoadLabel", c.primaryLoadLabel)
        .putIf("primaryLoadUnit", c.primaryLoadUnit)
        .optNum("compareLoad", c.compareLoad)
        .putIf("compareLoadLabel", c.compareLoadLabel)
        .putIf("compareLoadUnit", c.compareLoadUnit)
        .put("isNoSignalGap", c.isNoSignalGap)

    fun encode(w: PhaseLockWire): JSONObject = JSONObject()
        .put("trigger", w.trigger.wire)
        .put("historicalCurves", JSONArray(w.historicalCurves.map(::encodeFloatArray)))
        .put("latestCurve", encodeFloatArray(w.latestCurve))
        .putIf("latestNadirRelMin", w.latestNadirRelMin)
        .putIf("medianNadirRelMin", w.medianNadirRelMin)
        .putIf("nadirDeltaMin", w.nadirDeltaMin)
        .optNum("latestNadirBpm", w.latestNadirBpm)
        .put("validNightCount", w.validNightCount)
        .put("totalNightCount", w.totalNightCount)
        .put("isSummaryAnchor", w.isSummaryAnchor)
        .num("minBpm", w.minBpm.toDouble())
        .num("maxBpm", w.maxBpm.toDouble())

    private fun encodeFloatArray(arr: FloatArray): JSONArray =
        JSONArray().apply { for (v in arr) put(numberValue(v.toDouble())) }

    // ---- Decoders ----

    fun decodeSpacetimeMicro(o: JSONObject): SpacetimeMicroWire = SpacetimeMicroWire(
        primary = decodeMicroTrace(o.getJSONObject("primary")),
        compare = o.optObj("compare")?.let(::decodeMicroTrace),
        contactPrint = o.optObj("contactPrint")?.let(::decodeContactPrint),
        phaseSchedule = o.optArr("phaseSchedule")?.objects()?.map {
            PhaseEngineBeatEventWire(
                delaySec = it.dbl("delaySec"),
                isPrimary = it.getBoolean("isPrimary"),
                rrMs = it.dbl("rrMs"),
            )
        },
    )

    private fun decodeMicroTrace(o: JSONObject): MicroNightTraceWire = MicroNightTraceWire(
        title = o.getString("title"),
        subtitle = o.getString("subtitle"),
        windowStartSec = o.getLong("windowStartSec"),
        windowDurationSec = o.dbl("windowDurationSec"),
        beats = o.getJSONArray("beats").objects().map {
            MicroRrBeatWire(it.dbl("offsetSec"), it.dbl("rrMs"), it.dbl("deltaLogRr"))
        },
        gaps = o.getJSONArray("gaps").objects().map {
            MicroSignalGapWire(it.dbl("startOffsetSec"), it.dbl("endOffsetSec"))
        },
        epochs = o.getJSONArray("epochs").objects().map {
            MicroSleepEpochWire(it.dbl("offsetSec"), it.dbl("durationSec"), MicroStageWire.fromWire(it.optStr("stage")))
        },
        hrPerMin = o.getJSONArray("hrPerMin").let { arr ->
            List(arr.length()) { idx -> if (arr.isNull(idx)) null else numberOf(arr.get(idx)) }
        },
        clearance = o.optObj("clearance")?.let {
            MicroClearanceWire(
                label = it.getString("label"),
                unit = it.getString("unit"),
                samples = it.getJSONArray("samples").doubles(),
                isAlcohol = it.optBoolean("isAlcohol", false),
            )
        },
        summaryRmssdMs = o.optDbl("summaryRmssdMs"),
        isDemo = o.getBoolean("isDemo"),
    )

    private fun decodeContactPrint(o: JSONObject): MicroContactPrintWire = MicroContactPrintWire(
        epochSec = o.getLong("epochSec"),
        offsetSec = o.dbl("offsetSec"),
        stage = MicroStageWire.fromWire(o.optStr("stage")),
        primaryHrBpm = o.optDbl("primaryHrBpm"),
        compareHrBpm = o.optDbl("compareHrBpm"),
        primaryRmssdMs = o.optDbl("primaryRmssdMs"),
        compareRmssdMs = o.optDbl("compareRmssdMs"),
        primaryLoad = o.optDbl("primaryLoad"),
        primaryLoadLabel = o.optStr("primaryLoadLabel"),
        primaryLoadUnit = o.optStr("primaryLoadUnit"),
        compareLoad = o.optDbl("compareLoad"),
        compareLoadLabel = o.optStr("compareLoadLabel"),
        compareLoadUnit = o.optStr("compareLoadUnit"),
        isNoSignalGap = o.getBoolean("isNoSignalGap"),
    )

    fun decodePhaseLock(o: JSONObject): PhaseLockWire = PhaseLockWire(
        trigger = PhaseLockTriggerWire.fromWire(o.optStr("trigger")),
        historicalCurves = o.getJSONArray("historicalCurves").let { outer ->
            List(outer.length()) { i -> outer.getJSONArray(i).floats() }
        },
        latestCurve = o.getJSONArray("latestCurve").floats(),
        latestNadirRelMin = o.optIntOrNull("latestNadirRelMin"),
        medianNadirRelMin = o.optIntOrNull("medianNadirRelMin"),
        nadirDeltaMin = o.optIntOrNull("nadirDeltaMin"),
        latestNadirBpm = o.optDbl("latestNadirBpm"),
        validNightCount = o.getInt("validNightCount"),
        totalNightCount = o.getInt("totalNightCount"),
        isSummaryAnchor = o.getBoolean("isSummaryAnchor"),
        minBpm = o.dbl("minBpm").toFloat(),
        maxBpm = o.dbl("maxBpm").toFloat(),
    )

    // ---- JSON helpers ----

    private fun numberValue(d: Double): Any = when {
        d.isNaN() -> "NaN"
        d == Double.POSITIVE_INFINITY -> "Infinity"
        d == Double.NEGATIVE_INFINITY -> "-Infinity"
        else -> d
    }

    private fun numberOf(v: Any?): Double = when (v) {
        is Number -> v.toDouble()
        "NaN" -> Double.NaN
        "Infinity" -> Double.POSITIVE_INFINITY
        "-Infinity" -> Double.NEGATIVE_INFINITY
        else -> throw IllegalArgumentException("not a number: $v")
    }

    private fun JSONObject.num(key: String, d: Double): JSONObject = put(key, numberValue(d))
    private fun JSONObject.optNum(key: String, d: Double?): JSONObject = if (d == null) this else num(key, d)
    private fun JSONObject.putIf(key: String, v: Any?): JSONObject = if (v == null) this else put(key, v)
    private fun JSONObject.dbl(key: String): Double = numberOf(get(key))
    private fun JSONObject.optDbl(key: String): Double? = if (!has(key) || isNull(key)) null else numberOf(get(key))
    private fun JSONObject.optStr(key: String): String? = if (!has(key) || isNull(key)) null else getString(key)
    private fun JSONObject.optIntOrNull(key: String): Int? = if (!has(key) || isNull(key)) null else getInt(key)
    private fun JSONObject.optObj(key: String): JSONObject? = if (!has(key) || isNull(key)) null else getJSONObject(key)
    private fun JSONObject.optArr(key: String): JSONArray? = if (!has(key) || isNull(key)) null else getJSONArray(key)
    private fun JSONArray.objects(): List<JSONObject> = List(length()) { getJSONObject(it) }
    private fun JSONArray.doubles(): List<Double> = List(length()) { numberOf(get(it)) }
    private fun JSONArray.floats(): FloatArray = FloatArray(length()) { numberOf(get(it)).toFloat() }
}
