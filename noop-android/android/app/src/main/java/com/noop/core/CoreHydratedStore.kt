package com.noop.core

import com.noop.data.GravitySample
import com.noop.data.GravityWitness
import com.noop.data.HrBucket
import com.noop.data.HrSample
import com.noop.data.HrTimedRow
import com.noop.data.HrWindowStats
import com.noop.data.RrInterval
import com.noop.data.RrTimedRow
import com.noop.data.SkinTempSample
import com.noop.data.SleepStateSampleEntity
import com.noop.data.StepSample
import com.noop.data.WhoopDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Wraps the 8 read-only hydrated SwiftCore `store.*` RPCs (`CoreCall.pureReadOps`) so
 * [com.noop.data.StoreWhoopDao] and [com.noop.data.mg.ClaspAgreementReader] read seamlessly across
 * both hot tables and `coldHourBlock` for >14-day windows.
 *
 * A closed session cannot authorize a hot-only fallback. Injected transports run independently of JNI.
 */
object CoreHydratedStore {

    internal data class ClaspRrRow(
        val ts: Long,
        val rrMs: Int,
        val srcChannel: Int,
        val tsSource: String,
    )

    internal data class HrFingerprint(val count: Int, val maxTs: Long)

    internal data class StepCoverage(val first: Long?, val last: Long?)

    internal data class StorageCounts(
        val hr: Int,
        val rr: Int,
        val skinTemp: Int,
        val steps: Int,
        val sleepState: Int,
        val gravity: Int,
        val coldHourBlock: Int,
    )

    /** Test-only RPC seam for pure-JVM unit tests without native `libNoopCore.so`. */
    @Volatile
    internal var rpcOverride: ((op: String, argsJson: String) -> String?)? = null

    private suspend fun callJson(op: String, args: JSONObject): JSONObject? = withContext(Dispatchers.IO) {
        val seam = rpcOverride
        val raw = if (seam != null) {
            seam(op, args.toString())
        } else {
            // The nullable JVM reader contract also covers devices without the native library.
            if (!CoreRuntime.available) return@withContext null
            StorePort.ensureOpen(OpenRequest()).requireStore()
            CoreRuntime.call(op, args.toString())
        }
        raw?.let(::parseObject)
    }

    internal fun parseObject(raw: String): JSONObject? = runCatching {
        if (raw.isBlank() || raw == "null") return null
        val o = JSONObject(raw)
        if (o.has("error")) return null
        o
    }.getOrNull()

    private fun JSONArray.optNullableInt(index: Int): Int? =
        if (index < length() && !isNull(index)) getInt(index) else null

    private fun JSONArray.optNullableLong(index: Int): Long? =
        if (index < length() && !isNull(index)) getLong(index) else null

    private fun JSONArray.optNullableDouble(index: Int): Double? =
        if (index < length() && !isNull(index)) getDouble(index) else null

    // 1. store.hrSamples
    suspend fun hrSamples(
        deviceId: String,
        from: Long,
        to: Long,
        limit: Int,
        includePpg: Boolean,
    ): List<HrSample>? {
        val obj = callJson(
            "store.hrSamples",
            JSONObject()
                .put("deviceId", deviceId)
                .put("from", from)
                .put("to", to)
                .put("limit", limit)
                .put("includePpg", includePpg),
        ) ?: return null
        return parseHrSamples(deviceId, obj)
    }

    internal fun parseHrSamples(deviceId: String, obj: JSONObject): List<HrSample>? = runCatching {
        val rows = obj.getJSONArray("rows")
        List(rows.length()) { i ->
            val r = rows.getJSONArray(i)
            HrSample(
                deviceId = deviceId,
                ts = r.getLong(0),
                bpm = r.getInt(1),
                synced = r.optInt(2, 0),
            )
        }
    }.getOrNull()

    // 2. store.hrBuckets
    suspend fun hrBuckets(
        deviceId: String,
        from: Long,
        to: Long,
        bucketSeconds: Long,
    ): List<HrBucket>? {
        val obj = callJson(
            "store.hrBuckets",
            JSONObject()
                .put("deviceId", deviceId)
                .put("from", from)
                .put("to", to)
                .put("bucketSeconds", bucketSeconds),
        ) ?: return null
        return parseHrBuckets(obj)
    }

    internal fun parseHrBuckets(obj: JSONObject): List<HrBucket>? = runCatching {
        val rows = obj.getJSONArray("rows")
        List(rows.length()) { i ->
            val r = rows.getJSONArray(i)
            HrBucket(
                bucket = r.getLong(0),
                avgBpm = r.getDouble(1),
                minBpm = r.getDouble(2),
                maxBpm = r.getDouble(3),
            )
        }
    }.getOrNull()

