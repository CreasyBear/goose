package com.noop.ui.goose

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreTraining
import com.noop.core.CoreTrainingReports
import com.noop.core.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZoneId
import java.util.Locale
import kotlin.math.floor
import kotlin.math.roundToInt

private val THEIL_SEN_DASH: PathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 5f))

internal fun muscleStateColor(state: MuscleFreshnessState, tokens: GooseTokens): Color = when (state) {
    MuscleFreshnessState.RECOVERING -> tokens.signalWarning
    MuscleFreshnessState.SETTLING -> tokens.contentSecondary
    MuscleFreshnessState.FRESH -> tokens.signalRecoveryHigh
}

/**
 * Compact `56dp × 18dp` inline progression sparkline for `GooseStrengthLedgerPanel` rows.
 * Static `Modifier.drawWithCache` wrapped in `remember(values, accent, tokens)`.
 */
@Composable
internal fun ExerciseInlineSparkline(
    values: List<Double>,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    if (values.size < 2) return
    val tokens = GooseTheme.tokens
    val drawMod = remember(values, accent, tokens) {
        Modifier
            .width(56.dp)
            .height(18.dp)
            .drawWithCache {
                val w = size.width.coerceAtLeast(12f)
                val h = size.height.coerceAtLeast(8f)
                val padX = 3.dp.toPx()
                val padY = 3.dp.toPx()
                val innerW = (w - padX * 2f).coerceAtLeast(4f)
                val innerH = (h - padY * 2f).coerceAtLeast(4f)
                val minV = values.minOrNull() ?: 0.0
                val maxV = values.maxOrNull() ?: 1.0
                val span = (maxV - minV).takeIf { it > 0.01 } ?: 1.0
                val denom = (values.size - 1).coerceAtLeast(1).toFloat()

                val pts = values.mapIndexed { idx, v ->
                    val norm = if (maxV - minV > 0.01) ((v - minV) / span).toFloat().coerceIn(0f, 1f) else 0.5f
                    Offset(padX + (idx.toFloat() / denom) * innerW, padY + innerH * (1f - norm))
                }
                val path = Path().apply {
                    pts.forEachIndexed { idx, p -> if (idx == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y) }
                }
                val stroke = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val last = pts.last()
                val dotR = 2.25.dp.toPx()

                onDrawBehind {
                    drawPath(path = path, color = accent, style = stroke)
                    drawCircle(color = accent, radius = dotR, center = last)
                }
            }
    }
    Spacer(modifier = modifier.then(drawMod))
}

/**
 * Muscle Freshness & Lift Progression summary panel inside `GooseStrainDetailScreen`.
 */
