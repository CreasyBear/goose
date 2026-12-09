package com.noop.ui.goals

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.noop.R
import com.noop.core.CoreGoalEditor
import com.noop.core.CoreGoalOnboarding
import com.noop.core.CoreGoals
import com.noop.core.CoreLongTermGoals
import com.noop.ui.designsystem.GooseConfirmDialog
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseModalSheet
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseStepperRow
import com.noop.ui.designsystem.GooseSwitchRow
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTextField
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The one goal editor sheet. Each mode is driven by its core op: a daily slot by `goals.saveDaily / turnOffDaily`, a
 * weekly or monthly goal by `goals.setup / addPeriod`, a catalog goal by `goals.catalog / ltDraft / ltCreate`, a goal
 * of your own by the `goals.onboarding` wizard and an existing one by `goals.editor`. [onClose] says whether it saved.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GoalEditor(mode: GoalEditorMode, model: GoalsModel, onClose: (saved: Boolean) -> Unit) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val title = when (mode) {
        is GoalEditorMode.Daily -> stringResource(GoalsWords.slotRes(mode.slot.slot))
        is GoalEditorMode.NewPeriod -> stringResource(if (mode.period == "week") R.string.forge_goals_weekly_goal else R.string.forge_goals_monthly_goal)
        else -> stringResource(R.string.forge_goals_new)
    }
    GooseModalSheet(onDismissRequest = { onClose(false) }, sheetState = sheetState, title = title) {
        GoalEditorBody(mode, model.bridge, onPick = { model.editor = it }, onClose = onClose)
    }
}

/**
 * The editor's content for [mode], outside any sheet, so it can be shown and tested on its own. The `+` sheet
 * ([GoalEditorMode.Pick]) hands the chosen editor to [onPick].
 */
@Composable
fun GoalEditorBody(
    mode: GoalEditorMode,
    bridge: GoalsBridge,
    onPick: (GoalEditorMode) -> Unit = {},
    onClose: (saved: Boolean) -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())
            .padding(horizontal = GooseSpacing.PageEdge, vertical = GooseSpacing.S8),
    ) {
        when (mode) {
            GoalEditorMode.Pick -> PickEditor(onPick)
            is GoalEditorMode.Daily -> DailyEditor(mode.slot, bridge, onClose)
            is GoalEditorMode.NewPeriod -> PeriodEditor(mode.period, bridge, onClose)
            GoalEditorMode.NewLongTerm -> LongTermEditor(bridge, onClose)
            GoalEditorMode.NewCustom -> OnboardingEditor(bridge, onClose)
            is GoalEditorMode.EditCustom -> CustomEditor(mode.id, bridge, onClose)
        }
        Spacer(Modifier.height(GooseSpacing.S16))
    }
}

/** A failed write in the core's words; [periodLimit] fills the weekly/monthly limit, null means a long-term goal. */
@Composable
private fun Failure(error: String?, periodLimit: Int?) {
    if (error == null) return
    val title = if (error == "limitReached" && periodLimit == null) stringResource(R.string.goals_lt_limit)
    else stringResource(GoalsWords.failureRes(error), periodLimit ?: 0)
    GooseStatusStrip(title = title, dotColor = GooseTheme.tokens.signalWarning)
}

/** A loader's placeholder: Loading until the core answered, then unavailable if it answered nothing. */
@Composable
private fun Waiting(answered: Boolean) =
    Text(stringResource(if (answered) R.string.forge_goals_unavailable else R.string.forge_goals_loading), style = GooseType.Caption)

/**
 * The core's choice when another goal already covers the same ground. Replace it (the primary button) closes that
 * goal out: `CoachGoalStore.commit(replacing:)` marks it replaced and keeps it with its history, so it shows under
 * Past goals. Keep both (a ghost button) saves this one beside it, offered only while [canKeepBoth] (the core's
 * `hasRoom`). [labels] carry the core's words (`replaceTitle`, `replace`, `keepBoth`).
 */
