package com.noop.ui.goose

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.noop.core.CoreRead
import com.noop.data.DismissedSleep
import com.noop.data.SleepSession
import com.noop.ui.AppViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

private val DELETED_SLEEP_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM · HH:mm", Locale.US)


// =============================================================================
// 2. SLEEP TAB SCREEN — LAYER C + A HERO & STAGES → LAYER B HYPNOGRAM & GRID
// =============================================================================

internal data class GooseSleepSnapshot(
    val date: LocalDate,
    val day: CoreRead.Day?,
    val night: CoreRead.Night?,
    val naps: List<CoreRead.Nap>,
    val actions: List<NightActions>,
    val overnightHr: List<CoreRead.HeartPoint>,
    val provenance: GooseDayProvenance?,
    val sleepProvenance: com.noop.analytics.SleepProvenance? = null,
    val epochs: com.noop.core.CoreSleepEpochs.Night? = null,
    val regularity: com.noop.analytics.SleepRegularity? = null,
    val napCandidates: List<com.noop.analytics.SleepNapCandidate> = emptyList(),
    val sleepDebt: com.noop.core.CoreSleepDebt.Ledger? = null,
)

internal suspend fun loadGooseSleepSnapshot(
    context: Context,
    viewModel: AppViewModel,
    selectedDate: LocalDate,
    napDetectionOn: Boolean,
): GooseSleepSnapshot = withContext(Dispatchers.IO) {
    CoreRead.open(context)
    val zone = ZoneId.systemDefault()
    val (dayStartSec, dayEndSec) = GooseTelemetryMath.localDayBoundsEpoch(selectedDate, zone)
    val fromSec = selectedDate.minusDays(1).atTime(15, 0).atZone(zone).toEpochSecond()
    val nights = CoreRead.nights(fromSec, dayEndSec)
    val mainNight = nights.maxByOrNull { it.endTs - it.startTs }
    val naps = CoreRead.naps(dayStartSec, dayEndSec)
    val hr = if (mainNight != null) {
        CoreRead.heartRate(mainNight.startTs, mainNight.endTs)
    } else emptyList()
    val dayKey = selectedDate.toString()
    val day = CoreRead.day(dayKey)
    val provenance = viewModel.resolveDayProvenance(dayKey, day?.heroSource.orEmpty())
    val sleepProv = com.noop.core.CoreSleepProvenance.provenanceForDay(dayKey)
    val epochsResp = com.noop.core.CoreSleepProvenance.epochsForDay(dayKey, includeFeatures = true)
    val nightEpochs = mainNight?.let { night ->
        epochsResp?.nights?.filter { it.startTs >= night.startTs && it.endTs <= night.endTs }
            ?.maxByOrNull { it.endTs - it.startTs }
    }
    val regularity = com.noop.core.CoreSleepProvenance.regularityForDay(dayKey, windowDays = 7)
        ?: sleepProv?.regularity
    val dismissed = viewModel.dismissedNapIds()
    val coreNaps = if (napDetectionOn) com.noop.core.CoreSleepProvenance.napCandidatesForDay(
        dayKey, dismissed.toList(),
    ).orEmpty() else emptyList()
    val localPending = viewModel.pendingNaps().filter { c ->
        com.noop.data.NapStore.shouldEnqueue(c, emptySet(), dismissed) &&
        c.end >= dayStartSec && c.end < dayEndSec && coreNaps.none {
            com.noop.analytics.SleepNapCandidate.overlapsHalf(c.start to c.end, it.start to it.end)
        } && naps.none {
            com.noop.analytics.SleepNapCandidate.overlapsHalf(c.start to c.end, it.startTs to it.endTs)
        }
    }.map { c ->
        com.noop.analytics.SleepNapCandidate(
            id = com.noop.analytics.SleepNapCandidate.idFor(c.start, c.end),
            start = c.start,
            end = c.end,
            meanHr = c.meanHr,
            order = c.confidence,
            state = com.noop.analytics.SleepNapCandidate.State.PENDING,
        )
    }
    val mergedPending = if (napDetectionOn) {
        (coreNaps + localPending)
            .filter { it.state == com.noop.analytics.SleepNapCandidate.State.PENDING }
            .distinctBy { it.id }
    } else emptyList()
    val sleepDebt = if (selectedDate == com.noop.ui.logicalDayNow()) {
        runCatching { com.noop.core.CoreSleepDebt.read() }.getOrNull()
            ?: GooseMetricSeriesLoader.loadDatedSleepDebtLedger(viewModel, selectedDate)
    } else {
        GooseMetricSeriesLoader.loadDatedSleepDebtLedger(viewModel, selectedDate)
    }
    GooseSleepSnapshot(
        date = selectedDate,
        day = day,
        night = mainNight,
        naps = naps,
        actions = loadNightActions(selectedDate, zone,
            epochsResp?.takeIf { it.day == dayKey }?.nights?.map { it.startTs to it.endTs }, day?.wakeTarget),
        overnightHr = hr,
        provenance = provenance,
        sleepProvenance = sleepProv,
        epochs = nightEpochs,
        regularity = regularity,
        napCandidates = mergedPending,
        sleepDebt = sleepDebt,
    )
}

internal fun GooseSleepSnapshot.approxBytes(): Long =
    4_096L + 96L * (overnightHr.size + naps.size + actions.size + napCandidates.size +
        (epochs?.stage?.size ?: 0))

internal suspend fun gooseNightSessions(viewModel: AppViewModel, night: CoreRead.Night): List<SleepSession> =
    withContext(Dispatchers.IO) {
        runCatching {
            viewModel.repo.sleepSessionsUnion(viewModel.activeStrapId, night.startTs - 12 * 3600, night.endTs + 12 * 3600)
                .filter { s -> (s.startTsAdjusted ?: s.startTs) < night.endTs && s.endTs > night.startTs }
        }.getOrDefault(emptyList())
    }

