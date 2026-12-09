package com.noop.ui.goose


import com.noop.ui.GooseDrilldownRoute
import com.noop.ui.GooseRoute
import com.noop.ui.JournalCohortView
import com.noop.ui.SleepChartViewMode
import com.noop.ui.WorkoutChartSection
import com.noop.ui.biohack.GoosePkTab
import com.noop.ui.biohack.StackDetail
import com.noop.ui.decodeRoute
import com.noop.ui.encodeRoute
import com.noop.ui.nutrition.FoodEnergySegment
import com.noop.ui.sleep.SleepNightSection
import com.noop.ui.strain.SailingBiomarkerSegment
import com.noop.ui.strain.WorkoutResolution
import com.noop.ui.strain.resolveWorkout
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.workoutHistoryTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset
import java.util.TimeZone

class GooseRouteRoundTripTest {
    private val journal = GooseDrilldownRoute.JournalEvidence("coffee", "hrv", JournalCohortView.TIMELINE)
    private val targets = listOf(
        GooseDrilldownRoute.RecoveryDetail(GooseChartRange.D7, 20772),
        GooseDrilldownRoute.MetricHistory(GooseMetricKey.Hrv, GooseChartRange.D90, 20771, true, false),
        GooseDrilldownRoute.MetricHistory(GooseMetricKey.Hrv, GooseChartRange.D90, 20771, false, true),
        GooseDrilldownRoute.SleepNight(20770, SleepChartViewMode.TRACKS),
        GooseDrilldownRoute.DayTimeline(20769, "stress"),
        GooseDrilldownRoute.Workout("fixture", "demo", "lifting", 120, 360, WorkoutChartSection.ZONES),
        journal,
        GooseDrilldownRoute.BloodworkVault("ferritin"),
    )

    private val routes = listOf(
        GooseRoute.StrainDetail(), GooseRoute.StrainDetail(20772), GooseRoute.StrainDetail(null, true), GooseRoute.StrainDetail(20772, true),
        GooseRoute.Health, GooseRoute.Ecg, GooseRoute.LocalBackupExport, GooseRoute.Journal,
        GooseRoute.LiveHrStress, GooseRoute.StrapHub, GooseRoute.SleepPlanner, GooseRoute.Settings,
        GooseRoute.Stress, GooseRoute.Breathe, GooseRoute.LiveWorkout, GooseRoute.BiohackLab,
        GooseRoute.BodyLoadPk(), GooseRoute.BodyLoadPk(GoosePkTab.CALENDAR, 20772, "caffeine"),
        GooseRoute.PreviousDoses("d-A"), GooseRoute.PreviousSessions(targets.filterIsInstance<GooseDrilldownRoute.Workout>().single()),
        GooseRoute.StackDetail("d-A"), GooseRoute.DoseDetail("d-A", 20772), GooseRoute.Coach, GooseRoute.CoachSettings,
        GooseRoute.FoodEnergy(), GooseRoute.FoodEnergy(FoodEnergySegment.ENERGY),
        GooseRoute.FoodEnergy(FoodEnergySegment.PLAN), GooseRoute.SailingBiomarkers(),
        GooseRoute.SleepHistory(20772),
        GooseRoute.Devices, GooseRoute.DataSources, GooseRoute.Diagnostics,
        GooseRoute.Goals, GooseRoute.Healthspan, GooseRoute.WristAlerts, GooseRoute.Profile, GooseRoute.About,
        GooseRoute.Drilldown(journal, journalSelectionId = "selection-A"),
    ) + targets.map { GooseRoute.Drilldown(it) }

    private fun drilldownBytes(target: GooseDrilldownRoute): String = when (target) {
        is GooseDrilldownRoute.RecoveryDetail -> "recovery_detail\u001eD7\u001e20772"
        is GooseDrilldownRoute.MetricHistory -> if (target.showStackedStages) {
            "metric_drilldown\u001ehrv\u001eD90\u001e20771\u001e0\u001e1"
        } else {
            "metric_drilldown\u001ehrv\u001eD90\u001e20771\u001e1\u001e0"
        }
        is GooseDrilldownRoute.SleepNight -> "sleep_detail\u001e20770\u001etracks"
        is GooseDrilldownRoute.DayTimeline -> "day_timeline\u001e20769\u001estress"
        is GooseDrilldownRoute.Workout -> "workout_detail\u001efixture\u001edemo\u001elifting\u001e120\u001e360\u001ezones"
        is GooseDrilldownRoute.JournalEvidence -> "journal_impact\u001ecoffee\u001ehrv\u001etimeline"
        is GooseDrilldownRoute.BloodworkVault -> "bloodwork_vault\u001eferritin"
    }

