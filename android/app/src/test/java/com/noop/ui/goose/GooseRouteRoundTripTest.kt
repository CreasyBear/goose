package com.noop.ui.goose

import com.noop.domain.EpochWindow
import com.noop.domain.GooseChartRange

import com.noop.ui.biohack.GoosePkTab
import com.noop.ui.presenter.FoodChild
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.JournalCohortView
import com.noop.ui.presenter.LogicalDay
import com.noop.ui.presenter.SleepChartViewMode
import com.noop.ui.presenter.WorkoutChartSection
import com.noop.ui.presenter.decodeRoute
import com.noop.ui.presenter.encodeRoute
import com.noop.ui.presenter.workoutHistoryTarget
import com.noop.ui.sleep.SleepNightSection
import com.noop.ui.strain.WorkoutResolution
import com.noop.ui.strain.resolveWorkout
import com.noop.ui.trends.GooseMetricKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset
import java.util.TimeZone

class GooseRouteRoundTripTest {
    private val journalSelected = GooseRoute.JournalEvidence("coffee", "hrv", JournalCohortView.TIMELINE, journalSelectionId = "selection-A")
    private val sampleWorkout = GooseRoute.Workout("fixture", "demo", "lifting", 120, 360, WorkoutChartSection.ZONES)

    private val routes = listOf(
        GooseRoute.RecoveryDetail(GooseChartRange.D7, 20772),
        GooseRoute.MetricHistory(GooseMetricKey.Hrv, GooseChartRange.D90, 20771, true, false),
        GooseRoute.MetricHistory(GooseMetricKey.Hrv, GooseChartRange.D90, 20771, false, true),
        GooseRoute.SleepNight(20770, SleepChartViewMode.TRACKS),
        GooseRoute.DayTimeline(20769, "stress"),
        sampleWorkout,
        GooseRoute.JournalEvidence("coffee", "hrv", JournalCohortView.TIMELINE),
        journalSelected,
        GooseRoute.BloodworkVault("ferritin"),
        GooseRoute.Timeline36h(20772),
        GooseRoute.RrOscilloscope(20772, 1),
        GooseRoute.StrainDetail(), GooseRoute.StrainDetail(20772), GooseRoute.StrainDetail(null, true), GooseRoute.StrainDetail(20772, true),
        GooseRoute.Health, GooseRoute.Ecg, GooseRoute.LocalBackupExport, GooseRoute.Journal,
        GooseRoute.LiveHrStress, GooseRoute.StrapHub, GooseRoute.SleepPlanner, GooseRoute.Settings,
        GooseRoute.Stress, GooseRoute.Breathe, GooseRoute.LiveWorkout, GooseRoute.BiohackLab,
        GooseRoute.BodyLoadPk(), GooseRoute.BodyLoadPk(GoosePkTab.CALENDAR, 20772, "caffeine"),
        GooseRoute.PreviousDoses("d-A"), GooseRoute.PreviousSessions(sampleWorkout),
        GooseRoute.StackDetail("d-A"), GooseRoute.DoseDetail("d-A", 20772),
        requireNotNull(decodeRoute("food_energy\u001FLOG", emptyList())),
        requireNotNull(decodeRoute("food_energy\u001FENERGY", emptyList())),
        requireNotNull(decodeRoute("food_energy\u001FPLAN", emptyList())),
        requireNotNull(decodeRoute("food_energy\u001FQUALITY", emptyList())),
        requireNotNull(decodeRoute("food_energy\u001FWEEK", emptyList())),
        GooseRoute.SleepHistory(20772),
        GooseRoute.Devices, GooseRoute.DataSources, GooseRoute.Diagnostics,
        GooseRoute.Healthspan, GooseRoute.DeltasDetail, GooseRoute.WristAlerts, GooseRoute.Profile, GooseRoute.About,
    )

