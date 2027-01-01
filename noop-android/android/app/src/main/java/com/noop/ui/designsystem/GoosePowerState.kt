package com.noop.ui.designsystem

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat

/** The two power readings the UI gates on. Each is a binder call: read once per screen entry and on change only. */
internal object GoosePowerSignals {
    fun batterySaver(context: Context): Boolean = runCatching {
        (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isPowerSaveMode == true
    }.getOrDefault(false)

    fun thermalAtLeastModerate(context: Context): Boolean = runCatching {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.currentThermalStatus?.let { it >= PowerManager.THERMAL_STATUS_MODERATE } == true
    }.getOrDefault(false)
}

/**
 * Battery Saver as state: read once when the caller enters composition, then kept current by
 * `ACTION_POWER_SAVE_MODE_CHANGED` while it stays composed. No binder call per composition.
 */
@Composable
internal fun rememberBatterySaverOn(): State<Boolean> {
    val context = LocalContext.current.applicationContext
    val on = remember(context) { mutableStateOf(GoosePowerSignals.batterySaver(context)) }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context?, intent: Intent?) {
                if (intent?.action == PowerManager.ACTION_POWER_SAVE_MODE_CHANGED) {
                    on.value = GoosePowerSignals.batterySaver(context)
                }
            }
        }
        val registered = runCatching {
            ContextCompat.registerReceiver(
                context,
                receiver,
                IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.isSuccess
        // A change between the first read and the registration is not broadcast again: read once more.
        on.value = GoosePowerSignals.batterySaver(context)
        onDispose { if (registered) runCatching { context.unregisterReceiver(receiver) } }
    }
    return on
}

/**
 * Battery Saver, or a thermal status of MODERATE or worse (API 29+): the rule the spectral field uses to fall back
 * from its AGSL shader. Held as state, updated by the Battery Saver broadcast and the thermal status listener.
 */
@Composable
internal fun rememberPowerSaveOrModerateThermal(): State<Boolean> {
    val context = LocalContext.current.applicationContext
    val batterySaver = rememberBatterySaverOn()
    val thermal: MutableState<Boolean> = remember(context) { mutableStateOf(GoosePowerSignals.thermalAtLeastModerate(context)) }
    DisposableEffect(context) {
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && power != null) {
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                thermal.value = status >= PowerManager.THERMAL_STATUS_MODERATE
            }
            val added = runCatching { power.addThermalStatusListener(ContextCompat.getMainExecutor(context), listener) }.isSuccess
            thermal.value = GoosePowerSignals.thermalAtLeastModerate(context)
            onDispose { if (added) runCatching { power.removeThermalStatusListener(listener) } }
        } else {
            onDispose {}
        }
    }
    return remember(batterySaver, thermal) { derivedStateOf { batterySaver.value || thermal.value } }
}
