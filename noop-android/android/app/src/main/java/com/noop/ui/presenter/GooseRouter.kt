package com.noop.ui.presenter

import com.noop.domain.EpochWindow
import com.noop.domain.TrendsSegment

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import com.noop.biohack.twin.QuipPortal
import com.noop.concierge.ConciergeNavTarget
import com.noop.data.WorkoutRow
import com.noop.sample.inSample
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.biohack.GoosePkTab
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.domain.GooseChartRange
import com.noop.ui.capture.FoodCaptureEntryMode
import com.noop.ui.capture.FoodCaptureLaunch
import com.noop.ui.designsystem.GooseCompoundColors
import com.noop.ui.designsystem.SpacetimeTrendWindow
import com.noop.domain.logicalDayNow
import com.noop.ui.sleep.SleepNightSection
import com.noop.ui.today.GooseQuickAction
import com.noop.ui.trends.GooseMetricKey
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Cross-door compound/time-span focus state (`GooseFocusState`, never persisted across relaunches). */
@Immutable
internal data class GooseFocusState(
    val focusedCompoundId: String? = null,
    val focusedSpan: LongRange? = null,
    val focusedSourceDoor: GooseDoor? = null,
)

/** Active shell focus bridge for pushed L2 routes (bound by `GooseShellHosts` and cleared on dispose). */
internal object GooseActiveFocus {
    private val _state = MutableStateFlow(GooseFocusState())
    val state: StateFlow<GooseFocusState> = _state.asStateFlow()
    @Volatile var activeRouter: GooseRouter? = null; private set
    fun bind(router: GooseRouter) { activeRouter = router; _state.value = router.focus.value }
    fun publish(router: GooseRouter, value: GooseFocusState) { if (activeRouter === router) _state.value = value }
    fun unbind(router: GooseRouter) { if (activeRouter === router) { activeRouter = null; _state.value = GooseFocusState() } }
    fun focusCompound(id: String?, from: GooseDoor) { activeRouter?.focusCompound(id, from) }
    fun focusSpan(span: LongRange?, from: GooseDoor) { activeRouter?.focusSpan(span, from) }
    fun reconcileFocus(available: Set<String>) { activeRouter?.reconcileFocus(available) }
}

/** The four root doors on the bottom dock (`KS-04`). */
enum class GooseDoor(val label: String) {
    Today("Today"),
    Journal("Journal"),
    Trends("Trends"),
    More("More"),
}

/** Unified modal capture mode opened from the dock `+` orb or contextual capture actions. */
enum class CaptureMode {
    Dose,
    Food,
    Activity,
}

/** Date selection scope for the unified [GooseModal.DatePicker]. */
enum class DateScope {
    Shared,
    Page,
}

enum class SleepChartViewMode(val wire: String) {
    STAGES("stages"),
    TRACKS("tracks"),
    ;

    companion object {
        fun fromWire(w: String): SleepChartViewMode =
            entries.firstOrNull { it.wire.equals(w, ignoreCase = true) } ?: STAGES
    }
}

enum class WorkoutChartSection(val wire: String) {
    OVERVIEW("overview"),
    ZONES("zones"),
    HRR("hrr"),
    ;

    companion object {
        fun fromWire(w: String): WorkoutChartSection =
            entries.firstOrNull { it.wire.equals(w, ignoreCase = true) } ?: OVERVIEW
    }
}

enum class JournalCohortView(val wire: String) {
    DISTRIBUTION("distribution"),
    TIMELINE("timeline"),
    ;

    companion object {
        fun fromWire(w: String): JournalCohortView =
            entries.firstOrNull { it.wire.equals(w, ignoreCase = true) } ?: DISTRIBUTION
    }
}

internal data class LogicalDay(val iso: String)

internal enum class RouteOrigin { today, journal, trends, more, external }

internal data class JournalRoute(
    val day: LogicalDay,
    val segment: JournalSegment,
    val origin: RouteOrigin,
)

internal enum class FoodChild { LOG, ENERGY, PLAN, WEEK, QUALITY }

/**
 * Single flat destination graph for the entire Goose shell (replaces nested `GooseRoute` +
 * `GooseDrilldownRoute` + local modal route silos).
 */
internal sealed interface GooseRoute {
    // Promoted drilldown destinations (formerly nested under GooseDrilldownRoute)
    data class RecoveryDetail(
        val range: GooseChartRange = GooseChartRange.D14,
        val anchorEpochDay: Long? = null,
    ) : GooseRoute

    data class MetricHistory(
        val metric: GooseMetricKey,
        val range: GooseChartRange = GooseChartRange.D30,
        val anchorEpochDay: Long? = null,
        val showShadow: Boolean = false,
        val showStackedStages: Boolean = false,
    ) : GooseRoute

    data class SleepNight(
        val epochDay: Long,
        val mode: SleepChartViewMode = SleepChartViewMode.STAGES,
        val section: SleepNightSection = SleepNightSection.NIGHT,
        val interval: EpochWindow? = null,
    ) : GooseRoute

    data class DayTimeline(
        val epochDay: Long,
        val metricKey: String = "heartRate",
    ) : GooseRoute

    data class Workout(
        val deviceId: String,
        val source: String,
        val sport: String,
        val startTs: Long,
        val endTs: Long,
        val section: WorkoutChartSection = WorkoutChartSection.OVERVIEW,
        val workoutSnapshot: WorkoutRow? = null,
    ) : GooseRoute

    data class JournalEvidence(
        val canonical: String,
        val outcome: String,
        val cohort: JournalCohortView = JournalCohortView.DISTRIBUTION,
        val journalSelectionId: String? = null,
        val anchorEpochDay: Long? = null,
        val sessionTag: String? = null,
    ) : GooseRoute