    // 3. store.hrWindowStats
    suspend fun hrWindowStats(
        primaryId: String,
        secondaryId: String,
        from: Long,
        to: Long,
    ): HrWindowStats? {
        val obj = callJson(
            "store.hrWindowStats",
            JSONObject()
                .put("primaryId", primaryId)
                .put("secondaryId", secondaryId)
                .put("from", from)
                .put("to", to),
        ) ?: return null
        return parseHrWindowStats(obj)
    }

    internal fun parseHrWindowStats(obj: JSONObject): HrWindowStats? = runCatching {
        HrWindowStats(
            n = obj.getLong("n"),
            avg = if (obj.has("avg") && !obj.isNull("avg")) obj.getDouble("avg") else null,
            max = if (obj.has("max") && !obj.isNull("max")) obj.getInt("max") else null,
        )
    }.getOrNull()

    // 4. store.timedSamples
    suspend fun hrTimed(
        deviceId: String,
        from: Long,
        to: Long,
        limit: Int,
    ): List<HrTimedRow>? {
        val obj = callJson(
            "store.timedSamples",
            JSONObject()
                .put("stream", "hr")
                .put("deviceId", deviceId)
                .put("from", from)
                .put("to", to)
                .put("limit", limit),
        ) ?: return null
        return parseHrTimed(obj)
    }

    // The positional timed-sample wire requires a receipt slot even for legacy nulls.
    private fun JSONArray.integer(index: Int): Long = when (val value = get(index)) {
        is Long -> value
        is Int -> value.toLong()
        else -> error("Invalid timed sample integer")
    }

    private fun JSONArray.receipt(): Long? = if (get(3) === JSONObject.NULL) null else integer(3)

    internal fun parseHrTimed(obj: JSONObject): List<HrTimedRow>? = runCatching {
        val rows = obj.getJSONArray("rows")
        List(rows.length()) { i ->
            val r = rows.getJSONArray(i)
            require(r.length() == 5)
            HrTimedRow(
                ts = r.integer(0),
                bpm = Math.toIntExact(r.integer(1)),
                tsSource = r.get(2) as String,
                recvMs = r.receipt(),
                alt = when (r.integer(4)) {
                    0L -> false
                    1L -> true
                    else -> error("Invalid alternate sample flag")
                },
            )
        }
    }.getOrNull()

    suspend fun rrTimed(
        deviceId: String,
        from: Long,
        to: Long,
        limit: Int,
    ): List<RrTimedRow>? {
        val obj = callJson(
            "store.timedSamples",
            JSONObject()
                .put("stream", "rr")
                .put("deviceId", deviceId)
                .put("from", from)
                .put("to", to)
                .put("limit", limit),
        ) ?: return null
        return parseRrTimed(obj)
    }

    internal fun parseRrTimed(obj: JSONObject): List<RrTimedRow>? = runCatching {
        val rows = obj.getJSONArray("rows")
        List(rows.length()) { i ->
            val r = rows.getJSONArray(i)
            require(r.length() == 4)
            RrTimedRow(
                ts = r.integer(0),
                rrMs = Math.toIntExact(r.integer(1)),
                tsSource = r.get(2) as String,
                recvMs = r.receipt(),
            )
        }
    }.getOrNull()

    internal suspend fun claspRr(
        deviceId: String,
        from: Long,
        to: Long,
    ): List<ClaspRrRow>? {
        val obj = callJson(
            "store.timedSamples",
            JSONObject()
                .put("stream", "claspRr")
                .put("deviceId", deviceId)
                .put("from", from)
                .put("to", to),
        ) ?: return null
        return parseClaspRr(obj)
    }

    internal fun parseClaspRr(obj: JSONObject): List<ClaspRrRow>? = runCatching {
        val rows = obj.getJSONArray("rows")
        List(rows.length()) { i ->
            val r = rows.getJSONArray(i)
            ClaspRrRow(
                ts = r.getLong(0),
                rrMs = r.getInt(1),
                srcChannel = r.getInt(2),
                tsSource = r.getString(3),
            )
        }
    }.getOrNull()

    // 5. store.rrIntervals
    suspend fun rrIntervals(
        deviceId: String,
        from: Long,
        to: Long,
        limit: Int,
        mode: String,
    ): List<RrInterval>? {
        val obj = callJson(
            "store.rrIntervals",
            JSONObject()
                .put("deviceId", deviceId)
                .put("from", from)
                .put("to", to)
                .put("limit", limit)
                .put("mode", mode),
        ) ?: return null
        return parseRrIntervals(deviceId, obj)
    }

