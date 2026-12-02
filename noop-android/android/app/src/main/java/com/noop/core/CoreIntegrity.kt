package com.noop.core

import org.json.JSONObject

/**
 * Wraps SwiftCore's `db.integrityCheck` RPC to checkpoint WAL and run SQLite `PRAGMA quick_check`
 * against `noop-core.sqlite` during daily maintenance and System Health checks.
 * Blocking; call off the main thread.
 */
object CoreIntegrity {
    data class Result(
        val ok: Boolean,
        val integrity: String,
        val walCheckpointed: Boolean,
    )

    data class ColdCompactionResult(
        val ok: Boolean,
        val hoursCompacted: Int,
        val hotRowsDeleted: Int,
        val compressedBytes: Long,
    )

    fun check(checkpoint: Boolean = true): Result? {
        if (!CoreRuntime.available) return null
        val raw = CoreRuntime.call(
            "db.integrityCheck",
            JSONObject().put("checkpoint", checkpoint).toString(),
        ) ?: return null
        return parse(raw)
    }

    /**
     * Compact complete UTC hours older than [olderThanDays] from the 6 hot biometric tables into
     * lossless zlib `coldHourBlock` rows (bounded to [maxHoursPerRun] hours per daily charging pass).
     * Blocking; call off the main thread.
     */
    fun compactColdHours(
        olderThanDays: Int = 14,
        maxHoursPerRun: Int = 48,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ): ColdCompactionResult? {
        if (!CoreRuntime.available) return null
        val raw = CoreRuntime.call(
            "storage.compactColdHours",
            JSONObject()
                .put("olderThanDays", olderThanDays)
                .put("maxHoursPerRun", maxHoursPerRun)
                .put("nowSec", nowSec)
                .toString(),
        ) ?: return null
        return parseColdCompaction(raw)
    }

    internal fun parse(json: String): Result? = runCatching {
        if (json == "null" || json.contains("\"error\"")) return null
        val o = JSONObject(json)
        Result(
            ok = o.optBoolean("ok", false),
            integrity = o.optString("integrity", "unknown"),
            walCheckpointed = o.optBoolean("walCheckpointed", false),
        )
    }.getOrNull()

    internal fun parseColdCompaction(json: String): ColdCompactionResult? = runCatching {
        if (json == "null" || json.contains("\"error\"")) return null
        val o = JSONObject(json)
        ColdCompactionResult(
            ok = o.optBoolean("ok", false),
            hoursCompacted = o.optInt("hoursCompacted", 0),
            hotRowsDeleted = o.optInt("hotRowsDeleted", 0),
            compressedBytes = o.optLong("compressedBytes", 0L),
        )
    }.getOrNull()
}
