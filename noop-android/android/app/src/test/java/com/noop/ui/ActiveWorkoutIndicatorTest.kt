package com.noop.ui

import com.noop.analytics.Sport
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins the Today "workout in progress" indicator's pure pieces (the Android half of the iOS
 * ActiveWorkoutIndicatorTests): the sport label + start the card derives straight from [AppViewModel.ActiveWorkout]. Pure /
 * JVM, so no ViewModel (Context) or Compose host is stood up. The one-shot present/consume contract lives on
 * the AndroidViewModel and is verified by the instrumented path; here we pin the value logic the card shows.
 */
class ActiveWorkoutIndicatorTest {

    private fun sport(name: String) = Sport(exerciseType = 0, name = name, isDistanceSport = false)

    private fun workout(startMs: Long, sportName: String) =
        AppViewModel.ActiveWorkout(startMs = startMs, sport = sport(sportName), gpsEnabled = false)

    @Test
    fun activeWorkout_carriesSportAndStartForTheCard() {
        // The card reads the sport label + start directly off the active workout; a null workout means the
        // indicator renders nothing (the `activeWorkout?.let { }` gate in TodayScreen).
        val w = workout(startMs = 100_000, sportName = "Cycling")
        assertEquals("Cycling", w.sport.name)
        assertEquals(100_000L, w.startMs)
    }
}
