package com.noop.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import com.noop.ui.sleep.SleepNightSection
import com.noop.ui.today.UnifiedDayLens

/**
 * Active full-screen capture, logger, or modal surfaces that must NEVER have landscape rotation
 * hijacked out from under the user (`RC-H13.5`).
 */
enum class GooseLandscapeBlocker {
    FOOD_LOGGER,
    DOSE_LOGGER,
    ECG_CAPTURE,
    IMU_CAPTURE,
    MODAL_OR_DIALOG,
}

/** Identifies which portrait surface originated the full-screen landscape Daily Profile view. */
enum class GooseLandscapeTriggerOrigin {
    NONE,
    ROOT_TAB,
    DAY_TIMELINE_ROUTE,
    INTRADAY_ROUTE,
}

/** Pure-JVM input snapshot for [GooseLandscapeStateMachine]. */
internal data class GooseLandscapeContext(
    val isLandscape: Boolean,
    val selectedTab: GooseTab,
    val activeRoute: GooseRoute?,
    val selectedEpochDay: Long,
    val activeBlockers: Set<GooseLandscapeBlocker> = emptySet(),
)

/** Pure-JVM output decision controlling chrome visibility, system bars, and chart routing. */
internal data class GooseLandscapeDecision(
    val fullScreenDailyProfileActive: Boolean,
    val hideSystemBars: Boolean,
    val hideTopBarAndDateHeader: Boolean,
    val hideBottomNavigationDock: Boolean,
    val renderRootLandscapeOverlay: Boolean,
    val inPlaceDayTimelineFullScreen: Boolean,
    val targetEpochDay: Long,
    val origin: GooseLandscapeTriggerOrigin,
    val suppressedByBlockers: Boolean,
) {
    // A pushed route always pops on Back, in landscape too, so Back never leaves the app from a pushed page.
    // At the root, full-screen landscape leaves Back to the platform.
    fun shouldInterceptRootBack(hasBackStack: Boolean, selectedTab: GooseTab): Boolean =
        hasBackStack || (!fullScreenDailyProfileActive && selectedTab != GooseTab.Today)

    fun shouldMutateNavOnRootBack(hasBackStack: Boolean, selectedTab: GooseTab): Boolean =
        hasBackStack || selectedTab != GooseTab.Today
}

/** Captures portrait shell state to verify zero-loss snap-back across orientation transitions. */
internal data class GoosePortraitSnapState(
    val selectedTab: GooseTab,
    val activeRoute: GooseRoute?,
    val selectedEpochDay: Long,
    val scrollIndex: Int = 0,
    val scrollOffsetPx: Int = 0,
)

/**
 * Pure-JVM state machine deciding when Goose enters zero-chrome, edge-to-edge landscape
 * Daily Profile mode (`RC-H13.5`).
 */
internal object GooseLandscapeStateMachine {

    private data class SurfaceEligibility(
        val eligible: Boolean,
        val origin: GooseLandscapeTriggerOrigin,
        val targetEpochDay: Long,
    )

    private fun resolveSurface(
        selectedTab: GooseTab,
        activeRoute: GooseRoute?,
        selectedEpochDay: Long,
    ): SurfaceEligibility {
        if (activeRoute == null) {
            return when (selectedTab) {
                GooseTab.Today -> SurfaceEligibility(
                    eligible = true,
                    origin = GooseLandscapeTriggerOrigin.ROOT_TAB,
                    targetEpochDay = selectedEpochDay,
                )
                GooseTab.Doses, GooseTab.Food, GooseTab.Trends, GooseTab.More -> SurfaceEligibility(
                    eligible = false,
                    origin = GooseLandscapeTriggerOrigin.NONE,
                    targetEpochDay = selectedEpochDay,
                )
            }
        }
        return when (activeRoute) {
            is GooseRoute.Drilldown -> when (val target = activeRoute.target) {
                is GooseDrilldownRoute.DayTimeline -> SurfaceEligibility(
                    eligible = true,
                    origin = GooseLandscapeTriggerOrigin.DAY_TIMELINE_ROUTE,
                    targetEpochDay = target.epochDay,
                )
                is GooseDrilldownRoute.SleepNight -> SurfaceEligibility(
                    eligible = target.section == SleepNightSection.NIGHT,
                    origin = GooseLandscapeTriggerOrigin.INTRADAY_ROUTE,
                    targetEpochDay = target.epochDay,
                )
                is GooseDrilldownRoute.RecoveryDetail,
                is GooseDrilldownRoute.Workout,
                is GooseDrilldownRoute.MetricHistory,
                is GooseDrilldownRoute.JournalEvidence,
                is GooseDrilldownRoute.BloodworkVault,
                -> SurfaceEligibility(
                    eligible = false,
                    origin = GooseLandscapeTriggerOrigin.NONE,
                    targetEpochDay = selectedEpochDay,
                )
            }
            is GooseRoute.StrainDetail -> SurfaceEligibility(
                eligible = !activeRoute.substances,
                origin = if (activeRoute.substances) GooseLandscapeTriggerOrigin.NONE else GooseLandscapeTriggerOrigin.INTRADAY_ROUTE,
                targetEpochDay = activeRoute.epochDay ?: selectedEpochDay,
            )
            GooseRoute.Stress,
            -> SurfaceEligibility(
                eligible = true,
                origin = GooseLandscapeTriggerOrigin.INTRADAY_ROUTE,
                targetEpochDay = selectedEpochDay,
            )
            GooseRoute.Ecg,
            GooseRoute.Health,
            GooseRoute.LocalBackupExport,
            GooseRoute.Journal,
            GooseRoute.LiveHrStress,
            GooseRoute.StrapHub,
            is GooseRoute.SleepHistory,
            GooseRoute.SleepPlanner,
            GooseRoute.Settings,
            GooseRoute.Breathe,
            GooseRoute.LiveWorkout,
            GooseRoute.BiohackLab,
            is GooseRoute.BodyLoadPk,
            is GooseRoute.StackDetail,
            is GooseRoute.DoseDetail,
            is GooseRoute.PreviousDoses,
            is GooseRoute.PreviousSessions,
            GooseRoute.Coach,
            GooseRoute.CoachSettings,
            is GooseRoute.FoodEnergy,
            is GooseRoute.SailingBiomarkers,
            GooseRoute.Devices,
            GooseRoute.DataSources,
            GooseRoute.Diagnostics,
            GooseRoute.Goals,
            GooseRoute.Healthspan,
            GooseRoute.WristAlerts,
            GooseRoute.Profile,
            GooseRoute.About,
            -> SurfaceEligibility(
                eligible = false,
                origin = GooseLandscapeTriggerOrigin.NONE,
                targetEpochDay = selectedEpochDay,
            )
        }
    }

