package com.noop.ui.goals

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.noop.R
import com.noop.core.CoreGoals
import com.noop.core.CoreLongTermGoals
import com.noop.prefs.UnitPrefs
import com.noop.prefs.UnitSystem
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseProportionShare
import com.noop.ui.designsystem.GooseProportionTrack
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseStepperRow
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Which editor the page has open. [Pick] is the `+` sheet that chooses one of the others. */
sealed interface GoalEditorMode {
    data object Pick : GoalEditorMode
    data class Daily(val slot: CoreGoals.DailySlot) : GoalEditorMode
    data class NewPeriod(val period: String) : GoalEditorMode
    data object NewLongTerm : GoalEditorMode
    data object NewCustom : GoalEditorMode
    data class EditCustom(val id: String) : GoalEditorMode
}

/**
 * The Goals page's state: the core snapshot, the open editor, the last failure. Every read and write goes through
 * [bridge] in [scope]; a write is followed by a fresh snapshot, so the page always shows what the core stored.
 */
@Stable
class GoalsModel(val bridge: GoalsBridge, private val scope: CoroutineScope) {
    var output by mutableStateOf<CoreGoals.Output?>(null); private set
    var loaded by mutableStateOf(false); private set
    var failure by mutableStateOf<String?>(null); private set
    var editor by mutableStateOf<GoalEditorMode?>(null)
    var journey by mutableStateOf<CoreLongTermGoals.Journey?>(null); private set

    /** One core call at a time, so a write and its re-read never interleave with another's. */
    private val serial = Mutex()

    fun refresh() = scope.launch { reload() }

    suspend fun reload() = serial.withLock { read() }

    private suspend fun read() {
        output = bridge.snapshot()
        loaded = true
    }

    /** Runs one core write, keeps its error ("limitReached", …) for the page, then re-reads the goals. */
    fun write(op: suspend GoalsBridge.() -> CoreGoals.Change) = scope.launch {
        serial.withLock {
            val change = bridge.op()
            failure = if (change.ok) null else change.error ?: "unavailable"
            read()
        }
    }

    /**
     * Steps a goal's target from the target the core last stored, read inside the write lock, so two quick taps
     * send +1 then +2 rather than +1 twice.
     */
    fun stepTarget(id: String, up: Boolean) = write {
        val g = output?.period?.firstOrNull { it.id == id } ?: return@write CoreGoals.Change(false, "missing")
        val next = (if (up) g.target + g.step else g.target - g.step).coerceIn(g.rangeLow, g.rangeHigh)
        changePeriodGoal(id, "setTarget", next)
    }

    fun openJourney(id: String?) = scope.launch { journey = id?.let { bridge.journey(it) } }

    fun closeEditor(saved: Boolean) {
        editor = null
        if (saved) refresh()
    }
}

/** The Goals page wired to the shared core. */
@Composable
fun GoalsScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current.applicationContext
    val bridge = remember(context) { CoreGoalsBridge(context) }
    GoalsScreen(bridge = bridge, onBack = onBack, modifier = modifier)
}

/** The Goals page over any [bridge]; a test passes synthetic core answers. */
@Composable
fun GoalsScreen(bridge: GoalsBridge, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val model = remember(bridge) { GoalsModel(bridge, scope) }
    LaunchedEffect(model) { model.reload() }
    val system = UnitPrefs.distanceSystem(LocalContext.current)
    GoalsContent(model, system, onBack, modifier)
    model.editor?.let { mode -> GoalEditor(mode, model, onClose = model::closeEditor) }
}

internal const val GOALS_MAJOR_TAG = "goals_major"

/** The horizons, in tab order; "all" is the overview. */
internal val GOAL_HORIZONS = listOf("today", "week", "month", "long")

/** How a goal reaches the core when it is opened or changed. */
internal enum class GoalKind { PERIOD, LONG_TERM, ACTION }

