package com.noop.ui.strain

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

/** The loaded snapshot, else the one already mounted (a reload after an edit); null only before the first load. */
internal fun <T : Any> holdMountedSnapshot(loaded: T?, mounted: T?): T? = loaded ?: mounted

/**
 * The distance unit as one value the whole page reads (round-3 nit): the header, the snapshot cache key, the loader
 * and the splits all take this, and a change to the pref while the page is up re-reads it once for all of them.
 */
@Composable
internal fun rememberDistanceUnitSystem(): com.noop.prefs.UnitSystem {
    val context = LocalContext.current
    var unit by remember(context) { mutableStateOf(com.noop.prefs.UnitPrefs.distanceSystem(context)) }
    androidx.compose.runtime.DisposableEffect(context) {
        val prefs = com.noop.prefs.NoopPrefs.of(context)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == com.noop.prefs.NoopPrefs.KEY_DISTANCE_UNIT_SYSTEM || key == com.noop.prefs.NoopPrefs.KEY_UNIT_SYSTEM) {
                unit = com.noop.prefs.UnitPrefs.distanceSystem(context)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return unit
}
