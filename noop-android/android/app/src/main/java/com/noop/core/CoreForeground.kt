package com.noop.core

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Tells the shared core whether a NOOP screen is in front (`analysis.background`), so its daily pass follows
 * Apple's background rules (`RescoreBackgroundPolicy`): in the background a pass rests between stretches of work
 * and a post-offload pass starts at most every 30 minutes, and the one put off runs as soon as a screen is back.
 * The core assumes the background until told otherwise, which is right for a process the strap service started.
 */
object CoreForeground : Application.ActivityLifecycleCallbacks {
    private const val THREAD_NAME = "core-foreground"
    private const val DRAIN_THREAD_NAME = "core-passlog-drain"
    private val countLock = Any()

    internal fun newDaemonExecutor(threadName: String = THREAD_NAME): Executor =
        Executors.newSingleThreadExecutor { r -> Thread(r, threadName).apply { isDaemon = true } }

    /** One daemon thread, so the core hears the changes in the order they happened, strictly off the main thread. */
    @Volatile internal var executor: Executor = newDaemonExecutor()
    /** Dedicated daemon thread so waiting for an owed foreground pass to settle & drain PassLog never blocks transitions. */
    @Volatile private var passLogDrainExecutor: Executor = newDaemonExecutor(DRAIN_THREAD_NAME)
    @Volatile internal var isCoreAvailable: () -> Boolean = { CoreRuntime.available }
    @Volatile internal var backgroundCaller: (String, String) -> String? = CoreRuntime::call

    private var started = 0

    fun install(app: Application) {
        app.registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityStarted(activity: Activity) {
        val enteredForeground = synchronized(countLock) { started++ == 0 }
        if (enteredForeground) report(background = false)
    }

    override fun onActivityStopped(activity: Activity) {
        val enteredBackground = synchronized(countLock) { started > 0 && --started == 0 }
        if (enteredBackground) report(background = true)
    }

    private fun report(background: Boolean) {
        if (!isCoreAvailable()) return
        val call = backgroundCaller
        runCatching {
            executor.execute {
                runCatching { call("analysis.background", """{"background":$background}""") }
                if (!background && CoreRuntime.running) {
                    runCatching {
                        passLogDrainExecutor.execute {
                            runCatching {
                                CoreRuntime.flushAndAwaitQueuedEvents()
                                CoreRuntime.flushPassLog()
                            }
                        }
                    }
                }
            }
        }
    }

    internal fun resetForTest(
        executor: Executor = newDaemonExecutor(),
        isCoreAvailable: () -> Boolean = { CoreRuntime.available },
        backgroundCaller: (String, String) -> String? = CoreRuntime::call,
    ) {
        val (previous, previousDrain) = synchronized(countLock) {
            started = 0
            val prev = this.executor.also { this.executor = executor }
            val prevDrain = this.passLogDrainExecutor.also { this.passLogDrainExecutor = newDaemonExecutor(DRAIN_THREAD_NAME) }
            prev to prevDrain
        }
        if (previous !== executor) {
            (previous as? ExecutorService)?.shutdownNow()
        }
        (previousDrain as? ExecutorService)?.shutdownNow()
        this.isCoreAvailable = isCoreAvailable
        this.backgroundCaller = backgroundCaller
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
