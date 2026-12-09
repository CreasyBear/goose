package com.noop.ui

import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.goose.EpochWindow
import com.noop.ui.sleep.SleepNightSection
import com.noop.ui.trends.GooseMetricKey
import java.time.LocalDate

/**
 * Pure, Compose-free native drilldown route reducer and primitive serializer (`C15`, `F15`).
 *
 * Used directly by [GooseRoot] to persist and restore drilldown context (metric, range, anchor,
 * shadow/stacked toggles, recovery trend range, sleep mode, journal cohort) across Back navigation,
 * rotation, and process recreation with zero Forge/Classic/Utility escape.
 */

enum class SleepChartViewMode(val wire: String) {
    STAGES("stages"),
    TRACKS("tracks");

    companion object {
        fun fromWire(w: String): SleepChartViewMode =
            entries.firstOrNull { it.wire.equals(w, ignoreCase = true) } ?: STAGES
    }
}

enum class WorkoutChartSection(val wire: String) {
    OVERVIEW("overview"),
    ZONES("zones"),
    HRR("hrr");

    companion object {
        fun fromWire(w: String): WorkoutChartSection =
            entries.firstOrNull { it.wire.equals(w, ignoreCase = true) } ?: OVERVIEW
    }
}

enum class JournalCohortView(val wire: String) {
    DISTRIBUTION("distribution"),
    TIMELINE("timeline");

    companion object {
        fun fromWire(w: String): JournalCohortView =
            entries.firstOrNull { it.wire.equals(w, ignoreCase = true) } ?: DISTRIBUTION
    }
}

/**
 * Exhaustive native Goose drilldown route graph (`C15`) wired directly into [GooseRoot].
 * Zero legacy or external routes exist in this sealed hierarchy.
 */
sealed interface GooseDrilldownRoute {
    data class RecoveryDetail(
        val range: GooseChartRange = GooseChartRange.D14,
        val anchorEpochDay: Long? = null,
    ) : GooseDrilldownRoute

    data class MetricHistory(
        val metric: GooseMetricKey,
        val range: GooseChartRange = GooseChartRange.D30,
        val anchorEpochDay: Long? = null,
        val showShadow: Boolean = false,
        val showStackedStages: Boolean = false,
    ) : GooseDrilldownRoute

    data class SleepNight(
        val epochDay: Long,
        val mode: SleepChartViewMode = SleepChartViewMode.STAGES,
        val section: SleepNightSection = SleepNightSection.NIGHT,
        val interval: EpochWindow? = null,
    ) : GooseDrilldownRoute

    data class DayTimeline(
        val epochDay: Long,
        val metricKey: String = "heartRate",
    ) : GooseDrilldownRoute

    data class Workout(
        val deviceId: String,
        val source: String,
        val sport: String,
        val startTs: Long,
        val endTs: Long,
        val section: WorkoutChartSection = WorkoutChartSection.OVERVIEW,
    ) : GooseDrilldownRoute

    data class JournalEvidence(
        val canonical: String,
        val outcome: String,
        val cohort: JournalCohortView = JournalCohortView.DISTRIBUTION,
    ) : GooseDrilldownRoute

    data class BloodworkVault(
        val initialMarkerKey: String? = null,
    ) : GooseDrilldownRoute
}

sealed interface GooseNavEvent {
    data class Push(val route: GooseDrilldownRoute) : GooseNavEvent
    data class UpdateTop(val transform: (GooseDrilldownRoute) -> GooseDrilldownRoute) : GooseNavEvent
    data object Pop : GooseNavEvent
    data class Restore(val routes: List<GooseDrilldownRoute>) : GooseNavEvent
}

enum class NativeGooseDestination {
    RECOVERY_DETAIL,
    METRIC_DRILLDOWN,
    SLEEP_DETAIL,
    DAY_TIMELINE,
    WORKOUT_DETAIL,
    JOURNAL_IMPACT_DETAIL,
    BLOODWORK_VAULT,
}

object GooseDrilldownRouter {

    fun navigate(
        stack: List<GooseDrilldownRoute>,
        event: GooseNavEvent,
    ): List<GooseDrilldownRoute> = when (event) {
        is GooseNavEvent.Push -> {
            if (stack.lastOrNull() == event.route) stack else stack + event.route
        }
        is GooseNavEvent.UpdateTop -> {
            if (stack.isEmpty()) stack else stack.dropLast(1) + event.transform(stack.last())
        }
        GooseNavEvent.Pop -> {
            if (stack.isEmpty()) stack else stack.dropLast(1)
        }
        is GooseNavEvent.Restore -> {
            event.routes.toList()
        }
    }

    /** Exhaustive native-only resolution proving zero legacy escape (`C15`). */
    fun resolveNativeDestination(route: GooseDrilldownRoute): NativeGooseDestination = when (route) {
        is GooseDrilldownRoute.RecoveryDetail -> NativeGooseDestination.RECOVERY_DETAIL
        is GooseDrilldownRoute.MetricHistory -> NativeGooseDestination.METRIC_DRILLDOWN
        is GooseDrilldownRoute.SleepNight -> NativeGooseDestination.SLEEP_DETAIL
        is GooseDrilldownRoute.DayTimeline -> NativeGooseDestination.DAY_TIMELINE
        is GooseDrilldownRoute.Workout -> NativeGooseDestination.WORKOUT_DETAIL
        is GooseDrilldownRoute.JournalEvidence -> NativeGooseDestination.JOURNAL_IMPACT_DETAIL
        is GooseDrilldownRoute.BloodworkVault -> NativeGooseDestination.BLOODWORK_VAULT
    }