    data class BloodworkVault(
        val initialMarkerKey: String? = null,
    ) : GooseRoute

    // First-class circadian zoom destinations promoted out of local modal flags
    data class Timeline36h(
        val epochDay: Long,
        val selectedEpochSec: Long? = null,
        val fromBehaviours: Boolean = false,
        val rrAnchorEpochSec: Long? = null,
        val hourOffset: Int = 0,
    ) : GooseRoute {
        fun hour(anchorEpochSec: Long?) = RrOscilloscope(
            epochDay, if (rrAnchorEpochSec == anchorEpochSec) hourOffset else 0, anchorEpochSec,
        )
    }

    data class RrOscilloscope(
        val epochDay: Long,
        val hourOffset: Int = 0,
        val anchorEpochSec: Long? = null,
    ) : GooseRoute

    // Existing flat shell destinations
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
    data class PreviousSessions(val workout: Workout) : GooseRoute
    data class FoodEnergy(
        val day: LogicalDay,
        val child: FoodChild = FoodChild.ENERGY,
    ) : GooseRoute {
        constructor() : this(day = LogicalDay(""), child = FoodChild.LOG)
        constructor(child: FoodChild) : this(day = LogicalDay(""), child = child)
    }
    data object Devices : GooseRoute
    data object DataSources : GooseRoute
    data object Diagnostics : GooseRoute
    data object Healthspan : GooseRoute
    data object DeltasDetail : GooseRoute
    data object WristAlerts : GooseRoute
    data object Profile : GooseRoute
    data object About : GooseRoute
}

/**
 * Single root modal surface slot replacing all independent modal booleans.
 */
internal sealed interface GooseModal {
    data class Capture(
        val mode: CaptureMode,
        val epochDay: Long,
        val initialFoodMode: FoodCaptureEntryMode = FoodCaptureEntryMode.Main,
        val compoundId: String? = null,
        val foodRequest: FoodCaptureLaunch? = null,
    ) : GooseModal

    data object PocketPond : GooseModal

    data class DatePicker(
        val scope: DateScope = DateScope.Shared,
    ) : GooseModal

    data object StartWorkout : GooseModal
    data object ManualWorkout : GooseModal
    data class EditWorkout(val entryId: Long) : GooseModal
    data object AddNap : GooseModal
    data object EcgCapture : GooseModal
    data class CrashLog(val trace: String) : GooseModal

    data class Confirm(
        val title: String,
        val message: String,
        val confirmLabel: String = "Confirm",
        val destructive: Boolean = false,
        val onConfirm: () -> Unit,
    ) : GooseModal
}

internal typealias GooseStackEntry = Pair<Long, GooseRoute>
internal typealias GooseNavSnapshot = Triple<Int, Long?, GooseRoute?>

internal const val ROUTE_SEP = "\u001F"
private const val DRILL_SEP = "\u001E"
internal const val ROOT_TABS_STATE_KEY = "goose_root_tabs"

/**
 * Single source of truth for root door selection, canonical shared `selectedDate` (`04:00` rollover
 * via [GooseClock.logicalDayNow]), flat [GooseRoute] stack, single [GooseModal], persistent door
 * [LazyListState]s, and single root [activeUndo] slot.
 */