/** One goal as the page draws it, in the plot and in `ACTIVE`; every figure comes from the core snapshot. */
internal data class GoalLine(
    val id: String,
    val horizon: String,
    val kind: GoalKind,
    val label: String,
    val course: GoalCourse,
    val fraction: Float?,
    val pace: Float?,
    val value: String?,
    val subtitle: String,
    val readout: String,
)

/** How many started goals are on course, of how many started (the major's `5 of 7 on course`); More's Goals row reads it. */
internal fun goalsOnCourse(out: CoreGoals.Output): Pair<Int, Int> {
    val started = (out.today.map { GoalCourse.of(it) } + out.period.map { GoalCourse.of(it) } + out.longTerm.map { GoalCourse.of(it) })
        .filter { it.started }
    return started.count { it.onCourse } to started.size
}

/** Behind first, then the rest in [GoalCourse] order; the plot and the list share it. */
internal fun List<GoalLine>.behindFirst(): List<GoalLine> = sortedBy { it.course.ordinal }

@Composable
private fun goalLines(out: CoreGoals.Output, system: UnitSystem): List<GoalLine> {
    val lines = mutableListOf<GoalLine>()
    out.today.forEach { a ->
        val course = GoalCourse.of(a)
        val measured = a.measured?.let { m -> a.measuredTarget?.takeIf { it > 0 }?.let { m to it } }
        val value = measured?.let { (m, t) -> stringResource(R.string.goals_value_of, GoalsWords.number(m, 0), GoalsWords.number(t, 0)) }
        val word = stringResource(course.wordRes)
        lines += GoalLine(
            id = a.id, horizon = "today", kind = GoalKind.ACTION, label = a.title, course = course,
            fraction = measured?.let { (m, t) -> (m / t).toFloat() } ?: if (a.isCompleted) 1f else 0f, pace = null,
            value = value, subtitle = listOfNotNull(word, value).joinToString(" · "),
            readout = listOfNotNull(a.title, value, word).joinToString(" · "),
        )
    }
    out.period.forEach { g ->
        val course = GoalCourse.of(g)
        val name = stringResource(GoalsWords.metricRes(g.metric))
        val word = stringResource(course.wordRes)
        val left = if (g.daysLeft <= 0) stringResource(R.string.forge_goals_ends_today) else stringResource(R.string.forge_goals_days_left, g.daysLeft)
        val value = GoalsWords.progress(g, system)
        val perDay = g.requiredPerDay?.takeIf { course.started && course != GoalCourse.DONE }
            ?.let { stringResource(R.string.goals_per_day, GoalsWords.figure(g.metric, it, system)) }
        lines += GoalLine(
            id = g.id, horizon = g.period, kind = GoalKind.PERIOD, label = name, course = course,
            fraction = g.fraction.toFloat(), pace = g.paceFraction?.toFloat()?.takeIf { course != GoalCourse.PAUSED },
            value = value, subtitle = listOf(word, left).joinToString(" · "),
            readout = listOfNotNull(name, value, perDay, left).joinToString(" · "),
        )
    }
    out.longTerm.forEach { g ->
        val course = GoalCourse.of(g)
        val word = stringResource(course.wordRes)
        val value = g.progress?.let { "${GoalsWords.number(it * 100, 0)}%" }
        val status = g.statusText ?: stringResource(GoalsWords.healthRes(g.health))
        lines += GoalLine(
            id = g.id, horizon = "long", kind = GoalKind.LONG_TERM, label = g.title, course = course,
            fraction = g.progress?.toFloat(), pace = null, value = value,
            subtitle = listOf(status, g.nextAction).filter { it.isNotBlank() }.joinToString(" · "),
            readout = listOfNotNull(g.title, value, word, g.nextAction.takeIf { it.isNotBlank() }).joinToString(" · "),
        )
    }
    return lines
}

private data class PendingRemoval(val longTerm: Boolean, val id: String)

