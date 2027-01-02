package com.noop.ble.companion

import android.app.ActivityManager
import android.app.ApplicationStartInfo
import android.content.Context
import android.os.Build
import android.os.Process
import androidx.annotation.RequiresApi

internal object CompanionStartup {
    fun reconcile(
        context: Context,
        enabled: Boolean,
        sdk: Int = Build.VERSION.SDK_INT,
        forceStopped: (ApplicationStartInfo) -> Boolean = { it.wasForceStopped() },
        controller: () -> CompanionPresenceController,
    ) = reconcile(enabled, sdk, { currentStartWasStopped(context, forceStopped) }) { controller().reconcile(it) }

    internal fun reconcile(enabled: Boolean, sdk: Int, readReason: () -> Boolean, rearm: (Boolean) -> Unit) {
        if (!enabled) return
        val forceStopped = sdk >= 35 && runCatching(readReason).getOrDefault(false)
        rearm(forceStopped)
    }

    @RequiresApi(35)
    private fun currentStartWasStopped(context: Context, forceStopped: (ApplicationStartInfo) -> Boolean): Boolean {
        val latest = context.getSystemService(ActivityManager::class.java)
            ?.getHistoricalProcessStartReasons(1)?.firstOrNull() ?: return false
        return latest.pid == Process.myPid() && forceStopped(latest)
    }
}
