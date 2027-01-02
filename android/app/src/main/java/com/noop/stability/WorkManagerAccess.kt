package com.noop.stability

import android.content.Context
import android.database.sqlite.SQLiteCantOpenDatabaseException
import android.database.sqlite.SQLiteDiskIOException
import android.database.sqlite.SQLiteFullException
import android.util.Log
import androidx.work.Configuration
import androidx.work.WorkManager
import com.noop.NoopApplication
import com.noop.data.GoldenFixtureBoot
import com.noop.sample.inSample
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * The app's one way to reach WorkManager, so a phone whose disk is full keeps running.
 *
 * WorkManager starts on the first [WorkManager.getInstance] (`NoopApplication` is its `Configuration.Provider`). Building
 * it opens nothing; it queues `ForceStopRunnable` on its own task thread (`WM.task-N`), and that is the first read of its
 * Room database. On a full disk the open fails with `SQLiteFullException` on `PRAGMA journal_mode=WAL`. WorkManager 2.9.0
 * hands only seven SQLite exception types to the initialization handler (cannot-open, disk I/O, corrupt, database locked,
 * table locked, constraint, access permission); a full disk is not one of them, so the exception left the task thread and
 * took the process down 1.3 s after launch, before the store-unavailable screen could show.
 *
 * Four guards, each logged at most once an hour per kind (with a count of the ones in between):
 * 1. [configuration] isolates scheduler SQLite failures, including failures with ample space.
 *    Other exceptions, cancellation and explicit fixture refusals still propagate.
 * 2. [configuration]'s initialization handler takes the failures WorkManager itself routes there, which it would
 *    otherwise throw on the same thread.
 * 3. [orNull] replaces every `WorkManager.getInstance` the app makes: a throw is logged and the caller skips its work.
 *    Each caller schedules again at its next call; none retries on its own.
 * 4. [com.noop.widget.GooseWidgetReceiver]: the widget library waits on WorkManager's answer in coroutines of its own, and
 *    the failure that guard 1 let WorkManager keep comes out there ([widgetNotDrawn]).
 *
 * While the disk is full, WorkManager's background work does not run and nothing new is scheduled. It comes back at the
 * next launch with space free: `ForceStopRunnable` runs again, and start-up schedules every worker again (KEEP).
 */
internal object WorkManagerAccess {
    private const val TAG = "WorkManagerAccess"

    /** How WorkManager is reached. Tests put in one that throws. */
    @Volatile internal var provider: (Context) -> WorkManager = { WorkManager.getInstance(it) }

    /** Where a failure is written. Tests count the calls. */
    @Volatile internal var log: (String, Throwable) -> Unit = { message, error -> Log.w(TAG, message, error) }

    /** When each kind was last logged (on [clockMs]), and how many of it have been dropped unlogged since. */
    private val lastLogged = ConcurrentHashMap<String, Long>()
    private val unlogged = ConcurrentHashMap<String, AtomicInteger>()

    /** The clock [reportOnce] spaces its lines by, in milliseconds. Tests move it. */
    @Volatile internal var clockMs: () -> Long = { android.os.SystemClock.elapsedRealtime() }

    /** One line per kind per hour at most: a long-lived process still shows a failure that comes back later. */
    internal const val LOG_EVERY_MS = 60L * 60L * 1_000L

    internal const val KIND_INSTANCE = "instance"
    internal const val KIND_TASK = "task"
    internal const val KIND_START = "start"
    internal const val KIND_WIDGET = "widget"

    /** What is free where the app keeps its data. Tests put in a full phone. */
    @Volatile internal var freeBytes: () -> Long = ::freeWhereTheDataIs

    private fun freeWhereTheDataIs(): Long = NoopApplication.instanceOrNull()?.filesDir?.usableSpace ?: Long.MAX_VALUE

    /**
     * WorkManager, or null when it cannot be had. [site] names the caller in the one log line. A golden-fixture process
     * still fails loud ([GoldenFixtureBoot.FixtureProcessRefusal] is rethrown): that refusal is a gate, not a failure.
     * The sample's process never has one: its jobs would be the user's, and so would the ones it cancels.
     */
    fun orNull(context: Context, site: String): WorkManager? {
        if (inSample()) return null
        return try {
            provider(context.applicationContext)
        } catch (refusal: GoldenFixtureBoot.FixtureProcessRefusal) {
            throw refusal
        } catch (error: Exception) {
            reportOnce(KIND_INSTANCE, "WorkManager unavailable ($site); skipped until it is next asked for", error)
            null
        }
    }