    internal fun parseRrIntervals(deviceId: String, obj: JSONObject): List<RrInterval>? = runCatching {
        val rows = obj.getJSONArray("rows")
        List(rows.length()) { i ->
            val r = rows.getJSONArray(i)
            RrInterval(
                deviceId = deviceId,
                ts = r.getLong(0),
                rrMs = r.getInt(1),
                seq = r.getInt(2),
                synced = r.optInt(3, 0),
                ord = r.optNullableInt(4),
                srcChannel = r.optNullableInt(5),
                tsSuspect = r.optNullableInt(6),
            )
        }
    }.getOrNull()

    // 6. store.sensorSamples
    suspend fun gravitySamples(
        deviceId: String,
        from: Long,
        to: Long,
        limit: Int,
    ): List<GravitySample>? {
        val obj = callJson(
            "store.sensorSamples",
            JSONObject()
                .put("stream", "gravity")
                .put("deviceId", deviceId)
                .put("from", from)
                .put("to", to)
                .put("limit", limit),
        ) ?: return null
        return parseGravitySamples(deviceId, obj)
    }

    internal fun parseGravitySamples(deviceId: String, obj: JSONObject): List<GravitySample>? = runCatching {
        val rows = obj.getJSONArray("rows")
        List(rows.length()) { i ->
            val r = rows.getJSONArray(i)
            GravitySample(
                deviceId = deviceId,
                ts = r.getLong(0),
                x = r.getDouble(1),
                y = r.getDouble(2),
                z = r.getDouble(3),
                synced = r.optInt(4, 0),
                dynAccel = r.optNullableDouble(5),
            )
        }
    }.getOrNull()

    suspend fun skinTempSamples(
        deviceId: String,
        from: Long,
        to: Long,
        limit: Int,
    ): List<SkinTempSample>? {
        val obj = callJson(
            "store.sensorSamples",
            JSONObject()
                .put("stream", "skinTemp")
                .put("deviceId", deviceId)
                .put("from", from)
                .put("to", to)
                .put("limit", limit),
        ) ?: return null
        return parseSkinTempSamples(deviceId, obj)
    }

    internal fun parseSkinTempSamples(deviceId: String, obj: JSONObject): List<SkinTempSample>? = runCatching {
        val rows = obj.getJSONArray("rows")
        List(rows.length()) { i ->
            val r = rows.getJSONArray(i)
            SkinTempSample(
                deviceId = deviceId,
                ts = r.getLong(0),
                raw = r.getInt(1),
                synced = r.optInt(2, 0),
                aux1Raw = r.optNullableInt(3),
                aux2Raw = r.optNullableInt(4),
            )
        }
    }.getOrNull()

    suspend fun sleepStateSamples(
        deviceId: String,
        from: Long,
        to: Long,
        limit: Int,
    ): List<SleepStateSampleEntity>? {
        val obj = callJson(
            "store.sensorSamples",
            JSONObject()
                .put("stream", "sleepState")
                .put("deviceId", deviceId)
                .put("from", from)
                .put("to", to)
                .put("limit", limit),
        ) ?: return null
        return parseSleepStateSamples(deviceId, obj)
    }

    internal fun parseSleepStateSamples(deviceId: String, obj: JSONObject): List<SleepStateSampleEntity>? = runCatching {
        val rows = obj.getJSONArray("rows")
        List(rows.length()) { i ->
            val r = rows.getJSONArray(i)
            SleepStateSampleEntity(
                deviceId = deviceId,
                ts = r.getLong(0),
                state = r.getInt(1),
                rawByte = r.optNullableInt(2),
            )
        }
    }.getOrNull()

    suspend fun stepSamples(
        deviceId: String,
        from: Long,
        to: Long,
        limit: Int,
    ): List<StepSample>? {
        val obj = callJson(
            "store.sensorSamples",
            JSONObject()
                .put("stream", "steps")
                .put("deviceId", deviceId)
                .put("from", from)
                .put("to", to)
                .put("limit", limit),
        ) ?: return null
        return parseStepSamples(deviceId, obj)
    }

    internal fun parseStepSamples(deviceId: String, obj: JSONObject): List<StepSample>? = runCatching {
        val rows = obj.getJSONArray("rows")
        List(rows.length()) { i ->
            val r = rows.getJSONArray(i)
            StepSample(
                deviceId = deviceId,
                ts = r.getLong(0),
                counter = r.getInt(1),
                activityClass = r.optNullableInt(2),
                synced = 0,
            )
        }
    }.getOrNull()

