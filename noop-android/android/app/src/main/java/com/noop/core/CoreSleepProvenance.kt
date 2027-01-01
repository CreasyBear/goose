package com.noop.core

import com.noop.analytics.SleepAbComparison
import com.noop.analytics.SleepBandVeto
import com.noop.analytics.SleepClockSource
import com.noop.analytics.SleepNapCandidate
import com.noop.analytics.SleepProvenance
import com.noop.analytics.SleepProvenanceState
import com.noop.analytics.SleepRegularity
import com.noop.analytics.SleepStreamCoverage
import org.json.JSONArray
import org.json.JSONObject

/** Columnar per-epoch read model returned by `read.sleepEpochs`. */
object CoreSleepEpochs {
    data class Night(
        val startTs: Long,
        val endTs: Long,
        val epochS: Int,
        val n: Int,
        val source: String,
        val method: String?,
        val engine: Int?,
        val state: String,
        val sidecar: String,
        val stage: List<Int>,
        val kind: List<Int>,
        val confQ: List<Int>,
        val motion: List<Double?>?,
        val band: List<Int?>?,
        val hr: List<Double?>?,
        val rsa: List<Double?>?,
        val skinC: List<Double?>?,
    )

    data class Response(val day: String, val nights: List<Night>)
}

/**
 * Read-only JNI bridge for W5.3 sleep provenance, epoch tracks, regularity, A/B compare, and nap candidates (#67).
 * Returns null when `CoreRuntime.available == false` or on RPC failure; distinguishes failed call from empty result.
 */
object CoreSleepProvenance {
    fun provenanceForDayResult(day: String): ReadResult<SleepProvenance> {
        val payload = JSONObject().put("day", day).toString()
        return CoreJniReply.decodeObject(
            op = "read.sleepProvenance",
            call = { CoreRuntime.call("read.sleepProvenance", payload) },
        ) { o ->
            ReadResult.Ready(parseProvenanceObjectStrict(o))
        }
    }

    fun provenanceForDay(day: String): SleepProvenance? = provenanceForDayResult(day).valueOrNull()

    fun provenanceRangeResult(from: String, to: String): ReadResult<List<SleepProvenance>> {
        val payload = JSONObject().put("from", from).put("to", to).toString()
        return CoreJniReply.decodeArray(
            op = "read.sleepProvenanceRange",
            call = { CoreRuntime.call("read.sleepProvenanceRange", payload) },
        ) { arr ->
            ReadResult.Ready((0 until arr.length()).map { parseProvenanceObjectStrict(arr.getJSONObject(it)) })
        }
    }

    fun provenanceRange(from: String, to: String): List<SleepProvenance>? = provenanceRangeResult(from, to).valueOrNull()

    fun epochsForDayResult(
        day: String,
        includeFeatures: Boolean = false,
        startTs: Long? = null,
    ): ReadResult<CoreSleepEpochs.Response> {
        val args = JSONObject().put("day", day).put("features", if (includeFeatures) 1 else 0)
        if (startTs != null) args.put("start", startTs)
        val payload = args.toString()
        return CoreJniReply.decodeObject(
            op = "read.sleepEpochs",
            call = { CoreRuntime.call("read.sleepEpochs", payload) },
        ) { o ->
            ReadResult.Ready(parseEpochsObjectStrict(o))
        }
    }

    fun epochsForDay(day: String, includeFeatures: Boolean = false, startTs: Long? = null): CoreSleepEpochs.Response? =
        epochsForDayResult(day, includeFeatures, startTs).valueOrNull()

    fun regularityForDayResult(day: String, windowDays: Int = 7): ReadResult<SleepRegularity> {
        val args = JSONObject().put("day", day).put("window", windowDays).toString()
        return CoreJniReply.decodeObject(
            op = "read.sleepRegularity",
            call = { CoreRuntime.call("read.sleepRegularity", args) },
        ) { o ->
            ReadResult.Ready(parseRegularityObject(o))
        }
    }

