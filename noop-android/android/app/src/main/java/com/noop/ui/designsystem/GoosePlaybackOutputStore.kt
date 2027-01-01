package com.noop.ui.designsystem

import android.content.Context
import android.content.SharedPreferences
import com.noop.NoopApplication
import com.noop.prefs.NoopPrefs
import java.util.concurrent.atomic.AtomicReference

/**
 * Durable backing for the R-R Intervals playback output mode (`Haptic`, `Haptic + Piezo`, `Visual only`).
 *
 * - In **live** mode, reads and writes a dedicated key ([KEY_RR_PLAYBACK_OUTPUT]) inside `NoopPrefs`'s preferences
 *   file so the user's selection survives sheet dismissal, recreation, and fresh process launch.
 * - In **Sample / Demo** mode (either [isSample] is true or the process's `ProcessWriterAdmission.isSampleMode` is
 *   active), changes stay strictly in ephemeral session memory and never open or mutate `SharedPreferences`.
 */
object GoosePlaybackOutputStore {
    const val KEY_RR_PLAYBACK_OUTPUT = "goose.rrPlaybackOutputMode"

    private val ephemeralSampleMode = AtomicReference<RrPlaybackOutput?>(null)

    fun isSampleActive(context: Context, isSample: Boolean): Boolean =
        isSample || (NoopApplication.writerAdmissionOrNull(context)?.isSampleMode == true)

    /** Reads the active output mode: ephemeral session value in Sample, durable preference in live. */
    fun load(
        context: Context,
        isSample: Boolean = false,
        defaultMode: RrPlaybackOutput = RrPlaybackOutput.Haptic,
    ): RrPlaybackOutput {
        if (isSampleActive(context, isSample)) {
            return ephemeralSampleMode.get() ?: defaultMode
        }
        return loadFromPrefs(NoopPrefs.of(context), defaultMode)
    }

    /** Persists [mode] in live mode; keeps [mode] in ephemeral session memory only (zero prefs writes) in Sample. */
    fun save(
        context: Context,
        mode: RrPlaybackOutput,
        isSample: Boolean = false,
    ) {
        if (isSampleActive(context, isSample)) {
            ephemeralSampleMode.set(mode)
            return
        }
        saveToPrefs(NoopPrefs.of(context), mode)
    }

    /** Clears the ephemeral Sample-session selection (e.g. on Sample exit or test teardown). */
    fun clearEphemeralSample() {
        ephemeralSampleMode.set(null)
    }

    internal fun loadFromPrefs(
        prefs: SharedPreferences,
        defaultMode: RrPlaybackOutput = RrPlaybackOutput.Haptic,
    ): RrPlaybackOutput =
        RrPlaybackOutput.fromStorageKey(prefs.getString(KEY_RR_PLAYBACK_OUTPUT, null)) ?: defaultMode

    internal fun saveToPrefs(prefs: SharedPreferences, mode: RrPlaybackOutput) {
        prefs.edit().putString(KEY_RR_PLAYBACK_OUTPUT, mode.storageKey).apply()
    }
}
