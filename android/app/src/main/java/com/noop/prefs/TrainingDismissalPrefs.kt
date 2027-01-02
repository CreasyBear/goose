package com.noop.prefs

import android.content.Context
import com.noop.NoopApplication

/** The same active-strap dismissal spans supplied to the daily core pass. */
internal suspend fun dismissedTrainingWorkouts(context: Context): List<String> {
    val app = context.applicationContext as NoopApplication
    return app.repository.dismissedDetectedUnion(app.activeDeviceId).map { "${it.startTs}:${it.endTs}" }
}