    /** The configuration `NoopApplication` gives WorkManager: its defaults, with the guarded task executor and handler. */
    fun configuration(): Configuration = Configuration.Builder()
        .setTaskExecutor(taskExecutor)
        .setInitializationExceptionHandler(
            androidx.core.util.Consumer<Throwable> { error ->
                reportOnce(KIND_START, "WorkManager could not start; background work waits for the next launch", error)
            },
        )
        .build()

    /**
     * WorkManager's own task pool, sized and named as its default (`ConfigurationKt.createDefaultExecutor`: 2 to 4
     * threads, `WM.task-N`), built once per process and guarded by [guard].
     */
    private val taskExecutor: Executor by lazy {
        val threads = AtomicInteger(0)
        val size = maxOf(2, minOf(Runtime.getRuntime().availableProcessors() - 1, 4))
        guard(Executors.newFixedThreadPool(size) { runnable -> Thread(runnable, "WM.task-${threads.incrementAndGet()}") })
    }

    /** Runs each task [delegate] is given through [runTask]. */
    fun guard(delegate: Executor): Executor = Executor { task -> delegate.execute { runTask(task) } }

    /**
     * WorkManager's serial queue advances in its own finally. Only its database can fail here without ending the process.
     */
    internal fun runTask(task: Runnable) {
        try {
            task.run()
        } catch (error: Exception) {
            val causes = generateSequence<Throwable>(error) { it.cause }.take(8)
            if (causes.any { it is GoldenFixtureBoot.FixtureProcessRefusal || it is kotlinx.coroutines.CancellationException } ||
                causes.none { it is android.database.sqlite.SQLiteException }) throw error
            reportOnce(KIND_TASK, "WorkManager's database failed; its background work waits for the next launch", error)
        }
    }

    /** A widget could not be drawn. It keeps what it shows until the next redraw, which the app asks for at its next start. */
    fun widgetNotDrawn(error: Throwable) =
        reportOnce(KIND_WIDGET, "a widget was not drawn; it keeps what it shows until the next redraw", error)

    /**
     * Whether [error], or anything in its cause chain, is a full disk. SQLite does not always say "full": when there is no room for
     * the files beside a database (`-wal`, `-shm`) it says that the disk failed or that the file cannot be opened. Those two count
     * only while less than [NO_ROOM_BYTES] is free. No other SQLite type does.
     */
    internal fun isDiskFull(error: Throwable): Boolean =
        generateSequence(error) { it.cause.takeIf { cause -> cause !== it } }.take(8).any {
            it is SQLiteFullException ||
                (it is SQLiteDiskIOException || it is SQLiteCantOpenDatabaseException) && freeBytes() < NO_ROOM_BYTES
        }

    /** The same line the core draws for the dose journal (`JournalFile.isOutOfSpace`). */
    private const val NO_ROOM_BYTES = 1_048_576L

    /** Logs [kind]'s failure unless one was logged within [LOG_EVERY_MS]; the line names how many were dropped since. */
    @Synchronized private fun reportOnce(kind: String, message: String, error: Throwable) {
        val now = clockMs()
        val previous = lastLogged[kind]
        if (previous != null && now - previous < LOG_EVERY_MS) {
            unlogged.getOrPut(kind) { AtomicInteger(0) }.incrementAndGet()
            return
        }
        lastLogged[kind] = now
        val skipped = unlogged.remove(kind)?.get() ?: 0
        log(if (skipped > 0) "$message ($skipped more since the last line)" else message, error)
    }

    /** Puts the real provider and log back and forgets what was logged. */
    internal fun resetForTest() {
        provider = { WorkManager.getInstance(it) }
        log = { message, error -> Log.w(TAG, message, error) }
        clockMs = { android.os.SystemClock.elapsedRealtime() }
        freeBytes = ::freeWhereTheDataIs
        lastLogged.clear()
        unlogged.clear()
    }
}