@Composable
internal fun GooseMuscleFreshnessStrip(
    summary: MuscleFreshnessSummary,
    onOpenProgression: (exerciseId: String?) -> Unit,
    modifier: Modifier = Modifier,
    onOpenMuscle: ((muscleId: String) -> Unit)? = null,
) {
    if (summary.items.isEmpty() && summary.unattributedSets <= 0 && summary.trackedExerciseCount <= 0) {
        return
    }
    val tokens = GooseTheme.tokens
    val freshCount = summary.items.count { it.state == MuscleFreshnessState.FRESH }
    val recCount = summary.items.count { it.state == MuscleFreshnessState.RECOVERING }
    val trailing = if (summary.items.isNotEmpty()) {
        "$freshCount FRESH · $recCount RECOVERING"
    } else {
        "${summary.trackedExerciseCount} LIFTS"
    }

    GooseInstrumentPanel(
        title = "MUSCLE FRESHNESS & LIFT PROGRESSION",
        trailing = trailing,
        trailingColor = if (recCount > 0) tokens.signalWarning else tokens.signalRecoveryHigh,
        modifier = modifier,
    ) {
        if (summary.items.isNotEmpty()) {
            val pairs = summary.items.take(8).chunked(2)
            pairs.forEachIndexed { rowIdx, rowItems ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    rowItems.forEach { item ->
                        MuscleFreshnessChip(
                            item = item,
                            onClick = { onOpenMuscle?.invoke(item.muscleId) ?: onOpenProgression(item.muscleId) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (rowItems.size == 1) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
                if (rowIdx < pairs.lastIndex) {
                    Spacer(Modifier.height(8.dp))
                }
            }
        }

        if (summary.unattributedSets > 0) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = "${summary.unattributedSets} unmapped sets",
                style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                maxLines = 1,
            )
        }

        Spacer(Modifier.height(10.dp))
        GooseHairlineDivider()
        GooseHairlineRow(
            title = "Lift Progression & Personal Records",
            subtitle = "${summary.prCount} recent bests · ${summary.trackedExerciseCount} tracked lifts",
            leadingDotColor = tokens.signalLabActive,
            onClick = { onOpenProgression(null) },
        )
    }
}

@Composable
private fun MuscleFreshnessChip(
    item: MuscleFreshnessItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    val dotColor = muscleStateColor(item.state, tokens)
    Column(
        modifier = modifier
            .defaultMinSize(minHeight = 48.dp)
            .clip(GooseShapes.Card)
            .background(tokens.surfaceSlab)
            .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
            .goosePressable(pressedScale = 0.97f, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f),
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Text(
                    text = item.displayName,
                    style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = item.state.label.uppercase(Locale.US),
                style = GooseType.MonoLabel.copy(color = dotColor),
                maxLines = 1,
            )
        }
        Spacer(Modifier.height(3.dp))
        Text(
            text = "${item.recencyLabel} · ${item.weeklySets} sets",
            style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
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

/**
 * Inline Layer B Strength & Lift Progression sub-screen (`AnimatedContent` + `BackHandler`),
 * requiring zero edits to `GooseRoot.kt` or `GooseDrilldownRouter.kt`.
 */
@Composable
internal fun GooseStrengthProgressionView(
    initialExerciseId: String?,
    dismissedWorkouts: List<String>,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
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

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(tokens.surfaceInstrument)
            .navigationBarsPadding(),
    ) {
        GooseSubpageHeader(
            title = "Strength & Lift Progression",
            subtitle = "${if (spanDays >= 365) "1Y" else "120D"} · EPLEY e1RM & MUSCLE DOSE",
            onBack = onBack,
            instrumentMode = true,
            trailing = {
                ProgressionSpanToggle(
                    spanDays = spanDays,
                    onSelectSpan = { spanDays = it },
                )
            },
        )

        val report = reportState
        if (reportLoading && report == null) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(20.dp),
                contentAlignment = Alignment.Center,
            ) {
                GooseStatusStrip(
                    title = "Loading strength history",
                    detail = "Reading exercise e1RM trends and muscle dose",
                )
            }
            return@Column
        }

        if (report == null || report.exercise.choices.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(20.dp),
                contentAlignment = Alignment.Center,
            ) {
                GooseEmptyState(
                    title = "No tracked lifts yet",
                    reason = "Import Hevy/Liftosaur CSV in Data Sources or log sets to unlock e1RM curves",
                    actionLabel = "BACK",
                    onAction = onBack,
                    reasonMaxLines = 2,
                )
            }
            return@Column
        }

        val chartModel = remember(report) { ExerciseProgressionChartModel.fromReport(report) }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
            ) {
                MovementSelectorBar(
                    choices = report.exercise.choices,
                    selectedId = chartModel.selectedExerciseId,
                    onSelect = { id -> selectedExerciseId = id },
                )

                LiftProgressionChartPanel(
                    chartModel = chartModel,
                    scrubIndex = scrubIndex,
                    onScrubChanged = { scrubIndex = it },
                )

                Spacer(Modifier.height(10.dp))

                LiftRecordsVaultPanel(cells = chartModel.recordsVault)

                if (muscleSummary.items.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    MuscleDoseAndCalibrationPanel(
                        items = muscleSummary.items,
                        focusedMuscleId = effectiveMuscleId,
                        onRecordSoreness = { muscleId, feeling ->
                            scope.launch {
                                submitMuscleSorenessFeedback(
                                    muscleId = muscleId,
                                    feeling = feeling,
                                    onRecordedOnCaller = {
                                        CoreReaderState.noteDataChanged()
                                        feedbackTick++
                                    },
                                )
                            }
                        },
                    )
                }

                if (chartModel.balanceItems.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    StructuralBalancePanel(items = chartModel.balanceItems)
                }

                Spacer(Modifier.height(32.dp))
            }
            GooseBottomEdgeScrim(modifier = Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
private fun ProgressionSpanToggle(
    spanDays: Int,
    onSelectSpan: (Int) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier.padding(end = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        listOf(120 to "120D", 365 to "1Y").forEach { (days, label) ->
            val active = spanDays == days
            Box(
                modifier = Modifier
                    .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    .goosePressable(pressedScale = 0.95f, role = Role.RadioButton) { onSelectSpan(days) },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .clip(GooseShapes.Control)
                        .background(if (active) tokens.surfaceActionPrimary else tokens.surfaceElevated)
                        .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = label,
                        style = GooseType.MonoLabel.copy(
                            color = if (active) tokens.contentOnActionPrimary else tokens.contentSecondary,
                        ),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun MovementSelectorBar(
    choices: List<CoreTrainingReports.ExerciseChoice>,
    selectedId: String?,
    onSelect: (String) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        choices.forEach { choice ->
            val active = choice.id == selectedId
            Box(
                modifier = Modifier
                    .defaultMinSize(minHeight = 48.dp)
                    .clip(GooseShapes.Card)
                    .background(if (active) tokens.surfaceActionPrimary else tokens.surfaceSlab)
                    .border(
                        0.5.dp,
                        if (active) tokens.surfaceActionPrimary else tokens.borderGridRule,
                        GooseShapes.Card,
                    )
                    .goosePressable(pressedScale = 0.96f, role = Role.RadioButton) { onSelect(choice.id) }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "${choice.title} · ${choice.sessions}",
                    style = GooseType.MonoLabel.copy(
                        color = if (active) tokens.contentOnActionPrimary else tokens.contentPrimary,
                    ),
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun LiftProgressionChartPanel(
    chartModel: ExerciseProgressionChartModel,
    scrubIndex: Int?,
    onScrubChanged: (Int?) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val activePoint = scrubIndex?.let { chartModel.points.getOrNull(it) } ?: chartModel.points.lastOrNull()
    val readoutText = activePoint?.let {
        "${StrengthSessionHighlightResolver.formatKgValue(it.value)} kg · ${it.day}"
    } ?: "—"

    GooseInstrumentPanel(
        title = chartModel.metricHeading,
        trailing = chartModel.trendSlopeHeader,
        trailingColor = if (chartModel.trendUnclear) tokens.contentSecondary else tokens.signalLabActive,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom,
        ) {
            Text(
                text = chartModel.selectedTitle,
                style = GooseType.EditorialTitle.copy(color = tokens.contentPrimary),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = readoutText,
                style = GooseType.MonoValue.copy(color = tokens.signalStrain),
                maxLines = 1,
            )
        }
        Spacer(Modifier.height(10.dp))
        LiftProgressionChartCanvas(
            model = chartModel,
            activeIndexProvider = { scrubIndex },
            onScrubChanged = onScrubChanged,
        )
    }
}

@Composable
private fun LiftProgressionChartCanvas(
    model: ExerciseProgressionChartModel,
    activeIndexProvider: () -> Int?,
    onScrubChanged: (Int?) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val textMeasurer = rememberTextMeasurer()
    val yStyle = remember(tokens.contentTertiary) {
        GooseType.MonoCaption.copy(color = tokens.contentTertiary)
    }
    val latestOnScrub by rememberUpdatedState(onScrubChanged)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(164.dp)
            .pointerInput(model.points) {
                val rightGutterPx = 36.dp.toPx()
                detectTapGestures { offset ->
                    val hit = ExerciseProgressionChartModel.resolveNearestPointIndex(
                        points = model.points,
                        touchXPx = offset.x,
                        widthPx = size.width.toFloat(),
                        rightGutterPx = rightGutterPx,
                    )
                    latestOnScrub(if (activeIndexProvider() == hit) null else hit)
                }
            }
            .pointerInput(model.points) {
                val rightGutterPx = 36.dp.toPx()
                detectHorizontalDragGestures(
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        latestOnScrub(
                            ExerciseProgressionChartModel.resolveNearestPointIndex(
                                points = model.points,
                                touchXPx = change.position.x,
                                widthPx = size.width.toFloat(),
                                rightGutterPx = rightGutterPx,
                            ),
                        )
                    },
                )
            },
    ) {
        LiftChartStaticLayer(
            model = model,
            tokens = tokens,
            textMeasurer = textMeasurer,
            yStyle = yStyle,
        )
        LiftChartScrubOverlay(
            model = model,
            activeIndexProvider = activeIndexProvider,
            tokens = tokens,
        )
    }
}

@Composable
private fun LiftChartStaticLayer(
    model: ExerciseProgressionChartModel,
    tokens: GooseTokens,
    textMeasurer: androidx.compose.ui.text.TextMeasurer,
    yStyle: androidx.compose.ui.text.TextStyle,
) {
    val staticMod = remember(model, tokens, textMeasurer, yStyle) {
        Modifier
            .fillMaxSize()
            .drawWithCache {
                val rightGutter = 36.dp.toPx()
                val plotW = (size.width - rightGutter).coerceAtLeast(24f)
                val topPad = 8.dp.toPx()
                val botPad = 8.dp.toPx()
                val plotH = (size.height - topPad - botPad).coerceAtLeast(24f)
                val span = (model.maxValue - model.minValue).coerceAtLeast(1.0)
                fun yFor(v: Double): Float =
                    topPad + plotH * (1f - ((v - model.minValue) / span).toFloat().coerceIn(0f, 1f))

                val midVal = (model.minValue + model.maxValue) * 0.5
                val yTicks = listOf(model.maxValue, midVal, model.minValue).map { tv ->
                    val gy = yFor(tv)
                    val m = textMeasurer.measure("${tv.roundToInt()}", style = yStyle)
                    val yText = (gy - m.size.height * 0.5f).coerceIn(0f, (size.height - m.size.height).coerceAtLeast(0f))
                    Triple(gy, m, Offset(plotW + 4.dp.toPx(), yText))
                }

                val pts = model.points.map { pt -> Offset(pt.xFraction * plotW, yFor(pt.value)) }
                val tracePath = Path().apply {
                    pts.forEachIndexed { idx, p -> if (idx == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y) }
                }
                val trendStart = model.trendFirstValue?.let { v ->
                    val x0 = pts.firstOrNull()?.x ?: 0f
                    Offset(x0, yFor(v))
                }
                val trendEnd = model.trendLastValue?.let { v ->
                    val x1 = pts.lastOrNull()?.x ?: plotW
                    Offset(x1, yFor(v))
                }
                val hairline = 0.5.dp.toPx()
                val traceStroke = Stroke(width = 1.75.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                val dotR = 3.dp.toPx()
                val haloR = 4.5.dp.toPx()

                onDrawBehind {
                    yTicks.forEach { (gy, layout, pos) ->
                        drawLine(tokens.borderHairline, Offset(0f, gy), Offset(plotW, gy), hairline)
                        drawText(layout, topLeft = pos)
                    }
                    if (trendStart != null && trendEnd != null && !model.trendUnclear) {
                        drawLine(
                            color = tokens.signalLabActive.copy(alpha = 0.70f),
                            start = trendStart,
                            end = trendEnd,
                            strokeWidth = 1.25.dp.toPx(),
                            pathEffect = THEIL_SEN_DASH,
                        )
                    }
                    if (pts.size >= 2) {
                        drawPath(path = tracePath, color = tokens.signalStrain, style = traceStroke)
                    }
                    pts.forEach { p ->
                        drawCircle(tokens.chartHaloKnockout, radius = haloR, center = p)
                        drawCircle(tokens.signalStrain, radius = dotR, center = p)
                    }
                }
            }
    }
    Spacer(modifier = staticMod)
}

@Composable
private fun LiftChartScrubOverlay(
    model: ExerciseProgressionChartModel,
    activeIndexProvider: () -> Int?,
    tokens: GooseTokens,
) {
    val latestProvider by rememberUpdatedState(activeIndexProvider)
    Spacer(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                val idx = latestProvider() ?: return@drawBehind
                val pt = model.points.getOrNull(idx) ?: return@drawBehind
                val plotW = (size.width - 36.dp.toPx()).coerceAtLeast(24f)
                val topPad = 8.dp.toPx()
                val botPad = 8.dp.toPx()
                val plotH = (size.height - topPad - botPad).coerceAtLeast(24f)
                val span = (model.maxValue - model.minValue).coerceAtLeast(1.0)
                val sx = floor(pt.xFraction * plotW) + 0.5f
                val sy = topPad + plotH * (1f - ((pt.value - model.minValue) / span).toFloat().coerceIn(0f, 1f))
                drawLine(tokens.chartCrosshair, Offset(sx, topPad), Offset(sx, topPad + plotH), 1.dp.toPx())
                drawCircle(tokens.chartHaloKnockout, radius = 5.5.dp.toPx(), center = Offset(sx, sy))
                drawCircle(tokens.contentPrimary, radius = 3.5.dp.toPx(), center = Offset(sx, sy))
            },
    )
}

@Composable
private fun LiftRecordsVaultPanel(cells: List<ExerciseProgressionChartModel.RecordVaultCell>) {
    val tokens = GooseTheme.tokens
    if (cells.size < 4) return
    GooseInstrumentPanel(
        title = "MEASURED RECORDS VAULT",
        trailing = "EPLEY & REP BANDS",
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                RecordVaultGridCell(cell = cells[0], accent = tokens.signalLabActive, modifier = Modifier.weight(1f))
                Box(modifier = Modifier.width(0.5.dp).fillMaxHeight().background(tokens.borderGridRule))
                RecordVaultGridCell(cell = cells[1], accent = tokens.contentPrimary, modifier = Modifier.weight(1f))
            }
            GooseHairlineDivider()
            Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                RecordVaultGridCell(cell = cells[2], accent = tokens.signalStrain, modifier = Modifier.weight(1f))
                Box(modifier = Modifier.width(0.5.dp).fillMaxHeight().background(tokens.borderGridRule))
                RecordVaultGridCell(cell = cells[3], accent = tokens.contentPrimary, modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun RecordVaultGridCell(
    cell: ExerciseProgressionChartModel.RecordVaultCell,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(modifier = modifier.padding(horizontal = 8.dp, vertical = 10.dp)) {
        Text(cell.label, style = GooseType.MonoLabel.copy(color = tokens.contentTertiary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(4.dp))
        Text(cell.valueText, style = GooseType.MonoValue.copy(color = accent), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(2.dp))
        Text(cell.subText, style = GooseType.MonoCaption.copy(color = tokens.contentSecondary), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun MuscleDoseAndCalibrationPanel(
    items: List<MuscleFreshnessItem>,
    onRecordSoreness: (muscleId: String, feeling: Int) -> Unit,
    focusedMuscleId: String? = null,
) {
    val ordered = remember(items, focusedMuscleId) {
        if (focusedMuscleId == null) {
            items.take(8)
        } else {
            items.sortedByDescending { it.muscleId == focusedMuscleId }.take(8)
        }
    }
    GooseInstrumentPanel(
        title = "MUSCLE WEEKLY SET DOSE & SORENESS",
        trailing = "CALIBRATES RECOVERY τ",
    ) {
        ordered.forEachIndexed { idx, item ->
            MuscleDoseCalibrationRow(
                item = item,
                focused = item.muscleId == focusedMuscleId,
                onRecordSoreness = onRecordSoreness,
            )
            if (idx < ordered.lastIndex) {
                GooseHairlineDivider()
            }
        }
    }
}

@Composable
private fun MuscleDoseCalibrationRow(
    item: MuscleFreshnessItem,
    onRecordSoreness: (muscleId: String, feeling: Int) -> Unit,
    focused: Boolean = false,
) {
    val tokens = GooseTheme.tokens
    val dotColor = muscleStateColor(item.state, tokens)
    val doseMeta = buildList {
        if (focused) add("SELECTED")
        add(item.recencyLabel)
        add("${item.weeklySets} sets")
        item.usualSetsLabel?.let { add(it) }
        if (item.personalTau) add("Personal τ")
    }.joinToString(" · ")

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f),
            ) {
                Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(dotColor))
                Text(item.displayName, style = GooseType.CardTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(
                text = item.state.label.uppercase(Locale.US),
                style = GooseType.MonoLabel.copy(color = dotColor),
                maxLines = 1,
            )
        }
        Spacer(Modifier.height(2.dp))
        Text(doseMeta, style = GooseType.MonoCaption.copy(color = tokens.contentSecondary), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            listOf(0 to "Fresh", 2 to "Sore", 3 to "Taxed").forEach { (feeling, label) ->
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = 48.dp)
                        .clip(GooseShapes.Control)
                        .background(tokens.surfaceSlab)
                        .border(0.5.dp, tokens.borderGridRule, GooseShapes.Control)
                        .goosePressable(pressedScale = 0.96f, role = Role.Button) {
                            onRecordSoreness(item.muscleId, feeling)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = GooseType.MonoLabel.copy(
                            color = tokens.contentSecondary,
                            fontWeight = FontWeight.Medium,
                        ),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun StructuralBalancePanel(items: List<ExerciseProgressionChartModel.StructuralBalanceItem>) {
    val tokens = GooseTheme.tokens
    GooseInstrumentPanel(
        title = "STRUCTURAL SET BALANCE",
        trailing = "7D RATIO",
    ) {
        items.forEachIndexed { idx, b ->
            val deltaMeta = b.usualRangeText ?: b.setsSummary
            GooseInstrumentKvRow(
                key = "${b.label} (${b.setsSummary})",
                value = b.ratioText,
                delta = deltaMeta,
                deltaColor = tokens.contentTertiary,
                showRule = idx < items.lastIndex,
            )
        }
    }
}
