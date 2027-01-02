package com.noop.data

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Build
import androidx.annotation.VisibleForTesting
import java.io.File

/**
 * The launch-time side door that boots the app from a golden snapshot (Gate 1 P0-2).
 *
 * A fixture launch is its own **process**: `com.noop.ui.GoldenFixtureActivity` is declared (debug builds only) with
 * `android:process=":golden_fixture"`. `NoopApplication.onCreate` reads the process name before anything starts and,
 * in that process, starts nothing — no Bluetooth client, no repository, no Room, no WorkManager, no push catch-up.
 * WorkManager's `androidx.startup` initializer is removed from the manifest, and `androidx.startup` providers only run
 * in the main process anyway, so nothing is built before that check either.
 *
 * Round 3 gated the process on a marker file in adb's temp directory. An app process may not be allowed to read it,
 * and a stale marker turned every later launch into a fixture launch. The process name is neither: it is fixed by the
 * component that was started and ends with the process.
 *
 * ```
 * adb shell am start -n <applicationId>/com.noop.ui.GoldenFixtureActivity --es goose.golden_fixture 05_late_night_0215_log
 * ```
 */
object GoldenFixtureBoot {
    /** The suffix of the fixture process's name, as the debug manifest declares it. */
    const val PROCESS_SUFFIX: String = ":golden_fixture"

    /** A test stands in for the process name with this; it lives in memory only, so it cannot outlive the test. */
    @VisibleForTesting
    @Volatile
    var processNameOverride: String? = null

    /** This process's name, read without touching a store. */
    fun currentProcessName(): String? {
        processNameOverride?.let { return it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) return Application.getProcessName()
        return runCatching { File("/proc/self/cmdline").readText().substringBefore('\u0000').trim() }
            .getOrNull()?.ifEmpty { null }
    }

    /** True for the fixture process's name and for nothing else. */
    fun isFixtureProcessName(name: String?): Boolean = name != null && name.endsWith(PROCESS_SUFFIX)

    /** Whether this process is a fixture boot. Never on a release build, whatever the process is called. */
    fun isFixtureProcess(): Boolean = GoldenFixtureLoader.isEnabled && isFixtureProcessName(currentProcessName())

    /**
     * The snapshot this launch asked for, or null when it asked for none, is not a fixture process, or this is a release
     * build. A named fixture that cannot be read throws: a launch argument that silently fell through to live data would
     * make a screenshot a lie about which fixture it came from.
     */
    fun requested(activity: Activity, intent: Intent? = activity.intent): GoldenSnapshot? {
        if (!isFixtureProcess()) return null
        val id = GoldenFixtureLoader.requestedFixture(intent) ?: return null
        return GoldenFixtureLoader.load(activity, id)
    }

    /** The id this launch asked for, without reading any file. */
    fun requestedId(intent: Intent?): String? = GoldenFixtureLoader.requestedFixture(intent)

    /** Thrown when something in a fixture process asks for a store, a radio or a scheduler. */
    class FixtureProcessRefusal(what: String) :
        IllegalStateException("a golden-fixture process never starts $what (Gate 1 P0-2)")
}
