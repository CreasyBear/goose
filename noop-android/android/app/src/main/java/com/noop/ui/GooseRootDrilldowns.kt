package com.noop.ui

import androidx.compose.runtime.saveable.SaveableStateHolder
import com.noop.biohack.twin.QuipPortal
import com.noop.concierge.ConciergeNavTarget
import com.noop.data.WorkoutRow
import com.noop.ui.biohack.GoosePkTab
import com.noop.ui.designsystem.GooseChartRange
import com.noop.ui.nutrition.FoodCaptureSubView
import com.noop.ui.strain.SailingBiomarkerSegment
import com.noop.ui.today.GooseQuickAction
import com.noop.ui.trends.GooseMetricKey
import java.time.LocalDate

internal fun workoutHistoryTarget(w: WorkoutRow) = GooseDrilldownRoute.Workout(
    deviceId = w.deviceId,
    source = w.source,
    sport = w.sport,
    startTs = w.startTs,
    endTs = w.endTs,
)

internal fun workoutToDrilldown(w: WorkoutRow) = GooseRoute.Drilldown(workoutHistoryTarget(w), workoutSnapshot = w)

internal fun buildRootLandscapeBlockers(
    registryBlockers: Set<GooseLandscapeBlocker>,
    actionSheetOpen: Boolean,
    startWorkoutOpen: Boolean,
    manualWorkoutOpen: Boolean,
    logMealOpen: Boolean,
    addNapOpen: Boolean,
    ecgSheetOpen: Boolean,
    externalModalOpen: Boolean,
): Set<GooseLandscapeBlocker> {
    val rootModal = actionSheetOpen || startWorkoutOpen || manualWorkoutOpen || addNapOpen || externalModalOpen
    if (registryBlockers.isEmpty() && !rootModal && !logMealOpen && !ecgSheetOpen) return emptySet()
    return buildSet(registryBlockers.size + 3) {
        addAll(registryBlockers)
        if (logMealOpen) add(GooseLandscapeBlocker.FOOD_LOGGER)
        if (ecgSheetOpen) add(GooseLandscapeBlocker.ECG_CAPTURE)
        if (rootModal) add(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    }
}

internal fun pushStackRoute(
    stack: MutableList<GooseStackEntry>,
    allocEntryId: () -> Long,
    route: GooseRoute,
) {
    if (stack.lastOrNull()?.second != route) stack.add(GooseStackEntry(allocEntryId(), route))
}

internal fun popStackEntry(
    stack: MutableList<GooseStackEntry>,
    saveableStateHolder: SaveableStateHolder,
) {
    if (stack.isNotEmpty()) {
        val removed = stack.removeAt(stack.lastIndex)
        saveableStateHolder.removeState(removed.first)
    }
}

internal fun clearNavStack(
    stack: MutableList<GooseStackEntry>,
    saveableStateHolder: SaveableStateHolder,
) {
    val ids = stack.map { it.first }
    stack.clear()
    ids.forEach { saveableStateHolder.removeState(it) }
}

internal fun replaceWorkoutStackEntry(
    stack: MutableList<GooseStackEntry>,
    entryId: Long,
    saved: WorkoutRow,
) {
    val idx = stack.indexOfFirst { it.first == entryId }
    val existing = (stack.getOrNull(idx)?.second as? GooseRoute.Drilldown)?.target as? GooseDrilldownRoute.Workout ?: return
    stack[idx] = stack[idx].first to GooseRoute.Drilldown(
        workoutHistoryTarget(saved).copy(section = existing.section),
        workoutSnapshot = saved,
    )
}

internal fun dispatchConciergeNavTarget(
    target: ConciergeNavTarget,
    selectedEpochDay: Long,
    onPush: (GooseRoute) -> Unit,
    onPushDrilldown: (GooseDrilldownRoute) -> Unit,
    onOpenFood: (FoodCaptureSubView) -> Unit,
) {
    when (target) {
        is ConciergeNavTarget.RecoveryDetail -> {
            onPushDrilldown(GooseDrilldownRoute.RecoveryDetail(GooseChartRange.fromWire(target.range.wire)))
        }
        is ConciergeNavTarget.MetricHistory -> {
            onPushDrilldown(
                GooseDrilldownRoute.MetricHistory(
                    metric = GooseMetricKey.fromWire(target.metricWireKey),
                    range = GooseChartRange.fromWire(target.range.wire),
                    anchorEpochDay = selectedEpochDay,
                ),
            )
        }
        is ConciergeNavTarget.SleepNight -> {
            val epochDay = runCatching { LocalDate.parse(target.dayKey).toEpochDay() }.getOrDefault(selectedEpochDay)
            onPushDrilldown(GooseDrilldownRoute.SleepNight(epochDay))
        }
        is ConciergeNavTarget.DayTimeline -> {
            val epochDay = runCatching { LocalDate.parse(target.dayKey).toEpochDay() }.getOrDefault(selectedEpochDay)
            onPushDrilldown(GooseDrilldownRoute.DayTimeline(epochDay, target.metricKey))
        }
        is ConciergeNavTarget.JournalEvidence -> {
            onPushDrilldown(GooseDrilldownRoute.JournalEvidence(target.canonical, target.outcome))
        }
        ConciergeNavTarget.FoodCapture -> onOpenFood(FoodCaptureSubView.Main)
        ConciergeNavTarget.FoodLabelOcr -> onOpenFood(FoodCaptureSubView.LabelOcr)
        ConciergeNavTarget.JournalCheckIn -> onPush(GooseRoute.Journal)
        ConciergeNavTarget.CoachSettings -> onPush(GooseRoute.CoachSettings)
    }
}

internal fun dispatchQuickAction(
    action: GooseQuickAction,
    onStartActivity: () -> Unit,
    onLogMeal: () -> Unit,
    onAddPastActivity: () -> Unit,
    onAddNap: () -> Unit,
    onPush: (GooseRoute) -> Unit,
) {
    when (action) {
        GooseQuickAction.StartActivity -> onStartActivity()
        GooseQuickAction.LogMeal -> onLogMeal()
        GooseQuickAction.LogDoseBodyLoad -> onPush(GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H))
        GooseQuickAction.AddPastActivity -> onAddPastActivity()
        GooseQuickAction.AddNap -> onAddNap()
        GooseQuickAction.DailyJournal -> onPush(GooseRoute.Journal)
        GooseQuickAction.PrivateCoach -> onPush(GooseRoute.Coach)
        GooseQuickAction.LiveHrStress -> onPush(GooseRoute.LiveHrStress)
    }
}

