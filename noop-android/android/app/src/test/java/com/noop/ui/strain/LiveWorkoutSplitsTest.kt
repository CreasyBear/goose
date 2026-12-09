package com.noop.ui.strain

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import com.noop.analytics.RouteMath
import com.noop.location.RoutePoint
import com.noop.prefs.UnitSystem
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.goose.TimedDatum
import com.noop.ui.strain.GooseWorkoutHrMath.ZoneModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** R5-05: the live screen's time-in-zone strip and "Last split" readout. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp-280dpi")
class LiveWorkoutSplitsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val startS = 1_796_000_000L
    private val model = ZoneModel(maxHr = 200.0)

    /** ~2.2 km north at ~2.78 m/s (one fix every 2 s), with a heart rate sample every 5 s. */
    private val points = (0 until 400).map { RoutePoint(it * 0.00005, 0.0, (startS + it * 2L) * 1000L) }
    private val samples = (startS..startS + 800 step 5).map { TimedDatum(it, 150.0) }

    @Test
    fun `the newest full split and the zone shares so far`() {
        val state = liveSplitState(points, samples, startS, startS + 800, model, UnitSystem.METRIC)

        val kmS = 1000.0 / (RouteMath.haversineMeters(RouteMath.LatLng(0.0, 0.0), RouteMath.LatLng(0.00005, 0.0)) / 2.0)
        val pace = com.noop.ui.UnitFormatter.paceFromSecPerKm(kmS, UnitSystem.METRIC)
        assertEquals("2 · $pace · 150 bpm", state.lastSplit)
        val z = GooseWorkoutHrMath.zoneForBpm(150.0, model)!!
        assertEquals(1f, state.zoneFractions[z - 1], 1e-6f)
        assertEquals(1f, state.zoneFractions.sum(), 1e-6f)
        assertEquals(800.0 / 60.0, state.zoneMinutes[z - 1], 0.01)
    }

    @Test
    fun `no GPS fixes gives zones but no split`() {
        val state = liveSplitState(emptyList(), samples, startS, startS + 800, model, UnitSystem.METRIC)
        assertNull(state.lastSplit)
        assertEquals(1f, state.zoneFractions.sum(), 1e-6f)
    }

    @Test
    fun `the strip renders the last split and the time in each zone`() {
        val state = liveSplitState(points, samples, startS, startS + 800, model, UnitSystem.IMPERIAL)
        compose.setContent { GooseTheme { LiveTimeInZone(state) } }
        compose.onNodeWithText("Time in zone", substring = true, ignoreCase = true).assertExists()
        compose.onNodeWithText("Last split").assertExists()
        compose.onNodeWithText(state.lastSplit!!).assertExists()
        compose.onAllNodesWithText("/mi", substring = true).assertCountEquals(1)
    }

    @Test
    fun `a route without times says so once and never shows a distance dash (B6 a)`() {
        compose.setContent { GooseTheme { WorkoutSplits(null, UnitSystem.METRIC, workoutDistanceM = 10_020.0, untimedRoute = true) } }
        compose.onNodeWithText("This route came without times, so it can’t be split").assertExists()
        compose.onAllNodesWithText("—").assertCountEquals(0)
        compose.onNodeWithText("Distance").assertDoesNotExist()
    }

    @Test
    fun `waiting for heart rate draws dashes in every zone and keeps the GPS split live (06g)`() {
        val state = liveSplitState(points, emptyList(), startS, startS + 800, model, UnitSystem.METRIC)
        assertEquals(false, state.hasHr)
        assertEquals(List(5) { "—" }, liveZoneCellValues(state))
        assertEquals("2", state.lastSplit!!.substringBefore(" ·"))
        assertEquals(false, state.lastSplit!!.contains("bpm"))
        compose.setContent { GooseTheme { LiveTimeInZone(state) } }
        compose.onAllNodesWithText("—").assertCountEquals(5)
        compose.onNodeWithText("Mostly", substring = true, ignoreCase = true).assertDoesNotExist()
        compose.onNodeWithText("Waiting", substring = true, ignoreCase = true).assertDoesNotExist()
        compose.onNodeWithText("Last split").assertExists()
    }

    @Test
    fun `with heart rate the five cells carry minutes and the dominant zone is named`() {
        val state = liveSplitState(points, samples, startS, startS + 800, model, UnitSystem.METRIC)
        val z = GooseWorkoutHrMath.zoneForBpm(150.0, model)!!
        val cells = liveZoneCellValues(state)
        assertEquals("13m", cells[z - 1])
        assertEquals(4, cells.count { it == "0m" })
        compose.setContent { GooseTheme { LiveTimeInZone(state) } }
        compose.onNodeWithText("Mostly Z$z", ignoreCase = true).assertExists()
        listOf("Z1", "Z2", "Z3", "Z4", "Z5").forEach { compose.onNodeWithText(it).assertExists() }
    }

    @Test
    fun `an hour or more in a zone reads as hours and minutes`() {
        val state = LiveSplitState(null, List(5) { 0f }, listOf(0.0, 0.0, 65.4, 0.0, 0.0))
        assertEquals("1:05", liveZoneCellValues(state)[2])
        assertEquals("Waiting for heart rate… distance and pace are live", liveWaitingCaption(gpsEnabled = true))
        assertEquals("Waiting for heart rate…", liveWaitingCaption(gpsEnabled = false))
    }

    // ---- §6.3 live major: Live · sport, elapsed Monument, GPS distance, heart now ----

    /** The §6.3 fixture: 24:10 elapsed, 5.02 km, 4:49 /km avg (1450 s / 5.02 km = 288.8 s/km). */
    private val fixturePace = 1450.0 / 5.02

    @Test
    fun `the live major reads Live and the sport, the elapsed time, the distance and the heart now`() {
        val t = liveMajorText("Running", 1450L, 5020.0, bpm = 152, zone = 3, paceSecPerKm = fixturePace, system = UnitSystem.METRIC)
        assertEquals("Live · Running", t.kicker)
        assertEquals("24:10", t.value)
        assertEquals("5.0 km", t.comparison)
        assertEquals("152 bpm · Z3 · 4:49 /km avg", t.context)
        val mi = liveMajorText("Running", 1450L, 5020.0, bpm = 152, zone = 3, paceSecPerKm = fixturePace, system = UnitSystem.IMPERIAL)
        assertEquals("3.1 mi", mi.comparison)
        assertEquals("152 bpm · Z3 · 7:45 /mi avg", mi.context)
    }

    @Test
    fun `elapsed reads mm ss under an hour and h mm ss from an hour on`() {
        assertEquals("00:00", formatLiveElapsed(0L))
        assertEquals("59:59", formatLiveElapsed(3599L))
        assertEquals("1:00:00", formatLiveElapsed(3600L))
        assertEquals("1:02:03", formatLiveElapsed(3723L))
    }

    @Test
    fun `missing optional parts are left out, never dashed beside a real number`() {
        val indoor = liveMajorText("HIIT", 600L, null, bpm = 98, zone = null, paceSecPerKm = null, system = UnitSystem.METRIC)
        assertNull(indoor.comparison)
        assertEquals("98 bpm · below Z1", indoor.context)
    }

    @Test
    fun `waiting for heart rate the major says HR dash and keeps the GPS figures live (06g)`() {
        val t = liveMajorText("Running", 1450L, 5020.0, bpm = null, zone = null, paceSecPerKm = fixturePace, system = UnitSystem.METRIC)
        assertEquals("24:10", t.value)
        assertEquals("5.0 km", t.comparison)
        assertEquals("HR — · 4:49 /km avg", t.context)
        assertEquals(false, t.context.contains("bpm"))
        assertEquals("HR —", liveMajorText("Running", 30L, null, null, null, null, UnitSystem.METRIC).context)
    }

    // ---- R4 A1: the session page never calls a phone-recorded route untimed ----

    private fun sessionPage(loaded: WorkoutDetailLoaded) {
        val zone = java.time.ZoneOffset.UTC
        val endS = startS + 22L
        val w = com.noop.data.WorkoutRow(
            deviceId = "strap", startTs = startS, endTs = endS, sport = "Running", source = "strap",
            durationS = 22.0, avgHr = null, maxHr = null, strain = 0.0, distanceM = 61.0,
        )
        val derived = WorkoutDetailDerived(
            maxHr = 190,
            zoneBreakdown = WorkoutZoneMath.resolveZoneBreakdown(null, emptyList(), com.noop.ui.goose.EpochWindow(startS, endS), 190, 60.0),
            hrrGeometry = GooseWorkoutHrMath.buildHrrGeometry(startS, endS, 120L, false, null, null, null),
            datasetKey = com.noop.ui.goose.DatasetKey("strap", "workout_hr:Running", "$startS:$endS", "UTC", 1L),
        )
        compose.setContent {
            GooseTheme {
                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.requiredHeight(androidx.compose.ui.unit.Dp(4_000f))) {
                    WorkoutSessionContent(
                        workout = w, workoutDate = java.time.LocalDate.ofEpochDay(startS / 86_400L), zone = zone,
                        loaded = loaded, derived = derived, pkLoad = com.noop.ui.biohack.WorkoutPkLoadResult(),
                        distanceUnitSystem = UnitSystem.METRIC, currentRpe = null, canEditOrDelete = false, previousSessions = emptyList(),
                        onBack = {}, onPreviousSessions = null, onScrubTimestampChanged = {}, onSelectRpe = {},
                        onOpenExerciseProgression = {}, onOpenDoseDetail = { _, _ -> }, onOpenBodyLoadPk = {}, onEdit = {}, onDelete = {},
                    )
                }
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun `a timed route under 100 m is never labelled as an untimed import`() {
        val short = (0 until 12).map { RoutePoint(it * 0.00005, 0.0, (startS + it * 2L) * 1000L) } // ~61 m, a time on every fix
        sessionPage(
            WorkoutDetailLoaded(
                routePoints = short,
                routeTrack = resolveRouteTrackPoints(short, null, startS, startS + 22L),
                splits = WorkoutSplitMath.compute(short, WorkoutSplitMath.METERS_PER_KM, emptyList(), null),
            ),
        )
        compose.onNodeWithText("timestamps unavailable", substring = true).assertDoesNotExist()
        compose.onNodeWithText("came without times", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Under 100 m · too short to split").assertExists()
    }

    @Test
    fun `an imported polyline without times still says so in the major and the splits (06e control)`() {
        val track = listOf(TimedRoutePoint(0.0, 0.0, startS), TimedRoutePoint(0.0005, 0.0, startS + 22L))
        sessionPage(WorkoutDetailLoaded(routePoints = null, routeTrack = track, splits = null))
        compose.onNodeWithText("imported route, timestamps unavailable").assertExists()
        compose.onNodeWithText("This route came without times, so it can’t be split").assertExists()
    }
}