@Composable
private fun GoalsContent(model: GoalsModel, system: UnitSystem, onBack: () -> Unit, modifier: Modifier) {
    val out = model.output
    var tab by rememberSaveable { mutableStateOf("all") }
    var pinned by rememberSaveable { mutableStateOf("") }
    var openId by rememberSaveable { mutableStateOf("") }
    var showAll by rememberSaveable { mutableStateOf(false) }
    var removal by remember { mutableStateOf<PendingRemoval?>(null) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val lines = out?.let { goalLines(it, system) }.orEmpty()
    val activeDaily = out?.daily.orEmpty().filter { it.value != null }
    val hasGoals = lines.isNotEmpty() || activeDaily.isNotEmpty()
    fun open(line: GoalLine) {
        openId = line.id
        if (line.kind == GoalKind.LONG_TERM) model.openJourney(line.id)
        // The major is item 0 and the failure strip, when there is one, item 1: ACTIVE follows them.
        scope.launch { listState.animateScrollToItem(if (model.failure != null) 2 else 1) }
    }
    GoosePageShell(
        title = stringResource(R.string.forge_goals_title),
        onBack = onBack,
        modifier = modifier,
        listState = listState,
        // The one way to add a goal; hidden when the core can't answer, since no editor could load.
        trailing = if (out == null) null else ({
            val label = stringResource(R.string.goals_new_a11y)
            GooseTextDoor("+", onClick = { model.editor = GoalEditorMode.Pick }, modifier = Modifier.semantics { contentDescription = label })
        }),
        major = {
            GoalsMajor(
                out = out, loaded = model.loaded, lines = lines, hasGoals = hasGoals, tab = tab,
                onTab = { tab = it; pinned = ""; showAll = false }, pinned = pinned,
                onPin = { pinned = if (pinned == it) "" else it }, onOpen = ::open,
                onChoose = { model.editor = GoalEditorMode.Pick }, onRetry = model::refresh,
            )
        },
    ) {
        // A local, so the item lambdas below capture a non-null snapshot.
        val o = model.output ?: return@GoosePageShell
        model.failure?.let { f -> item(key = "failure", contentType = "status") { Failure(f, o.periodLimit) } }
        if (!hasGoals) {
            item(key = "no_goals", contentType = "section") {
                Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S16)) {
                    Text(stringResource(R.string.goals_no_goals_line), style = GooseType.Body)
                    Spacer(Modifier.height(GooseSpacing.S12))
                    GooseGhostButton(text = stringResource(R.string.goals_set_up_questions), onClick = { model.editor = GoalEditorMode.NewCustom })
                }
            }
        } else {
            item(key = "active", contentType = "section") {
                ActiveGoals(
                    out = o, model = model, system = system,
                    lines = lines.filter { tab == "all" || it.horizon == tab }.behindFirst(),
                    daily = if (tab == "all" || tab == "today") activeDaily else emptyList(),
                    openId = openId, onToggle = { line ->
                        openId = if (openId == line.id) "" else line.id
                        if (line.kind == GoalKind.LONG_TERM) model.openJourney(line.id.takeIf { openId == it })
                    },
                    showAll = showAll, onShowAll = { showAll = true },
                    onRemove = { removal = it },
                )
            }
        }
        item(key = "records", contentType = "section") { Records(o, model) }
    }
    removal?.let { r ->
        GooseConfirmDialog(
            onDismissRequest = { removal = null },
            title = { Text(stringResource(R.string.forge_goals_delete_title)) },
            text = { Text(stringResource(R.string.forge_goals_delete_text)) },
            confirmButton = {
                GooseTextDoor(stringResource(R.string.forge_goals_delete), onClick = {
                    removal = null
                    model.write { if (r.longTerm) changeLongTerm(r.id, "remove") else changePeriodGoal(r.id, "remove") }
                })
            },
            dismissButton = { GooseTextDoor(stringResource(android.R.string.cancel), onClick = { removal = null }) },
        )
    }
}