@Composable
fun GooseSleepScreen(
    selectedDate: LocalDate,
    viewModel: AppViewModel,
    listState: LazyListState = rememberLazyListState(),
    onOpenSleepPlanner: () -> Unit,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit = { _, _ -> },
    initialViewMode: SleepChartViewMode = SleepChartViewMode.STAGES,
    onViewModeChanged: (SleepChartViewMode) -> Unit = {},
    onAskCoach: ((title: String, summary: String) -> Unit)? = null,
    onOpenDoseDetail: (doseId: String, epochDay: Long) -> Unit = { _, _ -> },
    onOpenBodyLoadPk: (epochDay: Long) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tokens = GooseTheme.tokens
    val inputs = rememberGooseSnapshotKeyInputs(viewModel)
    val coreRevision = inputs.coreRevision
    val napDetectionOn by viewModel.napDetectionEnabled.collectAsStateWithLifecycle()
    val cache = viewModel.gooseSnapshots
    val cacheKey = sleepSnapshotKey(inputs, selectedDate, com.noop.ui.logicalDayNow(), napDetectionOn)
    var data by rememberGooseSnapshot<GooseSleepSnapshot>(cache, cacheKey)
    var editingNight by remember { mutableStateOf<CoreRead.Night?>(null) }
    var showAddNap by remember { mutableStateOf(false) }
    var undoSessions by remember { mutableStateOf<List<SleepSession>>(emptyList()) }

    LaunchedEffect(selectedDate, coreRevision, napDetectionOn, cacheKey) {
        data = cache.loadSnapshot(cacheKey, approxBytes = GooseSleepSnapshot::approxBytes) {
            loadGooseSleepSnapshot(context, viewModel, selectedDate, napDetectionOn)
        }
    }

    val matchedData = data?.takeIf { it.date == selectedDate }
    val wakeGroup = matchedData?.actions?.firstOrNull { it.containsWakeCandidate }
    val sleepState = remember(matchedData, selectedDate) {
        SleepStateReducer.reduce(
            loading = matchedData == null,
            date = selectedDate,
            day = matchedData?.day,
            night = matchedData?.night,
        )
    }

    val sleepAlphaState = animateFloatAsState(
        targetValue = if (data != null && data?.date != selectedDate) 0.78f else 1f,
        animationSpec = tween(140, easing = FastOutSlowInEasing),
        label = "sleep_date_alpha",
    )

    if (editingNight != null || showAddNap) {
        RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    }
    if (LocalGooseLandscapeFullScreenActive.current) {
        return
    }

    val naps = data?.naps.orEmpty()
    val pendingNapCandidates = data?.napCandidates.orEmpty()
    val actions = matchedData?.actions.orEmpty()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(GooseColors.Canvas),
    ) {
        GooseAtmosphericWash(
            accent = GooseColors.Sleep,
            height = 330.dp,
            intensity = 0.14f,
            modifier = Modifier.align(Alignment.TopCenter),
        )

        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(top = 12.dp, bottom = 112.dp),
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = sleepAlphaState.value },
        ) {
            item(key = "header", contentType = "sleep_header") {
                SleepHeaderItem(
                    sleepState = sleepState,
                    matchedData = matchedData,
                    hasUndo = undoSessions.isNotEmpty(),
                    onUndo = {
                        val restore = undoSessions
                        undoSessions = emptyList()
                        scope.launch {
                            viewModel.undoDeleteSleepSessions(restore)
                            cache.noteLocalMutation()
                        }
                    },
                )
            }

            item(key = "hero_and_stages", contentType = "sleep_hero") {
                SleepHeroAndStagesItem(
                    selectedDate = selectedDate,
                    sleepState = sleepState,
                    matchedData = matchedData,
                    wakeGroup = wakeGroup,
                    onEditNight = { editingNight = it },
                    onAddNap = { showAddNap = true },
                    onOpenMetric = onOpenMetric,
                )
            }

            if (sleepState is SleepUiState.Scored) {
                val night = sleepState.night
                val b = sleepState.breakdown

                item(key = "scrubber", contentType = "sleep_scrubber") {
                    SleepHypnogramAndOvernightPkSection(
                        selectedDate = selectedDate,
                        night = night,
                        hasHypnogramEpochs = sleepState.hasHypnogramEpochs,
                        hrPoints = matchedData?.overnightHr.orEmpty(),
                        epochs = matchedData?.epochs,
                        asleepMinutes = b.asleepMin,
                        coreRevision = coreRevision,
                        initialViewMode = initialViewMode,
                        onViewModeChanged = onViewModeChanged,
                        onOpenDoseDetail = onOpenDoseDetail,
                        onOpenBodyLoadPk = onOpenBodyLoadPk,
                    )
                }

                val sleepProv = matchedData?.sleepProvenance
                if (night != null && sleepState.hasHypnogramEpochs && sleepProv != null) {
                    item(key = "telemetry_drawer", contentType = "telemetry_drawer") {
                        Column {
                            Spacer(Modifier.height(10.dp))
                            GooseSleepTelemetryDrawer(provenance = sleepProv)
                        }
                    }
                }

                item(key = "circadian_corridor", contentType = "circadian_corridor") {
                    Column {
                        Spacer(Modifier.height(10.dp))
                        GooseSleepCircadianHost(
                            selectedDate = selectedDate,
                            viewModel = viewModel,
                            regularity = matchedData?.regularity,
                            sleepDebt = matchedData?.sleepDebt,
                            onOpenSleepPlanner = onOpenSleepPlanner,
                            onOpenSriMetric = { onOpenMetric(GooseMetricKey.Sri, GooseChartRange.D30) },
                        )
                        Spacer(Modifier.height(10.dp))
                    }
                }

                item(key = "factors_grid", contentType = "factors_grid") {
                    SleepFactorsGrid(
                        sleepState = sleepState,
                        matchedData = matchedData,
                        viewModel = viewModel,
                        onOpenMetric = onOpenMetric,
                    )
                }
            }

            item(key = "naps_header", contentType = "naps_header") {
                SleepNapsHeaderItem(onAddNap = { showAddNap = true })
            }

            if (pendingNapCandidates.isNotEmpty()) {
                itemsIndexed(
                    items = pendingNapCandidates,
                    key = { idx, cand -> "nap_cand_${cand.id}_$idx" },
                    contentType = { _, _ -> "nap_candidate" },
                ) { idx, cand ->
                    SleepNapCandidateItem(
                        cand = cand,
                        showBottomRule = idx < pendingNapCandidates.lastIndex || naps.isNotEmpty(),
                        onAccept = {
                            scope.launch {
                                val committed = viewModel.commitDetectedNap(
                                    com.noop.analytics.NapCandidate(
                                        start = cand.start,
                                        end = cand.end,
                                        meanHr = cand.meanHr,
                                        confidence = cand.order,
                                    ),
                                )
                                if (committed) cache.noteLocalMutation()
                                if (committed && data?.date == selectedDate) {
                                    data = data?.let { snapshot ->
                                        snapshot.copy(napCandidates = snapshot.napCandidates.filterNot { it.id == cand.id })
                                    }
                                }
                            }
                        },
                        onDismiss = {
                            viewModel.dismissDetectedNap(
                                com.noop.analytics.NapCandidate(
                                    start = cand.start,
                                    end = cand.end,
                                    meanHr = cand.meanHr,
                                    confidence = cand.order,
                                ),
                            )
                            cache.noteLocalMutation()
                            data = data?.copy(napCandidates = pendingNapCandidates.filterNot { it.id == cand.id })
                        },
                    )
                }
            }

            if (naps.isEmpty() && pendingNapCandidates.isEmpty()) {
                item(key = "naps_empty", contentType = "naps_empty") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(tokens.surfaceInstrument)
                            .padding(horizontal = 16.dp),
                    ) {
                        Text(
                            text = "No naps logged for $selectedDate",
                            style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                        )
                    }
                }
            } else {
                itemsIndexed(
                    items = naps,
                    key = { idx, nap -> "nap_${nap.startTs}_${nap.endTs}_$idx" },
                    contentType = { _, _ -> "nap_row" },
                ) { idx, nap ->
                    SleepNapRowItem(
                        nap = nap,
                        showBottomRule = idx < naps.lastIndex,
                        onDelete = {
                            scope.launch(Dispatchers.IO) {
                                val matching = runCatching {
                                    viewModel.repo.sleepSessionsUnion(
                                        viewModel.activeStrapId,
                                        nap.startTs - 3600L,
                                        nap.endTs + 3600L,
                                    ).filter { s ->
                                        val st = s.startTsAdjusted ?: s.startTs
                                        st < nap.endTs && s.endTs > nap.startTs
                                    }
                                }.getOrDefault(emptyList())
                                matching.forEach { viewModel.deleteSleepSession(it) }
                                if (matching.isNotEmpty()) {
                                    withContext(Dispatchers.Main) { undoSessions = matching }
                                }
                            }
                        },
                    )
                }
            }

            item(key = "naps_footer_rule", contentType = "rule") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(tokens.surfaceInstrument),
                ) {
                    Spacer(Modifier.height(14.dp))
                    GooseGridRule()
                }
            }

            item(key = "footer", contentType = "sleep_footer") {
                SleepFooterItem(
                    selectedDate = selectedDate,
                    sleepState = sleepState,
                    provenance = data?.provenance,
                    viewModel = viewModel,
                    onOpenSleepPlanner = onOpenSleepPlanner,
                    onAskCoach = onAskCoach,
                )
            }

            item(key = "nav_spacer", contentType = "spacer") {
                Spacer(Modifier.navigationBarsPadding())
            }
        }
    }

    editingNight?.let { targetNight ->
        GooseSleepEditSheet(
            night = targetNight,
            nightActions = actions,
            onSave = { start, end ->
                editingNight = null
                scope.launch {
                    gooseNightSessions(viewModel, targetNight)
                        .takeIf { it.isNotEmpty() }
                        ?.let {
                            viewModel.updateSleepGroupTimes(it, start, end)
                            cache.noteLocalMutation()
                        }
                }
            },
            onDelete = {
                editingNight = null
                scope.launch {
                    val group = gooseNightSessions(viewModel, targetNight)
                    group.forEach { viewModel.deleteSleepSession(it) }
                    if (group.isNotEmpty()) cache.noteLocalMutation()
                    undoSessions = group
                }
            },
            onDismiss = { editingNight = null },
        )
    }

    if (showAddNap) {
        GooseAddNapSheet(
            selectedDate = selectedDate,
            onSave = { startSec, endSec ->
                showAddNap = false
                scope.launch {
                    viewModel.addManualNap(startSec, endSec)
                    cache.noteLocalMutation()
                }
            },
            onDismiss = { showAddNap = false },
        )
    }
}