    private fun rootBytes(route: GooseRoute): String = when (route) {
        is GooseRoute.Drilldown -> if (route.journalSelectionId == null) {
            "drilldown\u001f" + drilldownBytes(route.target)
        } else {
            "journal_selection\u001fselection-A\u001fjournal_impact\u001ecoffee\u001ehrv\u001etimeline"
        }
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
        is GooseRoute.PreviousSessions -> "previous_sessions\u001f" + drilldownBytes(route.workout)
        is GooseRoute.StackDetail -> "stack_detail\u001fd-A"
        is GooseRoute.DoseDetail -> "dose_detail|d-A|20772"
        GooseRoute.Coach -> "coach"
        GooseRoute.CoachSettings -> "coach_settings"
        is GooseRoute.FoodEnergy -> when (route.initialSegment) {
            FoodEnergySegment.LOG -> "food_energy\u001fLOG"
            FoodEnergySegment.ENERGY -> "food_energy\u001fENERGY"
            FoodEnergySegment.PLAN -> "food_energy\u001fPLAN"
        }
        is GooseRoute.SailingBiomarkers -> "sailing\u001fSAILING"
        GooseRoute.Devices -> "devices"
        GooseRoute.DataSources -> "data_sources"
        GooseRoute.Diagnostics -> "diagnostics"
        GooseRoute.Goals -> "goals"
        GooseRoute.Healthspan -> "healthspan"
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
        val night = GooseDrilldownRoute.SleepNight(20772, SleepChartViewMode.TRACKS, SleepNightSection.SOURCE, EpochWindow(1796252400L, 1796281200L))
        val route = GooseRoute.Drilldown(night)
        assertEquals(route, decodeRoute(requireNotNull(encodeRoute(route)), emptyList()))
    }

    @Test
    fun savedFactorsSectionStillDecodes() {
        val route = GooseRoute.Drilldown(GooseDrilldownRoute.SleepNight(20772, SleepChartViewMode.STAGES, SleepNightSection.FACTORS, null))
        assertEquals(route, decodeRoute(requireNotNull(encodeRoute(route)), emptyList()))
    }

    @Test
    fun coldWorkoutReferenceNeedsAuthoritativeOwner() {
        val wire = "drilldown\u001fworkout_detail\u001efixture\u001edemo\u001elifting\u001e120\u001e360\u001ezones"
        val route = decodeRoute(wire, emptyList()) as GooseRoute.Drilldown
        assertNull("An empty cache cannot supply a saved workout", route.workoutSnapshot)
        assertEquals(wire, encodeRoute(route))
    }

    @Test
    fun everyPersistedDestinationRestoresItsIdentityWithoutLoadedWorkouts() {
        for ((base, fixtures) in listOf(GooseRoute::class.java to routes, GooseDrilldownRoute::class.java to targets)) {
            assertEquals(base.declaredClasses.filter { base in it.interfaces }.toSet(), fixtures.map { it.javaClass }.toSet())
        }
        for (route in routes) {
            val wire = rootBytes(route)
            assertEquals(route.toString(), wire, encodeRoute(route))
            val restored = decodeRoute(wire, emptyList())
            assertEquals(wire, route, if (restored is GooseRoute.Drilldown) restored.copy(workoutSnapshot = null) else restored)
        }
    }

    @Test
    fun bothDoseSpellingsAndLegacySailingAliasKeepTheirDestinations() {
        val dose = GooseRoute.DoseDetail("d-A", 20772)
        assertEquals(dose, decodeRoute("dose_detail|d-A|20772", emptyList()))
        assertEquals(dose, decodeRoute("dose_detail\u001fd-A\u001f20772", emptyList()))
        assertNull(decodeRoute("dose_detail|d-A|oops", emptyList()))
        assertEquals("sailing\u001fBIOMARKERS", encodeRoute(GooseRoute.SailingBiomarkers(SailingBiomarkerSegment.BIOMARKERS)))
        assertEquals(GooseRoute.Drilldown(GooseDrilldownRoute.BloodworkVault()), decodeRoute("sailing\u001fBIOMARKERS", emptyList()))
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
            assertEquals(GooseRoute.Drilldown(GooseDrilldownRoute.DayTimeline(expectedDay)), decodeRoute("telemetry_grid", emptyList()))
        } finally {
            TimeZone.setDefault(original)
        }
    }
}
