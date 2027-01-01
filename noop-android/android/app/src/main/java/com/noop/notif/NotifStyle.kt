package com.noop.notif

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.noop.R
import com.noop.sample.inSample

/**
 * Resolves the Nordic Slate notification badge accent (`@color/notif_accent` = `#48C78E`),
 * falling back to `0xFF48C78E` under offline JVM Robolectric harnesses that mount platform-only
 * resources without merged APK resources (`GooseRestModeTest`).
 */
fun gooseNotifAccentColor(context: Context): Int =
    runCatching { ContextCompat.getColor(context, R.color.notif_accent) }
        .getOrDefault(0xFF48C78E.toInt())

/**
 * Whether a notice may go up: the user allows them, and this is not the sample ([inSample]). A notice
 * and what its buttons carry belong to the whole app, so one from the sample would take the place of the user's own. Every
 * notifier asks this before it makes the first `PendingIntent`.
 */
internal fun mayNotify(context: Context): Boolean =
    !inSample() && NotificationManagerCompat.from(context).areNotificationsEnabled()
