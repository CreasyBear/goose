package com.noop.ui

import android.content.Context
import android.text.format.DateFormat
import com.noop.analytics.ClockFormat
import com.noop.analytics.ClockFormatPreference
import com.noop.prefs.NoopPrefs

/**
 * #1821: the app-side reader for the Clock format setting - the Android twin of Apple's `AppClock`.
 *
 * The label helpers in `SleepTimeLabels` take an `is24h` flag rather than a `Context`, deliberately, so
 * they stay pure and unit-testable (`axisEdgeLabel` already worked that way). This is the one place that
 * turns a Context into that flag, so no caller has to know how the preference is stored or that "system"
 * means the device switch rather than the region default.
 */
object ClockPrefs {
    /**
     * Auto-inferred OS clock format (Bucket 1): follows Android's system 12h/24h setting live when
     * no explicit override is persisted.
     */
    fun preference(context: Context): ClockFormatPreference =
        ClockFormatPreference.from(
            NoopPrefs.of(context).getString(NoopPrefs.KEY_CLOCK_FORMAT, null),
        )

    /** Retained for source compatibility; clearing to SYSTEM defers to the OS clock format. */
    fun setPreference(context: Context, preference: ClockFormatPreference) {
        NoopPrefs.of(context).edit().apply {
            if (preference == ClockFormatPreference.SYSTEM) remove(NoopPrefs.KEY_CLOCK_FORMAT)
            else putString(NoopPrefs.KEY_CLOCK_FORMAT, preference.stored())
        }.apply()
    }

    /** Pure resolver for tests: explicit override wins if present, else [systemUses24Hour]. */
    fun resolveUses24Hour(storedPref: String?, systemUses24Hour: Boolean): Boolean =
        ClockFormat.uses24Hour(ClockFormatPreference.from(storedPref), systemUses24Hour)

    /** Resolved: auto-inferred live from [DateFormat.is24HourFormat] when unset. */
    fun uses24Hour(context: Context): Boolean =
        resolveUses24Hour(
            storedPref = NoopPrefs.of(context).getString(NoopPrefs.KEY_CLOCK_FORMAT, null),
            systemUses24Hour = DateFormat.is24HourFormat(context),
        )
}
