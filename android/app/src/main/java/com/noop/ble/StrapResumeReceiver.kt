package com.noop.ble

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.noop.NoopApplication
import com.noop.canAwaitLiveStartup
import com.noop.prefs.NoopPrefs

class StrapResumeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext as NoopApplication
        if (!app.canAwaitLiveStartup() || !StrapResume.eligible(app)) return
        val action = intent.action!!
        val episode = if (action == Intent.ACTION_BOOT_COMPLETED)
            android.provider.Settings.Global.getInt(app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 0).toLong()
        else app.packageManager.getPackageInfo(app.packageName, 0).lastUpdateTime
        val prefs = NoopPrefs.of(app)
        val key = "strap.resume.seen.$action"
        if (prefs.getLong(key, -1L) == episode) return
        if (!prefs.edit().putLong(key, episode).commit()) return
        if (!StrapResume.bootStartSupported(Build.VERSION.SDK_INT)) StrapResume.defer(app, "unverified-platform")
        else WhoopConnectionService.start(app, restore = true)
    }
}

internal object StrapResume {
    fun bootStartSupported(sdk: Int) = sdk in 26..36

    enum class RadioRestore { NONE, START, DEFER }

    /**
     * What to do when Bluetooth comes back. A visible app may start the service; a background app may
     * only do so when exempt from battery optimisation (a documented foreground-service start
     * exemption), otherwise today's deferral until the app is opened stays.
     */
    fun radioRestore(eligible: Boolean, appVisible: Boolean, batteryExempt: Boolean) = when {
        !eligible -> RadioRestore.NONE
        appVisible || batteryExempt -> RadioRestore.START
        else -> RadioRestore.DEFER
    }

    const val ACTION = "com.noop.ble.action.RESTORE_CONNECTION"
    private const val DEFERRED = "strap.resume.deferred"
    private const val STOPPED = "strap.resume.ownerStopped"

    inline fun startOrDefer(context: Context, stage: String, operation: () -> Unit): Boolean {
        val generation = current(context)
        try {
            operation()
            return true
        } catch (failure: SecurityException) {
            defer(context, "$stage-permission", generation)
        } catch (failure: IllegalStateException) {
            if (Build.VERSION.SDK_INT < 31 || failure !is android.app.ForegroundServiceStartNotAllowedException) throw failure
            defer(context, "$stage-disallowed", generation)
        }
        return false
    }

    private const val GENERATION = "strap.resume.generation"
    private const val DEVICE = "strap.resume.device"
    private const val ADDRESS = "strap.resume.address"
    private const val REASON = "strap.resume.stopReason"
    const val TICKET = "strap.resume.ticket"
    @Volatile private var persistenceFailed = false

    private fun selection(context: Context) =
        (context as? NoopApplication ?: context.applicationContext as? NoopApplication)?.startupIdentity?.snapshot()

    private fun persist(edit: android.content.SharedPreferences.Editor): Boolean {
        // A failed commit may already have changed the process-local preferences.
        persistenceFailed = !edit.commit()
        return !persistenceFailed
    }

    fun ownerStopped(context: Context) = persistenceFailed || NoopPrefs.of(context).getBoolean(STOPPED, false)

    @Synchronized fun ownerAction(context: Context, stopped: Boolean) {
        val prefs = NoopPrefs.of(context)
        val target = selection(context)
        persist(prefs.edit().putBoolean(STOPPED, stopped).remove(DEFERRED)
            .putLong(GENERATION, prefs.getLong(GENERATION, 0L) + 1)
            .putString(DEVICE, target?.activeDeviceId).putString(ADDRESS, target?.activePeripheralId)
            .putString(REASON, if (stopped) "user" else null))
    }

    @Synchronized fun ticket(context: Context): Long? {
        if (ownerStopped(context)) return null
        val prefs = NoopPrefs.of(context)
        val target = selection(context) ?: return null
        val generation = prefs.getLong(GENERATION, 0L)
        if (generation > 0 && matches(context, generation)) return generation
        val next = generation + 1
        return next.takeIf { persist(prefs.edit().putLong(GENERATION, next).putBoolean(STOPPED, false)
            .putString(DEVICE, target.activeDeviceId).putString(ADDRESS, target.activePeripheralId)
            .remove(REASON).remove(DEFERRED)) }
    }

    @Synchronized fun matches(context: Context, ticket: Long): Boolean {
        val prefs = NoopPrefs.of(context)
        val target = selection(context) ?: return false
        return !ownerStopped(context) && ticket > 0 && ticket == prefs.getLong(GENERATION, 0L) &&
            target.activeDeviceId == prefs.getString(DEVICE, null) &&
            target.activePeripheralId.equals(prefs.getString(ADDRESS, null), true)
    }

    fun current(context: Context) = NoopPrefs.of(context).getLong(GENERATION, 0L)

    @Synchronized fun resumed(context: Context, ticket: Long): Boolean =
        matches(context, ticket) && persist(NoopPrefs.of(context).edit().remove(DEFERRED))

    @Synchronized fun defer(context: Context, reason: String, generation: Long = current(context)) {
        if (ownerStopped(context) || generation != current(context)) return
        val prefs = NoopPrefs.of(context)
        val reasons = prefs.getString(DEFERRED, null)?.split(",").orEmpty() + reason
        persist(prefs.edit().putString(DEFERRED, reasons.distinct().joinToString(",")))
    }
    fun pending(context: Context) = NoopPrefs.of(context).contains(DEFERRED)

    fun permitted(context: Context): Boolean {
        fun granted(permission: String) =
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        return if (Build.VERSION.SDK_INT >= 31)
            granted(Manifest.permission.BLUETOOTH_CONNECT) && granted(Manifest.permission.BLUETOOTH_SCAN)
        else granted(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    fun target(app: NoopApplication): Pair<String, WhoopModel>? {
        val selected = app.startupIdentity.snapshot() ?: return null
        if (selected.activeIsWhoop != true || selected.sourceActiveId != selected.activeDeviceId) return null
        val address = selected.activePeripheralId ?: return null
        val remembered = NoopPrefs.lastDevice(app) ?: return null
        if (NoopPrefs.of(app).getString(NoopPrefs.KEY_LAST_DEVICE_MODEL, null) != remembered.second.name ||
            !address.equals(remembered.first, true) ||
            !android.bluetooth.BluetoothAdapter.checkBluetoothAddress(address.uppercase())) return null
        return remembered.takeIf { app.persistedWhoopModelOrNull()?.let { model -> model == it.second } != false }
    }

    fun eligible(app: NoopApplication) = NoopPrefs.backgroundConnection(app) && !ownerStopped(app) &&
        permitted(app) && WhoopConnectionService.isBluetoothEnabled(app) && target(app) != null
}