@Stable
internal class GooseRouter(
    initialDoor: GooseDoor = GooseDoor.Today,
    initialJournalSegment: JournalSegment = JournalSegment.Doses,
    initialTrendsSegment: TrendsSegment = TrendsSegment.Trends,
    initialEpochDay: Long = logicalDayNow().toEpochDay(),
    initialNextEntryId: Long = 1L,
    initialStack: List<GooseStackEntry> = emptyList(),
) {
    var door by mutableStateOf(initialDoor)
    var journalSegment by mutableStateOf(initialJournalSegment)
    var trendsSegment by mutableStateOf(initialTrendsSegment)
    var trendsWindow by mutableStateOf(SpacetimeTrendWindow.D21)
    var selectedEpochDay by mutableLongStateOf(initialEpochDay)
    var modal by mutableStateOf<GooseModal?>(null)
    var activeUndo by mutableStateOf<UndoableCommitReceipt?>(null)
    var journalActiveDays by mutableStateOf(JournalActiveDays())
    var reselectSignal by mutableIntStateOf(0)

    private val _focus = MutableStateFlow(GooseFocusState())
    val focus: StateFlow<GooseFocusState> = _focus.asStateFlow()

    private fun updateFocus(next: GooseFocusState) {
        if (_focus.value != next) { _focus.value = next; GooseActiveFocus.publish(this, next) }
    }

    fun focusCompound(id: String?, from: GooseDoor) {
        val canonical = id?.trim()?.takeIf { it.isNotEmpty() }?.let(GooseCompoundColors::canonicalKey)
        val cur = _focus.value
        updateFocus(cur.copy(focusedCompoundId = if (canonical == null || canonical == cur.focusedCompoundId) null else canonical, focusedSourceDoor = from))
    }

    fun focusSpan(span: LongRange?, from: GooseDoor) {
        val cur = _focus.value
        updateFocus(cur.copy(focusedSpan = if (span != null && span == cur.focusedSpan) null else span, focusedSourceDoor = from))
    }

    fun clearFocus() = updateFocus(GooseFocusState())

    fun reconcileFocus(available: Set<String>) {
        val currentId = _focus.value.focusedCompoundId ?: return
        val keys = available.mapNotNull { it.trim().takeIf(String::isNotEmpty)?.let(GooseCompoundColors::canonicalKey) }.toSet()
        if (GooseCompoundColors.canonicalKey(currentId) !in keys) clearFocus()
    }

    private var nextEntryId: Long = initialNextEntryId
    val stack = mutableStateListOf<GooseStackEntry>().apply { addAll(initialStack) }

    val todayListState: LazyListState = LazyListState()
    val journalDosesListState: LazyListState = LazyListState()
    val journalFoodListState: LazyListState = LazyListState()
    // The mounted Behaviours segment supplies its day- and source-scoped list for dock reselection.
    var journalBehavioursListState by mutableStateOf(LazyListState())
    val trendsListState: LazyListState = LazyListState()
    val moreListState: LazyListState = LazyListState()

    val selectedDate: LocalDate
        get() = LocalDate.ofEpochDay(selectedEpochDay)

    // Doses and Food step the shared date. A saved report from a hidden segment can be older.
    val dockEpochDay: Long
        get() = if (door == GooseDoor.Journal && journalSegment == JournalSegment.Behaviours) {
            journalActiveDays.behaviours ?: selectedEpochDay
        } else selectedEpochDay

    val dock: GooseDockDestination
        get() = GooseDockDestination(door, journalSegment)

    val topEntry: GooseStackEntry?
        get() = stack.lastOrNull()

    val topRoute: GooseRoute?
        get() = stack.lastOrNull()?.second

    fun listStateFor(targetDoor: GooseDoor, segment: JournalSegment = journalSegment): LazyListState = when (targetDoor) {
        GooseDoor.Today -> todayListState
        GooseDoor.Journal -> when (segment) {
            JournalSegment.Doses -> journalDosesListState
            JournalSegment.Food -> journalFoodListState
            JournalSegment.Behaviours -> journalBehavioursListState
        }
        GooseDoor.Trends -> trendsListState
        GooseDoor.More -> moreListState
    }

    fun allocateEntryId(): Long = nextEntryId++

    private fun applyDay(nextDay: Long) {
        if (nextDay != selectedEpochDay) updateFocus(_focus.value.copy(focusedSpan = null))
        selectedEpochDay = nextDay
    }

    fun selectDate(date: LocalDate) = applyDay(date.toEpochDay())

    fun followTodayIfPinned(oldToday: Long, newToday: Long) {
        applyDay(followToday(selectedEpochDay, oldToday, newToday))
        journalActiveDays = JournalActiveDays(
            doses = journalActiveDays.doses?.let { followToday(it, oldToday, newToday) },
            food = journalActiveDays.food?.let { followToday(it, oldToday, newToday) },
            behaviours = journalActiveDays.behaviours?.let { followToday(it, oldToday, newToday) },
        )
        (modal as? GooseModal.Capture)?.let { active ->
            modal = active.copy(epochDay = followToday(active.epochDay, oldToday, newToday))
        }
    }

    fun jumpToDay(date: LocalDate, saveableStateHolder: SaveableStateHolder? = null) {
        applyDay(date.toEpochDay())
        clearStack(saveableStateHolder)
        door = GooseDoor.Today
        modal = null
    }

    fun selectDoor(target: GooseDoor, saveableStateHolder: SaveableStateHolder? = null): Boolean {
        if (door == target) {
            popToRoot(saveableStateHolder)
            clearFocus()
            reselectSignal++
            return false
        }
        clearStack(saveableStateHolder)
        door = target
        if (target == GooseDoor.Trends) trendsSegment = TrendsSegment.Trends
        return true
    }

    fun selectDestination(destination: GooseDockDestination, saveableStateHolder: SaveableStateHolder? = null) {
        journalSegment = destination.journalSegment
        if (destination.tab == GooseDoor.Trends) trendsSegment = TrendsSegment.Trends
        door = destination.tab
        clearStack(saveableStateHolder)
    }

    fun selectJournalSegment(segment: JournalSegment) {
        journalSegment = segment
    }

    fun openTrends(window: SpacetimeTrendWindow, saveableStateHolder: SaveableStateHolder? = null) {
        trendsWindow = window
        trendsSegment = TrendsSegment.Trends
        clearStack(saveableStateHolder)
        door = GooseDoor.Trends
        modal = null
    }

    fun openDockCapture(
        capture: GooseDockCapture? = null,
        requestedDay: Long? = null,
        initialFoodMode: FoodCaptureEntryMode = FoodCaptureEntryMode.Main,
        foodRequest: FoodCaptureLaunch? = null,
    ) {
        val targetMode = when {
            capture == GooseDockCapture.JournalFood -> CaptureMode.Food
            door == GooseDoor.Journal && journalSegment == JournalSegment.Food -> CaptureMode.Food
            else -> CaptureMode.Dose
        }
        val targetDay = requestedDay ?: dockEpochDay
        val resolvedMode = foodRequest?.mode ?: initialFoodMode
        modal = GooseModal.Capture(
            mode = targetMode,
            epochDay = targetDay,
            initialFoodMode = resolvedMode,
            foodRequest = foodRequest,
        )
    }

    fun openCapture(
        mode: CaptureMode,
        epochDay: Long = selectedEpochDay,
        initialFoodMode: FoodCaptureEntryMode = FoodCaptureEntryMode.Main,
        compoundId: String? = null,
        foodRequest: FoodCaptureLaunch? = null,
    ) {
        modal = GooseModal.Capture(
            mode = mode,
            epochDay = epochDay,
            initialFoodMode = foodRequest?.mode ?: initialFoodMode,
            compoundId = compoundId,
            foodRequest = foodRequest,
        )
    }

    fun openModal(target: GooseModal) {
        modal = target
    }

    fun dismissModal() {
        modal = null
    }

    fun showUndo(receipt: UndoableCommitReceipt) {
        activeUndo = receipt
    }

    fun clearUndo() {
        activeUndo = null
    }

    fun push(route: GooseRoute, sampleActive: Boolean = false, onBlockedInSample: (() -> Unit)? = null): Boolean {
        if (!gooseRouteMayOpen(sampleActive, route)) {
            onBlockedInSample?.invoke()
            return false
        }
        if (stack.lastOrNull()?.second != route) {
            stack.add(GooseStackEntry(allocateEntryId(), route))
        }
        return true
    }

    // Orientation belongs to the current layout. Both launches push exactly one entry.
    @Suppress("UNUSED_PARAMETER")
    fun openBehaviourTimeline(day: LogicalDay, selectedEpochSec: Long?, landscape: Boolean) {
        val date = runCatching { LocalDate.parse(day.iso) }.getOrNull() ?: return
        val epochDay = date.toEpochDay()
        if (topRoute == null && door == GooseDoor.Journal) {
            selectDate(date)
            journalActiveDays = journalActiveDays.with(JournalSegment.Behaviours, epochDay)
        }
        push(GooseRoute.Timeline36h(epochDay, selectedEpochSec, fromBehaviours = true))
    }

    fun pop(saveableStateHolder: SaveableStateHolder? = null): Boolean {
        if (stack.isEmpty()) return false
        val removed = stack.removeAt(stack.lastIndex)
        val hour = removed.second as? GooseRoute.RrOscilloscope
        val timeline = topRoute as? GooseRoute.Timeline36h
        if (hour != null && timeline != null && hour.epochDay == timeline.epochDay) {
            updateTop { timeline.copy(rrAnchorEpochSec = hour.anchorEpochSec, hourOffset = hour.hourOffset) }
        }
        saveableStateHolder?.removeState(removed.first)
        return true
    }

    fun popToRoot(saveableStateHolder: SaveableStateHolder? = null) {
        clearStack(saveableStateHolder)
        modal = null
    }

    fun clearStack(saveableStateHolder: SaveableStateHolder? = null) {
        if (stack.isEmpty()) return
        val ids = stack.map { it.first }
        stack.clear()
        saveableStateHolder?.let { holder -> ids.forEach(holder::removeState) }
    }

    fun replaceWorkoutEntry(entryId: Long, saved: WorkoutRow) {
        val idx = stack.indexOfFirst { it.first == entryId }
        val existing = stack.getOrNull(idx)?.second as? GooseRoute.Workout ?: return
        stack[idx] = stack[idx].first to workoutHistoryTarget(saved).copy(
            section = existing.section,
            workoutSnapshot = saved,
        )
    }

    /**
     * The day the page of [entryId] is about: its route's own day, else the day of the nearest page under it that names
     * one, else the shared day. Health monitor opened from last Tuesday's Recovery is about last Tuesday.
     */
    fun pageDate(entryId: Long?): LocalDate {
        val at = stack.indexOfLast { it.first == entryId }
        val day = (at downTo 0).firstNotNullOfOrNull { stack[it].second.namedEpochDay }
        return LocalDate.ofEpochDay(day ?: selectedEpochDay)
    }

    fun updateTop(transform: (GooseRoute) -> GooseRoute) {
        if (stack.isEmpty()) return
        val last = stack.last()
        stack[stack.lastIndex] = last.first to transform(last.second)
    }

    /**
     * Single root Back contract:
     * 1. If `modal != null` -> dismiss modal.
     * 2. Else if `stack.isNotEmpty()` -> pop top `GooseRoute` and clear its saved state.
     * 3. Else if `door == GooseDoor.Trends && trendsSegment != TrendsSegment.Trends` -> reset segment.
     * 4. Else if `door != GooseDoor.Today` -> return to Today door.
     * 5. Else return false so platform back exits cleanly.
     */
    fun handleBack(saveableStateHolder: SaveableStateHolder? = null): Boolean {
        if (modal != null) {
            modal = null
            return true
        }
        if (stack.isNotEmpty()) {
            return pop(saveableStateHolder)
        }
        if (door == GooseDoor.Trends && trendsSegment != TrendsSegment.Trends) {
            trendsSegment = TrendsSegment.Trends
            return true
        }
        if (door != GooseDoor.Today) {
            door = GooseDoor.Today
            return true
        }
        return false
    }

    fun shouldInterceptBack(fullScreenDailyProfileActive: Boolean = false): Boolean =
        modal != null || stack.isNotEmpty() || (!fullScreenDailyProfileActive && (door != GooseDoor.Today || trendsSegment != TrendsSegment.Trends))

    companion object {
        fun saver(workoutsProvider: () -> List<WorkoutRow>): Saver<GooseRouter, Any> = listSaver<GooseRouter, Any>(
            save = { router ->
                buildList {
                    add(router.door.name)
                    add(router.journalSegment.name)
                    add(router.trendsSegment.name)
                    add(router.selectedEpochDay)
                    add(router.nextEntryId)
                    add(SAVED_TRENDS_WINDOW_PREFIX + router.trendsWindow.name)
                    router.stack.forEach { entry ->
                        encodeEntry(entry)?.let(::add)
                    }
                    when (val modal = router.modal) {
                        is GooseModal.Capture -> add(encodeCaptureModal(modal))
                        GooseModal.StartWorkout -> add("start_workout")
                        GooseModal.ManualWorkout -> add("manual_workout")
                        is GooseModal.EditWorkout -> if (router.topEntry?.first == modal.entryId && router.topRoute is GooseRoute.Workout) {
                            add(EDIT_WORKOUT_PREFIX + modal.entryId)
                        }
                        else -> Unit
                    }
                    // Which day was today when this was saved: after a night away "today" must come back as the new one.
                    add(SAVED_JOURNAL_DAYS_PREFIX + listOf(
                        router.journalActiveDays.doses?.toString().orEmpty(),
                        router.journalActiveDays.food?.toString().orEmpty(),
                        router.journalActiveDays.behaviours?.toString().orEmpty(),
                    ).joinToString(","))
                    add(SAVED_TODAY_PREFIX + logicalDayNow().toEpochDay())
                }
            },
            restore = { list ->
                val door = (list.getOrNull(0) as? String)?.let { name -> GooseDoor.entries.firstOrNull { it.name == name } }
                    ?: GooseDoor.Today
                val jSeg = (list.getOrNull(1) as? String)?.let { name -> JournalSegment.entries.firstOrNull { it.name == name } }
                    ?: JournalSegment.Doses
                val tSeg = (list.getOrNull(2) as? String)?.let { name -> TrendsSegment.entries.firstOrNull { it.name == name } }
                    ?: TrendsSegment.Trends
                val now = logicalDayNow().toEpochDay()
                val savedToday = list.firstNotNullOfOrNull { (it as? String)?.takeIf { s -> s.startsWith(SAVED_TODAY_PREFIX) } }
                    ?.removePrefix(SAVED_TODAY_PREFIX)?.toLongOrNull() ?: now
                val epochDay = followToday((list.getOrNull(3) as? Long) ?: now, savedToday, now)
                val nextId = (list.getOrNull(4) as? Long) ?: 1L
                val workouts = workoutsProvider()
                val restoredStack = list.drop(5).mapNotNull { item ->
                    (item as? String)?.let { decodeEntry(it, workouts) }
                }
                GooseRouter(
                    initialDoor = door,
                    initialJournalSegment = jSeg,
                    initialTrendsSegment = tSeg,
                    initialEpochDay = epochDay,
                    initialNextEntryId = nextId,
                    initialStack = restoredStack,
                ).also { router ->
                    val window = list.firstNotNullOfOrNull {
                        (it as? String)?.takeIf { s -> s.startsWith(SAVED_TRENDS_WINDOW_PREFIX) }
                    }?.removePrefix(SAVED_TRENDS_WINDOW_PREFIX)
                    router.trendsWindow = SpacetimeTrendWindow.entries.firstOrNull { it.name == window } ?: SpacetimeTrendWindow.D21
                    router.journalActiveDays = list.firstNotNullOfOrNull {
                        (it as? String)?.takeIf { s -> s.startsWith(SAVED_JOURNAL_DAYS_PREFIX) }
                    }?.removePrefix(SAVED_JOURNAL_DAYS_PREFIX)?.split(',')?.let { cols ->
                        JournalActiveDays(
                            doses = cols.getOrNull(0)?.toLongOrNull()?.let { d -> followToday(d, savedToday, now) },
                            food = cols.getOrNull(1)?.toLongOrNull()?.let { d -> followToday(d, savedToday, now) },
                            behaviours = cols.getOrNull(2)?.toLongOrNull()?.let { d -> followToday(d, savedToday, now) },
                        )
                    } ?: JournalActiveDays()
                    router.modal = list.drop(5).firstNotNullOfOrNull { item ->
                        val raw = item as? String ?: return@firstNotNullOfOrNull null
                        when {
                            raw == "start_workout" -> GooseModal.StartWorkout
                            raw == "manual_workout" -> GooseModal.ManualWorkout
                            raw.startsWith(EDIT_WORKOUT_PREFIX) -> raw.removePrefix(EDIT_WORKOUT_PREFIX).toLongOrNull()
                                ?.takeIf { it == router.topEntry?.first && router.topRoute is GooseRoute.Workout }
                                ?.let { GooseModal.EditWorkout(it) }
                            else -> decodeCaptureModal(raw)?.let { it.copy(epochDay = followToday(it.epochDay, savedToday, now)) }
                        }
                    }
                }
            },
        )
    }
}

