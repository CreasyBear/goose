package com.noop.ingest

import android.content.Context
import com.noop.core.CoreRuntime
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

/**
 * Health Connect export delta ledger bridge backed by SwiftCore's `healthExportVersion` table
 * (backported from `DX23876/noop` `961d0d40d` + `ed6693fa0`, adapted to call `CoreRuntime.call`
 * per `:ble-native` encapsulation in `source_guard.py`).
 *
 * Each exportable Health Connect record carries a stable `clientRecordId` and a deterministic
 * payload fingerprint. Planning against SwiftCore returns monotonic seconds-scale revisions and
 * `needsSave`, so unchanged records across the 60-day rolling window are skipped instead of
 * triggering Health Connect write-quota storms on Android 15–17. A full repair write runs once
 * per 24 hours ([FULL_WRITE_INTERVAL_MS]) or when explicitly requested (`everything = true`).
 */
object HealthExportLedger {

    /** Daily full-write repair cadence (24 hours). */
    const val FULL_WRITE_INTERVAL_MS: Long = 24L * 60L * 60L * 1000L

    data class Entry(val id: String, val fingerprint: String)

    data class Planned(val id: String, val revision: Long, val needsSave: Boolean)

    /** True when no full repair write has run yet, the clock moved backwards, or >= 24h elapsed. */
    fun fullWriteDue(lastFullWriteAtMs: Long, nowMs: Long): Boolean =
        lastFullWriteAtMs <= 0L || nowMs < lastFullWriteAtMs || (nowMs - lastFullWriteAtMs) >= FULL_WRITE_INTERVAL_MS

    fun rhrFingerprint(day: String, instantSec: Long, bpm: Int): String =
        "rhr|$day|$instantSec|$bpm"

    fun vitalFingerprint(metric: String, day: String, instantSec: Long, value: Double): String =
        "$metric|$day|$instantSec|${formatNumber(value)}"

    fun vo2MaxFingerprint(day: String, instantSec: Long, value: Double): String =
        "vo2max|$day|$instantSec|${formatNumber(value)}"

    fun sleepFingerprint(plan: HealthExportPlan.SleepPlan): String {
        val sb = StringBuilder(128)
        sb.append("sleep|").append(plan.startSec).append('|').append(plan.endSec).append('|')
        for (s in plan.stages) {
            sb.append(s.startSec).append('-').append(s.endSec).append(':').append(s.kind.ordinal).append(';')
        }
        return sha256Hex(sb.toString())
    }

    /**
     * Pure selection helper: given candidate [entries] and the optional core [planned] map, return
     * the subset that should be written now alongside each record's monotonic revision.
     *
     * - When [planned] is `null` (core unavailable), falls back to writing every entry with
     *   [fallbackVersionSec].
     * - When [forceAll] is `true` (explicit full write or 24h repair), writes every entry using
     *   its planned revision (or [fallbackVersionSec]).
     * - Otherwise (delta mode), writes only entries with `needsSave == true`.
     */
    fun selectForWrite(
        entries: List<Entry>,
        planned: Map<String, Planned>?,
        fallbackVersionSec: Long,
        forceAll: Boolean,
    ): List<Pair<Entry, Planned>> {
        if (entries.isEmpty()) return emptyList()
        if (planned == null) {
            return entries.map { it to Planned(it.id, fallbackVersionSec, needsSave = true) }
        }
        return entries.mapNotNull { entry ->
            val p = planned[entry.id] ?: Planned(entry.id, fallbackVersionSec, needsSave = true)
            if (forceAll || p.needsSave) entry to p else null
        }
    }

