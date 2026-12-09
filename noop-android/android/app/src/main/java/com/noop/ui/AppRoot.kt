package com.noop.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.noop.prefs.NoopPrefs

/**
 * Shared snapshot-backed store retained in `com.noop.ui` for Goose Coach master switch.
 */
object BottomBarStyleStore {
    var coachEnabled by mutableStateOf(false)
        private set

    fun setCoachEnabled(ctx: Context, value: Boolean) {
        coachEnabled = value
        val app = ctx.applicationContext
        NoopPrefs.setCoachEnabled(app, value)
        CoachBriefScheduler.reschedule(app)
    }

    fun load(ctx: Context) {
        coachEnabled = NoopPrefs.coachEnabled(ctx.applicationContext)
    }
}