    // 7. store.stepQuery
    suspend fun stepSamplesPage(
        deviceId: String,
        afterExclusive: Long,
        endExclusive: Long,
        limit: Int,
    ): List<StepSample>? {
        val obj = callJson(
            "store.stepQuery",
            JSONObject()
                .put("kind", "page")
                .put("deviceId", deviceId)
                .put("afterExclusive", afterExclusive)
                .put("endExclusive", endExclusive)
                .put("limit", limit),
        ) ?: return null
        return parseStepSamples(deviceId, obj)
    }

    /** Returns `null` if SwiftCore is unavailable; `Result.success(null)` if query succeeded with no prior step row. */
    suspend fun stepSampleBefore(deviceId: String, onset: Long): Pair<Boolean, StepSample?> {
        val obj = callJson(
            "store.stepQuery",
            JSONObject()
                .put("kind", "before")
                .put("deviceId", deviceId)
                .put("onset", onset),
        ) ?: return false to null
        val row = if (obj.has("row") && !obj.isNull("row")) {
            val r = obj.optJSONArray("row") ?: return false to null
            StepSample(
                deviceId = deviceId,
                ts = r.getLong(0),
                counter = r.getInt(1),
                activityClass = r.optNullableInt(2),
                synced = 0,
            )
        } else {
            null
        }
        return true to row
    }

    suspend fun hasStepActivityClasses(deviceId: String, onset: Long, endExclusive: Long): Boolean? {
        val obj = callJson(
            "store.stepQuery",
            JSONObject()
                .put("kind", "hasActivityClasses")
                .put("deviceId", deviceId)
                .put("onset", onset)
                .put("endExclusive", endExclusive),
        ) ?: return null
        return if (obj.has("value") && !obj.isNull("value")) obj.getBoolean("value") else null
    }

    internal suspend fun stepCoverage(deviceId: String, onset: Long, endExclusive: Long): StepCoverage? {
        val obj = callJson(
            "store.stepQuery",
            JSONObject()
                .put("kind", "coverage")
                .put("deviceId", deviceId)
                .put("onset", onset)
                .put("endExclusive", endExclusive),
        ) ?: return null
        return StepCoverage(
            first = if (obj.has("first") && !obj.isNull("first")) obj.getLong("first") else null,
            last = if (obj.has("last") && !obj.isNull("last")) obj.getLong("last") else null,
        )
    }

    // 8. store.meta
    suspend fun analysisFingerprint(): String? {
        val obj = callJson("store.meta", JSONObject().put("kind", "analysisFingerprint")) ?: return null
        return if (obj.has("value") && !obj.isNull("value")) obj.getString("value") else null
    }

    suspend fun dayStreamFingerprint(deviceId: String, from: Long, to: Long): String? {
        val obj = callJson(
            "store.meta",
            JSONObject()
                .put("kind", "dayStreamFingerprint")
                .put("deviceId", deviceId)
                .put("from", from)
                .put("to", to),
        ) ?: return null
        return if (obj.has("value") && !obj.isNull("value")) obj.getString("value") else null
    }

    internal suspend fun hrFingerprint(): HrFingerprint? {
        val obj = callJson("store.meta", JSONObject().put("kind", "hrFingerprint")) ?: return null
        return parseHrFingerprint(obj)
    }

    internal suspend fun hrFingerprintWindow(deviceId: String, from: Long, to: Long): HrFingerprint? {
        val obj = callJson(
            "store.meta",
            JSONObject()
                .put("kind", "hrFingerprintWindow")
                .put("deviceId", deviceId)
                .put("from", from)
                .put("to", to),
        ) ?: return null
        return parseHrFingerprint(obj)
    }

    internal fun parseHrFingerprint(obj: JSONObject): HrFingerprint? = runCatching {
        HrFingerprint(count = obj.getInt("count"), maxTs = obj.getLong("maxTs"))
    }.getOrNull()

    suspend fun gravityWitnessInWindow(deviceId: String, from: Long, to: Long): GravityWitness? {
        val obj = callJson(
            "store.meta",
            JSONObject()
                .put("kind", "gravityFingerprintWindow")
                .put("deviceId", deviceId)
                .put("from", from)
                .put("to", to),
        ) ?: return null
        return parseGravityWitness(obj)
    }

    internal fun parseGravityWitness(obj: JSONObject): GravityWitness? = runCatching {
        GravityWitness(c = obj.getInt("count"), m = obj.getLong("maxTs"))
    }.getOrNull()

    suspend fun hasHrInWindow(deviceId: String, from: Long, to: Long): Boolean? {
        val obj = callJson(
            "store.meta",
            JSONObject()
                .put("kind", "hasHrInWindow")
                .put("deviceId", deviceId)
                .put("from", from)
                .put("to", to),
        ) ?: return null
        return if (obj.has("value") && !obj.isNull("value")) obj.getBoolean("value") else null
    }