@Composable
private fun Failure(error: String, periodLimit: Int) {
    GooseStatusStrip(
        title = stringResource(GoalsWords.failureRes(error), periodLimit),
        dotColor = GooseTheme.tokens.signalWarning,
        modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge),
    )
}

// ---- Major -------------------------------------------------------------------------------------------------------

/** The 2 dp-like gap between goals laid end to end on a horizon's track, as a share of the track. */
private const val GOAL_GAP = 0.012f

private fun courseShare(course: GoalCourse, fraction: Float, tokens: GooseTokens): GooseProportionShare = when (course) {
    GoalCourse.BEHIND -> GooseProportionShare(fraction, tokens.signalWarning, hatched = true)
    GoalCourse.NOT_STARTED, GoalCourse.PAUSED -> GooseProportionShare(fraction, tokens.contentTertiary, outlined = true)
    GoalCourse.TO_DO -> GooseProportionShare(fraction, tokens.contentTertiary)
    else -> GooseProportionShare(fraction, tokens.signalRecoveryHigh)
}

/** A horizon's goals end to end: on course, then behind, then not started, so the states never blur. */
internal fun horizonShares(courses: List<GoalCourse>, tokens: GooseTokens): List<GooseProportionShare> {
    if (courses.isEmpty()) return listOf(GooseProportionShare(1f, tokens.contentTertiary, outlined = true))
    val ordered = courses.sortedBy { c ->
        when {
            c.onCourse -> 0
            c == GoalCourse.BEHIND -> 1
            c == GoalCourse.TO_DO -> 2
            else -> 3
        }
    }
    val each = (1f - GOAL_GAP * (ordered.size - 1)) / ordered.size
    return ordered.flatMapIndexed { i, c ->
        val share = courseShare(c, each, tokens)
        if (i == 0) listOf(share) else listOf(GooseProportionShare(GOAL_GAP, Color.Transparent), share)
    }
}

/** A goal's own bar: its progress, hatched when behind; the pace tick is drawn by the caller's band. */
internal fun goalShares(line: GoalLine, tokens: GooseTokens): List<GooseProportionShare> {
    val f = (line.fraction ?: 0f).coerceIn(0f, 1f)
    return when (line.course) {
        GoalCourse.NOT_STARTED, GoalCourse.PAUSED -> listOf(GooseProportionShare(1f, tokens.contentTertiary, outlined = true))
        else -> listOf(courseShare(line.course, f, tokens))
    }
}

/** The pace tick: one collapsed band at the engine's `paceFraction`, never a round marker. */
internal fun paceBand(line: GoalLine): ClosedFloatingPointRange<Float>? = line.pace?.coerceIn(0f, 1f)?.let { it..it }

private fun courseColor(course: GoalCourse, tokens: GooseTokens): Color = when {
    course == GoalCourse.BEHIND -> tokens.signalWarning
    course.onCourse -> tokens.signalRecoveryHigh
    else -> tokens.contentSecondary
}

@Composable
private fun horizonName(h: String): String = stringResource(
    when (h) {
        "today" -> R.string.goals_tab_today
        "week" -> R.string.goals_tab_week
        "month" -> R.string.goals_tab_month
        "long" -> R.string.goals_tab_long_term
        else -> R.string.goals_tab_all
    },
)

@Composable
private fun kicker(tab: String): String = stringResource(
    when (tab) {
        "today" -> R.string.goals_kicker_today
        "week" -> R.string.goals_kicker_week
        "month" -> R.string.goals_kicker_month
        "long" -> R.string.goals_kicker_long_term
        else -> R.string.goals_kicker_all
    },
)

