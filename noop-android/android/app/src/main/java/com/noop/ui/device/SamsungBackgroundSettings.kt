package com.noop.ui.device

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings

internal object SamsungBackgroundSettings {
    fun visible(manufacturer: String = Build.MANUFACTURER) = manufacturer.equals("Samsung", ignoreCase = true)

    fun open(context: Context) {
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.packageName))
        val target = target(fallback) { intent ->
            context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.exported == true
        }
        if (target !== fallback) {
            try {
                context.startActivity(target)
                return
            } catch (_: ActivityNotFoundException) {
                // Device Care changed between resolution and launch.
            } catch (_: SecurityException) {
                // Some Device Care builds restrict the exported activity.
            }
        }
        context.startActivity(fallback)
    }

    internal fun target(fallback: Intent, exported: (Intent) -> Boolean): Intent =
        Intent("com.samsung.android.sm.ACTION_OPEN_CHECKABLE_LISTACTIVITY")
            .setPackage("com.samsung.android.lool")
            .putExtra("activity_type", 2)
            .takeIf(exported) ?: fallback
}