internal fun GooseRoute.isBlockedInSample(): Boolean = when (this) {
    GooseRoute.LocalBackupExport,
    GooseRoute.Devices,
    GooseRoute.DataSources,
    GooseRoute.StrapHub,
    GooseRoute.Diagnostics,
    GooseRoute.WristAlerts,
    GooseRoute.SleepPlanner,
    GooseRoute.Settings,
    GooseRoute.Profile,
    GooseRoute.LiveWorkout,
    GooseRoute.Ecg,
    is GooseRoute.BloodworkVault,
    GooseRoute.BiohackLab,
    GooseRoute.Healthspan,
    GooseRoute.LiveHrStress -> true
    else -> false
}

/**
 * A page that the sample has not, because it is about nothing but what is outside the app: a backup is made of the user's own
 * data and goes back into it, and Diagnostics exports the log of their strap and shares a report about their phone. No way leads
 * there ([gooseRouteMayOpen]), and a row that would lead there says so before the tap.
 */
internal fun GooseRoute.isOffInSample(): Boolean =
    (this == GooseRoute.LocalBackupExport || this == GooseRoute.Diagnostics) && inSample()

internal fun gooseRouteMayOpen(sampleActive: Boolean, route: GooseRoute): Boolean =
    !(sampleActive && route.isBlockedInSample()) && !route.isOffInSample()

