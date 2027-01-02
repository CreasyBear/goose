package com.noop.core

import com.noop.data.DeviceRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/** Device custody and WHOOP registry maintenance in the shared store. */
object CoreDeviceData : DeviceRegistry.SharedCore {
    private val writes = CoreWrite()

    override suspend fun forget(id: String) {
        writes.custody(id, CoreWrite.Custody.DeleteDeviceData)
    }

    override suspend fun clearRecordings(id: String) {
        StorePort.clearRecordings(ClearRecordingsRequest(id = DeviceId(id))).requireStore()
    }

    override suspend fun adoptSerial(from: String, to: String, peripheralId: String): Boolean =
        StorePort.adoptSerial(AdoptSerialRequest(
            from = DeviceId(from), to = DeviceId(to), peripheral = PeripheralId(peripheralId),
        )).fold(onOk = { it.value.adopted }, onErr = { false })

    override suspend fun setActive(id: String, now: Long) {
        StorePort.setActive(SetActiveRequest(id = DeviceId(id), now = EpochSeconds(now))).requireStore()
    }

    /** Absence of the history table is an empty native answer. Any read failure must abort deletion. */
    override suspend fun earlierIds(id: String): Set<String> =
        StorePort.earlierIds(EarlierIdsRequest(id = DeviceId(id))).requireStore()
            .value.mapTo(linkedSetOf()) { it.value }

    /** EarlierIdsTest fixture only. Live reads always go through the Swift registry. */
    internal const val SQL_EARLIER_IDS =
        "WITH RECURSIVE given(earlier, later) AS (SELECT substr(key, length('device.idGiven.v1:') + 1), value " +
            "FROM coreHostState WHERE key GLOB 'device.idGiven.v1:*'), " +
            "ids(id) AS (SELECT :id UNION SELECT given.earlier FROM given JOIN ids ON given.later = ids.id " +
            "WHERE given.earlier NOT IN (SELECT id FROM pairedDevice)) " +
            "SELECT id FROM ids WHERE id <> :id"

    /** Existing SQLite transaction fixture with an injected transport. */
    internal fun setActiveWith(id: String, now: Long, invoker: (String, String) -> String?) {
        val raw = invoker(
            "device.setActive",
            JSONObject().put("id", id).put("now", now).toString(),
        ) ?: throw IllegalStateException("device.setActive unavailable")
        val json = runCatching { JSONObject(raw) }.getOrNull()
            ?: throw IllegalStateException("device.setActive malformed response")
        if (json.has("error")) {
            val error = json.optString("error")
            if (error == "notFound") throw NoSuchElementException("device.setActive: $id notFound")
            throw IllegalStateException("device.setActive failed: $error")
        }
        check(json.optBoolean("ok")) { "device.setActive rejected: $raw" }
    }

    // MARK: - One WHOOP entry
    //
    // The merge and the pairing takeover are the core's (`WhoopRowFold`), the same code the Apple apps run;
    // nothing here decides anything. The fold comes a chunk at a time because a progress closure cannot
    // cross this bridge, and `done` says when to stop asking.

    /** Whether extra WHOOP entries can be merged, and which strap stays connected. */
    data class MergeOffer(
        val needed: Boolean,
        val keeperId: String?,
        val keeperName: String?,
        /** What `bind` and every step take on: null when the keeper already is the one WHOOP entry. */
        val identityFrom: String?,
    )

    /** One chunk of the merge: rows moved, and whether there is anything left. */
    data class MergeStep(val moved: Int, val done: Boolean)

    /** A pairing takeover: whether the one WHOOP entry adopted the strap, and whether the live link has
     *  to be re-pointed because the row was already the active one. */
    data class TakeOver(val took: Boolean, val retarget: Boolean)

    fun mergeOffer(): MergeOffer? = answer("device.whoopMergeOffer", JSONObject())?.let {
        MergeOffer(needed = it.optBoolean("needed"), keeperId = it.string("keeperId"),
                   keeperName = it.string("keeperName"), identityFrom = it.string("identityFrom"))
    }

    fun mergeBind(identityFrom: String?): Boolean =
        run("device.whoopMergeBind", JSONObject().putOrNull("identityFrom", identityFrom))

    fun mergeStep(identityFrom: String?, chunk: Int): MergeStep? = runBlocking {
        try {
            CoreUserInputs.withJournalWriteLock {
                answer("device.whoopMergeStep", JSONObject().putOrNull("identityFrom", identityFrom).put("chunk", chunk))
                    ?.takeUnless { it.has("error") }?.let { MergeStep(it.optInt("moved"), it.optBoolean("done")) }
            }
        } catch (_: CoreUserInputs.RestartRequired) {
            null
        }
    }

    /** Null when the core could not do it. That there is no entry to take over is an answer: [TakeOver.took] false. */
    fun takeOver(peripheralId: String, model: String, nickname: String?, makeActive: Boolean): TakeOver? =
        answer("device.whoopTakeOver",
               JSONObject().put("peripheralId", peripheralId).put("model", model)
                   .putOrNull("nickname", nickname).put("makeActive", makeActive))?.let {
            if (it.has("error")) null else TakeOver(it.optBoolean("took"), it.optBoolean("retarget"))
        }

    /** A value the core left out, as null rather than as the empty string `optString` would hand back. */
    private fun JSONObject.string(key: String): String? =
        if (isNull(key)) null else optString(key).ifEmpty { null }

    private fun JSONObject.putOrNull(key: String, value: String?): JSONObject =
        if (value == null) this else put(key, value)

    private fun answer(op: String, args: JSONObject): JSONObject? {
        if (!CoreRuntime.available) return null
        val answer = CoreRuntime.call(op, args.toString()) ?: return null
        return runCatching { JSONObject(answer) }.getOrNull()
    }

    private fun run(op: String, args: JSONObject): Boolean {
        if (!CoreRuntime.available) return true
        val answer = CoreRuntime.call(op, args.toString()) ?: return false
        return runCatching { JSONObject(answer).optBoolean("ok") }.getOrDefault(false)
    }
}