    fun evaluate(context: GooseLandscapeContext): GooseLandscapeDecision {
        val surface = resolveSurface(
            selectedTab = context.selectedTab,
            activeRoute = context.activeRoute,
            selectedEpochDay = context.selectedEpochDay,
        )
        if (!surface.eligible) {
            return GooseLandscapeDecision(
                fullScreenDailyProfileActive = false,
                hideSystemBars = false,
                hideTopBarAndDateHeader = false,
                hideBottomNavigationDock = false,
                renderRootLandscapeOverlay = false,
                inPlaceDayTimelineFullScreen = false,
                targetEpochDay = surface.targetEpochDay,
                origin = GooseLandscapeTriggerOrigin.NONE,
                suppressedByBlockers = false,
            )
        }
        if (!context.isLandscape) {
            return GooseLandscapeDecision(
                fullScreenDailyProfileActive = false,
                hideSystemBars = false,
                hideTopBarAndDateHeader = false,
                hideBottomNavigationDock = false,
                renderRootLandscapeOverlay = false,
                inPlaceDayTimelineFullScreen = false,
                targetEpochDay = surface.targetEpochDay,
                origin = surface.origin,
                suppressedByBlockers = false,
            )
        }
        if (context.activeBlockers.isNotEmpty()) {
            return GooseLandscapeDecision(
                fullScreenDailyProfileActive = false,
                hideSystemBars = false,
                hideTopBarAndDateHeader = false,
                hideBottomNavigationDock = false,
                renderRootLandscapeOverlay = false,
                inPlaceDayTimelineFullScreen = false,
                targetEpochDay = surface.targetEpochDay,
                origin = surface.origin,
                suppressedByBlockers = true,
            )
        }
        val inPlaceTimeline = surface.origin == GooseLandscapeTriggerOrigin.DAY_TIMELINE_ROUTE
        return GooseLandscapeDecision(
            fullScreenDailyProfileActive = true,
            hideSystemBars = true,
            hideTopBarAndDateHeader = true,
            hideBottomNavigationDock = true,
            renderRootLandscapeOverlay = !inPlaceTimeline,
            inPlaceDayTimelineFullScreen = inPlaceTimeline,
            targetEpochDay = surface.targetEpochDay,
            origin = surface.origin,
            suppressedByBlockers = false,
        )
    }
}

/**
 * Single-slot `@Stable` session state preserving active right-axis lens and day-scoped pinned
 * scrub offset across Portrait <-> Landscape transitions and process recreation.
 */
@Stable
class UnifiedDayProfileSessionHolder(
    initialLens: UnifiedDayLens = UnifiedDayLens.STRESS,
    initialPinnedOffsetS: Double? = null,
    initialPinnedEpochDay: Long? = null,
) {
    var activeLens by mutableStateOf(initialLens)
        private set

    var pinnedOffsetS by mutableStateOf(initialPinnedOffsetS)
        private set

    var pinnedEpochDay by mutableStateOf(initialPinnedEpochDay)
        private set

    fun updateLens(lens: UnifiedDayLens) {
        activeLens = lens
    }

    fun updateScrub(epochDay: Long?, offsetS: Double?, isPinned: Boolean) {
        if (isPinned && epochDay != null && offsetS != null && offsetS.isFinite()) {
            pinnedEpochDay = epochDay
            pinnedOffsetS = offsetS
        } else {
            pinnedEpochDay = null
            pinnedOffsetS = null
        }
    }

    fun pinnedOffsetForDay(epochDay: Long): Double? =
        if (pinnedEpochDay == epochDay) pinnedOffsetS else null

    fun save(): List<String> = listOf(
        activeLens.name,
        pinnedOffsetS?.toString().orEmpty(),
        pinnedEpochDay?.toString().orEmpty(),
    )

    companion object {
        fun restore(saved: List<String>): UnifiedDayProfileSessionHolder {
            val lens = UnifiedDayLens.entries.firstOrNull { it.name == saved.getOrNull(0) }
                ?: UnifiedDayLens.STRESS
            val off = saved.getOrNull(1)?.takeIf { it.isNotEmpty() }?.toDoubleOrNull()
                ?.takeIf { it.isFinite() }
            val day = saved.getOrNull(2)?.takeIf { it.isNotEmpty() }?.toLongOrNull()
            return UnifiedDayProfileSessionHolder(
                initialLens = lens,
                initialPinnedOffsetS = if (off != null && day != null) off else null,
                initialPinnedEpochDay = if (off != null && day != null) day else null,
            )
        }

        val Saver: Saver<UnifiedDayProfileSessionHolder, Any> = listSaver(
            save = { it.save() },
            restore = { raw -> restore(raw) },
        )
    }
}
