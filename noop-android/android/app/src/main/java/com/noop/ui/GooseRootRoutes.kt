package com.noop.ui

import com.noop.data.WorkoutRow
import com.noop.ui.biohack.GoosePkTab
import com.noop.ui.nutrition.FoodEnergySegment
import com.noop.ui.strain.SailingBiomarkerSegment

internal sealed interface GooseRoute {
    data class Drilldown(
        val target: GooseDrilldownRoute,
        val workoutSnapshot: WorkoutRow? = null,
        val journalSelectionId: String? = null,
    ) : GooseRoute
    data class StrainDetail(val epochDay: Long? = null, val substances: Boolean = false) : GooseRoute
    data object Ecg : GooseRoute
    data object Health : GooseRoute
    data object LocalBackupExport : GooseRoute
    data object Journal : GooseRoute
    data object LiveHrStress : GooseRoute
    data object StrapHub : GooseRoute
    data class SleepHistory(val epochDay: Long) : GooseRoute
    data object SleepPlanner : GooseRoute
    data object Settings : GooseRoute
    data object Stress : GooseRoute
    data object Breathe : GooseRoute
    data object LiveWorkout : GooseRoute
    data object BiohackLab : GooseRoute
    data class BodyLoadPk(
        val initialTab: GoosePkTab = GoosePkTab.BODY_LOAD_24H,
        val initialEpochDay: Long? = null,
        val initialCompoundId: String? = null,
    ) : GooseRoute
    data class StackDetail(val id: String) : GooseRoute
    data class DoseDetail(val doseId: String, val epochDay: Long) : GooseRoute
    data class PreviousDoses(val doseId: String) : GooseRoute
    data class PreviousSessions(val workout: GooseDrilldownRoute.Workout) : GooseRoute
    data object Coach : GooseRoute
    data object CoachSettings : GooseRoute
    data class FoodEnergy(val initialSegment: FoodEnergySegment = FoodEnergySegment.LOG) : GooseRoute
    data class SailingBiomarkers(val initialSegment: SailingBiomarkerSegment = SailingBiomarkerSegment.SAILING) : GooseRoute
    data object Devices : GooseRoute
    data object DataSources : GooseRoute
    data object Diagnostics : GooseRoute
    data object Goals : GooseRoute
    data object Healthspan : GooseRoute
    data object WristAlerts : GooseRoute
    data object Profile : GooseRoute
    data object About : GooseRoute
}

internal typealias GooseStackEntry = Pair<Long, GooseRoute>
internal typealias GooseNavSnapshot = Triple<Int, Long?, GooseRoute?>

internal const val ROUTE_SEP = "\u001F"
internal const val ROOT_TABS_STATE_KEY = "goose_root_tabs"

internal fun encodeEntry(entry: GooseStackEntry): String? {
    val encodedRoute = encodeRoute(entry.second) ?: return null
    return "${entry.first}$ROUTE_SEP$encodedRoute"
}

internal fun decodeEntry(raw: String, workouts: List<WorkoutRow>): GooseStackEntry? {
    val sepIdx = raw.indexOf(ROUTE_SEP)
    if (sepIdx <= 0) return null
    val id = raw.substring(0, sepIdx).toLongOrNull() ?: return null
    val route = decodeRoute(raw.substring(sepIdx + 1), workouts) ?: return null
    return GooseStackEntry(id, route)
}