    /**
     * Reserve monotonic seconds-scale revisions in SwiftCore for [entries].
     * Returns `null` when SwiftCore is unavailable or reports an error, allowing the caller to
     * degrade gracefully to a direct write.
     */
    fun plan(
        entries: List<Entry>,
        versionFloorSec: Long? = null,
        callCore: (String, String) -> String? = CoreRuntime::call,
    ): Map<String, Planned>? {
        if (entries.isEmpty()) return emptyMap()
        val items = JSONArray()
        for (e in entries) {
            if (e.id.isEmpty()) continue
            items.put(JSONObject().put("id", e.id).put("fingerprint", e.fingerprint))
        }
        if (items.length() == 0) return emptyMap()
        val args = JSONObject().put("items", items)
        if (versionFloorSec != null) args.put("versionFloor", versionFloorSec)
        val raw = runCatching { callCore("health.planExports", args.toString()) }.getOrNull() ?: return null
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (obj.has("error")) return null
        val arr = obj.optJSONArray("versions") ?: return null
        val out = LinkedHashMap<String, Planned>(arr.length())
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val id = row.optString("id", "")
            if (id.isEmpty()) continue
            val rev = row.optLong("revision", 0L)
            if (rev <= 0L) continue
            val needsSave = row.optBoolean("needsSave", true)
            out[id] = Planned(id = id, revision = rev, needsSave = needsSave)
        }
        return out
    }

    /** Mark previously planned [versions] as committed after Health Connect accepts the write. */
    fun commit(
        versions: List<Planned>,
        callCore: (String, String) -> String? = CoreRuntime::call,
    ): Boolean {
        if (versions.isEmpty()) return true
        val arr = JSONArray()
        for (v in versions) {
            if (v.id.isEmpty() || v.revision <= 0L) continue
            arr.put(JSONObject().put("id", v.id).put("revision", v.revision))
        }
        if (arr.length() == 0) return true
        val args = JSONObject().put("versions", arr)
        val raw = runCatching { callCore("health.commitExports", args.toString()) }.getOrNull() ?: return false
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return false
        return obj.optBoolean("ok", false)
    }

    /**
     * Invalidate retracted Health Connect clientRecordIds so any future re-emission gets a
     * strictly higher revision and `needsSave == true`.
     */
    fun invalidate(
        ids: List<String>,
        callCore: (String, String) -> String? = CoreRuntime::call,
    ): Boolean {
        val clean = ids.filter { it.isNotEmpty() }.distinct()
        if (clean.isEmpty()) return true
        val arr = JSONArray()
        clean.forEach { arr.put(it) }
        val args = JSONObject().put("ids", arr)
        val raw = runCatching { callCore("health.invalidateExports", args.toString()) }.getOrNull() ?: return false
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return false
        return obj.optBoolean("ok", false)
    }

    // ---- Failure classification and backoff (REAL-NOOPBAK A6: 47 REMOTE_ERRORs from retrying every sync) ----

    /**
     * Why a Health Connect call failed, which decides whether to try again soon, later, or not at all on a timer:
     * a missing grant waits for a re-grant, and an INVALID payload fails the same way on every retry.
     */
    enum class ErrorKind { PERMISSION, INVALID, QUOTA, TRANSIENT }

    /**
     * A [SecurityException] is a missing grant. A message naming a quota or rate limit (the SDK surfaces Health
     * Connect's rate-limit code as a plain exception carrying that text) is [ErrorKind.QUOTA]. An
     * [IllegalArgumentException] (a record Health Connect rejects, or the SDK's own range check) is [ErrorKind.INVALID].
     * Anything else may pass on its own. The message is read here only; it is never logged or stored.
     */
    fun classify(t: Throwable): ErrorKind {
        if (t is SecurityException) return ErrorKind.PERMISSION
        if (t is IllegalArgumentException) return ErrorKind.INVALID
        var c: Throwable? = t
        var depth = 0
        while (c != null && depth++ < 8) {
            val m = c.message?.lowercase(Locale.ROOT).orEmpty()
            if ("quota" in m || "rate limit" in m || "rate_limit" in m || "ratelimit" in m) return ErrorKind.QUOTA
            c = c.cause
        }
        return ErrorKind.TRANSIENT
    }

    const val TRANSIENT_BACKOFF_BASE_MS: Long = 2L * 60L * 1000L
    const val QUOTA_BACKOFF_BASE_MS: Long = 15L * 60L * 1000L
    const val MAX_BACKOFF_MS: Long = 6L * 60L * 60L * 1000L

    /** Consecutive failed exports and the time before which a routine export is not tried again. */
    data class Backoff(val failures: Int = 0, val untilMs: Long = 0L) {
        /** A clock that jumped back further than the longest wait cannot hold exports off indefinitely. */
        fun deferred(nowMs: Long): Boolean = nowMs < untilMs && untilMs - nowMs <= MAX_BACKOFF_MS
    }

    /**
     * The backoff after an export that failed with [kinds] (empty when it succeeded). Success clears it, and so
     * does a run whose only failures were permissions or invalid payloads: waiting fixes neither, and holding every
     * other concern's export back for hours over one bad record would be worse. A quota or transient failure doubles
     * the wait from its base, capped at [MAX_BACKOFF_MS].
     */
    fun nextBackoff(prev: Backoff, kinds: Collection<ErrorKind>, nowMs: Long): Backoff {
        val retryable = kinds.filter { it == ErrorKind.QUOTA || it == ErrorKind.TRANSIENT }
        if (retryable.isEmpty()) return Backoff()
        val failures = prev.failures + 1
        val base = if (ErrorKind.QUOTA in retryable) QUOTA_BACKOFF_BASE_MS else TRANSIENT_BACKOFF_BASE_MS
        val wait = minOf(MAX_BACKOFF_MS, base shl minOf(failures - 1, 16))
        return Backoff(failures, nowMs + wait)
    }

    private const val PREFS = "noop_hc_export"
    private const val KEY_BACKOFF_FAILURES = "backoffFailures"
    private const val KEY_BACKOFF_UNTIL = "backoffUntilMs"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun loadBackoff(context: Context): Backoff = prefs(context).let {
        Backoff(it.getInt(KEY_BACKOFF_FAILURES, 0), it.getLong(KEY_BACKOFF_UNTIL, 0L))
    }

    fun saveBackoff(context: Context, b: Backoff) {
        prefs(context).edit().putInt(KEY_BACKOFF_FAILURES, b.failures).putLong(KEY_BACKOFF_UNTIL, b.untilMs).apply()
    }

    private fun formatNumber(value: Double): String {
        val normalized = if (value == 0.0) 0.0 else value
        return String.format(Locale.US, "%.4f", normalized)
    }

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val hex = CharArray(digest.size * 2)
        val digits = "0123456789abcdef"
        for (i in digest.indices) {
            val b = digest[i].toInt() and 0xFF
            hex[i * 2] = digits[b ushr 4]
            hex[i * 2 + 1] = digits[b and 0x0F]
        }
        return String(hex)
    }
}
