package com.noop.notif

import android.content.Context
import androidx.core.content.ContextCompat
import com.noop.R

/**
 * Resolves the Nordic Slate notification badge accent (`@color/notif_accent` = `#48C78E`),
 * falling back to `0xFF48C78E` under offline JVM Robolectric harnesses that mount platform-only
 * resources without merged APK resources (`GooseRestModeTest`).
 */
fun gooseNotifAccentColor(context: Context): Int =
    runCatching { ContextCompat.getColor(context, R.color.notif_accent) }
        .getOrDefault(0xFF48C78E.toInt())