internal fun encodeRoute(route: GooseRoute): String? = when (route) {
    is GooseRoute.Drilldown -> {
        val payload = GooseDrilldownRouter.serializeRoute(route.target)
        if (route.journalSelectionId != null) "journal_selection$ROUTE_SEP${route.journalSelectionId}$ROUTE_SEP$payload"
        else "drilldown$ROUTE_SEP$payload"
    }
    is GooseRoute.StrainDetail -> {
        val tag = if (route.substances) "substances_week" else "strain_detail"
        if (route.epochDay == null) tag else "$tag$ROUTE_SEP${route.epochDay}"
    }
    GooseRoute.Ecg -> "ecg"
    GooseRoute.Health -> "health"
    GooseRoute.LocalBackupExport -> "local_backup"
    GooseRoute.Journal -> "journal"
    GooseRoute.LiveHrStress -> "live_hr_stress"
    GooseRoute.StrapHub -> "strap_hub"
    is GooseRoute.SleepHistory -> "sleep_week$ROUTE_SEP${route.epochDay}"
    GooseRoute.SleepPlanner -> "sleep_planner"
    GooseRoute.Settings -> "settings"
    GooseRoute.Stress -> "stress"
    GooseRoute.Breathe -> "breathe"
    GooseRoute.LiveWorkout -> "live_workout"
    GooseRoute.BiohackLab -> "biohack_lab"
    is GooseRoute.BodyLoadPk -> if (route.initialEpochDay == null && route.initialCompoundId.isNullOrBlank()) {
        "body_load_pk$ROUTE_SEP${route.initialTab.name}"
    } else {
        "body_load_pk$ROUTE_SEP${route.initialTab.name}$ROUTE_SEP${route.initialEpochDay?.toString().orEmpty()}$ROUTE_SEP${route.initialCompoundId.orEmpty()}"
    }
    is GooseRoute.StackDetail -> "stack_detail$ROUTE_SEP${route.id}"
    is GooseRoute.DoseDetail -> "dose_detail|${route.doseId}|${route.epochDay}"
    is GooseRoute.PreviousDoses -> "previous_doses$ROUTE_SEP${route.doseId}"
    is GooseRoute.PreviousSessions -> "previous_sessions$ROUTE_SEP${GooseDrilldownRouter.serializeRoute(route.workout)}"
    GooseRoute.Coach -> "coach"
    GooseRoute.CoachSettings -> "coach_settings"
    is GooseRoute.FoodEnergy -> "food_energy$ROUTE_SEP${route.initialSegment.name}"
    is GooseRoute.SailingBiomarkers -> "sailing$ROUTE_SEP${route.initialSegment.name}"
    GooseRoute.Devices -> "devices"
    GooseRoute.DataSources -> "data_sources"
    GooseRoute.Diagnostics -> "diagnostics"
    GooseRoute.Goals -> "goals"
    GooseRoute.Healthspan -> "healthspan"
    GooseRoute.WristAlerts -> "settings/wrist-alerts"
    GooseRoute.Profile -> "profile"
    GooseRoute.About -> "about"
}