@Composable
private fun SleepHeaderItem(
    sleepState: SleepUiState,
    matchedData: GooseSleepSnapshot?,
    hasUndo: Boolean,
    onUndo: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val scoredState = sleepState as? SleepUiState.Scored
    val nightForHeader = scoredState?.night
    val headerStatusTag = remember(sleepState, matchedData?.provenance, matchedData?.sleepProvenance?.state) {
        GooseSleepProvenanceText.sleepHeaderStatusTag(
            isSettling = sleepState is SleepUiState.Settling,
            isEdited = scoredState?.edited == true,
            isTotalsOnlyCsv = scoredState?.isTotalsOnlyCsv == true,
            dayProvenance = matchedData?.provenance,
            sleepProvenanceState = matchedData?.sleepProvenance?.state,
        )
    }
    Column(modifier = Modifier.padding(horizontal = 20.dp)) {
        // Exact text node `LAST NIGHT` preserves `scripts/check emulator-demo`
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "LAST NIGHT",
                    style = GooseType.MonoLabel.copy(color = GooseColors.Sleep, letterSpacing = 1.4.sp),
                )
                if (headerStatusTag != null) {
                    val tagColor = when (headerStatusTag) {
                        "SETTLING" -> tokens.signalSleep
                        "EDITED" -> tokens.contentPrimary
                        else -> tokens.contentTertiary
                    }
                    val tagBorder = if (headerStatusTag == "SETTLING") {
                        tokens.signalSleep.copy(alpha = 0.45f)
                    } else {
                        tokens.borderHairline
                    }
                    Text(
                        text = headerStatusTag,
                        style = GooseType.MonoLabel.copy(
                            fontSize = 8.5.sp,
                            letterSpacing = 0.8.sp,
                            color = tagColor,
                        ),
                        modifier = Modifier
                            .border(0.5.dp, tagBorder, RoundedCornerShape(4.dp))
                            .padding(horizontal = 5.dp, vertical = 2.dp),
                        maxLines = 1,
                    )
                }
            }
            if (nightForHeader != null) {
                Text(
                    text = "${GooseLogic.formatEpochTime(nightForHeader.startTs)} – ${GooseLogic.formatEpochTime(nightForHeader.endTs)}",
                    style = GooseType.MonoCaption.copy(color = GooseColors.Muted),
                )
            }
        }
        if (hasUndo) {
            Spacer(Modifier.height(10.dp))
            GooseSleepUndoStrip(onUndo = onUndo)
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun SleepHeroAndStagesItem(
    selectedDate: LocalDate,
    sleepState: SleepUiState,
    matchedData: GooseSleepSnapshot?,
    wakeGroup: NightActions?,
    onEditNight: (CoreRead.Night) -> Unit,
    onAddNap: () -> Unit,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(modifier = Modifier.padding(horizontal = 20.dp)) {
        when (sleepState) {
            SleepUiState.Loading -> {
                Text(
                    text = "Sleep Performance",
                    style = GooseType.Body.copy(color = GooseColors.Muted),
                    modifier = Modifier.semantics { contentDescription = "Sleep performance" },
                )
                Spacer(Modifier.height(4.dp))
                Text("—", style = GooseType.HeroLight.copy(fontSize = 54.sp, lineHeight = 58.sp))
            }
            is SleepUiState.Settling -> {
                Text(
                    text = "Sleep Performance",
                    style = GooseType.Body.copy(color = GooseColors.Muted),
                    modifier = Modifier.semantics { contentDescription = "Sleep performance" },
                )
                Spacer(Modifier.height(10.dp))
                GooseSleepSettlingStrip(
                    message = sleepState.message,
                    wakeGroup = wakeGroup,
                )
            }
            is SleepUiState.Unworn -> {
                Text(
                    text = "Sleep Performance",
                    style = GooseType.Body.copy(color = GooseColors.Muted),
                    modifier = Modifier.semantics { contentDescription = "Sleep performance" },
                )
                Spacer(Modifier.height(10.dp))
                GooseEmptyState(
                    title = "No overnight sleep",
                    reason = "Strap was not worn overnight or no sleep was recorded for $selectedDate.",
                    actionLabel = "Add Nap",
                    onAction = onAddNap,
                )
            }
            is SleepUiState.Scored -> {
                val day = sleepState.day
                val night = sleepState.night
                val b = sleepState.breakdown
                val asleepMin = b.asleepMin
                val inBedMin = b.inBedMin
                val deepMin = b.deepMin
                val remMin = b.remMin
                val lightMin = b.lightMin
                val awakeMin = b.awakeMin
                val unknownStageMin = sleepState.unknownMinutes

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Sleep Performance",
                            style = GooseType.Body.copy(color = GooseColors.Muted),
                            modifier = Modifier.semantics { contentDescription = "Sleep performance" },
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = GooseLogic.formatPercent(day?.rest),
                            style = GooseType.HeroLight.copy(fontSize = 54.sp, lineHeight = 58.sp),
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "${GooseLogic.formatDurationMinutes(asleepMin)} asleep · ${GooseLogic.formatDurationMinutes(inBedMin)} in bed" +
                                if (sleepState.edited) " · Edited" else "",
                            style = GooseType.Caption.copy(color = GooseColors.Muted),
                        )
                    }
                    if (night != null) {
                        Row(
                            modifier = Modifier
                                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .goosePressable(pressedScale = 0.96f) { onEditNight(night) }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(
                                Icons.Rounded.Edit,
                                contentDescription = null,
                                tint = GooseColors.Muted,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = "Edit Sleep",
                                style = GooseType.TabularSmall.copy(fontSize = 12.sp, color = GooseColors.Bone),
                            )
                        }
                    }
                }

                Spacer(Modifier.height(22.dp))

                // Layer A Unified Stage Proportion Ribbon + Horizontal Stage Bars
                GooseQuietSlab {
                    GooseSleepProvenanceText.stageTotalsEyebrow(
                        isTotalsOnly = sleepState.isTotalsOnlyCsv,
                        dayProvenance = matchedData?.provenance,
                        sleepProvenanceState = matchedData?.sleepProvenance?.state,
                    )?.let { eyebrow ->
                        Text(
                            text = eyebrow,
                            style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = tokens.contentTertiary),
                        )
                        Spacer(Modifier.height(10.dp))
                    }
                    val displayedTotals = remember(night, awakeMin, unknownStageMin, matchedData?.sleepProvenance) {
                        GooseSleepProvenanceText.reconcileDisplayedStageTotals(
                            night = night,
                            rawAwakeMin = awakeMin,
                            stageUnknownMin = unknownStageMin,
                            sleepProvenance = matchedData?.sleepProvenance,
                        )
                    }
                    val displayedAwakeMin = displayedTotals.awakeMin
                    val displayedUnknownMin = displayedTotals.unknownMin
                    val totalForBars = (deepMin + remMin + lightMin + displayedAwakeMin + displayedUnknownMin).coerceAtLeast(1.0)
                    StageMeterRow(
                        label = "Deep (SWS)",
                        minutes = deepMin,
                        fraction = (deepMin / totalForBars).toFloat(),
                        color = tokens.stageDeep,
                        onClick = { onOpenMetric(GooseMetricKey.DeepMinutes, GooseChartRange.D30) },
                    )
                    Spacer(Modifier.height(2.dp))
                    StageMeterRow(
                        label = "REM",
                        minutes = remMin,
                        fraction = (remMin / totalForBars).toFloat(),
                        color = tokens.stageRem,
                        onClick = { onOpenMetric(GooseMetricKey.RemMinutes, GooseChartRange.D30) },
                    )
                    Spacer(Modifier.height(2.dp))
                    StageMeterRow(
                        label = "Light",
                        minutes = lightMin,
                        fraction = (lightMin / totalForBars).toFloat(),
                        color = tokens.stageLight,
                        onClick = { onOpenMetric(GooseMetricKey.LightMinutes, GooseChartRange.D30) },
                    )
                    Spacer(Modifier.height(2.dp))
                    StageMeterRow(
                        label = "Awake",
                        minutes = displayedAwakeMin,
                        fraction = (displayedAwakeMin / totalForBars).toFloat(),
                        color = tokens.stageAwake,
                        onClick = { onOpenMetric(GooseMetricKey.SleepEfficiency, GooseChartRange.D30) },
                    )
                    if (displayedUnknownMin > 0.0) {
                        Spacer(Modifier.height(2.dp))
                        StageMeterRow("Unscored", displayedUnknownMin, (displayedUnknownMin / totalForBars).toFloat(), tokens.stageUnknown)
                    }
                }
            }
        }
    }
}

