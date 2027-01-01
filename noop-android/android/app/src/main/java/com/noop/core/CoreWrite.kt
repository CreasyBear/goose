package com.noop.core

import com.noop.analytics.StageSegment
import com.noop.data.BatteryRow
import com.noop.data.DailyMetric
import com.noop.data.EventEntry
import com.noop.data.GravityRow
import com.noop.data.LiveSessionRow
import com.noop.data.MetricSeriesRow
import com.noop.data.SkinTempRow
import com.noop.data.SleepSession
import com.noop.data.SleepStateRow
import com.noop.data.Spo2Row
import com.noop.data.StepRow
import com.noop.data.WorkoutRow
import com.noop.data.WriteClock
import com.noop.data.toCoreJson
import com.noop.protocol.RrSourceChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Typed writes to the shared store. Each request crosses JNI once and either commits or throws. */
internal class CoreWrite(private val transport: ((String, String) -> String?)? = null) {
    internal val injected: Boolean get() = transport != null

    class WriteException(val code: String, val field: String? = null, val answer: JSONObject? = null) :
        IllegalStateException(if (field == null) code else "$code: $field")

    data class Hr(val ts: Long, val bpm: Int, val tsSource: WriteClock, val recvMs: Long? = null, val synced: Int? = null)
    data class Rr(
        val ts: Long,
        val rrMs: Int,
        val tsSource: WriteClock,
        val recvMs: Long? = null,
        val srcChannel: RrSourceChannel? = null,
        val transport: RrTransport? = null,
        val seq: Int? = null,
        val ord: Int? = null,
        val tsSuspect: Int? = null,
        val synced: Int? = null,
    )
    enum class RrTransport(val code: Int) { WHOOP_REALTIME(1), WHOOP_HISTORICAL(2), STANDARD_HEART_RATE(3) }

    data class WaveformPrunes(val ppg: Int? = null, val ecg: Int? = null, val v18Aux: Int? = null)

    data class IngestBatch(
        val deviceId: String,
        val hrSamples: List<Hr> = emptyList(),
        val rrIntervals: List<Rr> = emptyList(),
        val gravitySamples: List<GravityRow> = emptyList(),
        val skinTempSamples: List<SkinTempRow> = emptyList(),
        val spo2Samples: List<Spo2Row> = emptyList(),
        val stepsSamples: List<StepRow> = emptyList(),
        val sleepStateSamples: List<SleepStateRow> = emptyList(),
        val batterySamples: List<BatteryRow> = emptyList(),
        val events: List<EventEntry> = emptyList(),
        val liveSession: LiveSessionRow? = null,
        val waveformPrunes: WaveformPrunes? = null,
    )

    data class StageMinutes(val stage: String, val min: Double)
    data class HealthSleep(
        val startTs: Long,
        val endTs: Long,
        val stages: List<StageSegment>? = null,
        val stageMinutes: List<StageMinutes>? = null,
    )
    data class HealthDay(
        val deviceId: String,
        val day: String,
        val externalDeviceId: String? = null,
        val calibratedSpo2SourceId: String? = null,
        val dailyMetric: DailyMetric? = null,
        val sleepSessions: List<HealthSleep> = emptyList(),
        val metricSeries: List<MetricSeriesRow> = emptyList(),
        val workouts: List<WorkoutRow> = emptyList(),
    )
    data class HealthDayResult(val changed: Boolean, val dailyInserted: Boolean?)

    private data class Written(val json: JSONObject, val changed: Boolean)

    sealed interface SleepMutation {
        data class Motion(val epochs: List<Double>?) : SleepMutation
        data class SleepState(val epochs: List<Int>?) : SleepMutation
    }

    sealed interface Custody {
        data object Unpair : Custody
        data object ClearRecordings : Custody
        data object DeleteDeviceData : Custody
        data class AdoptSerial(val serialId: String, val peripheralId: String) : Custody
    }

    suspend fun ingestBatch(batch: IngestBatch): Boolean = ingest(batch, returnRowids = false).changed

    suspend fun ingestRowids(batch: IngestBatch): List<Long> {
        val (key, count) = when {
            batch.hrSamples.isNotEmpty() -> "hrSamples" to batch.hrSamples.size
            batch.rrIntervals.isNotEmpty() -> "rrIntervals" to batch.rrIntervals.size
            batch.spo2Samples.isNotEmpty() -> "spo2Samples" to batch.spo2Samples.size
            batch.skinTempSamples.isNotEmpty() -> "skinTempSamples" to batch.skinTempSamples.size
            else -> "gravitySamples" to batch.gravitySamples.size
        }
        val rows = ingest(batch, returnRowids = true).json.optJSONObject("rowids")?.optJSONArray(key)
            ?: throw WriteException("invalidResponse", "rowids.$key")
        if (rows.length() != count) throw WriteException("invalidResponse", "rowids.$key")
        return List(count) { integer(rows.opt(it)) ?: throw WriteException("invalidResponse", "rowids.$key") }
    }