    fun regularityForDay(day: String, windowDays: Int = 7): SleepRegularity? =
        regularityForDayResult(day, windowDays).valueOrNull()

    fun abCompareForDayResult(day: String, methods: List<String> = emptyList()): ReadResult<SleepAbComparison> {
        val args = JSONObject().put("day", day)
        if (methods.isNotEmpty()) args.put("methods", JSONArray(methods))
        val payload = args.toString()
        return CoreJniReply.decodeObject(
            op = "read.sleepAbCompare",
            call = { CoreRuntime.call("read.sleepAbCompare", payload) },
        ) { o ->
            ReadResult.Ready(parseAbComparisonObjectStrict(o))
        }
    }

    fun abCompareForDay(day: String, methods: List<String> = emptyList()): SleepAbComparison? =
        abCompareForDayResult(day, methods).valueOrNull()

    fun napCandidatesForDayResult(
        day: String,
        dismissedIds: List<String> = emptyList(),
    ): ReadResult<List<SleepNapCandidate>> {
        val args = JSONObject().put("day", day).put("dismissed", JSONArray(dismissedIds)).toString()
        return CoreJniReply.decodeObject(
            op = "read.sleepNapCandidates",
            call = { CoreRuntime.call("read.sleepNapCandidates", args) },
        ) { o ->
            ReadResult.Ready(parseNapCandidatesObjectStrict(o))
        }
    }

    fun napCandidatesForDay(day: String, dismissedIds: List<String> = emptyList()): List<SleepNapCandidate>? =
        napCandidatesForDayResult(day, dismissedIds).valueOrNull()

    internal fun parseProvenance(json: String): SleepProvenance? = runCatching {
        if (json == "null" || json.isBlank()) return null
        val o = JSONObject(json)
        if (o.has("error")) return null
        parseProvenanceObjectStrict(o)
    }.getOrNull()

    internal fun parseProvenanceList(json: String): List<SleepProvenance>? = runCatching {
        val arr = JSONArray(json)
        (0 until arr.length()).map { parseProvenanceObjectStrict(arr.getJSONObject(it)) }
    }.getOrNull()

    internal fun parseEpochsResponse(json: String): CoreSleepEpochs.Response? = runCatching {
        val o = JSONObject(json)
        if (o.has("error")) return null
        parseEpochsObjectStrict(o)
    }.getOrNull()

    internal fun parseEpochsObjectStrict(o: JSONObject): CoreSleepEpochs.Response {
        val day = o.getString("day")
        val arr = o.getJSONArray("nights")
        val nights = (0 until arr.length()).map { idx ->
            val nObj = arr.getJSONObject(idx)
            CoreSleepEpochs.Night(
                startTs = nObj.getLong("startTs"),
                endTs = nObj.getLong("endTs"),
                epochS = nObj.getInt("epochS"),
                n = nObj.getInt("n"),
                source = nObj.getString("source"),
                method = optStr(nObj, "method"),
                engine = optInt(nObj, "engine"),
                state = nObj.getString("state"),
                sidecar = nObj.getString("sidecar"),
                stage = intList(nObj.getJSONArray("stage")),
                kind = intList(nObj.getJSONArray("kind")),
                confQ = intList(nObj.getJSONArray("confQ")),
                motion = nullableDoubleList(nObj, "motion"),
                band = nullableIntList(nObj, "band"),
                hr = nullableDoubleList(nObj, "hr"),
                rsa = nullableDoubleList(nObj, "rsa"),
                skinC = nullableDoubleList(nObj, "skinC"),
            ).also { night ->
                require(night.epochS == 30 && night.endTs > night.startTs && night.n > 0)
                require(night.n.toLong() == (night.endTs - night.startTs + 29L) / 30L)
                require(night.stage.size == night.n && night.kind.size == night.n && night.confQ.size == night.n)
                require(listOf(night.motion, night.band, night.hr, night.rsa, night.skinC).all { it == null || it.size == night.n })
            }
        }
        return CoreSleepEpochs.Response(day, nights)
    }