@Composable
private fun GoalsMajor(
    out: CoreGoals.Output?,
    loaded: Boolean,
    lines: List<GoalLine>,
    hasGoals: Boolean,
    tab: String,
    onTab: (String) -> Unit,
    pinned: String,
    onPin: (String) -> Unit,
    onOpen: (GoalLine) -> Unit,
    onChoose: () -> Unit,
    onRetry: () -> Unit,
) {
    val dash = "—"
    val inTab = lines.filter { tab == "all" || it.horizon == tab }.behindFirst()
    val started = inTab.filter { it.course.started }
    val behind = started.filter { it.course == GoalCourse.BEHIND }
    val notStarted = inTab.count { it.course == GoalCourse.NOT_STARTED }
    val live = out != null && hasGoals
    val value = when {
        out == null && !loaded -> " "
        !live || started.isEmpty() -> dash
        else -> started.count { it.course.onCourse }.toString()
    }
    val context = when {
        out == null && !loaded -> stringResource(R.string.goals_reading)
        out == null -> stringResource(R.string.goals_unavailable_context)
        !hasGoals -> stringResource(R.string.goals_no_goals_yet)
        inTab.isEmpty() -> stringResource(R.string.goals_no_active)
        started.isEmpty() -> stringResource(R.string.goals_not_started_yet)
        tab != "all" && behind.size == 1 -> stringResource(R.string.goals_named_behind, behind.single().label)
        else -> listOfNotNull(
            behind.size.takeIf { it > 0 }?.let { stringResource(R.string.goals_n_behind, it) },
            started.count { it.course == GoalCourse.TO_DO }.takeIf { it > 0 }?.let { stringResource(R.string.goals_n_to_do, it) },
            notStarted.takeIf { it > 0 }?.let { stringResource(R.string.goals_n_not_started, it) },
        ).joinToString(" · ").ifEmpty { stringResource(R.string.goals_all_on_course) }
    }
    val plotted = inTab.take(5)
    val ticks = tab != "all" && plotted.any { it.pace != null }
    GooseMajorInstrument(
        kicker = kicker(tab),
        value = value,
        unit = if (live && started.isNotEmpty()) stringResource(R.string.goals_of_on_course, started.size) else null,
        useMonumentOdometer = true,
        contextLine = context,
        modifier = Modifier.testTag(GOALS_MAJOR_TAG),
        allowIntrinsicPlotHeight = true,
        // Nothing to switch while loading, unavailable or empty: the row keeps its height, so nothing jumps.
        tabs = if (!live) null else ({
            GooseUnderlineTabs(
                items = (listOf("all") + GOAL_HORIZONS).map { it to horizonName(it) },
                selected = tab,
                onSelect = onTab,
            )
        }),
        plot = { plotModifier ->
            Column(plotModifier, verticalArrangement = Arrangement.Top) {
                if (!live || tab == "all") {
                    GOAL_HORIZONS.forEach { h ->
                        HorizonLine(h, if (live) lines.filter { it.horizon == h } else emptyList(), onClick = if (live) ({ onTab(h) }) else null)
                    }
                } else {
                    plotted.forEach { line -> GoalPlotLine(line, pinned == line.id) { onPin(line.id) } }
                }
            }
        },
        readout = {
            val pin = plotted.firstOrNull { it.id == pinned }
            when {
                out == null && !loaded -> Unit
                out == null -> ReadoutWithDoor(stringResource(R.string.goals_unavailable_readout), stringResource(R.string.goals_retry), onRetry)
                !hasGoals -> ReadoutWithDoor(stringResource(R.string.goals_readout_empty), stringResource(R.string.goals_choose_goal), onChoose)
                tab == "all" -> ReadoutText(stringResource(R.string.goals_readout_all))
                pin != null -> ReadoutWithDoor(pin.readout, stringResource(R.string.goals_open).takeIf { pin.kind != GoalKind.ACTION }) { onOpen(pin) }
                else -> ReadoutText(
                    listOfNotNull(
                        stringResource(R.string.goals_readout_tab).takeIf { plotted.isNotEmpty() },
                        (inTab.size - plotted.size).takeIf { it > 0 }?.let { stringResource(R.string.goals_more_below, it) },
                    ).joinToString(" · "),
                )
            }
        },
        source = when {
            out == null -> null
            !hasGoals -> stringResource(R.string.goals_source_plain)
            tab == "all" -> stringResource(R.string.goals_source_all, out.periodLimit)
            ticks -> stringResource(R.string.goals_source_tick)
            else -> stringResource(R.string.goals_source_plain)
        },
    )
}