    private suspend fun ingest(batch: IngestBatch, returnRowids: Boolean): Written = write("write.ingestBatch") {
        json("deviceId" to batch.deviceId).apply {
            if (returnRowids) put("returnRowids", true)
            rows("hrSamples", batch.hrSamples) {
                json("ts" to it.ts, "bpm" to it.bpm, "tsSource" to it.tsSource.wireTag, "recvMs" to it.recvMs, "synced" to it.synced)
            }
            rows("rrIntervals", batch.rrIntervals) {
                json("ts" to it.ts, "rrMs" to it.rrMs, "tsSource" to it.tsSource.wireTag, "recvMs" to it.recvMs,
                    "srcChannel" to it.srcChannel?.code, "transport" to it.transport?.code, "seq" to it.seq,
                    "ord" to it.ord, "tsSuspect" to it.tsSuspect, "synced" to it.synced)
            }
            rows("gravitySamples", batch.gravitySamples) {
                json("ts" to it.ts, "x" to it.x, "y" to it.y, "z" to it.z, "dynAccel" to it.dynAccel, "synced" to it.synced)
            }
            rows("skinTempSamples", batch.skinTempSamples) {
                json("ts" to it.ts, "raw" to it.raw, "aux1Raw" to it.aux1Raw, "aux2Raw" to it.aux2Raw, "synced" to it.synced)
            }
            rows("spo2Samples", batch.spo2Samples) { json("ts" to it.ts, "red" to it.red, "ir" to it.ir, "synced" to it.synced) }
            rows("stepsSamples", batch.stepsSamples) {
                json("ts" to it.ts, "counter" to it.counter, "activityClass" to it.activityClass)
            }
            rows("sleepStateSamples", batch.sleepStateSamples) {
                json("ts" to it.ts, "state" to it.state, "rawByte" to it.rawByte)
            }
            rows("batterySamples", batch.batterySamples) {
                json("ts" to it.ts, "soc" to it.soc, "mv" to it.mv, "charging" to it.charging, "source" to it.source)
            }
            rows("events", batch.events) {
                val payload = try {
                    JSONObject(it.payloadJSON)
                } catch (_: JSONException) {
                    throw WriteException("invalidRequest", "events.payload")
                }
                json("ts" to it.ts, "kind" to it.kind, "payload" to payload)
            }
            batch.liveSession?.let { put("liveSession", it.toCoreJson().forDevice(batch.deviceId)) }
            batch.waveformPrunes?.let { put("waveformPrunes", json("ppg" to it.ppg, "ecg" to it.ecg, "v18Aux" to it.v18Aux)) }
        }
    }

    suspend fun importHealthDay(batch: HealthDay): HealthDayResult {
        val written = write("write.importHealthDay") { healthDayJson(batch) }
        val dailyInserted = if (batch.dailyMetric == null && !written.json.has("dailyInserted")) null
            else written.json.opt("dailyInserted") as? Boolean ?: throw WriteException("invalidResponse", "dailyInserted")
        return HealthDayResult(written.changed, dailyInserted)
    }

    private fun healthDayJson(batch: HealthDay): JSONObject {
        val external = batch.externalDeviceId ?: batch.deviceId
        return json("deviceId" to batch.deviceId, "day" to batch.day, "externalDeviceId" to batch.externalDeviceId,
            "calibratedSpo2SourceId" to batch.calibratedSpo2SourceId).apply {
            batch.dailyMetric?.let { put("dailyMetric", it.toCoreJson().forDevice(batch.deviceId)) }
            rows("sleepSessions", batch.sleepSessions) {
                json("startTs" to it.startTs, "endTs" to it.endTs, "stages" to it.stages?.let(::stagesJson)).apply {
                    it.stageMinutes?.let { minutes -> rows("stageMinutes", minutes) { json("stage" to it.stage, "min" to it.min) } }
                }
            }
            rows("metricSeries", batch.metricSeries) { it.toCoreJson().forDevice(external) }
            rows("workouts", batch.workouts) { it.toCoreJson().forDevice(external) }
        }
    }

    suspend fun sleepMutation(deviceId: String, startTs: Long, mutation: SleepMutation): Int {
        val reply = write("write.sleepMutation") { sleepMutationJson(deviceId, startTs, mutation) }
        return integer(reply.json.opt("count"))?.takeIf { it in 0L..1L }?.toInt()
            ?: throw WriteException("invalidResponse", "count")
    }

    suspend fun editSleep(ref: NightRef, start: Long, end: Long, method: String, motionAwareWake: Boolean): Int =
        count(write("write.sleepMutation") {
            json("action" to "editByRef", "nightRef" to ref.toJson(), "newStartTs" to start, "newEndTs" to end,
                "method" to method, "motionAwareWake" to motionAwareWake)
        })