    private fun rootBytes(route: GooseRoute): String = when (route) {
        is GooseRoute.RecoveryDetail -> "drilldown\u001frecovery_detail\u001eD7\u001e20772"
        is GooseRoute.MetricHistory -> if (route.showStackedStages) {
            "drilldown\u001fmetric_drilldown\u001ehrv\u001eD90\u001e20771\u001e0\u001e1"
        } else {
            "drilldown\u001fmetric_drilldown\u001ehrv\u001eD90\u001e20771\u001e1\u001e0"
        }
        is GooseRoute.SleepNight -> "drilldown\u001fsleep_detail\u001e20770\u001etracks"
        is GooseRoute.DayTimeline -> "drilldown\u001fday_timeline\u001e20769\u001estress"
        is GooseRoute.Workout -> "drilldown\u001fworkout_detail\u001efixture\u001edemo\u001elifting\u001e120\u001e360\u001ezones"
        is GooseRoute.JournalEvidence -> if (route.journalSelectionId == null) {
            "drilldown\u001fjournal_impact\u001ecoffee\u001ehrv\u001etimeline"
        } else {
            "journal_selection\u001fselection-A\u001fjournal_impact\u001ecoffee\u001ehrv\u001etimeline"
        }
        is GooseRoute.BloodworkVault -> "drilldown\u001fbloodwork_vault\u001eferritin"
        is GooseRoute.Timeline36h -> "timeline_36h\u001f20772"
        is GooseRoute.RrOscilloscope -> "rr_oscilloscope\u001f20772\u001f1"
        is GooseRoute.StrainDetail -> when {
            route.substances && route.epochDay == null -> "substances_week"
            route.substances -> "substances_week\u001f20772"
            route.epochDay != null -> "strain_detail\u001f20772"
            else -> "strain_detail"
        }
        GooseRoute.Health -> "health"
        GooseRoute.Ecg -> "ecg"
        GooseRoute.LocalBackupExport -> "local_backup"
        GooseRoute.Journal -> "journal"
        GooseRoute.LiveHrStress -> "live_hr_stress"
        GooseRoute.StrapHub -> "strap_hub"
        is GooseRoute.SleepHistory -> "sleep_week\u001f20772"
        GooseRoute.SleepPlanner -> "sleep_planner"
        GooseRoute.Settings -> "settings"
        GooseRoute.Stress -> "stress"
        GooseRoute.Breathe -> "breathe"
        GooseRoute.LiveWorkout -> "live_workout"
        GooseRoute.BiohackLab -> "biohack_lab"
        is GooseRoute.BodyLoadPk -> if (route.initialEpochDay == null) {
            "body_load_pk\u001fBODY_LOAD_24H"
        } else {
            "body_load_pk\u001fCALENDAR\u001f20772\u001fcaffeine"
        }
        is GooseRoute.PreviousDoses -> "previous_doses\u001fd-A"
        is GooseRoute.PreviousSessions -> "previous_sessions\u001fworkout_detail\u001efixture\u001edemo\u001elifting\u001e120\u001e360\u001ezones"
        is GooseRoute.StackDetail -> "stack_detail\u001fd-A"
        is GooseRoute.DoseDetail -> "dose_detail|d-A|20772"
        is GooseRoute.FoodEnergy -> when (route.child) {
            FoodChild.LOG -> "food_energy\u001fLOG"
            FoodChild.ENERGY -> "food_energy\u001fENERGY"
            FoodChild.PLAN -> "food_energy\u001fPLAN"
            FoodChild.QUALITY -> "food_energy\u001fQUALITY"
            FoodChild.WEEK -> "food_energy\u001fWEEK"
        }
        GooseRoute.Devices -> "devices"
        GooseRoute.DataSources -> "data_sources"
        GooseRoute.Diagnostics -> "diagnostics"
        GooseRoute.Healthspan -> "healthspan"
        GooseRoute.DeltasDetail -> "deltas_detail"
        GooseRoute.WristAlerts -> "settings/wrist-alerts"
        GooseRoute.Profile -> "profile"
        GooseRoute.About -> "about"
    }

