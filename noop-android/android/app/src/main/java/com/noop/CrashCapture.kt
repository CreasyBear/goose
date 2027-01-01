package com.noop

import android.content.Context
import android.os.Build
import com.noop.stability.CrashLoopGuard
import java.io.File
import java.io.IOException
import java.io.PrintWriter
import java.io.StringWriter
import java.security.MessageDigest
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicInteger

/** What the phone has of the last crash. */
sealed interface CrashLog {
    data object None : CrashLog

    /** Goose did crash, and what was written about it cannot be read. That is not the same as no crash. */
    data object Unreadable : CrashLog

    /** With what the error said, so it is for this phone's own screen. What leaves the phone is [CrashCapture.forSharing]. */
    data class Text(val text: String) : CrashLog
}

/**
 * Captures the last uncaught exception to a file so a crash that only reproduces on a user's own
 * device — a deterministic crash on a specific data shape, like the Insights tab (#224/#267) — lands
 * in the shareable strap log instead of being lost to a logcat no one can reach without adb. The
 * handler records the trace, then chains to the previous handler so the process still dies normally
 * (we never swallow the crash).
 *
 * The one owner of the crash log: it writes it, reads it ([read]), says when it was ([lastCrashMs]), takes it away ([clear]) and
 * says what of it may leave the phone ([forSharing]). Nothing else opens the file.
 *
 * The file has two parts, both written as Goose stops. The first is made from the error itself: its kind, its lines of code and those
 * of what caused it. Only that leaves the phone. The second is the trace as Java prints it, with what each error said, and nothing
 * tries to tell those words from the rest again.
 */
object CrashCapture {
    private const val FILE = "last_crash.txt"
    private const val PREFS = "noop_crash_capture"
    private const val ACKNOWLEDGED = "acknowledged_fingerprint"
    private const val KEY_CRASH_TIMESTAMPS = "crash_timestamps_ms"
    private const val KEY_SAFE_MODE = "safe_mode"
    /** The first line of a file with two parts: this, when it was in milliseconds, and how long the first part is. */
    private const val TWO_PARTS = "goose-crash-2"

    private fun file(context: Context) = File(context.applicationContext.filesDir, FILE)

    /** The end of a crash's name until it stands in [file]. One that was cut short keeps it, until the next crash or [clear]. */
    private const val UNFINISHED = ".new"
    private fun unfinished(context: Context): List<File> =
        context.applicationContext.filesDir.listFiles { file -> file.name.startsWith(FILE) && file.name.endsWith(UNFINISHED) }
            .orEmpty().toList()

    /** Counts the crashes of this process, as they begin. A clock can go back. */
    private val begun = AtomicInteger()
    /** The one that [file] has, when it is of this process. Held while one takes the place of another. */
    private var published = 0
    private val publishing = Any()

