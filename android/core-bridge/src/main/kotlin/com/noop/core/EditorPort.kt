package com.noop.core

import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

data class ProgramEditorWireRequest(
    val dbPath: String, val nowEpochSec: Long, val zoneId: String, val zoneOffsetSec: Int,
    val revision: Long, val start: String, val scheduleId: String? = null,
)

data class SleepEditorWireRequest(
    val ref: NightRef, val draftJson: String, val nowEpochSec: Long, val zoneIdentifier: String,
)

data class SleepCommitWireRequest(
    val ref: NightRef, val intentJson: String, val expectedGeneration: Long, val nowEpochSec: Long,
    val zoneIdentifier: String, val actionId: String,
)

data class SleepCommitReceipt(
    val undoId: String, val kind: String, val name: String,
    val madeAtMs: Long, val endsAtMs: Long, val generation: Long,
)

object EditorPort {
    // SupplySession holds the journal gate on the calling IO thread through the native read.
    suspend fun <T> programEditor(
        request: ProgramEditorWireRequest, decode: (String) -> T,
    ): Result<T, CoreStoreError> = exchange("biohack.programEditor", decode) {
        require(request.dbPath.isNotBlank() && request.revision >= 0)
        when (request.start) {
            "list", "new" -> require(request.scheduleId == null)
            "edit" -> require(!request.scheduleId.isNullOrBlank())
            else -> throw IllegalArgumentException("Invalid program start")
        }
        val table = CoreRuntime.buildTimeZonePayload(ZoneId.of(request.zoneId), Instant.ofEpochSecond(request.nowEpochSec))
        val rows = table.getJSONArray("transitions")
        val initialOffset = rows.getJSONArray(0).getInt(1)
        require(request.zoneOffsetSec == table.getInt("tzOffsetSec"))
        val zone = JSONObject().put("offsetSec", initialOffset)
        if (rows.length() > 1) {
            val transitions = JSONArray()
            for (index in 1 until rows.length()) {
                val row = rows.getJSONArray(index)
                transitions.put(JSONObject().put("epochSec", row.getLong(0)).put("offsetSec", row.getInt(1)))
            }
            zone.put("transitions", transitions)
        }
        JSONObject().put("dbPath", request.dbPath).put("nowEpochSec", request.nowEpochSec)
            .put("zone", zone).put("revision", request.revision)
            .put("start", request.start).put("scheduleId", request.scheduleId)
    }

    suspend fun <T> sleepEditor(
        request: SleepEditorWireRequest, decode: (String) -> T,
    ): Result<T, CoreStoreError> = exchange("sleep.editor", decode) {
        sleepRequest(request.ref, request.nowEpochSec, request.zoneIdentifier).put("draft", JSONObject(request.draftJson))
    }

    suspend fun commitSleepEdit(request: SleepCommitWireRequest): Result<SleepCommitReceipt, CoreStoreError> =
        exchange("sleep.commit", { raw ->
            val reply = JSONObject(raw)
            SleepCommitReceipt(
                reply.getString("undoId"), reply.getString("kind"), reply.getString("name"),
                reply.getLong("madeAtMs"), reply.getLong("endsAtMs"), reply.getLong("generation"),
            ).also {
                require(it.undoId.isNotBlank() && it.kind.isNotBlank() && it.generation == request.expectedGeneration)
                require(it.endsAtMs >= it.madeAtMs)
            }
        }) {
            require(request.actionId.isNotBlank() && request.expectedGeneration >= 0)
            sleepRequest(request.ref, request.nowEpochSec, request.zoneIdentifier)
                .put("intent", JSONObject(request.intentJson)).put("actionId", request.actionId)
                .put("expectedGeneration", request.expectedGeneration)
        }

    fun batteryTimeline(argsJson: String): Result<String, CoreStoreError> =
        answer(CoreRuntime.callPure(PureCoreOp.BATTERY_TIMELINE, argsJson)) { it }

    private fun sleepRequest(ref: NightRef, now: Long, zone: String): JSONObject {
        require(ref.valid && now in 0L until 253402300799L && zone.isNotBlank())
        val night = JSONObject().put("ownerId", ref.ownerId).put("originKind", ref.originKind)
            .put("startTs", ref.startTs).put("endTs", ref.endTs).put("logicalDay", ref.logicalDay)
            .put("groupStartTs", ref.groupStartTs).put("groupEndTs", ref.groupEndTs)
        return JSONObject().put("ref", night).put("now", now).put("zoneIdentifier", zone)
    }

    private suspend fun <T> exchange(
        op: String, decode: (String) -> T, request: () -> JSONObject,
    ): Result<T, CoreStoreError> {
        currentCoroutineContext().ensureActive()
        val args = when (val encoded = Result.catchingCancellable({ CoreStoreError.Invalid }) { request().toString() }) {
            is Result.Err -> return encoded
            is Result.Ok -> encoded.value
        }
        if (!CoreRuntime.available) return Result.Err(CoreStoreError.Unavailable)
        val writing = op == "sleep.commit"
        val failure = if (writing) CoreStoreError.UnknownCommit else CoreStoreError.Unavailable
        val raw = Result.catchingCancellable({ if (it is IllegalStateException) CoreStoreError.Refused else failure }) {
            CoreRuntime.call(op, args)
        }
        if (raw is Result.Err) return raw
        val reply = raw.getOrNull() ?: return Result.Err(if (CoreRuntime.refusedByStoreLatch(op)) CoreStoreError.Refused else failure)
        if (!writing) currentCoroutineContext().ensureActive()
        return answer(reply, decode)
    }

    private fun <T> answer(raw: String, decode: (String) -> T): Result<T, CoreStoreError> {
        return Result.catchingCancellable({ CoreStoreError.Decode }) {
            val reply = JSONObject(raw)
            if (reply.has("error")) return Result.Err(CoreStoreError.fromWireCode(reply.getString("error")))
            decode(raw)
        }
    }
}