@Composable
private fun SleepFactorsGrid(
    sleepState: SleepUiState.Scored,
    matchedData: GooseSleepSnapshot?,
    viewModel: AppViewModel,
    onOpenMetric: (GooseMetricKey, GooseChartRange) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val day = sleepState.day
    val night = sleepState.night
    val b = sleepState.breakdown
    val recentDays by viewModel.recentDays.collectAsStateWithLifecycle()
    val hcSpo2ByDay = rememberHealthConnectSpo2ByDay(viewModel = viewModel, anchorDate = sleepState.date)
    val resolvedSpo2 = remember(sleepState.date, recentDays, hcSpo2ByDay) {
        val dayKey = sleepState.date.toString()
        val dailyRow = recentDays.firstOrNull { it.day == dayKey }
        GooseSpo2Data.resolveDaySpo2(dayKey, dailyRow, hcSpo2ByDay)
    }
    val asleepMin = b.asleepMin
    val effPct = b.efficiencyPct
    val restorativeMin = b.deepMin + b.remMin
    val restorativePct = if ((asleepMin ?: 0.0) > 0.0) (restorativeMin / asleepMin!!) * 100.0 else null
    val gridRuleColor = tokens.borderGridRule
    val centerRuleModifier = remember(gridRuleColor) {
        Modifier.drawBehind {
            val x = size.width * 0.5f
            drawLine(
                color = gridRuleColor,
                start = Offset(x, 0f),
                end = Offset(x, size.height),
                strokeWidth = 0.5.dp.toPx(),
            )
        }
    }

    // Layer B Hairline Pressable Sleep Factors Grid (all 7 cells -> MetricDrilldown, zero IntrinsicSize double-measure)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.surfaceInstrument),
    ) {
        Row(modifier = Modifier.fillMaxWidth().then(centerRuleModifier)) {
            SleepFactorCell(
                label = "SUFFICIENCY",
                value = GooseLogic.formatDurationMinutes(asleepMin),
                sub = day?.rest?.let { "${it.roundToInt()}% OF NEED" } ?: "AWAITING BASELINE",
                onClick = { onOpenMetric(GooseMetricKey.SleepMinutes, GooseChartRange.D30) },
                modifier = Modifier.weight(1f),
            )
            SleepFactorCell(
                label = "EFFICIENCY",
                value = GooseLogic.formatPercent(effPct),
                sub = "ASLEEP VS IN BED",
                onClick = { onOpenMetric(GooseMetricKey.SleepEfficiency, GooseChartRange.D30) },
                modifier = Modifier.weight(1f),
            )
        }
        GooseGridRule()
        Row(modifier = Modifier.fillMaxWidth().then(centerRuleModifier)) {
            SleepFactorCell(
                label = "RESTORATIVE",
                value = GooseLogic.formatDurationMinutes(restorativeMin.takeIf { it > 0.0 }),
                sub = restorativePct?.let { "${it.roundToInt()}% DEEP + REM" } ?: "DEEP + REM",
                onClick = { onOpenMetric(GooseMetricKey.DeepMinutes, GooseChartRange.D30) },
                modifier = Modifier.weight(1f),
            )
            SleepFactorCell(
                label = "OVERNIGHT HRV / RHR",
                value = GooseLogic.formatHrvMs(night?.hrv ?: day?.hrv),
                sub = "RHR ${GooseLogic.formatBpm(night?.restingHr ?: day?.restingHr)}",
                onClick = { onOpenMetric(GooseMetricKey.Hrv, GooseChartRange.D30) },
                modifier = Modifier.weight(1f),
            )
        }
        GooseGridRule()
        val reg = matchedData?.regularity
        Row(modifier = Modifier.fillMaxWidth().then(centerRuleModifier)) {
            SleepFactorCell(
                label = "REGULARITY",
                value = GooseSleepProvenanceText.regularityValue(reg),
                sub = GooseSleepProvenanceText.regularityCaption(reg),
                onClick = { onOpenMetric(GooseMetricKey.Sri, GooseChartRange.D30) },
                modifier = Modifier.weight(1f),
            )
            SleepFactorCell(
                label = "MIDSLEEP",
                value = GooseSleepProvenanceText.midsleepValue(reg),
                sub = GooseSleepProvenanceText.midsleepCaption(reg),
                onClick = { onOpenMetric(GooseMetricKey.Midsleep, GooseChartRange.D30) },
                modifier = Modifier.weight(1f),
            )
        }
        GooseGridRule()
        val debt = matchedData?.sleepDebt
        Row(modifier = Modifier.fillMaxWidth().then(centerRuleModifier)) {
            SleepFactorCell(
                label = "SLEEP DEBT",
                value = debt?.balanceText?.takeIf { it.isNotBlank() } ?: "—",
                sub = debt?.needText?.takeIf { it.isNotBlank() } ?: "SLEEP LEDGER",
                onClick = { onOpenMetric(GooseMetricKey.SleepDebt, GooseChartRange.D30) },
                modifier = Modifier.weight(1f),
            )
            SleepFactorCell(
                label = "OVERNIGHT SPO2",
                value = resolvedSpo2.formattedValue(decimals = 1),
                sub = resolvedSpo2.sleepFactorCaption,
                onClick = { onOpenMetric(GooseMetricKey.SpO2, GooseChartRange.D30) },
                modifier = Modifier.weight(1f),
            )
        }
        GooseGridRule()
    }
}

