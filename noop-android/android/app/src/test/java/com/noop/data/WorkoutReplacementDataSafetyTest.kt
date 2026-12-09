package com.noop.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class WorkoutReplacementDataSafetyTest {

    private data class Call(val name: String, val args: List<Any?>)

    private fun row(
        deviceId: String,
        sport: String,
        source: String,
        startTs: Long = 1_000L,
    ) = WorkoutRow(
        deviceId = deviceId,
        startTs = startTs,
        endTs = startTs + 900L,
        sport = sport,
        source = source,
    )

    @Test fun detectedReplacementWriteFailureLeavesLegacyRowUntouched() = runBlocking {
        val calls = mutableListOf<Call>()
        var legacyRowPresent = true
        val repo = WhoopRepository(
            dao(calls, onDeleteBySport = { legacyRowPresent = false }, failUpsert = true),
        )
        val legacy = row("whoop-archived-noop", "detected", "whoop-archived-noop")
        val manual = row("whoop-active", "Running", "manual")

        var threw = false
        try {
            repo.saveManualWorkout(manual, replacing = legacy)
        } catch (_: IllegalStateException) {
            threw = true
        }

        assertTrue("the failed replacement write must be reported", threw)
        assertTrue("the legacy row must not be deleted before replacement succeeds", legacyRowPresent)
        assertEquals(listOf("upsertWorkouts"), calls.map { it.name })
    }

    @Test fun detectedReplacementWritesThenMarksAndDeletesTheOriginal() = runBlocking {
        val calls = mutableListOf<Call>()
        val repo = WhoopRepository(dao(calls))
        val legacy = row("whoop-archived-noop", "detected", "whoop-archived-noop")
        val manual = row("whoop-active", "Running", "manual")

        repo.saveManualWorkout(manual, replacing = legacy)

        assertEquals(
            listOf("upsertWorkouts", "insertDismissed", "deleteWorkoutsBySport"),
            calls.map { it.name },
        )
        assertEquals("whoop-archived-noop", calls.last().args[0])
    }

    @Test fun relabelDeletesTheActualArchivedComputedNamespace() = runBlocking {
        val calls = mutableListOf<Call>()
        val repo = WhoopRepository(dao(calls))
        val legacy = row("whoop-archived-noop", "detected", "whoop-archived-noop")

        repo.relabelDetected(legacy, sport = "Running", strapDeviceId = "whoop-active")

        assertEquals(
            listOf("upsertWorkouts", "insertDismissed", "deleteWorkoutsBySport"),
            calls.map { it.name },
        )
        assertEquals("whoop-archived-noop", calls.last().args[0])
        assertEquals("detected", calls.last().args[1])
        assertEquals(legacy.startTs, calls.last().args[2])
        @Suppress("UNCHECKED_CAST")
        val marker = (calls[1].args[0] as List<DismissedWorkout>).single()
        assertEquals("whoop-archived-noop", marker.deviceId)
        assertEquals(legacy.startTs, marker.startTs)
        assertEquals(legacy.endTs, marker.endTs)
        @Suppress("UNCHECKED_CAST")
        val inserted = (calls.first().args[0] as List<WorkoutRow>).single()
        assertEquals("whoop-active", inserted.deviceId)
        assertEquals("manual", inserted.source)
        assertEquals("Running", inserted.sport)
    }

    @Test fun movedManualEditWritesReplacementBeforeDeletingOriginal() = runBlocking {
        val calls = mutableListOf<Call>()
        val repo = WhoopRepository(dao(calls))
        val original = row("whoop-active", "Running", "manual")
        val moved = original.copy(startTs = original.startTs + 60L, endTs = original.endTs + 60L)

        repo.saveManualWorkout(moved, replacing = original)

        assertEquals(listOf("upsertWorkouts", "deleteWorkoutByKey"), calls.map { it.name })
    }

    @Test fun movedManualWriteFailureLeavesOriginalUntouched() = runBlocking {
        val calls = mutableListOf<Call>()
        var originalPresent = true
        val repo = WhoopRepository(
            dao(calls, onDeleteByKey = { originalPresent = false }, failUpsert = true),
        )
        val original = row("whoop-active", "Running", "manual")
        val moved = original.copy(startTs = original.startTs + 60L, endTs = original.endTs + 60L)

        var threw = false
        try {
            repo.saveManualWorkout(moved, replacing = original)
        } catch (_: IllegalStateException) {
            threw = true
        }

        assertTrue("the failed replacement write must be reported", threw)
        assertTrue("the original manual row must survive a failed replacement write", originalPresent)
        assertEquals(listOf("upsertWorkouts"), calls.map { it.name })
    }

    /** D22: the shared save carries a recorded route to the edited row's new key, and only once the write succeeded. */
    @Test fun anEditMovesItsRecordedRouteOnlyAfterTheWriteSucceeds() = runBlocking<Unit> {
        val dir = java.nio.file.Files.createTempDirectory("route-points").toFile()
        val original = row("whoop-active", "Running", "manual")
        val moved = original.copy(startTs = original.startTs + 60L, endTs = original.endTs + 60L, sport = "Trail Run")
        val csv = "1000,51.5,-0.12,\n6000,51.501,-0.121,12.0\n"
        java.io.File(dir, com.noop.location.RoutePointStore.fileName(original.startTs, original.sport)).writeText(csv)

        val failing = WhoopRepository(dao(mutableListOf(), failUpsert = true)).apply { routePointsDir = dir }
        runCatching { failing.saveManualWorkout(moved, replacing = original) }
        assertTrue("a failed edit leaves the route on the row that still exists",
            java.io.File(dir, com.noop.location.RoutePointStore.fileName(original.startTs, original.sport)).isFile)

        val repo = WhoopRepository(dao(mutableListOf())).apply { routePointsDir = dir }
        repo.saveManualWorkout(moved, replacing = original)
        assertEquals(csv, java.io.File(dir, com.noop.location.RoutePointStore.fileName(moved.startTs, moved.sport)).readText())
        assertTrue(!java.io.File(dir, com.noop.location.RoutePointStore.fileName(original.startTs, original.sport)).exists())
        dir.deleteRecursively()
    }

    private fun dao(
        calls: MutableList<Call>,
        onDeleteBySport: () -> Unit = {},
        onDeleteByKey: () -> Unit = {},
        failUpsert: Boolean = false,
    ): WhoopDao = Proxy.newProxyInstance(
        WhoopDao::class.java.classLoader,
        arrayOf(WhoopDao::class.java),
    ) { _, method, args ->
        calls += Call(method.name, args?.toList().orEmpty())
        when (method.name) {
            "upsertWorkouts" -> if (failUpsert) throw IllegalStateException("write failed") else Unit
            "insertDismissed" -> Unit
            "deleteWorkoutsBySport" -> {
                onDeleteBySport()
                Unit
            }
            "deleteWorkoutByKey" -> {
                onDeleteByKey()
                Unit
            }
            else -> throw AssertionError("unexpected DAO call ${method.name}")
        }
    } as WhoopDao
}