    internal fun parseRegularity(json: String): SleepRegularity? = runCatching {
        val o = JSONObject(json)
        if (o.has("error")) return null
        parseRegularityObject(o)
    }.getOrNull()

    internal fun parseAbComparison(json: String): SleepAbComparison? = runCatching {
        val o = JSONObject(json)
        if (o.has("error")) return null
        parseAbComparisonObjectStrict(o)
    }.getOrNull()

    private fun parseAbComparisonObjectStrict(o: JSONObject): SleepAbComparison {
        val ref = o.optJSONObject("reference")?.let(::parseArm)
        val armsArr = o.getJSONArray("arms")
        val arms = (0 until armsArr.length()).map { parseArm(armsArr.getJSONObject(it)) }
        val delArr = o.getJSONArray("deltas")
        val deltas = (0 until delArr.length()).map { i ->
            val d = delArr.getJSONObject(i)
            SleepAbComparison.Delta(
                method = d.getString("method"),
                tstMin = d.optDouble("tstMin", 0.0),
                deepMin = d.optDouble("deepMin", 0.0),
                remMin = d.optDouble("remMin", 0.0),
                lightMin = d.optDouble("lightMin", 0.0),
                wakeMin = d.optDouble("wakeMin", 0.0),
                unscoredMin = d.optDouble("unscoredMin", 0.0),
                onsetMin = optDbl(d, "onsetMin"),
                finalWakeMin = optDbl(d, "finalWakeMin"),
            )
        }
        return SleepAbComparison(o.getString("day"), o.optString("state", "ok"), ref, arms, deltas)
    }

    internal fun parseNapCandidates(json: String): List<SleepNapCandidate>? = runCatching {
        val o = JSONObject(json)
        if (o.has("error")) return null
        parseNapCandidatesObjectStrict(o)
    }.getOrNull()

    private fun parseNapCandidatesObjectStrict(o: JSONObject): List<SleepNapCandidate> {
        val arr = o.getJSONArray("candidates")
        return (0 until arr.length()).map { i ->
            val c = arr.getJSONObject(i)
            SleepNapCandidate(
                id = c.getString("id"),
                start = c.getLong("start"),
                end = c.getLong("end"),
                meanHr = optInt(c, "meanHr"),
                order = c.optDouble("order", 0.0),
                state = SleepNapCandidate.State.fromWire(c.optString("state", "pending")),
                heartRatePercent = optInt(c, "heartRatePercent"),
                meanHrMissing = c.optString("meanHrMissing").takeIf { !c.isNull("meanHrMissing") && it.isNotEmpty() },
            )
        }
    }