@Composable
private fun SleepNapsHeaderItem(onAddNap: () -> Unit) {
    val tokens = GooseTheme.tokens
    Column {
        Spacer(Modifier.height(12.dp))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(tokens.surfaceInstrument),
        ) {
            GooseGridRule()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "NAPS",
                    style = GooseType.MonoLabel.copy(color = GooseColors.Muted),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(
                    modifier = Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .goosePressable(pressedScale = 0.96f, onClick = onAddNap)
                        .padding(horizontal = 4.dp),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    Text(
                        text = "+ ADD NAP",
                        style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun SleepNapCandidateItem(
    cand: com.noop.analytics.SleepNapCandidate,
    showBottomRule: Boolean,
    onAccept: () -> Unit,
    onDismiss: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    val summary = remember(cand) {
        GooseSleepProvenanceText.napCandidateSummary(
            cand,
            GooseLogic.formatEpochTime(cand.start),
            GooseLogic.formatEpochTime(cand.end),
        )
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.surfaceInstrument)
            .padding(horizontal = 16.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            Text("DETECTED", style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = tokens.signalSleep))
            Spacer(Modifier.height(2.dp))
            Text(summary, style = GooseType.MonoCaption.copy(color = tokens.contentPrimary))
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                GooseGhostButton(
                    text = "ACCEPT",
                    accent = tokens.contentPrimary,
                    onClick = onAccept,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                )
                GooseGhostButton(
                    text = "DISMISS",
                    accent = tokens.contentSecondary,
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                )
            }
        }
        if (showBottomRule) GooseGridRule()
    }
}

@Composable
private fun SleepNapRowItem(
    nap: CoreRead.Nap,
    showBottomRule: Boolean,
    onDelete: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.surfaceInstrument)
            .padding(horizontal = 16.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "${GooseLogic.formatEpochTime(nap.startTs)} – ${GooseLogic.formatEpochTime(nap.endTs)}",
                    style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
                )
                Text(
                    text = GooseLogic.formatDurationMinutes(nap.asleepMinutes),
                    style = GooseType.MonoCaption.copy(color = tokens.contentTertiary, fontSize = 10.sp),
                )
            }
            Row(
                modifier = Modifier
                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .goosePressable(pressedScale = 0.94f, onClick = onDelete)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
            ) {
                Icon(
                    Icons.Rounded.Delete,
                    contentDescription = "Delete nap",
                    tint = tokens.contentTertiary,
                    modifier = Modifier.size(14.dp),
                )
                Text("Delete", style = GooseType.MonoCaption.copy(fontSize = 10.sp, color = tokens.contentTertiary))
            }
        }
        if (showBottomRule) GooseGridRule()
    }
}

@Composable
private fun SleepFooterItem(
    selectedDate: LocalDate,
    sleepState: SleepUiState,
    provenance: GooseDayProvenance?,
    viewModel: AppViewModel,
    onOpenSleepPlanner: () -> Unit,
    onAskCoach: ((title: String, summary: String) -> Unit)?,
) {
    val askCoachAllowed = rememberAskCoachAllowed()
    Column(modifier = Modifier.padding(horizontal = 20.dp)) {
        Spacer(Modifier.height(14.dp))
        if (onAskCoach != null && askCoachAllowed && sleepState is SleepUiState.Scored) {
            val b = sleepState.breakdown
            val day = sleepState.day
            val night = sleepState.night
            GooseAskCoachRow(
                title = "Ask Coach about this night",
                subtitle = "Stages, efficiency & overnight autonomic recovery",
                onClick = {
                    val summary = buildSleepAskCoachSummary(
                        dateLabel = selectedDate.toString(),
                        restPct = day?.rest,
                        asleepMin = b.asleepMin,
                        inBedMin = b.inBedMin,
                        deepMin = b.deepMin,
                        remMin = b.remMin,
                        lightMin = b.lightMin,
                        awakeMin = b.awakeMin,
                        efficiencyPct = b.efficiencyPct,
                        hrvMs = night?.hrv ?: day?.hrv,
                        restingHr = night?.restingHr ?: day?.restingHr,
                    )
                    onAskCoach("Sleep · $selectedDate", summary)
                },
            )
            GooseHairlineDivider()
        }
        SleepWakeWindowRow(viewModel = viewModel, onOpenSleepPlanner = onOpenSleepPlanner)
        GooseHairlineDivider()

        Spacer(Modifier.height(10.dp))
        GooseProvenanceCaption(provenance = provenance)

        GooseDeletedSleepSection(viewModel = viewModel)
    }
}