@Composable
private fun ReplaceOrKeep(
    labels: Map<String, String>, text: String?, canKeepBoth: Boolean,
    onReplace: () -> Unit, onKeepBoth: () -> Unit, onDismiss: () -> Unit,
) {
    val consequence = stringResource(R.string.goals_replace_consequence)
    GooseConfirmDialog(
        onDismissRequest = onDismiss,
        title = { Text(labels["replaceTitle"] ?: stringResource(R.string.goals_replace_title), style = GooseType.RowTitle) },
        text = { Text(listOfNotNull(text, consequence).joinToString(" "), style = GooseType.Body) },
        confirmButton = {
            Column(verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                GoosePrimaryButton(text = labels["replace"] ?: stringResource(R.string.goals_replace), onClick = onReplace, modifier = Modifier.fillMaxWidth())
                if (canKeepBoth) {
                    GooseGhostButton(text = labels["keepBoth"] ?: stringResource(R.string.goals_keep_both), onClick = onKeepBoth, modifier = Modifier.fillMaxWidth())
                }
            }
        },
        dismissButton = { GooseTextDoor(labels["cancel"] ?: stringResource(android.R.string.cancel), onClick = onDismiss) },
    )
}

/** The `+` sheet: the guided setup first, then a catalog goal, then a weekly or monthly count. */
@Composable
private fun PickEditor(onPick: (GoalEditorMode) -> Unit) {
    val choices = listOf(
        Triple(R.string.goals_guided_title, R.string.goals_guided_subtitle, GoalEditorMode.NewCustom),
        Triple(R.string.goals_catalog_title, R.string.goals_catalog_subtitle, GoalEditorMode.NewLongTerm),
        Triple(R.string.forge_goals_weekly_goal, R.string.goals_week_subtitle, GoalEditorMode.NewPeriod("week")),
        Triple(R.string.forge_goals_monthly_goal, R.string.goals_month_subtitle, GoalEditorMode.NewPeriod("month")),
    )
    choices.forEachIndexed { i, (title, subtitle, mode) ->
        if (i > 0) GooseHairlineDivider()
        GooseRecordRow(title = stringResource(title), subtitle = stringResource(subtitle), onClick = { onPick(mode) })
    }
}

@Composable
private fun Actions(primary: String, enabled: Boolean, onPrimary: () -> Unit, secondary: String, onSecondary: () -> Unit) {
    Spacer(Modifier.height(GooseSpacing.S16))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
        GooseGhostButton(text = secondary, onClick = onSecondary, modifier = Modifier.weight(1f))
        GoosePrimaryButton(text = primary, onClick = onPrimary, enabled = enabled, modifier = Modifier.weight(1f))
    }
}