internal fun gooseLinkMayBeTaken(holdLinks: Boolean, shellFree: Boolean, alreadyAnswered: Boolean): Boolean =
    !holdLinks && (shellFree || alreadyAnswered)

internal fun workoutHistoryTarget(w: WorkoutRow) = GooseRoute.Workout(
    deviceId = w.deviceId,
    source = w.source,
    sport = w.sport,
    startTs = w.startTs,
    endTs = w.endTs,
    workoutSnapshot = w,
)

internal fun buildRootLandscapeBlockers(
    registryBlockers: Set<GooseLandscapeBlocker>,
    modal: GooseModal?,
    externalModalOpen: Boolean = false,
): Set<GooseLandscapeBlocker> {
    val hasCaptureFood = (modal as? GooseModal.Capture)?.mode == CaptureMode.Food
    val hasEcg = modal is GooseModal.EcgCapture
    val hasRootModal = (modal != null && !hasCaptureFood && !hasEcg) || externalModalOpen
    if (registryBlockers.isEmpty() && !hasCaptureFood && !hasEcg && !hasRootModal) return emptySet()
    return buildSet(registryBlockers.size + 3) {
        addAll(registryBlockers)
        if (hasCaptureFood) add(GooseLandscapeBlocker.FOOD_LOGGER)
        if (hasEcg) add(GooseLandscapeBlocker.ECG_CAPTURE)
        if (hasRootModal) add(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    }
}

internal fun dispatchConciergeNavTarget(
    target: ConciergeNavTarget,
    selectedEpochDay: Long,
    onPush: (GooseRoute) -> Unit,
    onOpenFood: (FoodCaptureEntryMode) -> Unit,
    sessionTag: String? = null,
) {
    when (target) {
        is ConciergeNavTarget.RecoveryDetail -> {
            onPush(GooseRoute.RecoveryDetail(GooseChartRange.fromWire(target.range.wire), anchorEpochDay = selectedEpochDay))
        }
        is ConciergeNavTarget.MetricHistory -> {
            onPush(
                GooseRoute.MetricHistory(
                    metric = GooseMetricKey.fromWire(target.metricWireKey),
                    range = GooseChartRange.fromWire(target.range.wire),
                    anchorEpochDay = selectedEpochDay,
                ),
            )
        }
        is ConciergeNavTarget.SleepNight -> {
            val epochDay = runCatching { LocalDate.parse(target.dayKey).toEpochDay() }.getOrDefault(selectedEpochDay)
            onPush(GooseRoute.SleepNight(epochDay))
        }
        is ConciergeNavTarget.DayTimeline -> {
            val epochDay = runCatching { LocalDate.parse(target.dayKey).toEpochDay() }.getOrDefault(selectedEpochDay)
            onPush(GooseRoute.DayTimeline(epochDay, target.metricKey))
        }
        is ConciergeNavTarget.JournalEvidence -> {
            onPush(
                GooseRoute.JournalEvidence(
                    canonical = target.canonical,
                    outcome = target.outcome,
                    anchorEpochDay = selectedEpochDay,
                    sessionTag = sessionTag,
                ),
            )
        }
        ConciergeNavTarget.FoodCapture -> onOpenFood(FoodCaptureEntryMode.Main)
        ConciergeNavTarget.FoodLabelOcr -> onOpenFood(FoodCaptureEntryMode.LabelOcr)
        ConciergeNavTarget.JournalCheckIn -> onPush(GooseRoute.Journal)
        ConciergeNavTarget.CoachSettings -> onPush(GooseRoute.Settings)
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
        GooseQuickAction.LiveHrStress -> onPush(GooseRoute.LiveHrStress)
    }
}

internal fun resolveTwinPortalTarget(
    portal: QuipPortal,
    selectedEpochDay: Long,
): GooseRoute? = when (portal) {
    QuipPortal.NONE, QuipPortal.FLAG_TRIAL_CONFOUNDER -> null
    QuipPortal.RECOVERY_DETAIL -> GooseRoute.RecoveryDetail()
    QuipPortal.SLEEP_DETAIL -> GooseRoute.SleepNight(selectedEpochDay)
    QuipPortal.STRAIN_DETAIL -> GooseRoute.StrainDetail(selectedEpochDay)
    QuipPortal.PK_BODY_LOAD -> GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, selectedEpochDay)
    QuipPortal.FOOD_ENERGY -> GooseRoute.FoodEnergy()
    QuipPortal.NOF1_LAB -> GooseRoute.BiohackLab
    QuipPortal.SAILING_TELEMETRY -> GooseRoute.BloodworkVault()
    QuipPortal.PRIVATE_COACH -> null
}