    internal fun parseProvenanceObjectStrict(o: JSONObject): SleepProvenance {
        val cov = o.optJSONObject("coverage")?.let { c ->
            SleepStreamCoverage(
                expectedSeconds = c.optInt("expectedSeconds", 0),
                hrSeconds = c.optInt("hrSeconds", 0),
                gravitySeconds = c.optInt("gravitySeconds", 0),
                rrSeconds = c.optInt("rrSeconds", 0),
                skinTempSeconds = c.optInt("skinTempSeconds", 0),
                bandSeconds = c.optInt("bandSeconds", 0),
            )
        }
        val reg = o.optJSONObject("regularity")?.let(::parseRegularityObject)
        val ch = o.optJSONObject("challenger")?.let(::parseArm)
        return SleepProvenance(
            day = o.getString("day"),
            state = SleepProvenanceState.fromWire(o.optString("state", "none")),
            originCode = o.optInt("originCode", 1),
            method = optStr(o, "method"),
            engine = optInt(o, "engine"),
            startTs = optLong(o, "startTs"),
            endTs = optLong(o, "endTs"),
            fragments = o.optInt("fragments", 0),
            coverage = cov,
            flagsMask = o.optInt("flagsMask", 0),
            excludedOffWrist = o.optInt("excludedOffWrist", 0),
            excludedHrFlag = o.optInt("excludedHrFlag", 0),
            excludedRrOvercount = o.optInt("excludedRrOvercount", 0),
            excludedOnWrist = o.optInt("excludedOnWrist", 0),
            excludedRrCount = optInt(o, "excludedRrCount"),
            excludedEpochUnion = optInt(o, "excludedEpochUnion"),
            epochsScored = o.optInt("epochsScored", 0),
            epochsUnscored = o.optInt("epochsUnscored", 0),
            epochsUnsure = o.optInt("epochsUnsure", 0),
            confidenceBasis = o.optInt("confidenceBasis", 0),
            meanConfidenceQ = optInt(o, "meanConfidenceQ"),
            clock = SleepClockSource.fromCode(o.optInt("clock", 0)),
            clockOffsetS = o.optInt("clockOffsetS", 0),
            bandVeto = SleepBandVeto.fromCode(o.optInt("bandVeto", 0)),
            detectorStartTs = optLong(o, "detectorStartTs"),
            detectorEndTs = optLong(o, "detectorEndTs"),
            regularity = reg,
            challenger = ch,
        )
    }

    private fun parseRegularityObject(o: JSONObject): SleepRegularity = SleepRegularity(
        sri = optDbl(o, "sri"),
        matchedPairs = o.optInt("matchedPairs", 0),
        dayPairs = o.optInt("dayPairs", 0),
        midsleepMin = optInt(o, "midsleepMin"),
        midsleepMeanMin = optInt(o, "midsleepMeanMin"),
        midsleepSdMin = optDbl(o, "midsleepSdMin"),
        nightsUsed = o.optInt("nightsUsed", 0),
    )

    private fun parseArm(o: JSONObject): SleepAbComparison.Arm = SleepAbComparison.Arm(
        method = o.optString("method", ""),
        tstMin = o.optDouble("tstMin", 0.0),
        deepMin = o.optDouble("deepMin", 0.0),
        remMin = o.optDouble("remMin", 0.0),
        lightMin = o.optDouble("lightMin", 0.0),
        wakeMin = o.optDouble("wakeMin", 0.0),
        unscoredMin = o.optDouble("unscoredMin", 0.0),
        onsetTs = optLong(o, "onsetTs"),
        finalWakeTs = optLong(o, "finalWakeTs"),
    )

    private fun optStr(o: JSONObject, k: String): String? =
        if (o.has(k) && !o.isNull(k)) o.optString(k).takeIf { it.isNotEmpty() } else null

    private fun optInt(o: JSONObject, k: String): Int? =
        if (o.has(k) && !o.isNull(k)) o.optInt(k) else null

    private fun optLong(o: JSONObject, k: String): Long? =
        if (o.has(k) && !o.isNull(k)) o.optLong(k) else null

    private fun optDbl(o: JSONObject, k: String): Double? =
        if (o.has(k) && !o.isNull(k)) o.optDouble(k).takeIf { it.isFinite() } else null

    private fun intList(arr: JSONArray): List<Int> =
        (0 until arr.length()).map { arr.getInt(it) }

    private fun nullableIntList(o: JSONObject, k: String): List<Int?>? {
        if (!o.has(k) || o.isNull(k)) return null
        val arr = o.getJSONArray(k)
        return (0 until arr.length()).map { if (arr.isNull(it)) null else arr.getInt(it) }
    }

    private fun nullableDoubleList(o: JSONObject, k: String): List<Double?>? {
        if (!o.has(k) || o.isNull(k)) return null
        val arr = o.getJSONArray(k)
        return (0 until arr.length()).map {
            if (arr.isNull(it)) null else arr.getDouble(it).also { d -> require(d.isFinite()) }
        }
    }
}
