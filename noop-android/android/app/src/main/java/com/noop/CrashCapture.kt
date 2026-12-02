package com.noop

import android.content.Context
import android.os.Build
import com.noop.stability.CrashLoopGuard
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.security.MessageDigest

/**
 * Captures the last uncaught exception to a file so a crash that only reproduces on a user's own
 * device — a deterministic crash on a specific data shape, like the Insights tab (#224/#267) — lands
 * in the shareable strap log instead of being lost to a logcat no one can reach without adb. The
 * handler records the trace, then chains to the previous handler so the process still dies normally
 * (we never swallow the crash). [LogExport] appends [lastCrash] to the strap log header.
 */
object CrashCapture {
    private const val FILE = "last_crash.txt"
    private const val PREFS = "noop_crash_capture"
    private const val ACKNOWLEDGED = "acknowledged_fingerprint"
    private const val KEY_CRASH_TIMESTAMPS = "crash_timestamps_ms"
    private const val KEY_SAFE_MODE = "safe_mode"

    fun install(context: Context, onBeforeCrash: () -> Unit = {}) {
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            // Flush buffered strap logs synchronously before process death so the final lines survive.
            runCatching { onBeforeCrash() }
            // The handler itself must never throw, or we replace one crash with another.
            runCatching {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val text = buildString {
                    append(crashHeader(
                        whenText = java.util.Date().toString(),
                        threadName = thread.name,
                        appVersion = BuildConfig.VERSION_NAME,
                        versionCode = BuildConfig.VERSION_CODE,
                        packageName = appContext.packageName,
                        androidRelease = Build.VERSION.RELEASE,
                        sdk = Build.VERSION.SDK_INT,
                        manufacturer = Build.MANUFACTURER,
                        model = Build.MODEL,
                    ))
                    appendLine(sw.toString())
                }
                File(appContext.filesDir, FILE).writeText(text)
            }
            // Record crash timestamp & arm Safe Mode loop-breaker synchronously before process death.
            runCatching { recordCrashAt(appContext, System.currentTimeMillis()) }
            previous?.uncaughtException(thread, throwable)
        }
    }

    /** True when repeated crashes within 60 s triggered Goose Safe Mode. Total (never throws). */
    fun isSafeMode(context: Context): Boolean = runCatching {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_SAFE_MODE, false)
    }.getOrDefault(false)

    /** Reset Safe Mode and clear the sliding crash-loop timestamp window synchronously. */
    fun clearSafeMode(context: Context) {
        runCatching {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_SAFE_MODE, false)
                .remove(KEY_CRASH_TIMESTAMPS)
                .commit()
        }
    }

    /** Recent crash timestamps (ms) persisted for the loop-breaker. */
    fun recentCrashTimestampsMs(context: Context): List<Long> = runCatching {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_CRASH_TIMESTAMPS, null)
        CrashLoopGuard.decodeTimestamps(raw)
    }.getOrDefault(emptyList())

    internal fun recordCrashAt(
        context: Context,
        nowMs: Long,
        windowMs: Long = CrashLoopGuard.DEFAULT_WINDOW_MS,
        threshold: Int = CrashLoopGuard.DEFAULT_THRESHOLD,
    ): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val existing = CrashLoopGuard.decodeTimestamps(prefs.getString(KEY_CRASH_TIMESTAMPS, null))
        val eval = CrashLoopGuard.evaluateCrash(existing, nowMs, windowMs, threshold)
        val alreadySafe = prefs.getBoolean(KEY_SAFE_MODE, false)
        val safeNow = alreadySafe || eval.enterSafeMode
        prefs.edit()
            .putString(KEY_CRASH_TIMESTAMPS, CrashLoopGuard.encodeTimestamps(eval.retainedTimestampsMs))
            .putBoolean(KEY_SAFE_MODE, safeNow)
            .commit()
        return safeNow
    }

    /** The captured crash text, or null if there hasn't been one. Surfaced by [LogExport]. */
    fun lastCrash(context: Context): String? {
        val f = File(context.applicationContext.filesDir, FILE)
        if (!f.exists()) return null
        return runCatching { f.readText() }.getOrNull()?.ifBlank { null }
    }

    /**
     * A crash not yet dismissed by the user, shown before launch touches the database or BLE stack.
     *
     * TOTAL, like [lastCrash] beside it: this is the FIRST thing `MainActivity.onCreate` runs, so a
     * throw here does not degrade the recovery screen — it stops the app starting at all, on every
     * launch, with no screen left to explain why. A crash-recovery feature that bricks startup is a
     * worse failure than the crash it exists to report, so any failure reading the acknowledgement
     * yields null and normal startup proceeds.
     */
    fun pendingCrash(context: Context): String? = runCatching {
        val app = context.applicationContext
        val crash = lastCrash(context) ?: return@runCatching null
        // A crash from a build the user has already replaced is not news. The capture handler has written
        // this file since June while the screen that surfaces it landed in August, so on the first launch
        // after upgrading, every install carrying an old crash would open on "NOOP stopped unexpectedly"
        // for something survived weeks earlier — which is how this was found: a 53-day-old crash greeted a
        // staging build that had not crashed at all.
        val lastUpdate = runCatching {
            app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime
        }.getOrDefault(0L)
        if (isPreUpgradeCrash(File(app.filesDir, FILE).lastModified(), lastUpdate)) return@runCatching null
        val acknowledged = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(ACKNOWLEDGED, null)
        crash.takeIf { isPending(fingerprint(it), acknowledged) }
    }.getOrNull()

    /**
     * Keep the crash for diagnostics, but allow the next launch attempt to continue.
     *
     * `commit()` rather than `apply()`: the caller recreates the Activity immediately, and a process
     * death between the two would lose an asynchronous write and put the same crash back in front of
     * the user. The write is one small string on a path taken once per crash, so paying for durability
     * here costs nothing measurable and removes the only way this can repeat itself.
     */
    fun acknowledge(context: Context, crash: String) {
        runCatching {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(ACKNOWLEDGED, fingerprint(crash)).commit()
        }
    }

    /**
     * Whether a stored crash belongs to a build the user is no longer running.
     *
     * `lastUpdateTime` is when this APK was installed or updated, so a crash file older than it was
     * written by a version that has since been replaced. The file is NOT deleted — the strap log and the
     * test bundle still carry it, which is exactly how the long-standing R8 minification crash trace was
     * recovered — it simply stops opening the app on a recovery screen.
     *
     * Fails toward SHOWING. If either timestamp is unknown (0), this returns false and the crash surfaces
     * as before: the screen exists to report crashes, so an occasional stale one is a smaller failure than
     * silently swallowing a real one. The acknowledgement fingerprint still caps that at a single screen.
     */
    internal fun isPreUpgradeCrash(crashModifiedMs: Long, lastUpdateMs: Long): Boolean =
        crashModifiedMs > 0L && lastUpdateMs > 0L && crashModifiedMs < lastUpdateMs

    internal fun isPending(fingerprint: String, acknowledged: String?) = fingerprint != acknowledged

    internal fun fingerprint(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    internal fun crashHeader(
        whenText: String,
        threadName: String,
        appVersion: String,
        versionCode: Int,
        packageName: String,
        androidRelease: String,
        sdk: Int,
        manufacturer: String,
        model: String,
    ) = buildString {
        appendLine("when:   $whenText")
        appendLine("app:    $appVersion ($versionCode) · $packageName")
        appendLine("os:     Android $androidRelease (API $sdk)")
        appendLine("device: $manufacturer $model")
        appendLine("thread: $threadName")
    }
}