internal fun followToday(selectedEpochDay: Long, oldToday: Long, newToday: Long): Long =
    if (selectedEpochDay == oldToday || selectedEpochDay > newToday) newToday else selectedEpochDay

private const val SAVED_TRENDS_WINDOW_PREFIX = "saved_trends_window$ROUTE_SEP"
private const val SAVED_TODAY_PREFIX = "saved_today$ROUTE_SEP"
private const val SAVED_JOURNAL_DAYS_PREFIX = "saved_journal_days$ROUTE_SEP"

/** The day a page is about, when its route names one. Pages without one are about the day of the page they came from. */
internal val GooseRoute.namedEpochDay: Long?
    get() = when (this) {
        is GooseRoute.RecoveryDetail -> anchorEpochDay
        is GooseRoute.MetricHistory -> anchorEpochDay
        is GooseRoute.SleepNight -> epochDay
        is GooseRoute.DayTimeline -> epochDay
        is GooseRoute.Workout -> com.noop.domain.logicalDay(java.time.Instant.ofEpochSecond(startTs)).toEpochDay()
        is GooseRoute.JournalEvidence -> anchorEpochDay
        is GooseRoute.Timeline36h -> epochDay
        is GooseRoute.RrOscilloscope -> epochDay
        is GooseRoute.StrainDetail -> epochDay
        is GooseRoute.SleepHistory -> epochDay
        is GooseRoute.BodyLoadPk -> initialEpochDay
        is GooseRoute.DoseDetail -> epochDay
        is GooseRoute.FoodEnergy -> day.iso.takeIf { it.isNotBlank() }?.let { runCatching { LocalDate.parse(it).toEpochDay() }.getOrNull() }
        else -> null
    }

private const val EDIT_WORKOUT_PREFIX = "edit_workout$ROUTE_SEP"
private const val CAPTURE_MODAL_PREFIX = "capture_modal$ROUTE_SEP"

