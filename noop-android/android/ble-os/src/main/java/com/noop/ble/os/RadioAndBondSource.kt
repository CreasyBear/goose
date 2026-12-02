package com.noop.ble.os

import android.app.Activity
import android.app.Application
import android.content.Intent

/**
 * Callbacks delivered by [RadioAndBondSource] for Bluetooth radio state, bond transitions,
 * and process activity lifecycle without coupling `:ble-os` to `:app` or `:ble-control`.
 */
interface RadioAndBondListener {
    fun onBondStateChanged(previousState: Int, state: Int, address: String, reason: Int)
    fun onRadioLost(adapterState: Int)
    fun onRadioRestored(hasStartedActivities: Boolean)
    fun onActivityResumed()
}

/**
 * Process-level Bluetooth radio, bond, and activity-resume subscription exported by `:ble-os`.
 */
interface RadioAndBondSource {
    fun register()
    fun unregister()
    fun dispatchBroadcast(intent: Intent)
    fun dispatchActivityStarted(activity: Activity)
    fun dispatchActivityResumed(activity: Activity)

    companion object {
        const val EXTRA_BOND_REASON = "android.bluetooth.device.extra.REASON"
        const val NO_BOND_REASON = -1

        fun create(
            app: Application,
            isBluetoothEnabled: () -> Boolean,
            listener: RadioAndBondListener,
        ): RadioAndBondSource = BluetoothRadioAndBondObserver(app, isBluetoothEnabled, listener)
    }
}