@Composable
private fun ReadoutText(text: String) {
    Text(text, style = GooseType.Caption.copy(color = GooseTheme.tokens.contentSecondary))
}

@Composable
private fun ReadoutWithDoor(text: String, door: String?, onDoor: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), style = GooseType.Caption.copy(color = GooseTheme.tokens.contentPrimary))
        if (door != null) {
            Spacer(Modifier.width(GooseSpacing.S8))
            GooseTextDoor(door, onClick = onDoor)
        }
    }
}

/** One horizon on the All tab: its name, its counts in words, and its goals end to end. Tapping opens its tab. */
@Composable
private fun HorizonLine(horizon: String, lines: List<GoalLine>, onClick: (() -> Unit)?) {
    val tokens = GooseTheme.tokens
    val started = lines.filter { it.course.started }
    val summary = if (lines.isEmpty()) "—" else listOfNotNull(
        // Never `0 of 0 on course`: with nothing started the row names only what is behind or not started.
        started.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.goals_row_summary, it.count { l -> l.course.onCourse }, it.size) },
        lines.count { it.course == GoalCourse.BEHIND }.takeIf { it > 0 }?.let { stringResource(R.string.goals_n_behind, it) },
        lines.count { it.course == GoalCourse.NOT_STARTED }.takeIf { it > 0 }?.let { stringResource(R.string.goals_n_not_started, it) },
    ).joinToString(" · ")
    Column(
        Modifier.fillMaxWidth().heightIn(min = GooseSpacing.TouchTarget)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
            Text(horizonName(horizon), style = GooseType.Caption.copy(color = tokens.contentPrimary))
            Spacer(Modifier.width(GooseSpacing.S8).weight(1f))
            Text(summary, style = GooseType.Caption.copy(color = tokens.contentSecondary))
        }
        GooseProportionTrack(shares = horizonShares(lines.map { it.course }, tokens), thickness = GooseSpacing.TrackThick)
    }
}

/** One goal on a horizon's tab: label and state word, its value, its bar with the pace tick. Tapping pins it. */
@Composable
private fun GoalPlotLine(line: GoalLine, pinned: Boolean, onClick: () -> Unit) {
    val tokens = GooseTheme.tokens
    Column(
        Modifier.fillMaxWidth().heightIn(min = GooseSpacing.TouchTarget).clickable(role = Role.Button, onClick = onClick),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
            Text(
                line.label,
                Modifier.weight(1f, fill = false),
                style = (if (pinned) GooseType.LabelMedium else GooseType.Caption).copy(color = if (pinned) tokens.contentPrimary else tokens.contentSecondary),
            )
            Text(" · ", style = GooseType.Caption)
            Text(stringResource(line.course.wordRes), style = GooseType.Caption.copy(color = courseColor(line.course, tokens)))
            Spacer(Modifier.width(GooseSpacing.S8).weight(1f))
            line.value?.let { Text(it, style = GooseType.TabularSmall.copy(color = tokens.contentPrimary)) }
        }
        GooseProportionTrack(shares = goalShares(line, tokens), band = paceBand(line), thickness = GooseSpacing.TrackThick)
    }
}

// ---- Minors ------------------------------------------------------------------------------------------------------