    suspend fun streamPresence(deviceId: String, from: Long, to: Long): WhoopDao.StreamPresence? {
        val obj = callJson(
            "store.meta",
            JSONObject()
                .put("kind", "streamPresence")
                .put("deviceId", deviceId)
                .put("from", from)
                .put("to", to),
        ) ?: return null
        return parseStreamPresence(obj)
    }

    internal fun parseStreamPresence(obj: JSONObject): WhoopDao.StreamPresence? = runCatching {
        WhoopDao.StreamPresence(
            hr = obj.getBoolean("hr"),
            rr = obj.getBoolean("rr"),
            gravity = obj.getBoolean("gravity"),
            steps = obj.getBoolean("steps"),
        )
    }.getOrNull()

    suspend fun rawSampleCountsByDevice(from: Long, to: Long): List<WhoopDao.DeviceSampleCount>? {
        val obj = callJson(
            "store.meta",
            JSONObject()
                .put("kind", "rawCountsByDevice")
                .put("from", from)
                .put("to", to),
        ) ?: return null
        return parseRawSampleCountsByDevice(obj)
    }

    internal fun parseRawSampleCountsByDevice(obj: JSONObject): List<WhoopDao.DeviceSampleCount>? = runCatching {
        val rows = obj.getJSONArray("rows")
        List(rows.length()) { i ->
            val r = rows.getJSONArray(i)
            WhoopDao.DeviceSampleCount(deviceId = r.getString(0), total = r.getInt(1))
        }
    }.getOrNull()

    suspend fun latestHrSampleTs(deviceId: String): Pair<Boolean, Long?> {
        val obj = callJson(
            "store.meta",
            JSONObject().put("kind", "latestHrTs").put("deviceId", deviceId),
        ) ?: return false to null
        val v = if (obj.has("value") && !obj.isNull("value")) obj.getLong("value") else null
        return true to v
    }

    suspend fun latestHr(deviceId: String): Pair<Boolean, HrSample?> {
        val obj = callJson(
            "store.meta",
            JSONObject().put("kind", "latestHr").put("deviceId", deviceId),
        ) ?: return false to null
        val row = if (obj.has("row") && !obj.isNull("row")) {
            val r = obj.optJSONArray("row") ?: return false to null
            HrSample(
                deviceId = deviceId,
                ts = r.getLong(0),
                bpm = r.getInt(1),
                synced = r.optInt(2, 0),
            )
        } else {
            null
        }
        return true to row
    }

    suspend fun hrDifferingSeconds(deviceId: String, from: Long, to: Long): Int? {
        val obj = callJson(
            "store.meta",
            JSONObject()
                .put("kind", "hrDifferingSeconds")
                .put("deviceId", deviceId)
                .put("from", from)
                .put("to", to),
        ) ?: return null
        return if (obj.has("value") && !obj.isNull("value")) obj.getInt("value") else null
    }

    suspend fun rrPolicyBool(query: String, deviceId: String, from: Long? = null, to: Long? = null): Boolean? {
        val args = JSONObject()
            .put("kind", "rrPolicyMeta")
            .put("query", query)
            .put("deviceId", deviceId)
        if (from != null) args.put("from", from)
        if (to != null) args.put("to", to)
        val obj = callJson("store.meta", args) ?: return null
        return if (obj.has("value") && !obj.isNull("value")) obj.getBoolean("value") else null
    }

    suspend fun rrPolicyTimestamp(query: String, deviceId: String): Pair<Boolean, Long?> {
        val obj = callJson(
            "store.meta",
            JSONObject()
                .put("kind", "rrPolicyMeta")
                .put("query", query)
                .put("deviceId", deviceId),
        ) ?: return false to null
        val v = if (obj.has("value") && !obj.isNull("value")) obj.getLong("value") else null
        return true to v
    }

    internal suspend fun storageCounts(): StorageCounts? {
        val obj = callJson("store.meta", JSONObject().put("kind", "storageCounts")) ?: return null
        return parseStorageCounts(obj)
    }

    internal fun parseStorageCounts(obj: JSONObject): StorageCounts? = runCatching {
        StorageCounts(
            hr = obj.getInt("hr"),
            rr = obj.getInt("rr"),
            skinTemp = obj.getInt("skinTemp"),
            steps = obj.getInt("steps"),
            sleepState = obj.getInt("sleepState"),
            gravity = obj.getInt("gravity"),
            coldHourBlock = obj.getInt("coldHourBlock"),
        )
    }.getOrNull()
}