internal fun resolveTwinPortalTarget(
    portal: QuipPortal,
    selectedEpochDay: Long,
): Pair<GooseRoute?, GooseDrilldownRoute?> = when (portal) {
    QuipPortal.NONE, QuipPortal.FLAG_TRIAL_CONFOUNDER -> null to null
    QuipPortal.RECOVERY_DETAIL -> null to GooseDrilldownRoute.RecoveryDetail()
    QuipPortal.SLEEP_DETAIL -> null to GooseDrilldownRoute.SleepNight(selectedEpochDay)
    QuipPortal.STRAIN_DETAIL -> GooseRoute.StrainDetail(selectedEpochDay) to null
    QuipPortal.PK_BODY_LOAD -> GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, selectedEpochDay) to null
    QuipPortal.FOOD_ENERGY -> GooseRoute.FoodEnergy() to null
    QuipPortal.NOF1_LAB -> GooseRoute.BiohackLab to null
    QuipPortal.SAILING_TELEMETRY -> GooseRoute.SailingBiomarkers(SailingBiomarkerSegment.SAILING) to null
    QuipPortal.PRIVATE_COACH -> GooseRoute.Coach to null
}

/**
 * Where a Momentum message's action lands (`MomentumDestination` raw values, `handover-R5-03.md`); null for `none`,
 * none at all, or a value this build does not know, so the card simply has nowhere to go.
 */
internal fun momentumDestinationRoute(destination: String?, epochDay: Long): GooseRoute? = when (destination) {
    "goalJourney" -> GooseRoute.Goals
    "chargeBreakdown" -> GooseRoute.Drilldown(GooseDrilldownRoute.RecoveryDetail())
    // No separate plan page on Android: the day's strain page holds the target and the sessions.
    "plan" -> GooseRoute.StrainDetail(epochDay)
    "liveSession" -> GooseRoute.LiveWorkout
    else -> null
}

/** The selected day follows "today" when it was showing today, and never sits after it. */
internal fun followToday(selectedEpochDay: Long, oldToday: Long, newToday: Long): Long =
    if (selectedEpochDay == oldToday || selectedEpochDay > newToday) newToday else selectedEpochDay