    suspend fun deleteSleep(ref: NightRef): List<SleepSession> {
        if (!ref.valid) throw WriteException("invalidArgument", "nightRef")
        val deleted = if (transport == null) {
            StorePort.deleteSleep(DeleteSleepRequest(ref)).requireStore().value.map { row ->
                SleepSession(
                    row.deviceId.value, row.startTs, row.endTs, row.efficiency, row.restingHr, row.avgHrv,
                    row.stagesJSON, row.userEdited, row.startTsAdjusted, row.motionJSON, row.sleepStateJSON, row.stagingSparse,
                )
            }
        } else {
            // The injected sleep writer exercises the native deleteByRef envelope without opening a live store.
            val reply = write("write.sleepMutation") { json("action" to "deleteByRef", "nightRef" to ref.toJson()) }
            val rows = reply.json.optJSONArray("deleted")
            if (count(reply) != (rows?.length() ?: 0)) throw WriteException("invalidResponse", "deleted")
            List(count(reply)) { index ->
                val row = requireNotNull(rows).getJSONObject(index)
                fun text(key: String) = row.opt(key) as? String
                fun number(key: String) = row.opt(key)?.let(StrictJsonObject::finiteDouble)
                fun flag(key: String) = when (val value = row.opt(key)) {
                    null, JSONObject.NULL -> null
                    is Boolean -> value
                    0L -> false
                    1L -> true
                    else -> throw WriteException("invalidResponse", key)
                }
                SleepSession(
                    row.getString("deviceId"), row.getLong("startTs"), row.getLong("endTs"),
                    number("efficiency"), number("restingHr")?.toInt(), number("avgHrv"), text("stagesJSON"),
                    flag("userEdited") ?: false, integer(row.opt("startTsAdjusted")), text("motionJSON"),
                    text("sleepStateJSON"), flag("stagingSparse"),
                )
            }
        }
        if (deleted.any { it.deviceId != ref.ownerId || it.effectiveStartTs < ref.groupStartTs ||
                it.effectiveStartTs >= it.endTs || it.endTs > ref.groupEndTs }) {
            throw WriteException("invalidResponse", "deleted")
        }
        return deleted
    }

    private fun count(reply: Written): Int =
        integer(reply.json.opt("count"))?.takeIf { it in 0L..Int.MAX_VALUE.toLong() }?.toInt()
            ?: throw WriteException("invalidResponse", "count")

    private fun sleepMutationJson(deviceId: String, startTs: Long, mutation: SleepMutation): JSONObject =
        json("deviceId" to deviceId, "startTs" to startTs).apply {
            when (mutation) {
                is SleepMutation.Motion -> put("action", "motion").put("motion", mutation.epochs?.let(::JSONArray) ?: JSONObject.NULL)
                is SleepMutation.SleepState -> put("action", "sleepState").put("states", mutation.epochs?.let(::JSONArray) ?: JSONObject.NULL)
            }
        }

    suspend fun custody(deviceId: String, action: Custody): Boolean = write("write.custody") {
        json("deviceId" to deviceId).apply {
            when (action) {
                Custody.Unpair -> put("action", "unpair")
                Custody.ClearRecordings -> put("action", "clearRecordings")
                Custody.DeleteDeviceData -> put("action", "deleteDeviceData")
                is Custody.AdoptSerial -> put("action", "adoptSerial")
                    .put("serialId", action.serialId).put("peripheralId", action.peripheralId)
            }
        }
    }.changed

    private suspend fun write(op: String, request: () -> JSONObject): Written = withContext(Dispatchers.IO) {
        val wire = request().toString()
        val payload = if (wire.any { it.code > 127 }) wire.asciiJsonForJni() else wire
        val raw = if (transport != null) transport.invoke(op, payload) else {
            if (StorePort.ensureOpen(OpenRequest()).isErr) throw WriteException("noStore")
            CoreRuntime.call(op, payload)
        }
        val reply = raw?.let(StrictJsonObject::parse) ?: throw WriteException("invalidResponse")
        (reply.opt("error") as? String)?.let { throw WriteException(it, reply.opt("field") as? String, reply) }
        val changed = reply.opt("changed") as? Boolean ?: throw WriteException("invalidResponse")
        if (reply.opt("ok") != true || reply.has("error")) throw WriteException("invalidResponse")
        StorePort.publish(CommittedChange(changed, injected))
        Written(reply, changed)
    }

    private fun integer(value: Any?): Long? = when (value) {
        is Int -> value.toLong()
        is Long -> value
        else -> null
    }

    private fun stagesJson(stages: List<StageSegment>) = JSONArray().apply {
        for (stage in stages) put(json("start" to stage.start, "end" to stage.end, "stage" to stage.stage))
    }

    private fun json(vararg values: Pair<String, Any?>) = JSONObject().apply {
        for ((key, value) in values) if (value != null) put(key, value)
    }

    private fun JSONObject.forDevice(deviceId: String) = apply {
        if (remove("deviceId") != deviceId) throw WriteException("invalidRequest", "deviceId")
    }

    private inline fun <T> JSONObject.rows(key: String, values: List<T>, encode: (T) -> JSONObject) {
        if (values.isNotEmpty()) put(key, JSONArray().apply { for (value in values) put(encode(value)) })
    }
}