@Composable
private fun SleepWakeWindowRow(
    viewModel: AppViewModel,
    onOpenSleepPlanner: () -> Unit,
) {
    val smartAlarmOn by viewModel.smartAlarmEnabled.collectAsStateWithLifecycle()
    val smartAlarmMin by viewModel.smartAlarmMinutes.collectAsStateWithLifecycle()
    val phoneAlarmOn by viewModel.phoneAlarmEnabled.collectAsStateWithLifecycle()
    val phoneAlarmMin by viewModel.phoneAlarmTargetMinutes.collectAsStateWithLifecycle()
    val alarmSummary = when {
        smartAlarmOn -> "Strap haptic alarm · %02d:%02d".format(smartAlarmMin / 60, smartAlarmMin % 60)
        phoneAlarmOn -> "Phone wake alarm · %02d:%02d".format(phoneAlarmMin / 60, phoneAlarmMin % 60)
        else -> "Alarm off · Set wake window & bedtime target"
    }
    GooseHairlineRow(
        icon = Icons.Rounded.Alarm,
        iconTint = GooseColors.Muted,
        title = "Wake Window & Smart Alarm",
        subtitle = alarmSummary,
        onClick = onOpenSleepPlanner,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GooseSleepEditSheet(
    night: CoreRead.Night,
    nightActions: List<NightActions> = emptyList(),
    onSave: (Long, Long) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    val tokens = GooseTheme.tokens
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var startTs by remember(night.startTs) { mutableLongStateOf(night.startTs) }
    var endTs by remember(night.endTs) { mutableLongStateOf(night.endTs) }
    val valid = endTs > startTs + 300L && (endTs - startTs) <= 20L * 3600L
    val previewText = GooseSleepProvenanceText.formatSleepEditDurationPreview(startTs, endTs)
    val deltaText = GooseSleepProvenanceText.formatSleepEditDelta(night.startTs, night.endTs, startTs, endTs)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = tokens.surfaceSlab,
        contentColor = tokens.contentPrimary,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 6.dp),
        ) {
            Text("EDIT SLEEP BOUNDARIES", style = GooseType.MonoLabel.copy(color = tokens.contentTertiary))
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(tokens.surfaceInstrument)
                    .border(0.5.dp, tokens.borderHairline, RoundedCornerShape(10.dp))
                    .padding(horizontal = 14.dp, vertical = 11.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${GooseLogic.formatEpochTime(startTs)} – ${GooseLogic.formatEpochTime(endTs)}",
                    style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                    maxLines = 1,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (deltaText != null) {
                        Text(
                            text = deltaText,
                            style = GooseType.MonoCaption.copy(color = tokens.signalSleep),
                            maxLines = 1,
                        )
                    }
                    Text(
                        text = previewText,
                        style = GooseType.MonoValue.copy(
                            color = if (valid) tokens.contentPrimary else tokens.signalWarning,
                        ),
                        maxLines = 1,
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            GooseHairlineDivider()
            GooseSleepTimeStepperRow(
                label = "BEDTIME",
                valueText = GooseLogic.formatEpochTime(startTs),
                canDecrease = true,
                canIncrease = startTs + 600L < endTs,
                onMinus = { startTs -= 300L },
                onPlus = { if (startTs + 600L < endTs) startTs += 300L },
            )
            GooseHairlineDivider()
            GooseSleepTimeStepperRow(
                label = "WAKE TIME",
                valueText = GooseLogic.formatEpochTime(endTs),
                canDecrease = endTs - 600L > startTs,
                canIncrease = true,
                onMinus = { if (endTs - 600L > startTs) endTs -= 300L },
                onPlus = { endTs += 300L },
            )
            GooseHairlineDivider()
            Spacer(Modifier.height(16.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                GooseGhostButton(
                    text = "Cancel",
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                )
                GoosePrimaryButton(
                    text = "Save",
                    enabled = valid,
                    onClick = { onSave(startTs, endTs) },
                    modifier = Modifier.weight(1.4f).heightIn(min = 48.dp),
                )
            }
            GooseSleepEditOverridesSection(nightActions = nightActions)
            Spacer(Modifier.height(14.dp))
            GooseHairlineDivider(color = tokens.borderGridRule)
            Spacer(Modifier.height(12.dp))
            GooseGhostButton(
                text = "Delete Sleep",
                icon = Icons.Rounded.Delete,
                accent = tokens.signalRecoveryLow,
                containerColor = tokens.surfaceInstrument,
                borderColor = tokens.borderHairline,
                onClick = onDelete,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            )
            Spacer(Modifier.height(16.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GooseAddNapSheet(
    selectedDate: LocalDate,
    onSave: (Long, Long) -> Unit,
    onDismiss: () -> Unit,
) {
    RegisterGooseLandscapeBlocker(GooseLandscapeBlocker.MODAL_OR_DIALOG)
    val tokens = GooseTheme.tokens
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val zone = ZoneId.systemDefault()
    val defaultStart = remember(selectedDate) {
        selectedDate.atTime(13, 30).atZone(zone).toEpochSecond()
    }
    var startTs by remember(selectedDate) { mutableLongStateOf(defaultStart) }
    var endTs by remember(selectedDate) { mutableLongStateOf(defaultStart + 45L * 60L) }
    val valid = endTs >= startTs + 600L && (endTs - startTs) <= 6L * 3600L
    val previewText = GooseSleepProvenanceText.formatNapDurationPreview(startTs, endTs)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = tokens.surfaceSlab,
        contentColor = tokens.contentPrimary,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 6.dp),
        ) {
            Text("ADD NAP · $selectedDate", style = GooseType.MonoLabel.copy(color = tokens.contentTertiary))
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(tokens.surfaceInstrument)
                    .border(0.5.dp, tokens.borderHairline, RoundedCornerShape(10.dp))
                    .padding(horizontal = 14.dp, vertical = 11.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${GooseLogic.formatEpochTime(startTs)} – ${GooseLogic.formatEpochTime(endTs)}",
                    style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                    maxLines = 1,
                )
                Text(
                    text = previewText,
                    style = GooseType.MonoValue.copy(
                        color = if (valid) tokens.contentPrimary else tokens.signalWarning,
                    ),
                    maxLines = 1,
                )
            }
            Spacer(Modifier.height(12.dp))
            GooseHairlineDivider()
            GooseSleepTimeStepperRow(
                label = "NAP START",
                valueText = GooseLogic.formatEpochTime(startTs),
                canDecrease = true,
                canIncrease = startTs + 600L < endTs,
                onMinus = { startTs -= 300L },
                onPlus = { if (startTs + 600L < endTs) startTs += 300L },
            )
            GooseHairlineDivider()
            GooseSleepTimeStepperRow(
                label = "NAP END",
                valueText = GooseLogic.formatEpochTime(endTs),
                canDecrease = endTs - 600L > startTs,
                canIncrease = true,
                onMinus = { if (endTs - 600L > startTs) endTs -= 300L },
                onPlus = { endTs += 300L },
            )
            GooseHairlineDivider()
            Spacer(Modifier.height(16.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                GooseGhostButton(
                    text = "Cancel",
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                )
                GoosePrimaryButton(
                    text = "Save Nap",
                    icon = Icons.Rounded.Add,
                    enabled = valid,
                    onClick = { onSave(startTs, endTs) },
                    modifier = Modifier.weight(1.3f).heightIn(min = 48.dp),
                )
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun GooseSleepTimeStepperRow(
    label: String,
    valueText: String,
    canDecrease: Boolean,
    canIncrease: Boolean,
    onMinus: () -> Unit,
    onPlus: () -> Unit,
) {
    val tokens = GooseTheme.tokens
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, style = GooseType.MonoLabel.copy(color = tokens.contentSecondary))
            Text("±5m STEP", style = GooseType.MonoCaption.copy(fontSize = 9.sp, color = tokens.contentTertiary))
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(tokens.surfaceElevated)
                    .border(0.5.dp, tokens.borderGridRule, RoundedCornerShape(10.dp))
                    .goosePressable(enabled = canDecrease, pressedScale = 0.94f, onClick = onMinus)
                    .semantics { contentDescription = "Decrease $label 5 minutes" },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "−",
                    style = GooseType.MonoValue.copy(
                        fontSize = 18.sp,
                        color = if (canDecrease) tokens.contentPrimary else tokens.contentTertiary,
                    ),
                )
            }
            Text(
                text = valueText,
                style = GooseType.MonoMetric.copy(fontSize = 15.sp, color = tokens.contentPrimary),
                modifier = Modifier.width(80.dp),
                textAlign = TextAlign.Center,
                maxLines = 1,
            )
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(tokens.surfaceElevated)
                    .border(0.5.dp, tokens.borderGridRule, RoundedCornerShape(10.dp))
                    .goosePressable(enabled = canIncrease, pressedScale = 0.94f, onClick = onPlus)
                    .semantics { contentDescription = "Increase $label 5 minutes" },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "+",
                    style = GooseType.MonoValue.copy(
                        fontSize = 18.sp,
                        color = if (canIncrease) tokens.contentPrimary else tokens.contentTertiary,
                    ),
                )
            }
        }
    }
}

@Composable
private fun GooseSleepUndoStrip(onUndo: () -> Unit) {
    val tokens = GooseTheme.tokens
    GooseStatusStrip(
        title = "Sleep deleted",
        detail = "Day metrics rescored",
        dotColor = tokens.signalWarning,
        actionLabel = "UNDO",
        onAction = onUndo,
    )
}

@Composable
private fun GooseDeletedSleepSection(viewModel: AppViewModel) {
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    var revision by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf<DismissedSleep?>(null) }
    val windows by produceState(emptyList<DismissedSleep>(), revision) {
        value = withContext(Dispatchers.IO) {
            runCatching { viewModel.repo.dismissedSleepsUnion(viewModel.activeStrapId) }.getOrDefault(emptyList())
        }
    }
    if (windows.isEmpty()) return
    val zone = remember { ZoneId.systemDefault() }

    Spacer(Modifier.height(16.dp))
    GooseSectionHeader(title = "DELETED SLEEP WINDOWS")
    windows.forEachIndexed { idx, w ->
        val startText = Instant.ofEpochSecond(w.startTs).atZone(zone).format(DELETED_SLEEP_FMT)
        val endText = Instant.ofEpochSecond(w.endTs).atZone(zone).format(DELETED_SLEEP_FMT)
        Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Text("$startText – $endText", style = GooseType.MonoCaption.copy(color = tokens.contentPrimary))
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .goosePressable(enabled = busy == null, pressedScale = 0.96f) {
                            busy = w
                            scope.launch {
                                viewModel.recomputeDeletedSleep(w)
                                busy = null
                                revision++
                            }
                        }
                        .padding(horizontal = 4.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text(
                        text = if (busy == w) "RECOMPUTING..." else "RECOMPUTE",
                        style = GooseType.MonoLabel.copy(color = tokens.signalSleep),
                    )
                }
                Box(
                    modifier = Modifier
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .goosePressable(enabled = busy == null, pressedScale = 0.96f) {
                            scope.launch {
                                viewModel.hideDeletedSleepWindow(w)
                                revision++
                            }
                        }
                        .padding(horizontal = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "HIDE",
                        style = GooseType.MonoLabel.copy(color = tokens.contentTertiary),
                    )
                }
            }
        }
        if (idx < windows.lastIndex) GooseHairlineDivider()
    }
}

