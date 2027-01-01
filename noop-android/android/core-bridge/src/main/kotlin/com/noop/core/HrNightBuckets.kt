package com.noop.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** One result per requested window, in request order. An empty night is distinct from a failed read. */
object HrNightBuckets {
    suspend fun read(
        deviceId: String, windows: List<LongRange>, bucketSeconds: Long,
    ): Result<List<List<HrBucket>>, CoreStoreError> = withContext(Dispatchers.IO) {
        if (windows.isEmpty()) return@withContext Result.Ok(emptyList())
        if (deviceId.isBlank() || bucketSeconds <= 0 || windows.any { it.isEmpty() }) {
            return@withContext Result.Err(CoreStoreError.Invalid)
        }
        if (!CoreRuntime.available) return@withContext Result.Err(CoreStoreError.Unavailable)
        val ranges = JSONArray(windows.map { JSONArray(listOf(it.first, it.last)) })
        val args = JSONObject().put("deviceId", deviceId).put("windows", ranges).put("bucketSeconds", bucketSeconds)
        val raw = Result.catchingCancellable { CoreRuntime.call("store.hrBucketsForNights", args.toString()) }
        when (raw) {
            is Result.Err -> raw
            is Result.Ok -> raw.value?.let { decode(it, windows.size) } ?: Result.Err(CoreStoreError.Unavailable)
        }
    }

    fun decode(raw: String, windowCount: Int): Result<List<List<HrBucket>>, CoreStoreError> =
        Result.catchingCancellable({ CoreStoreError.Decode }) {
            val reply = JSONObject(raw)
            if (reply.has("error")) {
                val code = reply.getString("error")
                return Result.Err(when (code) {
                    "invalidWindows" -> CoreStoreError.Invalid
                    "storeReadFailed" -> CoreStoreError.Storage
                    else -> CoreStoreError.fromWireCode(code)
                })
            }
            val nights = reply.getJSONArray("nights")
            require(nights.length() == windowCount)
            List(windowCount) { index ->
                val night = nights.getJSONArray(index)
                List(night.length()) { row ->
                    val values = night.getJSONArray(row)
                    require(values.length() == 4)
                    val timestamp = values.get(0)
                    require(timestamp is Long || timestamp is Int)
                    fun bpm(i: Int) = (values.get(i) as Number).toDouble().also { require(it.isFinite()) }
                    HrBucket((timestamp as Number).toLong(), bpm(1), bpm(2), bpm(3))
                }
            }
        }
}
