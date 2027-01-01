package com.noop.ui.designsystem

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.noop.prefs.TemperatureUnit
import com.noop.prefs.UnitPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The stored temperature unit, read once per screen entry instead of on every composition.
 *
 * The first frame already shows the stored unit: the state starts from `UnitPrefs.temperature`, which answers from
 * the in-memory SharedPreferences map once the prefs file is loaded (the app reads NoopPrefs at start), so there is
 * no flash of the other unit. The same read then runs once on the IO dispatcher, the way Today reads its unit
 * (`TodayPresenter`), and replaces the value only if it differs.
 */
@Composable
internal fun rememberStoredTemperatureUnit(): TemperatureUnit {
    val context = LocalContext.current
    var unit by remember(context) { mutableStateOf(UnitPrefs.temperature(context)) }
    LaunchedEffect(context) {
        val stored = withContext(Dispatchers.IO) { UnitPrefs.temperature(context) }
        if (stored != unit) unit = stored
    }
    return unit
}