internal fun decodeRoute(raw: String, workouts: List<WorkoutRow>): GooseRoute? {
    if (raw.startsWith("dose_detail|")) {
        val rest = raw.removePrefix("dose_detail|")
        val lastPipe = rest.lastIndexOf('|')
        if (lastPipe <= 0) return null
        val doseId = rest.substring(0, lastPipe).takeIf { it.isNotBlank() } ?: return null
        val epochDay = rest.substring(lastPipe + 1).toLongOrNull() ?: return null
        return GooseRoute.DoseDetail(doseId = doseId, epochDay = epochDay)
    }
    val parts = raw.split(ROUTE_SEP, limit = 3)
    return when (parts.firstOrNull()) {
        "journal_selection" -> {
            val id = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
            val payload = parts.getOrNull(2) ?: return null
            val target = GooseDrilldownRouter.deserializeRoute(payload) as? GooseDrilldownRoute.JournalEvidence ?: return null
            GooseRoute.Drilldown(target, journalSelectionId = id)
        }
        "drilldown" -> {
            val payload = raw.substringAfter(ROUTE_SEP, "")
            val target = GooseDrilldownRouter.deserializeRoute(payload) ?: return null
            val matchedWorkout = (target as? GooseDrilldownRoute.Workout)?.let { w ->
                workouts.firstOrNull {
                    it.deviceId == w.deviceId && it.source == w.source &&
                        it.sport == w.sport && it.startTs == w.startTs && it.endTs == w.endTs
                }
            }
            GooseRoute.Drilldown(target = target, workoutSnapshot = matchedWorkout)
        }
        "telemetry_grid" -> GooseRoute.Drilldown(GooseDrilldownRoute.DayTimeline(logicalDayNow().toEpochDay()))
        "strain_detail", "substances_week" -> GooseRoute.StrainDetail(
            epochDay = parts.getOrNull(1)?.let { it.toLongOrNull() ?: return null },
            substances = parts.first() == "substances_week",
        )
        "ecg" -> GooseRoute.Ecg
        "health" -> GooseRoute.Health
        "local_backup" -> GooseRoute.LocalBackupExport
        "journal" -> GooseRoute.Journal
        "live_hr_stress" -> GooseRoute.LiveHrStress
        "strap_hub" -> GooseRoute.StrapHub
        "sleep_week" -> GooseRoute.SleepHistory(parts.getOrNull(1)?.toLongOrNull() ?: return null)
        "sleep_planner" -> GooseRoute.SleepPlanner
        "settings" -> GooseRoute.Settings
        "stress" -> GooseRoute.Stress
        "breathe" -> GooseRoute.Breathe
        "live_workout" -> GooseRoute.LiveWorkout
        "biohack_lab" -> GooseRoute.BiohackLab
        "body_load_pk" -> {
            val sub = raw.split(ROUTE_SEP)
            GooseRoute.BodyLoadPk(
                initialTab = GoosePkTab.entries.firstOrNull { it.name == sub.getOrNull(1) }
                    ?: GoosePkTab.BODY_LOAD_24H,
                initialEpochDay = sub.getOrNull(2)?.takeIf { it.isNotEmpty() }?.toLongOrNull(),
                initialCompoundId = sub.getOrNull(3)?.takeIf { it.isNotBlank() },
            )
        }
        "stack_detail" -> parts.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { GooseRoute.StackDetail(it) }
        "dose_detail" -> {
            val doseId = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
            val epochDay = parts.getOrNull(2)?.toLongOrNull() ?: return null
            GooseRoute.DoseDetail(doseId = doseId, epochDay = epochDay)
        }
        "previous_doses" -> raw.substringAfter(ROUTE_SEP, "").takeIf { it.isNotBlank() }?.let(GooseRoute::PreviousDoses)
        "previous_sessions" -> (GooseDrilldownRouter.deserializeRoute(raw.substringAfter(ROUTE_SEP, ""))
            as? GooseDrilldownRoute.Workout)?.let(GooseRoute::PreviousSessions)
        "coach" -> GooseRoute.Coach
        "coach_settings" -> GooseRoute.CoachSettings
        "food_energy" -> GooseRoute.FoodEnergy(
            FoodEnergySegment.entries.firstOrNull { it.name == parts.getOrNull(1) }
                ?: FoodEnergySegment.LOG,
        )
        "sailing" -> {
            val seg = SailingBiomarkerSegment.entries.firstOrNull { it.name == parts.getOrNull(1) }
                ?: SailingBiomarkerSegment.SAILING
            if (seg == SailingBiomarkerSegment.BIOMARKERS) {
                GooseRoute.Drilldown(GooseDrilldownRoute.BloodworkVault())
            } else {
                GooseRoute.SailingBiomarkers(SailingBiomarkerSegment.SAILING)
            }
        }
        "devices" -> GooseRoute.Devices
        "data_sources" -> GooseRoute.DataSources
        "diagnostics" -> GooseRoute.Diagnostics
        "goals" -> GooseRoute.Goals
        "healthspan" -> GooseRoute.Healthspan
        "settings/wrist-alerts" -> GooseRoute.WristAlerts
        "profile" -> GooseRoute.Profile
        "about" -> GooseRoute.About
        else -> null
    }
}