/** A daily slot steps through the values the core offers for it; nothing is computed here. */
@Composable
private fun DailyEditor(slot: CoreGoals.DailySlot, bridge: GoalsBridge, onClose: (Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    val start = slot.values.indexOf(slot.value ?: slot.defaultValue).takeIf { it >= 0 }
        ?: slot.values.indexOf(slot.defaultValue).coerceAtLeast(0)
    var index by remember { mutableStateOf(start) }
    var ring by remember { mutableStateOf(slot.showsAsRing) }
    var error by remember { mutableStateOf<String?>(null) }
    val value = slot.values.getOrNull(index) ?: slot.defaultValue
    GooseStepperRow(
        title = stringResource(R.string.forge_goals_target),
        subtitle = null,
        valueText = GoalsWords.slotValue(slot.slot, value),
        onDecrement = { index-- },
        onIncrement = { index++ },
        canDecrement = index > 0,
        canIncrement = index < slot.values.size - 1,
    )
    GooseSwitchRow(
        title = stringResource(R.string.forge_goals_show_ring),
        subtitle = stringResource(R.string.forge_goals_show_ring_detail),
        checked = ring,
        onCheckedChange = { ring = it },
    )
    Failure(error, periodLimit = 0)
    Actions(
        primary = stringResource(R.string.forge_goals_save), enabled = true,
        onPrimary = { scope.launch { bridge.saveDaily(slot, value, ring).let { if (it.ok) onClose(true) else error = it.error ?: "" } } },
        secondary = stringResource(R.string.forge_goals_turn_off),
        onSecondary = { scope.launch { bridge.turnOffDaily(slot.slot).let { if (it.ok) onClose(true) else error = it.error ?: "" } } },
    )
}

@Composable
private fun PeriodEditor(initialPeriod: String, bridge: GoalsBridge, onClose: (Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    var setup by remember { mutableStateOf<CoreGoals.Setup?>(null) }
    var period by remember { mutableStateOf(initialPeriod) }
    var metric by remember { mutableStateOf<CoreGoals.MetricChoice?>(null) }
    var target by remember { mutableStateOf(0.0) }
    var error by remember { mutableStateOf<String?>(null) }
    var answered by remember { mutableStateOf(false) }
    LaunchedEffect(bridge) { setup = bridge.setup(); answered = true }
    fun choose(m: CoreGoals.MetricChoice, p: String) {
        metric = m
        target = if (p == "week") m.weekDefault else m.monthDefault
    }
    Text(stringResource(R.string.forge_goals_setup_blurb), style = GooseType.Caption)
    GooseUnderlineTabs(
        items = listOf("week" to stringResource(R.string.forge_goals_weekly), "month" to stringResource(R.string.forge_goals_monthly)),
        selected = period,
        onSelect = { p -> period = p; metric?.let { choose(it, p) } },
    )
    val s = setup ?: return Waiting(answered)
    s.metrics.forEachIndexed { i, m ->
        if (i > 0) GooseHairlineDivider()
        GooseRecordRow(
            title = stringResource(GoalsWords.metricRes(m.metric)),
            subtitle = if (m.available) null else (m.reason ?: stringResource(R.string.forge_goals_no_data_yet)),
            trailingText = if (metric?.metric == m.metric) "✓" else null,
            showChevron = false,
            onClick = if (m.available) ({ choose(m, period) }) else null,
        )
    }
    val m = metric
    if (m != null) {
        val week = period == "week"
        val step = if (week) m.weekStep else m.monthStep
        GooseStepperRow(
            title = stringResource(R.string.forge_goals_target),
            subtitle = stringResource(R.string.forge_goals_range, GoalsWords.number(if (week) m.weekLow else m.monthLow, 1), GoalsWords.number(if (week) m.weekHigh else m.monthHigh, 1)),
            valueText = GoalsWords.number(target, 1),
            onDecrement = { target -= step },
            onIncrement = { target += step },
            canDecrement = target - step >= (if (week) m.weekLow else m.monthLow),
            canIncrement = target + step <= (if (week) m.weekHigh else m.monthHigh),
        )
    }
    Failure(error, s.periodLimit)
    Actions(
        primary = stringResource(R.string.forge_goals_create), enabled = m != null && s.openCount < s.periodLimit,
        onPrimary = {
            val chosen = metric ?: return@Actions
            scope.launch {
                bridge.addPeriodGoal(chosen.metric, period, target, chosen.threshold).let { if (it.ok) onClose(true) else error = it.error ?: "" }
            }
        },
        secondary = stringResource(android.R.string.cancel), onSecondary = { onClose(false) },
    )
}

/** A catalog goal: pick a template, the core suggests the rest (`ltDraft`), creating hands the state back (`ltCreate`). */
@Composable
private fun LongTermEditor(bridge: GoalsBridge, onClose: (Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    var catalog by remember { mutableStateOf<CoreLongTermGoals.Catalog?>(null) }
    var draft by remember { mutableStateOf<CoreLongTermGoals.Draft?>(null) }
    var reason by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var answered by remember { mutableStateOf(false) }
    var clash by remember { mutableStateOf<CoreLongTermGoals.Created?>(null) }
    var judging by remember { mutableStateOf<Job?>(null) }
    LaunchedEffect(bridge) { catalog = bridge.catalog(); answered = true }
    // Only the newest judgement lands: an older answer arriving late is dropped with its job.
    fun judge(state: CoreLongTermGoals.State, action: String) {
        judging?.cancel()
        judging = scope.launch { bridge.ltDraft(state, action)?.let { draft = it } }
    }
    val d = draft
    if (d == null) {
        val c = catalog ?: return Waiting(answered)
        c.templates.forEachIndexed { i, t ->
            if (i > 0) GooseHairlineDivider()
            GooseRecordRow(
                title = t.title,
                subtitle = if (t.available) t.blurb else (t.reason ?: t.blurb),
                onClick = if (t.available) ({ judge(CoreLongTermGoals.State(template = t.id), "suggest") }) else null,
            )
        }
        return
    }
    val s = d.state
    GooseTextField(value = s.title, onValueChange = { draft = d.copy(state = s.copy(title = it)) }, label = stringResource(R.string.goals_field_goal))
    val step = if (d.shape == "sum") d.sumStep else d.levelStep
    GooseStepperRow(
        title = stringResource(R.string.forge_goals_target),
        subtitle = d.rate,
        valueText = GoalsWords.number(s.target, 1),
        onDecrement = { judge(s.copy(target = s.target - step), "none") },
        onIncrement = { judge(s.copy(target = s.target + step), "none") },
        canDecrement = d.shape == "sum" || s.target - step >= d.levelLow,
        canIncrement = d.shape == "sum" || s.target + step <= d.levelHigh,
    )
    GooseSwitchRow(
        title = stringResource(R.string.forge_goals_weekly_goal), subtitle = null, checked = s.weeklyOn,
        onCheckedChange = { judge(s.copy(weeklyOn = it), "weekly") },
    )
    if (s.weeklyOn) {
        GooseStepperRow(
            title = stringResource(R.string.forge_goals_per_period, stringResource(R.string.forge_goals_a_week)),
            subtitle = null,
            valueText = GoalsWords.number(s.weeklyTarget, 1),
            onDecrement = { judge(s.copy(weeklyTarget = s.weeklyTarget - d.perWeekStep), "none") },
            onIncrement = { judge(s.copy(weeklyTarget = s.weeklyTarget + d.perWeekStep), "none") },
            canDecrement = s.weeklyTarget - d.perWeekStep >= d.perWeekLow,
            canIncrement = s.weeklyTarget + d.perWeekStep <= d.perWeekHigh,
        )
    }
    if (d.requiresReason) GooseTextField(value = reason, onValueChange = { reason = it }, label = stringResource(R.string.goals_why_pace))
    Failure(error, periodLimit = null)
    // A goal on the same measure comes back as `sameMeasure`: the wearer replaces it or keeps both.
    fun create(replacing: String?, keepBoth: Boolean) = scope.launch {
        val created = bridge.ltCreate(s, replacing, keepBoth, riskReason = reason.takeIf { d.requiresReason })
        when {
            created.ok -> onClose(true)
            created.error == "sameMeasure" && replacing == null && !keepBoth -> clash = created
            else -> error = created.error ?: ""
        }
    }
    Actions(
        primary = stringResource(R.string.forge_goals_create), enabled = s.title.isNotBlank() && (!d.requiresReason || reason.isNotBlank()),
        onPrimary = { create(replacing = null, keepBoth = false) },
        secondary = stringResource(android.R.string.cancel), onSecondary = { onClose(false) },
    )
    clash?.let { c ->
        ReplaceOrKeep(
            labels = emptyMap(),
            text = c.existingTitle?.let { stringResource(R.string.goals_already_track, it) },
            canKeepBoth = true,
            onReplace = { clash = null; create(replacing = c.existingId, keepBoth = false) },
            onKeepBoth = { clash = null; create(replacing = null, keepBoth = true) },
            onDismiss = { clash = null },
        )
    }
}

/** Shared draft fields of the guided setup and the editor; [labels] are the core's own words. */
@Composable
private fun GoalFields(
    title: String, baseline: String, target: String, quantified: Boolean, labels: Map<String, String>,
    onTitle: (String) -> Unit, onBaseline: (String) -> Unit, onTarget: (String) -> Unit,
) {
    GooseTextField(value = title, onValueChange = onTitle, label = labels["goal"] ?: stringResource(R.string.goals_field_goal))
    if (quantified) {
        GooseTextField(value = baseline, onValueChange = onBaseline, label = labels["from"] ?: stringResource(R.string.goals_field_from))
        GooseTextField(value = target, onValueChange = onTarget, label = labels["to"] ?: stringResource(R.string.goals_field_to))
    }
}

/**
 * The guided setup (`goals.onboarding`): typed fields stay local and are only judged by the core, so a late answer
 * never overwrites what the wearer is typing; step moves and the commit take the core's draft back.
 */
@Composable
private fun OnboardingEditor(bridge: GoalsBridge, onClose: (Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf(CoreGoalOnboarding.Draft()) }
    var state by remember { mutableStateOf<CoreGoalOnboarding.State?>(null) }
    var answered by remember { mutableStateOf(false) }
    var judging by remember { mutableStateOf<Job?>(null) }
    var askReplace by remember { mutableStateOf(false) }
    LaunchedEffect(bridge) { state = bridge.onboarding(draft); answered = true }
    // Only the newest judgement lands: an older answer arriving late is dropped with its job.
    fun edit(next: CoreGoalOnboarding.Draft) {
        draft = next
        judging?.cancel()
        judging = scope.launch { bridge.onboarding(next)?.let { state = it } }
    }
    fun op(name: String, to: String? = null, acknowledging: Boolean = false, replacing: String? = null) = scope.launch {
        judging?.cancel()
        val next = bridge.onboarding(draft, name, to, acknowledging, replacing) ?: return@launch
        if (next.saved) return@launch onClose(true)
        state = next
        draft = next.draft
    }
    val s = state ?: return Waiting(answered)
    val last = draft.step >= s.steps - 1
    fun commit(replacing: String?) = op("commit", acknowledging = s.veryAggressive || s.requiresReason, replacing = replacing)
    Text(s.stepLabel, style = GooseType.Caption)
    Text(s.stepTitle, style = GooseType.CardTitle.copy(color = GooseTheme.tokens.contentPrimary))
    when (draft.step) {
        0 -> s.labels["welcome"]?.let { Text(it, style = GooseType.Body) }
        1 -> s.kinds.forEachIndexed { i, k ->
            if (i > 0) GooseHairlineDivider()
            GooseRecordRow(
                title = k.label, subtitle = k.blurb, trailingText = if (draft.kind == k.id) "✓" else null,
                showChevron = false, onClick = { op("kind", to = k.id) },
            )
        }
        2 -> {
            val quantified = s.kinds.firstOrNull { it.id == draft.kind }?.quantified ?: false
            GoalFields(
                draft.title, draft.baseline, draft.target, quantified, s.labels,
                { edit(draft.copy(title = it)) }, { edit(draft.copy(baseline = it)) }, { edit(draft.copy(target = it)) },
            )
            s.kindNote?.let { Text(it, style = GooseType.Caption) }
        }
        3 -> {
            s.labels["why"]?.let { Text(it, style = GooseType.Caption) }
            s.tags.forEach { (id, label) ->
                GooseSwitchRow(
                    title = label, subtitle = null, checked = id in draft.tags,
                    onCheckedChange = { on -> edit(draft.copy(tags = if (on) draft.tags + id else draft.tags - id)) },
                )
            }
            GooseTextField(value = draft.motivation, onValueChange = { edit(draft.copy(motivation = it)) }, label = s.labels["personal"])
        }
        else -> {
            Text(s.goalTitle, style = GooseType.CardTitle.copy(color = GooseTheme.tokens.contentPrimary))
            Text(s.summary, style = GooseType.Body)
            s.warning?.let { GooseStatusStrip(title = s.labels["pace"] ?: it, detail = it, dotColor = GooseTheme.tokens.signalWarning) }
            if (s.requiresReason) GooseTextField(value = draft.reason, onValueChange = { edit(draft.copy(reason = it)) }, label = s.labels["reasonTitle"])
            s.limitText?.let { Text(it, style = GooseType.Caption) }
        }
    }
    Actions(
        primary = (if (last) s.labels["set"] else s.labels["next"]) ?: stringResource(R.string.goals_next),
        enabled = s.canAdvance && (!last || ((!s.requiresReason || draft.reason.isNotBlank()) && s.limit != "full")),
        onPrimary = {
            when {
                !last -> op("advance")
                s.limit == "kind" -> askReplace = true
                else -> commit(replacing = null)
            }
        },
        secondary = (if (draft.step == 0) s.labels["skip"] else s.labels["back"]) ?: stringResource(R.string.goals_back),
        onSecondary = { if (draft.step == 0) onClose(false) else op("back") },
    )
    if (askReplace) {
        ReplaceOrKeep(
            labels = s.labels, text = s.limitText, canKeepBoth = s.hasRoom,
            onReplace = { askReplace = false; commit(replacing = s.replaceId) },
            onKeepBoth = { askReplace = false; commit(replacing = null) },
            onDismiss = { askReplace = false },
        )
    }
}

/** An existing goal of your own (`goals.editor`): loaded by id, judged as it is typed, saved by the core. */
@Composable
private fun CustomEditor(id: String, bridge: GoalsBridge, onClose: (Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf<CoreGoalEditor.Draft?>(null) }
    var state by remember { mutableStateOf<CoreGoalEditor.State?>(null) }
    var answered by remember { mutableStateOf(false) }
    var judging by remember { mutableStateOf<Job?>(null) }
    var askReplace by remember { mutableStateOf(false) }
    LaunchedEffect(id) { bridge.editor(id, null)?.let { state = it; draft = it.draft }; answered = true }
    // Only the newest judgement lands: an older answer arriving late is dropped with its job.
    fun edit(next: CoreGoalEditor.Draft) {
        draft = next
        judging?.cancel()
        judging = scope.launch { bridge.editor(id, next)?.let { state = it } }
    }
    val s = state ?: return Waiting(answered)
    val d = draft ?: return
    if (!s.found) return Text(stringResource(R.string.forge_goals_gone), style = GooseType.Caption)
    GoalFields(
        d.title, d.baseline, d.target, s.quantified, s.labels,
        { edit(d.copy(title = it)) }, { edit(d.copy(baseline = it)) }, { edit(d.copy(target = it)) },
    )
    s.warning?.let { GooseStatusStrip(title = it, dotColor = GooseTheme.tokens.signalWarning) }
    if (s.needsReason) GooseTextField(value = d.reason, onValueChange = { edit(d.copy(reason = it)) }, label = s.labels["reasonTitle"] ?: stringResource(R.string.goals_why_pace))
    s.limitText?.let { Text(it, style = GooseType.Caption) }
    fun save(replacing: String?) = scope.launch {
        judging?.cancel()
        val saved = bridge.editor(id, d, "save", acknowledging = s.veryAggressive || s.needsReason, replacing = replacing)
        if (saved?.saved == true) onClose(true) else saved?.let { state = it }
    }
    Actions(
        primary = stringResource(R.string.forge_goals_save),
        enabled = s.canSave && (!s.needsReason || d.reason.isNotBlank()),
        onPrimary = { if (s.limit == "kind") askReplace = true else save(null) },
        secondary = stringResource(android.R.string.cancel), onSecondary = { onClose(false) },
    )
    if (askReplace) {
        ReplaceOrKeep(
            labels = s.labels, text = s.limitText, canKeepBoth = s.hasRoom,
            onReplace = { askReplace = false; save(s.replaceId) },
            onKeepBoth = { askReplace = false; save(null) },
            onDismiss = { askReplace = false },
        )
    }
}
