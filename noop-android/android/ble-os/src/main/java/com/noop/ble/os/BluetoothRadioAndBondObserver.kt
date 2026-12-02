package com.noop.ble.os

import android.Manifest
import android.app.Activity
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import com.noop.ble.BudgetedScan

/**
 * Module-internal Android broadcast/lifecycle observer in `:ble-os` (`RC-H4 Wave 2`).
 *
 * Delivers OS radio/bond facts via [RadioAndBondListener] without importing `:app`, services,
 * receivers, or `:ble-control`.
 */
internal class BluetoothRadioAndBondObserver(
    private val app: Application,
    private val isBluetoothEnabled: () -> Boolean,
    private val listener: RadioAndBondListener,
) : BroadcastReceiver(), Application.ActivityLifecycleCallbacks, RadioAndBondSource {

    private var radioLost = false
    private var startedActivities = 0
    private var registered = false

    override fun onActivityStarted(activity: Activity) {
        startedActivities++
    }

    override fun onActivityStopped(activity: Activity) {
        startedActivities = (startedActivities - 1).coerceAtLeast(0)
    }

    override fun onActivityResumed(activity: Activity) {
        listener.onActivityResumed()
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit

    override fun register() {
        if (registered) return
        registered = true
        radioLost = !isBluetoothEnabled()
        app.registerActivityLifecycleCallbacks(this)
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED).apply {
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            app.registerReceiver(this, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            app.registerReceiver(this, filter)
        }
    }

    override fun unregister() {
        if (!registered) return
        registered = false
        app.unregisterActivityLifecycleCallbacks(this)
        runCatching { app.unregisterReceiver(this) }
    }

    override fun dispatchBroadcast(intent: Intent) = onReceive(app, intent)
    override fun dispatchActivityStarted(activity: Activity) = onActivityStarted(activity)
    override fun dispatchActivityResumed(activity: Activity) = onActivityResumed(activity)

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                if (Build.VERSION.SDK_INT >= 31 &&
                    app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
                ) return
                val device = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                }
                val address = device?.address ?: return
                listener.onBondStateChanged(
                    intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR),
                    intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR),
                    address,
                    intent.getIntExtra(RadioAndBondSource.EXTRA_BOND_REASON, RadioAndBondSource.NO_BOND_REASON),
                )
            }

            BluetoothAdapter.ACTION_STATE_CHANGED -> {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                val turningOrOff = state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF
                if (turningOrOff && !radioLost) {
                    radioLost = true
                    BudgetedScan.radioOff(app)
                    listener.onRadioLost(state)
                } else if (state == BluetoothAdapter.STATE_ON && radioLost) {
                    radioLost = false
                    listener.onRadioRestored(startedActivities > 0)
                }
            }
        }
    }
}
