package com.noop.ble

import com.noop.NoopApplication
import com.noop.ble.os.RadioAndBondListener
import com.noop.ble.os.RadioAndBondSource

/**
 * Application-layer adapter connecting `:ble-os`'s [RadioAndBondSource] to [NoopApplication],
 * [WhoopBleClient], [StrapResume], and [WhoopConnectionService] without introducing any
 * `:ble-os -> :app` or `:ble-os -> :ble-control` Gradle dependency.
 */
internal class RadioObserverHost(private val app: NoopApplication) {
    var stopServiceOnLoss: ((Int) -> Unit)? = null

    private val source: RadioAndBondSource = RadioAndBondSource.create(
        app = app,
        isBluetoothEnabled = { WhoopConnectionService.isBluetoothEnabled(app) },
        listener = object : RadioAndBondListener {
            override fun onBondStateChanged(previousState: Int, state: Int, address: String, reason: Int) {
                if (!app.ble.activeDeviceIsWhoop ||
                    !address.equals(app.ble.preferredAddress ?: app.ble.lastDeviceAddress, true)
                ) return
                app.ble.onBondStateChanged(previousState, state, address, reason)
            }

            override fun onRadioLost(adapterState: Int) {
                app.ble.onBluetoothRadioOff()
                stopServiceOnLoss?.invoke(adapterState)
            }

            override fun onRadioRestored(hasStartedActivities: Boolean) {
                when (StrapResume.radioRestore(
                    eligible = StrapResume.eligible(app),
                    appVisible = hasStartedActivities,
                    // A5: battery-exempt, or the owner's CDM presence (an association lets a companion app start a
                    // foreground service from the background). A start the OS still refuses is caught by
                    // StrapResume.startOrDefer and becomes the old deferral.
                    batteryExempt = runCatching {
                        BackgroundHealth.isBatteryExempt(app) || com.noop.prefs.NoopPrefs.companionPresence(app)
                    }.getOrDefault(false),
                )) {
                    StrapResume.RadioRestore.NONE -> Unit
                    StrapResume.RadioRestore.START -> WhoopConnectionService.start(app, restore = true)
                    StrapResume.RadioRestore.DEFER -> StrapResume.defer(app, "radio-on-background")
                }
            }

            override fun onActivityResumed() {
                if (StrapResume.pending(app) && StrapResume.eligible(app)) {
                    WhoopConnectionService.start(app, restore = true)
                }
            }
        },
    )

    fun register() = source.register()
    fun unregister() = source.unregister()
    internal fun onReceive(@Suppress("UNUSED_PARAMETER") context: android.content.Context, intent: android.content.Intent) =
        source.dispatchBroadcast(intent)
    internal fun onActivityStarted(activity: android.app.Activity) = source.dispatchActivityStarted(activity)
    internal fun onActivityResumed(activity: android.app.Activity) = source.dispatchActivityResumed(activity)
}
