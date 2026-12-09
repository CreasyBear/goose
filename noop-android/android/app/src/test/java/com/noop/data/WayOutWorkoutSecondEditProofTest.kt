package com.noop.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * Way-out behaviour proof, risk "second edit of a workout duplicates it".
 *
 * After the first edit, the Workout route still holds its pre-edit snapshot (GooseRoot.kt:763 reads
 * `activeRoute.workoutSnapshot`, which nothing updates) and the detail screen keeps the edited row only in a
 * plain `remember(workout)` (GooseWorkouts.kt:1453, set at :1585). Push any child (dose, body load, previous
 * sessions) and come back, and the screen shows the ORIGINAL row again. A second edit then passes that
 * original as `replacing`; it is already gone, so the first edit's row is never deleted.
 *
 * This test drives the repository with exactly those two calls and asks for one workout at the end.
 * The UI fix makes the second call pass the saved row. Not run: written without a build.
 */
class WayOutWorkoutSecondEditProofTest {

    private fun row(startTs: Long, sport: String) =
        WorkoutRow(deviceId = "whoop-active", startTs = startTs, endTs = startTs + 1_800L, sport = sport, source = "manual")

    @Test fun secondEditFromThePreEditSnapshotLeavesOneWorkout() = runBlocking {
        val stored = LinkedHashMap<Triple<String, Long, String>, WorkoutRow>()
        val repo = WhoopRepository(dao(stored))
        val original = row(startTs = 36_000L, sport = "Running")
        stored[Triple(original.deviceId, original.startTs, original.sport)] = original

        // Edit 1: move the start by 30 minutes. The screen passes the row it shows as `replacing`.
        val firstEdit = row(startTs = 37_800L, sport = "Running")
        repo.saveManualWorkout(firstEdit, replacing = original)
        assertEquals(listOf(firstEdit), stored.values.toList())

        // Back from a child screen: the route now holds the saved row, so the screen passes `firstEdit`.
        // The route half lives in GooseRoot.replaceWorkoutEntry and is not reached by this test.
        val secondEdit = row(startTs = 36_000L, sport = "Cycling")
        repo.saveManualWorkout(secondEdit, replacing = firstEdit)

        assertEquals("two edits of one workout must leave one workout", 1, stored.size)
    }

    private fun dao(stored: MutableMap<Triple<String, Long, String>, WorkoutRow>): WhoopDao = Proxy.newProxyInstance(
        WhoopDao::class.java.classLoader,
        arrayOf(WhoopDao::class.java),
    ) { _, method, args ->
        when (method.name) {
            "upsertWorkouts" -> {
                @Suppress("UNCHECKED_CAST")
                val rows = args!![0] as List<WorkoutRow>
                rows.forEach { stored[Triple(it.deviceId, it.startTs, it.sport)] = it }
                Unit
            }
            "deleteWorkoutByKey" -> {
                stored.remove(Triple(args!![0] as String, args[1] as Long, args[2] as String))
                Unit
            }
            else -> throw AssertionError("unexpected DAO call ${method.name}")
        }
    } as WhoopDao
}