@Composable
private fun ActiveGoals(
    out: CoreGoals.Output,
    model: GoalsModel,
    system: UnitSystem,
    lines: List<GoalLine>,
    daily: List<CoreGoals.DailySlot>,
    openId: String,
    onToggle: (GoalLine) -> Unit,
    showAll: Boolean,
    onShowAll: () -> Unit,
    onRemove: (PendingRemoval) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val total = lines.size + daily.size
    val shown = if (showAll) lines else lines.take(5)
    GooseSection(title = stringResource(R.string.goals_active, total)) {
        shown.forEachIndexed { i, line ->
            if (i > 0) GooseHairlineDivider()
            when (line.kind) {
                GoalKind.ACTION -> out.today.firstOrNull { it.id == line.id }?.let { a ->
                    GooseSwitchRow(
                        title = a.title,
                        subtitle = line.subtitle,
                        checked = a.isCompleted,
                        enabled = !a.isAutomatic,
                        onCheckedChange = { model.write { toggleAction(a.actionId, a.day) } },
                    )
                }
                GoalKind.PERIOD -> out.period.firstOrNull { it.id == line.id }?.let { g ->
                    GooseRecordRow(
                        title = line.label,
                        subtitle = line.subtitle,
                        subtitleColor = courseColor(line.course, tokens).takeIf { line.course == GoalCourse.BEHIND },
                        trailingText = line.value,
                        expanded = openId == g.id,
                        showChevron = false,
                        onClick = { onToggle(line) },
                    )
                    if (openId == g.id) PeriodControls(g, model, system) { onRemove(PendingRemoval(false, g.id)) }
                }
                GoalKind.LONG_TERM -> out.longTerm.firstOrNull { it.id == line.id }?.let { g ->
                    GooseRecordRow(
                        title = line.label,
                        subtitle = line.subtitle,
                        subtitleColor = courseColor(line.course, tokens).takeIf { line.course == GoalCourse.BEHIND },
                        trailingText = line.value,
                        expanded = openId == g.id,
                        showChevron = false,
                        onClick = { onToggle(line) },
                    )
                    if (openId == g.id) LongTermControls(g, model) { onRemove(PendingRemoval(true, g.id)) }
                }
            }
        }
        if (!showAll && lines.size > shown.size) {
            GooseHairlineDivider()
            GooseRecordRow(title = stringResource(R.string.goals_show_all, lines.size), showChevron = false, onClick = onShowAll)
        }
        daily.forEachIndexed { i, slot ->
            if (i > 0 || shown.isNotEmpty()) GooseHairlineDivider()
            GooseRecordRow(
                title = stringResource(GoalsWords.slotRes(slot.slot)),
                subtitle = slot.value?.let { GoalsWords.slotValue(slot.slot, it) } ?: stringResource(R.string.forge_goals_daily_off),
                onClick = { model.editor = GoalEditorMode.Daily(slot) },
            )
        }
    }
}

@Composable
private fun PeriodControls(g: CoreGoals.Period, model: GoalsModel, system: UnitSystem, onRemove: () -> Unit) {
    val week = g.period == "week"
    val paused = g.status == "paused"
    GooseStepperRow(
        title = stringResource(R.string.forge_goals_target),
        subtitle = stringResource(R.string.forge_goals_target_note),
        valueText = GoalsWords.figure(g.metric, g.target, system),
        // The step is taken from the target the core last stored, not from this composition's copy.
        onDecrement = { model.stepTarget(g.id, up = false) },
        onIncrement = { model.stepTarget(g.id, up = true) },
        canDecrement = g.target - g.step >= g.rangeLow,
        canIncrement = g.target + g.step <= g.rangeHigh,
    )
    g.counted.forEach { c ->
        GooseKeyValueRow(key = c.title, value = GoalsWords.figure(g.metric, c.value, system), showRule = false)
    }
    if (g.currentStreak > 0) {
        Text(
            stringResource(if (week) R.string.forge_goals_streak_weeks_best else R.string.forge_goals_streak_months_best, g.currentStreak, g.bestStreak),
            style = GooseType.Caption,
        )
    }
    if (g.history.isNotEmpty()) {
        val reached = g.history.count { it.outcome == "achieved" }
        Text(
            stringResource(if (week) R.string.forge_goals_reached_weeks else R.string.forge_goals_reached_months, reached, g.history.size),
            style = GooseType.Caption,
        )
    }
    Row(Modifier.fillMaxWidth()) {
        GooseTextDoor(
            stringResource(if (paused) R.string.forge_goals_resume else R.string.forge_goals_pause),
            onClick = { model.write { changePeriodGoal(g.id, if (paused) "resume" else "pause") } },
        )
        GooseTextDoor(stringResource(R.string.forge_goals_end), onClick = { model.write { changePeriodGoal(g.id, "end") } })
        GooseTextDoor(stringResource(R.string.forge_goals_delete), onClick = onRemove)
    }
}