    @Test fun historicalNativeWorkoutResolvesItsUniqueStoredDeviceKey() = kotlinx.coroutines.runBlocking {
        val source = "synthetic-import"
        val row = com.noop.data.WorkoutRow("stored-device", 1000L, 2800L, "Run", source)
        val reference = workoutHistoryTarget(row.copy(deviceId = source))
        assertEquals(WorkoutResolution.Found(row), resolveWorkout(reference) { listOf(row) })
        assertEquals(WorkoutResolution.Missing, resolveWorkout(reference) { listOf(row, row.copy(deviceId = "second-device")) })
    }

    @Test
    fun exactNightAndSectionSurviveColdRestoration() {
        val route = GooseRoute.SleepNight(20772, SleepChartViewMode.TRACKS, SleepNightSection.SOURCE, EpochWindow(1796252400L, 1796281200L))
        assertEquals(route, decodeRoute(requireNotNull(encodeRoute(route)), emptyList()))
    }

    @Test
    fun savedFactorsSectionStillDecodes() {
        val route = GooseRoute.SleepNight(20772, SleepChartViewMode.STAGES, SleepNightSection.FACTORS, null)
        assertEquals(route, decodeRoute(requireNotNull(encodeRoute(route)), emptyList()))
    }

    @Test
    fun datedFoodEnergyRouteRoundTripsDayAndChild() {
        val dated = GooseRoute.FoodEnergy(LogicalDay("2026-12-02"), FoodChild.ENERGY)
        assertEquals(dated, decodeRoute(requireNotNull(encodeRoute(dated)), emptyList()))
    }

    @Test
    fun coldWorkoutReferenceNeedsAuthoritativeOwner() {
        val wire = "drilldown\u001fworkout_detail\u001efixture\u001edemo\u001elifting\u001e120\u001e360\u001ezones"
        val route = decodeRoute(wire, emptyList()) as GooseRoute.Workout
        assertNull("An empty cache cannot supply a saved workout", route.workoutSnapshot)
        assertEquals(wire, encodeRoute(route))
    }

    @Test
    fun everyPersistedDestinationRestoresItsIdentityWithoutLoadedWorkouts() {
        val declared = GooseRoute::class.java.declaredClasses.filter { GooseRoute::class.java in it.interfaces }.toSet()
        assertEquals(declared, routes.map { it.javaClass }.toSet())
        for (route in routes) {
            val wire = rootBytes(route)
            assertEquals(route.toString(), wire, encodeRoute(route))
            val restored = decodeRoute(wire, emptyList())
            assertEquals(wire, route, if (restored is GooseRoute.Workout) restored.copy(workoutSnapshot = null) else restored)
        }
    }

    @Test
    fun bothDoseSpellingsAndLegacySailingAliasKeepTheirDestinations() {
        val dose = GooseRoute.DoseDetail("d-A", 20772)
        assertEquals(dose, decodeRoute("dose_detail|d-A|20772", emptyList()))
        assertEquals(dose, decodeRoute("dose_detail\u001fd-A\u001f20772", emptyList()))
        assertNull(decodeRoute("dose_detail|d-A|oops", emptyList()))
        assertEquals(GooseRoute.BloodworkVault(), decodeRoute("sailing\u001fBIOMARKERS", emptyList()))
    }

    @Test
    fun oldGridBeforeFourAmOpensThePreviousLocalDay() {
        val instant = Instant.now()
        // Pin the fixture's local hour to 02:xx regardless of the machine clock or zone.
        val utcHour = instant.atOffset(ZoneOffset.UTC).hour
        val offset = ZoneOffset.ofHours(Math.floorMod(2 - utcHour + 12, 24) - 12)
        val expectedDay = instant.atOffset(offset).toLocalDate().minusDays(1).toEpochDay()
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(offset))
            assertEquals(GooseRoute.DayTimeline(expectedDay), decodeRoute("telemetry_grid", emptyList()))
        } finally {
            TimeZone.setDefault(original)
        }
    }
}
