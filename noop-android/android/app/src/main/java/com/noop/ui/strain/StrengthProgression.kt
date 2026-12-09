package com.noop.ui.strain

import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.key
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.noop.ui.trends.usualRangeText
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreTraining
import com.noop.core.CoreTrainingReports
import com.noop.core.runCatchingCancellable
import com.noop.ui.designsystem.GooseEmptyState
import com.noop.ui.designsystem.GooseHairlineDivider
import com.noop.ui.designsystem.GooseKeyValueRow
import com.noop.ui.designsystem.GooseMajorInstrument
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseScrubbableChart
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseStatCell
import com.noop.ui.designsystem.GooseStatStrip
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseTokens
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.GooseUnderlineTabs
import com.noop.ui.GooseLandscapeBlocker
import com.noop.ui.RegisterGooseLandscapeBlocker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZoneId
import java.util.HashMap
import java.util.HashSet
import java.util.Locale

internal fun muscleStateColor(state: MuscleFreshnessState, tokens: GooseTokens): Color = when (state) {
    MuscleFreshnessState.RECOVERING -> tokens.signalWarning
    MuscleFreshnessState.SETTLING -> tokens.contentSecondary
    MuscleFreshnessState.FRESH -> tokens.signalRecoveryHigh
}

/** Which muscles are fresh and which are still recovering, each a door to its lifts, then the door to all lifts. */
@Composable
internal fun MuscleFreshnessOverview(
    summary: MuscleFreshnessSummary,
    onOpenProgression: (exerciseId: String?) -> Unit,
    onOpenMuscle: ((muscleId: String) -> Unit)? = null,
) {
    if (summary.items.isEmpty() && summary.unattributedSets <= 0 && summary.trackedExerciseCount <= 0) return
    val tokens = GooseTheme.tokens
    val fresh = summary.items.count { it.state == MuscleFreshnessState.FRESH }
    val recovering = summary.items.count { it.state == MuscleFreshnessState.RECOVERING }
    GooseSection(
        title = "Muscle freshness",
        trailingDoor = if (summary.items.isNotEmpty()) "$fresh fresh · $recovering recovering" else "${summary.trackedExerciseCount} lifts",
    ) {
        summary.items.take(8).forEach { item ->
            GooseRecordRow(
                title = item.displayName, subtitle = "${item.recencyLabel} · ${item.weeklySets} sets",
                leadingDotColor = muscleStateColor(item.state, tokens), trailingText = item.state.label,
                onClick = { onOpenMuscle?.invoke(item.muscleId) ?: onOpenProgression(item.muscleId) },
            )
            GooseHairlineDivider()
        }
        if (summary.unattributedSets > 0) Text("${summary.unattributedSets} unmapped sets", style = GooseType.Caption.copy(color = tokens.contentTertiary))
        GooseRecordRow(
            title = "Lift progression and personal records",
            subtitle = "${summary.prCount} recent bests · ${summary.trackedExerciseCount} tracked lifts",
            onClick = { onOpenProgression(null) },
        )
    }
}

