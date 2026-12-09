package com.noop.stability

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.noop.NoopApplication
import com.noop.prefs.NoopPrefs
import java.time.Instant

/**
 * Writes why earlier processes of this app died into the strap log on the next start, so an overnight
 * gap can be explained afterwards: a low-memory or vendor kill, a user stop and a crash read differently.
 * Reason, time, process importance and memory only; never the free-text description, which can carry a
 * crash message. API 30+; a no-op below that.
 */
internal object ProcessExitLog {
    private const val KEY_LAST_SEEN_MS = "process.exit.lastSeenMs"
    private const val MAX_LINES = 5

    /** [importance] is `RunningAppProcessInfo.IMPORTANCE_*` at death (100 foreground, 125 foreground service,
     *  400 cached); [pssKb] and [rssKb] are the last sampled memory, 0 when the OS had none. */
    data class Exit(val timestampMs: Long, val reason: Int, val importance: Int = 0, val pssKb: Long = 0, val rssKb: Long = 0)

    /** Names for `ApplicationExitInfo.REASON_*`. */
    fun reasonName(reason: Int): String = when (reason) {
        1 -> "exit-self"
        2 -> "signaled"
        3 -> "low-memory"
        4 -> "crash"
        5 -> "native-crash"
        6 -> "anr"
        7 -> "initialization-failure"
        8 -> "permission-change"
        9 -> "excessive-resource-usage"
        10 -> "user-requested"
        11 -> "user-stopped"
        12 -> "dependency-died"
        13 -> "other"
        14 -> "freezer"
        15 -> "package-state-change"
        16 -> "package-updated"
        else -> "unknown"
    }

    /** Log lines for exits newer than [lastSeenMs], oldest first, at most [MAX_LINES] (the newest ones). */
    fun lines(exits: List<Exit>, lastSeenMs: Long): List<String> =
        exits.filter { it.timestampMs > lastSeenMs }
            .sortedBy { it.timestampMs }
            .takeLast(MAX_LINES)
            .map {
                "Previous process exit: ${reasonName(it.reason)} at ${Instant.ofEpochMilli(it.timestampMs)}" +
                    " (importance ${it.importance}, pss ${it.pssKb} kB, rss ${it.rssKb} kB)"
            }

    fun record(app: NoopApplication) {
        if (Build.VERSION.SDK_INT < 30) return
        runCatching {
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val exits = am.getHistoricalProcessExitReasons(app.packageName, 0, MAX_LINES)
                .map { Exit(it.timestamp, it.reason, it.importance, it.pss, it.rss) }
            val prefs = NoopPrefs.of(app)
            val lines = lines(exits, prefs.getLong(KEY_LAST_SEEN_MS, 0L))
            if (exits.isEmpty()) return
            lines.forEach { app.ble.externalLog(it) }
            prefs.edit().putLong(KEY_LAST_SEEN_MS, exits.maxOf { it.timestampMs }).apply()
        }
    }
}