    private const val SEP = "\u001E"

    fun serializeRoute(route: GooseDrilldownRoute): String = when (route) {
        is GooseDrilldownRoute.RecoveryDetail -> buildList {
            add("recovery_detail")
            add(route.range.name)
            route.anchorEpochDay?.let { add(it.toString()) }
        }.joinToString(SEP)
        is GooseDrilldownRoute.MetricHistory -> listOf(
            "metric_drilldown",
            route.metric.wireKey,
            route.range.name,
            route.anchorEpochDay?.toString().orEmpty(),
            if (route.showShadow) "1" else "0",
            if (route.showStackedStages) "1" else "0",
        ).joinToString(SEP)
        is GooseDrilldownRoute.SleepNight -> listOf(
            "sleep_detail",
            route.epochDay.toString(),
            route.mode.wire,
        ).let { parts ->
            if (route.interval == null && route.section == SleepNightSection.NIGHT) parts
            else parts + route.section.name + route.interval?.let { listOf(it.startS.toString(), it.endS.toString()) }.orEmpty()
        }.joinToString(SEP)
        is GooseDrilldownRoute.DayTimeline -> listOf(
            "day_timeline",
            route.epochDay.toString(),
            route.metricKey,
        ).joinToString(SEP)
        is GooseDrilldownRoute.Workout -> listOf(
            "workout_detail",
            route.deviceId,
            route.source,
            route.sport,
            route.startTs.toString(),
            route.endTs.toString(),
            route.section.wire,
        ).joinToString(SEP)
        is GooseDrilldownRoute.JournalEvidence -> listOf(
            "journal_impact",
            route.canonical,
            route.outcome,
            route.cohort.wire,
        ).joinToString(SEP)
        is GooseDrilldownRoute.BloodworkVault -> listOf(
            "bloodwork_vault",
            route.initialMarkerKey.orEmpty(),
        ).joinToString(SEP)
    }

    fun deserializeRoute(encoded: String): GooseDrilldownRoute? = runCatching {
        val parts = encoded.split(SEP)
        when (parts.firstOrNull()) {
            "recovery_detail" -> GooseDrilldownRoute.RecoveryDetail(
                range = parts.getOrNull(1)?.takeIf { it.isNotEmpty() }?.let(GooseChartRange::fromWire)
                    ?: GooseChartRange.D14,
                anchorEpochDay = parts.getOrNull(2)?.takeIf { it.isNotEmpty() }?.toLong(),
            )
            "metric_drilldown" -> GooseDrilldownRoute.MetricHistory(
                metric = GooseMetricKey.fromWire(parts[1]),
                range = GooseChartRange.fromWire(parts[2]),
                anchorEpochDay = parts.getOrNull(3)?.takeIf { it.isNotEmpty() }?.toLong(),
                showShadow = parts.getOrNull(4) == "1",
                showStackedStages = parts.getOrNull(5) == "1",
            )
            "sleep_detail" -> GooseDrilldownRoute.SleepNight(
                epochDay = parts[1].toLong(),
                mode = SleepChartViewMode.fromWire(parts.getOrNull(2).orEmpty()),
                section = parts.getOrNull(3)?.let(SleepNightSection::valueOf) ?: SleepNightSection.NIGHT,
                interval = parts.getOrNull(4)?.let { EpochWindow(it.toLong(), parts[5].toLong()) },
            )
            "day_timeline" -> GooseDrilldownRoute.DayTimeline(
                epochDay = parts.getOrNull(1)?.takeIf { it.isNotEmpty() }?.toLong() ?: LocalDate.now().toEpochDay(),
                metricKey = parts.getOrNull(2).orEmpty().ifEmpty { "heartRate" },
            )
            "workout_detail" -> GooseDrilldownRoute.Workout(
                deviceId = parts[1],
                source = parts[2],
                sport = parts[3],
                startTs = parts[4].toLong(),
                endTs = parts[5].toLong(),
                section = WorkoutChartSection.fromWire(parts.getOrNull(6).orEmpty()),
            )
            "journal_impact" -> GooseDrilldownRoute.JournalEvidence(
                canonical = parts[1],
                outcome = parts[2],
                cohort = JournalCohortView.fromWire(parts.getOrNull(3).orEmpty()),
            )
            "bloodwork_vault" -> GooseDrilldownRoute.BloodworkVault(
                initialMarkerKey = parts.getOrNull(1)?.takeIf { it.isNotBlank() },
            )
            else -> null
        }
    }.getOrNull()

    fun serializeStack(stack: List<GooseDrilldownRoute>): List<String> = stack.map(::serializeRoute)

    fun deserializeStack(encoded: List<String>): List<GooseDrilldownRoute> = encoded.mapNotNull(::deserializeRoute)
}