internal fun resolveTopExerciseIdForMuscle(
    muscleId: String?,
    strengthReport: CoreTrainingReports.Strength?,
    snapshot: CoreTraining.Snapshot?,
): String? {
    val targetGroup = MuscleFreshnessResolver.canonicalHevyMuscleGroup(muscleId) ?: return null
    val groupByExerciseId = HashMap<String, String>()
    val groupByTitle = HashMap<String, String>()
    snapshot?.exercises?.forEach { ex ->
        val grp = MuscleFreshnessResolver.canonicalHevyMuscleGroup(ex.primaryMuscle) ?: return@forEach
        groupByExerciseId[ex.id] = grp
        groupByTitle[ex.title.trim().lowercase(Locale.ROOT)] = grp
    }
    snapshot?.muscles?.fatigue?.forEach { fat ->
        val grp = MuscleFreshnessResolver.canonicalHevyMuscleGroup(fat.muscleId) ?: return@forEach
        if (grp == targetGroup) {
            fat.evidence.forEach { ev ->
                val normTitle = ev.exercise.trim().lowercase(Locale.ROOT)
                if (normTitle.isNotEmpty()) groupByTitle.putIfAbsent(normTitle, grp)
            }
        }
    }
    val choices = strengthReport?.exercise?.choices.orEmpty()
    val matchedChoice = choices.firstOrNull { choice ->
        groupByExerciseId[choice.id] == targetGroup ||
            groupByTitle[choice.title.trim().lowercase(Locale.ROOT)] == targetGroup
    }
    if (matchedChoice != null) return matchedChoice.id
    return snapshot?.exercises?.firstOrNull { ex ->
        MuscleFreshnessResolver.canonicalHevyMuscleGroup(ex.primaryMuscle) == targetGroup
    }?.id
}

internal fun canReuseInitialStrengthReport(
    initialReport: CoreTrainingReports.Strength?,
    spanDays: Int,
    selectedExerciseId: String?,
    coreRevision: Long,
    initialRevision: Long,
    feedbackTick: Int,
): Boolean {
    if (initialReport == null || spanDays != 120 || coreRevision != initialRevision || feedbackTick != 0) {
        return false
    }
    val currentSelected = initialReport.exercise.selectedId
        ?: initialReport.exercise.choices.firstOrNull()?.id
    return selectedExerciseId == null || selectedExerciseId == currentSelected
}

internal fun canReuseInitialTrainingSnapshot(
    initialSnapshot: CoreTraining.Snapshot?,
    spanDays: Int,
    coreRevision: Long,
    initialRevision: Long,
    feedbackTick: Int,
): Boolean = initialSnapshot != null &&
    spanDays == 120 &&
    coreRevision == initialRevision &&
    feedbackTick == 0

internal suspend fun submitMuscleSorenessFeedback(
    muscleId: String,
    feeling: Int,
    recordOffMain: suspend (String, Int) -> Boolean = { m, f ->
        withContext(Dispatchers.IO) { CoreTrainingReports.recordFeedback(m, f) }
    },
    onRecordedOnCaller: () -> Unit,
) {
    if (recordOffMain(muscleId, feeling)) {
        onRecordedOnCaller()
    }
}