@Composable
private fun LongTermControls(g: CoreGoals.LongTerm, model: GoalsModel, onRemove: () -> Unit) {
    val paused = g.status == "paused"
    if (g.reason.isNotBlank()) Text(g.reason, style = GooseType.Caption)
    model.journey?.takeIf { it.id == g.id }?.let { j ->
        j.timeSummary?.let { GooseKeyValueRow(key = stringResource(R.string.forge_goals_history), value = it, showRule = false) }
        j.history.takeLast(3).forEach { Text(it.what, style = GooseType.Caption) }
    }
    Row(Modifier.fillMaxWidth()) {
        GooseTextDoor(
            stringResource(if (paused) R.string.forge_goals_resume else R.string.forge_goals_pause),
            onClick = { model.write { changeLongTerm(g.id, if (paused) "resume" else "pause") } },
        )
        GooseTextDoor(stringResource(R.string.forge_goals_past_set_aside), onClick = { model.write { changeLongTerm(g.id, "setAside") } })
        if (g.kind.isNotEmpty()) GooseTextDoor(stringResource(R.string.goals_edit), onClick = { model.editor = GoalEditorMode.EditCustom(g.id) })
        GooseTextDoor(stringResource(R.string.forge_goals_delete), onClick = onRemove)
    }
}

/** Badges and streaks, and the goals that closed; each opens in place. */
@Composable
private fun Records(out: CoreGoals.Output, model: GoalsModel) {
    var badgesOpen by rememberSaveable { mutableStateOf(false) }
    var pastOpen by rememberSaveable { mutableStateOf(false) }
    val m = out.motivation
    GooseSection(title = stringResource(R.string.goals_records), showBottomRule = false) {
        GooseRecordRow(
            title = stringResource(R.string.goals_badges_streaks),
            subtitle = m?.let {
                listOfNotNull(
                    it.bestStepWeek?.let { w -> stringResource(R.string.goals_best_step_week, GoalsWords.number(w.toDouble(), 0)) },
                    it.longestStepStreak.takeIf { s -> s > 0 }?.let { s -> stringResource(R.string.goals_longest_streak, s) },
                ).joinToString(" · ").ifEmpty { null }
            },
            trailingText = m?.earned?.size?.takeIf { it > 0 }?.let { stringResource(R.string.goals_badges_earned, it) },
            expanded = badgesOpen,
            showChevron = false,
            onClick = { badgesOpen = !badgesOpen },
        )
        if (badgesOpen) {
            GooseSwitchRow(
                title = stringResource(R.string.goals_badges_switch),
                subtitle = null,
                checked = out.motivationEnabled,
                onCheckedChange = { on -> model.write { setMotivation(on) } },
            )
            m?.earned?.forEach { b ->
                GooseKeyValueRow(key = "${b.familyTitle} · ${b.title}", value = b.shortValue, showRule = false)
            }
        }
        if (out.past.isNotEmpty()) {
            GooseHairlineDivider()
            GooseRecordRow(
                title = stringResource(R.string.forge_goals_past),
                trailingText = out.past.size.toString(),
                expanded = pastOpen,
                showChevron = false,
                onClick = { pastOpen = !pastOpen },
            )
            if (pastOpen) out.past.forEach { p ->
                GooseKeyValueRow(key = p.title, value = stringResource(GoalsWords.pastRes(p.status)), showRule = false)
            }
        }
    }
}