@Composable
private fun SleepFactorCell(
    label: String,
    value: String,
    sub: String,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = GooseTheme.tokens
    Column(
        modifier = modifier
            .heightIn(min = 48.dp)
            .then(if (onClick != null) Modifier.goosePressable(pressedScale = 0.97f, onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = tokens.contentTertiary),
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (onClick != null) {
                Spacer(Modifier.width(4.dp))
                Text(
                    text = "›",
                    style = GooseType.MonoLabel.copy(fontSize = 14.sp, color = tokens.contentSecondary),
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(value, style = GooseType.MonoMetric.copy(fontSize = 18.sp), maxLines = 1)
        Spacer(Modifier.height(3.dp))
        Text(sub, style = GooseType.MonoCaption.copy(fontSize = 10.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * Distinct hypnogram lanes (`T-02`): unknown or abstained sleep epochs NEVER alias to [LIGHT]
 * (lane 2); they map to their own [UNKNOWN] lane rendered as a hatched `stageUnknown` ribbon
 * showing `"UNSCORED"` on scrub.
 */
enum class HypnogramStage(val lane: Int, val scrubLabel: String) {
    WAKE(0, "AWAKE"),
    REM(1, "REM"),
    LIGHT(2, "LIGHT"),
    ASLEEP(2, "ASLEEP"),
    DEEP(3, "DEEP"),
    UNKNOWN(4, "UNSCORED"),
}

internal fun resolveHypnogramStage(rawStage: String): HypnogramStage = when (rawStage.trim().lowercase()) {
    "wake", "awake" -> HypnogramStage.WAKE
    "rem" -> HypnogramStage.REM
    "light" -> HypnogramStage.LIGHT
    "asleep" -> HypnogramStage.ASLEEP
    "deep", "sws" -> HypnogramStage.DEEP
    else -> HypnogramStage.UNKNOWN
}

@Composable
private fun GooseSleepTelemetryDrawer(provenance: com.noop.analytics.SleepProvenance) {
    val tokens = GooseTheme.tokens
    var expanded by rememberSaveable(provenance.day) { mutableStateOf(false) }
    val tag = GooseSleepProvenanceText.headerTag(provenance)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.surfaceInstrument),
    ) {
        GooseGridRule()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .goosePressable(pressedScale = 0.99f) { expanded = !expanded }
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "SLEEP TELEMETRY",
                style = GooseType.MonoLabel.copy(color = GooseColors.Muted),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = if (expanded) "$tag ▴" else "$tag ▾",
                style = GooseType.MonoLabel.copy(color = tokens.contentPrimary),
                maxLines = 1,
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(animationSpec = tween(200, easing = FastOutSlowInEasing)) +
                fadeIn(animationSpec = tween(180, easing = FastOutSlowInEasing)),
            exit = shrinkVertically(animationSpec = tween(160, easing = FastOutSlowInEasing)) +
                fadeOut(animationSpec = tween(140, easing = FastOutSlowInEasing)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
            ) {
                if (provenance.state == com.noop.analytics.SleepProvenanceState.LEGACY ||
                    provenance.state == com.noop.analytics.SleepProvenanceState.IMPORTED ||
                    provenance.state == com.noop.analytics.SleepProvenanceState.STALE ||
                    provenance.state == com.noop.analytics.SleepProvenanceState.NONE
                ) {
                    GooseInstrumentKvRow(key = "TELEMETRY", value = "—")
                } else {
                    GooseSleepProvenanceText.sourceLine(provenance)?.let { src ->
                        GooseInstrumentKvRow(key = "SOURCE", value = src)
                        GooseHairlineDivider()
                    }
                    val detS = provenance.detectorStartTs
                    val detE = provenance.detectorEndTs
                    if (detS != null && detE != null) {
                        GooseInstrumentKvRow(
                            key = "DETECTOR",
                            value = "${GooseLogic.formatEpochTime(detS)}–${GooseLogic.formatEpochTime(detE)}",
                        )
                        GooseHairlineDivider()
                    }
                    provenance.coverage?.let { cov ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            listOf(
                                Triple("HR", cov.hrSeconds, cov.expectedSeconds),
                                Triple("GRAVITY", cov.gravitySeconds, cov.expectedSeconds),
                                Triple("R-R", cov.rrSeconds, cov.expectedSeconds),
                                Triple("SKIN TEMP", cov.skinTempSeconds, cov.expectedSeconds),
                            ).forEach { (label, presentSec, expectedSec) ->
                                val valText = GooseSleepProvenanceText.coveragePercentText(presentSec, expectedSec)
                                val frac = GooseSleepProvenanceText.coverageFraction(presentSec, expectedSec)
                                val isPartial = GooseSleepProvenanceText.isCoveragePartial(frac)
                                val animatedFracState = animateFloatAsState(
                                    targetValue = frac ?: 0f,
                                    animationSpec = GooseMotion.MeterSpring,
                                    label = "cov_meter_$label",
                                )
                                val fillColor = if (isPartial) tokens.signalWarning else tokens.signalSleep
                                val hasFrac = frac != null
                                Column(
                                    modifier = Modifier.weight(1f),
                                    horizontalAlignment = Alignment.Start,
                                ) {
                                    Text(
                                        text = valText,
                                        style = GooseType.MonoMetric.copy(fontSize = 14.sp, color = tokens.contentPrimary),
                                        maxLines = 1,
                                    )
                                    Text(
                                        text = label,
                                        style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = tokens.contentTertiary),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Spacer(Modifier.height(5.dp))
                                    Spacer(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(2.dp)
                                            .clip(RoundedCornerShape(1.dp))
                                            .background(tokens.trackSubtle)
                                            .drawBehind {
                                                val f = animatedFracState.value
                                                if (hasFrac && f > 0f) {
                                                    drawRect(
                                                        color = fillColor,
                                                        size = Size(size.width * f.coerceIn(0f, 1f), size.height),
                                                    )
                                                }
                                            },
                                    )
                                }
                            }
                        }
                        if (provenance.isGravitySparse || GooseSleepProvenanceText.hasClockWarning(provenance)) {
                            Row(
                                modifier = Modifier.padding(bottom = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (provenance.isGravitySparse) {
                                    Text(
                                        text = "GRAVITY SPARSE",
                                        style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = tokens.contentSecondary),
                                        modifier = Modifier
                                            .border(0.5.dp, tokens.borderHairline, RoundedCornerShape(4.dp))
                                            .padding(horizontal = 6.dp, vertical = 3.dp),
                                    )
                                }
                                if (GooseSleepProvenanceText.hasClockWarning(provenance)) {
                                    Text(
                                        text = "CLOCK UNVERIFIED",
                                        style = GooseType.MonoLabel.copy(fontSize = 9.sp, color = tokens.contentSecondary),
                                        modifier = Modifier
                                            .border(0.5.dp, tokens.borderHairline, RoundedCornerShape(4.dp))
                                            .padding(horizontal = 6.dp, vertical = 3.dp),
                                    )
                                }
                            }
                        }
                        GooseHairlineDivider()
                    }
                    if (provenance.excludedEpochs > 0) {
                        val mins = (provenance.excludedEpochs * 30) / 60
                        val brk = GooseSleepProvenanceText.excludedBreakdown(provenance)
                        val valStr = if (brk.isNotEmpty()) "${provenance.excludedEpochs} · ${mins}m · $brk" else "${provenance.excludedEpochs} · ${mins}m"
                        GooseInstrumentKvRow(key = "EXCLUDED EPOCHS", value = valStr)
                        GooseHairlineDivider()
                    }
                    if (provenance.epochsUnscored > 0) {
                        GooseInstrumentKvRow(
                            key = "UNSCORED",
                            value = GooseSleepProvenanceText.unscoredRowValue(provenance.epochsUnscored),
                        )
                        GooseHairlineDivider()
                    }
                    GooseInstrumentKvRow(key = "UNSURE", value = GooseSleepProvenanceText.unsureRowValue(provenance))
                    GooseHairlineDivider()
                    provenance.method?.let { m ->
                        GooseInstrumentKvRow(key = "METHOD", value = m.uppercase(Locale.US))
                        GooseHairlineDivider()
                    }
                    GooseInstrumentKvRow(
                        key = "CLOCK",
                        value = GooseSleepProvenanceText.clockText(provenance.clock, provenance.clockOffsetS),
                    )
                    GooseHairlineDivider()
                    GooseInstrumentKvRow(
                        key = "BAND VETO",
                        value = GooseSleepProvenanceText.bandVetoText(provenance.bandVeto),
                    )
                }
            }
        }
        GooseGridRule()
    }
}

@Composable
private fun StageMeterRow(
    label: String,
    minutes: Double,
    fraction: Float,
    color: Color,
    onClick: (() -> Unit)? = null,
) {
    val animatedFillState = animateFloatAsState(
        targetValue = fraction.coerceIn(0f, 1f),
        animationSpec = GooseMotion.MeterSpring,
        label = "stage_meter_$label",
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) {
                    Modifier
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .goosePressable(pressedScale = 0.985f, onClick = onClick)
                } else Modifier,
            ),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(color))
                Spacer(Modifier.width(8.dp))
                Text(label, style = GooseType.Caption.copy(color = GooseColors.Bone, fontSize = 13.sp))
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${(fraction * 100f).roundToInt()}%",
                    style = GooseType.MonoCaption.copy(fontSize = 11.sp),
                    modifier = Modifier.width(44.dp),
                    textAlign = TextAlign.End,
                    maxLines = 1,
                )
                Text(
                    text = GooseLogic.formatDurationMinutes(minutes),
                    style = GooseType.TabularSmall.copy(fontWeight = FontWeight.SemiBold),
                    modifier = Modifier.width(64.dp),
                    textAlign = TextAlign.End,
                    maxLines = 1,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Spacer(
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(GooseColors.Hairline)
                .drawBehind {
                    val f = animatedFillState.value
                    if (f > 0f) {
                        drawRect(
                            color = color,
                            size = Size(size.width * f.coerceIn(0f, 1f), size.height),
                        )
                    }
                },
        )
    }
}