private fun decodeFoodMode(raw: String?): FoodCaptureEntryMode = when (raw) {
    "CoachDescribe" -> FoodCaptureEntryMode.Voice
    else -> FoodCaptureEntryMode.entries.firstOrNull { it.name == raw } ?: FoodCaptureEntryMode.Main
}

internal fun encodeCaptureModal(modal: GooseModal.Capture): String = CAPTURE_MODAL_PREFIX + org.json.JSONObject().apply {
    put("mode", modal.mode.name)
    put("day", modal.epochDay)
    put("food", modal.initialFoodMode.name)
    modal.compoundId?.let { put("compound", it) }
    modal.foodRequest?.let {
        put("mealSlot", it.mealSlot)
        put("atSec", it.atEpochSec)
        put("foodRequest", it.mode.name)
        // Voice capture does not start by itself when the sheet is restored.
        put("voice", false)
    }
}.toString()

internal fun decodeCaptureModal(raw: String): GooseModal.Capture? {
    if (!raw.startsWith(CAPTURE_MODAL_PREFIX)) return null
    val o = try { org.json.JSONObject(raw.removePrefix(CAPTURE_MODAL_PREFIX)) } catch (_: org.json.JSONException) { return null }
    val entryMode = decodeFoodMode(o.optString("food"))
    return GooseModal.Capture(
        mode = CaptureMode.entries.firstOrNull { it.name == o.optString("mode") } ?: return null,
        epochDay = if (o.has("day")) o.getLong("day") else return null,
        initialFoodMode = entryMode,
        compoundId = o.optString("compound", "").ifEmpty { null },
        foodRequest = if (!o.has("foodRequest")) null else FoodCaptureLaunch(
            mode = decodeFoodMode(o.optString("foodRequest")),
            mealSlot = o.optString("mealSlot", "").ifEmpty { null },
            atEpochSec = if (o.has("atSec")) o.getLong("atSec") else null,
            autoStartVoice = o.optBoolean("voice", false),
        ),
    )
}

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

internal fun serializePromotedRoute(route: GooseRoute): String? = when (route) {
    is GooseRoute.RecoveryDetail -> buildList {
        add("recovery_detail")
        add(route.range.name)
        route.anchorEpochDay?.let { add(it.toString()) }
    }.joinToString(DRILL_SEP)
    is GooseRoute.MetricHistory -> listOf(
        "metric_drilldown",
        route.metric.wireKey,
        route.range.name,
        route.anchorEpochDay?.toString().orEmpty(),
        if (route.showShadow) "1" else "0",
        if (route.showStackedStages) "1" else "0",
    ).joinToString(DRILL_SEP)
    is GooseRoute.SleepNight -> listOf(
        "sleep_detail",
        route.epochDay.toString(),
        route.mode.wire,
    ).let { parts ->
        if (route.interval == null && route.section == SleepNightSection.NIGHT) parts
        else parts + route.section.name + route.interval?.let { listOf(it.startS.toString(), it.endS.toString()) }.orEmpty()
    }.joinToString(DRILL_SEP)
    is GooseRoute.DayTimeline -> listOf(
        "day_timeline",
        route.epochDay.toString(),
        route.metricKey,
    ).joinToString(DRILL_SEP)
    is GooseRoute.Workout -> listOf(
        "workout_detail",
        route.deviceId,
        route.source,
        route.sport,
        route.startTs.toString(),
        route.endTs.toString(),
        route.section.wire,
    ).joinToString(DRILL_SEP)
    is GooseRoute.JournalEvidence -> buildList {
        add("journal_impact")
        add(route.canonical)
        add(route.outcome)
        add(route.cohort.wire)
        if (route.anchorEpochDay != null || route.sessionTag != null) {
            add(route.anchorEpochDay?.toString().orEmpty())
        }
        if (route.sessionTag != null) {
            add(route.sessionTag)
        }
    }.joinToString(DRILL_SEP)
    is GooseRoute.BloodworkVault -> listOf(
        "bloodwork_vault",
        route.initialMarkerKey.orEmpty(),
    ).joinToString(DRILL_SEP)
    else -> null
}

internal fun deserializePromotedRoute(encoded: String): GooseRoute? = runCatching {
    val parts = encoded.split(DRILL_SEP)
    when (parts.firstOrNull()) {
        "recovery_detail" -> GooseRoute.RecoveryDetail(
            range = parts.getOrNull(1)?.takeIf { it.isNotEmpty() }?.let(GooseChartRange::fromWire)
                ?: GooseChartRange.D14,
            anchorEpochDay = parts.getOrNull(2)?.takeIf { it.isNotEmpty() }?.toLong(),
        )
        "metric_drilldown" -> GooseRoute.MetricHistory(
            metric = GooseMetricKey.fromWire(parts[1]),
            range = GooseChartRange.fromWire(parts[2]),
            anchorEpochDay = parts.getOrNull(3)?.takeIf { it.isNotEmpty() }?.toLong(),
            showShadow = parts.getOrNull(4) == "1",
            showStackedStages = parts.getOrNull(5) == "1",
        )
        "sleep_detail" -> GooseRoute.SleepNight(
            epochDay = parts[1].toLong(),
            mode = SleepChartViewMode.fromWire(parts.getOrNull(2).orEmpty()),
            section = parts.getOrNull(3)?.let(SleepNightSection::valueOf) ?: SleepNightSection.NIGHT,
            interval = parts.getOrNull(4)?.let { EpochWindow(it.toLong(), parts[5].toLong()) },
        )
        "day_timeline" -> GooseRoute.DayTimeline(
            epochDay = parts.getOrNull(1)?.takeIf { it.isNotEmpty() }?.toLong() ?: logicalDayNow().toEpochDay(),
            metricKey = parts.getOrNull(2).orEmpty().ifEmpty { "heartRate" },
        )
        "workout_detail" -> GooseRoute.Workout(
            deviceId = parts[1],
            source = parts[2],
            sport = parts[3],
            startTs = parts[4].toLong(),
            endTs = parts[5].toLong(),
            section = WorkoutChartSection.fromWire(parts.getOrNull(6).orEmpty()),
        )
        "journal_impact" -> GooseRoute.JournalEvidence(
            canonical = parts[1],
            outcome = parts[2],
            cohort = JournalCohortView.fromWire(parts.getOrNull(3).orEmpty()),
            anchorEpochDay = parts.getOrNull(4)?.takeIf { it.isNotBlank() }?.toLongOrNull(),
            sessionTag = parts.getOrNull(5)?.takeIf { it.isNotBlank() },
        )
        "bloodwork_vault" -> GooseRoute.BloodworkVault(
            initialMarkerKey = parts.getOrNull(1)?.takeIf { it.isNotBlank() },
        )
        else -> null
    }
}.getOrNull()

