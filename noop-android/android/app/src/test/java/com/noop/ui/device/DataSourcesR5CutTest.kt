package com.noop.ui.device

import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.StepsRecord
import com.noop.ingest.HealthConnectWriter
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * DESIGN-SPEC-R5 §6.1: no outbound Steps or Active energy, and no `Broadcast from the strap` switch (119 + 14 is a
 * standing hard block, so the switch could never do what it said). The phone's own HR broadcast stays.
 */
class DataSourcesR5CutTest {

    private val steps = HealthPermission.getWritePermission(StepsRecord::class)
    private val activeKcal = HealthPermission.getWritePermission(ActiveCaloriesBurnedRecord::class)

    @Test
    fun `no write grant Data Sources can ask for covers steps or active energy`() {
        val asked = HealthConnectWriter.PERMISSIONS + HealthConnectWriter.EXERCISE_PERMISSIONS +
            HealthConnectWriter.VO2MAX_PERMISSIONS + HealthConnectWriter.EXERCISE_ROUTE_PERMISSIONS
        assertFalse(steps in asked)
        assertFalse(activeKcal in asked)
        // What stays: VO2 max and the route are still asked for.
        assertTrue(HealthConnectWriter.VO2MAX_PERMISSIONS.isNotEmpty())
        assertTrue(HealthConnectWriter.EXERCISE_ROUTE_PERMISSIONS.isNotEmpty())
    }

    @Test
    fun `the page state carries no strap broadcast control`() {
        val fields = DataSourcesState::class.java.declaredFields.map { it.name }
        assertTrue(fields.none { it.contains("strapHrBroadcast", ignoreCase = true) })
        assertTrue("hrBroadcast" in fields)
    }

    @Test
    fun `the screen keeps the phone broadcast and drops the strap one`() {
        val src = source("com/noop/ui/device/DataSourcesScreen.kt")
        assertFalse(src.contains("Broadcast from the strap"))
        assertTrue(src.contains("Broadcast from this phone"))
    }

    private fun source(path: String): String =
        listOf(File("src/main/java"), File("app/src/main/java"), File("android/app/src/main/java"))
            .map { File(it, path) }.first { it.exists() }.readText()
}