/** Strength progression: one lift's estimated one-rep max over time, its records, each muscle's weekly sets, and balance. */
@Composable
internal fun StrengthProgressionScreen(
    initialExerciseId: String?,
    dismissedWorkouts: List<String>,
    onBack: () -> Unit,
    initialMuscleId: String? = null,
    initialStrengthReport: CoreTrainingReports.Strength? = null,
    initialSnapshot: CoreTraining.Snapshot? = null,
) {
    RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    val context = LocalContext.current
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    val initialRevision = remember(initialStrengthReport, initialSnapshot) { coreRevision }

    val choiceIds = remember(initialStrengthReport) {
        initialStrengthReport?.exercise?.choices?.mapTo(HashSet()) { it.id }.orEmpty()
    }
    val effectiveMuscleId = remember(initialMuscleId, initialExerciseId, choiceIds) {
        initialMuscleId ?: initialExerciseId?.takeIf { it !in choiceIds }
            ?.let { MuscleFreshnessResolver.canonicalHevyMuscleGroup(it) }
    }
    val explicitExerciseId = remember(initialExerciseId, effectiveMuscleId) {
        if (effectiveMuscleId != null && initialExerciseId == effectiveMuscleId) null else initialExerciseId
    }
    val seededExerciseId = remember(explicitExerciseId, effectiveMuscleId, initialStrengthReport, initialSnapshot) {
        explicitExerciseId ?: resolveTopExerciseIdForMuscle(effectiveMuscleId, initialStrengthReport, initialSnapshot)
    }

    var selectedExerciseId by rememberSaveable(explicitExerciseId, effectiveMuscleId) { mutableStateOf(seededExerciseId) }
    var muscleSeedApplied by rememberSaveable(effectiveMuscleId) {
        mutableStateOf(explicitExerciseId != null || seededExerciseId != null || effectiveMuscleId == null)
    }
    var spanDays by rememberSaveable { mutableIntStateOf(120) }
    var feedbackTick by remember { mutableIntStateOf(0) }
    var scrubIndex by remember(selectedExerciseId, spanDays) { mutableStateOf<Int?>(null) }
    var reportState by remember {
        mutableStateOf(
            if (canReuseInitialStrengthReport(initialStrengthReport, 120, seededExerciseId, initialRevision, initialRevision, 0)) {
                initialStrengthReport
            } else {
                null
            },
        )
    }
    var snapshotState by remember { mutableStateOf(initialSnapshot) }
    var reportLoading by remember { mutableStateOf(reportState == null) }

    BackHandler(enabled = scrubIndex != null) {
        scrubIndex = null
    }
    BackHandler(enabled = scrubIndex == null) {
        onBack()
    }

    LaunchedEffect(spanDays, coreRevision, feedbackTick, dismissedWorkouts) {
        if (canReuseInitialTrainingSnapshot(initialSnapshot, spanDays, coreRevision, initialRevision, feedbackTick)) {
            snapshotState = initialSnapshot
            return@LaunchedEffect
        }
        snapshotState = withContext(Dispatchers.IO) {
            CoreRead.open(context)
            runCatchingCancellable {
                CoreTraining.snapshot(dismissedWorkouts = dismissedWorkouts, days = spanDays)
            }.getOrNull()
        }
    }

    LaunchedEffect(selectedExerciseId, spanDays, coreRevision, feedbackTick, dismissedWorkouts) {
        if (canReuseInitialStrengthReport(initialStrengthReport, spanDays, selectedExerciseId, coreRevision, initialRevision, feedbackTick)) {
            reportState = initialStrengthReport
            reportLoading = false
            return@LaunchedEffect
        }
        if (reportState == null) reportLoading = true
        val nextReport = withContext(Dispatchers.IO) {
            CoreRead.open(context)
            runCatchingCancellable {
                CoreTrainingReports.strength(
                    days = spanDays,
                    weekOffset = 0,
                    exerciseId = selectedExerciseId,
                    dismissedWorkouts = dismissedWorkouts,
                )
            }.getOrNull()
        }
        reportState = nextReport
        reportLoading = false
    }

    LaunchedEffect(effectiveMuscleId, reportState, snapshotState) {
        if (!muscleSeedApplied && effectiveMuscleId != null && (reportState != null || snapshotState != null)) {
            val resolved = resolveTopExerciseIdForMuscle(effectiveMuscleId, reportState, snapshotState)
            if (resolved != null) {
                selectedExerciseId = resolved
            }
            muscleSeedApplied = true
        }
    }

    val zone = remember { ZoneId.systemDefault() }
    val nowSec = remember(coreRevision, feedbackTick) { System.currentTimeMillis() / 1000L }
    val muscleSummary = remember(reportState, snapshotState, nowSec, zone) {
        MuscleFreshnessResolver.resolve(reportState, snapshotState, nowSec, zone)
    }

    val report = reportState
    val chartModel = remember(report) { report?.takeIf { it.exercise.choices.isNotEmpty() }?.let(ExerciseProgressionChartModel::fromReport) }
    val series = remember(chartModel) { chartModel?.let(::liftProgressionSeries) }
    val active = chartModel?.let { m -> scrubIndex?.let { m.points.getOrNull(it) } ?: m.points.lastOrNull() }
    GoosePageShell(
        title = "Strength progression", subtitle = if (spanDays >= 365) "Last year" else "Last 120 days", onBack = onBack,
        trailing = { GooseTextDoor(if (spanDays >= 365) "Show 120 days" else "Show 1 year", onClick = { spanDays = if (spanDays >= 365) 120 else 365 }) },
        major = {
            GooseMajorInstrument(
                kicker = chartModel?.metricHeading ?: "Lift progression",
                value = active?.let { StrengthSessionHighlightResolver.formatKgValue(it.value) } ?: "—",
                unit = "kg".takeIf { active != null },
                comparison = chartModel?.trendSlopeHeader,
                contextLine = listOfNotNull(chartModel?.selectedTitle, active?.day).joinToString(" · ").ifBlank { null },
                tabs = if (report != null && chartModel != null) ({
                    GooseUnderlineTabs(
                        items = report.exercise.choices.map { it.id to "${it.title} · ${it.sessions}" },
                        selected = chartModel.selectedExerciseId ?: report.exercise.choices.first().id,
                        onSelect = { selectedExerciseId = it },
                    )
                }) else null,
                plot = { plot ->
                    when {
                        series != null -> GooseScrubbableChart(
                            series = series, modifier = plot, showReadout = false, showRangeStrip = false,
                            onActiveIndexChanged = { scrubIndex = it },
                        )
                        reportLoading -> GooseStatusStrip(title = "Loading strength history", detail = "Reading lift trends and weekly sets", modifier = plot)
                        else -> GooseEmptyState(
                            title = "No tracked lifts yet", reason = "Import a lifting log in Data Sources or log sets to see lift trends",
                            actionLabel = "Back", onAction = onBack, modifier = plot,
                        )
                    }
                },
            )
        },
    ) {
        val model = chartModel ?: return@GoosePageShell
        if (model.recordsVault.size >= 2) item(key = "strength_records") {
            GooseSection(title = "Measured records") {
                model.recordsVault.chunked(2).forEach { pair ->
                    if (pair.size == 2) GooseStatStrip(pair.map { GooseStatCell(it.label, it.valueText, it.subText) }, showTopRule = false)
                }
            }
        }
        if (muscleSummary.items.isNotEmpty()) item(key = "strength_muscles") {
            val ordered = if (effectiveMuscleId == null) muscleSummary.items.take(8)
            else muscleSummary.items.sortedByDescending { it.muscleId == effectiveMuscleId }.take(8)
            GooseSection(title = "Weekly sets and soreness") {
                Text("Telling how a muscle feels tunes how fast it is shown as recovered.", style = GooseType.Caption.copy(color = tokens.contentSecondary))
                ordered.forEach { item ->
                    GooseRecordRow(
                        title = item.displayName,
                        subtitle = listOfNotNull(
                            "Selected".takeIf { item.muscleId == effectiveMuscleId }, item.recencyLabel, "${item.weeklySets} sets",
                            item.usualSetsLabel, "Personal recovery rate".takeIf { item.personalTau },
                        ).joinToString(" · "),
                        subtitleMaxLines = 2,
                        leadingDotColor = muscleStateColor(item.state, tokens), trailingText = item.state.label, showChevron = false,
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        listOf(0 to "Fresh", 2 to "Sore", 3 to "Taxed").forEach { (feeling, label) ->
                            GooseTextDoor(label, onClick = {
                                scope.launch {
                                    submitMuscleSorenessFeedback(muscleId = item.muscleId, feeling = feeling, onRecordedOnCaller = {
                                        CoreReaderState.noteDataChanged()
                                        feedbackTick++
                                    })
                                }
                            })
                        }
                    }
                    GooseHairlineDivider()
                }
            }
        }
        if (model.balanceItems.isNotEmpty()) item(key = "strength_balance") {
            GooseSection(title = "Set balance · 7 days", showBottomRule = false) {
                model.balanceItems.forEachIndexed { i, b ->
                    GooseKeyValueRow(key = "${b.label} (${b.setsSummary})", value = b.ratioText, delta = b.usualRangeText ?: b.setsSummary, showRule = i < model.balanceItems.lastIndex)
                }
            }
        }
    }
}
