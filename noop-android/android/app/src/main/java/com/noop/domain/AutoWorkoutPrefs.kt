package com.noop.domain

import android.content.Context

/**
 * Dismissed auto-workout detection spans ("startSec:endSec" tokens, twin of iOS
 * "workouts.autoDetectDismissed").
 */
object AutoWorkoutPrefs {
    private const val FILE = "noop_auto_workout_prefs"
    private const val KEY_DISMISSED = "workouts.autoDetectDismissed"

    fun dismissedTokens(ctx: Context): List<String> =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getStringSet(KEY_DISMISSED, emptySet()).orEmpty().toList()
}