internal fun encodeRoute(route: GooseRoute): String? {
    return when (route) {
    is GooseRoute.JournalEvidence -> {
        val payload = serializePromotedRoute(route) ?: return null
        if (route.journalSelectionId != null) "journal_selection$ROUTE_SEP${route.journalSelectionId}$ROUTE_SEP$payload"
        else "drilldown$ROUTE_SEP$payload"
    }
    is GooseRoute.RecoveryDetail,
    is GooseRoute.MetricHistory,
    is GooseRoute.SleepNight,
    is GooseRoute.DayTimeline,
    is GooseRoute.Workout,
    is GooseRoute.BloodworkVault -> "drilldown$ROUTE_SEP${serializePromotedRoute(route)}"
    is GooseRoute.Timeline36h -> buildList {
        add("timeline_36h")
        add(route.epochDay.toString())
        if (route != GooseRoute.Timeline36h(route.epochDay)) {
            add(route.selectedEpochSec?.toString().orEmpty())
            add(if (route.fromBehaviours) "1" else "0")
            add(route.rrAnchorEpochSec?.toString().orEmpty())
            add(route.hourOffset.toString())
        }
    }.joinToString(ROUTE_SEP)
    is GooseRoute.RrOscilloscope -> buildList {
        add("rr_oscilloscope")
        add(route.epochDay.toString())
        add(route.hourOffset.toString())
        route.anchorEpochSec?.let { add(it.toString()) }
    }.joinToString(ROUTE_SEP)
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
    is GooseRoute.PreviousSessions -> "previous_sessions$ROUTE_SEP${serializePromotedRoute(route.workout)}"
    is GooseRoute.FoodEnergy -> if (route.day.iso.isBlank()) {
        "food_energy$ROUTE_SEP${route.child.name}"
    } else {
        "food_energy$ROUTE_SEP${route.child.name}$ROUTE_SEP${route.day.iso}"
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
            val target = deserializePromotedRoute(payload) as? GooseRoute.JournalEvidence ?: return null
            target.copy(journalSelectionId = id)
        }
        "drilldown" -> {
            val payload = raw.substringAfter(ROUTE_SEP, "")
            val target = deserializePromotedRoute(payload) ?: return null
            if (target is GooseRoute.Workout) {
                val matched = workouts.firstOrNull {
                    it.deviceId == target.deviceId && it.source == target.source &&
                        it.sport == target.sport && it.startTs == target.startTs && it.endTs == target.endTs
                }
                target.copy(workoutSnapshot = matched)
            } else target
        }
        "timeline_36h", "rr_oscilloscope" -> {
            val fields = raw.split(ROUTE_SEP)
            val day = fields.getOrNull(1)?.toLongOrNull() ?: return null
            runCatching {
                LocalDate.ofEpochDay(day)
                fun seconds(index: Int) = fields.getOrNull(index)?.takeIf(String::isNotEmpty)?.toLong()
                    ?.also { Math.multiplyExact(it, 1_000L) }
                if (fields.first() == "timeline_36h") {
                    GooseRoute.Timeline36h(day, seconds(2), fields.getOrNull(3) == "1",
                        seconds(4), fields.getOrNull(5)?.toInt() ?: 0)
                } else {
                    GooseRoute.RrOscilloscope(day, fields.getOrNull(2)?.toInt() ?: 0, seconds(3))
                }
            }.getOrNull()
        }
        "telemetry_grid" -> GooseRoute.DayTimeline(logicalDayNow().toEpochDay())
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
        "previous_sessions" -> (deserializePromotedRoute(raw.substringAfter(ROUTE_SEP, ""))
            as? GooseRoute.Workout)?.let(GooseRoute::PreviousSessions)
        "food_energy" -> {
            val child = FoodChild.entries.firstOrNull { it.name == parts.getOrNull(1) } ?: FoodChild.LOG
            // An undated legacy route has no third field. A supplied day must be a real ISO date.
            val dayIso = parts.getOrNull(2)?.let { rawDay ->
                val day = runCatching { LocalDate.parse(rawDay) }.getOrNull() ?: return null
                if (day.toString() != rawDay) return null
                rawDay
            }.orEmpty()
            GooseRoute.FoodEnergy(day = LogicalDay(dayIso), child = child)
        }
        "sailing" -> {
            if (parts.getOrNull(1) == "BIOMARKERS") {
                GooseRoute.BloodworkVault()
            } else {
                null
            }
        }
        "devices" -> GooseRoute.Devices
        "data_sources" -> GooseRoute.DataSources
        "diagnostics" -> GooseRoute.Diagnostics
        "healthspan" -> GooseRoute.Healthspan
        "deltas_detail" -> GooseRoute.DeltasDetail
        "settings/wrist-alerts" -> GooseRoute.WristAlerts
        "profile" -> GooseRoute.Profile
        "about" -> GooseRoute.About
        else -> null
    }
}
