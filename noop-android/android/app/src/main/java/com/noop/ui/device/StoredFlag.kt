package com.noop.ui.device

import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.noop.ble.PuffinExperiment
import com.noop.prefs.NoopPrefs
import com.noop.ui.designsystem.GooseCoreSwitchRow

/** A stored switch as it is now, also after another page, a sheet or the app itself has changed it. */
@Composable
internal fun rememberStoredFlag(read: () -> Boolean): Boolean {
    val context = LocalContext.current
    val current by rememberUpdatedState(read)
    var on by remember(context) { mutableStateOf(read()) }
    DisposableEffect(context) {
        val watch = PuffinExperiment.from(context).onChange { on = current() }
        val prefs = NoopPrefs.of(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> on = current() }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        on = current()
        onDispose {
            watch.close()
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }
    return on
}

/** A switch over a stored flag. It keeps no value of its own: it shows what is stored, and a tap stores the other one. */
@Composable
internal fun StoredFlagSwitch(
    title: String,
    subtitle: String,
    enabled: Boolean = true,
    stored: () -> Boolean,
    onChange: (Boolean) -> Unit,
) {
    GooseCoreSwitchRow(
        title = title,
        subtitle = subtitle,
        checked = rememberStoredFlag(stored),
        enabled = enabled,
        onCheckedChange = onChange,
    )
}
