package com.noop.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.noop.prefs.NoopPrefs

/**
 * Shared snapshot-backed store retained in `com.noop.ui` for Goose Coach master switch and
 * shared layout inset helpers after retiring the legacy Classic `AppRoot` NavHost shell.
 */
object BottomBarStyleStore {
    var overlay by mutableStateOf(true)
        private set

    var barHeight by mutableStateOf(0.dp)
        internal set

    fun barHeightForContent(): Dp = if (overlay) barHeight else 0.dp

    var coachEnabled by mutableStateOf(false)
        private set

    fun setCoachEnabled(ctx: Context, value: Boolean) {
        coachEnabled = value
        val app = ctx.applicationContext
        NoopPrefs.setCoachEnabled(app, value)
        CoachBriefScheduler.reschedule(app)
    }

    fun load(ctx: Context) {
        val prefs = NoopPrefs.of(ctx.applicationContext)
        overlay = prefs.getBoolean(NoopPrefs.KEY_OVERLAY_BOTTOM_BAR, true)
        coachEnabled = NoopPrefs.coachEnabled(ctx.applicationContext)
    }

    fun set(ctx: Context, value: Boolean) {
        overlay = value
        NoopPrefs.of(ctx.applicationContext).edit()
            .putBoolean(NoopPrefs.KEY_OVERLAY_BOTTOM_BAR, value).apply()
    }
}