    fun install(context: Context, onBeforeCrash: () -> Unit = {}) {
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            // Flush buffered strap logs synchronously before process death so the final lines survive.
            runCatching { onBeforeCrash() }
            // The handler itself must never throw, or we replace one crash with another.
            val now = System.currentTimeMillis()
            runCatching { begin(appContext, throwable, thread.name, now).publish() }
            // Record crash timestamp & arm Safe Mode loop-breaker synchronously before process death.
            runCatching { recordCrashAt(appContext, now) }
            previous?.uncaughtException(thread, throwable)
        }
    }

    /**
     * A crash that is written whole, in a file of its own. Two threads can crash at once, and neither may cut short what the other has
     * written. [publish] puts it in place of the crash before, in one step. While that does not work the one before stays, with its time.
     */
    internal class Written(private val number: Int, private val from: File, private val to: File) {
        /** The newest one stays: one that began before the one that is there already goes. */
        fun publish() {
            synchronized(publishing) {
                if (number > published && from.renameTo(to)) {
                    published = number
                } else {
                    from.delete()
                }
            }
        }
    }

    internal fun begin(context: Context, error: Throwable, threadName: String, atMs: Long): Written {
        val number = begun.incrementAndGet()
        fun about(thread: String?) = crashHeader(
            whenText = java.util.Date(atMs).toString(),
            threadName = thread,
            appVersion = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
            packageName = context.packageName,
            androidRelease = Build.VERSION.RELEASE,
            sdk = Build.VERSION.SDK_INT,
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
        )
        val leaves = about(thread = null) + "What each error said is left out, because it can hold personal details.\n" +
            withoutWords(error)
        // An error can fail to print itself. What is known about it without that still counts.
        val printed = runCatching {
            StringWriter().also { error.printStackTrace(PrintWriter(it, true)) }.toString()
        }.getOrElse { withoutWords(error) }
        val own = File(context.applicationContext.filesDir, "$FILE.$number$UNFINISHED")
        try {
            own.writeText("$TWO_PARTS $atMs ${leaves.length}\n$leaves${about(threadName)}$printed")
        } catch (e: IOException) {
            own.delete()
            throw e
        }
        return Written(number, from = own, to = file(context))
    }

    /**
     * [error] and all that caused it, the way Java prints them, without one word that an error said. Each part comes from the error's
     * own fields, so nothing has to be told from its text: the class, and the frames, which name code.
     */
    internal fun withoutWords(error: Throwable): String = buildString {
        val seen: MutableSet<Throwable> = Collections.newSetFromMap(IdentityHashMap())
        fun add(one: Throwable, label: String, indent: String, around: List<StackTraceElement>) {
            append(indent).append(label).append(one.javaClass.name).append('\n')
            // Two errors can name each other as the cause.
            if (!seen.add(one)) return
            val frames = one.stackTrace.asList()
            val same = frames.asReversed().zip(around.asReversed()).takeWhile { (own, its) -> own == its }.size
            for (frame in frames.dropLast(same)) append(indent).append("\tat ").append(frame.toString()).append('\n')
            if (same > 0) append(indent).append("\t... ").append(same).append(" more\n")
            for (other in one.suppressedExceptions) add(other, "Suppressed: ", "$indent\t", frames)
            one.cause?.let { add(it, "Caused by: ", indent, frames) }
        }
        add(error, label = "", indent = "", around = emptyList())
    }

    /** What [file] has. An older build wrote one text with no line that says so, and then only [text] is known. */
    private class Parts(val text: String, val leaves: String? = null, val atMs: Long? = null)

    private fun parts(raw: String): Parts {
        val first = raw.substringBefore('\n').split(' ')
        val rest = raw.substringAfter('\n', missingDelimiterValue = "")
        val atMs = first.getOrNull(1)?.toLongOrNull()
        val length = first.getOrNull(2)?.toIntOrNull()
        if (first.first() != TWO_PARTS || atMs == null || length == null || length !in 0..rest.length) return Parts(raw)
        return Parts(text = rest.drop(length), leaves = rest.take(length), atMs = atMs)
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

    /** The last crash as Java printed it. Blocking: off the main thread, except before the app has started. */
    fun read(context: Context): CrashLog {
        val file = file(context)
        if (!file.exists()) return CrashLog.None
        val text = runCatching { parts(file.readText()).text }.getOrNull()
        return if (text.isNullOrBlank()) CrashLog.Unreadable else CrashLog.Text(text)
    }

    /** The text alone, or null when there is none to show, for whatever reason. For this phone's own screen, as [CrashLog.Text]. */
    fun lastCrash(context: Context): String? = (read(context) as? CrashLog.Text)?.text

    /** When the last crash was, in milliseconds. Null when there is none. An older build kept no time, so its file says it. */
    fun lastCrashMs(context: Context): Long? {
        val file = file(context)
        if (!file.exists()) return null
        return runCatching { parts(file.readText()).atMs }.getOrNull() ?: file.lastModified().takeIf { it > 0 }
    }

    /** Takes the last crash away, with its time. False when a file is still there. Safe mode stays as it is. */
    fun clear(context: Context): Boolean = (unfinished(context) + file(context)).map { it.delete() || !it.exists() }.all { it }

    /**
     * The last crash as it may leave the phone: which build and phone, the kinds of error, and the lines of code. What an error said
     * is not in it, because it can hold anything: a name, a file, a reading. Everything that shares, copies or packs a crash takes it
     * from here. Null when there is no crash, and when an older build wrote it: that text has the words in it.
     */
    fun forSharing(context: Context): String? = runCatching { parts(file(context).readText()).leaves }.getOrNull()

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
        if (isPreUpgradeCrash(file(app).lastModified(), lastUpdate)) return@runCatching null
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
        threadName: String?,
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
        // Its name can hold an address.
        if (threadName != null) appendLine("thread: $threadName")
    }
}
